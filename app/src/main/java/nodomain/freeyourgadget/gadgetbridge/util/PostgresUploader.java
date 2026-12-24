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

import android.content.SharedPreferences;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.database.DBHandler;
import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiEmotionsSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiHrvValueSampleProvider;
import de.greenrobot.dao.query.QueryBuilder;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiUtil;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiDictData;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiDictDataDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiDictDataValues;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiDictDataValuesDao;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.p2p.dictionarysync.HuaweiDictionarySyncArterialStiffness;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiSleepApneaSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiSleepStageSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiSleepStatsSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiStressSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiTemperatureSampleProvider;
import nodomain.freeyourgadget.gadgetbridge.entities.BatteryLevel;
import nodomain.freeyourgadget.gadgetbridge.entities.BatteryLevelDao;
import nodomain.freeyourgadget.gadgetbridge.entities.DaoSession;
import nodomain.freeyourgadget.gadgetbridge.entities.Device;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiEcgDataSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiEcgDataSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiEcgSummarySample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiEcgSummarySampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiEmotionsSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiActivitySample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiHrvValueSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiSleepApneaSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiSleepStageSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiSleepStatsSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiStressSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiTemperatureSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutDataSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutDataSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutPaceSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutPaceSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSectionsSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSectionsSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSpO2Sample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSpO2SampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSummaryAdditionalValuesSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSummaryAdditionalValuesSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSwimSegmentsSample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSwimSegmentsSampleDao;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSummarySample;
import nodomain.freeyourgadget.gadgetbridge.entities.HuaweiWorkoutSummarySampleDao;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.ActivitySample;

/**
 * Uploads the complete sample history to a PostgreSQL database in a long/narrow
 * schema: (device_address, metric, sample_ts, value, unit, received_at = the server's arrival time). Unlike the Home
 * Assistant uploader this sink receives everything, including high-volume series
 * that do not fit HA's sensor model (per-minute temperature, sleep stages,
 * workout point data). A persisted per-source cursor makes the backfill
 * incremental and resumable; ON CONFLICT DO NOTHING makes re-runs idempotent.
 */
public final class PostgresUploader {
    private static final Logger LOG = LoggerFactory.getLogger(PostgresUploader.class);
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private static final long WINDOW_MS = 30L * 24 * 60 * 60 * 1000;
    private static final int MAX_WINDOWS_PER_RUN = 120;
    private static final int BATCH_SIZE = 1000;
    private static final long HISTORY_START_MS = 1546300800000L; // 2019-01-01, before any supported device

    private PostgresUploader() {
    }

    public static void requestSync(final GBDevice device) {
        if (!GBApplication.getPrefs().getBoolean(GBPrefs.PG_UPLOAD_ENABLED, false)) {
            return;
        }
        if (!RUNNING.compareAndSet(false, true)) {
            return; // a sync is already queued or running
        }
        EXECUTOR.execute(() -> {
            try {
                syncAll(device);
            } catch (final Throwable t) {
                // pgjdbc can throw JVM Errors on Android (e.g. NoClassDefFoundError
                // for desktop-only APIs); never let the driver take the app down.
                LOG.error("PostgreSQL sync crashed", t);
            } finally {
                RUNNING.set(false);
            }
            WatchFileOffer.checkSoon(GBApplication.getContext());  // a file the server offers for the watch
            WatchAlarmOffer.checkSoon(GBApplication.getContext());  // alarms the server wants on the watch
        });
    }

    private static void syncAll(final GBDevice device) {
        final Config config = Config.read();
        if (!config.isUsable()) {
            return;
        }

        try {
            Class.forName("org.postgresql.Driver");
        } catch (final ClassNotFoundException e) {
            LOG.error("PostgreSQL driver not available", e);
            return;
        }

        final Properties props = new Properties();
        props.setProperty("user", config.user);
        props.setProperty("password", config.password);
        props.setProperty("connectTimeout", "10");
        props.setProperty("socketTimeout", "120");

        try (Connection connection = DriverManager.getConnection(config.url, props)) {
            connection.setAutoCommit(false);
            ensureTable(connection, config.table);

            try (DBHandler db = GBApplication.acquireDB()) {
                final DaoSession session = db.getDaoSession();
                final PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO " + config.table + " (device_address, metric, sample_ts, value, unit)"
                                + " VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING");

                syncWindowedSource(connection, insert, device, "activity", (rows, fromMs, toMs) -> {
                    final HuaweiSampleProvider provider = new HuaweiSampleProvider(device, session);
                    for (final HuaweiActivitySample sample : provider.getAllActivitySamples((int) (fromMs / 1000), (int) (toMs / 1000))) {
                        final long ts = sample.getTimestamp();
                        addRow(rows, device, "heart_rate", unsigned(sample.getHeartRate()), "bpm", ts);
                        addRow(rows, device, "resting_heart_rate", unsigned(sample.getRestingHeartRate()), "bpm", ts);
                        addRow(rows, device, "oxygen_saturation", unsigned(sample.getSpo()), "%", ts);
                        addRow(rows, device, "steps", sample.getSteps(), "steps", ts);
                        addRow(rows, device, "distance", sample.getDistance(), "m", ts);
                        addRow(rows, device, "calories", sample.getCalories(), "kcal", ts);
                        addRow(rows, device, "raw_intensity", sample.getRawIntensity(), null, ts);
                    }
                });

                syncWindowedSource(connection, insert, device, "hrv", (rows, fromMs, toMs) -> {
                    for (final HuaweiHrvValueSample sample : new HuaweiHrvValueSampleProvider(device, session).getAllSamples(fromMs, toMs)) {
                        addRow(rows, device, "hrv_rmssd", sample.getValue(), "ms", seconds(sample.getTimestamp()));
                    }
                });

                syncWindowedSource(connection, insert, device, "temperature", (rows, fromMs, toMs) -> {
                    for (final HuaweiTemperatureSample sample : new HuaweiTemperatureSampleProvider(device, session).getAllSamples(fromMs, toMs)) {
                        final double celsius = Math.round(sample.getTemperature() * 10.0) / 10.0;
                        addRow(rows, device, "skin_temperature", celsius, "°C", seconds(sample.getTimestamp()));
                    }
                });

                syncWindowedSource(connection, insert, device, "stress", (rows, fromMs, toMs) -> {
                    for (final HuaweiStressSample sample : new HuaweiStressSampleProvider(device, session).getAllSamples(fromMs, toMs)) {
                        final long ts = seconds(sample.getTimestamp());
                        addRow(rows, device, "stress", sample.getStress(), null, ts);
                        addRowAllowZero(rows, device, "stress_level", sample.getLevel(), null, ts);
                    }
                });

                syncWindowedSource(connection, insert, device, "sleep_stage", (rows, fromMs, toMs) -> {
                    for (final HuaweiSleepStageSample sample : new HuaweiSleepStageSampleProvider(device, session).getAllSamples(fromMs, toMs)) {
                        addRowAllowZero(rows, device, "sleep_stage", sample.getStage(), null, seconds(sample.getTimestamp()));
                    }
                });

                syncWindowedSource(connection, insert, device, "sleep_stats", (rows, fromMs, toMs) -> {
                    for (final HuaweiSleepStatsSample sample : new HuaweiSleepStatsSampleProvider(device, session).getAllSamples(fromMs, toMs)) {
                        final long risingTime = sample.getRisingTime();
                        final long ts = seconds(risingTime > 0 ? risingTime : sample.getTimestamp());
                        addRow(rows, device, "sleep_score", sample.getSleepScore(), null, ts);
                        addRow(rows, device, "sleep_efficiency", sample.getSleepEfficiency(), "%", ts);
                        addRow(rows, device, "sleep_latency_min", sample.getSleepLatency(), "min", ts);
                        addRow(rows, device, "sleep_deep_part", sample.getDeepPart(), null, ts);
                        addRowAllowZero(rows, device, "sleep_snore_freq", sample.getSnoreFreq(), null, ts);
                        addRow(rows, device, "sleep_avg_hrv", sample.getAvgHrv(), "ms", ts);
                        addRow(rows, device, "sleep_avg_breath_rate", sample.getAvgBreathRate(), "breaths/min", ts);
                        addRow(rows, device, "sleep_avg_spo2", sample.getAvgOxygenSaturation(), "%", ts);
                        addRow(rows, device, "sleep_avg_heart_rate", sample.getAvgHeartRate(), "bpm", ts);
                        final long bedTime = sample.getBedTime();
                        if (bedTime > 0 && risingTime > bedTime) {
                            final double hours = Math.round((seconds(risingTime) - seconds(bedTime)) / 36.0) / 100.0;
                            addRow(rows, device, "sleep_duration", hours, "h", ts);
                        }
                    }
                });

                syncWindowedSource(connection, insert, device, "sleep_apnea", (rows, fromMs, toMs) -> {
                    for (final HuaweiSleepApneaSample sample : new HuaweiSleepApneaSampleProvider(device, session).getAllSamples(fromMs, toMs)) {
                        addRowAllowZero(rows, device, "sleep_apnea_level", sample.getLevel(), null, seconds(sample.getTimestamp()));
                    }
                });

                syncWindowedSource(connection, insert, device, "workout_summary", (rows, fromMs, toMs) -> {
                    final List<HuaweiWorkoutSummarySample> summaries = session.getHuaweiWorkoutSummarySampleDao().queryBuilder()
                            .where(HuaweiWorkoutSummarySampleDao.Properties.StartTimestamp.ge(fromMs / 1000),
                                    HuaweiWorkoutSummarySampleDao.Properties.StartTimestamp.lt(toMs / 1000))
                            .list();
                    for (final HuaweiWorkoutSummarySample sample : summaries) {
                        final long ts = sample.getStartTimestamp();
                        addRow(rows, device, "workout_calories", sample.getCalories(), "kcal", ts);
                        addRow(rows, device, "workout_distance", sample.getDistance(), "m", ts);
                        addRow(rows, device, "workout_steps", sample.getStepCount(), "steps", ts);
                        addRow(rows, device, "workout_duration", sample.getDuration(), "s", ts);
                        addRowAllowZero(rows, device, "workout_type", sample.getType(), null, ts);
                        addRow(rows, device, "workout_elevation_gain", sample.getElevationGain(), "m", ts);
                        addRow(rows, device, "workout_elevation_loss", sample.getElevationLoss(), "m", ts);
                        addRow(rows, device, "workout_max_altitude", sample.getMaxAltitude(), "m", ts);
                        addRow(rows, device, "workout_load", sample.getWorkoutLoad(), null, ts);
                        addSummaryEffectRows(rows, device, sample, ts);
                        addWorkoutChildRows(session, rows, device, sample.getWorkoutId(), ts);
                    }
                });

                syncWindowedSource(connection, insert, device, "workout_data", (rows, fromMs, toMs) -> {
                    final List<HuaweiWorkoutDataSample> points = session.getHuaweiWorkoutDataSampleDao().queryBuilder()
                            .where(HuaweiWorkoutDataSampleDao.Properties.Timestamp.ge(fromMs / 1000),
                                    HuaweiWorkoutDataSampleDao.Properties.Timestamp.lt(toMs / 1000))
                            .list();
                    for (final HuaweiWorkoutDataSample sample : points) {
                        final long ts = sample.getTimestamp();
                        addRow(rows, device, "workout_heart_rate", sample.getHeartRate() & 0xff, "bpm", ts);
                        addRow(rows, device, "workout_speed", sample.getSpeed(), "cm/s", ts);
                        addRow(rows, device, "workout_step_rate", sample.getStepRate() & 0xff, "spm", ts);
                        addRow(rows, device, "workout_cadence", sample.getCadence(), "rpm", ts);
                        addWorkoutPointExtras(rows, device, sample, ts);
                    }
                });

                syncWindowedSource(connection, insert, device, "battery", (rows, fromMs, toMs) -> {
                    final Device dbDevice = DBHelper.findDevice(device, session);
                    if (dbDevice == null) {
                        return;
                    }
                    for (final BatteryLevel level : queryBattery(session, dbDevice, fromMs, toMs)) {
                        addRowAllowZero(rows, device, "battery", level.getLevel(), "%", level.getTimestamp());
                    }
                });

                syncWindowedSource(connection, insert, device, "emotions", (rows, fromMs, toMs) -> {
                    for (final HuaweiEmotionsSample sample :
                            new HuaweiEmotionsSampleProvider(device, session).getAllSamples(fromMs, toMs)) {
                        addEmotionRows(rows, device, sample);
                    }
                });

                syncWindowedSource(connection, insert, device, "ecg", (rows, fromMs, toMs) -> {
                    syncEcg(session, rows, device, fromMs, toMs);
                });

                syncWindowedSource(connection, insert, device, "arterial_stiffness", (rows, fromMs, toMs) -> {
                    syncArterialStiffness(session, rows, device, fromMs, toMs);
                });

                insert.close();
            }
        } catch (final Exception e) {
            LOG.warn("PostgreSQL upload failed", e);
        }
    }

    private interface WindowCollector {
        void collect(List<Row> rows, long fromMs, long toMs) throws Exception;
    }

    static List<BatteryLevel> queryBattery(final DaoSession session, final Device dbDevice,
                                           final long fromMs, final long toMs) {
        return session.getBatteryLevelDao().queryBuilder()
                .where(BatteryLevelDao.Properties.DeviceId.eq(dbDevice.getId()),
                        BatteryLevelDao.Properties.BatteryIndex.eq(0),
                        BatteryLevelDao.Properties.Level.between(0, 100),
                        BatteryLevelDao.Properties.Timestamp.gt((int) (fromMs / 1000)),
                        BatteryLevelDao.Properties.Timestamp.le((int) (toMs / 1000)))
                .orderAsc(BatteryLevelDao.Properties.Timestamp)
                .list();
    }

    /**
     * Walk [cursor, now] in windows, inserting each window's rows in one
     * transaction and advancing the persisted cursor only after commit. Work per
     * run is capped so a single sync never blocks the executor for hours; the
     * next sync resumes where this one stopped.
     */
    private static void syncWindowedSource(
            final Connection connection,
            final PreparedStatement insert,
            final GBDevice device,
            final String source,
            final WindowCollector collector
    ) {
        final String cursorKey = "pg_cursor_" + sanitize(source + "_" + device.getAddress());
        long cursorMs = GBApplication.getPrefs().getLong(cursorKey, HISTORY_START_MS);
        final long horizonMs = System.currentTimeMillis() + 60_000;

        int windows = 0;
        long inserted = 0;
        try {
            while (cursorMs < horizonMs && windows < MAX_WINDOWS_PER_RUN) {
                final long windowEndMs = Math.min(cursorMs + WINDOW_MS, horizonMs);
                final List<Row> rows = new ArrayList<>();
                collector.collect(rows, cursorMs, windowEndMs);
                inserted += insertRows(insert, rows);
                connection.commit();

                if (windowEndMs >= horizonMs) {
                    // Caught up: park the cursor two days back so windows that may
                    // still receive late samples (watch syncs deliver the recent
                    // past) get re-scanned next run; ON CONFLICT keeps it idempotent.
                    final long settledMs = System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000;
                    persistCursor(cursorKey, Math.max(cursorMs, settledMs));
                    break;
                }
                cursorMs = windowEndMs;
                persistCursor(cursorKey, cursorMs);
                windows++;
            }
            if (inserted > 0) {
                LOG.info("PostgreSQL: inserted {} rows for source {}", inserted, source);
            }
        } catch (final Exception e) {
            LOG.warn("PostgreSQL sync failed for source {}", source, e);
            try {
                connection.rollback();
            } catch (final Exception ignored) {
            }
        }
    }

    private static long insertRows(final PreparedStatement insert, final List<Row> rows) throws Exception {
        long total = 0;
        int pending = 0;
        for (final Row row : rows) {
            insert.setString(1, row.deviceAddress);
            insert.setString(2, row.metric);
            insert.setTimestamp(3, new Timestamp(row.timestampMillis));
            insert.setDouble(4, row.value);
            insert.setString(5, row.unit);
            insert.addBatch();
            if (++pending >= BATCH_SIZE) {
                total += executed(insert.executeBatch());
                pending = 0;
            }
        }
        if (pending > 0) {
            total += executed(insert.executeBatch());
        }
        return total;
    }

    private static long executed(final int[] results) {
        long count = 0;
        for (final int result : results) {
            if (result > 0 || result == Statement.SUCCESS_NO_INFO) {
                count++;
            }
        }
        return count;
    }

    private static void ensureTable(final Connection connection, final String table) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE IF NOT EXISTS " + table + " ("
                    + "device_address TEXT NOT NULL,"
                    + "metric TEXT NOT NULL,"
                    + "sample_ts TIMESTAMPTZ NOT NULL,"
                    + "value DOUBLE PRECISION NOT NULL,"
                    + "unit TEXT,"
                    // when the row arrived (its first upload: re-uploads are ON CONFLICT DO NOTHING), set by the server
                    + "received_at TIMESTAMPTZ DEFAULT now(),"
                    + "PRIMARY KEY (device_address, metric, sample_ts))");
            statement.execute("CREATE INDEX IF NOT EXISTS " + table + "_metric_ts_idx ON " + table + " (metric, sample_ts)");
        }
        connection.commit();
    }

    static final String PWV_PREFIX = "ecg_pwv_";
    static final int MAX_RAW_BYTES = 256 * 1024;

    /** Huawei's sentinel for a field the watch did not measure. */
    private static final int HUAWEI_NOT_REPORTED = -1;

    private static void addRow(final List<Row> rows, final GBDevice device, final String metric, final double value, final String unit, final long timestampSeconds) {
        if (Double.isNaN(value) || value <= 0 || value == ActivitySample.NOT_MEASURED || timestampSeconds <= 0) {
            return;
        }
        rows.add(new Row(device.getAddress(), metric, value, unit, timestampSeconds * 1000L));
    }

    private static void addRowAllowZero(final List<Row> rows, final GBDevice device, final String metric, final double value, final String unit, final long timestampSeconds) {
        if (Double.isNaN(value) || value < 0 || timestampSeconds <= 0) {
            return;
        }
        rows.add(new Row(device.getAddress(), metric, value, unit, timestampSeconds * 1000L));
    }

    /** Positive-only metrics that already carry a millisecond timestamp. */
    private static void addRowMillis(final List<Row> rows, final GBDevice device, final String metric, final double value, final String unit, final long timestampMillis) {
        if (Double.isNaN(value) || value <= 0 || value == ActivitySample.NOT_MEASURED || timestampMillis <= 0) {
            return;
        }
        rows.add(new Row(device.getAddress(), metric, value, unit, timestampMillis));
    }

    /** Signed metrics (e.g. emotion valence) and sub-second timestamps. */
    private static void addRowMillisSigned(final List<Row> rows, final GBDevice device, final String metric, final Double value, final String unit, final long timestampMillis) {
        if (value == null || Double.isNaN(value) || timestampMillis <= 0) {
            return;
        }
        rows.add(new Row(device.getAddress(), metric, value, unit, timestampMillis));
    }

    /**
     * For fields that are legitimately negative (altitude below sea level, sub-zero
     * temperatures). The watch reports -1 for "not measured", so that exact value is
     * dropped; anything below it is real data. A null column means the field was absent
     * from the packet entirely.
     */
    private static void addRowSigned(final List<Row> rows, final GBDevice device, final String metric, final Integer value, final String unit, final long timestampSeconds) {
        if (value == null || value == HUAWEI_NOT_REPORTED || timestampSeconds <= 0) {
            return;
        }
        rows.add(new Row(device.getAddress(), metric, value, unit, timestampSeconds * 1000L));
    }

    private static long toMillis(final long timestamp) {
        return timestamp > 10_000_000_000L ? timestamp : timestamp * 1000L;
    }

    private static void addSummaryEffectRows(final List<Row> rows, final GBDevice device,
                                             final HuaweiWorkoutSummarySample sample, final long ts) {
        addRow(rows, device, "workout_aerobic_effect", sample.getWorkoutAerobicEffect(), null, ts);
        addRow(rows, device, "workout_anaerobic_effect", sample.getWorkoutAnaerobicEffect(), null, ts);
        addRow(rows, device, "workout_recovery_time", sample.getRecoveryTime(), "h", ts);
        addRow(rows, device, "workout_max_met", sample.getMaxMET(), null, ts);
        addRow(rows, device, "workout_training_points", sample.getTrainingPoints(), null, ts);
        addRow(rows, device, "workout_max_hr_peak", sample.getMaxHeartRatePeak(), "bpm", ts);
        addRow(rows, device, "workout_min_hr_peak", sample.getMinHeartRatePeak(), "bpm", ts);
    }

    /**
     * Per-workout child series (splits, sections, in-workout SpO2) carry an index
     * rather than a clock time. They are stored at millisecond offsets from the
     * workout start, the same convention the ECG waveform uses, which keeps every
     * point on its own primary key and in the right order.
     */
    private static void addWorkoutChildRows(final DaoSession session, final List<Row> rows,
                                            final GBDevice device, final Long workoutId,
                                            final long startSeconds) {
        if (workoutId == null || startSeconds <= 0) {
            return;
        }
        final long startMs = startSeconds * 1000L;

        for (final HuaweiWorkoutPaceSample pace : session.getHuaweiWorkoutPaceSampleDao().queryBuilder()
                .where(HuaweiWorkoutPaceSampleDao.Properties.WorkoutId.eq(workoutId))
                .orderAsc(HuaweiWorkoutPaceSampleDao.Properties.PaceIndex)
                .list()) {
            final long ts = startMs + pace.getPaceIndex();
            addRowMillis(rows, device, "workout_pace", pace.getPace(), "s/km", ts);
            addRowMillis(rows, device, "workout_pace_distance", pace.getDistance(), "km", ts);
        }

        for (final HuaweiWorkoutSpO2Sample spo2 : session.getHuaweiWorkoutSpO2SampleDao().queryBuilder()
                .where(HuaweiWorkoutSpO2SampleDao.Properties.WorkoutId.eq(workoutId))
                .orderAsc(HuaweiWorkoutSpO2SampleDao.Properties.Interval)
                .list()) {
            addRowMillis(rows, device, "workout_spo2_reading", spo2.getValue(), "%",
                    startMs + spo2.getInterval() * 1000L);
        }

        for (final HuaweiWorkoutSectionsSample section : session.getHuaweiWorkoutSectionsSampleDao().queryBuilder()
                .where(HuaweiWorkoutSectionsSampleDao.Properties.WorkoutId.eq(workoutId))
                .orderAsc(HuaweiWorkoutSectionsSampleDao.Properties.RowIdx)
                .list()) {
            final long ts = startMs + section.getRowIdx();
            addRowMillis(rows, device, "workout_section_time", section.getTime(), "s", ts);
            addRowMillis(rows, device, "workout_section_distance", section.getDistance(), "m", ts);
            addRowMillis(rows, device, "workout_section_pace", section.getPace(), "s/km", ts);
            addRowMillis(rows, device, "workout_section_heart_rate", section.getHeartRate(), "bpm", ts);
            addRowMillis(rows, device, "workout_section_cadence", section.getCadence(), "spm", ts);
            addRowMillis(rows, device, "workout_section_step_length", section.getStepLength(), "cm", ts);
            addRowMillis(rows, device, "workout_section_rise", section.getTotalRise(), "m", ts);
            addRowMillis(rows, device, "workout_section_descend", section.getTotalDescend(), "m", ts);
            addRowMillis(rows, device, "workout_section_max_depth", section.getDivingMaxDepth(), "m", ts);
        }

        for (final HuaweiWorkoutSwimSegmentsSample segment : session.getHuaweiWorkoutSwimSegmentsSampleDao().queryBuilder()
                .where(HuaweiWorkoutSwimSegmentsSampleDao.Properties.WorkoutId.eq(workoutId))
                .orderAsc(HuaweiWorkoutSwimSegmentsSampleDao.Properties.SegmentIndex)
                .list()) {
            final long ts = startMs + segment.getSegmentIndex();
            addRowMillis(rows, device, "workout_swim_distance", segment.getDistance(), "m", ts);
            addRowMillis(rows, device, "workout_swim_pace", segment.getPace(), "s/100m", ts);
            addRowMillis(rows, device, "workout_swim_strokes", segment.getStrokes(), null, ts);
            addRowMillis(rows, device, "workout_swim_avg_swolf", segment.getAvgSwolf(), null, ts);
            addRowMillis(rows, device, "workout_swim_time", segment.getTime(), "s", ts);
        }

        // Vendor key/value extras (e.g. postureType). Only numeric ones fit the schema.
        for (final HuaweiWorkoutSummaryAdditionalValuesSample extra :
                session.getHuaweiWorkoutSummaryAdditionalValuesSampleDao().queryBuilder()
                        .where(HuaweiWorkoutSummaryAdditionalValuesSampleDao.Properties.WorkoutId.eq(workoutId))
                        .list()) {
            final Double value = parseNumber(extra.getValue());
            if (value == null || extra.getKey() == null) {
                continue;
            }
            addRowMillisSigned(rows, device, "workout_" + snakeCase(extra.getKey()), value, null, startMs);
        }
    }

    /** postureType -> posture_type, so vendor keys read like the other metric names. */
    private static String snakeCase(final String key) {
        return sanitize(key.replaceAll("([a-z0-9])([A-Z])", "$1_$2"));
    }

    private static Double parseNumber(final String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        try {
            return Double.parseDouble(value.trim());
        } catch (final NumberFormatException ignored) {
            return null;
        }
    }

    private static void addWorkoutPointExtras(final List<Row> rows, final GBDevice device,
                                              final HuaweiWorkoutDataSample sample, final long ts) {
        addRowSigned(rows, device, "workout_altitude", sample.getAltitude(), "m", ts);
        addRowSigned(rows, device, "workout_temp", (int) sample.getTemp(), "C", ts);
        addRow(rows, device, "workout_spo2", sample.getSpo2(), "%", ts);
        addRow(rows, device, "workout_power", sample.getCyclingPower(), "W", ts);
        addRow(rows, device, "workout_step_length", sample.getStepLength(), "cm", ts);
        addRow(rows, device, "workout_ground_contact", sample.getGroundContactTime(), "ms", ts);
        addRow(rows, device, "workout_impact", sample.getImpact(), "g", ts);
        addRow(rows, device, "workout_swolf", sample.getSwolf(), null, ts);
        addRow(rows, device, "workout_stroke_rate", sample.getStrokeRate(), "spm", ts);
    }

    private static void addEmotionRows(final List<Row> rows, final GBDevice device,
                                       final HuaweiEmotionsSample sample) {
        final long tsMs = toMillis(sample.getTimestamp());
        addRowMillisSigned(rows, device, "emotion_valence", sample.getValenceCharacter(), null, tsMs);
        addRowMillisSigned(rows, device, "emotion_arousal", sample.getArousalCharacter(), null, tsMs);
        addRowMillisSigned(rows, device, "emotion_status", (double) sample.getStatus(), null, tsMs);
    }

    /** ECG summaries as metrics, waveform points at millisecond offsets. */
    private static void syncEcg(final DaoSession session, final List<Row> rows,
                                final GBDevice device, final long fromMs, final long toMs) {
        final List<HuaweiEcgSummarySample> summaries = session.getHuaweiEcgSummarySampleDao().queryBuilder()
                .whereOr(HuaweiEcgSummarySampleDao.Properties.StartTimestamp.between(fromMs / 1000, toMs / 1000),
                        HuaweiEcgSummarySampleDao.Properties.StartTimestamp.between(fromMs, toMs))
                .list();
        for (final HuaweiEcgSummarySample summary : summaries) {
            final long startMs = toMillis(summary.getStartTimestamp());
            addRowMillisSigned(rows, device, "ecg_avg_heart_rate",
                    (double) summary.getAverageHeartRate(), "bpm", startMs);
            addRowMillisSigned(rows, device, "ecg_arrhythmia_type",
                    (double) summary.getArrhythmiaType(), null, startMs);
            syncEcgWaveform(session, rows, device, summary, startMs);
        }
    }

    /**
     * Arterial stiffness records. Their fields are not decoded yet, so each value goes up as it came: an 8-byte value
     * also as the double the watch's other dictionary values are, and always its length and every byte (one row per
     * byte, sample_ts = the record's start + the byte's index in ms), which lets the fields be named from the database
     * alone. The metric prefix starts with "ecg" on purpose: the fine-tune's sidecar export takes any metric it does
     * not exclude as a training target, and it excludes that prefix.
     */
    private static void syncArterialStiffness(final DaoSession session, final List<Row> rows,
                                              final GBDevice device, final long fromMs, final long toMs) {
        final Device dbDevice = DBHelper.findDevice(device, session);
        if (dbDevice == null) {
            return;
        }
        final QueryBuilder<HuaweiDictData> query = session.getHuaweiDictDataDao().queryBuilder();
        query.where(HuaweiDictDataDao.Properties.DeviceId.eq(dbDevice.getId()),
                HuaweiDictDataDao.Properties.DictClass.eq(HuaweiDictionarySyncArterialStiffness.ARTERIAL_STIFFNESS_CLASS));
        query.whereOr(HuaweiDictDataDao.Properties.StartTimestamp.between(fromMs / 1000, toMs / 1000),
                HuaweiDictDataDao.Properties.StartTimestamp.between(fromMs, toMs));
        for (final HuaweiDictData record : query.list()) {
            final long startMs = toMillis(record.getStartTimestamp());
            final Long end = record.getEndTimestamp();
            if (end != null && toMillis(end) > startMs) {
                rows.add(new Row(device.getAddress(), PWV_PREFIX + "duration_s", (toMillis(end) - startMs) / 1000.0, "s", startMs));
            }
            for (final HuaweiDictDataValues value : session.getHuaweiDictDataValuesDao().queryBuilder()
                    .where(HuaweiDictDataValuesDao.Properties.DictId.eq(record.getDictId())).list()) {
                addDictValueRows(rows, device.getAddress(), PWV_PREFIX, value.getDictType(), value.getTag(), value.getValue(), startMs);
            }
        }
    }

    static void addDictValueRows(final List<Row> rows, final String address, final String prefix, final int dictType,
                                 final byte tag, final byte[] value, final long startMs) {
        if (value == null) {
            return;
        }
        final String field = prefix + dictType + "_" + (tag & 0xff);
        if (value.length == 8) {
            final double decoded = HuaweiUtil.convBytes2Double(value);
            if (!Double.isNaN(decoded) && !Double.isInfinite(decoded)) {
                rows.add(new Row(address, field, decoded, null, startMs));
            }
        }
        rows.add(new Row(address, field + "_length", value.length, "bytes", startMs));
        for (int i = 0; i < Math.min(value.length, MAX_RAW_BYTES); i++) {
            rows.add(new Row(address, field + "_raw", value[i] & 0xff, "byte", startMs + i));
        }
    }

    private static void syncEcgWaveform(final DaoSession session, final List<Row> rows,
                                        final GBDevice device,
                                        final HuaweiEcgSummarySample summary, final long startMs) {
        final List<HuaweiEcgDataSample> points = session.getHuaweiEcgDataSampleDao().queryBuilder()
                .where(HuaweiEcgDataSampleDao.Properties.EcgId.eq(summary.getEcgId()))
                .orderAsc(HuaweiEcgDataSampleDao.Properties.TimeDelta)
                .list();
        // TimeDelta units are undocumented; scale deltas onto the
        // recording's real start..end span instead of guessing.
        final long endMs = toMillis(summary.getEndTimestamp());
        long maxDelta = 0;
        for (final HuaweiEcgDataSample point : points) {
            maxDelta = Math.max(maxDelta, point.getTimeDelta());
        }
        final double scale = (maxDelta > 0 && endMs > startMs)
                ? (endMs - startMs) / (double) maxDelta : 1.0;
        for (final HuaweiEcgDataSample point : points) {
            addRowMillisSigned(rows, device, "ecg", (double) point.getValue(),
                    "raw", startMs + Math.round(point.getTimeDelta() * scale));
        }
    }

    private static int unsigned(final int value) {
        return value == ActivitySample.NOT_MEASURED ? ActivitySample.NOT_MEASURED : value & 0xff;
    }

    private static long seconds(final long timestamp) {
        return timestamp > 10_000_000_000L ? timestamp / 1000L : timestamp;
    }

    private static void persistCursor(final String key, final long value) {
        final SharedPreferences.Editor editor = GBApplication.getPrefs().getPreferences().edit();
        editor.putLong(key, value);
        editor.apply();
    }

    private static String sanitize(final String input) {
        return input.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]+", "_");
    }

    static final class Row {
        final String deviceAddress;
        final String metric;
        final double value;
        final String unit;
        final long timestampMillis;

        Row(final String deviceAddress, final String metric, final double value, final String unit, final long timestampMillis) {
            this.deviceAddress = deviceAddress;
            this.metric = metric;
            this.value = value;
            this.unit = unit;
            this.timestampMillis = timestampMillis;
        }
    }

    static final class Config {  // also read by PostgresLogUploader
        final String url;
        final String user;
        final String password;
        final String table;

        private Config(final String url, final String user, final String password, final String table) {
            this.url = url == null ? "" : url.trim();
            this.user = user == null ? "" : user.trim();
            this.password = password == null ? "" : password;
            this.table = sanitizeTable(table);
        }

        static Config read() {
            final GBPrefs prefs = GBApplication.getPrefs();
            return new Config(
                    prefs.getString(GBPrefs.PG_UPLOAD_URL, "jdbc:postgresql://ha:5432/gadgetbridge"),
                    prefs.getString(GBPrefs.PG_UPLOAD_USER, ""),
                    prefs.getString(GBPrefs.PG_UPLOAD_PASSWORD, ""),
                    prefs.getString(GBPrefs.PG_UPLOAD_TABLE, "gadgetbridge_samples")
            );
        }

        boolean isUsable() {
            return url.startsWith("jdbc:postgresql://") && !user.isEmpty();
        }

        private static String sanitizeTable(final String table) {
            final String sanitized = table == null ? "" : table.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "");
            return sanitized.isEmpty() ? "gadgetbridge_samples" : sanitized;
        }
    }
}
