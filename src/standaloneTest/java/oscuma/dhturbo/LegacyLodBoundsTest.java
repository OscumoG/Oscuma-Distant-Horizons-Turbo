package oscuma.dhturbo;

import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.configuration.Configuration;
import no.jckf.dhsupport.core.dataobject.Lod;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import no.jckf.dhsupport.core.lodbuilders.*;
import no.jckf.dhsupport.core.world.WorldInterface;
import org.tukaani.xz.XZInputStream;
import java.io.*;
import java.lang.reflect.Proxy;
import java.util.Map;

/** Regression: the stock builders must not extend the top air run one block outside maxY. */
public final class LegacyLodBoundsTest {
    static final int MIN=-8,MAX=24,HEIGHT=MAX-MIN;
    static int actualTop(int x){return switch(Math.floorMod(x,4)){case 1 -> MAX-1;case 3 -> MIN;default -> 0;};}
    static WorldInterface fixture(){
        var config=new Configuration();
        return (WorldInterface)Proxy.newProxyInstance(WorldInterface.class.getClassLoader(),new Class<?>[]{WorldInterface.class},(p,m,args)->switch(m.getName()){
            case "getConfig" -> config;
            case "getMinY" -> MIN;
            case "getMaxY" -> MAX;
            case "getSeaLevel" -> 8;
            case "getHighestYAt" -> Math.floorMod((int)args[0],4)==2?MAX-1:actualTop((int)args[0]);
            case "getBiomeAt" -> "minecraft:plains";
            case "getMaterialAt","getBlockStateAsStringAt" -> (int)args[1]<=actualTop((int)args[0])?"minecraft:stone":"minecraft:air";
            case "getBlockPropertiesAt" -> Map.of();
            case "getBlockLightAt" -> (byte)0;
            case "getSkyLightAt" -> (byte)15;
            case "isBeacon" -> false;
            default -> throw new UnsupportedOperationException(m.getName());
        });
    }
    static void check(Lod lod)throws Exception{
        var encoder=new Encoder(8192);lod.encode(encoder);
        try(var in=new DataInputStream(new ByteArrayInputStream(encoder.toByteArray()))){
            in.readLong();in.readInt();
            byte[] data=in.readNBytes(in.readInt());
            try(var runs=new DataInputStream(new XZInputStream(new ByteArrayInputStream(data)))){
                for(int i=0;i<4096;i++){
                    int count=runs.readUnsignedShort(),last=HEIGHT;
                    if(count<=0)throw new AssertionError("Empty column");
                    for(int j=0;j<count;j++){
                        long p=runs.readLong();
                        int y=(int)((p>>>44)&4095),h=(int)((p>>>32)&4095);
                        if(h<=0||y+h!=last)throw new AssertionError("Invalid run: y="+y+" height="+h+" expected top="+last);
                        last=y;
                    }
                    if(last!=0)throw new AssertionError("Column did not reach minY");
                }
                if(runs.read()!=-1)throw new AssertionError("Extra column bytes");
            }
        }
    }
    public static void main(String[] args)throws Exception{
        SectionPosition p=new SectionPosition();p.setDetailLevel(6);
        check(new FullBuilder(fixture(),p).generate());
        check(new FastOverworldBuilder(fixture(),p).generate());
        System.out.println("PASS: real FullBuilder/FastOverworldBuilder vertical limits, including topmost solid and inconsistent heightmap");
    }
}
