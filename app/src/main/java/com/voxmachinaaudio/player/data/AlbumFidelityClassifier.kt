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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.WITNESSED_FAMILY_FORMAT_KEYS
import com.voxmachinaaudio.player.common.classifyMime
import com.voxmachinaaudio.player.common.normalizeMime

/**
 * Per-track fidelity classification: tier + exact value, honestly derived from witnessed
 * [Song] fields only. Public: [AlbumFidelityClassifier.aggregate]
 * folds a list of these into an [AlbumFidelity] for the album-cohort shelf stamp; the
 * per-track render sites consume [AlbumFidelityClassifier.trackFidelity] directly.
 */
data class TrackFidelity(
    val tier: FidelityTier,
    val value: FidelityValue,
)

/**
 * Side-effect-free, format-agnostic album-fidelity aggregation. Reads [Song] fields only —
 * **zero** `ui/` dependency. No I/O, no Android dependency, no fabrication: null in, null out (Charter §I.1).
 *
 * The null-bitDepth branch reads [Song.codecClass], a `common` type; this object depends on `common`
 * alone, never on `audio/`.
 */
object AlbumFidelityClassifier {

    /**
     * Classifies a single track's source fidelity from witnessed fields only.
     *
     * Returns `null` when unwitnessed:
     *  - DSD with no witnessed sample rate ([Song.isDsd] `true`, [Song.sampleRate] `null`).
     *  - Non-DSD with no witnessed sample rate at all.
     *  - Non-DSD with a witnessed sample rate but null bit depth, where [Song.codecClass] is
     *    `LOSSLESS`, `UNCOMPRESSED`, or `UNKNOWN`: a null
     *    bit depth on a lossless-shaped row is unwitnessed, not fabricated LOSSY.
     *
     * **Four-class map (null-bitDepth branch only):** [Song.codecClass] → `LOSSY` keeps the
     * LOSSY stamp; `LOSSLESS`/`UNCOMPRESSED`/`UNKNOWN` → `null` (unwitnessed). [Song.codecClass]
     * is a `common` type the `toSong` mappers derive from the MIME and the codec our readers
     * stored, so this object still imports only `common`: an
     * ALAC `.m4a` with no stored depth lands unwitnessed rather than stamped AAC, and a lossy
     * row reaches this branch because the mappers give it no depth.
     *
     * @see FidelityTier for the standard-lossless boundary (`bitDepth ∈ {16,24}` **and**
     *   `sampleRateHz ∈ {44100,48000}`; anything else lossless-shaped routes to
     *   [FidelityTier.HIRES_OR_DSD]).
     */
    fun classifyTrack(song: Song): TrackFidelity? {
        val sampleRate = song.sampleRate
        val bitDepth = song.bitDepth

        return when {
            song.isDsd && sampleRate != null ->
                TrackFidelity(FidelityTier.HIRES_OR_DSD, FidelityValue.Dsd(sampleRate))

            song.isDsd -> null // DSD with unwitnessed sample rate.

            bitDepth != null && sampleRate != null -> {
                val tier = if (bitDepth in STANDARD_BIT_DEPTHS && sampleRate in STANDARD_SAMPLE_RATES_HZ) {
                    FidelityTier.STANDARD_LOSSLESS
                } else {
                    FidelityTier.HIRES_OR_DSD
                }
                TrackFidelity(tier, FidelityValue.Lossless(bitDepth, sampleRate))
            }

            bitDepth == null && sampleRate != null ->
                when (song.codecClass) {
                    // The FidelityValue.Lossy key is equality-bearing (album-cohort dedup
                    // in [sectionPlan]/[aggregate]). Construct it from the NORMALIZED
                    // mime — the same derivation point the MIME table consults — not
                    // the raw witnessed string, so ingest casing
                    // noise ("audio/mpeg" vs "Audio/MPEG") never splits one cohort into
                    // two. `?: ""` null-fold semantics apply.
                    // An AC-3, E-AC-3 or DTS track keys by its Format key ([Song.formatKey]), so its stamp
                    // names the codec whatever the container; every other track keys as before.
                    CodecClass.LOSSY ->
                        TrackFidelity(
                            FidelityTier.LOSSY,
                            FidelityValue.Lossy(
                                song.formatKey?.takeIf { it in CODEC_NAMED_LOSSY_KEYS }
                                    ?: normalizeMime(song.mimeType) ?: "",
                            ),
                        )
                    CodecClass.LOSSLESS,
                    CodecClass.UNCOMPRESSED,
                    CodecClass.UNKNOWN -> null
                }

            else -> null // sampleRate == null and not DSD — unwitnessed.
        }
    }

    /**
     * Public per-track
     * entry point: classifies a single [song] and wraps it as an [AlbumFidelity] for direct
     * consumption by [com.voxmachinaaudio.player.ui.components.FidelityStamp] on the
     * album track-list rows. Chevron is always [FidelityChevron.NONE] — a single track has
     * no cohort, so there is no deviation to signal. Reuses [classifyTrack]'s tier/value
     * rules verbatim (no duplicated logic). `null` when [song] is unwitnessed (per
     * [classifyTrack]) — the caller renders nothing, duration stays put.
     */
    fun trackFidelity(song: Song): AlbumFidelity? {
        val classified = classifyTrack(song) ?: return null
        return AlbumFidelity(classified.value, classified.tier, FidelityChevron.NONE)
    }

    /**
     * Aggregates a cohort of [tracks] into a single [AlbumFidelity]. Unwitnessed tracks
     * (per [classifyTrack]) are excluded from derivation entirely; if every track is
     * unwitnessed, returns `null` (no stamp).
     *
     * **Majority rule:** if one tier holds strictly the most witnessed tracks, that tier
     * is the stamp tier. Its exact [FidelityValue] is the most-common value within that
     * tier's tracks; internal ties break to the [lowerValue] (never overstate). Chevron:
     * [FidelityChevron.UP] if any witnessed tier ranks above the majority,
     * [FidelityChevron.DOWN] if any ranks below, [FidelityChevron.BOTH] if both,
     * [FidelityChevron.NONE] if the majority tier is the only tier present.
     *
     * **Tie rule:** if 2+ tiers tie for the most witnessed tracks, the stamp tier is
     * the **floor** — the lowest [FidelityTier] present among all witnessed tracks — with
     * chevron forced to [FidelityChevron.UP]. This never overstates the album's fidelity.
     *
     * Derived from [tracks] only — never from any artist-selector context:
     * [MusicRepository.albumsByArtist] / [MusicRepository.albumsByAlbumArtist] inherit
     * this transitively through [MusicRepository.albums].
     */
    fun aggregate(tracks: List<Song>): AlbumFidelity? {
        val witnessed = tracks.mapNotNull(::classifyTrack)
        if (witnessed.isEmpty()) return null

        val byTier = witnessed.groupBy { it.tier }
        val tierCounts = byTier.mapValues { (_, v) -> v.size }
        val maxCount = tierCounts.values.max()
        val topTiers = tierCounts.filterValues { it == maxCount }.keys

        val presentTiers = byTier.keys

        return if (topTiers.size == 1) {
            val majorityTier = topTiers.first()
            val majorityValue = mostCommonValue(byTier.getValue(majorityTier))
            val chevron = chevronFor(majorityTier, presentTiers)
            AlbumFidelity(majorityValue, majorityTier, chevron)
        } else {
            // Genuine tie — floor tier, forced UP, never overstate.
            val floorTier = presentTiers.min()
            val floorValue = mostCommonValue(byTier.getValue(floorTier))
            AlbumFidelity(floorValue, floorTier, FidelityChevron.UP)
        }
    }

    private fun chevronFor(majorityTier: FidelityTier, presentTiers: Set<FidelityTier>): FidelityChevron {
        val hasHigher = presentTiers.any { it.ordinal > majorityTier.ordinal }
        val hasLower = presentTiers.any { it.ordinal < majorityTier.ordinal }
        return when {
            hasHigher && hasLower -> FidelityChevron.BOTH
            hasHigher -> FidelityChevron.UP
            hasLower -> FidelityChevron.DOWN
            else -> FidelityChevron.NONE
        }
    }

    /**
     * Most-common [FidelityValue] within a single-tier cohort of [TrackFidelity]. Ties
     * break to the **lower** value per [lowerValue] — never overstate.
     */
    private fun mostCommonValue(cohort: List<TrackFidelity>): FidelityValue {
        val counts = cohort.groupingBy { it.value }.eachCount()
        val maxCount = counts.values.max()
        val tiedValues = counts.filterValues { it == maxCount }.keys
        return tiedValues.reduce { a, b -> lowerValue(a, b) }
    }

    /**
     * Deterministic "lower" ordering between two same-tier [FidelityValue]s, used to
     * break ties conservatively (never picks the higher/better value).
     *
     * - [FidelityValue.Lossless]: compares `(bitDepth, sampleRateHz)` lexicographically.
     * - [FidelityValue.Dsd]: compares `rateHz`.
     * - [FidelityValue.Lossy]: no inherent "lower" — falls back to `mimeType`
     *   lexicographic order for determinism (first alphabetically).
     *
     * Same-tier cohorts never mix [FidelityValue] subtypes in practice ([classifyTrack]
     * derives value type from tier), so the `else` branch is defense-in-depth.
     */
    private fun lowerValue(a: FidelityValue, b: FidelityValue): FidelityValue = when {
        a is FidelityValue.Lossless && b is FidelityValue.Lossless ->
            if (compareValuesBy(a, b, { it.bitDepth }, { it.sampleRateHz }) <= 0) a else b

        a is FidelityValue.Dsd && b is FidelityValue.Dsd ->
            if (a.rateHz <= b.rateHz) a else b

        a is FidelityValue.Lossy && b is FidelityValue.Lossy ->
            if (a.mimeType <= b.mimeType) a else b

        else -> a // Defense-in-depth: mixed subtypes shouldn't occur within one tier.
    }

    private val STANDARD_BIT_DEPTHS = setOf(16, 24)
    private val STANDARD_SAMPLE_RATES_HZ = setOf(44_100, 48_000)

    /**
     * The Format keys that name a lossy codec whatever its container: the witnessed family's keys
     * the MIME table classes LOSSY (`ac3`, `eac3`, `dts`), the only keys the Lossy
     * stamp takes from [Song.formatKey]. Every other lossy codec keeps its container's stamp.
     * Derived from the one family table.
     */
    internal val CODEC_NAMED_LOSSY_KEYS: Set<String> =
        WITNESSED_FAMILY_FORMAT_KEYS.values.filter { classifyMime(it, isDsd = false) == CodecClass.LOSSY }.toSet()
}
