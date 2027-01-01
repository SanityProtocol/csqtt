#!/usr/bin/env bash
# The core as a static library, on a Mac with Xcode: ios/core/iphoneos/libcsqtt_core.a, or iphonesimulator with "simulator".
set -euo pipefail
cd "$(dirname "$0")"
case "${1:-device}" in
device) target=aarch64-apple-ios place=iphoneos ;;
simulator) target=aarch64-apple-ios-sim place=iphonesimulator ;;
*) echo "usage: build-core.sh [device|simulator]" >&2; exit 2 ;;
esac
export IPHONEOS_DEPLOYMENT_TARGET=16.0
rust=$(sed -n 's/^rust-version = "\(.*\)"$/\1/p' ../rust-client/Cargo.toml)
rustup toolchain install "$rust" --profile minimal --target "$target" --no-self-update
(cd ../rust-client && cargo "+$rust" rustc --lib --release --locked --features ios --target "$target" --crate-type staticlib)
mkdir -p "core/$place"
cp "../rust-client/target/$target/release/libcsqtt_core.a" "core/$place/"
ls -l "core/$place"
