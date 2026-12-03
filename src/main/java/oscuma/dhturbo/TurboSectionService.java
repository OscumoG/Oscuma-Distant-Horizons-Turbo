package oscuma.dhturbo;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.bukkit.BukkitWorldInterface;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.Utils;
import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.configuration.DhsConfig;
import no.jckf.dhsupport.core.dataobject.*;
import no.jckf.dhsupport.core.database.models.LodModel;
import org.bukkit.ChunkSnapshot;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.dimension.DimensionType;
import com.pockyl.dhturbo.surface.TurboVegetation;
import com.pockyl.dhturbo.surface.TurboStructures;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Experimental service: every request loads only confirmed GENERATED chunks; all other work is pure noise. */
public final class TurboSectionService implements AutoCloseable {
    public static final String ENABLED="turbo_enabled";
    private record Key(UUID world,int x,int z) {}
    private record Context(World world, UUID worldId, NoiseBasedChunkGenerator generator,net.minecraft.core.RegistryAccess registry,long seed,int minY,int maxY,boolean flatBedrock, DimensionType dimension, TurboVegetation.Mode vegetation,StructureTemplateManager templates,org.spigotmc.SpigotWorldConfig placementConfig,
                           Map<String,String> materialMap, java.util.concurrent.atomic.AtomicReference<TurboSurfaceEngine> engine) {}
    private record Snapshot(int x,int z,ChunkSnapshot chunk) {}
    private final DhSupport dh;
    private final Map<UUID,Context> worlds=new ConcurrentHashMap<>();
    private final SectionWorkQueue<Key,LodModel> queue;
    private final TurboLoadGate loadGate;
    public TurboSectionService(DhSupport dh,int workers,int pending){
        this.dh=dh;
        this.loadGate=new TurboLoadGate(workers,dh.getConfig().getBool("turbo_load_guard",true),Math.clamp(dh.getConfig().getInt("turbo_cpu_limit_percent",90),0,100),System.nanoTime());
        queue=new SectionWorkQueue<>(workers,pending,256,32L*1024*1024,Duration.ofMinutes(5),m->(long)m.getData().length+m.getBeacons().length);
    }
    /** Called during world registration, not by the sampling workers. */
    public void register(BukkitWorldInterface view){
        World world=view.turboBukkitWorld();UUID id=world.getUID();unregister(id);
        if(world.getEnvironment()!=World.Environment.NORMAL||!(world instanceof CraftWorld craft)||world.getGenerator()!=null)return;
        var level=craft.getHandle();
        if(!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator generator))return;
        if(!level.dimensionType().hasSkyLight()||level.dimensionType().hasCeiling())return;
        var materialMap=new HashMap<String,String>();
        for(org.bukkit.Material material:org.bukkit.Material.values()) {
            if(!material.isBlock()||material.isLegacy())continue;
            String full=material.getKey().toString(), shortKey=Utils.unNamespaceKey(full);
            String mapped=view.getConfig().getString(DhsConfig.MATERIAL_MAP+'.'+shortKey,shortKey);
            if(mapped!=null&&!mapped.equals(shortKey))materialMap.put(full,Utils.namespaceKey(mapped));
        }
        worlds.put(id,new Context(world,id,generator,level.registryAccess(),level.getSeed(),world.getMinHeight(),world.getMaxHeight(),level.paperConfig().environment.generateFlatBedrock,level.dimensionType(),TurboVegetation.Mode.parse(view.getConfig().getString("turbo_vegetation","approximate")),
                view.getConfig().getBool("turbo_structures",false)&&level.getServer().getWorldGenSettings().options().generateStructures()?level.getStructureTemplateManager():null,level.getChunkSource().getGeneratorState().config,
                Map.copyOf(materialMap),new java.util.concurrent.atomic.AtomicReference<>()));
    }
    public void unregister(UUID id){worlds.remove(id);queue.invalidateMatching(k->k.world().equals(id));}
    public void invalidate(UUID id,int blockX,int blockZ){queue.invalidate(new Key(id,Math.floorDiv(blockX,64),Math.floorDiv(blockZ,64)));}
    public boolean wasRecentlyBuilt(UUID id,int sectionX,int sectionZ){
        return worlds.containsKey(id)&&queue.wasRecentlyBuilt(new Key(id,sectionX,sectionZ));
    }
    public boolean isCurrent(LodModel model){
        return worlds.containsKey(model.getWorldId())&&queue.isCurrentValue(new Key(model.getWorldId(),model.getX(),model.getZ()),model);
    }
    public CompletableFuture<LodModel> request(UUID id,SectionPosition position){
        if(position.getDetailLevel()!=6)return CompletableFuture.failedFuture(new IllegalArgumentException("Unsupported LOD detail"));
        Key key=new Key(id,position.getX(),position.getZ());
        return queue.submit(key,()->build(key));
    }
    public void observePressure(long now,double cpu,double delay){loadGate.observe(now,cpu,delay);}
    public TurboLoadGate.Status loadStatus(){return loadGate.status();}
    public TurboVegetation.Stats vegetationStats(UUID id){
        Context c=worlds.get(id);var engine=c==null?null:c.engine().get();
        return engine==null?new TurboVegetation.Stats(0,0,0,0,0):engine.vegetationStats();
    }
    public TurboStructures.Stats structureStats(UUID id){
        Context c=worlds.get(id);var engine=c==null?null:c.engine().get();
        return engine==null?new TurboStructures.Stats(0,0,0,0,Set.of()):engine.structureStats();
    }
    private LodModel build(Key key){
        if(!loadGate.tryAcquire(System.nanoTime()))throw new RejectedExecutionException("Turbo load guard");
        try{return buildAdmitted(key);}finally{loadGate.release();}
    }
    private LodModel buildAdmitted(Key key){
        Context context=worlds.get(key.world());
        if(context==null)throw new IllegalStateException("Turbo unsupported for this world");
        if(dh.isPaused())throw new RejectedExecutionException("DHS paused");
        if(!(dh.getWorldInterface(key.world()) instanceof BukkitWorldInterface root))throw new IllegalStateException("World unloaded");
        int minX=Math.multiplyExact(key.x(),64),minZ=Math.multiplyExact(key.z(),64);
        boolean inside=await(dh.getScheduler().runOnMainThread(()->root.isInsideWorldBorder(minX,minZ,64)));
        if(!inside)throw new IllegalArgumentException("Outside world border");
        var view=(BukkitWorldInterface)root.newInstance();
        var snapshots=new Snapshot[16];
        // Batch cheap status lookups; never ask Minecraft to load absent or partial chunks.
        // At most 16 lookups per worker and one real chunk load per worker at a time.
        var states=new ArrayList<CompletableFuture<ChunkGenerationState>>(16);
        int cx0=Math.floorDiv(minX,16),cz0=Math.floorDiv(minZ,16);
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)states.add(context.world().getChunkGenerationStateAsync(cx0+x,cz0+z));
        await(CompletableFuture.allOf(states.toArray(CompletableFuture[]::new)));
        for(var state:states)if(state.join()!=ChunkGenerationState.GENERATED&&state.join()!=ChunkGenerationState.NOT_GENERATED)
            throw new IllegalStateException("Partial/outdated chunk; no generation allowed");
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)snapshots[x*4+z]=read(context,cx0+x,cz0+z,states.get(x*4+z).join());
        view.installTurboSnapshots(key.x(),key.z(),Arrays.stream(snapshots).map(Snapshot::chunk).toArray(ChunkSnapshot[]::new));
        SectionPosition pos=new SectionPosition();pos.setDetailLevel(6);pos.setX(key.x());pos.setZ(key.z());
        Lod lod;
        if(Arrays.stream(snapshots).allMatch(s->s.chunk()!=null)){
            var builder=dh.getBuilder(view,pos);
            if(builder==null)throw new IllegalStateException("Unknown DHS builder");
            lod=builder.generate();
        }else{
            var engine=engine(context);
            var results=new HybridLodBuilder.ChunkResult[16];
            for(int i=0;i<16;i++)results[i]=snapshots[i].chunk()==null?new HybridLodBuilder.Absent():present(view,snapshots[i],context.minY(),context.maxY());
            lod=new HybridLodBuilder().build(view,pos,context.maxY()-context.minY(),(x,z)->results[(x-Math.floorDiv(minX,16))*4+z-Math.floorDiv(minZ,16)],engine);
        }
        // A chunk may have appeared since the initial query. Refuse to publish a stale approximation.
        var recheck=new ArrayList<CompletableFuture<ChunkGenerationState>>();
        for(var s:snapshots)if(s.chunk()==null)recheck.add(context.world().getChunkGenerationStateAsync(s.x(),s.z()));
        await(CompletableFuture.allOf(recheck.toArray(CompletableFuture[]::new)));
        for(var state:recheck)if(state.join()!=ChunkGenerationState.NOT_GENERATED)throw new CancellationException("Chunk generation state changed");
        if(worlds.get(key.world())!=context)throw new CancellationException("World changed");
        Encoder data=new Encoder(8192);lod.encode(data);
        Encoder beacons=new Encoder(16+lod.getBeacons().size()*16);beacons.writeCollection(lod.getBeacons());
        dh.getGenerationTracker().ping();
        // No writes to SQLite in the first experimental version; old database remains untouched by Turbo.
        return LodModel.create().setWorldId(key.world()).setX(key.x()).setZ(key.z()).setVersion(LodModel.VERSION)
                .setTimestamp((int)(System.currentTimeMillis()/1000)).setData(data.toByteArray()).setBeacons(beacons.toByteArray());
    }
    private Snapshot read(Context c,int x,int z,ChunkGenerationState state){
        if(state==ChunkGenerationState.NOT_GENERATED)return new Snapshot(x,z,null);
        if(state!=ChunkGenerationState.GENERATED)throw new IllegalStateException("Partial/outdated chunk; no generation allowed");
        var capture=c.world().getChunkAtAsync(x,z,false).thenCompose(chunk->{
            if(chunk==null)return CompletableFuture.failedFuture(new IllegalStateException("Existing chunk unavailable"));
            return dh.getScheduler().runOnRegionThread(c.worldId(),x*16,z*16,()->{
                if(!chunk.isLoaded())throw new IllegalStateException("Chunk unloaded before snapshot");
                return chunk.getChunkSnapshot(true,true,false);
            });
        });
        return new Snapshot(x,z,await(capture));
    }
    private static <T>T await(CompletableFuture<T> future){
        try{return future.get(20,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new CancellationException("Interrupted");}
        catch(ExecutionException|TimeoutException e){throw new CompletionException(e);}
    }
    private static TurboSurfaceEngine engine(Context context) {
        synchronized(context.engine()) {
            var engine=context.engine().get();
            if(engine==null){
                var materials=context.materialMap();
                engine=new TurboSurfaceEngine(context.generator(),context.registry(),context.seed(),context.minY(),context.maxY(),context.flatBedrock(),context.dimension(),context.vegetation(),context.templates(),context.placementConfig(),l->{
                    String mapped=materials.get(l.block());
                    return mapped==null?l:new HybridLodBuilder.Layer(l.biome(),mapped,Map.of(),l.bottom(),l.top(),l.sky(),l.light());
                });
                context.engine().set(engine);
            }
            return engine;
        }
    }
    private static HybridLodBuilder.Present present(BukkitWorldInterface view,Snapshot snapshot,int minY,int maxY){
        var cols=new ArrayList<List<HybridLodBuilder.Layer>>(256);var beacons=new ArrayList<Beacon>();
        for(int x=0;x<16;x++)for(int z=0;z<16;z++){
            int wx=snapshot.x()*16+x,wz=snapshot.z()*16+z;
            var list=new ArrayList<HybridLodBuilder.Layer>();
            String biome=view.getBiomeAt(wx,wz);boolean biomes=view.getConfig().getBool(DhsConfig.SAMPLE_BIOMES_3D,false);
            // Read only the already-captured snapshot. Keep original material mapping and light-offset policy.
            int y=minY;
            while(y<maxY){
                String block=view.getMaterialAt(wx,y,wz),bs=view.getBlockStateAsStringAt(wx,y,wz);
                String b=biomes?view.getBiomeAt(wx,y,wz):biome;int end=y+1;
                while(end<maxY&&view.getBlockStateAsStringAt(wx,end,wz).equals(bs)&&(!biomes||view.getBiomeAt(wx,end,wz).equals(b)))end++;
                list.add(new HybridLodBuilder.Layer(b,block,block.equals(bs)?Map.of():view.getBlockPropertiesAt(wx,y,wz),y-minY,end-minY,
                        view.getSkyLightAt(wx,end,wz),view.getBlockLightAt(wx,end,wz)));
                if(block.equals("minecraft:beacon"))for(int by=y;by<end;by++)if(view.isBeacon(wx,by,wz))beacons.add(new Beacon(wx,by,wz,view.getBeaconColor(wx,by,wz)));
                y=end;
            }
            cols.add(List.copyOf(list));
        }
        return new HybridLodBuilder.Present(cols,beacons);
    }
    @Override public void close(){queue.close();worlds.clear();}
}
