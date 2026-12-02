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

# The runner of the G8 equality and timing harness for the native loudness meter.
#
# Usage (Git Bash, from anywhere; every mode builds first, so no stale APK, library or object can pass):
#   tools/native_measure/run_g8.sh <serial> fusecheck                      # I6 only: no device needed
#   tools/native_measure/run_g8.sh <serial> smoke                          # I6, then one native cell against Kotlin
#   tools/native_measure/run_g8.sh <serial> equality                       # I6, then the equality matrix by raw bits; on PASS, writes the I4 witness
#   tools/native_measure/run_g8.sh <serial> timing <host track> [<mime>]   # I6, ns/frame on a little and a big core, whole-track scan time
#
# What runs: app_process, in one process, with CLASSPATH = the debug app APK (unminified, so the harness can name the
# meter's classes; it carries FlacNativeSourceInfo for JNI_OnLoad's FLAC lockstep) plus the debug androidTest APK that
# carries the harness's main class, and -Djava.library.path = the RELEASE (RelWithDebInfo) libraries
# pushed beside them. Nothing is installed or uninstalled; connectedDebugAndroidTest is never run (it wipes app data).
# The I6 check reads the meter's arm64 objects from the very build directory whose libraries are pushed.
#
# I4 binding: the build step also writes the I4 digest table of the tree it built (NativeMeasureTripwireTest's build
# artefact, used here only for a before/after check). On an equality PASS, with the tree unmoved and the pulled raw-bit
# figure record hashing to the harness's printed SHA-256, the runner writes tools/native_measure/i4_witness.txt (the
# table, the device label and model, the date, the figures' SHA-256). Nothing else writes it; the tripwire reads only it.
set -euo pipefail
export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'

USAGE="usage: run_g8.sh <serial> fusecheck|smoke|equality|timing [<host track> [<mime>]]"
SERIAL="${1:?$USAGE}"
MODE="${2:?$USAGE}"
case "$MODE" in fusecheck|smoke|equality) ;; timing) : "${3:?timing needs a host track path: $USAGE}" ;; *) echo "$USAGE"; exit 2 ;; esac
case "$SERIAL" in
  emulator-*) echo "REFUSED: $SERIAL is an emulator; the proof is owed on arm64 hardware (the G8)"; exit 2 ;;
esac

REPO="$(cd "$(dirname "$0")/../.." && pwd)"
# Windows tools take Windows paths; path conversion is off (for the device paths), so local paths are converted here.
W() { cygpath -m "$1"; }
APP="$REPO/app"
SDK_DIR="$(grep '^sdk.dir=' "$REPO/local.properties" | cut -d= -f2- | sed 's/\\:/:/g; s/\\\\/\//g')"
NDK_VERSION="$(sed -n 's/^\s*ndkVersion\s*=\s*"\([^"]*\)".*/\1/p' "$APP/build.gradle.kts")"
OBJDUMP="$SDK_DIR/ndk/$NDK_VERSION/toolchains/llvm/prebuilt/windows-x86_64/bin/llvm-objdump.exe"
ADB="$SDK_DIR/platform-tools/adb.exe"
HARNESS_CLASS="com.voxmachinaaudio.player.audio.assay.NativeMeasureDeviceHarness"
REMOTE=/data/local/tmp/vox_native_measure
DIGESTS="$APP/build/native_measure/i4_digests.txt"

# ── The phone: the LG G8 only, refused before anything is built or written ───────────
A() { "$ADB" -s "$SERIAL" "$@"; }
DEVICE_LABEL="LG G8"
refuse_unless_g8() { # refuse_unless_g8 <model>: status 0 when <model> is the one the LG G8 reports (ro.product.model); else the refusal line and status 2
  [ "$1" = "LM-G820N" ] && return 0
  echo "REFUSED: the phone reports model '$1'; this runner runs on the LG G8 (LM-G820N) only"
  return 2
}
if [ "$MODE" != fusecheck ]; then # fusecheck reads the build's objects and asks no phone
  MODEL="$(A shell getprop ro.product.model | tr -d '\r')"
  refuse_unless_g8 "$MODEL" || exit 2
fi

# ── Build (always) and the I4 table of the tree built ────────────────────────────────
gradle() {
  (cd "$REPO" && export TMP='C:\t' TEMP='C:\t' JAVA_HOME='C:\Program Files\Android\Android Studio\jbr' && ./gradlew "$@")
}
i4_table() { # writes the current tree's digest table to $DIGESTS (the tripwire may fail on a changed tree; the table is written first)
  rm -f "$DIGESTS"
  gradle :app:testDebugUnitTest --rerun --tests '*NativeMeasureTripwireTest' -q >/dev/null 2>&1 || true
  [ -s "$DIGESTS" ] || { echo "FAIL: the I4 digest table was not written ($DIGESTS)"; exit 1; }
}
echo "building: assembleDebug, assembleDebugAndroidTest, externalNativeBuildRelease"
gradle :app:assembleDebug :app:assembleDebugAndroidTest :app:externalNativeBuildRelease -q
i4_table
BUILT_TABLE="$(cat "$DIGESTS")"

# ── The release native build directory: the one RelWithDebInfo tree ──────────────────
CXX_DIR=""
for d in "$APP"/.cxx/RelWithDebInfo/*/arm64-v8a; do
  [ -f "$d/CMakeCache.txt" ] || continue
  [ -z "$CXX_DIR" ] || { echo "FAIL: two RelWithDebInfo native trees ($CXX_DIR, $d); clean one"; exit 1; }
  CXX_DIR="$d"
done
[ -n "$CXX_DIR" ] || { echo "FAIL: no RelWithDebInfo native tree"; exit 1; }
HASH="$(basename "$(dirname "$CXX_DIR")")"
LIB_DIR="$APP/build/intermediates/cxx/RelWithDebInfo/$HASH/obj/arm64-v8a"
OBJ_DIR="$CXX_DIR/CMakeFiles/voxmachina_secundus_transport.dir"
[ -f "$LIB_DIR/libvoxmachina_secundus_transport.so" ] || { echo "FAIL: no transport library in $LIB_DIR"; exit 1; }

# ── I6: no fused multiply-add in the meter's arm64 objects ───────────────────────────
fusecheck() {
  local bad=0
  for tu in loudness_scan_meter.cpp loudness_scan_meter_jni.cpp; do
    local obj="$OBJ_DIR/$tu.o"
    [ -f "$obj" ] || { echo "FAIL I6: object $obj is missing"; bad=1; continue; }
    [ "$obj" -nt "$APP/src/main/cpp/$tu" ] || { echo "FAIL I6: $obj is older than its source"; bad=1; continue; }
    local dis
    dis="$("$OBJDUMP" -d --no-show-raw-insn "$(W "$obj")")" || { echo "FAIL I6: llvm-objdump could not disassemble $obj"; bad=1; continue; }
    local fused total
    fused="$(printf '%s\n' "$dis" | grep -Ewc '(fmadd|fmsub|fnmadd|fnmsub|fmla|fmls)' || true)"
    total="$(printf '%s\n' "$dis" | grep -Ewc '(fmul|fadd|fsub|fdiv)' || true)"
    echo "I6 $tu: fused=$fused, plain float ops=$total"
    [ "$fused" = 0 ] || { echo "FAIL I6: $tu carries $fused fused multiply-add instructions:"; printf '%s\n' "$dis" | grep -Ew '(fmadd|fmsub|fnmadd|fnmsub|fmla|fmls)' | head -20; bad=1; }
    if [ "$tu" = loudness_scan_meter.cpp ] && [ "$total" -lt 1 ]; then
      echo "FAIL I6: $tu disassembles to no float arithmetic at all; the check would be vacuous"; bad=1
    fi
  done
  if grep -q -- '-flto' "$CXX_DIR/build.ninja"; then echo "FAIL I6: the native build uses LTO; objects do not witness the binary"; bad=1; fi
  [ "$bad" = 0 ] || exit 1
  echo "I6 PASS"
}
fusecheck
[ "$MODE" = fusecheck ] && exit 0

# ── The device ───────────────────────────────────────────────────────────────────────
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
  LAST_OUT="$out"
}

case "$MODE" in
  smoke) run - smoke ;;
  equality)
    run - equality "figures=$REMOTE/figures.txt"
    # The raw-bit record: pulled and hashed here, and the hash must be the one the harness printed.
    FIG_LOCAL="$(mktemp)"
    A pull "$REMOTE/figures.txt" "$(W "$FIG_LOCAL")" >/dev/null
    FIG_SHA="$(sha256sum "$FIG_LOCAL" | cut -d' ' -f1)"
    grep -q "^FIGURES SHA256 $FIG_SHA " "$LAST_OUT" || { echo "FAIL: the pulled figure record does not hash to the harness's printed SHA-256"; exit 1; }
    i4_table
    [ "$(cat "$DIGESTS")" = "$BUILT_TABLE" ] || { echo "FAIL: the I4 set changed during the run; re-run equality on a still tree"; exit 1; }
    # The I4 witness: written here and nowhere else, only on an equality PASS. The tripwire reads its stamp from it alone.
    WITNESS="$REPO/tools/native_measure/i4_witness.txt"
    {
      echo "# I4 witness of the native loudness meter's equality proof. Written only by tools/native_measure/run_g8.sh on an equality PASS; never edit by hand."
      echo "device: $DEVICE_LABEL"
      echo "model: $MODEL"
      echo "date: $(date -u '+%Y-%m-%dT%H:%M:%SZ')"
      echo "figures_sha256: $FIG_SHA"
      printf '%s\n' "$BUILT_TABLE"
    } > "$WITNESS"
    echo "I4 WITNESS written to tools/native_measure/i4_witness.txt (figures $FIG_SHA):"
    cat "$WITNESS"
    ;;
  timing)
    TRACK="$3"
    [ -f "$TRACK" ] || { echo "FAIL: no track at $TRACK"; exit 1; }
    EXT="$(printf '%s' "${TRACK##*.}" | tr 'A-Z' 'a-z')"
    case "$EXT" in
      flac) DEFAULT_MIME=audio/flac ;; wav) DEFAULT_MIME=audio/wav ;; aif|aiff) DEFAULT_MIME=audio/aiff ;;
      mp3) DEFAULT_MIME=audio/mpeg ;; m4a|mp4) DEFAULT_MIME=audio/mp4 ;; ogg) DEFAULT_MIME=audio/ogg ;; opus) DEFAULT_MIME=audio/opus ;;
      *) DEFAULT_MIME="" ;;
    esac
    MIME="${4:-$DEFAULT_MIME}"
    [ -n "$MIME" ] || { echo "FAIL: give the track's MIME type as the fourth argument"; exit 1; }
    A push "$(W "$TRACK")" "$REMOTE/track.$EXT" >/dev/null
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
    run "$LITTLE" timing "cpu=$LITTLE" "core=little-cpu$LITTLE"
    run "$BIG" timing "cpu=$BIG" "core=big-cpu$BIG"
    run "$BIG" wholetrack "cpu=$BIG" "core=big-cpu$BIG" "track=$REMOTE/track.$EXT" "mime=$MIME"
    ;;
esac
echo "RUNNER PASS ($MODE)"
