package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"flag"
	"fmt"
	"net/netip"
	"os"
	"time"

	"goim/internal/neiwangtong"
)

func main() {
	target := flag.String("target", "10.168.1.110:9011", "Android discovery target")
	name := flag.String("name", "资料更新测试端", "profile name")
	avatarPath := flag.String("avatar", "", "optional avatar PNG")
	flag.Parse()

	var id [16]byte
	if _, err := rand.Read(id[:]); err != nil {
		fmt.Println("ID ERROR:", err)
		os.Exit(1)
	}
	var avatarPNG []byte
	if *avatarPath != "" {
		data, err := os.ReadFile(*avatarPath)
		if err != nil {
			fmt.Println("AVATAR ERROR:", err)
			os.Exit(1)
		}
		avatarPNG = data
	}
	svc, err := neiwangtong.Start(neiwangtong.Config{
		ID:               id,
		Name:             *name,
		Group:            "Default",
		DiscoveryPort:    19131,
		ControlPort:      19132,
		TransferPort:     19133,
		DisableBroadcast: true,
		AvatarPNG:        avatarPNG,
		Profile: neiwangtong.Peer{
			Name: *name, Group: "Default", Company: "资料公司", Department: "研发/测试",
			Sign: "旧签名", Status: 0,
		},
	})
	if err != nil {
		fmt.Println("START ERROR:", err)
		os.Exit(1)
	}
	defer svc.Close()

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	peer, err := svc.ProbePeer(ctx, netip.MustParseAddrPort(*target), 9012, 9013)
	cancel()
	if err != nil {
		fmt.Println("PROBE ERROR:", err)
		os.Exit(1)
	}
	fmt.Printf("PEER %s %s id=%s\n", peer.Name, peer.Address, hex.EncodeToString(id[:]))
	time.Sleep(6 * time.Second)

	// Clear company/department/sign and remove the avatar.
	svc.UpdateProfile(neiwangtong.Peer{Name: *name, Group: "Default", Status: 0}, nil)
	fmt.Println("CLEARED PROFILE")
	time.Sleep(12 * time.Second)
}
