package mckcp.mod;

import net.fabricmc.api.ClientModInitializer;

/** Entry point; all the work happens in the mixins and the server card. */
public class P2pModClient implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        P2pEndpoint.LOG.info("[mc-p2p] client initialised, server entry '{}' uses the p2p tunnel",
                P2pEndpoint.ADDRESS);
    }
}
