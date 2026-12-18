#!/usr/bin/env bash
# Exercise refusal paths with a disposable index, never touching a tracked file.
set -euo pipefail
cd "$(dirname "$0")/.."
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT
./project check
./project hashes | sha256sum --check --quiet
expect_failure() {
    if "$@" > "$tmp/diagnostic" 2>&1; then
        echo "Expected rejection: $*" >&2
        exit 1
    fi
}
expect_failure ./project release "$tmp"
expect_failure ./project unknown
export GIT_INDEX_FILE="$tmp/index"
git read-tree HEAD
git update-index --chmod=-x sdk/build.sh
expect_failure ./project check
grep -q 'sdk/build.sh' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse HEAD:README.md),sdk/src/Unexpected.kt"
expect_failure ./project check
grep -q 'Unexpected.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --cacheinfo "100644,$(git rev-parse HEAD:README.md),sdk/AndroidManifest.xml"
expect_failure ./project check
grep -q 'AndroidManifest.xml' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse a5230a6eee98155a4bae172ee77af47254a149d6:CarLife-Phone-Lib/src/main/kotlin/carlife/phone/protocol/Protobuf.kt),CarLife-Phone-Lib/src/main/kotlin/carlife/phone/protocol/Protobuf.kt"
expect_failure ./project check
grep -q 'Protobuf.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse f2c82022477117def2add1a951dc475a4af4bcc7~1:CarLife-Phone-Lib/src/main/kotlin/carlife/phone/video/AnnexB.kt),CarLife-Phone-Lib/src/main/kotlin/carlife/phone/video/AnnexB.kt"
expect_failure ./project check
grep -q 'AnnexB.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse f2c82022477117def2add1a951dc475a4af4bcc7:CarLife-Phone-Lib/src/main/kotlin/carlife/phone/transport/StreamTransport.kt),CarLife-Phone-Lib/src/main/kotlin/carlife/phone/transport/StreamTransport.kt"
expect_failure ./project check
grep -q 'StreamTransport.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse 5bd048353eaed76e95c11bb082e5a92f2ad03e36:CarLife-Phone-Lib/src/main/kotlin/carlife/phone/video/VideoPacing.kt),CarLife-Phone-Lib/src/main/kotlin/carlife/phone/video/VideoPacing.kt"
expect_failure ./project check
grep -q 'VideoPacing.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse b001fe9fbb5179f00ba64978423bffe7bfcc4eff:CarLife-Phone-Lib/src/main/kotlin/carlife/phone/session/CarLifeSession.kt),CarLife-Phone-Lib/src/main/kotlin/carlife/phone/session/CarLifeSession.kt"
expect_failure ./project check
grep -q 'CarLifeSession.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse 366479678c230ec7fcd9d4595babc347508c20c5:sdk/src/Session.kt),sdk/src/Session.kt"
expect_failure ./project check
grep -q 'Session.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse 2d6639e1a7e543b538c2321958cd3f6dace60dfc:CarLife-Phone-Lib/src/main/kotlin/carlife/phone/session/CarLifeSession.kt),CarLife-Phone-Lib/src/main/kotlin/carlife/phone/session/CarLifeSession.kt"
expect_failure ./project check
grep -q 'CarLifeSession.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse 5636a71b146057c91f74a42ef69c852bf45d7f5f:CarLife-Phone-Lib/src/main/kotlin/carlife/phone/transport/StreamTransport.kt),CarLife-Phone-Lib/src/main/kotlin/carlife/phone/transport/StreamTransport.kt"
expect_failure ./project check
grep -q 'StreamTransport.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse 5636a71b146057c91f74a42ef69c852bf45d7f5f:CarLife-Phone-Lib/src/main/kotlin/carlife/phone/session/CarLifeSession.kt),CarLife-Phone-Lib/src/main/kotlin/carlife/phone/session/CarLifeSession.kt"
expect_failure ./project check
grep -q 'CarLifeSession.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse 8a5e5988a60d55fcd180d74f1e914093eb9293ae:sdk/src/Session.kt),sdk/src/Session.kt"
expect_failure ./project check
grep -q 'Session.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse 8a5e5988a60d55fcd180d74f1e914093eb9293ae:sdk/test/SessionTest.kt),sdk/test/SessionTest.kt"
expect_failure ./project check
grep -q 'SessionTest.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse 109b1f116ecda14e10d12021562168e5bb963033:sdk/src/Capture.kt),sdk/src/Capture.kt"
expect_failure ./project check
grep -q 'Capture.kt' "$tmp/diagnostic"
git read-tree HEAD
git update-index --add --cacheinfo "100644,$(git rev-parse 109b1f116ecda14e10d12021562168e5bb963033:sdk/test/AndroidTest.kt),sdk/test/AndroidTest.kt"
expect_failure ./project check
grep -q 'AndroidTest.kt' "$tmp/diagnostic"
echo 'Layout and superseded-original rejection checks passed'
