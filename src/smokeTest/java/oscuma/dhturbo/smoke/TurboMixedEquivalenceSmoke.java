package oscuma.dhturbo.smoke;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.core.DhSupport;
import org.bukkit.World;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static oscuma.dhturbo.smoke.TurboSmokePlugin.*;

/** Rebuilds two mixed sections at the biome-boundary coordinates found by the A/B check. */
final class TurboMixedEquivalenceSmoke {
    private static final int[] SECTIONS={4320,4528};
    private static final int Z=4096;
    private TurboMixedEquivalenceSmoke(){}

    static void run(TurboSmokePlugin owner,DhSupport dh,World world,String phase)throws Exception{
        require(Boolean.getBoolean("oscuma.turbo.smoke")&&world.getName().equals("oscuma-turbo-smoke")
                &&"127.0.0.1".equals(owner.getServer().getIp())&&List.of("write","read").contains(phase),
                "Refusing a non-disposable mixed fixture");
        if(phase.equals("write")){
            for(int x:SECTIONS)world.getChunkAtAsync(x*4,Z*4,true).get(120,TimeUnit.SECONDS);
            await(dh.getLodRepository().submitDatabaseTask(()->true));
        }
        var before=dh.getTurboLodStore().stats();
        for(int x:SECTIONS){
            int mask=mask(world,x);
            require(mask>0&&mask<0xffff,"Fixture needs both complete and predicted chunks");
            var lod=await(dh.getLod(world.getUID(),position(x,Z)));
            require(lod.getData().length>0&&mask(world,x)==mask,"Mixed rebuild changed playable source state");
            require(!await(dh.getLodRepository().lodExistsAsync(world.getUID(),x,Z)),
                    "Mixed prediction entered authoritative terrain");
            owner.getLogger().info("SMOKE_MIXED_EQUIVALENCE phase="+phase+" x="+x+" z="+Z+" real_mask="+mask
                    +" source_state_unchanged=true bytes="+lod.getData().length);
        }
        var after=dh.getTurboLodStore().stats();
        require(after.writes()-before.writes()==SECTIONS.length&&after.hits()==before.hits(),
                "Expected freshly rebuilt mixed predictions, not persistent cache hits");
        require(after.failures()==0,"Mixed fixture persistence failed");
    }

    private static int mask(World world,int sectionX)throws Exception{
        int mask=0;
        for(int i=0;i<16;i++){
            var state=world.getChunkGenerationStateAsync(sectionX*4+i/4,Z*4+i%4).get(20,TimeUnit.SECONDS);
            require(state==ChunkGenerationState.NOT_GENERATED||state==ChunkGenerationState.PARTIAL||state==ChunkGenerationState.GENERATED,
                    "Unsupported source state in comparison fixture");
            if(state==ChunkGenerationState.GENERATED)mask|=1<<i;
        }
        return mask;
    }
}
