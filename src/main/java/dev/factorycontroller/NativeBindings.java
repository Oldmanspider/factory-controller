package dev.factorycontroller;

import java.util.LinkedHashMap;
import java.util.IdentityHashMap;
import java.util.List;

import net.liukrast.deployer.lib.logistics.board.AbstractPanelBehaviour;
import net.liukrast.deployer.lib.logistics.board.PanelType;
import net.liukrast.deployer.lib.registry.DeployerRegistries;
import net.liukrast.eg.registry.EGItems;
import net.liukrast.eg.registry.EGPanels;
import net.minecraft.world.item.Item;

/** Deployer provides a registered factory, but not the item or the public state schema. */
final class NativeBindings {
    private record Binding(NativeFrame.Type frame, PanelType<?> factory, Item item) {}
    private static final LinkedHashMap<NativeFrame.Type, Binding> FRAMES = new LinkedHashMap<>();
    private static final IdentityHashMap<PanelType<?>, Binding> TYPES = new IdentityHashMap<>();

    static {
        for (var binding : List.of(
                new Binding(NativeFrame.Type.PULSE, EGPanels.PULSE.get(), EGItems.PULSE_GAUGE.get()),
                new Binding(NativeFrame.Type.LED, EGPanels.LED.get(), EGItems.LED_GAUGE.get()),
                new Binding(NativeFrame.Type.COUNTER, EGPanels.COUNTER.get(), EGItems.COUNTER_GAUGE.get()),
                new Binding(NativeFrame.Type.LOGIC, EGPanels.LOGIC.get(), EGItems.LOGIC_GAUGE.get()))) {
            if (FRAMES.put(binding.frame, binding) != null || TYPES.put(binding.factory, binding) != null)
                throw new IllegalStateException("Duplicate signal binding");
        }
    }

    static void verifyRegistry() {
        var registry = DeployerRegistries.PANEL;
        for (var path : PanelProjection.paths().stream().sorted().toList()) {
            var id = net.minecraft.resources.ResourceLocation.fromNamespaceAndPath("extra_gauges", path);
            var type = NativeFrame.Type.valueOf(id.toString());
            var factory = registry.get(id);
            var item = net.minecraft.core.registries.BuiltInRegistries.ITEM.get(id.withSuffix("_gauge"));
            if (factory == null || !(item instanceof net.liukrast.deployer.lib.logistics.board.PanelBlockItem))
                throw new IllegalStateException("Missing reviewed gauge " + id);
            var binding = new Binding(type, factory, item);
            if (!binding.equals(FRAMES.computeIfAbsent(type, ignored -> binding))
                    || !binding.equals(TYPES.computeIfAbsent(factory, ignored -> binding)))
                throw new IllegalStateException("Conflicting device " + id);
        }
        for (var type : TYPES.keySet()) {
            var key = registry.getKey(type);
            if (key == null || registry.get(key) != type) throw new IllegalStateException("Unregistered Deployer panel: " + type);
        }
        // PanelType offers no item or persistence descriptor. Do not instantiate the rest to guess.
        com.mojang.logging.LogUtils.getLogger().info("[Factory Controller] Deployer: {} registered, {} reviewed bindings; not mounted: {}",
                registry.size(), TYPES.size(), registry.keySet().stream().filter(id -> !TYPES.containsKey(registry.get(id))).sorted().toList());
    }

    static void bind(PanelCatalog.Builder builder) {
        for (var binding : FRAMES.values()) builder.bind(binding.item, (board, slot, frequency, payment) ->
                NativeSlots.place(board, slot, frequency, binding.frame, payment), false);
    }

    static PanelType<?> factory(NativeFrame.Type frame) { return FRAMES.get(frame).factory; }

    static NativeFrame.Type resolve(AbstractPanelBehaviour panel) {
        var binding = TYPES.get(panel.getPanelType());
        if (binding == null || binding.factory.asClass() != panel.getClass() || panel.getItem() != binding.item)
            throw new AddonPanels.Unsupported("addon_extra");
        return binding.frame;
    }

    static boolean supportsPage(AbstractPanelBehaviour panel) {
        var type = panel.getPanelType();
        // Page-only support predates the V1 codec. It must not grant placement or restore rights.
        return type != null && type.asClass() == panel.getClass() && (TYPES.containsKey(type)
                || type == EGPanels.INT.get() || type == EGPanels.NIXIE.get() || type == EGPanels.CORNER.get());
    }
}
