package oscuma.dhturbo;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class TurboPipelineTest {
    private static void check(boolean value){if(!value)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        try(var gate=new TurboLoadGate(1,false,90,System.nanoTime())){
            var held=gate.acquireAsync(()->false).get(2,TimeUnit.SECONDS);
            var low=gate.acquireAsync(()->true);var high=gate.acquireAsync(()->false);
            check(!low.isDone()&&!high.isDone()&&gate.waiting()==2);
            held.close();var foreground=high.get(2,TimeUnit.SECONDS);
            check(!low.isDone()&&gate.status().active()==1);
            foreground.close();var background=low.get(2,TimeUnit.SECONDS);
            var cancelled=gate.acquireAsync(()->false);check(cancelled.cancel(false));
            background.close();background.close();check(gate.status().active()==0&&gate.waiting()==0);
            var first=gate.acquireAsync(()->false).join();var pending=gate.acquireAsync(()->false);
            gate.close();check(pending.isCompletedExceptionally());first.close();check(gate.status().active()==0);
        }
        // Timing must preserve cancellation of the source admission future, so invalid tickets leave no waiter.
        try(var gate=new TurboLoadGate(1,false,90,System.nanoTime())){
            var metrics=new TurboMetrics();var held=gate.acquireAsync(()->false).join();
            var timed=metrics.time(TurboMetrics.Phase.ADMISSION,()->gate.acquireAsync(()->false));
            check(gate.waiting()==1);check(timed.cancel(false));
            check(gate.waiting()==0&&gate.status().active()==1);
            held.close();check(gate.status().active()==0);
        }
        // An accepted cold request waiting for capacity must not starve a cached response.
        try(var gate=new TurboLoadGate(1,false,90,System.nanoTime());
            var queue=new SectionWorkQueue<String,String>(1,4,8,1024,Duration.ofMinutes(1),String::length)){
            var held=gate.acquireAsync(()->false).join();var started=new CountDownLatch(1);
            var cold=queue.submitAsync("cold",()->{started.countDown();return gate.acquireAsync(()->false)
                .thenCompose(permit->queue.compute("cold",()->"generated").whenComplete((value,error)->permit.close()));},false);
            check(started.await(2,TimeUnit.SECONDS));
            check(queue.submit("cached",()->"sqlite-hit").get(2,TimeUnit.SECONDS).equals("sqlite-hit"));
            check(!cold.isDone());held.close();check(cold.get(2,TimeUnit.SECONDS).equals("generated"));
            check(queue.submit("cached",()->{throw new AssertionError("RAM miss");}).join().equals("sqlite-hit"));
            check(queue.stats().cacheHits()==1&&gate.status().active()==0);
        }
        // A foreground duplicate promotes the same pending background result, without another build.
        try(var queue=new SectionWorkQueue<String,String>(1,4,8,1024,Duration.ofMinutes(1),String::length)){
            var build=new CompletableFuture<String>();var started=new CountDownLatch(1);
            var low=queue.submitAsync("same",()->{started.countDown();return build;},true);
            check(started.await(2,TimeUnit.SECONDS)&&queue.isBackground("same"));
            var high=queue.submitAsync("same",()->{throw new AssertionError("duplicate ran");},false);
            check(!queue.isBackground("same")&&queue.stats().background()==0);
            build.complete("one");check(low.get(2,TimeUnit.SECONDS).equals(high.get(2,TimeUnit.SECONDS)));
        }
        // A foreground join promotes an already-queued Work and retains its original FIFO age.
        try(var queue=new SectionWorkQueue<String,String>(1,8,8,1024,Duration.ofMinutes(1),String::length)){
            var occupied=new CountDownLatch(1);var release=new CountDownLatch(1);var order=new ArrayList<String>();
            var blocker=queue.submit("blocker",()->{
                occupied.countDown();try{release.await();}catch(InterruptedException e){throw new CancellationException();}return "done";
            });
            check(occupied.await(2,TimeUnit.SECONDS));
            var low=queue.submitAsync("promoted",()->{order.add("promoted");return CompletableFuture.completedFuture("one");},true);
            var later=queue.submit("later",()->{order.add("later");return "two";});
            var high=queue.submitAsync("promoted",()->{throw new AssertionError("duplicate ran");},false);
            release.countDown();blocker.get(2,TimeUnit.SECONDS);later.get(2,TimeUnit.SECONDS);
            check(low.get(2,TimeUnit.SECONDS).equals(high.get(2,TimeUnit.SECONDS)));
            check(order.equals(List.of("promoted","later")));
        }
        // Reinserted compute continuations retain their close hook and never execute after shutdown.
        try(var promotedQueue=new SectionWorkQueue<String,String>(1,8,8,1024,Duration.ofMinutes(1),String::length)){
            var trigger=new CompletableFuture<Void>();var ready=new CountDownLatch(1);var occupied=new CountDownLatch(1);
            var ran=new AtomicBoolean();var computation=new AtomicReference<CompletableFuture<String>>();
            var low=promotedQueue.submitAsync("promoted",()->{
                ready.countDown();return trigger.thenCompose(ignored->{
                    var future=promotedQueue.compute("promoted",()->{ran.set(true);return "unexpected";});
                    computation.set(future);return future;
                });
            },true);
            check(ready.await(2,TimeUnit.SECONDS));
            promotedQueue.submit("blocker",()->{
                occupied.countDown();try{new CountDownLatch(1).await();}catch(InterruptedException expected){return "interrupted";}return "unexpected";
            });
            check(occupied.await(2,TimeUnit.SECONDS));trigger.complete(null);
            var high=promotedQueue.submitAsync("promoted",()->{throw new AssertionError("duplicate ran");},false);
            promotedQueue.close();
            check(low.isCompletedExceptionally()&&high.isCompletedExceptionally());
            check(computation.get().isCompletedExceptionally()&&!ran.get());
            check(promotedQueue.submit("closed",()->"unexpected").isCompletedExceptionally());
        }
        // Shutdown completes accepted asynchronous requests rather than leaving callers hanging.
        var queue=new SectionWorkQueue<String,String>(1,4,8,1024,Duration.ofMinutes(1),String::length);
        var started=new CountDownLatch(1);var never=new CompletableFuture<String>();
        var pending=queue.submitAsync("pending",()->{started.countDown();return never;},false);
        check(started.await(2,TimeUnit.SECONDS));queue.close();check(pending.isCompletedExceptionally());
        never.complete("late");check(queue.stats().pending()==0);
        System.out.println("PASS: async admission, foreground priority, cancellation, free cache lane, promotion, bounded pipeline shutdown");
    }
}
