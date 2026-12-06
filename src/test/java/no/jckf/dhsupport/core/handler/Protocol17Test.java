package no.jckf.dhsupport.core.handler;

import junit.framework.TestCase;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.message.plugin.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

/** Fixed wire fixtures from the DH 3.4.0 core codecs, independent of our Encoder. */
public class Protocol17Test extends TestCase
{
    private final UUID player = UUID.fromString("29f43271-54dd-4d92-a013-6060ed47f307");
    private PluginMessageHandler handler;
    private DhSupport support;
    private byte[] sent;

    @Override
    protected void setUp()
    {
        this.support = new DhSupport("test", "26.3");
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        support.setLogger(logger);
        support.setPluginMessageSender((recipient, channel, bytes) -> {
            assertEquals(this.player, recipient);
            assertEquals("distant_horizons:msg", channel);
            this.sent = bytes;
        });
        this.handler = support.getPluginMessageHandler();
    }

    public void testGenerationAndSyncRequestsKeepTrackerAndSignedPosition() throws Exception
    {
        for (Long timestamp : new Long[]{null, 1796500000123L}) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeShort(17);
            out.writeShort(7);
            out.writeInt(0x81234567);
            writeString(out, "Oscuma_world_nether");
            long position = (6L | ((-17L & 0xfffffffL) << 8) | ((23L & 0xfffffffL) << 36));
            out.writeLong(position);
            out.writeBoolean(timestamp != null);
            if (timestamp != null) out.writeLong(timestamp);

            FullDataSourceRequestMessage request = (FullDataSourceRequestMessage)
                this.handler.readPluginMessage(this.player, bytes.toByteArray());
            assertNotNull(request);
            assertEquals(0x81234567, request.getTracker());
            assertEquals("Oscuma_world_nether", request.getWorldName());
            assertEquals(6, request.getPosition().getDetailLevel());
            assertEquals(-17, request.getPosition().getX());
            assertEquals(23, request.getPosition().getZ());
            assertEquals(timestamp, request.getTimestamp());

            FullDataSourceResponseMessage response = new FullDataSourceResponseMessage();
            response.isResponseTo(request);
            this.handler.sendPluginMessage(this.player, response);
            assertTrue(Arrays.equals(ByteBuffer.allocate(9).putShort((short) 17).putShort((short) 8)
                .putInt(0x81234567).put((byte) 0).array(), this.sent));
        }
    }

    public void testSessionConfigFixedFieldOrder()
    {
        byte[] fixture = ByteBuffer.allocate(43)
            .putShort((short) 17).putShort((short) 4)
            .put((byte) 0).putInt(256).putInt(-100).putInt(200).putInt(2048).putInt(3)
            .put((byte) 1).putInt(64).put((byte) 0).putInt(128).putInt(2).putInt(0).array();
        RemotePlayerConfigMessage config = (RemotePlayerConfigMessage)
            this.handler.readPluginMessage(this.player, fixture);
        assertNotNull(config);
        assertTrue(config.getDistantGenerationEnabled());
        assertEquals(256, config.getRenderDistance());
        assertEquals(-100, config.getBorderCenterX());
        assertEquals(200, config.getBorderCenterZ());
        assertEquals(2048, config.getBorderRadius());
        assertEquals(3, config.getClientLodRequestConcurrencyLimit());
        assertTrue(config.isRealTimeUpdatesEnabled());
        assertEquals(64, config.getRealTimeUpdateRadius());
        assertFalse(config.getLoginDataSyncEnabled());
        assertEquals(128, config.getLoginDataSyncRadius());
        assertEquals(2, config.getLoginDataSyncRcLimit());
        assertEquals(0, config.getMaxDataTransferSpeed());
        this.handler.sendPluginMessage(this.player, config);
        assertTrue(Arrays.equals(fixture, this.sent));
    }

    public void testCancelTrackerUsesFourBytes()
    {
        byte[] fixture = ByteBuffer.allocate(8).putShort((short) 17).putShort((short) 5)
            .putInt(Integer.MIN_VALUE).array();
        CancelMessage cancel = (CancelMessage) this.handler.readPluginMessage(this.player, fixture);
        assertEquals(Integer.MIN_VALUE, cancel.getTracker());
        this.handler.sendPluginMessage(this.player, cancel);
        assertTrue(Arrays.equals(fixture, this.sent));
    }

    public void testLargerSectionsRequestClientSplitting() throws Exception
    {
        // Splitting is now conditional on the target world's Turbo settings.
        this.support.getConfig().set(no.jckf.dhsupport.core.configuration.DhsConfig.LEVEL_KEY_PREFIX, "Oscuma_");
        var world=new no.jckf.dhsupport.core.world.FakeWorldInterface("world",this.support.getConfig());
        this.support.setWorldInterface(world.getId(),world);
        new LodHandler(this.support, this.handler).register();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeShort(17);
        out.writeShort(7);
        out.writeInt(123);
        writeString(out, "Oscuma_world");
        out.writeLong(7L);
        out.writeBoolean(false);
        this.handler.onPluginMessageReceived(this.handler.pluginChannel, this.player, bytes.toByteArray());
        ByteBuffer response = ByteBuffer.wrap(this.sent);
        assertEquals(17, response.getShort());
        assertEquals(6, response.getShort());
        assertEquals(123, response.getInt());
        assertEquals(ExceptionMessage.TYPE_SECTION_REQUIRES_SPLITTING, response.getInt());
    }

    public void testProtectedChunkRefusalIsNotAnInternalErrorOrRateLimit()
    {
        var refusal=new oscuma.dhturbo.ProtectedChunkException("OUTDATED");
        Throwable wrapped=new java.util.concurrent.CompletionException(new java.util.concurrent.ExecutionException(refusal));
        assertSame(refusal,oscuma.dhturbo.ProtectedChunkException.unwrap(wrapped));
        assertEquals(ExceptionMessage.TYPE_REQUEST_REJECTED,LodHandler.failureType(wrapped));
        assertTrue(LodHandler.expectedFailure(wrapped));
        assertEquals(0,refusal.getStackTrace().length);
        Throwable cancellation=new java.util.concurrent.CompletionException(new java.util.concurrent.ExecutionException(
            new java.util.concurrent.CancellationException("Chunk unloaded before snapshot")));
        assertEquals(ExceptionMessage.TYPE_RATE_LIMITED,LodHandler.failureType(cancellation));
        assertTrue(LodHandler.expectedFailure(cancellation));
        assertFalse(LodHandler.expectedFailure(new IllegalStateException("Unexpected corruption")));
        assertEquals(ExceptionMessage.TYPE_SECTION_REQUIRES_SPLITTING,LodHandler.failureType(
            new oscuma.dhturbo.TurboSectionService.SplitRequired("Child sections required")));
    }

    public void testUnsupportedVersionClosesUntilReconnect()
    {
        byte[] oldFrame = ByteBuffer.allocate(4).putShort((short) 16).putShort((short) 3).array();
        try {
            this.handler.onPluginMessageReceived(this.handler.pluginChannel, this.player, oldFrame);
            fail("Protocol 16 must not be mistaken for protocol 17");
        } catch (ConnectionClosedException expected) {
            assertTrue(expected.getMessage().contains("outdated"));
        }
        assertEquals(17, ByteBuffer.wrap(this.sent).getShort());
        assertEquals(1, ByteBuffer.wrap(this.sent).getShort(2));
        AtomicInteger requests = new AtomicInteger();
        this.handler.getEventBus().registerHandler(CancelMessage.class, ignored -> requests.incrementAndGet());
        byte[] validFrame = ByteBuffer.allocate(8).putShort((short) 17).putShort((short) 5).putInt(9).array();
        this.handler.onPluginMessageReceived(this.handler.pluginChannel, this.player, validFrame);
        assertEquals(0, requests.get());
        this.handler.onPlayerDisconnect(this.player);
        this.handler.onPluginMessageReceived(this.handler.pluginChannel, this.player, validFrame);
        assertEquals(1, requests.get());
    }

    private static void writeString(DataOutputStream out, String value) throws Exception
    {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeShort(bytes.length);
        out.write(bytes);
    }
}
