// Command tuberl-rtt measures the round trip time of a trivial echo request, which
// is what the tunnel adds to (or rather, what remains of) the latency.
package main

import (
	"flag"
	"fmt"
	"net"
	"sort"
	"time"
)

func main() {
	addr := flag.String("addr", "127.0.0.1:26001", "echo server address")
	count := flag.Int("n", 200, "number of round trips")
	flag.Parse()

	conn, err := net.Dial("tcp", *addr)
	if err != nil {
		fmt.Printf("dial: %v\n", err)
		return
	}
	defer conn.Close()
	if tc, ok := conn.(*net.TCPConn); ok {
		tc.SetNoDelay(true)
	}

	samples := make([]time.Duration, 0, *count)
	buf := make([]byte, 1)
	for i := 0; i < *count; i++ {
		start := time.Now()
		if _, err := conn.Write([]byte{'x'}); err != nil {
			fmt.Printf("write: %v\n", err)
			return
		}
		if _, err := conn.Read(buf); err != nil {
			fmt.Printf("read: %v\n", err)
			return
		}
		samples = append(samples, time.Since(start))
	}

	sort.Slice(samples, func(i, j int) bool { return samples[i] < samples[j] })
	var total time.Duration
	for _, s := range samples {
		total += s
	}
	fmt.Printf("%s: n=%d min=%v p50=%v p95=%v max=%v avg=%v\n",
		*addr, len(samples),
		samples[0],
		samples[len(samples)/2],
		samples[len(samples)*95/100],
		samples[len(samples)-1],
		total/time.Duration(len(samples)))
}
