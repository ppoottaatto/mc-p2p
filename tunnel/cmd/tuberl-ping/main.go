// Command tuberl-ping speaks just enough of the Minecraft Java protocol to read the
// status JSON of a server. It is used to prove that the tunnel is byte
// transparent for a real 26.3 server.
package main

import (
	"bufio"
	"encoding/binary"
	"encoding/json"
	"flag"
	"fmt"
	"net"
	"os"
	"time"
)

func main() {
	addr := flag.String("addr", "127.0.0.1:26000", "server address")
	timeout := flag.Duration("timeout", 10*time.Second, "overall timeout")
	flag.Parse()

	start := time.Now()
	conn, err := net.DialTimeout("tcp", *addr, *timeout)
	if err != nil {
		fmt.Printf("dial: %v\n", err)
		os.Exit(1)
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(*timeout))

	rw := bufio.NewReadWriter(bufio.NewReader(conn), bufio.NewWriter(conn))

	// handshake
	host, portStr, _ := net.SplitHostPort(*addr)
	var port int
	fmt.Sscanf(portStr, "%d", &port)

	var body []byte
	body = appendVarInt(body, 0x00)
	body = appendVarInt(body, 774) // protocol number, ignored by the server for status
	body = appendString(body, host)
	body = binary.BigEndian.AppendUint16(body, uint16(port))
	body = appendVarInt(body, 1) // next state: status
	writePacket(rw, body)

	// status request
	writePacket(rw, []byte{0x00})

	length, err := readVarInt(rw.Reader)
	if err != nil {
		fmt.Printf("read length: %v\n", err)
		os.Exit(1)
	}
	payload := make([]byte, length)
	if _, err := ioReadFull(rw.Reader, payload); err != nil {
		fmt.Printf("read payload: %v\n", err)
		os.Exit(1)
	}
	idx := 0
	packetID, n := readVarIntFrom(payload, idx)
	if packetID != 0x00 {
		fmt.Printf("unexpected packet id %#x\n", packetID)
		os.Exit(1)
	}
	idx += n
	strLen, n := readVarIntFrom(payload, idx)
	idx += n
	jsonBytes := payload[idx : idx+strLen]

	var status map[string]any
	if err := json.Unmarshal(jsonBytes, &status); err != nil {
		fmt.Printf("json: %v\n", err)
		os.Exit(1)
	}
	pretty, _ := json.MarshalIndent(status, "", "  ")
	fmt.Printf("round trip: %s\n%s\n", time.Since(start), pretty)
}

func writePacket(rw *bufio.ReadWriter, body []byte) {
	var hdr []byte
	hdr = appendVarInt(hdr, len(body))
	rw.Writer.Write(hdr)
	rw.Writer.Write(body)
	rw.Writer.Flush()
}

func appendVarInt(dst []byte, v int) []byte {
	u := uint32(v)
	for {
		b := byte(u & 0x7f)
		u >>= 7
		if u != 0 {
			b |= 0x80
		}
		dst = append(dst, b)
		if u == 0 {
			return dst
		}
	}
}

func appendString(dst []byte, s string) []byte {
	dst = appendVarInt(dst, len(s))
	return append(dst, s...)
}

func readVarInt(r *bufio.Reader) (int, error) {
	var value uint32
	for i := 0; i < 5; i++ {
		b, err := r.ReadByte()
		if err != nil {
			return 0, err
		}
		value |= uint32(b&0x7f) << (7 * i)
		if b&0x80 == 0 {
			return int(value), nil
		}
	}
	return 0, fmt.Errorf("varint too long")
}

func readVarIntFrom(b []byte, i int) (int, int) {
	var value uint32
	n := 0
	for {
		if i+n >= len(b) {
			return 0, n
		}
		c := b[i+n]
		value |= uint32(c&0x7f) << (7 * n)
		n++
		if c&0x80 == 0 {
			return int(value), n
		}
	}
}

func ioReadFull(r *bufio.Reader, buf []byte) (int, error) {
	read := 0
	for read < len(buf) {
		n, err := r.Read(buf[read:])
		read += n
		if err != nil {
			return read, err
		}
	}
	return read, nil
}
