package oscuma.dhturbo.smoke;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import no.jckf.dhsupport.core.database.models.LodModel;
import no.jckf.dhsupport.core.enums.GenerationStep;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

/** Real server integration probe. Installed ONLY in the ephemeral CI test instance. */
public final class TurboSmokePlugin extends JavaPlugin implements Listener {
    private static final int SX=4096,SZ=4096, NX=-4096,NZ=4097;
    private final AtomicInteger unexpectedChunks=new AtomicInteger();
    private volatile boolean checkingSynthetic;
    private volatile UUID targetWorld;

    @Override public void onEnable(){
        // The client mode uses the same isolated probe JAR, not the distribution plugin.
        if(Boolean.getBoolean("oscuma.turbo.live")){
            enableLiveProbe();
            return;
        }
        // Refuse to operate anywhere except our explicitly designated disposable test world.
        if(!Boolean.getBoolean("oscuma.turbo.smoke")) {
            getLogger().severe("OSCUMA_TURBO_SMOKE_FAIL: missing test-only JVM flag");return;
        }
        getServer().getPluginManager().registerEvents(this,this);
        getServer().getGlobalRegionScheduler().runDelayed(this,task->{
            try {
                World world=getServer().getWorld("oscuma-turbo-smoke");
                World nether=getServer().getWorld("oscuma-turbo-smoke_nether");
                World end=getServer().getWorld("oscuma-turbo-smoke_the_end");
                if(world==null)throw new IllegalStateException("Disposable world is missing");
                var plugin=(DhSupportBukkitPlugin)getServer().getPluginManager().getPlugin("DHSupport");
                require(plugin!=null&&plugin.isEnabled(),"DHSupport is not enabled");
                DhSupport dh=Objects.requireNonNull(plugin.getDhSupport());
                UUID id=world.getUID();targetWorld=id;
                int minY=world.getMinHeight(),maxY=world.getMaxHeight();
                Path folder=world.getWorldFolder().toPath();
                require(dh.getWorldInterface(id)!=null,"World not registered");
                String benchmark=System.getProperty("oscuma.turbo.benchmark");
                if(benchmark==null)require(dh.getWorldInterface(id).getConfig().getBool("turbo_enabled",false),"Turbo disabled");
                getLogger().info("SMOKE_SERVER "+getServer().getVersion()+" / "+getServer().getMinecraftVersion());
                getServer().getAsyncScheduler().runNow(this,async->{
                    try {
                        if(benchmark!=null){
                            TurboBenchmarkSmoke.run(this,plugin,dh,world,benchmark);
                            if(Boolean.getBoolean("oscuma.turbo.dimensions")){
                                TurboBenchmarkSmoke.run(this,plugin,dh,nether,benchmark);
                                TurboBenchmarkSmoke.run(this,plugin,dh,end,benchmark);
                            }
                            String additional = System.getProperty("oscuma.turbo.extra_dimensions","");
                            if(!additional.isEmpty()){
                                for(String dimension : additional.split(",")){
                                    var key=org.bukkit.NamespacedKey.fromString(dimension);
                                    var target=getServer().getWorld(Objects.requireNonNull(key));
                                    TurboBenchmarkSmoke.run(this,plugin,dh,target,benchmark);
                                }
                            }
                        }else if(System.getProperty("oscuma.turbo.large_fingerprint")!=null)
                            TurboLargeFingerprintSmoke.run(this,dh,world,System.getProperty("oscuma.turbo.large_fingerprint"));
                        else if(System.getProperty("oscuma.turbo.fingerprint_baseline")!=null)
                            TurboFingerprintSmoke.run(this,dh,world,System.getProperty("oscuma.turbo.fingerprint_baseline"));
                        else if(System.getProperty("oscuma.turbo.mixed_equivalence")!=null)
                            TurboMixedEquivalenceSmoke.run(this,dh,world,System.getProperty("oscuma.turbo.mixed_equivalence"));
                        else if(Boolean.getBoolean("oscuma.turbo.prefetch"))
                            TurboPrefetchSmoke.run(this,plugin,dh,world);
                        else if(System.getProperty("oscuma.turbo.sqlite_phase")!=null)
                            TurboSqliteSmoke.run(this,dh,world,System.getProperty("oscuma.turbo.sqlite_phase"));
                        else if(System.getProperty("oscuma.turbo.cache_phase")!=null)
                            TurboCacheSmoke.run(this,dh,world,System.getProperty("oscuma.turbo.cache_phase"));
                        else if(Boolean.getBoolean("oscuma.turbo.pressure"))TurboPressureSmoke.run(this,dh,world);
                        else if(Boolean.getBoolean("oscuma.turbo.legacy"))runLegacyTest(world,id,dh,plugin,folder,minY,maxY);
                        else {
                            runTest(world,id,dh,plugin,folder,minY,maxY);
                            if(Boolean.getBoolean("oscuma.turbo.dimensions"))TurboDimensionSmoke.run(this,plugin,dh,nether,end);
                        }
                        getLogger().info("OSCUMA_TURBO_SMOKE_PASS");
                    } catch(Throwable e){getLogger().log(Level.SEVERE,"OSCUMA_TURBO_SMOKE_FAIL",e);}
                });
            } catch(Throwable e){getLogger().log(Level.SEVERE,"OSCUMA_TURBO_SMOKE_FAIL",e);}
        },40L);
    }

    private void enableLiveProbe(){
        String expected=System.getProperty("oscuma.turbo.live_world","");
        if(!"127.0.0.1".equals(getServer().getIp())||expected.isBlank()){
            getLogger().severe("SMOKE_LIVE_FAIL: live probe requires explicit disposable loopback world");
            return;
        }
        Objects.requireNonNull(getCommand("oscumaturbolive")).setExecutor((sender,command,label,args)->{
            if(!(sender instanceof org.bukkit.command.ConsoleCommandSender)||args.length!=2)return false;
            try{
                World world=getServer().getWorld(expected);
                var plugin=(DhSupportBukkitPlugin)getServer().getPluginManager().getPlugin("DHSupport");
                require(world!=null&&plugin!=null&&plugin.isEnabled(),"Disposable live world unavailable");
                DhSupport dh=plugin.getDhSupport();
                UUID id=world.getUID();
                require(world.getEnvironment()==World.Environment.NORMAL&&
                    dh.getWorldInterface(id).getConfig().getBool("turbo_enabled",false),"Incorrect live fixture world");
                if("isolate".equals(args[0])){
                    isolateLiveRequests(dh,world,args[1],false);
                    return true;
                }
                if("resume".equals(args[0])){
                    isolateLiveRequests(dh,world,args[1],true);
                    return true;
                }
                int x=Integer.parseInt(args[0]),z=Integer.parseInt(args[1]);
                if(Math.abs((long)x)>64||Math.abs((long)z)>64)return false;
                int top=world.getMaxHeight()-5;
                getServer().getAsyncScheduler().runNow(this,task->{
                    try{
                        // The client already received this distant leaf. Deliberate real generation is
                        // allowed ONLY here, in the disposable test server, to trigger production refresh.
                        require(!dh.getWorldInterface(id).getConfig().getBool("distant_generation_enabled",true),
                            "Ordinary request isolation must be established before placing the marker");
                        var initial=chunkStates(world,x,z);
                        require(initial.stream().anyMatch(s->s==ChunkGenerationState.PARTIAL||s==ChunkGenerationState.NOT_GENERATED),
                            "Live fixture is already fully generated");
                        pinGenerated(world,x*4,z*4);
                        var marked=new CompletableFuture<Void>();
                        getServer().getRegionScheduler().execute(this,world,x*4,z*4,()->{
                            try{
                                world.getBlockAt(x*64,top,z*64).setType(Material.DIAMOND_BLOCK,false);
                                dh.touchLod(id,x*64,z*64,"live-client marker");
                                marked.complete(null);
                            }catch(Throwable failure){marked.completeExceptionally(failure);}
                        });
                        await(marked);
                        getLogger().info("SMOKE_LIVE_MARKER level="+dh.getWorldInterface(id).getLevelKey()+" x="+x+" z="+z);
                        // Use the actual production refresh pipeline; no direct probe packets.
                        drainRefresh(dh,id,x,z);
                        getLogger().info("SMOKE_LIVE_REFRESH_DRAINED x="+x+" z="+z);
                    }catch(Throwable failure){getLogger().log(Level.SEVERE,"SMOKE_LIVE_FAIL",failure);}
                });
                return true;
            }catch(Throwable failure){
                getLogger().log(Level.SEVERE,"SMOKE_LIVE_FAIL",failure);return false;
            }
        });
    }

    /**
     * Keep the real-time protocol enabled, but negotiate no generation/sync during the
     * marker experiment. The unmodified client otherwise may have an independent normal
     * request in flight for exactly the same section; such a response cannot prove a push.
     * This uses the ordinary session configuration and request guards, in the test JAR only.
     */
    private void isolateLiveRequests(DhSupport dh,World world,String name,boolean resume){
        var player=getServer().getPlayerExact(name);
        require(player!=null,"Disposable client is not connected");
        UUID id=world.getUID(),playerId=player.getUniqueId();
        player.getScheduler().run(this,task->{
            try{
                require(player.getWorld().getUID().equals(id),"Live probe player left the test world");
                var cfg=dh.getPlayerConfiguration(playerId,id);
                require(cfg!=null&&cfg.getBool("real_time_updates_enabled",false),
                    "Real-time updates were not negotiated");
                var worldCfg=dh.getWorldInterface(id).getConfig();
                // The testbed begins with generation/sync enabled. Only this disposable world
                // is changed, and no reload is performed (it would discard the served LOD history).
                worldCfg.set("distant_generation_enabled",resume);
                worldCfg.set("login_data_sync_enabled",resume);
                cfg.set("distant_generation_enabled",resume);
                cfg.set("login_data_sync_enabled",resume);
                var message=new no.jckf.dhsupport.core.message.plugin.RemotePlayerConfigMessage();
                message.fromConfiguration(cfg);
                message.setGeneratorPlan(resume?no.jckf.dhsupport.core.enums.GeneratorPlan.SURFACE_ONLY:
                    no.jckf.dhsupport.core.enums.GeneratorPlan.DISABLED);
                dh.getPluginMessageHandler().sendPluginMessage(playerId,message);
                if(resume){
                    getLogger().info("SMOKE_LIVE_RESUMED player="+name);
                    return;
                }
                getServer().getAsyncScheduler().runNow(this,ignored->{
                    try{
                        int stable=0;
                        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
                        while(System.nanoTime()<deadline){
                            var current=dh.getPlayerConfiguration(playerId,id);
                            require(current!=null,"Client disconnected during isolation");
                            if(current.getInt("active-requests",0)==0&&current.getInt("active-sync-requests",0)==0){
                                if(++stable>=5){
                                    getLogger().info("SMOKE_LIVE_ISOLATED player="+name+" requests=0 sync=0 realtime=true");
                                    return;
                                }
                            }else stable=0;
                            Thread.sleep(200);
                        }
                        throw new IllegalStateException("Ordinary request queues did not drain");
                    }catch(Throwable failure){getLogger().log(Level.SEVERE,"SMOKE_LIVE_FAIL",failure);}
                });
            }catch(Throwable failure){getLogger().log(Level.SEVERE,"SMOKE_LIVE_FAIL",failure);}
        },null);
    }

    @EventHandler public void onChunk(ChunkLoadEvent event){
        if(!checkingSynthetic||!event.isNewChunk()||!event.getWorld().getUID().equals(targetWorld))return;
        int sx=Math.floorDiv(event.getChunk().getX(),4),sz=Math.floorDiv(event.getChunk().getZ(),4);
        if((sx==SX&&sz==SZ)||(sx==NX&&sz==NZ))unexpectedChunks.incrementAndGet();
    }

    private void runTest(World world,UUID id,DhSupport dh,DhSupportBukkitPlugin plugin,Path folder,int minY,int maxY) throws Exception {
        int height=maxY-minY;
        checkingSynthetic=true;
        state(world,SX,SZ,ChunkGenerationState.NOT_GENERATED);
        state(world,NX,NZ,ChunkGenerationState.NOT_GENERATED);
        assertRegionAbsent(folder,SX,SZ);assertRegionAbsent(folder,NX,NZ);
        long begin=System.nanoTime();
        LodModel positive=await(dh.getLod(id,position(SX,SZ)));
        double coldMs=ms(begin);
        Decoded first=decode(plugin,positive,height,true);
        require(all(first.steps(),GenerationStep.SURFACE.value),"Expected synthetic SURFACE steps");
        require(first.mappings().stream().anyMatch(m->m.contains("_DH-BSW_minecraft:air")),"Air mapping missing");
        require(first.mappings().size()>1,"No terrain materials");
        long secondStart=System.nanoTime();
        LodModel negative=await(dh.getLod(id,position(NX,NZ)));
        Decoded second=decode(plugin,negative,height,true);
        require(all(second.steps(),GenerationStep.SURFACE.value),"Negative tile not synthetic");
        double secondMs=ms(secondStart);
        long warmStart=System.nanoTime();
        LodModel warm=await(dh.getLod(id,position(SX,SZ)));
        require(Arrays.equals(positive.getData(),warm.getData()),"Cache changed a tile");
        double warmMs=ms(warmStart);
        state(world,SX,SZ,ChunkGenerationState.NOT_GENERATED);
        state(world,NX,NZ,ChunkGenerationState.NOT_GENERATED);
        require(unexpectedChunks.get()==0,"A synthetic request generated real chunks");
        assertRegionAbsent(folder,SX,SZ);assertRegionAbsent(folder,NX,NZ);
        require(!await(dh.getLodRepository().lodExistsAsync(id,SX,SZ)),"Synthetic prediction entered authoritative lods");
        require(!await(dh.getLodRepository().lodExistsAsync(id,NX,NZ)),"Synthetic prediction entered authoritative lods");
        checkingSynthetic=false;
        getLogger().info(String.format(Locale.ROOT,
                "SMOKE_SYNTHETIC sections=2 columns=8192 chunks_unchanged=32 new_chunk_events=0 mca_files=0 first_ms=%.2f next_ms=%.2f cache_ms=%.2f bytes=%d",
                coldMs,secondMs,warmMs,positive.getData().length+negative.getData().length));

        concurrentSynthetic(world,id,dh,plugin,folder,height);
        var stats=dh.getTurboVegetationStats(id);
        getLogger().info("SMOKE_VEGETATION replay_tiles="+stats.replayTiles()+" fallback_tiles="+stats.fallbackTiles()+" approximate_tiles="+stats.approximateTiles()+" native_tree_columns="+stats.nativeTreeColumns()+" native_plant_columns="+stats.nativePlantColumns());
        require(stats.replayTiles()+stats.fallbackTiles()+stats.approximateTiles()>=10,"Vegetation not used for cold sections");
        if("replay".equalsIgnoreCase(dh.getWorldInterface(id).getConfig().getString("turbo_vegetation","approximate"))){
            require(stats.replayTiles()>=10,"Not all cold sections used native vegetation replay");
            require(stats.fallbackTiles()==0&&stats.approximateTiles()==0,"Native vegetation replay silently fell back");
            require(stats.nativeTreeColumns()>0,"No actual replayed tree columns");
            require(stats.nativePlantColumns()>0,"No actual replayed plant columns");
        }

        if(dh.getWorldInterface(id).getConfig().getBool("turbo_structures",false))testStructures(world,id,dh,plugin,folder,height);
        else if(!"replay".equalsIgnoreCase(dh.getWorldInterface(id).getConfig().getString("turbo_vegetation","approximate")))
            testCoarse(world,id,dh,plugin,folder,height);

        // Deliberate real generation AFTER proving the synthetic phase caused zero generation.
        long realStart=System.nanoTime();
        // A plugin ticket is an entity-ticking ticket. Its two-chunk FULL halo can finish
        // asynchronously, independently of Turbo. Deliberately finish the 3x3 intersection
        // of that halo with the corner of this section before recording the no-generation baseline.
        prepareMixedFixture(world,SX,SZ);
        if(!dh.getWorldInterface(id).getConfig().getBool("turbo_structures",false)&&
            !"replay".equalsIgnoreCase(dh.getWorldInterface(id).getConfig().getString("turbo_vegetation","approximate"))){
            dh.touchLod(id,SX*64,SZ*64,"smoke invalidate ancestors");
            for(int detail=7;detail<=8;detail++){
                int scale=1<<(detail-6);
                try{
                    awaitLod(dh,id,position(detail,Math.floorDiv(SX,scale),Math.floorDiv(SZ,scale)));
                    throw new IllegalStateException("Coarse prediction overwrote completed terrain");
                }catch(ExecutionException expected){
                    Throwable cause=expected.getCause();
                    while(cause instanceof CompletionException&&cause.getCause()!=null)cause=cause.getCause();
                    require(cause instanceof oscuma.dhturbo.TurboSectionService.SplitRequired,"Wrong coarse fallback "+cause);
                }
            }
            getLogger().info("SMOKE_COARSE_SPLIT completed_chunk=true");
        }
        // Set a uniquely identifiable marker on the region owner, then invalidate the previously cached approximation.
        var marked=new CompletableFuture<Void>();
        getServer().getRegionScheduler().execute(this,world,SX*4,SZ*4,()->{
            try {
                world.getBlockAt(SX*64,maxY-5,SZ*64).setType(Material.DIAMOND_BLOCK,false);
                dh.touchLod(id,SX*64,SZ*64,"smoke test real terrain");
                marked.complete(null);
            } catch(Throwable e){marked.completeExceptionally(e);}
        });
        await(marked);
        // A full chunk request starts neighbouring generation/status IO asynchronously.
        // Establish a stable classification before taking the no-generation baseline.
        var beforeMixed=stableChunkStates(world,SX,SZ);
        long partial=beforeMixed.stream().filter(s->s==ChunkGenerationState.PARTIAL).count();
        long generated=beforeMixed.stream().filter(s->s==ChunkGenerationState.GENERATED).count();
        require(generated==9&&partial>0,"Expected the deliberately completed 3x3 and incomplete neighbours: "+beforeMixed);
        require(beforeMixed.stream().noneMatch(s->s==ChunkGenerationState.OUTDATED),"Unexpected outdated test chunk");
        unexpectedChunks.set(0);checkingSynthetic=true;
        var mixed=decode(plugin,awaitLod(dh,id,position(SX,SZ)),height,false);
        checkingSynthetic=false;
        require(mixed.mappings().stream().anyMatch(m->m.contains("_DH-BSW_minecraft:diamond_block")),"Mixed section lost real marker");
        var afterMixed=stableChunkStates(world,SX,SZ);
        var actualSteps=new ArrayList<Integer>(16);
        for(int cx=0;cx<4;cx++)for(int cz=0;cz<4;cz++){
            int step=Byte.toUnsignedInt(mixed.steps()[(cx*16)*64+cz*16]);
            actualSteps.add(step);
            for(int x=cx*16;x<cx*16+16;x++)for(int z=cz*16;z<cz*16+16;z++)
                require(Byte.toUnsignedInt(mixed.steps()[x*64+z])==step,"Inconsistent step inside a single chunk");
        }
        getLogger().info("SMOKE_MIXED_SOURCES before="+beforeMixed+" steps="+actualSteps+" after="+afterMixed);
        for(int i=0;i<16;i++){
            boolean wasReal=beforeMixed.get(i)==ChunkGenerationState.GENERATED;
            boolean isReal=afterMixed.get(i)==ChunkGenerationState.GENERATED;
            require(wasReal==isReal,"Chunk classification changed during no-generation probe at index "+i);
            require(isReal||afterMixed.get(i)==ChunkGenerationState.PARTIAL||afterMixed.get(i)==ChunkGenerationState.NOT_GENERATED,
                "Unsupported status after mixed probe: "+afterMixed.get(i));
            int expected=(isReal?GenerationStep.LIGHT:GenerationStep.SURFACE).value;
            require(actualSteps.get(i)==expected,"Incorrect mixed section generation step at index "+i+
                ": expected "+expected+" got "+actualSteps.get(i));
        }
        require(unexpectedChunks.get()==0,"Mixed LOD caused a real chunk load");
        require(!await(dh.getLodRepository().lodExistsAsync(id,SX,SZ)),"Mixed prediction entered authoritative lods");
        getLogger().info("SMOKE_MIXED generated="+generated+" partial="+partial+" predictions="+(16-generated)+" new_chunk_events=0");
        // Deliberately complete the remaining chunks; pin them so status checks cannot race an unload/save gap.
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)if(x!=0||z!=0)
            pinGenerated(world,SX*4+x,SZ*4+z);
        state(world,SX,SZ,ChunkGenerationState.GENERATED);
        dh.touchLod(id,SX*64,SZ*64,"smoke mixed-to-real replacement");
        double realGenerationMs=ms(realStart);
        long lodStart=System.nanoTime();
        LodModel real=awaitLod(dh,id,position(SX,SZ));
        double realLodMs=ms(lodStart);
        Decoded actual=decode(plugin,real,height,false);
        require(all(actual.steps(),GenerationStep.LIGHT.value),"Real chunk steps not LIGHT");
        require(actual.mappings().stream().anyMatch(m->m.contains("_DH-BSW_minecraft:diamond_block")),"Real marker missing; stale synthetic LOD");
        require(!Arrays.equals(positive.getData(),real.getData()),"Real terrain failed to replace synthetic data");
        require(await(dh.getLodRepository().lodExistsAsync(id,SX,SZ)),"Fully real section was not saved in lods");
        var storedReal=await(dh.getLodRepository().loadLodAsync(id,SX,SZ));
        require(storedReal!=null&&Arrays.equals(real.getData(),storedReal.getData()),"Saved real section has different bytes");
        state(world,NX,NZ,ChunkGenerationState.NOT_GENERATED);
        assertRegionAbsent(folder,NX,NZ);
        getLogger().info(String.format(Locale.ROOT,"SMOKE_REAL generation_ms=%.2f lod_ms=%.2f real_chunks=16 replacement=true authoritative_persisted=true",realGenerationMs,realLodMs));
    }

    /** A failed/mixed refresh cannot erase historical rows, and a complete refresh atomically replaces one. */
    private void runLegacyTest(World world,UUID id,DhSupport dh,DhSupportBukkitPlugin plugin,Path folder,int minY,int maxY)throws Exception{
        int height=maxY-minY;
        state(world,SX,SZ,ChunkGenerationState.NOT_GENERATED);assertRegionAbsent(folder,SX,SZ);
        var old=await(dh.getLod(id,position(SX,SZ)));
        require(await(dh.getLodRepository().saveLodAsync(id,SX,SZ,old.getData(),old.getBeacons(),LodModel.VERSION))!=null,
            "Could not insert disposable historical fixture");
        prepareMixedFixture(world,SX,SZ);
        var marker=new CompletableFuture<Void>();
        getServer().getRegionScheduler().execute(this,world,SX*4,SZ*4,()->{
            try{
                world.getBlockAt(SX*64,maxY-5,SZ*64).setType(Material.DIAMOND_BLOCK,false);
                dh.touchLod(id,SX*64,SZ*64,"legacy mixed marker");
                marker.complete(null);
            }catch(Throwable failure){marker.completeExceptionally(failure);}
        });
        await(marker);
        var before=stableChunkStates(world,SX,SZ);
        require(before.getFirst()==ChunkGenerationState.GENERATED&&
            before.stream().filter(s->s==ChunkGenerationState.GENERATED).count()==9&&
            before.stream().anyMatch(s->s==ChunkGenerationState.PARTIAL),"Expected a mixed legacy fixture: "+before);
        long sampled=dh.getTurboVegetationStats(id).approximateTiles();
        drainRefresh(dh,id,SX,SZ);
        var retained=await(dh.getLodRepository().loadLodAsync(id,SX,SZ));
        require(retained!=null&&Arrays.equals(old.getData(),retained.getData()),"Mixed refresh erased/replaced historical row");
        require(dh.getTurboVegetationStats(id).approximateTiles()>sampled,"Mixed refresh never built a candidate");
        var after=stableChunkStates(world,SX,SZ);
        for(int i=0;i<16;i++)require((before.get(i)==ChunkGenerationState.GENERATED)==(after.get(i)==ChunkGenerationState.GENERATED),
            "Legacy refresh completed a partial chunk");
        getLogger().info("SMOKE_LEGACY_RETAINED mixed=true unchanged_bytes=true");
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)if(x!=0||z!=0)pinGenerated(world,SX*4+x,SZ*4+z);
        state(world,SX,SZ,ChunkGenerationState.GENERATED);
        dh.touchLod(id,SX*64,SZ*64,"legacy complete replacement");
        drainRefresh(dh,id,SX,SZ);
        var refreshed=await(dh.getLodRepository().loadLodAsync(id,SX,SZ));
        require(refreshed!=null&&!Arrays.equals(old.getData(),refreshed.getData()),"Complete legacy refresh did not replace old bytes");
        var decoded=decode(plugin,refreshed,height,false);
        require(all(decoded.steps(),GenerationStep.LIGHT.value),"Legacy refresh persisted non-real columns");
        require(decoded.mappings().stream().anyMatch(m->m.contains("_DH-BSW_minecraft:diamond_block")),"Legacy refresh lost real marker");
        getLogger().info("SMOKE_LEGACY_REPLACED fully_real=true marker=true");
    }

    private void drainRefresh(DhSupport dh,UUID id,int x,int z)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(90);
        require(dh.isLodRefreshPending(id,x,z),"Expected a pending refresh");
        while(dh.isLodRefreshPending(id,x,z)&&System.nanoTime()<deadline){
            var tick=new CompletableFuture<Void>();
            getServer().getGlobalRegionScheduler().execute(this,()->{
                try{dh.updateTouchedLods();tick.complete(null);}
                catch(Throwable failure){tick.completeExceptionally(failure);}
            });
            await(tick);Thread.sleep(100);
        }
        require(!dh.isLodRefreshPending(id,x,z),"Historical refresh did not drain");
    }

    private void testCoarse(World world,UUID id,DhSupport dh,DhSupportBukkitPlugin plugin,Path folder,int height)throws Exception{
        for(int detail=7;detail<=8;detail++){
            int scale=1<<(detail-6),sx=Math.floorDiv(SX,scale),sz=Math.floorDiv(SZ,scale);
            for(int x=0;x<scale;x++)for(int z=0;z<scale;z++){
                state(world,sx*scale+x,sz*scale+z,ChunkGenerationState.NOT_GENERATED);
                assertRegionAbsent(folder,sx*scale+x,sz*scale+z);
            }
            var pos=position(detail,sx,sz);
            var model=await(dh.getLod(id,pos));
            require(model.getDetailLevel()==detail,"Wrong coarse metadata");
            require(all(decode(plugin,model,height,true).steps(),GenerationStep.SURFACE.value),"Coarse data must be synthetic");
            require(Arrays.equals(model.getData(),await(dh.getLod(id,pos)).getData()),"Coarse memory cache mismatch");
            for(int x=0;x<scale;x++)for(int z=0;z<scale;z++){
                state(world,sx*scale+x,sz*scale+z,ChunkGenerationState.NOT_GENERATED);
                assertRegionAbsent(folder,sx*scale+x,sz*scale+z);
                require(!await(dh.getLodRepository().lodExistsAsync(id,sx*scale+x,sz*scale+z)),"Coarse prediction entered authoritative lods");
            }
            getLogger().info("SMOKE_COARSE detail="+detail+" width="+(64*scale)+" columns=4096");
        }
        // The legacy lods table has no detail key. A historical leaf inside a coarse footprint must force
        // subdivision even when its real region files are absent. This fixture is test-only.
        int fx=SX+64,fz=SZ+64;
        var fixture=await(dh.getLod(id,position(fx,fz)));
        require(await(dh.getLodRepository().saveLodAsync(id,fx,fz,fixture.getData(),fixture.getBeacons(),LodModel.VERSION))!=null,"Could not write disposable legacy fixture");
        try{
            for(int detail=7;detail<=8;detail++){
                int scale=1<<(detail-6);
                try{
                    awaitLod(dh,id,position(detail,Math.floorDiv(fx,scale),Math.floorDiv(fz,scale)));
                    throw new IllegalStateException("Coarse request ignored legacy database row");
                }catch(ExecutionException expected){
                    Throwable cause=expected.getCause();
                    while(cause instanceof CompletionException&&cause.getCause()!=null)cause=cause.getCause();
                    require(cause instanceof oscuma.dhturbo.TurboSectionService.SplitRequired,"Wrong database fallback "+cause);
                }
            }
        }finally{require(await(dh.getLodRepository().deleteLodAsync(id,fx,fz)),"Could not remove disposable legacy fixture");}
        state(world,fx,fz,ChunkGenerationState.NOT_GENERATED);assertRegionAbsent(folder,fx,fz);
        getLogger().info("SMOKE_COARSE_SPLIT legacy_database=true");
    }

    private void concurrentSynthetic(World world,UUID id,DhSupport dh,DhSupportBukkitPlugin plugin,Path folder,int height)throws Exception{
        final int count=8,parallel=2;
        final int baseX=4352,baseZ=-4352;
        for(int i=0;i<count;i++){
            state(world,baseX+i*8,baseZ,ChunkGenerationState.NOT_GENERATED);
            assertRegionAbsent(folder,baseX+i*8,baseZ);
        }
        var samples=new ArrayList<Double>();
        long totalBytes=0,workNanos=0;
        int treeMaterials=0,plantMaterials=0;
        for(int batch=0;batch<count;batch+=parallel){
            int offset=batch;
            var futures=new ArrayList<CompletableFuture<LodModel>>();
            long start=System.nanoTime();
            for(int j=0;j<parallel;j++){
                long submitted=System.nanoTime();
                var f=dh.getLod(id,position(baseX+(offset+j)*8,baseZ));
                futures.add(f.thenApply(model->{synchronized(samples){samples.add(ms(submitted));}return model;}));
            }
            await(CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)));
            workNanos+=System.nanoTime()-start;
            for(var future:futures){
                var model=future.join();
                Decoded tile=decode(plugin,model,height,true);
                require(all(tile.steps(),GenerationStep.SURFACE.value),"Concurrent tile not synthetic");
                for(String m:tile.mappings()){
                    if(m.contains("_leaves")||m.contains("_log")||m.contains("mushroom_stem"))treeMaterials++;
                    if(m.contains("short_grass")||m.contains("fern")||m.contains("dead_bush")||m.contains("dandelion")||m.contains("poppy"))plantMaterials++;
                }
                totalBytes+=model.getData().length;
            }
        }
        for(int i=0;i<count;i++){
            state(world,baseX+i*8,baseZ,ChunkGenerationState.NOT_GENERATED);
            assertRegionAbsent(folder,baseX+i*8,baseZ);
            require(!await(dh.getLodRepository().lodExistsAsync(id,baseX+i*8,baseZ)),"Concurrent prediction entered authoritative lods");
        }
        require(treeMaterials+plantMaterials>0,"No vegetation materials across eight cold sections");
        getLogger().info("SMOKE_VEGETATION_MATERIALS trees="+treeMaterials+" plants="+plantMaterials);
        samples.sort(Double::compare);
        getLogger().info(String.format(Locale.ROOT,"SMOKE_CONCURRENT sections=%d concurrency=%d columns=%d chunks_unchanged=%d elapsed_ms=%.2f sections_per_s=%.2f p50_ms=%.2f p95_ms=%.2f bytes=%d",
            count,parallel,count*4096,count*16,workNanos/1e6,count/(workNanos/1e9),samples.get((int)Math.ceil(.5*count)-1),samples.get((int)Math.ceil(.95*count)-1),totalBytes));
        // Paired comparison on the same first two coordinates, with the same section concurrency.
        // Intentional real generation occurs only in the disposable CI world, after no-write checks.
        var loads=new ArrayList<CompletableFuture<org.bukkit.Chunk>>();
        long baseline=System.nanoTime();
        for(int i=0;i<parallel;i++)for(int x=0;x<4;x++)for(int z=0;z<4;z++)
            loads.add(world.getChunkAtAsync((baseX+i*8)*4+x,baseZ*4+z,true));
        await(CompletableFuture.allOf(loads.toArray(CompletableFuture[]::new)));
        for(var f:loads)require(f.join()!=null,"Paired baseline chunk missing");
        double gen=ms(baseline);
        for(int i=0;i<parallel;i++){
            state(world,baseX+i*8,baseZ,ChunkGenerationState.GENERATED);
            dh.touchLod(id,(baseX+i*8)*64,baseZ*64,"smoke paired baseline");
        }
        long buildStart=System.nanoTime();
        var realFutures=new ArrayList<CompletableFuture<LodModel>>();
        for(int i=0;i<parallel;i++)realFutures.add(dh.getLod(id,position(baseX+i*8,baseZ)));
        await(CompletableFuture.allOf(realFutures.toArray(CompletableFuture[]::new)));
        double realMs=ms(buildStart);
        for(var f:realFutures)require(all(decode(plugin,f.join(),height,false).steps(),GenerationStep.LIGHT.value),"Paired baseline did not become real");
        for(int i=parallel;i<count;i++){
            state(world,baseX+i*8,baseZ,ChunkGenerationState.NOT_GENERATED);
            assertRegionAbsent(folder,baseX+i*8,baseZ);
        }
        getLogger().info(String.format(Locale.ROOT,"SMOKE_PAIRED sections=%d concurrency=%d generation_ms=%.2f real_lod_ms=%.2f total_ms=%.2f",parallel,parallel,gen,realMs,gen+realMs));
    }

    private void testStructures(World world,UUID id,DhSupport dh,DhSupportBukkitPlugin plugin,Path folder,int height)throws Exception{
        // Fixed regression fixtures in the disposable world (seed 9172317), verified on Folia 26.3.
        // Checking the actual section containing the pieces matters: discovering a start in
        // the search margin does not mean that any of its blocks intersects the requested LOD.
        record Probe(int x,int z,String type){}
        var candidates=List.of(new Probe(4728,4632,"minecraft:village_plains"),
                               new Probe(4777,4616,"minecraft:ocean_ruin_warm"));
        for(var probe:candidates){
            int x=probe.x(),z=probe.z();
            state(world,x,z,ChunkGenerationState.NOT_GENERATED);assertRegionAbsent(folder,x,z);
            var beforeStats=dh.getTurboStructureStats(id);
            var m=await(dh.getLod(id,position(x,z)));
            var decoded=decode(plugin,m,height,true);
            require(all(decoded.steps(),GenerationStep.SURFACE.value),"Structure tile not synthetic");
            var afterStats=dh.getTurboStructureStats(id);
            require(afterStats.paintedColumns()>beforeStats.paintedColumns(),"No structure overlay at "+x+","+z);
            require(afterStats.renderedTypes().contains(probe.type()),"Missing structure fixture "+probe.type());
            require(afterStats.failures()==0,"Structure replay failed at "+x+","+z);
            if(probe.type().equals("minecraft:village_plains"))
                require(afterStats.adaptedColumns()>beforeStats.adaptedColumns(),"Village did not adapt terrain");
            state(world,x,z,ChunkGenerationState.NOT_GENERATED);assertRegionAbsent(folder,x,z);
            require(!await(dh.getLodRepository().lodExistsAsync(id,x,z)),"Structure prediction entered authoritative lods");
            getLogger().info("SMOKE_STRUCTURE_FOUND section="+x+","+z+" type="+probe.type()+" painted_delta="+(afterStats.paintedColumns()-beforeStats.paintedColumns()));

            // Force fresh LOD assembly for both regression fixtures; the structure geometry
            // remains cached, as it does when neighbouring requests revisit the same structure.
            dh.touchLod(id,x*64,z*64,"synthetic structure repeat test");
            var repeated=decode(plugin,await(dh.getLod(id,position(x,z))),height,true);
            require(Arrays.equals(decoded.raw(),repeated.raw())&&decoded.mappings().equals(repeated.mappings())
                    &&Arrays.equals(decoded.steps(),repeated.steps()),"Structure tile changed on repeat assembly: "+probe.type());
            state(world,x,z,ChunkGenerationState.NOT_GENERATED);assertRegionAbsent(folder,x,z);
            require(!await(dh.getLodRepository().lodExistsAsync(id,x,z)),"Repeated structure prediction entered authoritative lods");
            getLogger().info("SMOKE_STRUCTURE_REPEAT type="+probe.type()+" deterministic_assembly=true");
        }
        var stats=dh.getTurboStructureStats(id);
        getLogger().info("SMOKE_STRUCTURES tiles="+stats.tilesWithStructures()+" columns="+stats.paintedColumns()+" failures="+stats.failures()+" adapted_columns="+stats.adaptedColumns()+" types="+new TreeSet<>(stats.renderedTypes())+" fixtures="+candidates.size());
        require(stats.paintedColumns()>0,"No structure overlay observed");
        require(stats.renderedTypes().contains("minecraft:village_plains")&&stats.adaptedColumns()>0,"Terrain-adapting village not reproduced");
        require(stats.renderedTypes().contains("minecraft:ocean_ruin_warm"),"Warm ocean ruin not reproduced");
        require(stats.failures()==0,"Structure replay reported failures");
    }

    private record Decoded(byte[] steps,List<String> mappings,byte[] raw){}
    private static Decoded decode(DhSupportBukkitPlugin plugin,LodModel model,int height,boolean strict) throws Exception {
        try(var in=new DataInputStream(new ByteArrayInputStream(model.getData()))){
            long pos=in.readLong();require((pos&255)==model.getDetailLevel(),"Wrong section detail");
            require(((int)(pos>>8)<<4>>4)==model.getX(),"Wrong section X");
            require(((int)(pos>>36)<<4>>4)==model.getZ(),"Wrong section Z");
            in.readInt();
            byte[] raw=unpack(plugin,block(in));
            for(int i=0;i<4;i++)require(in.readInt()==0,"Unexpected adjacent data");
            byte[] steps=unpack(plugin,block(in));
            require(steps.length==4096,"Wrong generation step count");
            require(unpack(plugin,block(in)).length==4096,"Wrong compression type count");
            List<String> mappings=new ArrayList<>();
            try(var ids=new DataInputStream(new ByteArrayInputStream(unpack(plugin,block(in))))){
                int n=ids.readInt();require(n>0&&n<1_000_000,"Invalid mapping count");
                for(int i=0;i<n;i++){
                    int len=ids.readUnsignedShort();byte[] bytes=ids.readNBytes(len);
                    require(bytes.length==len,"Truncated mapping");
                    String value=new String(bytes,StandardCharsets.UTF_8);
                    require(value.contains("_DH-BSW_"),"Invalid mapping");mappings.add(value);
                }
                require(ids.read()==-1,"Extra mapping bytes");
            }
            require(in.readUnsignedByte()==1,"Unexpected format");
            in.readUnsignedByte();in.readBoolean();in.readBoolean();in.readBoolean();in.readLong();in.readLong();
            require(in.read()==-1,"Extra packet bytes");
            try(var points=new DataInputStream(new ByteArrayInputStream(raw))){
                for(int i=0;i<4096;i++){
                    int n=points.readUnsignedShort();
                    if(strict)require(n>0,"Empty synthetic column");
                    int previous=height;
                    for(int j=0;j<n;j++){
                        long p=points.readLong();
                        long mapping=p&0xffffffffL;
                        int span=(int)((p>>>32)&4095),y=(int)((p>>>44)&4095);
                        require(mapping<mappings.size(),"Invalid mapping ID");
                        require(span>0&&y+span<=height,"Invalid vertical run");
                        if(strict)require(y+span==previous,"Synthetic gap or overlap");
                        previous=y;
                    }
                    if(strict)require(previous==0,"Synthetic column does not reach minY");
                }
                require(points.read()==-1,"Extra column data");
            }
            return new Decoded(steps,List.copyOf(mappings),raw);
        }
    }
    private static byte[] block(DataInputStream in)throws IOException{
        int n=in.readInt();require(n>0&&n<=32*1024*1024,"Invalid compressed length");
        byte[] bytes=in.readNBytes(n);require(bytes.length==n,"Truncated XZ block");return bytes;
    }
    private static byte[] unpack(DhSupportBukkitPlugin plugin,byte[] bytes)throws Exception{
        // Use the actual shaded XZ implementation shipped in the production candidate.
        Class<?> xz=Class.forName("no.jckf.dhsupport.xz.XZInputStream",true,plugin.getClass().getClassLoader());
        try(InputStream stream=(InputStream)xz.getConstructor(InputStream.class).newInstance(new ByteArrayInputStream(bytes))){
            return stream.readAllBytes();
        }
    }
    private void prepareMixedFixture(World world,int sx,int sz)throws Exception{
        int cx=sx*4,cz=sz*4;
        pinGenerated(world,cx,cz);
        // Explicitly finish only the expected ticket halo. Do not add tickets to those neighbours:
        // doing so would extend the halo and destroy the partial-state fixture.
        for(int dx=0;dx<3;dx++)for(int dz=0;dz<3;dz++)
            if(dx!=0||dz!=0)require(await(world.getChunkAtAsync(cx+dx,cz+dz,true))!=null,"Missing deliberate halo chunk");
        var stable=stableChunkStates(world,sx,sz);
        for(int dx=0;dx<4;dx++)for(int dz=0;dz<4;dz++){
            var status=stable.get(dx*4+dz);
            if(dx<3&&dz<3)require(status==ChunkGenerationState.GENERATED,"Deliberate ticket halo did not finish: "+stable);
            else require(status==ChunkGenerationState.PARTIAL||status==ChunkGenerationState.NOT_GENERATED,
                "Incomplete fixture unexpectedly completed before Turbo: "+stable);
        }
        getLogger().info("SMOKE_MIXED_FIXTURE explicit_full=9 incomplete=7 states="+stable);
    }

    private void pinGenerated(World world,int cx,int cz)throws Exception{
        require(await(world.getChunkAtAsync(cx,cz,true))!=null,"Baseline chunk unavailable");
        var pinned=new CompletableFuture<Void>();
        getServer().getRegionScheduler().execute(this,world,cx,cz,()->{
            try { world.addPluginChunkTicket(cx,cz,this);pinned.complete(null); }
            catch(Throwable e){pinned.completeExceptionally(e);}
        });
        await(pinned);
    }
    private static List<ChunkGenerationState> chunkStates(World world,int sx,int sz)throws Exception{
        var futures=new ArrayList<CompletableFuture<ChunkGenerationState>>();
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)futures.add(world.getChunkGenerationStateAsync(sx*4+x,sz*4+z));
        await(CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)));
        return futures.stream().map(CompletableFuture::join).toList();
    }
    private static List<ChunkGenerationState> stableChunkStates(World world,int sx,int sz)throws Exception{
        var last=chunkStates(world,sx,sz);
        int same=0;
        for(int attempt=0;attempt<24;attempt++){
            Thread.sleep(125);
            var next=chunkStates(world,sx,sz);
            if(next.equals(last)){if(++same>=3)return next;}
            else same=0;
            last=next;
        }
        throw new IllegalStateException("Chunk states never stabilized: "+last);
    }
    static void state(World world,int sx,int sz,ChunkGenerationState expected)throws Exception{
        for(var value:chunkStates(world,sx,sz))require(value==expected,"Chunk status changed: "+value+" expected "+expected);
    }
    private static void assertRegionAbsent(Path folder,int sx,int sz)throws IOException{
        String file="r."+Math.floorDiv(sx*4,32)+"."+Math.floorDiv(sz*4,32)+".mca";
        try(var paths=Files.walk(folder)){
            require(paths.noneMatch(p->p.getFileName().toString().equals(file)&&p.getParent().getFileName().toString().equals("region")),"Unexpected region file "+file);
        }
    }
    static SectionPosition position(int x,int z){return position(6,x,z);}
    private static SectionPosition position(int detail,int x,int z){var p=new SectionPosition();p.setDetailLevel(detail);p.setX(x);p.setZ(z);return p;}
    private static boolean all(byte[] data,int value){for(byte b:data)if(Byte.toUnsignedInt(b)!=value)return false;return true;}
    private static double ms(long start){return (System.nanoTime()-start)/1e6;}
    private static LodModel awaitLod(DhSupport dh,UUID id,SectionPosition position)throws Exception{
        // Invalidation is deliberately fail-closed. Mirror the client's bounded retry after an
        // asynchronous generation event, while retaining all state/marker/no-write assertions.
        for(int attempt=0;attempt<4;attempt++){
            try{return await(dh.getLod(id,position));}
            catch(ExecutionException failure){
                Throwable cause=failure.getCause();
                while(cause instanceof CompletionException&&cause.getCause()!=null)cause=cause.getCause();
                if(!(cause instanceof CancellationException)||attempt==3)throw failure;
            }catch(CancellationException failure){if(attempt==3)throw failure;}
            Thread.sleep(100);
        }
        throw new AssertionError("Unreachable LOD retry");
    }
    static <T>T await(CompletableFuture<T> f)throws Exception{return f.get(120,TimeUnit.SECONDS);}
    static void require(boolean ok,String message){if(!ok)throw new IllegalStateException(message);}

    static void verifyBenchmarkLod(DhSupportBukkitPlugin plugin,LodModel lod,int height,boolean turbo)throws Exception{
        require(lod!=null,"Missing benchmark LOD");
        var steps=decode(plugin,lod,height,turbo).steps();
        int expected=turbo?GenerationStep.SURFACE.value:GenerationStep.LIGHT.value;
        require(all(steps,expected),"Benchmark returned the wrong generation step");
    }
}
