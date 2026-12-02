package mobilecore

import (
	"context"
	"encoding/binary"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func TestReceiveTFTPLogStoresUpload(t *testing.T) {
	root := t.TempDir()
	cfg := config{Root: root, ListenIP: "127.0.0.1"}
	sink := &eventSink{}

	// The client address is the socket the fake client listens on.
	client, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("client socket: %v", err)
	}
	defer client.Close()
	server, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("server socket: %v", err)
	}
	defer server.Close()

	request := tftpRequest{opcode: tftpWRQ, name: "ivt.log", options: map[string]string{}}
	done := make(chan struct{})
	go func() {
		receiveTFTPLog(context.Background(), server, cfg, sink, client.LocalAddr(), request)
		close(done)
	}()

	buffer := make([]byte, 1024)
	_ = client.SetReadDeadline(time.Now().Add(5 * time.Second))
	_, serverAddr, err := client.ReadFrom(buffer)
	if err != nil {
		t.Fatalf("expected the initial ack: %v", err)
	}

	payload := []byte("provisioning log line\r\n")
	data := make([]byte, 4, 4+len(payload))
	binary.BigEndian.PutUint16(data[0:2], tftpData)
	binary.BigEndian.PutUint16(data[2:4], 1)
	data = append(data, payload...)
	// The shared socket reader would forward the packet; deliver it the same way.
	if !uploads.deliver(client.LocalAddr(), data) {
		t.Fatal("the upload session did not accept the data packet")
	}
	_ = serverAddr
	select {
	case <-done:
	case <-time.After(5 * time.Second):
		t.Fatal("receive did not finish")
	}

	stored, err := os.ReadFile(filepath.Join(root, "logs", "ivt.log"))
	if err != nil {
		t.Fatalf("read stored log: %v", err)
	}
	if string(stored) != string(payload) {
		t.Fatalf("stored = %q", stored)
	}
}

func TestSafeLogNameRejectsTraversal(t *testing.T) {
	for _, name := range []string{"../evil.log", "sub/evil.log", "evil.exe", "", "a..b.log"} {
		if _, err := safeLogName(name); err == nil {
			t.Fatalf("%q must be rejected", name)
		}
	}
	if _, err := safeLogName("ivt-01.log"); err != nil {
		t.Fatalf("valid name rejected: %v", err)
	}
}
