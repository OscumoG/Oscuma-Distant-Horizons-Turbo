package oscuma.dhturbo;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin;
import no.jckf.dhsupport.core.DhSupport;
import org.bukkit.entity.Player;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicBoolean;

/** Folia-safe pressure monitor. No world/chunk reads and no blocking scheduler callbacks. */
public final class TurboPressureMonitor implements AutoCloseable {
    private final DhSupportBukkitPlugin plugin;
    private final DhSupport dh;
    private final Map<UUID,Long> pending=new ConcurrentHashMap<>();
    private record TickSample(long at,double mspt){}
    private final Map<UUID,TickSample> tickSamples=new ConcurrentHashMap<>();
    private final AtomicLong worstCompleted=new AtomicLong();
    private final AtomicBoolean unavailableWarning=new AtomicBoolean();
    private final ScheduledTask task;
    private long previous;
    private long lastRejectionSummary,reportedProtected,reportedBackoff;
    private static final long REJECTION_SUMMARY_INTERVAL=60_000_000_000L;
    private int cursor;
    private volatile boolean closed;
    private final com.sun.management.OperatingSystemMXBean os=
        ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean?bean:null;
    public TurboPressureMonitor(DhSupportBukkitPlugin plugin,DhSupport dh){
        this.plugin=plugin;this.dh=dh;
        previous=System.nanoTime();
        lastRejectionSummary=previous;
        task=plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin,t->sample(),10L,10L);
    }
    private void sample(){
        if(closed)return;
        long now=System.nanoTime();
        double globalDelay=Math.max(0,(now-previous)/1e6-500);
        previous=now;
        var players=new ArrayList<Player>(plugin.getServer().getOnlinePlayers());
        var online=new HashSet<UUID>();
        for(var player:players)online.add(player.getUniqueId());
        pending.keySet().removeIf(id->!online.contains(id));
        tickSamples.entrySet().removeIf(e->!online.contains(e.getKey())||now-e.getValue().at()>TurboLoadGate.STALE_NANOS);
        long worst=worstCompleted.getAndSet(0);
        for(long started:pending.values())worst=Math.max(worst,Math.max(0,now-started));
        double regionDelay=Math.max(0,worst/1e6-50);
        double cpu=os==null?-1:os.getCpuLoad()*100;
        // Folia's API reports the current region's measured five-second average.
        // This call runs on the global region; player measurements are collected on their owners.
        double mspt=readMspt();
        for(TickSample sample:tickSamples.values())mspt=Math.max(mspt,sample.mspt());
        dh.observeTurboPressure(now,cpu,Math.max(globalDelay,regionDelay),mspt,tickSamples.size());
        // One summary at most per minute; zero messages when no new refusals occurred.
        if(now-lastRejectionSummary>=REJECTION_SUMMARY_INTERVAL){
            lastRejectionSummary=now;
            var stats=dh.getTurboRejectionStats();
            if(stats!=null){
                long refused=stats.protectedSections()>=reportedProtected
                    ?stats.protectedSections()-reportedProtected:stats.protectedSections();
                long cached=stats.backoffHits()>=reportedBackoff
                    ?stats.backoffHits()-reportedBackoff:stats.backoffHits();
                if(refused>0||cached>0)plugin.getLogger().info(
                    "Turbo protected terrain (last minute): "+refused+" section refusals, "+
                    cached+" repeated requests skipped; "+stats.cachedRejections()+" active refusal entries. No world data upgraded.");
                reportedProtected=stats.protectedSections();reportedBackoff=stats.backoffHits();
            }
        }
        // Probe a bounded round-robin sample of player regions. At most one outstanding task per player.
        int n=players.size();
        if(n>0){
            cursor=Math.floorMod(cursor,n);
            for(int i=0;i<Math.min(8,n);i++){
                Player player=players.get((cursor+i)%n);UUID id=player.getUniqueId();
                if(pending.putIfAbsent(id,now)!=null)continue;
                try{
                    ScheduledTask probe=player.getScheduler().run(plugin,ignored->{
                        if(!closed&&pending.remove(id,now)){
                            worstCompleted.accumulateAndGet(Math.max(0,System.nanoTime()-now),Math::max);
                            double measured=readMspt();
                            if(measured>=0)tickSamples.put(id,new TickSample(System.nanoTime(),measured));
                        }
                    },()->pending.remove(id,now));
                    if(probe==null)pending.remove(id,now);
                }catch(IllegalStateException ignored){pending.remove(id,now);}
            }
            cursor=(cursor+Math.min(8,n))%n;
        }else cursor=0;
    }
    private double readMspt(){
        try{
            double value=plugin.getServer().getAverageTickTime();
            return Double.isFinite(value)&&value>=0?value:-1;
        }catch(UnsupportedOperationException|LinkageError unavailable){
            if(unavailableWarning.compareAndSet(false,true))plugin.getLogger().warning(
                    "Turbo: regional tick timing is unavailable on this server; CPU and scheduler guards remain active.");
            return -1;
        }
    }
    @Override public void close(){closed=true;task.cancel();pending.clear();tickSamples.clear();}
}
