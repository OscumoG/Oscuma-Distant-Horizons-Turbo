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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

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

    /** Reject new work, drain already accepted reads/writes, then close SQLite on its own worker. */
    public CompletableFuture<Void> closeAsync()
    {
        synchronized (this.submissionLock) {
            if (this.closeFuture != null) return this.closeFuture.copy();
            this.closing = true;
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
        return this.queueTask(() -> this.loadLod(worldId, sectionX, sectionZ));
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
