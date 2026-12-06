package oscuma.dhturbo.smoke;

import com.sun.management.OperatingSystemMXBean;
import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.database.models.LodModel;
import org.bukkit.World;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static oscuma.dhturbo.smoke.TurboSmokePlugin.*;

/** A/B request load in a fresh world, using the same production entry point in both modes. */
final class TurboBenchmarkSmoke {
    private static final int FIRST_X=4096,Z=4096,SECTION_STRIDE=16;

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
        require(sections>=4&&sections<=32&&concurrency>=1&&concurrency<=Math.min(8,sections),
                "Benchmark parameters outside bounds");
        for(int i=0;i<sections;i++)state(world,x(i),Z,ChunkGenerationState.NOT_GENERATED);

        // Warm the normal code paths before timing distinct, still-unexplored sections.
        int height=world.getMaxHeight()-world.getMinHeight();
        state(world,FIRST_X,Z+128,ChunkGenerationState.NOT_GENERATED);
        verifyBenchmarkLod(plugin,await(dh.getLod(id,position(FIRST_X,Z+128))),height,turbo);
        var os=ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
        var memory=ManagementFactory.getMemoryMXBean();
        var mspt=new AtomicReference<>(-1.0);
        var peakHeap=new AtomicReference<>(memory.getHeapMemoryUsage().getUsed());
        var sampler=owner.getServer().getGlobalRegionScheduler().runAtFixedRate(owner,ignored->{
            double current=owner.getServer().getAverageTickTime();
            if(Double.isFinite(current)&&current>=0)mspt.accumulateAndGet(current,Math::max);
            peakHeap.accumulateAndGet(memory.getHeapMemoryUsage().getUsed(),Math::max);
        },1L,2L);
        record Request(LodModel lod,double latencyMs){}
        List<Request> results=new ArrayList<>(sections);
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

        long payloadBytes=0;
        for(int i=0;i<sections;i++){
            var lod=results.get(i).lod();
            verifyBenchmarkLod(plugin,lod,height,turbo);
            payloadBytes+=lod.getData().length;
            state(world,x(i),Z,turbo?ChunkGenerationState.NOT_GENERATED:ChunkGenerationState.GENERATED);
            require(await(dh.getLodRepository().lodExistsAsync(id,x(i),Z))!=turbo,
                    "Unexpected authoritative SQLite row state at "+x(i)+","+Z);
        }
        var latencies=results.stream().map(Request::latencyMs).sorted().toList();
        owner.getLogger().info(String.format(Locale.ROOT,
                "LOD_BENCHMARK {\"world\":\"%s\",\"dimension\":\"%s\",\"sections\":%d,\"concurrency\":%d,\"wall_ms\":%.2f,"
                +"\"sections_per_second\":%.3f,\"p50_ms\":%.2f,\"p95_ms\":%.2f,\"cpu_ms\":%.2f,"
                +"\"maximum_sampled_global_mspt\":%.2f,\"maximum_sampled_heap_bytes\":%d,\"payload_bytes\":%d}",
                world.getName(),world.getKey(),sections,concurrency,elapsedMs,sections*1000/elapsedMs,
                percentile(latencies,.50),percentile(latencies,.95),cpuMs,mspt.get(),peakHeap.get(),payloadBytes));
    }

    private static int x(int index){return FIRST_X+index*SECTION_STRIDE;}
    private static double percentile(List<Double> values,double fraction){
        return values.get((int)Math.ceil(values.size()*fraction)-1);
    }
}
