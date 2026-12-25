#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 ylang-ylang
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Populate app/src/main/assets/shared/ and app/data/wanxiang-opencc/ from
# pinned upstream Wanxiang v18.4.1 base release + tracked app/data/wanxiang-overlay/.

set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SHARED_DIR="$REPO_ROOT/app/src/main/assets/shared"
OPENCC_OVERLAY_DIR="$REPO_ROOT/app/data/wanxiang-opencc"
CUSTOM_OVERLAY_DIR="$REPO_ROOT/app/data/wanxiang-overlay"

WANXIANG_VERSION="v18.4.1"
WANXIANG_ZIP_SHA256="505f97a4cf66fc53a309c94107e76cec276492d0539b81f5ae189421d842b6de"
WANXIANG_URLS=(
  "https://github.com/amzxyz/rime_wanxiang/releases/download/${WANXIANG_VERSION}/rime-wanxiang-base.zip"
  "https://cnb.cool/amzxyz/rime-wanxiang/-/releases/download/${WANXIANG_VERSION}/rime-wanxiang-base.zip"
)

CACHE_DIR="${WANXIANG_CACHE_DIR:-$REPO_ROOT/.cache/wanxiang}"
ZIP_PATH=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --zip)
      ZIP_PATH="$2"
      shift 2
      ;;
    *)
      echo "Unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

verify_sha256() {
  local file="$1"
  local expected="$2"
  local actual
  actual="$(sha256sum "$file" | awk '{print $1}')"
  if [[ "$actual" != "$expected" ]]; then
    echo "SHA-256 mismatch for $file: expected $expected, got $actual" >&2
    return 1
  fi
}

if [[ -z "$ZIP_PATH" ]]; then
  mkdir -p "$CACHE_DIR"
  ZIP_PATH="$CACHE_DIR/rime-wanxiang-base-${WANXIANG_VERSION}.zip"
  if [[ -f "$ZIP_PATH" ]] && verify_sha256 "$ZIP_PATH" "$WANXIANG_ZIP_SHA256" 2>/dev/null; then
    echo "Using cached Wanxiang ${WANXIANG_VERSION}: $ZIP_PATH"
  else
    rm -f "$ZIP_PATH" "${ZIP_PATH}.tmp"
    downloaded=0
    for url in "${WANXIANG_URLS[@]}"; do
      echo "Downloading Wanxiang ${WANXIANG_VERSION} from $url ..."
      if curl -fL --retry 3 --connect-timeout 20 -o "${ZIP_PATH}.tmp" "$url"; then
        if verify_sha256 "${ZIP_PATH}.tmp" "$WANXIANG_ZIP_SHA256"; then
          mv -f "${ZIP_PATH}.tmp" "$ZIP_PATH"
          downloaded=1
          break
        fi
        rm -f "${ZIP_PATH}.tmp"
      fi
    done
    if [[ "$downloaded" -ne 1 ]]; then
      echo "Failed to download and verify Wanxiang ${WANXIANG_VERSION} zip." >&2
      exit 1
    fi
  fi
else
  verify_sha256 "$ZIP_PATH" "$WANXIANG_ZIP_SHA256"
fi

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

unzip -q "$ZIP_PATH" -d "$TMP_DIR"

# Remove non-runtime docs/images/Windows-only configs
rm -rf "$TMP_DIR/custom" "$TMP_DIR/weasel.yaml" "$TMP_DIR/README.md" "$TMP_DIR/AGENTS.md"

# Stage Wanxiang opencc/ separately so OpenCCDataPlugin merges it after stock OpenCC dicts
rm -rf "$OPENCC_OVERLAY_DIR"
mkdir -p "$OPENCC_OVERLAY_DIR"
cp -R "$TMP_DIR/opencc/." "$OPENCC_OVERLAY_DIR/"
rm -rf "$TMP_DIR/opencc"

# Replace symlink default.yaml safely so git submodule app/data/rime/prelude is untouched
if [[ -L "$SHARED_DIR/default.yaml" ]]; then
  rm -f "$SHARED_DIR/default.yaml"
fi

# Copy Wanxiang base runtime files into app/src/main/assets/shared/
cp -R "$TMP_DIR/." "$SHARED_DIR/"

# Apply tracked ylang custom overlay (小鹤双拼, en↔eng/in↔ing fuzz, session_context_reranker, tongwenfeng theme)
cp -R "$CUSTOM_OVERLAY_DIR/." "$SHARED_DIR/"

# Fail-fast verification of required bundled assets
REQUIRED_FILES=(
  "$SHARED_DIR/default.yaml"
  "$SHARED_DIR/wanxiang.schema.yaml"
  "$SHARED_DIR/wanxiang.custom.yaml"
  "$SHARED_DIR/wanxiang_mixedcode.custom.yaml"
  "$SHARED_DIR/wanxiang_reverse.custom.yaml"
  "$SHARED_DIR/wanxiang_abbrev.custom.yaml"
  "$SHARED_DIR/wanxiang_phrase.custom.yaml"
  "$SHARED_DIR/wanxiang_english.custom.yaml"
  "$SHARED_DIR/wanxiang_english_ylang.dict.yaml"
  "$SHARED_DIR/dicts/en_ext_ylang.dict.yaml"
  "$SHARED_DIR/dicts/jichu.dict.yaml"
  "$SHARED_DIR/lua/diagnostic_logger.lua"
  "$SHARED_DIR/lua/semicolon_translator.lua"
  "$SHARED_DIR/lua/session_context_reranker.lua"
  "$SHARED_DIR/lua/wanxiang/wanxiang.lua"
  "$SHARED_DIR/tongwenfeng.trime.yaml"
  "$SHARED_DIR/tongwenfeng.trime.custom.yaml"
  "$OPENCC_OVERLAY_DIR/wanxiang_s2t.json"
  "$OPENCC_OVERLAY_DIR/wanxiang_emoji.json"
)
for req in "${REQUIRED_FILES[@]}"; do
  if [[ ! -f "$req" ]]; then
    echo "Missing required asset after install: $req" >&2
    exit 1
  fi
done

echo "Installed Wanxiang ${WANXIANG_VERSION} + ylang custom overlay into $SHARED_DIR"
