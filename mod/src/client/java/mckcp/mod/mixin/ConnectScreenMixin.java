package mckcp.mod.mixin;

import java.net.InetSocketAddress;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import mckcp.mod.P2pEndpoint;

/**
 * Replaces the actual socket connect of the vanilla connecting screen.
 *
 * <p>The whole vanilla flow (screen, cancel button, quick play bookkeeping,
 * report environment) already happened by the time {@code connect} is called;
 * only the address the connection is made to is changed to the local bridge.
 * If the tunnel cannot be established the vanilla disconnect screen is shown
 * with the P2P error, which is exactly the place and shape of the vanilla
 * connection error.</p>
 */
@Mixin(ConnectScreen.class)
public class ConnectScreenMixin {

    private static final String PUNCH_FAILED = "P2P\u6253\u6d1e\u5931\u8d25";

    @Redirect(
            method = "startConnecting",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/screens/ConnectScreen;connect("
                            + "Lnet/minecraft/client/Minecraft;"
                            + "Lnet/minecraft/client/multiplayer/resolver/ServerAddress;"
                            + "Lnet/minecraft/client/multiplayer/ServerData;"
                            + "Lnet/minecraft/client/multiplayer/TransferState;)V"))
    private static void mcP2p$connect(ConnectScreen screen, Minecraft minecraft, ServerAddress address,
                                      ServerData serverData, TransferState transferState) {
        // The entry's address carries the configuration, so prefer it over the
        // (already rewritten) resolved address.
        String raw = serverData != null && serverData.ip != null && !serverData.ip.isBlank()
                ? serverData.ip
                : address.getHost();

        ConnectScreenAccess access = (ConnectScreenAccess) screen;

        if (P2pEndpoint.isUdpAddress(raw)) {
            connectDirect(screen, access, minecraft, raw, serverData, transferState);
            return;
        }
        if (!P2pEndpoint.isP2pAddress(raw) && !P2pEndpoint.isP2pHost(address.getHost())) {
            access.mcP2p$invokeConnect(minecraft, address, serverData, transferState);
            return;
        }
        connectRendezvous(screen, access, minecraft, raw, serverData, transferState);
    }

    private static void connectRendezvous(ConnectScreen screen, ConnectScreenAccess access, Minecraft minecraft,
                                          String raw, ServerData serverData, TransferState transferState) {
        String psk = P2pEndpoint.pskFrom(raw);
        if (psk.isEmpty()) {
            // Not a punch failure: there is nothing to try with. Say so, in the
            // same place and shape vanilla reports a failed connection.
            failLikeVanilla(access, minecraft,
                    new java.io.IOException("\u672a\u914d\u7f6e p2p \u5bc6\u7801\uff1a\u8bf7\u4fee\u6539 jar \u5185\u7684 mc-p2p.txt"));
            return;
        }
        P2pEndpoint.establish(psk).whenComplete((bridge, error) -> minecraft.execute(() -> {
            if (minecraft.gui.screen() != screen) {
                return; // cancelled while punching
            }
            if (error != null || bridge == null) {
                fail(access, minecraft, PUNCH_FAILED, error);
                return;
            }
            access.mcP2p$invokeConnect(minecraft,
                    new ServerAddress("127.0.0.1", bridge.port()), serverData, transferState);
        }));
    }

    private static void connectDirect(ConnectScreen screen, ConnectScreenAccess access, Minecraft minecraft,
                                      String raw, ServerData serverData, TransferState transferState) {
        InetSocketAddress target = P2pEndpoint.udpTarget(raw);
        if (target == null) {
            failLikeVanilla(access, minecraft, new IllegalArgumentException("Invalid address"));
            return;
        }
        String secret = P2pEndpoint.udpSecret(raw);
        P2pEndpoint.establishDirect(target, secret).whenComplete((bridge, error) -> minecraft.execute(() -> {
            if (minecraft.gui.screen() != screen) {
                return;
            }
            if (error != null || bridge == null) {
                // Same screen vanilla shows for a failed connection, with the
                // same reason format, so a direct connection fails exactly like
                // any other unreachable server.
                failLikeVanilla(access, minecraft, unwrap(error));
                return;
            }
            access.mcP2p$invokeConnect(minecraft,
                    new ServerAddress("127.0.0.1", bridge.port()), serverData, transferState);
        }));
    }

    /** Vanilla's own failure presentation: connectFailedTitle + generic reason. */
    private static void failLikeVanilla(ConnectScreenAccess access, Minecraft minecraft, Throwable error) {
        Screen parent = access.mcP2p$parent();
        String detail = error == null || error.getMessage() == null ? "unknown" : error.getMessage();
        P2pEndpoint.LOG.warn("[mc-p2p] direct connection failed: {}", detail);
        minecraft.gui.setScreen(new DisconnectedScreen(
                parent,
                access.mcP2p$connectFailedTitle(),
                Component.translatable("disconnect.genericReason", detail)));
    }

    private static Throwable unwrap(Throwable error) {
        if (error instanceof java.util.concurrent.CompletionException && error.getCause() != null) {
            return error.getCause();
        }
        return error;
    }

    private static void fail(ConnectScreenAccess access, Minecraft minecraft, String text, Throwable error) {
        Screen parent = access.mcP2p$parent();
        P2pEndpoint.LOG.warn("[mc-p2p] connection failed: {}", error == null ? "invalid address" : error.getMessage());
        minecraft.gui.setScreen(new DisconnectedScreen(
                parent,
                access.mcP2p$connectFailedTitle(),
                Component.literal(text)));
    }
}
