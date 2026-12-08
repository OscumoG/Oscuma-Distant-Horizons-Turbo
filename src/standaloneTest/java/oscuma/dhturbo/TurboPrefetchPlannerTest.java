package oscuma.dhturbo;

import java.util.*;

/** Bounded, deterministic tests for the plan used by the Folia controller. */
public final class TurboPrefetchPlannerTest {
    private static int assertions;
    private static void check(boolean value) { assertions++; if (!value) throw new AssertionError("Assertion " + assertions); }
    private static void invalid(Runnable action) {
        try { action.run(); throw new AssertionError("Expected invalid request"); }
        catch (IllegalArgumentException expected) { assertions++; }
    }

    public static void main(String[] args) {
        progressive(); negativeCoordinates(); exhaustiveBounds(); worldEdges(); limits(); direction();
        System.out.println("PASS: " + assertions + " prefetch planner assertions; progressive ordering, negative/world bounds, lazy maximum radius and movement horizon");
    }

    private static void progressive() {
        var plan = new TurboPrefetchPlanner.Plan(0, 0, 8, 0);
        check(plan.total() == 24 && plan.remaining() == 24 && plan.currentDetail() == 8);
        var seen = new HashSet<TurboPrefetchPlanner.Section>();
        var counts = new TreeMap<Integer, Integer>();
        TurboPrefetchPlanner.Section next;
        int lastDetail = 8, lastRing = -1;
        while ((next = plan.next()) != null) {
            check(seen.add(next)); check(next.withinWorld()); check(next.detail() <= lastDetail);
            if (lastDetail != next.detail()) lastRing = -1;
            int ring = Math.max(Math.abs(next.x()), Math.abs(next.z()));
            check(ring >= lastRing); lastRing = ring; lastDetail = next.detail();
            counts.merge(next.detail(), 1, Integer::sum);
            check(plan.remaining() == plan.total() - seen.size());
        }
        check(counts.equals(Map.of(8, 4, 7, 4, 6, 16)));
        check(plan.remaining() == 0 && plan.currentDetail() == 0 && plan.next() == null);
    }

    private static void negativeCoordinates() {
        var plan = new TurboPrefetchPlanner.Plan(-65, -129, 1, 6);
        check(plan.next().equals(new TurboPrefetchPlanner.Section(6, -2, -3)));
        var cells = new HashSet<TurboPrefetchPlanner.Section>();
        cells.add(new TurboPrefetchPlanner.Section(6, -2, -3));
        for (var next = plan.next(); next != null; next = plan.next()) cells.add(next);
        check(cells.equals(Set.of(new TurboPrefetchPlanner.Section(6, -2, -3), new TurboPrefetchPlanner.Section(6, -1, -3),
            new TurboPrefetchPlanner.Section(6, -2, -2), new TurboPrefetchPlanner.Section(6, -1, -2))));
    }

    private static void exhaustiveBounds() {
        var random = new Random(0xD157A7L);
        for (int i = 0; i < 50; i++) {
            int x = random.nextInt(4000) - 2000, z = random.nextInt(4000) - 2000;
            int radius = 1 + random.nextInt(20), detail = 6 + random.nextInt(3), width = 1 << detail;
            var plan = new TurboPrefetchPlanner.Plan(x, z, radius, detail);
            var expected = new HashSet<TurboPrefetchPlanner.Section>();
            for (int cx = Math.floorDiv(x - radius * 16, width); cx <= Math.floorDiv(x + radius * 16 - 1, width); cx++)
                for (int cz = Math.floorDiv(z - radius * 16, width); cz <= Math.floorDiv(z + radius * 16 - 1, width); cz++)
                    expected.add(new TurboPrefetchPlanner.Section(detail, cx, cz));
            check(plan.total() == expected.size());
            for (var next = plan.next(); next != null; next = plan.next()) check(expected.remove(next));
            check(expected.isEmpty());
        }
    }

    private static void worldEdges() {
        for (int sign : new int[]{-1, 1}) {
            int nearEdge = sign * (TurboPrefetchPlanner.WORLD_LIMIT - 16);
            var plan = new TurboPrefetchPlanner.Plan(nearEdge, nearEdge, 1, 0);
            // A level-8 cell would cross the world edge, but its complete level-7 and level-6 children remain valid.
            check(plan.total() == 2);
            var first = plan.next(); check(first.detail() == 7 && first.withinWorld());
            var second = plan.next(); check(second.detail() == 6 && second.withinWorld());
            check(plan.next() == null);
        }
        invalid(() -> new TurboPrefetchPlanner.Plan(29_999_985, 0, 1, 0));
        invalid(() -> new TurboPrefetchPlanner.Plan(-29_999_985, 0, 1, 0));
        invalid(() -> new TurboPrefetchPlanner.Plan(0, 29_999_985, 1, 0));
        invalid(() -> new TurboPrefetchPlanner.Plan(Integer.MAX_VALUE, Integer.MIN_VALUE, 1024, 0));
        check(!new TurboPrefetchPlanner.Section(8, Integer.MAX_VALUE, Integer.MIN_VALUE).withinWorld());
    }

    private static void limits() {
        invalid(() -> new TurboPrefetchPlanner.Plan(0, 0, 0, 0));
        invalid(() -> new TurboPrefetchPlanner.Plan(0, 0, 1025, 0));
        invalid(() -> new TurboPrefetchPlanner.Plan(0, 0, -1, 6));
        invalid(() -> new TurboPrefetchPlanner.Plan(0, 0, 1, 5));
        invalid(() -> new TurboPrefetchPlanner.Plan(0, 0, 1, 9));
        invalid(() -> new TurboPrefetchPlanner.Section(5, 0, 0));
        var maximum = new TurboPrefetchPlanner.Plan(0, 0, 1024, 0);
        check(maximum.total() == 344064);
        long count = 0;
        // Consume lazily without retaining the area; the controller likewise stores only its active window.
        for (var next = maximum.next(); next != null; next = maximum.next()) {
            count++;
            if (!next.withinWorld()) throw new AssertionError("Outside world");
        }
        check(count == maximum.total() && maximum.remaining() == 0);
    }

    private static TurboPrefetchPlanner.Motion motion(UUID world, double x, double z, double seconds) {
        return new TurboPrefetchPlanner.Motion(world, x, z, (long)(seconds * 1e9));
    }

    private static void direction() {
        UUID world = new UUID(0, 1);
        var origin = motion(world, 0, 0, 0);
        var east = TurboPrefetchPlanner.ahead(origin, motion(world, 32, 0, 1), 12, 64);
        check(!east.isEmpty() && east.size() <= 10 && new HashSet<>(east).size() == east.size());
        check(east.getFirst().equals(new TurboPrefetchPlanner.Section(6, 1, 0)));
        check(east.contains(new TurboPrefetchPlanner.Section(8, 1, 0)));
        for (var section : east) { check(section.withinWorld()); check(section.x() >= 0); }
        var west = TurboPrefetchPlanner.ahead(origin, motion(world, -32, 0, 1), 12, 64);
        check(west.getFirst().equals(new TurboPrefetchPlanner.Section(6, -2, 0)));
        for (var section : west) check(section.x() < 0);
        var north = TurboPrefetchPlanner.ahead(origin, motion(world, 0, -32, 1), 12, 64);
        check(north.getFirst().equals(new TurboPrefetchPlanner.Section(6, 0, -2)));
        for (var section : north) check(section.z() < 0);
        // Fast movement is capped at 64 chunks; bounded displacement also supports teleport-driven vehicles.
        var capped = TurboPrefetchPlanner.ahead(origin, motion(world, 200, 0, 1), 12, 64);
        check(capped.contains(new TurboPrefetchPlanner.Section(8, 4, 0)));
        check(capped.contains(new TurboPrefetchPlanner.Section(6, 19, 0)));
        var slower = TurboPrefetchPlanner.ahead(origin, motion(world, 10, 0, 1), 12, 64);
        check(slower.contains(new TurboPrefetchPlanner.Section(6, 2, 0)));
        check(TurboPrefetchPlanner.ahead(origin, motion(world, 0, 0, 1), 12, 64).isEmpty());
        check(TurboPrefetchPlanner.ahead(origin, motion(world, 1, 0, 1), 12, 64).isEmpty());
        check(TurboPrefetchPlanner.ahead(origin, motion(world, 257, 0, 1), 12, 64).isEmpty());
        check(TurboPrefetchPlanner.ahead(origin, motion(world, 1100, 0, 5), 12, 64).isEmpty());
        check(TurboPrefetchPlanner.ahead(origin, motion(world, 32, 0, 6), 12, 64).isEmpty());
        check(TurboPrefetchPlanner.ahead(origin, motion(world, 32, 0, .1), 12, 64).isEmpty());
        check(TurboPrefetchPlanner.ahead(origin, motion(new UUID(0, 2), 32, 0, 1), 12, 64).isEmpty());
        check(TurboPrefetchPlanner.ahead(null, origin, 12, 64).isEmpty());
        check(TurboPrefetchPlanner.ahead(origin, origin, 12, 64).isEmpty());
        invalid(() -> TurboPrefetchPlanner.ahead(origin, motion(world, 32, 0, 1), 31, 64));
        invalid(() -> TurboPrefetchPlanner.ahead(origin, motion(world, 32, 0, 1), 12, 65));
        invalid(() -> new TurboPrefetchPlanner.Motion(world, Double.NaN, 0, 0));
        for (var section : TurboPrefetchPlanner.ahead(motion(world, 29_999_800, 0, 0), motion(world, 29_999_832, 0, 1), 12, 64))
            check(section.withinWorld());
    }
}
