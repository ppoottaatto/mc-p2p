package mckcp.net;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import mckcp.proto.Proto;

/**
 * Endpoint exchange over a public ntfy compatible topic, mirroring
 * {@code tunnel/internal/rendezvous}.
 *
 * <p>The topic name is derived from the shared secret and the payload is
 * AES-GCM encrypted with a key derived from the same secret, so neither the
 * topic listing nor the messages reveal anybody's address. Messages are only
 * published when a connection is attempted.</p>
 */
public final class Rendezvous implements AutoCloseable {

    public static final String DEFAULT_BASE = "https://ntfy.sh";

    /** One decoded announcement. */
    public record Message(String role, String endpoint, long stamp, String id) {
    }

    private final String base;
    private final String psk;
    private final String topic;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();
    private final BlockingQueue<Message> inbox = new LinkedBlockingQueue<>();

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private volatile boolean running = true;
    private Thread reader;

    public Rendezvous(String base, String psk) {
        this.base = (base == null || base.isBlank() ? DEFAULT_BASE : base).replaceAll("/+$", "");
        this.psk = psk;
        byte[] hash = Proto.sha256(("mc-p2p-topic-v1|" + psk).getBytes(StandardCharsets.UTF_8));
        this.topic = "mc-p2p-" + HexFormat.of().formatHex(hash).substring(0, 20);
        byte[] k = Proto.sha256(("mc-p2p-rendezvous-v1|" + psk).getBytes(StandardCharsets.UTF_8));
        this.key = new SecretKeySpec(java.util.Arrays.copyOf(k, 16), "AES");
    }

    public String topic() {
        return topic;
    }

    /** Starts the background subscription. */
    public void start() {
        reader = new Thread(this::loop, "mc-p2p-rendezvous");
        reader.setDaemon(true);
        reader.start();
    }

    /** Publishes our endpoint. */
    public void publish(String role, String endpoint) throws IOException {
        String payload = "1|" + role + "|" + endpoint + "|" + System.currentTimeMillis() + "|" + randomId();
        String body = encrypt(payload);
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/" + topic))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("rendezvous publish: HTTP " + response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }

    /** Waits for the next announcement from the peer. */
    public Message poll(long timeoutMs) {
        try {
            return inbox.poll(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private void loop() {
        long backoff = 500;
        while (running) {
            try {
                stream();
                backoff = 500;
            } catch (Exception e) {
                if (!running) {
                    return;
                }
                try {
                    Thread.sleep(backoff);
                } catch (InterruptedException ie) {
                    return;
                }
                backoff = Math.min(backoff * 2, 15000);
            }
        }
    }

    private void stream() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/" + topic + "/raw?since=all"))
                .header("Accept", "text/plain")
                .GET()
                .build();
        HttpResponse<Stream<String>> response = http.send(request, HttpResponse.BodyHandlers.ofLines());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("rendezvous subscribe: HTTP " + response.statusCode());
        }
        try (Stream<String> lines = response.body()) {
            lines.forEach(line -> {
                Message m = decode(line);
                if (m != null) {
                    inbox.offer(m);
                }
            });
        }
    }

    private String randomId() {
        byte[] b = new byte[6];
        random.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }

    private String encrypt(String plain) {
        try {
            byte[] nonce = new byte[12];
            random.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            byte[] sealed = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[nonce.length + sealed.length];
            System.arraycopy(nonce, 0, all, 0, nonce.length);
            System.arraycopy(sealed, 0, all, nonce.length, sealed.length);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(all);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private Message decode(String line) {
        String trimmed = line.trim();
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
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, java.util.Arrays.copyOf(raw, 12)));
            byte[] plain = c.doFinal(raw, 12, raw.length - 12);
            String[] parts = new String(plain, StandardCharsets.UTF_8).split("\\|");
            if (parts.length != 5 || !"1".equals(parts[0])) {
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
            return new Message(parts[1], parts[2], stamp, parts[4]);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    @Override
    public void close() {
        running = false;
        if (reader != null) {
            reader.interrupt();
        }
    }
}
