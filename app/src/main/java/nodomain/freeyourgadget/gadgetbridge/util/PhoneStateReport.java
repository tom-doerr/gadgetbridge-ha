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

import android.Manifest;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.os.Build;
import android.os.Parcelable;
import android.os.PowerManager;

import androidx.core.content.ContextCompat;
import androidx.core.location.LocationManagerCompat;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import nodomain.freeyourgadget.gadgetbridge.BuildConfig;
import nodomain.freeyourgadget.gadgetbridge.GBApplication;
import nodomain.freeyourgadget.gadgetbridge.devices.DeviceCoordinator;
import nodomain.freeyourgadget.gadgetbridge.impl.GBDevice;

/**
 * Text for {@link PostgresLogUploader}: one line per Bluetooth pairing or link event, and a snapshot of what
 * decides whether a watch can be found, paired and connected (permissions, location, Android's paired
 * devices, the app's devices and what each can do).
 */
final class PhoneStateReport {
    private PhoneStateReport() {
    }

    /** The Bluetooth broadcasts worth recording. A pairing's passkey is deliberately not among them. */
    static IntentFilter bluetoothEvents() {
        final IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
        filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        filter.addAction(BluetoothDevice.ACTION_FOUND);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(BluetoothDevice.ACTION_UUID);
        return filter;
    }

    /** True for the events after which the snapshot has changed. */
    static boolean changesSnapshot(final String action) {
        return BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)
                || BluetoothAdapter.ACTION_STATE_CHANGED.equals(action);
    }

    static String describe(final Intent intent) {
        final String action = intent.getAction();
        final StringBuilder text = new StringBuilder(action.substring(action.lastIndexOf('.') + 1));
        final Parcelable extra = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        if (extra instanceof BluetoothDevice) {
            text.append(' ').append(describe((BluetoothDevice) extra));
        }
        if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
            text.append(" bond ")
                    .append(bondName(intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)))
                    .append(" -> ").append(bondName(intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)));
            final int reason = intent.getIntExtra("android.bluetooth.device.extra.REASON", -1);
            if (reason != -1) {
                text.append(" reason=").append(unbondReasonName(reason));
            }
        } else if (BluetoothDevice.ACTION_FOUND.equals(action)) {
            text.append(" foundName=").append(intent.getStringExtra(BluetoothDevice.EXTRA_NAME))
                    .append(" rssi=").append(intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE));
            final Parcelable deviceClass = intent.getParcelableExtra(BluetoothDevice.EXTRA_CLASS);
            if (deviceClass instanceof BluetoothClass) {
                text.append(" class=").append(deviceClass);
            }
        } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
            text.append(" adapter ")
                    .append(adapterStateName(intent.getIntExtra(BluetoothAdapter.EXTRA_PREVIOUS_STATE, -1)))
                    .append(" -> ").append(adapterStateName(intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)));
        } else if (BluetoothDevice.ACTION_UUID.equals(action)) {
            final Parcelable[] uuids = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID);
            text.append(" uuids=");
            if (uuids == null) {
                text.append("none");
            } else {
                for (final Parcelable uuid : uuids) {
                    text.append(uuid).append(' ');
                }
            }
        }
        final int transport = intent.getIntExtra("android.bluetooth.device.extra.TRANSPORT", -1);
        if (transport != -1) {
            text.append(" transport=").append(transportName(transport));
        }
        return text.toString();
    }

    private static String describe(final BluetoothDevice device) {
        final StringBuilder text = new StringBuilder(device.getAddress());
        try {
            text.append(" \"").append(device.getName()).append("\" type=").append(deviceTypeName(device.getType()))
                    .append(" bond=").append(bondName(device.getBondState()));
        } catch (final SecurityException e) {
            text.append(" (no Bluetooth permission)");
        }
        return text.toString();
    }

    static String snapshot(final Context context) {
        final StringBuilder text = new StringBuilder();
        text.append("app ").append(BuildConfig.VERSION_NAME).append(" (").append(BuildConfig.VERSION_CODE)
                .append("), Android SDK ").append(Build.VERSION.SDK_INT).append(", patch ")
                .append(Build.VERSION.SECURITY_PATCH).append('\n');

        final List<String> permissions = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT);
            permissions.add(Manifest.permission.BLUETOOTH_SCAN);
        }
        permissions.add(Manifest.permission.ACCESS_FINE_LOCATION);
        permissions.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        text.append("permissions:");
        for (final String permission : permissions) {
            final boolean granted =
                    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED;
            text.append(' ').append(permission.substring(permission.lastIndexOf('.') + 1)).append('=')
                    .append(granted ? "granted" : "DENIED");
        }
        text.append('\n');

        final LocationManager location = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        final PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        text.append("location ")
                .append(location != null && LocationManagerCompat.isLocationEnabled(location) ? "on" : "OFF")
                .append(", battery optimization ")
                .append(power != null && power.isIgnoringBatteryOptimizations(context.getPackageName())
                        ? "exempt" : "APPLIED")
                .append('\n');
        // the app no longer installs its own updates: whoever installed this build installs the next one silently,
        // anybody else needs a tap
        String installer;
        try {
            installer = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                    ? context.getPackageManager().getInstallSourceInfo(context.getPackageName()).getInstallingPackageName()
                    : context.getPackageManager().getInstallerPackageName(context.getPackageName());
        } catch (final android.content.pm.PackageManager.NameNotFoundException e) {  // handled: said in the report
            installer = "unknown (" + e + ")";
        }
        text.append("updates: this build was installed by ").append(installer == null ? "nobody on record" : installer)
                .append('\n');

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // why the app's process ended the last times: a crash, Android, an update, the user
            final ActivityManager activity = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            final SimpleDateFormat time = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT);
            text.append("last process exits:\n");
            for (final ApplicationExitInfo exit : activity.getHistoricalProcessExitReasons(null, 0, 5)) {
                text.append("  ").append(time.format(new Date(exit.getTimestamp()))).append(' ')
                        .append(exitReasonName(exit.getReason())).append(" status=").append(exit.getStatus())
                        .append(" importance=").append(exit.getImportance())
                        .append(" \"").append(exit.getDescription()).append("\"\n");
            }
        }

        final BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            text.append("bluetooth: no adapter\n");
        } else {
            try {
                text.append("bluetooth ").append(adapterStateName(adapter.getState())).append(", name \"")
                        .append(adapter.getName()).append("\", discovering=").append(adapter.isDiscovering())
                        .append("\nandroid paired devices:\n");
                for (final BluetoothDevice device : adapter.getBondedDevices()) {
                    text.append("  ").append(describe(device)).append(" connected=").append(isConnected(device))
                            .append('\n');
                }
            } catch (final SecurityException e) {
                text.append("bluetooth: no permission to read the adapter\n");
            }
        }

        text.append("gadgetbridge devices:\n");
        for (final GBDevice device : GBApplication.app().getDeviceManager().getDevices()) {
            text.append("  ").append(device.getAddress()).append(" \"").append(device.getName()).append("\" ")
                    .append(device.getType()).append(" state=").append(device.getState());
            if (adapter != null) {
                try {
                    final BluetoothDevice remote = adapter.getRemoteDevice(device.getAddress());
                    text.append(" androidBond=").append(bondName(remote.getBondState()))
                            .append(" androidConnected=").append(isConnected(remote));
                } catch (final IllegalArgumentException | SecurityException e) {
                    text.append(" androidBond=unreadable(").append(e.getClass().getSimpleName()).append(')');
                }
            }
            if (device.isInitialized()) {
                // what the watch reported about itself when it connected
                final DeviceCoordinator coordinator = device.getDeviceCoordinator();
                text.append(" firmware=").append(device.getFirmwareVersion())
                        .append(" canInstallApps=").append(coordinator.supportsAppsManagement(device))
                        .append(" canInstallWatchfaces=").append(coordinator.supportsWatchfaceManagement(device))
                        .append(" canFlash=").append(coordinator.supportsFlashing(device));
            }
            text.append('\n');
        }
        return text.toString();
    }

    /** BluetoothDevice.isConnected() is a hidden API: "unknown" when the platform refuses the call. */
    private static String isConnected(final BluetoothDevice device) {
        try {
            return String.valueOf(device.getClass().getMethod("isConnected").invoke(device));
        } catch (final Exception e) {
            return "unknown";
        }
    }

    /** ApplicationExitInfo.REASON_* */
    static String exitReasonName(final int reason) {
        final String[] names = {"UNKNOWN", "EXIT_SELF", "SIGNALED", "LOW_MEMORY", "CRASH", "CRASH_NATIVE", "ANR",
                "INITIALIZATION_FAILURE", "PERMISSION_CHANGE", "EXCESSIVE_RESOURCE_USAGE", "USER_REQUESTED",
                "USER_STOPPED", "DEPENDENCY_DIED", "OTHER", "FREEZER", "PACKAGE_STATE_CHANGE", "PACKAGE_UPDATED"};
        return reason >= 0 && reason < names.length ? names[reason] : String.valueOf(reason);
    }

    static String bondName(final int state) {
        switch (state) {
            case BluetoothDevice.BOND_NONE: return "none";
            case BluetoothDevice.BOND_BONDING: return "bonding";
            case BluetoothDevice.BOND_BONDED: return "bonded";
            default: return String.valueOf(state);
        }
    }

    /** Android's hidden BluetoothDevice.UNBOND_REASON_* values: why a pairing ended without a bond. */
    static String unbondReasonName(final int reason) {
        switch (reason) {
            case 1: return "AUTH_FAILED";
            case 2: return "AUTH_REJECTED";
            case 3: return "AUTH_CANCELED";
            case 4: return "REMOTE_DEVICE_DOWN";
            case 5: return "DISCOVERY_IN_PROGRESS";
            case 6: return "AUTH_TIMEOUT";
            case 7: return "REPEATED_ATTEMPTS";
            case 8: return "REMOTE_AUTH_CANCELED";
            case 9: return "REMOVED";
            default: return String.valueOf(reason);
        }
    }

    static String transportName(final int transport) {
        return transport == 1 ? "classic" : transport == 2 ? "le" : String.valueOf(transport);
    }

    private static String deviceTypeName(final int type) {
        switch (type) {
            case BluetoothDevice.DEVICE_TYPE_CLASSIC: return "classic";
            case BluetoothDevice.DEVICE_TYPE_LE: return "le";
            case BluetoothDevice.DEVICE_TYPE_DUAL: return "dual";
            default: return "unknown";
        }
    }

    private static String adapterStateName(final int state) {
        switch (state) {
            case BluetoothAdapter.STATE_OFF: return "off";
            case BluetoothAdapter.STATE_TURNING_ON: return "turning-on";
            case BluetoothAdapter.STATE_ON: return "on";
            case BluetoothAdapter.STATE_TURNING_OFF: return "turning-off";
            default: return String.valueOf(state);
        }
    }
}
