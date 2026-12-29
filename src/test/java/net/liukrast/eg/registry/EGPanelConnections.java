package net.liukrast.eg.registry;

import net.liukrast.deployer.lib.logistics.board.connection.PanelConnection;
import net.liukrast.deployer.lib.registry.DeployerPanelConnections;
import net.neoforged.neoforge.registries.DeferredHolder;

public final class EGPanelConnections {
    public static final DeferredHolder<?,?> RESET = DeployerPanelConnections.local("reset", new PanelConnection<Boolean>(ignored -> 0));
}
