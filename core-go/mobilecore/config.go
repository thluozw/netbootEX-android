package mobilecore

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
)

const (
	ModeProxy = "proxy"
	ModeDHCP  = "dhcp"

	// DefaultIscsiPort is the well-known iSCSI port; iPXE sanboot connects to it unmodified.
	DefaultIscsiPort = 3260
	// IscsiIQNPrefix names the targets this core publishes, one per library archive.
	IscsiIQNPrefix = "iqn.2025-12.io.thluozw.netbootex"
	// DefaultSmbPort is the only port WinPE's "net use" will dial.
	DefaultSmbPort = 445
)

// scriptNames are served from config.ipxeScript instead of the device root.
var scriptNames = []string{"autoexec.ipxe", "boot.ipxe"}

func isScriptName(name string) bool {
	for _, script := range scriptNames {
		if name == script {
			return true
		}
	}
	return false
}

type config struct {
	ListenIP     string     `json:"listenIp"`
	AdvertiseIP  string     `json:"advertiseIp"`
	Mode         string     `json:"mode"`
	Root         string     `json:"root"`
	LibraryRoot  string     `json:"libraryRoot"`
	HTTPPort     int        `json:"httpPort"`
	IscsiPort    int        `json:"iscsiPort"`
	SmbPort      int        `json:"smbPort"`
	SmbRoot      string     `json:"smbRoot"`
	SmbShare     string     `json:"smbShare"`
	SmbCredits   int        `json:"smbCredits"`
	BootFile     string     `json:"bootFile"`
	IPXEScript   string     `json:"ipxeScript"`
	MaxTransfers int        `json:"maxTransfers"`
	DHCP         dhcpConfig `json:"dhcp"`
}

type dhcpConfig struct {
	PoolStart    string `json:"poolStart"`
	PoolEnd      string `json:"poolEnd"`
	SubnetMask   string `json:"subnetMask"`
	Router       string `json:"router"`
	DNS          string `json:"dns"`
	LeaseSeconds int    `json:"leaseSeconds"`
}

func parseConfig(raw string) (config, error) {
	var cfg config
	decoder := json.NewDecoder(strings.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&cfg); err != nil {
		return cfg, fmt.Errorf("decode config: %w", err)
	}
	var trailing any
	if err := decoder.Decode(&trailing); err != io.EOF {
		return cfg, errors.New("decode config: trailing data")
	}
	if net.ParseIP(cfg.ListenIP).To4() == nil {
		return cfg, errors.New("listenIp must be an IPv4 address")
	}
	if net.ParseIP(cfg.AdvertiseIP).To4() == nil {
		return cfg, errors.New("advertiseIp must be an IPv4 address")
	}
	if cfg.Mode != ModeProxy && cfg.Mode != ModeDHCP {
		return cfg, errors.New("mode must be proxy or dhcp")
	}
	if cfg.HTTPPort < 1024 || cfg.HTTPPort > 65535 {
		return cfg, errors.New("httpPort must be between 1024 and 65535")
	}
	if cfg.Root == "" {
		return cfg, errors.New("root is required")
	}
	absRoot, err := filepath.Abs(cfg.Root)
	if err != nil {
		return cfg, fmt.Errorf("resolve root: %w", err)
	}
	info, err := os.Stat(absRoot)
	if err != nil {
		return cfg, fmt.Errorf("inspect root: %w", err)
	}
	if !info.IsDir() {
		return cfg, errors.New("root must be a directory")
	}
	cfg.Root = absRoot
	if cfg.LibraryRoot != "" {
		absLibrary, err := filepath.Abs(cfg.LibraryRoot)
		if err != nil {
			return cfg, fmt.Errorf("resolve library root: %w", err)
		}
		libraryInfo, err := os.Stat(absLibrary)
		if err != nil {
			return cfg, fmt.Errorf("inspect library root: %w", err)
		}
		if !libraryInfo.IsDir() {
			return cfg, errors.New("libraryRoot must be a directory")
		}
		cfg.LibraryRoot = absLibrary
	}
	if cfg.IscsiPort == 0 {
		cfg.IscsiPort = DefaultIscsiPort
	}
	if cfg.IscsiPort < 1024 || cfg.IscsiPort > 65535 {
		return cfg, errors.New("iscsiPort must be between 1024 and 65535")
	}
	if cfg.SmbPort == 0 {
		cfg.SmbPort = DefaultSmbPort
	}
	// 445 is itself privileged, so only the usable range matters here.
	if cfg.SmbPort < 1 || cfg.SmbPort > 65535 {
		return cfg, errors.New("smbPort must be between 1 and 65535")
	}
	if cfg.SmbRoot != "" {
		absSmb, err := filepath.Abs(cfg.SmbRoot)
		if err != nil {
			return cfg, fmt.Errorf("resolve smb root: %w", err)
		}
		smbInfo, err := os.Stat(absSmb)
		if err != nil {
			return cfg, fmt.Errorf("inspect smb root: %w", err)
		}
		if !smbInfo.IsDir() {
			return cfg, errors.New("smbRoot must be a directory")
		}
		cfg.SmbRoot = absSmb
	}
	if cfg.SmbCredits == 0 {
		cfg.SmbCredits = DefaultSMBCredits
	}
	if cfg.SmbCredits < 1 || cfg.SmbCredits > 65535 {
		return cfg, errors.New("smbCredits must be between 1 and 65535")
	}
	if cfg.MaxTransfers == 0 {
		cfg.MaxTransfers = 16
	}
	if cfg.MaxTransfers < 1 || cfg.MaxTransfers > 64 {
		return cfg, errors.New("maxTransfers must be between 1 and 64")
	}
	// Left empty on purpose: bootFileFor resolves it from the client architecture.
	if cfg.IPXEScript == "" {
		cfg.IPXEScript = defaultIPXEScript(cfg)
	}
	if cfg.Mode == ModeDHCP {
		if err := validateDHCP(&cfg.DHCP, cfg.AdvertiseIP); err != nil {
			return cfg, err
		}
	}
	return cfg, nil
}

func validateDHCP(cfg *dhcpConfig, advertiseIP string) error {
	start := net.ParseIP(cfg.PoolStart).To4()
	end := net.ParseIP(cfg.PoolEnd).To4()
	mask := net.ParseIP(cfg.SubnetMask).To4()
	if start == nil || end == nil || mask == nil {
		return errors.New("DHCP poolStart, poolEnd and subnetMask must be IPv4 addresses")
	}
	if ipToUint(start) > ipToUint(end) {
		return errors.New("DHCP poolStart must not be greater than poolEnd")
	}
	if ipToUint(end)-ipToUint(start) > 4095 {
		return errors.New("DHCP pool must contain at most 4096 addresses")
	}
	ones, bits := net.IPMask(mask).Size()
	server := net.ParseIP(advertiseIP).To4()
	if bits != 32 || ones < 1 || ones > 30 || server == nil {
		return errors.New("invalid DHCP subnet mask or server address")
	}
	network := ipToUint(server) & ipToUint(mask)
	broadcast := network | ^ipToUint(mask)
	if ipToUint(start) <= network || ipToUint(end) >= broadcast ||
		(ipToUint(server) >= ipToUint(start) && ipToUint(server) <= ipToUint(end)) {
		return errors.New("DHCP pool must be on the server subnet and exclude reserved addresses")
	}
	if (cfg.Router != "" && net.ParseIP(cfg.Router).To4() == nil) || (cfg.DNS != "" && net.ParseIP(cfg.DNS).To4() == nil) {
		return errors.New("DHCP router and dns must be IPv4 addresses")
	}
	if cfg.LeaseSeconds == 0 {
		cfg.LeaseSeconds = 86400
	}
	if cfg.LeaseSeconds < 60 || cfg.LeaseSeconds > 604800 {
		return errors.New("DHCP leaseSeconds must be between 60 and 604800")
	}
	return nil
}

func defaultIPXEScript(cfg config) string {
	return fmt.Sprintf("#!ipxe\necho NetBoot is running at http://%s:%d/\nshell\n", cfg.AdvertiseIP, cfg.HTTPPort)
}
