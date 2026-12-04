#!/usr/bin/env bash
set -euo pipefail
apk=${1:?Pass the APK path}
abi=${2:-all}
mode=${3:-debug}
tools=${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.1
base=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
version=$(sed -nE 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"([0-9.]+)".*/\1/p' "$base/app/build.gradle.kts")
if [[ "$mode" == preview ]]; then
    version=${4:?Pass the expected preview version}
fi
code=$(sed -nE 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*([0-9]+).*/\1/p' "$base/app/build.gradle.kts")
if [[ "$mode" == release ]]; then
    package=io.github.inkzer0.nbox
    expected=$(tr -d '[:space:]' < "$base/scripts/release-certificate.sha256")
    details=$("$tools/apksigner" verify --print-certs "$apk")
    fingerprint=$(sed -nE 's/^Signer #1 certificate SHA-256 digest: ([a-fA-F0-9]+)$/\1/p' <<<"$details")
    test "${fingerprint,,}" = "$expected"
    [[ "$details" != *"Signer #2 certificate"* ]]
else
    package=io.github.inkzer0.nbox.rewrite
    "$tools/apksigner" verify "$apk"
fi
"$tools/zipalign" -c -P 16 -v 4 "$apk" >/dev/null
info=$("$tools/aapt" dump badging "$apk")
grep -F "package: name='$package' versionCode='$code' versionName='$version'" <<<"$info"
grep -F "sdkVersion:'29'" <<<"$info"
grep -F "application-label:'Nbox'" <<<"$info"
if [[ "$mode" == preview || "$mode" == release ]]; then
    if grep -q '^application-debuggable' <<<"$info"; then
        echo 'Published builds must not be debuggable' >&2
        exit 1
    fi
fi
python3 - "$apk" "$abi" <<'PY'
from pathlib import Path
import subprocess, sys, tempfile, zipfile
apk, abi = sys.argv[1:]
expected = {'arm64-v8a', 'armeabi-v7a', 'x86', 'x86_64'} if abi == 'all' else {abi}
with tempfile.TemporaryDirectory() as temp, zipfile.ZipFile(apk) as z:
    paths = z.namelist()
    assert len(paths) == len(set(paths)), 'Duplicate ZIP paths'
    libraries = [p for p in paths if p.startswith('lib/') and p.endswith('.so')]
    assert {p.split('/')[1] for p in libraries} == expected, libraries
    for target in expected:
        assert f'lib/{target}/libbox.so' in paths
    for p in libraries:
        target = p.split('/')[1]
        if target not in {'arm64-v8a', 'x86_64'}:
            continue
        local = Path(z.extract(p, temp))
        output = subprocess.check_output(['readelf', '-lW', local], text=True)
        loads = [int(line.split()[-1], 16) for line in output.splitlines() if line.lstrip().startswith('LOAD ')]
        assert loads and all(alignment >= 16384 for alignment in loads), (p, loads)
    assert len([p for p in paths if p.startswith('assets/rulesets/') and p.endswith('.srs')]) == 7
    assert not any(p.endswith(('geoip.db', 'geosite.db', 'libcore.so')) for p in paths)
PY
