//go:build !linux

package tun

import "errors"

// Open returns an error on non-Linux platforms unless VirtualDevice is used.
func Open(desiredName string, cidr string, mtu int) (Device, error) {
	return nil, errors.New("native kernel TUN is currently supported on Linux; use virtual mode for testing on other OSes")
}
