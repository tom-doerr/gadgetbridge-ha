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
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import nodomain.freeyourgadget.gadgetbridge.BuildConfig;
import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.devices.InstallHandler;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;

/**
 * A file for the watch (a watch face, an app) that the update server offers, installed without a tap.
 * <p>
 * The server puts watch-install.json next to version.json: {"file": "name.hwt", "sha256": "hex of the file"}.
 * At each update check the app reads it, and for a hash it has not handled yet downloads the file, checks the
 * hash and hands it to the connected watch exactly as the install screen's button would. A file is handled once:
 * to send another, or the same again, publish a file with a different hash. No watch-install.json = no offer.
 * <p>
 * Whoever controls the update server already controls the app (it installs the APK from there), so this adds
 * no trust. The log says what happened to an offer; the watch's own answer is logged by its support class.
 */
public final class WatchFileOffer {
    private static final Logger LOG = LoggerFactory.getLogger(WatchFileOffer.class);
    static final String OFFER = "watch-install.json";
    private static final String PREF_HANDLED = "watch_file_offer_handled_sha256";
    private static final long MAX_BYTES = 64L * 1024 * 1024;
    private static volatile String waitingSaidFor = "";
    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);

    private WatchFileOffer() {
    }

    static final class Offer {
        final String file;
        final String sha256;

        Offer(final String file, final String sha256) {
            this.file = file;
            this.sha256 = sha256;
        }
    }

    /** @throws IllegalArgumentException for an offer this app will not act on (a path, a malformed hash) */
    static Offer parse(final String json) throws org.json.JSONException {
        final JSONObject o = new JSONObject(json);
        final String file = o.getString("file");
        final String sha256 = o.getString("sha256").toLowerCase(Locale.ROOT);
        if (!file.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,99}")) {
            throw new IllegalArgumentException("file must be a plain file name, got: " + file);
        }
        if (!sha256.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("sha256 must be 64 hex digits");
        }
        return new Offer(file, sha256);
    }

    /**
     * Looks for an offer and acts on it. Returns at once; the work runs on its own thread, one check at a time.
     * Called when the main screen opens, after every PostgreSQL upload (= after every watch fetch) and after a
     * debug log upload. A build without a server URL does nothing.
     */
    public static void checkSoon(final Context context) {
        if (BuildConfig.SELF_UPDATE_URL.isEmpty() || !RUNNING.compareAndSet(false, true)) {
            return;
        }
        final Context app = context.getApplicationContext();
        new Thread(() -> {
            try {
                check(app);
            } catch (final Exception e) {  // handled: logged (and uploaded with the debug log); the next check tries again
                LOG.error("Watch file offer not handled", e);
            } finally {
                RUNNING.set(false);
            }
        }, "watch-file-offer").start();
    }

    /** Blocking. */
    static void check(final Context app) throws Exception {
        final String json = get(BuildConfig.SELF_UPDATE_URL + "/" + OFFER);
        if (json == null) {
            return;
        }
        final Offer offer = parse(json);
        final android.content.SharedPreferences prefs = GBApplication.getPrefs().getPreferences();
        if (offer.sha256.equals(prefs.getString(PREF_HANDLED, ""))) {
            return;
        }
        GBDevice connected = null;
        for (final GBDevice device : GBApplication.app().getDeviceManager().getDevices()) {
            if (device.isInitialized()) {
                connected = device;
                break;
            }
        }
        if (connected == null) {
            if (!offer.sha256.equals(waitingSaidFor)) {
                waitingSaidFor = offer.sha256;
                LOG.info("{} is offered for the watch; waiting for a connected watch", offer.file);
            }
            return;
        }

        final File dir = new File(app.getCacheDir(), "watch-file-offer");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        final File file = new File(dir, offer.file);
        final String got = download(BuildConfig.SELF_UPDATE_URL + "/" + offer.file, file);
        if (!got.equals(offer.sha256)) {
            throw new IllegalStateException(offer.file + ": sha256 is " + got + ", the offer says " + offer.sha256);
        }
        final Uri uri = Uri.fromFile(file);
        final InstallHandler handler = connected.getDeviceCoordinator().findInstallHandler(uri, new Bundle(), app);
        // handled either way: the same file is not sent again every few minutes
        prefs.edit().putString(PREF_HANDLED, offer.sha256).apply();
        if (handler == null || !handler.isValid()) {
            LOG.error("{} ({} bytes) is not a file {} can install: not sent. Publish a different file to try again.",
                    offer.file, file.length(), connected.getAliasOrName());
            GB.toast(app, offer.file + " cannot be installed on " + connected.getAliasOrName(), Toast.LENGTH_LONG, GB.ERROR);
            return;
        }
        LOG.info("Sending {} ({} bytes, sha256 {}) to {}", offer.file, file.length(), offer.sha256, connected.getAliasOrName());
        GB.toast(app, "Installing " + offer.file + " on " + connected.getAliasOrName(), Toast.LENGTH_LONG, GB.INFO);
        GBApplication.deviceService(connected).onInstallApp(uri, new Bundle());
    }

    /** null = the server has no such file (HTTP 404). */
    @Nullable
    private static String get(final String url) throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(60_000);
        try {
            final int status = connection.getResponseCode();
            if (status == 404) {
                return null;
            }
            if (status != 200) {
                throw new IllegalStateException(url + ": HTTP " + status);
            }
            try (InputStream in = connection.getInputStream()) {
                final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                copy(in, out, null, 1024 * 1024);
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            connection.disconnect();
        }
    }

    /** @return the sha256 of what was written, in hex */
    private static String download(final String url, final File to) throws Exception {
        final HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(20_000);
        connection.setReadTimeout(120_000);
        try {
            final int status = connection.getResponseCode();
            if (status != 200) {
                throw new IllegalStateException(url + ": HTTP " + status);
            }
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(to)) {
                copy(in, out, digest, MAX_BYTES);
            }
            return hex(digest.digest());
        } finally {
            connection.disconnect();
        }
    }

    private static void copy(final InputStream in, final OutputStream out, @Nullable final MessageDigest digest,
                             final long maxBytes) throws java.io.IOException {
        final byte[] buffer = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            total += n;
            if (total > maxBytes) {
                throw new java.io.IOException("more than " + maxBytes + " bytes");
            }
            out.write(buffer, 0, n);
            if (digest != null) {
                digest.update(buffer, 0, n);
            }
        }
    }

    static String hex(final byte[] bytes) {
        final StringBuilder out = new StringBuilder(bytes.length * 2);
        for (final byte b : bytes) {
            out.append(String.format(Locale.ROOT, "%02x", b));
        }
        return out.toString();
    }
}
