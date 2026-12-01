package mobilecore

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
)

func newLibraryServer(t *testing.T) (*httptest.Server, string) {
	t.Helper()
	isoPath := writeTestISO(t)
	directory := filepath.Dir(isoPath)
	handler := newLibraryHandler(directory)
	// The production mux routes the "/iso/" prefix straight to this handler.
	server := httptest.NewServer(http.HandlerFunc(handler))
	t.Cleanup(server.Close)
	return server, filepath.Base(isoPath)
}

func TestLibraryServesWholeImageWithRange(t *testing.T) {
	server, name := newLibraryServer(t)
	request, err := http.NewRequest(http.MethodGet, server.URL+libraryPrefix+name, nil)
	if err != nil {
		t.Fatalf("build request: %v", err)
	}
	request.Header.Set("Range", "bytes=0-2047")
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatalf("fetch image: %v", err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusPartialContent {
		t.Fatalf("status = %d, want 206", response.StatusCode)
	}
	if got := response.Header.Get("Content-Range"); got != "bytes 0-2047/49152" {
		t.Fatalf("content-range = %q", got)
	}
}

func TestLibraryServesInnerFileForWimboot(t *testing.T) {
	server, name := newLibraryServer(t)
	response, err := http.Get(server.URL + libraryPrefix + name + "/bootmgr")
	if err != nil {
		t.Fatalf("fetch inner file: %v", err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		t.Fatalf("status = %d, want 200", response.StatusCode)
	}
	body := make([]byte, 4)
	if _, err := io.ReadFull(response.Body, body); err != nil {
		t.Fatalf("read body: %v", err)
	}
	if string(body) != "boot" {
		t.Fatalf("inner file content = %q", body)
	}
}

func TestLibraryServesInnerFileRange(t *testing.T) {
	server, name := newLibraryServer(t)
	request, err := http.NewRequest(http.MethodGet, server.URL+libraryPrefix+name+"/boot/bcd", nil)
	if err != nil {
		t.Fatalf("build request: %v", err)
	}
	request.Header.Set("Range", "bytes=1-2")
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		t.Fatalf("fetch inner range: %v", err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusPartialContent {
		t.Fatalf("status = %d, want 206", response.StatusCode)
	}
	if got := response.Header.Get("Content-Range"); got != "bytes 1-2/3" {
		t.Fatalf("content-range = %q", got)
	}
}

func TestLibraryRejectsEscapingNames(t *testing.T) {
	server, _ := newLibraryServer(t)
	for _, requested := range []string{libraryPrefix + "../etc/passwd", libraryPrefix + "missing.iso"} {
		response, err := http.Get(server.URL + requested)
		if err != nil {
			t.Fatalf("fetch %q: %v", requested, err)
		}
		response.Body.Close()
		if response.StatusCode != http.StatusNotFound {
			t.Fatalf("%q status = %d, want 404", requested, response.StatusCode)
		}
	}
}

func TestLibraryIsDisabledWithoutALibraryRoot(t *testing.T) {
	handler := newLibraryHandler("")
	recorder := httptest.NewRecorder()
	handler(recorder, httptest.NewRequest(http.MethodGet, libraryPrefix+"x.iso", nil))
	if recorder.Code != http.StatusNotFound {
		t.Fatalf("status = %d, want 404", recorder.Code)
	}
}

func TestParseConfigAcceptsAnOptionalLibraryRoot(t *testing.T) {
	root := t.TempDir()
	library := t.TempDir()
	cfg, err := parseConfig(buildConfigJSON(t, root, library))
	if err != nil {
		t.Fatalf("parse config: %v", err)
	}
	if cfg.LibraryRoot != mustAbs(t, library) {
		t.Fatalf("libraryRoot = %q, want %q", cfg.LibraryRoot, mustAbs(t, library))
	}
}

func TestParseConfigRejectsALibraryRootThatIsNotADirectory(t *testing.T) {
	root := t.TempDir()
	library := filepath.Join(t.TempDir(), "library.iso")
	if err := os.WriteFile(library, []byte("x"), 0o600); err != nil {
		t.Fatalf("write file: %v", err)
	}
	if _, err := parseConfig(buildConfigJSON(t, root, library)); err == nil {
		t.Fatal("a library root pointing at a file must be rejected")
	}
}

func buildConfigJSON(t *testing.T, root, library string) string {
	t.Helper()
	payload := map[string]any{
		"listenIp":    "192.168.8.10",
		"advertiseIp": "192.168.8.10",
		"mode":        "proxy",
		"root":        root,
		"libraryRoot": library,
		"httpPort":    8080,
	}
	encoded, err := json.Marshal(payload)
	if err != nil {
		t.Fatalf("marshal config: %v", err)
	}
	return string(encoded)
}

func mustAbs(t *testing.T, path string) string {
	t.Helper()
	abs, err := filepath.Abs(path)
	if err != nil {
		t.Fatalf("abs: %v", err)
	}
	return abs
}
