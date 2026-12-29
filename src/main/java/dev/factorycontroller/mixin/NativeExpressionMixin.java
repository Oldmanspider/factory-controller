package dev.factorycontroller.mixin;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import dev.factorycontroller.NativePanelPage;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The upstream tooltip normally resolves its source by coordinates in Minecraft.level. */
@Pseudo
@Mixin(targets="net.liukrast.eg.content.logistics.board.ExpressionPanelScreen", remap=false)
abstract class NativeExpressionMixin {
    @Shadow private static Component sourceName(ClientLevel level, FactoryPanelConnection connection) { throw new AssertionError(); }
    @Redirect(method="collectVariableSources", at=@At(value="INVOKE", target="Lnet/liukrast/eg/content/logistics/board/ExpressionPanelScreen;sourceName(Lnet/minecraft/client/multiplayer/ClientLevel;Lcom/simibubi/create/content/logistics/factoryBoard/FactoryPanelConnection;)Lnet/minecraft/network/chat/Component;"))
    private Component factoryController$source(ClientLevel level, FactoryPanelConnection connection) {
        if (this instanceof NativePanelPage.Host host && host.factoryController$page()!=null)
            return host.factoryController$page().variable(connection);
        return sourceName(level, connection);
    }
    // A global screen change would close the real menu. Do not open the separate function browser.
    @Redirect(method="mouseClicked", at=@At(value="INVOKE", target="Lnet/createmod/catnip/gui/ScreenOpener;open(Lnet/minecraft/client/gui/screens/Screen;)V"))
    private void factoryController$index(net.minecraft.client.gui.screens.Screen screen) {
        if (!(this instanceof NativePanelPage.Host host) || host.factoryController$page()==null)
            net.createmod.catnip.gui.ScreenOpener.open(screen);
    }
}
