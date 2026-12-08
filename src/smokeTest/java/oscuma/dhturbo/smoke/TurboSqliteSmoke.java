package oscuma.dhturbo.smoke;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import no.jckf.dhsupport.core.database.models.LodModel;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Test-only probe: the exact same server world and data.sqlite are reopened by a second JVM. */
public final class TurboSqliteSmoke {
    // Pure leaf, two coarse levels, mixed leaf, fully real leaf. Disjoint and far from spawn.
    private static final int[][] POSITIONS={{6,7000,-7000},{7,3600,-3600},{8,1900,-1900},
            {6,8000,-8000},{6,9000,-9000}};
    private TurboSqliteSmoke() {}

    public static void run(JavaPlugin owner,DhSupport dh,World world,String phase)throws Exception{
        require(Boolean.getBoolean("oscuma.turbo.smoke")&&("write".equals(phase)||"read".equals(phase)),"Invalid SQLite smoke phase");
        require(world.getName().equals("oscuma-turbo-smoke"),"Refusing a non-disposable world");
        require(dh.getWorldInterface(world.getUID()).getConfig().getBool("turbo_persist_lods",true),"Persistence disabled");
        var proof=world.getWorldFolder().toPath().getParent().resolve("sqlite-probe.properties");
        var expected=new Properties();
        boolean fingerprint=Boolean.getBoolean("oscuma.turbo.fingerprint_fixture")&&"write".equals(phase);
        if(fingerprint)TurboFingerprintSmoke.capture((TurboSmokePlugin)owner,dh,world,"before_fixture");
        if("read".equals(phase))try(var input=Files.newInputStream(proof)){expected.load(input);}
        else {
            // Generation here is only test-fixture setup; LOD requests must not generate playable chunks.
            world.getChunkAtAsync(8000*4+1,-8000*4+1,true).get(120,TimeUnit.SECONDS);
            var real=new ArrayList<CompletableFuture<?>>();
            for(int x=0;x<4;x++)for(int z=0;z<4;z++)real.add(world.getChunkAtAsync(9000*4+x,-9000*4+z,true));
            CompletableFuture.allOf(real.toArray(CompletableFuture[]::new)).get(120,TimeUnit.SECONDS);
            // Let every fixture's invalidation reach SQLite before the first measured request.
            dh.getLodRepository().submitDatabaseTask(()->true).get(20,TimeUnit.SECONDS);
        }
        if(fingerprint)TurboFingerprintSmoke.capture((TurboSmokePlugin)owner,dh,world,"after_fixture");
        int mixedMask=sourceMask(world,8000,-8000);
        require(mixedMask>0&&mixedMask<0xffff,"Mixed fixture did not contain both real and predicted chunks");
        require(sourceMask(world,9000,-9000)==0xffff,"Real fixture is incomplete");
        var before=dh.getTurboLodStore().stats();
        long started=System.nanoTime();
        for(int i=0;i<POSITIONS.length;i++){
            var p=position(POSITIONS[i]);
            long requestStart=System.nanoTime();
            LodModel model=dh.getLod(world.getUID(),p).get(120,TimeUnit.SECONDS);
            String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(model.getData()));
            String key="section."+i;
            require(model.getDetailLevel()==p.getDetailLevel(),"Detail level changed in storage");
            require(model.getVersion()==LodModel.VERSION,"Version was lost on reload");
            if("write".equals(phase)){
                expected.setProperty(key+".hash",digest);
                expected.setProperty(key+".timestamp",Integer.toString(model.getTimestamp()));
                expected.setProperty(key+".beacons",HexFormat.of().formatHex(model.getBeacons()));
            }else{
                require(digest.equals(expected.getProperty(key+".hash")),"Restart changed LOD bytes for "+key);
                require(Integer.toString(model.getTimestamp()).equals(expected.getProperty(key+".timestamp")),"Restart regenerated timestamp for "+key);
                require(HexFormat.of().formatHex(model.getBeacons()).equals(expected.getProperty(key+".beacons")),"Restart changed beacons for "+key);
            }
            owner.getLogger().info("SQLITE_REQUEST phase="+phase+" index="+i+" detail="+p.getDetailLevel()
                    +" ms="+((System.nanoTime()-requestStart)/1_000_000.0)+" bytes="+model.getData().length);
        }
        var after=dh.getTurboLodStore().stats();
        if("write".equals(phase)){
            require(after.writes()-before.writes()==5,"Not all generated sections were committed: "+after);
            try(var output=Files.newOutputStream(proof)){expected.store(output,"Disposable SQLite persistence evidence");}
            owner.getLogger().info("SMOKE_SQLITE_WRITE rows=5 leaf=true coarse7=true coarse8=true mixed=true real=true");
        }else{
            require(after.hits()-before.hits()==4,"Predictions were not served from SQLite: "+after);
            require(after.writes()==before.writes(),"Restart wrote regenerated sections: "+after);
            var vegetation=dh.getTurboVegetationStats(world.getUID());
            require(vegetation.replayTiles()+vegetation.approximateTiles()+vegetation.fallbackTiles()==0,"Restart sampled terrain");
            owner.getLogger().info("SMOKE_SQLITE_RESTART identical_bytes=true identical_timestamps=true no_sampling=true writes=0 hits=4 real_legacy_hit=true");
        }
        require(after.failures()==0,"Persistence reported failures: "+after);
        owner.getLogger().info("SQLITE_PHASE phase="+phase+" wall_ms="+((System.nanoTime()-started)/1_000_000.0));
        // Every purely synthetic fixture is still absent, including all chunks under coarse sections.
        for(int i=0;i<3;i++){
            int[] p=POSITIONS[i];int side=1<<(p[0]-4),cx=p[1]*side,cz=p[2]*side;
            for(int x=0;x<side;x++)for(int z=0;z<side;z++)
                require(world.getChunkGenerationStateAsync(cx+x,cz+z).get(20,TimeUnit.SECONDS)==ChunkGenerationState.NOT_GENERATED,
                        "A persisted LOD generated playable terrain");
        }
        require(dh.getLodRepository().lodExistsAsync(world.getUID(),9000,-9000).get(20,TimeUnit.SECONDS),"Real terrain was not saved in lods");
        require(!dh.getLodRepository().lodExistsAsync(world.getUID(),8000,-8000).get(20,TimeUnit.SECONDS),"Mixed prediction entered authoritative lods");
        if("read".equals(phase)){
            // Restarted predictions still obey ordinary block invalidation and are durably replaced.
            dh.touchLod(world.getUID(),8000*64,-8000*64,"SQLite smoke change");
            dh.getLod(world.getUID(),position(POSITIONS[3])).get(120,TimeUnit.SECONDS);
            require(dh.getTurboLodStore().stats().writes()==after.writes()+1,"Invalidated mixed tile was reused");
            owner.getLogger().info("SMOKE_SQLITE_INVALIDATE mixed_rebuilt=true historical_real_retained=true");
        }
        owner.getLogger().info("SMOKE_SQLITE_NO_CHUNKS synthetic_playable_chunks=0");
    }

    private static int sourceMask(World world,int x,int z)throws Exception{
        int mask=0;
        for(int i=0;i<16;i++)if(world.getChunkGenerationStateAsync(x*4+i/4,z*4+i%4).get(20,TimeUnit.SECONDS)==ChunkGenerationState.GENERATED)mask|=1<<i;
        return mask;
    }
    private static SectionPosition position(int[] values){
        var p=new SectionPosition();p.setDetailLevel(values[0]);p.setX(values[1]);p.setZ(values[2]);return p;
    }
    private static void require(boolean condition,String message){if(!condition)throw new IllegalStateException(message);}
}
