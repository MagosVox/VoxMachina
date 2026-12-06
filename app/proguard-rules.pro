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

# ============================================================================
# Vox Machina Secundus — R8 Keep Rules
# ============================================================================

# Preserve line numbers for stack traces (VoxMachinaApplication)
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# ---- JNI Bridges ----
# Any class with a native method must be kept by exact name — JNI linkage is by
# mangled class+method name and breaks silently (native FindClass returns null →
# subsequent call crashes the process with no Java trace, bypassing VoxMachinaApplication).
#
# Broad rule covers all current and future native bridges automatically:
-keepclasseswithmembers class * { native <methods>; }
#
# Per-class rules retained for documentation of known bridges:
# (the broad rule above supersedes these, but they serve as an explicit inventory)
-keep class com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge { *; }
-keep class com.voxmachinaaudio.player.audio.decode.FlacNativeBridge { *; }
-keep class com.voxmachinaaudio.player.audio.UsbIsoJniBridge { *; }
-keep class com.voxmachinaaudio.player.audio.NativeResamplerBridge { *; }
-keep class com.voxmachinaaudio.player.audio.NativeEqBridge { *; }
-keep class com.voxmachinaaudio.player.audio.NativeConvolverBridge { *; }
-keep class com.voxmachinaaudio.player.audio.dsd.DsdDecimatorBridge { *; }
-keep class com.voxmachinaaudio.player.audio.assay.LoudnessScanMeterJni { *; }

# ---- JNI reverse-callback targets ----
# A SECOND keep category beyond native-method holders:
# classes whose STATIC methods native
# code invokes by name via cached method IDs (the inverted-callback pattern).
# They declare no `native` methods, so the broad rule above does NOT cover
# them, and their callback methods have no Kotlin caller in main source —
# without an explicit keep, R8 renames the class and shrinks the callbacks,
# and EVERY network stream open fails in release builds only
# (ffmpeg_stream_bridge_init_failed), green in debug.
-keep class com.voxmachinaaudio.player.network.stream.StreamHandleBridge { *; }

# ---- JNI-constructed data classes ----
# Native code constructs these via FindClass/NewObject with exact class names
# and constructor signatures. R8 must not rename or strip them.

-keep class com.voxmachinaaudio.player.audio.decode.FlacNativeSourceInfo { *; }
-keep class com.voxmachinaaudio.player.audio.decode.FlacNativeReadResult { *; }
-keep class com.voxmachinaaudio.player.audio.decode.FlacNativeIntegerReadResult { *; }
-keep class com.voxmachinaaudio.player.audio.decode.FfmpegNativeSourceInfo { *; }
-keep class com.voxmachinaaudio.player.audio.decode.FfmpegNativeReadResult { *; }
-keep class com.voxmachinaaudio.player.audio.decode.FfmpegNativeIntegerReadResult { *; }
# Heretical-path twins: the heretical
# decode bridges construct these six by exact name too — reachable (so not
# stripped) but RENAMEABLE without a keep, which kills the heretical decode
# path in release builds only. Same failure shape as StreamHandleBridge above.
-keep class com.voxmachinaaudio.player.heretical.decode.FlacNativeSourceInfo { *; }
-keep class com.voxmachinaaudio.player.heretical.decode.FlacNativeReadResult { *; }
-keep class com.voxmachinaaudio.player.heretical.decode.FlacNativeIntegerReadResult { *; }
-keep class com.voxmachinaaudio.player.heretical.decode.FfmpegNativeSourceInfo { *; }
-keep class com.voxmachinaaudio.player.heretical.decode.FfmpegNativeReadResult { *; }
-keep class com.voxmachinaaudio.player.heretical.decode.FfmpegNativeIntegerReadResult { *; }

# ---- Room ----
# Entity fields accessed by reflection. DAO generated code references by name.

-keep class com.voxmachinaaudio.player.data.db.SongEntity { *; }
-keep interface com.voxmachinaaudio.player.data.db.SongDao { *; }
-keep class com.voxmachinaaudio.player.data.db.AppDatabase { *; }

# ---- Foreground service hardening ----
# R8 must not strip the catch clause for ForegroundServiceStartNotAllowedException
# (API 31+, unchecked). Without this, R8 may optimistically remove the try-catch
# in PlaybackService.onCreate() and restore the original crash on release builds.

-keep class android.app.ForegroundServiceStartNotAllowedException

# ---- Enum classes ----
# Enum constant names are persisted to DataStore via .name and deserialized via valueOf().
# The prior rule kept only values()/valueOf() methods but NOT the constant names themselves,
# so R8 renamed constants (e.g. FidelityPolicy.WIDE -> d). valueOf() calls then silently
# throw IllegalArgumentException (swallowed by callers), leaving engine in wrong state,
# which propagates to native code as a no-log crash. Keep all enum members.

-keep enum com.voxmachinaaudio.player.** { *; }

# ---- Tink / security-crypto compile-only annotations ----
# ErrorProne annotations are compile-time-only; Tink references them but they
# are not shipped at runtime. Suppress R8 missing-class errors.
-dontwarn com.google.errorprone.annotations.CanIgnoreReturnValue
-dontwarn com.google.errorprone.annotations.CheckReturnValue
-dontwarn com.google.errorprone.annotations.Immutable
-dontwarn com.google.errorprone.annotations.RestrictedApi

# Encrypted-prefs reset (common/EncryptedPrefsReset.kt) matches this Tink class by its simple name.
-keepnames class com.google.crypto.tink.shaded.protobuf.InvalidProtocolBufferException
