/*  Copyright (C) 2026 Tom Doerr

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.util;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import androidx.core.content.ContextCompat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.AppenderBase;
import nodomain.freeyourgadget.gadgetbridge.BuildConfig;
import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.util.LogUploadBuffer.Line;

/**
 * Remote debugging: sends the app's own log lines, the phone's Bluetooth pairing and link events and a
 * snapshot of the phone's state ({@link PhoneStateReport}) to the table {@code <samples table>_log} of the
 * PostgreSQL database that {@link PostgresUploader} writes to. Unlike the sample upload it needs no
 * connected watch, so a watch that will not pair or connect can be diagnosed from the database alone.
 * <p>
 * Lines wait in a bounded buffer and are sent about {@link #FLUSH_DELAY_MS} after the first one. While the
 * database is unreachable they stay buffered and the upload retries with a growing delay.
 */
public final class PostgresLogUploader {
    private static final Logger LOG = LoggerFactory.getLogger(PostgresLogUploader.class);

    public static final String MODE_OFF = "off";
    /** Everything at INFO and above, plus DEBUG from the loggers that describe scanning and pairing. */
    public static final String MODE_CONNECTION = "connection";
    /** Everything at DEBUG and above, including the raw packets exchanged with the watch. */
    public static final String MODE_ALL = "all";

    static final int DEBUG_INT = 10000; // ch.qos.logback.classic.Level.DEBUG_INT
    static final int INFO_INT = 20000;
    static final int ERROR_INT = 40000;

    private static final String PACKAGE = "nodomain.freeyourgadget.gadgetbridge.";
    static final String OWN_LOGGER = PACKAGE + "util.PostgresLogUploader";
    private static final String CRASH_LOGGER = PACKAGE + "GBExceptionHandler";
    private static final String UPLOAD_THREAD = "pg-log-upload";
    private static final long CRASH_FLUSH_WAIT_MS = 4_000;
    static final String[] CONNECTION_LOGGERS = {
            PACKAGE + "activities.discovery.",
            PACKAGE + "util.BondingUtil",
            PACKAGE + "externalevents.Bluetooth",
            PACKAGE + "service.DeviceCommunicationService",
    };

    static final int MAX_BUFFERED_LINES = 20000;
    static final int MAX_MESSAGE_CHARS = 8000;
    private static final int BATCH_SIZE = 500;
    private static final int MAX_BATCHES_PER_FLUSH = 40;
    static final long FLUSH_DELAY_MS = 15_000;
    static final long MAX_RETRY_DELAY_MS = 15 * 60_000;
    private static final long MODE_REFRESH_MS = 5_000;
    private static final long SNAPSHOT_MIN_INTERVAL_MS = 60_000;
    private static final long SNAPSHOT_ON_ERROR_INTERVAL_MS = 10 * 60_000;
    private static final long RETENTION_CHECK_INTERVAL_MS = 24 * 60 * 60_000L;
    private static final int RETENTION_DAYS = 30;
    private static final long UPDATE_CHECK_INTERVAL_MS = 10 * 60_000;

    private static final long SESSION_MS = System.currentTimeMillis(); // one per app process
    private static final AtomicLong SEQ = new AtomicLong();
    private static final LogUploadBuffer BUFFER = new LogUploadBuffer(MAX_BUFFERED_LINES);
    private static final LogUploadBuffer.RepeatCounter REPEATS = new LogUploadBuffer.RepeatCounter();
    private static final ScheduledExecutorService EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        final Thread thread = new Thread(r, UPLOAD_THREAD);
        thread.setDaemon(true);
        return thread;
    });
    private static final AtomicBoolean FLUSH_SCHEDULED = new AtomicBoolean(false);
    private static final AtomicBoolean SNAPSHOT_WANTED = new AtomicBoolean(true); // one per app start
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);

    private static volatile String mode = MODE_OFF;
    private static volatile long modeReadAt = 0;
    private static volatile long retryDelayMs = FLUSH_DELAY_MS;
    private static volatile long lastSnapshotAt = 0;
    private static volatile Context appContext;
    // only touched on the executor thread
    private static String readyTable = null;
    private static long retentionCheckedAt = 0;
    private static long updateCheckedAt = 0;
    private static int failedFlushes = 0;
    private static String lastFailure = null;

    private PostgresLogUploader() {
    }

    /** Called once from the application's onCreate, after logging is set up. */
    public static void install(final Context context) {
        if (!INSTALLED.compareAndSet(false, true)) {
            return;
        }
        appContext = context.getApplicationContext();

        final ch.qos.logback.classic.Logger root =
                (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        final Capture capture = new Capture();
        capture.setContext(root.getLoggerContext());
        capture.setName("PG_LOG");
        capture.start();
        root.addAppender(capture);

        ContextCompat.registerReceiver(appContext, new BluetoothEvents(), PhoneStateReport.bluetoothEvents(),
                ContextCompat.RECEIVER_EXPORTED);

        refreshMode();
        if (!MODE_OFF.equals(mode)) {
            scheduleFlush(); // sends the start snapshot even when nothing else logs
        }
    }

    // ---- capture ----------------------------------------------------------------------------------------

    static boolean shouldCapture(final String mode, final int level, final String logger) {
        if (mode == null || MODE_OFF.equals(mode) || logger == null || level < DEBUG_INT) {
            return false;
        }
        if (logger.startsWith(OWN_LOGGER)) {
            return false; // a failing upload must not feed itself
        }
        if (MODE_ALL.equals(mode) || level >= INFO_INT) {
            return true;
        }
        for (final String prefix : CONNECTION_LOGGERS) {
            if (logger.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    static String normalizeMode(final boolean uploadEnabled, final String configured) {
        if (!uploadEnabled) {
            return MODE_OFF;
        }
        if (MODE_OFF.equals(configured) || MODE_ALL.equals(configured)) {
            return configured;
        }
        return MODE_CONNECTION;
    }

    private static void refreshMode() {
        final GBPrefs prefs = GBApplication.getPrefs();
        mode = normalizeMode(prefs.getBoolean(GBPrefs.PG_UPLOAD_ENABLED, false),
                prefs.getString(GBPrefs.PG_LOG_UPLOAD, MODE_CONNECTION));
        modeReadAt = System.currentTimeMillis();
    }

    private static final class Capture extends AppenderBase<ILoggingEvent> {
        @Override
        protected void append(final ILoggingEvent event) {
            if (System.currentTimeMillis() - modeReadAt > MODE_REFRESH_MS) {
                refreshMode();
            }
            final int level = event.getLevel().toInt();
            if (!shouldCapture(mode, level, event.getLoggerName())) {
                return;
            }
            String message = event.getFormattedMessage();
            final IThrowableProxy throwable = event.getThrowableProxy();
            if (throwable != null) {
                message = message + "\n" + ThrowableProxyUtil.asString(throwable);
            }
            final long repeated = REPEATS.offer(level + "|" + event.getLoggerName() + "|" + message);
            if (repeated < 0) {
                return;
            }
            if (repeated > 0) {
                buffer(event.getTimeStamp(), "INFO", "log-upload", event.getThreadName(),
                        "the line before this one was logged " + repeated + " more times in a row");
            }
            if (level >= ERROR_INT
                    && System.currentTimeMillis() - lastSnapshotAt > SNAPSHOT_ON_ERROR_INTERVAL_MS) {
                SNAPSHOT_WANTED.set(true);
            }
            buffer(event.getTimeStamp(), event.getLevel().toString(), event.getLoggerName(),
                    event.getThreadName(), message);
            if (event.getLoggerName().equals(CRASH_LOGGER)) {
                flushBeforeTheProcessDies();
            } else {
                scheduleFlush();
            }
        }
    }

    /**
     * The app is crashing: the handler that logged this line ends the process next, and the buffer with it.
     * Holds the crashing thread for up to {@link #CRASH_FLUSH_WAIT_MS} so the crash and the lines before it
     * still reach the database.
     */
    private static void flushBeforeTheProcessDies() {
        if (UPLOAD_THREAD.equals(Thread.currentThread().getName())) {
            return; // the upload thread itself crashed: nobody is left to send
        }
        try {
            EXECUTOR.submit(() -> {
                try {
                    flushOnce();
                } catch (final Throwable t) {
                    LOG.error("Could not send the log before the crash ended the process", t);
                }
            }).get(CRASH_FLUSH_WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (final Exception e) {
            LOG.warn("Gave up waiting for the log upload before the crash ended the process", e);
        }
    }

    private static final class BluetoothEvents extends BroadcastReceiver {
        @Override
        public void onReceive(final Context context, final Intent intent) {
            if (MODE_OFF.equals(mode) || intent == null || intent.getAction() == null) {
                return;
            }
            try {
                buffer(System.currentTimeMillis(), "INFO", "bluetooth-event", Thread.currentThread().getName(),
                        PhoneStateReport.describe(intent));
                if (PhoneStateReport.changesSnapshot(intent.getAction())) {
                    SNAPSHOT_WANTED.set(true);
                }
                scheduleFlush();
            } catch (final Throwable t) {
                LOG.error("Could not record a Bluetooth event", t);
            }
        }
    }

    private static void buffer(final long timestampMillis, final String level, final String logger,
                               final String thread, final String message) {
        BUFFER.add(new Line(SEQ.incrementAndGet(), timestampMillis, level, logger, thread, clean(message)));
    }

    static String clean(final String message) {
        if (message == null) {
            return "";
        }
        final String text = message.indexOf('\u0000') >= 0 ? message.replace("\u0000", "") : message; // TEXT takes no NUL
        if (text.length() <= MAX_MESSAGE_CHARS) {
            return text;
        }
        return text.substring(0, MAX_MESSAGE_CHARS) + " [cut, " + text.length() + " chars]";
    }

    // ---- upload -------------------------------------------------------------------------------------------

    private static void scheduleFlush() {
        if (FLUSH_SCHEDULED.compareAndSet(false, true)) {
            EXECUTOR.schedule(PostgresLogUploader::flush, retryDelayMs, TimeUnit.MILLISECONDS);
        }
    }

    private static void flush() {
        boolean sent = false;
        try {
            flushOnce();
            sent = true;
        } catch (final Throwable t) {
            // pgjdbc can throw JVM Errors on Android; never let the driver take the app down.
            // This logger is not captured, so the failure shows in logcat and the log file only.
            LOG.error("Log upload failed, {} lines stay buffered", BUFFER.size(), t);
            failedFlushes++;
            lastFailure = String.valueOf(t);
        }
        retryDelayMs = sent ? FLUSH_DELAY_MS : nextRetryDelay(retryDelayMs);
        final Context context = appContext;
        if (sent && context != null && System.currentTimeMillis() - updateCheckedAt > UPDATE_CHECK_INTERVAL_MS) {
            // The other background check for a file offered for the watch runs after a watch fetch; without
            // this one, an offer would wait for the next fetch or until someone opens the app.
            updateCheckedAt = System.currentTimeMillis();
            WatchFileOffer.checkSoon(context);
            WatchAlarmOffer.checkSoon(context);
        }
        FLUSH_SCHEDULED.set(false);
        if (!BUFFER.isEmpty()) {
            scheduleFlush();
        }
    }

    static long nextRetryDelay(final long currentMs) {
        return Math.min(Math.max(currentMs * 2, 30_000), MAX_RETRY_DELAY_MS);
    }

    /** Sends the buffer, or discards it when the upload is switched off. An exception means "retry later". */
    private static void flushOnce() throws Exception {
        refreshMode();
        final PostgresUploader.Config config = PostgresUploader.Config.read();
        if (MODE_OFF.equals(mode) || !config.isUsable()) {
            BUFFER.clear(); // switched off: nothing may leave the phone
            return;
        }

        final long now = System.currentTimeMillis();
        final Context context = appContext;
        if (context != null && SNAPSHOT_WANTED.get() && now - lastSnapshotAt > SNAPSHOT_MIN_INTERVAL_MS) {
            SNAPSHOT_WANTED.set(false);
            lastSnapshotAt = now;
            String snapshot;
            try {
                snapshot = PhoneStateReport.snapshot(context);
            } catch (final RuntimeException e) {
                snapshot = "snapshot failed: " + e; // reported instead of the snapshot, so it shows remotely
                LOG.error("Could not build the phone state snapshot", e);
            }
            buffer(now, "INFO", "snapshot", Thread.currentThread().getName(), snapshot);
        }
        if (failedFlushes > 0) {
            // the uploader's own failures never enter the buffer, so the first upload that works reports them
            buffer(now, "WARN", "log-upload", Thread.currentThread().getName(),
                    failedFlushes + " upload attempts failed before this one, the last with: " + lastFailure);
        }
        final long dropped = BUFFER.takeDropped();
        if (dropped > 0) {
            buffer(now, "WARN", "log-upload", Thread.currentThread().getName(),
                    dropped + " older log lines were dropped: the buffer was full");
        }

        Class.forName("org.postgresql.Driver");
        final Properties props = new Properties();
        props.setProperty("user", config.user);
        props.setProperty("password", config.password);
        props.setProperty("connectTimeout", "10");
        props.setProperty("socketTimeout", "60");

        final String table = logTable(config.table);
        final String phone = Build.MANUFACTURER + " " + Build.MODEL;
        try (Connection connection = DriverManager.getConnection(config.url, props)) {
            connection.setAutoCommit(false);
            if (!table.equals(readyTable)) {
                ensureTable(connection, table, config.table);
                readyTable = table;
            }
            try (PreparedStatement insert = connection.prepareStatement("INSERT INTO " + table
                    + " (phone, session_ms, seq, ts, level, logger, thread, message, app_version)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING")) {
                for (int batch = 0; batch < MAX_BATCHES_PER_FLUSH; batch++) {
                    final List<Line> lines = BUFFER.peek(BATCH_SIZE);
                    if (lines.isEmpty()) {
                        break;
                    }
                    for (final Line line : lines) {
                        insert.setString(1, phone);
                        insert.setLong(2, SESSION_MS);
                        insert.setLong(3, line.seq);
                        insert.setTimestamp(4, new Timestamp(line.timestampMillis));
                        insert.setString(5, line.level);
                        insert.setString(6, line.logger);
                        insert.setString(7, line.thread);
                        insert.setString(8, line.message);
                        insert.setString(9, BuildConfig.VERSION_NAME);
                        insert.addBatch();
                    }
                    insert.executeBatch();
                    connection.commit();
                    BUFFER.removeThrough(lines.get(lines.size() - 1).seq); // only after the commit
                    failedFlushes = 0; // reported with this batch
                }
            }
            if (now - retentionCheckedAt > RETENTION_CHECK_INTERVAL_MS) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("DELETE FROM " + table
                            + " WHERE ts < now() - interval '" + RETENTION_DAYS + " days'");
                }
                connection.commit();
                retentionCheckedAt = now;
            }
        }
    }

    static String logTable(final String samplesTable) {
        return samplesTable + "_log";
    }

    /**
     * Creates the log table and lets every role that may read the samples table read it too, so whoever
     * analyses the samples can also read the log without a database administrator's help.
     */
    private static void ensureTable(final Connection connection, final String table, final String samplesTable)
            throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + table + " ("
                    + "phone TEXT NOT NULL,"
                    + "session_ms BIGINT NOT NULL,"
                    + "seq BIGINT NOT NULL,"
                    + "ts TIMESTAMPTZ NOT NULL,"
                    + "level TEXT NOT NULL,"
                    + "logger TEXT NOT NULL,"
                    + "thread TEXT,"
                    + "message TEXT NOT NULL,"
                    + "app_version TEXT,"
                    + "PRIMARY KEY (phone, session_ms, seq))");
            statement.execute("CREATE INDEX IF NOT EXISTS " + table + "_ts_idx ON " + table + " (ts)");

            final List<String> readers = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT DISTINCT CASE WHEN a.grantee = 0 THEN 'PUBLIC' ELSE r.rolname END"
                            + " FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a"
                            + " LEFT JOIN pg_roles r ON r.oid = a.grantee"
                            + " WHERE c.oid = to_regclass(?) AND a.privilege_type = 'SELECT'"
                            + " AND a.grantee <> c.relowner")) {
                query.setString(1, samplesTable);
                try (ResultSet result = query.executeQuery()) {
                    while (result.next()) {
                        readers.add(result.getString(1));
                    }
                }
            }
            for (final String reader : readers) {
                statement.execute("GRANT SELECT ON " + table + " TO " + grantee(reader));
            }
        }
        connection.commit();
    }

    static String grantee(final String role) {
        return "PUBLIC".equals(role) ? "PUBLIC" : "\"" + role.replace("\"", "\"\"") + "\"";
    }
}
