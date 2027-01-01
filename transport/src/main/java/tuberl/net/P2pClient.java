package tuberl.net;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import tuberl.kcp.KcpStream;
import tuberl.proto.Proto;

/**
 * Client side of the tuberl tunnel.
 *
 * <p>Responsibilities: discover the local endpoints with STUN and the interface
 * table, exchange them over {@link Rendezvous}, punch towards the home tunnel,
 * authenticate a channel with the shared secret and finally expose that channel
 * as a byte stream. One dual stack UDP socket carries every channel (each
 * channel has its own conv).</p>
 *
 * <p>Both address families are used when available: over IPv6 there is usually
 * no NAT, so the IPv6 path either works immediately or after a single round of
 * punching, and it is preferred whenever it answers first.</p>
 */
public final class P2pClient implements Closeable {

    /** Default shared secret, used by the command line tools. */
    public static final String DEFAULT_PSK = "tuberl-change-me-please";

    private static final int PUNCH_INTERVAL_MS = 100;
    private static final int HELLO_INTERVAL_MS = 200;

    /**
     * How long the hole punched IPv4 path gets on its own before the direct
     * IPv6 path is tried as well. The preferred order is IPv4 punching, then
     * IPv6, because a punched IPv4 path is the one that works for peers without
     * public IPv6 addresses.
     */
    private static final long IPV4_PHASE_MS = 700;

    private final String psk;
    private final boolean authenticated;
    private final DatagramSocket socket;
    private final Map<Integer, Channel> channels = new ConcurrentHashMap<>();
    private final List<InetSocketAddress> candidates = new CopyOnWriteArrayList<>();

    private volatile InetSocketAddress peer;
    private volatile boolean peerSettled;
    private volatile boolean handshakeSucceeded;
    private volatile InetSocketAddress publicEndpoint;
    /** "ip:port" the server should see; empty when STUN did not answer. */
    private String reportedAddress = "";
    private static volatile String cachedPublicAddress = "";
    private static volatile long cachedPublicAt = 0L;
    private volatile String publicEndpoint6 = "";
    private volatile boolean running = true;

    private final AtomicBoolean punchAcked = new AtomicBoolean();
    private Thread receiver;
    private Thread ticker;
    private RendezvousManager rendezvous;
    private volatile String[] lazySpecs;
    private volatile long lazyTimeout;

    private P2pClient(String psk, DatagramSocket socket) {
        this.psk = psk;
        this.socket = socket;
        this.authenticated = psk != null && !psk.isBlank();
    }

    /**
     * A client connected straight to a known endpoint: no STUN, no rendezvous
     * and no punching. The handshake goes out immediately and either the
     * endpoint answers or the connection fails.
     */
    public static P2pClient direct(String psk, InetSocketAddress peer) throws IOException {
        P2pClient client = new P2pClient(psk, bindSocket());
        client.peer = peer;
        client.peerSettled = true;
        client.candidates.add(peer);
        client.reportedAddress = discoverReportedAddress(client.socket);
        client.startLoops();
        return client;
    }

    /**
     * Full bring up: STUN, IPv6 discovery, rendezvous, punch. Throws when the
     * peer cannot be reached, which the caller surfaces as the connection error.
     */
    public static P2pClient establish(String psk, String[] rendezvousSpecs, long timeoutMs) throws IOException {
        P2pClient client = new P2pClient(psk, bindSocket());
        client.runEstablish(rendezvousSpecs, timeoutMs);
        return client;
    }

    /**
     * A client whose rendezvous and punch phase runs on the first channel
     * instead of now.
     *
     * <p>The server list pings every entry as soon as the multiplayer screen
     * opens, and that happens on the render thread, so it must not block on
     * STUN and a rendezvous round trip. With this constructor only the sockets
     * are bound; the wait happens later on the bridge's worker thread, which is
     * exactly where the ping is already waiting.</p>
     */
    public static P2pClient lazy(String psk, String[] rendezvousSpecs, long timeoutMs) throws IOException {
        P2pClient client = new P2pClient(psk, bindSocket());
        client.lazySpecs = rendezvousSpecs;
        client.lazyTimeout = timeoutMs;
        return client;
    }

    /**
     * Completes the deferred bring up, if this client has one. Safe to call
     * repeatedly; a failure leaves the client retryable.
     */
    public void ensureEstablished() throws IOException {
        if (lazySpecs == null) {
            return;
        }
        synchronized (this) {
            if (lazySpecs == null) {
                return;
            }
            String[] specs = lazySpecs;
            long timeout = lazyTimeout;
            runEstablish(specs, timeout);
            lazySpecs = null;
        }
    }

    private void runEstablish(String[] rendezvousSpecs, long timeoutMs) throws IOException {
        publicEndpoint = discoverPublic();
        reportedAddress = publicEndpoint == null ? "" : Addresses.format(publicEndpoint);
        publicEndpoint6 = localIPv6Endpoint(socket.getLocalPort());
        startLoops();

        long deadline = System.currentTimeMillis() + timeoutMs;
        if (rendezvous != null) {
            rendezvous.close();
        }
        rendezvous = new RendezvousManager(rendezvousSpecs, psk);
        rendezvous.start();

        InetSocketAddress server = null;
        InetSocketAddress server6 = null;
        long lastPublish = 0;
        while (System.currentTimeMillis() < deadline && server == null) {
            if (System.currentTimeMillis() - lastPublish > 4000) {
                rendezvous.publish("cli", endpointOf(publicEndpoint), publicEndpoint6);
                lastPublish = System.currentTimeMillis();
            }
            Rendezvous.Message message = rendezvous.poll(250);
            if (message == null || !"srv".equals(message.role())) {
                continue;
            }
            server = parseEndpoint(message.endpoint());
            if (message.endpoint6() != null && !message.endpoint6().isBlank()) {
                server6 = parseEndpoint(message.endpoint6());
            }
        }
        if (server == null) {
            throw new IOException("no rendezvous answer");
        }

        if (!candidates.contains(server)) {
            candidates.add(server);
        }
        if (server6 != null && !candidates.contains(server6)) {
            candidates.add(server6);
        }
        peer = server;

        // Do not block on punching: a directly reachable endpoint (typically
        // IPv6, or IPv4 with the firewall open) answers the first HELLO, and
        // the channel is up after one round trip. The puncher only runs in the
        // background, to open the NAT for the endpoints that need it.
        startPuncher(deadline);
    }

    /**
     * Sends PUNCH to every candidate until one answers or a channel is
     * authenticated, so a path that works directly is never delayed by it.
     */
    private void startPuncher(long deadline) {
        Thread puncher = new Thread(() -> {
            long end = Math.min(deadline, System.currentTimeMillis() + 5000);
            while (running && System.currentTimeMillis() < end) {
                if (punchAcked.get() || handshakeSucceeded) {
                    return;
                }
                byte[] token = Proto.randomBytes(8);
                byte[] header = Proto.header(Proto.TYPE_PUNCH, 0, 0);
                byte[] datagram = new byte[header.length + token.length];
                System.arraycopy(header, 0, datagram, 0, header.length);
                System.arraycopy(token, 0, datagram, header.length, token.length);
                sendAll(datagram);
                try {
                    Thread.sleep(PUNCH_INTERVAL_MS);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "tuberl-punch");
        puncher.setDaemon(true);
        puncher.start();
    }

    /** Binds a dual stack socket when the platform supports it. */
    private static DatagramSocket bindSocket() throws IOException {
        try {
            DatagramSocket dual = new DatagramSocket(null);
            dual.bind(new InetSocketAddress(InetAddress.getByName("::"), 0));
            return dual;
        } catch (IOException e) {
            return new DatagramSocket();
        }
    }

    /** Local UDP port used for punching and STUN. */
    public int localPort() {
        return socket.getLocalPort();
    }

    public InetSocketAddress publicEndpoint() {
        return publicEndpoint;
    }

    /** This host's public IPv6 endpoint, or "" when it has none. */
    public String publicEndpoint6() {
        return publicEndpoint6;
    }

    public InetSocketAddress peer() {
        return peer;
    }

    /** All endpoints the tunnel is known at (IPv4 and, when available, IPv6). */
    public List<InetSocketAddress> candidates() {
        return Collections.unmodifiableList(candidates);
    }

    /**
     * One bounded STUN round trip so the server can learn the client address.
     * Cached for five minutes: only the first connection of a session pays the
     * extra round trip. Returns "" when no STUN server answers, in which case
     * the tunnel simply cannot forward the address.
     */
    private static String discoverReportedAddress(java.net.DatagramSocket socket) {
        long now = System.currentTimeMillis();
        if (now - cachedPublicAt < 300_000L && !cachedPublicAddress.isEmpty()) {
            return cachedPublicAddress;
        }
        for (String server : Stun.SERVERS) {
            InetSocketAddress found;
            try {
                found = Stun.discover(socket, server, 400);
            } catch (java.io.IOException error) {
                continue;
            }
            if (found != null) {
                cachedPublicAddress = Addresses.format(found);
                cachedPublicAt = now;
                return cachedPublicAddress;
            }
        }
        return "";
    }

    private InetSocketAddress discoverPublic() {
        for (String server : Stun.SERVERS) {
            try {
                return Stun.discover(socket, server, 1500);
            } catch (IOException ignored) {
                // try the next provider
            }
        }
        return null;
    }

    private void startLoops() {
        receiver = new Thread(this::receiveLoop, "tuberl-recv");
        receiver.setDaemon(true);
        receiver.start();

        ticker = new Thread(this::tickLoop, "tuberl-tick");
        ticker.setDaemon(true);
        ticker.start();
    }

    /** Opens a new authenticated channel and returns its byte stream. */
    public KcpStream open(long timeoutMs) throws IOException {
        ensureEstablished();
        if (peer == null) {
            throw new IOException("peer unknown");
        }
        int conv = Proto.randomInt();
        if (conv == 0) {
            conv = 1;
        }
        Channel channel = new Channel(conv, this);
        channels.put(conv, channel);
        boolean ok = false;
        try {
            long started = System.currentTimeMillis();
            sendHello(channel, 0);
            long deadline = started + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (channel.ready.await(HELLO_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                    if (channel.failure != null) {
                        throw channel.failure;
                    }
                    ok = true;
                    return channel.stream;
                }
                if (channel.failure != null) {
                    throw channel.failure;
                }
                sendHello(channel, System.currentTimeMillis() - started);
            }
            throw new IOException("handshake timeout");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } finally {
            if (!ok) {
                channels.remove(conv);
                channel.stream.close();
            }
        }
    }

    private void sendHello(Channel channel, long elapsedMs) throws IOException {
        byte[] body;
        if (channel.authenticated) {
            body = Proto.appendHello(Proto.MODE_PSK, channel.nonceC,
                    Proto.helloMac(psk, channel.conv, channel.nonceC), reportedAddress);
        } else {
            // No secret to prove: offer an ephemeral X25519 key instead, the
            // same way the vanilla client negotiates its session key.
            if (channel.exchange == null) {
                try {
                    channel.exchange = KeyExchange.generate();
                } catch (java.security.GeneralSecurityException e) {
                    throw new IOException("cannot generate an X25519 key", e);
                }
            }
            body = Proto.appendHello(Proto.MODE_ECDH, channel.nonceC, channel.exchange.publicKey());
        }
        byte[] header = Proto.header(Proto.TYPE_HELLO, channel.conv, 0);
        byte[] datagram = new byte[header.length + body.length];
        System.arraycopy(header, 0, datagram, 0, header.length);
        System.arraycopy(body, 0, datagram, header.length, body.length);
        if (elapsedMs < IPV4_PHASE_MS) {
            // Preferred order is IPv4 hole punching, then a direct IPv6 path:
            // give the punched path a head start instead of racing both.
            if (sendToFirstIPv4(datagram)) {
                return;
            }
        }
        sendAll(datagram);
    }

    /** Sends to the first IPv4 candidate; false when there is none. */
    private boolean sendToFirstIPv4(byte[] datagram) {
        for (InetSocketAddress target : candidates) {
            if (target.getAddress() instanceof java.net.Inet4Address) {
                try {
                    sendTo(target, datagram);
                } catch (IOException ignored) {
                    // fall through to the remaining candidates
                }
                return true;
            }
        }
        return false;
    }

    /**
     * Label of the path that was actually chosen, for the connecting screen.
     *
     * @return "IPv4 P2P", "IPv6 Direct", "IPv6 P2P", or null when nothing is up
     */
    public String pathLabel() {
        InetSocketAddress target = peer;
        if (target == null || target.getAddress() == null) {
            return null;
        }
        if (target.getAddress() instanceof java.net.Inet4Address) {
            return "IPv4 P2P";
        }
        // A punch answer means the peer had to open a path to us first.
        return punchAcked.get() ? "IPv6 P2P" : "IPv6 Direct";
    }

    /**
     * Opens and immediately closes a channel, to prove the whole path works
     * before the game is told to connect.
     *
     * <p>Punching is best effort and runs in the background, so without this a
     * dead path only shows up as a dropped game connection. The caller uses the
     * failure to report a hole punching error instead.</p>
     */
    public void probe(long totalMs) throws IOException {
        ensureEstablished();
        long deadline = System.currentTimeMillis() + totalMs;
        IOException last = new IOException("handshake timeout");
        while (System.currentTimeMillis() < deadline) {
            long remaining = deadline - System.currentTimeMillis();
            try {
                KcpStream stream = open(Math.max(500, Math.min(1500, remaining)));
                stream.close();
                return;
            } catch (IOException e) {
                last = e;
            }
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        }
        throw last;
    }
    void sendData(Channel channel, byte[] segment) throws IOException {
        if (channel.keys == null) {
            throw new IOException("channel not ready");
        }
        long counter = channel.counter.getAndIncrement();
        byte[] body = channel.keys.seal(segment, counter, true);
        byte[] header = Proto.header(Proto.TYPE_DATA, channel.conv, counter);
        byte[] datagram = new byte[header.length + body.length];
        System.arraycopy(header, 0, datagram, 0, header.length);
        System.arraycopy(body, 0, datagram, header.length, body.length);

        InetSocketAddress target = peer;
        if (target == null) {
            throw new IOException("peer unknown");
        }
        sendTo(target, datagram);
    }

    private void sendTo(InetSocketAddress target, byte[] datagram) throws IOException {
        synchronized (socket) {
            socket.send(new DatagramPacket(datagram, datagram.length, target));
        }
    }

    /** Sends to every candidate: used before the path is settled. */
    private void sendAll(byte[] datagram) {
        for (InetSocketAddress target : candidates) {
            try {
                sendTo(target, datagram);
            } catch (IOException ignored) {
                // one family being unreachable must not stop the other
            }
        }
    }

    private void receiveLoop() {
        byte[] buf = new byte[Proto.MAX_DATAGRAM];
        while (running) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                socket.receive(packet);
            } catch (IOException e) {
                if (!running) {
                    return;
                }
                continue;
            }
            Proto.Packet parsed = Proto.parse(buf, packet.getLength());
            if (parsed == null) {
                continue;
            }
            switch (parsed.type()) {
                case Proto.TYPE_PUNCH_ACK -> punchAcked.set(true);
                case Proto.TYPE_PUNCH -> replyPunch(packet);
                case Proto.TYPE_HELLO_ACK -> handleAck(parsed, packet.getAddress(), packet.getPort());
                case Proto.TYPE_DATA -> handleData(parsed);
                case Proto.TYPE_BYE -> {
                    Channel channel = channels.get(parsed.conv());
                    if (channel != null) {
                        channel.stream.close();
                    }
                }
                default -> {
                }
            }
        }
    }

    private void replyPunch(DatagramPacket request) {
        try {
            byte[] header = Proto.header(Proto.TYPE_PUNCH_ACK, 0, 0);
            byte[] payload = new byte[header.length + 8];
            System.arraycopy(header, 0, payload, 0, header.length);
            sendTo(new InetSocketAddress(request.getAddress(), request.getPort()), payload);
        } catch (IOException ignored) {
            // nothing to recover
        }
    }

    private void handleAck(Proto.Packet packet, InetAddress from, int fromPort) {
        Proto.Ack ack = Proto.parseAck(packet.body(), packet.bodyOffset(), packet.bodyLength());
        if (ack == null) {
            return;
        }
        Channel channel = channels.get(packet.conv());
        if (channel == null || channel.keys != null) {
            return;
        }

        if (channel.authenticated) {
            byte[] expected = Proto.ackMac(psk, packet.conv(), channel.nonceC, ack.nonce());
            if (!MessageDigest.isEqual(expected, ack.data())) {
                channel.failure = new AuthenticationException("the tunnel rejected the shared secret");
                channel.ready.countDown();
                return;
            }
            channel.keys = new Proto.Keys(psk, channel.nonceC, ack.nonce());
        } else {
            try {
                if (channel.exchange == null) {
                    throw new java.security.GeneralSecurityException("no local key");
                }
                byte[] shared = channel.exchange.sharedSecret(ack.data());
                channel.keys = new Proto.Keys(shared, channel.nonceC, ack.nonce());
            } catch (java.security.GeneralSecurityException e) {
                channel.failure = new IOException("bad server key", e);
                channel.ready.countDown();
                return;
            }
        }
        handshakeSucceeded = true;

        // The family that answered first is the one the session uses.
        if (!peerSettled) {
            peer = new InetSocketAddress(from, fromPort);
            peerSettled = true;
        }
        channel.ready.countDown();
    }

    private void handleData(Proto.Packet packet) {
        Channel channel = channels.get(packet.conv());
        if (channel == null || channel.keys == null) {
            return;
        }
        byte[] plain;
        try {
            byte[] cipher = new byte[packet.bodyLength()];
            System.arraycopy(packet.body(), packet.bodyOffset(), cipher, 0, cipher.length);
            plain = channel.keys.open(cipher, packet.counter(), false);
        } catch (Exception e) {
            return;
        }
        channel.stream.handlePacket(plain, 0, plain.length);
    }

    private void tickLoop() {
        while (running) {
            for (Channel channel : new ArrayList<>(channels.values())) {
                if (channel.keys != null) {
                    channel.stream.tick();
                }
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    @Override
    public void close() {
        running = false;
        socket.close();
        if (rendezvous != null) {
            rendezvous.close();
        }
        for (Channel channel : new ArrayList<>(channels.values())) {
            channel.stream.close();
        }
        channels.clear();
    }

    static String endpointOf(InetSocketAddress address) {
        return Addresses.format(address);
    }

    static InetSocketAddress parseEndpoint(String text) {
        return Addresses.parseHostPort(text);
    }

    /** This host's public IPv6 endpoint for the given port, or "". */
    private static String localIPv6Endpoint(int port) {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                for (InterfaceAddress address : nif.getInterfaceAddresses()) {
                    InetAddress ip = address.getAddress();
                    if (!(ip instanceof Inet6Address) || ip instanceof Inet4Address) {
                        continue;
                    }
                    if (ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isAnyLocalAddress()) {
                        continue;
                    }
                    byte[] raw = ip.getAddress();
                    if (raw.length != 16 || (raw[0] & 0xe0) != 0x20) {
                        continue; // not 2000::/3
                    }
                    return "[" + ip.getHostAddress() + "]:" + port;
                }
            }
        } catch (Exception ignored) {
            // no IPv6
        }
        return "";
    }

    /** Utility used by tests. */
    public static List<String> stunServers() {
        return new ArrayList<>(List.of(Stun.SERVERS));
    }

    /** One channel; owns its KCP state and keys. */
    static final class Channel {
        final int conv;
        final boolean authenticated;
        final KcpStream stream;
        final byte[] nonceC = Proto.randomBytes(16);
        final AtomicLong counter = new AtomicLong();
        final CountDownLatch ready = new CountDownLatch(1);

        volatile Proto.Keys keys;
        volatile KeyExchange exchange;
        volatile IOException failure;

        Channel(int conv, P2pClient client) {
            this.conv = conv;
            this.authenticated = client.authenticated;
            this.stream = new KcpStream(conv, (buf, len) -> client.sendData(this, java.util.Arrays.copyOf(buf, len)));
        }
    }
}
