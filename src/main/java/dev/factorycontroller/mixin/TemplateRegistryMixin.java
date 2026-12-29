package dev.factorycontroller.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;

import dev.factorycontroller.TemplateOrders;

/** Only the registry key and exported order key differ. Local wiring and calculations remain native. */
@Pseudo
@Mixin(targets = "com.molox.createimp.block.template_panel.TemplatePanelBehaviour", remap = false)
abstract class TemplateRegistryMixin implements TemplateOrders.Isolated {
    @Coerce
    @Redirect(method = {"keepAlive", "collectOrderableTemplates"}, require = 2, allow = 2,
            at = @At(value = "INVOKE", target = "Lcom/molox/createimp/block/template_panel/TemplatePanelBehaviour;getPanelPosition()Lcom/molox/createimp/block/template_panel/TemplatePanelPosition;"))
    private static Object factoryController$orderKey(@Coerce Object panel) {
        return TemplateOrders.key(panel);
    }
}
