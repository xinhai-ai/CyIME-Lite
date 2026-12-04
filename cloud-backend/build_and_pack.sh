#!/usr/bin/env bash
set -euo pipefail

# Build libcyime_cloud.so + standalone HTTP server + Huawei Cloud FunctionGraph deployment zip(s).
# Usage:
#   ./build_and_pack.sh                 # build .so + server + pack fg-both.zip (Tongbian + Zhiyi-feather)
#   ./build_and_pack.sh tongbian        # pack only Hanzhang Tongbian (~42 MB zip, fits 256MB RAM)
#   ./build_and_pack.sh zhiyi           # pack only Zhiyi-feather ONNX (~45 MB zip, fits 256MB RAM)
#   ./build_and_pack.sh both            # pack both models (~85 MB zip, upload via OBS, fits 512MB RAM)

MODE="${1:-both}"
ROOT="$(cd "$(dirname "$0")" && pwd)"
DIST="$ROOT/dist"
CACHE="$ROOT/.cache"
mkdir -p "$DIST" "$CACHE"

echo "==> [1/4] Compiling libcyime_cloud.so & cyime_cloud_server (C++17 -O3 + runtime AVX2/FMA)"
if [ -n "${ZIG_BIN:-}" ] && [ -x "$ZIG_BIN" ]; then
  echo "    Using Zig cross-compiler targeting x86_64-linux-gnu.2.27 (manylinux_2_27 portable)"
  "$ZIG_BIN" c++ -target x86_64-linux-gnu.2.27 -O3 -std=c++17 -fPIC -shared \
    -fvisibility=hidden \
    "$ROOT/src/cyime_cloud.cpp" -o "$DIST/libcyime_cloud.so" -pthread -ldl
  "$ZIG_BIN" c++ -target x86_64-linux-gnu.2.27 -O3 -std=c++17 \
    "$ROOT/src/http_server.cpp" "$DIST/libcyime_cloud.so" \
    -Wl,-rpath,'$ORIGIN' -o "$DIST/cyime_cloud_server" -pthread -ldl
else
  g++ -O3 -std=c++17 -fPIC -shared -Wall -Wextra -fvisibility=hidden \
    -Wl,-soname,libcyime_cloud.so \
    "$ROOT/src/cyime_cloud.cpp" -o "$DIST/libcyime_cloud.so" -pthread -ldl
  g++ -O3 -std=c++17 -Wall -Wextra \
    "$ROOT/src/http_server.cpp" -L"$DIST" -lcyime_cloud \
    -Wl,-rpath,'$ORIGIN' -o "$DIST/cyime_cloud_server" -pthread -ldl
fi
strip --strip-unneeded "$DIST/libcyime_cloud.so"
strip --strip-unneeded "$DIST/cyime_cloud_server"

download_tongbian() {
  local target="$CACHE/hanzhang-tongbian-small.qjm"
  if [ ! -f "$target" ]; then
    echo "==> Downloading Hanzhang Tongbian (42.5 MB)..."
    local tmp="$CACHE/tb_unpack"
    rm -rf "$tmp" && mkdir -p "$tmp"
    curl -sSL "https://github.com/qingjian-team/qingjian-models/releases/download/hanzhang-tongbian-v1.0.0/hanzhang-tongbian-v1.0.0.tar.gz.part1" \
      | tar -xz -C "$tmp"
    cp "$tmp/hanzhang/tongbian/hanzhang-tongbian-small.qjm" "$target"
    rm -rf "$tmp"
  fi
}

download_zhiyi() {
  local variant="${ZHIYI_VARIANT:-full}"
  local target="$CACHE/zhiyi-onnx"
  local tag="zhiyi-onnx-v1.0.0"
  local part="zhiyi-onnx-v1.0.0.tar.gz.part1"
  if [ "$variant" = "feather" ]; then
    target="$CACHE/zhiyi-feather-onnx"
    tag="zhiyi-feather-onnx-v1.0.0"
    part="zhiyi-feather-onnx-v1.0.0.tar.gz.part1"
  fi
  if [ ! -f "$target/laya.int8g.onnx" ]; then
    echo "==> Downloading Zhiyi ($tag)..."
    local tmp="$CACHE/zy_unpack"
    rm -rf "$tmp" && mkdir -p "$tmp"
    curl -sSL "https://github.com/qingjian-team/qingjian-models/releases/download/$tag/$part" \
      | tar -xz -C "$tmp"
    rm -rf "$target"
    mv "$tmp"/* "$target"
    rm -rf "$tmp"
  fi
  local ort="$CACHE/libonnxruntime.so"
  if [ ! -f "$ort" ]; then
    echo "==> Downloading ONNX Runtime 1.20.1 manylinux_x86_64 (13.3 MB)..."
    local whl="$CACHE/ort.whl"
    curl -sSL -o "$whl" \
      "https://files.pythonhosted.org/packages/47/42/2f71f5680834688a9c81becbe5c5bb996fd33eaed5c66ae0606c3b1d6a02/onnxruntime-1.20.1-cp312-cp312-manylinux_2_27_x86_64.manylinux_2_28_x86_64.whl"
    python3 -c "
import zipfile
with zipfile.ZipFile('$whl') as z:
    with z.open('onnxruntime/capi/libonnxruntime.so.1.20.1') as src, open('$ort', 'wb') as dst:
        dst.write(src.read())
"
    rm -f "$whl"
  fi
}

echo "==> [2/4] Fetching requested model(s) for mode=$MODE"
case "$MODE" in
  tongbian) download_tongbian ;;
  zhiyi)    download_zhiyi ;;
  both)     download_tongbian; download_zhiyi ;;
  *) echo "Unknown mode: $MODE (use tongbian | zhiyi | both)"; exit 1 ;;
esac

echo "==> [3/4] Staging FunctionGraph Python 3.10/3.12 deployment package"
STAGE="$CACHE/stage_$MODE"
rm -rf "$STAGE"
mkdir -p "$STAGE/models"
cp "$ROOT/python/index.py" "$STAGE/index.py"
cp "$DIST/libcyime_cloud.so" "$STAGE/libcyime_cloud.so"

if [ "$MODE" = "tongbian" ] || [ "$MODE" = "both" ]; then
  cp "$CACHE/hanzhang-tongbian-small.qjm" "$STAGE/models/hanzhang-tongbian-small.qjm"
fi
if [ "$MODE" = "zhiyi" ] || [ "$MODE" = "both" ]; then
  if [ "${ZHIYI_VARIANT:-full}" = "feather" ]; then
    cp -r "$CACHE/zhiyi-feather-onnx" "$STAGE/models/zhiyi-feather-onnx"
  else
    cp -r "$CACHE/zhiyi-onnx" "$STAGE/models/zhiyi-onnx"
  fi
  cp "$CACHE/libonnxruntime.so" "$STAGE/libonnxruntime.so"
fi

ZIP_OUT="$DIST/fg-$MODE.zip"
rm -f "$ZIP_OUT"
echo "==> [4/4] Packing $ZIP_OUT"
(cd "$STAGE" && python3 -c "
import zipfile, os
with zipfile.ZipFile('$ZIP_OUT', 'w', zipfile.ZIP_DEFLATED, compresslevel=6) as z:
    for root, _, files in os.walk('.'):
        for fn in sorted(files):
            full = os.path.join(root, fn)
            rel = os.path.relpath(full, '.')
            z.write(full, rel)
")
rm -rf "$STAGE"
ls -lh "$ZIP_OUT" "$DIST/libcyime_cloud.so" "$DIST/cyime_cloud_server"
