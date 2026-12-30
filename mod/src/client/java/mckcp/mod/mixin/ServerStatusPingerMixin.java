package mckcp.mod.mixin;

import mckcp.mod.P2pEndpoint;

import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.ServerStatusPinger;
import net.minecraft.network.chat.Component;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Replaces the generic "cannot connect" status in the server list, but only for
 * entries this mod owns.
 *
 * <p>Vanilla reports every failed ping the same way. For a {@code p2p} entry the
 * reason is worth spelling out, because hole punching can fail while a direct
 * IPv6 path would still have worked.</p>
 */
@Mixin(ServerStatusPinger.class)
public class ServerStatusPingerMixin {

    @Inject(method = "onPingFailed", at = @At("TAIL"))
    private void mcP2p$explainFailure(Component reason, ServerData data, CallbackInfo callback) {
        if (data == null || data.ip == null || !P2pEndpoint.isP2pAddress(data.ip)) {
            return;
        }
        data.status = Component.literal(P2pEndpoint.p2pFailureText(data.ip));
    }
}
