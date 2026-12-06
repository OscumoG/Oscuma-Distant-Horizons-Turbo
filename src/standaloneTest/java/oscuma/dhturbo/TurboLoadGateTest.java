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
    }
}
