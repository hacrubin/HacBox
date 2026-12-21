package winbridge

import (
	"bytes"
	"encoding/binary"
	"io"
	"net"
	"net/netip"
	"strings"
	"time"
)

// Limit both the sniffing window and retained bytes. Replay the original records
// unchanged, including any application data read alongside the ClientHello.
func peekClientDomain(conn net.Conn, timeout time.Duration) (string, []byte) {
	if timeout <= 0 {
		timeout = 150 * time.Millisecond
	}
	_ = conn.SetReadDeadline(time.Now().Add(timeout))
	defer conn.SetReadDeadline(time.Time{})
	data := make([]byte, 4096)
	n, err := conn.Read(data)
	if n == 0 {
		return "", nil
	}
	data = data[:n]
	const limit = 64 << 10
	readTo := func(end int) bool {
		if end > limit {
			return false
		}
		if end <= len(data) {
			return true
		}
		if err != nil {
			return false
		}
		start := len(data)
		data = append(data, make([]byte, end-start)...)
		var got int
		got, err = io.ReadFull(conn, data[start:])
		data = data[:start+got]
		return got == end-start
	}
	if data[0] == 0x16 {
		var hello []byte
		for off := 0; readTo(off+5) && data[off] == 0x16 && data[off+1] == 3 && data[off+2] <= 4; {
			length := int(binary.BigEndian.Uint16(data[off+3:]))
			if length == 0 || length > 16384 || !readTo(off+5+length) {
				break
			}
			if off == 0 {
				hello = data[5 : 5+length : 5+length]
			} else {
				hello = append(hello, data[off+5:off+5+length]...)
			}
			off += 5 + length
			if hello[0] != 1 {
				break
			}
			if len(hello) >= 4 && len(hello) >= 4+int(hello[1])<<16+int(hello[2])<<8+int(hello[3]) {
				if host := extractTLSSNI(hello); isValidDomainName(host) {
					return host, data
				}
				break
			}
		}
		return "", data
	}
	if isHTTPPrefix(data) {
		for len(data) < 16384 && err == nil && !bytes.Contains(data, []byte("\r\n\r\n")) {
			var buf [2048]byte
			n, err = conn.Read(buf[:])
			data = append(data, buf[:n]...)
			if n == 0 {
				break
			}
		}
		if host := extractHTTPHost(data); isValidDomainName(host) {
			return host, data
		}
	}
	return "", data
}

func isHTTPPrefix(data []byte) bool {
	for _, m := range []string{"GET ", "POST ", "PUT ", "HEAD ", "DELETE ", "OPTIONS ", "PATCH ", "CONNECT "} {
		if bytes.HasPrefix(data, []byte(m)) || bytes.HasPrefix([]byte(m), data) {
			return true
		}
	}
	return false
}

// TLS record framing has already been removed. SNI may be in a later record
// when a hybrid key share spans multiple TCP segments.
func extractTLSSNI(data []byte) string {
	if len(data) < 39 || data[0] != 1 {
		return ""
	}
	recEnd := len(data)
	pos := 4 + 2 + 32
	if pos >= recEnd {
		return ""
	}
	// Session ID
	sessLen := int(data[pos])
	pos += 1 + sessLen
	if pos+2 > recEnd {
		return ""
	}
	// Cipher Suites
	csLen := int(binary.BigEndian.Uint16(data[pos : pos+2]))
	pos += 2 + csLen
	if pos+1 > recEnd {
		return ""
	}
	// Compression Methods
	compLen := int(data[pos])
	pos += 1 + compLen
	if pos+2 > recEnd {
		return ""
	}
	// Extensions
	extTotalLen := int(binary.BigEndian.Uint16(data[pos : pos+2]))
	pos += 2
	extEnd := pos + extTotalLen
	if extEnd > recEnd {
		extEnd = recEnd
	}
	for pos+4 <= extEnd {
		extType := binary.BigEndian.Uint16(data[pos : pos+2])
		extLen := int(binary.BigEndian.Uint16(data[pos+2 : pos+4]))
		pos += 4
		if pos+extLen > extEnd {
			break
		}
		if extType == 0x0000 { // server_name
			if extLen < 5 {
				return ""
			}
			listLen := int(binary.BigEndian.Uint16(data[pos : pos+2]))
			sPos := pos + 2
			sEnd := sPos + listLen
			if sEnd > pos+extLen {
				sEnd = pos + extLen
			}
			for sPos+3 <= sEnd {
				nameType := data[sPos]
				nameLen := int(binary.BigEndian.Uint16(data[sPos+1 : sPos+3]))
				sPos += 3
				if sPos+nameLen > sEnd {
					break
				}
				if nameType == 0x00 && nameLen > 0 {
					return strings.TrimSpace(string(data[sPos : sPos+nameLen]))
				}
				sPos += nameLen
			}
			return ""
		}
		pos += extLen
	}
	return ""
}

func extractHTTPHost(data []byte) string {
	s := string(data)
	for _, line := range strings.Split(s, "\r\n") {
		if line == "" {
			break
		}
		if len(line) > 5 && strings.EqualFold(line[:5], "host:") {
			val := strings.TrimSpace(line[5:])
			if h, _, err := net.SplitHostPort(val); err == nil {
				return h
			}
			return strings.Trim(val, "[]")
		}
	}
	return ""
}

func isValidDomainName(host string) bool {
	h := strings.TrimSpace(host)
	if len(h) == 0 || len(h) > 253 || !strings.Contains(h, ".") {
		return false
	}
	if _, err := netip.ParseAddr(h); err == nil {
		return false
	}
	for i := 0; i < len(h); i++ {
		c := h[i]
		ok := (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_'
		if !ok {
			return false
		}
	}
	return true
}
