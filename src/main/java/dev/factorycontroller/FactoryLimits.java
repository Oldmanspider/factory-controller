package dev.factorycontroller;

import net.neoforged.neoforge.common.ModConfigSpec;

/** Server admission policy, deliberately independent of the disk and wire format limits. */
final class FactoryLimits {
    private static final ModConfigSpec.IntValue BLOCKS, PANELS, LINKS, TICKERS;
    static final ModConfigSpec SPEC;
    static {
        var builder = new ModConfigSpec.Builder();
        builder.push("layout");
        BLOCKS = builder.comment("Retained blocks per layout after filtering. Each side is always at most 128.")
                .defineInRange("maxBlocks", 2_097_152, 1, FactoryImporter.MAX_BLOCKS);
        PANELS = builder.comment("Active factory gauge slots, not gauge blocks, per layout.")
                .defineInRange("maxGaugeSlots", 1024, 1, FactoryImporter.MAX_PANELS);
        LINKS = builder.comment("Redstone Link blocks (both modes), not frequencies or wires, per layout.")
                .defineInRange("maxRedstoneLinks", 128, 1, FactoryImporter.MAX_LINKS);
        TICKERS = builder.comment("Maximum additional native block entity tickers per running layout. Overflow pauses the layout.")
                .defineInRange("maxAdditionalTickers", 4096, 1, FactoryImporter.MAX_BLOCKS);
        SPEC = builder.pop().build();
    }

    private record Limits(int blocks, int panels, int links) {}
    private static final ThreadLocal<Limits> testing = new ThreadLocal<>();
    static int blocks() { return value(BLOCKS, testing.get() == null ? FactoryImporter.MAX_BLOCKS : testing.get().blocks); }
    static int panels() { return value(PANELS, testing.get() == null ? 1024 : testing.get().panels); }
    static int links() { return value(LINKS, testing.get() == null ? 128 : testing.get().links); }
    static int tickers() { return value(TICKERS, 4096); }
    private static int value(ModConfigSpec.IntValue setting, int fallback) {
        return SPEC.isLoaded() ? setting.get() : fallback;
    }

    static AutoCloseable override(int blocks, int panels, int links) {
        if (SPEC.isLoaded() || blocks < 1 || blocks > FactoryImporter.MAX_BLOCKS || panels < 1
                || panels > FactoryImporter.MAX_PANELS || links < 1 || links > FactoryImporter.MAX_LINKS)
            throw new IllegalArgumentException("Invalid offline test limits");
        var prior = testing.get();
        testing.set(new Limits(blocks, panels, links));
        return () -> { if (prior == null) testing.remove(); else testing.set(prior); };
    }
}
