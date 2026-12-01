package tun

import (
	"fmt"
	"os"
	"syscall"
)

// FDDevice wraps an already-established OS file descriptor (such as Android VpnService Builder.establish().detachFd()
// or iOS NEPacketTunnelFlow) into a tun.Device without invoking privileged ioctl/ip commands.
type FDDevice struct {
	file *os.File
	name string
	mtu  int
}

// WrapFD duplicates and wraps a raw TUN file descriptor passed from Android Kotlin/JNI.
func WrapFD(fd int, name string, mtu int) (*FDDevice, error) {
	if fd < 0 {
		return nil, fmt.Errorf("invalid tun fd: %d", fd)
	}
	if mtu <= 0 {
		mtu = 1380
	}
	dupFD, err := syscall.Dup(fd)
	if err != nil {
		return nil, fmt.Errorf("dup tun fd %d: %w", fd, err)
	}
	_ = syscall.SetNonblock(dupFD, true)
	if name == "" {
		name = "android-tun0"
	}
	return &FDDevice{
		file: os.NewFile(uintptr(dupFD), name),
		name: name,
		mtu:  mtu,
	}, nil
}

func (d *FDDevice) Read(p []byte) (int, error)  { return d.file.Read(p) }
func (d *FDDevice) Write(p []byte) (int, error) { return d.file.Write(p) }
func (d *FDDevice) Close() error                { return d.file.Close() }
func (d *FDDevice) Name() string                { return d.name }
func (d *FDDevice) MTU() int                    { return d.mtu }
