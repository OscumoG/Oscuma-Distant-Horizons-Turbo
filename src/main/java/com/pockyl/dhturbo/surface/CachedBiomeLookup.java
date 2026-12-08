package com.pockyl.dhturbo.surface;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.LinearCongruentialGenerator;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;

/** Exact vanilla biome zoom with reusable random offsets. One instance per worker; no speculative biome queries. */
public final class CachedBiomeLookup {
    private static final int MAX_QUARTS = 1 << 16;
    private static final int MAX_CELLS = 1 << 12;
    private final BiomeResolver source;
    private final long zoomSeed;
    private final Long2ObjectOpenHashMap<Holder<Biome>> quarts = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<double[]> offsets = new Long2ObjectOpenHashMap<>();

    public CachedBiomeLookup(BiomeResolver source, long zoomSeed) {
        this.source = source;
        this.zoomSeed = zoomSeed;
    }

    /** Preserve the previous pass-boundary eviction policy and, with it, Climate.RTree's query history. */
    public void beginPass() {
        if (quarts.size() > MAX_QUARTS) quarts.clear();
    }

    public Holder<Biome> getBiome(BlockPos position) {
        return getBiome(position.getX(), position.getY(), position.getZ());
    }

    public Holder<Biome> getBiome(int x, int y, int z) {
        int bx = x - 2, by = y - 2, bz = z - 2;
        int qx = bx >> 2, qy = by >> 2, qz = bz >> 2;
        long key = BlockPos.asLong(qx, qy, qz);
        double[] cell = offsets.get(key);
        if (cell == null) {
            cell = offsets(qx, qy, qz);
            if (offsets.size() >= MAX_CELLS) offsets.clear();
            offsets.put(key, cell);
        }
        double fx = (bx & 3) / 4.0, fy = (by & 3) / 4.0, fz = (bz & 3) / 4.0;
        int closest = 0;
        double best = Double.POSITIVE_INFINITY;
        for (int corner = 0; corner < 8; corner++) {
            // Keep vanilla's subtraction, addition, summation order and strict comparison exactly.
            double dx = ((corner & 4) == 0 ? fx : fx - 1.0) + cell[corner * 3];
            double dy = ((corner & 2) == 0 ? fy : fy - 1.0) + cell[corner * 3 + 1];
            double dz = ((corner & 1) == 0 ? fz : fz - 1.0) + cell[corner * 3 + 2];
            double distance = dz * dz + dy * dy + dx * dx;
            if (best > distance) { best = distance; closest = corner; }
        }
        // Query only the selected quart, just as vanilla does. Extra queries can change Climate.RTree tie-breaks.
        return noiseBiome(qx + (closest >> 2), qy + ((closest >> 1) & 1), qz + (closest & 1));
    }

    private double[] offsets(int qx, int qy, int qz) {
        double[] result = new double[24];
        for (int corner = 0; corner < 8; corner++) {
            int x = qx + (corner >> 2), y = qy + ((corner >> 1) & 1), z = qz + (corner & 1);
            long value = zoomSeed;
            value = LinearCongruentialGenerator.next(value, x);
            value = LinearCongruentialGenerator.next(value, y);
            value = LinearCongruentialGenerator.next(value, z);
            value = LinearCongruentialGenerator.next(value, x);
            value = LinearCongruentialGenerator.next(value, y);
            value = LinearCongruentialGenerator.next(value, z);
            result[corner * 3] = fiddle(value);
            value = LinearCongruentialGenerator.next(value, zoomSeed);
            result[corner * 3 + 1] = fiddle(value);
            value = LinearCongruentialGenerator.next(value, zoomSeed);
            result[corner * 3 + 2] = fiddle(value);
        }
        return result;
    }

    private static double fiddle(long value) {
        // BiomeManager.getFiddle in the supported Minecraft 26.3 runtime.
        return (((value >> 24) & 1023L) - 512L) * 8.7890625E-4;
    }

    private Holder<Biome> noiseBiome(int qx, int qy, int qz) {
        long key = BlockPos.asLong(qx, qy, qz);
        Holder<Biome> result = quarts.get(key);
        if (result == null) {
            result = source.getNoiseBiome(qx, qy, qz);
            quarts.put(key, result);
        }
        return result;
    }
}
