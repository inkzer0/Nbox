#!/usr/bin/env bash
set -euo pipefail
tag=${1:?Exact release tag required}
bash scripts/verify-tag.sh "$tag"
: "${RELEASE_KEYSTORE_BASE64:?Nbox signing keystore required}"
: "${KEYSTORE_PASS:?Signing store password required}"
: "${ALIAS_NAME:?Signing alias required}"
: "${ALIAS_PASS:?Signing key password required}"
export KEYSTORE_PATH="${RUNNER_TEMP:?}/nbox-release.p12"
trap 'rm -f "$KEYSTORE_PATH"' EXIT
(umask 077; printf '%s' "$RELEASE_KEYSTORE_BASE64" | base64 --decode > "$KEYSTORE_PATH")
unset RELEASE_KEYSTORE_BASE64
mkdir -p release-artifacts
for abi in arm64-v8a armeabi-v7a x86 x86_64; do
    ./gradlew :app:assembleRelease -PnboxAbi="$abi"
    apk=app/build/outputs/apk/release/app-release.apk
    bash scripts/verify-apk.sh "$apk" "$abi" release
    cp "$apk" "release-artifacts/Nbox-${tag#v}-$abi.apk"
done
git rev-parse HEAD > release-artifacts/source-commit.txt
(cd release-artifacts && sha256sum *.apk > SHA256SUMS)
