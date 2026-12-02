package mobilecore

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"net"
	"os"
	"strconv"
	"sync"
	"time"

	"iter"

	"github.com/sonroyaalmerol/go-smb-server/smb/ntlmssp"
	smbserver "github.com/sonroyaalmerol/go-smb-server/smb/server"
	"github.com/sonroyaalmerol/go-smb-server/smb/vfs"
)

// DefaultSMBCredits keeps several SMB2 reads in flight per connection; WinPE pulls a
// multi-gigabyte install.wim, so credit starvation is what shows up as a slow install.
const DefaultSMBCredits = 1024

// Guest credentials for the read-only media share; the WinPE script passes them to "net use".
const (
	SmbGuestUser     = "guest"
	SmbGuestPassword = "netboot"
)

// smbServer publishes one read-only share over SMB2/3. Windows PE reaches it with
// "net use", which is the only media transport stock WinPE ships.
type smbServer struct {
	server *smbserver.Server
	cancel context.CancelFunc
	done   chan struct{}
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
	// A fixed guest credential keeps the exchange conventional (challenge, then success), which
	// is what both Windows and the test client require; WinPE passes it in "net use".
	credentials := guestPasswordLookup{password: SmbGuestPassword}
	if credits == 0 {
		credits = DefaultSMBCredits
	}
	srv, err := smbserver.New(
		smbserver.WithAddr(address),
		smbserver.WithShares(vfs.NewDiskShare(share, readOnlyBackend{inner: backend})),
		// An open guest session: the share is read-only public OS media on a LAN appliance,
		// and WinPE has to mount it with "net use" without any credential prompt.
		smbserver.WithAuth(ntlmssp.NewServer(credentials, "NETBOOTEX")),
		smbserver.WithMaxCredits(credits),
		// Logs land in logcat through slog's default handler; useful when a Windows client
		// aborts during negotiation and the share looks silent otherwise.
		smbserver.WithLogger(smbDebug),
	)
	if err != nil {
		return nil, fmt.Errorf("smb server: %w", err)
	}
	return &smbServer{server: srv, done: make(chan struct{})}, nil
}

func (s *smbServer) start() {
	ctx, cancel := context.WithCancel(context.Background())
	s.cancel = cancel
	go func() {
		defer close(s.done)
		_ = s.server.ListenAndServe(ctx)
	}()
}

func (s *smbServer) close() {
	if s.cancel != nil {
		s.cancel()
		<-s.done
	}
}

// guestPasswordLookup accepts any user name that presents the share password, so the domain
// a client chooses to send (empty, WORKGROUP, the phone's hostname) never breaks the mount.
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
	// filesystem is touched, so a client cannot create files inside the app's private storage.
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

// readStats rate-limits the diagnostic log so a long transfer does not flood logcat.
type readCounter struct {
	mutex sync.Mutex
	count int
}

func (c *readCounter) shouldLog() bool {
	c.mutex.Lock()
	defer c.mutex.Unlock()
	c.count++
	return c.count <= 20 || c.count%500 == 0
}

var readStats readCounter

// smbDebug keeps its own handler: the default slog logger drops Debug records.
var smbDebug = slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelDebug}))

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
