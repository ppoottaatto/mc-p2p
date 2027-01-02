package tuberl.mod.mixin;

import java.net.InetSocketAddress;

import net.minecraft.client.multiplayer.resolver.ServerAddress;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import tuberl.mod.P2pEndpoint;

/**
 * Makes the virtual addresses usable by vanilla code.
 *
 * <p>Neither {@code p2p:secret} nor {@code udp:host:port} is a valid host:port
 * pair as far as Guava is concerned, so without this the server list ping would
 * fail with an invalid address and the edit screen would refuse to save. Both
 * are handled here: they resolve to the loopback bridge when the tunnel is up,
 * and to a closed port otherwise (so the entry simply shows as offline).</p>
 */
@Mixin(ServerAddress.class)
public class ServerAddressMixin {

    @Inject(method = "parseString", at = @At("HEAD"), cancellable = true)
    private static void mcP2p$parse(String address, CallbackInfoReturnable<ServerAddress> cir) {
        if (P2pEndpoint.isP2pAddress(address)) {
            cir.setReturnValue(new ServerAddress("127.0.0.1", P2pEndpoint.portFor(P2pEndpoint.pskFrom(address))));
            return;
        }
        if (P2pEndpoint.isTcpDirectAddress(address)) {
            java.net.InetSocketAddress target = P2pEndpoint.tcpDirectTarget(address);
            cir.setReturnValue(target == null
                    ? new ServerAddress("127.0.0.1", tuberl.net.Addresses.UNREACHABLE_PORT)
                    : new ServerAddress(target.getHostString(), target.getPort()));
            return;
        }
        if (P2pEndpoint.isTcpAddress(address)) {
            // Ask the rendezvous for the server IPv6; until it is known the
            // entry simply shows as offline.
            java.net.InetSocketAddress target = P2pEndpoint.tcpTarget(P2pEndpoint.tcpSecret(address));
            if (target != null) {
                cir.setReturnValue(new ServerAddress(target.getHostString(), target.getPort()));
            } else {
                cir.setReturnValue(new ServerAddress("127.0.0.1", tuberl.net.Addresses.UNREACHABLE_PORT));
            }
            return;
        }
        if (P2pEndpoint.isUdpAddress(address)) {
            InetSocketAddress target = P2pEndpoint.udpTarget(address);
            int port = target == null
                    ? tuberl.net.Addresses.UNREACHABLE_PORT
                    : P2pEndpoint.directPort(target, P2pEndpoint.udpSecret(address));
            cir.setReturnValue(new ServerAddress("127.0.0.1", port));
        }
    }

    @Inject(method = "isValidAddress", at = @At("HEAD"), cancellable = true)
    private static void mcP2p$valid(String address, CallbackInfoReturnable<Boolean> cir) {
        if (P2pEndpoint.isVirtualAddress(address)) {
            cir.setReturnValue(Boolean.TRUE);
        }
    }
}
