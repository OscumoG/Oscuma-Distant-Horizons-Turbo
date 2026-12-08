package oscuma.dhturbo.smoke;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.bukkit.World;

import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static oscuma.dhturbo.smoke.TurboSmokePlugin.require;

/** A bounded, test-only regression for large real structure resources and restart persistence. */
final class TurboLargeFingerprintSmoke {
    static void run(TurboSmokePlugin owner,DhSupport dh,World world,String phase)throws Exception{
        require(Boolean.getBoolean("oscuma.turbo.smoke")&&world.getName().equals("oscuma-turbo-smoke")
            &&"127.0.0.1".equals(owner.getServer().getIp()),"Refusing a non-disposable large fingerprint fixture");
        boolean upgrade=phase.equals("upgrade");
        require(phase.equals("baseline")||phase.equals("write")||phase.equals("read")||upgrade,"Invalid large fingerprint phase");
        var config=dh.getWorldInterface(world.getUID()).getConfig();
        require(config.getBool("turbo_persist_lods",true)&&!config.getBool("generate_new_chunks",true),"Unsafe fixture configuration");
        Object service=field(dh,"turbo");
        Object context=((Map<?,?>)field(service,"worlds")).get(world.getUID());
        var getter=context.getClass().getDeclaredMethod("fingerprint");getter.setAccessible(true);
        Object snapshot=getter.invoke(context);
        var templates=(StructureTemplateManager)field(snapshot,"templates");
        long fixtureCount;
        try(var ids=templates.listTemplates()){
            fixtureCount=ids.filter(id->id.getNamespace().equals("oscuma_fingerprint_fixture")).count();
        }
        require(fixtureCount==(upgrade?0:5420),"Incorrect real-NBT fixture size: "+fixtureCount);
        int before=templates.structureRepository.size();
        var maximumHeap=new AtomicLong(ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed());
        var monitor=Executors.newSingleThreadScheduledExecutor(r->{var t=new Thread(r,"fingerprint-fixture-heap");t.setDaemon(true);return t;});
        monitor.scheduleAtFixedRate(()->maximumHeap.accumulateAndGet(
            ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(),Math::max),10,10,TimeUnit.MILLISECONDS);
        String identity=null,failure=null;
        long started=System.nanoTime();
        try{
            identity=(String)snapshot.getClass().getMethod("compute").invoke(snapshot);
        }catch(InvocationTargetException wrapped){
            Throwable cause=wrapped.getCause();failure=cause.getMessage();
            if(!phase.equals("baseline"))throw wrapped;
        }finally{monitor.shutdownNow();}
        double elapsed=(System.nanoTime()-started)/1_000_000.0;
        int after=templates.structureRepository.size();
        boolean baseline=phase.equals("baseline");
        if(baseline){
            require("Generation fingerprint size budget exhausted".equals(failure),
                "Expected the original size-budget failure, got: "+failure);
        }else{
            require(identity!=null&&identity.matches("[0-9a-f]{64}"),"Fingerprint was not completed");
            require(after==before,"Fingerprint populated the world template cache: "+before+" -> "+after);
        }

        Path proof=owner.getDataFolder().toPath().toAbsolutePath().getParent().getParent().resolve("large-fingerprint-proof.properties");
        var expected=new Properties();
        if(phase.equals("read")||upgrade)try(var input=Files.newInputStream(proof)){expected.load(input);}
        var position=new SectionPosition();position.setDetailLevel(6);position.setX(4096);position.setZ(4096);
        var initial=dh.getTurboLodStore().stats();
        var lod=dh.getLod(world.getUID(),position).get(120,TimeUnit.SECONDS);
        String payload=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(lod.getData()));
        var finalStats=dh.getTurboLodStore().stats();
        long writes=finalStats.writes()-initial.writes(),hits=finalStats.hits()-initial.hits();
        if(baseline){
            require(writes==0,"Unavailable baseline fingerprint persisted a prediction");
        }else if(phase.equals("write")){
            require(writes==1,"Prediction did not complete its SQLite commit");
            expected.setProperty("fingerprint",identity);expected.setProperty("payload.sha256",payload);
            expected.setProperty("timestamp",Integer.toString(lod.getTimestamp()));
            expected.setProperty("beacons",HexFormat.of().formatHex(lod.getBeacons()));
            try(var output=Files.newOutputStream(proof)){expected.store(output,"Large structure fingerprint restart proof");}
        }else{
            String compatible=upgrade?(String)snapshot.getClass().getMethod("compatibleV029").invoke(snapshot):identity;
            require(compatible.equals(expected.getProperty("fingerprint")),"Fingerprint/compatibility changed across restart");
            require(payload.equals(expected.getProperty("payload.sha256")),"Restart changed prediction bytes");
            require(Integer.toString(lod.getTimestamp()).equals(expected.getProperty("timestamp")),"Restart regenerated timestamp");
            require(HexFormat.of().formatHex(lod.getBeacons()).equals(expected.getProperty("beacons")),"Restart changed beacons");
            require(writes==0&&hits==1,"Restart did not reuse the persisted prediction");
            var sampling=dh.getTurboVegetationStats(world.getUID());
            require(sampling.replayTiles()+sampling.approximateTiles()+sampling.fallbackTiles()==0,"Restart sampled terrain");
        }
        require(finalStats.failures()==0,"Unexpected SQLite failure");
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)
            require(world.getChunkGenerationStateAsync(4096*4+x,4096*4+z).get(20,TimeUnit.SECONDS)
                ==ChunkGenerationState.NOT_GENERATED,"Fingerprint fixture generated playable target chunks");
        owner.getLogger().info(String.format(Locale.ROOT,
            "SMOKE_LARGE_FINGERPRINT {\"phase\":\"%s\",\"templates\":%d,\"original_raw_nbt_bytes\":%d,"
                +"\"repository_before\":%d,\"repository_after\":%d,\"sampled_heap_peak_bytes\":%d,"
                +"\"maximum_heap_bytes\":%d,\"compute_ms\":%.2f,\"expected_old_budget_failure\":%s,"
                +"\"writes\":%d,\"hits\":%d,\"synthetic_playable_chunks\":0}",
            phase,fixtureCount,upgrade?0:410090727,before,after,maximumHeap.get(),Runtime.getRuntime().maxMemory(),elapsed,baseline,writes,hits));
    }

    private static Object field(Object object,String name)throws Exception{
        Field member=object.getClass().getDeclaredField(name);member.setAccessible(true);return member.get(object);
    }
}
