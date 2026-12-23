#!/bin/sh
set -eu
cd "$(dirname "$0")"

PKG="com.takemako.rokidmuse"
APK="build/rokid-muse.apk"
CFG_FILE="${MUSE_SDK_CONFIG:-$HOME/.config/muse-gadgets/sdkconfig.sdk_token}"

if [ ! -f "$APK" ]; then
    echo "APK not found; building first..."
    ./build.sh
fi

echo "==> Installing $APK to Rokid Glasses..."
adb install -r "$APK"

echo "==> Granting runtime permissions..."
for PERM in \
    android.permission.RECORD_AUDIO \
    android.permission.BLUETOOTH_ADVERTISE \
    android.permission.BLUETOOTH_CONNECT \
    android.permission.BLUETOOTH_SCAN; do
    adb shell pm grant "$PKG" "$PERM" 2>/dev/null || true
done

if [ -f "$CFG_FILE" ]; then
    echo "==> Syncing local Muse SDK token and Sakura AppRun TTS config securely to app-private storage..."
    python3 - "$CFG_FILE" "$PKG" <<'PY'
import json, re, subprocess, sys

cfg_path, pkg = sys.argv[1], sys.argv[2]
vals = {}
with open(cfg_path, "r", encoding="utf-8") as f:
    for line in f:
        m = re.match(r'^([A-Z0-9_]+)=(.+)$', line.strip())
        if m:
            vals[m.group(1)] = m.group(2).strip().strip('"')

sdk_token = vals.get("CONFIG_GADGET_SDK_TOKEN", "")
tts_url = vals.get("CONFIG_MUSE_LOCAL_TTS_URL", "")
tts_key = vals.get("CONFIG_MUSE_LOCAL_TTS_KEY", "")

def push_private(filename, content_bytes):
    proc = subprocess.run(
        ["adb", "shell", f"run-as {pkg} sh -c 'mkdir -p files && cat > files/{filename} && chmod 600 files/{filename}'"],
        input=content_bytes,
        check=True,
    )

if sdk_token:
    push_private("sdk-token", sdk_token.encode("utf-8"))
    print("  - sdk-token synced (len=%d)" % len(sdk_token))

if tts_url:
    tts_json = json.dumps({"url": tts_url, "key": tts_key}).encode("utf-8")
    push_private("tts-config.json", tts_json)
    print("  - tts-config.json synced (url_len=%d, key_len=%d)" % (len(tts_url), len(tts_key)))
PY
else
    echo "Warning: $CFG_FILE not found; SDK token and TTS config not synced."
fi

echo "==> Launching Muse on Rokid Glasses..."
adb shell am start -n "$PKG/.MainActivity"
echo "Done!"
