package oscuma.dhturbo.smoke;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import no.jckf.dhsupport.core.database.models.LodModel;
import no.jckf.dhsupport.core.enums.GenerationStep;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Full-dimension integration checks, only for the explicitly disposable Folia smoke instance. */
public final class TurboDimensionSmoke {
    private TurboDimensionSmoke() {}

    private record Position(int x,int z) {}
    private record Mapping(String biome,String block) {}
    private record Run(Mapping mapping,int bottom,int top,int sky,int light) {}
    private record Decoded(List<List<Run>> columns,List<Mapping> mappings,byte[] raw,byte[] steps) {}
    private record Sample(Position position,LodModel model,Decoded decoded) {}

    /** Invoke from the smoke plugin's asynchronous task, after the worlds have been registered. */
    public static void run(JavaPlugin owner,DhSupportBukkitPlugin plugin,DhSupport dh,World nether,World end) throws Exception {
        require(Boolean.getBoolean("oscuma.turbo.smoke"),"Dimension probe requires the test-only JVM flag");
        checkWorld(dh,nether,World.Environment.NETHER);
        checkWorld(dh,end,World.Environment.THE_END);
        long started=System.nanoTime();

        var netherSamples=new ArrayList<Sample>();
        netherSamples.add(synthetic(plugin,dh,nether,new Position(4096,4096)));
        netherSamples.add(synthetic(plugin,dh,nether,new Position(-4096,4097)));
        int caverns=0,lava=0;
        for(int attempt=0;attempt<8;attempt++){
            Sample sample=attempt<2?netherSamples.get(attempt):synthetic(plugin,dh,nether,new Position(6144+attempt*8,6144));
            if(attempt>=2)netherSamples.add(sample);
            int[] counts=checkNether(sample.decoded(),nether.getMinHeight(),nether.getMaxHeight());
            caverns+=counts[0];lava+=counts[1];
            if(attempt>=1&&caverns>0&&lava>0)break;
        }
        require(caverns>0,"Nether profiles contain no interior caverns");
        require(lava>0,"Nether profiles contain no emitted lava light");
        if(dh.getWorldInterface(nether.getUID()).getConfig().getBool("turbo_structures",false)){
            Map<Position,String> fixtures=new LinkedHashMap<>();
            fixtures.put(new Position(4102,4101),"minecraft:bastion_remnant");
            fixtures.put(new Position(4102,4107),"minecraft:fortress");
            for(var fixture:fixtures.entrySet()){
                var before=dh.getTurboStructureStats(nether.getUID());
                Sample sample=synthetic(plugin,dh,nether,fixture.getKey());netherSamples.add(sample);
                var after=dh.getTurboStructureStats(nether.getUID());
                require(after.paintedColumns()>before.paintedColumns()&&after.renderedTypes().contains(fixture.getValue()),
                        "Missing detached Nether structure "+fixture.getValue());
                require(after.failures()==0,"Nether structure replay failure");
                checkNether(sample.decoded(),nether.getMinHeight(),nether.getMaxHeight());
            }
        }

        // Between the central island and the outer-island ring; both signs must retain a completely empty column.
        var endSamples=new ArrayList<Sample>();
        for(Position position:List.of(new Position(8,8),new Position(-9,8))){
            Sample sample=synthetic(plugin,dh,end,position);endSamples.add(sample);
            require(sample.decoded().columns().stream().flatMap(Collection::stream).allMatch(run->air(run.mapping().block())),
                    "The End void was filled with synthetic terrain or fluid");
        }
        // Verified vanilla seed-9172317 island/end-city fixture, away from the central island and void ring.
        var beforeEndStructure=dh.getTurboStructureStats(end.getUID());
        Sample island=synthetic(plugin,dh,end,new Position(136,130));endSamples.add(island);
        int floating=floatingColumns(island.decoded(),end.getMinHeight());
        require(floating>0,"End island lost the void below its terrain");
        if(dh.getWorldInterface(end.getUID()).getConfig().getBool("turbo_structures",false)){
            var after=dh.getTurboStructureStats(end.getUID());
            require(after.paintedColumns()>beforeEndStructure.paintedColumns()&&after.renderedTypes().contains("minecraft:end_city"),
                    "Missing detached End city");
            require(after.failures()==0,"End city replay failure");
        }
        for(Sample sample:endSamples)checkEnd(sample.decoded());

        if(!dh.getWorldInterface(nether.getUID()).getConfig().getBool("turbo_structures",false)&&
                !"replay".equalsIgnoreCase(dh.getWorldInterface(nether.getUID()).getConfig().getString("turbo_vegetation","approximate"))){
            int coarseCaverns=0,coarseFloating=0,coarseVoid=0;
            for(int detail=7;detail<=8;detail++){
                int scale=1<<(detail-6);
                var n=coarse(plugin,dh,nether,detail,new Position(4096/scale,4096/scale));
                coarseCaverns+=checkNether(n,nether.getMinHeight(),nether.getMaxHeight())[0];
                var e=coarse(plugin,dh,end,detail,new Position(136/scale,130/scale));
                checkEnd(e);coarseFloating+=floatingColumns(e,end.getMinHeight());
                var v=coarse(plugin,dh,end,detail,new Position(8/scale,8/scale));
                checkEnd(v);coarseVoid+=(int)v.columns().stream().filter(c->c.stream().allMatch(r->air(r.mapping().block()))).count();
            }
            require(coarseCaverns>0&&coarseFloating>0&&coarseVoid>0,"Coarse profiles lost cavern/island/void topology");
            owner.getLogger().info("SMOKE_DIMENSION_COARSE caverns="+coarseCaverns+" floating="+coarseFloating+" void="+coarseVoid);
        }
        repeated(plugin,dh,nether,netherSamples.getFirst());
        repeated(plugin,dh,end,island);
        // Deliberate generation comes only after every synthetic request has passed its no-generation assertions.
        realReplacement(owner,plugin,dh,nether,netherSamples.getFirst());
        realReplacement(owner,plugin,dh,end,island);
        owner.getLogger().info(String.format(Locale.ROOT,
                "SMOKE_DIMENSIONS nether_sections=%d end_sections=%d cavern_columns=%d lava_runs=%d floating_columns=%d void_columns=8192 nether_skylight=%s end_skylight=%s real_replacements=2 deterministic=true elapsed_ms=%.2f",
                netherSamples.size(),endSamples.size(),caverns,lava,floating,nether.hasSkyLight(),end.hasSkyLight(),(System.nanoTime()-started)/1e6));
    }

    private static void checkWorld(DhSupport dh,World world,World.Environment environment){
        require(world!=null&&world.getName().startsWith("oscuma-turbo-smoke"),"Disposable dimension is missing");
        require(world.getEnvironment()==environment,"Wrong test dimension "+world.getName());
        require(dh.getWorldInterface(world.getUID())!=null,"Dimension not registered in DHS");
        require(dh.getWorldInterface(world.getUID()).getConfig().getBool("turbo_enabled",false),"Dimension Turbo disabled");
        require(world.getMinHeight()==0&&world.getMaxHeight()==256,"Unexpected vanilla dimension bounds");
    }

    private static Sample synthetic(DhSupportBukkitPlugin plugin,DhSupport dh,World world,Position position) throws Exception {
        state(world,position,ChunkGenerationState.NOT_GENERATED);
        regionAbsent(world,position);
        LodModel model=await(dh.getLod(world.getUID(),position(position)));
        Decoded decoded=decode(plugin,model,world.getMaxHeight()-world.getMinHeight(),true);
        require(all(decoded.steps(),GenerationStep.SURFACE.value),"Dimension tile is not synthetic");
        // 26.3's End dimension advertises has_skylight=true; visual sky_light_factor is a separate attribute.
        boolean skyLight=world.hasSkyLight();
        require(decoded.columns().stream().flatMap(Collection::stream).allMatch(run->skyLight
                ? !air(run.mapping().block())||run.sky()==15 : run.sky()==0),"LOD skylight disagrees with the dimension's declared lighting");
        state(world,position,ChunkGenerationState.NOT_GENERATED);
        regionAbsent(world,position);
        require(!await(dh.getLodRepository().lodExistsAsync(world.getUID(),position.x(),position.z())),"Dimension prediction entered authoritative lods");
        return new Sample(position,model,decoded);
    }

    private static Decoded coarse(DhSupportBukkitPlugin plugin,DhSupport dh,World world,int detail,Position section)throws Exception{
        int scale=1<<(detail-6);
        for(int x=0;x<scale;x++)for(int z=0;z<scale;z++){
            var leaf=new Position(section.x()*scale+x,section.z()*scale+z);
            state(world,leaf,ChunkGenerationState.NOT_GENERATED);regionAbsent(world,leaf);
        }
        var pos=position(section);pos.setDetailLevel(detail);
        var model=await(dh.getLod(world.getUID(),pos));
        require(model.getDetailLevel()==detail,"Wrong coarse dimension detail");
        var decoded=decode(plugin,model,world.getMaxHeight()-world.getMinHeight(),true);
        require(all(decoded.steps(),GenerationStep.SURFACE.value),"Coarse dimension not synthetic");
        boolean skyLight=world.hasSkyLight();
        require(decoded.columns().stream().flatMap(Collection::stream).allMatch(r->skyLight
                ? !air(r.mapping().block())||r.sky()==15 : r.sky()==0),"Coarse dimension skylight");
        for(int x=0;x<scale;x++)for(int z=0;z<scale;z++){
            var leaf=new Position(section.x()*scale+x,section.z()*scale+z);
            state(world,leaf,ChunkGenerationState.NOT_GENERATED);regionAbsent(world,leaf);
            require(!await(dh.getLodRepository().lodExistsAsync(world.getUID(),leaf.x(),leaf.z())),"Coarse dimension prediction entered authoritative lods");
        }
        return decoded;
    }

    private static int[] checkNether(Decoded decoded,int minY,int maxY){
        require(decoded.mappings().stream().anyMatch(m->m.block().equals("minecraft:netherrack")),"Nether material rules lost netherrack");
        require(decoded.mappings().stream().noneMatch(m->m.block().equals("minecraft:water")),"Water in synthetic Nether terrain");
        int caverns=0,lava=0;
        for(List<Run> column:decoded.columns()){
            require(at(column,0-minY).mapping().block().equals("minecraft:bedrock"),"Nether bedrock floor missing");
            require(at(column,127-minY).mapping().block().equals("minecraft:bedrock"),"Nether bedrock ceiling missing");
            require(column.stream().filter(r->r.top()>128-minY).allMatch(r->air(r.mapping().block())),"Nether noise extended above its 128-block ceiling");
            require(at(column,maxY-minY-1).mapping().block().equals("minecraft:air"),"Nether build-height padding is not air");
            if(column.stream().anyMatch(r->air(r.mapping().block())&&r.bottom()>4-minY&&r.top()<124-minY))caverns++;
            for(Run run:column)if(run.mapping().block().equals("minecraft:lava")){
                require(run.light()==15,"Synthetic lava lost its emission");lava++;
            }
        }
        return new int[]{caverns,lava};
    }

    private static int floatingColumns(Decoded decoded,int minY){
        int count=0;
        for(List<Run> column:decoded.columns())if(air(at(column,0-minY).mapping().block())
                &&column.stream().anyMatch(r->r.mapping().block().equals("minecraft:end_stone")&&r.bottom()>0-minY))count++;
        return count;
    }

    private static void checkEnd(Decoded decoded){
        require(decoded.mappings().stream().noneMatch(m->m.block().equals("minecraft:water")||m.block().equals("minecraft:lava")
                ||m.block().equals("minecraft:bedrock")||m.block().equals("minecraft:netherrack")),"Wrong dimension material in the End");
        Set<String> biomes=Set.of("minecraft:the_end","minecraft:end_highlands","minecraft:end_midlands","minecraft:end_barrens","minecraft:small_end_islands");
        require(decoded.mappings().stream().allMatch(m->biomes.contains(m.biome())),"Wrong dimension biome in the End");
    }

    private static void repeated(DhSupportBukkitPlugin plugin,DhSupport dh,World world,Sample first) throws Exception {
        Position position=first.position();
        dh.touchLod(world.getUID(),position.x()*64,position.z()*64,"dimension deterministic smoke");
        Sample second=synthetic(plugin,dh,world,position);
        require(Arrays.equals(first.decoded().raw(),second.decoded().raw())&&first.decoded().mappings().equals(second.decoded().mappings()),
                "Dimension terrain changed on repeated assembly");
    }

    private static void realReplacement(JavaPlugin owner,DhSupportBukkitPlugin plugin,DhSupport dh,World world,Sample synthetic) throws Exception {
        Position p=synthetic.position();
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)
            require(await(world.getChunkAtAsync(p.x()*4+x,p.z()*4+z,true))!=null,"Dimension baseline chunk missing");
        state(world,p,ChunkGenerationState.GENERATED);
        var marker=new CompletableFuture<Void>();
        owner.getServer().getRegionScheduler().execute(owner,world,p.x()*4,p.z()*4,()->{
            try{
                world.getBlockAt(p.x()*64,world.getMaxHeight()-5,p.z()*64).setType(Material.DIAMOND_BLOCK,false);
                dh.touchLod(world.getUID(),p.x()*64,p.z()*64,"dimension real replacement smoke");
                marker.complete(null);
            }catch(Throwable e){marker.completeExceptionally(e);}
        });
        await(marker);
        LodModel model=await(dh.getLod(world.getUID(),position(p)));
        Decoded real=decode(plugin,model,world.getMaxHeight()-world.getMinHeight(),false);
        require(all(real.steps(),GenerationStep.LIGHT.value),"Real dimension chunks did not replace synthetic generation steps");
        require(real.mappings().stream().anyMatch(m->m.block().equals("minecraft:diamond_block")),"Real dimension marker is hidden by stale synthetic terrain");
        require(!Arrays.equals(model.getData(),synthetic.model().getData()),"Dimension replacement reused the synthetic LOD");
    }

    private static Decoded decode(DhSupportBukkitPlugin plugin,LodModel model,int height,boolean strict) throws Exception {
        try(var in=new DataInputStream(new ByteArrayInputStream(model.getData()))){
            long section=in.readLong();
            require((section&255)==model.getDetailLevel()&&((int)(section>>8)<<4>>4)==model.getX()&&((int)(section>>36)<<4>>4)==model.getZ(),"Wrong dimension section position");
            in.readInt();byte[] raw=unpack(plugin,block(in));
            for(int i=0;i<4;i++)require(in.readInt()==0,"Unexpected adjacent dimension data");
            byte[] steps=unpack(plugin,block(in));require(steps.length==4096,"Wrong dimension step count");
            require(unpack(plugin,block(in)).length==4096,"Wrong dimension compression count");
            var mappings=new ArrayList<Mapping>();
            try(var ids=new DataInputStream(new ByteArrayInputStream(unpack(plugin,block(in))))){
                int count=ids.readInt();require(count>0&&count<1_000_000,"Invalid dimension mapping count");
                for(int i=0;i<count;i++){
                    int length=ids.readUnsignedShort();byte[] bytes=ids.readNBytes(length);require(bytes.length==length,"Truncated dimension mapping");
                    String value=new String(bytes,StandardCharsets.UTF_8);int separator=value.indexOf("_DH-BSW_");
                    require(separator>0,"Invalid dimension block mapping");
                    String block=value.substring(separator+8);int properties=block.indexOf("_STATE_");
                    mappings.add(new Mapping(value.substring(0,separator),properties<0?block:block.substring(0,properties)));
                }
                require(ids.read()==-1,"Extra dimension mapping bytes");
            }
            require(in.readUnsignedByte()==1,"Unexpected dimension format");
            in.readUnsignedByte();in.readBoolean();in.readBoolean();in.readBoolean();in.readLong();in.readLong();
            require(in.read()==-1,"Extra dimension packet bytes");
            var columns=new ArrayList<List<Run>>(4096);
            try(var points=new DataInputStream(new ByteArrayInputStream(raw))){
                for(int i=0;i<4096;i++){
                    int count=points.readUnsignedShort();if(strict)require(count>0,"Empty dimension column");
                    int previous=height;var runs=new ArrayList<Run>(count);
                    for(int j=0;j<count;j++){
                        long value=points.readLong();long id=value&0xffffffffL;
                        int span=(int)((value>>>32)&4095),bottom=(int)((value>>>44)&4095);
                        require(id<mappings.size()&&span>0&&bottom+span<=height,"Invalid dimension run");
                        if(strict)require(bottom+span==previous,"Dimension column gap or overlap");
                        previous=bottom;runs.add(new Run(mappings.get((int)id),bottom,bottom+span,(int)((value>>>56)&15),(int)((value>>>60)&15)));
                    }
                    if(strict)require(previous==0,"Dimension column does not reach minimum height");
                    columns.add(List.copyOf(runs));
                }
                require(points.read()==-1,"Extra dimension column data");
            }
            return new Decoded(List.copyOf(columns),List.copyOf(mappings),raw,steps);
        }
    }

    private static byte[] block(DataInputStream in) throws IOException {
        int length=in.readInt();require(length>0&&length<=32*1024*1024,"Invalid dimension compressed length");
        byte[] bytes=in.readNBytes(length);require(bytes.length==length,"Truncated dimension compressed block");return bytes;
    }
    private static byte[] unpack(DhSupportBukkitPlugin plugin,byte[] bytes) throws Exception {
        Class<?> xz=Class.forName("no.jckf.dhsupport.xz.XZInputStream",true,plugin.getClass().getClassLoader());
        try(InputStream stream=(InputStream)xz.getConstructor(InputStream.class).newInstance(new ByteArrayInputStream(bytes))){return stream.readAllBytes();}
    }
    private static void state(World world,Position position,ChunkGenerationState expected) throws Exception {
        var futures=new ArrayList<CompletableFuture<ChunkGenerationState>>();
        for(int x=0;x<4;x++)for(int z=0;z<4;z++)futures.add(world.getChunkGenerationStateAsync(position.x()*4+x,position.z()*4+z));
        await(CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)));
        for(var future:futures)require(future.join()==expected,"Dimension chunk status "+future.join()+" expected "+expected);
    }
    private static void regionAbsent(World world,Position position) throws IOException {
        String filename="r."+Math.floorDiv(position.x()*4,32)+"."+Math.floorDiv(position.z()*4,32)+".mca";
        try(var paths=Files.walk(world.getWorldFolder().toPath())){
            require(paths.noneMatch(path->path.getFileName().toString().equals(filename)&&path.getParent().getFileName().toString().equals("region")),"Dimension request wrote region "+filename);
        }
    }
    private static Run at(List<Run> column,int y){return column.stream().filter(run->y>=run.bottom()&&y<run.top()).findFirst().orElseThrow();}
    private static boolean air(String block){return block.equals("minecraft:air")||block.equals("minecraft:cave_air")||block.equals("minecraft:void_air");}
    private static SectionPosition position(Position position){var p=new SectionPosition();p.setDetailLevel(6);p.setX(position.x());p.setZ(position.z());return p;}
    private static boolean all(byte[] bytes,int expected){for(byte value:bytes)if(Byte.toUnsignedInt(value)!=expected)return false;return true;}
    private static <T>T await(CompletableFuture<T> future) throws Exception {return future.get(120,TimeUnit.SECONDS);}
    private static void require(boolean condition,String message){if(!condition)throw new IllegalStateException(message);}
}
