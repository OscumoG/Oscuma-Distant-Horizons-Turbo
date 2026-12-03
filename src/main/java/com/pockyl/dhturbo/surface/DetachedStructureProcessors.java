package com.pockyl.dhturbo.surface;

import com.mojang.serialization.MapCodec;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.util.Util;
import net.minecraft.util.valueproviders.IntProvider;
import net.minecraft.world.level.ServerLevelAccessor;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.TemplateStructurePiece;
import net.minecraft.world.level.levelgen.structure.templatesystem.CappedProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructurePlaceSettings;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureProcessor;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;

/**
 * Detached template processors for visual replay, never serialized or registered.
 * Vanilla's capped processor needs only the seed from Level; supply the captured
 * world seed instead of constructing or exposing a ServerLevel. Other processors
 * still run against the virtual level and fail closed if they need live state.
 */
final class DetachedStructureProcessors {
    interface Scope extends AutoCloseable { @Override void close(); }
    private static final Scope NO_CHANGE=()->{};

    private static final class Access {
        static final MethodHandle DELEGATE,LIMIT;
        static {
            try{
                var lookup=MethodHandles.privateLookupIn(CappedProcessor.class,MethodHandles.lookup());
                DELEGATE=lookup.findGetter(CappedProcessor.class,"delegate",StructureProcessor.class);
                LIMIT=lookup.findGetter(CappedProcessor.class,"limit",IntProvider.class);
            }catch(ReflectiveOperationException e){throw new ExceptionInInitializerError(e);}
        }
    }
    static Scope adapt(StructurePiece piece,long seed){
        if(!(piece instanceof TemplateStructurePiece template))return NO_CHANGE;
        StructurePlaceSettings settings=template.placeSettings();
        List<StructureProcessor> original=List.copyOf(settings.getProcessors());
        boolean ignored=settings.isIgnoreEntities();
        List<StructureProcessor> detached=new ArrayList<>(original.size());
        for(var processor:original){
            if(processor instanceof CappedProcessor capped)detached.add(wrap(capped,seed));
            else detached.add(processor);
        }
        // These settings belong only to our synthetic StructureStart. Restore even if placement fails.
        settings.setIgnoreEntities(true);
        try{
            settings.clearProcessors();
            detached.forEach(settings::addProcessor);
        }catch(RuntimeException|LinkageError e){
            settings.clearProcessors();original.forEach(settings::addProcessor);
            settings.setIgnoreEntities(ignored);throw e;
        }
        return ()->{
            settings.clearProcessors();original.forEach(settings::addProcessor);
            settings.setIgnoreEntities(ignored);
        };
    }
    private static StructureProcessor wrap(CappedProcessor original,long seed){
        try{
            var delegate=(StructureProcessor)Access.DELEGATE.invokeExact(original);
            var limit=(IntProvider)Access.LIMIT.invokeExact(original);
            return new SeededCap(original,delegate,limit,seed);
        }catch(Throwable e){
            if(e instanceof Error error)throw error;
            if(e instanceof RuntimeException runtime)throw runtime;
            throw new IllegalStateException("Incompatible capped template processor",e);
        }
    }
    private record SeededCap(CappedProcessor original,StructureProcessor delegate,IntProvider limit,long seed)
            implements StructureProcessor {
        @Override public MapCodec<? extends StructureProcessor> codec(){return original.codec();}
        @Override public boolean evaluatesEntirePieceState(){return true;}
        @Override public List<StructureBlockInfo> finalizeProcessing(ServerLevelAccessor level,BlockPos origin,BlockPos reference,
                List<StructureBlockInfo> templateBlocks,List<StructureBlockInfo> placed,StructurePlaceSettings settings){
            if(templateBlocks.size()!=placed.size()||placed.isEmpty()||limit.maxInclusive()==0)return placed;
            var random=RandomSource.createThreadLocalInstance(seed).forkPositional().at(origin);
            int remaining=Math.min(placed.size(),limit.sample(random));
            if(remaining<=0)return placed;
            var order=Util.toShuffledList(IntStream.range(0,placed.size()),random);
            for(int index:order){
                if(Thread.currentThread().isInterrupted())throw new CancellationException();
                if(remaining==0)break;
                var prior=placed.get(index);
                var result=delegate.processBlock(level,origin,reference,templateBlocks.get(index).pos(),prior,settings);
                if(result!=null&&!result.equals(prior)){placed.set(index,result);remaining--;}
            }
            return placed;
        }
    }
    private DetachedStructureProcessors(){}
}
