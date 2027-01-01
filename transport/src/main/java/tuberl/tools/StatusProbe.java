package tuberl.tools;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import tuberl.kcp.KcpStream;
import tuberl.net.Addresses;
import tuberl.net.P2pClient;

/**
 * Opens the tunnel for a {@code udp:} address and performs a real Minecraft
 * status exchange, so it exercises exactly what the mod does: handshake, stream,
 * then the first bytes the server sends back.
 *
 * <pre>
 *   java -cp ... tuberl.tools.StatusProbe "udp:host:port" 5
 * </pre>
 */
public final class StatusProbe {

    public static void main(String[] args) throws Exception {
        String address = args[0];
        int attempts = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        long timeout = args.length > 2 ? Long.parseLong(args[2]) : 15000;
        InetSocketAddress target = Addresses.udpTarget(address);
        String secret = Addresses.udpSecret(address);
        if (secret == null) {
            secret = "";
        }
        System.out.println("target " + Addresses.format(target) + " timeout=" + timeout + " ms");

        int ok = 0;
        for (int i = 1; i <= attempts; i++) {
            long started = System.nanoTime();
            try (P2pClient client = P2pClient.direct(secret, target)) {
                long t0 = System.nanoTime();
                KcpStream stream = client.open(timeout);
                long handshakeMs = (System.nanoTime() - t0) / 1_000_000L;

                long t1 = System.nanoTime();
                writeHandshake(stream, target.getHostString(), target.getPort());
                String json = readStatus(stream);
                long statusMs = (System.nanoTime() - t1) / 1_000_000L;

                ok++;
                String preview = json.length() > 90 ? json.substring(0, 90) + "..." : json;
                System.out.println("attempt " + i + ": OK   handshake " + handshakeMs + " ms, status " + statusMs
                        + " ms, " + json.length() + " bytes: " + preview);
                stream.close();
            } catch (Exception error) {
                long ms = (System.nanoTime() - started) / 1_000_000L;
                System.out.println("attempt " + i + ": FAIL after " + ms + " ms, " + error);
            }
            Thread.sleep(600);
        }
        System.out.println("result " + ok + "/" + attempts + " completed a status exchange");
    }

    private static void writeHandshake(KcpStream stream, String host, int port) throws IOException {
        ByteArrayOutputStream handshake = new ByteArrayOutputStream();
        writeVarInt(handshake, 0x00);
        writeVarInt(handshake, 769); // any modern protocol number is fine for status
        writeString(handshake, host);
        handshake.write((port >> 8) & 0xFF);
        handshake.write(port & 0xFF);
        writeVarInt(handshake, 1); // next state: status

        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        writeVarInt(frame, handshake.size());
        frame.write(handshake.toByteArray());
        OutputStream out = new KcpOutputStream(stream);
        out.write(frame.toByteArray());
        out.write(new byte[] { 0x01, 0x00 }); // status request
        out.flush();
    }

    private static String readStatus(KcpStream stream) throws IOException {
        InputStream in = new KcpInputStream(stream);
        DataInputStream data = new DataInputStream(in);
        int length = readVarInt(data);
        if (length <= 0 || length > 1 << 20) {
            throw new IOException("bad frame length " + length);
        }
        byte[] body = new byte[length];
        data.readFully(body);
        int packetId = body[0] & 0xFF;
        if (packetId != 0x00) {
            throw new IOException("unexpected packet id 0x" + Integer.toHexString(packetId));
        }
        int jsonLength = body[1] & 0xFF;
        return new String(body, 2, Math.min(jsonLength, body.length - 2), StandardCharsets.UTF_8);
    }

    private static void writeVarInt(ByteArrayOutputStream out, int value) {
        int v = value;
        while (true) {
            if ((v & ~0x7F) == 0) {
                out.write(v);
                return;
            }
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
    }

    private static void writeString(ByteArrayOutputStream out, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        writeVarInt(out, bytes.length);
        out.write(bytes, 0, bytes.length);
    }

    private static int readVarInt(DataInputStream in) throws IOException {
        int value = 0;
        int position = 0;
        while (true) {
            int current = in.readUnsignedByte();
            value |= (current & 0x7F) << position;
            if ((current & 0x80) == 0) {
                return value;
            }
            position += 7;
            if (position >= 32) {
                throw new IOException("varint too long");
            }
        }
    }

    /** Adapts the tunnel stream to an OutputStream. */
    private static final class KcpOutputStream extends OutputStream {
        private final KcpStream stream;

        KcpOutputStream(KcpStream stream) {
            this.stream = stream;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] { (byte) b }, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            stream.write(java.util.Arrays.copyOfRange(b, off, off + len), 0, len);
        }
    }

    /** Adapts the tunnel stream to an InputStream. */
    private static final class KcpInputStream extends InputStream {
        private final KcpStream stream;

        KcpInputStream(KcpStream stream) {
            this.stream = stream;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int read = read(one, 0, 1);
            return read <= 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            return stream.read(b, off, len);
        }
    }

    private StatusProbe() {
    }
}
