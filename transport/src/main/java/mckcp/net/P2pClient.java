package mckcp.net;

import java.io.Closeable;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import mckcp.kcp.KcpStream;
import mckcp.proto.Proto;

/**
 * Client side of the mc-p2p tunnel.
 *
 * <p>Responsibilities: discover the local public endpoint with STUN, exchange
 * endpoints over {@link Rendezvous}, punch the NAT towards the home tunnel,
 * authenticate a channel with the shared secret and finally expose that
 * channel as a byte stream. One UDP socket carries every channel (each channel
 * has its own conv), so a Minecraft status ping and the game connection can
 * coexist and reconnecting does not require a new punch.</p>
 */
public final class P2pClient implements Closeable {

    /** Default shared secret; must match the value the tunnel is started with. */
    public static final String DEFAULT_PSK = "mc-p2p-change-me-please";

    private static final int PUNCH_INTERVAL_MS = 100;
    private static final int HELLO_INTERVAL_MS = 200;

    private final String psk;
    private final DatagramSocket socket;
    private final Map<Integer, Channel> channels = new ConcurrentHashMap<>();

    private volatile InetSocketAddress peer;
    private volatile InetSocketAddress publicEndpoint;
    private volatile boolean running = true;

    private final AtomicBoolean punchAcked = new AtomicBoolean();
    private Thread receiver;
    private Thread ticker;
    private Rendezvous rendezvous;

    private P2pClient(String psk, DatagramSocket socket) {
        this.psk = psk;
        this.socket = socket;
    }

    /** A client connected to a known endpoint without STUN or rendezvous. */
    public static P2pClient direct(String psk, InetSocketAddress peer) throws IOException {
        DatagramSocket socket = new DatagramSocket();
        socket.setSoTimeout(0);
        P2pClient client = new P2pClient(psk, socket);
        client.peer = peer;
        client.startLoops();
        return client;
    }

    /**
     * Full bring up: STUN, rendezvous, punch. Throws when the peer cannot be
     * reached, which the caller surfaces as the connection error.
     */
    public static P2pClient establish(String psk, String rendezvousBase, long timeoutMs) throws IOException {
        DatagramSocket socket = new DatagramSocket();
        socket.setSoTimeout(0);
        P2pClient client = new P2pClient(psk, socket);

        client.publicEndpoint = client.discoverPublic();
        client.startLoops();

        long deadline = System.currentTimeMillis() + timeoutMs;
        client.rendezvous = new Rendezvous(rendezvousBase, psk);
        client.rendezvous.start();

        InetSocketAddress server = null;
        long lastPublish = 0;
        while (System.currentTimeMillis() < deadline && server == null) {
            if (System.currentTimeMillis() - lastPublish > 1000) {
                try {
                    client.rendezvous.publish("cli", endpointOf(client.publicEndpoint));
                    lastPublish = System.currentTimeMillis();
                } catch (IOException ignored) {
                    // a retry follows on the next iteration
                }
            }
            Rendezvous.Message message = client.rendezvous.poll(250);
            if (message == null) {
                continue;
            }
            if (!"srv".equals(message.role())) {
                continue;
            }
            server = parseEndpoint(message.endpoint());
        }
        if (server == null) {
            client.close();
            throw new IOException("no rendezvous answer");
        }
        client.peer = server;

        if (!client.punch(deadline)) {
            client.close();
            throw new IOException("punch did not complete");
        }
        return client;
    }

    /** Local UDP port used for punching and STUN. */
    public int localPort() {
        return socket.getLocalPort();
    }

    public InetSocketAddress publicEndpoint() {
        return publicEndpoint;
    }

    public InetSocketAddress peer() {
        return peer;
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

    /** Sends PUNCH until the tunnel answers, which opens both NAT bindings. */
    private boolean punch(long deadline) throws IOException {
        long end = Math.min(deadline, System.currentTimeMillis() + 5000);
        while (System.currentTimeMillis() < end) {
            if (punchAcked.get()) {
                return true;
            }
            byte[] token = Proto.randomBytes(8);
            byte[] packet = Proto.header(Proto.TYPE_PUNCH, 0, 0);
            byte[] datagram = new byte[packet.length + token.length];
            System.arraycopy(packet, 0, datagram, 0, packet.length);
            System.arraycopy(token, 0, datagram, packet.length, token.length);
            send(datagram);
            try {
                Thread.sleep(PUNCH_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return punchAcked.get();
    }

    private void startLoops() {
        receiver = new Thread(this::receiveLoop, "mc-p2p-recv");
        receiver.setDaemon(true);
        receiver.start();

        ticker = new Thread(this::tickLoop, "mc-p2p-tick");
        ticker.setDaemon(true);
        ticker.start();
    }

    /** Opens a new authenticated channel and returns its byte stream. */
    public KcpStream open(long timeoutMs) throws IOException {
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
            sendHello(channel);
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                if (channel.ready.await(HELLO_INTERVAL_MS, TimeUnit.MILLISECONDS)) {
                    if (channel.failure != null) {
                        throw new IOException(channel.failure);
                    }
                    ok = true;
                    return channel.stream;
                }
                if (channel.failure != null) {
                    throw new IOException(channel.failure);
                }
                sendHello(channel);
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

    private void sendHello(Channel channel) throws IOException {
        byte[] mac = Proto.helloMac(psk, channel.conv, channel.nonceC);
        byte[] header = Proto.header(Proto.TYPE_HELLO, channel.conv, 0);
        byte[] datagram = new byte[header.length + channel.nonceC.length + mac.length];
        System.arraycopy(header, 0, datagram, 0, header.length);
        System.arraycopy(channel.nonceC, 0, datagram, header.length, channel.nonceC.length);
        System.arraycopy(mac, 0, datagram, header.length + channel.nonceC.length, mac.length);
        send(datagram);
    }

    void sendData(Channel channel, byte[] segment) throws IOException {
        if (channel.keys == null) {
            throw new IOException("channel not authenticated");
        }
        long counter = channel.counter.getAndIncrement();
        byte[] sealed = channel.keys.seal(segment, counter, true);
        byte[] header = Proto.header(Proto.TYPE_DATA, channel.conv, counter);
        byte[] datagram = new byte[header.length + sealed.length];
        System.arraycopy(header, 0, datagram, 0, header.length);
        System.arraycopy(sealed, 0, datagram, header.length, sealed.length);
        send(datagram);
    }

    private void send(byte[] datagram) throws IOException {
        InetSocketAddress target = peer;
        if (target == null) {
            throw new IOException("peer unknown");
        }
        synchronized (socket) {
            socket.send(new DatagramPacket(datagram, datagram.length, target));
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
                case Proto.TYPE_PUNCH -> {
                    // the tunnel only pings us when it wants our binding open
                    byte[] ack = new byte[Proto.HEADER_LEN + 8];
                    byte[] header = Proto.header(Proto.TYPE_PUNCH_ACK, 0, 0);
                    System.arraycopy(header, 0, ack, 0, header.length);
                    try {
                        send(ack);
                    } catch (IOException ignored) {
                        // nothing to recover
                    }
                }
                case Proto.TYPE_HELLO_ACK -> handleAck(parsed);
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

    private void handleAck(Proto.Packet packet) {
        Channel channel = channels.get(packet.conv());
        if (channel == null || channel.keys != null || packet.bodyLength() < 48) {
            return;
        }
        byte[] nonceS = new byte[16];
        System.arraycopy(packet.body(), packet.bodyOffset(), nonceS, 0, 16);
        byte[] mac = new byte[32];
        System.arraycopy(packet.body(), packet.bodyOffset() + 16, mac, 0, 32);
        byte[] expected = Proto.ackMac(psk, packet.conv(), channel.nonceC, nonceS);
        if (!MessageDigest.isEqual(expected, mac)) {
            channel.failure = "server failed authentication";
            channel.ready.countDown();
            return;
        }
        channel.keys = new Proto.Keys(psk, channel.nonceC, nonceS);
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

    private static String endpointOf(InetSocketAddress address) {
        if (address == null) {
            return "0.0.0.0:0";
        }
        return address.getAddress().getHostAddress() + ":" + address.getPort();
    }

    private static InetSocketAddress parseEndpoint(String text) {
        int colon = text.lastIndexOf(':');
        if (colon <= 0) {
            return null;
        }
        try {
            String host = text.substring(0, colon);
            int port = Integer.parseInt(text.substring(colon + 1));
            return new InetSocketAddress(InetAddress.getByName(host), port);
        } catch (Exception e) {
            return null;
        }
    }

    /** One channel; owns its KCP state and keys. */
    static final class Channel {
        final int conv;
        final KcpStream stream;
        final byte[] nonceC = Proto.randomBytes(16);
        final AtomicLong counter = new AtomicLong();
        final CountDownLatch ready = new CountDownLatch(1);

        volatile Proto.Keys keys;
        volatile String failure;

        Channel(int conv, P2pClient client) {
            this.conv = conv;
            this.stream = new KcpStream(conv, (buf, len) -> client.sendData(this, java.util.Arrays.copyOf(buf, len)));
        }
    }

    /** Utility used by tests. */
    public static List<String> stunServers() {
        List<String> list = new ArrayList<>();
        for (String s : Stun.SERVERS) {
            list.add(s);
        }
        return list;
    }

}
