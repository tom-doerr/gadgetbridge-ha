package nodomain.freeyourgadget.gadgetbridge.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.util.LogUploadBuffer.Line;

/** The parts of the debug log upload that decide what leaves the phone and what survives an outage. */
public class PostgresLogUploaderTest {
    private static final String PKG = "nodomain.freeyourgadget.gadgetbridge.";
    private static final int TRACE = 5000;
    private static final int DEBUG = PostgresLogUploader.DEBUG_INT;
    private static final int INFO = PostgresLogUploader.INFO_INT;
    private static final int ERROR = PostgresLogUploader.ERROR_INT;

    private static Line line(final long seq) {
        return new Line(seq, 1000 + seq, "INFO", "logger", "thread", "message " + seq);
    }

    @Test
    public void offCapturesNothing() {
        assertFalse(PostgresLogUploader.shouldCapture(PostgresLogUploader.MODE_OFF, ERROR, PKG + "service.btbr.BtBRQueue"));
        assertFalse(PostgresLogUploader.shouldCapture(null, ERROR, PKG + "service.btbr.BtBRQueue"));
    }

    @Test
    public void theUploadIsOffWheneverTheSampleUploadIsOff() {
        assertEquals(PostgresLogUploader.MODE_OFF, PostgresLogUploader.normalizeMode(false, PostgresLogUploader.MODE_ALL));
        assertEquals(PostgresLogUploader.MODE_CONNECTION, PostgresLogUploader.normalizeMode(true, null));
        assertEquals(PostgresLogUploader.MODE_CONNECTION, PostgresLogUploader.normalizeMode(true, "typo"));
        assertEquals(PostgresLogUploader.MODE_ALL, PostgresLogUploader.normalizeMode(true, PostgresLogUploader.MODE_ALL));
        assertEquals(PostgresLogUploader.MODE_OFF, PostgresLogUploader.normalizeMode(true, PostgresLogUploader.MODE_OFF));
    }

    @Test
    public void connectionModeTakesInfoEverywhereButDebugOnlyFromPairingAndScanning() {
        final String mode = PostgresLogUploader.MODE_CONNECTION;
        assertTrue(PostgresLogUploader.shouldCapture(mode, INFO, PKG + "service.btbr.BtBRQueue"));
        assertTrue(PostgresLogUploader.shouldCapture(mode, ERROR, PKG + "service.devices.huawei.HuaweiSupportProvider"));
        assertTrue(PostgresLogUploader.shouldCapture(mode, DEBUG, PKG + "activities.discovery.DiscoveryActivityV2"));
        assertTrue(PostgresLogUploader.shouldCapture(mode, DEBUG, PKG + "util.BondingUtil"));
        assertTrue(PostgresLogUploader.shouldCapture(mode, DEBUG, PKG + "externalevents.BluetoothConnectReceiver"));
        // the packet dumps of every exchange with the watch are DEBUG lines of the queue
        assertFalse(PostgresLogUploader.shouldCapture(mode, DEBUG, PKG + "service.btbr.BtBRQueue"));
        assertFalse(PostgresLogUploader.shouldCapture(mode, DEBUG, PKG + "externalevents.NotificationListener"));
    }

    @Test
    public void allModeTakesDebugEverywhereButNeverTrace() {
        final String mode = PostgresLogUploader.MODE_ALL;
        assertTrue(PostgresLogUploader.shouldCapture(mode, DEBUG, PKG + "service.btbr.BtBRQueue"));
        assertFalse(PostgresLogUploader.shouldCapture(mode, TRACE, PKG + "service.btbr.BtBRQueue"));
    }

    @Test
    public void theUploaderNeverCapturesItsOwnLines() {
        // else a failing upload would log, schedule an upload, fail, log, ...
        assertEquals(PostgresLogUploader.class.getName(), PostgresLogUploader.OWN_LOGGER);
        for (final String mode : new String[]{PostgresLogUploader.MODE_CONNECTION, PostgresLogUploader.MODE_ALL}) {
            assertFalse(PostgresLogUploader.shouldCapture(mode, ERROR, PostgresLogUploader.OWN_LOGGER));
            assertFalse(PostgresLogUploader.shouldCapture(mode, ERROR, PostgresLogUploader.OWN_LOGGER + "$Capture"));
        }
        assertTrue("the sample uploader's lines are wanted",
                PostgresLogUploader.shouldCapture(PostgresLogUploader.MODE_CONNECTION, ERROR, PKG + "util.PostgresUploader"));
    }

    @Test
    public void aMessageIsCutAndLosesItsNulBytes() {
        assertEquals("", PostgresLogUploader.clean(null));
        assertEquals("ab", PostgresLogUploader.clean("a\u0000b"));
        final StringBuilder big = new StringBuilder();
        for (int i = 0; i < PostgresLogUploader.MAX_MESSAGE_CHARS + 10; i++) {
            big.append('x');
        }
        final String cut = PostgresLogUploader.clean(big.toString());
        assertTrue(cut.startsWith("xxx"));
        assertTrue(cut.endsWith(" [cut, " + (PostgresLogUploader.MAX_MESSAGE_CHARS + 10) + " chars]"));
        assertTrue(cut.length() < PostgresLogUploader.MAX_MESSAGE_CHARS + 40);
    }

    @Test
    public void aFullBufferDropsTheOldestAndCountsThem() {
        final LogUploadBuffer buffer = new LogUploadBuffer(3);
        for (long seq = 1; seq <= 5; seq++) {
            buffer.add(line(seq));
        }
        assertEquals(3, buffer.size());
        assertEquals(3, buffer.peek(10).get(0).seq);
        assertEquals(2, buffer.takeDropped());
        assertEquals("counted once", 0, buffer.takeDropped());
    }

    @Test
    public void linesStayBufferedUntilTheirUploadIsConfirmed() {
        final LogUploadBuffer buffer = new LogUploadBuffer(10);
        for (long seq = 1; seq <= 5; seq++) {
            buffer.add(line(seq));
        }
        final List<Line> batch = buffer.peek(2);
        assertEquals(2, batch.size());
        assertEquals("a failed upload loses nothing", 5, buffer.size());
        buffer.removeThrough(batch.get(1).seq);
        assertEquals(3, buffer.size());
        assertEquals(3, buffer.peek(1).get(0).seq);
    }

    @Test
    public void confirmingABatchNeverRemovesLinesThatCameLater() {
        final LogUploadBuffer buffer = new LogUploadBuffer(3);
        buffer.add(line(1));
        buffer.add(line(2));
        final List<Line> batch = buffer.peek(2);
        buffer.add(line(3));
        buffer.add(line(4)); // drops line 1 while its upload is in flight
        buffer.removeThrough(batch.get(1).seq);
        assertEquals(2, buffer.size());
        assertEquals(3, buffer.peek(1).get(0).seq);
        assertFalse(buffer.isEmpty());
    }

    @Test
    public void aLineLoggedManyTimesInARowIsKeptOnceAndCounted() {
        final LogUploadBuffer.RepeatCounter repeats = new LogUploadBuffer.RepeatCounter();
        assertEquals("the first line is kept", 0, repeats.offer("a"));
        assertEquals(-1, repeats.offer("a"));
        assertEquals(-1, repeats.offer("a"));
        assertEquals("the next different line reports the two dropped copies", 2, repeats.offer("b"));
        assertEquals("a line seen once reports nothing", 0, repeats.offer("a"));
        assertEquals("only repeats in a row count: this a is kept again", 0, repeats.offer("c"));
    }

    @Test
    public void theRetryDelayGrowsToItsCap() {
        long delay = PostgresLogUploader.FLUSH_DELAY_MS;
        delay = PostgresLogUploader.nextRetryDelay(delay);
        assertEquals(30_000, delay);
        for (int i = 0; i < 20; i++) {
            delay = PostgresLogUploader.nextRetryDelay(delay);
        }
        assertEquals(PostgresLogUploader.MAX_RETRY_DELAY_MS, delay);
    }

    @Test
    public void roleNamesAreQuotedForTheGrant() {
        assertEquals("\"reader_role\"", PostgresLogUploader.grantee("reader_role"));
        assertEquals("\"odd\"\"name\"", PostgresLogUploader.grantee("odd\"name"));
        assertEquals("PUBLIC", PostgresLogUploader.grantee("PUBLIC"));
        assertEquals("gadgetbridge_samples_log", PostgresLogUploader.logTable("gadgetbridge_samples"));
    }
}
