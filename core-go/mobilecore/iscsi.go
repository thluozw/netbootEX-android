package mobilecore

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Read-only iSCSI CD-ROM target. iPXE can sanboot a bare ISO over iSCSI, which is the only
// way Windows setup ever sees an installation medium: wimboot alone just boots WinPE.
const (
	iscsiOpNopOut      = 0x00
	iscsiOpScsiCommand = 0x01
	iscsiOpLoginReq    = 0x03
	iscsiOpLoginResp   = 0x23
	iscsiOpScsiResp    = 0x21
	iscsiOpDataIn      = 0x25
	iscsiOpLogoutReq   = 0x06
	iscsiOpLogoutResp  = 0x26
	iscsiOpNopIn       = 0x20
	iscsiOpTextReq     = 0x04
	iscsiOpTextResp    = 0x24

	iscsiBlockSize      = 2048
	iscsiMaxDataIn      = 32 * 1024
	iscsiMaxSegment     = 256 * 1024
	cdromDeviceType     = 0x05
	iscsiReadOnlyDevice = 0x00
	iscsiGood           = 0x00
	iscsiCheckCondition = 0x02
)

var (
	iscsiIllogicalLun  = []byte{0x05, 0x25, 0x00, 0x00}
	iscsiLbaOutOfRange = []byte{0x05, 0x21, 0x00, 0x00}
	iscsiInvalidOpcode = []byte{0x05, 0x20, 0x00, 0x00}
)

// iscsiVolume is one read-only ISO offered as a CD-ROM LUN.
type iscsiVolume struct {
	file   *os.File
	blocks int64
}

func openISCSIVolume(path string) (*iscsiVolume, error) {
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	info, err := file.Stat()
	if err != nil {
		file.Close()
		return nil, err
	}
	if !info.Mode().IsRegular() || info.Size() < iscsiBlockSize {
		file.Close()
		return nil, errors.New("iscsi volume must be a regular image")
	}
	return &iscsiVolume{file: file, blocks: info.Size() / iscsiBlockSize}, nil
}

// iscsiServer answers login and SCSI reads for every target name derived from the library.
type iscsiServer struct {
	listener  net.Listener
	library   string
	prefix    string
	mutex     sync.Mutex
	conns     map[net.Conn]struct{}
	closing   chan struct{}
	waitGroup sync.WaitGroup
}

// targetName is the IQN suffix that maps to a library archive: iso.<archive name without .iso>.
func iscsiTargetName(prefix, archive string) string {
	return prefix + ":" + strings.TrimSuffix(archive, ".iso")
}

// archiveFromTarget accepts both the qualified name and the bare archive for tolerance.
func archiveFromTarget(prefix, target string) (string, bool) {
	suffix := target
	if strings.Contains(target, ":") {
		parts := strings.SplitN(target, ":", 2)
		if parts[0] != prefix {
			return "", false
		}
		suffix = parts[1]
	}
	if suffix == "" || strings.ContainsAny(suffix, "/\\") || strings.Contains(suffix, "..") {
		return "", false
	}
	return suffix + ".iso", true
}

func newISCSIServer(address, library, prefix string) (*iscsiServer, error) {
	listener, err := net.Listen("tcp", address)
	if err != nil {
		return nil, fmt.Errorf("iscsi listen: %w", err)
	}
	server := &iscsiServer{
		listener: listener,
		library:  library,
		prefix:   prefix,
		conns:    make(map[net.Conn]struct{}),
		closing:  make(chan struct{}),
	}
	server.waitGroup.Add(1)
	go server.accept()
	return server, nil
}

// iscsiDebug traces initiator sessions; Windows fixes its own problems only after the log
// shows which SCSI command or login stage it failed on.
var iscsiDebug = smbDebug.With("proto", "iscsi")

func (s *iscsiServer) accept() {
	defer s.waitGroup.Done()
	for {
		conn, err := s.listener.Accept()
		if err != nil {
			return
		}
		iscsiDebug.Debug("iscsi accept", "remote", conn.RemoteAddr().String())
		s.mutex.Lock()
		if _, closed := s.conns[conn]; !closed {
			s.conns[conn] = struct{}{}
		}
		s.mutex.Unlock()
		s.waitGroup.Add(1)
		go func() {
			defer s.waitGroup.Done()
			defer func() {
				s.mutex.Lock()
				delete(s.conns, conn)
				s.mutex.Unlock()
				conn.Close()
			}()
			s.serve(conn)
		}()
	}
}

func (s *iscsiServer) close() {
	select {
	case <-s.closing:
		return
	default:
		close(s.closing)
	}
	s.listener.Close()
	s.mutex.Lock()
	for conn := range s.conns {
		conn.Close()
	}
	s.mutex.Unlock()
	s.waitGroup.Wait()
}

func (s *iscsiServer) serve(conn net.Conn) {
	defer func() { _ = recover() }()
	var volume *iscsiVolume
	if closer, ok := conn.(interface{ SetDeadline(time.Time) error }); ok {
		_ = closer.SetDeadline(time.Time{})
	}
	defer func() {
		if volume != nil {
			volume.file.Close()
		}
	}()
	commandSequence := uint32(1)
	for {
		bhs := make([]byte, 48)
		if _, err := io.ReadFull(conn, bhs); err != nil {
			return
		}
		data, err := readISCSIData(conn, bhs)
		if err != nil {
			return
		}
		switch bhs[0] & 0x3f {
		case iscsiOpLoginReq:
			target := iscsiTextValue(data, "TargetName")
			archive, ok := archiveFromTarget(s.prefix, target)
			status := byte(0)
			if ok {
				opened, openErr := openISCSIVolume(s.library + string(os.PathSeparator) + archive)
				if openErr == nil {
					volume = opened
				} else {
					status = 0x02 // target not found
				}
			} else {
				status = 0x02
			}
			if err := writeISCSILoginResponse(conn, bhs, status); err != nil {
				return
			}
		case iscsiOpLogoutReq:
			if err := writeISCSISimple(conn, iscsiOpLogoutResp, bhs); err != nil {
				return
			}
			return
		case iscsiOpNopOut:
			if err := writeISCSISimple(conn, iscsiOpNopIn, bhs); err != nil {
				return
			}
		case iscsiOpScsiCommand:
			if volume == nil {
				if err := writeISCSIScsiResponse(conn, bhs, iscsiCheckCondition, iscsiIllogicalLun, commandSequence); err != nil {
					return
				}
				commandSequence++
				continue
			}
			sequence, err := serveISCSICommand(conn, bhs, volume, commandSequence)
			if err != nil {
				return
			}
			commandSequence = sequence
		default:
			if err := writeISCSISimple(conn, iscsiOpNopIn, bhs); err != nil {
				return
			}
		}
	}
}

// serveISCSICommand answers one 48 byte command block; reads stream back as Data-In PDUs.
func serveISCSICommand(conn net.Conn, bhs []byte, volume *iscsiVolume, commandSequence uint32) (uint32, error) {
	cdb := bhs[32:48]
	switch cdb[0] {
	case 0x00, 0x1b, 0x1e, 0x35: // TEST UNIT READY, START STOP UNIT, PREVENT ALLOW, SYNC CACHE
		return commandSequence + 1, writeISCSIScsiResponse(conn, bhs, iscsiGood, nil, commandSequence)
	case 0x03: // REQUEST SENSE
		sense := make([]byte, 18)
		sense[0] = 0x70
		return commandSequence + 1, writeISCSIDataIn(conn, bhs, sense, commandSequence)
	case 0x12: // INQUIRY
		if cdb[1]&0x01 != 0 {
			return commandSequence + 1, writeISCSIDataIn(conn, bhs, []byte{cdromDeviceType, 0x80, 0x00, 0x01, 0x1f, 0x00, 0x00, 0x00}, commandSequence)
		}
		return commandSequence + 1, writeISCSIDataIn(conn, bhs, iscsiInquiryData(), commandSequence)
	case 0x25: // READ CAPACITY(10)
		data := make([]byte, 8)
		binary.BigEndian.PutUint32(data[0:4], uint32(volume.blocks-1))
		binary.BigEndian.PutUint32(data[4:8], iscsiBlockSize)
		return commandSequence + 1, writeISCSIDataIn(conn, bhs, data, commandSequence)
	case 0x9e: // SERVICE ACTION IN(16): READ CAPACITY(16)
		if cdb[1]&0x1f != 0x10 {
			return commandSequence + 1, writeISCSIScsiResponse(conn, bhs, iscsiCheckCondition, iscsiInvalidOpcode, commandSequence)
		}
		data := make([]byte, 32)
		binary.BigEndian.PutUint64(data[0:8], uint64(volume.blocks-1))
		binary.BigEndian.PutUint32(data[8:12], iscsiBlockSize)
		return commandSequence + 1, writeISCSIDataIn(conn, bhs, data, commandSequence)
	case 0xa0: // REPORT LUNS: a single LUN, numbered zero
		data := make([]byte, 16)
		binary.BigEndian.PutUint32(data[0:4], 16)
		return commandSequence + 1, writeISCSIDataIn(conn, bhs, data, commandSequence)
	case 0x1a, 0x5a: // MODE SENSE(6)/(10): report no mode pages
		data := make([]byte, 4)
		data[0] = 3
		return commandSequence + 1, writeISCSIDataIn(conn, bhs, data, commandSequence)
	case 0x43: // READ TOC: single track, 2048 byte sectors
		return commandSequence + 1, writeISCSIDataIn(conn, bhs, iscsiTocData(), commandSequence)
	case 0x23: // READ FORMAT CAPACITIES: 2048 byte blocks only
		data := make([]byte, 12)
		binary.BigEndian.PutUint32(data[4:8], uint32(volume.blocks))
		data[9] = 0x08
		return commandSequence + 1, writeISCSIDataIn(conn, bhs, data, commandSequence)
	case 0x28, 0xa8, 0x88, 0x08: // READ(10), READ(12), READ(16), READ(6)
		lba, length, ok := parseISCSIRead(cdb)
		if !ok || lba < 0 || length <= 0 || lba+length > volume.blocks {
			return commandSequence + 1, writeISCSIScsiResponse(conn, bhs, iscsiCheckCondition, iscsiLbaOutOfRange, commandSequence)
		}
		if err := streamISCSIRead(conn, bhs, volume, lba, length, commandSequence); err != nil {
			return commandSequence, err
		}
		return commandSequence + 1, writeISCSIScsiResponse(conn, bhs, iscsiGood, nil, commandSequence)
	default:
		// Windows sends MMC commands this target does not implement; logging the opcode keeps
		// the gap visible instead of surfacing as "disc not readable".
		iscsiDebug.Debug("iscsi unsupported scsi", "opcode", fmt.Sprintf("%#x", cdb[0]), "cdb", fmt.Sprintf("%x", cdb))
		return commandSequence + 1, writeISCSIScsiResponse(conn, bhs, iscsiCheckCondition, iscsiInvalidOpcode, commandSequence)
	}
}

func parseISCSIRead(cdb []byte) (lba int64, blocks int64, ok bool) {
	switch cdb[0] {
	case 0x08:
		return int64(uint32(cdb[1])&0x1f)<<16 | int64(binary.BigEndian.Uint16(cdb[2:4])), int64(cdb[4]), cdb[4] != 0
	case 0x28:
		return int64(binary.BigEndian.Uint32(cdb[2:6])), int64(binary.BigEndian.Uint16(cdb[7:9])), true
	case 0xa8:
		return int64(binary.BigEndian.Uint32(cdb[2:6])), int64(binary.BigEndian.Uint32(cdb[6:10])), true
	case 0x88:
		return int64(binary.BigEndian.Uint64(cdb[2:10])), int64(binary.BigEndian.Uint32(cdb[10:14])), true
	default:
		return 0, 0, false
	}
}

func streamISCSIRead(conn net.Conn, command []byte, volume *iscsiVolume, lba, blocks int64, commandSequence uint32) error {
	remaining := blocks * iscsiBlockSize
	offset := lba * iscsiBlockSize
	dataSequence := uint32(0)
	buffer := make([]byte, iscsiMaxDataIn)
	for remaining > 0 {
		chunk := int64(len(buffer))
		if remaining < chunk {
			chunk = remaining
		}
		n, err := volume.file.ReadAt(buffer[:chunk], offset)
		if err != nil && err != io.EOF {
			return err
		}
		if n == 0 {
			return io.ErrUnexpectedEOF
		}
		last := int64(n) == remaining
		if err := writeISCSIDataInChunk(conn, command, buffer[:n], commandSequence, dataSequence, last); err != nil {
			return err
		}
		dataSequence++
		offset += int64(n)
		remaining -= int64(n)
	}
	return nil
}

func iscsiInquiryData() []byte {
	data := make([]byte, 36)
	data[0] = cdromDeviceType
	data[1] = 0x80 // removable medium
	data[2] = 0x05 // SPC-3
	data[3] = 0x02
	data[4] = 31
	copy(data[8:16], "NETBOOT ")
	copy(data[16:32], "ISO CD-ROM      ")
	copy(data[32:36], "1.0 ")
	return data
}

func iscsiTocData() []byte {
	data := make([]byte, 20)
	binary.BigEndian.PutUint16(data[0:2], 18)
	data[2] = 1
	data[5] = 1
	data[6] = 0x14
	data[7] = 0x01
	return data
}

func readISCSIData(conn net.Conn, bhs []byte) ([]byte, error) {
	length := int(bhs[5])<<16 | int(bhs[6])<<8 | int(bhs[7])
	ahs := int(bhs[4]) * 4
	if ahs > 0 {
		if _, err := io.CopyN(io.Discard, conn, int64(ahs)); err != nil {
			return nil, err
		}
	}
	if length <= 0 {
		return nil, nil
	}
	data := make([]byte, length)
	if _, err := io.ReadFull(conn, data); err != nil {
		return nil, err
	}
	padding := (4 - length%4) % 4
	if padding > 0 {
		if _, err := io.CopyN(io.Discard, conn, int64(padding)); err != nil {
			return nil, err
		}
	}
	return data, nil
}

func iscsiTextValue(data []byte, key string) string {
	for _, field := range strings.Split(string(data), "\x00") {
		if strings.HasPrefix(strings.ToLower(field), strings.ToLower(key)+"=") {
			return field[len(key)+1:]
		}
	}
	return ""
}

func writeISCSILoginResponse(conn net.Conn, request []byte, status byte) error {
	params := []string{
		"HeaderDigest=None",
		"DataDigest=None",
		"MaxRecvDataSegmentLength=" + strconv.Itoa(iscsiMaxSegment),
		"MaxBurstLength=" + strconv.Itoa(iscsiMaxSegment),
		"FirstBurstLength=65536",
		"InitialR2T=Yes",
		"ImmediateData=No",
		"DefaultTime2Wait=2",
		"DefaultTime2Retain=20",
		"ErrorRecoveryLevel=0",
	}
	payload := []byte(strings.Join(params, "\x00") + "\x00")
	bhs := make([]byte, 48)
	bhs[0] = iscsiOpLoginResp
	// RFC 7143: byte 1 packs T (0x80), C (0x40), NSG (bits 3-2) and CSG (bits 1-0).
	// Answer every stage with "transit to full feature phase" so iPXE cannot stall in the
	// security negotiation stage, which is what made every URI look invalid.
	csg := request[1] & 0x03
	bhs[1] = 0x80 | byte(3<<2) | csg
	bhs[8], bhs[9] = request[8], request[9]
	bhs[16], bhs[17], bhs[18], bhs[19] = request[16], request[17], request[18], request[19]
	bhs[36] = status // Status-Class; Status-Detail stays zero
	writeISCSILength(bhs, len(payload))
	if _, err := conn.Write(bhs); err != nil {
		return err
	}
	_, err := conn.Write(padISCSIData(payload))
	return err
}

func writeISCSISimple(conn net.Conn, opcode byte, request []byte) error {
	bhs := make([]byte, 48)
	bhs[0] = opcode
	bhs[1] = 0x80
	copy(bhs[8:16], request[8:16])
	copy(bhs[16:20], request[16:20])
	_, err := conn.Write(bhs)
	return err
}

func writeISCSIScsiResponse(conn net.Conn, request []byte, status byte, sense []byte, commandSequence uint32) error {
	bhs := make([]byte, 48)
	bhs[0] = iscsiOpScsiResp
	bhs[1] = 0x80
	bhs[2] = 0x80
	bhs[3] = status
	copy(bhs[8:16], request[8:16])
	copy(bhs[16:20], request[16:20])
	binary.BigEndian.PutUint32(bhs[24:28], commandSequence)
	binary.BigEndian.PutUint32(bhs[28:32], commandSequence+16)
	if len(sense) > 0 {
		bhs[4] = 0
		writeISCSILength(bhs, len(sense))
	}
	if _, err := conn.Write(bhs); err != nil {
		return err
	}
	if len(sense) > 0 {
		_, err := conn.Write(padISCSIData(sense))
		return err
	}
	return nil
}

func writeISCSIDataIn(conn net.Conn, request []byte, payload []byte, commandSequence uint32) error {
	return writeISCSIDataInChunk(conn, request, payload, commandSequence, 0, true)
}

func writeISCSIDataInChunk(conn net.Conn, request []byte, payload []byte, commandSequence, dataSequence uint32, last bool) error {
	bhs := make([]byte, 48)
	bhs[0] = iscsiOpDataIn
	if last {
		// F only: iPXE completes the task from the separate SCSI Response PDU, and a status
		// bit here would make that response look like a duplicate for a finished task.
		bhs[1] = 0x80
	}
	bhs[2] = 0x80
	copy(bhs[8:16], request[8:16])
	copy(bhs[16:20], request[16:20])
	binary.BigEndian.PutUint32(bhs[24:28], commandSequence)
	binary.BigEndian.PutUint32(bhs[28:32], commandSequence+16)
	binary.BigEndian.PutUint32(bhs[36:40], dataSequence)
	writeISCSILength(bhs, len(payload))
	if _, err := conn.Write(bhs); err != nil {
		return err
	}
	if len(payload) == 0 {
		return nil
	}
	_, err := conn.Write(padISCSIData(payload))
	return err
}

func writeISCSILength(bhs []byte, length int) {
	bhs[4] = 0
	bhs[5] = byte(length >> 16)
	bhs[6] = byte(length >> 8)
	bhs[7] = byte(length)
}

func padISCSIData(payload []byte) []byte {
	padding := (4 - len(payload)%4) % 4
	if padding == 0 {
		return payload
	}
	return append(payload, make([]byte, padding)...)
}
