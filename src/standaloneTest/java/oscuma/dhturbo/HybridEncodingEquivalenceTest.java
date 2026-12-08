package oscuma.dhturbo;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.dataobject.*;
import no.jckf.dhsupport.core.enums.GenerationStep;
import org.tukaani.xz.XZInputStream;
import static oscuma.dhturbo.HybridLodBuilder.*;

/** Compare packed encoding to the existing DataPoint/Lod encoder, then exercise scratch reuse concurrently. */
public final class HybridEncodingEquivalenceTest {
    private record Material(String biome,String block,Map<String,String> properties) {}
    private static void check(boolean value,String reason){if(!value)throw new AssertionError(reason);}
    private static byte[] encode(Lod lod){var out=new Encoder();lod.encode(out);return out.toByteArray();}
    private static byte[] inflate(byte[] frame)throws IOException{
        try(var in=new XZInputStream(new ByteArrayInputStream(frame))){return in.readAllBytes();}
    }
    private static byte[] frame(DataInputStream in)throws IOException{
        int length=in.readInt();return inflate(in.readNBytes(length));
    }
    private static List<byte[]> frames(byte[] payload)throws IOException{
        var in=new DataInputStream(new ByteArrayInputStream(payload));in.readLong();in.readInt();
        byte[] columns=frame(in);
        for(int i=0;i<4;i++)check(in.readInt()==0,"Unexpected adjacent frame");
        return List.of(columns,frame(in),frame(in),frame(in));
    }
    public static void main(String[] args)throws Exception{
        var position=new SectionPosition();position.setDetailLevel(6);position.setX(-300);position.setZ(407);
        var input=new ArrayList<List<Layer>>();var referenceColumns=new ArrayList<List<DataPoint>>();
        var ids=new LinkedHashMap<Material,Integer>();var mappings=new ArrayList<IdMapping>();
        var random=new Random(62801);
        for(int i=0;i<4096;i++){
            var layers=new ArrayList<Layer>();int bottom=0;
            for(int run=0;run<8;run++){
                int top=run==7?4095:bottom+1+random.nextInt(300);
                var properties=new LinkedHashMap<String,String>();properties.put("waterlogged","false");properties.put("axis",run%2==0?"x":"z");
                layers.add(new Layer("minecraft:"+(i%3==0?"plains":"desert"),"minecraft:"+(run%2==0?"oak_log":"air"),properties,bottom,top,random.nextInt(16),random.nextInt(16)));
                properties.put("axis","changed-after-snapshot");
                bottom=top;
            }
            var points=new ArrayList<DataPoint>();
            for(int run=layers.size()-1;run>=0;run--){
                var layer=layers.get(run);var material=new Material(layer.biome(),layer.block(),layer.properties());
                int id=ids.computeIfAbsent(material,key->{mappings.add(new IdMapping(key.biome(),key.block(),key.properties()));return mappings.size()-1;});
                var point=new DataPoint();point.setMappingId(id);point.setHeight(layer.top()-layer.bottom());point.setStartY(layer.bottom());
                point.setSkyLight((byte)layer.sky());point.setBlockLight((byte)layer.light());points.add(point);
            }
            referenceColumns.add(points);
            // Unsorted snapshots are supported too; sorting must preserve the material and column iteration order.
            if(i%5==0)Collections.reverse(layers);
            input.add(List.copyOf(layers));
        }
        var expected=frames(encode(new Lod(null,position,mappings,referenceColumns,List.of())));
        for(int preset=0;preset<=3;preset++){
            var actual=new HybridLodBuilder(preset).build(null,position,4095,(x,z)->new Absent(),(x,z,w)->input);
            var decoded=frames(encode(actual));
            check(Arrays.equals(decoded.get(0),expected.get(0)),"Packed columns differ from DataPoint encoding, preset "+preset);
            check(Arrays.equals(decoded.get(2),expected.get(2)),"World compression metadata changed");
            check(Arrays.equals(decoded.get(3),expected.get(3)),"Mapping bytes/properties/order changed");
            for(byte step:decoded.get(1))check(step==GenerationStep.SURFACE.value,"Prediction provenance lost");
        }
        var real=new Present(Collections.nCopies(256,input.get(1)),List.of());
        var masked=new HybridLodBuilder().build(null,position,4095,(x,z)->x==position.getX()*4&&z==position.getZ()*4?real:new Absent(),new TurboSampler(){
            @Override public List<List<Layer>> sample(int x,int z,int width){throw new AssertionError("Mask not supplied");}
            @Override public List<List<Layer>> sampleMissing(int x,int z,int width,int mask){
                check(mask==0xfffe,"Wrong x-major missing-chunk mask");var sparse=new ArrayList<>(input);
                for(int lx=0;lx<16;lx++)for(int lz=0;lz<16;lz++)sparse.set(columnIndex(lx,lz,64),List.of());
                return sparse;
            }
        });
        check(masked.generationSteps()[0]==GenerationStep.LIGHT.value,"Real snapshot priority lost");
        List<byte[]> fixture=new ArrayList<>();
        for(int length:new int[]{0,1,4096,8192,172672,625232}){byte[] bytes=new byte[length];random.nextBytes(bytes);fixture.add(bytes);}
        try(var pool=Executors.newFixedThreadPool(4)){
            var tasks=new ArrayList<Callable<Void>>();
            for(int worker=0;worker<4;worker++)tasks.add(()->{
                for(int repeat=0;repeat<3;repeat++)for(int preset=0;preset<=3;preset++)for(var raw:fixture)
                    check(Arrays.equals(raw,inflate(Lod.compressXz(raw,preset))),"XZ scratch reused stale data");
                return null;
            });
            for(var result:pool.invokeAll(tasks))result.get();
        }
        System.out.println("PASS: packed columns match DataPoint encoder, immutable sorted mappings, missing-chunk mask, real priority, XZ presets 0–3 and concurrent bounded-array reuse.");
    }
}
