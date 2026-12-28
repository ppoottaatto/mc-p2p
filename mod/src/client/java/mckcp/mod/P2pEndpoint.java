package mckcp.mod;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import mckcp.net.Addresses;
import mckcp.net.LoopbackBridge;
import mckcp.net.P2pClient;
import mckcp.net.Rendezvous;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns the P2P connection to the home server.
 *
 * <p>Two address forms reach the tunnel, both handled by {@link Addresses}:</p>
 *
 * <ul>
 *   <li>{@code p2p:<secret>} - discover the peer through the rendezvous and
 *       punch; this is what the generated server entry uses.</li>
 *   <li>{@code udp:host:port[#secret]} - connect straight to a known endpoint,
 *       no rendezvous. Punching is still attempted in the background, because
 *       the tunnel answers PUNCH from anybody and that reply is what opens its
 *       NAT.</li>
 * </ul>
 *
 * <p>The home address is never stored in the mod, never printed and never shown
 * in the UI: in rendezvous mode it is only exchanged in encrypted form and then
 * used as a UDP destination.</p>
 */
public final class P2pEndpoint {

    /** Logger; note that addresses are never logged. */
    public static final Logger LOG = LoggerFactory.getLogger("mc-p2p");

    /** Host part of the rendezvous address. */
    public static final String HOST = Addresses.HOST;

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

    private static final Object LOCK = new Object();
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mc-p2p-connect");
        thread.setDaemon(true);
        return thread;
    });

    private static LoopbackBridge bridge;
    private static String bridgePsk;
    private static InetSocketAddress bridgePeer;

    private P2pEndpoint() {
    }

    public static boolean isP2pAddress(String raw) {
        return Addresses.isP2p(raw);
    }

    public static boolean isUdpAddress(String raw) {
        return Addresses.isUdp(raw);
    }

    /** True for both virtual forms. */
    public static boolean isVirtualAddress(String raw) {
        return Addresses.isVirtual(raw);
    }

    /** True when a resolved address points at the pseudo host. */
    public static boolean isP2pHost(String host) {
        return host != null && HOST.equalsIgnoreCase(host.trim());
    }

    /** Extracts the shared secret from a p2p address, falling back to the constant. */
    public static String pskFrom(String raw) {
        return Addresses.pskFromP2p(raw, PSK);
    }

    /** Optional secret of a udp address; null means an anonymous direct connection. */
    public static String udpSecret(String raw) {
        return Addresses.udpSecret(raw);
    }

    /** Target of a udp address, or null when it is malformed. */
    public static InetSocketAddress udpTarget(String raw) {
        return Addresses.udpTarget(raw);
    }

    /** The bridge, if one is up for this secret; used by the server list pinger. */
    public static LoopbackBridge readyFor(String psk) {
        synchronized (LOCK) {
            if (bridge != null && bridge.isOpen() && bridgePeer == null && java.util.Objects.equals(psk, bridgePsk)) {
                return bridge;
            }
            return null;
        }
    }

    /** The bridge, if one is up for this direct endpoint. */
    public static LoopbackBridge readyForDirect(InetSocketAddress peer, String secret) {
        synchronized (LOCK) {
            if (bridge != null && bridge.isOpen() && peer != null && peer.equals(bridgePeer)
                    && java.util.Objects.equals(secret, bridgePsk)) {
                return bridge;
            }
            return null;
        }
    }

    /** Port the pinger should use, or one that is guaranteed to be closed. */
    public static int portFor(String psk) {
        LoopbackBridge ready = readyFor(psk);
        return ready != null ? ready.port() : Addresses.UNREACHABLE_PORT;
    }

    /** Port the pinger should use for a direct endpoint. */
    public static int directPort(InetSocketAddress peer, String secret) {
        LoopbackBridge ready = readyForDirect(peer, secret);
        return ready != null ? ready.port() : Addresses.UNREACHABLE_PORT;
    }

    /** Brings the rendezvous tunnel up for psk, reusing an existing bridge. */
    public static CompletableFuture<LoopbackBridge> establish(String psk) {
        String secret = psk == null || psk.isBlank() ? PSK : psk;
        return CompletableFuture.supplyAsync(() -> {
            synchronized (LOCK) {
                if (bridge != null && bridge.isOpen() && bridgePeer == null && secret.equals(bridgePsk)) {
                    return bridge;
                }
                closeLocked();
                try {
                    P2pClient client = P2pClient.establish(secret, RENDEZVOUS, CONNECT_TIMEOUT_MS);
                    bridge = new LoopbackBridge(client, CHANNEL_TIMEOUT_MS);
                    bridgePsk = secret;
                    bridgePeer = null;
                    return bridge;
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }
        }, EXECUTOR);
    }

    /**
     * Brings a direct tunnel up to a known endpoint, reusing an existing bridge.
     *
     * @param secret shared secret, or null for an anonymous connection (which
     *               is what a plain {@code udp:host:port} asks for)
     */
    public static CompletableFuture<LoopbackBridge> establishDirect(InetSocketAddress peer, String secret) {
        return CompletableFuture.supplyAsync(() -> {
            synchronized (LOCK) {
                if (bridge != null && bridge.isOpen() && peer != null && peer.equals(bridgePeer)
                        && java.util.Objects.equals(secret, bridgePsk)) {
                    return bridge;
                }
                closeLocked();
                try {
                    P2pClient client = P2pClient.direct(secret, peer);
                    bridge = new LoopbackBridge(client, CHANNEL_TIMEOUT_MS);
                    bridgePsk = secret;
                    bridgePeer = peer;
                    return bridge;
                } catch (IOException e) {
                    throw new CompletionException(e);
                }
            }
        }, EXECUTOR);
    }

    private static void closeLocked() {
        if (bridge != null) {
            bridge.close();
            bridge = null;
            bridgePsk = null;
            bridgePeer = null;
        }
    }

    /** Closes everything; used when the game shuts down. */
    public static void shutdown() {
        synchronized (LOCK) {
            closeLocked();
        }
        EXECUTOR.shutdownNow();
    }
}
