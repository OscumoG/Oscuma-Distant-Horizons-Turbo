package oscuma.dhturbo;

public final class TurboLoadGateTest {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args){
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
        System.out.println("PASS: load gate concurrency, CPU reduction, scheduler pause, recovery hysteresis, stale heartbeat, opt-out");
    }
}
