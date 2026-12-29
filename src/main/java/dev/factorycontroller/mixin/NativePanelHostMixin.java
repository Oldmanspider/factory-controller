package dev.factorycontroller.mixin;

import dev.factorycontroller.NativePanelPage;
import dev.factorycontroller.NativePanelPage.Exit;
import net.minecraft.client.gui.components.EditBox;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "net.liukrast.deployer.lib.logistics.board.screen.BasicPanelScreen", remap = false)
abstract class NativePanelHostMixin implements NativePanelPage.Host {
    @Shadow protected EditBox nameBox;
    @Unique private NativePanelPage factoryController$page;
    @Override public NativePanelPage factoryController$page() { return factoryController$page; }
    @Override public void factoryController$bind(NativePanelPage page) {
        if (factoryController$page != null || page == null) throw new IllegalStateException();
        factoryController$page = page;
    }

    @Unique private void factoryController$exit(CallbackInfo ci, Exit exit) {
        if (factoryController$page == null) return;
        ci.cancel();
        factoryController$page.exit(exit, nameBox == null ? null : nameBox.getValue());
    }

    @Inject(method = "onConfirm()V", at = @At("HEAD"), cancellable = true, require = 1)
    private void factoryController$confirm(CallbackInfo ci) { factoryController$exit(ci, Exit.CONFIRM); }
    @Inject(method = "removed()V", at = @At("HEAD"), cancellable = true, require = 1)
    private void factoryController$back(CallbackInfo ci) { factoryController$exit(ci, Exit.BACK); }
    @Inject(method = "lambda$init$0()V", at = @At("HEAD"), cancellable = true, require = 1)
    private void factoryController$reset(CallbackInfo ci) { factoryController$exit(ci, Exit.RESET); }
    @Inject(method = "lambda$init$1()V", at = @At("HEAD"), cancellable = true, require = 1)
    private void factoryController$connect(CallbackInfo ci) { factoryController$exit(ci, Exit.CONNECT); }
    @Inject(method = "lambda$init$2()V", at = @At("HEAD"), cancellable = true, require = 1)
    private void factoryController$inputs(CallbackInfo ci) { factoryController$exit(ci, Exit.INPUTS); }
    @Inject(method = "lambda$init$3()V", at = @At("HEAD"), cancellable = true, require = 1)
    private void factoryController$move(CallbackInfo ci) { factoryController$exit(ci, Exit.MOVE); }
}
