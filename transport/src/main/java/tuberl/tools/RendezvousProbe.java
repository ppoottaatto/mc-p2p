package tuberl.tools;

import tuberl.net.P2pClient;
import tuberl.net.Rendezvous;
import tuberl.net.RendezvousManager;

/**
 * Publishes a fake client announcement and waits for the tunnel to answer.
 * Verifies that the Go and Java implementations derive the same topic and the
 * same encryption key on a given transport.
 *
 * <pre>
 *   RendezvousProbe mqtt://broker.emqx.io:1883 shared-secret
 *   RendezvousProbe https://ntfy.sh shared-secret
 * </pre>
 */
public final class RendezvousProbe {

    public static void main(String[] args) throws Exception {
        String spec = args.length > 0 ? args[0] : "mqtt://broker.emqx.io:1883";
        String psk = args.length > 1 ? args[1] : P2pClient.DEFAULT_PSK;

        RendezvousManager manager = new RendezvousManager(new String[] {spec}, psk);
        if (manager.isEmpty()) {
            System.out.println("no transport for " + spec);
            System.exit(2);
        }
        System.out.println("using " + manager.names());
        manager.start();
        Thread.sleep(1000);

        for (int attempt = 0; attempt < 20; attempt++) {
            manager.publish("cli", "127.0.0.1:9", "");
            long deadline = System.currentTimeMillis() + 1000;
            while (System.currentTimeMillis() < deadline) {
                Rendezvous.Message message = manager.poll(250);
                if (message != null && "srv".equals(message.role())) {
                    System.out.println("RECEIVED " + message.role() + " " + message.endpoint());
                    manager.close();
                    return;
                }
            }
        }
        System.out.println("TIMEOUT");
        manager.close();
        System.exit(1);
    }
}
