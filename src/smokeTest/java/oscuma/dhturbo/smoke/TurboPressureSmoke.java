package oscuma.dhturbo.smoke;

import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

/** Deliberate, bounded tick load exclusively in the disposable smoke server. */
public final class TurboPressureSmoke {
    private TurboPressureSmoke() {}

    public static void run(JavaPlugin owner,DhSupport dh,World world) throws Exception {
        require(Boolean.getBoolean("oscuma.turbo.smoke")&&Boolean.getBoolean("oscuma.turbo.pressure"),"Missing isolated pressure-test flags");
        require(dh.getTurboLoadStatus().enabled(),"Pressure test requires the production guard");
        require(dh.getConfig().getInt("turbo_cpu_limit_percent",90)==0,"CPU contention must not determine this MSPT test");
        awaitLimit(dh,true,45);
        var warm=dh.getLod(world.getUID(),position(6000,6000)).get(60,TimeUnit.SECONDS);
        require(dh.getTurboLoadStatus().mspt()>=0,"Folia measured tick time unavailable");

        // 65 ms ticks exceed the MSPT threshold but leave the ten-tick scheduling delay below 300 ms.
        // Park only this throwaway server's global tick; production code never blocks a scheduler.
        var pressure=owner.getServer().getGlobalRegionScheduler().runAtFixedRate(owner,task->{
            long until=System.nanoTime()+65_000_000L;
            while(System.nanoTime()<until)LockSupport.parkNanos(until-System.nanoTime());
        },1,1);
        double observed;
        try{
            awaitLimit(dh,false,25);
            var status=dh.getTurboLoadStatus();observed=status.mspt();
            require(observed>=50,"Admission paused without measured MSPT overload");
            var cached=dh.getLod(world.getUID(),position(6000,6000)).get(3,TimeUnit.SECONDS);
            require(java.util.Arrays.equals(warm.getData(),cached.getData()),"Warm cache failed during overload");
            try{
                dh.getLod(world.getUID(),position(6008,6000)).get(5,TimeUnit.SECONDS);
                throw new IllegalStateException("Cold work admitted while overloaded");
            }catch(ExecutionException expected){
                Throwable cause=expected.getCause();
                while(cause instanceof CompletionException&&cause.getCause()!=null)cause=cause.getCause();
                require(cause instanceof RejectedExecutionException,"Unexpected pressure rejection "+cause);
            }
        }finally{pressure.cancel();}
        awaitLimit(dh,true,30);
        dh.getLod(world.getUID(),position(6008,6000)).get(60,TimeUnit.SECONDS);
        owner.getLogger().info(String.format(java.util.Locale.ROOT,
                "SMOKE_PRESSURE measured_mspt=%.2f pause=true cached_request=true cold_rejection=true recovery=true",observed));
    }

    private static void awaitLimit(DhSupport dh,boolean healthy,int seconds)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds);
        while(System.nanoTime()<deadline){
            var status=dh.getTurboLoadStatus();
            if(healthy?status.limit()>0&&status.mspt()>=0&&status.mspt()<35:status.limit()==0&&status.mspt()>=50)return;
            Thread.sleep(100);
        }
        throw new IllegalStateException("Pressure state timed out: healthy="+healthy+" "+dh.getTurboLoadStatus());
    }
    private static SectionPosition position(int x,int z){var p=new SectionPosition();p.setDetailLevel(6);p.setX(x);p.setZ(z);return p;}
    private static void require(boolean value,String message){if(!value)throw new IllegalStateException(message);}
}
