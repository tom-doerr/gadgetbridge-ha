package nodomain.freeyourgadget.gadgetbridge.util;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public class VoiceNoteTest {
    @Test
    public void wavHeaderDescribes16kMono16Bit() {
        final byte[] pcm = new byte[3200];
        final ByteBuffer b = ByteBuffer.wrap(VoiceNote.wav(pcm, 16000)).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(44 + 3200, b.capacity());
        assertEquals("RIFF", new String(b.array(), 0, 4, StandardCharsets.US_ASCII));
        assertEquals(36 + 3200, b.getInt(4));
        assertEquals(1, b.getShort(22));      // mono
        assertEquals(16000, b.getInt(24));    // rate
        assertEquals(32000, b.getInt(28));    // bytes per second
        assertEquals(16, b.getShort(34));     // bits
        assertEquals(3200, b.getInt(40));     // data size
    }

    @Test
    public void silenceIsZeroAndFullScaleSquareIsOne() {
        assertEquals(0.0, VoiceNote.rms(new byte[100]), 0);
        final ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort(Short.MIN_VALUE).putShort(Short.MIN_VALUE).putShort(Short.MIN_VALUE).putShort(Short.MIN_VALUE);
        assertEquals(1.0, VoiceNote.rms(b.array()), 1e-9);
    }
}
