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
 * <p>The server entry address doubles as the configuration: it is
 * {@code p2p:<shared secret>}, so the password can be changed by editing the
 * entry in game instead of rebuilding the mod. The compile time constant below
 * is only used when the entry is created and when a bare {@code p2p} address is
 * entered.</p>
 *
 * <p>The home address is never stored in the mod, never printed and never shown
 * in the UI: it is only exchanged in encrypted form through the rendezvous and
 * then used as a UDP destination.</p>
 */
public final class P2pEndpoint {

    /** Logger; note that addresses are never logged. */
    public static final Logger LOG = LoggerFactory.getLogger("mc-p2p");

    /** Host part of the pseudo address. */
    public static final String HOST = "p2p";

    /** Compile time default shared secret; must match the tunnel's -psk. */
    public static final String PSK = "mc-p2p-change-me-please";

    /** The address written into a freshly created server entry. */
    public static final String ADDRESS = HOST + ":" + PSK;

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

    /**
     * Port reported for a p2p address while no tunnel is up. Nothing listens
     * there, so a server list ping fails fast and the entry shows as offline,
     * which is what vanilla does for an unreachable server.
     */
    private static final int UNREACHABLE_PORT = 1;

    private static final Object LOCK = new Object();
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mc-p2p-connect");
        thread.setDaemon(true);
        return thread;
    });

    private static LoopbackBridge bridge;
    private static String bridgePsk;

    private P2pEndpoint() {
    }

    /** True for "p2p", "p2p:secret" and any other spelling of the pseudo host. */
    public static boolean isP2pAddress(String raw) {
        if (raw == null) {
            return false;
        }
        String value = raw.trim();
        if (value.equalsIgnoreCase(HOST)) {
            return true;
        }
        return value.length() > HOST.length() + 1
                && value.regionMatches(true, 0, HOST + ":", 0, HOST.length() + 1);
    }

    /** True when a resolved address points at the pseudo host. */
    public static boolean isP2pHost(String host) {
        return host != null && HOST.equalsIgnoreCase(host.trim());
    }

    /** Extracts the shared secret from an address, falling back to the constant. */
    public static String pskFrom(String raw) {
        if (raw != null) {
            int colon = raw.indexOf(':');
            if (colon >= 0 && colon + 1 < raw.length()) {
                String value = raw.substring(colon + 1).trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return PSK;
    }

    /** The bridge, if one is up for this secret; used by the server list pinger. */
    public static LoopbackBridge readyFor(String psk) {
        synchronized (LOCK) {
            if (bridge != null && bridge.isOpen() && psk.equals(bridgePsk)) {
                return bridge;
            }
            return null;
        }
    }

    /** Port the pinger should use, or one that is guaranteed to be closed. */
    public static int portFor(String psk) {
        LoopbackBridge ready = readyFor(psk);
        return ready != null ? ready.port() : UNREACHABLE_PORT;
    }

    /** Brings the tunnel up for psk, reusing an existing bridge when possible. */
    public static CompletableFuture<LoopbackBridge> establish(String psk) {
        String secret = psk == null || psk.isBlank() ? PSK : psk;
        return CompletableFuture.supplyAsync(() -> {
            synchronized (LOCK) {
                if (bridge != null && bridge.isOpen() && secret.equals(bridgePsk)) {
                    return bridge;
                }
                if (bridge != null) {
                    bridge.close();
                    bridge = null;
                    bridgePsk = null;
                }
                try {
                    P2pClient client = P2pClient.establish(secret, RENDEZVOUS, CONNECT_TIMEOUT_MS);
                    bridge = new LoopbackBridge(client, CHANNEL_TIMEOUT_MS);
                    bridgePsk = secret;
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
                bridgePsk = null;
            }
        }
        EXECUTOR.shutdownNow();
    }
}
