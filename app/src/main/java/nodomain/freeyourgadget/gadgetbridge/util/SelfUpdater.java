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

import android.app.Notification;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import nodomain.freeyourgadget.gadgetbridge.BuildConfig;
import nodomain.freeyourgadget.gadgetbridge.R;

/**
 * Self-update of the fork's own build, as the fulcrum and sitecam apps do it. The build script publishes
 * version.json next to gadgetbridge-ha.apk under BuildConfig.SELF_UPDATE_URL (a build property, so no host is
 * written into this public repo; an empty URL turns self-update off). When the published version code is newer,
 * the APK is downloaded and installed over the running app through PackageInstaller, asking Android not to need a
 * tap (allowed for self-updates since Android 12; if the phone asks anyway, its confirmation screen opens, or a
 * notification offers it when the app is in the background). The update ends the process; AutoStartReceiver
 * (MY_PACKAGE_REPLACED) reconnects the watch in the new version.
 *
 * Checks run when the main screen opens and after every PostgreSQL upload (= after every watch fetch).
 */
public final class SelfUpdater {
    private static final Logger LOG = LoggerFactory.getLogger(SelfUpdater.class);
    private static final String APK = "gadgetbridge-ha.apk";
    private static final int NOTIFICATION_ID = 4711;
    private static final long RETRY_SAME_MS = 10 * 60 * 1000L;  // a version not installed 10 min after its commit is tried again

    // One check at a time, and each version committed once: committing one APK twice made the sitecam phone ask
    // for a tap.
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    private static volatile long committedCode = -1;
    private static volatile long committedAtMs = 0;

    private SelfUpdater() {
    }

    public static boolean enabled() {
        return !BuildConfig.SELF_UPDATE_URL.isEmpty();
    }

    /**
     * Asks the server and installs a newer version. Returns at once; the work runs on its own thread.
     * `foreground`: called from the open main screen, so a missing install permission opens its settings page.
     */
    public static void check(final Context context, final boolean foreground) {
        if (!enabled() || !RUNNING.compareAndSet(false, true)) {
            return;
        }
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                run(app, foreground);
            } catch (final Exception e) {  // handled: logged and shown; the next check tries again
                GB.toast(app, "Gadgetbridge update failed: " + e, Toast.LENGTH_LONG, GB.ERROR, e);
            } finally {
                RUNNING.set(false);
            }
        }, "self-updater").start();
    }

    static Long newer(final long published, final long installed) {
        return published > installed ? published : null;
    }

    private static void run(final Context app, final boolean foreground) throws Exception {
        final JSONObject info = new JSONObject(get(BuildConfig.SELF_UPDATE_URL + "/version.json"));
        final long installed = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(
                app.getPackageManager().getPackageInfo(app.getPackageName(), 0));
        final Long code = newer(info.getLong("version_code"), installed);
        if (code == null) {
            return;
        }
        final String name = info.optString("version_name");
        if (code == committedCode && System.currentTimeMillis() - committedAtMs < RETRY_SAME_MS) {
            return;  // already on its way
        }
        if (!app.getPackageManager().canRequestPackageInstalls()) {
            LOG.warn("Version {} is published, but Gadgetbridge may not install apps yet", name);
            if (foreground) {
                GB.toast(app, "Update " + name + " is ready: allow Gadgetbridge to install apps", Toast.LENGTH_LONG, GB.INFO);
                final Intent allow = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + app.getPackageName()));
                app.startActivity(allow.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
            return;
        }
        GB.toast(app, "Installing Gadgetbridge " + name + " over " + BuildConfig.VERSION_NAME, Toast.LENGTH_LONG, GB.INFO);
        install(app);
        committedCode = code;
        committedAtMs = System.currentTimeMillis();
    }

    private static HttpURLConnection open(final String url) throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(120_000);
        final int status = connection.getResponseCode();
        if (status != 200) {
            connection.disconnect();
            throw new IllegalStateException(url + ": HTTP " + status);
        }
        return connection;
    }

    private static String get(final String url) throws Exception {
        final HttpURLConnection connection = open(url);
        try (InputStream in = connection.getInputStream()) {
            final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            copy(in, out);
            return out.toString(StandardCharsets.UTF_8.name());
        } finally {
            connection.disconnect();
        }
    }

    private static void copy(final InputStream in, final OutputStream out) throws java.io.IOException {
        final byte[] buffer = new byte[64 * 1024];
        int n;
        while ((n = in.read(buffer)) != -1) {
            out.write(buffer, 0, n);
        }
    }

    private static void install(final Context app) throws Exception {
        final PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        final PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(app.getPackageName());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        final int id = installer.createSession(params);
        try (PackageInstaller.Session session = installer.openSession(id)) {
            final HttpURLConnection connection = open(BuildConfig.SELF_UPDATE_URL + "/" + APK);
            try (InputStream in = connection.getInputStream();
                 OutputStream out = session.openWrite(APK, 0, connection.getContentLengthLong())) {
                copy(in, out);
                session.fsync(out);
            } finally {
                connection.disconnect();
            }
            final Intent intent = new Intent(app, StatusReceiver.class);
            final PendingIntent pending = PendingIntent.getBroadcast(app, id, intent,
                    PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            session.commit(pending.getIntentSender());
        }
    }

    /** PackageInstaller's answers. A needed confirmation opens Android's update screen (one tap). */
    public static class StatusReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(final Context context, final Intent intent) {
            final int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            final String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                final Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm == null) {
                    LOG.error("Update needs confirmation, but Android sent no confirmation screen");
                    return;
                }
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                LOG.info("Android asks to confirm the update");
                // Android blocks the screen while the app is in the background, so a notification offers it too.
                final PendingIntent tap = PendingIntent.getActivity(context, 0, confirm,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                final Notification notification = new NotificationCompat.Builder(context, GB.NOTIFICATION_CHANNEL_HIGH_PRIORITY_ID)
                        .setSmallIcon(R.drawable.ic_notification)
                        .setContentTitle("Gadgetbridge update")
                        .setContentText("Tap to install the new version")
                        .setContentIntent(tap)
                        .setAutoCancel(true)
                        .build();
                GB.notify(NOTIFICATION_ID, notification, context);
                context.startActivity(confirm);
            } else if (status != PackageInstaller.STATUS_SUCCESS) {
                GB.toast(context, "Gadgetbridge update not installed (status " + status + "): " + message,
                        Toast.LENGTH_LONG, GB.ERROR);
            }
        }
    }
}
