package oscuma.dhturbo.smoke;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import no.jckf.dhsupport.core.database.models.LodModel;
import org.bukkit.World;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static oscuma.dhturbo.smoke.TurboSmokePlugin.*;

/** Real Folia test of background preparation through the normal durable service. */
final class TurboPrefetchSmoke {
    private static final int CENTER_X=640032,CENTER_Z=-639968;
    private TurboPrefetchSmoke(){}

    static void run(TurboSmokePlugin owner,DhSupportBukkitPlugin plugin,DhSupport dh,World world)throws Exception{
        require(Boolean.getBoolean("oscuma.turbo.smoke")&&world.getName().equals("oscuma-turbo-smoke")
                &&"127.0.0.1".equals(owner.getServer().getIp()),"Refusing a non-disposable prefetch world");
        var prefetch=plugin.getTurboPrefetcher();
        require(prefetch!=null,"Prefetcher was not installed");
        var id=world.getUID();
        var before=dh.getTurboLodStore().stats();
        var started=await(prefetch.start(id,world.getName(),CENTER_X,CENTER_Z,1,0));
        require(started.total()==3,"Minimal progressive plan must contain one section per detail");
        waitFor(()->!prefetch.status().running()&&prefetch.status().manualInFlight()==0,"Progressive prefetch did not finish");
        var done=prefetch.status();
        require(done.completed()==3&&done.skipped()==0&&done.failed()==0,"Progressive preparation failed: "+done);
        require(dh.getTurboLodStore().stats().writes()-before.writes()==3,"Preparation returned before durable writes");

        var first=new ArrayList<LodModel>();
        for(int detail=8;detail>=6;detail--){
            var position=at(detail,CENTER_X,CENTER_Z);
            LodModel model=await(dh.getLod(id,position));
            require(model.getDetailLevel()==detail,"Prepared request changed detail");
            first.add(model);
        }
        require(dh.getTurboLodStore().stats().writes()-before.writes()==3,"Reading prepared terrain regenerated it");
        absent(world,2500,-2500,8);
        require(!await(dh.getLodRepository().lodExistsAsync(id,10000,-10000)),"Prediction entered authoritative terrain");
        owner.getLogger().info("SMOKE_PREFETCH_PROGRESSIVE completed=3 details=8,7,6 durable=true synthetic_playable_chunks=0");

        // Discard the complete volatile service. The prepared data must still be reusable.
        await(dh.getScheduler().runOnMainThread(()->{dh.reloadTurbo();return true;}));
        var reloadBefore=dh.getTurboLodStore().stats();
        for(int detail=8;detail>=6;detail--){
            LodModel old=first.get(8-detail),loaded=await(dh.getLod(id,at(detail,CENTER_X,CENTER_Z)));
            require(Arrays.equals(old.getData(),loaded.getData())&&Arrays.equals(old.getBeacons(),loaded.getBeacons())
                    &&old.getTimestamp()==loaded.getTimestamp(),"Prepared payload changed after service reload");
        }
        var reloadAfter=dh.getTurboLodStore().stats();
        require(reloadAfter.hits()-reloadBefore.hits()==3&&reloadAfter.writes()==reloadBefore.writes(),
                "Prepared data was not reused from SQLite");
        owner.getLogger().info("SMOKE_PREFETCH_SQLITE hits=3 writes=0 identical_bytes=true identical_timestamps=true");

        // A substantial manual plan cannot fill every foreground admission slot.
        require(dh.pause(),"Unable to pause the disposable DHS service");
        long pausedRequests=dh.getTurboService().metrics().background();
        var large=await(prefetch.start(id,world.getName(),800032,-799968,64,6));
        require(large.total()>1000,"Expected a bounded cursor over a large plan");
        Thread.sleep(1200);
        require(prefetch.status().manualInFlight()==0&&dh.getTurboService().metrics().background()==pausedRequests,
                "DHS pause admitted background work");
        require(dh.unpause(),"Unable to resume the disposable DHS service");
        owner.getLogger().info("SMOKE_PREFETCH_PAUSE manual_inflight=0 new_background_requests=0 resumed=true");
        waitFor(()->prefetch.status().manualInFlight()>0,"No background request was admitted");
        LodModel foreground=await(dh.getLod(id,at(6,960032,-959968)));
        require(foreground.getData().length>0&&prefetch.status().remaining()>0,
                "Foreground request did not complete while background plan remained");
        await(prefetch.stop());
        waitFor(()->prefetch.status().inFlight()==0,"Accepted background writes did not drain after stop");
        var stopped=prefetch.status();
        require(stopped.suspended()&&!stopped.running()&&stopped.remaining()>0,"Stop did not leave an incomplete suspended plan");
        long requests=dh.getTurboService().metrics().background();
        Thread.sleep(1200); // Cross one real coordinator tick after all accepted work drained.
        require(dh.getTurboService().metrics().background()==requests,"Stop admitted more background work");
        await(prefetch.resume());
        require(!prefetch.status().suspended()&&!prefetch.status().running(),"Resume restarted a stopped manual plan");
        absent(world,15000,-15000,6);
        require(dh.getTurboLodStore().stats().failures()==0,"Prefetch persistence reported a failure");
        owner.getLogger().info("SMOKE_PREFETCH_FOREGROUND completed_before_plan=true stopped_without_new_admissions=true accepted_writes_drained=true");
    }

    private static SectionPosition at(int detail,int blockX,int blockZ){
        var position=new SectionPosition();position.setDetailLevel(detail);
        position.setX(Math.floorDiv(blockX,1<<detail));position.setZ(Math.floorDiv(blockZ,1<<detail));return position;
    }
    private static void absent(World world,int sectionX,int sectionZ,int detail)throws Exception{
        int side=1<<(detail-4),chunkX=sectionX*side,chunkZ=sectionZ*side;
        for(int x=0;x<side;x++)for(int z=0;z<side;z++)
            require(world.getChunkGenerationStateAsync(chunkX+x,chunkZ+z).get(20,TimeUnit.SECONDS)==ChunkGenerationState.NOT_GENERATED,
                    "Background preparation generated playable terrain");
    }
    private static void waitFor(BooleanSupplier condition,String failure)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(60);
        while(!condition.getAsBoolean()){
            if(System.nanoTime()>=deadline)throw new IllegalStateException(failure);
            Thread.sleep(20);
        }
    }
}
