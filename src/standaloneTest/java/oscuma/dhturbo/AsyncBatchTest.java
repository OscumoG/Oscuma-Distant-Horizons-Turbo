package oscuma.dhturbo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class AsyncBatchTest {
    private static void check(boolean ok){if(!ok)throw new AssertionError();}

    public static void main(String[] args)throws Exception{
        boundedAndOrdered();
        concurrentCompletions();
        synchronousCompletions();
        failuresAndCancellation();
        interruptedLaunch();
        System.out.println("PASS: async batch 16/4 launches in parallel, caps concurrency, preserves order, handles synchronous completion/throw, failure, cancel and interruption");
    }

    private static void boundedAndOrdered()throws Exception{
        var inputs=inputs(16);
        var launched=new AtomicInteger();var active=new AtomicInteger();var peak=new AtomicInteger();
        var result=AsyncBatch.map(16,4,index->{
            check(index==launched.getAndIncrement());
            peak.accumulateAndGet(active.incrementAndGet(),Math::max);
            return inputs.get(index).whenComplete((value,error)->active.decrementAndGet());
        });
        // All four actions start before any action completes; no polling task is involved.
        check(launched.get()==4&&active.get()==4&&!result.isDone());
        for(int first=0;first<16;first+=4){
            for(int i=first+3;i>=first;i--){
                check(inputs.get(i).complete(i));
                check(active.get()<=4);
            }
            check(launched.get()==Math.min(16,first+8));
        }
        List<Integer> values=result.get(3,TimeUnit.SECONDS);
        check(values.size()==16&&peak.get()==4&&active.get()==0);
        for(int i=0;i<16;i++)check(values.get(i)==i);
        try{values.add(17);throw new AssertionError("Mutable result");}
        catch(UnsupportedOperationException expected){}
    }

    private static void concurrentCompletions()throws Exception{
        var executor=Executors.newFixedThreadPool(4);
        try{
            var active=new AtomicInteger();var peak=new AtomicInteger();
            var result=AsyncBatch.map(512,7,index->{
                peak.accumulateAndGet(active.incrementAndGet(),Math::max);
                return CompletableFuture.supplyAsync(()->index,executor)
                        .whenComplete((value,error)->active.decrementAndGet());
            });
            var values=result.get(3,TimeUnit.SECONDS);
            for(int i=0;i<512;i++)check(values.get(i)==i);
            check(peak.get()<=7&&active.get()==0);
        }finally{executor.shutdownNow();check(executor.awaitTermination(3,TimeUnit.SECONDS));}
    }

    private static void synchronousCompletions()throws Exception{
        check(AsyncBatch.map(0,4,index->{throw new AssertionError("Empty batch launched");}).join().isEmpty());
        var values=AsyncBatch.map(100_000,4,CompletableFuture::completedFuture).get(3,TimeUnit.SECONDS);
        check(values.size()==100_000&&values.get(99_999)==99_999);
        var nullable=AsyncBatch.<Integer>map(2,4,index->CompletableFuture.completedFuture(null)).join();
        check(nullable.size()==2&&nullable.get(0)==null&&nullable.get(1)==null);
        try{AsyncBatch.map(-1,4,CompletableFuture::completedFuture);throw new AssertionError();}
        catch(IllegalArgumentException expected){}
        try{AsyncBatch.map(1,0,CompletableFuture::completedFuture);throw new AssertionError();}
        catch(IllegalArgumentException expected){}
    }

    private static void failuresAndCancellation()throws Exception{
        var inputs=inputs(16);var launched=new AtomicInteger();
        var result=AsyncBatch.map(16,4,index->{launched.incrementAndGet();return inputs.get(index);});
        var failure=new IllegalStateException("Snapshot unavailable");
        inputs.get(0).completeExceptionally(failure);
        check(error(result)==failure&&launched.get()==4);
        for(int i=1;i<4;i++)check(inputs.get(i).isCancelled());
        for(int i=4;i<16;i++)check(!inputs.get(i).isDone());

        var cancelledInputs=inputs(16);var cancelledLaunches=new AtomicInteger();
        var cancelled=AsyncBatch.map(16,4,index->{cancelledLaunches.incrementAndGet();return cancelledInputs.get(index);});
        check(cancelled.cancel(false));
        check(cancelled.isCancelled()&&cancelledLaunches.get()==4);
        for(int i=0;i<4;i++)check(cancelledInputs.get(i).isCancelled());
        for(int i=4;i<16;i++)check(!cancelledInputs.get(i).isDone());

        var thrownInputs=inputs(16);var thrownLaunches=new AtomicInteger();
        var thrown=AsyncBatch.map(16,4,index->{
            thrownLaunches.incrementAndGet();
            if(index==2)throw failure;
            return thrownInputs.get(index);
        });
        check(error(thrown)==failure&&thrownLaunches.get()==3);
        check(thrownInputs.get(0).isCancelled()&&thrownInputs.get(1).isCancelled());
        check(error(AsyncBatch.map(2,2,index->null)) instanceof NullPointerException);
    }

    private static void interruptedLaunch()throws Exception{
        var observed=new CompletableFuture<Boolean>();
        var thread=new Thread(()->{
            try{
                var launched=new AtomicInteger();
                Thread.currentThread().interrupt();
                var before=AsyncBatch.map(16,4,index->{launched.incrementAndGet();return new CompletableFuture<Integer>();});
                check(before.isCancelled()&&Thread.currentThread().isInterrupted()&&launched.get()==0);
                Thread.interrupted();
                var during=AsyncBatch.map(16,4,index->{
                    launched.incrementAndGet();Thread.currentThread().interrupt();
                    return CompletableFuture.completedFuture(index);
                });
                check(during.isCancelled()&&Thread.currentThread().isInterrupted()&&launched.get()==1);
                observed.complete(true);
            }catch(Throwable failure){observed.completeExceptionally(failure);}
            finally{Thread.interrupted();}
        },"AsyncBatchTest-interruption");
        thread.setDaemon(true);thread.start();
        check(observed.get(3,TimeUnit.SECONDS));
        thread.join(3000);check(!thread.isAlive());
    }

    private static Throwable error(CompletableFuture<?> future)throws Exception{
        try{future.get(3,TimeUnit.SECONDS);throw new AssertionError("Expected failure");}
        catch(ExecutionException expected){return expected.getCause();}
        catch(CancellationException expected){return expected;}
    }

    private static List<CompletableFuture<Integer>> inputs(int count){
        var result=new ArrayList<CompletableFuture<Integer>>(count);
        for(int i=0;i<count;i++)result.add(new CompletableFuture<>());
        return result;
    }
}
