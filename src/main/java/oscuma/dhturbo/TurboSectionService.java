package oscuma.dhturbo;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.bukkit.BukkitWorldInterface;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.Utils;
import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.configuration.DhsConfig;
import no.jckf.dhsupport.core.dataobject.*;
import no.jckf.dhsupport.core.database.models.LodModel;
import no.jckf.dhsupport.core.database.repositories.TurboLodStore;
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
import java.util.*;
import java.util.concurrent.*;

/** Experimental service: every request loads only confirmed GENERATED chunks; all other work is pure noise. */
public final class TurboSectionService implements AutoCloseable {
    public static final String ENABLED="turbo_enabled";
    /** A larger section must be split when existing data or exact feature replay takes precedence. */
    public static final class SplitRequired extends RuntimeException {
        public SplitRequired(String message){super(message);}
    }
    public static final class OutsideWorldBorder extends RuntimeException {
        public OutsideWorldBorder(){super("LOD section is outside the world border",null,false,false);}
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
    private final TurboLodStore persistent;
    private final Map<TurboLodStore.Ticket, Context> leases=new ConcurrentHashMap<>();
    private final int snapshotConcurrency;
    private volatile boolean closed;
    public TurboSectionService(DhSupport dh,int workers,int pending){
        this.dh=dh;
        this.persistent=dh.getTurboLodStore();
        snapshotConcurrency=Math.clamp(dh.getConfig().getInt("turbo_snapshot_concurrency",4),1,16);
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
        if(view.getConfig().getBool("turbo_persist_lods",true)){
            var options=new TreeMap<String,String>();
            options.put("vegetation",vegetation.name());options.put("structures",Boolean.toString(structures));
            options.put("lod-model-version",Integer.toString(LodModel.VERSION));
            // Mixed rows also contain real snapshots; include all options used to encode them.
            for(String option:List.of("builder_type","trust_height_map","sample_biomes_3d","scan_to_sea_level",
                    "fast_underfill","include_non-colliding_top_layer","light_offset_hack","turbo_coarse_lods"))
                options.put("config."+option,view.getConfig().getString(option,"<default>"));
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
        if(previous!=null)leases.forEach((ticket,context)->{if(context==previous)ticket.close();});
        // Unloading is not a terrain change: keep durable rows for the next registration/process.
    }
    public void invalidate(UUID id,int blockX,int blockZ){
        int x=Math.floorDiv(blockX,64),z=Math.floorDiv(blockZ,64);
        for(int detail=6;detail<=8;detail++)
            queue.invalidate(new Key(id,detail,Math.floorDiv(blockX,1<<detail),Math.floorDiv(blockZ,1<<detail)));
        Context context=worlds.get(id);
        persistent.invalidate(id,x,z).thenAccept(changed->{
            if(changed&&context!=null&&!closed&&worlds.get(id)==context)
                dh.onTurboPersistedPredictionInvalidated(id,blockX,blockZ);
        }).exceptionally(error->{
            dh.getLogger().log(java.util.logging.Level.SEVERE,"Could not invalidate stored Turbo terrain",error);
            return null;
        });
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
        Context context=worlds.get(id);
        persistent.invalidatePrediction(id,cx,cz).thenAccept(changed->{
            if(changed&&!closed&&worlds.get(id)==context)
                dh.onTurboPersistedPredictionInvalidated(id,blockX,blockZ);
        }).exceptionally(error->{
            dh.getLogger().log(java.util.logging.Level.SEVERE,"Could not retire a stored Turbo prediction",error);
            return null;
        });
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
    /** Legacy diagnostics API; .tdc files are no longer the persistent backing store. */
    @Deprecated public TurboDiskCache.Stats diskStats(){return new TurboDiskCache.Stats(0,0,0,0,0,0,0);}
    public TurboLodStore.Stats persistenceStats(){return persistent.stats();}
    public TurboVegetation.Stats vegetationStats(UUID id){
        Context c=worlds.get(id);var engine=c==null?null:c.engine().get();
        return engine==null?new TurboVegetation.Stats(0,0,0,0,0):engine.vegetationStats();
    }
    public TurboStructures.Stats structureStats(UUID id){
        Context c=worlds.get(id);var engine=c==null?null:c.engine().get();
        return engine==null?new TurboStructures.Stats(0,0,0,0,Set.of()):engine.structureStats();
    }
    private LodModel build(Key key){
        Context context=worlds.get(key.world());
        if(closed||context==null)throw new CancellationException("Turbo world is unavailable");
        if(dh.isPaused())throw new RejectedExecutionException("DHS paused");
        if(!(dh.getWorldInterface(key.world()) instanceof BukkitWorldInterface root))throw new CancellationException("World unloaded");
        TurboLodStore.Ticket ticket=persistent.begin(key.world(),key.detail(),key.x(),key.z());
        leases.put(ticket,context);
        try(ticket){
            current(context,key,ticket);
            return key.detail()>6?buildCoarse(key,context,root,ticket):buildLeaf(key,context,root,ticket);
        }finally{leases.remove(ticket);}
    }

    private LodModel buildLeaf(Key key,Context context,BukkitWorldInterface root,TurboLodStore.Ticket ticket){
        int minX=Math.multiplyExact(key.x(),64),minZ=Math.multiplyExact(key.z(),64);
        boolean inside=await(dh.getScheduler().runOnMainThread(()->root.isInsideWorldBorder(minX,minZ,64)));
        if(!inside)throw new OutsideWorldBorder();
        int cx0=Math.floorDiv(minX,16),cz0=Math.floorDiv(minZ,16);
        var states=await(AsyncBatch.map(16,16,i->chunkState(context.world(),cx0+i/4,cz0+i%4)));
        int realMask=0;
        for(int i=0;i<states.size();i++){
            if(states.get(i)==ChunkGenerationState.GENERATED)realMask|=1<<i;
        }
        // Classify before any real loads so our own snapshot reads do not invalidate this job.
        queue.recordSources(key,realMask);persistent.recordSources(ticket,realMask);
        for(var state:states)TurboChunkPolicy.requireSupported(state);
        String identity=identity(context);
        if(identity!=null){
            var cached=await(persistent.load(ticket,identity));
            if(cached!=null){
                checkSourceMask(context,key,realMask);
                current(context,key,ticket);
                return cached.model().setTurboTransient(true).setTurboFullyReal(realMask==0xffff);
            }
        }

        // A persisted hit needs neither a generation permit nor snapshots/noise/compression.
        acquire();
        try{
            current(context,key,ticket);
            var view=(BukkitWorldInterface)root.newInstance();
            var snapshots=await(AsyncBatch.map(16,snapshotConcurrency,
                    i->readAsync(context,cx0+i/4,cz0+i%4,states.get(i)))).toArray(Snapshot[]::new);
            view.installTurboSnapshots(key.x(),key.z(),Arrays.stream(snapshots).map(Snapshot::chunk).toArray(ChunkSnapshot[]::new));
            SectionPosition pos=new SectionPosition();pos.setDetailLevel(6);pos.setX(key.x());pos.setZ(key.z());
            Lod lod;
            if(realMask==0xffff){
                var builder=dh.getBuilder(view,pos);
                if(builder==null)throw new IllegalStateException("Unknown DHS builder");
                lod=builder.generate();
            }else{
                var results=new HybridLodBuilder.ChunkResult[16];
                for(int i=0;i<16;i++)results[i]=snapshots[i].chunk()==null?new HybridLodBuilder.Absent():present(view,snapshots[i],context.minY(),context.maxY());
                lod=new HybridLodBuilder().build(view,pos,context.maxY()-context.minY(),
                        (x,z)->results[(x-cx0)*4+z-cz0],engine(context));
            }
            Encoder data=new Encoder(8192);lod.encode(data);
            Encoder beacons=new Encoder(16+lod.getBeacons().size()*16);beacons.writeCollection(lod.getBeacons());
            checkSnapshotSources(context,key,snapshots);
            current(context,key,ticket);
            LodModel model=LodModel.create().setTurboTransient(true).setTurboFullyReal(realMask==0xffff)
                    .setWorldId(key.world()).setX(key.x()).setZ(key.z()).setVersion(LodModel.VERSION)
                    .setTimestamp((int)(System.currentTimeMillis()/1000)).setData(data.toByteArray()).setBeacons(beacons.toByteArray());
            boolean saved=true;
            if(realMask==0xffff){
                saved=await(persistent.saveReal(ticket,model));
            }else if(identity!=null){
                saved=await(persistent.save(ticket,new TurboLodStore.Entry(model,identity,realMask)));
            }
            current(context,key,ticket);
            if(!saved){
                // A concurrent authoritative row wins; never overwrite it with a prediction.
                var historical=await(dh.getLodRepository().loadLodAsync(key.world(),key.x(),key.z()));
                if(historical!=null)return historical;
                throw new CancellationException("Turbo persistence changed during generation");
            }
            dh.getGenerationTracker().ping();
            return model;
        }finally{loadGate.release();}
    }

    private String identity(Context context){
        if(context.fingerprint()==null||context.cacheFailed().get())return null;
        try{return context.fingerprint().compute();}
        catch(IOException failure){
            if(context.cacheFailed().compareAndSet(false,true))
                dh.warning("Turbo SQLite predictions unavailable for "+context.world().getName()+": "+failure.getMessage()+"; real terrain is still saved");
            return null;
        }
    }
    private void acquire(){
        try{loadGate.acquireInterruptibly();}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new CancellationException("Turbo admission interrupted");}
    }
    private void current(Context context,Key key,TurboLodStore.Ticket ticket){
        if(closed||worlds.get(key.world())!=context||!ticket.isValid())throw new CancellationException("Turbo section changed or world unloaded");
    }
    private void checkSourceMask(Context context,Key key,int mask){
        int cx0=key.x()*4,cz0=key.z()*4;
        var states=await(AsyncBatch.map(16,16,i->chunkState(context.world(),cx0+i/4,cz0+i%4)));
        if(closed||worlds.get(key.world())!=context)throw new CancellationException("World changed");
        for(int i=0;i<states.size();i++){
            TurboChunkPolicy.requireSupported(states.get(i));
            if(!TurboChunkPolicy.matchesSnapshot(states.get(i),(mask&(1<<i))!=0))
                throw new CancellationException("Stored Turbo source changed");
        }
    }
    private boolean checkSnapshotSources(Context context,Key key,Snapshot[] snapshots){
        var recheck=new ArrayList<CompletableFuture<ChunkGenerationState>>(snapshots.length);
        for(var snapshot:snapshots)
            recheck.add(chunkState(context.world(),snapshot.x(),snapshot.z()));
        await(CompletableFuture.allOf(recheck.toArray(CompletableFuture[]::new)));
        if(closed||worlds.get(key.world())!=context)throw new CancellationException("World changed");
        boolean absent=true;
        for(int i=0;i<snapshots.length;i++){
            var state=recheck.get(i).join();
            TurboChunkPolicy.requireSupported(state);
            if(!TurboChunkPolicy.matchesSnapshot(state,snapshots[i].chunk()!=null))
                throw new CancellationException("Chunk generation state changed");
            absent&=TurboChunkPolicy.diskEligible(state);
        }
        return absent;
    }

    /** Coarse rows have their own detail coordinate key and never replace existing real leaf data. */
    private LodModel buildCoarse(Key key,Context context,BukkitWorldInterface root,TurboLodStore.Ticket ticket){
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
        queue.recordSources(key,0);persistent.recordSources(ticket,0);
        checkCoarseSources(key,context,minX,minZ,width);
        String identity=identity(context);
        if(identity!=null){
            var cached=await(persistent.load(ticket,identity));
            if(cached!=null){
                checkCoarseSources(key,context,minX,minZ,width);
                current(context,key,ticket);
                return cached.model().setTurboTransient(true);
            }
        }
        acquire();
        try{
            current(context,key,ticket);
            var view=(BukkitWorldInterface)root.newInstance();
            SectionPosition pos=new SectionPosition();pos.setDetailLevel(key.detail());pos.setX(key.x());pos.setZ(key.z());
            var lod=new HybridLodBuilder().buildPredicted(view,pos,context.maxY()-context.minY(),
                engine(context).sampleCoarse(minX,minZ,spacing));
            Encoder data=new Encoder(8192);lod.encode(data);
            checkCoarseSources(key,context,minX,minZ,width);
            current(context,key,ticket);
            var model=LodModel.create().setTurboTransient(true).setWorldId(key.world()).setX(key.x()).setZ(key.z()).setDetailLevel(key.detail())
                .setVersion(LodModel.VERSION).setTimestamp((int)(System.currentTimeMillis()/1000))
                .setData(data.toByteArray()).setBeacons(new byte[4]);
            if(identity!=null&&!await(persistent.save(ticket,new TurboLodStore.Entry(model,identity,0))))
                throw new CancellationException("Coarse persistence changed during generation");
            current(context,key,ticket);
            dh.getGenerationTracker().ping();
            return model;
        }finally{loadGate.release();}
    }

    private void checkCoarseSources(Key key,Context context,int minX,int minZ,int width){
        int leafX=Math.floorDiv(minX,64),leafZ=Math.floorDiv(minZ,64),leaves=width/64;
        if(await(dh.getLodRepository().lodExistsInAreaAsync(key.world(),leafX,leafZ,leafX+leaves-1,leafZ+leaves-1)))
            throw new SplitRequired("Coarse section contains stored LOD data");
        int chunkX=Math.floorDiv(minX,16),chunkZ=Math.floorDiv(minZ,16),chunks=width/16;
        // A sliding window keeps at most 16 status reads outstanding, without waiting for an entire
        // batch's slowest read before issuing the next one. No chunks are loaded by these checks.
        var states=await(AsyncBatch.map(chunks*chunks,16,
                i->chunkState(context.world(),chunkX+i/chunks,chunkZ+i%chunks)));
        for(var state:states){
            TurboChunkPolicy.requireSupported(state);
            if(!TurboChunkPolicy.canPredict(state))
                throw new SplitRequired("Coarse section contains completed or outdated terrain");
        }
        if(closed||worlds.get(key.world())!=context)throw new CancellationException("World changed");
    }

    private static CompletableFuture<ChunkGenerationState> chunkState(World world,int x,int z){
        return world.getChunkGenerationStateAsync(x,z).exceptionally(error->{
            Throwable cause=ProtectedChunkException.unwrap(error);
            if(cause instanceof IllegalStateException&&cause.getMessage()!=null
                    &&cause.getMessage().startsWith("Chunk ("+x+", "+z+") was saved by a newer version (data version "))
                return ChunkGenerationState.OUTDATED;
            throw new CompletionException(cause);
        });
    }
    private CompletableFuture<Snapshot> readAsync(Context c,int x,int z,ChunkGenerationState state){
        if(closed||worlds.get(c.worldId())!=c)return CompletableFuture.failedFuture(new CancellationException("World unloaded"));
        TurboChunkPolicy.requireSupported(state);
        if(TurboChunkPolicy.canPredict(state))return CompletableFuture.completedFuture(new Snapshot(x,z,null));
        return c.world().getChunkAtAsync(x,z,false).thenCompose(chunk->{
            if(closed||worlds.get(c.worldId())!=c)return CompletableFuture.failedFuture(new CancellationException("World unloaded"));
            if(chunk==null)return CompletableFuture.failedFuture(new CancellationException("Existing chunk unavailable"));
            return dh.getScheduler().runOnRegionThread(c.worldId(),x*16,z*16,()->{
                if(closed||worlds.get(c.worldId())!=c)throw new CancellationException("World unloaded");
                if(!chunk.isLoaded())throw new CancellationException("Chunk unloaded before snapshot");
                return new Snapshot(x,z,chunk.getChunkSnapshot(true,true,false));
            });
        });
    }
    private static <T>T await(CompletableFuture<T> future){
        try{return future.get(20,TimeUnit.SECONDS);}
        catch(InterruptedException e){future.cancel(false);Thread.currentThread().interrupt();throw new CancellationException("Interrupted");}
        catch(TimeoutException e){future.cancel(false);throw new CompletionException(e);}
        catch(ExecutionException e){throw new CompletionException(e);}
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
        closed=true;loadGate.close();leases.keySet().forEach(TurboLodStore.Ticket::close);
        queue.close();worlds.clear();
    }
}
