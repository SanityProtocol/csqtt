#!/usr/bin/env bash
# Make app/src/main/assets/THIRD-PARTY.txt from a source tree, inside the pinned CI images (card p3-third-party).
# Usage: ci/third-party.sh [--check] <source tree>
#        ci/third-party.sh --csq-socks <out file> <source tree>    csq-socks' list (fork card G): rust-client for x86_64 Linux
#                                                                    and Windows, step 2 alone (ci/third-party.py --program)
#   1. csqtt-ci-android: :app:thirdPartyAndroid (ci/third-party.gradle.kts, applied by ci/third-party.init.gradle.kts for this
#      run alone: card p3-lint-script), the app's release dependencies with their POMs'
#      licences and their archives' licence files;
#   2. csqtt-ci-server: `cargo fetch` of both crates (their sources hold the licence files), then ci/third-party.py, which reads
#      them with `cargo metadata`, Rust 1.97.1's notices (share/doc/rust/COPYRIGHT-library.html) and musl's (Zig's copy).
# The file is written into the tree: commit it with the change that moved a dependency. --check writes nothing and fails when
# the tree's file is not what the tree makes (ci/test.sh's `third-party` suite, CI's test job).
# Laptop knobs, as in ci/test.sh: CSQTT_DOCKER_ARGS, CSQTT_GRADLE_HOME, CSQTT_CARGO_REGISTRY.
set -euo pipefail
CI=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
CHECK=0; [ "${1:-}" != --check ] || { CHECK=1; shift; }
SOCKS=; if [ "${1:-}" = --csq-socks ]; then SOCKS=$(readlink -f "${2:?usage: ci/third-party.sh --csq-socks <out file> <source tree>}"); shift 2; fi
SRC=$(cd "${1:?usage: ci/third-party.sh [--check] <source tree>}" && pwd)
GRADLE_SHA256=2ab2958f2a1e51120c326cad6f385153bb11ee93b3c216c5fccebfdfbb7ec6cb    # gradle-9.4.1-bin.zip, as ci/build-apk.sh
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
REG=${CSQTT_CARGO_REGISTRY:-$W/registry}; GH=${CSQTT_GRADLE_HOME:-$W/gradle-home}; mkdir -p "$REG" "$GH" "$W/src" "$W/out"
tar -C "$SRC" --exclude=./.git --exclude=./.build --exclude=./.campaign --exclude='./rust-*/target' --exclude=./app/build \
  --exclude=./deploy/build --exclude=./deploy-cli/build -cf - . | tar -C "$W/src" -xf -
read -r -a XARGS <<< "${CSQTT_DOCKER_ARGS:-}"
run() {  # run <image> <script>: the tree at /w/src, caches mounted, as the calling user
  docker run --rm --pull never ${XARGS[@]+"${XARGS[@]}"} -v "$W:/w" -v "$REG:/tmp/ch/registry" -v "$GH:/tmp/gh" -v "$CI:/ci:ro" \
    -e CARGO_HOME=/tmp/ch -e GRADLE_USER_HOME=/tmp/gh -u "$(id -u):$(id -g)" -e HOME=/tmp "$1" bash -c "$2"
}
if [ -n "$SOCKS" ]; then
  run "${CSQTT_SERVER_IMAGE:-csqtt-ci-server}" '
set -euo pipefail
(cd /w/src/rust-client && cargo +1.97.1 fetch --locked -q)
DOC=$(rustc +1.97.1 --print sysroot)/share/doc/rust/COPYRIGHT-library.html
cd /w/src && PATH=$(dirname "$(rustup which --toolchain 1.97.1 cargo)"):$PATH python3 /ci/third-party.py --program csq-socks \
  --out /w/out/csq-socks-THIRD-PARTY.txt /w/src "$DOC"'
  install -m 0644 "$W/out/csq-socks-THIRD-PARTY.txt" "$SOCKS"; exit 0
fi
P="$W/src/gradle/wrapper/gradle-wrapper.properties"
grep -q '^distributionUrl=.*gradle-9\.4\.1-bin\.zip$' "$P" || { echo "the tree wants another Gradle than 9.4.1; pin it here" >&2; exit 1; }
sed -i '/^distributionSha256Sum=/d' "$P"; echo "distributionSha256Sum=$GRADLE_SHA256" >> "$P"
run "${CSQTT_ANDROID_IMAGE:-csqtt-ci-android}" "
set -euo pipefail
cd /w/src && chmod +x gradlew && printf 'sdk.dir=%s\n' \"\$ANDROID_HOME\" > local.properties
/ci/gradle.sh --no-daemon --console=plain -q -I /ci/unsigned.init.gradle.kts -I /ci/third-party.init.gradle.kts :app:thirdPartyAndroid
cp app/build/third-party/android.json /w/out/"
run "${CSQTT_SERVER_IMAGE:-csqtt-ci-server}" '
set -euo pipefail
for d in rust-client rust-server; do (cd /w/src/$d && cargo +1.97.1 fetch --locked -q); done
DOC=$(rustc +1.97.1 --print sysroot)/share/doc/rust/COPYRIGHT-library.html
MUSL=$(zig env | sed -n "s/^ *\.lib_dir = \"\(.*\)\",$/\1/p")/libc/musl/COPYRIGHT
cd /w/src && PATH=$(dirname "$(rustup which --toolchain 1.97.1 cargo)"):$PATH python3 /ci/third-party.py /w/src /w/out/android.json "$DOC" "$MUSL"'
OUT=app/src/main/assets/THIRD-PARTY.txt
if [ "$CHECK" = 1 ]; then
  cmp -s "$W/src/$OUT" "$SRC/$OUT" && { echo "third-party: $OUT is what the tree makes"; exit 0; }
  diff -u "$SRC/$OUT" "$W/src/$OUT" | head -40 >&2 || true
  echo "third-party: $OUT is stale: run ci/third-party.sh . and commit it" >&2; exit 1
fi
install -m 0644 "$W/src/$OUT" "$SRC/$OUT"
