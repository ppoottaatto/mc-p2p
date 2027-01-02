package tuberl.net;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import tuberl.proto.Proto;

/**
 * Endpoint exchange between two peers behind NAT.
 *
 * <p>Several interchangeable transports are supported, because any single
 * public service can be blocked or rate limited:</p>
 *
 * <pre>
 *   mqtt://broker.emqx.io:1883    MQTT 3.1.1 with retained messages (no quota)
 *   https://ntfy.sh               ntfy raw topic (publish on demand)
 * </pre>
 *
 * <p>The topic name and the payload key are both derived from the shared
 * secret, and the payload is AES-GCM encrypted, so neither the service nor
 * anybody who guesses the topic can read a peer's address.</p>
 */
public interface Rendezvous extends AutoCloseable {

    /** Transports tried in order when none is configured. */
    String[] DEFAULT_SPECS = {
            "mqtt://broker.emqx.io:1883",
            "mqtt://test.mosquitto.org:1883",
            "https://ntfy.sh",
    };

    /**
     * One decoded announcement.
     *
     * <p>{@code endpoint} is the NAT mapping of the peer's socket.
     * {@code endpoint6} is only set when the peer has a public IPv6 address, in
     * which case the client tries that path first: over IPv6 there is usually
     * no NAT, so the connection either works directly or after a single round
     * of punching.</p>
     */
    record Message(String role, String endpoint, String endpoint6, long stamp, String id) {
    }

    /** Human readable transport name for logs. */
    String name();

    /** Starts receiving; announcements are pushed into sink. */
    void start(Consumer<Message> sink);

    /** Announces our endpoints; endpoint6 may be empty. */
    void publish(String role, String endpoint, String endpoint6) throws IOException;

    @Override
    void close();

    /** Creates a transport from a spec, or null for "off". */
    static Rendezvous open(String spec, String psk) throws IOException {
        String trimmed = spec == null ? "" : spec.trim();
        if (trimmed.isEmpty() || trimmed.equals("off")) {
            return null;
        }
        if (trimmed.startsWith("mqtt://")) {
            return new MqttRendezvous(trimmed.substring("mqtt://".length()), psk);
        }
        if (trimmed.startsWith("signal://")) {
            String rest = trimmed.substring("signal://".length());
            int colon = rest.lastIndexOf(':');
            if (colon <= 0) {
                throw new IOException("signal address must be host:port: " + spec);
            }
            String host = rest.substring(0, colon);
            int port = Integer.parseInt(rest.substring(colon + 1).trim());
            return new SignalRendezvous(host, port, psk);
        }
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return new NtfyRendezvous(trimmed, psk);
        }
        throw new IOException("unknown rendezvous transport: " + spec);
    }

    /** Creates every transport that can be set up. */
    static List<Rendezvous> openAll(String[] specs, String psk) {
        List<Rendezvous> out = new ArrayList<>();
        for (String spec : specs) {
            try {
                Rendezvous transport = open(spec, psk);
                if (transport != null) {
                    out.add(transport);
                }
            } catch (IOException ignored) {
                // an unreachable transport must not stop the others
            }
        }
        return out;
    }

    /** Shared topic/key derivation and payload codec. */
    final class Codec {
        private static final SecureRandom RANDOM = new SecureRandom();

        private Codec() {
        }

        public static String topic(String psk) {
            byte[] hash = Proto.sha256(("tuberl-topic-v1|" + psk).getBytes(StandardCharsets.UTF_8));
            return "tuberl-" + HexFormat.of().formatHex(hash).substring(0, 20);
        }

        public static SecretKeySpec key(String psk) {
            byte[] k = Proto.sha256(("tuberl-rendezvous-v1|" + psk).getBytes(StandardCharsets.UTF_8));
            return new SecretKeySpec(java.util.Arrays.copyOf(k, 16), "AES");
        }

        /**
         * Payload layout: {@code 2|role|endpoint|stamp|id|endpoint6}. Version 1
         * (without the trailing IPv6 field) is still decoded for compatibility.
         */
        public static String encode(SecretKeySpec key, String role, String endpoint, String endpoint6) {
            byte[] id = new byte[6];
            RANDOM.nextBytes(id);
            String plain = "2|" + role + "|" + endpoint + "|" + System.currentTimeMillis() + "|"
                    + HexFormat.of().formatHex(id) + "|" + (endpoint6 == null ? "" : endpoint6);
            try {
                byte[] nonce = new byte[12];
                RANDOM.nextBytes(nonce);
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
                byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
                byte[] all = new byte[nonce.length + sealed.length];
                System.arraycopy(nonce, 0, all, 0, nonce.length);
                System.arraycopy(sealed, 0, all, nonce.length, sealed.length);
                return Base64.getUrlEncoder().withoutPadding().encodeToString(all);
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        public static Message decode(SecretKeySpec key, String text) {
            if (text == null) {
                return null;
            }
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            byte[] raw;
            try {
                raw = Base64.getUrlDecoder().decode(trimmed);
            } catch (IllegalArgumentException e) {
                return null;
            }
            if (raw.length <= 12) {
                return null;
            }
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, java.util.Arrays.copyOf(raw, 12)));
                byte[] plain = cipher.doFinal(raw, 12, raw.length - 12);
                String[] parts = new String(plain, StandardCharsets.UTF_8).split("\\|", -1);
                if (parts.length < 5) {
                    return null;
                }
                // v1 has no IPv6 field; v2 and v3 add it, and v3 appends a
                // server instance id that this client does not need.
                String version = parts[0];
                String endpoint6 = "";
                if ("2".equals(version) || "3".equals(version)) {
                    endpoint6 = parts.length >= 6 ? parts[5] : "";
                } else if (!"1".equals(version)) {
                    return null;
                }
                long stamp;
                try {
                    stamp = Long.parseLong(parts[3]);
                } catch (NumberFormatException e) {
                    stamp = 0;
                }
                if (stamp > 0 && System.currentTimeMillis() - stamp > 10 * 60_000L) {
                    return null; // stale announcement from an earlier attempt
                }
                if (parts[2].isEmpty() || !parts[2].contains(":")) {
                    return null;
                }
                return new Message(parts[1], parts[2], endpoint6, stamp, parts[4]);
            } catch (GeneralSecurityException e) {
                return null;
            }
        }
    }
}
