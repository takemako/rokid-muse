#!/bin/sh
set -eu
cd "$(dirname "$0")"

python3 fetch-deps.py

JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
if [ ! -x "$JAVA_HOME/bin/javac" ]; then
    JAVA_HOME="$(/usr/libexec/java_home -v 17 2>/dev/null || /usr/libexec/java_home)"
fi
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$PATH"

SDK="${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}"
if [ ! -d "$SDK/platforms" ] && [ -d "$HOME/Library/Android/sdk/platforms" ]; then
    SDK="$HOME/Library/Android/sdk"
fi

PLATFORM_JAR="$(ls -1 "$SDK"/platforms/android-*/android.jar 2>/dev/null | sort -V | tail -n 1)"
BUILD_TOOLS="$(ls -1d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -n 1)"

if [ -z "$PLATFORM_JAR" ] || [ -z "$BUILD_TOOLS" ]; then
    echo "Error: Android SDK platform or build-tools not found under $SDK" >&2
    exit 1
fi

KEYSTORE="$(pwd)/debug.keystore"
if [ ! -f "$KEYSTORE" ]; then
    "$JAVA_HOME/bin/keytool" -genkeypair -v \
        -keystore "$KEYSTORE" \
        -storepass android -alias androiddebugkey -keypass android \
        -keyalg RSA -keysize 2048 -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

rm -rf build
mkdir -p build/gen build/classes build/dex build/compiled_res

"$BUILD_TOOLS/aapt2" compile --dir res -o build/compiled_res/res.zip
"$BUILD_TOOLS/aapt2" link \
    -o build/unsigned.apk \
    -I "$PLATFORM_JAR" \
    --manifest AndroidManifest.xml \
    --java build/gen \
    build/compiled_res/res.zip

DEPS="deps/okhttp-3.14.9.jar:deps/okio-1.17.2.jar:deps/bcprov-jdk18on-1.78.1.jar"

"$JAVA_HOME/bin/javac" \
    --release 8 \
    -encoding UTF-8 \
    -classpath "$PLATFORM_JAR:$DEPS" \
    -d build/classes \
    build/gen/com/takemako/rokidmuse/R.java \
    src/com/takemako/rokidmuse/*.java

"$BUILD_TOOLS/d8" \
    --min-api 26 \
    --lib "$PLATFORM_JAR" \
    --output build/dex \
    build/classes/com/takemako/rokidmuse/*.class \
    deps/okhttp-3.14.9.jar \
    deps/okio-1.17.2.jar \
    deps/bcprov-jdk18on-1.78.1.jar

(cd build/dex && zip -q -u ../unsigned.apk classes*.dex)

"$BUILD_TOOLS/zipalign" -f 4 build/unsigned.apk build/aligned.apk
"$BUILD_TOOLS/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-pass pass:android \
    --out build/rokid-muse.apk \
    build/aligned.apk
"$BUILD_TOOLS/apksigner" verify build/rokid-muse.apk

echo "Built APK: $(pwd)/build/rokid-muse.apk"
