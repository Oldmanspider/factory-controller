package net.liukrast.deployer.lib.registry;

import net.liukrast.deployer.lib.logistics.board.connection.PanelConnection;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.registries.DeferredHolder;

/** NativeScreenFixture only: share the exact redstone object with the private connection codec. */
public final class DeployerPanelConnections {
    public static final DeferredHolder<?,?> REDSTONE = local("redstone", DeployerRegistries.PANEL_CONNECTION.get(ResourceLocation.parse("deployer:redstone")));
    public static final DeferredHolder<?,?> NUMBERS = local("numbers", new PanelConnection<Float>(ignored -> 0));
    public static final DeferredHolder<?,?> STRING = local("string", new PanelConnection<String>(ignored -> 0));
    public static DeferredHolder<?,?> local(String path, PanelConnection<?> value) {
        return new DeferredHolder<PanelConnection<?>,PanelConnection<?>>(net.minecraft.resources.ResourceKey.create(
                DeployerRegistries.PANEL_CONNECTION.key(), ResourceLocation.parse("deployer:" + path))) {
            @Override public PanelConnection<?> get() { return java.util.Objects.requireNonNull(value); }
        };
    }
}
