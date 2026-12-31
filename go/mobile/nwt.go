// Package mobile exposes the native Neiwangtong (NWT) 3.4.3055 protocol
// implementation as a small, binding-friendly API for Android.
//
// The protocol implementation lives in goim/internal/neiwangtong and comes
// from the Apache-2.0 licensed GoIM project (https://github.com/Ezreal-byte/GoIM).
package mobile

import (
	"context"
	"crypto/md5"
	"crypto/rand"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	_ "image/gif"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"goim/internal/neiwangtong"
)

const Version = "1.6.10"

type startConfig struct {
	ID               string        `json:"id"`
	Name             string        `json:"name"`
	Group            string        `json:"group"`
	Department       string        `json:"department"`
	Company          string        `json:"company"`
	Sign             string        `json:"sign"`
	Gender           string        `json:"gender"`
	Phone            string        `json:"phone"`
	Mobile           string        `json:"mobile"`
	Email            string        `json:"email"`
	Status           int           `json:"status"`
	DownloadDir      string        `json:"downloadDir"`
	ImageDir         string        `json:"imageDir"`
	AvatarBase64     string        `json:"avatarBase64"`
	DiscoveryPort    int           `json:"discoveryPort"`
	ControlPort      int           `json:"controlPort"`
	TransferPort     int           `json:"transferPort"`
	DirectReceive    bool          `json:"directReceive"`
	DisableBroadcast bool          `json:"disableBroadcast"`
	Groups           []groupRecord `json:"groups"`
}

type peerJSON struct {
	ID            string `json:"id"`
	Name          string `json:"name"`
	Group         string `json:"group"`
	Sign          string `json:"sign"`
	Address       string `json:"address"`
	Version       string `json:"version"`
	Gender        string `json:"gender"`
	Company       string `json:"company"`
	Department    string `json:"department"`
	Phone         string `json:"phone"`
	Mobile        string `json:"mobile"`
	Email         string `json:"email"`
	Status        uint32 `json:"status"`
	Online        bool   `json:"online"`
	GoIM          bool   `json:"goim"`
	Nudge         bool   `json:"nudge"`
	DirectReceive bool   `json:"directReceive"`
}

type groupMember struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

type groupRecord struct {
	ID      string        `json:"id"`
	Name    string        `json:"name"`
	Owner   string        `json:"owner"`
	Members []groupMember `json:"members"`
}

func peerToJSON(p neiwangtong.Peer) peerJSON {
	return peerJSON{
		ID: p.ID, Name: p.Name, Group: p.Group, Sign: p.Sign,
		Address: p.Address, Version: p.Version, Gender: p.Gender,
		Company: p.Company, Department: p.Department, Phone: p.Phone,
		Mobile: p.Mobile, Email: p.Email, Status: p.Status, Online: p.Online,
		GoIM: p.GoIM, Nudge: p.NudgeSupported, DirectReceive: p.DirectReceive,
	}
}

var (
	current     atomic.Pointer[neiwangtong.Service]
	stateMu     sync.Mutex
	downloadDir atomic.Value // string
	imageDir    atomic.Value // string
	selfAvatar  atomic.Value // []byte
	messageSeq  atomic.Uint32

	eventsMu sync.Mutex
	events   []string

	avatarMu sync.Mutex
	avatars  = map[string][]byte{}

	acceptedMu     sync.Mutex
	accepted       = map[string]bool{}
	downloads      = map[string]bool{}
	groupFilesSeen = map[string]bool{}
	downloadMu     sync.Mutex
	reserved       = map[string]bool{}

	progressMu   sync.Mutex
	progressLast = map[uint64]time.Time{}

	selfWireID atomic.Value // string
	selfName   atomic.Value // string

	groupsMu sync.Mutex
	groups   = map[string]*groupRecord{}

	peersMu sync.Mutex
	peers   = map[string]string{}
)

func init() {
	downloadDir.Store("")
	imageDir.Store("")
	selfAvatar.Store([]byte(nil))
	selfWireID.Store("")
	selfName.Store("")
	seed := uint32(time.Now().UnixNano())
	var b [4]byte
	if _, err := rand.Read(b[:]); err == nil {
		seed = binary.BigEndian.Uint32(b[:])
	}
	messageSeq.Store(seed & 0x3fffffff)
	if messageSeq.Load() == 0 {
		messageSeq.Store(1)
	}
}

func nextID() uint64 {
	for {
		v := uint64(messageSeq.Add(1)) & 0x7fffffff
		if v != 0 {
			return v | 0x10000000
		}
	}
}

func emit(v any) {
	b, err := json.Marshal(v)
	if err != nil {
		return
	}
	eventsMu.Lock()
	events = append(events, string(b))
	if len(events) > 4000 {
		events = events[len(events)-4000:]
	}
	eventsMu.Unlock()
}

func emitError(message string) {
	emit(map[string]any{"type": "error", "message": message})
}

func loadAvatar(base64Text string) []byte {
	base64Text = strings.TrimSpace(base64Text)
	if base64Text == "" {
		return nil
	}
	if i := strings.IndexByte(base64Text, ','); i >= 0 && strings.HasPrefix(base64Text, "data:") {
		base64Text = base64Text[i+1:]
	}
	b, err := base64.StdEncoding.DecodeString(base64Text)
	if err != nil {
		return nil
	}
	return b
}

func sameGroupMembers(a, b []groupMember) bool {
	if len(a) != len(b) {
		return false
	}
	for i := range a {
		if a[i] != b[i] {
			return false
		}
	}
	return true
}

func normalizeGroupMembers(members []groupMember) []groupMember {
	out := make([]groupMember, 0, len(members))
	seen := make(map[string]bool, len(members))
	for _, member := range members {
		id := strings.ToLower(strings.TrimSpace(member.ID))
		if id == "" || seen[id] {
			continue
		}
		seen[id] = true
		out = append(out, groupMember{ID: id, Name: strings.TrimSpace(member.Name)})
	}
	return out
}

func emitGroupRecord(record groupRecord) {
	members := make([]groupMember, len(record.Members))
	copy(members, record.Members)
	emit(map[string]any{
		"type": "group", "id": record.ID, "name": record.Name,
		"owner": record.Owner, "members": members,
	})
}

func saveGroupRecord(id, name, owner string, members []groupMember, replaceMembers bool) {
	id = strings.ToLower(strings.TrimSpace(id))
	if id == "" {
		return
	}
	name = strings.TrimSpace(name)
	owner = strings.ToLower(strings.TrimSpace(owner))
	normalized := normalizeGroupMembers(members)
	groupsMu.Lock()
	record, exists := groups[id]
	if record == nil {
		record = &groupRecord{ID: id}
		groups[id] = record
	}
	changed := !exists
	if name != "" && record.Name != name {
		record.Name = name
		changed = true
	}
	if owner != "" && record.Owner != owner {
		record.Owner = owner
		changed = true
	}
	if members != nil || replaceMembers {
		if !sameGroupMembers(record.Members, normalized) {
			record.Members = normalized
			changed = true
		}
	}
	snapshot := *record
	snapshot.Members = append([]groupMember(nil), record.Members...)
	groupsMu.Unlock()
	if changed {
		emitGroupRecord(snapshot)
	}
}

func removeGroupRecord(id string) {
	id = strings.ToLower(strings.TrimSpace(id))
	if id == "" {
		return
	}
	groupsMu.Lock()
	_, exists := groups[id]
	delete(groups, id)
	groupsMu.Unlock()
	if exists {
		emit(map[string]any{"type": "groupRemoved", "groupID": id})
	}
}

// Start launches the native NWT service from a JSON configuration string.
func Start(configJSON string) error {
	var cfg startConfig
	if err := json.Unmarshal([]byte(configJSON), &cfg); err != nil {
		return fmt.Errorf("invalid configuration: %w", err)
	}
	cfg.Name = strings.TrimSpace(cfg.Name)
	if cfg.Name == "" {
		cfg.Name = "Android"
	}
	selfName.Store(cfg.Name)
	_ = Stop()

	var id [16]byte
	if raw, err := hex.DecodeString(strings.TrimSpace(cfg.ID)); err == nil && len(raw) == 16 {
		copy(id[:], raw)
	} else {
		_, _ = rand.Read(id[:])
	}
	selfWireID.Store(hex.EncodeToString(id[:]))
	groupsMu.Lock()
	groups = map[string]*groupRecord{}
	for _, saved := range cfg.Groups {
		groupID := strings.ToLower(strings.TrimSpace(saved.ID))
		if groupID == "" {
			continue
		}
		groups[groupID] = &groupRecord{
			ID:      groupID,
			Name:    strings.TrimSpace(saved.Name),
			Owner:   strings.ToLower(strings.TrimSpace(saved.Owner)),
			Members: normalizeGroupMembers(saved.Members),
		}
	}
	groupsMu.Unlock()

	dir := strings.TrimSpace(cfg.DownloadDir)
	if dir == "" {
		dir = os.TempDir()
	}
	_ = os.MkdirAll(dir, 0o755)
	downloadDir.Store(dir)

	imgDir := strings.TrimSpace(cfg.ImageDir)
	if imgDir == "" {
		imgDir = filepath.Join(os.TempDir(), "nwt-images")
	}
	_ = os.MkdirAll(imgDir, 0o755)
	imageDir.Store(imgDir)

	avatar := loadAvatar(cfg.AvatarBase64)
	selfAvatar.Store(avatar)
	// Drop display names from the previous run: a file received before the
	// first peer/group update falls back to "未命名会话", never to a stale name.
	peersMu.Lock()
	peers = map[string]string{}
	peersMu.Unlock()

	profile := neiwangtong.Peer{
		Name: cfg.Name, Group: cfg.Group, Sign: cfg.Sign, Gender: cfg.Gender,
		Company: cfg.Company, Department: cfg.Department, Phone: cfg.Phone,
		Mobile: cfg.Mobile, Email: cfg.Email, Status: uint32(cfg.Status),
		DirectReceive: cfg.DirectReceive,
	}
	if cfg.Status == -1 {
		profile.Status = neiwangtong.StatusInvisible
	}

	svc, err := neiwangtong.Start(neiwangtong.Config{
		ID:               id,
		Name:             cfg.Name,
		Group:            cfg.Group,
		Sign:             cfg.Sign,
		Profile:          profile,
		DiscoveryPort:    cfg.DiscoveryPort,
		ControlPort:      cfg.ControlPort,
		TransferPort:     cfg.TransferPort,
		EnableFolders:    false,
		AvatarPNG:        avatar,
		DisableBroadcast: cfg.DisableBroadcast,
		CanServeGroupFile: func(peerID, groupID string) bool {
			groupID = strings.ToLower(strings.TrimSpace(groupID))
			groupsMu.Lock()
			record := groups[groupID]
			allowed := false
			if record != nil {
				for _, member := range record.Members {
					if strings.EqualFold(member.ID, peerID) {
						allowed = true
						break
					}
				}
			}
			groupsMu.Unlock()
			return allowed
		},
		Callbacks: neiwangtong.Callbacks{
			Peer: func(p neiwangtong.Peer) {
				if name := strings.TrimSpace(p.Name); name != "" {
					peersMu.Lock()
					peers[strings.ToLower(strings.TrimSpace(p.ID))] = name
					peersMu.Unlock()
				}
				emit(map[string]any{"type": "peer", "peer": peerToJSON(p)})
			},
			Message: func(peerID string, message neiwangtong.DirectMessage) error {
				base := map[string]any{
					"type": "message", "peerID": peerID,
					"packetID": message.PacketID, "id": message.ID,
					"offline": !message.OfflineAt.IsZero(),
				}
				if !message.OfflineAt.IsZero() {
					base["offlineAt"] = message.OfflineAt.UnixMilli()
				}
				if message.IsReadReceipt {
					base["kind"] = "receipt"
					emit(base)
					return nil
				}
				if message.RecallID != "" {
					base["kind"] = "recall"
					base["recallID"] = message.RecallID
					emit(base)
					return nil
				}
				if message.HideRecord {
					base["kind"] = "unsupported"
					emit(base)
					return nil
				}
				client := current.Load()
				emitted := false
				for index := 0; index < len(message.Parts); {
					part := message.Parts[index]
					if part.Image != nil {
						ref := *part.Image
						ev := copyEvent(base)
						ev["kind"] = "image"
						ev["index"] = index
						ev["selector"] = ref.Selector
						ev["digest"] = hex.EncodeToString(ref.Digest[:])
						emit(ev)
						emitted = true
						if client != nil {
							go fetchIncomingImage(client, peerID, ref, message.PacketID, index, message.ID)
						}
						index++
						continue
					}
					if part.File != nil {
						index++
						continue
					}
					start := index
					var textBuilder strings.Builder
					for index < len(message.Parts) && message.Parts[index].Image == nil && message.Parts[index].File == nil {
						textBuilder.WriteString(message.Parts[index].Text)
						index++
					}
					text := textBuilder.String()
					if text != "" {
						ev := copyEvent(base)
						ev["kind"] = "text"
						ev["index"] = start
						ev["text"] = text
						emit(ev)
						emitted = true
					}
				}
				if !emitted && len(message.Parts) == 0 {
					base["kind"] = "unsupported"
					emit(base)
				}
				return nil
			},
			MessageReceipt: func(peerID string, packetID uint64) {
				emit(map[string]any{"type": "receipt", "peerID": peerID, "packetID": packetID})
			},
			TextAcknowledged: func(peerID string, packetID uint64) {
				emit(map[string]any{"type": "ack", "peerID": peerID, "packetID": packetID})
			},
			FlashScreen: func(peerID string, flashType uint32) {
				emit(map[string]any{"type": "nudge", "peerID": peerID, "flashType": flashType})
			},
			Files: func(peerID string, offer neiwangtong.XMLSendFile) {
				acceptKey := fmt.Sprintf("%s|%d", peerID, offer.TaskID)
				acceptedMu.Lock()
				if accepted[acceptKey] {
					acceptedMu.Unlock()
					return
				}
				accepted[acceptKey] = true
				acceptedMu.Unlock()
				emit(map[string]any{
					"type": "fileOffer", "peerID": peerID,
					"taskID": offer.TaskID, "fileID": offer.FileID,
					"name": offer.Name, "size": offer.Size,
				})
			},
			FileCancelled: func(peerID string, taskID uint64) {
				emit(map[string]any{"type": "fileCancelled", "peerID": peerID, "taskID": taskID})
			},
			FileProgress: func(peerID string, taskID uint64, done, total int64, complete bool, err error) {
				if !complete {
					progressMu.Lock()
					last := progressLast[taskID]
					if time.Since(last) < 150*time.Millisecond {
						progressMu.Unlock()
						return
					}
					progressLast[taskID] = time.Now()
					progressMu.Unlock()
				}
				ev := map[string]any{
					"type": "fileProgress", "peerID": peerID, "taskID": taskID,
					"done": done, "total": total, "complete": complete,
				}
				if err != nil {
					ev["error"] = err.Error()
				}
				emit(ev)
			},
			AvatarUpdated: func(peerID string, revision uint64, png []byte) {
				avatarMu.Lock()
				avatars[peerID] = append([]byte(nil), png...)
				avatarMu.Unlock()
				emit(map[string]any{"type": "avatar", "peerID": peerID, "revision": revision})
			},
			GroupInvite: func(peerID string, info neiwangtong.GroupInviteInfo) {
				if !strings.EqualFold(info.OwnerID, peerID) {
					return
				}
				saveGroupRecord(info.ID, info.Name, info.OwnerID, nil, false)
				svc := current.Load()
				name, _ := selfName.Load().(string)
				if svc != nil {
					go func() {
						_ = svc.SendGroupInviteReply(peerID, info.ID, name, neiwangtong.GroupInviteAccept)
						_ = svc.SendGroupQuery(peerID, neiwangtong.CmdGroupReqUser, info.ID)
					}()
				}
			},
			GroupInviteReply: func(peerID string, reply neiwangtong.GroupInviteReply) {},
			GroupQuery: func(peerID string, kind uint32, groupID string) {
				svc := current.Load()
				if svc == nil {
					return
				}
				groupsMu.Lock()
				_, known := groups[groupID]
				groupsMu.Unlock()
				if known {
					return
				}
				replyKind := neiwangtong.CmdGroupReqUserRsp
				if kind == neiwangtong.CmdGroupReqInfo {
					replyKind = neiwangtong.CmdGroupReqInfoRsp
				}
				go func() {
					_ = svc.SendGroupQueryReply(peerID, neiwangtong.GroupQueryReply{
						Kind: replyKind, Ret: neiwangtong.GroupQueryNotFound, GroupID: groupID,
					})
				}()
			},
			GroupQueryReply: func(peerID string, reply neiwangtong.GroupQueryReply) {
				if reply.Ret == neiwangtong.GroupQueryNotFound || reply.Ret == neiwangtong.GroupQueryNotMember {
					removeGroupRecord(reply.GroupID)
					return
				}
				if reply.Roster != nil {
					if !strings.EqualFold(reply.Roster.OwnerID, peerID) {
						return
					}
					members := make([]groupMember, 0, len(reply.Roster.Members))
					for _, member := range reply.Roster.Members {
						members = append(members, groupMember{ID: member.ID, Name: member.Name})
					}
					saveGroupRecord(reply.Roster.ID, reply.Roster.Name, reply.Roster.OwnerID, members, true)
				} else if reply.Ret == neiwangtong.GroupQueryOK && reply.Info != nil {
					if !strings.EqualFold(reply.Info.OwnerID, peerID) {
						return
					}
					saveGroupRecord(reply.Info.ID, reply.Info.Name, reply.Info.OwnerID, nil, false)
				}
			},
			GroupRoster: func(peerID string, roster neiwangtong.GroupRoster) {
				if !strings.EqualFold(roster.OwnerID, peerID) {
					return
				}
				members := make([]groupMember, 0, len(roster.Members))
				for _, member := range roster.Members {
					members = append(members, groupMember{ID: member.ID, Name: member.Name})
				}
				saveGroupRecord(roster.ID, roster.Name, roster.OwnerID, members, true)
			},
			GroupInfo: func(peerID string, info neiwangtong.GroupInviteInfo) {
				if !strings.EqualFold(info.OwnerID, peerID) {
					return
				}
				saveGroupRecord(info.ID, info.Name, info.OwnerID, nil, false)
			},
			GroupDeparture: func(peerID, groupID string, kind uint32) {
				if kind == neiwangtong.CmdGroupDismiss || kind == neiwangtong.CmdGroupKick {
					removeGroupRecord(groupID)
					return
				}
				if kind != neiwangtong.CmdGroupExit {
					return
				}
				groupID = strings.ToLower(strings.TrimSpace(groupID))
				groupsMu.Lock()
				record := groups[groupID]
				if record == nil {
					groupsMu.Unlock()
					return
				}
				next := make([]groupMember, 0, len(record.Members))
				for _, member := range record.Members {
					if !strings.EqualFold(member.ID, peerID) {
						next = append(next, member)
					}
				}
				record.Members = next
				snapshot := *record
				snapshot.Members = append([]groupMember(nil), next...)
				groupsMu.Unlock()
				emitGroupRecord(snapshot)
			},
			GroupText: func(peerID string, message neiwangtong.GroupMessage) error {
				base := map[string]any{
					"type": "groupMessage", "groupID": message.GroupID, "senderPeerID": peerID,
					"packetID": message.Message.PacketID, "id": message.Message.ID,
					"offline": !message.Message.OfflineAt.IsZero(),
				}
				if !message.Message.OfflineAt.IsZero() {
					base["offlineAt"] = message.Message.OfflineAt.UnixMilli()
				}
				if message.Message.RecallID != "" {
					ev := copyEvent(base)
					ev["kind"] = "recall"
					emit(ev)
					return nil
				}
				emitted := false
				for index := 0; index < len(message.Message.Parts); {
					part := message.Message.Parts[index]
					if part.Image != nil {
						ref := *part.Image
						ev := copyEvent(base)
						ev["kind"] = "image"
						ev["index"] = index
						ev["selector"] = ref.Selector
						ev["digest"] = hex.EncodeToString(ref.Digest[:])
						emit(ev)
						emitted = true
						if client := current.Load(); client != nil {
							go fetchIncomingGroupImage(client, peerID, message.GroupID, ref,
								message.Message.PacketID, index, message.Message.ID)
						}
						index++
						continue
					}
					if part.File != nil {
						ref := *part.File
						if ref.Folder {
							ev := copyEvent(base)
							ev["kind"] = "unsupported"
							ev["index"] = index
							ev["text"] = "[收到群文件夹，暂不支持下载]"
							emit(ev)
							emitted = true
							index++
							continue
						}
						key := fmt.Sprintf("%s|%s|%d|%d|%s",
							strings.ToLower(message.GroupID), strings.ToLower(peerID),
							message.Message.PacketID, index, strings.ToLower(ref.ID))
						acceptedMu.Lock()
						seen := groupFilesSeen[key]
						if !seen {
							groupFilesSeen[key] = true
						}
						acceptedMu.Unlock()
						if seen {
							emitted = true
							index++
							continue
						}
						ev := copyEvent(base)
						ev["kind"] = "file"
						ev["index"] = index
						ev["name"] = ref.Name
						ev["size"] = ref.Size
						ev["fileRef"] = ref.ID
						emit(ev)
						emitted = true
						index++
						continue
					}
					start := index
					var textBuilder strings.Builder
					for index < len(message.Message.Parts) &&
						message.Message.Parts[index].Image == nil && message.Message.Parts[index].File == nil {
						textBuilder.WriteString(message.Message.Parts[index].Text)
						index++
					}
					text := textBuilder.String()
					if text != "" {
						ev := copyEvent(base)
						ev["kind"] = "text"
						ev["index"] = start
						ev["text"] = text
						emit(ev)
						emitted = true
					}
				}
				if !emitted && len(message.Message.Parts) == 0 {
					ev := copyEvent(base)
					ev["kind"] = "unsupported"
					emit(ev)
				}
				return nil
			},
		},
	})
	if err != nil {
		return err
	}
	current.Store(svc)
	emit(map[string]any{"type": "started", "version": Version})
	return nil
}

// DownloadFile downloads an offered single-chat file into the app's staging
// directory. Android exports the completed file to the public Download folder.
func DownloadFile(peerID string, taskID, fileID, size int64, name string) error {
	svc := current.Load()
	if svc == nil {
		return errors.New("服务未启动，无法接收文件")
	}
	peerID = strings.TrimSpace(peerID)
	if peerID == "" || taskID <= 0 || fileID <= 0 || size < 0 {
		return errors.New("内网通文件参数无效")
	}
	displayName := strings.TrimSpace(name)
	if displayName == "" {
		displayName = "file"
	}
	key := fmt.Sprintf("file|%s|%d", strings.ToLower(peerID), taskID)
	acceptedMu.Lock()
	if downloads[key] {
		acceptedMu.Unlock()
		return nil
	}
	downloads[key] = true
	acceptedMu.Unlock()

	conversation := strings.ToLower(peerID)
	dest := reserveDownloadPath(folderName(peerDisplayNames()[conversation]), displayName)
	offer := neiwangtong.XMLSendFile{
		TaskID: uint64(taskID), FileID: uint64(fileID), Size: size, Name: displayName,
	}
	go func() {
		defer func() {
			acceptedMu.Lock()
			delete(downloads, key)
			acceptedMu.Unlock()
			releaseDownloadPath(dest)
		}()
		acceptIncoming(svc, peerID, offer, dest)
	}()
	return nil
}

// DownloadGroupFile requests and downloads a group file reference on demand.
func DownloadGroupFile(groupID, senderPeerID, fileRef, name string, size, packetID, index int64) error {
	svc := current.Load()
	if svc == nil {
		return errors.New("服务未启动，无法接收群文件")
	}
	groupID = strings.ToLower(strings.TrimSpace(groupID))
	senderPeerID = strings.ToLower(strings.TrimSpace(senderPeerID))
	fileRef = strings.ToLower(strings.TrimSpace(fileRef))
	if groupID == "" || senderPeerID == "" || fileRef == "" || size < 0 || packetID <= 0 ||
		index < 0 || uint64(index) > uint64(^uint(0)>>1) {
		return errors.New("内网通群文件参数无效")
	}
	displayName := strings.TrimSpace(name)
	if displayName == "" {
		displayName = "file"
	}
	key := fmt.Sprintf("group|%s|%s|%d|%d|%s",
		groupID, senderPeerID, packetID, index, fileRef)
	acceptedMu.Lock()
	if downloads[key] {
		acceptedMu.Unlock()
		return nil
	}
	downloads[key] = true
	acceptedMu.Unlock()

	ref := neiwangtong.GroupFileRef{
		ID: fileRef, Name: sanitizeFileName(displayName), Size: size,
	}
	conversation := "group:" + groupID
	dest := reserveDownloadPath(folderName(peerDisplayNames()[conversation]), displayName)
	go func() {
		defer func() {
			acceptedMu.Lock()
			delete(downloads, key)
			acceptedMu.Unlock()
			releaseDownloadPath(dest)
		}()
		acceptIncomingGroupFile(svc, senderPeerID, groupID, ref, uint64(packetID), int(index), dest)
	}()
	return nil
}

func acceptIncoming(svc *neiwangtong.Service, peerID string,
	offer neiwangtong.XMLSendFile, dest string) {
	ctx, cancel := context.WithTimeout(context.Background(), 24*time.Hour)
	defer cancel()
	var lastProgress time.Time
	progress := func(done int64) {
		if done != offer.Size && time.Since(lastProgress) < 150*time.Millisecond {
			return
		}
		lastProgress = time.Now()
		emit(map[string]any{
			"type": "fileProgress", "peerID": peerID, "taskID": offer.TaskID,
			"done": done, "total": offer.Size, "complete": false,
		})
	}
	err := svc.AcceptFile(ctx, peerID, offer.TaskID, offer.FileID, offer.Size, dest, progress)
	if err != nil {
		_ = os.Remove(dest)
		emit(map[string]any{
			"type": "fileProgress", "peerID": peerID, "taskID": offer.TaskID,
			"done": int64(0), "total": offer.Size, "complete": true, "error": err.Error(),
		})
		return
	}
	if info, statErr := os.Stat(dest); statErr != nil || info.Size() != offer.Size {
		_ = os.Remove(dest)
		emit(map[string]any{
			"type": "fileProgress", "peerID": peerID, "taskID": offer.TaskID,
			"done": int64(0), "total": offer.Size, "complete": true, "error": "文件大小校验失败",
		})
		return
	}
	emit(map[string]any{
		"type": "fileDone", "peerID": peerID, "taskID": offer.TaskID,
		"name": offer.Name, "size": offer.Size, "path": dest,
	})
}

func emitGroupFileProgress(senderPeerID, groupID string, packetID uint64, index int,
	done, total int64, complete bool, err error) {
	ev := map[string]any{
		"type": "groupFileProgress", "groupID": groupID, "senderPeerID": senderPeerID,
		"packetID": packetID, "index": index, "done": done, "total": total, "complete": complete,
	}
	if err != nil {
		ev["error"] = err.Error()
	}
	emit(ev)
}

func acceptIncomingGroupFile(svc *neiwangtong.Service, senderPeerID, groupID string,
	ref neiwangtong.GroupFileRef, packetID uint64, index int, dest string) {
	emitGroupFileProgress(senderPeerID, groupID, packetID, index, 0, ref.Size, false, nil)
	ctx, cancel := context.WithTimeout(context.Background(), 24*time.Hour)
	defer cancel()
	download, err := svc.RequestGroupFile(ctx, senderPeerID, ref.ID, ref.Size)
	if err != nil {
		emitGroupFileProgress(senderPeerID, groupID, packetID, index, 0, ref.Size, true, err)
		return
	}
	partial := dest + ".part"
	_ = os.Remove(partial)
	var lastProgress time.Time
	progress := func(done, total int64) {
		if done == total || time.Since(lastProgress) >= 150*time.Millisecond {
			lastProgress = time.Now()
			emitGroupFileProgress(senderPeerID, groupID, packetID, index, done, total, false, nil)
		}
	}
	if err := download.Resume(ctx, partial, progress); err != nil {
		_ = os.Remove(partial)
		emitGroupFileProgress(senderPeerID, groupID, packetID, index, 0, ref.Size, true, err)
		return
	}
	info, err := os.Stat(partial)
	if err != nil || info.Size() != ref.Size {
		_ = os.Remove(partial)
		emitGroupFileProgress(senderPeerID, groupID, packetID, index, 0, ref.Size, true,
			errors.New("群文件大小校验失败"))
		return
	}
	if err := os.Rename(partial, dest); err != nil {
		_ = os.Remove(partial)
		emitGroupFileProgress(senderPeerID, groupID, packetID, index, 0, ref.Size, true, err)
		return
	}
	emit(map[string]any{
		"type": "groupFileDone", "groupID": groupID, "senderPeerID": senderPeerID,
		"packetID": packetID, "index": index, "name": ref.Name,
		"size": ref.Size, "path": dest,
	})
}

func releaseDownloadPath(path string) {
	if path == "" {
		return
	}
	downloadMu.Lock()
	delete(reserved, path)
	downloadMu.Unlock()
}

func sanitizeFileName(name string) string {
	// The sender's file name may be a whole Windows path. Both slash styles
	// are separators on Android/Linux, so take the last segment first and
	// only then sanitize the characters inside it.
	name = strings.ReplaceAll(name, "\\", "/")
	name = path.Base(name)
	if name == "" || name == "." || name == "/" {
		name = "received_file"
	}
	var b strings.Builder
	for _, r := range name {
		switch r {
		case '<', '>', ':', '"', '/', '\\', '|', '?', '*':
			b.WriteRune('_')
		default:
			if r >= 32 && r != 127 {
				b.WriteRune(r)
			}
		}
	}
	out := strings.TrimSpace(b.String())
	if out == "" || out == "." || out == ".." {
		out = "received_file"
	}
	// Trim by runes, not bytes, so a long Chinese name is never cut in the
	// middle of a UTF-8 sequence.
	runes := []rune(out)
	if len(runes) > 180 {
		ext := filepath.Ext(out)
		if len([]rune(ext)) > 20 {
			ext = ""
		}
		keep := 180 - len([]rune(ext))
		out = string(runes[:keep]) + ext
	}
	return out
}

// baseFileName is the file-name part of a sender-side name or path.
// It is what the conversation folder and the public copy of a received file
// should use: the last path segment, with the original extension.
func baseFileName(name string) string {
	return sanitizeFileName(name)
}

// folderName turns a conversation display name into a single safe path
// component. Separators, wildcards and control characters are replaced so a
// remote nickname can never escape the download directory.
func folderName(name string) string {
	name = strings.TrimSpace(name)
	var b strings.Builder
	for _, r := range name {
		switch r {
		case '\\', '/', ':', '*', '?', '"', '<', '>', '|':
			b.WriteRune('_')
		default:
			if r >= 32 && r != 127 {
				b.WriteRune(r)
			}
		}
	}
	out := strings.TrimRight(strings.TrimSpace(b.String()), ". ")
	if out == "" || out == "." || out == ".." {
		return "未命名会话"
	}
	runes := []rune(out)
	if len(runes) > 64 {
		out = string(runes[:64])
	}
	return out
}

// reserveDownloadPath reserves a unique destination next to the download root
// inside the conversation folder, keeping the sender's file name and extension.
func reserveDownloadPath(folder, name string) string {
	root, _ := downloadDir.Load().(string)
	if root == "" {
		root = os.TempDir()
	}
	_ = os.MkdirAll(root, 0o755)
	base := sanitizeFileName(name)
	ext := filepath.Ext(base)
	stem := strings.TrimSuffix(base, ext)
	if ext == "" {
		stem = base
	}
	downloadMu.Lock()
	defer downloadMu.Unlock()
	if folder == "" {
		folder = "未命名会话"
	}
	dir := filepath.Join(root, folder)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		dir = root
	}
	for i := 0; i < 10000; i++ {
		candidate := filepath.Join(dir, base)
		if i > 0 {
			candidate = filepath.Join(dir, fmt.Sprintf("%s (%d)%s", stem, i, ext))
		}
		if reserved[candidate] {
			continue
		}
		if _, err := os.Stat(candidate); err == nil {
			continue
		}
		reserved[candidate] = true
		return candidate
	}
	candidate := filepath.Join(dir, fmt.Sprintf("%d_%s", time.Now().UnixNano(), base))
	reserved[candidate] = true
	return candidate
}

// peerDisplayNames returns a snapshot of known conversation display names.
// The Go layer never overwrites a stored name with an empty string.
func peerDisplayNames() map[string]string {
	names := map[string]string{}
	groupsMu.Lock()
	for id, record := range groups {
		if record != nil && strings.TrimSpace(record.Name) != "" {
			names["group:"+id] = strings.TrimSpace(record.Name)
		}
	}
	groupsMu.Unlock()
	peersMu.Lock()
	for id, name := range peers {
		if strings.TrimSpace(name) != "" {
			names[id] = strings.TrimSpace(name)
		}
	}
	peersMu.Unlock()
	return names
}

func copyEvent(base map[string]any) map[string]any {
	out := make(map[string]any, len(base)+4)
	for key, value := range base {
		out[key] = value
	}
	return out
}

func imageExtForMime(mime string) string {
	switch mime {
	case "image/png":
		return ".png"
	case "image/jpeg":
		return ".jpg"
	case "image/gif":
		return ".gif"
	default:
		return ""
	}
}

func fetchIncomingImage(svc *neiwangtong.Service, peerID string, ref neiwangtong.ChatImageRef, packetID uint64, index int, messageID string) {
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	data, err := svc.FetchChatImage(ctx, peerID, ref)
	if err != nil {
		emit(map[string]any{
			"type": "imageFailed", "peerID": peerID, "packetID": packetID,
			"index": index, "id": messageID, "error": err.Error(),
		})
		return
	}
	mime := http.DetectContentType(data)
	ext := imageExtForMime(mime)
	if ext == "" {
		emit(map[string]any{
			"type": "imageFailed", "peerID": peerID, "packetID": packetID,
			"index": index, "id": messageID, "error": "不支持的图片格式",
		})
		return
	}
	dir, _ := imageDir.Load().(string)
	if dir == "" {
		dir = filepath.Join(os.TempDir(), "nwt-images")
	}
	_ = os.MkdirAll(dir, 0o755)
	dest := filepath.Join(dir, fmt.Sprintf("%d_%x%s", ref.Selector, ref.Digest, ext))
	tmp := dest + ".part"
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		emit(map[string]any{
			"type": "imageFailed", "peerID": peerID, "packetID": packetID,
			"index": index, "id": messageID, "error": err.Error(),
		})
		return
	}
	if err := os.Rename(tmp, dest); err != nil {
		_ = os.Remove(tmp)
		emit(map[string]any{
			"type": "imageFailed", "peerID": peerID, "packetID": packetID,
			"index": index, "id": messageID, "error": err.Error(),
		})
		return
	}
	emit(map[string]any{
		"type": "imageReady", "peerID": peerID, "packetID": packetID,
		"index": index, "id": messageID, "path": dest, "mime": mime, "size": len(data),
	})
}

func fetchIncomingGroupImage(svc *neiwangtong.Service, senderPeerID, groupID string, ref neiwangtong.ChatImageRef,
	packetID uint64, index int, messageID string) {
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	data, err := svc.FetchChatImage(ctx, senderPeerID, ref)
	if err != nil {
		emit(map[string]any{
			"type": "groupImageFailed", "groupID": groupID, "senderPeerID": senderPeerID,
			"packetID": packetID, "index": index, "id": messageID, "error": err.Error(),
		})
		return
	}
	mime := http.DetectContentType(data)
	ext := imageExtForMime(mime)
	if ext == "" {
		emit(map[string]any{
			"type": "groupImageFailed", "groupID": groupID, "senderPeerID": senderPeerID,
			"packetID": packetID, "index": index, "id": messageID, "error": "不支持的图片格式",
		})
		return
	}
	dir, _ := imageDir.Load().(string)
	if dir == "" {
		dir = filepath.Join(os.TempDir(), "nwt-images")
	}
	_ = os.MkdirAll(dir, 0o755)
	dest := filepath.Join(dir, fmt.Sprintf("group_%d_%x%s", ref.Selector, ref.Digest, ext))
	tmp := dest + ".part"
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		emit(map[string]any{
			"type": "groupImageFailed", "groupID": groupID, "senderPeerID": senderPeerID,
			"packetID": packetID, "index": index, "id": messageID, "error": err.Error(),
		})
		return
	}
	if err := os.Rename(tmp, dest); err != nil {
		_ = os.Remove(tmp)
		emit(map[string]any{
			"type": "groupImageFailed", "groupID": groupID, "senderPeerID": senderPeerID,
			"packetID": packetID, "index": index, "id": messageID, "error": err.Error(),
		})
		return
	}
	emit(map[string]any{
		"type": "groupImageReady", "groupID": groupID, "senderPeerID": senderPeerID,
		"packetID": packetID, "index": index, "id": messageID,
		"path": dest, "mime": mime, "size": len(data),
	})
}

func inspectOutgoingImage(path string) (int64, [16]byte, error) {
	var digest [16]byte
	file, err := os.Open(path)
	if err != nil {
		return 0, digest, fmt.Errorf("无法读取图片: %w", err)
	}
	defer file.Close()
	info, err := file.Stat()
	if err != nil {
		return 0, digest, err
	}
	size := info.Size()
	if size <= 0 {
		return 0, digest, errors.New("图片为空")
	}
	if size > neiwangtong.MaxChatImageBytes {
		return 0, digest, errors.New("图片超过 24MB，请作为文件发送")
	}
	config, format, err := image.DecodeConfig(file)
	if err != nil {
		return 0, digest, errors.New("仅支持 PNG、JPEG、GIF 图片")
	}
	if format != "png" && format != "jpeg" && format != "gif" {
		return 0, digest, errors.New("仅支持 PNG、JPEG、GIF 图片")
	}
	if config.Width < 1 || config.Height < 1 || config.Width > 8192 || config.Height > 8192 {
		return 0, digest, errors.New("图片尺寸超出内网通限制（最大 8192×8192）")
	}
	maxPixels := int64(16_000_000)
	if format == "gif" {
		maxPixels = 8_000_000
	}
	if int64(config.Width)*int64(config.Height) > maxPixels {
		return 0, digest, errors.New("图片像素过大，请压缩后再发送")
	}
	if _, err := file.Seek(0, io.SeekStart); err != nil {
		return 0, digest, err
	}
	hash := md5.New()
	written, err := io.Copy(hash, io.LimitReader(file, size+1))
	if err != nil {
		return 0, digest, fmt.Errorf("读取图片失败: %w", err)
	}
	if written != size {
		return 0, digest, errors.New("图片读取不完整")
	}
	copy(digest[:], hash.Sum(nil))
	return size, digest, nil
}

// SendImage sends a native inline chat image (PNG/JPEG/GIF up to 24 MiB) and
// returns a JSON object containing packetID, taskID and fileID as strings.
func SendImage(peerID, path string) (string, error) {
	svc := current.Load()
	if svc == nil {
		return "", errors.New("服务未启动")
	}
	if strings.TrimSpace(peerID) == "" {
		return "", errors.New("联系人不存在")
	}
	size, digest, err := inspectOutgoingImage(path)
	if err != nil {
		return "", err
	}
	var idBytes [16]byte
	if _, err := rand.Read(idBytes[:]); err != nil {
		return "", err
	}
	messageID := hex.EncodeToString(idBytes[:])
	packetID := nextID()
	taskID := nextID()
	fileID := nextID()
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	if err := svc.SendChatImage(ctx, peerID, packetID, messageID, taskID, fileID, size, digest, path); err != nil &&
		!errors.Is(err, neiwangtong.ErrDeliveryUncertain) {
		return "", err
	}
	result, _ := json.Marshal(map[string]any{
		"packetID": fmt.Sprintf("%d", packetID),
		"taskID":   fmt.Sprintf("%d", taskID),
		"fileID":   fmt.Sprintf("%d", fileID),
		"id":       messageID,
		"size":     size,
	})
	return string(result), nil
}

func groupSendMemberIDs(groupID string) ([]string, error) {
	groupID = strings.ToLower(strings.TrimSpace(groupID))
	if groupID == "" {
		return nil, errors.New("群聊不存在")
	}
	groupsMu.Lock()
	record := groups[groupID]
	var members []groupMember
	if record != nil {
		members = append(members, record.Members...)
	}
	groupsMu.Unlock()
	if len(members) == 0 {
		return nil, errors.New("群成员信息尚未同步，请等待群主重发群资料")
	}
	self, _ := selfWireID.Load().(string)
	self = strings.ToLower(self)
	out := make([]string, 0, len(members))
	seen := make(map[string]bool, len(members))
	for _, member := range members {
		memberID := strings.ToLower(strings.TrimSpace(member.ID))
		if memberID == "" || memberID == self || seen[memberID] {
			continue
		}
		seen[memberID] = true
		out = append(out, memberID)
	}
	if len(out) == 0 {
		return nil, errors.New("群内没有其他可发送成员")
	}
	return out, nil
}

// SendGroupImage sends one native inline image to every other group member.
func SendGroupImage(groupID, path string) (string, error) {
	svc := current.Load()
	if svc == nil {
		return "", errors.New("服务未启动")
	}
	groupID = strings.ToLower(strings.TrimSpace(groupID))
	members, err := groupSendMemberIDs(groupID)
	if err != nil {
		return "", err
	}
	size, digest, err := inspectOutgoingImage(path)
	if err != nil {
		return "", err
	}
	var idBytes [16]byte
	if _, err := rand.Read(idBytes[:]); err != nil {
		return "", err
	}
	messageID := hex.EncodeToString(idBytes[:])
	packetID := nextID()
	sent := 0
	var firstErr error
	for _, memberID := range members {
		taskID := nextID()
		fileID := nextID()
		err := svc.SendGroupImage(memberID, groupID, packetID, messageID, taskID, fileID, size, digest, path)
		if err != nil && !errors.Is(err, neiwangtong.ErrDeliveryUncertain) {
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		sent++
	}
	if sent == 0 {
		if firstErr != nil {
			return "", firstErr
		}
		return "", errors.New("群图片发送失败")
	}
	result, _ := json.Marshal(map[string]any{
		"packetID": fmt.Sprintf("%d", packetID),
		"id":       messageID,
		"size":     size,
	})
	return string(result), nil
}

// SendGroupFile sends a native group file attachment to every other member.
func SendGroupFile(groupID, path, displayName string) (string, error) {
	svc := current.Load()
	if svc == nil {
		return "", errors.New("服务未启动")
	}
	groupID = strings.ToLower(strings.TrimSpace(groupID))
	members, err := groupSendMemberIDs(groupID)
	if err != nil {
		return "", err
	}
	info, err := os.Stat(path)
	if err != nil {
		return "", fmt.Errorf("无法读取文件: %w", err)
	}
	if !info.Mode().IsRegular() {
		return "", errors.New("只能发送普通文件")
	}
	if info.Size() <= 0 {
		return "", errors.New("内网通不支持发送空文件")
	}
	name := strings.TrimSpace(displayName)
	if name == "" {
		name = filepath.Base(path)
	}
	name = sanitizeFileName(name)
	if len(name) > 255 {
		ext := filepath.Ext(name)
		if len(ext) > 20 {
			ext = ""
		}
		name = strings.TrimSuffix(name, ext)
		if len(name) > 255-len(ext) {
			name = name[:255-len(ext)]
		}
		name += ext
	}
	var refBytes [16]byte
	if _, err := rand.Read(refBytes[:]); err != nil {
		return "", err
	}
	var msgBytes [16]byte
	if _, err := rand.Read(msgBytes[:]); err != nil {
		return "", err
	}
	ref := neiwangtong.GroupFileRef{
		ID: hex.EncodeToString(refBytes[:]), Name: name, Size: info.Size(),
	}
	messageID := hex.EncodeToString(msgBytes[:])
	packetID := nextID()
	sent := 0
	var firstErr error
	for _, memberID := range members {
		taskID := nextID()
		fileID := nextID()
		err := svc.SendGroupFile(memberID, groupID, packetID, messageID, ref, taskID, fileID, path)
		if err != nil && !errors.Is(err, neiwangtong.ErrDeliveryUncertain) {
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		sent++
	}
	if sent == 0 {
		if firstErr != nil {
			return "", firstErr
		}
		return "", errors.New("群文件发送失败")
	}
	result, _ := json.Marshal(map[string]any{
		"packetID": fmt.Sprintf("%d", packetID),
		"id":       messageID,
		"size":     info.Size(),
	})
	return string(result), nil
}

// Stop closes the native NWT service and releases its ports.
func Stop() error {
	svc := current.Swap(nil)
	if svc == nil {
		return nil
	}
	return svc.Close()
}

// PollEvents returns and clears all pending events as a JSON array string.
func PollEvents() string {
	eventsMu.Lock()
	out := events
	events = nil
	eventsMu.Unlock()
	if len(out) == 0 {
		return "[]"
	}
	return "[" + strings.Join(out, ",") + "]"
}

// IsRunning reports whether the native service is active.
func IsRunning() bool {
	return current.Load() != nil
}

// SendText sends a direct text message and returns its packet id.
func SendText(peerID, text string) (string, error) {
	svc := current.Load()
	if svc == nil {
		return "", errors.New("服务未启动")
	}
	if strings.TrimSpace(peerID) == "" {
		return "", errors.New("联系人不存在")
	}
	if text == "" {
		return "", errors.New("消息不能为空")
	}
	packetID := nextID()
	if err := svc.SendTextWithID(peerID, packetID, text); err != nil {
		return "", err
	}
	return fmt.Sprintf("%d", packetID), nil
}

// SendGroupText sends one native group chat message to every other member.
func SendGroupText(groupID, text string) (string, error) {
	svc := current.Load()
	if svc == nil {
		return "", errors.New("服务未启动")
	}
	groupID = strings.ToLower(strings.TrimSpace(groupID))
	if groupID == "" {
		return "", errors.New("群聊不存在")
	}
	if text == "" {
		return "", errors.New("消息不能为空")
	}
	groupsMu.Lock()
	record := groups[groupID]
	var members []groupMember
	if record != nil {
		members = append(members, record.Members...)
	}
	groupsMu.Unlock()
	if len(members) == 0 {
		return "", errors.New("群成员信息尚未同步，请等待群主重发群资料")
	}
	self, _ := selfWireID.Load().(string)
	var idBytes [16]byte
	if _, err := rand.Read(idBytes[:]); err != nil {
		return "", err
	}
	messageID := hex.EncodeToString(idBytes[:])
	packetID := nextID()
	sent := 0
	var firstErr error
	for _, member := range members {
		memberID := strings.ToLower(strings.TrimSpace(member.ID))
		if memberID == "" || memberID == strings.ToLower(self) {
			continue
		}
		if err := svc.SendGroupText(memberID, groupID, packetID, messageID, text); err != nil {
			if firstErr == nil {
				firstErr = err
			}
			continue
		}
		sent++
	}
	if sent == 0 {
		if firstErr != nil {
			return "", firstErr
		}
		return "", errors.New("群内没有其他可发送成员")
	}
	return fmt.Sprintf("%d", packetID), nil
}

// SendFile sends a file offer. The file at path must stay readable until the
// peer finishes downloading it.
func SendFile(peerID, path, displayName string) (string, error) {
	svc := current.Load()
	if svc == nil {
		return "", errors.New("服务未启动")
	}
	info, err := os.Stat(path)
	if err != nil {
		return "", fmt.Errorf("无法读取文件: %w", err)
	}
	if !info.Mode().IsRegular() {
		return "", errors.New("只能发送普通文件")
	}
	if info.Size() <= 0 {
		return "", errors.New("内网通不支持发送空文件")
	}
	name := strings.TrimSpace(displayName)
	if name == "" {
		name = filepath.Base(path)
	}
	taskID := nextID()
	if err := svc.SendFileOffer(peerID, taskID, name, info.Size(), info.ModTime().Unix(), path); err != nil {
		return "", err
	}
	return fmt.Sprintf("%d", taskID), nil
}

// SendNudge sends a window shake / nudge.
func SendNudge(peerID string) error {
	svc := current.Load()
	if svc == nil {
		return errors.New("服务未启动")
	}
	return svc.SendFlashScreen(peerID)
}

// FetchAvatar asks a peer for its current avatar.
func FetchAvatar(peerID string) error {
	svc := current.Load()
	if svc == nil {
		return errors.New("服务未启动")
	}
	return svc.FetchAvatar(peerID)
}

// Avatar returns a peer avatar as base64, or an empty string if not cached.
func Avatar(peerID string) string {
	avatarMu.Lock()
	png := avatars[peerID]
	avatarMu.Unlock()
	if len(png) == 0 {
		return ""
	}
	return base64.StdEncoding.EncodeToString(png)
}

// UpdateProfile updates nickname, department, signature, status and avatar.
func UpdateProfile(configJSON string) error {
	svc := current.Load()
	if svc == nil {
		return errors.New("服务未启动")
	}
	var cfg startConfig
	if err := json.Unmarshal([]byte(configJSON), &cfg); err != nil {
		return err
	}
	avatar := loadAvatar(cfg.AvatarBase64)
	if avatar == nil {
		avatar, _ = selfAvatar.Load().([]byte)
	} else {
		selfAvatar.Store(avatar)
	}
	p := neiwangtong.Peer{
		Name: strings.TrimSpace(cfg.Name), Group: cfg.Group, Sign: cfg.Sign,
		Gender: cfg.Gender, Company: cfg.Company, Department: cfg.Department,
		Phone: cfg.Phone, Mobile: cfg.Mobile, Email: cfg.Email,
		Status: uint32(cfg.Status), DirectReceive: cfg.DirectReceive,
	}
	if cfg.Status == -1 {
		p.Status = neiwangtong.StatusInvisible
	}
	if p.Name == "" {
		return errors.New("昵称不能为空")
	}
	svc.UpdateProfile(p, avatar)
	return nil
}

// ProbePeer manually discovers a device by IP or IP:port (discovery port 9011).
func ProbePeer(target string) (string, error) {
	svc := current.Load()
	if svc == nil {
		return "", errors.New("服务未启动")
	}
	target = strings.TrimSpace(target)
	if target == "" {
		return "", errors.New("请输入设备 IP")
	}
	host, portText, err := net.SplitHostPort(target)
	if err != nil {
		host = target
		portText = "9011"
	}
	addr, err := netip.ParseAddr(strings.Trim(host, "[]"))
	if err != nil || !addr.Is4() {
		return "", errors.New("请输入正确的 IPv4 地址")
	}
	var port uint64
	if _, err := fmt.Sscanf(portText, "%d", &port); err != nil || port < 1 || port > 65535 {
		return "", errors.New("端口无效")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	peer, err := svc.ProbePeer(ctx, netip.AddrPortFrom(addr, uint16(port)), 9012, 9013)
	if err != nil {
		return "", err
	}
	j := peerToJSON(peer)
	if name := strings.TrimSpace(peer.Name); name != "" {
		peersMu.Lock()
		peers[strings.ToLower(strings.TrimSpace(peer.ID))] = name
		peersMu.Unlock()
	}
	emit(map[string]any{"type": "peer", "peer": j})
	b, _ := json.Marshal(j)
	return string(b), nil
}

// SetBroadcastEnabled turns LAN discovery announcements on or off.
func SetBroadcastEnabled(enabled bool) {
	if svc := current.Load(); svc != nil {
		svc.SetBroadcastEnabled(enabled)
	}
}

// KickLinkSweep runs the stale-session check now. Call it when the Android
// process comes back from a freeze (onResume, network restored) so peers are
// re-dialled immediately rather than at the next periodic sweep.
func KickLinkSweep() {
	if svc := current.Load(); svc != nil {
		svc.KickLinkSweep()
	}
}

// GenerateID returns a random 32-character hex instance id.
func GenerateID() string {
	var b [16]byte
	_, _ = rand.Read(b[:])
	if b == [16]byte{} {
		b[0] = 1
	}
	return hex.EncodeToString(b[:])
}

// DownloadDir returns the directory used for incoming files.
func DownloadDir() string {
	dir, _ := downloadDir.Load().(string)
	return dir
}
