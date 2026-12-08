package oscuma.dhturbo;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public final class TurboLoadGateTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        var g=new TurboLoadGate(4,true,90,0);
        check(g.tryAcquire(1)&&g.tryAcquire(1)&&g.tryAcquire(1)&&g.tryAcquire(1));
        check(!g.tryAcquire(1));g.observe(10,95,0);check(g.status().limit()==2);
        g.release();g.release();g.release();check(g.tryAcquire(11));check(!g.tryAcquire(11));
        g.observe(20,20,310);check(g.status().limit()==0&&!g.tryAcquire(21));
        g.release();g.release();check(g.status().active()==0);
        g.observe(30,30,50);g.observe(40,30,50);check(g.status().limit()==0);
        g.observe(50,30,50);check(g.status().limit()==1&&g.tryAcquire(51));g.release();
        g.observe(60,30,50);g.observe(70,30,100);g.observe(80,30,50);g.observe(90,30,50);
        check(g.status().limit()==1);g.observe(100,30,50);check(g.status().limit()==2);
        check(!g.tryAcquire(TurboLoadGate.STALE_NANOS+101)&&g.status().limit()==0);
        var disabled=new TurboLoadGate(2,false,90,0);
        disabled.observe(1,100,1000);check(disabled.tryAcquire(Long.MAX_VALUE)&&disabled.tryAcquire(Long.MAX_VALUE));
        check(!disabled.tryAcquire(Long.MAX_VALUE));disabled.release();disabled.release();
        var cpuOff=new TurboLoadGate(2,true,0,0);
        cpuOff.observe(1,100,0);check(cpuOff.status().limit()==2);
        var ticks=new TurboLoadGate(4,true,0,40,50,0);
        ticks.observe(1,0,0,39.9,3);check(ticks.status().limit()==4&&ticks.status().sampledPlayers()==3);
        ticks.observe(2,0,0,40,3);check(ticks.status().limit()==2);
        check(ticks.tryAcquire(3));
        ticks.observe(4,0,0,50,3);check(ticks.status().limit()==0&&!ticks.tryAcquire(5));
        // A limit reduction must not cancel in-flight work or allow an extra admission.
        check(ticks.status().active()==1);ticks.release();
        ticks.observe(6,0,0,36,3);ticks.observe(7,0,0,36,3);ticks.observe(8,0,0,36,3);
        check(ticks.status().limit()==0);
        ticks.observe(9,0,0,35,1);ticks.observe(10,0,0,35,1);ticks.observe(11,0,0,35,1);
        check(ticks.status().limit()==1&&ticks.tryAcquire(12));ticks.release();
        // Late reports cannot replace newer pressure; missing/invalid timing retains CPU/delay protection.
        ticks.observe(10,100,1000,1000,99);check(ticks.status().limit()==1&&ticks.status().mspt()==35);
        ticks.observe(13,Double.NaN,Double.NaN,Double.NaN,-1);
        check(ticks.status().mspt()==-1&&ticks.status().cpuPercent()==-1&&ticks.status().sampledPlayers()==0);
        ticks.observe(14,0,300,-1,0);check(ticks.status().limit()==0);
        disabled.observe(2,100,1000,1000,1);check(disabled.status().limit()==2);
        var adaptive=new TurboLoadGate(16,4,true,90,40,50,0);
        check(adaptive.status().limit()==4);
        long sample=0;
        for(int i=0;i<36;i++)adaptive.observe(++sample,20,0,20,1);
        check(adaptive.status().limit()==16);
        adaptive.observe(++sample,95,0,20,1);check(adaptive.status().limit()==8);
        for(int i=0;i<3;i++)adaptive.observe(++sample,95,0,20,1);
        check(adaptive.status().limit()==4);
        for(int i=0;i<3;i++)adaptive.observe(++sample,95,0,20,1);
        check(adaptive.status().limit()==2);
        for(int i=0;i<9;i++)adaptive.observe(++sample,95,0,20,1);
        check(adaptive.status().limit()==2);
        adaptive.observe(++sample,10,0,50,1);check(adaptive.status().limit()==0);
        for(int i=0;i<6;i++)adaptive.observe(++sample,95,0,20,1);
        check(adaptive.status().limit()==0);
        for(int i=0;i<48;i++)adaptive.observe(++sample,20,0,20,1);
        check(adaptive.status().limit()==16);
        var expanded=new TurboLoadGate(32,4,true,90,40,50,0);
        for(int i=1;i<=84;i++)expanded.observe(i,20,0,20,1);
        check(expanded.status().limit()==32);
        System.out.println("PASS: adaptive admission 4->16->8->4->2->0->16; configurable 32-worker ceiling; MSPT, CPU, stale and recovery guards");
        concurrentAdmission();
        reducedAdmission();
        pausedAdmission(false);
        pausedAdmission(true);
        interruptedAdmission();
        closedAdmission();
        System.out.println("PASS: waiting workers do not spin or exceed admission; reduction, overload/stale recovery, interruption and shutdown");
    }

    /** Twelve accepted requests eventually complete, while only three hold a permit at once. */
    private static void concurrentAdmission()throws Exception{
        var gate=new TurboLoadGate(3,false,90,System.nanoTime());
        var waiters=new ArrayList<Waiter>();
        var live=new AtomicInteger();var peak=new AtomicInteger();
        try{
            for(int i=0;i<12;i++)waiters.add(new Waiter(gate,live,peak));
            await(()->gate.status().active()==3&&waiters.stream().filter(Waiter::waiting).count()==9);
            check(peak.get()==3);
            // Parked monitor waiters, rather than retries or a busy loop, retain accepted work.
            check(waiters.stream().filter(Waiter::waiting).allMatch(w->!w.finished.isDone()));
            for(var waiter:waiters)waiter.finish.countDown();
            for(var waiter:waiters)waiter.finished.get(3,TimeUnit.SECONDS);
            check(peak.get()==3&&live.get()==0&&gate.status().active()==0);
        }finally{cleanup(gate,waiters);}
    }

    /** Reducing below in-flight work lets it drain and admits no replacement until capacity exists. */
    private static void reducedAdmission()throws Exception{
        var gate=new TurboLoadGate(4,true,90,System.nanoTime());
        var waiter=new Waiter[1];
        int held=0;
        try{
            for(int i=0;i<4;i++){check(gate.tryAcquire(System.nanoTime()));held++;}
            waiter[0]=new Waiter(gate);
            await(waiter[0]::waiting);
            gate.observe(System.nanoTime(),95,0,20,1);
            check(gate.status().limit()==2&&gate.status().active()==4);
            gate.release();held--;
            await(waiter[0]::waiting);
            check(!waiter[0].admitted.isDone()&&gate.status().active()==3);
            gate.release();held--;
            await(waiter[0]::waiting);
            check(!waiter[0].admitted.isDone()&&gate.status().active()==2);
            gate.release();held--;
            waiter[0].admitted.get(3,TimeUnit.SECONDS);
            check(gate.status().active()==2);
            waiter[0].finish.countDown();waiter[0].finished.get(3,TimeUnit.SECONDS);
            check(gate.status().active()==1);
        }finally{
            while(held-->0)gate.release();
            cleanup(gate,waiter[0]==null?List.of():List.of(waiter[0]));
        }
    }

    /** No waiting timeout bypasses a pause; only three healthy monitor samples resume work. */
    private static void pausedAdmission(boolean stale)throws Exception{
        long now=System.nanoTime();
        var gate=new TurboLoadGate(2,true,90,stale?now-TurboLoadGate.STALE_NANOS-1:now);
        if(!stale)gate.observe(now,20,0,50,1);
        var waiter=new Waiter(gate);
        try{
            await(waiter::waiting);
            check(gate.status().limit()==0&&gate.status().active()==0);
            for(int i=0;i<2;i++)gate.observe(System.nanoTime(),20,0,20,1);
            check(gate.status().limit()==0&&!waiter.admitted.isDone());
            gate.observe(System.nanoTime(),20,0,20,1);
            waiter.admitted.get(3,TimeUnit.SECONDS);
            check(gate.status().limit()==1&&gate.status().active()==1);
            waiter.finish.countDown();waiter.finished.get(3,TimeUnit.SECONDS);
            check(gate.status().active()==0);
        }finally{cleanup(gate,List.of(waiter));}
    }

    private static void interruptedAdmission()throws Exception{
        var gate=new TurboLoadGate(1,false,90,System.nanoTime());
        check(gate.tryAcquire(System.nanoTime()));
        var waiter=new Waiter(gate);
        try{
            await(waiter::waiting);
            waiter.thread.interrupt();
            Throwable failed=waiter.finished.handle((ok,error)->error).get(3,TimeUnit.SECONDS);
            check(failed instanceof InterruptedException&&gate.status().active()==1);
        }finally{gate.release();cleanup(gate,List.of(waiter));}
    }

    private static void closedAdmission()throws Exception{
        var gate=new TurboLoadGate(1,false,90,System.nanoTime());
        check(gate.tryAcquire(System.nanoTime()));
        var waiter=new Waiter(gate);
        try{
            await(waiter::waiting);
            gate.close();
            Throwable failed=waiter.finished.handle((ok,error)->error).get(3,TimeUnit.SECONDS);
            check(failed instanceof CancellationException&&gate.status().active()==1);
            check(gate.status().limit()==0&&!gate.tryAcquire(System.nanoTime()));
            gate.observe(System.nanoTime(),0,0,0,1);
            check(gate.status().limit()==0);
            try{gate.acquireInterruptibly();throw new AssertionError("Closed gate admitted work");}
            catch(CancellationException expected){}
        }finally{gate.release();cleanup(gate,List.of(waiter));}
        check(gate.status().active()==0);
    }

    private static void await(BooleanSupplier condition)throws Exception{
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while(!condition.getAsBoolean()){
            if(System.nanoTime()>deadline)throw new AssertionError("Worker did not reach expected state");
            Thread.sleep(1);
        }
    }

    private static void cleanup(TurboLoadGate gate,List<Waiter> waiters)throws Exception{
        gate.close();
        for(var waiter:waiters){waiter.finish.countDown();waiter.thread.interrupt();}
        for(var waiter:waiters){waiter.thread.join(3000);check(!waiter.thread.isAlive());}
    }

    private static final class Waiter{
        final CountDownLatch finish=new CountDownLatch(1);
        final CompletableFuture<Void> admitted=new CompletableFuture<>(),finished=new CompletableFuture<>();
        final Thread thread;
        Waiter(TurboLoadGate gate){this(gate,new AtomicInteger(),new AtomicInteger());}
        Waiter(TurboLoadGate gate,AtomicInteger live,AtomicInteger peak){
            thread=new Thread(()->{
                boolean held=false;Throwable failure=null;
                try{
                    gate.acquireInterruptibly();held=true;
                    peak.accumulateAndGet(live.incrementAndGet(),Math::max);
                    admitted.complete(null);
                    finish.await();
                }catch(Throwable error){failure=error;admitted.completeExceptionally(error);}
                finally{if(held){live.decrementAndGet();gate.release();}}
                if(failure==null)finished.complete(null);else finished.completeExceptionally(failure);
            },"TurboLoadGateTest-worker");
            thread.setDaemon(true);thread.start();
        }
        boolean waiting(){return !admitted.isDone()&&thread.getState()==Thread.State.WAITING;}
    }
}
