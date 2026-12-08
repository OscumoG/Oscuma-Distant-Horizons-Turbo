package oscuma.dhturbo.smoke;

import com.sun.management.OperatingSystemMXBean;
import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.database.models.LodModel;
import org.bukkit.World;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.UUID;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static oscuma.dhturbo.smoke.TurboSmokePlugin.*;

/** A/B request load in a fresh world, using the same production entry point in both modes. */
final class TurboBenchmarkSmoke {
    private static final int FIRST_X=4096,Z=4096,SECTION_STRIDE=16;
    private record Request(LodModel lod,double latencyMs){}

    static void run(TurboSmokePlugin owner,DhSupportBukkitPlugin plugin,DhSupport dh,
                    World world,String mode)throws Exception{
        require(world!=null&&world.getName().startsWith("oscuma-turbo-smoke"),"Missing disposable world");
        require("127.0.0.1".equals(owner.getServer().getIp()),"Benchmark requires loopback");
        require(mode.equals("turbo")||mode.equals("legacy"),"Invalid benchmark mode");
        boolean turbo=mode.equals("turbo");
        var id=world.getUID();
        var config=dh.getWorldInterface(id).getConfig();
        require(config.getBool("turbo_enabled",false)==turbo,"Wrong Turbo mode");
        require(config.getBool("generate_new_chunks",true)!=turbo,"Wrong chunk generation mode");
        int sections=Integer.getInteger("oscuma.turbo.benchmark.sections",16);
        int concurrency=Integer.getInteger("oscuma.turbo.benchmark.concurrency",4);
        require(sections>=4&&sections<=128&&concurrency>=1&&concurrency<=Math.min(128,sections),
                "Benchmark parameters outside bounds");
        for(int i=0;i<sections;i++)state(world,x(i),Z,ChunkGenerationState.NOT_GENERATED);

        // Warm the normal code paths before timing distinct, still-unexplored sections.
        int height=world.getMaxHeight()-world.getMinHeight();
        state(world,FIRST_X,Z+128,ChunkGenerationState.NOT_GENERATED);
        verifyBenchmarkLod(plugin,await(dh.getLod(id,position(FIRST_X,Z+128))),height,turbo);
        List<LodModel> cold=measure(owner,plugin,dh,world,mode,"cold",sections,concurrency);
        verifyStored(dh,world,turbo,sections);
        List<LodModel> repeated=measure(owner,plugin,dh,world,mode,"repeat",sections,concurrency);
        identical(cold,repeated);
        if(turbo){
            // Clear only volatile contexts, then warm identity computation outside the timed
            // interval. Durable reads must return the exact payload and timestamp from cold.
            await(dh.getScheduler().runOnMainThread(()->{dh.reloadTurbo();return true;}));
            verifyBenchmarkLod(plugin,await(dh.getLod(id,position(FIRST_X,Z+128))),height,true);
            var before=dh.getTurboLodStore().stats();
            List<LodModel> disk=measure(owner,plugin,dh,world,mode,"sqlite",sections,concurrency);
            identical(cold,disk);
            var after=dh.getTurboLodStore().stats();
            require(after.writes()==before.writes(),"SQLite benchmark unexpectedly regenerated terrain");
            require(after.hits()-before.hits()==sections,"SQLite benchmark was not a persistent hit for every request");
            owner.getLogger().info("LOD_BENCHMARK_REUSE identical_bytes=true identical_timestamps=true sqlite_hits="+sections+" writes=0");
        }
    }

    private static void identical(List<LodModel> first,List<LodModel> second){
        require(first.size()==second.size(),"Benchmark size mismatch");
        for(int i=0;i<first.size();i++){
            LodModel a=first.get(i),b=second.get(i);
            require(Arrays.equals(a.getData(),b.getData())&&Arrays.equals(a.getBeacons(),b.getBeacons())
                &&a.getTimestamp()==b.getTimestamp(),"Repeated benchmark result changed at "+i);
        }
    }
    private static void verifyStored(DhSupport dh,World world,boolean turbo,int sections)throws Exception{
        for(int i=0;i<sections;i++){
            state(world,x(i),Z,turbo?ChunkGenerationState.NOT_GENERATED:ChunkGenerationState.GENERATED);
            require(await(dh.getLodRepository().lodExistsAsync(world.getUID(),x(i),Z))!=turbo,
                    "Unexpected authoritative SQLite row state at "+x(i)+","+Z);
        }
    }
    private static List<LodModel> measure(TurboSmokePlugin owner,DhSupportBukkitPlugin plugin,DhSupport dh,
                    World world,String mode,String phase,int sections,int concurrency)throws Exception{
        UUID id=world.getUID();
        int height=world.getMaxHeight()-world.getMinHeight();
        boolean turbo=mode.equals("turbo");
        var os=ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        var memory=ManagementFactory.getMemoryMXBean();
        var mspt=new AtomicReference<>(-1.0);
        var peakHeap=new AtomicReference<>(memory.getHeapMemoryUsage().getUsed());
        var sampler=owner.getServer().getGlobalRegionScheduler().runAtFixedRate(owner,ignored->{
            double current=owner.getServer().getAverageTickTime();
            if(Double.isFinite(current)&&current>=0)mspt.accumulateAndGet(current,Math::max);
            peakHeap.accumulateAndGet(memory.getHeapMemoryUsage().getUsed(),Math::max);
        },1L,2L);
        List<Request> results=new ArrayList<>(sections);
        Map<String,Double> diagnosticBefore=diagnostics(dh);
        long start=System.nanoTime();
        long cpuBefore=os==null?-1:os.getProcessCpuTime();
        try{
            // Each batch uses the same coordinates and outstanding-request limit in both modes.
            for(int first=0;first<sections;first+=concurrency){
                List<CompletableFuture<Request>> batch=new ArrayList<>();
                for(int i=first;i<Math.min(first+concurrency,sections);i++){
                    long submitted=System.nanoTime();
                    batch.add(dh.getLod(id,position(x(i),Z)).thenApply(lod->new Request(lod,
                            (System.nanoTime()-submitted)/1e6)));
                }
                await(CompletableFuture.allOf(batch.toArray(CompletableFuture[]::new)));
                for(var request:batch)results.add(request.join());
            }
        }finally{sampler.cancel();}
        double elapsedMs=(System.nanoTime()-start)/1e6;
        long cpuAfter=os==null?-1:os.getProcessCpuTime();
        double cpuMs=cpuBefore<0||cpuAfter<cpuBefore?-1:(cpuAfter-cpuBefore)/1e6;
        String diagnosticDelta=deltaJson(diagnosticBefore,diagnostics(dh));

        long payloadBytes=0;
        for(int i=0;i<sections;i++){
            var lod=results.get(i).lod();
            verifyBenchmarkLod(plugin,lod,height,turbo);
            payloadBytes+=lod.getData().length;
        }
        var latencies=results.stream().map(Request::latencyMs).sorted().toList();
        owner.getLogger().info(String.format(Locale.ROOT,
                "LOD_BENCHMARK {\"world\":\"%s\",\"dimension\":\"%s\",\"mode\":\"%s\",\"phase\":\"%s\","
                +"\"detail\":6,\"columns_per_section\":4096,\"footprint_chunks_per_section\":16,\"sections\":%d,\"concurrency\":%d,\"wall_ms\":%.2f,"
                +"\"sections_per_second\":%.3f,\"p50_ms\":%.2f,\"p95_ms\":%.2f,\"cpu_ms\":%.2f,"
                +"\"maximum_sampled_global_mspt\":%.2f,\"maximum_sampled_heap_bytes\":%d,\"payload_bytes\":%d,\"diagnostics_delta\":%s}",
                world.getName(),world.getKey(),mode,phase,sections,concurrency,elapsedMs,sections*1000/elapsedMs,
                percentile(latencies,.50),percentile(latencies,.95),cpuMs,mspt.get(),peakHeap.get(),payloadBytes,diagnosticDelta));
        return results.stream().map(Request::lod).toList();
    }

    private static int x(int index){return FIRST_X+index*SECTION_STRIDE;}
    // Reflection keeps the same probe binary usable with the exact v0.2.8 baseline.
    // All snapshots and serialization happen outside the timed request interval.
    private static Map<String,Double> diagnostics(DhSupport dh)throws Exception{
        var result=new LinkedHashMap<String,Double>();
        try{recordOptional("pipeline",dh.getClass().getMethod("getTurboService").invoke(dh),"metrics",result);}
        catch(NoSuchMethodException ignored){/* Service diagnostics were added in v0.2.9. */}
        recordOptional("leaf_sql",dh.getLodRepository(),"batchStats",result);
        recordOptional("prediction_sql",dh.getTurboLodStore(),"batchStats",result);
        return result;
    }
    private static void recordOptional(String prefix,Object target,String method,Map<String,Double> result)throws Exception{
        if(target==null)return;
        try{flatten(prefix,target.getClass().getMethod(method).invoke(target),result);}
        catch(NoSuchMethodException ignored){/* This counter is absent from the baseline. */}
    }
    private static void flatten(String prefix,Object value,Map<String,Double> result)throws Exception{
        if(value instanceof Number number){result.put(prefix,number.doubleValue());return;}
        if(value instanceof Map<?,?> map){
            for(var entry:map.entrySet())flatten(prefix+"."+entry.getKey(),entry.getValue(),result);
        }else if(value!=null&&value.getClass().isRecord()){
            for(var component:value.getClass().getRecordComponents()){
                // A difference of cumulative means is not an interval mean; derive it
                // from the interval totalMs/calls in the benchmark report instead.
                if(!component.getName().equals("meanMs"))
                    flatten(prefix+"."+component.getName(),component.getAccessor().invoke(value),result);
            }
        }
    }
    private static String deltaJson(Map<String,Double> before,Map<String,Double> after){
        var json=new StringBuilder("{");
        for(var entry:after.entrySet()){
            if(json.length()>1)json.append(',');
            json.append('"').append(entry.getKey()).append("\":").append(entry.getValue()-before.getOrDefault(entry.getKey(),0.0));
        }
        return json.append('}').toString();
    }
    private static double percentile(List<Double> values,double fraction){
        return values.get((int)Math.ceil(values.size()*fraction)-1);
    }
}
