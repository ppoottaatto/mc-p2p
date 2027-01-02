package tuberl.mod;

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

import tuberl.net.Addresses;
import tuberl.net.LoopbackBridge;
import tuberl.net.P2pClient;
import tuberl.net.Rendezvous;
import tuberl.net.RendezvousManager;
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
    public static final Logger LOG = LoggerFactory.getLogger("tuberl");

    /** Host part of the rendezvous address. */
    public static final String HOST = Addresses.HOST;

    /** Path labels remembered per connecting screen, weakly held. */
    private static final Map<Object, String> CONNECTING_LABELS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    /** Records the path label for a connecting screen, for its title text. */
    public static void setConnectingLabel(Object screen, String label) {
        if (screen == null || label == null) {
            return;
        }
        CONNECTING_LABELS.put(screen, label);
    }

    /** The label to append to the connecting screen title, or null. */
    public static String connectingLabel(Object screen) {
        return screen == null ? null : CONNECTING_LABELS.get(screen);
    }

    /** Server list read from the jar; edit it there, no rebuild needed. */
    public static final String CONFIG_RESOURCE = "/tuberl.cfg";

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

    /** How long to wait for the rendezvous to report the server IPv6. */
    public static final long LOOKUP_TIMEOUT_MS = 8_000;

    private static final Object LOCK = new Object();
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "tuberl-connect");
        thread.setDaemon(true);
        return thread;
    });

    /** Pre-warming runs on its own threads so a join is never queued behind it. */
    private static final ExecutorService WARMUP = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "tuberl-warmup");
        thread.setDaemon(true);
        return thread;
    });

    /** key -> bridge; keys are "p2p|secret" or "udp|host:port|secret". */
    private static final Map<String, LoopbackBridge> BRIDGES = new LinkedHashMap<>();
    /** IPv6 endpoint per tcp: secret, learned from the rendezvous. */
    private static final Map<String, InetSocketAddress> TCP_TARGETS = new LinkedHashMap<>();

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

    /** Name of the file inside the game's config directory. */
    private static final String CONFIG_FILE = "tuberl.cfg";

    /**
     * Server list: {@code config/tuberl.cfg} when it exists, otherwise the copy
     * bundled in the jar, which is written there first so it can be edited
     * without unpacking the module.
     */
    private static java.nio.file.Path configPath() {
        try {
            return net.fabricmc.loader.api.FabricLoader.getInstance()
                    .getConfigDir().resolve(CONFIG_FILE);
        } catch (Throwable error) {
            return java.nio.file.Paths.get("config", CONFIG_FILE);
        }
    }

    private static String readContextFile(java.nio.file.Path path) {
        try {
            return java.nio.file.Files.exists(path) ? java.nio.file.Files.readString(path) : null;
        } catch (IOException error) {
            return null;
        }
    }

    private static String readConfig() {
        java.nio.file.Path path = configPath();
        String external = readContextFile(path);
        if (external != null) {
            return external;
        }
        // First run: seed the config directory from the bundled template.
        try (InputStream in = P2pEndpoint.class.getResourceAsStream(CONFIG_RESOURCE)) {
            if (in == null) {
                return "";
            }
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            in.transferTo(buffer);
            String seed = buffer.toString(java.nio.charset.StandardCharsets.UTF_8);
            try {
                java.nio.file.Files.createDirectories(path.getParent());
                java.nio.file.Files.writeString(path, seed);
            } catch (IOException ignored) {
                // read-only config dir: still use the template for this session
            }
            return seed;
        } catch (IOException error) {
            return "";
        }
    }

    private static String readConfigOld() {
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
            LOG.warn("[tuberl] cannot read {}: {}", CONFIG_RESOURCE, e.getMessage());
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

    /** True for {@code tcp:<secret>}: plain TCP to the server's public IPv6. */
    public static boolean isTcpAddress(String raw) {
        return Addresses.isTcp(raw);
    }

    /** Secret of a {@code tcp:} address, or "". */
    public static String tcpSecret(String raw) {
        return Addresses.tcpSecret(raw);
    }

    /** The IPv6 endpoint learned for a {@code tcp:} secret, or null. */
    public static InetSocketAddress tcpTarget(String secret) {
        synchronized (LOCK) {
            return TCP_TARGETS.get(secret);
        }
    }

    /**
     * Asks the rendezvous for the server's public IPv6 address and caches it.
     *
     * <p>The port comes from the advertised endpoint: the tunnel listens on the
     * same port the Minecraft server uses, so it is the TCP port as well.</p>
     */
    public static CompletableFuture<InetSocketAddress> resolveTcp(String secret) {
        String key = secret == null ? "" : secret.trim();
        if (key.isEmpty()) {
            return CompletableFuture.failedFuture(new IOException("no shared secret in the tcp: address"));
        }
        InetSocketAddress cached = tcpTarget(key);
        if (cached != null) {
            return CompletableFuture.completedFuture(cached);
        }
        return CompletableFuture.supplyAsync(() -> {
            RendezvousManager manager = new RendezvousManager(RENDEZVOUS, key);
            manager.start();
            try {
                long deadline = System.currentTimeMillis() + LOOKUP_TIMEOUT_MS;
                long lastPublish = 0;
                while (System.currentTimeMillis() < deadline) {
                    if (System.currentTimeMillis() - lastPublish > 3000) {
                        manager.publish("cli", "", "");
                        lastPublish = System.currentTimeMillis();
                    }
                    Rendezvous.Message message = manager.poll(250);
                    if (message == null || !"srv".equals(message.role())) {
                        continue;
                    }
                    InetSocketAddress target = Addresses.parseHostPort(message.endpoint6());
                    if (target != null) {
                        synchronized (LOCK) {
                            TCP_TARGETS.put(key, target);
                        }
                        return target;
                    }
                }
            } finally {
                manager.close();
            }
            throw new CompletionException(new IOException("the server reported no public IPv6 address"));
        }, EXECUTOR);
    }

    /** Resolves a {@code tcp:} secret in the background, for the server list ping. */
    public static void warmTcp(String secret) {
        resolveTcp(secret);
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
            LOG.warn("[tuberl] cannot open a direct bridge: {}", e.getMessage());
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
        return rendezvousBridgeLocked(secret, deferred, RENDEZVOUS);
    }

    private static LoopbackBridge rendezvousBridgeLocked(String secret, boolean deferred, String[] specs) {
        String[] transports = specs == null || specs.length == 0 ? RENDEZVOUS : specs;
        String key = rendezvousKey(secret) + (transports == RENDEZVOUS ? "" : "|" + String.join(",", transports));
        LoopbackBridge existing = liveLocked(key);
        if (existing != null) {
            return existing;
        }
        try {
            P2pClient client = deferred
                    ? P2pClient.lazy(secret, transports, CONNECT_TIMEOUT_MS)
                    : P2pClient.establish(secret, transports, CONNECT_TIMEOUT_MS);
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
            LOG.warn("[tuberl] cannot open a rendezvous bridge: {}", e.getMessage());
            return null;
        }
    }

    /** Starts the deferred bring up in the background. */
    private static void startWarmUp(P2pClient client) {
        WARMUP.execute(() -> {
            try {
                client.ensureEstablished();
            } catch (IOException e) {
                LOG.info("[tuberl] tunnel not up yet ({}); the server list ping will retry", e.getMessage());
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
            LOG.debug("[tuberl] warm up failed", t);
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
        return establish(psk, RENDEZVOUS);
    }

    /**
     * Self-hosted signalling: the channel needs no secret of its own, and the data
     * channel connects anonymously (X25519), so a gateway started with {@code -psk}
     * does not reject it as a wrong secret. Do not enable {@code -psk-only} on a
     * gateway used this way.
     */
    public static CompletableFuture<LoopbackBridge> establishSelf(String[] specs) {
        return establish("", specs);
    }

    public static CompletableFuture<LoopbackBridge> establish(String psk, String[] specs) {
        String secret = psk == null ? "" : psk.trim();
        if (secret.isEmpty()) {
            return CompletableFuture.failedFuture(
                    new IOException("no shared secret: add one to the address, e.g. p2p:<secret>"));
        }
        return CompletableFuture.supplyAsync(() -> {
            LoopbackBridge bridge;
            synchronized (LOCK) {
                bridge = rendezvousBridgeLocked(secret, false, specs);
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
    /** Which path won the race, and where to connect to use it. */
    public record Choice(String path, InetSocketAddress address) {
    }

    /** How long the UDP attempt runs alone before TCP is started too. */
    public static final long RACE_TCP_DELAY_MS = 50;
    /** TCP connect budget during the race. */
    public static final long RACE_TCP_TIMEOUT_MS = 3_000;
    /** How long the UDP handshake may take to prove itself. */
    public static final long RACE_UDP_PROBE_MS = 4_000;

    /** {@code tcp:host:port} means plain TCP, no rendezvous and no tunnel. */
    public static boolean isTcpDirectAddress(String raw) {
        return Addresses.isTcpDirect(raw);
    }

    public static InetSocketAddress tcpDirectTarget(String raw) {
        return Addresses.parseHostPort(Addresses.tcpSecret(raw));
    }

    /** A bare {@code host:port} entry takes part in the UDP/TCP race. */
    public static boolean isRacyAddress(String raw) {
        return Addresses.isRacy(raw);
    }

    /**
     * Starts the UDP tunnel immediately and vanilla TCP 50 ms later, keeping
     * whichever proves itself first. The loser is abandoned, so a server that
     * only answers one protocol still connects without the user choosing.
     */
    public static CompletableFuture<Choice> race(String address, String secret) {
        return CompletableFuture.supplyAsync(() -> {
            InetSocketAddress peer = Addresses.parseHostPort(address);
            if (peer == null) {
                throw new java.util.concurrent.CompletionException(new IOException("invalid address: " + address));
            }
            java.util.concurrent.atomic.AtomicReference<LoopbackBridge> udpBridge =
                    new java.util.concurrent.atomic.AtomicReference<>();
            CompletableFuture<Choice> udp = CompletableFuture.supplyAsync(() -> {
                LoopbackBridge bridge;
                synchronized (LOCK) {
                    bridge = directBridgeLocked(peer, secret);
                }
                if (bridge == null) {
                    throw new java.util.concurrent.CompletionException(new IOException("cannot open a direct bridge"));
                }
                udpBridge.set(bridge);
                try {
                    bridge.probe(RACE_UDP_PROBE_MS);
                } catch (IOException error) {
                    throw new java.util.concurrent.CompletionException(error);
                }
                return new Choice("UDP", new InetSocketAddress("127.0.0.1", bridge.port()));
            }, EXECUTOR);

            CompletableFuture<Choice> tcp = CompletableFuture.supplyAsync(() -> {
                try {
                    Thread.sleep(RACE_TCP_DELAY_MS);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                }
                try (java.net.Socket socket = new java.net.Socket()) {
                    socket.connect(peer, (int) RACE_TCP_TIMEOUT_MS);
                    return new Choice("TCP", peer);
                } catch (IOException error) {
                    throw new java.util.concurrent.CompletionException(error);
                }
            }, EXECUTOR);

            CompletableFuture<Choice> winner = new CompletableFuture<>();
            udp.whenComplete((choice, error) -> {
                if (error != null) {
                    // UDP is out; only report once TCP has also failed.
                    tcp.whenComplete((tcpChoice, tcpError) -> {
                        if (tcpError != null) {
                            winner.completeExceptionally(error);
                        }
                    });
                    return;
                }
                if (!winner.complete(choice)) {
                    // TCP won while this bridge was still coming up.
                    closeBridge(udpBridge.get());
                }
            });
            tcp.whenComplete((choice, error) -> {
                if (error == null && winner.complete(choice)) {
                    // Vanilla TCP won: drop the tunnel that opened meanwhile, so
                    // nothing keeps handshaking in the background.
                    closeBridge(udpBridge.get());
                }
            });
            try {
                return winner.get(CONNECT_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Exception error) {
                throw new java.util.concurrent.CompletionException(error);
            }
        }, EXECUTOR);
    }

    private static void closeBridge(LoopbackBridge bridge) {
        if (bridge != null) {
            bridge.close();
        }
    }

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

    /** Logs why a channel stopped, so a dropped game connection is explainable. */
    private static void logFailure(Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        LOG.warn("[tuberl] channel closed: {}: {}", cause.getClass().getSimpleName(), cause.getMessage());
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
