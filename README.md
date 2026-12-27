# Gadgetbridge HA

A fork of [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge) that uploads
watch sensor data to **Home Assistant** and to **PostgreSQL**.

Upstream Gadgetbridge deliberately ships without the `INTERNET` permission — keeping your
health data on the device is a core part of its design. This fork breaks that rule on
purpose, so it is a permanent divergence rather than something that could be merged
upstream. If you do not want your watch data leaving the phone, use upstream Gadgetbridge.

Developed against a **Huawei Watch GT 6 Pro**; the upload hooks sit in the Huawei sync
path, so other vendors are not wired up.

## What it adds

### Home Assistant

After each sync, the newest value per metric is pushed to Home Assistant's built-in
`POST /api/states/<entity_id>` REST API. No custom component or add-on is required.
Entities are named `sensor.<prefix>_<metric>`, and each carries the true measurement
time in the `sample_timestamp` / `sample_timestamp_unix` attributes.

Metrics: `heart_rate`, `resting_heart_rate`, `oxygen_saturation`, `steps`, `distance`,
`calories`, `hrv_rmssd`, `skin_temperature`, `stress`, `stress_level`, `sleep_score`,
`sleep_efficiency`, `sleep_latency_min`, `sleep_avg_hrv`, `sleep_avg_breath_rate`,
`sleep_avg_spo2`, `sleep_avg_heart_rate`, `sleep_snore_freq`, `sleep_duration`,
`sleep_apnea_level`.

Because HA timestamps a state change when it arrives, its recorder history shows upload
time rather than measurement time, and intermediate samples in a batch are not kept.
Use the PostgreSQL sink if you want the real series.

**Setup** — Settings → *Home Assistant upload*:

| Field | Value |
|---|---|
| URL | e.g. `http://homeassistant.local:8123` (an IP is more robust than a hostname if the phone's DNS varies) |
| Token | HA → your user (bottom-left) → *Security* → *Long-lived access tokens* → *Create token* |
| Entity prefix | default `gadgetbridge_huawei` |

### PostgreSQL

The full sample history — including the high-volume series that do not fit HA's sensor
model — is batch-upserted into one long-format table:

```sql
gadgetbridge_samples (device_address text, metric text, sample_ts timestamptz,
                      value double precision, unit text,
                      primary key (device_address, metric, sample_ts))
```

The table and its `(metric, sample_ts)` index are created automatically on first run.
Beyond the HA metrics above this also stores `raw_intensity`, the per-minute
`sleep_stage` timeline, `sleep_deep_part`, and workout data (`workout_heart_rate`,
`workout_speed`, `workout_step_rate`, `workout_cadence`, plus per-workout summaries).

Arterial stiffness results (dictionary class 400017, watches with that capability) are not
decoded yet, so they go up as received: `ecg_pwv_<type>_<tag>` (the double, for an 8-byte
value), `..._length`, `..._raw` (one row per byte, `sample_ts` = the record's start + the
byte's index in ms) and `ecg_pwv_duration_s`. The class syncs last, and a watch that does not
answer it within 30 s is skipped, so it cannot hold up the other data.

A persisted per-source cursor walks the history in 30-day windows, capped per run, so
the first syncs backfill everything without blocking the phone and later syncs stay
incremental. Inserts use `ON CONFLICT DO NOTHING`, so re-runs are idempotent.

**Setup** — Settings → *PostgreSQL upload*: JDBC URL
(`jdbc:postgresql://host:5432/dbname`), user, password, table name. The server must
accept connections from the phone.

The long format keeps Grafana panels to one query each:

```sql
SELECT sample_ts AS time, value FROM gadgetbridge_samples
WHERE metric = 'hrv_rmssd' ORDER BY 1;
```

### Remote debugging through PostgreSQL

With the PostgreSQL upload on, the app also sends its own log to the table
`<table name>_log` (default `gadgetbridge_samples_log`), so a problem on the phone can be
read from the database without touching the phone. Unlike the sample upload this needs no
connected watch: it is meant for the case where the watch will not pair or connect.

| Row | What it holds |
|---|---|
| the app's log lines | `level`, `logger`, `message` (with the stack trace of an error) |
| `logger = 'bluetooth-event'` | Android's pairing and link events: bond state changes with the reason a pairing failed, link up/down, what a classic scan found |
| `logger = 'snapshot'` | app version, permissions, location on/off, battery optimization, Android's paired devices, the app's devices with their state and what each can install; written at app start, after a pairing event and after an error |

Settings → *PostgreSQL upload* → *Debug log upload* picks how much is sent: **Off**,
**Scanning, pairing and connecting** (default: everything at INFO and above, plus the
debug lines of scanning and pairing) or **Everything** (all debug lines, including the
data exchanged with the watch, which can hold notification text).

Lines are sent about 15 s after they are written. While the database is unreachable up to
20,000 lines wait in memory and the upload retries with a growing delay (30 s to 15 min).
Rows older than 30 days are deleted. Every role that may read the samples table is granted
`SELECT` on the log table when the app creates it.

```sql
SELECT ts, level, logger, message FROM gadgetbridge_samples_log
WHERE ts > now() - interval '15 minutes' ORDER BY ts, seq;
```

### Files for the watch from the update server

A watch face or watch app can be installed without touching the phone. Put the file next to
`version.json` on the update server together with `watch-install.json`:

```json
{"file": "my-face.hwt", "sha256": "<sha256 of the file, hex>"}
```

At its next check (when the app is opened, after a watch fetch, and every few minutes while the
debug log upload is on) the app downloads the file, checks the hash and sends it to the connected watch,
as the install screen's Install button would. Each hash is handled once; publish a changed file
to send again. The app's log says what happened, including the watch's answer.

### Alarms for the watch from the update server

Alarms can be set on the watch without touching the phone (Huawei watches that report their
alarm list). Put `watch-alarms.json` next to `version.json`: the whole list of alarms wanted on
the watch.

```json
{"alarms": [
  {"id": "call", "title": "Call the dentist", "at": "2026-12-25T08:30:00+01:00"},
  {"id": "pills", "title": "Pills", "time": "07:15", "days": ["mon", "tue", "wed", "thu", "fri"]}
]}
```

`at` rings once at that moment; `time` + `days` rings every such day in the watch's local time.
The app reads the list at the same checks as `watch-install.json`, and at once when it receives

```
am broadcast --user 0 -p nodomain.freeyourgadget.gadgetbridge.ha \
  -a nodomain.freeyourgadget.gadgetbridge.command.CHECK_OFFERS
```

(Home Assistant's companion app can send that broadcast: `command_broadcast_intent` with
`intent_package_name` and `intent_action`.) The broadcast also makes the app read the watch's alarm
list and write it to the log (`… alarm list: slot 0 06:00 once off "Alarm"; …`), which answers
"which alarms does the watch hold right now". What the app does with the server's list:

- It first reads the watch's own alarm list. A new alarm goes into an unused slot. A watch without
  one lends the slot of its last switched-off one-time alarm (a spent alarm): that alarm is put back
  as it was once the server's alarm is over or dropped. Alarms that are switched on, repeating
  alarms, and alarms of its own that were changed on the watch are never touched; if no slot can be
  had, the log says so (`no-slot`).
- After the watch has answered, the list is read again. The log line
  `Watch alarm <id>: confirmed - …` is written only when the watch's list shows the alarm switched
  on; `refused`, `missed`, `no-slot`, `gone`, `waiting`, `removed` and `done` are the other outcomes.
- A watch alarm has a time of day and no date. An `at` alarm is sent once its moment is the next
  such time of day, and never after it has passed (so it cannot ring a day late).
- An alarm dropped from the list is taken off the watch. A one-time alarm's slot is freed after its
  time once the watch shows it switched off.
- No `watch-alarms.json` on the server leaves everything as it is; `{"alarms": []}` takes the
  app's alarms off the watch.

## Building

Standard Gadgetbridge build (`./gradlew assembleMainlineDebug`), with two fork-specific
constraints:

- **`minSdk` is 26** (upstream: 23), because the PostgreSQL JDBC driver needs it.
- **pgjdbc is pinned to 42.2.8.** Releases from 42.2.9 onward call
  `java.lang.management.ManagementFactory` on every connect, which Android does not
  ship, producing `NoClassDefFoundError`. Do not bump this without re-testing on device.

Debug builds use the application ID suffix `.ha` and are labelled *Gadgetbridge HA* with
a purple icon, so the fork installs alongside a stock Gadgetbridge instead of replacing
it. Note that only one app can hold the watch's Bluetooth connection at a time — if both
are installed and running they will fight over it, so disable the one you are not using.

Uploads run after each sync. A sync can be triggered externally with:

```
am broadcast --user 0 -p nodomain.freeyourgadget.gadgetbridge.ha \
  -a nodomain.freeyourgadget.gadgetbridge.command.ACTIVITY_SYNC
```

(requires *Intent API* → *Allow activity sync via intents* in settings)

## Credit and licence

All of the hard work — the Bluetooth protocol reverse engineering that makes any of this
possible — belongs to the [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge)
project and its contributors. This fork only adds two upload sinks on top.

Licensed under the **GNU Affero General Public License v3.0**, the same licence as
upstream. See [LICENSE](LICENSE); artwork terms are in [LICENSE.artwork](LICENSE.artwork).
