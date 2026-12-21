//go:build windows

package winbridge

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"syscall"
	"time"
	"unsafe"
)

// A 128 KiB slab covers 64 Ethernet packets plus headroom for large offload
// segments. RecvEx stops at either bound and never waits to fill the batch.
const (
	batchLimit   = 64
	batchBytes   = 128 << 10
	addressBytes = 80
)

// The Ex ABI takes a byte count by pointer on receive, by value on send.
// A nil OVERLAPPED keeps all Go memory borrowed only for the call.
func (b *Bridge) bindBatch() {
	rx, tx := b.dll.NewProc("WinDivertRecvEx"), b.dll.NewProc("WinDivertSendEx")
	if rx.Find() != nil || tx.Find() != nil {
		return
	}
	b.ops.recvBatch = func(h syscall.Handle, p []byte, a []WinDivertAddress) (uint32, uint32, error) {
		var n uint32
		size := uint32(len(a) * addressBytes)
		ok, _, err := rx.Call(uintptr(h), uintptr(unsafe.Pointer(&p[0])), uintptr(len(p)), uintptr(unsafe.Pointer(&n)), 0, uintptr(unsafe.Pointer(&a[0])), uintptr(unsafe.Pointer(&size)), 0)
		if ok == 0 {
			return 0, 0, err
		}
		if size%addressBytes != 0 {
			return 0, 0, errors.New("WinDivertRecvEx: misaligned address length")
		}
		return n, size / addressBytes, nil
	}
	b.ops.sendBatch = func(h syscall.Handle, p []byte, a []WinDivertAddress) (uint32, error) {
		var n uint32
		ok, _, err := tx.Call(uintptr(h), uintptr(unsafe.Pointer(&p[0])), uintptr(len(p)), uintptr(unsafe.Pointer(&n)), 0, uintptr(unsafe.Pointer(&a[0])), uintptr(len(a)*addressBytes), 0)
		if ok == 0 {
			return n, err
		}
		return n, nil
	}
}

// The driver packs raw IP datagrams without alignment padding. Validate all
// boundaries before dispatch so a truncated tail cannot shift interface metadata.
func splitBatch(data []byte, ends []int) bool {
	off := 0
	for i := range ends {
		p := data[off:]
		if len(p) < 20 {
			return false
		}
		var n int
		switch p[0] >> 4 {
		case 4:
			n = int(binary.BigEndian.Uint16(p[2:]))
			ihl := int(p[0]&15) * 4
			if ihl < 20 || n < ihl {
				return false
			}
		case 6:
			n = 40 + int(binary.BigEndian.Uint16(p[4:]))
		default:
			return false
		}
		if n > len(p) {
			return false
		}
		off += n
		ends[i] = off
	}
	return off == len(data)
}

func (s *bridgeSession) processBatch(data []byte, addrs []WinDivertAddress) error {
	var ends [batchLimit]int
	if len(addrs) == 0 || len(addrs) > len(ends) || !splitBatch(data, ends[:len(addrs)]) {
		return errors.New("WinDivertRecvEx: malformed packet batch")
	}
	// The output cursor never overtakes the input cursor. Only packets following
	// a consumed or dropped datagram need a move.
	start, out, count := 0, 0, 0
	for i, end := range ends[:len(addrs)] {
		pkt := data[start:end]
		if s.preparePacket(pkt, &addrs[i]) {
			if out != start {
				copy(data[out:], pkt)
			}
			if count != i {
				addrs[count] = addrs[i]
			}
			out += len(pkt)
			count++
		}
		start = end
	}
	if count > 0 {
		s.sendPackets(data[:out], addrs[:count])
	}
	return nil
}

func (s *bridgeSession) sendPackets(p []byte, a []WinDivertAddress) {
	if s.shuttingDown.Load() || s.ctx.Err() != nil {
		return
	}
	// Shutdown interrupts I/O without taking this lock. Close waits for all
	// senders, so no handle can be recycled while a call is still in flight.
	s.handleMu.RLock()
	if s.handleClosed || s.handle == 0 || s.handle == syscall.InvalidHandle || s.shuttingDown.Load() {
		s.handleMu.RUnlock()
		return
	}
	var n uint32
	var callErr error
	if len(a) > 1 {
		n, callErr = s.bridge.ops.sendBatch(s.handle, p, a)
	} else {
		n, callErr = s.bridge.ops.send(s.handle, p, &a[0])
	}
	s.handleMu.RUnlock()
	// A failed batch may have already injected a prefix. Never replay it blindly.
	if callErr == nil && int(n) != len(p) {
		callErr = io.ErrShortWrite
	}
	if callErr == nil {
		s.sendFailStreak.Store(0)
		return
	}
	if s.shuttingDown.Load() || s.ctx.Err() != nil {
		return
	}
	s.recordReinjectErr(callErr)
	if isFatalWinDivertErr(callErr) {
		s.triggerFatal(fmt.Sprintf("WinDivertSend fatal error: %v", callErr))
		return
	}
	if !isTransientRouteErr(callErr) {
		if streak := s.sendFailStreak.Add(1); streak >= 32 {
			s.triggerFatal(fmt.Sprintf("WinDivertSend failed %d consecutive times: %v", streak, callErr))
		}
	}
}

func (s *bridgeSession) packetLoop(handle syscall.Handle) {
	defer s.networkWG.Done()
	ops := s.bridge.ops
	batch := ops.recvBatch != nil && ops.sendBatch != nil
	pkt := make([]byte, batchBytes)
	var a [batchLimit]WinDivertAddress
	recvFailStreak := 0

	for {
		if s.ctx.Err() != nil || s.shuttingDown.Load() {
			return
		}
		var recvLen, count uint32
		var callErr error
		if batch {
			recvLen, count, callErr = ops.recvBatch(handle, pkt, a[:])
			if callErr == nil && (recvLen > uint32(len(pkt)) || count > batchLimit || count == 0) {
				callErr = errors.New("invalid WinDivertRecvEx lengths")
			}
			if callErr == nil {
				callErr = s.processBatch(pkt[:recvLen], a[:count])
			}
		} else {
			recvLen, callErr = ops.recv(handle, pkt, &a[0])
			if callErr == nil && recvLen > uint32(len(pkt)) {
				callErr = errors.New("invalid WinDivertRecv length")
			}
		}
		if callErr != nil || recvLen == 0 {
			if s.ctx.Err() != nil || s.shuttingDown.Load() {
				return
			}
			recvFailStreak++
			if recvFailStreak == 1 && s.cfg.LogFunc != nil {
				s.cfg.LogFunc(3, fmt.Sprintf("[winbridge] session #%d WinDivertRecv error: %v", s.gen, callErr))
			}
			if isFatalWinDivertErr(callErr) || recvFailStreak >= 8 {
				s.triggerFatal(fmt.Sprintf("WinDivertRecv failed %d times: %v", recvFailStreak, callErr))
				return
			}
			backoff := time.Duration(recvFailStreak) * 25 * time.Millisecond
			if backoff > 200*time.Millisecond {
				backoff = 200 * time.Millisecond
			}
			select {
			case <-s.ctx.Done():
				return
			case <-time.After(backoff):
			}
			continue
		}
		recvFailStreak = 0
		if !batch {
			s.handleOutboundPacket(pkt[:recvLen], &a[0])
		}
	}
}
