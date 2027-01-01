package tuberl.mod.mixin;

import net.minecraft.client.Minecraft;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import tuberl.mod.ServerCard;

/** Runs the one time setup on the first client tick. */
@Mixin(Minecraft.class)
public class MinecraftTickMixin {

    @Inject(method = "tick", at = @At("HEAD"))
    private void mcP2p$firstTick(CallbackInfo ci) {
        ServerCard.ensure((Minecraft) (Object) this);
    }
}
