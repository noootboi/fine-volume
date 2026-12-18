#!/usr/bin/env bash
# Builds an APK with the Android SDK's own tools (no Gradle, no downloads; jars in APP_DIR/libs are included).
# Usage: ci/build.sh APP_DIR OUT.apk VERSION_CODE VERSION_NAME KEYSTORE STOREPASS ALIAS
# APP_DIR holds AndroidManifest.xml, src/ and optionally res/.
set -euo pipefail
app="$(cd "$1" && pwd)"; out="$2"; vcode="$3"; vname="$4"; ks="$5"; pass="$6"; alias="$7"
bt="$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -n 1)"
plat="$(ls -d "$ANDROID_HOME"/platforms/android-* | grep -E 'android-[0-9]+$' | sort -V | tail -n 1)"
jar="$plat/android.jar"
echo "build-tools: $bt"; echo "platform: $plat"
work="$(mktemp -d)"
mkdir -p "$work/gen" "$work/classes" "$work/flat"
if [ -d "$app/res" ]; then
  "$bt/aapt2" compile --dir "$app/res" -o "$work/flat/res.zip"
  flat=("$work/flat/res.zip")
else
  flat=()
fi
"$bt/aapt2" link -o "$work/base.apk" -I "$jar" --manifest "$app/AndroidManifest.xml" \
  --java "$work/gen" --min-sdk-version 28 --target-sdk-version 36 \
  --version-code "$vcode" --version-name "$vname" --replace-version "${flat[@]}"
libs=()
if [ -d "$app/libs" ]; then libs=($(find "$app/libs" -name '*.jar' | sort)); fi
cp="$jar"; for l in "${libs[@]}"; do cp="$cp:$l"; done
javac -Xlint:deprecation --release 8 -classpath "$cp" -d "$work/classes" \
  $(find "$work/gen" "$app/src" -name '*.java')
"$bt/d8" --release --min-api 28 --lib "$jar" --output "$work" \
  $(find "$work/classes" -name '*.class') "${libs[@]}"
(cd "$work" && zip -q base.apk classes.dex)
"$bt/zipalign" -f -p 4 "$work/base.apk" "$work/aligned.apk"
"$bt/apksigner" sign --ks "$ks" --ks-pass "pass:$pass" --ks-key-alias "$alias" --out "$out" "$work/aligned.apk"
"$bt/apksigner" verify --print-certs "$out" | head -3
