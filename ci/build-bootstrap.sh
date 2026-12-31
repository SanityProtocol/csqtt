#!/usr/bin/env bash
# The one-line install's three release files (csqtt 2.6.1 item 9), from a source tree and the cores built from it:
#   ci/build-bootstrap.sh <source tree> <cores dir> <out dir>
# csqtt-run.sh and csqtt-inspect.sh are deploy-bundle/'s scripts as the app sends them (lib/marker.sh first); bootstrap.sh is the
# tree's template stamped with the version and the sha256 of those two, of the three cores and of the three root filesystems the
# app pins, so it installs these alone.
set -euo pipefail
SRC=$1 CORES=$2 OUT=$3
mkdir -p "$OUT"
sha() { sha256sum "$1" | cut -d' ' -f1; }
pin() { awk -v a="$1" '$1 == a {print $2}' "$SRC/deploy/src/main/resources/com/csqtt/deploy/run/rootfs.pins"; }
for s in run inspect; do cat "$SRC/deploy-bundle/lib/marker.sh" "$SRC/deploy-bundle/$s.sh" > "$OUT/csqtt-$s.sh"; done
VERSION=$(awk -F'"' '/^\[/{p=($0=="[package]")} p&&/^version = "/{print $2; exit}' "$SRC/rust-server/Cargo.toml")
sed -e "s/@VERSION@/$VERSION/" -e "s/@SHA_RUN@/$(sha "$OUT/csqtt-run.sh")/" -e "s/@SHA_INSPECT@/$(sha "$OUT/csqtt-inspect.sh")/" \
  -e "s/@SHA_AMD64@/$(sha "$CORES/csqtt-linux-amd64")/" -e "s/@SHA_ARM64@/$(sha "$CORES/csqtt-linux-arm64")/" \
  -e "s/@SHA_ARMV7@/$(sha "$CORES/csqtt-linux-armv7")/" \
  -e "s/@SHA_FS_AMD64@/$(pin amd64)/" -e "s/@SHA_FS_ARM64@/$(pin arm64)/" -e "s/@SHA_FS_ARMV7@/$(pin armv7)/" "$SRC/bootstrap.sh" > "$OUT/bootstrap.sh"
bash -n "$OUT/bootstrap.sh"
if grep -q '@[A-Z]' "$OUT/bootstrap.sh"; then echo "bootstrap.sh: a mark was not stamped" >&2; exit 1; fi
# the whole script is one argument of `bash -c`, and Linux takes 131071 bytes in one
[ "$(wc -c < "$OUT/bootstrap.sh")" -lt 100000 ] || { echo "bootstrap.sh is too long for bash -c" >&2; exit 1; }
echo "bootstrap.sh $VERSION: $(wc -c < "$OUT/bootstrap.sh") bytes"
