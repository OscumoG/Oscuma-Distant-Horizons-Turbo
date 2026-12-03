package oscuma.dhturbo;

import com.pockyl.dhturbo.surface.ColumnBuilder;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import java.util.*;
import java.util.function.Function;

/**
 * Bridge for Turbo's common 26.3 ColumnBuilder. No Fabric or DH client API.
 * This source is intentionally outside the standalone core test source set.
 * Instantiate only after auditing the builder's world access on the target Folia build.
 */
public final class TurboColumnSampler implements HybridLodBuilder.TurboSampler {
    public record BlockKey(String id, Map<String,String> properties) {
        public BlockKey { Objects.requireNonNull(id); properties=Map.copyOf(properties); }
    }
    private final ColumnBuilder builder;
    private final Function<Holder<Biome>,String> biomeKey;
    private final Function<BlockState,BlockKey> blockKey;

    public TurboColumnSampler(ColumnBuilder builder, Function<Holder<Biome>,String> biomeKey,
                              Function<BlockState,BlockKey> blockKey) {
        this.builder=Objects.requireNonNull(builder);
        this.biomeKey=Objects.requireNonNull(biomeKey);
        this.blockKey=Objects.requireNonNull(blockKey);
        if (builder.profile()!=null) throw new IllegalArgumentException("Only height-field worlds in first milestone");
    }

    @Override public List<List<HybridLodBuilder.Layer>> sample(int minX,int minZ,int width) {
        if(width!=HybridLodBuilder.WIDTH) throw new IllegalArgumentException("DHS detail-6 sections only");
        var columns=new ArrayList<List<HybridLodBuilder.Layer>>(Collections.nCopies(width*width,null));
        // Use Turbo's fast preview path, not the ExactChunks refiner.
        // Registry resolvers must be immutable / thread-safe and respect the server's block property ordering.
        long failures=builder.build(minX,minZ,1,width,true,(x,z,biome,layers)->{
            int index=HybridLodBuilder.columnIndex(x,z,width);
            if(columns.get(index)!=null) throw new IllegalStateException("Duplicate Turbo column");
            String biomeId=biomeKey.apply(biome);
            var copy=new ArrayList<HybridLodBuilder.Layer>(layers.size());
            for(var layer:layers) {
                var key=blockKey.apply(layer.state());
                copy.add(new HybridLodBuilder.Layer(biomeId,key.id(),key.properties(),
                    layer.bottom(),layer.top(),layer.skyLight(),layer.state().getLightEmission()));
            }
            columns.set(index,List.copyOf(copy));
        });
        if(failures!=0 || columns.contains(null)) throw new IllegalStateException("Incomplete Turbo output");
        return List.copyOf(columns);
    }
}
