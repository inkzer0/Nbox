#!/usr/bin/env bash
set -euo pipefail
tag=${1:?Pass the exact tag}
project=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
version=$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([0-9.]+)".*/\1/p' "$project/app/build.gradle.kts")
test -n "$version"
test "$tag" = "v$version"
commit=$(git -C "$project" rev-parse --verify "refs/tags/$tag^{commit}")
head=$(git -C "$project" rev-parse HEAD)
test "$commit" = "$head"
if [[ -n ${GITHUB_SHA:-} ]]; then test "$head" = "$GITHUB_SHA"; fi
