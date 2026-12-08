package oscuma.dhturbo;

import com.pockyl.dhturbo.surface.SurfaceSampler;
import com.pockyl.dhturbo.surface.SurfaceTile;
import com.pockyl.dhturbo.surface.VanillaSurface;
import com.pockyl.dhturbo.surface.TurboVegetation;
import com.pockyl.dhturbo.surface.TurboStructures;
import com.pockyl.dhturbo.surface.RealStructures;
import com.pockyl.dhturbo.surface.ProfileTerrain;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.tags.BlockTags;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import java.util.*;
import java.util.function.UnaryOperator;

/** Detached Turbo density and material rules; sampling never accesses chunks or a live world. */
public final class TurboSurfaceEngine implements HybridLodBuilder.TurboSampler {
    private final SurfaceSampler sampler;
    private final VanillaSurface surface;
    private final BlockState stone;
    private final TurboVegetation vegetation;
    private final TurboStructures structures;
    private final ProfileTerrain profile;
    private final boolean skyLight;
    private final boolean hasFluid;
    private final int minY, maxY;
    private final UnaryOperator<HybridLodBuilder.Layer> mapping;
    private record StateDescription(String name,Map<String,String> properties,int sky,int light){}
    private static final class Descriptions {
        final IdentityHashMap<BlockState,StateDescription> states=new IdentityHashMap<>();
        final IdentityHashMap<Holder<Biome>,String> biomes=new IdentityHashMap<>();
    }
    // Immutable state metadata is shared by thousands of runs, but the caches remain bounded and worker-local.
    private final ThreadLocal<Descriptions> descriptions=ThreadLocal.withInitial(Descriptions::new);

    public TurboSurfaceEngine(NoiseBasedChunkGenerator generator, RegistryAccess registries, long seed,
                              int minY, int maxY, boolean flatBedrock, DimensionType dimension, ResourceKey<Level> dimensionKey, TurboVegetation.Mode mode, StructureTemplateManager templates,org.spigotmc.SpigotWorldConfig placementConfig, UnaryOperator<HybridLodBuilder.Layer> mapping) {
        this.sampler = new SurfaceSampler(registries, generator.generatorSettings().value(), generator.getBiomeSource(), seed);
        if (minY >= maxY || sampler.minY() < minY || sampler.maxY() > maxY)
            throw new IllegalArgumentException("Noise bounds extend outside level bounds");
        // Datapack dimensions may have several surfaces in one column, even with skylight and no ceiling.
        // A full profile also preserves the void beneath End islands and the air above the Nether ceiling.
        boolean customDimension = !dimensionKey.equals(Level.OVERWORLD) && !dimensionKey.equals(Level.NETHER);
        this.profile = customDimension || generator.stable(NoiseGeneratorSettings.END)
                || dimension.hasCeiling() || !dimension.hasSkyLight()
                || sampler.minY() != minY || sampler.maxY() != maxY ? new ProfileTerrain(sampler) : null;
        this.skyLight = dimension.hasSkyLight();
        this.hasFluid = !generator.generatorSettings().value().defaultFluid().isAir();
        this.surface = new VanillaSurface(generator, sampler, seed, flatBedrock);
        this.stone = generator.generatorSettings().value().defaultBlock();
        this.vegetation = new TurboVegetation(generator,registries,dimension,sampler,surface,seed,mode);
        this.structures = new TurboStructures(generator,sampler,templates,seed,registries,dimension,dimensionKey,placementConfig);
        this.minY=minY; this.maxY=maxY; this.mapping=Objects.requireNonNull(mapping);
    }

    public TurboVegetation.Stats vegetationStats(){return vegetation.stats();}
    public TurboStructures.Stats structureStats(){return structures.stats();}

    @Override public List<List<HybridLodBuilder.Layer>> sample(int minX,int minZ,int width) {
        if(width != HybridLodBuilder.WIDTH) throw new IllegalArgumentException("Only 64-column sections");
        return sampleGrid(minX,minZ,width,1,0xffff);
    }

    @Override public List<List<HybridLodBuilder.Layer>> sampleMissing(int minX,int minZ,int width,int missingMask){
        if(width!=HybridLodBuilder.WIDTH||(missingMask&~0xffff)!=0)throw new IllegalArgumentException("Invalid section mask");
        return sampleGrid(minX,minZ,width,1,missingMask);
    }

    /** Direct sampling, retaining 4096 columns regardless of detail. Called only for prediction-only footprints. */
    public List<List<HybridLodBuilder.Layer>> sampleCoarse(int minX,int minZ,int spacing) {
        if(spacing!=2&&spacing!=4)throw new IllegalArgumentException("Unsupported coarse spacing");
        return sampleGrid(minX,minZ,HybridLodBuilder.WIDTH,spacing,0xffff);
    }

    private List<List<HybridLodBuilder.Layer>> sampleGrid(int minX,int minZ,int width,int spacing,int missingMask) {
        if(profile != null) return sampleProfile(minX,minZ,width,spacing,missingMask);
        // Match upstream's four-block-aligned padded lattice. The surface pass needs adjacent columns for slopes.
        int margin=Math.max(1,Math.ceilDiv(vegetation.margin(),spacing));
        var tile=SurfaceTile.generate(sampler,minX-margin*spacing,minZ-margin*spacing,spacing,width+margin*2,2,true);
        // Coarse admission excludes exact structure/vegetation replay; don't run full-detail virtual pieces here.
        var built=spacing==1?structures.prepare(tile,minX,minZ,width):List.<RealStructures.Built>of();
        var placed=vegetation.prepare(tile,minX,minZ,width);
        var pass=surface.pass(minX,minZ,(x,z)->Math.max(tile.heightAt(x,z),sampler.seaLevel()),true);
        var result=new ArrayList<List<HybridLodBuilder.Layer>>(width*width);
        for(int x=0;x<width;x++) {
            if(Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            for(int z=0;z<width;z++) {
                int bx=minX+x*spacing,bz=minZ+z*spacing;
                int ground=tile.height(x+margin,z+margin);
                var col=pass.column(bx,bz,ground);
                // Preserve the source-query history used for Climate.RTree tie-breaks, including real-covered columns.
                if((missingMask&(1<<((x/16)*4+z/16)))==0){result.add(List.of());continue;}
                var structure=structures.column(built,bx,bz);
                var decoration=structure==null?vegetation.decorate(placed,col,ground,bx,bz,x,z,width,spacing):new TurboVegetation.Decoration(null,null,null);
                var biome=biomeName(col.biome());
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

    /** Full solid/open profiles retain Nether caverns and the End's void below and between islands. */
    private List<List<HybridLodBuilder.Layer>> sampleProfile(int minX,int minZ,int width,int spacing,int missingMask) {
        // The material rules inspect neighbouring heights. Keep a one-block border, also for negative positions.
        int profileWidth=width+2,originX=Math.subtractExact(minX,spacing),originZ=Math.subtractExact(minZ,spacing);
        boolean[][] columns=profile.tile(originX,originZ,spacing,profileWidth);
        int[] tops=new int[columns.length];
        for(int i=0;i<columns.length;i++){
            int top=columns[i].length;
            while(top>0&&!columns[i][top-1])top--;
            tops[i]=Math.max(profile.minY()+top,hasFluid?sampler.seaLevel():profile.minY());
        }
        var built=spacing==1?structures.prepare(minX,minZ,width):List.<RealStructures.Built>of();
        var pass=surface.pass(minX,minZ,(x,z)->tops[Math.clamp(Math.floorDiv(x-originX,spacing),0,profileWidth-1)
            +Math.clamp(Math.floorDiv(z-originZ,spacing),0,profileWidth-1)*profileWidth],true);
        var result=new ArrayList<List<HybridLodBuilder.Layer>>(width*width);
        // ProfileTerrain is z-major; the DH wire format, snapshots and HybridLodBuilder are x-major.
        for(int x=0;x<width;x++){
            if(Thread.currentThread().isInterrupted())throw new java.util.concurrent.CancellationException();
            for(int z=0;z<width;z++){
                int bx=minX+x*spacing,bz=minZ+z*spacing;
                var col=pass.profileColumn(bx,bz,columns[(x+1)+(z+1)*profileWidth]);
                if((missingMask&(1<<((x/16)*4+z/16)))==0){
                    // The normal profile encoder asks for every Y biome; preserve that history when dropping a column.
                    for(int y=minY;y<maxY;y++)pass.biome(bx,y,bz);
                    result.add(List.of());continue;
                }
                var structure=structures.column(built,bx,bz);
                var layers=new ArrayList<HybridLodBuilder.Layer>();
                int bottom=minY;
                BlockState state=profileState(col,structure,bottom);
                Holder<Biome> biome=pass.biome(bx,bottom,bz);
                for(int y=minY+1;y<maxY;y++){
                    BlockState next=profileState(col,structure,y);
                    Holder<Biome> nextBiome=pass.biome(bx,y,bz);
                    if(!next.equals(state)||!nextBiome.equals(biome)){
                        add(layers,biomeName(biome),state,bottom,y);
                        bottom=y;state=next;biome=nextBiome;
                    }
                }
                add(layers,biomeName(biome),state,bottom,maxY);
                result.add(List.copyOf(layers));
            }
        }
        return List.copyOf(result);
    }

    private static BlockState profileState(VanillaSurface.Column column,RealStructures.Column structure,int y){
        if(structure!=null)for(int i=0;i<structure.bottoms().length;i++)
            if(y>=structure.bottoms()[i]&&y<structure.tops()[i])return structure.states()[i];
        return y>=column.bottom()&&y<column.top()?column.at(y):Blocks.AIR.defaultBlockState();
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
        var cache=descriptions.get().states;
        StateDescription description=cache.get(state);
        if(description==null){
            if(cache.size()>=2048)cache.clear();
            var properties=new TreeMap<String,String>();
            state.getProperties().forEach(p->properties.put(p.getName(),propertyName(p,state.getValue(p))));
            description=new StateDescription(BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(),
                HybridLodBuilder.immutableProperties(properties),
                skyLight&&(state.isAir()||state.liquid()||state.is(BlockTags.LEAVES)||!state.isSolid())?15:0,state.getLightEmission());
            cache.put(state,description);
        }
        layers.add(mapping.apply(new HybridLodBuilder.Layer(biome,description.name(),description.properties(),low-minY,high-minY,
                description.sky(),description.light())));
    }
    private String biomeName(Holder<Biome> biome){
        var cache=descriptions.get().biomes;String name=cache.get(biome);
        if(name==null){if(cache.size()>=2048)cache.clear();name=biome.unwrapKey().orElseThrow().identifier().toString();cache.put(biome,name);}
        return name;
    }
    @SuppressWarnings("unchecked") private static <T extends Comparable<T>> String propertyName(Property<T> property,Comparable<?> value){
        return property.getName((T)value);
    }
}
