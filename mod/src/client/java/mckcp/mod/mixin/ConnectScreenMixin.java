package mckcp.mod.mixin;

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

    private static final String FAILURE_TEXT = "P2P\u6253\u6d1e\u5931\u8d25";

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
        // The entry's address carries the secret, so prefer it over the
        // (already rewritten) resolved address.
        String raw = serverData != null ? serverData.ip : address.getHost();
        boolean p2p = P2pEndpoint.isP2pAddress(raw) || P2pEndpoint.isP2pHost(address.getHost());

        ConnectScreenAccess access = (ConnectScreenAccess) screen;
        if (!p2p) {
            access.mcP2p$invokeConnect(minecraft, address, serverData, transferState);
            return;
        }

        String psk = P2pEndpoint.pskFrom(raw);
        P2pEndpoint.establish(psk).whenComplete((bridge, error) -> minecraft.execute(() -> {
            if (minecraft.gui.screen() != screen) {
                return; // cancelled while punching
            }
            if (error != null || bridge == null) {
                Screen parent = access.mcP2p$parent();
                P2pEndpoint.LOG.warn("[mc-p2p] hole punching failed: {}",
                        error == null ? "unknown" : error.getMessage());
                minecraft.gui.setScreen(new DisconnectedScreen(
                        parent,
                        Component.translatable("connect.failed"),
                        Component.literal(FAILURE_TEXT)));
                return;
            }
            access.mcP2p$invokeConnect(minecraft,
                    new ServerAddress("127.0.0.1", bridge.port()), serverData, transferState);
        }));
    }
}
