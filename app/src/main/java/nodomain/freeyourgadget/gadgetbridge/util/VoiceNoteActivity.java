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

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Invisible: it exists only so the app is visible for a moment, which Android requires before a service may use the
 * microphone. Asks for the microphone permission when it is missing, starts {@link VoiceNoteService}, closes.
 */
public class VoiceNoteActivity extends Activity {
    private static final Logger LOG = LoggerFactory.getLogger(VoiceNoteActivity.class);
    private static final int REQUEST = 41;
    private boolean started;

    @Override
    protected void onCreate(final Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);  // a sleeping screen = not visible = no microphone for the service
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            LOG.warn("Voice note: asking for the microphone permission");
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST);
        }
    }

    // the service starts from onResume: only a resumed (visible) activity lets it use the microphone
    @Override
    protected void onResume() {
        super.onResume();
        if (!started && checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            started = true;
            begin();
        }
    }

    @Override
    public void onRequestPermissionsResult(final int requestCode, final String[] permissions, final int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED) {
            LOG.error("Voice note: microphone permission refused, nothing recorded");
            finish();
        }
    }

    private void begin() {
        final Intent service = new Intent(this, VoiceNoteService.class);
        service.putExtra(VoiceNote.EXTRA_DEVICE, getIntent().getStringExtra(VoiceNote.EXTRA_DEVICE));
        try {
            startForegroundService(service);
        } catch (final RuntimeException e) {
            LOG.error("Voice note: Android refused the recording service", e);
        }
        finish();
        overridePendingTransition(0, 0);
    }
}
