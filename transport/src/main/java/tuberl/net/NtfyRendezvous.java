package tuberl.net;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

import javax.crypto.spec.SecretKeySpec;

/** Rendezvous over an ntfy compatible topic. */
public final class NtfyRendezvous implements Rendezvous {

    private final String base;
    private final String topic;
    private final SecretKeySpec key;
    private final Set<String> seen = ConcurrentHashMap.newKeySet();

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private volatile boolean running = true;
    private volatile Consumer<Message> sink = message -> {
    };
    private Thread reader;

    public NtfyRendezvous(String base, String psk) {
        this.base = base.replaceAll("/+$", "");
        this.topic = Codec.topic(psk);
        this.key = Codec.key(psk);
    }

    @Override
    public String name() {
        return base;
    }

    public String topic() {
        return topic;
    }

    @Override
    public void start(Consumer<Message> sink) {
        this.sink = sink;
        reader = new Thread(this::loop, "tuberl-ntfy");
        reader.setDaemon(true);
        reader.start();
    }

    @Override
    public void publish(String role, String endpoint, String endpoint6) throws IOException {
        String body = Codec.encode(key, role, endpoint, endpoint6);
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/" + topic))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                throw new IOException("ntfy publish: HTTP " + response.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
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
            throw new IOException("ntfy subscribe: HTTP " + response.statusCode());
        }
        try (Stream<String> lines = response.body()) {
            lines.forEach(line -> {
                Message message = Codec.decode(key, line);
                if (message != null && seen.add(message.id())) {
                    sink.accept(message);
                }
            });
        }
    }

    @Override
    public void close() {
        running = false;
        if (reader != null) {
            reader.interrupt();
        }
    }

    static String ascii(String s) {
        return new String(s.getBytes(StandardCharsets.US_ASCII), StandardCharsets.US_ASCII);
    }
}
