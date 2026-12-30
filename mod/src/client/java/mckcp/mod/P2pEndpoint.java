package mckcp.mod;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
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
 * Owns the P2P connections to the servers the player has entries for.
 *
 * <p>Two address forms reach the tunnel, both handled by {@link Addresses}:</p>
 *
 * <ul>
 *   <li>{@code p2p:<secret>} - discover the peer through the rendezvous and
 *       punch;</li>
 *   <li>{@code udp:host:port[#secret]} - connect straight to a known endpoint,
 *       no rendezvous and no punching.</li>
 * </ul>
 *
 * <p>Every distinct endpoint keeps its own bridge (one loopback listener and one
 * UDP socket), so the server list can ping all of them. Direct bridges only bind
 * sockets, so they can be created from the render thread; rendezvous bridges
 * created for a ping defer STUN and the rendezvous round trip to the first
 * connection, which happens on a worker thread.</p>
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

    /** Shown when hole punching could not bring the path up. */
    public static final String PUNCH_FAILED = "P2P\u6253\u6d1e\u5931\u8d25";

    /** Shown when both the punched path and the direct IPv6 path failed. */
    public static final String PUNCH_AND_IPV6_FAILED = "P2P\u6253\u6d1e\u548cIPv6\u76f4\u8fde\u5747\u5931\u8d25";

    /** Server list read from the jar; edit it there, no rebuild needed. */
    public static final String CONFIG_RESOURCE = "/mc-p2p.txt";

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

    /** How long to keep retrying a probe channel before a join is refused. */
    public static final long VERIFY_TIMEOUT_MS = 8_000;

    /** How long one channel handshake may take once the path is punched. */
    public static final long CHANNEL_TIMEOUT_MS = 10_000;

    private static final Object LOCK = new Object();
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mc-p2p-connect");
        thread.setDaemon(true);
        return thread;
    });

    /** Pre-warming runs on its own threads so a join is never queued behind it. */
    private static final ExecutorService WARMUP = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "mc-p2p-warmup");
        thread.setDaemon(true);
        return thread;
    });

    /** key -> bridge; keys are "p2p|secret" or "udp|host:port|secret". */
    private static final Map<String, LoopbackBridge> BRIDGES = new LinkedHashMap<>();

    private static volatile String configText;
    private static volatile boolean configLoaded;

    private P2pEndpoint() {
    }

    /** The raw contents of {@link #CONFIG_RESOURCE}, or "" when missing. */
    public static String configText() {
        if (!configLoaded) {
            synchronized (LOCK) {
                if (!configLoaded) {
                    configText = readConfig();
                    configLoaded = true;
                }
            }
        }
        return configText;
    }

    private static String readConfig() {
        try (InputStream in = P2pEndpoint.class.getResourceAsStream(CONFIG_RESOURCE)) {
            if (in == null) {
                return "";
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("[mc-p2p] cannot read {}: {}", CONFIG_RESOURCE, e.getMessage());
            return "";
        }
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

    /** Secret of a p2p address, or "" when it has none. */
    public static String pskFrom(String raw) {
        return Addresses.pskFromP2p(raw, "");
    }

    /** Optional secret of a udp address; null means an anonymous direct connection. */
    public static String udpSecret(String raw) {
        return Addresses.udpSecret(raw);
    }

    /** Target of a udp address, or null when it is malformed. */
    public static InetSocketAddress udpTarget(String raw) {
        return Addresses.udpTarget(raw);
    }

    private static String directKey(InetSocketAddress peer, String secret) {
        return "udp|" + Addresses.format(peer) + "|" + (secret == null ? "" : secret);
    }

    private static String rendezvousKey(String secret) {
        return "p2p|" + secret;
    }

    /** The live bridge for a key, or null. Caller holds LOCK. */
    private static LoopbackBridge liveLocked(String key) {
        LoopbackBridge existing = BRIDGES.get(key);
        if (existing == null) {
            return null;
        }
        if (existing.isOpen()) {
            return existing;
        }
        BRIDGES.remove(key);
        existing.close();
        return null;
    }

    /** Gets or creates the bridge for a direct endpoint. Caller holds LOCK. */
    private static LoopbackBridge directBridgeLocked(InetSocketAddress peer, String secret) {
        String key = directKey(peer, secret);
        LoopbackBridge existing = liveLocked(key);
        if (existing != null) {
            return existing;
        }
        try {
            P2pClient client = P2pClient.direct(secret, peer);
            LoopbackBridge created = new LoopbackBridge(client, CHANNEL_TIMEOUT_MS, P2pEndpoint::logFailure);
            BRIDGES.put(key, created);
            return created;
        } catch (IOException e) {
            LOG.warn("[mc-p2p] cannot open a direct bridge: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Gets or creates the bridge for a rendezvous secret. Caller holds LOCK.
     *
     * <p>When {@code deferred} is true the bridge is created without contacting
     * the rendezvous: that happens on the first connection, on a worker thread.
     * This is what lets the server list ping a {@code p2p} entry without the
     * player having to join it once first.</p>
     */
    private static LoopbackBridge rendezvousBridgeLocked(String secret, boolean deferred) {
        String key = rendezvousKey(secret);
        LoopbackBridge existing = liveLocked(key);
        if (existing != null) {
            return existing;
        }
        try {
            P2pClient client = deferred
                    ? P2pClient.lazy(secret, RENDEZVOUS, CONNECT_TIMEOUT_MS)
                    : P2pClient.establish(secret, RENDEZVOUS, CONNECT_TIMEOUT_MS);
            LoopbackBridge created = new LoopbackBridge(client, CHANNEL_TIMEOUT_MS, P2pEndpoint::logFailure);
            BRIDGES.put(key, created);
            if (deferred) {
                // Start the STUN/rendezvous/punch work now, not when the server
                // list pings: a vanilla ping only waits a moment, while this
                // takes a second or two.
                startWarmUp(client);
            }
            return created;
        } catch (IOException e) {
            LOG.warn("[mc-p2p] cannot open a rendezvous bridge: {}", e.getMessage());
            return null;
        }
    }

    /** Starts the deferred bring up in the background. */
    private static void startWarmUp(P2pClient client) {
        WARMUP.execute(() -> {
            try {
                client.ensureEstablished();
            } catch (IOException e) {
                LOG.info("[mc-p2p] tunnel not up yet ({}); the server list ping will retry", e.getMessage());
            }
        });
    }

    /**
     * Prepares a p2p entry in the background so its first ping has something to
     * talk to. Safe to call repeatedly.
     */
    public static void warmUp(String psk) {
        if (psk == null || psk.isBlank()) {
            return;
        }
        try {
            portFor(psk.trim());
        } catch (Throwable t) {
            LOG.debug("[mc-p2p] warm up failed", t);
        }
    }

    /** Port the pinger should use for a rendezvous entry, creating the bridge if needed. */
    public static int portFor(String psk) {
        if (psk == null || psk.isBlank()) {
            return Addresses.UNREACHABLE_PORT;
        }
        synchronized (LOCK) {
            LoopbackBridge ready = rendezvousBridgeLocked(psk.trim(), true);
            return ready != null ? ready.port() : Addresses.UNREACHABLE_PORT;
        }
    }

    /** Port the pinger should use for a direct entry; creates the bridge if needed. */
    public static int directPort(InetSocketAddress peer, String secret) {
        synchronized (LOCK) {
            LoopbackBridge ready = directBridgeLocked(peer, secret);
            return ready != null ? ready.port() : Addresses.UNREACHABLE_PORT;
        }
    }

    /**
     * Brings the rendezvous tunnel up for psk, reusing an existing bridge.
     *
     * <p>A bridge created earlier by a ping is picked up here and its deferred
     * bring up is completed, so a failure still surfaces as a punch failure
     * rather than a bare disconnect.</p>
     */
    public static CompletableFuture<LoopbackBridge> establish(String psk) {
        String secret = psk == null ? "" : psk.trim();
        if (secret.isEmpty()) {
            return CompletableFuture.failedFuture(
                    new IOException("no shared secret: add one to the address, e.g. p2p:<secret>"));
        }
        return CompletableFuture.supplyAsync(() -> {
            LoopbackBridge bridge;
            synchronized (LOCK) {
                bridge = rendezvousBridgeLocked(secret, false);
            }
            if (bridge == null) {
                throw new CompletionException(new IOException("cannot open a rendezvous bridge"));
            }
            try {
                // Finish the deferred bring up (a ping may have created this
                // bridge) and then prove the path: without the probe a dead
                // path only shows up as a dropped game connection instead of
                // the hole punching error.
                bridge.ensureReady();
                bridge.probe(VERIFY_TIMEOUT_MS);
                return bridge;
            } catch (IOException e) {
                throw new CompletionException(e);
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
        if (peer == null) {
            return CompletableFuture.failedFuture(new IOException("invalid address"));
        }
        synchronized (LOCK) {
            LoopbackBridge created = directBridgeLocked(peer, secret);
            if (created == null) {
                return CompletableFuture.failedFuture(new IOException("cannot open a direct bridge"));
            }
            return CompletableFuture.completedFuture(created);
        }
    }

    /**
     * Text for a failed p2p entry, used by the server list and the connect
     * screen. It distinguishes "punching failed" from "punching and IPv6 both
     * failed", so the stronger message only appears when an IPv6 path really
     * existed.
     */
    public static String p2pFailureText(String address) {
        String secret = pskFrom(address);
        boolean ipv6 = false;
        synchronized (LOCK) {
            LoopbackBridge bridge = liveLocked(rendezvousKey(secret));
            ipv6 = bridge != null && bridge.peerHasIPv6();
        }
        return ipv6 ? PUNCH_AND_IPV6_FAILED : PUNCH_FAILED;
    }

    /** Text for a p2p join failure, based on which paths the client tried. */
    public static String p2pFailureText(Throwable error) {
        Throwable cause = error;
        while (cause != null) {
            if (cause instanceof mckcp.net.P2pFailure failure) {
                return failure.ipv6Attempted() ? PUNCH_AND_IPV6_FAILED : PUNCH_FAILED;
            }
            cause = cause.getCause() == cause ? null : cause.getCause();
        }
        return PUNCH_FAILED;
    }

    /** Logs why a channel stopped, so a dropped game connection is explainable. */
    private static void logFailure(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        LOG.warn("[mc-p2p] channel closed: {}: {}", cause.getClass().getSimpleName(), cause.getMessage());
    }

    /** Closes everything; used when the game shuts down. */
    public static void shutdown() {
        synchronized (LOCK) {
            for (LoopbackBridge bridge : BRIDGES.values()) {
                bridge.close();
            }
            BRIDGES.clear();
        }
        EXECUTOR.shutdownNow();
    }
}
