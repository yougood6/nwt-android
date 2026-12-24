package main

import (
	"context"
	"crypto/md5"
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"flag"
	"fmt"
	"net/netip"
	"os"
	"path/filepath"
	"sync"
	"time"

	"goim/internal/neiwangtong"
)

func main() {
	target := flag.String("target", "10.168.1.110:9011", "Android discovery target")
	name := flag.String("name", "群主测试端", "owner nickname")
	groupName := flag.String("group", "回归测试群", "group name")
	text := flag.String("text", "群聊协议测试：来自群主", "group text to send")
	imagePath := flag.String("image", "", "optional inline group image to send")
	filePath := flag.String("file", "", "optional group file to send")
	rename := flag.String("rename", "", "optional new group name pushed as group info")
	burst := flag.Int("burst", 0, "optional number of extra group messages")
	lateText := flag.String("late", "", "optional group text sent after 14 seconds")
	waitSeconds := flag.Int("wait", 45, "seconds to stay connected")
	flag.Parse()

	var id [16]byte
	if _, err := rand.Read(id[:]); err != nil {
		fmt.Println("ID ERROR:", err)
		os.Exit(1)
	}
	selfID := hex.EncodeToString(id[:])
	var groupBytes [16]byte
	if _, err := rand.Read(groupBytes[:]); err != nil {
		fmt.Println("GROUP ID ERROR:", err)
		os.Exit(1)
	}
	groupID := hex.EncodeToString(groupBytes[:])
	var messageBytes [16]byte
	_, _ = rand.Read(messageBytes[:])
	messageID := hex.EncodeToString(messageBytes[:])

	var mu sync.Mutex
	var memberID, memberName string
	var service *neiwangtong.Service
	textSent := false

	sendGroupText := func() {
		mu.Lock()
		if textSent || service == nil || memberID == "" {
			mu.Unlock()
			return
		}
		textSent = true
		peer := memberID
		mu.Unlock()
		time.Sleep(500 * time.Millisecond)
		err := service.SendGroupText(peer, groupID, 88001, messageID, *text)
		fmt.Println("SEND GROUP TEXT:", err)
		if *imagePath != "" {
			data, readErr := os.ReadFile(*imagePath)
			if readErr != nil {
				fmt.Println("READ GROUP IMAGE:", readErr)
				return
			}
			var imgID [16]byte
			_, _ = rand.Read(imgID[:])
			err = service.SendGroupImage(peer, groupID, 88002, hex.EncodeToString(imgID[:]),
				88003, 88004, int64(len(data)), md5.Sum(data), *imagePath)
			fmt.Println("SEND GROUP IMAGE:", err)
		}
		if *filePath != "" {
			info, statErr := os.Stat(*filePath)
			if statErr != nil {
				fmt.Println("READ GROUP FILE:", statErr)
				return
			}
			var refBytes [16]byte
			_, _ = rand.Read(refBytes[:])
			var fileMsgID [16]byte
			_, _ = rand.Read(fileMsgID[:])
			ref := neiwangtong.GroupFileRef{
				ID: hex.EncodeToString(refBytes[:]), Name: filepath.Base(*filePath), Size: info.Size(),
			}
			err = service.SendGroupFile(peer, groupID, 88005, hex.EncodeToString(fileMsgID[:]),
				ref, 88006, 88007, *filePath)
			fmt.Println("SEND GROUP FILE:", err)
		}
		for i := 0; i < *burst; i++ {
			var extraID [16]byte
			_, _ = rand.Read(extraID[:])
			err = service.SendGroupText(peer, groupID, uint64(88100+i), hex.EncodeToString(extraID[:]),
				fmt.Sprintf("群聊滚动测试消息 %02d", i+1))
			if err != nil {
				fmt.Println("SEND GROUP BURST ERROR:", err)
				break
			}
			time.Sleep(40 * time.Millisecond)
		}
		if *rename != "" {
			roster := neiwangtong.GroupRoster{
				ID: groupID, Name: *rename, OwnerID: selfID,
				InfoVersion: 2, MembersVersion: 1,
				Members: []neiwangtong.GroupMember{
					{ID: selfID, Name: *name},
					{ID: peer, Name: memberName},
				},
			}
			err = service.SendGroupPhoto(peer, roster)
			fmt.Println("SEND GROUP RENAME:", err)
		}
		if *lateText != "" {
			go func() {
				time.Sleep(14 * time.Second)
				var lateID [16]byte
				_, _ = rand.Read(lateID[:])
				err := service.SendGroupText(peer, groupID, 88999, hex.EncodeToString(lateID[:]), *lateText)
				fmt.Println("SEND GROUP LATE TEXT:", err)
			}()
		}
	}

	svc, err := neiwangtong.Start(neiwangtong.Config{
		ID:               id,
		Name:             *name,
		Group:            "Default",
		Profile:          neiwangtong.Peer{Name: *name, Group: "Default", Status: 0},
		DiscoveryPort:    19111,
		ControlPort:      19112,
		TransferPort:     19113,
		DisableBroadcast: true,
		Callbacks: neiwangtong.Callbacks{
			Peer: func(p neiwangtong.Peer) {
				if p.Online {
					fmt.Println("PEER:", p.ID, p.Name, p.Address)
				}
			},
			GroupInviteReply: func(peerID string, reply neiwangtong.GroupInviteReply) {
				fmt.Printf("GROUP INVITE REPLY: peer=%s group=%s action=%d\n", peerID, reply.GroupID, reply.Action)
				mu.Lock()
				memberID = peerID
				mu.Unlock()
				if reply.Action == neiwangtong.GroupInviteAccept && reply.GroupID == groupID {
					mu.Lock()
					peerName := memberName
					mu.Unlock()
					go func() {
						roster := neiwangtong.GroupRoster{
							ID: groupID, Name: *groupName, OwnerID: selfID,
							InfoVersion: 1, MembersVersion: 1,
							Members: []neiwangtong.GroupMember{
								{ID: selfID, Name: *name},
								{ID: peerID, Name: peerName},
							},
						}
						fmt.Println("SEND GROUP ROSTER:", service.SendGroupRoster(peerID, roster))
					}()
				}
			},
			GroupQuery: func(peerID string, kind uint32, requestedGroup string) {
				fmt.Printf("GROUP QUERY: peer=%s kind=%d group=%s\n", peerID, kind, requestedGroup)
				if requestedGroup != groupID {
					return
				}
				mu.Lock()
				peerName := memberName
				memberID = peerID
				mu.Unlock()
				if kind != neiwangtong.CmdGroupReqUser {
					return
				}
				info := neiwangtong.GroupInviteInfo{
					ID: groupID, Name: *groupName, OwnerID: selfID,
					InfoVersion: 1, MembersVersion: 1,
				}
				roster := neiwangtong.GroupRoster{
					ID: groupID, Name: *groupName, OwnerID: selfID,
					InfoVersion: 1, MembersVersion: 1,
					Members: []neiwangtong.GroupMember{
						{ID: selfID, Name: *name},
						{ID: peerID, Name: peerName},
					},
				}
				go func() {
					err := service.SendGroupQueryReply(peerID, neiwangtong.GroupQueryReply{
						Kind: neiwangtong.CmdGroupReqUserRsp, Ret: neiwangtong.GroupQueryOK,
						GroupID: groupID, Info: &info, Roster: &roster,
					})
					fmt.Println("SEND GROUP QUERY REPLY:", err)
					sendGroupText()
				}()
			},
			GroupText: func(peerID string, message neiwangtong.GroupMessage) error {
				fmt.Printf("GROUP TEXT FROM ANDROID: peer=%s group=%s text=%q\n",
					peerID, message.GroupID, message.Message.Text())
				for _, part := range message.Message.Parts {
					if part.Image != nil {
						ref := *part.Image
						go func() {
							ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
							defer cancel()
							data, err := service.FetchChatImage(ctx, peerID, ref)
							fmt.Printf("GROUP IMAGE FROM ANDROID: bytes=%d sha256=%x err=%v\n",
								len(data), sha256.Sum256(data), err)
						}()
					}
					if part.File != nil {
						ref := *part.File
						go func() {
							ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
							defer cancel()
							download, err := service.RequestGroupFile(ctx, peerID, ref.ID, ref.Size)
							if err != nil {
								fmt.Println("GROUP FILE FROM ANDROID REQUEST:", err)
								return
							}
							dest := filepath.Join(os.TempDir(),
								fmt.Sprintf("nwt_group_from_android_%d_%s",
									time.Now().UnixNano(), filepath.Base(ref.Name)))
							err = download.Resume(ctx, dest, nil)
							data, _ := os.ReadFile(dest)
							fmt.Printf("GROUP FILE FROM ANDROID: bytes=%d sha256=%x err=%v\n",
								len(data), sha256.Sum256(data), err)
						}()
					}
				}
				return nil
			},
		},
	})
	if err != nil {
		fmt.Println("START ERROR:", err)
		os.Exit(1)
	}
	service = svc
	defer svc.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	peer, err := svc.ProbePeer(ctx, netip.MustParseAddrPort(*target), 9012, 9013)
	cancel()
	if err != nil {
		fmt.Println("PROBE ERROR:", err)
		os.Exit(1)
	}
	fmt.Printf("PROBE OK: id=%s name=%s address=%s\n", peer.ID, peer.Name, peer.Address)
	mu.Lock()
	memberID = peer.ID
	memberName = peer.Name
	mu.Unlock()
	time.Sleep(3 * time.Second)

	info := neiwangtong.GroupInviteInfo{
		ID: groupID, Name: *groupName, OwnerID: selfID,
		InfoVersion: 1, MembersVersion: 1,
	}
	if err := svc.SendGroupInvite(peer.ID, info); err != nil {
		fmt.Println("INVITE ERROR:", err)
		os.Exit(1)
	}
	fmt.Println("INVITE SENT:", groupID)
	time.Sleep(time.Duration(*waitSeconds) * time.Second)
}
