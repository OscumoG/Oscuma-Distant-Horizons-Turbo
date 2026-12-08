package oscuma.dhturbo;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Pure bounded planning: no world reads, chunk generation or materialized region-sized lists. */
public final class TurboPrefetchPlanner {
    public static final int WORLD_LIMIT = 30_000_000;
    public static final int MAX_RADIUS_CHUNKS = 1024;

    public record Section(int detail, int x, int z) {
        public Section {
            if (detail < 6 || detail > 8) throw new IllegalArgumentException("El detalle debe ser 6, 7 u 8.");
        }
        public boolean withinWorld() {
            long width = 1L << detail, minX = x * width, minZ = z * width;
            return minX >= -WORLD_LIMIT && minZ >= -WORLD_LIMIT
                && minX + width <= WORLD_LIMIT && minZ + width <= WORLD_LIMIT;
        }
    }

    public record Motion(UUID world, double x, double z, long atNanos) {
        public Motion {
            Objects.requireNonNull(world);
            if (!Double.isFinite(x) || !Double.isFinite(z)) throw new IllegalArgumentException("Invalid position");
        }
    }

    private record Bounds(int minX, int maxX, int minZ, int maxZ, int centerX, int centerZ) {
        long count() { return Math.max(0L, (long)maxX - minX + 1) * Math.max(0L, (long)maxZ - minZ + 1); }
        boolean contains(int x, int z) { return x >= minX && x <= maxX && z >= minZ && z <= maxZ; }
    }

    /** Square area in blocks, centre-first at each requested detail; zero means 8, then 7, then 6. */
    public static final class Plan {
        private final int[] details;
        private final Bounds[] bounds;
        private final long total;
        private int phase;
        private long emitted, phaseEmitted;
        private int ring, sideOffset;

        public Plan(int centerX, int centerZ, int radiusChunks, int detail) {
            if (radiusChunks < 1 || radiusChunks > MAX_RADIUS_CHUNKS)
                throw new IllegalArgumentException("El radio debe estar entre 1 y 1024 chunks.");
            if (detail != 0 && (detail < 6 || detail > 8))
                throw new IllegalArgumentException("Usa detalle 6, 7, 8 o progressive.");
            long radius = radiusChunks * 16L;
            long minX = centerX - radius, minZ = centerZ - radius;
            long maxX = centerX + radius, maxZ = centerZ + radius;
            if (minX < -WORLD_LIMIT || minZ < -WORLD_LIMIT || maxX > WORLD_LIMIT || maxZ > WORLD_LIMIT)
                throw new IllegalArgumentException("El área solicitada sale de los límites de Minecraft.");
            details = detail == 0 ? new int[]{8, 7, 6} : new int[]{detail};
            bounds = new Bounds[details.length];
            long count = 0;
            for (int i = 0; i < details.length; i++) {
                int width = 1 << details[i];
                int lowX = (int)Math.max(Math.floorDiv(minX, width), Math.ceilDiv(-WORLD_LIMIT, width));
                int lowZ = (int)Math.max(Math.floorDiv(minZ, width), Math.ceilDiv(-WORLD_LIMIT, width));
                int highX = (int)Math.min(Math.floorDiv(maxX - 1, width), Math.floorDiv(WORLD_LIMIT - width, width));
                int highZ = (int)Math.min(Math.floorDiv(maxZ - 1, width), Math.floorDiv(WORLD_LIMIT - width, width));
                int cx = lowX <= highX ? Math.clamp(Math.floorDiv(centerX, width), lowX, highX) : lowX;
                int cz = lowZ <= highZ ? Math.clamp(Math.floorDiv(centerZ, width), lowZ, highZ) : lowZ;
                bounds[i] = new Bounds(lowX, highX, lowZ, highZ, cx, cz);
                count += bounds[i].count();
            }
            total = count;
        }

        public long total() { return total; }
        public long remaining() { return total - emitted; }
        public int currentDetail() { return phase < details.length ? details[phase] : 0; }

        /** Returns null when exhausted. Memory use is independent of the radius. */
        public Section next() {
            while (phase < details.length) {
                Bounds area = bounds[phase];
                if (phaseEmitted >= area.count()) { phase++; phaseEmitted = 0; ring = 0; sideOffset = 0; continue; }
                int dx, dz;
                if (ring == 0) { dx = 0; dz = 0; ring = 1; }
                else {
                    int side = sideOffset / (2 * ring), along = sideOffset % (2 * ring);
                    switch (side) {
                        case 0 -> { dx = -ring + along; dz = -ring; }
                        case 1 -> { dx = ring; dz = -ring + along; }
                        case 2 -> { dx = ring - along; dz = ring; }
                        default -> { dx = -ring; dz = ring - along; }
                    }
                    if (++sideOffset == 8 * ring) { ring++; sideOffset = 0; }
                }
                int x = area.centerX + dx, z = area.centerZ + dz;
                if (area.contains(x, z)) {
                    phaseEmitted++; emitted++;
                    return new Section(details[phase], x, z);
                }
            }
            return null;
        }
    }

    /** Movement deltas also capture vehicle plugins that move passengers with teleports. */
    public static List<Section> ahead(Motion previous, Motion current, int lookaheadSeconds, int maxChunks) {
        if (previous == null || current == null || !previous.world.equals(current.world)) return List.of();
        if (lookaheadSeconds < 1 || lookaheadSeconds > 30 || maxChunks < 4 || maxChunks > 64)
            throw new IllegalArgumentException("Invalid prefetch horizon");
        double seconds = (current.atNanos - previous.atNanos) / 1e9;
        if (seconds < .2 || seconds > 5) return List.of();
        double dx = current.x - previous.x, dz = current.z - previous.z, distance = Math.hypot(dx, dz);
        double speed = distance / seconds;
        // Very long jumps are location changes, not useful estimates of a flight path.
        if (speed < 2 || speed > 256 || distance > 1024) return List.of();
        double ux = dx / distance, uz = dz / distance;
        double ahead = Math.clamp(speed * lookaheadSeconds, 64, maxChunks * 16);
        var targets = new LinkedHashSet<Section>();
        add(targets, current.x + ux * 64, current.z + uz * 64, 6);
        add(targets, current.x + ux * ahead, current.z + uz * ahead, 8);
        add(targets, current.x + ux * ahead / 2, current.z + uz * ahead / 2, 7);
        add(targets, current.x + ux * ahead / 2, current.z + uz * ahead / 2, 6);
        add(targets, current.x + ux * ahead, current.z + uz * ahead, 7);
        add(targets, current.x + ux * ahead, current.z + uz * ahead, 6);
        // A narrow corridor rather than a square: useful while turning, with a bounded workload.
        for (int side : new int[]{-1, 1}) {
            add(targets, current.x + ux * ahead / 2 - uz * 64 * side,
                current.z + uz * ahead / 2 + ux * 64 * side, 6);
            add(targets, current.x + ux * ahead - uz * 128 * side,
                current.z + uz * ahead + ux * 128 * side, 8);
        }
        return List.copyOf(targets);
    }

    private static void add(LinkedHashSet<Section> output, double x, double z, int detail) {
        if (!Double.isFinite(x) || !Double.isFinite(z) || Math.abs(x) >= WORLD_LIMIT || Math.abs(z) >= WORLD_LIMIT) return;
        int width = 1 << detail;
        Section section = new Section(detail, Math.floorDiv((int)Math.floor(x), width), Math.floorDiv((int)Math.floor(z), width));
        if (section.withinWorld()) output.add(section);
    }

    private TurboPrefetchPlanner() {}
}
