package com.simibubi.create.foundation.advancement;

/** Only on checkLayouts' disposable JVM classpath. Create's real advancement catalogue initializes
 * AllItems/BlueprintEntity, which requires game-loader access transformers. No player exists here. */
public final class AllAdvancements {
    public static final CreateAdvancement FACTORY_GAUGE = null;
    private AllAdvancements() {}
}
