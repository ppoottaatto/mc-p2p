package tuberl.net;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs several rendezvous transports at once and funnels everything they
 * receive into one queue, so a peer that can reach only one of them still
 * connects.
 */
public final class RendezvousManager implements AutoCloseable {

    private final List<Rendezvous> transports;
    private final BlockingQueue<Rendezvous.Message> inbox = new LinkedBlockingQueue<>();

    public RendezvousManager(String[] specs, String psk) {
        this.transports = Rendezvous.openAll(specs, psk);
    }

    public void start() {
        Consumer<Rendezvous.Message> sink = inbox::offer;
        for (Rendezvous transport : transports) {
            transport.start(sink);
        }
    }

    /** Publishes on every transport; failures are ignored, at least one wins. */
    public void publish(String role, String endpoint, String endpoint6) {
        for (Rendezvous transport : transports) {
            try {
                transport.publish(role, endpoint, endpoint6);
            } catch (IOException ignored) {
                // another transport may still deliver
            }
        }
    }

    public Rendezvous.Message poll(long timeoutMs) {
        try {
            return inbox.poll(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    public List<String> names() {
        List<String> names = new ArrayList<>(transports.size());
        for (Rendezvous transport : transports) {
            names.add(transport.name());
        }
        return names;
    }

    public boolean isEmpty() {
        return transports.isEmpty();
    }

    @Override
    public void close() {
        for (Rendezvous transport : transports) {
            transport.close();
        }
    }
}
