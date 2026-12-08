package oscuma.dhturbo;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Admission control for new work only. Time is monotonic; callers never block a region tick.
 * CPU pressure and measured tick duration reduce concurrency; overload pauses new work.
 * Cache hits bypass admission and already admitted work is allowed to finish.
 */
public final class TurboLoadGate implements AutoCloseable {
    public static final long STALE_NANOS=3_000_000_000L;
    public record Status(int limit,int active,double cpuPercent,double delayMs,double mspt,int sampledPlayers,boolean enabled){}
    private final int maximum,cpuLimit;
    private final double msptLimit,msptPause;
    private final boolean enabled;
    private int limit,active,healthy,pressureSamples;
    private boolean reducing,closed;
    private static final int SAMPLES_TO_CHANGE=3;
    private long lastSample;
    private double cpu=-1,delay,mspt=-1;
    private int sampledPlayers;
    private record Waiter(BooleanSupplier background,CompletableFuture<Permit> future){}
    private final List<Waiter> waiters=new ArrayList<>();
    public final class Permit implements AutoCloseable {
        private final AtomicBoolean released=new AtomicBoolean();
        @Override public void close(){if(released.compareAndSet(false,true))release();}
    }
    /** Async admission never occupies a CPU worker while the server is under pressure. */
    public CompletableFuture<Permit> acquireAsync(BooleanSupplier background){
        var future=new CompletableFuture<Permit>();
        var waiter=new Waiter(background,future);
        synchronized(this){
            if(closed)return CompletableFuture.failedFuture(new CancellationException("Turbo admission closed"));
            waiters.add(waiter);
        }
        future.whenComplete((permit,error)->{if(future.isCancelled())synchronized(this){waiters.remove(waiter);}});
        drain();return future;
    }
    public synchronized int waiting(){return waiters.size();}
    private void drain(){
        var granted=new ArrayList<Map.Entry<CompletableFuture<Permit>,Permit>>();
        synchronized(this){
            waiters.removeIf(w->w.future().isDone());
            if(closed||waiters.isEmpty())return;
            if(enabled&&System.nanoTime()-lastSample>STALE_NANOS){limit=0;healthy=0;pressureSamples=0;reducing=false;return;}
            while(active<limit&&!waiters.isEmpty()){
                int index=0;
                for(int i=0;i<waiters.size();i++)if(!waiters.get(i).background().getAsBoolean()){index=i;break;}
                var waiter=waiters.remove(index);active++;
                granted.add(Map.entry(waiter.future(),new Permit()));
            }
        }
        // Completing a future can execute its continuation: never do so while holding the gate.
        for(var grant:granted)if(!grant.getKey().complete(grant.getValue()))grant.getValue().close();
    }
    public TurboLoadGate(int workers,boolean enabled,int cpuLimit,long now){
        this(workers,enabled,cpuLimit,40,50,now);
    }
    public TurboLoadGate(int workers,boolean enabled,int cpuLimit,double msptLimit,double msptPause,long now){
        this(workers,workers,enabled,cpuLimit,msptLimit,msptPause,now);
    }

    public TurboLoadGate(int workers,int initial,boolean enabled,int cpuLimit,double msptLimit,double msptPause,long now){
        if(workers<1||initial<1||initial>workers||cpuLimit<0||cpuLimit>100
                ||!Double.isFinite(msptLimit)||!Double.isFinite(msptPause)
                ||msptLimit<=0||msptPause<msptLimit)throw new IllegalArgumentException();
        this.maximum=workers;this.enabled=enabled;this.cpuLimit=cpuLimit;
        this.msptLimit=msptLimit;this.msptPause=msptPause;
        this.limit=enabled?initial:workers;this.lastSample=now;
    }
    /** Called from the monitor, never from inside a held region or queue lock. */
    public void observe(long now,double cpuPercent,double delayMs){
        observe(now,cpuPercent,delayMs,-1,0);
    }
    public void observe(long now,double cpuPercent,double delayMs,double measuredMspt,int playerSamples){
        synchronized(this){observeLocked(now,cpuPercent,delayMs,measuredMspt,playerSamples);}
        drain();
    }
    private void observeLocked(long now,double cpuPercent,double delayMs,double measuredMspt,int playerSamples){
        if(closed||now<lastSample)return;
        lastSample=now;
        cpu=Double.isFinite(cpuPercent)&&cpuPercent>=0&&cpuPercent<=100?cpuPercent:-1;
        delay=Double.isFinite(delayMs)&&delayMs>=0?delayMs:0;
        mspt=Double.isFinite(measuredMspt)&&measuredMspt>=0?measuredMspt:-1;
        sampledPlayers=Math.max(0,playerSamples);
        if(!enabled)return;
        if(delay>=300||mspt>=msptPause){
            limit=0;healthy=0;pressureSamples=0;reducing=false;return;
        }
        boolean pressured=delay>=150||mspt>=msptLimit||(cpuLimit>0&&cpu>=cpuLimit);
        if(pressured){
            healthy=0;
            // Cut admission immediately on a new pressure episode, then halve again if
            // pressure persists for three samples. Existing tasks finish; never increase here.
            if(!reducing||++pressureSamples>=SAMPLES_TO_CHANGE){
                int floor=Math.min(2,maximum);
                if(limit>floor)limit=Math.max(floor,limit/2);
                pressureSamples=0;
            }
            reducing=true;
            return;
        }
        reducing=false;pressureSamples=0;
        // Hysteresis: recover gradually after three healthy samples, not after one fast tick.
        // When CPU or MSPT measurements are unavailable, keep the existing fallback guards.
        boolean cool=delay<=80&&(cpuLimit==0||cpu<0||cpu<=Math.max(0,cpuLimit-10))
                &&(mspt<0||mspt<=Math.max(0,msptLimit-5));
        if(limit<maximum&&cool){
            if(++healthy>=SAMPLES_TO_CHANGE){limit++;healthy=0;notifyAll();}
        }
        else healthy=0;
    }
    public synchronized boolean tryAcquire(long now){
        if(closed)return false;
        if(enabled&&now-lastSample>STALE_NANOS){limit=0;healthy=0;pressureSamples=0;reducing=false;return false;}
        if(active>=limit)return false;
        active++;return true;
    }

    /**
     * Wait for admission after the bounded work queue has accepted a request, instead of
     * rejecting that request just because all currently allowed workers are occupied.
     * Only call from a generation worker, without holding a region, queue or database lock.
     * The monitor owns recovery from overload/stale samples; no timeout permits generation.
     */
    public synchronized void acquireInterruptibly() throws InterruptedException {
        for(;;){
            if(Thread.interrupted())throw new InterruptedException("Turbo admission interrupted");
            if(closed)throw new CancellationException("Turbo admission closed");
            if(tryAcquire(System.nanoTime()))return;
            wait();
        }
    }

    public void release(){
        synchronized(this){
            if(active<=0)throw new IllegalStateException("Unbalanced Turbo admission");
            active--;notifyAll();
        }
        drain();
    }
    public synchronized Status status(){return new Status(limit,active,cpu,delay,mspt,sampledPlayers,enabled);}

    /** Cancel waiting requests; already admitted work retains its balanced release. */
    @Override public void close(){
        List<Waiter> cancelled;
        synchronized(this){
            if(closed)return;
            closed=true;limit=0;cancelled=new ArrayList<>(waiters);waiters.clear();notifyAll();
        }
        cancelled.forEach(w->w.future().completeExceptionally(new CancellationException("Turbo admission closed")));
    }
}
