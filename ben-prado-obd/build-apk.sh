#!/usr/bin/env bash
# بناء APK يدوي بدون Gradle (يعمل دون اتصال بعد تجهيز الأدوات).
# المتطلبات: JDK 17 + Android SDK build-tools 34 + kotlinc في ../.android-build
# أو عيّن JAVA_HOME / ANDROID_HOME / KOTLINC_HOME بنفسك.
set -euo pipefail
cd "$(dirname "$0")"

TOOLS="${TOOLS:-$HOME/workspace/.android-build}"
export JAVA_HOME="${JAVA_HOME:-$TOOLS/jdk17}"
export PATH="$JAVA_HOME/bin:$PATH"
export ANDROID_HOME="${ANDROID_HOME:-$TOOLS/sdk}"
KOTLINC="${KOTLINC:-$TOOLS/kotlinc/bin/kotlinc}"
BT="$ANDROID_HOME/build-tools/34.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-34/android.jar"
OUT="app/build/manual"
# الإصدار من مصدره الواحد app/build.gradle (البناء الرسمي: build-apk.py)
VERSION_CODE=$(grep -oE "versionCode [0-9]+" app/build.gradle | grep -oE "[0-9]+")
VERSION_NAME=$(grep -oE "versionName '[^']+'" app/build.gradle | cut -d\' -f2)
mkdir -p "$OUT"

echo "== aapt2: الموارد والمانيفست =="
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml --rename-manifest-package com.benprado.obd "$OUT/res.zip" \
  --min-sdk-version 21 --target-sdk-version 34 --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"

echo "== kotlinc: ترجمة Kotlin =="
"$KOTLINC" -cp "$ANDROID_JAR" -jvm-target 1.8 -include-runtime \
  -d "$OUT/classes.jar" app/src/main/java/com/benprado/obd/*.kt

echo "== d8: تحويل إلى dex =="
"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 --output "$OUT" "$OUT/classes.jar"

echo "== تجميع APK =="
cp "$OUT/unsigned.apk" "$OUT/with-dex.apk"
(cd "$OUT" && zip -q with-dex.apk classes.dex)
"$BT/zipalign" -f 4 "$OUT/with-dex.apk" "$OUT/aligned.apk"

if [ ! -f "$OUT/debug.keystore" ]; then
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$OUT/debug.keystore" \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Ben Prado Debug,O=BenPrado,C=QA" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$OUT/debug.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$OUT/ben-prado.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify "$OUT/ben-prado.apk"
echo "تم: $OUT/ben-prado.apk"
ls -lh "$OUT/ben-prado.apk"
