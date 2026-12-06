package oscuma.dhturbo.smoke;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.*;

/** Persistence across TWO actual server processes, followed by invalidation and a settings identity change. */
public final class TurboCacheSmoke {
    private static final int X=7000,Z=-7000;
    private TurboCacheSmoke() {}

    public static void run(JavaPlugin owner,DhSupport dh,World world,String phase) throws Exception {
        require(Boolean.getBoolean("oscuma.turbo.smoke")&&("write".equals(phase)||"read".equals(phase)),"Missing cache smoke phase");
        require(dh.getWorldInterface(world.getUID()).getConfig().getBool("turbo_disk_cache",false),"Disk cache test is disabled");
        absent(world);
        var model=dh.getLod(world.getUID(),position()).get(120,TimeUnit.SECONDS);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(model.getData()));
        var proof=world.getWorldFolder().toPath().getParent().resolve("cache-probe.expected");
        var stats=dh.getTurboDiskCacheStats();
        if("write".equals(phase)){
            require(stats.writes()>0&&stats.entries()>0,"Initial synthetic section was not persisted: "+stats);
            Files.writeString(proof,hash);
            owner.getLogger().info("SMOKE_CACHE_WRITE persisted=true entries="+stats.entries()+" bytes="+stats.bytes());
        }else{
            require(Files.readString(proof).equals(hash),"Restart changed the persisted LOD bytes");
            require(stats.hits()==1&&stats.writes()==0,"Restart regenerated instead of using persisted data: "+stats);
            var vegetation=dh.getTurboVegetationStats(world.getUID());
            require(vegetation.replayTiles()+vegetation.approximateTiles()+vegetation.fallbackTiles()==0,"Restart unexpectedly sampled terrain");
            dh.touchLod(world.getUID(),X*64,Z*64,"persistent cache invalidation probe");
            dh.getLod(world.getUID(),position()).get(120,TimeUnit.SECONDS);
            require(dh.getTurboDiskCacheStats().writes()==1,"Invalidated disk section was reused");

            var reload=new CompletableFuture<Void>();
            owner.getServer().getGlobalRegionScheduler().execute(owner,()->{
                try{
                    dh.getConfig().set("turbo_vegetation","off");
                    dh.reloadTurbo();reload.complete(null);
                }catch(Throwable failure){reload.completeExceptionally(failure);}
            });
            reload.get(10,TimeUnit.SECONDS);
            dh.getLod(world.getUID(),position()).get(120,TimeUnit.SECONDS);
            var changed=dh.getTurboDiskCacheStats();
            require(changed.hits()==0&&changed.writes()==1,"Changed generation settings reused old identity: "+changed);
            owner.getLogger().info("SMOKE_CACHE_RESTART disk_hit=true identical_bytes=true no_resampling=true invalidation=true settings_identity=true");
        }
        absent(world);
        require(!dh.getLodRepository().lodExistsAsync(world.getUID(),X,Z).get(10,TimeUnit.SECONDS),"Synthetic cache entered legacy SQLite");
    }
    private static void absent(World world)throws Exception{
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)require(world.getChunkGenerationStateAsync(X*4+x,Z*4+z).get(10,TimeUnit.SECONDS)
                ==ChunkGenerationState.NOT_GENERATED,"Persistent cache generated a chunk");
    }
    private static SectionPosition position(){var p=new SectionPosition();p.setDetailLevel(6);p.setX(X);p.setZ(Z);return p;}
    private static void require(boolean value,String message){if(!value)throw new IllegalStateException(message);}
}
