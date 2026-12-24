package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"time"

	"goim/mobile"
)

func main() {
	name := flag.String("name", "AndroidProbe", "nickname")
	target := flag.String("target", "10.168.1.211:9011", "discovery target")
	sendText := flag.String("text", "", "optional direct text to send after discovery")
	burst := flag.Int("burst", 0, "optional number of extra direct texts")
	lateText := flag.String("late", "", "optional direct text sent after a delay")
	lateDelay := flag.Duration("late-delay", 12*time.Second, "delay before sending late text")
	sendImage := flag.String("image", "", "optional image path to send after discovery")
	sendFile := flag.String("file", "", "optional file path to send after discovery")
	flag.Parse()

	cfg := map[string]any{
		"id":            mobile.GenerateID(),
		"name":          *name,
		"department":    "测试部",
		"sign":          "Android 客户端联调",
		"downloadDir":   os.TempDir(),
		"discoveryPort": 19011,
		"controlPort":   19012,
		"transferPort":  19013,
		"directReceive": false,
	}
	raw, _ := json.Marshal(cfg)
	if err := mobile.Start(string(raw)); err != nil {
		fmt.Println("START ERROR:", err)
		os.Exit(1)
	}
	defer mobile.Stop()

	drain := func(d time.Duration) {
		end := time.Now().Add(d)
		for time.Now().Before(end) {
			evs := mobile.PollEvents()
			if evs != "[]" {
				fmt.Println("EVENTS:", evs)
			}
			time.Sleep(200 * time.Millisecond)
		}
	}
	drain(1500 * time.Millisecond)
	fmt.Println("PROBING", *target)
	peerJSON, err := mobile.ProbePeer(*target)
	if err != nil {
		fmt.Println("PROBE ERROR:", err)
	} else {
		fmt.Println("PROBE OK:", peerJSON)
	}
	drain(4 * time.Second)
	if *sendText != "" && peerJSON != "" {
		var p struct {
			ID string `json:"id"`
		}
		_ = json.Unmarshal([]byte(peerJSON), &p)
		if p.ID != "" {
			id, err := mobile.SendText(p.ID, *sendText)
			fmt.Println("SEND:", id, err)
			for i := 0; i < *burst; i++ {
				extraID, extraErr := mobile.SendText(p.ID,
					fmt.Sprintf("单聊滚动测试消息 %02d", i+1))
				fmt.Println("SEND EXTRA:", extraID, extraErr)
				time.Sleep(40 * time.Millisecond)
			}
			if *lateText != "" {
				go func() {
					time.Sleep(*lateDelay)
					lateID, lateErr := mobile.SendText(p.ID, *lateText)
					fmt.Println("SEND LATE:", lateID, lateErr)
				}()
				drain(*lateDelay + 3*time.Second)
			} else {
				drain(3 * time.Second)
			}
		}
	}
	if *sendImage != "" && peerJSON != "" {
		var p struct {
			ID string `json:"id"`
		}
		_ = json.Unmarshal([]byte(peerJSON), &p)
		if p.ID != "" {
			result, err := mobile.SendImage(p.ID, *sendImage)
			fmt.Println("SEND IMAGE:", result, err)
			drain(5 * time.Second)
		}
	}
	if *sendFile != "" && peerJSON != "" {
		var p struct {
			ID string `json:"id"`
		}
		_ = json.Unmarshal([]byte(peerJSON), &p)
		if p.ID != "" {
			result, err := mobile.SendFile(p.ID, *sendFile, "")
			fmt.Println("SEND FILE:", result, err)
			drain(15 * time.Second)
		}
	}
}
