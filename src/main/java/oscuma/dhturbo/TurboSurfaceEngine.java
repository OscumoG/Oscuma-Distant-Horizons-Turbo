package oscuma.dhturbo;

import com.pockyl.dhturbo.surface.SurfaceSampler;
import com.pockyl.dhturbo.surface.SurfaceTile;
import com.pockyl.dhturbo.surface.VanillaSurface;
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
    private final int minY, maxY;
    private final UnaryOperator<HybridLodBuilder.Layer> mapping;

    public TurboSurfaceEngine(NoiseBasedChunkGenerator generator, RegistryAccess registries, long seed,
                              int minY, int maxY, boolean flatBedrock, UnaryOperator<HybridLodBuilder.Layer> mapping) {
        this.sampler = new SurfaceSampler(registries, generator.generatorSettings().value(), generator.getBiomeSource(), seed);
        if (sampler.minY() != minY || sampler.maxY() != maxY)
            throw new IllegalArgumentException("Noise bounds differ from level bounds");
        this.surface = new VanillaSurface(generator, sampler, seed, flatBedrock);
        this.stone = generator.generatorSettings().value().defaultBlock();
        this.minY=minY; this.maxY=maxY; this.mapping=Objects.requireNonNull(mapping);
    }

    @Override public List<List<HybridLodBuilder.Layer>> sample(int minX,int minZ,int width) {
        if(width != HybridLodBuilder.WIDTH) throw new IllegalArgumentException("Only detail-6 sections");
        // Match upstream's four-block-aligned padded lattice. The surface pass needs adjacent columns for slopes.
        int margin=4;
        var tile=SurfaceTile.generate(sampler,minX-margin,minZ-margin,1,width+margin*2,2,true);
        var pass=surface.pass(minX,minZ,(x,z)->Math.max(tile.heightAt(x,z),sampler.seaLevel()),true);
        var result=new ArrayList<List<HybridLodBuilder.Layer>>(width*width);
        for(int x=0;x<width;x++) {
            if(Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            for(int z=0;z<width;z++) {
                int bx=minX+x,bz=minZ+z;
                var col=pass.column(bx,bz,tile.height(x+margin,z+margin));
                var biome=col.biome().unwrapKey().orElseThrow().identifier().toString();
                var layers=new ArrayList<HybridLodBuilder.Layer>();
                if(col.bottom()<minY || col.top()>maxY || col.bottom()>col.top()) throw new IllegalStateException("Invalid surface column");
                add(layers,biome,stone,minY,col.bottom());
                for(int y=col.bottom();y<col.top();) {
                    BlockState state=col.at(y);int end=y+1;
                    while(end<col.top()&&col.at(end).equals(state))end++;
                    add(layers,biome,state,y,end);y=end;
                }
                add(layers,biome,Blocks.AIR.defaultBlockState(),col.top(),maxY);
                result.add(List.copyOf(layers));
            }
        }
        return List.copyOf(result);
    }

    private void add(List<HybridLodBuilder.Layer> layers,String biome,BlockState state,int low,int high) {
        if(low>=high)return;
        var properties=new TreeMap<String,String>();
        state.getProperties().forEach(p->properties.put(p.getName(),propertyName(p,state.getValue(p))));
        var id=BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        layers.add(mapping.apply(new HybridLodBuilder.Layer(biome,id,properties,low-minY,high-minY,
                state.isAir()||state.liquid()?15:0,state.getLightEmission())));
    }
    @SuppressWarnings("unchecked") private static <T extends Comparable<T>> String propertyName(Property<T> property,Comparable<?> value){
        return property.getName((T)value);
    }
}
