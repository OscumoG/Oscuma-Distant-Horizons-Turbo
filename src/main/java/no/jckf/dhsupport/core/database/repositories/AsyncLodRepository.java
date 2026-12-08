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

package no.jckf.dhsupport.core.database.repositories;

import no.jckf.dhsupport.core.database.Database;
import no.jckf.dhsupport.core.database.models.LodModel;

import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import java.util.Collections;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.concurrent.atomic.LongAdder;

public class AsyncLodRepository extends LodRepository
{
    // All users of this Database, including Turbo persistence, share this single queue.
    // Never submit JDBC work to the region/global schedulers.
    protected final ExecutorService executor = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "OscumaDH-SQLite");
        thread.setDaemon(true);
        return thread;
    });
    private final Object submissionLock = new Object();
    private boolean closing;
    private CompletableFuture<Void> closeFuture;
    private static final int MAX_BATCH_SIZE = 32;
    private static final long MAX_BATCH_WEIGHT = 4L * 1024 * 1024;
    private BatchGroup<?, ?> tailBatch;
    private final DatabaseBatch<LeafKey, LodModel> leafLoads = this::loadLeafBatch;
    private final LongAdder leafReadQueries = new LongAdder(), leafReadRequests = new LongAdder();

    /** One request may fail or be retired without cancelling unrelated reads in the same SQL batch. */
    public record BatchResult<T>(T value, Throwable failure) {
        public static <T> BatchResult<T> success(T value) { return new BatchResult<>(value, null); }
        public static <T> BatchResult<T> failed(Throwable failure) {
            return new BatchResult<>(null, Objects.requireNonNull(failure));
        }
    }

    @FunctionalInterface
    public interface DatabaseBatch<I, O> {
        List<BatchResult<O>> execute(List<I> requests);
    }

    public record BatchStats(long leafReadRequests, long leafReadQueries) {}
    private record LeafKey(UUID world, int x, int z) {}

    public AsyncLodRepository(Database database)
    {
        super(database);
    }

    protected <T> CompletableFuture<T> queueTask(Supplier<T> task)
    {
        return this.submitDatabaseTask(task);
    }

    /** Serializes JDBC operations with the legacy repository; callbacks must never wait on this queue. */
    public <T> CompletableFuture<T> submitDatabaseTask(Supplier<T> task)
    {
        Objects.requireNonNull(task);
        CompletableFuture<T> future = new CompletableFuture<>();
        synchronized (this.submissionLock) {
            if (this.closing) {
                return CompletableFuture.failedFuture(new RejectedExecutionException("DHS database is closing"));
            }
            // Generic operations are ordering barriers. A later read must never join a batch
            // ahead of an already-submitted write, invalidation or maintenance operation.
            this.tailBatch = null;
            try {
                this.executor.execute(() -> {
                    try {
                        future.complete(task.get());
                    } catch (Throwable exception) {
                        future.completeExceptionally(exception);
                    }
                });
            } catch (RejectedExecutionException exception) {
                future.completeExceptionally(exception);
            }
        }
        return future;
    }

    public <I, O> CompletableFuture<O> submitDatabaseBatch(DatabaseBatch<I, O> batch, I request) {
        return submitDatabaseBatch(batch, request, 1);
    }

    /**
     * Coalesces adjacent requests already waiting for SQLite. There is no timer or added wait:
     * the executor closes each group as it starts it. Identity of the batch handler defines
     * compatibility, and generic tasks / different handlers always separate the groups.
     */
    public <I, O> CompletableFuture<O> submitDatabaseBatch(DatabaseBatch<I, O> batch, I request, long weight) {
        Objects.requireNonNull(batch); Objects.requireNonNull(request);
        if (weight < 1) throw new IllegalArgumentException("Invalid database request weight");
        synchronized (submissionLock) {
            if (closing) return CompletableFuture.failedFuture(new RejectedExecutionException("DHS database is closing"));
            BatchGroup<I, O> group;
            if (tailBatch != null && tailBatch.handler == batch && tailBatch.accepting
                    && tailBatch.requests.size() < MAX_BATCH_SIZE && tailBatch.weight <= MAX_BATCH_WEIGHT - weight) {
                @SuppressWarnings("unchecked") BatchGroup<I, O> compatible = (BatchGroup<I, O>) tailBatch;
                group = compatible;
            } else {
                group = new BatchGroup<>(batch);
                tailBatch = group;
                try { executor.execute(group); }
                catch (RejectedExecutionException failure) {
                    tailBatch = null;
                    return CompletableFuture.failedFuture(failure);
                }
            }
            CompletableFuture<O> result = new CompletableFuture<>();
            group.requests.add(request); group.results.add(result); group.weight += weight;
            return result;
        }
    }

    private final class BatchGroup<I, O> implements Runnable {
        private final DatabaseBatch<I, O> handler;
        private final List<I> requests = new ArrayList<>();
        private final List<CompletableFuture<O>> results = new ArrayList<>();
        private long weight;
        private boolean accepting = true;
        private BatchGroup(DatabaseBatch<I, O> handler) { this.handler = handler; }
        @Override public void run() {
            synchronized (submissionLock) {
                accepting = false;
                if (tailBatch == this) tailBatch = null;
            }
            List<BatchResult<O>> values;
            try {
                values = Objects.requireNonNull(handler.execute(List.copyOf(requests)));
                if (values.size() != results.size() || values.stream().anyMatch(Objects::isNull))
                    throw new IllegalStateException("Database batch returned a different request count");
            } catch (Throwable failure) {
                results.forEach(result -> result.completeExceptionally(failure));
                return;
            }
            // Complete only after the handler has closed ResultSets / committed its transaction.
            // Callbacks may submit new tasks, so no submission monitor is held here.
            for (int i = 0; i < results.size(); i++) {
                var value = values.get(i);
                if (value.failure() == null) results.get(i).complete(value.value());
                else results.get(i).completeExceptionally(value.failure());
            }
        }
    }

    private List<BatchResult<LodModel>> loadLeafBatch(List<LeafKey> keys) {
        String sql = "WITH requested(ordinal,worldId,x,z) AS (VALUES "
            + String.join(",", Collections.nCopies(keys.size(), "(?,?,?,?)")) + ") "
            + "SELECT requested.ordinal,lods.data,lods.beacons,lods.timestamp,lods.version "
            + "FROM requested JOIN lods ON lods.worldId=requested.worldId AND lods.x=requested.x AND lods.z=requested.z";
        var values = new ArrayList<BatchResult<LodModel>>(Collections.nCopies(keys.size(), BatchResult.success(null)));
        try {
            PreparedStatement statement = database.prepareAndReuse(sql);
            for (int i = 0; i < keys.size(); i++) {
                LeafKey key = keys.get(i); int p = i * 4;
                statement.setInt(p + 1, i); statement.setString(p + 2, key.world.toString());
                statement.setInt(p + 3, key.x); statement.setInt(p + 4, key.z);
            }
            leafReadQueries.increment(); leafReadRequests.add(keys.size());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    int index = result.getInt("ordinal"); LeafKey key = keys.get(index);
                    LodModel model = LodModel.create().setWorldId(key.world).setX(key.x).setZ(key.z)
                        .setData(result.getBytes("data")).setBeacons(result.getBytes("beacons"))
                        .setTimestamp(result.getInt("timestamp")).setVersion(result.getInt("version"));
                    values.set(index, BatchResult.success(model));
                }
            }
            return values;
        } catch (SQLException failure) {
            database.clearQueryCache();
            // A failed historical read is never a cache miss that authorizes a prediction.
            throw new IllegalStateException("Could not read stored LOD batch", failure);
        }
    }

    public BatchStats batchStats() { return new BatchStats(leafReadRequests.sum(), leafReadQueries.sum()); }

    /** Reject new work, drain already accepted reads/writes, then close SQLite on its own worker. */
    public CompletableFuture<Void> closeAsync()
    {
        synchronized (this.submissionLock) {
            if (this.closeFuture != null) return this.closeFuture.copy();
            this.closing = true;
            this.tailBatch = null;
            this.closeFuture = new CompletableFuture<>();
            this.executor.execute(() -> {
                try {
                    this.database.close();
                    this.closeFuture.complete(null);
                } catch (Throwable exception) {
                    this.closeFuture.completeExceptionally(exception);
                }
            });
            this.executor.shutdown();
            return this.closeFuture.copy();
        }
    }

    public CompletableFuture<LodModel> saveLodAsync(UUID worldId, int sectionX, int sectionZ, byte[] data, byte[] beacons, int version)
    {
        return this.queueTask(() -> this.saveLod(worldId, sectionX, sectionZ, data, beacons, version));
    }

    public CompletableFuture<LodModel> loadLodAsync(UUID worldId, int sectionX, int sectionZ)
    {
        return this.submitDatabaseBatch(leafLoads, new LeafKey(Objects.requireNonNull(worldId), sectionX, sectionZ));
    }

    public CompletableFuture<Boolean> lodExistsAsync(UUID worldId, int sectionX, int sectionZ)
    {
        return this.queueTask(() -> this.lodExists(worldId, sectionX, sectionZ));
    }

    public CompletableFuture<Boolean> lodExistsInAreaAsync(UUID worldId,int minX,int minZ,int maxX,int maxZ)
    {
        return this.queueTask(()->this.lodExistsInArea(worldId,minX,minZ,maxX,maxZ));
    }

    public CompletableFuture<Boolean> deleteLodAsync(UUID worldId, int sectionX, int sectionZ)
    {
        return this.queueTask(() -> this.deleteLod(worldId, sectionX, sectionZ));
    }

    public CompletableFuture<Integer> trimLodsAsync(UUID worldId, int lowSectionX, int lowSectionZ, int highSectionX, int highSectionZ)
    {
        return this.queueTask(() -> this.trimLods(worldId, lowSectionX,lowSectionZ, highSectionX, highSectionZ));
    }
}
