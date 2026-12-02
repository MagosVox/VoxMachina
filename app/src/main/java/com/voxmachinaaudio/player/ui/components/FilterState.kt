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

package com.voxmachinaaudio.player.ui.components

/**
 * Filter state for the Discerning Sieve dialog — `registry.D3` driver state.
 *
 * Per-facet selections. Empty = identity (no narrowing). Multi-select within facet
 * = OR; cross-facet = AND. UI-reactive runtime state, NOT session-build policy (charter §I.2).
 *
 * Honor-or-refuse: null-valued fields on tracks (e.g., bitDepth = null on API <31
 * MediaStore-origin tracks) are NEVER fabricated — when a filter selects a value,
 * tracks with null in that field are excluded, not fabricated.
 */
data class FilterState(
    val formats: Set<String> = emptySet(),         // Song.formatKey selections, e.g., "audio/flac", "audio/alac"
    val lossyLossless: Set<LossyLossless> = emptySet(),
    val bitDepths: Set<Int> = emptySet(),           // 16, 24, 32 (DSD tracks carry bitDepth=null; absent from this facet)
    val sampleRates: Set<Int> = emptySet(),         // 44100, 48000, 96000 etc.
    val durationBuckets: Set<DurationBucket> = emptySet(),
    val decades: Set<Int> = emptySet(),             // 1970, 1980, 1990 (decade start year)
    val dateAddedBuckets: Set<DateAddedBucket> = emptySet(),
) {
    fun isEmpty(): Boolean =
        formats.isEmpty() && lossyLossless.isEmpty() && bitDepths.isEmpty() &&
        sampleRates.isEmpty() && durationBuckets.isEmpty() &&
        decades.isEmpty() && dateAddedBuckets.isEmpty()
}

enum class LossyLossless { LOSSY, LOSSLESS }

enum class DurationBucket(val rangeMs: LongRange) {
    SHORT(0L until 120_000L),         // <2m
    MEDIUM(120_000L until 300_000L),  // 2-5m
    LONG(300_000L until 600_000L),    // 5-10m
    EPIC(600_000L..Long.MAX_VALUE),   // >10m
}

enum class DateAddedBucket(val withinDays: Long?) {
    LAST_7_DAYS(7L),
    LAST_30_DAYS(30L),
    LAST_YEAR(365L),
    OLDER(null),  // null sentinel = "older than 1 year"
}
