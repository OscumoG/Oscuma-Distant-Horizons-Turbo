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

/** Persistence across actual server processes, including a same-pack content change. */
public final class TurboCacheSmoke {
    private static final int X=7000,Z=-7000;
    private TurboCacheSmoke() {}

    public static void run(JavaPlugin owner,DhSupport dh,World world,String phase) throws Exception {
        require(Boolean.getBoolean("oscuma.turbo.smoke")&&java.util.Set.of("write","read","pack-write","pack-change").contains(phase),"Missing cache smoke phase");
        require(dh.getWorldInterface(world.getUID()).getConfig().getBool("turbo_persist_lods",true),"SQLite persistence test is disabled");
        absent(world);
        var model=dh.getLod(world.getUID(),position()).get(120,TimeUnit.SECONDS);
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(model.getData()));
        var proof=world.getWorldFolder().toPath().getParent().resolve("cache-probe.expected");
        var stats=dh.getTurboLodStore().stats();
        if(phase.startsWith("pack-")){
            // Confirm the resource is loaded, not merely present on disk. Its identity and pack ID stay fixed
            // between runs; only its content changes. An empty-prefix listing would miss this regression.
            var manager=((org.bukkit.craftbukkit.CraftWorld)world).getHandle().getServer().getResourceManager();
            var resource=manager.getResource(net.minecraft.resources.Identifier.fromNamespaceAndPath(
                "oscuma_probe","function/cache_identity.mcfunction")).orElseThrow();
            String expected="pack-write".equals(phase)?"say oscuma-cache-identity-A":"say oscuma-cache-identity-B";
            try(var stream=resource.open()){
                require(new String(stream.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).trim().equals(expected),
                    "Cache identity fixture resource not active");
            }
            require(stats.hits()==0&&stats.writes()==1,"Changed datapack content reused cache identity: "+stats);
            owner.getLogger().info("SMOKE_CACHE_DATAPACK phase="+phase+" pack="+resource.sourcePackId()+" miss=true");
        }else if("write".equals(phase)){
            require(stats.writes()==1,"Initial synthetic section was not committed to SQLite: "+stats);
            Files.writeString(proof,hash);
            owner.getLogger().info("SMOKE_CACHE_WRITE persisted=true sqlite_writes="+stats.writes()+" payload_bytes="+model.getData().length);
        }else{
            require(Files.readString(proof).equals(hash),"Restart changed the persisted LOD bytes");
            require(stats.hits()==1&&stats.writes()==0,"Restart regenerated instead of using persisted data: "+stats);
            var vegetation=dh.getTurboVegetationStats(world.getUID());
            require(vegetation.replayTiles()+vegetation.approximateTiles()+vegetation.fallbackTiles()==0,"Restart unexpectedly sampled terrain");
            dh.touchLod(world.getUID(),X*64,Z*64,"persistent cache invalidation probe");
            dh.getLod(world.getUID(),position()).get(120,TimeUnit.SECONDS);
            var invalidated=dh.getTurboLodStore().stats();
            require(invalidated.hits()==stats.hits()&&invalidated.writes()==stats.writes()+1,
                "Invalidated SQLite section was reused: "+invalidated);

            var reload=new CompletableFuture<Void>();
            owner.getServer().getGlobalRegionScheduler().execute(owner,()->{
                try{
                    dh.getConfig().set("turbo_vegetation","off");
                    dh.reloadTurbo();reload.complete(null);
                }catch(Throwable failure){reload.completeExceptionally(failure);}
            });
            reload.get(10,TimeUnit.SECONDS);
            dh.getLod(world.getUID(),position()).get(120,TimeUnit.SECONDS);
            // The shared SQLite store and its counters survive service reloads.
            var changed=dh.getTurboLodStore().stats();
            require(changed.hits()==invalidated.hits()&&changed.writes()==invalidated.writes()+1,
                "Changed generation settings reused old identity: "+changed);
            owner.getLogger().info("SMOKE_CACHE_RESTART sqlite_hit=true identical_bytes=true no_resampling=true invalidation=true settings_identity=true");
        }
        absent(world);
        require(dh.getTurboLodStore().stats().failures()==0,"SQLite persistence reported a failure");
        require(!dh.getLodRepository().lodExistsAsync(world.getUID(),X,Z).get(10,TimeUnit.SECONDS),"Synthetic prediction entered authoritative lods");
    }
    private static void absent(World world)throws Exception{
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)require(world.getChunkGenerationStateAsync(X*4+x,Z*4+z).get(10,TimeUnit.SECONDS)
                ==ChunkGenerationState.NOT_GENERATED,"Persistent cache generated a chunk");
    }
    private static SectionPosition position(){var p=new SectionPosition();p.setDetailLevel(6);p.setX(X);p.setZ(Z);return p;}
    private static void require(boolean value,String message){if(!value)throw new IllegalStateException(message);}
}
