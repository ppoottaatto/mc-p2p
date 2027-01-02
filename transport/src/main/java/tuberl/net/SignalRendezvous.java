package tuberl.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

import javax.crypto.spec.SecretKeySpec;

/**
 * Signalling over a raw TCP line protocol, used against a {@code tuberld}
 * started with {@code -signal-port}.
 *
 * <p>The link deliberately carries no HTTP: some networks inspect TCP payloads
 * and drop anything that looks like HTTP, so every message is a length prefixed
 * frame with a single ASCII line inside ({@code SUB}, {@code PUB}, {@code PING},
 * {@code MSG}). Payloads stay AES-GCM encrypted with the shared secret, exactly
 * like the other transports.</p>
 */
public final class SignalRendezvous implements Rendezvous {

    /**
     * Fixed derivation for the signalling channel: it is self-hosted, so it needs
     * no separate secret. Only public endpoints travel over it; the data channel
     * is still authenticated by the tunnel itself (PSK or anonymous ECDH).
     */
    public static final String SECRET = "tuberl-signal-v1";

    private static final int MAX_FRAME = 64 * 1024;
    private static final long PING_MS = 45_000;

    private final String host;
    private final int port;
    private final String topic;
    private final SecretKeySpec key;

    private volatile boolean running = true;
    private Thread worker;
    private Socket subscription;

    public SignalRendezvous(String host, int port) {
        this.host = host;
        this.port = port;
        this.topic = Rendezvous.Codec.topic(SECRET);
        this.key = Rendezvous.Codec.key(SECRET);
    }

    @Override
    public String name() {
        return "signal://" + host + ":" + port;
    }

    @Override
    public void start(Consumer<Rendezvous.Message> sink) {
        worker = new Thread(() -> loop(sink), "tuberl-signal-" + port);
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public void publish(String role, String endpoint, String endpoint6) throws IOException {
        String payload = Rendezvous.Codec.encode(key, role, endpoint, endpoint6);
        try (Socket socket = connect()) {
            write(socket, "PUB " + topic + " " + payload);
            String reply = read(socket);
            if (!reply.startsWith("OK")) {
                throw new IOException("signal: publish rejected: " + reply);
            }
        }
    }

    @Override
    public void close() {
        running = false;
        Socket socket = subscription;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing anyway
            }
        }
    }

    private Socket connect() throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 5000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout((int) (PING_MS * 4));
        return socket;
    }

    private static void write(Socket socket, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        if (body.length == 0 || body.length > MAX_FRAME) {
            throw new IOException("signal: bad frame size");
        }
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(body.length);
        out.write(body);
        out.flush();
    }

    private static String read(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        int size = in.readInt();
        if (size <= 0 || size > MAX_FRAME) {
            throw new IOException("signal: bad frame size " + size);
        }
        byte[] body = new byte[size];
        in.readFully(body);
        return new String(body, StandardCharsets.UTF_8);
    }

    private void loop(Consumer<Rendezvous.Message> sink) {
        int attempt = 0;
        while (running) {
            try {
                stream(sink);
                attempt = 0;
            } catch (IOException error) {
                if (!running) {
                    return;
                }
                attempt++;
                try {
                    Thread.sleep(Math.min(15_000L, 1000L << Math.min(attempt, 4)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void stream(Consumer<Rendezvous.Message> sink) throws IOException {
        try (Socket socket = connect()) {
            subscription = socket;
            write(socket, "SUB " + topic);
            socket.setSoTimeout(90_000);

            Thread keeper = new Thread(() -> {
                while (running && !socket.isClosed()) {
                    try {
                        Thread.sleep(PING_MS);
                        write(socket, "PING");
                    } catch (Exception error) {
                        return;
                    }
                }
            }, "tuberl-signal-ping-" + port);
            keeper.setDaemon(true);
            keeper.start();

            while (running) {
                String frame = read(socket);
                if (frame.equals("OK") || frame.equals("PONG")) {
                    continue;
                }
                if (frame.startsWith("MSG ")) {
                    Rendezvous.Message message = Rendezvous.Codec.decode(key, frame.substring(4));
                    if (message != null) {
                        sink.accept(message);
                    }
                }
            }
        } finally {
            subscription = null;
        }
    }
}
