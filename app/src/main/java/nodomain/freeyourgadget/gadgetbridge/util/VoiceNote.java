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

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

import nodomain.freeyourgadget.gadgetbridge.BuildConfig;
import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;
import nodomain.freeyourgadget.gadgetbridge.model.NotificationSpec;
import nodomain.freeyourgadget.gadgetbridge.model.NotificationType;

/**
 * Voice note: the watch's Find Phone starts a recording on the phone instead of ringing it, and stopping Find
 * Phone on the watch ends it. The recording goes to a transcription server (POST WAV, Bearer token, answer
 * {"text": ...}) and the text comes back to the watch as a notification.
 * <p>
 * The microphone: the watch's own over Bluetooth hands-free (SCO) if Android offers the watch as a communication
 * device, else the phone's. The log says which one was used and why.
 * <p>
 * Android lets a background app record only from a foreground service of type microphone started while the app is
 * visible: the watch event opens {@link VoiceNoteActivity} (allowed for an app with a companion device), which
 * starts {@link VoiceNoteService} and closes.
 */
public final class VoiceNote {
    private static final Logger LOG = LoggerFactory.getLogger(VoiceNote.class);
    public static final String PREF_ENABLED = "voice_note_enabled";
    public static final String PREF_URL = "voice_note_url";
    public static final String PREF_TOKEN = "voice_note_token";
    static final String EXTRA_DEVICE = "device";
    static final int SAMPLE_RATE = 16000;
    static final int MAX_SECONDS = 60;

    /** Tells the watch its Find Phone screen is over (after an auto-stop); set by the device support. */
    @Nullable
    static volatile Runnable stopOnWatch;

    private VoiceNote() {
    }

    public static boolean enabled() {
        return GBApplication.getPrefs().getBoolean(PREF_ENABLED, !BuildConfig.VOICE_NOTE_URL.isEmpty());
    }

    /** The watch started (true) or stopped (false) Find Phone. */
    public static void onFindPhone(final Context context, final GBDevice device, final boolean start,
                                   @Nullable final Runnable stopWatch) {
        LOG.info("Voice note: the watch {} Find Phone", start ? "started" : "stopped");
        if (start) {
            stopOnWatch = stopWatch;
            final Intent intent = new Intent(context, VoiceNoteActivity.class);
            intent.putExtra(EXTRA_DEVICE, device.getAddress());
            intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
            try {
                context.startActivity(intent);
            } catch (final RuntimeException e) {
                LOG.error("Voice note: Android refused to open the recording screen from the background", e);
            }
        } else {
            VoiceNoteService.stopRecording();
        }
    }

    /** 16-bit mono PCM -> a WAV file. */
    static byte[] wav(final byte[] pcm, final int rate) {
        final ByteBuffer b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + pcm.length);
        b.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        b.put("fmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16).putShort((short) 1).putShort((short) 1);
        b.putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16);
        b.put("data".getBytes(StandardCharsets.US_ASCII)).putInt(pcm.length);
        b.put(pcm);
        return b.array();
    }

    /** Root mean square of 16-bit little-endian PCM, 0..1. Exactly 0 = Android handed us silence. */
    static double rms(final byte[] pcm) {
        if (pcm.length < 2) return 0;
        final ByteBuffer b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN);
        double sum = 0;
        final int n = pcm.length / 2;
        for (int i = 0; i < n; i++) {
            final double v = b.getShort() / 32768.0;
            sum += v * v;
        }
        return Math.sqrt(sum / n);
    }

    /** @return the server's text; throws with the reason on any failure */
    static String transcribe(final byte[] wav) throws IOException, JSONException {
        final String url = orDefault(GBApplication.getPrefs().getString(PREF_URL, ""), BuildConfig.VOICE_NOTE_URL);
        final String token = orDefault(GBApplication.getPrefs().getString(PREF_TOKEN, ""), BuildConfig.VOICE_NOTE_TOKEN);
        if (url.isEmpty()) throw new IOException("no transcription server set (Settings, Voice note)");
        final HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(10_000);
            c.setReadTimeout(120_000);
            c.setDoOutput(true);
            c.setRequestMethod("POST");
            c.setRequestProperty("Content-Type", "audio/wav");
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("User-Agent", "Gadgetbridge/" + BuildConfig.VERSION_NAME);
            c.setFixedLengthStreamingMode(wav.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(wav);
            }
            final int code = c.getResponseCode();
            final InputStream in = code < 400 ? c.getInputStream() : c.getErrorStream();
            final String body = in == null ? "" : read(in);
            if (code != 200) throw new IOException("server answered " + code + ": " + body);
            final JSONObject o = new JSONObject(body);
            LOG.info("Voice note: {} s of audio transcribed in {} s, language {}, {} characters",
                    o.optDouble("audio_s"), o.optDouble("took_s"), o.optString("language"), o.getString("text").length());
            return o.getString("text");
        } finally {
            c.disconnect();
        }
    }

    /** A setting left empty means the build's default (ha-build.sh). */
    private static String orDefault(final String set, final String built) {
        return set == null || set.trim().isEmpty() ? built : set.trim();
    }

    private static String read(final InputStream in) throws IOException {
        try (InputStream i = in) {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            final byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    /** Shows [text] on the watch with this address. */
    static void showOnWatch(final String address, final String title, final String text) {
        GBDevice target = null;
        for (final GBDevice d : GBApplication.app().getDeviceManager().getDevices()) {
            if (d.getAddress().equalsIgnoreCase(address)) target = d;
        }
        if (target == null || !target.isInitialized()) {
            LOG.warn("Voice note: the watch is not connected, the text is not shown");
            return;
        }
        final NotificationSpec spec = new NotificationSpec();
        spec.title = title;
        spec.body = text;
        spec.sourceAppId = BuildConfig.APPLICATION_ID;
        spec.sourceName = "Voice note";
        spec.type = NotificationType.GADGETBRIDGE_TEXT_RECEIVER;
        GBApplication.deviceService(target).onNotification(spec);
    }
}
