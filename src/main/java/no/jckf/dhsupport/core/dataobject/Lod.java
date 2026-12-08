/*
 * DH Support, server-side support for Distant Horizons.
 * Copyright (C) 2024 Jim C K Flaten
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package no.jckf.dhsupport.core.dataobject;

import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.enums.CompressionType;
import no.jckf.dhsupport.core.enums.GenerationStep;
import no.jckf.dhsupport.core.world.WorldInterface;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.XZ;
import org.tukaani.xz.XZOutputStream;
import org.tukaani.xz.ArrayCache;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * @see FullDataSourceV2DTO
 */
public class Lod extends DataObject
{
    public static int dataFormatVersion = 1;

    public static CompressionType compressionType = CompressionType.LZMA2;

    protected static final int MAX_DICT_SIZE = 1 << 20;

    public static int width = 64;

    protected static volatile byte[] compressedGenerationStep;

    protected static volatile byte[] compressedWorldCompressionType;

    protected WorldInterface worldInterface;

    protected SectionPosition position;

    protected List<IdMapping> idMappings;

    protected List<List<DataPoint>> columns;

    protected List<Beacon> beacons;

    // Legacy generation retains preset 3. Turbo can select a faster lossless preset per LOD.
    protected int compressionPreset = 3;
    private static final ThreadLocal<BoundedArrayCache> COMPRESSION_ARRAYS=ThreadLocal.withInitial(BoundedArrayCache::new);
    private static final AtomicReferenceArray<byte[]> GENERATION_STEPS_BY_PRESET=new AtomicReferenceArray<>(10);
    private static final AtomicReferenceArray<byte[]> WORLD_TYPES_BY_PRESET=new AtomicReferenceArray<>(10);

    public Lod setCompressionPreset(int preset) {
        if(preset<0||preset>9)throw new IllegalArgumentException("Invalid XZ preset");
        compressionPreset=preset;return this;
    }

    public Lod(WorldInterface worldInterface, SectionPosition position, List<IdMapping> idMappings, List<List<DataPoint>> columns, List<Beacon> beacons)
    {
        this.worldInterface = worldInterface;
        this.position = position;
        this.idMappings = idMappings;
        this.columns = columns;
        this.beacons = beacons;
    }

    protected void encodeData(Encoder encoder)
    {
        Encoder toCompress = new Encoder(8192);

        for (List<DataPoint> column : this.columns) {
            toCompress.writeShort(column.size());

            for (DataPoint dataPoint : column) {
                dataPoint.encode(toCompress);
            }
        }

        byte[] compressed = this.compress(toCompress.toByteArray());

        encoder.writeInt(compressed.length);
        encoder.write(compressed);
    }

    protected void encodeAdjacentData(Encoder encoder)
    {
        encoder.writeInt(0);
        encoder.writeInt(0);
        encoder.writeInt(0);
        encoder.writeInt(0);
    }

    protected void encodeColumnGenerationStep(Encoder encoder)
    {
        byte[] compressed = GENERATION_STEPS_BY_PRESET.get(compressionPreset);

        if (compressed == null) {
            byte[] bytesToCompress = new byte[Lod.width * Lod.width];
            Arrays.fill(bytesToCompress, (byte) GenerationStep.LIGHT.value);

            compressed = this.compress(bytesToCompress);
            GENERATION_STEPS_BY_PRESET.compareAndSet(compressionPreset,null,compressed);
            if(compressionPreset==3)Lod.compressedGenerationStep=compressed;
        }

        encoder.writeInt(compressed.length);
        encoder.write(compressed);
    }

    protected void encodeWorldCompressionType(Encoder encoder)
    {
        byte[] compressed = WORLD_TYPES_BY_PRESET.get(compressionPreset);

        if (compressed == null) {
            byte[] bytesToCompress = new byte[Lod.width * Lod.width]; // All zeroes means WorldCompressionType.STRICT

            compressed = this.compress(bytesToCompress);
            WORLD_TYPES_BY_PRESET.compareAndSet(compressionPreset,null,compressed);
            if(compressionPreset==3)Lod.compressedWorldCompressionType=compressed;
        }

        encoder.writeInt(compressed.length);
        encoder.write(compressed);
    }

    protected void encodeMappings(Encoder encoder)
    {
        Encoder toCompress = new Encoder(1024);

        toCompress.writeInt(this.idMappings.size());

        for (IdMapping mapping : this.idMappings) {
            mapping.encode(toCompress);
        }

        byte[] compressed = this.compress(toCompress.toByteArray());

        encoder.writeInt(compressed.length);
        encoder.write(compressed);
    }

    @Override
    public void encode(Encoder encoder)
    {
        this.position.encode(encoder);

        long now = System.currentTimeMillis();

        encoder.writeInt(0); // Checksum

        this.encodeData(encoder);
        this.encodeAdjacentData(encoder);
        this.encodeColumnGenerationStep(encoder);
        this.encodeWorldCompressionType(encoder);
        this.encodeMappings(encoder);

        encoder.writeByte(Lod.dataFormatVersion);

        encoder.writeByte(Lod.compressionType.value);

        encoder.writeBoolean(true); // Apply to parent
        encoder.writeBoolean(false); // Apply to children
        encoder.writeBoolean(false); // Regenerate

        encoder.writeLong(now); // Created at
        encoder.writeLong(now); // Updated at
    }

    protected byte[] compress(byte[] uncompressedData)
    {
        return compressXz(uncompressedData,compressionPreset);
    }

    /** Lossless XZ/CRC64 wire encoding, with at most 4 MiB of reusable scratch arrays per calling worker. */
    public static byte[] compressXz(byte[] uncompressedData,int preset)
    {
        ByteArrayOutputStream compressedStream = new ByteArrayOutputStream();

        try {
            LZMA2Options options = new LZMA2Options(preset);

            int dictSize = LZMA2Options.DICT_SIZE_MIN;

            while (dictSize < uncompressedData.length && dictSize < MAX_DICT_SIZE) {
                dictSize <<= 1;
            }

            options.setDictSize(dictSize);

            try (OutputStream compressorStream = new XZOutputStream(compressedStream, options, XZ.CHECK_CRC64,COMPRESSION_ARRAYS.get())) {
                compressorStream.write(uncompressedData);
            }
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to encode LOD", exception);
        }

        return compressedStream.toByteArray();
    }

    /** XZ streams never escape their calling worker; no shared cache lock or unbounded retained dictionaries. */
    private static final class BoundedArrayCache extends ArrayCache {
        private static final long MAX_BYTES=4L*1024*1024;
        private final ArrayDeque<Object> arrays=new ArrayDeque<>();
        private long bytes;
        @Override public byte[] getByteArray(int size,boolean zero){
            for(var iterator=arrays.iterator();iterator.hasNext();){
                Object value=iterator.next();
                if(value instanceof byte[] array&&array.length==size){
                    iterator.remove();bytes-=size;if(zero)Arrays.fill(array,(byte)0);return array;
                }
            }
            return new byte[size];
        }
        @Override public int[] getIntArray(int size,boolean zero){
            for(var iterator=arrays.iterator();iterator.hasNext();){
                Object value=iterator.next();
                if(value instanceof int[] array&&array.length==size){
                    iterator.remove();bytes-=4L*size;if(zero)Arrays.fill(array,0);return array;
                }
            }
            return new int[size];
        }
        @Override public void putArray(byte[] array){put(array,array.length);}
        @Override public void putArray(int[] array){put(array,4L*array.length);}
        private void put(Object array,long weight){
            if(weight>MAX_BYTES)return;
            while(!arrays.isEmpty()&&(arrays.size()>=16||bytes+weight>MAX_BYTES)){
                Object oldest=arrays.removeFirst();bytes-=oldest instanceof byte[] b?b.length:4L*((int[])oldest).length;
            }
            arrays.addLast(array);bytes+=weight;
        }
    }

    public List<Beacon> getBeacons()
    {
        return this.beacons;
    }
}
