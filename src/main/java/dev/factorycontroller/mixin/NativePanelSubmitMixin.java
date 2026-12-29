package dev.factorycontroller.mixin;

import dev.factorycontroller.NativePanelPage;
import net.createmod.catnip.platform.services.NetworkHelper;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Scoped to the verified confirmation methods. Comparator emits two packets from three sites. */
@Pseudo
@Mixin(targets = {"net.liukrast.eg.content.logistics.board.pulse.PulsePanelScreen",
        "net.liukrast.eg.content.logistics.board.ExpressionPanelScreen",
        "net.liukrast.eg.content.logistics.board.StringPanelScreen",
        "net.liukrast.eg.content.logistics.board.comparator.ComparatorPanelScreen",
        "net.liukrast.eg.content.logistics.board.range.RangePanelScreen",
        "net.liukrast.eg.content.logistics.board.led.LedPanelScreen"}, remap = false)
abstract class NativePanelSubmitMixin implements NativePanelPage.CapturesConfirm {
    @Redirect(method = "onConfirm()V", at = @At(value = "INVOKE", target =
            "Lnet/createmod/catnip/platform/services/NetworkHelper;sendToServer(Lnet/minecraft/network/protocol/common/custom/CustomPacketPayload;)V"),
            require = 1, allow = 3)
    private void factoryController$capture(NetworkHelper network, CustomPacketPayload packet) {
        if (this instanceof NativePanelPage.Host host && host.factoryController$page() != null) host.factoryController$page().capture(packet);
        else network.sendToServer(packet);
    }
}
