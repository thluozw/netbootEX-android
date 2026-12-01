package mobilecore

import (
	"encoding/binary"
	"os"
	"path/filepath"
	"testing"
)

// writeTestISO builds the smallest archive that exercises the reader: a primary volume
// descriptor, a root directory holding one file and one sub directory with one file.
func writeTestISO(t *testing.T) string {
	t.Helper()
	image := make([]byte, 24*isoSectorSize)

	pvd := image[16*isoSectorSize:]
	pvd[0] = 1
	copy(pvd[1:6], "CD001")
	writeDirectoryRecord(pvd[156:], "\x00", 18, isoSectorSize, true)

	root := image[18*isoSectorSize:]
	offset := 0
	offset += writeDirectoryRecord(root[offset:], "\x00", 18, isoSectorSize, true)
	offset += writeDirectoryRecord(root[offset:], "\x01", 18, isoSectorSize, true)
	offset += writeDirectoryRecord(root[offset:], "BOOTMGR;1", 20, 4, false)
	offset += writeDirectoryRecord(root[offset:], "BOOT;1", 21, isoSectorSize, true)

	sub := image[21*isoSectorSize:]
	subOffset := 0
	subOffset += writeDirectoryRecord(sub[subOffset:], "\x00", 21, isoSectorSize, true)
	subOffset += writeDirectoryRecord(sub[subOffset:], "\x01", 18, isoSectorSize, true)
	writeDirectoryRecord(sub[subOffset:], "BCD;1", 22, 3, false)

	copy(image[20*isoSectorSize:], "boot")
	copy(image[22*isoSectorSize:], "bcd")

	path := filepath.Join(t.TempDir(), "test.iso")
	if err := os.WriteFile(path, image, 0o600); err != nil {
		t.Fatalf("write iso: %v", err)
	}
	return path
}

func writeDirectoryRecord(buffer []byte, name string, lba, size uint32, directory bool) int {
	recordLength := 33 + len(name)
	if recordLength%2 == 1 {
		recordLength++
	}
	buffer[0] = byte(recordLength)
	binary.LittleEndian.PutUint32(buffer[2:6], lba)
	binary.LittleEndian.PutUint32(buffer[10:14], size)
	if directory {
		buffer[25] = 0x02
	}
	buffer[32] = byte(len(name))
	copy(buffer[33:], name)
	return recordLength
}

func TestISOVolumeFindsNestedFilesCaseInsensitively(t *testing.T) {
	path := writeTestISO(t)
	file, err := os.Open(path)
	if err != nil {
		t.Fatalf("open iso: %v", err)
	}
	defer file.Close()
	volume, err := openISOVolume(file)
	if err != nil {
		t.Fatalf("parse iso: %v", err)
	}

	cases := []struct {
		requested string
		want      string
	}{
		{"bootmgr", "boot"},
		{"BOOTMGR", "boot"},
		{"Boot/BCD", "bcd"},
		{"boot/bcd", "bcd"},
	}
	for _, testCase := range cases {
		entry, err := volume.find(testCase.requested)
		if err != nil {
			t.Fatalf("find %q: %v", testCase.requested, err)
		}
		content := make([]byte, entry.size)
		if _, err := volume.file.ReadAt(content, entry.offset); err != nil {
			t.Fatalf("read %q: %v", testCase.requested, err)
		}
		if string(content) != testCase.want {
			t.Fatalf("find %q = %q, want %q", testCase.requested, content, testCase.want)
		}
	}
}

func TestISOVolumeRejectsMissingAndEscapingPaths(t *testing.T) {
	path := writeTestISO(t)
	file, err := os.Open(path)
	if err != nil {
		t.Fatalf("open iso: %v", err)
	}
	defer file.Close()
	volume, err := openISOVolume(file)
	if err != nil {
		t.Fatalf("parse iso: %v", err)
	}

	if _, err := volume.find("sources/boot.wim"); err == nil {
		t.Fatal("a missing file must not resolve")
	}
	if _, err := volume.find("../bootmgr"); err == nil {
		t.Fatal("a parent reference must not resolve")
	}
	if _, err := volume.find("boot"); err == nil {
		t.Fatal("a directory must not be served as a file")
	}
}

func TestISOVolumeRejectsNonISOData(t *testing.T) {
	path := filepath.Join(t.TempDir(), "not.iso")
	if err := os.WriteFile(path, make([]byte, 32*isoSectorSize), 0o600); err != nil {
		t.Fatalf("write file: %v", err)
	}
	file, err := os.Open(path)
	if err != nil {
		t.Fatalf("open file: %v", err)
	}
	defer file.Close()
	if _, err := openISOVolume(file); err == nil {
		t.Fatal("a file without a volume descriptor must be rejected")
	}
}
