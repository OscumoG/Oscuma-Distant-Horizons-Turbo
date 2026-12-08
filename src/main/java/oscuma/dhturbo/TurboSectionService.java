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
import java.util.function.Supplier;
import static oscuma.dhturbo.TurboMetrics.Phase.*;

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
                           TurboCacheFingerprint.Snapshot fingerprint,java.util.concurrent.atomic.AtomicBoolean cacheFailed,
                           java.util.concurrent.atomic.AtomicReference<String> persistenceState) {}
    private record Snapshot(int x,int z,ChunkSnapshot chunk) {}
    private record CacheIdentity(String current,String compatibleV028,String compatibleV028Alternate,String compatibleV029){}
    private final DhSupport dh;
    private final Map<UUID,Context> worlds=new ConcurrentHashMap<>();
    private final SectionWorkQueue<Key,LodModel> queue;
    private final TurboLoadGate loadGate;
    private final TurboLodStore persistent;
    private final Map<TurboLodStore.Ticket, Context> leases=new ConcurrentHashMap<>();
    private final Map<TurboLodStore.Ticket,CompletableFuture<TurboLoadGate.Permit>> admissions=new ConcurrentHashMap<>();
    private final int snapshotConcurrency,compressionPreset;
    private final TurboMetrics metrics=new TurboMetrics();
    private volatile boolean closed;
    public TurboSectionService(DhSupport dh,int workers,int pending){
        this.dh=dh;
        this.persistent=dh.getTurboLodStore();
        compressionPreset=Math.clamp(dh.getConfig().getInt("turbo_compression_preset",1),0,3);
        snapshotConcurrency=Math.clamp(dh.getConfig().getInt("turbo_snapshot_concurrency",4),1,16);
        int msptLimit=Math.clamp(dh.getConfig().getInt("turbo_mspt_reduce",40),1,1000);
        int msptPause=Math.max(msptLimit,Math.clamp(dh.getConfig().getInt("turbo_mspt_pause",50),1,1000));
        int initial=Math.clamp(dh.getConfig().getInt("turbo_initial_workers",8),1,workers);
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
        boolean persistEnabled=view.getConfig().getBool("turbo_persist_lods",true);
        var persistenceState=new java.util.concurrent.atomic.AtomicReference<>(persistEnabled?"pendiente de verificar recursos":"desactivada en la configuración");
        if(persistEnabled){
            var options=new TreeMap<String,String>();
            options.put("vegetation",vegetation.name());options.put("structures",Boolean.toString(structures));
            options.put("lod-model-version",Integer.toString(LodModel.VERSION));
            // Mixed rows also contain real snapshots; include all options used to encode them.
            for(String option:List.of("builder_type","trust_height_map","sample_biomes_3d","scan_to_sea_level",
                    "fast_underfill","include_non-colliding_top_layer","light_offset_hack","turbo_coarse_lods"))
                options.put("config."+option,view.getConfig().getString(option,"<default>"));
            materialMap.forEach((key,value)->options.put("material."+key,value));
            try{fingerprint=TurboCacheFingerprint.capture(level,options);}
            catch(IOException|RuntimeException|LinkageError failure){
                String reason=failure.getMessage()==null?failure.getClass().getSimpleName():failure.getMessage();
                persistenceState.set("no disponible: "+reason);
                dh.warning("Turbo persistent cache unavailable for "+world.getName()+": "+reason);
            }
        }
        worlds.put(id,new Context(world,id,generator,level.registryAccess(),level.getSeed(),world.getMinHeight(),world.getMaxHeight(),level.paperConfig().environment.generateFlatBedrock,level.dimensionType(),level.dimension(),vegetation,
                structures?level.getStructureTemplateManager():null,level.getChunkSource().getGeneratorState().config,
                Map.copyOf(materialMap),new java.util.concurrent.atomic.AtomicReference<>(),fingerprint,new java.util.concurrent.atomic.AtomicBoolean(),persistenceState));
    }
    public void unregister(UUID id){
        Context previous=worlds.remove(id);queue.invalidateMatching(k->k.world().equals(id));
        if(previous!=null)leases.forEach((ticket,context)->{if(context==previous)ticket.close();});
        cancelObsoleteAdmissions();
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
        cancelObsoleteAdmissions();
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
        cancelObsoleteAdmissions();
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
        return requestKey(key,false);
    }
    public CompletableFuture<LodModel> requestBackground(UUID id,SectionPosition position){
        int detail=position.getDetailLevel();
        if(detail<6||detail>8)return CompletableFuture.failedFuture(new SplitRequired("Unsupported LOD detail"));
        var key=new Key(id,detail,position.getX(),position.getZ());
        if(detail!=6)return requestKey(key,true);
        return dh.getLodRepository().loadLodAsync(id,key.x(),key.z()).thenCompose(existing->
                existing!=null?CompletableFuture.completedFuture(existing):requestKey(key,true));
    }
    private CompletableFuture<LodModel> requestKey(Key key,boolean background){
        metrics.request(key.detail(),background);
        return metrics.time(REQUEST,()->queue.submitAsync(key,()->build(key),background))
                .thenApply(model->{metrics.delivered(model.getData().length);return model;});
    }
    public boolean isAvailable(UUID id){return !closed&&worlds.containsKey(id);}
    public SectionWorkQueue.Stats queueStats(){return queue.stats();}
    public TurboMetrics.Stats metrics(){return metrics.stats();}
    /** Read-only, nonblocking status: never start or wait for fingerprint computation on a command thread. */
    public Map<String,String> predictionPersistence(){
        var status=new TreeMap<String,String>();
        worlds.values().forEach(context->status.put(context.world().getName(),context.persistenceState().get()));
        return Collections.unmodifiableMap(status);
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
    private CompletableFuture<LodModel> build(Key key){
        Context context=worlds.get(key.world());
        if(closed||context==null)return CompletableFuture.failedFuture(new CancellationException("Turbo world is unavailable"));
        if(dh.isPaused())return CompletableFuture.failedFuture(new RejectedExecutionException("DHS paused"));
        if(!(dh.getWorldInterface(key.world()) instanceof BukkitWorldInterface root))
            return CompletableFuture.failedFuture(new CancellationException("World unloaded"));
        TurboLodStore.Ticket ticket=persistent.begin(key.world(),key.detail(),key.x(),key.z());
        leases.put(ticket,context);
        CompletableFuture<LodModel> future;
        try{current(context,key,ticket);future=key.detail()>6?buildCoarse(key,context,root,ticket):buildLeaf(key,context,root,ticket);}
        catch(Throwable error){future=CompletableFuture.failedFuture(error);}
        return future.whenComplete((model,error)->{ticket.close();leases.remove(ticket);});
    }
    private <T> CompletableFuture<T> io(TurboMetrics.Phase phase,Supplier<CompletableFuture<T>> action){
        return metrics.time(phase,()->action.get().orTimeout(20,TimeUnit.SECONDS));
    }
    private <T> CompletableFuture<T> admitted(Key key,Context context,TurboLodStore.Ticket ticket,Supplier<CompletableFuture<T>> work){
        var waiting=metrics.time(ADMISSION,()->loadGate.acquireAsync(()->queue.isBackground(key)));
        admissions.put(ticket,waiting);
        if(!ticket.isValid())waiting.cancel(false);
        return waiting.whenComplete((permit,error)->admissions.remove(ticket,waiting)).thenCompose(permit->{
            try{current(context,key,ticket);return work.get().whenComplete((value,error)->permit.close());}
            catch(Throwable error){permit.close();return CompletableFuture.failedFuture(error);}
        });
    }
    private void cancelObsoleteAdmissions(){
        admissions.forEach((ticket,waiting)->{if(!ticket.isValid())waiting.cancel(false);});
    }
    private CompletableFuture<LodModel> buildLeaf(Key key,Context context,BukkitWorldInterface root,TurboLodStore.Ticket ticket){
        int minX=Math.multiplyExact(key.x(),64),minZ=Math.multiplyExact(key.z(),64);
        int cx0=Math.floorDiv(minX,16),cz0=Math.floorDiv(minZ,16);
        return border(root,minX,minZ,64,false)
            .thenCompose(inside->{if(!inside)throw new OutsideWorldBorder();return io(SOURCES,()->
                AsyncBatch.map(16,16,i->chunkState(context.world(),cx0+i/4,cz0+i%4)));})
            .thenCompose(states->{
                int mask=0;
                for(int i=0;i<states.size();i++){TurboChunkPolicy.requireSupported(states.get(i));if(states.get(i)==ChunkGenerationState.GENERATED)mask|=1<<i;}
                final int realMask=mask;
                queue.recordSources(key,realMask);persistent.recordSources(ticket,realMask);
                return queue.compute(key,()->identity(context)).thenCompose(identity->{
                    CompletableFuture<TurboLodStore.Entry> stored=identity==null?CompletableFuture.completedFuture(null):
                        io(DATABASE_READ,()->persistent.load(ticket,identity.current(),identity.compatibleV028(),identity.compatibleV028Alternate(),identity.compatibleV029()));
                    return stored.thenCompose(cached->{
                        if(cached!=null)return checkSourceMask(context,key,realMask).thenApply(ignored->{
                            current(context,key,ticket);metrics.sqliteHit();
                            return cached.model().setTurboTransient(true).setTurboFullyReal(realMask==0xffff);
                        });
                        return admitted(key,context,ticket,()->io(SNAPSHOTS,()->AsyncBatch.map(16,snapshotConcurrency,
                                    i->readAsync(context,cx0+i/4,cz0+i%4,states.get(i))))
                                .thenCompose(values->queue.compute(key,()->{
                                    current(context,key,ticket);
                                    var snapshots=values.toArray(Snapshot[]::new);
                                    var view=(BukkitWorldInterface)root.newInstance();
                                    view.installTurboSnapshots(key.x(),key.z(),Arrays.stream(snapshots).map(Snapshot::chunk).toArray(ChunkSnapshot[]::new));
                                    var position=position(key);
                                    Lod lod=metrics.measure(SAMPLE,()->{
                                        if(realMask==0xffff){
                                            var builder=dh.getBuilder(view,position);
                                            if(builder==null)throw new IllegalStateException("Unknown DHS builder");
                                            return builder.generate().setCompressionPreset(compressionPreset);
                                        }
                                        var sources=new HybridLodBuilder.ChunkResult[16];
                                        for(int i=0;i<16;i++)sources[i]=snapshots[i].chunk()==null?new HybridLodBuilder.Absent():present(view,snapshots[i],context.minY(),context.maxY());
                                        return new HybridLodBuilder(compressionPreset).build(view,position,context.maxY()-context.minY(),
                                            (x,z)->sources[(x-cx0)*4+z-cz0],engine(context));
                                    });
                                    return metrics.measure(ENCODE,()->encode(key,lod,realMask==0xffff));
                                })))
                            // Release generation capacity before asynchronous provenance checks and COMMIT.
                            .thenCompose(model->checkSourceMask(context,key,realMask).thenCompose(ignored->{
                                current(context,key,ticket);
                                CompletableFuture<Boolean> saved=realMask==0xffff?io(DATABASE_WRITE,()->persistent.saveReal(ticket,model)):
                                    identity!=null?io(DATABASE_WRITE,()->persistent.save(ticket,new TurboLodStore.Entry(model,identity.current(),realMask))):CompletableFuture.completedFuture(true);
                                return saved.thenCompose(ok->{
                                    current(context,key,ticket);
                                    if(ok){metrics.generated();dh.getGenerationTracker().ping();return CompletableFuture.completedFuture(model);}
                                    return dh.getLodRepository().loadLodAsync(key.world(),key.x(),key.z()).thenApply(historical->{
                                        if(historical==null)throw new CancellationException("Turbo persistence changed during generation");
                                        return historical;
                                    });
                                });
                            }));
                    });
                });
            });
    }
    private static SectionPosition position(Key key){var p=new SectionPosition();p.setDetailLevel(key.detail());p.setX(key.x());p.setZ(key.z());return p;}
    /** Configured bounds are plain concurrent configuration, with no Bukkit/world access. */
    private CompletableFuture<Boolean> border(BukkitWorldInterface root,int x,int z,int width,boolean whole){
        return io(BORDER,()->{
            var config=root.getConfig();
            if(!config.getBool(DhsConfig.USE_VANILLA_WORLD_BORDER,true))
                return CompletableFuture.completedFuture(TurboWorldBorder.allows(config.getInt(DhsConfig.BORDER_CENTER_X),
                    config.getInt(DhsConfig.BORDER_CENTER_Z),config.getInt(DhsConfig.BORDER_RADIUS),x,z,width,whole));
            return dh.getScheduler().runOnMainThread(()->TurboWorldBorder.allows(root.getWorldBorderX(),
                root.getWorldBorderZ(),root.getWorldBorderRadius(),x,z,width,whole));
        });
    }
    private LodModel encode(Key key,Lod lod,boolean real){
        Encoder data=new Encoder(8192);lod.encode(data);
        Encoder beacons=new Encoder(16+lod.getBeacons().size()*16);beacons.writeCollection(lod.getBeacons());
        return LodModel.create().setTurboTransient(true).setTurboFullyReal(real).setDetailLevel(key.detail())
            .setWorldId(key.world()).setX(key.x()).setZ(key.z()).setVersion(LodModel.VERSION)
            .setTimestamp((int)(System.currentTimeMillis()/1000)).setData(data.toByteArray()).setBeacons(beacons.toByteArray());
    }

    private CacheIdentity identity(Context context){
        if(context.fingerprint()==null||context.cacheFailed().get())return null;
        try{
            var identity=new CacheIdentity(context.fingerprint().compute(),context.fingerprint().compatibleV028(),context.fingerprint().compatibleV028Alternate(),context.fingerprint().compatibleV029());
            context.persistenceState().set("activa");
            return identity;
        }
        catch(IOException failure){
            context.persistenceState().set("no disponible: "+failure.getMessage());
            if(context.cacheFailed().compareAndSet(false,true))
                dh.warning("Turbo SQLite predictions unavailable for "+context.world().getName()+": "+failure.getMessage()+"; real terrain is still saved");
            return null;
        }
    }
    private void current(Context context,Key key,TurboLodStore.Ticket ticket){
        if(closed||worlds.get(key.world())!=context||!ticket.isValid())throw new CancellationException("Turbo section changed or world unloaded");
    }
    private CompletableFuture<Void> checkSourceMask(Context context,Key key,int mask){
        int cx0=key.x()*4,cz0=key.z()*4;
        return io(SOURCES,()->AsyncBatch.map(16,16,i->chunkState(context.world(),cx0+i/4,cz0+i%4))).thenAccept(states->{
            if(closed||worlds.get(key.world())!=context)throw new CancellationException("World changed");
            for(int i=0;i<states.size();i++){
                TurboChunkPolicy.requireSupported(states.get(i));
                if(!TurboChunkPolicy.matchesSnapshot(states.get(i),(mask&(1<<i))!=0))throw new CancellationException("Stored Turbo source changed");
            }
        });
    }

    /** Only requested coarse sections are delivered. No unsolicited parent replaces client requests. */
    private CompletableFuture<LodModel> buildCoarse(Key key,Context context,BukkitWorldInterface root,TurboLodStore.Ticket ticket){
        if(!root.getConfig().getBool("turbo_coarse_lods",true)||context.vegetation()==TurboVegetation.Mode.REPLAY||context.templates()!=null)
            throw new SplitRequired("Exact feature replay or coarse setting requires child sections");
        int width=1<<key.detail(),spacing=width/64;
        long bx=(long)key.x()*width,bz=(long)key.z()*width;
        if(bx < -30_000_000L||bz < -30_000_000L||bx+width>30_000_000L||bz+width>30_000_000L)
            throw new SplitRequired("Coarse section crosses Minecraft bounds");
        int minX=(int)bx,minZ=(int)bz;
        return border(root,minX,minZ,width,true).thenCompose(inside->{
            if(!inside)throw new SplitRequired("Coarse section crosses the world border");
            queue.recordSources(key,0);persistent.recordSources(ticket,0);
            return checkCoarseSources(key,context,minX,minZ,width);
        }).thenCompose(ignored->queue.compute(key,()->identity(context))).thenCompose(identity->{
            CompletableFuture<TurboLodStore.Entry> stored=identity==null?CompletableFuture.completedFuture(null):io(DATABASE_READ,()->persistent.load(ticket,identity.current(),identity.compatibleV028(),identity.compatibleV028Alternate(),identity.compatibleV029()));
            return stored.thenCompose(cached->{
                if(cached!=null)return checkCoarseSources(key,context,minX,minZ,width).thenApply(ignored->{
                    current(context,key,ticket);metrics.sqliteHit();return cached.model().setTurboTransient(true);
                });
                return admitted(key,context,ticket,()->queue.compute(key,()->{
                    current(context,key,ticket);
                    var view=(BukkitWorldInterface)root.newInstance();
                    var lod=metrics.measure(SAMPLE,()->new HybridLodBuilder(compressionPreset).buildPredicted(view,position(key),context.maxY()-context.minY(),engine(context).sampleCoarse(minX,minZ,spacing)));
                    return metrics.measure(ENCODE,()->encode(key,lod,false));
                })).thenCompose(model->checkCoarseSources(key,context,minX,minZ,width).thenCompose(ignored->{
                    current(context,key,ticket);
                    var saved=identity==null?CompletableFuture.completedFuture(true):io(DATABASE_WRITE,()->persistent.save(ticket,new TurboLodStore.Entry(model,identity.current(),0)));
                    return saved.thenApply(ok->{
                        current(context,key,ticket);
                        if(!ok)throw new CancellationException("Coarse persistence changed during generation");
                        metrics.generated();dh.getGenerationTracker().ping();return model;
                    });
                }));
            });
        });
    }
    private CompletableFuture<Void> checkCoarseSources(Key key,Context context,int minX,int minZ,int width){
        int leafX=Math.floorDiv(minX,64),leafZ=Math.floorDiv(minZ,64),leaves=width/64;
        int chunkX=Math.floorDiv(minX,16),chunkZ=Math.floorDiv(minZ,16),chunks=width/16;
        return io(DATABASE_READ,()->dh.getLodRepository().lodExistsInAreaAsync(key.world(),leafX,leafZ,leafX+leaves-1,leafZ+leaves-1))
            .thenCompose(exists->{
                if(exists)throw new SplitRequired("Coarse section contains stored LOD data");
                return io(SOURCES,()->AsyncBatch.map(chunks*chunks,16,i->chunkState(context.world(),chunkX+i/chunks,chunkZ+i%chunks)));
            }).thenAccept(states->{
                requirePredictableCoarseSources(states);
                if(closed||worlds.get(key.world())!=context)throw new CancellationException("World changed");
            });
    }

    /** Split coarse requests so protected leaves cannot prevent their healthy siblings from loading. */
    static void requirePredictableCoarseSources(Iterable<ChunkGenerationState> states){
        for(var state:states){
            // DH retries a rejected parent unchanged. Only its split response descends to the leaves,
            // where requireSupported still refuses unknown/outdated data without loading or predicting it.
            if(!TurboChunkPolicy.canPredict(state))
                throw new SplitRequired("Coarse section contains completed or protected terrain; request child sections");
        }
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
