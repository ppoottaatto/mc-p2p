package tuberl.mod;

import java.util.List;

import tuberl.net.Addresses;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerList;
import net.minecraft.network.chat.Component;

/**
 * Creates the multiplayer entries listed in {@code tuberl.txt} inside the mod
 * jar, the first time the game runs.
 *
 * <p>The file holds one entry per line, {@code name:address}; a line that starts
 * with a known address prefix ({@code p2p:} or {@code udp:}) is taken as an
 * address with the default name, and a line without a colon is an address too.
 * Nothing is validated here: whatever is written is copied into the entry, and
 * the connection itself reports problems.</p>
 *
 * <p>The default name is whatever vanilla calls a new server ({@code
 * selectServer.defaultName}). Entries are never duplicated: a line whose address
 * already exists in {@code servers.dat} is skipped, and the file is the only
 * thing this mod adds to the list.</p>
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
            String defaultName = Component.translatable(DEFAULT_NAME_KEY).getString();
            if (defaultName == null || defaultName.isBlank() || DEFAULT_NAME_KEY.equals(defaultName)) {
                defaultName = FALLBACK_NAME;
            }

            List<Addresses.Entry> entries =
                    Addresses.parseServerList(P2pEndpoint.configText(), defaultName);
            if (entries.isEmpty()) {
                P2pEndpoint.LOG.info(
                        "[tuberl] {} lists no servers, so no entry is created; add lines like "
                                + "'Minecraft:udp:host:port' or 'p2p:<secret>'",
                        P2pEndpoint.CONFIG_RESOURCE);
                return;
            }

            ServerList list = new ServerList(minecraft);
            list.load();
            int added = 0;
            for (Addresses.Entry entry : entries) {
                if (alreadyPresent(list, entry.address())) {
                    continue;
                }
                list.add(new ServerData(entry.name(), entry.address(), ServerData.Type.OTHER), false);
                added++;
            }
            if (added > 0) {
                list.save();
            }
            // Prepare every p2p entry in the background. A vanilla ping only
            // waits a moment, while STUN, rendezvous and punching take a second
            // or two; without this the first ping after starting the game fails
            // and only works once the player has joined the server.
            int warmed = 0;
            for (int i = 0; i < list.size(); i++) {
                ServerData data = list.get(i);
                if (data == null || data.ip == null) {
                    continue;
                }
                if (P2pEndpoint.isP2pAddress(data.ip)) {
                    P2pEndpoint.warmUp(P2pEndpoint.pskFrom(data.ip));
                    warmed++;
                } else if (P2pEndpoint.isTcpAddress(data.ip)) {
                    P2pEndpoint.warmTcp(P2pEndpoint.tcpSecret(data.ip));
                    warmed++;
                }
            }
            P2pEndpoint.LOG.info("[tuberl] {} entr(ies) configured, {} added, {} tunnel(s) warming up",
                    entries.size(), added, warmed);
        } catch (Throwable t) {
            P2pEndpoint.LOG.warn("[tuberl] could not create the configured server entries", t);
        }
    }

    private static boolean alreadyPresent(ServerList list, String address) {
        for (int i = 0; i < list.size(); i++) {
            ServerData data = list.get(i);
            if (data != null && address.equalsIgnoreCase(data.ip)) {
                return true;
            }
        }
        return false;
    }
}
