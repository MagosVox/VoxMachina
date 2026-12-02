#!/bin/bash
# Vox Machina
# Copyright (C) 2026 MagosVox
#
# This file is part of Vox Machina. Vox Machina is free software: you can
# redistribute it and/or modify it under the terms of the GNU General
# Public License, version 3 only, as published by the Free Software
# Foundation, with the additional terms and the additional permission in
# ADDITIONAL-TERMS.md.
#
# Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
# warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# SPDX-License-Identifier: GPL-3.0-only

# FFmpeg Cross-Compilation for Android arm64-v8a
# Vox Machina Secundus — LGPL 2.1 decode-only build
#
# Prerequisites:
#   - Linux or WSL with: make, gcc, nasm/yasm
#   - Android NDK (set ANDROID_NDK_HOME)
#   - FFmpeg source (cloned to $FFMPEG_SRC or auto-cloned)
#
# Usage:
#   export ANDROID_NDK_HOME=/path/to/ndk/28.2.13676358
#   ./build_ffmpeg_android.sh
#
# Output:
#   output/arm64-v8a/lib/*.so  — shared libraries
#   output/arm64-v8a/include/  — headers
#
# LGPL 2.1 compliance:
#   - Dynamic linking (.so) per §6(b)
#   - No --enable-gpl, no --enable-nonfree
#   - No external GPL libraries
#   - This script + configure flags constitute the relinking path

set -euo pipefail

FFMPEG_VERSION="n7.1"
API_LEVEL=35
ABI="arm64-v8a"
ARCH="aarch64"
TARGET="aarch64-linux-android"

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PROJECT_ROOT="$(dirname "$SCRIPT_DIR")"
FFMPEG_SRC="${FFMPEG_SRC:-$SCRIPT_DIR/ffmpeg-src}"
OUTPUT_DIR="$SCRIPT_DIR/output/$ABI"
PREFIX="$OUTPUT_DIR"

# NDK paths
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    echo "ERROR: ANDROID_NDK_HOME not set"
    echo "Example: export ANDROID_NDK_HOME=/path/to/ndk/28.2.13676358"
    exit 1
fi

# Auto-detect toolchain platform (Linux NDK preferred; Windows NDK via WSL2 interop also supported)
if [ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64" ]; then
    PREBUILT="linux-x86_64"
elif [ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/windows-x86_64" ]; then
    PREBUILT="windows-x86_64"
else
    echo "ERROR: No supported toolchain platform found under $ANDROID_NDK_HOME/toolchains/llvm/prebuilt/"
    exit 1
fi
echo "Toolchain platform: $PREBUILT"

TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$PREBUILT"
SYSROOT="$TOOLCHAIN/sysroot"
CC="$TOOLCHAIN/bin/${TARGET}${API_LEVEL}-clang"
CXX="$TOOLCHAIN/bin/${TARGET}${API_LEVEL}-clang++"
AR="$TOOLCHAIN/bin/llvm-ar"
STRIP="$TOOLCHAIN/bin/llvm-strip"
NM="$TOOLCHAIN/bin/llvm-nm"

# Verify toolchain
if [ ! -f "$CC" ]; then
    echo "ERROR: Compiler not found at $CC"
    echo "Check ANDROID_NDK_HOME and API_LEVEL ($API_LEVEL)"
    exit 1
fi

echo "=== FFmpeg Android Build ==="
echo "NDK:     $ANDROID_NDK_HOME"
echo "API:     $API_LEVEL"
echo "ABI:     $ABI"
echo "Arch:    $ARCH"
echo "CC:      $CC"
echo ""

if [ ! -d "$FFMPEG_SRC" ]; then
    echo "Cloning FFmpeg $FFMPEG_VERSION..."
    git clone --depth 1 --branch "$FFMPEG_VERSION" \
        https://git.ffmpeg.org/ffmpeg.git "$FFMPEG_SRC"
fi

cd "$FFMPEG_SRC"

make distclean 2>/dev/null || true

echo "Configuring FFmpeg (LGPL 2.1, decode-only)..."

./configure \
    --prefix="$PREFIX" \
    --target-os=android \
    --arch="$ARCH" \
    --cpu=armv8-a \
    --enable-cross-compile \
    --cc="$CC" \
    --cxx="$CXX" \
    --ar="$AR" \
    --strip="$STRIP" \
    --sysroot="$SYSROOT" \
    --extra-cflags="-O2 -fPIC" \
    --extra-ldflags="-lm -lz" \
    \
    --enable-shared \
    --disable-static \
    \
    --disable-programs \
    --disable-doc \
    --disable-encoders \
    --disable-muxers \
    --disable-devices \
    --disable-avdevice \
    --disable-avfilter \
    --disable-postproc \
    --disable-bsfs \
    --disable-debug \
    --enable-small \
    \
    --enable-decoder=mp3,mp3float,aac,aac_fixed,alac,opus,vorbis,wavpack,pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le,ape,wmav1,wmav2,wmapro,wmalossless \
    --enable-demuxer=mp3,aac,ogg,mov,wav,aiff,wv,ape,asf \
    --enable-parser=aac,opus,vorbis,mpegaudio \
    --enable-protocol=file,pipe \
    \
    --disable-gpl \
    --disable-nonfree \
    --disable-autodetect

# wmav1/wmav2/wmapro/wmalossless decoders + asf demuxer added above
# (LGPL-clean; --disable-gpl/nonfree/autodetect posture unchanged).
# wmavoice is deliberately excluded — speech codec, off-mission for an audiophile music
# engine.

# Verify configure RESOLVED the target codecs ON (authoritative gate).
# The FFMPEG_CONFIGURATION string only echoes the command line; config_components.h
# carries configure's RESOLVED decision and is the reliable witness. A symbol-table
# check is NOT usable here — FFmpeg's shared .so is stripped with hidden visibility,
# so internal ff_*_decoder symbols are invisible to nm (proven: the positive control
# ff_aac_decoder, a known-enabled decoder, was also "missing"). config=1 guarantees
# FFmpeg compiles+links the codec; config=0 means configure declined it.
CFG_COMPONENTS="config_components.h"; [ -f "$CFG_COMPONENTS" ] || CFG_COMPONENTS="config.h"
echo "=== configure resolution ($CFG_COMPONENTS) ==="
# AC3/DTS are NOT requested (reveal allowlist-mode vs all-on); AAC/WAV are positive controls.
for flag in CONFIG_AAC_DECODER CONFIG_AC3_DECODER CONFIG_DTS_DECODER \
            CONFIG_WMAV1_DECODER CONFIG_WMAV2_DECODER CONFIG_WMAPRO_DECODER \
            CONFIG_WMALOSSLESS_DECODER CONFIG_WMAVOICE_DECODER \
            CONFIG_ASF_DEMUXER CONFIG_WAV_DEMUXER; do
    printf '  %-28s %s\n' "$flag" "$(grep -E "define $flag " "$CFG_COMPONENTS" 2>/dev/null | awk '{print $3}')"
done
echo "==============================================="
RESOLVE_FAIL=0
for flag in CONFIG_WMAV1_DECODER CONFIG_WMAV2_DECODER CONFIG_WMAPRO_DECODER \
            CONFIG_WMALOSSLESS_DECODER CONFIG_ASF_DEMUXER; do
    val="$(grep -E "define $flag " "$CFG_COMPONENTS" 2>/dev/null | awk '{print $3}')"
    if [ "$val" != "1" ]; then
        echo "FATAL: $flag resolved to '${val:-<absent>}', not 1 — configure DECLINED this codec."
        RESOLVE_FAIL=1
    fi
done
if [ "$RESOLVE_FAIL" -ne 0 ]; then
    echo "Aborting: a requested WMA decoder / asf demuxer was NOT enabled by configure."
    echo "Check the decoder name + its dependencies for this FFmpeg version (see resolution dump above)."
    exit 1
fi
echo "All target WMA decoders + asf demuxer resolved ON by configure."

echo ""
echo "Configure complete. Verifying LGPL compliance..."

# Verify no GPL components
if grep -q "LICENSE: GPL" config.h 2>/dev/null; then
    echo "ERROR: GPL components detected! Build is not LGPL-clean."
    exit 1
fi

echo "LGPL 2.1 verified."
echo ""

# Force object recompilation against the freshly-generated config. Guards against
# a stale/cached source tree where configure updated config_components.h + the
# embedded config string but make would otherwise relink old objects — yielding a
# "hollow" build whose .so advertises codecs (in its config string) that are not
# actually compiled in. (A CI rebuild produced
# exactly this — .text byte-identical to the prior no-WMA build.)
echo "Cleaning stale objects (keep config)..."
make clean 2>/dev/null || true

echo "Building FFmpeg (this may take a few minutes)..."
make -j"$(nproc)" 2>&1 | tail -5
make install

echo ""
echo "Build complete."
# Codec presence was verified authoritatively at configure-resolution (config_components.h,
# above) — that is the source of truth. The nm symbol-table approach was removed: FFmpeg's
# shared .so is stripped + hidden-visibility, so internal ff_*_decoder symbols are not
# visible to nm (it false-negatived even ff_aac_decoder). Below is an INFORMATIONAL .text
# size for the log — a real decoder addition grows it; useful for spotting a stale/hollow
# build at a glance, but not a gate.
"$TOOLCHAIN/bin/llvm-size" -A "$PREFIX/lib/libavcodec.so" 2>/dev/null | awk '/^\.text/{printf "  libavcodec.so .text: %s bytes\n",$2}' || true

echo "Stripping debug symbols..."
for lib in "$PREFIX/lib"/*.so; do
    "$STRIP" --strip-unneeded "$lib"
    echo "  Stripped: $(basename "$lib") ($(du -h "$lib" | cut -f1))"
done

JNILIB_DIR="$PROJECT_ROOT/app/src/main/jniLibs/$ABI"
INCLUDE_DIR="$PROJECT_ROOT/app/src/main/cpp/third_party/codecs/ffmpeg/include"

echo ""
echo "Installing to project..."

mkdir -p "$JNILIB_DIR"
cp "$PREFIX/lib/libavformat.so" "$JNILIB_DIR/"
cp "$PREFIX/lib/libavcodec.so" "$JNILIB_DIR/"
cp "$PREFIX/lib/libavutil.so" "$JNILIB_DIR/"
cp "$PREFIX/lib/libswresample.so" "$JNILIB_DIR/"

mkdir -p "$INCLUDE_DIR"
cp -r "$PREFIX/include/libavformat" "$INCLUDE_DIR/"
cp -r "$PREFIX/include/libavcodec" "$INCLUDE_DIR/"
cp -r "$PREFIX/include/libavutil" "$INCLUDE_DIR/"
cp -r "$PREFIX/include/libswresample" "$INCLUDE_DIR/"

echo ""
echo "=== Installation Complete ==="
echo "Libraries:  $JNILIB_DIR/"
ls -lh "$JNILIB_DIR"/*.so
echo ""
echo "Headers:    $INCLUDE_DIR/"
echo ""

TOTAL=$(du -ch "$JNILIB_DIR"/*.so | tail -1 | cut -f1)
echo "Total .so size: $TOTAL"
echo ""
echo "FFmpeg version: $FFMPEG_VERSION"
echo "NDK version:    $(basename "$ANDROID_NDK_HOME")"
echo "API level:      $API_LEVEL"
echo ""
echo "LGPL 2.1 compliance: VERIFIED"
echo "  - Dynamic linking (.so)"
echo "  - No --enable-gpl"
echo "  - No --enable-nonfree"
echo "  - No external GPL libraries"
echo "  - Build script: $0"
echo "  - Configure flags: see above"
