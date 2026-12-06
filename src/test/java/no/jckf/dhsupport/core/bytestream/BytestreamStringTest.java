package no.jckf.dhsupport.core.bytestream;

import junit.framework.TestCase;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** DH INetworkObject uses a UTF-8 byte count, not a Java UTF-16 character count. */
public class BytestreamStringTest extends TestCase
{
    public void testUtf8ShortStringMatchesDhWireFormat()
    {
        String value = "Generación: 世界 🌍";
        byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
        Encoder encoder = new Encoder();
        encoder.writeShortString(value);
        encoder.writeInt(0x12345678);
        byte[] actual = encoder.toByteArray();
        assertEquals(utf8.length, Short.toUnsignedInt(ByteBuffer.wrap(actual).getShort()));
        assertTrue(Arrays.equals(utf8, Arrays.copyOfRange(actual, 2, 2 + utf8.length)));
        Decoder decoder = new Decoder(actual);
        assertEquals(value, decoder.readShortString());
        assertEquals(0x12345678, decoder.readInt());
    }

    public void testUnsignedShortLength()
    {
        String value = "a".repeat(65535);
        Encoder encoder = new Encoder();
        encoder.writeShortString(value);
        assertEquals(value, new Decoder(encoder.toByteArray()).readShortString());
    }

    public void testRejectsOversizedUtf8BeforeWriting()
    {
        Encoder encoder = new Encoder();
        try {
            encoder.writeShortString("界".repeat(21846));
            fail("Oversized UTF-8 string accepted");
        } catch (IllegalArgumentException expected) {
            assertEquals(0, encoder.toByteArray().length);
        }
    }

    public void testIntLengthCountsUtf8Bytes()
    {
        String value = "Árbol 世界";
        Encoder encoder = new Encoder();
        encoder.writeString(value);
        assertEquals(value.getBytes(StandardCharsets.UTF_8).length,
            ByteBuffer.wrap(encoder.toByteArray()).getInt());
        assertEquals(value, new Decoder(encoder.toByteArray()).readString());
    }
}
