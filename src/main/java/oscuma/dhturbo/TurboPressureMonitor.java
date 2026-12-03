package oscuma.dhturbo;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin;
import no.jckf.dhsupport.core.DhSupport;
import org.bukkit.entity.Player;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/** Folia-safe pressure monitor. No world/chunk reads and no blocking scheduler callbacks. */
public final class TurboPressureMonitor implements AutoCloseable {
    private final DhSupportBukkitPlugin plugin;
    private final DhSupport dh;
    private final Map<UUID,Long> pending=new ConcurrentHashMap<>();
    private final AtomicLong worstCompleted=new AtomicLong();
    private final ScheduledTask task;
    private long previous;
    private int cursor;
    private volatile boolean closed;
    private final com.sun.management.OperatingSystemMXBean os=
        ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean?bean:null;
    public TurboPressureMonitor(DhSupportBukkitPlugin plugin,DhSupport dh){
        this.plugin=plugin;this.dh=dh;
        previous=System.nanoTime();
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
        long worst=worstCompleted.getAndSet(0);
        for(long started:pending.values())worst=Math.max(worst,Math.max(0,now-started));
        double regionDelay=Math.max(0,worst/1e6-50);
        double cpu=os==null?-1:os.getCpuLoad()*100;
        dh.observeTurboPressure(now,cpu,Math.max(globalDelay,regionDelay));
        // Probe a bounded round-robin sample of player regions. At most one outstanding task per player.
        int n=players.size();
        if(n>0){
            cursor=Math.floorMod(cursor,n);
            for(int i=0;i<Math.min(8,n);i++){
                Player player=players.get((cursor+i)%n);UUID id=player.getUniqueId();
                if(pending.putIfAbsent(id,now)!=null)continue;
                try{
                    ScheduledTask probe=player.getScheduler().run(plugin,ignored->{
                        if(!closed&&pending.remove(id,now))
                            worstCompleted.accumulateAndGet(Math.max(0,System.nanoTime()-now),Math::max);
                    },()->pending.remove(id,now));
                    if(probe==null)pending.remove(id,now);
                }catch(IllegalStateException ignored){pending.remove(id,now);}
            }
            cursor=(cursor+Math.min(8,n))%n;
        }else cursor=0;
    }
    @Override public void close(){closed=true;task.cancel();pending.clear();}
}
