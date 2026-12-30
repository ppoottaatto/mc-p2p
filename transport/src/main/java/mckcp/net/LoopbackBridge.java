package mckcp.net;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;

import mckcp.kcp.KcpStream;

/**
 * Exposes the P2P tunnel as a normal TCP listener on the loopback interface.
 *
 * <p>This is what makes the mod compatible with everything: Minecraft (and any
 * mod that rewrites packets) keeps talking plain TCP to 127.0.0.1, while the
 * bytes are carried over KCP. Nothing in the game's networking stack is
 * replaced, so packet transformers, compression, encryption and custom
 * pipelines behave exactly as they do on a direct connection.</p>
 */
public final class LoopbackBridge implements Closeable {

    private final P2pClient client;
    private final ServerSocket listener;
    private final Thread acceptor;
    private final long channelTimeoutMs;
    private final java.util.function.Consumer<Throwable> errorReporter;

    /**
     * Consecutive channel failures. When the home address changes (dynamic
     * public IP, re-created NAT binding) the punched path goes dead without
     * any explicit signal, so after a few failures the bridge reports itself as
     * closed and the next connection attempt rebuilds the whole path.
     */
    private final java.util.concurrent.atomic.AtomicInteger failures =
            new java.util.concurrent.atomic.AtomicInteger();

    private static final int MAX_FAILURES = 3;

    private volatile boolean running = true;

    public LoopbackBridge(P2pClient client, long channelTimeoutMs) throws IOException {
        this(client, channelTimeoutMs, error -> {
        });
    }

    /**
     * @param errorReporter receives every channel failure, so the caller can log
     *                      why a connection dropped instead of silently closing
     */
    public LoopbackBridge(P2pClient client, long channelTimeoutMs,
                          java.util.function.Consumer<Throwable> errorReporter) throws IOException {
        this.client = client;
        this.channelTimeoutMs = channelTimeoutMs;
        this.errorReporter = errorReporter;
        this.listener = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
        this.acceptor = new Thread(this::acceptLoop, "mc-p2p-bridge");
        this.acceptor.setDaemon(true);
        this.acceptor.start();
    }

    /**
     * True while the listener is usable. Once the punched path has failed a few
     * times in a row this flips to false so that a new connection attempt
     * re-runs STUN, rendezvous and punching instead of retrying a dead path.
     */
    public boolean isOpen() {
        return running && !listener.isClosed() && failures.get() < MAX_FAILURES;
    }

    /** How many channel attempts failed in a row. */
    public int consecutiveFailures() {
        return failures.get();
    }

    /** The loopback port the game should connect to. */
    public int port() {
        return listener.getLocalPort();
    }

    /** True when the peer advertised a public IPv6 endpoint. */
    public boolean peerHasIPv6() {
        return client.peerHasIPv6();
    }

    /** Proves the path works, so a failure can be reported as such. */
    public void probe(long totalMs) throws IOException {
        client.probe(totalMs);
    }

    /** Completes a lazily created client setup; no-op when already ready. */
    public void ensureReady() throws IOException {
        client.ensureEstablished();
    }

    /** A "host:port" string, always 127.0.0.1 so no real address is exposed. */
    public String address() {
        return "127.0.0.1:" + port();
    }

    private void acceptLoop() {
        while (running) {
            Socket socket;
            try {
                socket = listener.accept();
            } catch (IOException e) {
                return;
            }
            Thread worker = new Thread(() -> handle(socket), "mc-p2p-conn");
            worker.setDaemon(true);
            worker.start();
        }
    }

    private void handle(Socket socket) {
        KcpStream stream = null;
        try {
            socket.setTcpNoDelay(true);
            stream = client.open(channelTimeoutMs);
            failures.set(0);
            pump(socket, stream);
        } catch (IOException e) {
            failures.incrementAndGet();
            errorReporter.accept(e);
            try {
                socket.close();
            } catch (IOException ignored) {
                // already gone
            }
        } finally {
            if (stream != null) {
                stream.close();
            }
        }
    }

    private void pump(Socket socket, KcpStream stream) {
        Thread up = new Thread(() -> copy(socket, stream), "mc-p2p-up");
        up.setDaemon(true);
        up.start();
        try {
            copyStreamToSocket(stream, socket);
        } finally {
            closeQuietly(socket);
            stream.close();
        }
    }

    private void copy(Socket socket, KcpStream stream) {
        byte[] buf = new byte[32 * 1024];
        try {
            InputStream in = socket.getInputStream();
            while (true) {
                int n = in.read(buf);
                if (n < 0) {
                    return;
                }
                stream.write(buf, 0, n);
            }
        } catch (IOException e) {
            // connection closed
        } finally {
            stream.close();
        }
    }

    private void copyStreamToSocket(KcpStream stream, Socket socket) {
        byte[] buf = new byte[32 * 1024];
        try {
            OutputStream out = socket.getOutputStream();
            while (true) {
                int n = stream.read(buf, 0, buf.length);
                if (n < 0) {
                    return;
                }
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException e) {
            // connection closed
        } finally {
            closeQuietly(socket);
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }

    @Override
    public void close() {
        running = false;
        try {
            listener.close();
        } catch (IOException ignored) {
            // nothing to do
        }
        client.close();
    }

    /** Thrown when the listener cannot be created. */
    public static IOException wrap(SocketException e) {
        return new IOException("cannot bind loopback listener", e);
    }
}
