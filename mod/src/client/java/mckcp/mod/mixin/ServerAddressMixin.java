package mckcp.mod.mixin;

import net.minecraft.client.multiplayer.resolver.ServerAddress;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import mckcp.mod.P2pEndpoint;

/**
 * Makes the pseudo address usable by vanilla code.
 *
 * <p>{@code p2p:<secret>} is not a valid host:port pair as far as Guava is
 * concerned, so without this the server list ping would fail with an invalid
 * address and the edit screen would refuse to save. Both are handled here: the
 * address resolves to the loopback bridge when the tunnel is up, and to a
 * closed port otherwise (so the entry simply shows as offline).</p>
 */
@Mixin(ServerAddress.class)
public class ServerAddressMixin {

    @Inject(method = "parseString", at = @At("HEAD"), cancellable = true)
    private static void mcP2p$parse(String address, CallbackInfoReturnable<ServerAddress> cir) {
        if (!P2pEndpoint.isP2pAddress(address)) {
            return;
        }
        int port = P2pEndpoint.portFor(P2pEndpoint.pskFrom(address));
        cir.setReturnValue(new ServerAddress("127.0.0.1", port));
    }

    @Inject(method = "isValidAddress", at = @At("HEAD"), cancellable = true)
    private static void mcP2p$valid(String address, CallbackInfoReturnable<Boolean> cir) {
        if (P2pEndpoint.isP2pAddress(address)) {
            cir.setReturnValue(Boolean.TRUE);
        }
    }
}
