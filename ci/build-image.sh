#!/usr/bin/env bash
# Build one CI image: ci/build-image.sh <server|android>  →  csqtt-ci-server or csqtt-ci-android (card ci-cache).
# - server: its base image (rust:1-bookworm, pinned by digest: the same bytes from either registry) comes from public ECR's
#   copy of Docker Hub's library first. Docker Hub refuses a hosted runner's pulls at times («429 Too Many Requests»: twice
#   running in 2.6.0's week); ECR rate-limits too, so the second build takes it from Docker Hub.
# - android: built FROM csqtt-ci-server, which must be here already: without it docker would look for that name on Docker Hub.
# - A failed build runs once more after 30 s, whatever failed: an image build downloads and checks what it downloaded, and
#   the layers it finished are kept, so the second run starts again at the step that failed.
set -euo pipefail
CI=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
case "${1:-}" in
server) FROM=(public.ecr.aws/docker/library docker.io/library) ;;   # BASE_REGISTRY of the first build, then of the second
android)
  docker image inspect csqtt-ci-server >/dev/null 2>&1 \
    || { echo "csqtt-ci-server: image not built (its step failed), and csqtt-ci-android is built on it" >&2; exit 1; }
  FROM=("" "") ;;
*) echo "usage: ci/build-image.sh <server|android>" >&2; exit 2 ;;
esac
for i in 0 1; do
  if [ "$i" = 1 ]; then
    echo "ci/build-image.sh: csqtt-ci-$1 did not build; once more in 30 s${FROM[1]:+, its base from ${FROM[1]}}" >&2; sleep 30
  fi
  docker build ${FROM[$i]:+--build-arg "BASE_REGISTRY=${FROM[$i]}"} -t "csqtt-ci-$1" -f "$CI/Dockerfile.$1" "$CI" && exit 0
done
exit 1
