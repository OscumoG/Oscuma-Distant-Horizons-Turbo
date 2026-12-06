package com.pockyl.dhturbo.surface;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/** Structure replay is opt-in and only paints virtual columns. No actual structure starts, chunks or entities are written. */
public final class TurboStructures {
    public record Stats(long tilesWithStructures,long paintedColumns,long failures,long adaptedColumns,java.util.Set<String> renderedTypes){}
    private final RealStructures structures;
    private final LongAdder tiles=new LongAdder(),columns=new LongAdder(),failures=new LongAdder(),adapted=new LongAdder();
    private final java.util.Set<String> types=java.util.concurrent.ConcurrentHashMap.newKeySet();
    public TurboStructures(NoiseBasedChunkGenerator generator,SurfaceSampler sampler,StructureTemplateManager templates,
                           long seed,RegistryAccess registries,DimensionType dimension,ResourceKey<Level> dimensionKey,
                           org.spigotmc.SpigotWorldConfig placementConfig){
        RealStructures initialized=null;
        if(templates!=null)try{initialized=new RealStructures(generator,sampler,templates,seed,registries,dimension,dimensionKey,placementConfig);}
        catch(RuntimeException|LinkageError e){failures.increment();java.util.logging.Logger.getLogger("OscumaDH-Turbo").log(java.util.logging.Level.WARNING,"Structure engine disabled for incompatible generation context",e);}
        structures=initialized;
    }
    public List<RealStructures.Built> prepare(SurfaceTile area,int minX,int minZ,int width){
        return prepareWithTerrain(area,minX,minZ,width);
    }
    /** Full-profile dimensions preserve their caverns and islands; structure pieces only overlay virtual blocks. */
    public List<RealStructures.Built> prepare(int minX,int minZ,int width){
        return prepareWithTerrain(null,minX,minZ,width);
    }
    private List<RealStructures.Built> prepareWithTerrain(SurfaceTile area,int minX,int minZ,int width){
        if(structures==null)return List.of();
        try{
            // One structure cache/placement operation at a time per world; the tile workers stay bounded.
            synchronized(structures){
                var built=structures.around(minX,minZ,minX+width-1,minZ+width-1,true);
                failures.add(structures.takeFailures());
                if(!built.isEmpty()){
                    if(area!=null)for(int z=0;z<area.width;z++)for(int x=0;x<area.width;x++){
                        int h=RealStructures.groundFor(built,area.minX+x,area.minZ+z);
                        if(h!=Integer.MIN_VALUE){
                            int i=x+z*area.width;
                            if(area.heights[i]!=h){area.heights[i]=h;adapted.increment();}
                        }
                    }
                    tiles.increment();
                }
                return List.copyOf(built);
            }
        }catch(CancellationException e){throw e;}
        catch(RuntimeException|LinkageError e){failures.increment();return List.of();}
    }
    public RealStructures.Column column(List<RealStructures.Built> built,int x,int z){
        RealStructures.Column best=null;String type=null;
        for(var structure:built){
            var candidate=structure.columnAt(x,z);
            if(candidate!=null&&(best==null||candidate.top()>best.top())){
                best=candidate;type=structure.name();
            }
        }
        if(best!=null&&best.top()!=Integer.MIN_VALUE){columns.increment();types.add(type);}
        return best;
    }
    public Stats stats(){return new Stats(tiles.sum(),columns.sum(),failures.sum(),adapted.sum(),java.util.Set.copyOf(types));}
}
