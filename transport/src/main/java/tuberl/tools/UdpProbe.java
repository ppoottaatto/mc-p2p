package tuberl.tools;

import java.net.InetSocketAddress;

import tuberl.net.Addresses;
import tuberl.net.P2pClient;

/**
 * Dials a {@code udp:} address several times and reports how often the
 * handshake completes, plus how long it takes. Same code path the mod uses, so
 * it reproduces what a player would experience.
 *
 * <pre>
 *   java -cp ... tuberl.tools.UdpProbe "udp:host:port#secret" 6 8000
 * </pre>
 */
public final class UdpProbe {

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("usage: UdpProbe <udp:host:port[#secret]> [attempts] [timeoutMs]");
            System.exit(2);
        }
        String address = args[0];
        int attempts = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        long timeout = args.length > 2 ? Long.parseLong(args[2]) : 8000;
        InetSocketAddress target = Addresses.udpTarget(address);
        if (target == null) {
            System.err.println("invalid address: " + address);
            System.exit(2);
            return;
        }
        String secret = Addresses.udpSecret(address);
        if (secret == null) {
            secret = "";
        }
        System.out.println("target " + Addresses.format(target) + " secret=" + (secret.isEmpty() ? "(none)" : "(set)")
                + " timeout=" + timeout + " ms");

        int ok = 0;
        long slowest = 0;
        for (int i = 1; i <= attempts; i++) {
            long started = System.nanoTime();
            try (P2pClient client = P2pClient.direct(secret, target)) {
                // open() is what performs the handshake; direct() only binds.
                client.open(timeout).close();
                long ms = (System.nanoTime() - started) / 1_000_000L;
                ok++;
                slowest = Math.max(slowest, ms);
                System.out.println("attempt " + i + ": OK   " + ms + " ms, path=" + client.pathLabel());
            } catch (Exception error) {
                long ms = (System.nanoTime() - started) / 1_000_000L;
                System.out.println("attempt " + i + ": FAIL " + ms + " ms, " + error);
            }
            Thread.sleep(600);
        }
        System.out.println("result " + ok + "/" + attempts + " succeeded, slowest ok " + slowest + " ms");
    }

    private UdpProbe() {
    }
}
