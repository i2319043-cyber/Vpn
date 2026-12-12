package engine

import (
	"crypto/rand"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync"
	"time"
)

// wsBinaryConn wraps a net.Conn after an HTTP 101 WebSocket upgrade into a standard
// RFC 6455 binary WebSocket frame stream (masked client->server, unmasked server->client)
// so strict WebSocket proxies (localhost.run, Pinggy, Cloudflare, Nginx) forward frames cleanly!
type wsBinaryConn struct {
	net.Conn
	r        io.Reader
	isClient bool
	writeMu  sync.Mutex
	leftover []byte
}

func newWSBinaryConn(conn net.Conn, reader io.Reader, isClient bool) net.Conn {
	if reader == nil {
		reader = conn
	}
	return &wsBinaryConn{
		Conn:     conn,
		r:        reader,
		isClient: isClient,
	}
}

func (w *wsBinaryConn) Write(payload []byte) (int, error) {
	if len(payload) == 0 {
		return 0, nil
	}
	w.writeMu.Lock()
	defer w.writeMu.Unlock()

	length := len(payload)
	hdr := make([]byte, 0, 14+length)
	// FIN=1 (0x80) | Opcode=2 Binary (0x02) -> 0x82
	hdr = append(hdr, 0x82)

	maskBit := byte(0)
	if w.isClient {
		maskBit = 0x80
	}

	switch {
	case length <= 125:
		hdr = append(hdr, maskBit|byte(length))
	case length <= 65535:
		hdr = append(hdr, maskBit|126, byte(length>>8), byte(length))
	default:
		var ext [8]byte
		binary.BigEndian.PutUint64(ext[:], uint64(length))
		hdr = append(hdr, maskBit|127)
		hdr = append(hdr, ext[:]...)
	}

	if w.isClient {
		var maskKey [4]byte
		_, _ = rand.Read(maskKey[:])
		hdr = append(hdr, maskKey[:]...)
		masked := make([]byte, length)
		for i := 0; i < length; i++ {
			masked[i] = payload[i] ^ maskKey[i&3]
		}
		hdr = append(hdr, masked...)
	} else {
		hdr = append(hdr, payload...)
	}

	_ = w.Conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	if err := writeWSBytes(w.Conn, hdr); err != nil {
		return 0, err
	}
	return length, nil
}

// SendPing writes an RFC 6455 control ping. This keeps liveness traffic at the WebSocket
// layer, separately from encrypted AstraVPN binary frames.
func (w *wsBinaryConn) SendPing(data []byte) error {
	return w.writeControlFrame(0x09, data)
}

func (w *wsBinaryConn) sendPong(data []byte) error {
	return w.writeControlFrame(0x0A, data)
}

func (w *wsBinaryConn) writeControlFrame(opcode byte, data []byte) error {
	if len(data) > 125 {
		return errors.New("websocket control frame exceeds 125 bytes")
	}
	if opcode != 0x09 && opcode != 0x0A {
		return errors.New("invalid websocket control opcode")
	}
	w.writeMu.Lock()
	defer w.writeMu.Unlock()

	maskBit := byte(0)
	if w.isClient {
		maskBit = 0x80
	}
	frame := []byte{0x80 | opcode, maskBit | byte(len(data))}
	if w.isClient {
		var mask [4]byte
		if _, err := rand.Read(mask[:]); err != nil {
			return err
		}
		frame = append(frame, mask[:]...)
		for i := range data {
			frame = append(frame, data[i]^mask[i&3])
		}
	} else {
		frame = append(frame, data...)
	}

	_ = w.Conn.SetWriteDeadline(time.Now().Add(10 * time.Second))
	return writeWSBytes(w.Conn, frame)
}

func writeWSBytes(conn net.Conn, data []byte) error {
	for len(data) > 0 {
		n, err := conn.Write(data)
		if err != nil {
			return err
		}
		if n <= 0 {
			return io.ErrNoProgress
		}
		data = data[n:]
	}
	return nil
}

func (w *wsBinaryConn) Read(p []byte) (int, error) {
	if len(w.leftover) > 0 {
		n := copy(p, w.leftover)
		w.leftover = w.leftover[n:]
		return n, nil
	}

	for {
		var b2 [2]byte
		if _, err := io.ReadFull(w.r, b2[:]); err != nil {
			return 0, err
		}
		opcode := b2[0] & 0x0F
		masked := (b2[1] & 0x80) != 0
		payloadLen := uint64(b2[1] & 0x7F)

		if payloadLen == 126 {
			var ext [2]byte
			if _, err := io.ReadFull(w.r, ext[:]); err != nil {
				return 0, err
			}
			payloadLen = uint64(binary.BigEndian.Uint16(ext[:]))
		} else if payloadLen == 127 {
			var ext [8]byte
			if _, err := io.ReadFull(w.r, ext[:]); err != nil {
				return 0, err
			}
			payloadLen = binary.BigEndian.Uint64(ext[:])
		}

		if payloadLen > 128*1024 {
			return 0, errors.New("websocket frame exceeds max size")
		}

		var maskKey [4]byte
		if masked {
			if _, err := io.ReadFull(w.r, maskKey[:]); err != nil {
				return 0, err
			}
		}

		frameData := make([]byte, payloadLen)
		if payloadLen > 0 {
			if _, err := io.ReadFull(w.r, frameData); err != nil {
				return 0, err
			}
			if masked {
				for i := range frameData {
					frameData[i] ^= maskKey[i&3]
				}
			}
		}

		switch opcode {
		case 0x01, 0x02, 0x00: // Text / Binary / Continuation data
			if len(frameData) == 0 {
				continue
			}
			n := copy(p, frameData)
			if n < len(frameData) {
				w.leftover = frameData[n:]
			}
			return n, nil
		case 0x08: // Close frame
			return 0, io.EOF
		case 0x09: // Ping -> reply Pong
			if err := w.sendPong(frameData); err != nil {
				return 0, err
			}
		case 0x0A: // Pong -> ignore
			continue
		default:
			continue
		}
	}
}
