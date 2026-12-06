package no.jckf.dhsupport.core.handler;

import junit.framework.TestCase;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.configuration.Configuration;
import no.jckf.dhsupport.core.configuration.DhsConfig;
import no.jckf.dhsupport.core.database.models.LodModel;
import no.jckf.dhsupport.core.dataobject.SectionPosition;
import no.jckf.dhsupport.core.message.plugin.FullDataSourceRequestMessage;
import no.jckf.dhsupport.core.world.FakeWorldInterface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/** DH has one split-payload receiver for the connection, including every dimension. */
public class BufferIdAllocationTest extends TestCase
{
    public void testConcurrentDownloadsAcrossConfigReplacementAndDimensions() throws Exception
    {
        PendingSupport support = new PendingSupport();
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        support.setLogger(logger);
        support.getConfig().set(DhsConfig.LEVEL_KEY_PREFIX, "Oscuma_");
        support.getConfig().set(DhsConfig.DISTANT_GENERATION_ENABLED, true);
        support.getConfig().set(DhsConfig.BUILDER_TYPE, "FullBuilder");
        FakeWorldInterface overworld = new FakeWorldInterface("world", support.getConfig());
        FakeWorldInterface nether = new FakeWorldInterface("world_nether", support.getConfig());
        support.setWorldInterface(overworld.getId(), overworld);
        support.setWorldInterface(nether.getId(), nether);
        UUID player = UUID.randomUUID();
        Configuration oldOverworldConfig = playerConfig();
        Configuration newOverworldConfig = playerConfig();
        Configuration newNetherConfig = playerConfig();
        support.setPlayerConfiguration(player, Map.of(overworld.getId(), oldOverworldConfig,
            nether.getId(), playerConfig()));
        ConcurrentLinkedQueue<byte[]> sent = new ConcurrentLinkedQueue<>();
        support.setPluginMessageSender((recipient, channel, bytes) -> {
            assertEquals(player, recipient);
            sent.add(bytes);
        });
        PluginMessageHandler handler = support.getPluginMessageHandler();
        new LodHandler(support, handler).register();

        // Keep a request alive while a SessionConfig update replaces its Configuration.
        dispatch(handler, player, overworld, 1001, 8);
        support.setPlayerConfiguration(player, Map.of(overworld.getId(), newOverworldConfig,
            nether.getId(), newNetherConfig));
        dispatch(handler, player, overworld, 1002, 9);
        dispatch(handler, player, nether, 1003, 10);
        assertEquals(3, support.pending.size());
        assertTrue(sent.isEmpty());

        Map<Integer, byte[]> expected = new HashMap<>();
        CountDownLatch start = new CountDownLatch(1);
        List<CompletableFuture<Void>> completions = new ArrayList<>();
        try (var workers = Executors.newFixedThreadPool(3)) {
            for (int tracker = 1001; tracker <= 1003; tracker++) {
                byte[] data = new byte[LodHandler.CHUNK_SIZE * 2 + 7];
                Arrays.fill(data, (byte) tracker);
                expected.put(tracker, data);
                int x = tracker - 993;
                UUID worldId = tracker == 1003 ? nether.getId() : overworld.getId();
                CompletableFuture<LodModel> pending = support.pending.get(worldId + ":" + x);
                assertNotNull(pending);
                completions.add(CompletableFuture.runAsync(() -> {
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    }
                    pending.complete(LodModel.create().setWorldId(worldId).setX(x).setZ(0)
                        .setData(data).setBeacons(new byte[4]).setTimestamp(123).setVersion(3));
                }, workers));
            }
            start.countDown();
            CompletableFuture.allOf(completions.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
        }

        // Reassemble the real outgoing wire frames using the client's shared ID namespace.
        Map<Integer, ByteArrayOutputStream> buffers = new HashMap<>();
        Map<Integer, Integer> responseIds = new HashMap<>();
        for (byte[] bytes : sent) {
            ByteBuffer wire = ByteBuffer.wrap(bytes);
            assertEquals(17, wire.getShort());
            short type = wire.getShort();
            if (type == 10) {
                int id = wire.getInt();
                byte[] part = new byte[wire.getInt()];
                wire.get(part);
                boolean first = wire.get() != 0;
                assertEquals("A new payload must never overwrite another dimension/config's buffer",
                    !buffers.containsKey(id), first);
                buffers.computeIfAbsent(id, ignored -> new ByteArrayOutputStream()).write(part);
            } else {
                assertEquals("Every request must receive data, not an error", 8, type);
                int tracker = wire.getInt();
                assertEquals(1, wire.get());
                int id = wire.getInt();
                assertNull(responseIds.put(tracker, id));
                assertEquals(0, wire.getInt()); // Empty beacon collection.
            }
            assertFalse(wire.hasRemaining());
        }
        assertEquals(expected.keySet(), responseIds.keySet());
        assertEquals(3, new HashSet<>(responseIds.values()).size());
        assertEquals(3, buffers.size());
        expected.forEach((tracker, data) ->
            assertTrue(Arrays.equals(data, buffers.get(responseIds.get(tracker)).toByteArray())));
        for (Configuration config : List.of(oldOverworldConfig, newOverworldConfig, newNetherConfig)) {
            assertEquals("The per-world sent-LOD metric is retained", 1, (int) config.getInt("buffer-id", 0));
            assertEquals(0, (int) config.getInt("active-requests", 0));
        }
    }

    private static Configuration playerConfig()
    {
        Configuration config = new Configuration();
        config.set(DhsConfig.DISTANT_GENERATION_ENABLED, true);
        config.set(DhsConfig.CLIENT_LOD_REQUEST_CONCURRENCY_LIMIT, 4);
        return config;
    }

    private static void dispatch(PluginMessageHandler handler, UUID player, FakeWorldInterface world,
                                 int tracker, int x)
    {
        FullDataSourceRequestMessage request = new FullDataSourceRequestMessage();
        request.setSender(player);
        request.setTracker(tracker);
        request.setWorldName(world.getLevelKey());
        SectionPosition position = new SectionPosition();
        position.setDetailLevel(6);
        position.setX(x);
        position.setZ(0);
        request.setPosition(position);
        handler.getEventBus().dispatch(request);
    }

    private static final class PendingSupport extends DhSupport
    {
        private final Map<String, CompletableFuture<LodModel>> pending = new ConcurrentHashMap<>();

        private PendingSupport()
        {
            super("test", "26.3");
        }

        @Override
        public CompletableFuture<LodModel> getLod(UUID worldId, SectionPosition position)
        {
            CompletableFuture<LodModel> result = new CompletableFuture<>();
            assertNull(this.pending.put(worldId + ":" + position.getX(), result));
            return result;
        }
    }
}
