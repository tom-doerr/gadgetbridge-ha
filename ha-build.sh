#!/bin/bash
# Builds the fork's debug app (nodomain.freeyourgadget.gadgetbridge.ha) and publishes it: gadgetbridge-ha.apk
# first, version.json last, into $GB_PUBLISH_DIR, served at GB_SELF_UPDATE_URL. The app does not install its own
# updates (it did until December 2026): a separate installer app on the phone watches version.json and installs
# a newer build over the running one. The app itself reads only watch-install.json (util/WatchFileOffer) and
# watch-alarms.json (util/WatchAlarmOffer) there.
# `ha-build.sh --no-publish` builds and tests only: the phone keeps its version.
#
# Machine details stay out of this public repo: they come from ~/.config/gadgetbridge-ha/build.env, e.g.
#   GB_SELF_UPDATE_URL=https://host.example.ts.net:8749   (the URL serving GB_PUBLISH_DIR)
#   GB_PUBLISH_DIR=$HOME/.local/share/gadgetbridge-ha/app
#   GB_STORE_FILE=$HOME/.config/gadgetbridge-ha/signing.keystore   (the key of the INSTALLED app)
#   GB_STORE_PASSWORD=... GB_KEY_ALIAS=... GB_KEY_PASSWORD=...
#   JAVA_HOME=... ANDROID_HOME=... GB_JDK_DIR=...   (toolchain: Gradle on 17, the app on 21)
#   GB_VOICE_NOTE_URL=http://host:port/transcribe GB_VOICE_NOTE_TOKEN=...   (optional: the voice note's server)
set -euo pipefail
cd "$(dirname "$0")"
# shellcheck source=/dev/null
source "${GB_BUILD_ENV:-$HOME/.config/gadgetbridge-ha/build.env}"
: "${GB_SELF_UPDATE_URL:?}" "${GB_PUBLISH_DIR:?}" "${GB_STORE_FILE:?}" "${GB_STORE_PASSWORD:?}" "${GB_KEY_ALIAS:?}" \
  "${GB_KEY_PASSWORD:?}" "${GB_JDK_DIR:?}" "${ANDROID_HOME:?}"
[ -f "$GB_STORE_FILE" ] || { echo "no signing key at $GB_STORE_FILE" >&2; exit 1; }

code=$(( ($(date +%s) - 1767225600) / 60 ))  # minutes since 2026-01-01: rises with every build
dirty=$(git diff --quiet && git diff --cached --quiet || echo "+dirty")
name="0.91.1-$(git rev-parse --short HEAD)$dirty"
systemd-run --user --scope -q -p MemoryMax=9G --nice=19 env ANDROID_HOME="$ANDROID_HOME" \
    ./gradlew --no-daemon --max-workers=4 -q \
    "-Dorg.gradle.java.installations.paths=$GB_JDK_DIR" "-Porg.gradle.java.installations.paths=$GB_JDK_DIR" \
    "-PgbVersionCode=$code" "-PgbVersionName=$name" "-PgbSelfUpdateUrl=$GB_SELF_UPDATE_URL" \
    "-PgbVoiceNoteUrl=${GB_VOICE_NOTE_URL:-}" "-PgbVoiceNoteToken=${GB_VOICE_NOTE_TOKEN:-}" \
    "-PgbStoreFile=$GB_STORE_FILE" "-PgbStorePassword=$GB_STORE_PASSWORD" \
    "-PgbKeyAlias=$GB_KEY_ALIAS" "-PgbKeyPassword=$GB_KEY_PASSWORD" \
    testMainlineDebugUnitTest --tests '*PostgresUploader*' --tests '*PostgresLogUploader*' --tests '*WatchFileOffer*' --tests '*VoiceNoteTest*' --tests '*WatchAlarmPlan*' assembleMainlineDebug
apk=app/build/outputs/apk/mainline/debug/app-mainline-debug.apk
if [ "${1:-}" = "--no-publish" ]; then
    echo "built $name ($code), not published: $apk"
    exit 0
fi
mkdir -p "$GB_PUBLISH_DIR"
cp "$apk" "$GB_PUBLISH_DIR/gadgetbridge-ha.apk.tmp"
mv "$GB_PUBLISH_DIR/gadgetbridge-ha.apk.tmp" "$GB_PUBLISH_DIR/gadgetbridge-ha.apk"
echo "built $(date '+%Y-%m-%d %H:%M'), version $name ($code)" > "$GB_PUBLISH_DIR/gadgetbridge-ha.txt"
printf '{"version_code": %d, "version_name": "%s", "built": "%s"}\n' "$code" "$name" "$(date -Iseconds)" \
    > "$GB_PUBLISH_DIR/version.json.tmp"
mv "$GB_PUBLISH_DIR/version.json.tmp" "$GB_PUBLISH_DIR/version.json"  # last: an app sees the version once the APK is there
cat "$GB_PUBLISH_DIR/gadgetbridge-ha.txt"
