package oscuma.dhturbo;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import no.jckf.dhsupport.bukkit.DhSupportBukkitPlugin;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Folia-safe preparation of durable LODs. This class never sends packets or creates playable chunks. */
public final class TurboPrefetcher implements AutoCloseable {
    public record Status(boolean automaticEnabled, boolean suspended, boolean running, String state,
                         String worldName, int centerX, int centerZ, int radiusChunks, int detail,
                         long total, long completed, long skipped, long failed, long retried,
                         int inFlight, int manualInFlight, long automaticCompleted) {
        public long remaining() { return Math.max(0, total - completed - skipped - failed); }
    }
    private record Key(UUID world, TurboPrefetchPlanner.Section section) {}
    private record Path(long at, UUID world, List<TurboPrefetchPlanner.Section> sections) {}
    private record Work(Key key, PlanState plan) {}
    private record Completion(Work work, Throwable error) {}
    private static final class PlanState {
        final UUID world;
        final String name;
        final int x, z, radius;
        final TurboPrefetchPlanner.Plan planner;
        final ArrayDeque<TurboPrefetchPlanner.Section> retry = new ArrayDeque<>();
        TurboPrefetchPlanner.Section buffered;
        int detail, active;
        long completed, skipped, failed, retried, nextAttempt;
        boolean stopped, finished;
        String failure;
        PlanState(UUID world, String name, int x, int z, int radius, TurboPrefetchPlanner.Plan planner) {
            this.world = world; this.name = name; this.x = x; this.z = z; this.radius = radius;
            this.planner = planner; this.detail = planner.currentDetail();
        }
    }
    private static final int MAX_ACTIVE = 32, MAX_RECENT = 8192;
    private static final long SECOND = 1_000_000_000L, PATH_AGE = 5 * SECOND;
    private final DhSupportBukkitPlugin plugin;
    private final DhSupport dh;
    private final boolean automaticEnabled;
    private final int lookaheadSeconds, maxChunks;
    private final Object admissionLock = new Object();
    private final ThreadPoolExecutor executor;
    private final AtomicBoolean pumpQueued = new AtomicBoolean();
    private final ConcurrentLinkedQueue<Completion> completions = new ConcurrentLinkedQueue<>();
    private final Map<UUID, Long> probes = new ConcurrentHashMap<>();
    private final Map<UUID, TurboPrefetchPlanner.Motion> previous = new ConcurrentHashMap<>();
    private final Map<UUID, Path> paths = new ConcurrentHashMap<>();
    // Mutable work state belongs to the single coordinator; sampleCursor belongs to the global tick.
    private final Set<Key> active = new HashSet<>();
    private final LinkedHashMap<Key, Long> recent = new LinkedHashMap<>();
    private PlanState plan;
    private int sampleCursor, pathCursor;
    private long automaticCompleted, lastWarning;
    private volatile int onlinePlayers;
    private volatile boolean closed, suspended;
    private volatile Status status;
    private final ScheduledTask task;

    public TurboPrefetcher(DhSupportBukkitPlugin plugin, DhSupport dh) {
        this.plugin = Objects.requireNonNull(plugin); this.dh = Objects.requireNonNull(dh);
        var config = dh.getConfig();
        automaticEnabled = config.getBool("turbo_prefetch_enabled", true);
        lookaheadSeconds = Math.clamp(config.getInt("turbo_prefetch_lookahead_seconds", 12), 1, 30);
        maxChunks = Math.clamp(config.getInt("turbo_prefetch_max_chunks", 64), 4, 64);
        int interval = Math.clamp(config.getInt("turbo_prefetch_interval_ticks", 20), 10, 100);
        onlinePlayers = plugin.getServer().getOnlinePlayers().size();
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(32), r -> {
            Thread thread = new Thread(r, "DHS-Turbo-Prefetch"); thread.setDaemon(true); return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        status = snapshot("Sin plan manual");
        task = plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, ignored -> sample(), 20L, interval);
    }

    public Status status() { return status; }

    /** Coordinates are blocks; radius is chunks; detail zero selects the progressive 8 -> 7 -> 6 plan. */
    public CompletableFuture<Status> start(UUID world, String worldName, int x, int z, int radiusChunks, int detail) {
        Objects.requireNonNull(world); Objects.requireNonNull(worldName);
        final TurboPrefetchPlanner.Plan planner;
        try { planner = new TurboPrefetchPlanner.Plan(x, z, radiusChunks, detail); }
        catch (IllegalArgumentException invalid) { return CompletableFuture.failedFuture(invalid); }
        return control(() -> {
            var service = dh.getTurboService();
            if (service == null || !service.isAvailable(world))
                throw new IllegalArgumentException("Turbo no está disponible en ese mundo.");
            if (plan != null) plan.stopped = true;
            plan = new PlanState(world, worldName, x, z, radiusChunks, planner);
            synchronized (admissionLock) { if (!closed) suspended = false; }
            publish("Preparando"); requestPump();
        });
    }

    /** Stop new admissions immediately. Already accepted generation and SQLite commits may finish. */
    public CompletableFuture<Status> stop() {
        synchronized (admissionLock) { suspended = true; }
        return control(() -> {
            // Reassert on the coordinator in case an earlier queued start/resume cleared the flag.
            synchronized (admissionLock) { suspended = true; }
            if (plan != null) plan.stopped = true;
            publish("Detenido");
        });
    }

    /** Resume automatic movement prefetch; a stopped manual plan is replaced only with a new start. */
    public CompletableFuture<Status> resume() {
        return control(() -> {
            synchronized (admissionLock) { if (!closed) suspended = false; }
            publish("Anticipación reanudada"); requestPump();
        });
    }

    private CompletableFuture<Status> control(Runnable operation) {
        var result = new CompletableFuture<Status>();
        if (closed) return CompletableFuture.failedFuture(new CancellationException("Turbo se está cerrando."));
        try {
            executor.execute(() -> {
                if (closed) { result.completeExceptionally(new CancellationException("Turbo se está cerrando.")); return; }
                try { operation.run(); result.complete(status); }
                catch (Throwable error) { result.completeExceptionally(error); }
            });
        } catch (RejectedExecutionException busy) { result.completeExceptionally(busy); }
        return result;
    }

    /** Global tick only collects ownership-safe handles and schedules a bounded player sample. */
    private void sample() {
        if (closed) return;
        long now = System.nanoTime();
        var players = new ArrayList<Player>(plugin.getServer().getOnlinePlayers());
        onlinePlayers = players.size();
        var online = new HashSet<UUID>();
        for (var player : players) online.add(player.getUniqueId());
        probes.keySet().removeIf(id -> !online.contains(id));
        previous.keySet().removeIf(id -> !online.contains(id));
        paths.entrySet().removeIf(e -> !online.contains(e.getKey()) || now - e.getValue().at() > PATH_AGE);
        players.removeIf(player -> !dh.getPlayerConfigurations().containsKey(player.getUniqueId()));
        if (automaticEnabled && !suspended && !dh.isPaused() && !players.isEmpty()) {
            int size = players.size(), count = Math.min(32, size);
            sampleCursor = Math.floorMod(sampleCursor, size);
            for (int i = 0; i < count; i++) {
                Player player = players.get((sampleCursor + i) % size);
                UUID id = player.getUniqueId();
                if (probes.putIfAbsent(id, now) != null) continue;
                try {
                    ScheduledTask probe = player.getScheduler().run(plugin, ignored -> {
                        try { if (!closed && !suspended && probes.getOrDefault(id, -1L) == now) samplePlayer(player, id); }
                        finally { probes.remove(id, now); }
                    }, () -> probes.remove(id, now));
                    if (probe == null) probes.remove(id, now);
                } catch (IllegalStateException unavailable) { probes.remove(id, now); }
            }
            sampleCursor = (sampleCursor + count) % size;
        }
        requestPump();
    }

    /** All player location/world access happens on that player's Folia entity scheduler. */
    private void samplePlayer(Player player, UUID id) {
        Location location = player.getLocation();
        UUID world = location.getWorld().getUID();
        var service = dh.getTurboService();
        if (!player.isOnline() || dh.getPlayerConfiguration(id, world) == null || service == null || !service.isAvailable(world)) {
            previous.remove(id); paths.remove(id); return;
        }
        var current = new TurboPrefetchPlanner.Motion(world, location.getX(), location.getZ(), System.nanoTime());
        var old = previous.put(id, current);
        var sections = TurboPrefetchPlanner.ahead(old, current, lookaheadSeconds, maxChunks);
        if (sections.isEmpty()) paths.remove(id);
        else paths.put(id, new Path(current.atNanos(), world, sections));
        requestPump();
    }

    private void requestPump() {
        if (closed || !pumpQueued.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                try { pump(); }
                catch (Throwable failure) { warn(failure); publish("Error en la preparación"); }
                finally {
                    pumpQueued.set(false);
                    // Completions cannot be lost if they arrived while this pump was already scheduled.
                    if (!closed && !completions.isEmpty()) requestPump();
                }
            });
        } catch (RejectedExecutionException busy) { pumpQueued.set(false); }
    }

    private void pump() {
        drainCompletions();
        if (closed) { publish("Cerrado"); return; }
        if (suspended) { publish("Detenido"); return; }
        if (dh.isPaused()) { publish("DHS pausado"); return; }
        var service = dh.getTurboService();
        if (service == null) { publish("Turbo no disponible"); return; }
        if (plan != null && !plan.stopped && !plan.finished && !service.isAvailable(plan.world)) {
            plan.stopped = true; plan.failure = "Mundo descargado o Turbo no disponible";
        }
        long now = System.nanoTime();
        recent.entrySet().removeIf(e -> e.getValue() <= now);
        for (int admitted = 0; admitted < MAX_ACTIVE; admitted++) {
            if (closed || suspended || dh.isPaused()) break;
            var queue = service.queueStats();
            if (queue.pending() > queue.background()) { publish("Esperando solicitudes de jugadores"); return; }
            var load = service.loadStatus();
            int limit = Math.clamp(load.limit(), 0, MAX_ACTIVE);
            int budget = onlinePlayers > 0 ? Math.min(2, limit) : limit;
            if (active.size() >= budget || Math.max(load.active(), active.size()) >= limit) {
                publish("Esperando capacidad libre"); return;
            }
            Work work = nextAutomatic(service, now);
            if (work == null) work = nextManual(now);
            if (work == null) break;
            if (work.plan() != null) work.plan().active++;
            active.add(work.key());
            CompletableFuture<?> future;
            synchronized (admissionLock) {
                if (closed || suspended || dh.isPaused()) {
                    active.remove(work.key());
                    if (work.plan() != null) { work.plan().active--; work.plan().retry.addFirst(work.key().section()); }
                    break;
                }
                try {
                    var section = work.key().section();
                    var position = new SectionPosition();
                    position.setDetailLevel(section.detail()); position.setX(section.x()); position.setZ(section.z());
                    future = service.requestBackground(work.key().world(), position);
                } catch (Throwable error) { future = CompletableFuture.failedFuture(error); }
            }
            final Work accepted = work;
            future.whenComplete((value, error) -> {
                if (closed) return;
                completions.add(new Completion(accepted, error));
                requestPump();
            });
        }
        publish(planState());
    }

    private Work nextAutomatic(TurboSectionService service, long now) {
        if (!automaticEnabled || onlinePlayers == 0 || paths.isEmpty()) return null;
        var candidates = new ArrayList<>(paths.values());
        int size = candidates.size();
        if (size == 0) return null;
        pathCursor = Math.floorMod(pathCursor, size);
        for (int i = 0; i < size; i++) {
            int index = (pathCursor + i) % size;
            Path path = candidates.get(index);
            if (now - path.at() > PATH_AGE || !service.isAvailable(path.world())) continue;
            for (var section : path.sections()) {
                var key = new Key(path.world(), section);
                if (!active.contains(key) && !recent.containsKey(key)) {
                    pathCursor = (index + 1) % size;
                    return new Work(key, null);
                }
            }
        }
        return null;
    }

    private Work nextManual(long now) {
        var current = plan;
        if (current == null || current.stopped || current.finished || now < current.nextAttempt) return null;
        var section = current.retry.peekFirst();
        if (section == null) {
            if (current.buffered == null) current.buffered = current.planner.next();
            section = current.buffered;
            if (section == null) {
                if (current.active == 0) current.finished = true;
                return null;
            }
            // Do not begin a finer level before every accepted coarse request has completed.
            if (section.detail() != current.detail && current.active > 0) return null;
        }
        var key = new Key(current.world, section);
        if (active.contains(key)) return null;
        current.detail = section.detail();
        if (!current.retry.isEmpty()) current.retry.removeFirst();
        else current.buffered = null;
        return new Work(key, current);
    }

    private void drainCompletions() {
        Completion completion;
        while ((completion = completions.poll()) != null) {
            var work = completion.work();
            active.remove(work.key());
            var owner = work.plan();
            if (owner != null) owner.active--;
            Throwable error = unwrap(completion.error());
            long now = System.nanoTime();
            if (error == null) {
                remember(work.key(), now + 120 * SECOND);
                if (owner == null) automaticCompleted++; else owner.completed++;
            } else if (error instanceof TurboSectionService.SplitRequired || error instanceof ProtectedChunkException
                    || error instanceof TurboSectionService.OutsideWorldBorder) {
                remember(work.key(), now + 30 * SECOND);
                if (owner != null) owner.skipped++;
            } else if (error instanceof RejectedExecutionException || error instanceof CancellationException || error instanceof TimeoutException) {
                remember(work.key(), now + SECOND);
                if (owner != null && !owner.stopped) {
                    owner.retry.addLast(work.key().section()); owner.retried++; owner.nextAttempt = now + SECOND;
                }
            } else {
                remember(work.key(), now + 30 * SECOND);
                if (owner != null) {
                    owner.failed++; owner.stopped = true;
                    owner.failure = "Error de " + error.getClass().getSimpleName() + "; revisa el registro";
                }
                warn(error);
            }
        }
        if (plan != null && !plan.stopped && plan.active == 0 && plan.retry.isEmpty()
                && plan.buffered == null && plan.planner.remaining() == 0) plan.finished = true;
    }

    private void remember(Key key, long until) {
        recent.remove(key); recent.put(key, until);
        while (recent.size() > MAX_RECENT) recent.remove(recent.keySet().iterator().next());
    }

    static Throwable unwrap(Throwable error) {
        while ((error instanceof CompletionException || error instanceof ExecutionException) && error.getCause() != null)
            error = error.getCause();
        return error;
    }

    private String planState() {
        if (plan == null) return "Sin plan manual";
        if (plan.failure != null) return plan.failure;
        if (plan.stopped) return "Plan detenido";
        if (plan.finished) return "Plan completado";
        return "Preparando";
    }

    private void warn(Throwable error) {
        long now = System.nanoTime();
        if (lastWarning != 0 && now - lastWarning < 60 * SECOND) return;
        lastWarning = now;
        plugin.getLogger().log(java.util.logging.Level.WARNING, "Turbo: la preparación anticipada encontró un error", error);
    }

    private Status snapshot(String state) {
        var current = plan;
        return new Status(automaticEnabled, suspended, !closed && !suspended && current != null && !current.stopped && !current.finished, state,
            current == null ? "" : current.name, current == null ? 0 : current.x, current == null ? 0 : current.z,
            current == null ? 0 : current.radius, current == null ? 0 : current.detail,
            current == null ? 0 : current.planner.total(), current == null ? 0 : current.completed,
            current == null ? 0 : current.skipped, current == null ? 0 : current.failed,
            current == null ? 0 : current.retried, active.size(), current == null ? 0 : current.active, automaticCompleted);
    }
    private void publish(String state) { status = snapshot(state); }

    @Override public void close() {
        synchronized (admissionLock) { closed = true; suspended = true; }
        task.cancel(); probes.clear(); previous.clear(); paths.clear();
        executor.shutdown();
    }
}
