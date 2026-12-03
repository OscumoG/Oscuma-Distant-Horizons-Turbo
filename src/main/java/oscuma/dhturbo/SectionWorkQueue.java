package oscuma.dhturbo;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.function.Predicate;

/** Bounded deduplication and disposable cache; no blocking or callbacks while holding the monitor. */
public final class SectionWorkQueue<K,V> implements AutoCloseable {
    private static final class Entry<V> {
        final CompletableFuture<V> result=new CompletableFuture<>();
        boolean dirty;
    }
    private record Cached<V>(V value,long weight,long time) {}
    private final Map<K,Entry<V>> pending=new HashMap<>();
    private final LinkedHashMap<K,Cached<V>> cache=new LinkedHashMap<>(16,.75f,true);
    // Keep small keys after data eviction or invalidation so refreshed synthetic LODs can be pushed.
    private static final int RECENT_LIMIT = 16384;
    private static final long RECENT_TTL = Duration.ofHours(1).toNanos();
    private final LinkedHashMap<K,Long> recent=new LinkedHashMap<>(16,.75f,true);
    private final ThreadPoolExecutor executor;
    private final int maxPending,maxEntries;
    private final long maxBytes,ttlNanos;
    private final ToLongFunction<V> weigh;
    private long bytes;
    private boolean closed;

    public SectionWorkQueue(int workers,int maxPending,int maxEntries,long maxBytes,Duration ttl,ToLongFunction<V> weigh) {
        if(workers<1||maxPending<workers||maxEntries<1||maxBytes<1||ttl.isZero()||ttl.isNegative())throw new IllegalArgumentException();
        this.maxPending=maxPending;this.maxEntries=maxEntries;this.maxBytes=maxBytes;this.ttlNanos=ttl.toNanos();this.weigh=Objects.requireNonNull(weigh);
        executor=new ThreadPoolExecutor(workers,workers,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(maxPending),r->{
            Thread t=new Thread(r,"OscumaDH-Turbo");t.setDaemon(true);return t;
        });
    }
    public CompletableFuture<V> submit(K key,Supplier<V> task) {
        Entry<V> entry;
        synchronized(this) {
            if(closed)return CompletableFuture.failedFuture(new RejectedExecutionException("Closed"));
            Cached<V> hit=cache.get(key);
            if(hit!=null){if(System.nanoTime()-hit.time()<ttlNanos){remember(key);return CompletableFuture.completedFuture(hit.value());}remove(key);}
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
            if(error==null){
                try {
                    long w=weigh.applyAsLong(value);
                    if(w<0)throw new IllegalArgumentException("Negative cache weight");
                    if(w<=maxBytes){
                        remove(key);
                        while(!cache.isEmpty()&&(cache.size()>=maxEntries||bytes>maxBytes-w))remove(cache.keySet().iterator().next());
                        cache.put(key,new Cached<>(value,w,System.nanoTime()));bytes+=w;
                    }
                    remember(key);
                }catch(Throwable ex){error=ex;}
            }
        }
        if(error==null)e.result.complete(value);else e.result.completeExceptionally(error);
    }
    private void remember(K key){
        recent.put(key,System.nanoTime());
        while(recent.size()>RECENT_LIMIT)recent.remove(recent.keySet().iterator().next());
    }
    public synchronized boolean wasRecentlyBuilt(K key){
        Long time=recent.get(key);
        if(time==null)return false;
        if(System.nanoTime()-time>=RECENT_TTL){recent.remove(key);return false;}
        return !closed;
    }
    /** Identity check for a previously built value: stale data must not be pushed after invalidation. */
    public synchronized boolean isCurrentValue(K key,V value){
        Cached<V> hit=cache.get(key);
        return !closed&&hit!=null&&hit.value()==value&&System.nanoTime()-hit.time()<ttlNanos;
    }
    private void remove(K key){Cached<V> old=cache.remove(key);if(old!=null)bytes-=old.weight();}
    public synchronized void invalidate(K key){remove(key);Entry<V> e=pending.get(key);if(e!=null)e.dirty=true;}
    public synchronized void invalidateMatching(Predicate<K> match){
        new ArrayList<>(cache.keySet()).stream().filter(match).forEach(this::remove);
        recent.keySet().removeIf(match);
        pending.forEach((k,v)->{if(match.test(k))v.dirty=true;});
    }
    @Override public void close(){
        List<Entry<V>> abandoned;
        synchronized(this){if(closed)return;closed=true;abandoned=new ArrayList<>(pending.values());pending.clear();cache.clear();recent.clear();bytes=0;}
        executor.shutdownNow();abandoned.forEach(e->e.result.completeExceptionally(new CancellationException("Turbo disabled")));
    }
}
