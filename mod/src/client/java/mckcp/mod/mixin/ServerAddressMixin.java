package mckcp.mod.mixin;

import net.minecraft.client.multiplayer.resolver.ServerAddress;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import mckcp.mod.P2pEndpoint;
import mckcp.net.LoopbackBridge;

/**
 * Lets the server list pinger talk to the tunnel once it is up, so the entry
 * shows a real MOTD and player count instead of "can't connect".
 *
 * <p>If the tunnel is not up yet the address is left untouched and the ping
 * simply fails, which is what vanilla does for an unreachable server.</p>
 */
@Mixin(ServerAddress.class)
public class ServerAddressMixin {

    @Inject(method = "parseString", at = @At("HEAD"), cancellable = true)
    private static void mcP2p$parse(String address, CallbackInfoReturnable<ServerAddress> cir) {
        if (!P2pEndpoint.isP2p(address)) {
            return;
        }
        LoopbackBridge bridge = P2pEndpoint.ready();
        if (bridge == null) {
            return;
        }
        cir.setReturnValue(new ServerAddress("127.0.0.1", bridge.port()));
    }
}
