#!/usr/bin/env bash
# ./gradlew <args...>, run once more when it failed on a download (card ci-cache). A repository that does not answer, answers
# an error, or says a plugin or library it serves is «not found» fails a build for a minute at times: CI's run of 2.6.0's
# a49780d died so in 21 s on the Kotlin Compose plugin. A failed test or compile is not run again: only Gradle's own words
# for a download that failed (below) start the second run. Inside the CI images, from the tree's root (ci/test.sh,
# ci/build-apk.sh, ci/third-party.sh mount ci/ at /ci).
set -uo pipefail
DOWNLOAD='Could not resolve all |Could not (resolve|find) [A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+|was not found in any of the following sources|Could not (GET|HEAD|download) |Downloading from https?://[^ ]+ failed|Exception in thread "main" java\.(io\.IOException|net\.)'
log=$(mktemp)
for try in 1 2; do
  ./gradlew "$@" 2>&1 | tee "$log"
  rc=${PIPESTATUS[0]}
  [ "$rc" != 0 ] && [ "$try" = 1 ] && grep -qE "$DOWNLOAD" "$log" || break
  echo "ci/gradle.sh: Gradle failed on a download; once more in 30 s" >&2
  sleep 30
done
rm -f "$log"
exit "$rc"
