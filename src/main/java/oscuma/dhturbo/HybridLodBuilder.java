package oscuma.dhturbo;

import java.util.*;
import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.dataobject.*;
import no.jckf.dhsupport.core.enums.*;
import no.jckf.dhsupport.core.world.WorldInterface;

/** Pure section assembly. Callers must supply immutable snapshots and an audited noise-only sampler. */
public final class HybridLodBuilder {
    public static final int WIDTH = 64, CHUNK = 16;
    private final int compressionPreset;
    public HybridLodBuilder() { this(1); }
    public HybridLodBuilder(int compressionPreset) {
        if(compressionPreset<0||compressionPreset>9)throw new IllegalArgumentException("Invalid XZ preset");
        this.compressionPreset=compressionPreset;
    }

    /** Shared immutable block-state properties; external mutable maps still get a defensive, sorted copy. */
    private static final class ImmutableProperties extends AbstractMap<String,String> {
        private final Map<String,String> values;
        private final int hash;
        ImmutableProperties(Map<String,String> values){this.values=Collections.unmodifiableMap(new TreeMap<>(values));this.hash=this.values.hashCode();}
        @Override public Set<Map.Entry<String,String>> entrySet(){return values.entrySet();}
        @Override public String get(Object key){return values.get(key);}
        @Override public int hashCode(){return hash;}
    }
    public static Map<String,String> immutableProperties(Map<String,String> properties){
        Objects.requireNonNull(properties);
        if(properties.isEmpty())return Map.of();
        return properties instanceof ImmutableProperties?properties:new ImmutableProperties(properties);
    }
    public record Layer(String biome, String block, Map<String,String> properties,
                        int bottom, int top, int sky, int light) {
        public Layer {
            Objects.requireNonNull(biome); Objects.requireNonNull(block);
            properties = immutableProperties(properties);
            if (biome.isBlank() || block.isBlank() || bottom < 0 || top <= bottom || top > 4095
                    || sky < 0 || sky > 15 || light < 0 || light > 15)
                throw new IllegalArgumentException("Invalid LOD layer");
        }
    }
    /** A snapshot is either confirmed absent, present, or unknown. Unknown must never trigger Turbo. */
    public sealed interface ChunkResult permits Absent, Present, Unknown {}
    public record Absent() implements ChunkResult {}
    public record Unknown() implements ChunkResult {}
    public record Present(List<List<Layer>> columns, List<Beacon> beacons) implements ChunkResult {
        public Present {
            columns = columns.stream().map(List::copyOf).toList();
            beacons = List.copyOf(beacons);
            if (columns.size() != CHUNK * CHUNK) throw new IllegalArgumentException("Incomplete chunk snapshot");
        }
    }
    @FunctionalInterface public interface ChunkReader { ChunkResult read(int chunkX, int chunkZ); }
    @FunctionalInterface public interface TurboSampler {
        List<List<Layer>> sample(int minX, int minZ, int width);
        /** A tile may skip final column construction for real chunks while retaining its complete noise border. */
        default List<List<Layer>> sampleMissing(int minX,int minZ,int width,int missingMask){
            return sample(minX,minZ,width);
        }
    }
    private record Material(String biome, String block, Map<String,String> properties) {}

    public static int columnIndex(int x, int z, int width) {
        if (x < 0 || z < 0 || x >= width || z >= width) throw new IllegalArgumentException("Column out of bounds");
        return x * width + z; // DHS FullBuilder iterates X, then Z.
    }

    public HybridLod build(WorldInterface world, SectionPosition position, int height,
                           ChunkReader reader, TurboSampler turbo) {
        Objects.requireNonNull(position); Objects.requireNonNull(reader); Objects.requireNonNull(turbo);
        if (Lod.width != WIDTH || position.getDetailLevel() != 6 || height < 1 || height > 4095)
            throw new IllegalArgumentException("Unsupported section or height");
        int minX = Math.multiplyExact(position.getX(), WIDTH);
        int minZ = Math.multiplyExact(position.getZ(), WIDTH);
        var chunks = new ChunkResult[16];
        int missingMask = 0;
        for (int x=0; x<4; x++) for (int z=0; z<4; z++) {
            var result = reader.read(Math.floorDiv(minX, CHUNK)+x, Math.floorDiv(minZ, CHUNK)+z);
            if (result == null || result instanceof Unknown) throw new IllegalStateException("Chunk existence unknown");
            chunks[columnIndex(x,z,4)] = result;
            if(result instanceof Absent)missingMask|=1<<columnIndex(x,z,4);
        }
        // One noise tile per section, and none for completely explored terrain.
        List<List<Layer>> synthetic = missingMask!=0 ? Objects.requireNonNull(turbo.sampleMissing(minX,minZ,WIDTH,missingMask)) : List.of();
        if (missingMask!=0 && synthetic.size() != WIDTH*WIDTH) throw new IllegalStateException("Incomplete Turbo tile");
        var layersByColumn = new ArrayList<List<Layer>>(WIDTH*WIDTH);
        var beacons = new ArrayList<Beacon>();
        for (var chunk : chunks) if (chunk instanceof Present p) beacons.addAll(p.beacons());
        byte[] steps = new byte[WIDTH*WIDTH];
        for (int x=0; x<WIDTH; x++) for (int z=0; z<WIDTH; z++) {
            int index = columnIndex(x,z,WIDTH);
            var chunk = chunks[columnIndex(x/CHUNK,z/CHUNK,4)];
            boolean real = chunk instanceof Present;
            List<Layer> layers = real ? ((Present)chunk).columns().get(columnIndex(x%CHUNK,z%CHUNK,CHUNK)) : synthetic.get(index);
            steps[index] = (byte)(real ? GenerationStep.LIGHT.value : GenerationStep.SURFACE.value);
            layersByColumn.add(layers);
        }
        return assemble(world,position,height,layersByColumn,beacons,steps);
    }

    /** Prediction-only coarse sections use the same wire format with a wider packed position. */
    public HybridLod buildPredicted(WorldInterface world,SectionPosition position,int height,List<List<Layer>> layers){
        if(position.getDetailLevel()<7||position.getDetailLevel()>8||height<1||height>4095||Lod.width!=WIDTH)
            throw new IllegalArgumentException("Unsupported coarse section or height");
        byte[] steps=new byte[WIDTH*WIDTH];Arrays.fill(steps,(byte)GenerationStep.SURFACE.value);
        return assemble(world,position,height,layers,List.of(),steps);
    }

    private HybridLod assemble(WorldInterface world,SectionPosition position,int height,List<List<Layer>> layersByColumn,
                               List<Beacon> beacons,byte[] steps){
        if(layersByColumn.size()!=WIDTH*WIDTH)throw new IllegalStateException("Incomplete LOD tile");
        var ids = new LinkedHashMap<Material,Integer>();
        var mappings = new ArrayList<IdMapping>();
        // Encode packed longs directly: DataPoint objects and per-column lists are only needed by diagnostics.
        var rawColumns = new Encoder(128*1024);
        int[] offsets = new int[WIDTH*WIDTH];
        int columnIndex=0,offset=0;
        for(var layers:layersByColumn){
            // Turbo emits bottom-to-top runs with Y relative to world minimum; DHS expects top-to-bottom.
            List<Layer> ordered=layers;
            for(int i=1;i<layers.size();i++)if(layers.get(i).bottom()<layers.get(i-1).bottom()){
                ordered=new ArrayList<>(layers);ordered.sort(Comparator.comparingInt(Layer::bottom));break;
            }
            int next = 0;
            for (var layer : ordered) {
                if (layer.bottom()!=next || layer.top()>height) throw new IllegalArgumentException("Gap, overlap or out-of-height column");
                next = layer.top();
            }
            if (next != height) throw new IllegalArgumentException("Incomplete vertical coverage");
            if(ordered.size()>0xffff)throw new IllegalArgumentException("Too many column runs");
            offsets[columnIndex++]=offset;
            rawColumns.writeShort(ordered.size());
            offset+=2+ordered.size()*Long.BYTES;
            for (int i=ordered.size()-1; i>=0; i--) {
                var layer=ordered.get(i);
                var material=new Material(layer.biome(),layer.block(),layer.properties());
                int id=ids.computeIfAbsent(material,m->{mappings.add(new IdMapping(m.biome(),m.block(),m.properties()));return mappings.size()-1;});
                long packed=(id&0xffffffffL)|((long)(layer.top()-layer.bottom())<<32)
                    |((long)layer.bottom()<<44)|((long)layer.sky()<<56)|((long)layer.light()<<60);
                rawColumns.writeLong(packed);
            }
        }
        return new HybridLod(world, position, mappings, rawColumns.toByteArray(),offsets,beacons,steps,compressionPreset);
    }

    public static final class HybridLod extends Lod {
        private final byte[] steps;
        private final byte[] rawColumns;
        private final int[] offsets;
        private static final java.util.concurrent.atomic.AtomicReferenceArray<byte[]> SURFACE_STEPS=new java.util.concurrent.atomic.AtomicReferenceArray<>(10);
        private static final java.util.concurrent.atomic.AtomicReferenceArray<byte[]> REAL_STEPS=new java.util.concurrent.atomic.AtomicReferenceArray<>(10);
        private static final java.util.concurrent.atomic.AtomicReferenceArray<byte[]> WORLD_TYPES=new java.util.concurrent.atomic.AtomicReferenceArray<>(10);
        private static final byte[] WORLD_TYPES_RAW=new byte[WIDTH*WIDTH];
        private HybridLod(WorldInterface world, SectionPosition position, List<IdMapping> mappings,
                          byte[] rawColumns,int[] offsets,List<Beacon> beacons,byte[] steps,int preset) {
            super(world,position,List.copyOf(mappings),List.of(),List.copyOf(beacons));
            this.steps=steps.clone();
            this.rawColumns=rawColumns;this.offsets=offsets;setCompressionPreset(preset);
        }
        public byte[] generationSteps() { return steps.clone(); }
        public List<DataPoint> column(int x,int z) {
            var input=java.nio.ByteBuffer.wrap(rawColumns);input.position(offsets[columnIndex(x,z,WIDTH)]);
            int size=Short.toUnsignedInt(input.getShort());var points=new ArrayList<DataPoint>(size);
            for(int i=0;i<size;i++){
                long packed=input.getLong();var point=new DataPoint();point.setMappingId((int)packed);
                point.setHeight((int)(packed>>>32)&0xfff);point.setStartY((int)(packed>>>44)&0xfff);
                point.setSkyLight((byte)((packed>>>56)&15));point.setBlockLight((byte)(packed>>>60));points.add(point);
            }
            return List.copyOf(points);
        }
        public IdMapping mapping(int id) { return idMappings.get(id); }
        @Override protected void encodeData(Encoder out){writeCompressed(out,rawColumns);}
        @Override protected void encodeColumnGenerationStep(Encoder out) {
            byte value=steps[0];boolean uniform=true;
            for(int i=1;i<steps.length;i++)if(steps[i]!=value){uniform=false;break;}
            if(uniform&&(value==GenerationStep.SURFACE.value||value==GenerationStep.LIGHT.value)){
                writeCached(out,value==GenerationStep.SURFACE.value?SURFACE_STEPS:REAL_STEPS,steps);
            }else writeCompressed(out,steps);
        }
        @Override protected void encodeWorldCompressionType(Encoder out){writeCached(out,WORLD_TYPES,WORLD_TYPES_RAW);}
        private void writeCached(Encoder out,java.util.concurrent.atomic.AtomicReferenceArray<byte[]> cache,byte[] raw){
            byte[] packed=cache.get(compressionPreset);
            if(packed==null){packed=compress(raw);cache.compareAndSet(compressionPreset,null,packed);}
            out.writeInt(packed.length);out.write(packed);
        }
        private void writeCompressed(Encoder out, byte[] raw) {
            byte[] packed=compress(raw); out.writeInt(packed.length); out.write(packed);
        }
        @Override protected byte[] compress(byte[] raw) {
            if (Lod.compressionType!=CompressionType.LZMA2) throw new IllegalStateException("Unsupported compression");
            return Lod.compressXz(raw,compressionPreset);
        }
    }

    /** Close the stream before extracting bytes, and propagate compression errors. */
    public static byte[] compressXz(byte[] raw) {
        return Lod.compressXz(raw,3);
    }
}
