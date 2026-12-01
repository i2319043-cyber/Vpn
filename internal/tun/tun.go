package tun

import "io"

// Device represents a virtual Layer-3 network interface (real OS TUN or in-memory loopback).
type Device interface {
	io.ReadWriteCloser
	Name() string
	MTU() int
}
