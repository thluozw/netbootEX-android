// Command winmount prepares a Windows installation source inside WinPE without any
// third-party driver: it carves a scratch partition on an empty disk, streams the ISO from
// the NetBoot server over HTTP, attaches it as a CD drive through the Windows virtual disk
// API, and starts setup from the mounted media.
package main

import (
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

const (
	virtualStorageDeviceISO = 1
	virtualStorageDeviceVHD = 2
	// OPEN_VIRTUAL_DISK_VERSION_1 and ATTACH_VIRTUAL_DISK_VERSION_1 are plain enum values.
	openVirtualDiskVersion1 = 1
	attachVersion1          = 1
	attachFlagReadOnly      = 0x00000001
	// Without PERMANENT_LIFETIME the attachment ends as soon as this process exits, which is
	// exactly when setup would look for the media.
	attachFlagPermanent = 0x00000004
	accessRead          = 0x00010000

	// DRIVE_LAYOUT_INFORMATION_EX: 24-byte header, then fixed 144-byte entries.
	driveLayoutHeaderSize = 24
	layoutEntryStride     = 144
	// CTL_CODE(IOCTL_DISK_BASE, fn, METHOD_BUFFERED, FILE_READ_ACCESS) carries 0x4000.
	ioctlDiskGetLength = 0x0007405C
	ioctlDiskGetLayout = 0x00074050
)

// microsoftVendorId is VIRTUAL_STORAGE_TYPE_VENDOR_MICROSOFT {ec984aec-a0f9-47e9-901f-71415a66345b}.
var microsoftVendorId = [16]byte{0xEC, 0x98, 0x4A, 0xEC, 0xF9, 0xA0, 0xE9, 0x47, 0x90, 0x1F, 0x71, 0x41, 0x5A, 0x66, 0x34, 0x5B}

type virtualStorageType struct {
	DeviceID uint32
	VendorID [16]byte
}

type openVirtualDiskParameters struct {
	Version uint32
	Depth   uint32
}

type attachVirtualDiskParameters struct {
	Version  uint32
	Reserved uint32
}

var (
	kernel32       = syscall.NewLazyDLL("kernel32.dll")
	virtDisk       = syscall.NewLazyDLL("VirtDisk.dll")
	procOpenDisk   = virtDisk.NewProc("OpenVirtualDisk")
	procAttachDisk = virtDisk.NewProc("AttachVirtualDisk")
	logFile        *os.File
)

func logf(format string, args ...any) {
	line := fmt.Sprintf(format, args...)
	fmt.Println(line)
	if logFile != nil {
		fmt.Fprintln(logFile, line)
		_ = logFile.Sync()
	}
}

func run(name string, args ...string) int {
	command := exec.Command(name, args...)
	output, err := command.CombinedOutput()
	logf("$ %s %s", name, strings.Join(args, " "))
	if len(output) > 0 {
		logf("%s", strings.TrimSpace(string(output)))
	}
	if err != nil {
		return -1
	}
	return 0
}

func main() {
	server := flag.String("server", "", "http://host:port of the NetBoot server")
	archive := flag.String("iso", "", "library archive served at /iso/<archive>")
	disk := flag.Int("disk", -1, "disk number to use for the scratch partition; -1 picks an empty disk")
	letter := flag.String("letter", "T", "drive letter for the scratch partition")
	logPath := flag.String("log", "X:\\winmount.log", "log file")
	detach := flag.Bool("detach", false, "start setup and return instead of waiting for it")
	selftest := flag.String("selftest", "", "attach this image, report the media, and exit")
	device := flag.String("device", "iso", "selftest device type: iso or vhd")
	flag.Parse()

	if file, err := os.OpenFile(*logPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o644); err == nil {
		logFile = file
		defer file.Close()
	}
	logf("winmount start server=%q iso=%q disk=%d", *server, *archive, *disk)

	if *selftest != "" {
		deviceID := uint32(virtualStorageDeviceISO)
		if *device == "vhd" {
			deviceID = virtualStorageDeviceVHD
		}
		if err := attachImage(*selftest, deviceID); err != nil {
			logf("selftest attach failed: %v", err)
			os.Exit(1)
		}
		if media := findMedia(); media != "" {
			logf("selftest media at %s", media)
		} else {
			logf("selftest attached but no media found")
		}
		return
	}
	if *server == "" || *archive == "" {
		logf("missing -server or -iso")
		os.Exit(2)
	}

	url := strings.TrimSuffix(*server, "/") + "/iso/" + *archive
	sizeBytes, err := remoteSize(url)
	if err != nil {
		logf("sizing the image failed: %v", err)
		os.Exit(1)
	}
	logf("image is %d MiB", sizeBytes>>20)

	scratch := *letter + ":\\"
	if existing := findScratchVolume(); existing != "" {
		logf("reusing the existing scratch volume %s", existing)
		scratch = existing
	}
	if _, statErr := os.Stat(scratch); statErr != nil {
		target := *disk
		if target < 0 {
			logf("pass -disk N: the helper never guesses which disk to repartition")
			os.Exit(1)
		}
		empty, detail := diskHasNoPartitions(target)
		logf("disk %d check:\n%s", target, strings.TrimSpace(detail))
		if !empty {
			logf("disk %d already has partitions; refusing to repartition it", target)
			os.Exit(1)
		}
		logf("using disk %d for the scratch partition", target)
		mountMB := (sizeBytes >> 20) + 512
		script := filepath.Join(os.TempDir(), "nbx-disk.txt")
		body := "select disk " + fmt.Sprint(target) + "\r\n" +
			"create partition primary size=" + fmt.Sprint(mountMB) + "\r\n" +
			"format fs=ntfs quick label=NETBOOT\r\n" +
			"assign letter=" + *letter + "\r\n"
		if writeErr := os.WriteFile(script, []byte(body), 0o644); writeErr != nil {
			logf("write diskpart script: %v", writeErr)
			os.Exit(1)
		}
		if code := run("diskpart.exe", "/s", script); code != 0 {
			logf("diskpart returned %d; checking whether %s appeared anyway", code, scratch)
		}
	}
	if _, statErr := os.Stat(scratch); statErr != nil {
		logf("scratch volume %s is not available: %v", scratch, statErr)
		os.Exit(1)
	}
	logf("scratch volume %s ready", scratch)

	image := filepath.Join(scratch, "netboot.iso")
	if info, statErr := os.Stat(image); statErr == nil && info.Size() == sizeBytes {
		logf("reusing the already downloaded image (%d MiB)", info.Size()>>20)
	} else if err := download(url, image); err != nil {
		logf("download failed: %v", err)
		os.Exit(1)
	}
	if err := attachImage(image, virtualStorageDeviceISO); err != nil {
		logf("attach failed: %v", err)
		os.Exit(1)
	}
	media := findMedia()
	if media == "" {
		logf("no drive with sources\\install.wim found")
		os.Exit(1)
	}
	for letter := byte('C'); letter <= byte('Z'); letter++ {
		root := string(rune(letter)) + ":\\"
		if _, statErr := os.Stat(root); statErr != nil {
			continue
		}
		_, hasMedia := os.Stat(filepath.Join(root, "sources", "install.wim"))
		logf("drive %s present, install.wim: %v", root, hasMedia == nil)
	}
	logf("install media at %s", media)
	// Setup must be started from the WinPE image itself: the bootstrap on the media root is the
	// autorun launcher for an installed Windows and fails inside PE. The PE setup enumerates the
	// optical drives, so the newly attached media is what it will install from.
	setup := `X:\\setup.exe`
	if _, statErr := os.Stat(setup); statErr != nil {
		setup = filepath.Join(media, `sources\\setup.exe`)
	}
	logf("launching %s", setup)
	command := exec.Command(setup)
	command.Dir = media
	if *detach {
		if err := command.Start(); err != nil {
			logf("setup start failed: %v", err)
			os.Exit(1)
		}
		logf("setup started (pid %d)", command.Process.Pid)
		return
	}
	if err := command.Wait(); err != nil {
		logf("setup exit: %v", err)
	}
	logf("winmount done")
}

// findScratchVolume returns the root of a volume labelled NETBOOT, which is the partition an
// earlier run created. Label matching is locale independent and cannot pick an operator
// volume that we did not format ourselves.
func findScratchVolume() string {
	volumeLabel := kernel32.NewProc("GetVolumeInformationW")
	for letter := byte('C'); letter <= byte('Z'); letter++ {
		root := string(rune(letter)) + ":\\"
		if _, err := os.Stat(root); err != nil {
			continue
		}
		rootPointer, err := syscall.UTF16PtrFromString(root)
		if err != nil {
			continue
		}
		label := make([]uint16, 32)
		var serial, maxComponent, flags uint32
		status, _, _ := volumeLabel.Call(
			uintptr(unsafe.Pointer(rootPointer)),
			uintptr(unsafe.Pointer(&label[0])),
			uintptr(len(label)),
			uintptr(unsafe.Pointer(&serial)),
			uintptr(unsafe.Pointer(&maxComponent)),
			uintptr(unsafe.Pointer(&flags)),
			0,
			0,
		)
		if status == 0 {
			continue
		}
		if strings.EqualFold(syscall.UTF16ToString(label), "NETBOOT") {
			return root
		}
	}
	return ""
}

// remoteSize asks the server for the image length without downloading it.
func remoteSize(url string) (int64, error) {
	response, err := http.Head(url)
	if err != nil {
		return 0, err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return 0, fmt.Errorf("server returned %s", response.Status)
	}
	return response.ContentLength, nil
}

func download(url, target string) error {
	logf("downloading %s", url)
	response, err := http.Get(url)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("server returned %s", response.Status)
	}
	file, err := os.Create(target)
	if err != nil {
		return err
	}
	defer file.Close()
	buffer := make([]byte, 1<<20)
	var total int64
	started := time.Now()
	lastReport := started
	for {
		n, readErr := response.Body.Read(buffer)
		if n > 0 {
			if _, writeErr := file.Write(buffer[:n]); writeErr != nil {
				return writeErr
			}
			total += int64(n)
			if time.Since(lastReport) > 5*time.Second {
				lastReport = time.Now()
				elapsed := lastReport.Sub(started).Seconds()
				logf("downloaded %d MiB (%.1f MiB/s)", total>>20, float64(total)/(1<<20)/elapsed)
			}
		}
		if readErr == io.EOF {
			break
		}
		if readErr != nil {
			return readErr
		}
	}
	logf("download finished: %d MiB", total>>20)
	return nil
}

func attachImage(path string, deviceID uint32) error {
	storage := virtualStorageType{DeviceID: deviceID, VendorID: microsoftVendorId}
	pathPointer, err := syscall.UTF16PtrFromString(path)
	if err != nil {
		return err
	}
	parameters := openVirtualDiskParameters{Version: openVirtualDiskVersion1, Depth: 1}
	var handle syscall.Handle
	status, _, _ := procOpenDisk.Call(
		uintptr(unsafe.Pointer(&storage)),
		uintptr(unsafe.Pointer(pathPointer)),
		uintptr(accessRead),
		uintptr(0),
		uintptr(unsafe.Pointer(&parameters)),
		uintptr(unsafe.Pointer(&handle)),
	)
	if status != 0 {
		return fmt.Errorf("OpenVirtualDisk failed with %d", status)
	}
	attach := attachVirtualDiskParameters{Version: attachVersion1}
	status, _, _ = procAttachDisk.Call(
		uintptr(handle),
		0,
		uintptr(attachFlagReadOnly|attachFlagPermanent),
		0,
		uintptr(unsafe.Pointer(&attach)),
		0,
	)
	if status != 0 {
		return fmt.Errorf("AttachVirtualDisk failed with %d", status)
	}
	logf("AttachVirtualDisk ok for %s", path)
	return nil
}

// diskHasNoPartitions guards the destructive step: a disk that already carries partitions is
// never repartitioned, because it may hold the operator system.
func diskHasNoPartitions(index int) (bool, string) {
	script := filepath.Join(os.TempDir(), "nbx-check.txt")
	body := "select disk " + fmt.Sprint(index) + "\r\n" + "list partition\r\n" + "exit\r\n"
	if err := os.WriteFile(script, []byte(body), 0o644); err != nil {
		return false, err.Error()
	}
	command := exec.Command("diskpart.exe", "/s", script)
	output, _ := command.CombinedOutput()
	text := string(output)
	rows := partitionRow.FindAllString(text, -1)
	return len(rows) == 0, text
}

// partitionRow matches a data row of "list partition" in either the English or the Chinese
// DiskPart build.
// partitionRow matches the data rows of "list partition". DiskPart is localized and its
// output encoding follows the PE language, so the marker is the size unit that only real
// partition rows carry.
var partitionRow = regexp.MustCompile(`(?i)\b\d+(?:[.,]\d+)?\s*(?:B|KB|MB|GB|TB)\b`)

// findMedia waits for the mounted disc to appear and returns the drive with the installation
// files.
func findMedia() string {
	deadline := time.Now().Add(90 * time.Second)
	for time.Now().Before(deadline) {
		for letter := byte('C'); letter <= byte('Z'); letter++ {
			root := string(rune(letter)) + ":\\"
			if _, err := os.Stat(filepath.Join(root, "sources", "install.wim")); err == nil {
				return root
			}
		}
		time.Sleep(2 * time.Second)
	}
	return ""
}
