package tuberl.net;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import javax.crypto.spec.SecretKeySpec;

/**
 * Rendezvous over MQTT 3.1.1 (QoS 0, retained messages).
 *
 * <p>Each role publishes to its own topic ({@code <topic>/cli} and
 * {@code <topic>/srv}) with the retain flag, so a peer that subscribes after an
 * announcement still receives the latest endpoint immediately. This makes the
 * handshake a single publish instead of a polling loop, and unlike a push
 * service there is no daily message quota.</p>
 */
public final class MqttRendezvous implements Rendezvous {

    private static final int CONNECT = 1;
    private static final int CONNACK = 2;
    private static final int PUBLISH = 3;
    private static final int SUBSCRIBE = 8;
    private static final int PINGREQ = 12;

    private final String address;
    private final String topic;
    private final String clientId;
    private final SecretKeySpec key;
    private final Set<String> seen = ConcurrentHashMap.newKeySet();
    private final AtomicInteger packetId = new AtomicInteger();

    private final Object writeLock = new Object();

    private volatile boolean running = true;
    private volatile boolean connected;
    private volatile Socket socket;
    private volatile InputStream in;
    private volatile OutputStream out;
    private volatile Consumer<Message> sink = message -> {
    };

    private Thread loop;
    private Thread pinger;

    public MqttRendezvous(String address, String psk) {
        this.address = address;
        this.topic = Codec.topic(psk);
        this.key = Codec.key(psk);
        this.clientId = "tuberl-" + Long.toHexString(new java.security.SecureRandom().nextLong());
    }

    @Override
    public String name() {
        return "mqtt://" + address;
    }

    @Override
    public void start(Consumer<Message> sink) {
        this.sink = sink;
        loop = new Thread(this::runLoop, "tuberl-mqtt");
        loop.setDaemon(true);
        loop.start();
    }

    @Override
    public void publish(String role, String endpoint, String endpoint6) throws IOException {
        // The transport may still be connecting; wait a little instead of
        // dropping the announcement (the caller retries anyway).
        long deadline = System.currentTimeMillis() + 3000;
        while (!connected && running && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        }
        if (!connected) {
            throw new IOException("mqtt: not connected");
        }
        String payload = Codec.encode(key, role, endpoint, endpoint6);
        writePacket(PUBLISH, 0x01, publishPayload(topic + "/" + role, payload.getBytes(StandardCharsets.UTF_8)));
    }

    private void runLoop() {
        int attempt = 0;
        while (running) {
            try {
                session();
                attempt = 0;
            } catch (IOException e) {
                if (!running) {
                    return;
                }
                try {
                    Thread.sleep(Math.min(1000L << Math.min(attempt, 4), 15000));
                } catch (InterruptedException ie) {
                    return;
                }
                attempt++;
            }
        }
    }

    private void session() throws IOException {
        String host = address;
        int port = 1883;
        int colon = address.lastIndexOf(':');
        if (colon > 0) {
            host = address.substring(0, colon);
            port = Integer.parseInt(address.substring(colon + 1));
        }

        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 10000);
        s.setTcpNoDelay(true);
        s.setSoTimeout(0);
        socket = s;
        in = new BufferedInputStream(s.getInputStream(), 8192);
        out = new BufferedOutputStream(s.getOutputStream(), 8192);
        try {
            writeConnect();
            expectConnack();
            subscribe(topic + "/cli");
            subscribe(topic + "/srv");
            connected = true;

            pinger = new Thread(this::pingLoop, "tuberl-mqtt-ping");
            pinger.setDaemon(true);
            pinger.start();

            while (running) {
                int[] header = readPacketHeader();
                if (header == null) {
                    throw new EOFException("mqtt: connection closed");
                }
                int type = header[0] >> 4;
                int flags = header[0] & 0x0f;
                byte[] body = readBody(header[1]);
                if (type == PUBLISH) {
                    handlePublish(flags, body);
                }
            }
        } finally {
            connected = false;
            try {
                s.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
    }

    private void pingLoop() {
        while (running && connected) {
            try {
                Thread.sleep(30_000);
                writePacket(PINGREQ, 0, new byte[0]);
            } catch (InterruptedException e) {
                return;
            } catch (IOException e) {
                return;
            }
        }
    }

    private void handlePublish(int flags, byte[] body) {
        if (body.length < 2) {
            return;
        }
        int topicLength = ((body[0] & 0xff) << 8) | (body[1] & 0xff);
        if (body.length < 2 + topicLength) {
            return;
        }
        int offset = 2 + topicLength;
        int qos = (flags >> 1) & 0x03;
        if (qos > 0) {
            offset += 2;
        }
        if (offset > body.length) {
            return;
        }
        String payload = new String(body, offset, body.length - offset, StandardCharsets.UTF_8);
        Message message = Codec.decode(key, payload);
        if (message != null && seen.add(message.id())) {
            sink.accept(message);
        }
    }

    private void writeConnect() throws IOException {
        byte[] payload = new byte[] {
                0x00, 0x04, 'M', 'Q', 'T', 'T', 0x04, 0x02, 0x00, 0x3C
        };
        writePacket(CONNECT, 0, concat(payload, mqttString(clientId)));
    }

    private void expectConnack() throws IOException {
        int[] header = readPacketHeader();
        if (header == null) {
            throw new EOFException("mqtt: no CONNACK");
        }
        byte[] body = readBody(header[1]);
        if ((header[0] >> 4) != CONNACK || body.length < 2) {
            throw new IOException("mqtt: unexpected reply to CONNECT");
        }
        if (body[1] != 0) {
            throw new IOException("mqtt: connection refused (" + body[1] + ")");
        }
    }

    private void subscribe(String filter) throws IOException {
        byte[] id = new byte[2];
        int value = packetId.incrementAndGet() & 0xffff;
        id[0] = (byte) (value >>> 8);
        id[1] = (byte) value;
        byte[] payload = concat(concat(id, mqttString(filter)), new byte[] {0x00});
        writePacket(SUBSCRIBE, 0x02, payload);
    }

    private void writePacket(int type, int flags, byte[] payload) throws IOException {
        synchronized (writeLock) {
            OutputStream stream = out;
            if (stream == null) {
                throw new IOException("mqtt: not connected");
            }
            stream.write(type << 4 | flags);
            stream.write(varLen(payload.length));
            stream.write(payload);
            stream.flush();
        }
    }

    private int[] readPacketHeader() throws IOException {
        InputStream stream = in;
        if (stream == null) {
            return null;
        }
        int first = stream.read();
        if (first < 0) {
            return null;
        }
        int length = 0;
        int multiplier = 1;
        for (int i = 0; i < 4; i++) {
            int b = stream.read();
            if (b < 0) {
                return null;
            }
            length += (b & 0x7f) * multiplier;
            if ((b & 0x80) == 0) {
                break;
            }
            multiplier *= 128;
        }
        return new int[] {first, length};
    }

    private byte[] readBody(int length) throws IOException {
        if (length == 0) {
            return new byte[0];
        }
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(body, read, length - read);
            if (n < 0) {
                throw new EOFException("mqtt: truncated packet");
            }
            read += n;
        }
        return body;
    }

    private static byte[] varLen(int value) {
        byte[] out = new byte[4];
        int index = 0;
        int v = value;
        do {
            int digit = v % 128;
            v /= 128;
            if (v > 0) {
                digit |= 0x80;
            }
            out[index++] = (byte) digit;
        } while (v > 0);
        return java.util.Arrays.copyOf(out, index);
    }

    private static byte[] mqttString(String s) {
        byte[] raw = s.getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[2 + raw.length];
        out[0] = (byte) (raw.length >>> 8);
        out[1] = (byte) raw.length;
        System.arraycopy(raw, 0, out, 2, raw.length);
        return out;
    }

    private static byte[] publishPayload(String topic, byte[] payload) {
        return concat(mqttString(topic), payload);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Override
    public void close() {
        running = false;
        connected = false;
        Socket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
                // already closed
            }
        }
        if (pinger != null) {
            pinger.interrupt();
        }
    }
}
