package oscuma.dhturbo;

import no.jckf.dhsupport.core.database.Database;
import no.jckf.dhsupport.core.database.migrations.AddLodVersionColumn;
import no.jckf.dhsupport.core.database.migrations.CreateLodsTable;
import no.jckf.dhsupport.core.database.models.LodModel;
import no.jckf.dhsupport.core.database.repositories.AsyncLodRepository;
import no.jckf.dhsupport.core.database.repositories.TurboLodStore;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/** Real SQLite/JDBC regressions; does not replace SQL with in-memory mocks. */
public final class TurboSqlitePersistenceTest {
    private static final UUID WORLD = UUID.fromString("8b0e8351-8ba8-42a5-a070-32693dc78bc0");
    private static final UUID OTHER_WORLD = UUID.fromString("9b0e8351-8ba8-42a5-a070-32693dc78bc1");
    private static final String FINGERPRINT = "a".repeat(64);
    private static final int TIMESTAMP = 1796600000;
    private static int assertions;

    private static final class Fixture implements AutoCloseable {
        final Database database;
        final AsyncLodRepository repository;
        final TurboLodStore store;
        Fixture(Path file) throws Exception { this(file, new Database()); }
        Fixture(Path file, Database database) throws Exception {
            this.database = database;
            // The inherited migrator resolves constructors from the concrete Database class.
            // Prepare the legacy schema normally before attaching the JDBC race observer.
            if (database.getClass() != Database.class) {
                Database schema = new Database();
                schema.open(file.toString());
                schema.addMigration(CreateLodsTable.class);
                schema.addMigration(AddLodVersionColumn.class);
                schema.migrate();
                schema.close();
            }
            database.open(file.toString());
            database.addMigration(CreateLodsTable.class);
            database.addMigration(AddLodVersionColumn.class);
            database.migrate();
            repository = new AsyncLodRepository(database);
            repository.setLogger(Logger.getLogger("TurboSqlitePersistenceTest"));
            store = new TurboLodStore(database, repository);
            await(store.initialize());
        }
        @Override public void close() throws Exception { await(repository.closeAsync()); }
        long count(String table) throws Exception {
            return await(repository.submitDatabaseTask(() -> {
                try (var statement = database.getConnection().createStatement();
                     var result = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                    result.next(); return result.getLong(1);
                } catch (SQLException failure) { throw new IllegalStateException(failure); }
            }));
        }
    }

    /** Pauses the actual JDBC execute call, after the store's validity check, to force a write race. */
    private static final class ControlledDatabase extends Database {
        final AtomicBoolean pausePredictionWrite = new AtomicBoolean();
        final AtomicBoolean pauseRealWrite = new AtomicBoolean();
        final AtomicBoolean failPredictionDelete = new AtomicBoolean();
        final AtomicInteger failPredictionAt = new AtomicInteger();
        final AtomicBoolean pauseCommit = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        private Connection wrappedBase, wrapped;
        @Override public Connection getConnection() throws SQLException {
            Connection delegate = super.getConnection();
            if (wrappedBase != delegate) {
                wrappedBase = delegate;
                wrapped = (Connection) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("commit") && pauseCommit.compareAndSet(true, false)) {
                            entered.countDown();
                            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Timed out observing commit");
                        }
                        try { return method.invoke(delegate, args); }
                        catch (InvocationTargetException failure) { throw failure.getCause(); }
                    });
            }
            return wrapped;
        }
        @Override public PreparedStatement prepareAndReuse(String sql) throws SQLException {
            PreparedStatement statement = super.prepareAndReuse(sql);
            return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{PreparedStatement.class}, (proxy, method, args) -> {
                    if (method.getName().equals("executeUpdate")) {
                        if ((sql.startsWith("INSERT INTO turbo_lods") && pausePredictionWrite.compareAndSet(true, false))
                            || (sql.startsWith("REPLACE INTO lods") && pauseRealWrite.compareAndSet(true, false))) {
                            entered.countDown();
                            if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Timed out forcing write race");
                        }
                        if (sql.startsWith("DELETE FROM turbo_lods") && failPredictionDelete.compareAndSet(true, false))
                            throw new SQLException("Injected delete failure");
                        if (sql.startsWith("INSERT INTO turbo_lods") && failPredictionAt.get() > 0
                                && failPredictionAt.decrementAndGet() == 0)
                            throw new SQLException("Injected prediction batch failure");
                    }
                    try { return method.invoke(statement, args); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
        }
    }

    public static void main(String[] args) throws Exception {
        Class.forName("org.sqlite.JDBC");
        Path directory = Files.createTempDirectory("oscuma-turbo-sqlite-");
        try {
            restartAndIdentity(directory.resolve("restart.sqlite"));
            exactCompatibleIdentity(directory.resolve("compatible.sqlite"));
            selectiveInvalidation(directory.resolve("invalidation.sqlite"));
            queuedInvalidation(directory.resolve("queued.sqlite"));
            inFlightInvalidation(directory.resolve("in-flight.sqlite"));
            historicalPrecedence(directory.resolve("historical.sqlite"));
            retiredRealWritePreservesHistory(directory.resolve("retired-real.sqlite"));
            drainOnClose(directory.resolve("close.sqlite"));
            databaseErrorIsNotAMiss(directory.resolve("failure.sqlite"));
            batchedPredictions(directory.resolve("batch-predictions.sqlite"));
            batchedHistoricalReads(directory.resolve("batch-historical.sqlite"));
            batchFailureRollsBack(directory.resolve("batch-failure.sqlite"));
            batchCommitBeforeCompletion(directory.resolve("batch-commit.sqlite"));
            System.out.println("PASS: " + assertions + " real SQLite assertions; restart, mixed/coarse persistence, "
                + "fingerprints, selective durable invalidation, queued/in-flight races, historical precedence, "
                + "transaction rollback, database errors, shutdown drain, ordered batch reads and durable group commits");
        } finally {
            try (var files = Files.walk(directory)) {
                for (Path file : files.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            }
        }
    }

    private static void restartAndIdentity(Path file) throws Exception {
        var values = new LodModel[]{model(WORLD, 6, -2, -3, 10), model(WORLD, 6, 12, 34, 11),
            model(WORLD, 7, -4, 6, 12), model(WORLD, 8, 20, -8, 13)};
        int[] masks = {3, 0, 0, 0};
        try (var fixture = new Fixture(file)) {
            for (int i = 0; i < values.length; i++) {
                var value = values[i];
                try (var ticket = fixture.store.begin(WORLD, value.getDetailLevel(), value.getX(), value.getZ())) {
                    fixture.store.recordSources(ticket, masks[i]);
                    var entry = new TurboLodStore.Entry(value, FINGERPRINT, masks[i]);
                    entry.model().getData()[0] = 99;
                    check(await(fixture.store.save(ticket, entry)), "prediction saved");
                }
            }
            check(fixture.count("turbo_lods") == 4, "four predicted sections in same file");
            check(fixture.count("lods") == 0, "predictions did not contaminate authoritative table");
        }
        try (var fixture = new Fixture(file)) {
            for (int i = 0; i < values.length; i++) {
                var expected = values[i];
                try (var ticket = fixture.store.begin(WORLD, expected.getDetailLevel(), expected.getX(), expected.getZ())) {
                    fixture.store.recordSources(ticket, masks[i]);
                    var actual = await(fixture.store.load(ticket, FINGERPRINT));
                    check(actual != null, "reopened row found");
                    same(expected, actual.model());
                    check(actual.realMask() == masks[i], "source mask survived restart");
                    check(await(fixture.store.load(ticket, "b".repeat(64))) == null, "changed fingerprint rejected");
                }
            }
            try (var ticket = fixture.store.begin(WORLD, 6, -2, -3)) {
                fixture.store.recordSources(ticket, 7);
                check(await(fixture.store.load(ticket, FINGERPRINT)) == null, "changed source mask rejected");
            }
            check(fixture.store.stats().hits() == 4, "only verified hits counted");
            check(fixture.count("turbo_lods") == 4, "ticket close and mismatches do not erase durable data");
        }
    }

    private static void selectiveInvalidation(Path file) throws Exception {
        try (var fixture = new Fixture(file)) {
            save(fixture, model(WORLD, 6, -2, -3, 20), 1);
            save(fixture, model(WORLD, 7, -1, -2, 21), 0);
            save(fixture, model(WORLD, 8, -1, -1, 22), 0);
            save(fixture, model(OTHER_WORLD, 6, -2, -3, 23), 0);
            try (var leaf = fixture.store.begin(WORLD, 6, -2, -3);
                 var coarse = fixture.store.begin(WORLD, 7, -1, -2)) {
                fixture.store.recordSources(leaf, 1); fixture.store.recordSources(coarse, 0);
                check(await(fixture.store.invalidatePrediction(WORLD, -8, -12)), "coarse ancestors retired by real load");
                check(leaf.isValid(), "worker's own real snapshot load kept its ticket");
                check(!coarse.isValid(), "coarse ticket invalidated");
                check(await(fixture.store.load(leaf, FINGERPRINT)) != null, "mixed leaf preserved for real source load");
                check(fixture.count("turbo_lods") == 2, "negative coordinates selected correct ancestors/world");
                var deletion = fixture.store.invalidatePrediction(WORLD, -8, -11);
                check(!leaf.isValid(), "prediction invalidated immediately before SQL completes");
                check(await(deletion), "synthetic source load deleted mixed leaf");
            }
            check(fixture.count("turbo_lods") == 1, "only other world's row remains");
        }
        try (var fixture = new Fixture(file)) {
            check(fixture.count("turbo_lods") == 1, "invalidation survived restart");
        }
    }

    private static void exactCompatibleIdentity(Path file) throws Exception {
        String current = "b".repeat(64), unrelated = "c".repeat(64);
        var expected = model(WORLD, 6, -24, 19, 65);
        try (var fixture = new Fixture(file)) {
            save(fixture, expected, 0);
            save(fixture, model(OTHER_WORLD, 6, -25, 19, 66), 0);
            try (var old = fixture.store.begin(WORLD, 6, -24, 19);
                 var other = fixture.store.begin(OTHER_WORLD, 6, -24, 19);
                 var mask = fixture.store.begin(WORLD, 6, -24, 19)) {
                fixture.store.recordSources(old, 0); fixture.store.recordSources(other, 0); fixture.store.recordSources(mask, 1);
                var release = blockDatabase(fixture);
                CompletableFuture<TurboLodStore.Entry> compatible, wrongAlias, noAlias, wrongWorld, wrongMask, direct;
                CompletableFuture<TurboLodStore.Entry> alternate, alternateOnly, wrongAlternate, alternateWorld, alternateMask;
                CompletableFuture<TurboLodStore.Entry> v029, v029Only, wrongV029, v029World, v029Mask;
                try {
                    compatible = fixture.store.load(old, current, FINGERPRINT);
                    wrongAlias = fixture.store.load(old, current, unrelated);
                    noAlias = fixture.store.load(old, current);
                    wrongWorld = fixture.store.load(other, current, FINGERPRINT);
                    wrongMask = fixture.store.load(mask, current, FINGERPRINT);
                    direct = fixture.store.load(old, FINGERPRINT, unrelated);
                    alternate = fixture.store.load(old, current, unrelated, FINGERPRINT);
                    alternateOnly = fixture.store.load(old, current, null, FINGERPRINT);
                    wrongAlternate = fixture.store.load(old, current, unrelated, "d".repeat(64));
                    alternateWorld = fixture.store.load(other, current, unrelated, FINGERPRINT);
                    alternateMask = fixture.store.load(mask, current, unrelated, FINGERPRINT);
                    v029 = fixture.store.load(old, current, unrelated, "d".repeat(64), FINGERPRINT);
                    v029Only = fixture.store.load(old, current, null, null, FINGERPRINT);
                    wrongV029 = fixture.store.load(old, current, unrelated, null, "d".repeat(64));
                    v029World = fixture.store.load(other, current, null, null, FINGERPRINT);
                    v029Mask = fixture.store.load(mask, current, null, null, FINGERPRINT);
                } finally { release.countDown(); }
                var actual = await(compatible);
                check(actual != null && actual.fingerprint().equals(FINGERPRINT), "exact compatible hash accepted without relabeling stored fingerprint");
                same(expected, actual.model());
                check(await(wrongAlias) == null, "unrelated identity cannot become compatible");
                check(await(noAlias) == null, "compatibility requires explicit exact alias");
                check(await(wrongWorld) == null, "compatible identity never widens world/coordinate key");
                check(await(wrongMask) == null, "compatible identity retains exact source-mask check");
                check(await(direct) != null, "current identity succeeds with unrelated optional alias");
                var alternateValue = await(alternate);
                check(alternateValue != null && alternateValue.fingerprint().equals(FINGERPRINT),
                    "second exact alias accepted without relabeling stored identity");
                same(expected, alternateValue.model());
                check(await(alternateOnly) != null, "second alias works independently with null first alias");
                check(await(wrongAlternate) == null, "unrelated second alias remains a miss");
                check(await(alternateWorld) == null, "second alias retains exact world and coordinate key");
                check(await(alternateMask) == null, "second alias retains exact source-mask check");
                var v029Value = await(v029);
                check(v029Value != null && v029Value.fingerprint().equals(FINGERPRINT),
                    "v029 exact identity accepted without rewriting or relabeling stored output");
                same(expected, v029Value.model());
                check(await(v029Only) != null, "v029 identity works with both v028 aliases null");
                check(await(wrongV029) == null, "unrelated v029 identity remains a miss");
                check(await(v029World) == null, "v029 compatibility retains world and coordinate key");
                check(await(v029Mask) == null, "v029 compatibility retains source-mask check");
                check(fixture.store.batchStats().readQueries() == 1, "mixed compatibility reads share one bounded query");
                check(fixture.store.stats().writes() == 2, "compatible reads do not migrate or rewrite stored bytes");
                await(fixture.repository.saveLodAsync(WORLD, -24, 19, new byte[]{99}, new byte[4], LodModel.VERSION));
                check(await(fixture.store.load(old, current, FINGERPRINT)) == null,
                    "historical real data still takes precedence over a compatible prediction");
                check(await(fixture.store.load(old, current, unrelated, FINGERPRINT)) == null,
                    "historical real data takes precedence over second compatible alias");
                check(await(fixture.store.load(old, current, null, null, FINGERPRINT)) == null,
                    "historical real data takes precedence over v029 compatible identity");
            }
        }
        try (var fixture = new Fixture(file); var ticket = fixture.store.begin(OTHER_WORLD, 6, -25, 19)) {
            fixture.store.recordSources(ticket, 0);
            var old = await(fixture.store.load(ticket, current, null, null, FINGERPRINT));
            check(old != null && old.fingerprint().equals(FINGERPRINT), "compatible cache survives process reopen");
            check(await(fixture.store.load(ticket, current)) == null, "reading alias did not silently change persisted identity");
            check(await(fixture.store.save(ticket, new TurboLodStore.Entry(old.model(), current, 0))),
                "a new explicit save uses the current identity");
            check(await(fixture.store.load(ticket, current)) != null
                && await(fixture.store.load(ticket, FINGERPRINT)) == null, "new save does not retain obsolete identity");
        }
    }

    private static void queuedInvalidation(Path file) throws Exception {
        try (var fixture = new Fixture(file)) {
            var blocker = new CountDownLatch(1);
            var started = new CountDownLatch(1);
            var blocked = fixture.repository.submitDatabaseTask(() -> {
                started.countDown(); waitLatch(blocker); return null;
            });
            check(started.await(5, TimeUnit.SECONDS), "database queue blocked for race");
            try (var stale = fixture.store.begin(WORLD, 6, 7, 8)) {
                fixture.store.recordSources(stale, 0);
                var write = fixture.store.save(stale, new TurboLodStore.Entry(model(WORLD, 6, 7, 8, 30), FINGERPRINT, 0));
                var invalidation = fixture.store.invalidate(WORLD, 7, 8);
                try (var fresh = fixture.store.begin(WORLD, 6, 7, 8)) {
                    fixture.store.recordSources(fresh, 0);
                    var newWrite = fixture.store.save(fresh, new TurboLodStore.Entry(model(WORLD, 6, 7, 8, 31), FINGERPRINT, 0));
                    blocker.countDown(); await(blocked);
                    check(!await(write), "queued stale write rejected");
                    await(invalidation);
                    check(await(newWrite), "new lease after invalidation can commit");
                    check(await(fixture.store.load(fresh, FINGERPRINT)).model().getData()[0] == 31,
                        "old invalidation cannot delete later fresh write");
                }
            } finally { blocker.countDown(); }
        }
    }

    private static void inFlightInvalidation(Path file) throws Exception {
        var database = new ControlledDatabase();
        try (var fixture = new Fixture(file, database);
             var ticket = fixture.store.begin(WORLD, 6, 4, 5)) {
            fixture.store.recordSources(ticket, 0);
            database.pausePredictionWrite.set(true);
            var write = fixture.store.save(ticket, new TurboLodStore.Entry(model(WORLD, 6, 4, 5, 40), FINGERPRINT, 0));
            check(database.entered.await(5, TimeUnit.SECONDS), "write reached JDBC after validity check");
            var invalidation = fixture.store.invalidate(WORLD, 4, 5);
            database.release.countDown();
            check(!await(write), "racing write not reported as current");
            check(await(invalidation), "ordered deletion removes the in-flight write");
            check(fixture.count("turbo_lods") == 0, "no stale resurrection");
        } finally { database.release.countDown(); }
        try (var fixture = new Fixture(file)) {
            check(fixture.count("turbo_lods") == 0, "racing invalidation durable across restart");
        }
    }

    private static void historicalPrecedence(Path file) throws Exception {
        var database = new ControlledDatabase();
        LodModel original = model(WORLD, 6, 9, -9, 50).setTurboFullyReal(true);
        try (var fixture = new Fixture(file, database)) {
            save(fixture, model(WORLD, 6, 9, -9, 51), 0);
            save(fixture, model(WORLD, 7, 4, -5, 52), 0);
            save(fixture, model(WORLD, 8, 2, -3, 53), 0);
            try (var real = fixture.store.begin(WORLD, 6, 9, -9)) {
                fixture.store.recordSources(real, 0xffff);
                check(await(fixture.store.saveReal(real, original)), "real LOD saved");
            }
            check(fixture.count("turbo_lods") == 0, "real save retires leaf and coarse predictions atomically");
            same(original, await(fixture.repository.loadLodAsync(WORLD, 9, -9)));
            try (var predicted = fixture.store.begin(WORLD, 6, 9, -9)) {
                fixture.store.recordSources(predicted, 0);
                check(!await(fixture.store.save(predicted,
                    new TurboLodStore.Entry(model(WORLD, 6, 9, -9, 54), FINGERPRINT, 0))),
                    "prediction cannot overwrite historical real row");
            }
            try (var predicted = fixture.store.begin(WORLD, 8, 2, -3)) {
                fixture.store.recordSources(predicted, 0);
                check(!await(fixture.store.save(predicted,
                    new TurboLodStore.Entry(model(WORLD, 8, 2, -3, 55), FINGERPRINT, 0))),
                    "coarse prediction cannot hide contained historical row");
            }
            await(fixture.store.invalidate(WORLD, 9, -9));
            same(original, await(fixture.repository.loadLodAsync(WORLD, 9, -9)));
            try (var real = fixture.store.begin(WORLD, 6, 9, -9)) {
                fixture.store.recordSources(real, 0xffff);
                database.failPredictionDelete.set(true);
                expectFailure(fixture.store.saveReal(real, model(WORLD, 6, 9, -9, 56).setTurboFullyReal(true)),
                    "transaction failure propagated");
            }
            same(original, await(fixture.repository.loadLodAsync(WORLD, 9, -9)));
            check(fixture.store.stats().failures() == 1, "failed transaction counted");
        }
        try (var fixture = new Fixture(file)) {
            same(original, await(fixture.repository.loadLodAsync(WORLD, 9, -9)));
        }
    }

    private static void drainOnClose(Path file) throws Exception {
        var fixture = new Fixture(file);
        var blocker = new CountDownLatch(1);
        fixture.repository.submitDatabaseTask(() -> { waitLatch(blocker); return null; });
        try (var ticket = fixture.store.begin(WORLD, 6, 1, 2)) {
            fixture.store.recordSources(ticket, 0);
            var write = fixture.store.save(ticket, new TurboLodStore.Entry(model(WORLD, 6, 1, 2, 60), FINGERPRINT, 0));
            var closing = fixture.repository.closeAsync();
            check(!closing.isDone(), "close waits for accepted operations");
            expectFailure(fixture.repository.loadLodAsync(WORLD, 1, 2), "new reads refused while closing");
            blocker.countDown();
            check(await(write), "accepted write drained before close");
            await(closing);
        } finally { blocker.countDown(); fixture.close(); }
        try (var reopened = new Fixture(file); var ticket = reopened.store.begin(WORLD, 6, 1, 2)) {
            reopened.store.recordSources(ticket, 0);
            check(await(reopened.store.load(ticket, FINGERPRINT)) != null, "drained write survived reopening");
        }
    }

    private static void retiredRealWritePreservesHistory(Path file) throws Exception {
        var database = new ControlledDatabase();
        LodModel original = model(WORLD, 6, 20, 30, 70).setTurboFullyReal(true);
        try (var fixture = new Fixture(file, database)) {
            try (var ticket = fixture.store.begin(WORLD, 6, 20, 30)) {
                fixture.store.recordSources(ticket, 0xffff);
                check(await(fixture.store.saveReal(ticket, original)), "historical row prepared");
            }
            try (var ticket = fixture.store.begin(WORLD, 6, 20, 30)) {
                fixture.store.recordSources(ticket, 0xffff);
                database.pauseRealWrite.set(true);
                var write = fixture.store.saveReal(ticket, model(WORLD, 6, 20, 30, 71).setTurboFullyReal(true));
                check(database.entered.await(5, TimeUnit.SECONDS), "real transaction paused inside JDBC");
                var invalidation = fixture.store.invalidate(WORLD, 20, 30);
                database.release.countDown();
                check(!await(write), "retired real write rolled back");
                await(invalidation);
                same(original, await(fixture.repository.loadLodAsync(WORLD, 20, 30)));
            }
        } finally { database.release.countDown(); }
        try (var reopened = new Fixture(file)) {
            same(original, await(reopened.repository.loadLodAsync(WORLD, 20, 30)));
        }
    }

    private static void databaseErrorIsNotAMiss(Path file) throws Exception {
        try (var fixture = new Fixture(file); var ticket = fixture.store.begin(WORLD, 6, 1, 1)) {
            fixture.store.recordSources(ticket, 0);
            await(fixture.repository.submitDatabaseTask(() -> {
                try (var statement = fixture.database.getConnection().createStatement()) {
                    statement.execute("DROP TABLE turbo_lods"); return null;
                } catch (SQLException failure) { throw new IllegalStateException(failure); }
            }));
            expectFailure(fixture.store.load(ticket, FINGERPRINT), "SQL error not mistaken for a cache miss");
            check(fixture.store.stats().misses() == 0 && fixture.store.stats().failures() == 1, "SQL failure stats accurate");
        }
    }

    /** A blocked executor makes adjacency deterministic; release adds no batching timer to production. */
    private static CountDownLatch blockDatabase(Fixture fixture) throws Exception {
        var started = new CountDownLatch(1); var release = new CountDownLatch(1);
        fixture.repository.submitDatabaseTask(() -> { started.countDown(); waitLatch(release); return null; });
        check(started.await(5, TimeUnit.SECONDS), "database worker reached batching barrier");
        return release;
    }

    private static void batchedPredictions(Path file) throws Exception {
        try (var fixture = new Fixture(file)) {
            var tickets = new ArrayList<TurboLodStore.Ticket>();
            var values = new ArrayList<LodModel>();
            var writes = new ArrayList<CompletableFuture<Boolean>>();
            CountDownLatch release = blockDatabase(fixture);
            try {
                for (int i = 0; i < 65; i++) {
                    int detail = 6 + i % 3, mask = detail == 6 ? 1 : 0;
                    var value = model(WORLD, detail, 1000 + i * 8, -1000 - i * 8, i);
                    var ticket = fixture.store.begin(WORLD, detail, value.getX(), value.getZ());
                    fixture.store.recordSources(ticket, mask); tickets.add(ticket); values.add(value);
                    writes.add(fixture.store.save(ticket, new TurboLodStore.Entry(value, FINGERPRINT, mask)));
                }
                check(writes.stream().noneMatch(CompletableFuture::isDone), "queued writes not acknowledged early");
                release.countDown();
                for (var write : writes) check(await(write), "batched prediction persisted");
                check(fixture.count("turbo_lods") == 65, "all rows in bounded batches committed");
                check(fixture.store.batchStats().writeCommits() == 3 && fixture.store.stats().writes() == 65,
                    "65 adjacent writes use three commits with batch size at most32");

                // An independently saved authoritative row must win, even if an old prediction still exists.
                await(fixture.repository.saveLodAsync(WORLD, 1000, -1000, new byte[]{99}, new byte[4], LodModel.VERSION));
                release = blockDatabase(fixture);
                var reads = new ArrayList<CompletableFuture<TurboLodStore.Entry>>();
                for (int i = 0; i < tickets.size(); i++) {
                    var ticket = tickets.get(i);
                    reads.add(switch(i % 3) {
                        case 0 -> fixture.store.load(ticket, FINGERPRINT);
                        case 1 -> fixture.store.load(ticket, "b".repeat(64), "c".repeat(64), FINGERPRINT);
                        default -> fixture.store.load(ticket, "b".repeat(64), null, null, FINGERPRINT);
                    });
                }
                var wrongIdentity = fixture.store.load(tickets.get(1), "b".repeat(64));
                var retired = fixture.store.begin(WORLD, 6, 5000, 5000);
                fixture.store.recordSources(retired, 0);
                var retiredRead = fixture.store.load(retired, FINGERPRINT); retired.close();
                release.countDown();
                check(await(reads.get(0)) == null, "historical row wins in batch lookup");
                for (int i = 1; i < reads.size(); i++) same(values.get(i), await(reads.get(i)).model());
                check(await(wrongIdentity) == null, "batch fingerprint miss stays separate from other hits");
                expectFailure(retiredRead, "one retired ticket does not abort unrelated batch reads");
                check(fixture.store.batchStats().readRequests() == 67 && fixture.store.batchStats().readQueries() == 3,
                    "67 prediction lookups use three SQL statements including precedence checks");
            } finally {
                release.countDown(); tickets.forEach(TurboLodStore.Ticket::close);
            }
        }
        try (var reopened = new Fixture(file)) {
            check(reopened.count("turbo_lods") == 65 && reopened.count("lods") == 1,
                "all group commits survive reopening without schema migration loss");
        }
    }

    private static void batchedHistoricalReads(Path file) throws Exception {
        try (var fixture = new Fixture(file)) {
            for (int i = 0; i < 40; i++)
                await(fixture.repository.saveLodAsync(WORLD, i - 20, -i, new byte[]{(byte)i}, new byte[4], LodModel.VERSION));
            await(fixture.repository.saveLodAsync(OTHER_WORLD, -20, 0, new byte[]{88}, new byte[4], LodModel.VERSION));
            CountDownLatch release = blockDatabase(fixture);
            try {
                var reads = new ArrayList<CompletableFuture<LodModel>>();
                for (int i = 0; i < 40; i++) reads.add(fixture.repository.loadLodAsync(WORLD, i - 20, -i));
                var other = fixture.repository.loadLodAsync(OTHER_WORLD, -20, 0);
                var miss = fixture.repository.loadLodAsync(WORLD, 100, 100);
                release.countDown();
                for (int i = 0; i < reads.size(); i++) {
                    var value = await(reads.get(i));
                    check(value.getData()[0] == i && value.getVersion() == LodModel.VERSION, "historical batch preserves coordinates and version");
                }
                check(await(other).getData()[0] == 88, "batch keys include world UUID");
                check(await(miss) == null, "missing historical row remains a miss");
                check(fixture.repository.batchStats().leafReadRequests() == 42
                        && fixture.repository.batchStats().leafReadQueries() == 2,
                    "42 historical lookups use two SQL statements");

                release = blockDatabase(fixture);
                var before = fixture.repository.loadLodAsync(WORLD, -20, 0);
                var write = fixture.repository.saveLodAsync(WORLD, -20, 0, new byte[]{77}, new byte[4], LodModel.VERSION);
                var after = fixture.repository.loadLodAsync(WORLD, -20, 0);
                release.countDown();
                check(await(before).getData()[0] == 0, "read before write sees original value");
                check(await(write) != null && await(after).getData()[0] == 77,
                    "read after write cannot join a batch ahead of that write");
                check(fixture.repository.batchStats().leafReadQueries() == 4, "write is an explicit batching barrier");

                await(fixture.repository.submitDatabaseTask(() -> {
                    try (var statement = fixture.database.getConnection().createStatement()) {
                        statement.execute("DROP TABLE lods"); return null;
                    } catch (SQLException failure) { throw new IllegalStateException(failure); }
                }));
                expectFailure(fixture.repository.loadLodAsync(WORLD, -20, 0),
                    "historical SQL failure cannot authorize prediction by appearing to be a miss");
            } finally { release.countDown(); }
        }
    }

    private static void batchFailureRollsBack(Path file) throws Exception {
        var database = new ControlledDatabase();
        try (var fixture = new Fixture(file, database)) {
            var tickets = new ArrayList<TurboLodStore.Ticket>();
            var writes = new ArrayList<CompletableFuture<Boolean>>();
            CountDownLatch release = blockDatabase(fixture);
            try {
                database.failPredictionAt.set(2);
                for (int i = 0; i < 3; i++) {
                    var ticket = fixture.store.begin(WORLD, 6, i, 0); tickets.add(ticket); fixture.store.recordSources(ticket, 0);
                    writes.add(fixture.store.save(ticket, new TurboLodStore.Entry(model(WORLD, 6, i, 0, i), FINGERPRINT, 0)));
                }
                release.countDown();
                for (var write : writes) expectFailure(write, "failed group commit is never acknowledged as saved");
                check(fixture.count("turbo_lods") == 0, "earlier writes rolled back after later batch SQL failure");
                check(fixture.store.stats().writes() == 0 && fixture.store.batchStats().writeCommits() == 0
                        && fixture.store.stats().failures() == 1,
                    "batch failure does not increment durable success counters");
            } finally { release.countDown(); tickets.forEach(TurboLodStore.Ticket::close); }
        }
        try (var fixture = new Fixture(file)) { check(fixture.count("turbo_lods") == 0, "batch rollback survives reopening"); }
    }

    private static void batchCommitBeforeCompletion(Path file) throws Exception {
        var database = new ControlledDatabase();
        try (var fixture = new Fixture(file, database)) {
            var tickets = new ArrayList<TurboLodStore.Ticket>();
            var writes = new ArrayList<CompletableFuture<Boolean>>();
            CountDownLatch release = blockDatabase(fixture);
            try {
                database.pauseCommit.set(true);
                for (int i = 0; i < 3; i++) {
                    var ticket = fixture.store.begin(WORLD, 6, i, 0); tickets.add(ticket); fixture.store.recordSources(ticket, 0);
                    writes.add(fixture.store.save(ticket, new TurboLodStore.Entry(model(WORLD, 6, i, 0, i), FINGERPRINT, 0)));
                }
                release.countDown();
                check(database.entered.await(5, TimeUnit.SECONDS), "batch reached real JDBC commit boundary");
                check(writes.stream().noneMatch(CompletableFuture::isDone), "no future completes before durable commit");
                try (var reader = DriverManager.getConnection("jdbc:sqlite:" + file); var statement = reader.createStatement();
                        var result = statement.executeQuery("SELECT COUNT(*) FROM turbo_lods")) {
                    check(result.next() && result.getInt(1) == 0, "independent SQLite reader cannot see uncommitted rows");
                }
                var invalidation = fixture.store.invalidate(WORLD, 1, 0);
                database.release.countDown();
                check(await(writes.get(0)) && !await(writes.get(1)) && await(writes.get(2)),
                    "ticket retired during commit is not published while unrelated writes succeed");
                check(await(invalidation) && fixture.count("turbo_lods") == 2,
                    "ordered invalidation after a group commit removes only its retired row");
            } finally { release.countDown(); database.release.countDown(); tickets.forEach(TurboLodStore.Ticket::close); }
        }
    }

    private static void save(Fixture fixture, LodModel value, int mask) throws Exception {
        try (var ticket = fixture.store.begin(value.getWorldId(), value.getDetailLevel(), value.getX(), value.getZ())) {
            fixture.store.recordSources(ticket, mask);
            check(await(fixture.store.save(ticket, new TurboLodStore.Entry(value, FINGERPRINT, mask))), "fixture persisted");
        }
    }
    private static LodModel model(UUID world, int detail, int x, int z, int value) {
        return LodModel.create().setWorldId(world).setDetailLevel(detail).setX(x).setZ(z)
            .setVersion(LodModel.VERSION).setTimestamp(TIMESTAMP).setTurboTransient(true)
            .setData(new byte[]{(byte)value, 2, 3, 4}).setBeacons(new byte[]{0, 0, 0, 0});
    }
    private static void same(LodModel expected, LodModel actual) {
        check(actual != null, "model exists");
        check(expected.getWorldId().equals(actual.getWorldId()) && expected.getX() == actual.getX()
            && expected.getZ() == actual.getZ() && expected.getDetailLevel() == actual.getDetailLevel(), "coordinates/detail preserved");
        check(expected.getVersion() == actual.getVersion(), "model version preserved");
        check(expected.getTimestamp() == actual.getTimestamp(), "timestamp preserved without regeneration");
        check(Arrays.equals(expected.getData(), actual.getData()) && Arrays.equals(expected.getBeacons(), actual.getBeacons()),
            "encoded bytes preserved");
    }
    private static void check(boolean condition, String message) {
        assertions++; if (!condition) throw new AssertionError(message);
    }
    private static <T> T await(CompletableFuture<T> future) throws Exception { return future.get(10, TimeUnit.SECONDS); }
    private static void waitLatch(CountDownLatch latch) {
        try { if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("Test latch timed out"); }
        catch (InterruptedException interruption) { Thread.currentThread().interrupt(); throw new AssertionError(interruption); }
    }
    private static void expectFailure(CompletableFuture<?> future, String message) throws Exception {
        try { await(future); throw new AssertionError(message); }
        catch (ExecutionException | java.util.concurrent.CancellationException expected) { assertions++; }
    }
}
