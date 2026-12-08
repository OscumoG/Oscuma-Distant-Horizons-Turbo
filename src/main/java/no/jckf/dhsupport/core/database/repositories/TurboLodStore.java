package no.jckf.dhsupport.core.database.repositories;

import no.jckf.dhsupport.core.database.Database;
import no.jckf.dhsupport.core.database.models.LodModel;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;

/**
 * Persistent Turbo output in the same SQLite file as DHS. Fully real detail-6 output belongs to
 * {@code lods}; approximations retain their provenance and detail in {@code turbo_lods}. There is
 * no TTL, eviction on restart, or separate database. A stored prediction remains only a candidate:
 * the service must revalidate its source mask, generator identity and world before publishing it.
 *
 * Every JDBC operation uses the legacy repository's one database executor. The control monitor
 * protects only ticket state and task submission; it is never held during disk I/O. Invalidations
 * mark active tickets immediately, then enqueue deletes on that same executor. Consequently a
 * write racing an invalidation is either refused or followed by the ordered durable deletion.
 */
public final class TurboLodStore {
    private static final int MAX_PAYLOAD = 32 * 1024 * 1024;
    private static final String CREATE = """
        CREATE TABLE IF NOT EXISTS turbo_lods (
            worldId TEXT NOT NULL,
            detail INTEGER NOT NULL CHECK (detail BETWEEN 6 AND 8),
            x INTEGER NOT NULL,
            z INTEGER NOT NULL,
            fingerprint TEXT NOT NULL,
            realMask INTEGER NOT NULL CHECK (realMask BETWEEN 0 AND 65534),
            version INTEGER NOT NULL,
            timestamp INTEGER NOT NULL,
            data BLOB NOT NULL,
            beacons BLOB NOT NULL,
            PRIMARY KEY (worldId, detail, x, z)
        ) WITHOUT ROWID
        """;
    private static final String SAVE = "INSERT INTO turbo_lods "
        + "(worldId, detail, x, z, fingerprint, realMask, version, timestamp, data, beacons) "
        + "SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ? WHERE NOT EXISTS (SELECT 1 FROM lods "
        + "WHERE worldId = ? AND x BETWEEN ? AND ? AND z BETWEEN ? AND ?) "
        + "ON CONFLICT(worldId, detail, x, z) DO UPDATE SET "
        + "fingerprint=excluded.fingerprint, realMask=excluded.realMask, version=excluded.version, "
        + "timestamp=excluded.timestamp, data=excluded.data, beacons=excluded.beacons";
    private static final String DELETE = "DELETE FROM turbo_lods WHERE worldId = ? AND ("
        + "(detail = 6 AND x = ? AND z = ?) OR "
        + "(detail = 7 AND x = ? AND z = ?) OR "
        + "(detail = 8 AND x = ? AND z = ?))";
    private static final String DELETE_PREDICTION = "DELETE FROM turbo_lods WHERE worldId = ? AND ("
        + "(detail = 6 AND x = ? AND z = ? AND (realMask & ?) = 0) OR "
        + "(detail = 7 AND x = ? AND z = ?) OR "
        + "(detail = 8 AND x = ? AND z = ?))";

    private record Key(UUID world, int detail, int x, int z) {
        Key {
            Objects.requireNonNull(world);
            if (detail < 6 || detail > 8) throw new IllegalArgumentException("Unsupported LOD detail");
        }
        boolean contains(UUID id, int leafX, int leafZ) {
            int scale = 1 << (detail - 6);
            return world.equals(id) && x == Math.floorDiv(leafX, scale) && z == Math.floorDiv(leafZ, scale);
        }
    }

    /** A lease for one build/read. Closing it never erases previously committed LODs. */
    public static final class Ticket implements AutoCloseable {
        private final TurboLodStore owner;
        private final Key key;
        private volatile boolean invalid, closed;
        private int realMask = -1;
        private Ticket(TurboLodStore owner, Key key) { this.owner = owner; this.key = key; }
        public boolean isValid() { return !invalid && !closed; }
        @Override public void close() { owner.release(this); }
    }

    /** Owns copies of mutable model bytes so callers cannot change a queued write. */
    public record Entry(LodModel model, String fingerprint, int realMask) {
        public Entry {
            validateFingerprint(fingerprint);
            validateMask(model.getDetailLevel(), realMask);
            if (realMask == 0xffff) throw new IllegalArgumentException("Real LODs must use the legacy table");
            model = copyModel(model);
        }
        @Override public LodModel model() { return copyModel(model); }
    }

    public record Stats(long hits, long misses, long writes, long invalidations, long failures) {}
    public record BatchStats(long readRequests, long readQueries, long writeCommits, long committedRows) {}
    private record LoadRequest(Ticket ticket, String fingerprint, String compatibleFingerprint,
                               String alternateCompatibleFingerprint, String v029Fingerprint, int sourceMask) {}
    private record SaveRequest(Ticket ticket, Entry entry) {}
    @FunctionalInterface private interface SqlTask<T> { T run() throws SQLException; }

    private final Database database;
    private final AsyncLodRepository repository;
    private final Object control = new Object();
    private final Map<Key, Set<Ticket>> tickets = new HashMap<>();
    private final LongAdder hits = new LongAdder(), misses = new LongAdder(), writes = new LongAdder();
    private final LongAdder invalidations = new LongAdder(), failures = new LongAdder();
    private final LongAdder readRequests = new LongAdder(), readQueries = new LongAdder(), writeCommits = new LongAdder();
    private final AsyncLodRepository.DatabaseBatch<LoadRequest, Entry> loads = this::loadBatch;
    private final AsyncLodRepository.DatabaseBatch<SaveRequest, Boolean> saves = this::saveBatch;
    private volatile boolean initialized;

    public TurboLodStore(Database database, AsyncLodRepository repository) {
        this.database = Objects.requireNonNull(database);
        this.repository = Objects.requireNonNull(repository);
    }

    /** Invoke after the legacy schema migrations and before accepting requests. */
    public CompletableFuture<Void> initialize() {
        return repository.submitDatabaseTask(() -> {
            try (Statement statement = database.getConnection().createStatement()) {
                statement.execute(CREATE);
                initialized = true;
                return null;
            } catch (SQLException failure) {
                throw failure("initialize", failure);
            }
        });
    }

    public Ticket begin(UUID world, int detail, int x, int z) {
        var ticket = new Ticket(this, new Key(world, detail, x, z));
        synchronized (control) { tickets.computeIfAbsent(ticket.key, ignored -> new HashSet<>()).add(ticket); }
        return ticket;
    }

    /** Classify before requesting any real chunk load, so a worker never invalidates its own read. */
    public void recordSources(Ticket ticket, int realMask) {
        owned(ticket);
        validateMask(ticket.key.detail, realMask);
        synchronized (control) {
            requireCurrent(ticket);
            if (ticket.realMask != -1 && ticket.realMask != realMask)
                throw new IllegalStateException("Source mask changed within one request");
            ticket.realMask = realMask;
        }
    }

    public CompletableFuture<Entry> load(Ticket ticket, String fingerprint) {
        return load(ticket, fingerprint, null);
    }

    /**
     * Accept one explicitly computed compatible build identity, with every world/resource/source
     * check unchanged. This is an exact alternative hash, never a wildcard or a schema-only match.
     * The returned entry keeps its stored fingerprint; reading never rewrites bytes or timestamps.
     */
    public CompletableFuture<Entry> load(Ticket ticket, String fingerprint, String compatibleFingerprint) {
        return load(ticket, fingerprint, compatibleFingerprint, null);
    }

    /** Two exact legacy representations may share the current canonical generation identity. */
    public CompletableFuture<Entry> load(Ticket ticket, String fingerprint, String compatibleFingerprint,
                                         String alternateCompatibleFingerprint) {
        return load(ticket,fingerprint,compatibleFingerprint,alternateCompatibleFingerprint,null);
    }

    /** Exact v0.2.9 canonical identity in addition to the two supported v0.2.8 representations. */
    public CompletableFuture<Entry> load(Ticket ticket, String fingerprint, String compatibleFingerprint,
                                         String alternateCompatibleFingerprint, String v029Fingerprint) {
        owned(ticket); validateFingerprint(fingerprint);
        if (compatibleFingerprint != null) validateFingerprint(compatibleFingerprint);
        if (alternateCompatibleFingerprint != null) validateFingerprint(alternateCompatibleFingerprint);
        if (v029Fingerprint != null) validateFingerprint(v029Fingerprint);
        synchronized (control) {
            return repository.submitDatabaseBatch(loads, new LoadRequest(ticket, fingerprint,
                compatibleFingerprint, alternateCompatibleFingerprint, v029Fingerprint, ticket.realMask));
        }
    }

    private List<AsyncLodRepository.BatchResult<Entry>> loadBatch(List<LoadRequest> requests) {
        if (!initialized) throw new IllegalStateException("Turbo SQLite store not initialized");
        var values = new ArrayList<AsyncLodRepository.BatchResult<Entry>>(
            Collections.nCopies(requests.size(), AsyncLodRepository.BatchResult.success(null)));
        var active = new ArrayList<Integer>(requests.size());
        for (int i = 0; i < requests.size(); i++) {
            if (requests.get(i).ticket.isValid()) active.add(i);
            else values.set(i, AsyncLodRepository.BatchResult.failed(
                new CancellationException("Persisted section changed or unloaded")));
        }
        readRequests.add(requests.size());
        if (active.isEmpty()) return values;
        // Filters execute in SQLite before copying blobs. The historical precedence check and
        // prediction lookup share one statement and one read snapshot, even for coarse sections.
        String sql = "WITH requested(ordinal,worldId,detail,x,z,fingerprint,compatibleFingerprint,alternateCompatibleFingerprint,v029Fingerprint,sourceMask,minX,maxX,minZ,maxZ) AS (VALUES "
            + String.join(",", Collections.nCopies(active.size(), "(?,?,?,?,?,?,?,?,?,?,?,?,?,?)")) + ") "
            + "SELECT requested.ordinal,t.fingerprint,t.realMask,t.version,t.timestamp,t.data,t.beacons FROM requested "
            + "JOIN turbo_lods t ON t.worldId=requested.worldId AND t.detail=requested.detail "
            + "AND t.x=requested.x AND t.z=requested.z AND t.fingerprint IN(requested.fingerprint,requested.compatibleFingerprint,requested.alternateCompatibleFingerprint,requested.v029Fingerprint) "
            + "AND t.version=" + LodModel.VERSION + " AND (requested.sourceMask=-1 OR t.realMask=requested.sourceMask) "
            + "WHERE NOT EXISTS(SELECT 1 FROM lods r WHERE r.worldId=requested.worldId "
            + "AND r.x BETWEEN requested.minX AND requested.maxX AND r.z BETWEEN requested.minZ AND requested.maxZ)";
        try {
            PreparedStatement statement = database.prepareAndReuse(sql);
            for (int row = 0; row < active.size(); row++) {
                int i = active.get(row);
                LoadRequest request = requests.get(i); Key key = request.ticket.key; int p = row * 14;
                long scale = 1L << (key.detail - 6), x = key.x * scale, z = key.z * scale;
                statement.setInt(p + 1, i); statement.setString(p + 2, key.world.toString());
                statement.setInt(p + 3, key.detail); statement.setInt(p + 4, key.x); statement.setInt(p + 5, key.z);
                statement.setString(p + 6, request.fingerprint); statement.setString(p + 7, request.compatibleFingerprint);
                statement.setString(p + 8, request.alternateCompatibleFingerprint); statement.setString(p + 9, request.v029Fingerprint);
                statement.setInt(p + 10, request.sourceMask);
                statement.setLong(p + 11, x); statement.setLong(p + 12, x + scale - 1);
                statement.setLong(p + 13, z); statement.setLong(p + 14, z + scale - 1);
            }
            readQueries.increment();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    int index = result.getInt("ordinal"); LoadRequest request = requests.get(index); Key key = request.ticket.key;
                    try {
                        LodModel model = LodModel.create().setWorldId(key.world).setDetailLevel(key.detail)
                            .setX(key.x).setZ(key.z).setVersion(result.getInt("version"))
                            .setTimestamp(result.getInt("timestamp")).setData(result.getBytes("data"))
                            .setBeacons(result.getBytes("beacons")).setTurboTransient(true);
                        values.set(index, AsyncLodRepository.BatchResult.success(
                            new Entry(model, result.getString("fingerprint"), result.getInt("realMask"))));
                    } catch (RuntimeException invalid) {
                        values.set(index, AsyncLodRepository.BatchResult.failed(invalid));
                    }
                }
            }
            for (int i = 0; i < requests.size(); i++) {
                var request = requests.get(i); var value = values.get(i);
                synchronized (control) {
                    if (!request.ticket.isValid()) {
                        values.set(i, AsyncLodRepository.BatchResult.failed(new CancellationException("Persisted section changed or unloaded")));
                        continue;
                    }
                    if (value.failure() != null) continue;
                    if (value.value() != null && request.ticket.realMask != -1 && request.ticket.realMask != value.value().realMask)
                        value = AsyncLodRepository.BatchResult.success(null);
                }
                values.set(i, value);
                if (value.value() == null) misses.increment(); else hits.increment();
            }
            return values;
        } catch (SQLException failure) {
            throw failure("load", failure);
        }
    }

    public CompletableFuture<Boolean> save(Ticket ticket, Entry entry) {
        owned(ticket); Objects.requireNonNull(entry);
        checkKey(ticket, entry.model);
        synchronized (control) {
            if (ticket.realMask != entry.realMask) throw new IllegalStateException("Unverified prediction sources");
            return repository.submitDatabaseBatch(saves, new SaveRequest(ticket, entry),
                (long)entry.model.getData().length + entry.model.getBeacons().length);
        }
    }

    /** Several adjacent predictions share one durable FULL/WAL commit, without delaying an idle queue. */
    private List<AsyncLodRepository.BatchResult<Boolean>> saveBatch(List<SaveRequest> requests) {
        if (!initialized) throw new IllegalStateException("Turbo SQLite store not initialized");
        boolean[] changed = new boolean[requests.size()];
        int written = 0;
        try {
            Connection connection = database.getConnection();
            if (!connection.getAutoCommit()) throw new SQLException("Unexpected nested LOD transaction");
            // A single guarded UPSERT is already atomic and durable in auto-commit mode.
            boolean transaction = requests.size() > 1;
            if (transaction) connection.setAutoCommit(false);
            try {
                PreparedStatement statement = database.prepareAndReuse(SAVE);
                for (int i = 0; i < requests.size(); i++) {
                    SaveRequest request = requests.get(i); Ticket ticket = request.ticket; Entry entry = request.entry;
                    if (!ticket.isValid()) continue;
                    bindKey(statement, ticket.key);
                    statement.setString(5, entry.fingerprint); statement.setInt(6, entry.realMask);
                    statement.setInt(7, entry.model.getVersion()); statement.setInt(8, entry.model.getTimestamp());
                    statement.setBytes(9, entry.model.getData()); statement.setBytes(10, entry.model.getBeacons());
                    long scale = 1L << (ticket.key.detail - 6), x = ticket.key.x * scale, z = ticket.key.z * scale;
                    statement.setString(11, ticket.key.world.toString());
                    statement.setLong(12, x); statement.setLong(13, x + scale - 1);
                    statement.setLong(14, z); statement.setLong(15, z + scale - 1);
                    changed[i] = statement.executeUpdate() > 0;
                    if (changed[i]) written++;
                }
                if (transaction) connection.commit();
                if (written > 0) { writeCommits.increment(); writes.add(written); }
            } catch (SQLException | RuntimeException | Error failure) {
                if (transaction) {
                    try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                }
                throw failure;
            } finally {
                if (transaction) connection.setAutoCommit(true);
            }
        } catch (SQLException failure) {
            throw failure("save", failure);
        }
        var values = new ArrayList<AsyncLodRepository.BatchResult<Boolean>>(requests.size());
        // Invalidations are ordering barriers and already queued behind this commit. A retired
        // prediction may be durable briefly but cannot be returned, and its ordered delete wins.
        for (int i = 0; i < requests.size(); i++)
            values.add(AsyncLodRepository.BatchResult.success(changed[i] && requests.get(i).ticket.isValid()));
        return values;
    }

    /** Saves fully real leaf data and retires overlapping predictions atomically. */
    public CompletableFuture<Boolean> saveReal(Ticket ticket, LodModel value) {
        owned(ticket);
        LodModel model = copyModel(value);
        checkKey(ticket, model);
        if (model.getDetailLevel() != 6 || !model.isTurboFullyReal())
            throw new IllegalArgumentException("Only fully real detail-6 data belongs in lods");
        synchronized (control) {
            if (ticket.realMask != 0xffff) throw new IllegalStateException("Unverified real sources");
            return task("save real", () -> {
                if (!ticket.isValid()) return false;
                Connection connection = database.getConnection();
                if (!connection.getAutoCommit()) throw new SQLException("Unexpected nested LOD transaction");
                connection.setAutoCommit(false);
                try {
                    PreparedStatement statement = database.prepareAndReuse(LodRepository.SQL_SAVE_LOD);
                    statement.setString(1, model.getWorldId().toString());
                    statement.setInt(2, model.getX()); statement.setInt(3, model.getZ());
                    statement.setBytes(4, model.getData()); statement.setBytes(5, model.getBeacons());
                    statement.setInt(6, model.getTimestamp()); statement.setInt(7, model.getVersion());
                    statement.executeUpdate();
                    deletePredictions(model.getWorldId(), model.getX(), model.getZ(), 0);
                    if (!ticket.isValid()) {
                        // An unload or terrain event while JDBC was busy must not replace the
                        // last good historical row with this already-retired snapshot.
                        connection.rollback();
                        return false;
                    }
                    connection.commit();
                    writeCommits.increment();
                    writes.increment();
                    return ticket.isValid();
                } catch (SQLException | RuntimeException | Error failure) {
                    try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
                    throw failure;
                } finally {
                    connection.setAutoCommit(true);
                }
            });
        }
    }

    /** A block/world-generation event invalidates the leaf and its coarse ancestors, never historical real data. */
    public CompletableFuture<Boolean> invalidate(UUID world, int leafX, int leafZ) {
        return invalidate(world, leafX, leafZ, 0);
    }

    /** Completed chunk loads invalidate only predictions of that chunk, including coarse ancestors. */
    public CompletableFuture<Boolean> invalidatePrediction(UUID world, int chunkX, int chunkZ) {
        int bit = 1 << (Math.floorMod(chunkX, 4) * 4 + Math.floorMod(chunkZ, 4));
        return invalidate(world, Math.floorDiv(chunkX, 4), Math.floorDiv(chunkZ, 4), bit);
    }

    private CompletableFuture<Boolean> invalidate(UUID world, int leafX, int leafZ, int predictedBit) {
        Objects.requireNonNull(world);
        synchronized (control) {
            for (var entry : tickets.entrySet()) {
                if (!entry.getKey().contains(world, leafX, leafZ)) continue;
                for (Ticket ticket : entry.getValue()) {
                    if (predictedBit == 0 || ticket.key.detail > 6 || ticket.realMask < 0
                        || (ticket.realMask & predictedBit) == 0) ticket.invalid = true;
                }
            }
            invalidations.increment();
            return task("invalidate", () -> deletePredictions(world, leafX, leafZ, predictedBit) > 0);
        }
    }

    private int deletePredictions(UUID world, int leafX, int leafZ, int predictedBit) throws SQLException {
        PreparedStatement statement = database.prepareAndReuse(predictedBit == 0 ? DELETE : DELETE_PREDICTION);
        statement.setString(1, world.toString());
        statement.setInt(2, leafX); statement.setInt(3, leafZ);
        int index = 4;
        if (predictedBit != 0) statement.setInt(index++, predictedBit);
        statement.setInt(index++, Math.floorDiv(leafX, 2)); statement.setInt(index++, Math.floorDiv(leafZ, 2));
        statement.setInt(index++, Math.floorDiv(leafX, 4)); statement.setInt(index, Math.floorDiv(leafZ, 4));
        return statement.executeUpdate();
    }

    public Stats stats() {
        return new Stats(hits.sum(), misses.sum(), writes.sum(), invalidations.sum(), failures.sum());
    }

    public BatchStats batchStats() {
        return new BatchStats(readRequests.sum(), readQueries.sum(), writeCommits.sum(), writes.sum());
    }

    private <T> CompletableFuture<T> task(String operation, SqlTask<T> task) {
        return repository.submitDatabaseTask(() -> {
            if (!initialized) throw new IllegalStateException("Turbo SQLite store not initialized");
            try { return task.run(); }
            catch (SQLException failure) { throw failure(operation, failure); }
        });
    }
    private IllegalStateException failure(String operation, SQLException failure) {
        failures.increment();
        return new IllegalStateException("Could not " + operation + " persisted Turbo LOD", failure);
    }
    private void release(Ticket ticket) {
        synchronized (control) {
            ticket.closed = true;
            Set<Ticket> active = tickets.get(ticket.key);
            if (active != null) {
                active.remove(ticket);
                if (active.isEmpty()) tickets.remove(ticket.key);
            }
        }
    }
    private void owned(Ticket ticket) {
        if (ticket == null || ticket.owner != this) throw new IllegalArgumentException("Foreign persistence ticket");
    }
    private static void requireCurrent(Ticket ticket) {
        if (!ticket.isValid()) throw new CancellationException("Persisted section changed or unloaded");
    }
    private static void bindKey(PreparedStatement statement, Key key) throws SQLException {
        statement.setString(1, key.world.toString()); statement.setInt(2, key.detail);
        statement.setInt(3, key.x); statement.setInt(4, key.z);
    }
    private static void checkKey(Ticket ticket, LodModel model) {
        if (!ticket.key.world.equals(model.getWorldId()) || ticket.key.detail != model.getDetailLevel()
            || ticket.key.x != model.getX() || ticket.key.z != model.getZ())
            throw new IllegalArgumentException("Persistence ticket does not match LOD");
    }
    private static void validateFingerprint(String fingerprint) {
        if (fingerprint == null || !fingerprint.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Invalid generation fingerprint");
    }
    private static void validateMask(int detail, int realMask) {
        if (detail < 6 || detail > 8 || realMask < 0 || realMask > 0xffff || (detail > 6 && realMask != 0))
            throw new IllegalArgumentException("Invalid persistent source mask");
    }
    private static LodModel copyModel(LodModel source) {
        Objects.requireNonNull(source); Objects.requireNonNull(source.getWorldId());
        byte[] data = Objects.requireNonNull(source.getData()), beacons = Objects.requireNonNull(source.getBeacons());
        if (data.length == 0 || (long)data.length + beacons.length > MAX_PAYLOAD
            || source.getVersion() != LodModel.VERSION || source.getDetailLevel() < 6 || source.getDetailLevel() > 8)
            throw new IllegalArgumentException("Invalid persistent LOD payload");
        return LodModel.create().setWorldId(source.getWorldId()).setX(source.getX()).setZ(source.getZ())
            .setDetailLevel(source.getDetailLevel()).setData(data.clone()).setBeacons(beacons.clone())
            .setTimestamp(source.getTimestamp()).setVersion(source.getVersion())
            .setTurboTransient(source.isTurboTransient()).setTurboFullyReal(source.isTurboFullyReal());
    }
}
