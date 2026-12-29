package mckcp.mod;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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

    /** Resource read from the jar; edit it there, no rebuild needed. */
    public static final String SECRET_RESOURCE = "/mc-p2p.txt";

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

    private static volatile String jarSecret;
    private static volatile boolean jarSecretLoaded;

    private P2pEndpoint() {
    }

    /**
     * The shared secret stored in {@code mc-p2p.txt} inside the jar, or "" when
     * the file is missing or carries no secret.
     *
     * <p>Comment lines start with {@code #}, blank lines are ignored and the
     * first other line is the secret.</p>
     */
    public static String jarSecret() {
        if (!jarSecretLoaded) {
            synchronized (LOCK) {
                if (!jarSecretLoaded) {
                    jarSecret = readJarSecret();
                    jarSecretLoaded = true;
                }
            }
        }
        return jarSecret;
    }

    private static String readJarSecret() {
        try (InputStream in = P2pEndpoint.class.getResourceAsStream(SECRET_RESOURCE)) {
            if (in == null) {
                return "";
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                String value = line.trim();
                if (value.isEmpty() || value.startsWith("#")) {
                    continue;
                }
                return value;
            }
        } catch (IOException e) {
            LOG.warn("[mc-p2p] cannot read {}: {}", SECRET_RESOURCE, e.getMessage());
        }
        return "";
    }

    /** The address written into a freshly created server entry. */
    public static String addressFor(String secret) {
        return HOST + ":" + secret;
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

    /** Secret of a p2p address, falling back to the one stored in the jar. */
    public static String pskFrom(String raw) {
        String fromAddress = Addresses.pskFromP2p(raw, "");
        return fromAddress.isEmpty() ? jarSecret() : fromAddress;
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
        String secret = psk == null ? "" : psk.trim();
        if (secret.isEmpty()) {
            return CompletableFuture.failedFuture(
                    new IOException("no shared secret: set one in " + SECRET_RESOURCE + " inside the jar"));
        }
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
