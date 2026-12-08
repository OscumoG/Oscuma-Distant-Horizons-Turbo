package oscuma.dhturbo;

import no.jckf.dhsupport.core.bytestream.Decoder;
import no.jckf.dhsupport.core.bytestream.Encoder;
import no.jckf.dhsupport.core.configuration.Configuration;
import no.jckf.dhsupport.core.configuration.DhsConfig;
import no.jckf.dhsupport.core.message.plugin.RemotePlayerConfigMessage;

/** Protect the v0.2.7 block-to-chunk wire conversion while rebuilding from source. */
public final class RemoteWorldBorderTest {
    public static void main(String[] args) {
        var config = config();
        config.set(DhsConfig.BORDER_CENTER_X, -17);
        config.set(DhsConfig.BORDER_CENTER_Z, 31);
        config.set(DhsConfig.BORDER_RADIUS, 1_000_001);
        var message = new RemotePlayerConfigMessage();
        message.fromConfiguration(config);
        require(message.getBorderCenterX() == -2, "negative center must floor toward negative infinity");
        require(message.getBorderCenterZ() == 1, "positive center is converted from blocks to chunks");
        require(message.getBorderRadius() == 62_501, "radius rounds up without truncating the boundary");
        var encoded = new Encoder(128);
        message.encode(encoded);
        var decoded = new RemotePlayerConfigMessage();
        decoded.decode(new Decoder(encoded.toByteArray()));
        require(decoded.getBorderCenterX() == -2 && decoded.getBorderCenterZ() == 1
            && decoded.getBorderRadius() == 62_501, "wire round trip must not convert a second time");
        config.unset(DhsConfig.BORDER_CENTER_X);
        message.fromConfiguration(config);
        require(message.getBorderRadius() == 0, "incomplete border is disabled instead of restricting all requests");
        config.set(DhsConfig.BORDER_CENTER_X, 0);
        config.set(DhsConfig.BORDER_RADIUS, -1);
        message.fromConfiguration(config);
        require(message.getBorderRadius() == 0, "negative radius is never transmitted");
        System.out.println("PASS: block/chunk worldborder conversion, negative coordinates, missing border, protocol round trip");
    }

    private static Configuration config() {
        var result = new Configuration();
        result.set(DhsConfig.DISTANT_GENERATION_ENABLED, true);
        result.set(DhsConfig.RENDER_DISTANCE, 1024);
        result.set(DhsConfig.CLIENT_LOD_REQUEST_CONCURRENCY_LIMIT, 32);
        result.set(DhsConfig.REAL_TIME_UPDATES_ENABLED, true);
        result.set(DhsConfig.REAL_TIME_UPDATE_RADIUS, 32);
        result.set(DhsConfig.LOGIN_DATA_SYNC_ENABLED, true);
        result.set(DhsConfig.LOGIN_DATA_SYNC_RADIUS, 128);
        result.set(DhsConfig.LOGIN_DATA_SYNC_RC_LIMIT, 24);
        result.set(DhsConfig.MAX_DATA_TRANSFER_SPEED, 0);
        return result;
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
