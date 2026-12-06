package oscuma.dhturbo;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class SectionWorkQueueTest {
    static void check(boolean yes){if(!yes)throw new AssertionError();}
    static void await(CountDownLatch latch){try{check(latch.await(5,TimeUnit.SECONDS));}catch(InterruptedException e){Thread.currentThread().interrupt();throw new CancellationException();}}
    static void fails(CompletableFuture<?> f,Class<? extends Throwable> type){
        try{f.get(5,TimeUnit.SECONDS);throw new AssertionError("Expected failure");}catch(ExecutionException e){check(type.isInstance(e.getCause()));}
        catch(CancellationException e){check(type.isInstance(e));}catch(Exception e){throw new AssertionError(e);}
    }
    private static void testProtectedBackoff()throws Exception{
        var clock=new java.util.concurrent.atomic.AtomicLong(100);
        var attempts=new AtomicInteger();
        try(var queue=new SectionWorkQueue<String,String>(1,2,2,8,Duration.ofMinutes(5),String::length,
                2,Duration.ofSeconds(30),clock::get)){
            java.util.function.Supplier<String> protectedWork=()->{
                attempts.incrementAndGet();throw new ProtectedChunkException("OUTDATED");
            };
            fails(queue.submit("old",protectedWork),ProtectedChunkException.class);
            for(int i=0;i<1000;i++)fails(queue.submit("old",protectedWork),ProtectedChunkException.class);
            check(attempts.get()==1&&queue.rejectionStats().protectedSections()==1
                &&queue.rejectionStats().backoffHits()==1000&&queue.rejectionStats().cachedRejections()==1);
            check(!queue.wasRecentlyBuilt("old"));
            // Full chunk load invalidates the refusal, without pretending an unserved tile was pushed.
            check(!queue.invalidatePrediction("old",1));
            check(queue.submit("old",()->"real").get().equals("real"));
            queue.invalidate("old");fails(queue.submit("old",protectedWork),ProtectedChunkException.class);
            clock.addAndGet(Duration.ofSeconds(30).toNanos());
            check(queue.submit("old",()->"real").get().equals("real"));
            for(String k:new String[]{"a","b","c"})fails(queue.submit(k,protectedWork),ProtectedChunkException.class);
            check(queue.rejectionStats().cachedRejections()==2);
            check(queue.submit("a",()->"new").get().equals("new"));
            queue.invalidateMatching(k->k.equals("b"));
            check(queue.submit("b",()->"new").get().equals("new"));
            // A real failure must not be mistaken for a protected refusal.
            fails(queue.submit("io",()->{throw new IllegalStateException("unexpected");}),IllegalStateException.class);
            check(queue.submit("io",()->"ok").get().equals("ok"));
        }
        System.out.println("PASS: 1000 protected retries caused one worker attempt; TTL, bounds, full-load invalidation and unexpected failures checked");
    }

    public static void main(String[] args)throws Exception{
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var calls=new AtomicInteger();
        try(var queue=new SectionWorkQueue<String,String>(1,2,2,8,Duration.ofMinutes(5),String::length)){
            var first=queue.submit("a",()->{check(Thread.currentThread().getPriority()==Thread.MIN_PRIORITY);calls.incrementAndGet();entered.countDown();await(release);return "aaaa";});await(entered);
            var duplicate=queue.submit("a",()->{throw new AssertionError("duplicate ran");});
            var cancelled=queue.submit("a",()->{throw new AssertionError("duplicate ran");});cancelled.cancel(true);
            var second=queue.submit("b",()->"bbbb");fails(queue.submit("c",()->"cccc"),RejectedExecutionException.class);
            release.countDown();check(first.get(5,TimeUnit.SECONDS).equals("aaaa"));check(duplicate.get().equals("aaaa"));check(second.get().equals("bbbb"));check(calls.get()==1);
            check(queue.submit("a",()->{throw new AssertionError("cache miss");}).get().equals("aaaa"));
            check(queue.submit("c",()->"cccc").get().equals("cccc"));check(queue.wasRecentlyBuilt("b"));
            check(queue.submit("b",()->"new").get().equals("new"));
            String before=queue.submit("tracked",()->new String("seen")).get();
            check(queue.wasRecentlyBuilt("tracked")&&queue.isCurrentValue("tracked",before));
            queue.invalidate("tracked");check(queue.wasRecentlyBuilt("tracked")&&!queue.isCurrentValue("tracked",before));
            queue.invalidateMatching(k->k.equals("tracked"));check(!queue.wasRecentlyBuilt("tracked"));
            var e=new CountDownLatch(1);var r=new CountDownLatch(1);var stale=queue.submit("d",()->{e.countDown();await(r);return "old";});await(e);queue.invalidate("d");r.countDown();fails(stale,CancellationException.class);check(!queue.wasRecentlyBuilt("d"));
            check(queue.submit("d",()->"fresh").get().equals("fresh"));queue.invalidateMatching(k->k.equals("d"));check(queue.submit("d",()->"again").get().equals("again"));
            fails(queue.submit("err",()->{throw new IllegalArgumentException();}),IllegalArgumentException.class);check(queue.submit("err",()->"ok").get().equals("ok"));
            // Existing-chunk loads must invalidate a prediction, without endlessly cancelling
            // a snapshot worker loading a known full chunk from disk.
            String mixed=queue.submit("mixed",()->{queue.recordSources("mixed",1);return new String("mix");}).get();
            check(!queue.invalidatePrediction("mixed",1)&&queue.isCurrentValue("mixed",mixed));
            check(queue.invalidatePrediction("mixed",2)&&!queue.isCurrentValue("mixed",mixed));
            check(queue.wasRecentlyBuilt("mixed"));
            var sourceReady=new CountDownLatch(1);var finishSource=new CountDownLatch(1);
            var predicted=queue.submit("predicted",()->{queue.recordSources("predicted",0);sourceReady.countDown();await(finishSource);return "old";});
            await(sourceReady);queue.invalidatePrediction("predicted",1);finishSource.countDown();fails(predicted,CancellationException.class);
            var realReady=new CountDownLatch(1);var finishReal=new CountDownLatch(1);
            var real=queue.submit("real",()->{queue.recordSources("real",1);realReady.countDown();await(finishReal);return "real";});
            await(realReady);check(!queue.invalidatePrediction("real",1));finishReal.countDown();check(real.get().equals("real"));
            var hold=new CountDownLatch(1);var stop=queue.submit("stop",()->{hold.countDown();await(new CountDownLatch(1));return "no";});await(hold);queue.close();fails(stop,CancellationException.class);fails(queue.submit("x",()->"x"),RejectedExecutionException.class);
        }
        testProtectedBackoff();
        System.out.println("PASS: bounded queue, deduplication, cancellation isolation, LRU, invalidation, recent tracking, stale push guard, protected refusal backoff, retry, shutdown");
    }
}
