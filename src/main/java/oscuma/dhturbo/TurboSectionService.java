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
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import com.pockyl.dhturbo.surface.TurboVegetation;
import com.pockyl.dhturbo.surface.TurboStructures;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import java.time.Duration;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** Experimental service: every request loads only confirmed GENERATED chunks; all other work is pure noise. */
public final class TurboSectionService implements AutoCloseable {
    public static final String ENABLED="turbo_enabled";
    /** A larger section must be split when existing data or exact feature replay takes precedence. */
    public static final class SplitRequired extends RuntimeException {
        public SplitRequired(String message){super(message);}
    }
    private record Key(UUID world,int detail,int x,int z) {}
    private record Context(World world, UUID worldId, NoiseBasedChunkGenerator generator,net.minecraft.core.RegistryAccess registry,long seed,int minY,int maxY,boolean flatBedrock, DimensionType dimension, ResourceKey<Level> dimensionKey, TurboVegetation.Mode vegetation,StructureTemplateManager templates,org.spigotmc.SpigotWorldConfig placementConfig,
                           Map<String,String> materialMap, java.util.concurrent.atomic.AtomicReference<TurboSurfaceEngine> engine,
                           TurboCacheFingerprint.Snapshot fingerprint,java.util.concurrent.atomic.AtomicBoolean cacheFailed) {}
    private record Snapshot(int x,int z,ChunkSnapshot chunk) {}
    private final DhSupport dh;
    private final Map<UUID,Context> worlds=new ConcurrentHashMap<>();
    private final SectionWorkQueue<Key,LodModel> queue;
    private final TurboLoadGate loadGate;
    private final Object diskInit=new Object();
    private volatile TurboDiskCache disk;
    private volatile boolean diskUnavailable,closed;
    private final int diskEntries,diskMiB,diskHours;
    // Cleanup is best-effort and never delays a region or global scheduler. Persisted entries remain hints:
    // a future process must validate generator identity and all chunk states again before using any entry.
    private static final ThreadPoolExecutor DISK_CLEANUP=new ThreadPoolExecutor(0,1,30,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8),r->{Thread t=new Thread(r,"OscumaDH-CacheCleanup");t.setDaemon(true);return t;});
    public TurboSectionService(DhSupport dh,int workers,int pending){
        this.dh=dh;
        diskEntries=Math.clamp(dh.getConfig().getInt("turbo_disk_cache_entries",4096),16,16384);
        diskMiB=Math.clamp(dh.getConfig().getInt("turbo_disk_cache_mib",128),1,4096);
        diskHours=Math.clamp(dh.getConfig().getInt("turbo_disk_cache_hours",24),1,168);
        int msptLimit=Math.clamp(dh.getConfig().getInt("turbo_mspt_reduce",40),1,1000);
        int msptPause=Math.max(msptLimit,Math.clamp(dh.getConfig().getInt("turbo_mspt_pause",50),1,1000));
        int initial=Math.clamp(dh.getConfig().getInt("turbo_initial_workers",4),1,workers);
        this.loadGate=new TurboLoadGate(workers,initial,dh.getConfig().getBool("turbo_load_guard",true),Math.clamp(dh.getConfig().getInt("turbo_cpu_limit_percent",90),0,100),msptLimit,msptPause,System.nanoTime());
        queue=new SectionWorkQueue<>(workers,pending,256,32L*1024*1024,Duration.ofMinutes(5),m->(long)m.getData().length+m.getBeacons().length);
    }
    /** Called during world registration, not by the sampling workers. */
    public void register(BukkitWorldInterface view){
        World world=view.turboBukkitWorld();UUID id=world.getUID();unregister(id);
        if(!(world instanceof CraftWorld craft)||world.getGenerator()!=null)return;
        var level=craft.getHandle();
        if(!(level.getChunkSource().getGenerator() instanceof NoiseBasedChunkGenerator generator))return;
        var materialMap=new HashMap<String,String>();
        for(org.bukkit.Material material:org.bukkit.Material.values()) {
            if(!material.isBlock()||material.isLegacy())continue;
            String full=material.getKey().toString(), shortKey=Utils.unNamespaceKey(full);
            String mapped=view.getConfig().getString(DhsConfig.MATERIAL_MAP+'.'+shortKey,shortKey);
            if(mapped!=null&&!mapped.equals(shortKey))materialMap.put(full,Utils.namespaceKey(mapped));
        }
        var vegetation=TurboVegetation.Mode.parse(view.getConfig().getString("turbo_vegetation","approximate"));
        boolean structures=view.getConfig().getBool("turbo_structures",false)&&level.getServer().getWorldGenSettings().options().generateStructures();
        TurboCacheFingerprint.Snapshot fingerprint=null;
        if(view.getConfig().getBool("turbo_disk_cache",false)){
            var options=new TreeMap<String,String>();
            options.put("vegetation",vegetation.name());options.put("structures",Boolean.toString(structures));
            options.put("lod-model-version",Integer.toString(LodModel.VERSION));
            materialMap.forEach((key,value)->options.put("material."+key,value));
            try{fingerprint=TurboCacheFingerprint.capture(level,options);}
            catch(IOException|RuntimeException|LinkageError failure){dh.warning("Turbo persistent cache unavailable for "+world.getName()+": "+failure.getClass().getSimpleName());}
        }
        worlds.put(id,new Context(world,id,generator,level.registryAccess(),level.getSeed(),world.getMinHeight(),world.getMaxHeight(),level.paperConfig().environment.generateFlatBedrock,level.dimensionType(),level.dimension(),vegetation,
                structures?level.getStructureTemplateManager():null,level.getChunkSource().getGeneratorState().config,
                Map.copyOf(materialMap),new java.util.concurrent.atomic.AtomicReference<>(),fingerprint,new java.util.concurrent.atomic.AtomicBoolean()));
    }
    public void unregister(UUID id){
        Context previous=worlds.remove(id);queue.invalidateMatching(k->k.world().equals(id));
        TurboDiskCache cache=disk;if(previous!=null&&cache!=null)cache.invalidateWorld(id);
    }
    public void invalidate(UUID id,int blockX,int blockZ){
        int x=Math.floorDiv(blockX,64),z=Math.floorDiv(blockZ,64);
        for(int detail=6;detail<=8;detail++)
            queue.invalidate(new Key(id,detail,Math.floorDiv(blockX,1<<detail),Math.floorDiv(blockZ,1<<detail)));
        TurboDiskCache cache=disk;if(cache!=null)cache.invalidate(id,x,z);
    }
    /** Existing full loads also replace prior predictions, without cancelling their own snapshot reads. */
    public boolean onCompletedChunkLoaded(UUID id,int blockX,int blockZ){
        if(!worlds.containsKey(id))return false;
        int cx=Math.floorDiv(blockX,16),cz=Math.floorDiv(blockZ,16);
        int bit=1<<(Math.floorMod(cx,4)*4+Math.floorMod(cz,4));
        boolean refresh=false;
        for(int detail=6;detail<=8;detail++){
            var key=new Key(id,detail,Math.floorDiv(blockX,1<<detail),Math.floorDiv(blockZ,1<<detail));
            refresh|=queue.invalidatePrediction(key,detail==6?bit:1);
        }
        if(refresh){
            TurboDiskCache cache=disk;
            if(cache!=null)cache.invalidate(id,Math.floorDiv(blockX,64),Math.floorDiv(blockZ,64));
        }
        return refresh;
    }

    public boolean wasRecentlyBuilt(UUID id,int sectionX,int sectionZ){
        if(!worlds.containsKey(id))return false;
        for(int detail=6;detail<=8;detail++){
            int scale=1<<(detail-6);
            if(queue.wasRecentlyBuilt(new Key(id,detail,Math.floorDiv(sectionX,scale),Math.floorDiv(sectionZ,scale))))return true;
        }
        return false;
    }
    public boolean isCurrent(LodModel model){
        return worlds.containsKey(model.getWorldId())&&queue.isCurrentValue(new Key(model.getWorldId(),model.getDetailLevel(),model.getX(),model.getZ()),model);
    }
    public CompletableFuture<LodModel> request(UUID id,SectionPosition position){
        int detail=position.getDetailLevel();
        if(detail<6||detail>8)return CompletableFuture.failedFuture(new SplitRequired("Unsupported LOD detail"));
        Key key=new Key(id,detail,position.getX(),position.getZ());
        return queue.submit(key,()->build(key));
    }
    public void observePressure(long now,double cpu,double delay){loadGate.observe(now,cpu,delay);}
    public void observePressure(long now,double cpu,double delay,double mspt,int sampledPlayers){loadGate.observe(now,cpu,delay,mspt,sampledPlayers);}
    public TurboLoadGate.Status loadStatus(){return loadGate.status();}
    public SectionWorkQueue.RejectionStats rejectionStats(){return queue.rejectionStats();}
    public TurboDiskCache.Stats diskStats(){
        TurboDiskCache cache=disk;
        return cache==null?new TurboDiskCache.Stats(0,0,0,0,0,0,0):cache.stats();
    }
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
        if(key.detail()>6)return buildCoarse(key,context,root);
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
        int realMask=0;
        for(int i=0;i<states.size();i++)
            if(states.get(i).join()==ChunkGenerationState.GENERATED)realMask|=1<<i;
        // Classify the leaf before refusing it so a concurrent full load can invalidate
        // in-flight protection as well as the bounded rejection cache.
        queue.recordSources(key,realMask);
        for(var state:states)TurboChunkPolicy.requireSupported(state.join());
        boolean fullyAbsent=states.stream().allMatch(state->TurboChunkPolicy.diskEligible(state.join()));
        TurboDiskCache cache=null;TurboDiskCache.Ticket ticket=null;
        if(fullyAbsent&&context.fingerprint()!=null&&!context.cacheFailed().get()){
            try{
                String identity=context.fingerprint().compute(); // bounded I/O/codecs, only on this worker
                cache=diskCache();
                if(cache!=null){
                    ticket=cache.begin(key.world(),identity,key.x(),key.z());
                    var hit=cache.read(ticket);
                    if(hit.isPresent()&&hit.get().version()==LodModel.VERSION){
                        checkAbsent(context,key,cx0,cz0);
                        var value=hit.get();
                        return LodModel.create().setTurboTransient(true).setWorldId(key.world()).setX(key.x()).setZ(key.z()).setVersion(value.version())
                                .setTimestamp(value.timestamp()).setData(value.data()).setBeacons(value.beacons());
                    }
                }
            }catch(IOException failure){
                if(context.cacheFailed().compareAndSet(false,true))dh.warning("Turbo persistent cache fingerprint unavailable; using memory for "+context.world().getName()+": "+failure.getMessage());
            }
        }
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
        Encoder data=new Encoder(8192);lod.encode(data);
        Encoder beacons=new Encoder(16+lod.getBeacons().size()*16);beacons.writeCollection(lod.getBeacons());
        // Compression can race external generation or a full chunk's unload/save transition.
        // Recheck every source category as late as possible; never publish an inconsistent mix.
        boolean stillAbsent=checkSnapshotSources(context,key,snapshots);
        dh.getGenerationTracker().ping();
        // Synthetic/mixed output never enters the authoritative legacy SQLite database.
        LodModel model=LodModel.create().setTurboTransient(true).setTurboFullyReal(realMask==0xffff).setWorldId(key.world()).setX(key.x()).setZ(key.z()).setVersion(LodModel.VERSION)
                .setTimestamp((int)(System.currentTimeMillis()/1000)).setData(data.toByteArray()).setBeacons(beacons.toByteArray());
        if(fullyAbsent&&stillAbsent&&cache!=null&&ticket!=null){
            cache.write(ticket,new TurboDiskCache.Entry(model.getVersion(),model.getTimestamp(),model.getData(),model.getBeacons()));
            // Disk I/O can race real generation too; do not publish a stale cached or newly built approximation.
            checkAbsent(context,key,cx0,cz0);
        }
        return model;
    }
    private boolean checkSnapshotSources(Context context,Key key,Snapshot[] snapshots){
        var recheck=new ArrayList<CompletableFuture<ChunkGenerationState>>(snapshots.length);
        for(var snapshot:snapshots)
            recheck.add(context.world().getChunkGenerationStateAsync(snapshot.x(),snapshot.z()));
        await(CompletableFuture.allOf(recheck.toArray(CompletableFuture[]::new)));
        if(closed||worlds.get(key.world())!=context)throw new CancellationException("World changed");
        boolean absent=true;
        for(int i=0;i<snapshots.length;i++){
            var state=recheck.get(i).join();
            if(!TurboChunkPolicy.matchesSnapshot(state,snapshots[i].chunk()!=null))
                throw new CancellationException("Chunk generation state changed");
            absent&=TurboChunkPolicy.diskEligible(state);
        }
        return absent;
    }

    /** Direct coarse predictions never replace existing leaf data and are not persisted. */
    private LodModel buildCoarse(Key key,Context context,BukkitWorldInterface root){
        if(!root.getConfig().getBool("turbo_coarse_lods",true)
                ||context.vegetation()==TurboVegetation.Mode.REPLAY||context.templates()!=null)
            throw new SplitRequired("Exact feature replay or coarse setting requires child sections");
        int width=1<<key.detail(), spacing=width/64;
        long bx=(long)key.x()*width,bz=(long)key.z()*width;
        if(bx < -30_000_000L||bz < -30_000_000L||bx+width>30_000_000L||bz+width>30_000_000L)
            throw new SplitRequired("Coarse section crosses Minecraft bounds");
        int minX=(int)bx,minZ=(int)bz;
        boolean inside=await(dh.getScheduler().runOnMainThread(()->{
            Integer cx=root.getWorldBorderX(),cz=root.getWorldBorderZ(),radius=root.getWorldBorderRadius();
            return cx==null||cz==null||radius==null||
                (bx>=(long)cx-radius&&bz>=(long)cz-radius&&bx+width-1<=(long)cx+radius&&bz+width-1<=(long)cz+radius);
        }));
        if(!inside)throw new SplitRequired("Coarse section crosses the world border");
        queue.recordSources(key,0);
        checkCoarseSources(key,context,minX,minZ,width);
        var view=(BukkitWorldInterface)root.newInstance();
        SectionPosition pos=new SectionPosition();pos.setDetailLevel(key.detail());pos.setX(key.x());pos.setZ(key.z());
        var lod=new HybridLodBuilder().buildPredicted(view,pos,context.maxY()-context.minY(),
            engine(context).sampleCoarse(minX,minZ,spacing));
        Encoder data=new Encoder(8192);lod.encode(data);
        // Check again after sampling and compression. A load event also invalidates pending ancestors.
        checkCoarseSources(key,context,minX,minZ,width);
        if(closed||worlds.get(key.world())!=context)throw new CancellationException("World changed");
        dh.getGenerationTracker().ping();
        return LodModel.create().setTurboTransient(true).setWorldId(key.world()).setX(key.x()).setZ(key.z()).setDetailLevel(key.detail())
            .setVersion(LodModel.VERSION).setTimestamp((int)(System.currentTimeMillis()/1000))
            .setData(data.toByteArray()).setBeacons(new byte[4]);
    }

    private void checkCoarseSources(Key key,Context context,int minX,int minZ,int width){
        int leafX=Math.floorDiv(minX,64),leafZ=Math.floorDiv(minZ,64),leaves=width/64;
        if(await(dh.getLodRepository().lodExistsInAreaAsync(key.world(),leafX,leafZ,leafX+leaves-1,leafZ+leaves-1)))
            throw new SplitRequired("Coarse section contains stored LOD data");
        int chunkX=Math.floorDiv(minX,16),chunkZ=Math.floorDiv(minZ,16),chunks=width/16;
        // Bound outstanding world status requests even at detail 8 (256 chunks).
        for(int first=0;first<chunks*chunks;first+=16){
            if(Thread.currentThread().isInterrupted())throw new CancellationException("Interrupted");
            var batch=new ArrayList<CompletableFuture<ChunkGenerationState>>(16);
            for(int i=first;i<Math.min(first+16,chunks*chunks);i++)
                batch.add(context.world().getChunkGenerationStateAsync(chunkX+i/chunks,chunkZ+i%chunks));
            await(CompletableFuture.allOf(batch.toArray(CompletableFuture[]::new)));
            for(var state:batch)if(!TurboChunkPolicy.canPredict(state.join()))
                throw new SplitRequired("Coarse section contains completed or outdated terrain");
        }
    }

    private void checkAbsent(Context context,Key key,int cx0,int cz0){
        var states=new ArrayList<CompletableFuture<ChunkGenerationState>>(16);
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)states.add(context.world().getChunkGenerationStateAsync(cx0+x,cz0+z));
        await(CompletableFuture.allOf(states.toArray(CompletableFuture[]::new)));
        if(closed||worlds.get(key.world())!=context)throw new CancellationException("World changed");
        for(var state:states)if(state.join()!=ChunkGenerationState.NOT_GENERATED)throw new CancellationException("Chunk generation state changed");
    }
    private TurboDiskCache diskCache(){
        if(closed||diskUnavailable)return null;
        TurboDiskCache cache=disk;if(cache!=null)return cache;
        synchronized(diskInit){
            if(closed||diskUnavailable)return null;
            if(disk!=null)return disk;
            try{
                cache=new TurboDiskCache(Path.of(dh.getDataDirectory(),"turbo-cache"),diskEntries,diskMiB*1024L*1024,Duration.ofHours(diskHours));
                if(closed){cache.close();return null;}
                disk=cache;return cache;
            }catch(IOException|RuntimeException failure){
                diskUnavailable=true;dh.warning("Turbo disk cache unavailable; using memory: "+failure.getClass().getSimpleName());return null;
            }
        }
    }
    private Snapshot read(Context c,int x,int z,ChunkGenerationState state){
        TurboChunkPolicy.requireSupported(state);
        // PARTIAL can require additional Minecraft generation even when load(generate=false) is used.
        // Use a temporary visual prediction instead, never load or persist the incomplete chunk.
        if(TurboChunkPolicy.canPredict(state))return new Snapshot(x,z,null);
        var capture=c.world().getChunkAtAsync(x,z,false).thenCompose(chunk->{
            if(chunk==null)return CompletableFuture.failedFuture(new CancellationException("Existing chunk unavailable"));
            return dh.getScheduler().runOnRegionThread(c.worldId(),x*16,z*16,()->{
                if(!chunk.isLoaded())throw new CancellationException("Chunk unloaded before snapshot");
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
                engine=new TurboSurfaceEngine(context.generator(),context.registry(),context.seed(),context.minY(),context.maxY(),context.flatBedrock(),context.dimension(),context.dimensionKey(),context.vegetation(),context.templates(),context.placementConfig(),l->{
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
    @Override public void close(){
        closed=true;queue.close();worlds.clear();TurboDiskCache cache=disk;
        if(cache!=null){cache.close();try{DISK_CLEANUP.execute(cache::maintain);}catch(RejectedExecutionException ignored){}}
    }
}
