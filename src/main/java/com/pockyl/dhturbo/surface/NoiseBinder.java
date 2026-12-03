package com.pockyl.dhturbo.surface;
import net.minecraft.world.level.levelgen.RandomState;
/** Vanilla and datapack worlds need no mod-specific RandomState bindings. */
@FunctionalInterface
public interface NoiseBinder {
    NoiseBinder NONE = state -> {};
    void bind(RandomState state);
}
