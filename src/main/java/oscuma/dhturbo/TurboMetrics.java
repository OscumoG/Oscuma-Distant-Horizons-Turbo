package oscuma.dhturbo;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/** Bounded, allocation-light aggregate timings. Counts are sections, never client chunks/s. */
public final class TurboMetrics {
    public enum Phase { BORDER, SOURCES, DATABASE_READ, ADMISSION, SNAPSHOTS, SAMPLE, ENCODE, DATABASE_WRITE, REQUEST }
    private static final class Counter { final LongAdder calls=new LongAdder(),nanos=new LongAdder(),errors=new LongAdder(); }
    private final EnumMap<Phase,Counter> phases=new EnumMap<>(Phase.class);
    private final LongAdder requests=new LongAdder(),background=new LongAdder(),generated=new LongAdder(),sqliteHits=new LongAdder(),bytes=new LongAdder();
    private final LongAdder[] detail={new LongAdder(),new LongAdder(),new LongAdder()};
    public record Timing(long calls,double totalMs,double meanMs,long errors){}
    public record Stats(long requests,long background,long generated,long sqliteHits,long bytes,long detail6,long detail7,long detail8,Map<String,Timing> phases){}
    public TurboMetrics(){for(var phase:Phase.values())phases.put(phase,new Counter());}
    public void request(int level,boolean prefetch){requests.increment();if(prefetch)background.increment();if(level>=6&&level<=8)detail[level-6].increment();}
    public void generated(){generated.increment();}
    public void sqliteHit(){sqliteHits.increment();}
    public void delivered(int size){bytes.add(size);}
    public void record(Phase phase,long started,Throwable failure){var c=phases.get(phase);c.calls.increment();c.nanos.add(Math.max(0,System.nanoTime()-started));if(failure!=null)c.errors.increment();}
    public <T> T measure(Phase phase,Supplier<T> supplier){long start=System.nanoTime();try{T result=supplier.get();record(phase,start,null);return result;}catch(Throwable failure){record(phase,start,failure);throw failure;}}
    public <T> CompletableFuture<T> time(Phase phase,Supplier<CompletableFuture<T>> supplier){
        long start=System.nanoTime();
        try{
            var future=Objects.requireNonNull(supplier.get());
            // Observe the source without wrapping it: cancellation must still reach an admission waiter.
            future.whenComplete((value,error)->record(phase,start,error));
            return future;
        }
        catch(Throwable failure){record(phase,start,failure);return CompletableFuture.failedFuture(failure);}
    }
    public Stats stats(){
        var values=new LinkedHashMap<String,Timing>();
        phases.forEach((phase,c)->{long calls=c.calls.sum();double total=c.nanos.sum()/1e6;values.put(phase.name(),new Timing(calls,total,calls==0?0:total/calls,c.errors.sum()));});
        return new Stats(requests.sum(),background.sum(),generated.sum(),sqliteHits.sum(),bytes.sum(),detail[0].sum(),detail[1].sum(),detail[2].sum(),Collections.unmodifiableMap(values));
    }
}
