#!/usr/bin/env bash
set -euo pipefail

root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
version=v1.14.7
sha=36c518d82febfc36a2ce65ab5557ab14948e9afa
work=$(mktemp -d "${TMPDIR:-/tmp}/nbox-libbox.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:?Set ANDROID_HOME}}
ndk_version=28.2.13676358
ndk=${ANDROID_NDK_HOME:-$sdk/ndk/$ndk_version}
test "$(sed -nE 's/^Pkg[.]Revision[[:space:]]*=[[:space:]]*([^[:space:]]+)[[:space:]]*$/\1/p' "$ndk/source.properties")" = "$ndk_version"
# Upstream prefers its own fixed NDK when multiple NDKs are installed. Give the
# official builder a view exposing only the tested NDK; do not patch its source.
mkdir -p "$work/sdk/ndk" "$work/source"
for path in licenses platforms build-tools platform-tools; do
    if [[ -d "$sdk/$path" ]]; then ln -s "$(realpath "$sdk/$path")" "$work/sdk/$path"; fi
done
ln -s "$(realpath "$ndk")" "$work/sdk/ndk/$ndk_version"
export ANDROID_HOME="$work/sdk" ANDROID_SDK_ROOT="$work/sdk" ANDROID_NDK_HOME="$work/sdk/ndk/$ndk_version"
git -C "$work/source" init -q
git -C "$work/source" fetch --depth=1 https://github.com/SagerNet/sing-box.git "refs/tags/$version:refs/tags/$version"
test "$(git -C "$work/source" rev-parse "$version^{commit}")" = "$sha"
git -C "$work/source" checkout -q --detach "$version"
cd "$work/source"
# The upstream builder locates its mobile tools under GOPATH/bin.
GOBIN="$(go env GOPATH)/bin" go install github.com/sagernet/gomobile/cmd/gomobile github.com/sagernet/gomobile/cmd/gobind
export PATH="$(go env GOPATH)/bin:$PATH"
gomobile init
go run ./cmd/internal/build_libbox -target android
install -D -m 0644 libbox.aar "$root/../app/libs/libbox.aar"
