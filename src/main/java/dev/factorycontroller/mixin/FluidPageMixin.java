package dev.factorycontroller.mixin;

import dev.factorycontroller.AddonPage;
import net.createmod.catnip.platform.services.NetworkHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.yision.fluidlogistics.content.logistics.factoryGauge.client.ResourceFactoryGaugeScreen", remap = false)
abstract class FluidPageMixin implements AddonPage.Host {
    @Unique private AddonPage factoryController$page;
    @Override public void factoryController$attach(AddonPage page) { factoryController$page = page; }

    @ModifyArg(method = "updateConfigs", index = 1, at = @At(value = "INVOKE", target =
            "Lcom/yision/fluidlogistics/content/logistics/factoryGauge/client/ResourceFactoryGaugeScreenState;refresh(Lcom/yision/fluidlogistics/content/logistics/factoryGauge/ResourceFactoryPanelBehaviour;Lnet/minecraft/world/level/BlockAndTintGetter;)V"))
    private BlockAndTintGetter factoryController$input(BlockAndTintGetter original) {
        return AddonPage.world(this, (Level) original);
    }

    @Inject(method = "init()V", at = @At("RETURN"))
    private void factoryController$controls(CallbackInfo ci) { if (factoryController$page != null) factoryController$page.bind(); }

    @Redirect(method = "sendIt", at = @At(value = "INVOKE", target =
            "Lnet/createmod/catnip/platform/services/NetworkHelper;sendToServer(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;)V"))
    private void factoryController$send(NetworkHelper network, CustomPacketPayload packet) {
        if (factoryController$page != null) factoryController$page.capture(packet);
        else network.sendToServer(packet);
    }

    @Redirect(method = "mouseClicked", require = 2, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/client/Minecraft;setScreen(Lnet/minecraft/client/gui/screens/Screen;)V"))
    private void factoryController$close(Minecraft mc, Screen screen) {
        if (factoryController$page != null) factoryController$page.close();
        else mc.setScreen(screen);
    }
}
