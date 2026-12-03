package com.pockyl.dhturbo.surface;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;

/** The 26.3 vanilla beardifier constructor is widened by Turbo's mod loader; use a cached exact handle on Paper. */
final class DetachedBeardifier {
    private static final MethodHandle CONSTRUCTOR;
    static {
        try{
            CONSTRUCTOR=MethodHandles.privateLookupIn(Beardifier.class,MethodHandles.lookup())
                    .findConstructor(Beardifier.class,MethodType.methodType(void.class,List.class,List.class,BoundingBox.class));
        }catch(ReflectiveOperationException e){throw new ExceptionInInitializerError(e);}
    }
    static Beardifier create(List<Beardifier.Rigid> rigids,List<JigsawJunction> junctions){
        BoundingBox box=null;
        for(var rigid:rigids)box=box==null?rigid.box():BoundingBox.encapsulating(box,rigid.box());
        for(var junction:junctions){
            var point=new BoundingBox(new BlockPos(junction.getSourceX(),junction.getSourceGroundY(),junction.getSourceZ()));
            box=box==null?point:BoundingBox.encapsulating(box,point);
        }
        BoundingBox bounds=box==null?null:box.inflatedBy(24);
        try{return (Beardifier)CONSTRUCTOR.invokeExact(List.copyOf(rigids),List.copyOf(junctions),bounds);}
        catch(Throwable e){if(e instanceof Error error)throw error;if(e instanceof RuntimeException runtime)throw runtime;throw new IllegalStateException(e);}
    }
}
