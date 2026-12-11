package nodomain.freeyourgadget.gadgetbridge.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

public class WatchFileOfferTest {
    private static final String SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @Test
    public void readsAnOffer() throws Exception {
        final WatchFileOffer.Offer offer = WatchFileOffer.parse(
                "{\"file\": \"face-1.hwt\", \"sha256\": \"" + SHA.toUpperCase() + "\", \"note\": \"ignored\"}");
        assertEquals("face-1.hwt", offer.file);
        assertEquals(SHA, offer.sha256);
    }

    @Test
    public void refusesAPathAsFileName() {
        for (final String file : new String[]{"../x.hwt", "a/b.hwt", "", ".hidden", "https://example.org/x.hwt"}) {
            assertThrows(file, IllegalArgumentException.class,
                    () -> WatchFileOffer.parse("{\"file\": \"" + file + "\", \"sha256\": \"" + SHA + "\"}"));
        }
    }

    @Test
    public void refusesAMalformedHash() {
        assertThrows(IllegalArgumentException.class,
                () -> WatchFileOffer.parse("{\"file\": \"x.hwt\", \"sha256\": \"abc\"}"));
        assertThrows(org.json.JSONException.class, () -> WatchFileOffer.parse("{\"file\": \"x.hwt\"}"));
    }

    @Test
    public void hexIsLowerCaseAndPadded() {
        assertEquals("000fff", WatchFileOffer.hex(new byte[]{0, 0x0f, (byte) 0xff}));
    }
}
