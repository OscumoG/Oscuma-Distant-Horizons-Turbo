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

package no.jckf.dhsupport.core;

import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.configuration.Configurable;
import no.jckf.dhsupport.core.configuration.Configuration;
import no.jckf.dhsupport.core.configuration.DhsConfig;
import no.jckf.dhsupport.core.database.Database;
import no.jckf.dhsupport.core.database.migrations.AddLodVersionColumn;
import no.jckf.dhsupport.core.database.migrations.CreateLodsTable;
import no.jckf.dhsupport.core.database.migrations.DeleteLodsBelowVersion3;
import no.jckf.dhsupport.core.database.migrations.DeleteLodsWithoutVersion;
import no.jckf.dhsupport.core.database.models.LodModel;
import no.jckf.dhsupport.core.database.repositories.AsyncLodRepository;
import no.jckf.dhsupport.core.database.repositories.TurboLodStore;
import no.jckf.dhsupport.core.dataobject.Lod;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import no.jckf.dhsupport.core.handler.LodHandler;
import no.jckf.dhsupport.core.handler.PlayerConfigHandler;
import no.jckf.dhsupport.core.handler.PluginMessageHandler;
import no.jckf.dhsupport.core.lodbuilders.LodBuilder;
import no.jckf.dhsupport.core.message.plugin.FullDataChunkMessage;
import no.jckf.dhsupport.core.message.plugin.FullDataPartialUpdateMessage;
import no.jckf.dhsupport.core.message.plugin.LevelInitMessage;
import no.jckf.dhsupport.core.message.plugin.PluginMessageSender;
import no.jckf.dhsupport.core.scheduling.Scheduler;
import no.jckf.dhsupport.core.world.WorldInterface;
import oscuma.dhturbo.TurboSectionService;
import oscuma.dhturbo.ProtectedChunkException;
import no.jckf.dhsupport.bukkit.BukkitWorldInterface;
import org.bukkit.entity.Player;

import javax.annotation.Nullable;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

public class DhSupport implements Configurable
{
    protected String pluginVersion;

    protected String gameVersion;

    protected String dataDirectory;

    protected Database database;

    protected AsyncLodRepository lodRepository;

    protected TurboLodStore turboLodStore;

    protected Configuration configuration;

    protected Logger logger;

    protected Scheduler scheduler;

    protected UpdateChecker updateChecker;

    @Nullable
    protected volatile CompletableFuture<?> pause;

    protected PerformanceTracker generationTracker = new PerformanceTracker();

    protected Map<UUID, WorldInterface> worldInterfaces = new ConcurrentHashMap<>();

    private volatile TurboSectionService turbo;

    protected PluginMessageHandler pluginMessageHandler;

    protected PluginMessageSender pluginMessageSender;

    protected Map<String, CompletableFuture<Lod>> queuedBuilders = new ConcurrentHashMap<>();

    protected Map<String, LodModel> touchedLods = new ConcurrentHashMap<>();

    private final Set<String> updatingLods=ConcurrentHashMap.newKeySet();
    private final Set<String> persistedRefreshLods=ConcurrentHashMap.newKeySet();
    protected Map<UUID, Map<UUID, Configuration>> playerConfigurations = new ConcurrentHashMap<>();

    protected Map<UUID, PreGenerator> preGenerators = new HashMap<>();

    public DhSupport(String pluginVersion, String gameVersion)
    {
        this.pluginVersion = pluginVersion;
        this.gameVersion = gameVersion;

        this.configuration = new Configuration();

        this.database = new Database();
        this.lodRepository = new AsyncLodRepository(this.database);
        this.turboLodStore = new TurboLodStore(this.database, this.lodRepository);

        this.pluginMessageHandler = new PluginMessageHandler(this);

        this.updateChecker = new UpdateChecker(62013887);
    }

    public void onEnable()
    {
        this.lodRepository.setLogger(this.getLogger());
        int turboWorkers=Math.clamp(this.getConfig().getInt("turbo_workers",16),1,32);
        this.turbo=new TurboSectionService(this,turboWorkers,Math.clamp(this.getConfig().getInt("turbo_pending",128),turboWorkers,128));

        try {
            this.database.open(
                this.getConfig().getString(DhsConfig.DATABASE_PATH)
                    .replace("{datadir}", this.getDataDirectory())
            );

            this.database.addMigration(CreateLodsTable.class);
            this.database.addMigration(AddLodVersionColumn.class);
            this.database.addMigration(DeleteLodsWithoutVersion.class);
            this.database.addMigration(DeleteLodsBelowVersion3.class);

            this.database.migrate();
            this.turboLodStore.initialize().join();
        } catch (Exception exception) {
            throw new RuntimeException("Failed to initialize database!", exception);
        }

        (new PlayerConfigHandler(this, this.pluginMessageHandler)).register();
        (new LodHandler(this, this.pluginMessageHandler)).register();

        this.pluginMessageHandler.onEnable();

        if (this.getConfig().getBool(DhsConfig.GENERATE_NEW_CHUNKS, true) && this.getConfig().getBool(DhsConfig.GENERATE_NEW_CHUNKS_WARNING, true)) {
            this.warning("Chunk generation is enabled. New chunks will be generated as needed to complete LOD generation. This could significantly increase the size of your world.");
            this.warning("If you understand what this means and would like to disable this warning, set " + DhsConfig.GENERATE_NEW_CHUNKS_WARNING + " to false in your config.");
        }

        // Upstream version checker is not applicable to this fork.
    }

    public void onDisable()
    {
        if (this.turbo != null) this.turbo.close();
        if (this.pluginMessageHandler != null) {
            this.pluginMessageHandler.onDisable();
        }
        // No SQL task depends on region work. A bounded shutdown barrier keeps an immediate
        // plugin restart from racing the old instance's queued writes and invalidations.
        try {
            this.lodRepository.closeAsync().get(10,java.util.concurrent.TimeUnit.SECONDS);
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            this.getLogger().log(Level.SEVERE,"Interrupted while closing the LOD database",interrupted);
        } catch(java.util.concurrent.ExecutionException|java.util.concurrent.TimeoutException failure) {
            this.getLogger().log(Level.SEVERE,"LOD database shutdown did not finish; wait for a full server shutdown before replacing the plugin",failure);
        }
    }

    /** Called on the global scheduler after configuration or resource reload. */
    public void reloadTurbo() {
        if (this.turbo == null) return;
        int workers=Math.clamp(this.getConfig().getInt("turbo_workers",16),1,32);
        TurboSectionService replacement=new TurboSectionService(this,workers,
                Math.clamp(this.getConfig().getInt("turbo_pending",128),workers,128));
        for(WorldInterface view:this.worldInterfaces.values()) {
            if(view instanceof BukkitWorldInterface bukkit && view.getConfig().getBool(TurboSectionService.ENABLED,false)) {
                try {replacement.register(bukkit);}
                catch(RuntimeException|LinkageError failure) {this.warning("Turbo world registration failed after reload: "+failure.getClass().getSimpleName());}
            }
        }
        TurboSectionService previous=this.turbo;
        this.turbo=replacement;
        previous.close();
    }

    public void setDataDirectory(String dataDirectory)
    {
        this.dataDirectory = dataDirectory;
    }

    public String getDataDirectory()
    {
        return this.dataDirectory;
    }

    public void setScheduler(Scheduler scheduler)
    {
        this.scheduler = scheduler;
    }

    public Scheduler getScheduler()
    {
        return this.scheduler;
    }

    public boolean pause()
    {
        if (this.pause != null) {
            return false;
        }

        this.pause = new CompletableFuture<>();

        return true;
    }

    public boolean unpause()
    {
        if (this.pause == null) {
            return false;
        }

        this.pause.complete(null);
        this.pause = null;

        return true;
    }

    public void observeTurboPressure(long now,double cpu,double delay){
        TurboSectionService service=this.turbo;
        if(service!=null)service.observePressure(now,cpu,delay);
    }
    public TurboSectionService getTurboService(){return this.turbo;}
    public oscuma.dhturbo.TurboLoadGate.Status getTurboLoadStatus(){return this.turbo==null?null:this.turbo.loadStatus();}
    public oscuma.dhturbo.SectionWorkQueue.RejectionStats getTurboRejectionStats(){return this.turbo==null?null:this.turbo.rejectionStats();}
    public oscuma.dhturbo.TurboDiskCache.Stats getTurboDiskCacheStats(){return this.turbo==null?null:this.turbo.diskStats();}
    public void observeTurboPressure(long now,double cpu,double delay,double mspt,int sampledPlayers){
        TurboSectionService service=this.turbo;
        if(service!=null)service.observePressure(now,cpu,delay,mspt,sampledPlayers);
    }
    public com.pockyl.dhturbo.surface.TurboVegetation.Stats getTurboVegetationStats(UUID id){return this.turbo.vegetationStats(id);}
    public com.pockyl.dhturbo.surface.TurboStructures.Stats getTurboStructureStats(UUID id){return this.turbo.structureStats(id);}

    public boolean isPaused()
    {
        return this.pause != null;
    }

    public void joinPauseState()
    {
        if (this.pause != null) {
            this.pause.join();
        }
    }

    public PerformanceTracker getGenerationTracker()
    {
        return this.generationTracker;
    }

    public void setWorldInterface(UUID id, @Nullable WorldInterface worldInterface)
    {
        if (worldInterface == null) {
            if (this.turbo != null) this.turbo.unregister(id);
            this.worldInterfaces.remove(id);
            return;
        }

        if (!LevelInitMessage.isValidLevelKey(worldInterface.getLevelKey())) {
            this.warning("World \"" + worldInterface.getName() + "\" has the level key \"" + worldInterface.getLevelKey() + "\", which Distant Horizons clients don't accept. Distant Horizons is disabled in this world. Level keys can be up to 150 characters of a-z, A-Z, 0-9, _ and -. Rename the world, or change level_key_prefix.");
        }

        if (!LevelInitMessage.isValidServerKey(worldInterface.getServerKey())) {
            this.warning("World \"" + worldInterface.getName() + "\" has the server key \"" + worldInterface.getServerKey() + "\", which Distant Horizons clients don't accept. It will not be used. Server keys can be up to 150 characters of a-z, A-Z, 0-9, _ and -.");
        }

        // Clients tell levels apart by their level key, so two worlds sharing one will get mixed up.
        for (WorldInterface other : this.worldInterfaces.values()) {
            if (!other.getId().equals(id) && other.getLevelKey().equals(worldInterface.getLevelKey())) {
                this.warning("Worlds \"" + other.getName() + "\" and \"" + worldInterface.getName() + "\" have the same level key \"" + worldInterface.getLevelKey() + "\". Distant Horizons can't tell them apart. Rename one of them, or give one a different level_key_prefix.");
            }
        }

        this.worldInterfaces.put(id, worldInterface);
        if (this.turbo != null && worldInterface instanceof BukkitWorldInterface bukkit && worldInterface.getConfig().getBool(TurboSectionService.ENABLED,false)) {
            try { this.turbo.register(bukkit); } catch (RuntimeException | LinkageError e) { this.warning("Turbo world registration failed: "+e.getClass().getSimpleName()); }
        }
    }

    public Map<UUID, WorldInterface> getWorldInterfaces()
    {
        return this.worldInterfaces;
    }

    @Nullable
    public WorldInterface getWorldInterface(UUID id)
    {
        return this.worldInterfaces.get(id);
    }

    @Nullable
    public WorldInterface getWorldInterfaceByLevelKey(String levelKey)
    {
        for (WorldInterface world : this.worldInterfaces.values()) {
            if (world.getLevelKey().equals(levelKey)) {
                return world;
            }
        }

        return null;
    }

    public PluginMessageHandler getPluginMessageHandler()
    {
        return this.pluginMessageHandler;
    }

    public void setPluginMessageSender(PluginMessageSender sender)
    {
        this.pluginMessageSender = sender;
    }

    @Nullable
    public PluginMessageSender getPluginMessageSender()
    {
        return this.pluginMessageSender;
    }

    public AsyncLodRepository getLodRepository()
    {
        return this.lodRepository;
    }

    public TurboLodStore getTurboLodStore() { return this.turboLodStore; }

    public String getPluginVersion()
    {
        return this.pluginVersion;
    }

    public String getGameVersion()
    {
        return this.gameVersion;
    }

    public Configuration getConfig()
    {
        return this.configuration;
    }

    public void setLogger(Logger logger)
    {
        this.logger = logger;
    }

    @Nullable
    public Logger getLogger()
    {
        return this.logger;
    }

    public void info(String message)
    {
        this.getLogger().info(message);
    }

    public void warning(String message)
    {
        this.getLogger().warning(message);
    }

    public void debug(String message)
    {
        // TODO: Use log levels properly?
        if (!this.getConfig().getBool(DhsConfig.DEBUG, false)) {
            return;
        }

        this.getLogger().info("[DEBUG] " + message);
    }

    public void checkUpdates()
    {
        if (this.updateChecker.isLatestVersion(this.pluginVersion)) {
            return;
        }

        this.warning("A newer version of the plugin is available.");
    }

    public Map<UUID, Map<UUID, Configuration>> getPlayerConfigurations()
    {
        return this.playerConfigurations;
    }

    public void setPlayerConfiguration(UUID playerId, Map<UUID, Configuration> playerConfigurations)
    {
        this.playerConfigurations.put(playerId, Map.copyOf(playerConfigurations));
    }

    public Configuration getPlayerConfiguration(UUID playerId, UUID worldId)
    {
        Map<UUID, Configuration> configurations = this.playerConfigurations.get(playerId);

        return configurations == null ? null : configurations.get(worldId);
    }

    public void clearPlayerConfiguration(UUID playerId)
    {
        this.playerConfigurations.remove(playerId);
    }

    public LodBuilder getBuilder(WorldInterface world, SectionPosition position)
    {
        String builderType = world.getConfig().getString(DhsConfig.BUILDER_TYPE);

        LodBuilder builder;

        try {
            Class<? extends LodBuilder> builderClass = Class.forName(LodBuilder.class.getPackageName() + "." + builderType).asSubclass(LodBuilder.class);

            Constructor<?> constructor = builderClass.getConstructor(WorldInterface.class, SectionPosition.class);

            builder = (LodBuilder) constructor.newInstance(world, position);
        } catch (NoSuchMethodException | InstantiationException | IllegalAccessException | InvocationTargetException | ClassNotFoundException exception) {
            return null;
        }

        return builder;
    }

    public CompletableFuture<Lod> queueBuilder(UUID worldId, SectionPosition position, LodBuilder builder)
    {
        String key = LodModel.create()
            .setWorldId(worldId)
            .setX(position.getX())
            .setZ(position.getZ())
            .toString();

        if (this.queuedBuilders.containsKey(key)) {
            return this.queuedBuilders.get(key);
        }

        CompletableFuture<Lod> queued = this.getScheduler().runOnSeparateThread(() -> {
                this.joinPauseState();

                return builder.generate();
            })
            .thenApply((lod) -> {
                this.queuedBuilders.remove(key);

                return lod;
            })
            .exceptionally((exception) -> {
                exception.printStackTrace();

                this.queuedBuilders.remove(key);

                return null;
            });

        this.queuedBuilders.put(key, queued);

        return queued;
    }

    public CompletableFuture<LodModel> getLod(UUID worldId, SectionPosition position)
    {
        if(position.getDetailLevel()!=6){
            WorldInterface world=this.getWorldInterface(worldId);
            TurboSectionService service=this.turbo;
            if(world==null||service==null||!world.getConfig().getBool(TurboSectionService.ENABLED,false))
                return CompletableFuture.failedFuture(new TurboSectionService.SplitRequired("Direct coarse LOD unavailable"));
            // Never consult the leaf-only SQLite table using a coarse section's coordinates.
            return service.request(worldId,position);
        }
        return this.getLodRepository()
            .loadLodAsync(worldId, position.getX(), position.getZ())
            .thenCompose((modelFromDb) -> {
                // If an LOD was found in the database, return it.
                if (modelFromDb != null) {
                    return CompletableFuture.completedFuture(modelFromDb);
                }

                // Otherwise generate a new one.
                return this.generateLod(worldId, position, true);
            });
    }

    protected CompletableFuture<LodModel> generateLod(UUID worldId, SectionPosition position, boolean manageChunks)
    {
        WorldInterface registered=this.getWorldInterface(worldId);
        if (registered==null) return CompletableFuture.failedFuture(new IllegalStateException("World unloaded"));
        if (registered.getConfig().getBool(TurboSectionService.ENABLED,false)) {
            if (!manageChunks || this.turbo==null) return CompletableFuture.failedFuture(new IllegalStateException("Turbo unavailable for this request"));
            return this.turbo.request(worldId,position);
        }
        int sectionWorldX = Coordinates.sectionToBlock(position.getX());
        int sectionWorldZ = Coordinates.sectionToBlock(position.getZ());

        WorldInterface world = registered.newInstance();

        boolean generateNewChunks = world.getConfig().getBool(DhsConfig.GENERATE_NEW_CHUNKS, true) && world.isInsideWorldBorder(sectionWorldX, sectionWorldZ, Lod.width);

        List<CompletableFuture<Boolean>> loads = new ArrayList<>();

        if (manageChunks) {
            boolean discardNewChunks = world.getConfig().getBool(DhsConfig.DISCARD_NEW_CHUNKS, false);

            // Load all the chunks we need for this request.
            Coordinates.foreachChunkInSection(position.getX(), position.getZ(), (chunkWorldX, chunkWorldZ) -> {
                final boolean alreadyLoaded = world.isChunkLoaded(chunkWorldX, chunkWorldZ);

                loads.add(
                    (generateNewChunks ? world.loadOrGenerateChunkAsync(chunkWorldX, chunkWorldZ) : world.loadChunkAsync(chunkWorldX, chunkWorldZ))
                        .whenComplete((loaded, throwable) -> {
                            if (!alreadyLoaded) {
                                if (discardNewChunks) {
                                    world.discardChunk(chunkWorldX, chunkWorldZ);
                                } else {
                                    world.unloadChunkAsync(chunkWorldX, chunkWorldZ);
                                }
                            }
                        })
                        .exceptionally((throwable -> {
                            this.warning(throwable.getMessage());

                            return false;
                        }))
                );
            });
        }

        // Wait for chunk loads, then...
        return CompletableFuture.allOf(loads.toArray(new CompletableFuture[0]))
            .thenComposeAsync((asd) -> {
                boolean loadRejected = loads.stream()
                    .anyMatch((load) -> !load.join());

                if (loadRejected) {
                    // Use dummy chunks instead of real world data.
                    world.setDummyMode(true);
                } else if (!manageChunks) {
                    // This only executes for benchmark runs, and ensures that LOD builders receive a world interface that has already cached the necessary chunks.
                    // The normal execution path, with manageChunks=true, performs caching during chunk loading.
                    final int seaLevel = world.getSeaLevel();

                    Coordinates.foreachChunkInSection(
                        position.getX(),
                        position.getZ(),
                        (chunkWorldX, chunkWorldZ) -> world.getMaterialAt(chunkWorldX, seaLevel, chunkWorldZ)
                    );
                }

                // No LOD was found. Start building a new one.
                CompletableFuture<Lod> lodFuture = this.queueBuilder(worldId, position, this.getBuilder(world, position));

                // Combine the LOD and beacons and save the result in the database.
                return lodFuture.thenApply((lod) -> {
                    Encoder lodEncoder = new Encoder(8192);
                    lod.encode(lodEncoder);

                    Encoder beaconEncoder = new Encoder(16 + lod.getBeacons().size() * 16);
                    beaconEncoder.writeCollection(lod.getBeacons());

                    this.generationTracker.ping();

                    return this.lodRepository.saveLodAsync(
                        worldId,
                        position.getX(),
                        position.getZ(),
                        lodEncoder.toByteArray(),
                        beaconEncoder.toByteArray(),
                        LodModel.VERSION
                    );
                })
                .thenCompose((f) -> f); // Unwrap the nested future.
            });
    }

    public void touchLod(UUID worldId, int x, int z, @Nullable String reason)
    {
        TurboSectionService service=this.turbo;
        if (service != null) service.invalidate(worldId,x,z);
        this.markLodTouched(worldId,x,z,reason);
    }

    public void onTurboExistingChunkLoad(UUID worldId,int x,int z){
        TurboSectionService service=this.turbo;
        if(service!=null&&service.onCompletedChunkLoaded(worldId,x,z))
            this.markLodTouched(worldId,x,z,"completed chunk replaced a prediction");
    }

    /** Called after a persisted prediction was retired, including one from a previous process. */
    public void onTurboPersistedPredictionInvalidated(UUID worldId,int x,int z){
        if(this.getWorldInterface(worldId)!=null){
            persistedRefreshLods.add(LodModel.create().setWorldId(worldId)
                    .setX(Coordinates.blockToSection(x)).setZ(Coordinates.blockToSection(z)).toString());
            this.markLodTouched(worldId,x,z,"completed chunk replaced a stored prediction");
        }
    }

    public boolean isCurrentTurboLod(LodModel model){
        TurboSectionService service=this.turbo;
        return !model.isTurboTransient()||(service!=null&&service.isCurrent(model));
    }

    private void markLodTouched(UUID worldId,int x,int z,@Nullable String reason){
        int sectionX = Coordinates.blockToSection(x);
        int sectionZ = Coordinates.blockToSection(z);

        LodModel lodModel = LodModel.create()
            .setWorldId(worldId)
            .setX(sectionX)
            .setZ(sectionZ);

        String key = lodModel.toString();

        // Ignore events triggered during LOD generation.
        if (this.queuedBuilders.containsKey(key)) {
            return;
        }

        if (this.touchedLods.containsKey(key)) {
            return;
        }

        WorldInterface world = this.getWorldInterface(worldId);

        if (world == null) {
            this.warning("Received a touch for unloaded world " + worldId + ". Ignoring.");
            return;
        }

        this.debug("Touched LOD at " + world.getName() + " " + x + " " + z + (reason == null ? "." : ": " + reason));

        this.touchedLods.putIfAbsent(key, lodModel);
    }

    public void touchLod(UUID worldId, int x, int z)
    {
        this.touchLod(worldId, x, z, null);
    }

    public boolean isLodRefreshPending(UUID worldId,int sectionX,int sectionZ){
        String key=LodModel.create().setWorldId(worldId).setX(sectionX).setZ(sectionZ).toString();
        return this.touchedLods.containsKey(key)||this.updatingLods.contains(key);
    }

    public void updateTouchedLods()
    {
        if (this.isPaused()) return;

        // Keep refresh work bounded. New events while a refresh is in flight remain in touchedLods.
        int scheduled=0;
        for(String key:this.touchedLods.keySet()){
            if(scheduled>=16||this.updatingLods.size()>=16)break;
            if(!this.updatingLods.add(key))continue;
            LodModel dirty=this.touchedLods.remove(key);
            if(dirty==null){this.updatingLods.remove(key);continue;}
            boolean persistedRefresh=this.persistedRefreshLods.remove(key);
            UUID worldId=dirty.getWorldId();
            WorldInterface world=this.getWorldInterface(worldId);
            if(world==null){this.updatingLods.remove(key);continue;}
            scheduled++;
            int x=dirty.getX(),z=dirty.getZ();
            TurboSectionService service=this.turbo;
            boolean turboEnabled=world.getConfig().getBool(TurboSectionService.ENABLED,false)&&service!=null;
            this.getLodRepository().lodExistsAsync(worldId,x,z).thenCompose(exists->{
                // A recently served prediction still needs a refresh even after its stored row is retired.
                if(!exists&&!persistedRefresh&&(!turboEnabled||!service.wasRecentlyBuilt(worldId,x,z))){
                    return CompletableFuture.<LodModel>completedFuture(null);
                }
                if(this.getWorldInterface(worldId)!=world)return CompletableFuture.completedFuture(null);
                SectionPosition position=new SectionPosition();
                position.setDetailLevel(6);position.setX(x);position.setZ(z);
                if(turboEnabled){
                    // Do not delete existing DHS rows to force a rebuild. A partial/unavailable/outdated
                    // source must never replace authoritative historical terrain or erase its only copy.
                    if(this.turbo!=service)return CompletableFuture.completedFuture(null);
                    return service.request(worldId,position).thenCompose(fresh->{
                        if(this.turbo!=service||this.getWorldInterface(worldId)!=world||!service.isCurrent(fresh))
                            return CompletableFuture.failedFuture(new java.util.concurrent.CancellationException("Turbo refresh changed"));
                        if(!exists)return CompletableFuture.completedFuture(fresh);
                        if(!fresh.isTurboFullyReal()){
                            this.debug("Retaining historical LOD at "+world.getName()+" "+x+" "+z+": incomplete real sources");
                            return CompletableFuture.completedFuture(null);
                        }
                        // The service has already committed the fully real row with its source lease.
                        // A second unguarded write here could resurrect a result invalidated after that commit.
                        return CompletableFuture.completedFuture(fresh);
                    });
                }
                // Preserve the original DHS behavior outside Turbo worlds.
                var ready=exists?this.getLodRepository().deleteLodAsync(worldId,x,z):
                        CompletableFuture.completedFuture(true);
                return ready.thenCompose(deleted->{
                    if(!deleted||this.getWorldInterface(worldId)!=world)return CompletableFuture.completedFuture(null);
                    return this.getLod(worldId,position);
                });
            }).whenComplete((fresh,error)->{
                this.updatingLods.remove(key);
                if(error!=null){
                    Throwable cause=ProtectedChunkException.unwrap(error);
                    // The existing row remains intact. A later chunk event or request may
                    // revalidate the section; do not repeatedly schedule a protected refresh.
                    if(cause instanceof ProtectedChunkException||cause instanceof TurboSectionService.OutsideWorldBorder)return;
                    // Queue saturation or a new block change is temporary; retry at the next normal refresh.
                    if(cause instanceof java.util.concurrent.RejectedExecutionException
                            ||cause instanceof java.util.concurrent.CancellationException){
                        if(turboEnabled&&this.turbo==service&&this.getWorldInterface(worldId)==world){
                            this.touchedLods.putIfAbsent(key,dirty);
                            if(persistedRefresh)this.persistedRefreshLods.add(key);
                        }
                        this.debug("LOD refresh deferred: "+cause.getClass().getSimpleName());
                    }else{
                        this.getLogger().log(Level.SEVERE,"LOD refresh failed.",cause);
                    }
                    return;
                }
                if(fresh!=null)this.pushUpdatedLod(world,fresh,turboEnabled);
            });
        }
    }

    private void pushUpdatedLod(WorldInterface world,LodModel fresh,boolean turboEnabled){
        if(!(world instanceof BukkitWorldInterface bukkit)
                ||!world.getConfig().getBool(DhsConfig.REAL_TIME_UPDATES_ENABLED,false))return;
        bukkit.forEachPlayerOnOwner(player->{
            // Revalidate immediately before sending: a block event or unload may have invalidated this value.
            if(this.getWorldInterface(fresh.getWorldId())!=world||this.touchedLods.containsKey(fresh.toString()))return;
            if(turboEnabled&&!this.isCurrentTurboLod(fresh))return;
            Configuration config=this.getPlayerConfiguration(player.getUniqueId(),world.getId());
            if(config==null||!config.getBool(DhsConfig.REAL_TIME_UPDATES_ENABLED,false))return;
            int radius=config.getInt(DhsConfig.REAL_TIME_UPDATE_RADIUS,0);
            var location=player.getLocation();
            long dx=Math.abs((long)Coordinates.sectionToChunk(fresh.getX())-Coordinates.blockToChunk(location.getBlockX()));
            long dz=Math.abs((long)Coordinates.sectionToChunk(fresh.getZ())-Coordinates.blockToChunk(location.getBlockZ()));
            if(dx>radius||dz>radius)return;
            config.increment("buffer-id"); // Per-world sent-LOD metric only.
            int buffer=this.pluginMessageHandler.nextBufferId();
            var update=new FullDataPartialUpdateMessage();
            update.setLevelKey(world.getLevelKey());update.setBufferId(buffer);update.setBeacons(fresh.getBeacons());
            byte[] data=fresh.getData();
            for(int offset=0;offset<data.length;offset+=LodHandler.CHUNK_SIZE){
                var part=new FullDataChunkMessage();
                part.setBufferId(buffer);part.setIsFirst(offset==0);
                part.setData(data,offset,Math.min(LodHandler.CHUNK_SIZE,data.length-offset));
                this.pluginMessageHandler.sendPluginMessage(player.getUniqueId(),part);
            }
            this.pluginMessageHandler.sendPluginMessage(player.getUniqueId(),update);
            this.debug("TURBO_LIVE_UPDATE level="+world.getLevelKey()+" detail="+fresh.getDetailLevel()+
                " x="+fresh.getX()+" z="+fresh.getZ()+" buffer="+buffer+" fullyReal="+fresh.isTurboFullyReal());
        });
    }

    public boolean isPreGenerating(WorldInterface world)
    {
        return this.preGenerators.containsKey(world.getId()) && this.getPreGenerator(world).isRunning();
    }

    public void preGenerate(WorldInterface world, int centerX, int centerZ, int radius, boolean force)
    {
        if (this.isPreGenerating(world)) {
            this.info("Cannot run multiple pre-generators in the same world. Stopping current task for " + world.getName() + "...");

            this.stopPreGenerator(world);
        }

        this.preGenerators.put(world.getId(), new PreGenerator(this, world, centerX, centerZ, radius, force));

        this.getScheduler().runOnSeparateThread(() -> {
            this.preGenerators.get(world.getId()).run();

            return null;
        }).exceptionally((exception) -> {
            this.getLogger().log(Level.WARNING, "Pre-generation of " + world.getName() + " failed.", exception);

            this.stopPreGenerator(world);

            return null;
        });
    }

    public @Nullable PreGenerator getPreGenerator(WorldInterface world)
    {
        return this.preGenerators.get(world.getId());
    }

    public void stopPreGenerator(WorldInterface world)
    {
        if (this.isPreGenerating(world)) {
            this.getPreGenerator(world).stop();

            this.preGenerators.remove(world.getId());
        }
    }

    public CompletableFuture<Integer> trim(WorldInterface world, int centerX, int centerZ, int radius)
    {
        return this.getLodRepository().trimLodsAsync(
            world.getId(),
            Coordinates.blockToSection(centerX - radius),
            Coordinates.blockToSection(centerZ - radius),
            Coordinates.blockToSection(centerX + radius),
            Coordinates.blockToSection(centerZ + radius)
        );
    }

    public CompletableFuture<Double> benchmark(UUID worldId, int iterations, int concurrency)
    {
        WorldInterface world = this.getWorldInterface(worldId);

        List<SectionPosition> positions = new ArrayList<>(concurrency);

        for (int i = 0; i < concurrency; i++) {
            SectionPosition position = new SectionPosition();
            position.setX(Coordinates.blockToSection(world.getSpawnX()) + i);
            position.setZ(Coordinates.blockToSection(world.getSpawnZ()));

            positions.add(position);
        }

        return CompletableFuture.allOf(
                positions.stream()
                    .map((position) -> this.generateLod(world.getId(), position, false))
                    .toArray(CompletableFuture[]::new)
            )
            .thenCompose((foo) -> {
                List<CompletableFuture<?>> chains = new ArrayList<>(positions.size());

                long ts = System.currentTimeMillis();

                for (SectionPosition position : positions) {
                    CompletableFuture<?> chain = CompletableFuture.completedFuture(null);

                    for (int i = 0; i < iterations; i++) {
                        chain = chain.thenCompose((bar) -> this.generateLod(world.getId(), position, false));
                    }

                    chains.add(chain);
                }

                return CompletableFuture.allOf(chains.toArray(CompletableFuture[]::new))
                    .thenApply((bar) -> {
                        double elapsed = (System.currentTimeMillis() - ts) / 1000d;

                        return iterations * concurrency / elapsed;
                    });
            });
    }
}
