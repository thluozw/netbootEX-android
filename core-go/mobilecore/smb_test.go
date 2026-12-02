package mobilecore

import (
	"encoding/json"
	"io"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/hirochachacha/go-smb2"
)

func freePort(t *testing.T) int {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("pick port: %v", err)
	}
	port := listener.Addr().(*net.TCPAddr).Port
	_ = listener.Close()
	return port
}

// The real client is WinPE's "net use"; go-smb2 speaks the same protocol, so it stands in.
func TestSMBShareServesFilesReadOnly(t *testing.T) {
	root := t.TempDir()
	payload := []byte("netboot install media")
	if err := os.WriteFile(filepath.Join(root, "install.wim"), payload, 0o600); err != nil {
		t.Fatalf("write fixture: %v", err)
	}
	port := freePort(t)
	server, err := newSMBServer(smbAddress("127.0.0.1", port), root, "iso", 256)
	if err != nil {
		t.Fatalf("new server: %v", err)
	}
	server.start()
	defer server.close()

	var conn net.Conn
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		conn, err = net.Dial("tcp", smbAddress("127.0.0.1", port))
		if err == nil {
			break
		}
		time.Sleep(50 * time.Millisecond)
	}
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	dialer := &smb2.Dialer{Initiator: &smb2.NTLMInitiator{User: SmbGuestUser, Password: SmbGuestPassword}}
	session, err := dialer.Dial(conn)
	if err != nil {
		t.Fatalf("smb session: %v", err)
	}
	defer session.Logoff()
	share, err := session.Mount("iso")
	if err != nil {
		t.Fatalf("mount: %v", err)
	}
	defer share.Umount()

	content, err := share.ReadFile("install.wim")
	if err != nil {
		t.Fatalf("read file: %v", err)
	}
	if string(content) != string(payload) {
		t.Fatalf("content = %q", content)
	}
	entries, err := share.ReadDir(".")
	if err != nil {
		t.Fatalf("read dir: %v", err)
	}
	if len(entries) != 1 || entries[0].Name() != "install.wim" {
		t.Fatalf("entries = %v", entries)
	}
	file, err := share.Create("blocked.txt")
	if err == nil {
		file.Close()
		t.Fatal("the share must reject writes")
	}
}

func TestParseConfigValidatesSMBSettings(t *testing.T) {
	root := t.TempDir()
	library := t.TempDir()
	smbRoot := t.TempDir()
	raw := buildConfigWithSMB(t, root, library, smbRoot, 445, 512)
	cfg, err := parseConfig(raw)
	if err != nil {
		t.Fatalf("parse config: %v (%s)", err, raw)
	}
	if cfg.SmbPort != 445 || cfg.SmbCredits != 512 || cfg.SmbRoot == "" {
		t.Fatalf("smb settings = %+v", cfg)
	}
	if _, err := parseConfig(buildConfigWithSMB(t, root, library, smbRoot, 70000, 512)); err == nil {
		t.Fatal("an out-of-range smb port must be rejected")
	}
	if _, err := parseConfig(buildConfigWithSMB(t, root, library, smbRoot, 445, 0)); err != nil {
		t.Fatalf("zero credits must fall back to the default: %v", err)
	}
}

func buildConfigWithSMB(t *testing.T, root, library, smbRoot string, port, credits int) string {
	t.Helper()
	encoded, err := json.Marshal(map[string]any{
		"listenIp":    "192.168.8.10",
		"advertiseIp": "192.168.8.10",
		"mode":        "proxy",
		"root":        root,
		"libraryRoot": library,
		"smbRoot":     smbRoot,
		"httpPort":    8080,
		"smbPort":     port,
		"smbCredits":  credits,
	})
	if err != nil {
		t.Fatalf("marshal config: %v", err)
	}
	return string(encoded)
}

var _ = io.Discard
