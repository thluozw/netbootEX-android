package mobilecore

import (
	"bytes"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
)

// ISO9660 is the only structure shared by every bootable image we serve: Windows setup
// media carry both UDF and an ISO9660 bridge, and Linux ISO/hybrid images are plain
// ISO9660. Reading the bridge lets wimboot fetch boot.wim straight out of the archive
// instead of unpacking gigabytes into app storage.
const isoSectorSize = 2048

var errISOFormat = errors.New("not an ISO9660 image")

type isoVolume struct {
	file     *os.File
	rootLBA  uint32
	rootSize uint32
}

type isoFile struct {
	offset int64
	size   int64
}

func openISOVolume(file *os.File) (*isoVolume, error) {
	pvd := make([]byte, isoSectorSize)
	if _, err := file.ReadAt(pvd, 16*isoSectorSize); err != nil {
		return nil, fmt.Errorf("%w: read volume descriptor: %v", errISOFormat, err)
	}
	if string(pvd[1:6]) != "CD001" || pvd[0] != 1 {
		return nil, errISOFormat
	}
	record := pvd[156:]
	if len(record) < 34 || record[0] < 34 {
		return nil, errISOFormat
	}
	return &isoVolume{
		file:     file,
		rootLBA:  binary.LittleEndian.Uint32(record[2:6]),
		rootSize: binary.LittleEndian.Uint32(record[10:14]),
	}, nil
}

// find resolves a slash separated path case-insensitively, ignoring the ;1 version suffix
// that ISO9660 appends to file names.
func (v *isoVolume) find(requested string) (isoFile, error) {
	parts := splitISOPath(requested)
	if len(parts) == 0 {
		return isoFile{}, errors.New("empty iso path")
	}
	lba, size := v.rootLBA, v.rootSize
	for index, part := range parts {
		entries, err := v.readDirectory(lba, size)
		if err != nil {
			return isoFile{}, err
		}
		entry, ok := entries[strings.ToUpper(part)]
		if !ok {
			return isoFile{}, os.ErrNotExist
		}
		isLast := index == len(parts)-1
		if isLast {
			if entry.isDirectory {
				return isoFile{}, errors.New("requested iso path is a directory")
			}
			return isoFile{offset: int64(entry.lba) * isoSectorSize, size: int64(entry.size)}, nil
		}
		if !entry.isDirectory {
			return isoFile{}, os.ErrNotExist
		}
		lba, size = entry.lba, entry.size
	}
	return isoFile{}, os.ErrNotExist
}

type isoEntry struct {
	lba         uint32
	size        uint32
	isDirectory bool
}

func (v *isoVolume) readDirectory(lba, size uint32) (map[string]isoEntry, error) {
	if size == 0 || size > 1<<24 {
		return nil, errISOFormat
	}
	raw := make([]byte, size)
	if _, err := v.file.ReadAt(raw, int64(lba)*isoSectorSize); err != nil {
		return nil, fmt.Errorf("%w: read directory: %v", errISOFormat, err)
	}
	entries := make(map[string]isoEntry)
	for offset := 0; offset < len(raw); {
		length := int(raw[offset])
		// A zero length record marks the rest of the sector as padding.
		if length == 0 {
			offset = (offset/isoSectorSize + 1) * isoSectorSize
			continue
		}
		if offset+length > len(raw) || length < 34 {
			return nil, errISOFormat
		}
		nameLength := int(raw[offset+32])
		if offset+33+nameLength > len(raw) {
			return nil, errISOFormat
		}
		name := string(bytes.TrimSpace(raw[offset+33 : offset+33+nameLength]))
		flags := raw[offset+25]
		entry := isoEntry{
			lba:         binary.LittleEndian.Uint32(raw[offset+2 : offset+6]),
			size:        binary.LittleEndian.Uint32(raw[offset+10 : offset+14]),
			isDirectory: flags&0x02 != 0,
		}
		switch name {
		case "\x00", "\x01":
			// Self and parent records point at directories we already walked.
		default:
			entries[normaliseISOName(name)] = entry
		}
		offset += length
	}
	return entries, nil
}

func normaliseISOName(name string) string {
	if index := strings.IndexByte(name, ';'); index >= 0 {
		name = name[:index]
	}
	name = strings.TrimSuffix(name, ".")
	return strings.ToUpper(name)
}

func splitISOPath(requested string) []string {
	normalised := strings.ReplaceAll(requested, "\\", "/")
	var parts []string
	for _, part := range strings.Split(normalised, "/") {
		if part == "" || part == "." {
			continue
		}
		if part == ".." {
			return nil
		}
		parts = append(parts, part)
	}
	return parts
}

// sectionReadSeeker exposes a byte range of the archive as a seekable file so
// http.ServeContent can answer Range requests without unpacking anything.
func (v *isoVolume) section(entry isoFile) io.ReadSeeker {
	return io.NewSectionReader(v.file, entry.offset, entry.size)
}
