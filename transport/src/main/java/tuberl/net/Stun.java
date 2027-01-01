package tuberl.net;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.Arrays;

/** Minimal RFC 5389 client: enough to learn the reflexive address of a socket. */
public final class Stun {

    /** Tried in order; the first one that answers wins. */
    public static final String[] SERVERS = {
            "stun.miwifi.com:3478",
            "stun.chat.bilibili.com:3478",
            "stun.cloudflare.com:3478",
    };

    private static final int MAGIC = 0x2112A442;
    private static final int BINDING_REQUEST = 0x0001;
    private static final int BINDING_SUCCESS = 0x0101;
    private static final int ATTR_MAPPED = 0x0001;
    private static final int ATTR_XOR_MAPPED = 0x0020;

    private Stun() {
    }

    /**
     * Sends a binding request from {@code socket} and returns the public
     * address. The socket must not be read concurrently.
     */
    public static InetSocketAddress discover(DatagramSocket socket, String server, int timeoutMs) throws IOException {
        String host = server;
        int port = 3478;
        int colon = server.lastIndexOf(':');
        if (colon > 0) {
            host = server.substring(0, colon);
            port = Integer.parseInt(server.substring(colon + 1));
        }
        InetSocketAddress target = new InetSocketAddress(InetAddress.getByName(host), port);

        byte[] txid = new byte[12];
        new java.security.SecureRandom().nextBytes(txid);
        byte[] request = new byte[20];
        putShort(request, 0, BINDING_REQUEST);
        putShort(request, 2, 0);
        putInt(request, 4, MAGIC);
        System.arraycopy(txid, 0, request, 8, 12);

        socket.send(new DatagramPacket(request, request.length, target));

        long deadline = System.currentTimeMillis() + timeoutMs;
        byte[] buf = new byte[1500];
        try {
            while (true) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    throw new SocketTimeoutException("stun timeout: " + server);
                }
                socket.setSoTimeout((int) remaining);
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException e) {
                    throw new SocketTimeoutException("stun timeout: " + server);
                }
                if (packet.getPort() != target.getPort() || !packet.getAddress().equals(target.getAddress())) {
                    continue; // not our server
                }
                InetSocketAddress mapped = parse(buf, packet.getLength(), txid);
                if (mapped != null) {
                    return mapped;
                }
            }
        } finally {
            // Clear the timeout again: the same socket carries the tunnel
            // afterwards, so a leftover deadline would break the read loop.
            socket.setSoTimeout(0);
        }
    }

    private static InetSocketAddress parse(byte[] b, int length, byte[] txid) {
        if (length < 20 || getShort(b, 0) != BINDING_SUCCESS || getInt(b, 4) != MAGIC) {
            return null;
        }
        if (!Arrays.equals(Arrays.copyOfRange(b, 8, 20), txid)) {
            return null;
        }
        int attrsLength = getShort(b, 2);
        int end = Math.min(length, 20 + attrsLength);
        int pos = 20;
        while (pos + 4 <= end) {
            int type = getShort(b, pos);
            int len = getShort(b, pos + 2);
            if (pos + 4 + len > end) {
                return null;
            }
            if (type == ATTR_XOR_MAPPED) {
                return decodeAddress(b, pos + 4, len, true);
            }
            if (type == ATTR_MAPPED) {
                return decodeAddress(b, pos + 4, len, false);
            }
            pos += 4 + len + ((4 - len % 4) % 4);
        }
        return null;
    }

    private static InetSocketAddress decodeAddress(byte[] b, int off, int len, boolean xor) {
        if (len < 8) {
            return null;
        }
        int family = b[off + 1] & 0xff;
        int port = getShort(b, off + 2);
        byte[] ip = new byte[4];
        System.arraycopy(b, off + 4, ip, 0, 4);
        if (xor) {
            port ^= (MAGIC >>> 16);
            ip[0] ^= (byte) (MAGIC >>> 24);
            ip[1] ^= (byte) (MAGIC >>> 16);
            ip[2] ^= (byte) (MAGIC >>> 8);
            ip[3] ^= (byte) MAGIC;
        }
        if (family != 0x01) {
            return null; // IPv6 is not used by this project
        }
        try {
            return new InetSocketAddress(InetAddress.getByAddress(ip), port);
        } catch (IOException e) {
            return null;
        }
    }

    private static int getShort(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    private static int getInt(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16) | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    private static void putShort(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    private static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }
}
