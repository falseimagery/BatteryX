#!/usr/bin/env bash
# Offline unsigned release build for Linux / F-Droid using plain Android SDK tools (no Gradle).
# Output: BatteryX-unsigned.apk (zipaligned, unsigned) in the repository root.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MAIN="$ROOT/app/src/main"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$SDK" || ! -d "$SDK" ]]; then
    echo "Error: ANDROID_HOME (or ANDROID_SDK_ROOT) is not set to a valid Android SDK directory." >&2
    exit 1
fi

PLATFORM="${PLATFORM:-android-35}"
ANDROID_JAR="$SDK/platforms/$PLATFORM/android.jar"
if [[ ! -f "$ANDROID_JAR" ]]; then
    echo "Error: Android platform jar missing: $ANDROID_JAR" >&2
    exit 1
fi

if [[ -n "${BUILD_TOOLS:-}" ]]; then
    BT="$SDK/build-tools/$BUILD_TOOLS"
else
    LATEST_BT="$(ls -1 "$SDK/build-tools" 2>/dev/null | sort -V | tail -n 1 || true)"
    BT="$SDK/build-tools/$LATEST_BT"
fi
if [[ ! -x "$BT/aapt2" || ! -x "$BT/d8" || ! -x "$BT/zipalign" ]]; then
    echo "Error: Android SDK build-tools missing required binaries in: $BT" >&2
    exit 1
fi

OUT_APK="${1:-$ROOT/BatteryX-unsigned.apk}"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/batteryx-build.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT

mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex"

"$BT/aapt2" compile --dir "$MAIN/res" -o "$OUT/res.zip"
# Strip optional GitHub self-updater permissions and receiver so F-Droid builds remain 100% offline.
awk '
    /android\.permission\.(INTERNET|REQUEST_INSTALL_PACKAGES|UPDATE_PACKAGES_WITHOUT_USER_ACTION)/ { next }
    /<receiver/ { in_r = 1; buf = $0 "\n"; if ($0 ~ /\/>|<\/receiver>/) { if (buf !~ /UpdateReceiver/) printf "%s", buf; in_r = 0; buf = "" } next }
    in_r { buf = buf $0 "\n"; if ($0 ~ /\/>|<\/receiver>/) { if (buf !~ /UpdateReceiver/) printf "%s", buf; in_r = 0; buf = "" } next }
    { print }
' "$MAIN/AndroidManifest.xml" > "$OUT/AndroidManifest.xml"
"$BT/aapt2" link \
    -I "$ANDROID_JAR" \
    --manifest "$OUT/AndroidManifest.xml" \
    --java "$OUT/gen" \
    --min-sdk-version 26 \
    --target-sdk-version 35 \
    -o "$OUT/base.apk" \
    "$OUT/res.zip"

find "$MAIN/java" "$OUT/gen" -name '*.java' -print0 | sort -z | xargs -0 \
    javac -source 8 -target 8 -bootclasspath "$ANDROID_JAR" -encoding UTF-8 -Xlint:-options -d "$OUT/classes"

jar cf "$OUT/classes.jar" -C "$OUT/classes" .
"$BT/d8" --release --min-api 26 --lib "$ANDROID_JAR" --output "$OUT/dex" "$OUT/classes.jar"

cp "$OUT/base.apk" "$OUT/unaligned.apk"
if [[ -x "$BT/aapt" ]]; then
    (cd "$OUT/dex" && "$BT/aapt" add "../unaligned.apk" classes.dex >/dev/null)
elif command -v zip >/dev/null 2>&1; then
    (cd "$OUT/dex" && zip -q -u "../unaligned.apk" classes.dex)
else
    echo "Error: neither aapt nor zip is available to package classes.dex." >&2
    exit 1
fi

"$BT/zipalign" -p -f 4 "$OUT/unaligned.apk" "$OUT_APK"
echo "Built unsigned APK: $OUT_APK"
