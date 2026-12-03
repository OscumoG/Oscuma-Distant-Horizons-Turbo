package oscuma.dhturbo;
import java.io.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import no.jckf.dhsupport.core.dataobject.*;
import no.jckf.dhsupport.core.enums.GenerationStep;
import no.jckf.dhsupport.xz.XZInputStream;
import static oscuma.dhturbo.HybridLodBuilder.*;

public final class HybridLodBuilderTest {
    static void check(boolean condition) { if(!condition) throw new AssertionError(); }
    static void rejects(Class<? extends Throwable> type,Runnable task) {
        try { task.run(); } catch(Throwable t) { if(type.isInstance(t)) return; throw new AssertionError(t); }
        throw new AssertionError("Expected " + type);
    }
    static List<Layer> layers(String block) {
        return List.of(new Layer("minecraft:plains",block,Map.of(),0,100,0,0),
                       new Layer("minecraft:plains","minecraft:air",Map.of(),100,384,15,0));
    }
    public static void main(String[] args) throws Exception {
        var position=new SectionPosition(); position.setDetailLevel(6);position.setX(-2);position.setZ(3);
        var real=new Present(Collections.nCopies(256,layers("minecraft:gold_block")),List.of());
        var calls=new AtomicInteger();
        TurboSampler sampler=(x,z,w)->{check(x==-128 && z==192 && w==64);calls.incrementAndGet();return Collections.nCopies(4096,layers("minecraft:stone"));};
        var builder=new HybridLodBuilder();
        var lod=builder.build(null,position,384,(x,z)->x==-8 && z==12?real:new Absent(),sampler);
        check(calls.get()==1);check(lod.generationSteps()[columnIndex(15,15,64)]==GenerationStep.LIGHT.value);
        check(lod.generationSteps()[columnIndex(16,15,64)]==GenerationStep.SURFACE.value);
        var top=lod.column(0,0).get(0);check(top.getStartY()==100 && top.getHeight()==284 && top.getSkyLight()==15);
        check(lod.mapping(lod.column(0,0).get(1).getMappingId()).getBlock().equals("minecraft:gold_block"));
        check(lod.mapping(lod.column(16,15).get(1).getMappingId()).getBlock().equals("minecraft:stone"));
        builder.build(null,position,384,(x,z)->real,(x,z,w)->{throw new AssertionError("Turbo on existing chunks");});
        rejects(IllegalStateException.class,()->builder.build(null,position,384,(x,z)->new Unknown(),sampler));
        rejects(IllegalStateException.class,()->builder.build(null,position,384,(x,z)->new Absent(),(x,z,w)->List.of()));
        rejects(IllegalArgumentException.class,()->builder.build(null,position,384,(x,z)->new Absent(),(x,z,w)->Collections.nCopies(4096,List.of(new Layer("minecraft:plains","minecraft:stone",Map.of(),1,384,0,0)))));
        var steps=lod.generationSteps();byte[] packed=compressXz(steps);
        try(var input=new XZInputStream(new ByteArrayInputStream(packed))) {check(Arrays.equals(steps,input.readAllBytes()));}
        steps[0]=0;check(lod.generationSteps()[0]==GenerationStep.LIGHT.value);
        System.out.println("PASS: real/synthetic merge, negative coordinates, vertical runs, unknown rejection, complete XZ stream, no redundant sampling.");
    }
}
