package mobilecore

import (
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"iter"
	"log/slog"
	"net"
	"os"
	"strconv"
	"sync"
	"time"

	"github.com/sonroyaalmerol/go-smb-server/smb/ntlmssp"
	smbserver "github.com/sonroyaalmerol/go-smb-server/smb/server"
	"github.com/sonroyaalmerol/go-smb-server/smb/vfs"
)

// DefaultSMBCredits keeps several SMB2 reads in flight per connection; Windows pulls a
// multi-gigabyte install image, so credit starvation shows up as a slow install.
const DefaultSMBCredits = 1024

// Guest credentials for the read-only media share; the WinPE script passes them to "net use".
const (
	SmbGuestUser     = "guest"
	SmbGuestPassword = "netboot"
)

// smbDebug keeps its own handler: the default slog logger drops Debug records.
var smbDebug = slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelDebug}))

// smbServer publishes one read-only share over SMB2/3. Windows PE reaches it with
// "net use", which is the only media transport stock WinPE ships.
//
// The library listens on a loopback port and this server owns the advertised one, so the
// first frame of every client session can be inspected when a client misbehaves.
type smbServer struct {
	server      *smbserver.Server
	backendAddr string
	frontAddr   string
	listener    net.Listener
	cancel      context.CancelFunc
	done        chan struct{}
}

func newSMBServer(address, root, share string, credits uint32) (*smbServer, error) {
	if share == "" {
		share = "iso"
	}
	info, err := os.Stat(root)
	if err != nil {
		return nil, fmt.Errorf("smb root: %w", err)
	}
	if !info.IsDir() {
		return nil, errors.New("smb root must be a directory")
	}
	backend, err := vfs.NewLocalBackend(root)
	if err != nil {
		return nil, fmt.Errorf("smb backend: %w", err)
	}
	if credits == 0 {
		credits = DefaultSMBCredits
	}
	backendAddr, err := freeLoopbackAddress()
	if err != nil {
		return nil, err
	}
	srv, err := smbserver.New(
		smbserver.WithAddr(backendAddr),
		smbserver.WithShares(vfs.NewDiskShare(share, readOnlyBackend{inner: backend})),
		// A fixed guest credential keeps the exchange conventional (challenge, then success),
		// which is what both Windows and the test client require.
		// Windows refuses this session format (it abandons after the first NTLMSSP round), so the
		// share currently serves Linux and test SMB clients; WinPE installs use the iSCSI media.
		smbserver.WithAuth(ntlmssp.NewServer(guestPasswordLookup{password: SmbGuestPassword}, "NETBOOTEX")),
		smbserver.WithMaxCredits(credits),
		smbserver.WithLogger(smbDebug),
	)
	if err != nil {
		return nil, fmt.Errorf("smb server: %w", err)
	}
	return &smbServer{
		server:      srv,
		backendAddr: backendAddr,
		frontAddr:   address,
		done:        make(chan struct{}),
	}, nil
}

func freeLoopbackAddress() (string, error) {
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return "", fmt.Errorf("reserve smb port: %w", err)
	}
	defer listener.Close()
	return listener.Addr().String(), nil
}

func (s *smbServer) start() error {
	listener, err := net.Listen("tcp", s.frontAddr)
	if err != nil {
		return fmt.Errorf("listen smb: %w", err)
	}
	s.listener = listener
	ctx, cancel := context.WithCancel(context.Background())
	s.cancel = cancel
	go func() { _ = s.server.ListenAndServe(ctx) }()
	go s.serve(ctx)
	return nil
}

func (s *smbServer) serve(ctx context.Context) {
	defer close(s.done)
	for {
		client, err := s.listener.Accept()
		if err != nil {
			return
		}
		go s.proxy(ctx, client)
	}
}

func (s *smbServer) proxy(ctx context.Context, client net.Conn) {
	defer client.Close()
	smbDebug.Debug("smb accept", "remote", client.RemoteAddr().String())
	prefix, rewritten, err := answerNegotiationProbe(client)
	if err != nil {
		smbDebug.Debug("smb probe", "remote", client.RemoteAddr().String(), "err", err)
		return
	}
	backend, err := net.DialTimeout("tcp", s.backendAddr, 5*time.Second)
	if err != nil {
		smbDebug.Warn("smb backend dial", "err", err)
		return
	}
	defer backend.Close()
	if len(prefix) > 0 {
		if _, writeErr := backend.Write(prefix); writeErr != nil {
			smbDebug.Debug("smb forward", "err", writeErr)
			return
		}
		if rewritten {
			// The first answer to the upgraded probe is the negotiate response; adding the
			// SPNEGO mechList here makes Windows wrap its credentials the way the server expects.
			if answer, readErr := readFrame(backend); readErr == nil {
				if patched, patchErr := withNegotiateBlob(answer); patchErr == nil {
					answer = patched
				}
				if _, writeErr := client.Write(answer); writeErr != nil {
					return
				}
			} else {
				smbDebug.Debug("smb negotiate answer", "err", readErr)
				return
			}
		}
	}
	finished := make(chan struct{}, 2)
	counts := make(chan [2]int64, 2)
	go func() {
		written, read := relay(backend, client, "client")
		counts <- [2]int64{written, read}
		finished <- struct{}{}
	}()
	go func() {
		written, read := relay(client, backend, "server")
		counts <- [2]int64{written, read}
		finished <- struct{}{}
	}()
	select {
	case <-finished:
	case <-ctx.Done():
	}
	time.Sleep(50 * time.Millisecond)
	var totals [2]int64
	for i := 0; i < 2; i++ {
		select {
		case pair := <-counts:
			totals[0] += pair[0]
			totals[1] += pair[1]
		default:
		}
	}
	smbDebug.Debug("smb session closed", "remote", client.RemoteAddr().String(), "written", totals[0], "read", totals[1])
}

// answerNegotiationProbe reads the first complete NetBIOS frame, answers the SMB1 dialect
// probe itself, and returns the bytes that still have to reach the SMB2 server.
func answerNegotiationProbe(client net.Conn) ([]byte, bool, error) {
	if err := client.SetReadDeadline(time.Now().Add(10 * time.Second)); err != nil {
		return nil, false, err
	}
	header := make([]byte, 4)
	if _, err := io.ReadFull(client, header); err != nil {
		return nil, false, err
	}
	length := int(header[1])<<16 | int(header[2])<<8 | int(header[3])
	if length <= 0 || length > 1<<20 {
		return nil, false, errors.New("smb frame too large")
	}
	message := make([]byte, length)
	if _, err := io.ReadFull(client, message); err != nil {
		return nil, false, err
	}
	if err := client.SetReadDeadline(time.Time{}); err != nil {
		return nil, false, err
	}
	if !isSMB1Probe(message) {
		smbDebug.Debug("smb first frame", "head", fmt.Sprintf("%x", message[:min(len(message), 24)]))
		return append(header, message...), false, nil
	}
	// The probe is replaced by an SMB2 negotiate so the library answers with a real SMB2
	// negotiate response and Windows upgrades on this same connection.
	smbDebug.Debug("smb probe upgraded", "request", fmt.Sprintf("%x", message[:min(len(message), 160)]))
	return smb2NegotiateProbe(), true, nil
}

// readFrame reads one complete NetBIOS frame.
func readFrame(conn net.Conn) ([]byte, error) {
	header := make([]byte, 4)
	if _, err := io.ReadFull(conn, header); err != nil {
		return nil, err
	}
	length := int(header[1])<<16 | int(header[2])<<8 | int(header[3])
	if length <= 0 || length > 1<<20 {
		return nil, errors.New("smb frame too large")
	}
	message := make([]byte, length)
	if _, err := io.ReadFull(conn, message); err != nil {
		return nil, err
	}
	return append(header, message...), nil
}

// relay forwards bytes and reports the head of the first frame; an SMB2 session starts with
// a NetBIOS header, and seeing its type byte immediately explains a client that gives up.
func relay(dst, src net.Conn, direction string) (written, read int64) {
	buffer := make([]byte, 64*1024)
	reported := false
	for {
		n, err := src.Read(buffer)
		if n > 0 {
			read += int64(n)
			if !reported {
				reported = true
				head := buffer[:n]
				if len(head) > 160 {
					head = head[:160]
				}
				smbDebug.Debug("smb frame", "from", direction, "head", fmt.Sprintf("%x", head), "bytes", n)
			}
			logSMB2Status(direction, buffer[:n])
			forwarded, writeErr := dst.Write(buffer[:n])
			written += int64(forwarded)
			if writeErr != nil {
				return written, read
			}
		}
		if err != nil {
			return written, read
		}
	}
}

// logSMB2Status reports the command and status of every frame that starts at a chunk boundary,
// which is what makes a client abort diagnosable without a packet capture.
func logSMB2Status(direction string, chunk []byte) {
	if len(chunk) < 4+16 || chunk[0] != 0 || string(chunk[4:8]) != smb2Protocol {
		return
	}
	message := chunk[4:]
	status := binary.LittleEndian.Uint32(message[8:12])
	command := binary.LittleEndian.Uint16(message[12:14])
	if status == 0 {
		return
	}
	smbDebug.Debug("smb status", "from", direction, "command", command, "status", fmt.Sprintf("%#x", status))
}

func (s *smbServer) close() {
	if s.cancel == nil {
		return
	}
	s.cancel()
	if s.listener != nil {
		_ = s.listener.Close()
	}
	_ = s.server.Shutdown()
	<-s.done
}

// guestPasswordLookup accepts any user name that presents the share password, so the domain
// a client chooses to send (empty, WORKGROUP, the phone hostname) never breaks the mount.
type guestPasswordLookup struct {
	password string
}

func (g guestPasswordLookup) LookupNTOWFv2(_ context.Context, domain, user string) ([]byte, error) {
	return ntlmssp.NTOWFv2(g.password, user, domain), nil
}

// readOnlyBackend exposes files without implementing any mutation interface, so the SMB
// layer rejects deletes, mkdir, set-info, rename and copy for us.
type readOnlyBackend struct {
	inner vfs.Backend
}

func (b readOnlyBackend) Open(ctx context.Context, options vfs.OpenOptions) (vfs.Handle, error) {
	// Only a plain open is allowed: create, overwrite, append and mkdir are refused before the
	// filesystem is touched, so a client cannot create files inside the app private storage.
	if options.CreateDir || options.Append || options.Disposition != vfs.DispositionOpen {
		return nil, os.ErrPermission
	}
	handle, err := b.inner.Open(ctx, options)
	if err != nil {
		return nil, err
	}
	return readOnlyHandle{inner: handle}, nil
}

type readOnlyHandle struct {
	inner vfs.Handle
}

func (h readOnlyHandle) Read(ctx context.Context, offset int64, buffer []byte) (int, error) {
	start := time.Now()
	n, err := h.inner.Read(ctx, offset, buffer)
	if readStats.shouldLog() {
		smbDebug.Debug("smb read", "bytes", n, "offset", offset, "took", time.Since(start).String())
	}
	return n, err
}

// readCounter rate-limits the diagnostic log so a long transfer does not flood logcat.
type readCounter struct {
	mutex sync.Mutex
	count int
}

func (c *readCounter) shouldLog() bool {
	c.mutex.Lock()
	defer c.mutex.Unlock()
	c.count++
	return c.count <= 10 || c.count%500 == 0
}

var readStats readCounter

func (h readOnlyHandle) Write(context.Context, int64, []byte) (int, error) {
	return 0, io.ErrClosedPipe
}

func (h readOnlyHandle) Close(ctx context.Context) error {
	return h.inner.Close(ctx)
}

func (h readOnlyHandle) Stat(ctx context.Context) (vfs.FileInfo, error) {
	return h.inner.Stat(ctx)
}

func (h readOnlyHandle) Enumerate(ctx context.Context, pattern string) iter.Seq2[vfs.FileInfo, error] {
	return h.inner.Enumerate(ctx, pattern)
}

func smbAddress(listenIP string, port int) string {
	return net.JoinHostPort(listenIP, strconv.Itoa(port))
}
