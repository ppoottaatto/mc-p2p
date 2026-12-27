package mckcp.tools;

import java.net.InetSocketAddress;

import mckcp.net.LoopbackBridge;
import mckcp.net.P2pClient;

/**
 * Reference CLI for the Java transport. It mirrors {@code mkclient}: expose a
 * loopback TCP port that is tunnelled to a known tunnel endpoint. Used for
 * interop tests between the Java and the Go implementation.
 *
 * <pre>
 *   BridgeMain --server 127.0.0.1:26000 --listen 25566 --psk secret
 * </pre>
 */
public final class BridgeMain {

    public static void main(String[] args) throws Exception {
        String server = "127.0.0.1:26000";
        String listen = null;
        String psk = "mc-p2p-change-me-please";
        long timeout = 8000;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--server" -> server = args[++i];
                case "--listen" -> listen = args[++i];
                case "--psk" -> psk = args[++i];
                case "--timeout" -> timeout = Long.parseLong(args[++i]);
                default -> {
                    System.err.println("unknown argument " + args[i]);
                    System.exit(2);
                }
            }
        }

        int colon = server.lastIndexOf(':');
        InetSocketAddress peer = new InetSocketAddress(
                server.substring(0, colon), Integer.parseInt(server.substring(colon + 1)));

        P2pClient client = P2pClient.direct(psk, peer);
        LoopbackBridge bridge = new LoopbackBridge(client, timeout);
        System.out.println("BRIDGE " + bridge.port());

        Thread.currentThread().join();
    }
}
