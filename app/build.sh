#!/bin/bash
# Builds io.github.adyachenko.wallpapers ("Обои") without Gradle: aapt2 -> javac -> d8 -> zipalign -> apksigner.
#   ./build.sh            signed by the release key -> build/wallpapers.apk
#   ./build.sh --dev-key  signed by a throwaway key made in build/ -> build/wallpapers-dev.apk (CI: it does not
#                         update an installed release copy)
# The release key: WALLPAPERS_KEYSTORE (default ~/.config/car-wallpapers/release.keystore, alias wallpapers), its
# password from WALLPAPERS_KEYSTORE_PASS or the macOS keychain item car-wallpapers-release-keystore; the signed APK
# must carry the certificate RELEASE_CERT. versionCode and versionName come from AndroidManifest.xml. The default
# catalog address: site.sh (required for the release key, a placeholder is fine for --dev-key). The SDK and the
# JDK: sdk.sh. build/ is recreated.
set -euo pipefail
cd "$(dirname "$0")"

DEV=
case "${1:-}" in
    "") ;;
    --dev-key) DEV=1 ;;
    *) echo "usage: $0 [--dev-key]" >&2; exit 2 ;;
esac

# SHA-256 of the release signing certificate, as apksigner verify --print-certs shows it.
RELEASE_CERT=1896123b728facb62e8271594a73e28228b06a671b4ea6b31dfbd7e5fcd971eb
. ./sdk.sh
. ./site.sh
OUT=build

rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/res" "$OUT/gen"
write_site "$OUT/gen" ${DEV:+optional}

"$BT/aapt2" compile --dir res -o "$OUT/res/res.zip"
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml "$OUT/res/res.zip" \
    --min-sdk-version 28 --target-sdk-version 28 --java "$OUT/gen" -o "$OUT/base.apk"
javac -Xlint:all,-options -Werror -source 8 -target 8 -bootclasspath "$JAR:$BT/core-lambda-stubs.jar" \
    -encoding UTF-8 -d "$OUT/classes" $(find src "$OUT/gen" -name '*.java')
"$BT/d8" --min-api 28 --lib "$JAR" --output "$OUT/dex" $(find "$OUT/classes" -name '*.class')

cp "$OUT/base.apk" "$OUT/unsigned.apk"
zip -qj "$OUT/unsigned.apk" "$OUT/dex/classes.dex"
"$BT/zipalign" -f -p 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

if [ -n "$DEV" ]; then
    # A new key on every build: nothing to keep secret, and the APK never passes for the release one.
    DEV_PASS=$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')
    export DEV_PASS
    keytool -genkeypair -keystore "$OUT/dev.keystore" -storetype PKCS12 -storepass:env DEV_PASS -alias wallpapers \
        -keyalg RSA -keysize 2048 -validity 365 -dname "CN=Wallpapers dev"
    "$BT/apksigner" sign --ks "$OUT/dev.keystore" --ks-key-alias wallpapers --ks-pass env:DEV_PASS \
        --out "$OUT/wallpapers-dev.apk" "$OUT/aligned.apk"
    "$BT/apksigner" verify "$OUT/wallpapers-dev.apk"
    echo "$OUT/wallpapers-dev.apk"
    exit 0
fi

KS="${WALLPAPERS_KEYSTORE:-$HOME/.config/car-wallpapers/release.keystore}"
if [ ! -f "$KS" ]; then
    echo "release keystore $KS is missing (WALLPAPERS_KEYSTORE)" >&2
    exit 1
fi
if [ -z "${WALLPAPERS_KEYSTORE_PASS:-}" ]; then
    WALLPAPERS_KEYSTORE_PASS=$(security find-generic-password -s car-wallpapers-release-keystore -a wallpapers -w \
        2>/dev/null) || {
        echo "no WALLPAPERS_KEYSTORE_PASS and no keychain item car-wallpapers-release-keystore" >&2
        exit 1
    }
fi
export WALLPAPERS_KEYSTORE_PASS
"$BT/apksigner" sign --ks "$KS" --ks-key-alias wallpapers --ks-pass env:WALLPAPERS_KEYSTORE_PASS \
    --out "$OUT/wallpapers.apk" "$OUT/aligned.apk"
# An APK signed by another key does not update the installed app: never ship one by mistake.
"$BT/apksigner" verify --print-certs "$OUT/wallpapers.apk" | grep -q "SHA-256 digest: $RELEASE_CERT" || {
    echo "$KS is not the release key (certificate SHA-256 $RELEASE_CERT)" >&2
    rm -f "$OUT/wallpapers.apk"
    exit 1
}
echo "$OUT/wallpapers.apk"
