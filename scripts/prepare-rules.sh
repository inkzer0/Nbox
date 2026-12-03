#!/usr/bin/env bash
set -euo pipefail
root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
cli=${1:?Usage: prepare-rules.sh /path/to/official/sing-box}
"$cli" version | grep -Fx 'sing-box version 1.14.7' >/dev/null
temp=$(mktemp -d)
trap 'rm -rf -- "$temp"' EXIT
while read -r source revision; do
    [[ "$source" == geoip || "$source" == geosite ]]
    [[ "$revision" =~ ^[a-f0-9]{40}$ ]]
    repo="$temp/$source.git"
    git init -q --bare "$repo"
    git -C "$repo" fetch -q --depth=1 "https://github.com/SagerNet/sing-$source.git" "$revision"
    test "$(git -C "$repo" rev-parse FETCH_HEAD)" = "$revision"
    while read -r checksum filename; do
        [[ "$filename" == "$source-"*.srs ]] || continue
        git -C "$repo" show "$revision:$filename" > "$temp/$filename"
    done < "$root/rules.sha256"
done < "$root/rules-revisions.txt"
(cd "$temp" && sha256sum --check "$root/rules.sha256")
while read -r checksum filename; do
    "$cli" rule-set decompile "$temp/$filename" -o "$temp/$filename.json"
done < "$root/rules.sha256"
install -d "$root/../app/src/main/assets/rulesets"
install -m 0644 "$temp/"*.srs "$root/../app/src/main/assets/rulesets/"
