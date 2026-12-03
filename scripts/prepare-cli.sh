#!/usr/bin/env bash
set -euo pipefail
out=${1:?Output directory required}
mkdir -p "$out"
base=sing-box-1.14.7-linux-amd64
tarball="$out/$base.tar.gz"
curl --fail --location --silent --show-error "https://github.com/SagerNet/sing-box/releases/download/v1.14.7/$base.tar.gz" -o "$tarball"
printf '%s  %s\n' f75e976ec0159c7d4734708d66247303a3f5c923614aa37c5764bfd82e57b97a "$tarball" | sha256sum -c - >&2
tar -xzf "$tarball" -C "$out" "$base/sing-box"
printf '%s\n' "$out/$base/sing-box"
