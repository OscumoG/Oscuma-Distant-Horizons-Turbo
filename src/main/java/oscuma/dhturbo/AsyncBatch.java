package oscuma.dhturbo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntFunction;

/** Bounded asynchronous mapping; actions must initiate work without blocking their caller. */
public final class AsyncBatch {
    private AsyncBatch() {}

    /**
     * Starts at most {@code concurrency} actions at a time, returning values in input order.
     * No worker or polling loop is used while actions are incomplete. Cancelling the result
     * or failing an action stops further admissions and best-effort cancels in-flight futures.
     * An action already admitted concurrently with cancellation may still have started.
     */
    public static <T> CompletableFuture<List<T>> map(
            int count,int concurrency,IntFunction<CompletableFuture<T>> action) {
        if(count<0||concurrency<1)throw new IllegalArgumentException("Invalid async batch bounds");
        Objects.requireNonNull(action,"action");
        if(count==0)return CompletableFuture.completedFuture(List.of());
        var batch=new Batch<T>(count,Math.min(count,concurrency),action);
        batch.drain();
        return batch.result;
    }

    private static final class Batch<T> {
        private final int count,concurrency;
        private final IntFunction<CompletableFuture<T>> action;
        private final List<T> values;
        private final Map<Integer,CompletableFuture<T>> inFlight=new HashMap<>();
        private final CompletableFuture<List<T>> result=new CompletableFuture<>();
        private int next,running,completed;
        private boolean draining;

        private Batch(int count,int concurrency,IntFunction<CompletableFuture<T>> action) {
            this.count=count;this.concurrency=concurrency;this.action=action;
            this.values=new ArrayList<>(Collections.nCopies(count,null));
            result.whenComplete((ignored,error)->{
                if(error!=null)cancelInFlight();
            });
        }

        /** One caller pumps launches; synchronous completions only update state, never recurse. */
        private void drain() {
            synchronized(this){
                if(draining||result.isDone())return;
                draining=true;
            }
            for(;;){
                int index;
                synchronized(this){
                    if(result.isDone()||running>=concurrency||next==count){
                        // Reset under the same lock as the capacity check to avoid lost wakeups.
                        draining=false;
                        return;
                    }
                    index=next++;running++;
                }
                if(Thread.currentThread().isInterrupted()){
                    result.completeExceptionally(new CancellationException("Async batch interrupted"));
                    continue;
                }
                if(result.isDone())continue;
                try{
                    CompletableFuture<T> future=Objects.requireNonNull(action.apply(index),"Action future");
                    boolean stop;
                    synchronized(this){
                        stop=result.isDone();
                        if(!stop)inFlight.put(index,future);
                    }
                    if(stop){future.cancel(false);continue;}
                    future.whenComplete((value,error)->finished(index,value,error));
                }catch(Throwable failure){
                    result.completeExceptionally(failure);
                }
            }
        }

        private void finished(int index,T value,Throwable error) {
            if(error!=null){result.completeExceptionally(error);return;}
            List<T> ready=null;
            synchronized(this){
                if(result.isDone())return;
                inFlight.remove(index);
                values.set(index,value);
                running--;
                if(++completed==count)ready=Collections.unmodifiableList(new ArrayList<>(values));
            }
            if(ready!=null)result.complete(ready);
            else drain();
        }

        private void cancelInFlight() {
            List<CompletableFuture<T>> pending;
            synchronized(this){
                pending=new ArrayList<>(inFlight.values());
                inFlight.clear();
            }
            for(var future:pending)future.cancel(false);
        }
    }
}
