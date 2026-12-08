package oscuma.dhturbo;

import com.pockyl.dhturbo.surface.CachedBiomeLookup;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import java.util.Random;
import java.util.ArrayList;
import java.util.List;

/** Checks cached random offsets against Minecraft's actual fuzzy zoom, including source-query history. */
public final class CachedBiomeLookupTest {
    private static final class TracingSource implements BiomeResolver {
        private final List<Holder<Biome>> holders;
        private final List<Long> queries = new ArrayList<>();
        private long previous;
        private TracingSource(List<Holder<Biome>> holders) { this.holders = holders; }
        @Override public Holder<Biome> getNoiseBiome(int x,int y,int z) {
            long key=BlockPos.asLong(x,y,z);queries.add(key);
            int index=(int)Math.floorMod(key^previous,holders.size());previous=key;
            return holders.get(index);
        }
    }
    public static void main(String[] args) {
        // Only holder identity is used by either lookup; these deliberately carry no live biome or registry.
        Holder<Biome> a = new Holder.Direct<>(null, null);
        Holder<Biome> b = new Holder.Direct<>(null, null);
        Holder<Biome> c = new Holder.Direct<>(null, null);
        BiomeResolver[] sources = {
            (x,y,z) -> a,
            (x,y,z) -> x < 0 ? a : y < 0 ? b : c,
            (x,y,z) -> ((x ^ y ^ z) & 1) == 0 ? a : b,
            (x,y,z) -> Math.floorMod(Math.floorDiv(x, 11) + Math.floorDiv(y, 7) - Math.floorDiv(z, 13), 3) == 0 ? a : b
        };
        long comparisons = 0;
        for (long seed : new long[]{0, 1, -1, Long.MIN_VALUE, 9876543210L}) {
            for (BiomeResolver source : sources) {
                var actual = new CachedBiomeLookup(source, BiomeManager.obfuscateSeed(seed));
                var expected = new BiomeManager(source, BiomeManager.obfuscateSeed(seed));
                for (int x=-9;x<=9;x++) for (int y=-9;y<=9;y++) for (int z=-9;z<=9;z++) {
                    if (actual.getBiome(x,y,z) != expected.getBiome(x,y,z)) throw new AssertionError("Biome boundary changed");
                    comparisons++;
                }
                // World-border coordinates, negative Y, unrelated cells and both bounded-cache eviction paths.
                var random = new Random(seed);
                for (int i=0;i<70000;i++) {
                    if(i%4096==0)actual.beginPass();
                    int x=random.nextInt(-30000000,30000001), y=random.nextInt(-2048,2048), z=random.nextInt(-30000000,30000001);
                    if(actual.getBiome(x,y,z)!=expected.getBiome(x,y,z))throw new AssertionError("Biome changed after cache eviction");
                    comparisons++;
                }
            }
        }
        var actualSource=new TracingSource(List.of(a,b,c));
        var expectedSource=new TracingSource(List.of(a,b,c));
        var actual=new CachedBiomeLookup(actualSource,571849162);
        var previousCache=new Long2ObjectOpenHashMap<Holder<Biome>>();
        var expected=new BiomeManager((x,y,z)->previousCache.computeIfAbsent(BlockPos.asLong(x,y,z),key->expectedSource.getNoiseBiome(x,y,z)),571849162);
        var random=new Random(271828);
        for(int pass=0;pass<24;pass++){
            actual.beginPass();if(previousCache.size()>65536)previousCache.clear();
            for(int i=0;i<4096;i++){
                int x=pass<3?i%64-32:random.nextInt(-30000000,30000001);
                int y=pass<3?i%13-7:random.nextInt(-2048,2048);
                int z=pass<3?i/64-32:random.nextInt(-30000000,30000001);
                if(actual.getBiome(x,y,z)!=expected.getBiome(x,y,z))throw new AssertionError("Stateful source query order changed");
            }
            if(!actualSource.queries.equals(expectedSource.queries))throw new AssertionError("Speculative or reordered source queries");
        }
        System.out.println("PASS: " + comparisons + " exact biome comparisons against vanilla, seeds, negatives, offset-cache eviction, and identical stateful source query history across pass-boundary eviction.");
    }
}
