package tuberl.mod.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.TransferState;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.network.chat.Component;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Access to the parts of the vanilla connecting screen the mod drives. */
@Mixin(ConnectScreen.class)
public interface ConnectScreenAccess {

    @Accessor("parent")
    Screen mcP2p$parent();

    /** The title vanilla shows when a connection attempt fails. */
    @Accessor("connectFailedTitle")
    Component mcP2p$connectFailedTitle();

    @Invoker("connect")
    void mcP2p$invokeConnect(Minecraft minecraft, ServerAddress address, ServerData serverData,
                             TransferState transferState);
}
