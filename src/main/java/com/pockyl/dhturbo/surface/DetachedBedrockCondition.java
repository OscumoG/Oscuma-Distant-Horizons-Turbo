package com.pockyl.dhturbo.surface;

import com.mojang.serialization.MapCodec;
import io.papermc.paper.world.worldgen.OptionallyFlatBedrockCondition;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.NotCondition;

/**
 * A detached version of Paper's optionally-flat-bedrock rule. Paper's original
 * compile method reads WorldGenerationContext.level().paperConfig(), which
 * cannot be used in a virtual column without a live Level. Capture the boolean
 * during world registration instead, and retain the same positional random rule.
 * Algorithm adapted from PaperMC/Paper OptionallyFlatBedrockCondition (GPL-3.0).
 * This wrapper is only evaluated, never serialized back into datapacks.
 */
final class DetachedBedrockCondition implements MaterialCondition {
    private final OptionallyFlatBedrockCondition source;
    private final boolean flatBedrock;
    private DetachedBedrockCondition(OptionallyFlatBedrockCondition source,boolean flatBedrock) {
        this.source=source;this.flatBedrock=flatBedrock;
    }
    static MaterialCondition detach(MaterialCondition condition,boolean flatBedrock) {
        // Nether roof bedrock is the negation of Paper's gradient. Detach nested/registry-backed
        // conditions too, otherwise compiling that roof still dereferences a live Level.
        return switch(condition) {
            case OptionallyFlatBedrockCondition c -> new DetachedBedrockCondition(c,flatBedrock);
            case NotCondition(var target) -> new NotCondition(detach(target,flatBedrock));
            case MaterialCondition.HolderHolder(var holder) -> detach(holder.value(),flatBedrock);
            default -> condition;
        };
    }
    @Override public MapCodec<OptionallyFlatBedrockCondition> codec(){return source.codec();}
    @Override public ConditionEvaluator compile(MaterialRuleContext context){
        final int originalBelow=context.resolveAnchorY(source.trueAtAndBelow());
        final int originalAbove=context.resolveAnchorY(source.falseAtAndAbove());
        final int flat=source.isRoof()?Math.max(originalAbove,originalBelow)-1:Math.min(originalAbove,originalBelow);
        final int below=flatBedrock?flat:originalBelow;
        final int above=flatBedrock?flat:originalAbove;
        final var randomFactory=context.getOrCreateRandomFactory(source.randomName());
        return new MaterialRuleContext.LazyYCondition(context){
            @Override protected boolean compute(){
                int y=this.context.blockY();
                if(y<=below)return true;
                if(y>=above)return false;
                double probability=Mth.map(y,below,above,1.0,0.0);
                return randomFactory.at(this.context.blockX(),y,this.context.blockZ()).nextFloat()<probability;
            }
        };
    }
}
