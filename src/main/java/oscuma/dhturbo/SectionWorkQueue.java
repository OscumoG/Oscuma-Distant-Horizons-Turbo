package oscuma.dhturbo;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.function.Predicate;
import java.util.function.LongSupplier;

/** Bounded deduplication and disposable cache; no blocking or callbacks while holding the monitor. */
public final class SectionWorkQueue<K,V> implements AutoCloseable {
    private static final class Entry<V> {
        final CompletableFuture<V> result=new CompletableFuture<>();
        boolean dirty;
        // -1 is unclassified/non-Turbo; 16-bit masks identify complete leaf snapshots.
        int sourceMask=-1;
    }
    private record Cached<V>(V value,long weight,long time,int sourceMask) {}
    private record Recent(long time,int sourceMask) {}
    private final Map<K,Entry<V>> pending=new HashMap<>();
    private final LinkedHashMap<K,Cached<V>> cache=new LinkedHashMap<>(16,.75f,true);
    // Keep small keys after data eviction or invalidation so refreshed synthetic LODs can be pushed.
    private static final int RECENT_LIMIT = 16384;
    private static final long RECENT_TTL = Duration.ofHours(1).toNanos();
    private final LinkedHashMap<K,Recent> recent=new LinkedHashMap<>(16,.75f,true);
    // Cache only this typed, expected refusal. Never cache IO failures, pressure, or cancellations.
    private record Blocked(ProtectedChunkException reason,long time) {}
    public record RejectionStats(long protectedSections,long backoffHits,int cachedRejections) {}
    private final LinkedHashMap<K,Blocked> blocked=new LinkedHashMap<>(16,.75f,true);
    private final int maxBlocked;
    private final long blockedTtl;
    private final LongSupplier blockedClock;
    private long protectedSections,backoffHits;
    private final ThreadPoolExecutor executor;
    private final int maxPending,maxEntries;
    private final long maxBytes,ttlNanos;
    private final ToLongFunction<V> weigh;
    private long bytes;
    private boolean closed;

    public SectionWorkQueue(int workers,int maxPending,int maxEntries,long maxBytes,Duration ttl,ToLongFunction<V> weigh) {
        this(workers,maxPending,maxEntries,maxBytes,ttl,weigh,8192,Duration.ofSeconds(30),System::nanoTime);
    }

    SectionWorkQueue(int workers,int maxPending,int maxEntries,long maxBytes,Duration ttl,ToLongFunction<V> weigh,
                     int maxBlocked,Duration blockedTtl,LongSupplier blockedClock) {
        if(workers<1||maxPending<workers||maxEntries<1||maxBytes<1||ttl.isZero()||ttl.isNegative()
                ||maxBlocked<1||blockedTtl.isZero()||blockedTtl.isNegative())throw new IllegalArgumentException();
        this.maxPending=maxPending;this.maxEntries=maxEntries;this.maxBytes=maxBytes;this.ttlNanos=ttl.toNanos();this.weigh=Objects.requireNonNull(weigh);
        this.maxBlocked=maxBlocked;this.blockedTtl=blockedTtl.toNanos();this.blockedClock=Objects.requireNonNull(blockedClock);
        executor=new ThreadPoolExecutor(workers,workers,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(maxPending),r->{
            Thread t=new Thread(()->{TurboWorkerPriority.lowerNativePriority();r.run();},"OscumaDH-Turbo");
            t.setDaemon(true);t.setPriority(Thread.MIN_PRIORITY);return t;
        });
    }
    public CompletableFuture<V> submit(K key,Supplier<V> task) {
        Entry<V> entry;
        synchronized(this) {
            if(closed)return CompletableFuture.failedFuture(new RejectedExecutionException("Closed"));
            Cached<V> hit=cache.get(key);
            if(hit!=null){if(System.nanoTime()-hit.time()<ttlNanos){remember(key,hit.sourceMask());return CompletableFuture.completedFuture(hit.value());}remove(key);}
            Blocked refused=blocked.get(key);
            if(refused!=null){
                if(blockedClock.getAsLong()-refused.time()<blockedTtl){
                    backoffHits++;
                    return CompletableFuture.failedFuture(refused.reason());
                }
                blocked.remove(key);
            }
            entry=pending.get(key);
            if(entry!=null)return entry.result.copy();
            if(pending.size()>=maxPending)return CompletableFuture.failedFuture(new RejectedExecutionException("Turbo busy"));
            entry=new Entry<>();pending.put(key,entry);
        }
        final Entry<V> e=entry;
        try {executor.execute(()->run(key,e,task));}catch(RejectedExecutionException ex){finish(key,e,null,ex);}
        return e.result.copy();
    }
    private void run(K key,Entry<V> e,Supplier<V> task){
        V value=null;Throwable error=null;
        try{value=Objects.requireNonNull(task.get());}catch(Throwable ex){error=ex;}
        finish(key,e,value,error);
    }
    private void finish(K key,Entry<V> e,V value,Throwable error){
        synchronized(this){
            if(pending.get(key)!=e)return;
            pending.remove(key);
            if(closed||e.dirty)error=new CancellationException("Section changed or unloaded");
            if(error instanceof ProtectedChunkException refusal){
                protectedSections++;
                blocked.put(key,new Blocked(refusal,blockedClock.getAsLong()));
                while(blocked.size()>maxBlocked)blocked.remove(blocked.keySet().iterator().next());
            }
            if(error==null){
                blocked.remove(key);
                try {
                    long w=weigh.applyAsLong(value);
                    if(w<0)throw new IllegalArgumentException("Negative cache weight");
                    if(w<=maxBytes){
                        remove(key);
                        while(!cache.isEmpty()&&(cache.size()>=maxEntries||bytes>maxBytes-w))remove(cache.keySet().iterator().next());
                        cache.put(key,new Cached<>(value,w,System.nanoTime(),e.sourceMask));bytes+=w;
                    }
                    remember(key,e.sourceMask);
                }catch(Throwable ex){error=ex;}
            }
        }
        if(error==null)e.result.complete(value);else e.result.completeExceptionally(error);
    }
    public synchronized RejectionStats rejectionStats(){
        long now=blockedClock.getAsLong();
        blocked.entrySet().removeIf(e->now-e.getValue().time()>=blockedTtl);
        return new RejectionStats(protectedSections,backoffHits,blocked.size());
    }

    private void remember(K key,int sourceMask){
        recent.put(key,new Recent(System.nanoTime(),sourceMask));
        while(recent.size()>RECENT_LIMIT)recent.remove(recent.keySet().iterator().next());
    }
    public synchronized boolean wasRecentlyBuilt(K key){
        Recent entry=recent.get(key);
        if(entry==null)return false;
        if(System.nanoTime()-entry.time()>=RECENT_TTL){recent.remove(key);return false;}
        return !closed;
    }

    /** Register source classification before capturing snapshots, retained atomically on publication. */
    public synchronized void recordSources(K key,int realMask){
        if(realMask<0||realMask>0xffff)throw new IllegalArgumentException("Invalid source mask");
        Entry<V> entry=pending.get(key);
        if(entry==null||closed||entry.dirty)throw new CancellationException("Section changed or unloaded");
        entry.sourceMask=realMask;
    }

    private static boolean predicted(int mask,int bit){return mask>=0&&(mask&bit)==0;}

    /**
     * A completed existing chunk can be loaded after a PARTIAL prediction. Only invalidate
     * predictions of that chunk, not a worker's own load of an already-complete snapshot.
     * Unclassified workers still verify all sources after encoding.
     */
    public synchronized boolean invalidatePrediction(K key,int bit){
        if(closed)return false;
        if(bit<=0||bit>0x8000||Integer.bitCount(bit)!=1)throw new IllegalArgumentException("Invalid source bit");
        blocked.remove(key);
        Entry<V> entry=pending.get(key);
        if(entry!=null&&predicted(entry.sourceMask,bit))entry.dirty=true;
        Cached<V> hit=cache.get(key);
        boolean invalidated=hit!=null&&predicted(hit.sourceMask(),bit);
        if(invalidated)remove(key);
        // A previously delivered/evicted prediction still needs a real-time refresh.
        return invalidated||(wasRecentlyBuilt(key)&&predicted(recent.get(key).sourceMask(),bit));
    }
    /** Identity check for a previously built value: stale data must not be pushed after invalidation. */
    public synchronized boolean isCurrentValue(K key,V value){
        Cached<V> hit=cache.get(key);
        return !closed&&hit!=null&&hit.value()==value&&System.nanoTime()-hit.time()<ttlNanos;
    }
    private void remove(K key){Cached<V> old=cache.remove(key);if(old!=null)bytes-=old.weight();}
    public synchronized void invalidate(K key){remove(key);blocked.remove(key);Entry<V> e=pending.get(key);if(e!=null)e.dirty=true;}
    public synchronized void invalidateMatching(Predicate<K> match){
        new ArrayList<>(cache.keySet()).stream().filter(match).forEach(this::remove);
        recent.keySet().removeIf(match);
        blocked.keySet().removeIf(match);
        pending.forEach((k,v)->{if(match.test(k))v.dirty=true;});
    }
    @Override public void close(){
        List<Entry<V>> abandoned;
        synchronized(this){if(closed)return;closed=true;abandoned=new ArrayList<>(pending.values());pending.clear();cache.clear();recent.clear();blocked.clear();bytes=0;}
        executor.shutdownNow();abandoned.forEach(e->e.result.completeExceptionally(new CancellationException("Turbo disabled")));
    }
}
