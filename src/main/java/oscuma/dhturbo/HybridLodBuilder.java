package oscuma.dhturbo;

import java.io.*;
import java.util.*;
import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.dataobject.*;
import no.jckf.dhsupport.core.enums.*;
import no.jckf.dhsupport.core.world.WorldInterface;
import org.tukaani.xz.*;

/** Pure section assembly. Callers must supply immutable snapshots and an audited noise-only sampler. */
public final class HybridLodBuilder {
    public static final int WIDTH = 64, CHUNK = 16;
    public record Layer(String biome, String block, Map<String,String> properties,
                        int bottom, int top, int sky, int light) {
        public Layer {
            Objects.requireNonNull(biome); Objects.requireNonNull(block);
            properties = Collections.unmodifiableMap(new TreeMap<>(properties));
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
    @FunctionalInterface public interface TurboSampler { List<List<Layer>> sample(int minX, int minZ, int width); }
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
        boolean needsTurbo = false;
        for (int x=0; x<4; x++) for (int z=0; z<4; z++) {
            var result = reader.read(Math.floorDiv(minX, CHUNK)+x, Math.floorDiv(minZ, CHUNK)+z);
            if (result == null || result instanceof Unknown) throw new IllegalStateException("Chunk existence unknown");
            chunks[columnIndex(x,z,4)] = result;
            needsTurbo |= result instanceof Absent;
        }
        // One noise tile per section, and none for completely explored terrain.
        List<List<Layer>> synthetic = needsTurbo ? Objects.requireNonNull(turbo.sample(minX,minZ,WIDTH)) : List.of();
        if (needsTurbo && synthetic.size() != WIDTH*WIDTH) throw new IllegalStateException("Incomplete Turbo tile");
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
        var columns = new ArrayList<List<DataPoint>>(WIDTH*WIDTH);
        for(var layers:layersByColumn){
            var points = new ArrayList<DataPoint>();
            // Turbo emits bottom-to-top runs with Y relative to world minimum; DHS expects top-to-bottom.
            var ordered = new ArrayList<>(layers);
            ordered.sort(Comparator.comparingInt(Layer::bottom));
            int next = 0;
            for (var layer : ordered) {
                if (layer.bottom()!=next || layer.top()>height) throw new IllegalArgumentException("Gap, overlap or out-of-height column");
                next = layer.top();
            }
            if (next != height) throw new IllegalArgumentException("Incomplete vertical coverage");
            for (int i=ordered.size()-1; i>=0; i--) {
                var layer=ordered.get(i);
                var material=new Material(layer.biome(),layer.block(),layer.properties());
                int id=ids.computeIfAbsent(material,m->{mappings.add(new IdMapping(m.biome(),m.block(),m.properties()));return mappings.size()-1;});
                var point=new DataPoint();
                point.setMappingId(id); point.setStartY(layer.bottom()); point.setHeight(layer.top()-layer.bottom());
                point.setSkyLight((byte)layer.sky()); point.setBlockLight((byte)layer.light());
                points.add(point);
            }
            columns.add(List.copyOf(points));
        }
        return new HybridLod(world, position, mappings, columns, beacons, steps);
    }

    public static final class HybridLod extends Lod {
        private final byte[] steps;
        private HybridLod(WorldInterface world, SectionPosition position, List<IdMapping> mappings,
                          List<List<DataPoint>> columns, List<Beacon> beacons, byte[] steps) {
            super(world,position,List.copyOf(mappings),List.copyOf(columns),List.copyOf(beacons));
            this.steps=steps.clone();
        }
        public byte[] generationSteps() { return steps.clone(); }
        public List<DataPoint> column(int x,int z) { return List.copyOf(columns.get(columnIndex(x,z,WIDTH))); }
        public IdMapping mapping(int id) { return idMappings.get(id); }
        @Override protected void encodeColumnGenerationStep(Encoder out) { writeCompressed(out,steps); }
        @Override protected void encodeWorldCompressionType(Encoder out) { writeCompressed(out,new byte[WIDTH*WIDTH]); }
        private void writeCompressed(Encoder out, byte[] raw) {
            byte[] packed=compress(raw); out.writeInt(packed.length); out.write(packed);
        }
        @Override protected byte[] compress(byte[] raw) {
            if (Lod.compressionType!=CompressionType.LZMA2) throw new IllegalStateException("Unsupported compression");
            return compressXz(raw);
        }
    }

    /** Close the stream before extracting bytes, and propagate compression errors. */
    public static byte[] compressXz(byte[] raw) {
        try {
            var output=new ByteArrayOutputStream();
            var options=new LZMA2Options(3);
            int dict=4096;
            while(dict<raw.length && dict<1048576) dict*=2;
            options.setDictSize(dict);
            try (var stream=new XZOutputStream(output,options,4)) { stream.write(raw); }
            return output.toByteArray();
        } catch(IOException e) { throw new UncheckedIOException(e); }
    }
}
