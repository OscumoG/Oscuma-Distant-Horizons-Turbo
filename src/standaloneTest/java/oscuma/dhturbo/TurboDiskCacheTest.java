package oscuma.dhturbo;

import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Real filesystem checks: restart, validation, eviction, TTL and retired in-flight work. */
public final class TurboDiskCacheTest {
    private static final UUID WORLD=UUID.fromString("45730355-6535-4ccb-b13d-d3d46e33d0de");
    private static final String FINGERPRINT="12".repeat(32),CHANGED="34".repeat(32);
    private static final class Time extends Clock {
        private volatile long now=1_800_000_000_000L;
        void advance(long millis){now+=millis;}
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return Instant.ofEpochMilli(now);}
        @Override public long millis(){return now;}
    }
    public static void main(String[] args) throws Exception {
        Path root=Files.createTempDirectory("oscuma-disk-cache-test-");
        try{
            restartAndIdentity(root.resolve("restart"));
            corruption(root.resolve("corruption"));
            invalidation(root.resolve("invalidation"));
            boundsAndExpiry(root.resolve("limits"));
            invalidationRaces(root.resolve("races"));
            pendingOverflow(root.resolve("overflow"));
            failedDeletion(root.resolve("deletion"));
            System.out.println("TurboDiskCacheTest PASS: restart identity checksum bounded eviction TTL; nonblocking epoch invalidation/close, read/write/rename races, bounded pending deletion and retry");
        }finally{
            try(var paths=Files.walk(root)){for(Path path:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(path);}
        }
    }
    private static void restartAndIdentity(Path root) throws Exception {
        var time=new Time();byte[] original={1,2,3,4};var entry=new TurboDiskCache.Entry(7,123,original,new byte[]{5,6});
        original[0]=99;entry.data()[1]=99;
        try(var cache=new TurboDiskCache(root,4,4096,Duration.ofDays(1),time)){
            require(cache.write(cache.begin(WORLD,FINGERPRINT,-1,2),entry),"Initial write failed");
        }
        try(var cache=new TurboDiskCache(root,4,4096,Duration.ofDays(1),time)){
            var hit=cache.read(cache.begin(WORLD,FINGERPRINT,-1,2)).orElseThrow();
            require(hit.version()==7&&hit.timestamp()==123&&Arrays.equals(hit.data(),new byte[]{1,2,3,4})&&Arrays.equals(hit.beacons(),new byte[]{5,6}),"Restart changed payload");
            require(cache.read(cache.begin(WORLD,CHANGED,-1,2)).isEmpty(),"Changed generation fingerprint was reused");
            require(cache.read(cache.begin(UUID.randomUUID(),FINGERPRINT,-1,2)).isEmpty(),"Other world's tile was reused");
            require(cache.read(cache.begin(WORLD,FINGERPRINT,1,2)).isEmpty(),"Other position's tile was reused");
            require(cache.stats().hits()==1&&cache.stats().misses()==3,"Incorrect disk hit accounting");
        }
    }
    private static void corruption(Path root) throws Exception {
        var time=new Time();var entry=new TurboDiskCache.Entry(1,123,new byte[]{10,20,30,40},new byte[0]);
        try(var cache=new TurboDiskCache(root,4,4096,Duration.ofDays(1),time)){
            var ticket=cache.begin(WORLD,FINGERPRINT,3,4);require(cache.write(ticket,entry),"Write for corruption test failed");
            Path file=file(root);byte[] bytes=Files.readAllBytes(file);bytes[89]^=1;Files.write(file,bytes);
            require(cache.read(ticket).isEmpty()&&!Files.exists(file),"Corrupted payload was accepted or retained");
            require(cache.write(ticket,entry),"Rebuild after corruption failed");
            file=file(root);bytes=Files.readAllBytes(file);Arrays.fill(bytes,80,84,(byte)0x7f);Files.write(file,bytes);
            require(cache.read(ticket).isEmpty(),"Unbounded encoded length was accepted");
            require(cache.write(ticket,entry),"Write for identity test failed");
            file=file(root);
            Files.move(file,file.resolveSibling(file.getFileName().toString().replace("_3_4.tdc","_5_6.tdc")));
        }
        try(var cache=new TurboDiskCache(root,4,4096,Duration.ofDays(1),time)){
            require(cache.read(cache.begin(WORLD,FINGERPRINT,5,6)).isEmpty(),"Renamed tile bypassed header identity");
            require(cache.stats().entries()==0,"Invalid tile was not removed");
        }
    }
    private static void invalidation(Path root) throws Exception {
        var time=new Time();var entry=new TurboDiskCache.Entry(1,123,new byte[]{1},new byte[0]);
        var cache=new TurboDiskCache(root,8,4096,Duration.ofDays(1),time);
        var ticket=cache.begin(WORLD,FINGERPRINT,1,2);require(cache.write(ticket,entry),"Write for invalidation failed");
        cache.invalidate(WORLD,1,2);
        require(cache.read(ticket).isEmpty()&&!cache.write(ticket,entry),"Invalidation allowed stale in-flight work");
        var fresh=cache.begin(WORLD,FINGERPRINT,1,2);require(cache.write(fresh,entry),"Fresh work after invalidation failed");
        require(cache.write(cache.begin(WORLD,CHANGED,1,2),entry),"Alternate fingerprint fixture failed");
        UUID other=UUID.randomUUID();require(cache.write(cache.begin(other,FINGERPRINT,1,2),entry),"Other world fixture failed");
        cache.invalidateWorld(WORLD);
        cache.maintain(); // Physical deletion is explicitly worker-only, including before restart assertions.
        require(cache.stats().entries()==1&&cache.read(cache.begin(other,FINGERPRINT,1,2)).isPresent(),"World invalidation affected another world's disk data");
        var closing=cache.begin(other,FINGERPRINT,3,4);cache.close();
        require(!cache.write(closing,entry),"Closed cache accepted in-flight work");
        try(var restarted=new TurboDiskCache(root,8,4096,Duration.ofDays(1),time)){
            require(restarted.stats().entries()==1&&restarted.read(restarted.begin(other,FINGERPRINT,1,2)).isPresent(),"Close discarded restart data");
        }
    }
    private static void boundsAndExpiry(Path root) throws Exception {
        var time=new Time();var small=new TurboDiskCache.Entry(1,123,new byte[16],new byte[0]);
        try(var cache=new TurboDiskCache(root,2,300,Duration.ofSeconds(1),time)){
            require(cache.write(cache.begin(WORLD,FINGERPRINT,1,1),small),"First bounded write failed");time.advance(1);
            require(cache.write(cache.begin(WORLD,FINGERPRINT,2,2),small),"Second bounded write failed");time.advance(1);
            require(cache.read(cache.begin(WORLD,FINGERPRINT,1,1)).isPresent(),"LRU fixture read failed");time.advance(1);
            require(cache.write(cache.begin(WORLD,FINGERPRINT,3,3),small),"Third bounded write failed");
            require(cache.read(cache.begin(WORLD,FINGERPRINT,2,2)).isEmpty(),"Least recently used entry was retained");
            require(cache.stats().entries()==2&&cache.stats().bytes()<=300,"Cache exceeded configured limits");
            require(!cache.write(cache.begin(WORLD,FINGERPRINT,4,4),new TurboDiskCache.Entry(1,123,new byte[1000],new byte[0])),"Oversized entry accepted");
            time.advance(1001);
            require(cache.read(cache.begin(WORLD,FINGERPRINT,1,1)).isEmpty(),"Expired cache entry reused");
        }
        Files.writeString(root.resolve("turbo-interrupted.tmp"),"partial write");
        try(var cache=new TurboDiskCache(root,2,300,Duration.ofSeconds(1),time)){
            require(cache.stats().entries()==0&&!Files.exists(root.resolve("turbo-interrupted.tmp")),"Restart retained expired or interrupted files");
        }
        try(var cache=new TurboDiskCache(root,2,300,Duration.ofDays(1),time)){
            require(cache.write(cache.begin(WORLD,FINGERPRINT,1,1),small),"Reduced-limit fixture failed");
            require(cache.write(cache.begin(WORLD,FINGERPRINT,2,2),small),"Reduced-limit fixture failed");
        }
        try(var cache=new TurboDiskCache(root,1,150,Duration.ofDays(1),time)){
            require(cache.stats().entries()==1&&cache.stats().bytes()<=150,"Restart ignored stricter cache limits");
        }
    }
    private static Path file(Path directory) throws Exception {
        try(var paths=Files.list(directory)){return paths.filter(path->path.toString().endsWith(".tdc")).findFirst().orElseThrow();}
    }

    /** Hold a worker at an I/O boundary until the simulated region callback has returned. */
    private static final class Gate implements TurboDiskCache.IoObserver {
        private final TurboDiskCache.IoStage stage;
        private final AtomicBoolean armed=new AtomicBoolean();
        private final CountDownLatch entered=new CountDownLatch(1),release=new CountDownLatch(1);
        Gate(TurboDiskCache.IoStage stage){this.stage=stage;}
        void arm(){armed.set(true);}
        void await() throws Exception {require(entered.await(5,TimeUnit.SECONDS),"Worker did not reach "+stage);}
        void open(){release.countDown();}
        @Override public void at(TurboDiskCache.IoStage current) throws IOException {
            if(current!=stage||!armed.compareAndSet(true,false))return;
            entered.countDown();
            try{if(!release.await(10,TimeUnit.SECONDS))throw new IOException("Timed out at I/O test gate");}
            catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(e);}
        }
    }

    private static void invalidationRaces(Path root) throws Exception {
        var entry=new TurboDiskCache.Entry(1,123,new byte[]{1,2,3},new byte[0]);
        for(var stage:List.of(TurboDiskCache.IoStage.BEFORE_FORCE,TurboDiskCache.IoStage.AFTER_PUBLISH,TurboDiskCache.IoStage.READ_COMPLETE)){
            var gate=new Gate(stage);var pool=Executors.newFixedThreadPool(2);
            Path directory=root.resolve(stage.name());
            try(var cache=new TurboDiskCache(directory,8,4096,Duration.ofDays(1),new Time(),gate)){
                var old=cache.begin(WORLD,FINGERPRINT,1,2);
                if(stage==TurboDiskCache.IoStage.READ_COMPLETE)require(cache.write(old,entry),"Read-race fixture write failed");
                gate.arm();
                Future<Boolean> io=pool.submit(()->stage==TurboDiskCache.IoStage.READ_COMPLETE?cache.read(old).isPresent():cache.write(old,entry));
                gate.await();
                var fresh=new AtomicReference<TurboDiskCache.Ticket>();
                try{
                    pool.submit(()->{
                        if(stage==TurboDiskCache.IoStage.AFTER_PUBLISH)cache.invalidateWorld(WORLD);
                        else cache.invalidate(WORLD,1,2);
                        fresh.set(cache.begin(WORLD,FINGERPRINT,1,2));
                        require(cache.stats().invalidations()==1,"Nonblocking stats missed invalidation");
                    }).get(2,TimeUnit.SECONDS);
                    require(!io.isDone(),"I/O gate did not keep the disk operation in flight");
                }finally{gate.open();}
                require(!io.get(5,TimeUnit.SECONDS),"Invalidated "+stage+" returned stale data/success");
                require(cache.read(fresh.get()).isEmpty(),"Fresh lease read an invalidated disk file");
                require(cache.write(fresh.get(),entry),"Fresh work after race was rejected");
                require(cache.read(fresh.get()).isPresent(),"Fresh rebuilt cache entry unavailable");
            }finally{gate.open();pool.shutdownNow();require(pool.awaitTermination(5,TimeUnit.SECONDS),"Race worker did not stop");}
            try(var reopened=new TurboDiskCache(directory,8,4096,Duration.ofDays(1),new Time())){
                require(reopened.read(reopened.begin(WORLD,FINGERPRINT,1,2)).isPresent(),"Race cleanup lost the subsequent fresh write");
            }
        }

        // A second invalidation and close must not wait behind slow deletion, nor be lost when it completes.
        var gate=new Gate(TurboDiskCache.IoStage.BEFORE_INVALIDATION_DELETE);var pool=Executors.newFixedThreadPool(2);
        UUID other=UUID.randomUUID(),untouched=UUID.randomUUID();Path directory=root.resolve("deletion-close");
        try(var cache=new TurboDiskCache(directory,8,4096,Duration.ofDays(1),new Time(),gate)){
            require(cache.write(cache.begin(WORLD,FINGERPRINT,1,2),entry),"Deletion-race world fixture failed");
            require(cache.write(cache.begin(other,FINGERPRINT,1,2),entry),"Deletion-race other-world fixture failed");
            require(cache.write(cache.begin(untouched,FINGERPRINT,1,2),entry),"Deletion-race untouched fixture failed");
            cache.invalidateWorld(WORLD);gate.arm();Future<?> maintenance=pool.submit(cache::maintain);gate.await();
            try{
                pool.submit(()->{
                    cache.invalidateWorld(other);
                    cache.begin(other,FINGERPRINT,1,2);
                    require(cache.stats().invalidations()==2,"Second invalidation not accounted");
                    cache.close();
                    require(!cache.write(cache.begin(other,FINGERPRINT,1,2),entry),"Closed cache accepted new work");
                }).get(2,TimeUnit.SECONDS);
                require(!maintenance.isDone(),"Maintenance gate did not hold deletion");
            }finally{gate.open();}
            maintenance.get(5,TimeUnit.SECONDS);
            cache.maintain();
            require(cache.stats().entries()==1,"New invalidation was lost while acknowledging older deletion batch");
        }finally{gate.open();pool.shutdownNow();require(pool.awaitTermination(5,TimeUnit.SECONDS),"Maintenance worker did not stop");}
        try(var reopened=new TurboDiskCache(directory,8,4096,Duration.ofDays(1),new Time())){
            require(reopened.read(reopened.begin(WORLD,FINGERPRINT,1,2)).isEmpty(),"Drained world deletion did not survive restart");
            require(reopened.read(reopened.begin(other,FINGERPRINT,1,2)).isEmpty(),"Racing deletion did not survive restart");
            require(reopened.read(reopened.begin(untouched,FINGERPRINT,1,2)).isPresent(),"Close destroyed untouched restart data");
        }

        // Close racing a buffered/fsync write is a signal, never a join on disk I/O.
        var closingGate=new Gate(TurboDiskCache.IoStage.BEFORE_FORCE);var closingPool=Executors.newFixedThreadPool(2);
        try(var cache=new TurboDiskCache(root.resolve("write-close"),8,4096,Duration.ofDays(1),new Time(),closingGate)){
            var ticket=cache.begin(WORLD,FINGERPRINT,1,2);closingGate.arm();
            Future<Boolean> write=closingPool.submit(()->cache.write(ticket,entry));closingGate.await();
            try{closingPool.submit(cache::close).get(2,TimeUnit.SECONDS);}finally{closingGate.open();}
            require(!write.get(5,TimeUnit.SECONDS),"Close allowed stale in-flight write");
            require(cache.stats().entries()==0,"Closed write published an entry");
        }finally{closingGate.open();closingPool.shutdownNow();require(closingPool.awaitTermination(5,TimeUnit.SECONDS),"Close-race worker did not stop");}
    }

    private static void pendingOverflow(Path root) throws Exception {
        var entry=new TurboDiskCache.Entry(1,123,new byte[]{1},new byte[0]);
        try(var cache=new TurboDiskCache(root,8,4096,Duration.ofDays(1))){
            var old=cache.begin(WORLD,FINGERPRINT,1,2);require(cache.write(old,entry),"Overflow fixture failed");
            UUID other=UUID.randomUUID();
            for(int i=0;i<TurboDiskCache.MAX_PENDING_INVALIDATIONS*4;i++)cache.invalidate(other,i,i);
            require(!cache.write(old,entry),"Overflow revived a retired ticket");
            require(cache.read(cache.begin(WORLD,FINGERPRINT,1,2)).isEmpty(),"Overflow dropped invalidations instead of conservatively clearing disposable hints");
            require(cache.stats().entries()==0,"Overflow purge retained old entries");
            require(cache.write(cache.begin(WORLD,FINGERPRINT,1,2),entry),"Cache did not recover after pending-queue overflow");
        }
    }

    private static void failedDeletion(Path root) throws Exception {
        var entry=new TurboDiskCache.Entry(1,123,new byte[]{1},new byte[0]);
        try(var cache=new TurboDiskCache(root,8,4096,Duration.ofDays(1))){
            require(cache.write(cache.begin(WORLD,FINGERPRINT,1,2),entry),"Deletion-failure fixture failed");
            Path file=file(root);Files.delete(file);Files.createDirectory(file);
            Path blocker=file.resolve("nonempty");Files.writeString(blocker,"forces delete failure on every platform");
            cache.invalidate(WORLD,1,2);cache.maintain();
            var fresh=cache.begin(WORLD,FINGERPRINT,1,2);
            require(cache.read(fresh).isEmpty()&&!cache.write(fresh,entry),"Failed deletion unmasked invalidated disk data");
            Files.delete(blocker);Files.delete(file);cache.maintain();
            require(cache.write(fresh,entry),"Deletion retry did not restore cache usability");
        }
    }
    private static void require(boolean condition,String message){if(!condition)throw new AssertionError(message);}
}
