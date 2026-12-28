package mckcp.mod;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.network.chat.Component;

/**
 * Creates the default multiplayer entry the first time the game runs.
 *
 * <p>The name is whatever vanilla calls a new server ({@code
 * selectServer.defaultName}, i.e. "Minecraft Server" or its localisation), and
 * the address is {@code p2p:<shared secret>}. Everything else about the entry
 * is plain vanilla: it lives in {@code servers.dat}, can be renamed, reordered,
 * edited or deleted, and is pinged like any other server. Editing the address
 * is how the password is changed.</p>
 */
public final class ServerCard {

    private static final String DEFAULT_NAME_KEY = "selectServer.defaultName";
    private static final String FALLBACK_NAME = "Minecraft Server";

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
            if (hasP2pEntry(list)) {
                return;
            }
            String name = Component.translatable(DEFAULT_NAME_KEY).getString();
            if (name == null || name.isBlank() || DEFAULT_NAME_KEY.equals(name)) {
                name = FALLBACK_NAME;
            }
            list.add(new ServerData(name, P2pEndpoint.ADDRESS, ServerData.Type.OTHER), false);
            list.save();
            P2pEndpoint.LOG.info("[mc-p2p] created the default server entry");
        } catch (Throwable t) {
            P2pEndpoint.LOG.warn("[mc-p2p] could not create the default server entry", t);
        }
    }

    /** True when any entry already uses a p2p address, whatever its password. */
    private static boolean hasP2pEntry(ServerList list) {
        for (int i = 0; i < list.size(); i++) {
            ServerData data = list.get(i);
            if (data != null && P2pEndpoint.isP2pAddress(data.ip)) {
                return true;
            }
        }
        return false;
    }
}
