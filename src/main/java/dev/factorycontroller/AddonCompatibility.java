package dev.factorycontroller;

import com.mojang.logging.LogUtils;
import net.neoforged.fml.ModList;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;

/** Improve/Fluid use API checks; the native screen callbacks require an exact reviewed pair.
 * Missing members must not quietly turn resource orders into item orders. */
enum AddonCompatibility {
    IMPROVE("createimp", "Create: Improve", "1.4.5"),
    FLUID("fluidlogistics", "FluidLogistics", "1.3.3"),
    DEPLOYER("deployer", "Deployer", "1.4.0"), EXTRA("extra_gauges", "Extra Gauges", "2.5.0");

    private final String id, name, tested;
    AddonCompatibility(String id, String name, String tested) {
        this.id = id;
        this.name = name;
        this.tested = tested;
    }

    private String version() {
        return ModList.get().getMods().stream().filter(m -> id.equals(m.getModId()))
                .map(m -> m.getVersion().toString()).findFirst().orElse(null);
    }
    boolean installed() { return version() != null; }

    interface Probe { void verify() throws ReflectiveOperationException; }

    void check(String version, String feature, Probe probe) {
        if (version == null) return;
        String label = "[Factory Controller] " + name + " (" + id + ") installed=" + version
                + ", tested=" + tested + ", interface=" + feature;
        if (!tested.equals(version)) LogUtils.getLogger().warn("{}: untested version; checking interfaces", label);
        try {
            probe.verify();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
            Throwable detail = failure;
            while (detail.getCause() != null && detail.getCause() != detail) detail = detail.getCause();
            String message = label + ": incompatible API: " + detail;
            LogUtils.getLogger().error(message, failure);
            throw new IllegalStateException(message, failure);
        }
    }

    void check(String feature, Probe probe) { check(version(), feature, probe); }

    static void setup(FMLCommonSetupEvent event) {
        event.enqueueWork(() -> {
            IMPROVE.check("FactoryPanelBehaviour / TemplatePanelBehaviour", () -> {
                ImproveDemand.verify();
                TemplateEdit.verify();
            });
            FLUID.check("ResourceFactoryPanelBehaviour / FactoryGaugeHostHooks", () -> {
                FluidGauges.verify();
                FluidSettings.verify();
                PickerSession.verify();
            });
        });
    }

    // All common setup work (including resource-type bootstrap) must have finished before this scan.
    static void discover(net.neoforged.fml.event.lifecycle.InterModProcessEvent event) {
        var messages = event.getIMCStream(PanelCatalog.STANDARD::equals).toList();
        event.enqueueWork(() -> {
            var builder = new PanelCatalog.Builder();
            FLUID.check("FactoryGauges.findByItem", () -> FluidGauges.register(builder));
            for (var message : messages) {
                try {
                    var value = message.messageSupplier().get();
                    if (!builder.declare(message.senderModId(), value))
                        LogUtils.getLogger().warn("[Factory Controller] Rejected standard panel declaration from {}", message.senderModId());
                } catch (RuntimeException | LinkageError invalid) {
                    LogUtils.getLogger().warn("[Factory Controller] Invalid panel declaration from {}", message.senderModId(), invalid);
                }
            }
            var extra = EXTRA.version();
            var deployer = DEPLOYER.version();
            if (NativeMixinGate.reviewed(deployer, extra)) NativeSlots.register(builder);
            else {
                if (extra != null) LogUtils.getLogger().warn("[Factory Controller] Native panel editing disabled: unreviewed Deployer {} / Extra Gauges {}", deployer, extra);
                PanelDevices.install(builder, null);
            }
        });
    }
}
