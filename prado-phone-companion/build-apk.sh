#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
TOOLS="$HOME/workspace/.android-build"
export JAVA_HOME="$TOOLS/jdk17"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$TOOLS/sdk/build-tools/34.0.0"
ANDROID_JAR="$TOOLS/sdk/platforms/android-34/android.jar"
OUT="app/build/manual"
mkdir -p "$OUT" "$HOME/workspace/your_files"

"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/unsigned.apk" -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  --min-sdk-version 24 --target-sdk-version 34 \
  --version-code 2 --version-name 2.0 \
  "$OUT/res.zip"

"$TOOLS/kotlinc/bin/kotlinc" -cp "$ANDROID_JAR" -jvm-target 1.8 -include-runtime \
  -d "$OUT/classes.jar" app/src/main/java/com/bndr/pradophone/*.kt

"$BT/d8" --lib "$ANDROID_JAR" --min-api 24 --output "$OUT" "$OUT/classes.jar"

cp "$OUT/unsigned.apk" "$OUT/with-dex.apk"
(cd "$OUT" && zip -q with-dex.apk classes.dex)
"$BT/zipalign" -f 4 "$OUT/with-dex.apk" "$OUT/aligned.apk"

if [ ! -f "$OUT/phone.keystore" ]; then
  keytool -genkeypair -keystore "$OUT/phone.keystore" \
    -storepass android -keypass android -alias pradophone \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Where is the Prado,O=Bndr,C=QA" >/dev/null 2>&1
fi
"$BT/apksigner" sign --ks "$OUT/phone.keystore" --ks-pass pass:android \
  --key-pass pass:android --out "$OUT/prado-phone-companion.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$OUT/prado-phone-companion.apk"
cp "$OUT/prado-phone-companion.apk" "$HOME/workspace/your_files/prado-phone-companion.apk"
ls -lh "$HOME/workspace/your_files/prado-phone-companion.apk"
