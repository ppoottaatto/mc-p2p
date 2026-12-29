package mckcp.mod;

import net.fabricmc.api.ClientModInitializer;

/** Entry point; all the work happens in the mixins and the server card. */
public class P2pModClient implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        // Only the pseudo host is logged, never an address: entries carry the
        // shared secret.
        String secret = P2pEndpoint.jarSecret();
        if (secret.isEmpty()) {
            P2pEndpoint.LOG.info(
                    "[mc-p2p] ready, but {} carries no secret: no server entry will be created. "
                            + "'udp:<host>:<port>' addresses work without one.",
                    P2pEndpoint.SECRET_RESOURCE);
        } else {
            P2pEndpoint.LOG.info("[mc-p2p] ready, '{}' addresses use the secret from {}",
                    P2pEndpoint.HOST, P2pEndpoint.SECRET_RESOURCE);
        }
    }
}
