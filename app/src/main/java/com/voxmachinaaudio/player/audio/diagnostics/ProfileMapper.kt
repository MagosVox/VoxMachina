/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbSpeedClass

/**
 * Maps a [DescriptorProfile] to a [PublicProfile] wire-slice.
 *
 * Returns `Result.success(PublicProfile)` when the profile can be attested.
 * Returns `Result.failure(SkipReason)` when the profile should be excluded
 * from the wire payload (unmappable sync type or unsupported format type).
 *
 * **Explicit `when` mappings:**
 * `SyncType.name.lowercase()` produces `"asynchronous"/"synchronous"` — NOT
 * `"async"/"sync"`. The wire schema expects three-value short form; this mapper
 * uses an explicit `when` expression to guarantee correctness regardless of
 * future enum rename or variant addition.
 *
 */
public object ProfileMapper {

    /**
     * Public wire-slice of a single USB audio alternate setting.
     *
     * Field names mirror the JSON wire keys in the Witness payload:
     * `if` → [interfaceNumber], `alt` → [alternateSetting], etc.
     * Null [continuousRange] is emitted as JSON `null` (never absent) —
     * load-bearing for hash determinism.
     */
    public data class PublicProfile(
        /** `if` — USB interface number. */
        val interfaceNumber: Int,
        /** `alt` — alternate setting index. */
        val alternateSetting: Int,
        /** `sync` — `"async"` | `"adaptive"` | `"sync"`. */
        val syncType: String,
        /** `channels` — channel count. */
        val channelCount: Int,
        /** `subslot` — subslot size in bytes. */
        val subslotSize: Int,
        /** `bits` — bit resolution. */
        val bitResolution: Int,
        /** `rates` — sample rates sorted ascending. */
        val sampleRates: List<Int>,
        /** `range` — continuous-range bounds `[lower, upper]`, or null for discrete. */
        val continuousRange: IntRange?,
        /** `fmt` — `"pcm"` | `"dsd_raw"`. */
        val formatType: String,
        /** `speed` — `"full"` | `"high"` | `"super"`. */
        val usbSpeedClass: String,
        /** `uac` — UAC version: 1 or 2. */
        val uac: Int,
    )

    /**
     * Reason a profile alt was excluded from the Witness wire payload.
     *
     * Callers log these with structured event `witness_alt_skipped_v1` at INFO
     * for operational observability.
     */
    public sealed class SkipReason {
        /** [SyncType.UNKNOWN] — engine cannot attest sync type for this alt. */
        public data class UnknownSyncType(val rawSyncType: SyncType) : SkipReason()

        /**
         * [DescriptorProfile.formatType] is neither 0x01 (PCM) nor 0x06 (DSD RAW) —
         * not a format class Vox can attest.
         */
        public data class UnsupportedFormatType(val rawFormatType: Int) : SkipReason()
    }

    /**
     * Maps [profile] to a [PublicProfile], or returns a [SkipReason] when the
     * alt should be excluded.
     *
     * Callers filter [Result.isFailure] before serialization; skipped alts are
     * not transmitted.
     */
    public fun toPublicSlice(profile: DescriptorProfile): Result<PublicProfile, SkipReason> {
        // explicit when; .name.lowercase() produces wrong values.
        val syncString = when (profile.syncType) {
            SyncType.ASYNCHRONOUS -> "async"
            SyncType.ADAPTIVE     -> "adaptive"
            SyncType.SYNCHRONOUS  -> "sync"
            SyncType.UNKNOWN      -> return Result.failure(SkipReason.UnknownSyncType(profile.syncType))
        }

        // explicit when; binary else silently mislabels non-standard bytes.
        val fmtString = when (profile.formatType) {
            DescriptorProfile.FORMAT_TYPE_PCM      -> "pcm"
            DescriptorProfile.FORMAT_TYPE_RAW_DATA -> "dsd_raw"
            else -> return Result.failure(SkipReason.UnsupportedFormatType(profile.formatType))
        }

        // UsbSpeedClass enum names already match wire schema (FULL→"full", HIGH→"high",
        // SUPER→"super"). Verified: .name.lowercase() IS correct for this enum —
        // unlike SyncType. Test 9 in ProfileCanonicalParityTest guards any future divergence.
        val speedString = profile.usbSpeedClass.name.lowercase()

        val uac = if (profile.isUac1) 1 else 2

        return Result.success(
            PublicProfile(
                interfaceNumber = profile.interfaceNumber,
                alternateSetting = profile.alternateSetting,
                syncType = syncString,
                channelCount = profile.channelCount,
                subslotSize = profile.subslotSize,
                bitResolution = profile.bitResolution,
                // Sorted ascending — load-bearing for hash determinism.
                sampleRates = profile.sampleRates.sorted(),
                // null is lawful — emitted as JSON null, never omitted.
                continuousRange = profile.continuousRange,
                formatType = fmtString,
                usbSpeedClass = speedString,
                uac = uac,
            )
        )
    }
}

/**
 * Minimal Result type scoped to [ProfileMapper].
 *
 * Kotlin's stdlib `Result<T>` is value-class based and cannot carry a typed
 * failure (`Throwable` only). This sealed class provides a typed
 * `Result<V, E>` used only within ProfileMapper's mapping boundary.
 *
 * NOT a general-purpose utility — do not promote outside ProfileMapper.
 */
public sealed class Result<out V, out E> {
    public data class Success<V>(val value: V) : Result<V, Nothing>()
    public data class Failure<E>(val error: E) : Result<Nothing, E>()

    public val isSuccess: Boolean get() = this is Success
    public val isFailure: Boolean get() = this is Failure

    public companion object {
        public fun <V> success(value: V): Result<V, Nothing> = Success(value)
        public fun <E> failure(error: E): Result<Nothing, E> = Failure(error)
    }
}
