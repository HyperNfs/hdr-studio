#!/data/data/com.termux/files/usr/bin/bash
# Builds HDRStudio.apk with the raw Android tools (no Gradle, no full SDK).
set -e
cd "$(dirname "$0")"
AJ="libs/android-34/android.jar"
OUT=build
name="HDRStudio"
rm -rf "$OUT" gen
mkdir -p "$OUT/classes" "$OUT/dex" gen

echo "== icon"
java tools/MakeIcon.java res

echo "== java"
javac -nowarn --release 8 -classpath "$AJ" \
      -d "$OUT/classes" $(find src -name '*.java')

echo "== dex"
d8 --lib "$AJ" --min-api 29 --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

echo "== resources"
aapt2 compile --dir res -o "$OUT/res.zip"
aapt2 link -o "$OUT/base.apk" -I "$AJ" \
      --manifest AndroidManifest.xml -A assets \
      --min-sdk-version 29 --target-sdk-version 34 \
      --version-code "$(date +%s)" --version-name "1.8" \
      "$OUT/res.zip"

echo "== dex into apk"
python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unsigned.apk" <<'PY'
import sys, shutil, zipfile
src, dex, dst = sys.argv[1:4]
shutil.copyfile(src, dst)
with zipfile.ZipFile(dst, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
PY

echo "== sign"
[ -f debug.keystore ] || keytool -genkeypair -keystore debug.keystore -storepass android \
      -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=HDR Studio, O=HDR Studio, C=US" >/dev/null 2>&1
rm -f "$name.apk"
apksigner sign --ks debug.keystore --ks-key-alias androiddebugkey \
      --ks-pass pass:android --key-pass pass:android \
      --min-sdk-version 29 --v1-signing-enabled true --v2-signing-enabled true \
      --out "$name.apk" "$OUT/unsigned.apk"
apksigner verify --print-certs "$name.apk" | head -3
ls -lh "$name.apk"
