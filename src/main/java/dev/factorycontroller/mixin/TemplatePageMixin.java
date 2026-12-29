package dev.factorycontroller.mixin;

import dev.factorycontroller.AddonPage;
import net.createmod.catnip.platform.services.NetworkHelper;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.molox.createimp.screen.TemplatePanelScreen", remap = false)
abstract class TemplatePageMixin implements AddonPage.Host {
    @Unique private AddonPage factoryController$page;
    @Override public void factoryController$attach(AddonPage page) { factoryController$page = page; }

    @ModifyArg(method = "lambda$updateConfigs$0", index = 0, at = @At(value = "INVOKE", target =
            "Lcom/molox/createimp/block/template_panel/TemplatePanelBehaviour;getExternalFilter(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lcom/molox/createimp/block/template_panel/TemplatePanelBlock$PanelSlot;)Lnet/minecraft/world/item/ItemStack;"))
    private Level factoryController$input(Level original) { return AddonPage.world(this, original); }

    @Inject(method = "init()V", at = @At("RETURN"))
    private void factoryController$controls(CallbackInfo ci) { if (factoryController$page != null) factoryController$page.bind(); }

    @Redirect(method = {"sendIt", "lambda$init$7"}, require = 2, at = @At(value = "INVOKE", target =
            "Lnet/createmod/catnip/platform/services/NetworkHelper;sendToServer(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;)V"))
    private void factoryController$send(NetworkHelper network, CustomPacketPayload packet) {
        if (factoryController$page != null) factoryController$page.capture(packet);
        else network.sendToServer(packet);
    }
}
