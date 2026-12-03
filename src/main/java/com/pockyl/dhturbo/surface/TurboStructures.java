package com.pockyl.dhturbo.surface;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;

/** Structure replay is opt-in and only paints virtual columns. No actual structure starts, chunks or entities are written. */
public final class TurboStructures {
    public record Stats(long tilesWithStructures,long paintedColumns,long failures){}
    private final RealStructures structures;
    private final LongAdder tiles=new LongAdder(),columns=new LongAdder(),failures=new LongAdder();
    public TurboStructures(NoiseBasedChunkGenerator generator,SurfaceSampler sampler,StructureTemplateManager templates,
                           long seed,RegistryAccess registries,DimensionType dimension,org.spigotmc.SpigotWorldConfig placementConfig){
        RealStructures initialized=null;
        if(templates!=null)try{initialized=new RealStructures(generator,sampler,templates,seed,registries,dimension,placementConfig);}
        catch(RuntimeException|LinkageError e){failures.increment();java.util.logging.Logger.getLogger("OscumaDH-Turbo").log(java.util.logging.Level.WARNING,"Structure engine disabled for incompatible generation context",e);}
        structures=initialized;
    }
    public List<RealStructures.Built> prepare(SurfaceTile area,int minX,int minZ,int width){
        if(structures==null)return List.of();
        try{
            // One structure cache/placement operation at a time per world; the tile workers stay bounded.
            synchronized(structures){
                var built=structures.around(minX,minZ,minX+width-1,minZ+width-1,true);
                failures.add(structures.takeFailures());
                if(!built.isEmpty()){
                    for(int z=0;z<area.width;z++)for(int x=0;x<area.width;x++){
                        int h=RealStructures.groundFor(built,area.minX+x,area.minZ+z);
                        if(h!=Integer.MIN_VALUE)area.heights[x+z*area.width]=h;
                    }
                    tiles.increment();
                }
                return List.copyOf(built);
            }
        }catch(CancellationException e){throw e;}
        catch(RuntimeException|LinkageError e){failures.increment();return List.of();}
    }
    public RealStructures.Column column(List<RealStructures.Built> built,int x,int z){
        var c=RealStructures.columnFor(built,x,z,1);
        if(c!=null&&c.top()!=Integer.MIN_VALUE)columns.increment();
        return c;
    }
    public Stats stats(){return new Stats(tiles.sum(),columns.sum(),failures.sum());}
}
