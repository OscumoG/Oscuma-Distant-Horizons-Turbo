package oscuma.dhturbo;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import no.jckf.dhsupport.core.DhSupport;
import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.dataobject.*;
import no.jckf.dhsupport.core.handler.PluginMessageHandler;
import no.jckf.dhsupport.core.message.plugin.*;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/**
 * Runs the unmodified, SHA-512-pinned DH 3.4.0 release's codecs in both directions.
 * This is codec interoperability, not a Minecraft login/render test; testbed/test.sh covers that.
 *
 * Trackable messages require a loaded Minecraft world in their constructor. Only their allocation
 * is bypassed here; all serialization/deserialization methods execute from the original release JAR.
 */
public final class DhProtocolInteropTest
{
    private static final String CLIENT_SHA512 = "b854e1dfb760684031e42937ac972afef870f69861177d33f5987c5839de5d2db4747a6acc73815aae738bff26eade7348a0f9eef2f7a1cb769d504e1b2aab1f";
    private static final String PREFIX = "com.seibel.distanthorizons.";
    private static final String MESSAGES = "core.network.messages.";
    private static final UUID PLAYER = UUID.fromString("29f43271-54dd-4d92-a013-6060ed47f307");
    private static final int TRACKER = 0x81234567;
    private static final int BUFFER_ID = 87;
    private static final String LEVEL = "Oscuma_world";

    private final DhSupport support = new DhSupport("interop-test", "26.3");
    private final PluginMessageHandler handler = this.support.getPluginMessageHandler();
    private byte[] lastSent;

    private DhProtocolInteropTest()
    {
        Logger logger = Logger.getAnonymousLogger();
        logger.setUseParentHandlers(false);
        this.support.setLogger(logger);
        this.support.setPluginMessageSender((recipient, channel, bytes) -> {
            equal(PLAYER, recipient, "recipient");
            equal("distant_horizons:msg", channel, "channel");
            this.lastSent = bytes;
        });
    }

    public static void main(String[] args) throws Exception
    {
        if (args.length != 1) throw new IllegalArgumentException("Pass the pinned DH 3.4.0 client JAR path");
        Path jar = Path.of(args[0]).toRealPath();
        equal(CLIENT_SHA512, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512")
            .digest(Files.readAllBytes(jar))), "official release SHA-512");
        Class<?> modInfo = dh("coreapi.ModInfo");
        equal(jar, Path.of(modInfo.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath(), "loaded client JAR");
        equal(17, modInfo.getField("PROTOCOL_VERSION").get(null), "official protocol");
        equal("3.4.0", modInfo.getField("VERSION").get(null), "official version");

        DhProtocolInteropTest test = new DhProtocolInteropTest();
        test.registry();
        test.levelInit();
        test.config();
        test.requests();
        test.fullData();
        test.coarseData();
        test.errorsAndCancellation();
        System.out.println("PASS: unmodified DH 3.4.0 / protocol 17 codecs: registry, level init, config, requests, split DTO, response, partial update, beacon, cancellation and UTF-8 errors");
        System.out.println("PASS: V1/XZ LOD data decoded by the official reader; all 4096 columns preserved, no database conversion");
        System.out.println("NOTE: DH 3.4.0 intentionally converts legacy V1 generation steps to SURFACE; this test does not assert game rendering or model regeneration");
    }

    private void registry() throws Exception
    {
        String[] types = {"base.CloseReasonMessage", "base.LevelInitMessage", "base.RequestLevelInitMessage",
            "base.SessionConfigMessage", "requests.CancelMessage", "requests.ExceptionMessage",
            "fullData.FullDataSourceRequestMessage", "fullData.FullDataSourceResponseMessage",
            "fullData.FullDataPartialUpdateMessage", "fullData.FullDataSplitMessage"};
        Class<?> registryClass = dh(MESSAGES + "MessageRegistry");
        Object registry = registryClass.getField("INSTANCE").get(null);
        Method getId = registryClass.getMethod("getMessageId", Class.class);
        for (int i = 0; i < types.length; i++) equal(i + 1, getId.invoke(registry, dh(MESSAGES + types[i])), "message ID " + types[i]);
    }

    private void levelInit() throws Exception
    {
        LevelInitMessage message = new LevelInitMessage();
        message.setNamespacedKey("minecraft:overworld");
        message.setServerKey("Oscuma");
        message.setLevelKey(LEVEL);
        message.setTime(1796500000123L);
        Object decoded = decodeSent(message, 2, "base.LevelInitMessage");
        equal("minecraft:overworld", field(decoded, "dimensionResourceLocation"), "dimension key");
        equal("Oscuma", field(decoded, "serverKey"), "server key");
        equal(LEVEL, field(decoded, "levelKey"), "level key");
        equal(1796500000123L, field(decoded, "serverTime"), "server time");

        Object request = newMessage("base.RequestLevelInitMessage");
        set(request, "dimensionResourceLocation", "minecraft:the_nether");
        LevelInitRequestMessage local = receive(request, 3, LevelInitRequestMessage.class);
        equal("minecraft:the_nether", local.getWorldKey(), "level request");
    }

    private void config() throws Exception
    {
        RemotePlayerConfigMessage message = new RemotePlayerConfigMessage();
        message.setDistantGenerationEnabled(true);
        message.setRenderDistance(256);
        message.setBorderCenterX(-100);
        message.setBorderCenterZ(200);
        message.setBorderRadius(2048);
        message.setClientLodRequestConcurrencyLimit(3);
        message.setRealTimeUpdatesEnabled(true);
        message.setRealTimeUpdateRadius(64);
        message.setLoginDataSyncEnabled(false);
        message.setLoginDataSyncRadius(128);
        message.setLoginDataSyncRcLimit(2);
        message.setMaxDataTransferSpeed(0);
        Object decoded = decodeSent(message, 4, "base.SessionConfigMessage");
        Object config = field(decoded, "config");
        equal("SURFACE_THEN_CHUNKS", call(config, "getGeneratorPlan").toString(), "generation plan");
        equal(256, call(config, "getMaxGenerationRequestDistance"), "generation distance");
        equal(-100, call(config, "getGenerationCenterChunkX"), "border X");
        equal(200, call(config, "getGenerationCenterChunkZ"), "border Z");
        equal(2048, call(config, "getGenerationMaxChunkRadius"), "border radius");
        equal(3, call(config, "getGenerationRequestRateLimit"), "generation rate");
        equal(true, call(config, "isRealTimeUpdatesEnabled"), "real-time updates");
        equal(64, call(config, "getMaxUpdateDistanceRadius"), "update distance");
        equal(false, call(config, "getSynchronizeOnLoad"), "login sync");
        equal(128, call(config, "getMaxSyncOnLoadDistance"), "sync distance");
        equal(2, call(config, "getSyncOnLoginRateLimit"), "sync rate");
        equal(0, call(config, "getPlayerBandwidthLimit"), "unlimited bandwidth");
        byte[] expected = this.lastSent.clone();
        RemotePlayerConfigMessage inbound = receive(decoded, 4, RemotePlayerConfigMessage.class);
        this.handler.sendPluginMessage(PLAYER, inbound);
        bytesEqual(expected, this.lastSent, "DH config re-encoding");
        for (var plan : no.jckf.dhsupport.core.enums.GeneratorPlan.values()) {
            message.setGeneratorPlan(plan);
            Object actual = decodeSent(message, 4, "base.SessionConfigMessage");
            equal(plan.name(), call(field(actual, "config"), "getGeneratorPlan").toString(), "explicit generator plan");
            byte[] wire = this.lastSent.clone();
            RemotePlayerConfigMessage roundTrip = receive(actual, 4, RemotePlayerConfigMessage.class);
            this.handler.sendPluginMessage(PLAYER, roundTrip);
            bytesEqual(wire, this.lastSent, "generator plan round-trip " + plan);
        }
    }

    private void requests() throws Exception
    {
        for (Long timestamp : new Long[]{null, 1796500000123L}) {
            Object request = newMessage("fullData.FullDataSourceRequestMessage");
            set(request, "futureId", (long) TRACKER);
            set(request, "levelName", LEVEL);
            long position = (long) dh("core.pos.DhSectionPos").getMethod("encode", byte.class, int.class, int.class)
                .invoke(null, (byte) 6, -17, 23);
            set(request, "sectionPos", position);
            set(request, "clientTimestamp", timestamp);
            FullDataSourceRequestMessage inbound = receive(request, 7, FullDataSourceRequestMessage.class);
            equal(TRACKER, inbound.getTracker(), "request tracker");
            equal(LEVEL, inbound.getWorldName(), "request level");
            equal(6, inbound.getPosition().getDetailLevel(), "request detail level");
            equal(-17, inbound.getPosition().getX(), "request X");
            equal(23, inbound.getPosition().getZ(), "request Z");
            equal(timestamp, inbound.getTimestamp(), "request timestamp");
        }
    }

    private void fullData() throws Exception
    {
        List<List<DataPoint>> columns = new ArrayList<>(4096);
        for (int i = 0; i < 4096; i++) {
            int height = 65 + i % 128;
            columns.add(List.of(point(1, 384 - height, height, (byte) 15, (byte) (i % 16)),
                point(0, height, 0, (byte) 0, (byte) 0)));
        }
        SectionPosition pos = new SectionPosition();
        pos.setDetailLevel(6);
        pos.setX(-17);
        pos.setZ(23);
        Lod lod = new Lod(null, pos, List.of(new IdMapping("minecraft:plains", "minecraft:stone", null),
            new IdMapping("minecraft:plains", "minecraft:air", null)), columns,
            List.of(new Beacon(-100, 64, 200, 0xff44cc88)));
        Encoder dtoEncoder = new Encoder();
        lod.encode(dtoEncoder);
        byte[] originalDto = dtoEncoder.toByteArray();
        byte[] untouched = originalDto.clone();
        ByteArrayOutputStream combined = new ByteArrayOutputStream();
        // Deliberately split through DTO fields and compressed streams, as transport may do.
        for (int offset = 0; offset < originalDto.length; offset += 97) {
            FullDataChunkMessage split = new FullDataChunkMessage();
            split.setBufferId(BUFFER_ID);
            split.setIsFirst(offset == 0);
            split.setData(originalDto, offset, Math.min(97, originalDto.length - offset));
            Object decoded = decodeSent(split, 10, "fullData.FullDataSplitMessage");
            equal(BUFFER_ID, field(decoded, "bufferId"), "split buffer ID");
            equal(offset == 0, field(decoded, "isFirst"), "split first flag");
            ByteBuf chunk = (ByteBuf) field(decoded, "buffer");
            byte[] bytes = new byte[chunk.readableBytes()];
            chunk.readBytes(bytes);
            chunk.release();
            combined.write(bytes);
        }
        bytesEqual(originalDto, combined.toByteArray(), "reassembled DTO");
        bytesEqual(untouched, originalDto, "stored DTO remains unchanged");

        Class<?> dtoClass = dh("core.sql.dto.FullDataSourceV2DTO");
        Object dto = dtoClass.getMethod("CreateEmptyDataSourceForDecoding").invoke(null);
        ByteBuf input = Unpooled.wrappedBuffer(combined.toByteArray());
        try {
            dtoClass.getMethod("decode", ByteBuf.class).invoke(dto, input);
            equal(0, input.readableBytes(), "DTO byte consumption");
            equal((byte) 1, field(dto, "dataFormatVersion"), "legacy data format");
            equal((byte) 3, field(dto, "compressionModeValue"), "XZ compression mode");
            Object dataSource = call(dto, "createUnitTestDataSource");
            try {
                Object[] decodedColumns = (Object[]) field(dataSource, "dataPoints");
                equal(4096, decodedColumns.length, "column count");
                for (int i = 0; i < decodedColumns.length; i++) {
                    List<?> actual = (List<?>) decodedColumns[i];
                    equal(2, actual.size(), "runs in column " + i);
                    for (int j = 0; j < 2; j++) {
                        Encoder encoded = new Encoder();
                        columns.get(i).get(j).encode(encoded);
                        long expected = java.nio.ByteBuffer.wrap(encoded.toByteArray()).getLong();
                        equal(expected, actual.get(j), "column " + i + " run " + j);
                    }
                }
                Object surface = Enum.valueOf((Class) dh("api.enums.worldGeneration.EDhApiWorldGenerationStep"), "SURFACE");
                byte surfaceValue = ((Number) field(surface, "value")).byteValue();
                for (Object step : (List<?>) field(dataSource, "columnGenerationSteps")) {
                    equal(surfaceValue, step, "upstream legacy generation-step conversion");
                }
            } finally {
                ((AutoCloseable) dataSource).close();
            }
        } finally {
            input.release();
            ((AutoCloseable) dto).close();
        }

        Encoder beacons = new Encoder();
        beacons.writeCollection(lod.getBeacons());
        FullDataSourceResponseMessage response = new FullDataSourceResponseMessage();
        response.setTracker(TRACKER);
        response.setBufferId(BUFFER_ID);
        response.setBeacons(beacons.toByteArray());
        Object decoded = decodeSent(response, 8, "fullData.FullDataSourceResponseMessage");
        equal((long) TRACKER, field(decoded, "futureId"), "response tracker");
        checkPayload(field(decoded, "payload"));
        response.setBufferId(null);
        equal(null, field(decodeSent(response, 8, "fullData.FullDataSourceResponseMessage"), "payload"), "unchanged sync response");

        FullDataPartialUpdateMessage update = new FullDataPartialUpdateMessage();
        update.setLevelKey(LEVEL);
        update.setBufferId(BUFFER_ID);
        update.setBeacons(beacons.toByteArray());
        decoded = decodeSent(update, 9, "fullData.FullDataPartialUpdateMessage");
        equal(LEVEL, call(decoded, "getLevelName"), "partial update level");
        checkPayload(field(decoded, "payload"));
    }

    private void coarseData() throws Exception
    {
        var layer=new HybridLodBuilder.Layer("minecraft:plains","minecraft:stone",Map.of(),0,384,0,0);
        var layers=Collections.nCopies(4096,List.of(layer));
        for(int detail=7;detail<=8;detail++){
            var pos=new SectionPosition();pos.setDetailLevel(detail);pos.setX(-17);pos.setZ(23);
            var lod=new HybridLodBuilder().buildPredicted(null,pos,384,layers);
            Encoder out=new Encoder();lod.encode(out);
            byte[] bytes=out.toByteArray();
            long packed=java.nio.ByteBuffer.wrap(bytes).getLong();
            equal((long)detail,packed&255L,"coarse wire detail");
            Class<?> dtoClass=dh("core.sql.dto.FullDataSourceV2DTO");
            Object dto=dtoClass.getMethod("CreateEmptyDataSourceForDecoding").invoke(null);
            ByteBuf input=Unpooled.wrappedBuffer(bytes);
            try{
                dtoClass.getMethod("decode",ByteBuf.class).invoke(dto,input);
                equal(0,input.readableBytes(),"coarse DTO consumption");
                Object dataSource=call(dto,"createUnitTestDataSource");
                try{
                    Object[] columns=(Object[])field(dataSource,"dataPoints");
                    equal(4096,columns.length,"coarse columns");
                    for(Object column:columns)equal(1,((List<?>)column).size(),"coarse vertical coverage");
                }finally{((AutoCloseable)dataSource).close();}
            }finally{input.release();((AutoCloseable)dto).close();}
        }
    }

    private void checkPayload(Object payload) throws Exception
    {
        equal(BUFFER_ID, field(payload, "dtoBufferId"), "payload buffer ID");
        List<?> beacons = (List<?>) field(payload, "beaconBeams");
        equal(1, beacons.size(), "beacon count");
        Object beacon = beacons.getFirst();
        Object pos = field(beacon, "blockPos");
        equal(-100, field(pos, "x"), "beacon X");
        equal(64, field(pos, "y"), "beacon Y");
        equal(200, field(pos, "z"), "beacon Z");
        equal(0xff44cc88, ((java.awt.Color) field(beacon, "color")).getRGB(), "beacon color");
    }

    private void errorsAndCancellation() throws Exception
    {
        ExceptionMessage message = new ExceptionMessage();
        message.setTracker(TRACKER);
        message.setMessage("Generación ocupada: 世界 🌍");
        String[] kinds = {"RateLimitedException", "RequestOutOfRangeException", "RequestRejectedException", "SectionRequiresSplittingException"};
        for (int id = 0; id < kinds.length; id++) {
            message.setTypeId(id);
            Object decoded = decodeSent(message, 6, "requests.ExceptionMessage");
            equal((long) TRACKER, field(decoded, "futureId"), "exception tracker");
            Exception error = (Exception) field(decoded, "exception");
            equal(kinds[id], error.getClass().getSimpleName(), "exception kind");
            equal("Generación ocupada: 世界 🌍", error.getMessage(), "exception UTF-8");
        }
        Object cancellation = newMessage("requests.CancelMessage");
        set(cancellation, "futureId", (long) TRACKER);
        equal(TRACKER, receive(cancellation, 5, CancelMessage.class).getTracker(), "cancel tracker");
        CloseReasonMessage close = new CloseReasonMessage();
        close.setReason("Conexión cerrada: 世界");
        equal("Conexión cerrada: 世界", field(decodeSent(close, 1, "base.CloseReasonMessage"), "reason"), "close UTF-8");
    }

    private Object decodeSent(PluginMessage message, int id, String dhType) throws Exception
    {
        this.lastSent = null;
        this.handler.sendPluginMessage(PLAYER, message);
        if (this.lastSent == null) throw new AssertionError("No outgoing frame: " + message.getClass());
        ByteBuf input = Unpooled.wrappedBuffer(this.lastSent);
        try {
            equal((short) 17, input.readShort(), "outgoing protocol");
            equal((short) id, input.readShort(), "outgoing message ID");
            Object decoded = newMessage(dhType);
            decoded.getClass().getMethod("decode", ByteBuf.class).invoke(decoded, input);
            equal(0, input.readableBytes(), "complete codec consumption: " + dhType);
            return decoded;
        } finally {
            input.release();
        }
    }

    private <T extends PluginMessage> T receive(Object clientMessage, int id, Class<T> type) throws Exception
    {
        AtomicReference<T> received = new AtomicReference<>();
        this.handler.getEventBus().registerHandler(type, received::set);
        ByteBuf output = Unpooled.buffer();
        try {
            output.writeShort(17).writeShort(id);
            clientMessage.getClass().getMethod("encode", ByteBuf.class).invoke(clientMessage, output);
            byte[] bytes = new byte[output.readableBytes()];
            output.readBytes(bytes);
            this.handler.onPluginMessageReceived(this.handler.pluginChannel, PLAYER, bytes);
        } finally {
            output.release();
        }
        T message = received.get();
        if (message == null) throw new AssertionError("Client frame not dispatched: " + clientMessage.getClass());
        equal(PLAYER, message.getSender(), "sender");
        return message;
    }

    private static DataPoint point(int id, int height, int y, byte sky, byte light)
    {
        DataPoint point = new DataPoint();
        point.setMappingId(id);
        point.setHeight(height);
        point.setStartY(y);
        point.setSkyLight(sky);
        point.setBlockLight(light);
        return point;
    }

    private static Class<?> dh(String name) throws ClassNotFoundException { return Class.forName(PREFIX + name); }

    private static Object newMessage(String name) throws Exception
    {
        Class<?> type = dh(MESSAGES + name);
        if (!dh(MESSAGES + "AbstractTrackableMessage").isAssignableFrom(type)) return type.getConstructor().newInstance();
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        return unsafeClass.getMethod("allocateInstance", Class.class).invoke(singleton.get(null), type);
    }

    private static Field findField(Object target, String name) throws Exception
    {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object field(Object target, String name) throws Exception { return findField(target, name).get(target); }
    private static void set(Object target, String name, Object value) throws Exception { findField(target, name).set(target, value); }
    private static Object call(Object target, String name) throws Exception { return target.getClass().getMethod(name).invoke(target); }
    private static void equal(Object expected, Object actual, String description)
    {
        if (!Objects.equals(expected, actual)) throw new AssertionError(description + ": expected " + expected + ", got " + actual);
    }
    private static void bytesEqual(byte[] expected, byte[] actual, String description)
    {
        if (!Arrays.equals(expected, actual)) throw new AssertionError(description);
    }
}
