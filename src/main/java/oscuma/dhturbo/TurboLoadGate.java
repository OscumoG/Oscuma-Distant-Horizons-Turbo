package oscuma.dhturbo;

/** Admission control for new work only. Time is monotonic; callers never block a region tick.
 * CPU pressure reduces concurrency, scheduler delay can stop it. Cache hits bypass admission.
 * These are pressure signals, not a measurement of per-region MSPT.
 */
public final class TurboLoadGate {
    public static final long STALE_NANOS=3_000_000_000L;
    public record Status(int limit,int active,double cpuPercent,double delayMs,boolean enabled){}
    private final int maximum,cpuLimit;
    private final boolean enabled;
    private int limit,active,healthy;
    private long lastSample;
    private double cpu=-1,delay;
    public TurboLoadGate(int workers,boolean enabled,int cpuLimit,long now){
        if(workers<1||cpuLimit<0||cpuLimit>100)throw new IllegalArgumentException();
        this.maximum=workers;this.enabled=enabled;this.cpuLimit=cpuLimit;
        this.limit=workers;this.lastSample=now;
    }
    /** Called from the monitor, never from inside a held region or queue lock. */
    public synchronized void observe(long now,double cpuPercent,double delayMs){
        if(!enabled)return;
        if(now<lastSample)return;
        lastSample=now;
        cpu=Double.isFinite(cpuPercent)&&cpuPercent>=0&&cpuPercent<=100?cpuPercent:-1;
        delay=Double.isFinite(delayMs)&&delayMs>=0?delayMs:0;
        int desired=delay>=300?0:(delay>=150||(cpuLimit>0&&cpu>=cpuLimit))?Math.max(1,maximum/2):maximum;
        if(desired<limit){limit=desired;healthy=0;return;}
        // Hysteresis: recover gradually after three healthy samples, not after one fast tick.
        boolean cool=delay<=80&&(cpuLimit==0||cpu<0||cpu<=Math.max(0,cpuLimit-10));
        if(desired>limit&&cool){if(++healthy>=3){limit++;healthy=0;}}
        else healthy=0;
    }
    public synchronized boolean tryAcquire(long now){
        if(enabled&&now-lastSample>STALE_NANOS){limit=0;healthy=0;return false;}
        if(active>=limit)return false;
        active++;return true;
    }
    public synchronized void release(){
        if(active<=0)throw new IllegalStateException("Unbalanced Turbo admission");
        active--;
    }
    public synchronized Status status(){return new Status(limit,active,cpu,delay,enabled);}
}
