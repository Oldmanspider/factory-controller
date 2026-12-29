package net.liukrast.eg.registry;

import net.liukrast.deployer.lib.logistics.board.PanelType;
import net.liukrast.eg.content.logistics.board.*;
import net.liukrast.eg.content.logistics.board.corner.CornerPanelBehaviour;
import net.liukrast.eg.content.logistics.board.nixie.NixiePanelBehaviour;
import net.liukrast.eg.content.logistics.board.led.LedPanelBehaviour;
import net.liukrast.eg.content.logistics.board.pulse.PulsePanelBehaviour;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.registries.DeferredHolder;

/** Private JVM only. Replace registry bootstrap, not the factory or panel implementations. */
public final class EGPanels {
    public static final DeferredHolder<?,?> COUNTER = local("counter", new PanelType<>(CounterPanelBehaviour::new, CounterPanelBehaviour.class));
    public static final DeferredHolder<?,?> LOGIC = local("logic", new PanelType<>(LogicPanelBehaviour::new, LogicPanelBehaviour.class));
    public static final DeferredHolder<?,?> INT = local("int", new PanelType<>(IntPanelBehaviour::new, IntPanelBehaviour.class));
    public static final DeferredHolder<?,?> CORNER = local("corner", new PanelType<>(CornerPanelBehaviour::new, CornerPanelBehaviour.class));
    public static final DeferredHolder<?,?> NIXIE = local("nixie", new PanelType<>(NixiePanelBehaviour::new, NixiePanelBehaviour.class));
    public static final DeferredHolder<PanelType<PulsePanelBehaviour>, PanelType<PulsePanelBehaviour>> PULSE = local("pulse", new PanelType<>(PulsePanelBehaviour::new, PulsePanelBehaviour.class));
    public static final DeferredHolder<PanelType<LedPanelBehaviour>, PanelType<LedPanelBehaviour>> LED = local("led", new PanelType<>(LedPanelBehaviour::new, LedPanelBehaviour.class));

    private static <T> DeferredHolder<T,T> local(String path, T entry) {
        var key = ResourceKey.<T>createRegistryKey(ResourceLocation.parse("test:panels"));
        return new DeferredHolder<T,T>(ResourceKey.create(key, ResourceLocation.parse("extra_gauges:" + path))) {
            @Override public T get() { return entry; }
        };
    }
}
