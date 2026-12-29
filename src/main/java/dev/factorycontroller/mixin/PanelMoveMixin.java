package dev.factorycontroller.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import dev.factorycontroller.PanelMove;

/** Both upstream methods finish the graph edit before dereferencing ServerPlayer for feedback. */
@Pseudo
@Mixin(value = FactoryPanelBehaviour.class, targets = "com.molox.createimp.block.template_panel.TemplatePanelBehaviour", remap = false)
abstract class PanelMoveMixin implements PanelMove.Local {
    @Inject(method = "moveTo", cancellable = true, require = 1, allow = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;displayClientMessage(Lnet/minecraft/network/chat/Component;Z)V"))
    private void factoryController$localFeedback(CallbackInfo ci) {
        if (PanelMove.virtual(this)) ci.cancel();
    }
}
