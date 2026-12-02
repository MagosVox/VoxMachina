#!/usr/bin/env bash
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

# Where an Assay's time goes, on the G8: a measurement only (no proof, no witness).
#
# Usage (Git Bash, from anywhere; it builds first, so no stale APK or library can run):
#   tools/assay_timing/run_assay_timing.sh <serial> "<device FLAC path, e.g. /sdcard/Music/...flac>"
#
# Copies tools/native_measure/run_g8.sh's build, push and app_process steps; it skips that runner's checks, its table
# and its witness, which belong to that runner's proof (and never writes tools/native_measure/i4_witness.txt).
# What runs: app_process, in one process, with CLASSPATH = the debug app APK plus the debug androidTest APK that carries
# AssayTimingDeviceHarness, and -Djava.library.path = the RELEASE (RelWithDebInfo) libraries pushed beside
# them. Nothing is installed or uninstalled; connectedDebugAndroidTest is never run. The track is copied on the device,
# read-only from its source, into this runner's own directory.
#
# Runs: the parts on the slowest and on the fastest pinnable core, then the real AssayDecodeDriver end to end pinned to
# the fastest core and unpinned.
set -euo pipefail
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'

USAGE="usage: run_assay_timing.sh <serial> <device FLAC path>"
SERIAL="${1:?$USAGE}"
DEVICE_TRACK="${2:?$USAGE}"
case "$SERIAL" in
  emulator-*) echo "REFUSED: $SERIAL is an emulator; the figures are owed on arm64 hardware (the G8)"; exit 2 ;;
esac

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
# Windows tools take Windows paths; path conversion is off (for the device paths), so local paths are converted here.
W() { cygpath -m "$1"; }
APP="$REPO/app"
SDK_DIR="$(grep '^sdk.dir=' "$REPO/local.properties" | cut -d= -f2- | sed 's/\\:/:/g; s/\\\\/\//g')"
ADB="$SDK_DIR/platform-tools/adb.exe"
HARNESS_CLASS="com.voxmachinaaudio.player.audio.assay.AssayTimingDeviceHarness"
REMOTE=/data/local/tmp/vox_assay_timing

# The phone: the LG G8 only, refused before anything is built or written.
A() { "$ADB" -s "$SERIAL" "$@"; }
refuse_unless_g8() { # refuse_unless_g8 <model>: status 0 when <model> is the one the LG G8 reports (ro.product.model); else the refusal line and status 2
  [ "$1" = "LM-G820N" ] && return 0
  echo "REFUSED: the phone reports model '$1'; this runner runs on the LG G8 (LM-G820N) only"
  return 2
}
MODEL="$(A shell getprop ro.product.model | tr -d '\r')"
refuse_unless_g8 "$MODEL" || exit 2

gradle() {
  (cd "$REPO" && export TMP='C:\t' TEMP='C:\t' JAVA_HOME='C:\Program Files\Android\Android Studio\jbr' && timeout 600 ./gradlew "$@")
}
echo "building: assembleDebug, assembleDebugAndroidTest, externalNativeBuildRelease"
gradle :app:assembleDebug :app:assembleDebugAndroidTest :app:externalNativeBuildRelease -q

CXX_DIR=""
for d in "$APP"/.cxx/RelWithDebInfo/*/arm64-v8a; do
  [ -f "$d/CMakeCache.txt" ] || continue
  [ -z "$CXX_DIR" ] || { echo "FAIL: two RelWithDebInfo native trees ($CXX_DIR, $d); clean one"; exit 1; }
  CXX_DIR="$d"
done
[ -n "$CXX_DIR" ] || { echo "FAIL: no RelWithDebInfo native tree"; exit 1; }
HASH="$(basename "$(dirname "$CXX_DIR")")"
LIB_DIR="$APP/build/intermediates/cxx/RelWithDebInfo/$HASH/obj/arm64-v8a"
[ -f "$LIB_DIR/libvoxmachina_secundus_transport.so" ] || { echo "FAIL: no transport library in $LIB_DIR"; exit 1; }

ABI="$(A shell getprop ro.product.cpu.abi | tr -d '\r')"
[ "$ABI" = arm64-v8a ] || { echo "REFUSED: $SERIAL reports ABI '$ABI', not arm64-v8a"; exit 2; }
echo "device: $MODEL, Android $(A shell getprop ro.build.version.release | tr -d '\r')"

APP_APK="$APP/build/outputs/apk/debug/app-debug.apk"
HARNESS_APK="$APP/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
for f in "$APP_APK" "$HARNESS_APK"; do [ -f "$f" ] || { echo "FAIL: $f missing after the build"; exit 1; }; done

A shell "rm -rf $REMOTE && mkdir -p $REMOTE/lib $REMOTE/dalvik-cache" >/dev/null
A push "$(W "$APP_APK")" "$REMOTE/app.apk" >/dev/null
A push "$(W "$HARNESS_APK")" "$REMOTE/harness.apk" >/dev/null
for so in "$LIB_DIR"/*.so; do A push "$(W "$so")" "$REMOTE/lib/" >/dev/null; done
echo "pushed: app-debug.apk, app-debug-androidTest.apk, $(ls "$LIB_DIR"/*.so | wc -l) release libraries from $HASH"
A shell "cp \"$DEVICE_TRACK\" $REMOTE/track.flac" || { echo "FAIL: could not copy $DEVICE_TRACK on the device"; exit 1; }
TRACK="$REMOTE/track.flac"
echo "track: $DEVICE_TRACK -> $TRACK ($(A shell "stat -c %s $TRACK" | tr -d '\r') bytes)"

run() { # run <cpu or -> <harness args...>
  local cpu="$1"; shift
  local prefix="" out
  out="$(mktemp)"
  if [ "$cpu" != - ]; then
    prefix="taskset $(printf '%x' $((1 << cpu))) "
    echo "cpu$cpu scaling_cur_freq before: $(A shell cat /sys/devices/system/cpu/cpu$cpu/cpufreq/scaling_cur_freq | tr -d '\r') kHz"
  fi
  A shell "cd $REMOTE && export ANDROID_DATA=$REMOTE CLASSPATH=$REMOTE/app.apk:$REMOTE/harness.apk && \
    ${prefix}app_process -Djava.library.path=$REMOTE/lib /system/bin $HARNESS_CLASS $*; echo EXIT=\$?" | tr -d '\r' | tee "$out"
  if [ "$cpu" != - ]; then
    echo "cpu$cpu scaling_cur_freq after: $(A shell cat /sys/devices/system/cpu/cpu$cpu/cpufreq/scaling_cur_freq | tr -d '\r') kHz"
  fi
  echo "compile state witness (no AOT expected): $(A shell "find $REMOTE/dalvik-cache -type f 2>/dev/null | wc -l" | tr -d '\r') files in dalvik-cache"
  grep -q '^EXIT=0$' "$out" || { echo "FAIL: the harness exited non-zero (output kept at $out)"; exit 1; }
  grep -q '^HARNESS PASS' "$out" || { echo "FAIL: the harness printed no PASS line (output kept at $out)"; exit 1; }
}

# The little and big cores, read from the device: the lowest and highest cpuinfo_max_freq among the cores that can be pinned.
FREQS="$(A shell 'for c in /sys/devices/system/cpu/cpu[0-9]*; do echo "${c##*cpu} $(cat $c/cpufreq/cpuinfo_max_freq)"; done' | tr -d '\r')"
# Only cores that accept a user affinity count (some kernels refuse the prime core: taskset fails with EINVAL).
PINNABLE=""
REFUSED=""
while read -r c f; do
  [ -n "$c" ] || continue
  # adb's exit status is the device command's; </dev/null keeps adb from eating the loop's input.
  if A shell "taskset $(printf '%x' $((1 << c))) true" </dev/null >/dev/null 2>&1; then PINNABLE="$PINNABLE$c $f;"; else REFUSED="$REFUSED cpu$c"; fi
done <<< "$FREQS"
[ -n "$PINNABLE" ] || { echo "FAIL: no core accepts a user affinity"; exit 1; }
echo "cores refusing user affinity:${REFUSED:- none}"
LITTLE="$(printf '%s' "$PINNABLE" | tr ';' '\n' | sed '/^$/d' | sort -k2,2n -k1,1n | head -1 | cut -d' ' -f1)"
BIG="$(printf '%s' "$PINNABLE" | tr ';' '\n' | sed '/^$/d' | sort -k2,2n -k1,1n | tail -1 | cut -d' ' -f1)"
echo "cores: little cpu$LITTLE, big cpu$BIG ($(printf '%s' "$FREQS" | tr '\n' ';'))"

run "$LITTLE" parts "cpu=$LITTLE" "core=little-cpu$LITTLE" "track=$TRACK"
run "$BIG" parts "cpu=$BIG" "core=big-cpu$BIG" "track=$TRACK"
run "$BIG" e2e "cpu=$BIG" "core=big-cpu$BIG" "track=$TRACK"
run - e2e "core=unpinned" "track=$TRACK"
echo "RUNNER PASS"
