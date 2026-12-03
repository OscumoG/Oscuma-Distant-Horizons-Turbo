package com.pockyl.dhturbo.surface;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.MaterialSystem;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Set;
import java.util.function.Function;

/**
 * Paper/Folia replacement for the five material-rule access wideners in Turbo 1.6.1 (26.3).
 * Exact Mojang-mapped descriptors are checked once. No class transformation or change to the
 * server JAR, no world/chunk access, and no repeated reflective lookup in the sampling loop.
 * Incompatible server builds fail closed instead of substituting inaccurate surface rules.
 */
final class PaperMaterialAccess {
    private static final MethodHandle CREATE, UPDATE_XZ, UPDATE_Y, BADLANDS, FROZEN;
    static {
        try {
            var context = MethodHandles.privateLookupIn(MaterialRuleContext.class, MethodHandles.lookup());
            var system = MethodHandles.privateLookupIn(MaterialSystem.class, MethodHandles.lookup());
            CREATE = context.findConstructor(MaterialRuleContext.class, MethodType.methodType(void.class,
                    MaterialSystem.class, RandomState.class, DensityVolume.class, DensitySamplerSet.class,
                    Function.class, WorldGenerationContext.class, Set.class));
            var coordinates = MethodType.methodType(void.class,int.class,int.class,int.class,int.class);
            UPDATE_XZ = context.findVirtual(MaterialRuleContext.class,"updateXZ",coordinates);
            UPDATE_Y = context.findVirtual(MaterialRuleContext.class,"updateY",coordinates);
            BADLANDS = system.findVirtual(MaterialSystem.class,"erodedBadlandsExtension",
                    MethodType.methodType(void.class,BlockColumn.class,int.class,int.class,int.class,LevelHeightAccessor.class));
            FROZEN = system.findVirtual(MaterialSystem.class,"frozenOceanExtension",
                    MethodType.methodType(void.class,int.class,Biome.class,BlockColumn.class,BlockPos.MutableBlockPos.class,
                            int.class,int.class,int.class));
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    static void verify() { /* triggers descriptor/linkage checks before creating a surface pass */ }

    static MaterialRuleContext create(MaterialSystem system, RandomState state, DensityVolume volume,
                                      DensitySamplerSet samplers, Function<BlockPos,Holder<Biome>> biome,
                                      WorldGenerationContext context, Set<Holder<Biome>> possibleBiomes) {
        try {
            return (MaterialRuleContext)CREATE.invokeExact(system,state,volume,samplers,biome,context,possibleBiomes);
        } catch (Throwable e) { throw propagate(e); }
    }
    static void updateXZ(MaterialRuleContext context,int x,int z,int slopeX,int slopeZ) {
        try { UPDATE_XZ.invokeExact(context,x,z,slopeX,slopeZ); }
        catch (Throwable e) { throw propagate(e); }
    }
    static void updateY(MaterialRuleContext context,int above,int below,int water,int y) {
        try { UPDATE_Y.invokeExact(context,above,below,water,y); }
        catch (Throwable e) { throw propagate(e); }
    }
    static void erodedBadlands(MaterialSystem system,BlockColumn column,int x,int z,int surface,LevelHeightAccessor height) {
        try { BADLANDS.invokeExact(system,column,x,z,surface,height); }
        catch (Throwable e) { throw propagate(e); }
    }
    static void frozenOcean(MaterialSystem system,int minSurface,Biome biome,BlockColumn column,
                            BlockPos.MutableBlockPos cursor,int x,int z,int surface) {
        try { FROZEN.invokeExact(system,minSurface,biome,column,cursor,x,z,surface); }
        catch (Throwable e) { throw propagate(e); }
    }
    private static RuntimeException propagate(Throwable e) {
        if(e instanceof Error error) throw error;
        if(e instanceof RuntimeException runtime) return runtime;
        return new IllegalStateException("Turbo material rules failed",e);
    }
    private PaperMaterialAccess() {}
}
