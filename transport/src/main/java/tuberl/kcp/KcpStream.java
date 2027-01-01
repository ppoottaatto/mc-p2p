package tuberl.kcp;

import java.io.IOException;
import java.util.ArrayDeque;

/**
 * Adapts a {@link Kcp} channel to a byte stream with back pressure, mirroring
 * {@code tunnel/internal/kcp/stream.go}.
 *
 * <p>KCP is message oriented, but the tunnel carries an opaque byte stream, so
 * received messages are simply concatenated: that gives exactly TCP semantics
 * without needing KCP's optional stream mode.</p>
 */
public final class KcpStream {

    /** Sends one encoded datagram; must transmit synchronously. */
    public interface DatagramWriter {
        void write(byte[] buf, int length) throws IOException;
    }

    private static final int HIGH_WATER = 128;
    private static final int WRITE_CHUNK = 32 * 1024;
    private static final int MAX_BUFFERED = 1 << 20;

    private final Object lock = new Object();
    private final Kcp kcp;
    private final DatagramWriter writer;

    private final ArrayDeque<byte[]> inbound = new ArrayDeque<>();
    private int inboundBytes;
    private byte[] current;
    private int currentOffset;

    private IOException failure;
    private boolean closed;

    private volatile long lastReceive = System.currentTimeMillis();

    public KcpStream(int conv, DatagramWriter writer) {
        this.writer = writer;
        this.kcp = new Kcp(conv, (buf, len) -> {
            // Called from inside KCP while the lock is held by this stream.
            if (failure != null) {
                return;
            }
            try {
                byte[] copy = new byte[len];
                System.arraycopy(buf, 0, copy, 0, len);
                writer.write(copy, len);
            } catch (IOException e) {
                failure = e;
            }
        });
        kcp.setNoDelay(1, 5, 2, 1);
        kcp.setWindowSize(512, 512);
        kcp.setMtu(1400);
        kcp.setMinRto(25);
    }

    public int conv() {
        return kcp.conv();
    }

    public Kcp kcp() {
        return kcp;
    }

    public long lastReceiveMillis() {
        return lastReceive;
    }

    /** Feeds one datagram received from the network. */
    public void handlePacket(byte[] data, int offset, int length) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            kcp.setNow(now());
            if (kcp.input(data, offset, length, true) < 0) {
                return;
            }
            lastReceive = System.currentTimeMillis();
            drain();
            kcp.flush();
            lock.notifyAll();
        }
    }

    /** Advances KCP timers. */
    public void tick() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            kcp.update(now());
            drain();
            if (kcp.isDead() && failure == null) {
                failure = new IOException("kcp: peer unreachable");
            }
            lock.notifyAll();
        }
    }

    private void drain() {
        byte[] scratch = new byte[1 << 16];
        while (inboundBytes < MAX_BUFFERED) {
            int n = kcp.recv(scratch, 0);
            if (n < 0) {
                return;
            }
            byte[] chunk = new byte[n];
            System.arraycopy(scratch, 0, chunk, 0, n);
            inbound.add(chunk);
            inboundBytes += n;
        }
    }

    /** Writes p, blocking while too many segments are unacknowledged. */
    public void write(byte[] p, int offset, int length) throws IOException {
        if (length == 0) {
            return;
        }
        int pos = offset;
        int remaining = length;
        while (remaining > 0) {
            int sent;
            synchronized (lock) {
                while (kcp.waitSnd() >= HIGH_WATER && failure == null && !closed) {
                    try {
                        lock.wait(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("interrupted", e);
                    }
                }
                if (closed || failure != null) {
                    throw failure != null ? failure : new IOException("stream closed");
                }
                int n = Math.min(remaining, WRITE_CHUNK);
                kcp.setNow(now());
                if (kcp.send(p, pos, n) < 0) {
                    throw new IOException("kcp: send failed");
                }
                kcp.flush();
                sent = n;
            }
            pos += sent;
            remaining -= sent;
        }
    }

    /** Reads available bytes, blocking until at least one is available. */
    public int read(byte[] dst, int offset, int length) throws IOException {
        synchronized (lock) {
            while (true) {
                if (current != null) {
                    int n = Math.min(length, current.length - currentOffset);
                    System.arraycopy(current, currentOffset, dst, offset, n);
                    currentOffset += n;
                    if (currentOffset >= current.length) {
                        current = null;
                        currentOffset = 0;
                    }
                    inboundBytes -= n;
                    return n;
                }
                if (!inbound.isEmpty()) {
                    current = inbound.poll();
                    currentOffset = 0;
                    continue;
                }
                if (failure != null) {
                    throw failure;
                }
                if (closed) {
                    return -1;
                }
                try {
                    lock.wait(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }
        }
    }

    public int buffered() {
        synchronized (lock) {
            return inboundBytes;
        }
    }

    public boolean isClosed() {
        synchronized (lock) {
            return closed || failure != null;
        }
    }

    public void close() {
        synchronized (lock) {
            closed = true;
            lock.notifyAll();
        }
    }

    public String debug() {
        synchronized (lock) {
            return kcp.debug() + " buffered=" + inboundBytes;
        }
    }

    private static int now() {
        return (int) (System.currentTimeMillis() & 0xffffffffL);
    }
}
