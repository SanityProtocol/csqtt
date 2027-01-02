#!/usr/bin/env bash
# Makes app/src/main/assets/<id>.loan.apk from this folder's manifest. Needed again only when the manifest or the key changes.
# ANDROID_HOME; KEYSTORE_FILE, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD: csqtt's own. APP_ID: another application id of csqtt's.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
id=${APP_ID:-net.sanityprotocol.csqtt}
out=${1:-$here/../app/src/main/assets/$id.loan.apk}
tools=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
android=$(ls -d "$ANDROID_HOME"/platforms/*/android.jar | sort -V | tail -1)
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
sed "s/net\.sanityprotocol\.csqtt/$id/g" "$here/AndroidManifest.xml" > "$work/AndroidManifest.xml"
"$tools/aapt2" link -o "$work/plain.apk" -I "$android" --manifest "$work/AndroidManifest.xml"
"$tools/zipalign" -f 4 "$work/plain.apk" "$work/aligned.apk"
"$tools/apksigner" sign --ks "$KEYSTORE_FILE" --ks-pass env:KEYSTORE_PASSWORD --ks-key-alias "$KEY_ALIAS" --key-pass env:KEY_PASSWORD \
  --v1-signing-enabled false --v4-signing-enabled false --out "$out" "$work/aligned.apk"
"$tools/apksigner" verify --min-sdk-version 33 "$out"
