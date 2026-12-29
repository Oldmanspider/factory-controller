package dev.factorycontroller.mixin;

import net.createmod.catnip.platform.services.NetworkHelper;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.spongepowered.asm.mixin.injection.Redirect;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import com.simibubi.create.content.logistics.AddressEditBox;
import com.simibubi.create.content.logistics.BigItemStack;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelConnection;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelPosition;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelScreen;
import com.simibubi.create.foundation.gui.widget.IconButton;
import com.simibubi.create.foundation.gui.widget.ScrollInput;
import dev.factorycontroller.VirtualPanelScreen;

/** The three boundaries where Create 6.0.10 assumes a physical world. Leave real screens alone. */
@Mixin(value = FactoryPanelScreen.class, remap = false)
abstract class FactoryPanelScreenMixin {
    @Shadow private FactoryPanelBehaviour behaviour;
    @Shadow private IconButton newInputButton, relocateButton, confirmButton, deleteButton, activateCraftingButton;
    @Shadow private AddressEditBox addressBox;
    @Shadow private ScrollInput promiseExpiration;
    @Shadow private boolean craftingActive, sendRedstoneReset;
    @Shadow private void sendIt(FactoryPanelPosition remove, boolean clear) { throw new AssertionError(); }

    // Called by the superclass constructor: use the assigned behaviour, never subclass instance fields.
    @Inject(method = "lambda$updateConfigs$0", at = @At("HEAD"), cancellable = true)
    private void factoryController$input(FactoryPanelConnection edge, CallbackInfoReturnable<BigItemStack> result) {
        if ((Object) this instanceof VirtualPanelScreen) result.setReturnValue(VirtualPanelScreen.input(behaviour, edge));
    }

    @Inject(method = "init()V", at = @At("TAIL"))
    private void factoryController$bind(CallbackInfo ci) {
        if ((Object) this instanceof VirtualPanelScreen screen) {
            screen.bind(confirmButton, deleteButton, newInputButton, relocateButton, activateCraftingButton,
                    addressBox, promiseExpiration, behaviour, craftingActive, () -> sendIt(null, false));
        }
    }

    @Redirect(method = "sendIt", at = @At(value = "INVOKE", target =
            "Lnet/createmod/catnip/platform/services/NetworkHelper;sendToServer(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;)V"))
    private void factoryController$send(NetworkHelper network, CustomPacketPayload packet) {
        if ((Object) this instanceof VirtualPanelScreen screen) {
            sendRedstoneReset = false;
            screen.capture(packet); // No physical fallback, even on a rejected or stale draft.
        } else network.sendToServer(packet);
    }
}
