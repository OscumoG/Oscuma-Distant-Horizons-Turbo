package oscuma.dhturbo;

import com.pockyl.dhturbo.surface.SurfaceSampler;
import com.pockyl.dhturbo.surface.SurfaceTile;
import com.pockyl.dhturbo.surface.VanillaSurface;
import com.pockyl.dhturbo.surface.TurboVegetation;
import com.pockyl.dhturbo.surface.TurboStructures;
import com.pockyl.dhturbo.surface.RealStructures;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.tags.BlockTags;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import java.util.*;
import java.util.function.UnaryOperator;

/** First port: actual Turbo density lattice + material rules, no features, chunks or live world access. */
public final class TurboSurfaceEngine implements HybridLodBuilder.TurboSampler {
    private final SurfaceSampler sampler;
    private final VanillaSurface surface;
    private final BlockState stone;
    private final TurboVegetation vegetation;
    private final TurboStructures structures;
    private final int minY, maxY;
    private final UnaryOperator<HybridLodBuilder.Layer> mapping;

    public TurboSurfaceEngine(NoiseBasedChunkGenerator generator, RegistryAccess registries, long seed,
                              int minY, int maxY, boolean flatBedrock, DimensionType dimension, TurboVegetation.Mode mode, StructureTemplateManager templates,org.spigotmc.SpigotWorldConfig placementConfig, UnaryOperator<HybridLodBuilder.Layer> mapping) {
        this.sampler = new SurfaceSampler(registries, generator.generatorSettings().value(), generator.getBiomeSource(), seed);
        if (sampler.minY() != minY || sampler.maxY() != maxY)
            throw new IllegalArgumentException("Noise bounds differ from level bounds");
        this.surface = new VanillaSurface(generator, sampler, seed, flatBedrock);
        this.stone = generator.generatorSettings().value().defaultBlock();
        this.vegetation = new TurboVegetation(generator,registries,dimension,sampler,surface,seed,mode);
        this.structures = new TurboStructures(generator,sampler,templates,seed,registries,dimension,placementConfig);
        this.minY=minY; this.maxY=maxY; this.mapping=Objects.requireNonNull(mapping);
    }

    public TurboVegetation.Stats vegetationStats(){return vegetation.stats();}
    public TurboStructures.Stats structureStats(){return structures.stats();}

    @Override public List<List<HybridLodBuilder.Layer>> sample(int minX,int minZ,int width) {
        if(width != HybridLodBuilder.WIDTH) throw new IllegalArgumentException("Only detail-6 sections");
        // Match upstream's four-block-aligned padded lattice. The surface pass needs adjacent columns for slopes.
        int margin=vegetation.margin();
        var tile=SurfaceTile.generate(sampler,minX-margin,minZ-margin,1,width+margin*2,2,true);
        var built=structures.prepare(tile,minX,minZ,width);
        var placed=vegetation.prepare(tile,minX,minZ,width);
        var pass=surface.pass(minX,minZ,(x,z)->Math.max(tile.heightAt(x,z),sampler.seaLevel()),true);
        var result=new ArrayList<List<HybridLodBuilder.Layer>>(width*width);
        for(int x=0;x<width;x++) {
            if(Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            for(int z=0;z<width;z++) {
                int bx=minX+x,bz=minZ+z;
                int ground=tile.height(x+margin,z+margin);
                var col=pass.column(bx,bz,ground);
                var structure=structures.column(built,bx,bz);
                var decoration=structure==null?vegetation.decorate(placed,col,ground,bx,bz,x,z,width):new TurboVegetation.Decoration(null,null,null);
                var biome=col.biome().unwrapKey().orElseThrow().identifier().toString();
                var layers=new ArrayList<HybridLodBuilder.Layer>();
                if(col.bottom()<minY || col.top()>maxY || col.bottom()>col.top()) throw new IllegalStateException("Invalid surface column");
                int decoratedBottom=col.bottom(),decoratedTop=col.top();
                if(structure!=null){
                    for(int i=0;i<structure.bottoms().length;i++){
                        decoratedBottom=Math.min(decoratedBottom,structure.bottoms()[i]);
                        decoratedTop=Math.max(decoratedTop,structure.tops()[i]);
                    }
                }
                decoratedBottom=Math.max(minY,decoratedBottom);
                add(layers,biome,stone,minY,decoratedBottom);
                if(decoration.plant()!=null)decoratedTop=Math.max(decoratedTop,ground+1);
                if(decoration.canopy()!=null)for(var span:decoration.canopy().spans())decoratedTop=Math.max(decoratedTop,ground+span.to());
                decoratedTop=Math.min(maxY,decoratedTop);
                for(int y=decoratedBottom;y<decoratedTop;){
                    BlockState state=decoratedState(col,decoration,structure,ground,y);int end=y+1;
                    while(end<decoratedTop&&decoratedState(col,decoration,structure,ground,end).equals(state))end++;
                    add(layers,biome,state,y,end);y=end;
                }
                add(layers,biome,Blocks.AIR.defaultBlockState(),decoratedTop,maxY);
                result.add(List.copyOf(layers));
            }
        }
        return List.copyOf(result);
    }

    private BlockState decoratedState(VanillaSurface.Column col,TurboVegetation.Decoration decoration,RealStructures.Column structure,int ground,int y){
        if(structure!=null)for(int i=0;i<structure.bottoms().length;i++)if(y>=structure.bottoms()[i]&&y<structure.tops()[i])return structure.states()[i];
        if(y<col.bottom())return stone;
        if(y==ground-1&&decoration.top()!=null)return decoration.top();
        if(y<col.top())return col.at(y);
        if(decoration.canopy()!=null)for(var span:decoration.canopy().spans())
            if(y-ground>=span.from()&&y-ground<span.to())return span.block();
        if(y==ground&&decoration.plant()!=null)return decoration.plant();
        return Blocks.AIR.defaultBlockState();
    }
    private void add(List<HybridLodBuilder.Layer> layers,String biome,BlockState state,int low,int high) {
        if(low>=high)return;
        var properties=new TreeMap<String,String>();
        state.getProperties().forEach(p->properties.put(p.getName(),propertyName(p,state.getValue(p))));
        var id=BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        layers.add(mapping.apply(new HybridLodBuilder.Layer(biome,id,properties,low-minY,high-minY,
                state.isAir()||state.liquid()||state.is(BlockTags.LEAVES)||!state.isSolid()?15:0,state.getLightEmission())));
    }
    @SuppressWarnings("unchecked") private static <T extends Comparable<T>> String propertyName(Property<T> property,Comparable<?> value){
        return property.getName((T)value);
    }
}
