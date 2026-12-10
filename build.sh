#!/bin/bash
# Builds the app and the files of its page (docs/: served by GitHub Pages, where the app looks for updates).
#   bash build.sh            run in WSL (JDK 17); the Android SDK's Windows tools are used through WSL's interop
# Needs: SDK (build-tools 35.0.0, platform 35) and the release key, both outside this repository:
#   DICTATE_SDK      default /mnt/d/Github/thor-npu-tools/sdk
#   DICTATE_SIGNING  default /mnt/d/Github/thor-npu-tools/dictate-signing   (release.jks + password.txt; made on first build)
set -euo pipefail
cd "$(dirname "$0")"
SDK=${DICTATE_SDK:-/mnt/d/Github/thor-npu-tools/sdk}
KEY=${DICTATE_SIGNING:-/mnt/d/Github/thor-npu-tools/dictate-signing}
BT=$SDK/build-tools/35.0.0; JAR=$SDK/platforms/android-35/android.jar
CODE=$(sed -n 1p version.txt); NAME=$(sed -n 2p version.txt)
w() { wslpath -w "$1"; }

if [ ! -f "$KEY/release.jks" ]; then
  mkdir -p "$KEY"; head -c 24 /dev/urandom | base64 | tr -d '/+=' > "$KEY/password.txt"
  keytool -genkeypair -keystore "$KEY/release.jks" -storepass "$(cat "$KEY/password.txt")" -alias dictate -keyalg RSA -keysize 3072 \
    -validity 10950 -dname "CN=Dictate" > /dev/null
  echo "made a new release key in $KEY: keep a copy, updates need the same key"
fi

O=app/out; rm -rf $O; mkdir -p $O/gen $O/classes $O/dex
"$BT/aapt2.exe" compile --dir "$(w app/res)" -o "$(w $O)\\res.zip"
"$BT/aapt2.exe" link -o "$(w $O)\\base.apk" -I "$(w "$JAR")" --manifest "$(w app/AndroidManifest.xml)" -A "$(w app/assets)" \
  --min-sdk-version 31 --target-sdk-version 34 --version-code "$CODE" --version-name "$NAME" --java "$(w $O/gen)" "$(w $O)\\res.zip"
javac -nowarn --release 11 -cp "$JAR" -d $O/classes $(find app/src $O/gen -name '*.java')
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 31 --lib "$JAR" --output $O/dex $(find $O/classes -name '*.class')
(cd $O/dex && zip -q -j ../base.apk classes.dex)
(cd app && zip -q -r out/base.apk lib)        # the recogniser's native libraries (see native/build-native.sh)
"$BT/zipalign.exe" -f 4 "$(w $O)\\base.apk" "$(w $O)\\aligned.apk"
java -jar "$BT/lib/apksigner.jar" sign --ks "$KEY/release.jks" --ks-pass "file:$KEY/password.txt" --ks-key-alias dictate \
  --out $O/dictate.apk $O/aligned.apk
java -jar "$BT/lib/apksigner.jar" verify $O/dictate.apk

mkdir -p docs; cp $O/dictate.apk docs/dictate.apk
SHA=$(sha256sum docs/dictate.apk | cut -c1-64)
printf '{"versionCode": %s, "versionName": "%s", "apk": "dictate.apk", "sha256": "%s"}\n' "$CODE" "$NAME" "$SHA" > docs/version.json
sed -e "s/@NAME@/$NAME/g" -e "s/@SHA@/$SHA/g" site/index.html > docs/index.html
touch docs/.nojekyll
echo "built Dictate $NAME (code $CODE): docs/dictate.apk $(stat -c %s docs/dictate.apk) bytes, sha256 $SHA"
