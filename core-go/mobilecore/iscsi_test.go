package mobilecore

import (
	"encoding/binary"
	"io"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestParseISCSIReadHandlesEveryCdbWidth(t *testing.T) {
	read10 := []byte{0x28, 0, 0, 0, 0x00, 0x02, 0, 0x01, 0x00, 0, 0}
	if lba, blocks, ok := parseISCSIRead(read10); !ok || lba != 2 || blocks != 256 {
		t.Fatalf("READ(10) = %d/%d/%v", lba, blocks, ok)
	}
	read16 := make([]byte, 16)
	read16[0] = 0x88
	binary.BigEndian.PutUint64(read16[2:10], 4096)
	binary.BigEndian.PutUint32(read16[10:14], 8)
	if lba, blocks, ok := parseISCSIRead(read16); !ok || lba != 4096 || blocks != 8 {
		t.Fatalf("READ(16) = %d/%d/%v", lba, blocks, ok)
	}
	read6 := []byte{0x08, 0x01, 0x00, 0x02, 0x04}
	if lba, blocks, ok := parseISCSIRead(read6); !ok || lba != 0x10002 || blocks != 4 {
		t.Fatalf("READ(6) = %d/%d/%v", lba, blocks, ok)
	}
}

func TestArchiveFromTargetStaysInsideTheLibrary(t *testing.T) {
	if archive, ok := archiveFromTarget(IscsiIQNPrefix, IscsiIQNPrefix+":abc-1"); !ok || archive != "abc-1.iso" {
		t.Fatalf("qualified target = %q/%v", archive, ok)
	}
	if archive, ok := archiveFromTarget(IscsiIQNPrefix, "abc-1"); !ok || archive != "abc-1.iso" {
		t.Fatalf("bare target = %q/%v", archive, ok)
	}
	for _, bad := range []string{"", "other:abc", "../etc/passwd", "a/b"} {
		if _, ok := archiveFromTarget(IscsiIQNPrefix, bad); ok {
			t.Fatalf("%q must be rejected", bad)
		}
	}
}

// The real initiator is iPXE on a PC; this stands in for it over a loopback socket.
func TestISCSIServerAnswersLoginAndReads(t *testing.T) {
	library := t.TempDir()
	image := make([]byte, iscsiBlockSize*4)
	copy(image[iscsiBlockSize:], []byte("second-block"))
	if err := os.WriteFile(filepath.Join(library, "asset.iso"), image, 0o600); err != nil {
		t.Fatalf("write image: %v", err)
	}
	server, err := newISCSIServer("127.0.0.1:0", library, IscsiIQNPrefix)
	if err != nil {
		t.Fatalf("listen: %v", err)
	}
	defer server.close()
	conn, err := net.Dial("tcp", server.listener.Addr().String())
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(5 * time.Second))

	login := make([]byte, 48)
	login[0] = iscsiOpLoginReq
	login[1] = 0x03
	login[3] = 0x03
	payload := []byte("TargetName=" + IscsiIQNPrefix + ":asset\x00")
	writeISCSILength(login, len(payload))
	if _, err := conn.Write(append(login, padISCSIData(payload)...)); err != nil {
		t.Fatalf("login write: %v", err)
	}
	response := make([]byte, 48)
	if _, err := io.ReadFull(conn, response); err != nil {
		t.Fatalf("login read: %v", err)
	}
	if response[0] != iscsiOpLoginResp || response[36] != 0 || response[1]&0x0c != 0x0c {
		t.Fatalf("login response opcode=%#x status-class=%d", response[0], response[36])
	}
	drainISCSIData(t, conn, response)

	command := make([]byte, 48)
	command[0] = iscsiOpScsiCommand
	command[1] = 0x81
	copy(command[16:20], []byte{0, 0, 0, 7})
	read := command[32:48]
	read[0] = 0x28
	binary.BigEndian.PutUint32(read[2:6], 1)
	binary.BigEndian.PutUint16(read[7:9], 1)
	if _, err := conn.Write(command); err != nil {
		t.Fatalf("command write: %v", err)
	}
	bhs := make([]byte, 48)
	if _, err := io.ReadFull(conn, bhs); err != nil {
		t.Fatalf("data-in read: %v", err)
	}
	if bhs[0] != iscsiOpDataIn {
		t.Fatalf("expected data-in, got %#x", bhs[0])
	}
	length := int(bhs[5])<<16 | int(bhs[6])<<8 | int(bhs[7])
	if length != iscsiBlockSize {
		t.Fatalf("data length = %d", length)
	}
	data := make([]byte, length)
	if _, err := io.ReadFull(conn, data); err != nil {
		t.Fatalf("data read: %v", err)
	}
	if string(data[0:12]) != "second-block" {
		t.Fatalf("unexpected block content: %q", data[0:12])
	}
}

// drainISCSIData consumes the data segment and its 4 byte padding so the next PDU starts aligned.
func drainISCSIData(t *testing.T, conn net.Conn, bhs []byte) {
	t.Helper()
	length := int(bhs[5])<<16 | int(bhs[6])<<8 | int(bhs[7])
	padding := (4 - length%4) % 4
	if total := length + padding; total > 0 {
		if _, err := io.CopyN(io.Discard, conn, int64(total)); err != nil {
			t.Fatalf("drain data segment: %v", err)
		}
	}
}
