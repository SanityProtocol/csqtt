#!/usr/bin/env bash
# Run one test suite of a source tree inside the pinned CI images (M-159: every crate tested on every push).
# Usage: ci/test.sh <source tree> <server|client|app|deploy|bundle|e2e|third-party> [e2e only: a substring of the case names to run]
#   server: cargo test of rust-server for the target it ships on (x86_64 musl, built through zig like ci/build-server.sh)
#   client: cargo test of rust-client on the host target (its sni.rs includes the tree's root domains.txt)
#   app:    the Gradle unit tests (testDebugUnitTest; AGP 9 has no release unit-test task); among them the strings check
#           (StringsInResourcesTest: no text for the user in the one design's code, only in res/values/strings.xml)
#   deploy: deploy v3's engine and command line (pure JVM): :deploy's unit tests, which also run the bundle's POSIX half on
#           the image's sh (dash), then deploy-cli's installDist and one run of the laid-out command (bundle-check)
#   bundle: deploy-bundle/'s scripts: shellcheck on each, in the dialect its `shellcheck shell=` line names, BusyBox ash's
#           parser on the POSIX ones (`shell=dash`), which must run on whatever box inspect.sh meets, and lib/marker.sh run
#           under BusyBox ash against its expected output; and shellcheck on the one-line install, bootstrap.sh
#   e2e:    rust-client's #[ignore] end-to-end tests against a running server (ci/e2e-server.sh up); CSQTT_E2E_PEER (and
#           CSQTT_E2E_WEB, the other CSQTT_E2E_* knobs) are passed through, and the container shares the host network;
#           CSQTT_E2E_SERVER_LOG (ci/e2e-server.sh's LOG) is mounted read-only; E2E_NOCAPTURE=1 shows the cases'
#           output (a measurement's figures: card p3-server-gone's M1)
#   third-party: app/src/main/assets/THIRD-PARTY.txt is what the tree makes (ci/third-party.sh --check, card p3-third-party):
#           a moved dependency, licence text or rule without the regenerated list fails here
# A failing or non-compiling test exits non-zero. Outside e2e, tests marked #[ignore] (a TUN, a running server) stay out.
# Laptop knobs, as in ci/build-apk.sh: CSQTT_DOCKER_ARGS (e.g. "--network host"), CSQTT_GRADLE_HOME (a gradle.properties with
# the proxy), CSQTT_CARGO_REGISTRY (a kept registry cache), CSQTT_SHELLCHECK_IMAGE (the bundle suite's image). CI sets the two
# caches too, kept between its runs (.github/workflows/build.yml, card ci-cache).
set -euo pipefail
CI=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
SRC=$(cd "$1" && pwd); SUITE=$2; FILTER=${3:-}
case "$SUITE" in server|client|app|deploy|bundle|e2e|third-party) ;; *) echo "unknown suite: $SUITE" >&2; exit 2;; esac
# Every suite first holds the version a reader sees to the one the app and the server are built as: the READMEs' version
# line and «Что нового» / «What's new» heading and the changelogs' newest entry say app/build.gradle.kts `versionName`, and
# rust-server/Cargo.toml's `version` is the same (no VERSION file: all of them are rewritten together at a release). A tree
# from before these files (a manual `ref` run of an older source, 2.5.3's say) is not held to it, as the deploy steps skip
# it; a tree with one of them and not the other fails. A checkout with CRLF line ends (Windows) reads the same.
if [ -e "$SRC/CHANGELOG.md" ] || [ -e "$SRC/README.en.md" ]; then
  APPV=$(sed -n 's/\r$//; s/^ *versionName = "\([^"]*\)"$/\1/p' "$SRC/app/build.gradle.kts")
  SRVV=$(awk -F'"' '{sub(/\r$/, "")} /^\[/{p=($0=="[package]")} p&&/^version = "/{print $2; exit}' "$SRC/rust-server/Cargo.toml")
  [ -n "$APPV" ] && [ "$APPV" = "$SRVV" ] || { echo "version: app/build.gradle.kts versionName '$APPV', rust-server/Cargo.toml version '$SRVV'" >&2; exit 1; }
  for want in "README.md:<code>$APPV</code>" "README.md:**Что нового в $APPV**" "README.en.md:<code>$APPV</code>" \
    "README.en.md:**What's new in $APPV**"; do
    grep -qF -- "${want#*:}" "$SRC/${want%%:*}" || { echo "version: ${want%%:*} does not say ${want#*:} (the app and the server are $APPV)" >&2; exit 1; }
  done
  for f in CHANGELOG.md CHANGELOG.en.md; do
    case "$(grep -m1 '^## \[' "$SRC/$f" | tr -d '\r')" in "## [$APPV]" | "## [$APPV] "*) ;; *) echo "version: $f's newest entry is not ## [$APPV]" >&2; exit 1;; esac
  done
else
  echo "version: not checked: the tree has neither CHANGELOG.md nor README.en.md (a source from before them)" >&2
fi
[ "$SUITE" != third-party ] || exec "$CI/third-party.sh" --check "$SRC"
GRADLE_SHA256=2ab2958f2a1e51120c326cad6f385153bb11ee93b3c216c5fccebfdfbb7ec6cb    # gradle-9.4.1-bin.zip, as ci/build-apk.sh
SHELLCHECK_IMAGE=${CSQTT_SHELLCHECK_IMAGE:-koalaman/shellcheck-alpine:v0.11.0@sha256:9955be09ea7f0dbf7ae942ac1f2094355bb30d96fffba0ec09f5432207544002}
W=$(mktemp -d); trap 'rm -rf "$W"' EXIT
REG=${CSQTT_CARGO_REGISTRY:-$W/registry}; GH=${CSQTT_GRADLE_HOME:-$W/gradle-home}; mkdir -p "$REG" "$GH" "$W/src"
tar -C "$SRC" --exclude=./.git --exclude=./.build --exclude=./.campaign --exclude='./rust-*/target' --exclude=./app/build \
  --exclude=./deploy/build --exclude=./deploy-cli/build \
  -cf - . | tar -C "$W/src" -xf -
read -r -a XARGS <<< "${CSQTT_DOCKER_ARGS:-}"
if [ "$SUITE" = e2e ]; then
  [ -n "${CSQTT_E2E_PEER:-}" ] || { echo "e2e needs CSQTT_E2E_PEER (ci/e2e-server.sh up prints it)" >&2; exit 2; }
  XARGS=(--network host -e "E2E_FILTER=$FILTER" -e "E2E_NOCAPTURE=${E2E_NOCAPTURE:-}"); for v in $(compgen -e | grep '^CSQTT_E2E_' || true); do XARGS+=(-e "$v"); done
  # the server's log, read-only at the same path, for the cases that check the server's own lines (M-26)
  [ -z "${CSQTT_E2E_SERVER_LOG:-}" ] || XARGS+=(-v "$CSQTT_E2E_SERVER_LOG:$CSQTT_E2E_SERVER_LOG:ro")
fi
run() {  # run <image> <script>: the tree at /w/src, caches mounted, as the calling user
  docker run --rm --pull never ${XARGS[@]+"${XARGS[@]}"} -v "$W:/w" -v "$REG:/tmp/ch/registry" -v "$GH:/tmp/gh" -v "$CI:/ci:ro" \
    -e CARGO_HOME=/tmp/ch -e GRADLE_USER_HOME=/tmp/gh -u "$(id -u):$(id -g)" -e HOME=/tmp "$1" bash -c "$2"
}
case "$SUITE" in
server)
  # rust-server/.cargo/config.toml builds for x86_64 musl, whose C parts need a musl C compiler: the zig wrappers of
  # ci/build-server.sh (a plain `cargo test` fails with "failed to find tool x86_64-linux-musl-gcc").
  run "${CSQTT_SERVER_IMAGE:-csqtt-ci-server}" '
set -euo pipefail
T=x86_64-unknown-linux-musl; Z=x86_64-linux-musl; E=X86_64_UNKNOWN_LINUX_MUSL; C=x86_64_unknown_linux_musl; WR=/tmp/zw
mkdir -p $WR
printf "#!/usr/bin/env bash\nargs=(); for a in \"\$@\"; do [[ \"\$a\" == \"--target=$T\" ]] || args+=(\"\$a\"); done\nexec zig cc -target $Z \"\${args[@]}\"\n" > $WR/zigcc
printf "#!/usr/bin/env bash\nargs=(); for a in \"\$@\"; do [[ \"\$a\" == \"--target=$T\" ]] || args+=(\"\$a\"); done\nexec zig c++ -target $Z \"\${args[@]}\"\n" > $WR/zigcxx
printf "#!/usr/bin/env bash\nexec zig ar \"\$@\"\n" > $WR/zigar; chmod +x $WR/*
export CC_$C=$WR/zigcc CXX_$C=$WR/zigcxx AR_$C=$WR/zigar CARGO_TARGET_${E}_LINKER=$WR/zigcc ZIG_GLOBAL_CACHE_DIR=/tmp/zigcache
cd /w/src/rust-server && cargo +1.97.1 test --locked --release'
  ;;
client)
  run "${CSQTT_SERVER_IMAGE:-csqtt-ci-server}" 'set -euo pipefail; cd /w/src/rust-client && cargo +1.97.1 test --locked --release'
  ;;
e2e)
  # one at a time: the cases share the server, and the throughput case measures it
  run "${CSQTT_SERVER_IMAGE:-csqtt-ci-server}" 'set -euo pipefail; unset http_proxy https_proxy HTTP_PROXY HTTPS_PROXY all_proxy ALL_PROXY
cd /w/src/rust-client && cargo +1.97.1 test --locked --release -- --ignored --test-threads=1 ${E2E_NOCAPTURE:+--nocapture} ${E2E_FILTER:+"$E2E_FILTER"}'
  ;;
app|deploy)
  P="$W/src/gradle/wrapper/gradle-wrapper.properties"
  grep -q '^distributionUrl=.*gradle-9\.4\.1-bin\.zip$' "$P" || { echo "the tree wants another Gradle than 9.4.1; pin it here" >&2; exit 1; }
  sed -i '/^distributionSha256Sum=/d' "$P"; echo "distributionSha256Sum=$GRADLE_SHA256" >> "$P"
  if [ "$SUITE" = app ]; then TASKS=testDebugUnitTest; AFTER=true
  else
    TASKS=':deploy:test :deploy-cli:installDist'
    # the count from the JUnit reports (a test class Gradle never found would not fail the build), then the laid-out command
    AFTER="awk -F'\"' '/<testsuite /{for(i=1;i<NF;i++){if(\$i~/ tests=\$/)t+=\$(i+1);if(\$i~/ (failures|errors)=\$/)f+=\$(i+1);if(\$i~/ skipped=\$/)s+=\$(i+1)}} END{print \"deploy tests: \" t \" run, \" f \" failed, \" s \" skipped\"}' deploy/build/test-results/test/*.xml
deploy-cli/build/install/deploy-cli/bin/deploy-cli bundle-check"
    # the key tests make their keys with ssh-keygen, the reference for OpenSSH's formats, and ssh-keygen will not run as a
    # uid with no passwd entry (it looks its user up first): the image's passwd plus one line for the calling user
    docker run --rm --pull never "${CSQTT_ANDROID_IMAGE:-csqtt-ci-android}" cat /etc/passwd > "$W/passwd"
    printf 'ci:x:%s:%s:ci:/tmp:/bin/sh\n' "$(id -u)" "$(id -g)" >> "$W/passwd"
    XARGS+=(-v "$W/passwd:/etc/passwd:ro")
  fi
  run "${CSQTT_ANDROID_IMAGE:-csqtt-ci-android}" "
set -euo pipefail
cd /w/src && chmod +x gradlew && printf 'sdk.dir=%s\n' \"\$ANDROID_HOME\" > local.properties
/ci/gradle.sh --no-daemon --console=plain -I /ci/unsigned.init.gradle.kts $TASKS
$AFTER"
  ;;
bundle)
  # read-only, offline, as the calling user; the image is pinned by digest like every other input. It comes from Docker Hub,
  # which refuses a hosted runner's pulls at times: pulled first, once more after 30 s (card ci-cache)
  docker image inspect "$SHELLCHECK_IMAGE" >/dev/null 2>&1 || docker pull -q "$SHELLCHECK_IMAGE" >/dev/null \
    || { echo "bundle: pulling $SHELLCHECK_IMAGE failed; once more in 30 s" >&2; sleep 30; docker pull -q "$SHELLCHECK_IMAGE" >/dev/null; }
  docker run --rm --network none -u "$(id -u):$(id -g)" -v "$W/src/deploy-bundle:/b:ro" -v "$W/src:/s:ro" "$SHELLCHECK_IMAGE" sh -c '
set -eu
cd /b
[ ! -f /s/bootstrap.sh ] || shellcheck --severity=warning /s/bootstrap.sh
files=$(find . -type f -name "*.sh" | sort)
[ -n "$files" ] || { echo "deploy-bundle carries no script" >&2; exit 1; }
for f in $files; do
  shellcheck --severity=warning "$f"
  if grep -q "^# shellcheck shell=dash" "$f"; then busybox sh -n "$f"; fi
done
# the parser above passes some bash-isms; this runs the codec under BusyBox ash (the deploy suite runs it under dash)
got=$(busybox sh -c ". ./lib/marker.sh; csqtt_emit INV \"a|b\" 100% \"\$(printf \"l1\\nl2\\r\")\" \"п|р\" \"\"; csqtt_end")
want="CSQTT_INV|a%7Cb|100%25|l1%0Al2%0D|п%7Cр|
CSQTT_END|1"
[ "$got" = "$want" ] || { echo "lib/marker.sh under BusyBox ash printed:"; echo "$got"; exit 1; }
echo "bundle: $(echo "$files" | wc -l) scripts checked; marker.sh runs under BusyBox ash"'
  ;;
esac
