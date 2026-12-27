package mckcp.mod;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;

/**
 * Creates the default multiplayer entry the first time the game runs.
 *
 * <p>Everything else about the entry is plain vanilla: it lives in
 * {@code servers.dat}, can be renamed, reordered, edited or deleted, and is
 * pinged like any other server.</p>
 */
public final class ServerCard {

    private static final String NAME = "\u9ed8\u8ba4"; // "默认"

    private static boolean done;

    private ServerCard() {
    }

    public static void ensure(Minecraft minecraft) {
        if (done) {
            return;
        }
        done = true;
        try {
            ServerList list = new ServerList(minecraft);
            list.load();
            if (list.get(P2pEndpoint.ADDRESS) != null) {
                return;
            }
            list.add(new ServerData(NAME, P2pEndpoint.ADDRESS, ServerData.Type.OTHER), false);
            list.save();
            P2pEndpoint.LOG.info("[mc-p2p] created default server entry");
        } catch (Throwable t) {
            P2pEndpoint.LOG.warn("[mc-p2p] could not create the default server entry", t);
        }
    }
}
