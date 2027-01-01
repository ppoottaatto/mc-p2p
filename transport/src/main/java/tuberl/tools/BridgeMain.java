package tuberl.tools;

import java.net.InetSocketAddress;

import tuberl.net.Addresses;
import tuberl.net.LoopbackBridge;
import tuberl.net.P2pClient;

/**
 * Reference CLI for the Java transport. It mirrors {@code tuberl-client}: expose a
 * loopback TCP port that is tunnelled to the home server.
 *
 * <pre>
 *   # direct, no rendezvous (LAN, tests, known endpoint)
 *   BridgeMain --server 127.0.0.1:25565 --psk secret
 *
 *   # exactly what the mod does for a udp: address
 *   BridgeMain --address "udp:[2408::1]:25565#secret"
 *
 *   # the full path the mod uses: STUN + rendezvous + punch
 *   BridgeMain --spec "mqtt://broker.emqx.io:1883" --psk secret
 * </pre>
 */
public final class BridgeMain {

    public static void main(String[] args) throws Exception {
        String server = "127.0.0.1:25565";
        String spec = null;
        String address = null;
        String psk = P2pClient.DEFAULT_PSK;
        long timeout = 10000;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--server" -> server = args[++i];
                case "--spec" -> spec = args[++i];
                case "--address" -> address = args[++i];
                case "--psk" -> psk = args[++i];
                case "--timeout" -> timeout = Long.parseLong(args[++i]);
                default -> {
                    System.err.println("unknown argument " + args[i]);
                    System.exit(2);
                }
            }
        }

        P2pClient client;
        if (address != null) {
            InetSocketAddress target = Addresses.udpTarget(address);
            if (target == null) {
                System.err.println("invalid address: " + address);
                System.exit(2);
                return;
            }
            client = P2pClient.direct(Addresses.udpSecret(address), target);
            System.out.println("PEER " + Addresses.format(target));
        } else if (spec != null) {
            client = P2pClient.establish(psk, spec.split(","), timeout);
            System.out.println("PEER " + client.publicEndpoint() + " -> " + client.peer());
        } else {
            int colon = server.lastIndexOf(':');
            InetSocketAddress peer = new InetSocketAddress(
                    server.substring(0, colon), Integer.parseInt(server.substring(colon + 1)));
            client = P2pClient.direct(psk, peer);
        }

        LoopbackBridge bridge = new LoopbackBridge(client, timeout);
        System.out.println("BRIDGE " + bridge.port());
        System.out.flush();

        Thread.currentThread().join();
    }

    private BridgeMain() {
    }
}
