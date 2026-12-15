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

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Locale;

import nodomain.freeyourgadget.gadgetbridge.R;

/** Records one voice note (see {@link VoiceNote}) in a foreground service of type microphone. */
public class VoiceNoteService extends Service {
    private static final Logger LOG = LoggerFactory.getLogger(VoiceNoteService.class);
    private static final int NOTIFICATION_ID = 4711;
    private static volatile boolean recording;
    private static volatile boolean stopAsked;

    static void stopRecording() {
        if (!recording) LOG.info("Voice note: stop from the watch, but nothing is recording");
        stopAsked = true;
    }

    @Nullable
    @Override
    public IBinder onBind(final Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(final Intent intent, final int flags, final int startId) {
        final Notification n = new NotificationCompat.Builder(this, GB.NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Voice note")
                .setContentText("Recording; stop Find Phone on the watch to send it")
                .setOngoing(true)
                .build();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIFICATION_ID, n);
            }
        } catch (final RuntimeException e) {
            LOG.error("Voice note: Android refused the microphone service", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        final String address = intent == null ? null : intent.getStringExtra(VoiceNote.EXTRA_DEVICE);
        if (recording) {
            LOG.info("Voice note: already recording");
            return START_NOT_STICKY;
        }
        recording = true;
        stopAsked = false;
        new Thread(() -> {
            try {
                run(address);
            } catch (final Exception e) {
                LOG.error("Voice note failed", e);
                if (address != null) VoiceNote.showOnWatch(address, "Voice note failed", String.valueOf(e.getMessage()));
            } finally {
                recording = false;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }, "voice-note").start();
        return START_NOT_STICKY;
    }

    @SuppressLint("MissingPermission")  // VoiceNoteActivity starts this service only with RECORD_AUDIO granted
    private void run(@Nullable final String address) throws Exception {
        final AudioManager audio = getSystemService(AudioManager.class);
        final AudioDeviceInfo watch = address == null ? null : useWatchMic(audio, address);
        final int min = AudioRecord.getMinBufferSize(VoiceNote.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        final AudioRecord rec = new AudioRecord(
                watch != null ? MediaRecorder.AudioSource.VOICE_COMMUNICATION : MediaRecorder.AudioSource.MIC,
                VoiceNote.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 8192));
        final ByteArrayOutputStream pcm = new ByteArrayOutputStream();
        boolean autoStopped = false;
        try {
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("the microphone did not open");
            if (watch != null) {
                for (final AudioDeviceInfo in : audio.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                    if (in.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && address.equalsIgnoreCase(in.getAddress())) {
                        rec.setPreferredDevice(in);
                    }
                }
            }
            rec.startRecording();
            if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException("recording did not start");
            final long start = SystemClock.elapsedRealtime();
            final byte[] buf = new byte[3200];  // 0.1 s
            boolean routeLogged = false;
            while (!stopAsked) {
                if (SystemClock.elapsedRealtime() - start > VoiceNote.MAX_SECONDS * 1000L) {
                    autoStopped = true;
                    break;
                }
                final int n = rec.read(buf, 0, buf.length);
                if (n < 0) throw new IllegalStateException("reading the microphone failed: " + n);
                pcm.write(buf, 0, n);
                if (!routeLogged && pcm.size() > 6400) {
                    final AudioDeviceInfo routed = rec.getRoutedDevice();
                    LOG.info("Voice note: recording from {}", routed == null ? "an unknown microphone" : describe(routed));
                    routeLogged = true;
                }
            }
        } finally {
            if (rec.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) rec.stop();
            rec.release();
            if (watch != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.clearCommunicationDevice();
        }
        if (autoStopped) {
            LOG.info("Voice note: {} s reached, stopping Find Phone on the watch", VoiceNote.MAX_SECONDS);
            final Runnable stop = VoiceNote.stopOnWatch;
            if (stop != null) stop.run();
        }
        final byte[] data = pcm.toByteArray();
        final double level = VoiceNote.rms(data);
        final double seconds = data.length / 2.0 / VoiceNote.SAMPLE_RATE;
        LOG.info("Voice note: {} s recorded from the {} microphone, level {}", String.format(Locale.ROOT, "%.1f", seconds),
                watch != null ? "watch's" : "phone's", String.format(Locale.ROOT, "%.4f", level));
        if (seconds < 0.5) throw new IllegalStateException("under half a second recorded");
        if (level == 0) throw new IllegalStateException("Android gave only silence (microphone blocked in the background?)");
        final String text = VoiceNote.transcribe(VoiceNote.wav(data, VoiceNote.SAMPLE_RATE));
        if (address != null) VoiceNote.showOnWatch(address, "Voice note", text.isEmpty() ? "(nothing understood)" : text);
    }

    /** Routes the recording to the watch's hands-free microphone; null = the watch is not offered, use the phone's. */
    @Nullable
    private AudioDeviceInfo useWatchMic(final AudioManager audio, final String address) throws InterruptedException {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            LOG.info("Voice note: Android {} cannot pick the watch's microphone, using the phone's", Build.VERSION.SDK_INT);
            return null;
        }
        final List<AudioDeviceInfo> devices = audio.getAvailableCommunicationDevices();
        final StringBuilder seen = new StringBuilder();
        AudioDeviceInfo watch = null;
        for (final AudioDeviceInfo d : devices) {
            seen.append(seen.length() == 0 ? "" : ", ").append(describe(d));
            if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && address.equalsIgnoreCase(d.getAddress())) watch = d;
        }
        LOG.info("Voice note: Android offers these for voice: {}", seen);
        if (watch == null) {
            LOG.info("Voice note: the watch is not among them (no hands-free link now), using the phone's microphone");
            return null;
        }
        if (!audio.setCommunicationDevice(watch)) {
            LOG.warn("Voice note: Android refused to route voice to the watch, using the phone's microphone");
            return null;
        }
        final long until = SystemClock.elapsedRealtime() + 4000;
        while (SystemClock.elapsedRealtime() < until) {
            final AudioDeviceInfo now = audio.getCommunicationDevice();
            if (now != null && now.getId() == watch.getId()) {
                LOG.info("Voice note: voice routed to the watch");
                return watch;
            }
            Thread.sleep(100);
        }
        LOG.warn("Voice note: the watch did not take the hands-free audio link within 4 s, using the phone's microphone");
        audio.clearCommunicationDevice();
        return null;
    }

    private static String describe(final AudioDeviceInfo d) {
        return d.getProductName() + " (type " + d.getType() + (d.getAddress().isEmpty() ? "" : ", " + d.getAddress()) + ")";
    }
}
