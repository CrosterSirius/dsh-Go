#!/usr/bin/env bash
# Lift the Android runtime bundle out of the matching upstream release APK.
#
# Building runtime/ from scratch downloads the Ubuntu base image from a mirror
# that is not always reachable from GitHub runners. The official APK already
# carries the exact same bytes, so take them from there and let
# tooling/check_runtime_bundle.py verify the manifest digests.
#
#   tooling/ci/fetch-runtime.sh [apk-path]
set -euo pipefail
ROOT=$(CDPATH= cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
APK=${1:-/tmp/upstream.apk}
URL=${UPSTREAM_APK_URL:-https://github.com/ccch1mneyyy/dsh-Go/releases/download/v1.5.0/dsh-go-1.5.0-arm64.apk}
ABI=arm64-v8a
OUT="$ROOT/runtime/out/$ABI"

if [[ ! -s $APK ]]; then
  echo "fetch-runtime: downloading $URL"
  curl -fL --retry 3 --retry-delay 5 -o "$APK" "$URL"
fi

rm -rf "$OUT/assets/runtime"
mkdir -p "$OUT/assets" "$OUT/jniLibs/$ABI"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
unzip -q "$APK" 'assets/runtime/*' -d "$tmp"
cp -a "$tmp/assets/runtime" "$OUT/assets/runtime"

python3 - "$APK" "$OUT" "$ABI" <<'PY'
import json, pathlib, sys, zipfile

apk, out, abi = sys.argv[1], pathlib.Path(sys.argv[2]), sys.argv[3]
manifest = json.loads((out / 'assets' / 'runtime' / 'manifest.json').read_text(encoding='utf-8'))
with zipfile.ZipFile(apk) as archive:
    for name in manifest['jniLibs']:
        (out / 'jniLibs' / abi / name).write_bytes(archive.read(f'lib/{abi}/{name}'))
print(f'fetch-runtime: {len(manifest["jniLibs"])} jniLibs, schema {manifest.get("schema")}')
PY
