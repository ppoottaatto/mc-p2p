package tuberl.proto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The tuberl wire format, byte compatible with {@code tunnel/internal/proto}.
 *
 * <pre>
 *   0..1   magic 'M' 'K'
 *   2      version (1)
 *   3      type
 *   4..7   conv    (channel id, big endian)
 *   8..15  counter (big endian, AES-GCM nonce, only used for DATA)
 *   16..   body
 * </pre>
 */
public final class Proto {

    public static final byte MAGIC0 = 'M';
    public static final byte MAGIC1 = 'K';
    public static final byte VERSION = 1;
    public static final int HEADER_LEN = 16;

    public static final byte TYPE_PUNCH = 1;
    public static final byte TYPE_PUNCH_ACK = 2;
    public static final byte TYPE_HELLO = 3;
    public static final byte TYPE_HELLO_ACK = 4;
    public static final byte TYPE_DATA = 5;
    public static final byte TYPE_BYE = 6;

    /** HELLO modes: 0 = X25519 exchange, 1 = shared secret. */
    public static final byte MODE_ECDH = 0;
    public static final byte MODE_PSK = 1;

    public static final int MAX_DATAGRAM = 1500;

    private static final SecureRandom RANDOM = new SecureRandom();

    private Proto() {
    }

    /** A decoded datagram; body is a view into the receive buffer. */
    public record Packet(byte type, int conv, long counter, byte[] body, int bodyOffset, int bodyLength) {
    }

    public static byte[] header(byte type, int conv, long counter) {
        byte[] b = new byte[HEADER_LEN];
        b[0] = MAGIC0;
        b[1] = MAGIC1;
        b[2] = VERSION;
        b[3] = type;
        putInt(b, 4, conv);
        putLong(b, 8, counter);
        return b;
    }

    public static Packet parse(byte[] b, int length) {
        if (length < HEADER_LEN || b[0] != MAGIC0 || b[1] != MAGIC1 || b[2] != VERSION) {
            return null;
        }
        return new Packet(b[3], getInt(b, 4), getLong(b, 8), b, HEADER_LEN, length - HEADER_LEN);
    }

    public static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    public static int randomInt() {
        return RANDOM.nextInt();
    }

    public static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static byte[] pskKey(String psk) {
        return sha256(("tuberl-psk-v1|" + psk).getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] hmac(byte[] key, byte[]... parts) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (byte[] p : parts) {
                mac.update(p);
            }
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] ascii(String s) {
        return s.getBytes(StandardCharsets.US_ASCII);
    }

    /** A parsed HELLO body. */
    public record Hello(byte mode, byte[] nonce, byte[] data) {
    }

    /** A parsed HELLO_ACK body. */
    public record Ack(byte[] nonce, byte[] data) {
    }

    /** Builds a HELLO body: mode, client nonce, MAC or public key. */
    public static byte[] appendHello(byte mode, byte[] nonce, byte[] data) {
        return appendHello(mode, nonce, data, "");
    }

    /**
     * Builds a HELLO body that also carries the public address the client believes
     * it has. The tunnel cannot see it (the forwarder rewrites the source), so it
     * has to come from here. An empty address keeps the original 49 byte form.
     */
    public static byte[] appendHello(byte mode, byte[] nonce, byte[] data, String clientAddress) {
        byte[] address = clientAddress == null ? new byte[0] : clientAddress.getBytes(StandardCharsets.UTF_8);
        boolean withAddress = address.length > 0 && address.length < 64;
        int size = 1 + nonce.length + data.length + (withAddress ? 2 + address.length : 0);
        byte[] out = new byte[size];
        out[0] = mode;
        System.arraycopy(nonce, 0, out, 1, nonce.length);
        System.arraycopy(data, 0, out, 1 + nonce.length, data.length);
        if (withAddress) {
            int at = 1 + nonce.length + data.length;
            out[at] = 0x01;
            out[at + 1] = (byte) address.length;
            System.arraycopy(address, 0, out, at + 2, address.length);
        }
        return out;
    }

    /** Parses a HELLO body, accepting the older 48 byte form without a mode byte. */
    public static Hello parseHello(byte[] body, int offset, int length) {
        if (length >= 49) {
            return new Hello(body[offset], slice(body, offset + 1, 16), slice(body, offset + 17, 32));
        }
        if (length >= 48) {
            return new Hello(MODE_PSK, slice(body, offset, 16), slice(body, offset + 16, 32));
        }
        return null;
    }

    /** Builds a HELLO_ACK body: server nonce, MAC or server public key. */
    public static byte[] appendAck(byte[] nonce, byte[] data) {
        byte[] out = new byte[nonce.length + data.length];
        System.arraycopy(nonce, 0, out, 0, nonce.length);
        System.arraycopy(data, 0, out, nonce.length, data.length);
        return out;
    }

    /** Parses a HELLO_ACK body. */
    public static Ack parseAck(byte[] body, int offset, int length) {
        if (length < 48) {
            return null;
        }
        return new Ack(slice(body, offset, 16), slice(body, offset + 16, 32));
    }

    private static byte[] slice(byte[] source, int offset, int length) {
        byte[] out = new byte[length];
        System.arraycopy(source, offset, out, 0, length);
        return out;
    }

    public static byte[] helloMac(String psk, int conv, byte[] nonceC) {
        byte[] c = new byte[4];
        putInt(c, 0, conv);
        return hmac(pskKey(psk), ascii("mk-hello"), c, nonceC);
    }

    public static byte[] ackMac(String psk, int conv, byte[] nonceC, byte[] nonceS) {
        byte[] c = new byte[4];
        putInt(c, 0, conv);
        return hmac(pskKey(psk), ascii("mk-ack"), c, nonceC, nonceS);
    }

    /** The two directional AES-GCM contexts of one channel. */
    public static final class Keys {
        private final SecretKeySpec c2s;
        private final SecretKeySpec s2c;

        private final Cipher sealC2S;
        private final Cipher sealS2C;
        private final Cipher openC2S;
        private final Cipher openS2C;

        public Keys(String psk, byte[] nonceC, byte[] nonceS) {
            this(pskKey(psk), nonceC, nonceS);
        }

        /** Builds the keys from a raw session secret: the PSK or an X25519 result. */
        public Keys(byte[] secret, byte[] nonceC, byte[] nonceS) {
            byte[] master = hmac(secret, ascii("mk-session"), nonceC, nonceS);
            this.c2s = new SecretKeySpec(Arrays.copyOf(hmac(master, ascii("c2s")), 16), "AES");
            this.s2c = new SecretKeySpec(Arrays.copyOf(hmac(master, ascii("s2c")), 16), "AES");
            this.sealC2S = newCipher();
            this.sealS2C = newCipher();
            this.openC2S = newCipher();
            this.openS2C = newCipher();
        }

        private static Cipher newCipher() {
            try {
                return Cipher.getInstance("AES/GCM/NoPadding");
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        private static byte[] nonce(boolean fromClient, long counter) {
            byte[] n = new byte[12];
            n[0] = (byte) (fromClient ? 'c' : 's');
            putLong(n, 4, counter);
            return n;
        }

        /** Encrypts in the client to server direction when fromClient is true. */
        public byte[] seal(byte[] plaintext, long counter, boolean fromClient) {
            Cipher c = fromClient ? sealC2S : sealS2C;
            SecretKeySpec key = fromClient ? c2s : s2c;
            try {
                synchronized (c) {
                    c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce(fromClient, counter)));
                    return c.doFinal(plaintext);
                }
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        /** Decrypts a payload that travelled in the given direction. */
        public byte[] open(byte[] ciphertext, long counter, boolean fromClient) throws GeneralSecurityException {
            Cipher c = fromClient ? openC2S : openS2C;
            SecretKeySpec key = fromClient ? c2s : s2c;
            synchronized (c) {
                c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce(fromClient, counter)));
                return c.doFinal(ciphertext);
            }
        }
    }

    public static int getInt(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16) | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    public static int getShort(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    public static long getLong(byte[] b, int off) {
        return ((long) (b[off] & 0xff) << 56) | ((long) (b[off + 1] & 0xff) << 48)
                | ((long) (b[off + 2] & 0xff) << 40) | ((long) (b[off + 3] & 0xff) << 32)
                | ((long) (b[off + 4] & 0xff) << 24) | ((long) (b[off + 5] & 0xff) << 16)
                | ((long) (b[off + 6] & 0xff) << 8) | (b[off + 7] & 0xff);
    }

    public static void putInt(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    public static void putShort(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 8);
        b[off + 1] = (byte) v;
    }

    public static void putLong(byte[] b, int off, long v) {
        b[off] = (byte) (v >>> 56);
        b[off + 1] = (byte) (v >>> 48);
        b[off + 2] = (byte) (v >>> 40);
        b[off + 3] = (byte) (v >>> 32);
        b[off + 4] = (byte) (v >>> 24);
        b[off + 5] = (byte) (v >>> 16);
        b[off + 6] = (byte) (v >>> 8);
        b[off + 7] = (byte) v;
    }
}
