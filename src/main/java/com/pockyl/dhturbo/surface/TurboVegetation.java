package com.pockyl.dhturbo.surface;

import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.LongAdder;

/** Upstream Turbo vegetation with detached, bounded virtual replay and a deterministic fallback. */
public final class TurboVegetation {
    public enum Mode { OFF, APPROXIMATE, REPLAY;
        public static Mode parse(String raw){return valueOf(raw.trim().toUpperCase(Locale.ROOT));}
    }
    public record Stats(long replayTiles,long fallbackTiles,long approximateTiles,long nativeTreeColumns,long nativePlantColumns){}
    public record Decoration(FakeTrees.Canopy canopy,BlockState top,BlockState plant){}
    private final SurfaceSampler sampler;
    private final VanillaSurface surface;
    private final long seed;
    private final Mode mode;
    private final ThreadLocal<RealTrees> replay;
    private static final java.util.Set<String> REPORTED = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final LongAdder replayTiles=new LongAdder(),fallbackTiles=new LongAdder(),approximateTiles=new LongAdder();
    private final LongAdder nativeTreeColumns=new LongAdder(),nativePlantColumns=new LongAdder();
    public TurboVegetation(NoiseBasedChunkGenerator generator,RegistryAccess registries,DimensionType dimension,
                           SurfaceSampler sampler,VanillaSurface surface,long seed,Mode mode){
        this.sampler=sampler;this.surface=surface;this.seed=seed;this.mode=mode;
        replay=ThreadLocal.withInitial(()->new RealTrees(generator,sampler,seed,registries,dimension,true));
    }
    public int margin(){return mode==Mode.REPLAY?8:4;}
    public Stats stats(){return new Stats(replayTiles.sum(),fallbackTiles.sum(),approximateTiles.sum(),nativeTreeColumns.sum(),nativePlantColumns.sum());}
    public RealTrees.TileTrees prepare(SurfaceTile area,int minX,int minZ,int width){
        if(mode==Mode.OFF)return null;
        if(mode==Mode.APPROXIMATE){approximateTiles.increment();return null;}
        try{
            var tops=new BlockState[area.width*area.width];
            var pass=surface.pass(minX,minZ,(x,z)->Math.max(area.heightAt(x,z),sampler.seaLevel()),true);
            for(int z=0;z<area.width;z++){
                if(Thread.currentThread().isInterrupted())throw new CancellationException();
                for(int x=0;x<area.width;x++){
                    int g=area.height(x,z);
                    var col=pass.column(area.minX+x,area.minZ+z,g);
                    if(g>col.bottom()&&g<=col.top())tops[x+z*area.width]=col.at(g-1);
                }
            }
            var trees=replay.get();trees.takeFailures();
            var placed=trees.plant(area,minX,minZ,width,tops);
            if(trees.takeFailures()>0){fallbackTiles.increment();return null;}
            replayTiles.increment();return placed;
        }catch(CancellationException e){throw e;}
        catch(RuntimeException|LinkageError e){fallbackTiles.increment();String key=e.getClass().getName()+": "+e.getMessage();if(REPORTED.size()<10&&REPORTED.add(key))java.util.logging.Logger.getLogger("OscumaDH-Turbo").log(java.util.logging.Level.WARNING,"Vegetation replay tile failure: "+key,e);return null;}
    }
    public Decoration decorate(RealTrees.TileTrees placed,VanillaSurface.Column column,int ground,
                               int x,int z,int localX,int localZ,int width){
        return decorate(placed,column,ground,x,z,localX,localZ,width,1);
    }
    public Decoration decorate(RealTrees.TileTrees placed,VanillaSurface.Column column,int ground,
                               int x,int z,int localX,int localZ,int width,int spacing){
        if(mode==Mode.OFF||ground<sampler.seaLevel()||ground<=column.bottom()||ground>column.top())
            return new Decoration(null,null,null);
        var base=column.at(ground-1);
        // Do not put vegetation above water, icebergs or eroded badlands overhangs.
        if(!base.getFluidState().isEmpty()||base.isAir()||column.top()!=ground)return new Decoration(null,null,null);
        if(placed!=null){
            int i=localX+localZ*width;var canopy=placed.canopies()[i];
            if(canopy!=null&&canopy.spans().stream().anyMatch(span->span.block().is(net.minecraft.tags.BlockTags.LEAVES)||span.block().is(net.minecraft.tags.BlockTags.LOGS)))nativeTreeColumns.increment();
            if(placed.plants()[i]!=null)nativePlantColumns.increment();
            if(canopy==null&&!replay.get().replaysTrees(column.biome())&&treeSoil(base))
                canopy=FakeTrees.at(seed,x,z,1,BiomeLook.of(column.biome()));
            return new Decoration(canopy,placed.tops()[i],placed.plants()[i]);
        }
        var canopy=treeSoil(base)?FakeTrees.at(seed,x,z,spacing,BiomeLook.of(column.biome())):null;
        // A single small flower should not occupy an entire distant 2x2 or 4x4 LOD column.
        var plant=spacing==1?GroundCover.at(seed,x,ground,z,column.biome(),column.biome(),base):null;
        if(plant!=null&&(plant.isSolid()||!plant.getFluidState().isEmpty()))plant=null;
        return new Decoration(canopy,null,plant);
    }
    private static boolean treeSoil(BlockState state){
        return state.is(Blocks.GRASS_BLOCK)||state.is(Blocks.DIRT)||state.is(Blocks.COARSE_DIRT)
            ||state.is(Blocks.PODZOL)||state.is(Blocks.ROOTED_DIRT)||state.is(Blocks.MUD)
            ||state.is(Blocks.MOSS_BLOCK)||state.is(Blocks.MYCELIUM)||state.is(Blocks.SNOW_BLOCK);
    }
}
