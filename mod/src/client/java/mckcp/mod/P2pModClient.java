package mckcp.mod;

import net.fabricmc.api.ClientModInitializer;

/** Entry point; all the work happens in the mixins and the server card. */
public class P2pModClient implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        // Note: only the pseudo host is logged, never the entry address, since
        // that one carries the shared secret.
        P2pEndpoint.LOG.info("[mc-p2p] client initialised, server entries using '{}' go through the p2p tunnel",
                P2pEndpoint.HOST);
    }
}
