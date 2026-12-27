package mckcp.mod;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import mckcp.net.LoopbackBridge;
import mckcp.net.P2pClient;
import mckcp.net.Rendezvous;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns the single P2P connection to the home server.
 *
 * <p>There is deliberately no configuration: the shared secret and the
 * rendezvous service are constants, and the server address is always the
 * literal {@code p2p}. The home address is never stored in the mod, never
 * printed and never shown in the UI - it is only exchanged in encrypted form
 * through the rendezvous and then used as a UDP destination.</p>
 */
public final class P2pEndpoint {

    /** Logger; note that addresses are never logged. */
    public static final Logger LOG = LoggerFactory.getLogger("mc-p2p");

    /** The pseudo address of the server entry. */
    public static final String ADDRESS = "p2p";

    /** Must match the {@code -psk} value the tunnel is started with. */
    public static final String PSK = "mc-p2p-change-me-please";

    /**
     * Transports used only to exchange endpoints, tried in parallel.
     *
     * <p>MQTT comes first because public MQTT brokers are reachable from
     * mainland China more reliably than ntfy.sh; both are just defaults, and
     * either can be replaced (or self hosted) without touching the game code.
     * The list lives in {@link Rendezvous#DEFAULT_SPECS}.</p>
     */
    public static final String[] RENDEZVOUS = Rendezvous.DEFAULT_SPECS;

    /** How long a full bring up (STUN + rendezvous + punch) may take. */
    public static final long CONNECT_TIMEOUT_MS = 10_000;

    /** How long one channel handshake may take once the path is punched. */
    public static final long CHANNEL_TIMEOUT_MS = 10_000;

    private static final Object LOCK = new Object();
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mc-p2p-connect");
        thread.setDaemon(true);
        return thread;
    });

    private static LoopbackBridge bridge;

    private P2pEndpoint() {
    }

    /** True when the given host is the pseudo address. */
    public static boolean isP2p(String host) {
        return host != null && ADDRESS.equalsIgnoreCase(host.trim());
    }

    /** The bridge, if one is already up; used by the server list pinger. */
    public static LoopbackBridge ready() {
        synchronized (LOCK) {
            return bridge != null && bridge.isOpen() ? bridge : null;
        }
    }

    /** Brings the tunnel up, reusing an existing bridge when possible. */
    public static CompletableFuture<LoopbackBridge> establish() {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (LOCK) {
                if (bridge != null && bridge.isOpen()) {
                    return bridge;
                }
                if (bridge != null) {
                    bridge.close();
                    bridge = null;
                }
                try {
                    P2pClient client = P2pClient.establish(PSK, RENDEZVOUS, CONNECT_TIMEOUT_MS);
                    bridge = new LoopbackBridge(client, CHANNEL_TIMEOUT_MS);
                    return bridge;
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }
        }, EXECUTOR);
    }

    /** Closes everything; used when the game shuts down. */
    public static void shutdown() {
        synchronized (LOCK) {
            if (bridge != null) {
                bridge.close();
                bridge = null;
            }
        }
        EXECUTOR.shutdownNow();
    }
}
