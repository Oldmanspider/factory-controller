package dev.factorycontroller.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelSetItemMenu;
import dev.factorycontroller.PickerSession;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.level.Level;

/** Preserve FluidLogistics' exact menu class, native clicks, quick-move and filterResolver.
 * A physical menu never receives a controller session. */
@Pseudo
@Mixin(targets = "com.yision.fluidlogistics.content.logistics.factoryGauge.ResourceFactoryGaugeSetFilterMenu", remap = false)
abstract class FluidPickerMixin extends FactoryPanelSetItemMenu implements PickerSession.Resource {
    @Unique private PickerSession factoryController$picker;
    protected FluidPickerMixin(MenuType<?> type, int id, Inventory inv, FactoryPanelBehaviour panel) {
        super(type, id, inv, panel);
    }
    @Override public PickerSession factoryController$session() { return factoryController$picker; }
    @Override public void factoryController$attach(PickerSession session) { factoryController$picker = session; }
    @Override public boolean stillValid(Player player) {
        return factoryController$picker == null ? super.stillValid(player) : factoryController$picker.valid(player);
    }
    @Override public boolean clickMenuButton(Player player, int button) {
        return factoryController$picker == null ? super.clickMenuButton(player, button) : factoryController$picker.finish(player, button);
    }
    @Redirect(method = "resolveResourceKey", require = 1, allow = 1, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/player/Player;level()Lnet/minecraft/world/level/Level;"))
    private Level factoryController$sampleLevel(Player player) {
        return factoryController$picker == null ? player.level() : factoryController$picker.level();
    }
    @Inject(method = "saveData(Lcom/simibubi/create/content/logistics/factoryBoard/FactoryPanelBehaviour;)V",
            at = @At("HEAD"), cancellable = true, require = 1)
    private void factoryController$noImplicitCommit(CallbackInfo ci) {
        if (factoryController$picker != null) {
            factoryController$picker.release();
            ci.cancel();
        }
    }
}
