package tuberl.net;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.function.Consumer;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signalling over a raw TCP line protocol, used against a {@code tuberld} started
 * with {@code -signal-port}.
 *
 * <p>The link carries no HTTP: some networks inspect TCP payloads and drop
 * anything that looks like HTTP, so every message is a length prefixed frame.
 * The connection starts with an X25519 exchange and everything after it is
 * AES-GCM encrypted, so the channel needs no configured password while a passive
 * observer still learns nothing. The subscription and every publish share that
 * one connection, so the handshake costs a single round trip.</p>
 */
public final class SignalRendezvous implements Rendezvous {

    /**
     * Fixed derivation for the announcement payload. It is only defence in depth:
     * the channel itself is encrypted with a per-connection key.
     */
    public static final String SECRET = "tuberl-signal-v1";

    private static final int MAX_FRAME = 64 * 1024;
    private static final long PING_MS = 45_000;
    private static final String KDF_LABEL = "tuberl-signal-v2";
    private static final SecureRandom RANDOM = new SecureRandom();

    private final String host;
    private final int port;
    private final String topic;
    private final SecretKeySpec payloadKey;

    private volatile boolean running = true;
    private Thread worker;

    private Socket link;
    private SecretKeySpec channel;
    private final Object sendLock = new Object();

    public SignalRendezvous(String host, int port) {
        this.host = host;
        this.port = port;
        this.topic = Rendezvous.Codec.topic(SECRET);
        this.payloadKey = Rendezvous.Codec.key(SECRET);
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
        String payload = Rendezvous.Codec.encode(payloadKey, role, endpoint, endpoint6);
        Socket socket;
        SecretKeySpec key;
        synchronized (sendLock) {
            socket = link;
            key = channel;
        }
        if (socket == null || key == null) {
            throw new IOException("signal: link is not up yet");
        }
        synchronized (sendLock) {
            writeSealed(socket, key, "PUB " + topic + " " + payload);
            String reply = readSealed(socket, key);
            if (!reply.startsWith("OK")) {
                throw new IOException("signal: publish rejected: " + reply);
            }
        }
    }

    @Override
    public void close() {
        running = false;
        Socket socket = link;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing anyway
            }
        }
    }

    // ---------------------------------------------------------------- handshake

    private static SecretKeySpec channelKey(byte[] shared) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            digest.update(shared);
            digest.update(KDF_LABEL.getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(java.util.Arrays.copyOf(digest.digest(), 16), "AES");
        } catch (java.security.GeneralSecurityException error) {
            throw new IllegalStateException(error);
        }
    }

    private Socket dial() throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(host, port), 5000);
        socket.setTcpNoDelay(true);
        return socket;
    }

    /** One plaintext round trip; everything afterwards is encrypted. */
    private SecretKeySpec handshake(Socket socket) throws IOException {
        try {
            KeyExchange exchange = KeyExchange.generate();
            writePlain(socket, "HELLO " + Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(exchange.publicKey()));
            String welcome = readPlain(socket);
            if (!welcome.startsWith("WELCOME ")) {
                throw new IOException("signal: bad welcome");
            }
            byte[] peer = Base64.getUrlDecoder().decode(welcome.substring(8).trim());
            return channelKey(exchange.sharedSecret(peer));
        } catch (java.security.GeneralSecurityException error) {
            throw new IOException("signal: handshake failed", error);
        }
    }

    // -------------------------------------------------------------- frame codec

    private static void writePlain(Socket socket, String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        if (body.length == 0 || body.length > MAX_FRAME) {
            throw new IOException("signal: bad frame size");
        }
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(body.length);
        out.write(body);
        out.flush();
    }

    private static String readPlain(Socket socket) throws IOException {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        int size = in.readInt();
        if (size <= 0 || size > MAX_FRAME) {
            throw new IOException("signal: bad frame size " + size);
        }
        byte[] body = new byte[size];
        in.readFully(body);
        return new String(body, StandardCharsets.UTF_8);
    }

    private static String seal(SecretKeySpec key, String text) throws IOException {
        try {
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            byte[] sealed = cipher.doFinal(text.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[nonce.length + sealed.length];
            System.arraycopy(nonce, 0, all, 0, nonce.length);
            System.arraycopy(sealed, 0, all, nonce.length, sealed.length);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(all);
        } catch (java.security.GeneralSecurityException error) {
            throw new IOException("signal: cannot seal", error);
        }
    }

    private static String open(SecretKeySpec key, String text) throws IOException {
        try {
            byte[] raw = Base64.getUrlDecoder().decode(text);
            if (raw.length <= 12) {
                throw new IOException("signal: short frame");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, raw, 0, 12));
            return new String(cipher.doFinal(raw, 12, raw.length - 12), StandardCharsets.UTF_8);
        } catch (java.security.GeneralSecurityException | IllegalArgumentException error) {
            throw new IOException("signal: cannot open", error);
        }
    }

    private static void writeSealed(Socket socket, SecretKeySpec key, String text) throws IOException {
        writePlain(socket, seal(key, text));
    }

    private static String readSealed(Socket socket, SecretKeySpec key) throws IOException {
        return open(key, readPlain(socket));
    }

    // ------------------------------------------------------------- subscription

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
        try (Socket socket = dial()) {
            SecretKeySpec key = handshake(socket);
            socket.setSoTimeout(90_000);
            synchronized (sendLock) {
                link = socket;
                channel = key;
            }
            writeSealed(socket, key, "SUB " + topic);

            Thread keeper = new Thread(() -> {
                while (running && !socket.isClosed()) {
                    try {
                        Thread.sleep(PING_MS);
                        synchronized (sendLock) {
                            writeSealed(socket, key, "PING");
                        }
                    } catch (Exception error) {
                        return;
                    }
                }
            }, "tuberl-signal-ping-" + port);
            keeper.setDaemon(true);
            keeper.start();

            while (running) {
                String frame = readSealed(socket, key);
                if (frame.equals("OK") || frame.equals("PONG")) {
                    continue;
                }
                if (frame.startsWith("MSG ")) {
                    Rendezvous.Message message = Rendezvous.Codec.decode(payloadKey, frame.substring(4));
                    if (message != null) {
                        sink.accept(message);
                    }
                }
            }
        } finally {
            synchronized (sendLock) {
                link = null;
                channel = null;
            }
        }
    }
}
