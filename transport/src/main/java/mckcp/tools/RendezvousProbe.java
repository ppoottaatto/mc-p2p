package mckcp.tools;

import mckcp.net.Rendezvous;

/**
 * Publishes a fake client announcement and waits for the tunnel to answer.
 * Verifies that the Go and Java implementations derive the same topic and the
 * same encryption key, i.e. that a real client and a real tunnel can find each
 * other.
 *
 * <pre>
 *   RendezvousProbe https://ntfy.sh shared-secret
 * </pre>
 */
public final class RendezvousProbe {

    public static void main(String[] args) throws Exception {
        String base = args.length > 0 ? args[0] : Rendezvous.DEFAULT_BASE;
        String psk = args.length > 1 ? args[1] : "mc-p2p-change-me-please";

        Rendezvous rendezvous = new Rendezvous(base, psk);
        System.out.println("topic " + rendezvous.topic());
        rendezvous.start();
        Thread.sleep(1000);

        for (int attempt = 0; attempt < 3; attempt++) {
            rendezvous.publish("cli", "127.0.0.1:9");
            for (int i = 0; i < 10; i++) {
                Rendezvous.Message message = rendezvous.poll(500);
                if (message != null && "srv".equals(message.role())) {
                    System.out.println("RECEIVED " + message.role() + " " + message.endpoint());
                    rendezvous.close();
                    return;
                }
            }
        }
        System.out.println("TIMEOUT");
        rendezvous.close();
        System.exit(1);
    }
}
