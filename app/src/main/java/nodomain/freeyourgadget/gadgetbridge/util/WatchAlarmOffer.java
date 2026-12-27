/*  Copyright (C) 2026 Gadgetbridge HA fork contributors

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

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import nodomain.freeyourgadget.gadgetbridge.BuildConfig;
import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.database.DBHelper;
import nodomain.freeyourgadget.gadgetbridge.devices.DeviceCoordinator;
import nodomain.freeyourgadget.gadgetbridge.entities.Alarm;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.DeviceService;

/**
 * Alarms for the watch that the update server lists, set without a tap.
 * <p>
 * The server puts watch-alarms.json next to version.json (format: {@link WatchAlarmPlan#parse}); it is the whole
 * list of alarms it wants on the watch. The app reads it at each update check and when asked through the Intent
 * API (CHECK_OFFERS). When something is to do it asks the watch for its alarm list, and with that list in hand
 * ({@link #onWatchAlarmsRead}) puts new alarms into unused slots and takes its own old ones out, never touching
 * an alarm it did not set. After the watch has answered, its list is read again: the log line
 * "Watch alarm ID: confirmed" is the watch's own word that the alarm is there. No such file on the server = no
 * word from it, the list kept so far stays; an empty list takes this app's alarms off the watch.
 * <p>
 * Works with a watch whose support class reports its alarm list (Huawei); with others nothing is set.
 * Whoever controls the update server already controls the app, so this adds no trust.
 */
public final class WatchAlarmOffer {
    private static final Logger LOG = LoggerFactory.getLogger(WatchAlarmOffer.class);
    static final String OFFER = "watch-alarms.json";
    /** For onSendConfiguration: read the watch's alarm list now, then call {@link #onWatchAlarmsRead}. */
    public static final String CONFIG_READ_ALARMS = "watch_alarm_offer_read_alarms";
    private static final String PREF_WANTED = "watch_alarm_offer_wanted";
    private static final String PREF_APPLIED = "watch_alarm_offer_applied";
    // one thread: a check and a look at the watch's list never run at the same time
    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> new Thread(r, "watch-alarm-offer"));
    private static final AtomicBoolean CHECK_QUEUED = new AtomicBoolean(false);
    private static volatile String lastSaid = "";
    // the watch's alarm list is to be logged at its next read: asked for through the Intent API, or just written to
    private static volatile boolean listWanted = false;

    private WatchAlarmOffer() {
    }

    /**
     * As {@link #checkSoon}, and the watch's alarm list is read and logged whatever the server's list says: the
     * answer to "which alarms does the watch hold right now".
     */
    public static void checkAndReportSoon(final Context context) {
        listWanted = true;
        checkSoon(context);
    }

    /**
     * Reads the server's list and, if something is to do, asks the watch for its alarms. Returns at once.
     * Called where {@link WatchFileOffer#checkSoon} is, and by the Intent API. A build without a server URL
     * does nothing.
     */
    public static void checkSoon(final Context context) {
        if (BuildConfig.SELF_UPDATE_URL.isEmpty() || !CHECK_QUEUED.compareAndSet(false, true)) {
            return;
        }
        final Context app = context.getApplicationContext();
        EXECUTOR.execute(() -> {
            CHECK_QUEUED.set(false);
            try {
                check(app);
            } catch (final Exception e) {  // handled: logged (and uploaded with the debug log); the next check tries again
                LOG.error("Watch alarm offer not handled", e);
            }
        });
    }

    /** The support class has just stored the watch's alarm list in the database. */
    public static void onWatchAlarmsRead(final GBDevice device) {
        EXECUTOR.execute(() -> {
            try {
                reconcile(device);
            } catch (final Exception e) {  // handled: logged (and uploaded with the debug log); the next list read tries again
                LOG.error("Watch alarms from the server not applied", e);
            }
        });
    }

    /** The support class was asked for the alarm list of a watch that cannot report one. */
    public static void onWatchAlarmsUnreadable(final GBDevice device) {
        final SharedPreferences prefs = GBApplication.getPrefs().getPreferences();
        if (!prefs.getString(PREF_WANTED, "").isEmpty() || !prefs.getString(PREF_APPLIED, "").isEmpty()) {
            say(device.getAliasOrName() + " cannot report its alarm list: alarms from the server are not set on it", true);
        }
    }

    /** Blocking. */
    static void check(final Context app) throws Exception {
        final SharedPreferences prefs = GBApplication.getPrefs().getPreferences();
        final String served = WatchFileOffer.get(BuildConfig.SELF_UPDATE_URL + "/" + OFFER);
        // Kept without line breaks: a text with them comes back changed from the preferences file after a restart
        // (seen: 125 characters kept, 129 read), and the same list then looked like a new one.
        final String json = served == null ? null : new org.json.JSONObject(served).toString();
        if (json != null && !json.equals(prefs.getString(PREF_WANTED, ""))) {
            final List<WatchAlarmPlan.Wanted> wanted = WatchAlarmPlan.parse(json);  // throws: the list kept so far stays
            prefs.edit().putString(PREF_WANTED, json).commit();
            final StringBuilder ids = new StringBuilder();
            for (final WatchAlarmPlan.Wanted w : wanted) {
                ids.append(ids.length() == 0 ? "" : ", ").append(w.id);
            }
            LOG.info("The server wants {} alarm(s) on the watch: {}", wanted.size(), ids);
        }
        final String wantedJson = prefs.getString(PREF_WANTED, "");
        final String appliedJson = prefs.getString(PREF_APPLIED, "");
        if (!listWanted) {
            if (wantedJson.isEmpty() && appliedJson.isEmpty()) {
                return;
            }
            if (!WatchAlarmPlan.due(kept(wantedJson), WatchAlarmPlan.appliedFromJson(appliedJson),
                    System.currentTimeMillis(), ZoneId.systemDefault())) {
                return;
            }
        }
        final GBDevice device = watch();
        if (device == null) {
            say("Alarms from the server wait for a connected watch", false);
            return;
        }
        LOG.debug("Asking {} for its alarm list", device.getAliasOrName());
        GBApplication.deviceService(device).onSendConfiguration(CONFIG_READ_ALARMS);
    }

    private static void reconcile(final GBDevice device) throws Exception {
        final SharedPreferences prefs = GBApplication.getPrefs().getPreferences();
        final String wantedJson = prefs.getString(PREF_WANTED, "");
        final String appliedJson = prefs.getString(PREF_APPLIED, "");
        final boolean report = listWanted;
        listWanted = false;
        if (!report && wantedJson.isEmpty() && appliedJson.isEmpty()) {
            return;
        }
        final List<Alarm> alarms = new ArrayList<>(DBHelper.getAlarms(device));
        final DeviceCoordinator coordinator = device.getDeviceCoordinator();
        final List<WatchAlarmPlan.Slot> slots = new ArrayList<>();
        for (final Alarm alarm : alarms) {
            slots.add(new WatchAlarmPlan.Slot(alarm.getPosition(),
                    alarm.getSmartWakeup() || coordinator.supportsSmartWakeup(device, alarm.getPosition()),
                    alarm.getUnused(), alarm.getEnabled(), alarm.getHour(), alarm.getMinute(), alarm.getRepetition(),
                    alarm.getTitle() == null ? "" : alarm.getTitle()));
        }
        final WatchAlarmPlan.Result r = WatchAlarmPlan.plan(slots, kept(wantedJson),
                WatchAlarmPlan.appliedFromJson(appliedJson), System.currentTimeMillis(), ZoneId.systemDefault());
        for (final WatchAlarmPlan.Message message : r.messages) {
            if (message.error) {
                LOG.error("{}", message);
            } else {
                LOG.info("{}", message);
            }
        }
        final StringBuilder waiting = new StringBuilder();
        boolean waitingError = false;
        for (final WatchAlarmPlan.Message message : r.waiting) {
            waiting.append(waiting.length() == 0 ? "" : "; ").append(message);
            waitingError |= message.error;
        }
        final boolean said = say(waiting.toString(), waitingError);
        if (said || report || !r.messages.isEmpty()) {
            LOG.info("{}'s alarm list: {}", device.getAliasOrName(), describe(slots));
        }
        final String newApplied = WatchAlarmPlan.appliedToJson(r.applied);
        if (!newApplied.equals(appliedJson)) {
            // kept before anything is sent: if the process ends in between, the next list read finds the alarm as sent
            prefs.edit().putString(PREF_APPLIED, newApplied).commit();
        }
        if (r.write.isEmpty()) {
            return;
        }
        for (final WatchAlarmPlan.Slot slot : r.write.values()) {
            for (final Alarm alarm : alarms) {  // the plan only changes slots it was given
                if (alarm.getPosition() == slot.position) {
                    alarm.setUnused(slot.unused);
                    alarm.setEnabled(slot.enabled);
                    alarm.setHour(slot.hour);
                    alarm.setMinute(slot.minute);
                    alarm.setRepetition(slot.repetition);
                    alarm.setTitle(slot.title);
                    DBHelper.store(alarm);
                }
            }
        }
        LocalBroadcastManager.getInstance(GBApplication.getContext()).sendBroadcast(new Intent(DeviceService.ACTION_SAVE_ALARMS));
        // The support class reads the list again after the watch's answer, which brings this method up once more:
        // then nothing is left to write and the alarms just sent are confirmed or reported as refused. That pass
        // logs the list in any case, so the log also shows what the watch holds after an alarm was taken off.
        listWanted = true;
        GBApplication.deviceService(device).onSetAlarms(new ArrayList<>(alarms));
    }

    private static List<WatchAlarmPlan.Wanted> kept(final String wantedJson) throws org.json.JSONException {
        return wantedJson.isEmpty() ? Collections.emptyList() : WatchAlarmPlan.parse(wantedJson);
    }

    @Nullable
    private static GBDevice watch() {
        for (final GBDevice device : GBApplication.app().getDeviceManager().getDevices()) {
            if (device.isInitialized() && device.getDeviceCoordinator().getAlarmSlotCount(device) > 0) {
                return device;
            }
        }
        return null;
    }

    private static String describe(final List<WatchAlarmPlan.Slot> slots) {
        final StringBuilder out = new StringBuilder();
        int unused = 0;
        for (final WatchAlarmPlan.Slot slot : slots) {
            if (slot.unused) {
                unused++;
                continue;
            }
            out.append("slot ").append(slot.position).append(slot.reserved ? " (smart wake-up) " : " ")
                    .append(WatchAlarmPlan.time(slot.hour, slot.minute)).append(' ')
                    .append(WatchAlarmPlan.days(slot.repetition)).append(slot.enabled ? " on \"" : " off \"")
                    .append(slot.title).append("\"; ");
        }
        return out.append(unused).append(" of ").append(slots.size()).append(" slots unused").toString();
    }

    /**
     * Logs a standing condition once, not at every check; "" = it is over.
     *
     * @return whether it was logged now
     */
    private static boolean say(final String message, final boolean error) {
        if (message.equals(lastSaid)) {
            return false;
        }
        lastSaid = message;
        if (message.isEmpty()) {
            return false;
        }
        if (error) {
            LOG.error(message);
        } else {
            LOG.info(message);
        }
        return true;
    }
}
