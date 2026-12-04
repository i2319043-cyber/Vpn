//go:build linux

package tun

import (
	"fmt"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"unsafe"
)

const (
	cIFFTUN   = 0x0001
	cIFFNOPI  = 0x1000
	cTUNSETIFF = 0x400454ca
)

type ifReq struct {
	Name  [16]byte
	Flags uint16
	pad   [22]byte
}

// LinuxTUN implements Device over /dev/net/tun on Linux.
type LinuxTUN struct {
	file *os.File
	name string
	mtu  int
}

// Open creates and configures a Linux TUN interface.
// cidr example: "10.8.0.1/24".
func Open(desiredName string, cidr string, mtu int) (*LinuxTUN, error) {
	if mtu <= 0 {
		mtu = 1380
	}
	fd, err := syscall.Open("/dev/net/tun", os.O_RDWR|syscall.O_CLOEXEC, 0)
	if err != nil {
		return nil, fmt.Errorf("open /dev/net/tun: %w", err)
	}

	var req ifReq
	req.Flags = cIFFTUN | cIFFNOPI
	if desiredName != "" {
		copy(req.Name[:15], desiredName)
	}

	_, _, errno := syscall.Syscall(
		syscall.SYS_IOCTL,
		uintptr(fd),
		uintptr(cTUNSETIFF),
		uintptr(unsafe.Pointer(&req)),
	)
	if errno != 0 {
		_ = syscall.Close(fd)
		return nil, fmt.Errorf("ioctl TUNSETIFF (%s): %w", desiredName, errno)
	}

	actualName := strings.TrimRight(string(req.Name[:]), "\x00")
	if err := syscall.SetNonblock(fd, true); err != nil {
		_ = syscall.Close(fd)
		return nil, fmt.Errorf("set nonblock on %s: %w", actualName, err)
	}

	f := os.NewFile(uintptr(fd), "/dev/net/tun")
	dev := &LinuxTUN{
		file: f,
		name: actualName,
		mtu:  mtu,
	}

	if cidr != "" {
		if err := configureInterface(actualName, cidr, mtu); err != nil {
			_ = f.Close()
			return nil, err
		}
	}

	return dev, nil
}

func configureInterface(name, cidr string, mtu int) error {
	// Flush any stale addresses if interface persisted
	_ = runIP("addr", "flush", "dev", name)
	if err := runIP("addr", "add", cidr, "dev", name); err != nil {
		return fmt.Errorf("ip addr add %s dev %s: %w", cidr, name, err)
	}
	if err := runIP("link", "set", "dev", name, "mtu", fmt.Sprintf("%d", mtu), "up"); err != nil {
		return fmt.Errorf("ip link set %s up: %w", name, err)
	}
	return nil
}

func runIP(args ...string) error {
	cmd := exec.Command("ip", args...)
	if os.Geteuid() != 0 {
		// Fallback to sudo -n if running unprivileged with passwordless sudo
		sudoArgs := append([]string{"-n", "ip"}, args...)
		cmd = exec.Command("sudo", sudoArgs...)
	}
	out, err := cmd.CombinedOutput()
	if err != nil {
		return fmt.Errorf("%v (%s)", err, strings.TrimSpace(string(out)))
	}
	return nil
}

func (t *LinuxTUN) Read(p []byte) (int, error) {
	return t.file.Read(p)
}

func (t *LinuxTUN) Write(p []byte) (int, error) {
	return t.file.Write(p)
}

func (t *LinuxTUN) Close() error {
	return t.file.Close()
}

func (t *LinuxTUN) Name() string {
	return t.name
}

func (t *LinuxTUN) MTU() int {
	return t.mtu
}
