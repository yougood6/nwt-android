package mobile

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSanitizeFileNameAndFolder(t *testing.T) {
	cases := []struct{ in, folder, file string }{
		{`C:\Users\17331\Desktop\周报 2026.09.01.pptx`, "C__Users_17331_Desktop_周报 2026.09.01.pptx", "周报 2026.09.01.pptx"},
		{`聊群`, "聊群", "聊群"},
		{`张三/李四/设计稿 v2.psd`, "张三_李四_设计稿 v2.psd", "设计稿 v2.psd"},
		{`..\..\evil.exe`, ".._.._evil.exe", "evil.exe"},
		{`a:b*c?.txt`, "a_b_c_.txt", "a_b_c_.txt"},
		{`C:\Users\17331\Documents\投票系统资源\video_play.jpg`, "C__Users_17331_Documents_投票系统资源_video_play.jpg", "video_play.jpg"},
		{`D:/data/nwt/5070/f0174a75622cb43e1d94c1d8e6ae4990.jpg`, "D__data_nwt_5070_f0174a75622cb43e1d94c1d8e6ae4990.jpg", "f0174a75622cb43e1d94c1d8e6ae4990.jpg"},
	}
	for _, c := range cases {
		if got := sanitizeFileName(c.in); got != c.file {
			t.Errorf("sanitizeFileName(%q) = %q, want %q", c.in, got, c.file)
		}
		if got := folderName(c.in); got != c.folder {
			t.Errorf("folderName(%q) = %q, want %q", c.in, got, c.folder)
		}
	}
	if got := folderName("   "); got != "未命名会话" {
		t.Errorf("empty folder = %q", got)
	}
	if got := folderName(".."); got != "未命名会话" {
		t.Errorf("dotdot folder = %q", got)
	}
	long := strings.Repeat("中", 200) + ".pdf"
	got := sanitizeFileName(long)
	if !strings.HasSuffix(got, ".pdf") || len([]rune(got)) != 180 {
		t.Errorf("long name not trimmed by runes: %d runes, suffix %q", len([]rune(got)), got[len(got)-4:])
	}
}

func TestReserveDownloadPathUsesConversationFolderAndOriginalName(t *testing.T) {
	root := t.TempDir()
	downloadDir.Store(root)
	downloadMu.Lock()
	reserved = map[string]bool{}
	downloadMu.Unlock()

	first := reserveDownloadPath(folderName("张三"), `设计稿 v2.psd`)
	again := reserveDownloadPath(folderName("张三"), `设计稿 v2.psd`)
	other := reserveDownloadPath(folderName("群聊 研发组"), `设计稿 v2.psd`)
	wantDir := filepath.Join(root, "张三")
	if filepath.Dir(first) != wantDir {
		t.Fatalf("first path dir = %q, want %q", filepath.Dir(first), wantDir)
	}
	if filepath.Base(first) != "设计稿 v2.psd" {
		t.Fatalf("first basename = %q", filepath.Base(first))
	}
	if filepath.Base(again) != "设计稿 v2 (1).psd" {
		t.Fatalf("duplicate basename = %q", filepath.Base(again))
	}
	if filepath.Dir(other) != filepath.Join(root, "群聊 研发组") {
		t.Fatalf("group dir = %q", filepath.Dir(other))
	}
	if _, err := os.Stat(wantDir); err != nil {
		t.Fatalf("conversation folder not created: %v", err)
	}
}
