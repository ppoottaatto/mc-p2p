package mckcp.tools;

import java.net.InetSocketAddress;

import mckcp.net.LoopbackBridge;
import mckcp.net.P2pClient;
import mckcp.net.Rendezvous;

/**
 * Reference CLI for the Java transport. It mirrors {@code mkclient}: expose a
 * loopback TCP port that is tunnelled to the home server.
 *
 * <pre>
 *   # direct, no rendezvous (LAN, tests, known endpoint)
 *   BridgeMain --server 127.0.0.1:26000 --psk secret
 *
 *   # the full path the mod uses: STUN + rendezvous + punch
 *   BridgeMain --spec "mqtt://broker.emqx.io:1883" --psk secret
 * </pre>
 */
public final class BridgeMain {

    public static void main(String[] args) throws Exception {
        String server = "127.0.0.1:26000";
        String spec = null;
        String psk = "mc-p2p-change-me-please";
        long timeout = 10000;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--server" -> server = args[++i];
                case "--spec" -> spec = args[++i];
                case "--psk" -> psk = args[++i];
                case "--timeout" -> timeout = Long.parseLong(args[++i]);
                default -> {
                    System.err.println("unknown argument " + args[i]);
                    System.exit(2);
                }
            }
        }

        P2pClient client;
        if (spec == null) {
            int colon = server.lastIndexOf(':');
            InetSocketAddress peer = new InetSocketAddress(
                    server.substring(0, colon), Integer.parseInt(server.substring(colon + 1)));
            client = P2pClient.direct(psk, peer);
        } else {
            client = P2pClient.establish(psk, spec.split(","), timeout);
            System.out.println("PEER " + client.publicEndpoint() + " -> " + client.peer());
        }

        LoopbackBridge bridge = new LoopbackBridge(client, timeout);
        System.out.println("BRIDGE " + bridge.port());
        System.out.flush();

        Thread.currentThread().join();
    }

    private BridgeMain() {
    }

    static {
        // referenced so the default transport list is initialised in this tool too
        Rendezvous.DEFAULT_SPECS.clone();
    }
}
