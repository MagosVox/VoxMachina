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

package com.voxmachinaaudio.player.data.sanctum

import com.voxmachinaaudio.player.data.db.sanctum.BucketDurationRow
import com.voxmachinaaudio.player.data.db.sanctum.FidelityRow
import com.voxmachinaaudio.player.data.db.sanctum.SessionRow
import com.voxmachinaaudio.player.ui.viewmodel.EarnedLaurel
import com.voxmachinaaudio.player.ui.viewmodel.HistogramRow

/**
 * Pure reducer functions consumed by
 * [SanctumWriter]'s read-side published flows and by
 * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel].
 *
 * Append-only structure is preserved by:
 *  - keeping every reducer file-level (no shared receiver / no companion);
 *  - pure functions only (no DAO access — callers supply pre-fetched rows);
 *  - distinct names per reducer (no overloads to shadow).
 *
 * Constants used by reducers live alongside the public API at the bottom
 * of the file so more can be added without re-flowing the visible call sites.
 */

/**
 * BP-streak current — count consecutive `axis='session' value='whole_track'`
 * rows from the tail (most recent) where bit 0 of [SessionRow.intValue]
 * (BP_PURE) is set. Stops at the first row with bit 0 clear.
 *
 * Caller passes the tail in `startTs DESC` order (e.g.
 * `dao.selectRecentSessions(500)`). Sub-threshold sessions never reach
 * `axis='session'` rows, so the streak survives skips — consumed
 * by NowPlaying's Kindled Cog.
 */
fun computeCurrentBpStreak(recentSessionsDesc: List<SessionRow>): Int {
    var streak = 0
    for (row in recentSessionsDesc) {
        val attrs = row.intValue ?: 0L
        if ((attrs and BP_PURE_BIT) == BP_PURE_BIT) {
            streak += 1
        } else {
            break
        }
    }
    return streak
}

/**
 * BP-streak best — longest run of consecutive BP-pure sessions across the
 * entire history. Caller passes rows in `startTs ASC` order
 * (`dao.selectAllSessions()`).
 */
fun computeBestBpStreak(allSessionsAsc: List<SessionRow>): Int {
    var best = 0
    var current = 0
    for (row in allSessionsAsc) {
        val attrs = row.intValue ?: 0L
        if ((attrs and BP_PURE_BIT) == BP_PURE_BIT) {
            current += 1
            if (current > best) best = current
        } else {
            current = 0
        }
    }
    return best
}

/**
 * Longest-vigil reducer — total ms across the longest run of audible
 * fidelity intervals where the gap between consecutive intervals never
 * meets or exceeds [VIGIL_GAP_THRESHOLD_MS].
 *
 * Caller may pass rows in any order; reducer sorts defensively by
 * `startTs ASC`. Pause-cleave guarantees fidelity rows == audible
 * intervals, so the resulting figure is wall-clock audible time, not
 * pipeline-emitted time.
 *
 * A 5-min wall-clock gap between audible
 * intervals (any cause) breaks a vigil.
 */
fun computeLongestVigil(fidelityRows: List<FidelityRow>): Long {
    if (fidelityRows.isEmpty()) return 0L
    val sorted = fidelityRows.sortedBy { it.startTs }
    var best = 0L
    var current = 0L
    var lastEndTs = 0L
    var first = true
    for (r in sorted) {
        // First iteration cannot break a vigil — there is no prior interval
        // to gap from. Subsequent iterations break the run when the wall-
        // clock gap between intervals meets or exceeds the threshold.
        if (!first && r.startTs - lastEndTs >= VIGIL_GAP_THRESHOLD_MS) {
            if (current > best) best = current
            current = 0L
        }
        current += (r.endTs - r.startTs).coerceAtLeast(0L)
        lastEndTs = r.endTs
        first = false
    }
    return maxOf(best, current)
}

/**
 * Normalize an artist label for use as a refrain-grouping key.
 *
 * Trims, lower-cases (`Locale.getDefault()` — see asymmetry note below),
 * collapses runs of inner whitespace to a single space. Returns the
 * empty string for null or blank input — the sentinel that the DAO's
 * refrain query filters out (`AND artistId IS NOT NULL`) is the
 * empty-key collapse to null at insert time, not here. Pure function;
 * safe to call on any thread.
 *
 * **Declared asymmetry:**
 * The lowercase below is bare `.lowercase()` = `Locale.getDefault()`,
 * NOT `Locale.ROOT`. This diverges from the Library-cohort aggregation
 * in [data.MusicRepository.artists] which uses `Locale.ROOT`. The
 * divergence is preserved (NOT unified) because the output of this
 * function persists into `sanctum_events.artistId` (Room column; live
 * schema v29), and re-keying existing frozen rows to `Locale.ROOT` would
 * silently split refrains for any Turkish-locale device that originally
 * inserted dotless-i (`"ıstanbul"`) keys. This is the stable-anchor
 * invariant (architecture.md, Stable-Anchor Recovery): frozen Sanctum keys
 * are never re-keyed in place — additive nullable columns remain lawful
 * (precedent `MIGRATION_27_28`); it is row re-keying, not schema evolution,
 * that is forbidden here. The Library cohort keys live transiently in
 * `Map<String, List<Song>>` and never compare against Sanctum keys, so
 * the asymmetry is consequence-free at runtime.
 */
fun normalizeArtistId(rawArtist: String?): String {
    if (rawArtist.isNullOrBlank()) return ""
    return rawArtist
        .trim()
        .lowercase()
        .replace(WHITESPACE_RUN, " ")
}

/** Bit 0 of `axis='session'` `intValue` = BP_PURE (see SanctumEventEntity KDoc). */
const val BP_PURE_BIT: Long = 1L

/** Bit 1 of `axis='session'` `intValue` = CONVOLVER_ACTIVE. */
const val CONVOLVER_BIT: Long = 2L

/**
 * Bit 0 of `axis='augury_unlock'` intValue = precision flag (1 = precise event-time
 * write; 0 = install-time approximate fixup row).
 *
 * Value `1L` — numerically identical to `BP_PURE_BIT` but axis-scoped to
 * `augury_unlock` rows; never used on `session` rows. These constants are NOT
 * composable via OR — `BP_PURE_BIT | AUGURY_UNLOCK_PRECISE_BIT = 1L` would
 * silently collapse both semantics. Axis-gate at the SQL/Kotlin layer
 * (`WHERE axis = 'augury_unlock'`) before any bit-AND read.
 *
 * SQL-literal hazard (mirrors CONVOLVER_BIT pattern): if a future SQL query
 * filters on this bit value, the literal `1` must be co-updated when the
 * constant value changes.
 */
const val AUGURY_UNLOCK_PRECISE_BIT: Long = 1L

/** Five-minute audible-gap threshold (Vigil Definition). */
const val VIGIL_GAP_THRESHOLD_MS: Long = 5L * 60_000L

private val WHITESPACE_RUN = Regex("\\s+")

/**
 * Universal 5h audible-floor for Listener Laurels: 5 * 3600 * 1000 ms.
 *
 * Kept in the reducer file because the threshold remains reducer-domain
 * doctrine — it gates which ladder rows are evaluated, even though the
 * consumer of the gate is the ViewModel's
 * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel.computeListenerLaurelsState]
 * inline branch directly.
 */
const val LAURELS_FLOOR_MS: Long = 18_000_000L

/**
 * Evaluates the four lineage one-shots (Ten Taps, First Watch, Lossless
 * Catalog, DSD-Rich Catalog) against [snapshot]. Pure field reads — no IO,
 * no class capture.
 *
 * Returns a mutable list so the caller can append ladder-derived laurels and
 * apply the canonical sort comparator in one place.
 *
 * **One-shot semantics:** Ten Taps + First Watch are stamp-presence checks
 * (non-null timestamp granted unconditionally). Lossless / DSD-rich catalogs are live ratio+floor
 * predicates against the latest scan stats; first-cross stamping is the
 * caller's concern.
 */
fun evaluateLineageOneShots(snapshot: LaurelInputSnapshot): MutableList<EarnedLaurel> {
    val earned = mutableListOf<EarnedLaurel>()

    // Adept of the Ten Taps
    if (snapshot.oneShotTenTapsAtTs != null) {
        earned += buildOneShot(LaurelCatalog.tenTaps, statLine = null)
    }

    // Faithful of the First Watch — when `firstInstallTime` was readable
    // (own-package read essentially always succeeds; the null branch is the
    // documented `NameNotFoundException` undetermined posture).
    if (snapshot.oneShotFirstWatchAtTs != null) {
        earned += buildOneShot(LaurelCatalog.firstWatch, statLine = null)
    }

    // The Lossless Catalog — live check (≥95% lossless AND ≥500 songs).
    val losslessRatioX10000 = snapshot.latestLosslessRatioX10000
    if (losslessRatioX10000 >= SanctumThresholds.LOSSLESS_CATALOG_RATIO_THRESHOLD &&
        snapshot.lifetimeMaxLibrarySize >= SanctumThresholds.LOSSLESS_CATALOG_SIZE_FLOOR
    ) {
        val pct = losslessRatioX10000 / 100
        earned += buildOneShot(
            LaurelCatalog.losslessCatalog,
            statLine = "$pct% of your catalog is lossless",
        )
    }

    // The DSD-Rich Catalog — live check (≥30% DSD AND derived count ≥100).
    // DSD song count is derived from lifetime-max library × DSD ratio. The exact
    // count is not stored separately on the spine; the derived approximation is
    // retained (TODO: promote to a dsd-count axis if needed).
    val dsdRatioX10000 = snapshot.latestDsdRatioX10000
    val approxDsdSongCount = (snapshot.lifetimeMaxLibrarySize * dsdRatioX10000) / 10_000L
    if (dsdRatioX10000 >= SanctumThresholds.DSD_RICH_CATALOG_RATIO_THRESHOLD &&
        approxDsdSongCount >= SanctumThresholds.DSD_RICH_CATALOG_SONG_FLOOR
    ) {
        val pct = dsdRatioX10000 / 100
        earned += buildOneShot(
            LaurelCatalog.dsdRichCatalog,
            statLine = "$pct% of your catalog is DSD",
        )
    }

    // Steward of the Faded Scrolls — live check (≤40% lossless AND ≥500 songs).
    // Mutual-exclusion with losslessCatalog is structural — the predicates are
    // naturally disjoint (4000..9499 basis points yields neither honor).
    // Reuses the losslessRatioX10000 local already bound above — single read, no double-fetch.
    if (losslessRatioX10000 <= SanctumThresholds.STEWARD_LOSSLESS_CEILING_BP &&
        snapshot.lifetimeMaxLibrarySize >= SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR
    ) {
        val lossyPct = 100 - (losslessRatioX10000 / 100)
        earned += buildOneShot(
            LaurelCatalog.stewardOfTheFadedScrolls,
            statLine = "$lossyPct% of your catalog is lossy",
        )
    }

    return earned
}

/**
 * Builds an [EarnedLaurel] for a lineage one-shot.
 * [statLine] is null for Ten Taps / First Watch (no numeric stat);
 * empty string is used to preserve the EarnedLaurel non-null contract.
 */
private fun buildOneShot(
    oneShot: OneShot,
    statLine: String?,
): EarnedLaurel = EarnedLaurel(
    rankPath = oneShot.rankPath,
    statLine = statLine ?: "",
    citation = oneShot.citation,
    color = oneShot.color,
    classSortKey = 0,
    axisSortKey = oneShot.axisId,
)

/**
 * Pure per-bucket sharePercent computation for histogram rendering.
 *
 * Each row's `sharePercent = totalMs * 100.0 / sum(rows.totalMs)`. The
 * denominator is drawn from the SAME row list as the numerators — same-axis
 * sum — so the returned list sums to 100% by construction (modulo
 * floating-point precision in display rounding).
 *
 * **Why same-axis sum:** codec-axis numerators paired with a fidelity-axis
 * denominator under-summed to ~89.7% due to axis-lifecycle asymmetry in
 * [com.voxmachinaaudio.player.data.sanctum.SanctumWriter]. Per-axis
 * denominator eliminates this class of defect categorically. Reused by
 * any histogram surface (no synthesized vocabulary to
 * fill the gap, no cross-axis denominator).
 *
 * Rows with `totalMs <= 0L` are filtered before sum, so a zero-duration
 * tail row cannot inflate the denominator. Empty input returns empty
 * output. Single-row input returns one row at 100.0%.
 *
 * Caller controls the label-mapping convention (verbatim publisher
 * vocabulary); this helper
 * only does the arithmetic.
 */
fun computeHistogramSharePercents(
    rows: List<BucketDurationRow>,
    labelOf: (BucketDurationRow) -> String,
    hoursOf: (BucketDurationRow) -> Double,
): List<HistogramRow> {
    val filtered = rows.filter { it.totalMs > 0L }
    val total = filtered.sumOf { it.totalMs }
    if (total <= 0L) return emptyList()
    return filtered.map { row ->
        HistogramRow(
            label = labelOf(row),
            hours = hoursOf(row),
            sharePercent = row.totalMs * 100.0 / total,
        )
    }
}

/**
 * Builds the complete Fidelity histogram row list for §II Witnessed Audible,
 * denominating **all** rows (covenant + set-apart wayward) against the supplied
 * [unionTotalMs] — the result of [SanctumEventDao.sumAllAudibleDurationMsUnion].
 *
 * **Why a dedicated helper (not the existing [computeHistogramSharePercents]):**
 * the existing helper denominates each row against the *axis-sum of the rows it
 * processes* (per-axis discipline). For the Fidelity table that would
 * make covenant rows read as a share of covenant-only hours, while the two wayward
 * rows read against different denominators — an incoherent column. With the union
 * total as the common denominator the column sums to 100% of everything heard,
 * which is the only denominator consistent with the reconciliation invariant.
 * Per-axis discipline still applies to the Format table
 * (unchanged).
 *
 * **Reconciliation is exact:** covenant fidelity rows (Σ = covenant audible) +
 * Heretical row (= [hereticalMs]) + Penitent row (= [penitentMs]) = [unionTotalMs]
 * by construction — the three summands ARE the union. The two wayward rows cannot
 * drift from the total because they ARE two of its three summands.
 *
 * **Set-apart flag:** covenant rows carry `setApart = false` (default). The two
 * wayward rows carry `setApart = true` — a render hint for [ChapterWitnessedAudible];
 * NOT a policy value, not a [RenderFidelity] extension.
 *
 * **Label convention:** every label routes through [fidelityDisplayLabel] at the
 * ViewModel call-site; raw axis keys are passed here, NOT display strings
 * (single mapping site).
 *
 * Returns empty if [unionTotalMs] ≤ 0 (no data).
 */
fun computeFidelityRowsWithUnionDenom(
    covenantRows: List<BucketDurationRow>,
    hereticalMs: Long,
    penitentMs: Long,
    unionTotalMs: Long,
    labelOf: (BucketDurationRow) -> String,
    hereticalLabel: String,
    penitentLabel: String,
): List<HistogramRow> {
    if (unionTotalMs <= 0L) return emptyList()
    val result = mutableListOf<HistogramRow>()
    // Covenant rows — only those with positive duration contribute.
    for (row in covenantRows) {
        if (row.totalMs <= 0L) continue
        result += HistogramRow(
            label = labelOf(row),
            hours = row.totalMs / SanctumTime.MS_PER_HOUR_DOUBLE,
            sharePercent = row.totalMs * 100.0 / unionTotalMs,
            setApart = false,
        )
    }
    // Heretical set-apart row — appended after all covenant rows.
    if (hereticalMs > 0L) {
        result += HistogramRow(
            label = hereticalLabel,
            hours = hereticalMs / SanctumTime.MS_PER_HOUR_DOUBLE,
            sharePercent = hereticalMs * 100.0 / unionTotalMs,
            setApart = true,
        )
    }
    // Penitent set-apart row — appended last.
    if (penitentMs > 0L) {
        result += HistogramRow(
            label = penitentLabel,
            hours = penitentMs / SanctumTime.MS_PER_HOUR_DOUBLE,
            sharePercent = penitentMs * 100.0 / unionTotalMs,
            setApart = true,
        )
    }
    return result
}

/** Minimum total audible-ms for the Disciplined Hand ratio to be evaluated. 50 hours. */
internal const val DISCIPLINED_HAND_FLOOR_MS: Long = 50L * 3_600_000L

/** Minimum session-start count for the Unhastened ratio to be evaluated. */
internal const val UNHASTENED_FLOOR_STARTS: Long = 100L

/**
 * Disciplined Hand ratio evaluator. Returns basis points (0..10000) of
 * BP audible-ms over total audible-ms, or null if floor not met.
 *
 * Floor: ≥ 50h total audible (laurel-internal). Below the floor, ratio
 * over tiny samples misranks early listeners.
 *
 * **Invariant (set-inclusion):** `bpMs <= totalMs` because BP rows are a
 * strict sub-population of fidelity rows (`axis='fidelity' AND value='BIT_PERFECT'`
 * ⊂ `axis='fidelity'`). The `coerceIn(0, 10_000)` clamp is a defensive
 * safety net against a future schema change that breaks the inclusion.
 */
fun computeDisciplinedHandRatio(bpMs: Long, totalMs: Long): Int? {
    if (totalMs < DISCIPLINED_HAND_FLOOR_MS) return null
    if (totalMs == 0L) return null // defensive — unreachable given floor above
    return ((bpMs.toDouble() * 10_000.0) / totalMs.toDouble()).toInt().coerceIn(0, 10_000)
}

/**
 * Unhastened ratio evaluator. Returns basis points (0..10000) of whole-track
 * count over session-start count, or null if floor not met.
 *
 * Floor: ≥ 100 session_starts (laurel-internal). Below the floor, a 1/1
 * listener would rank Magister-Sovereign on first play.
 *
 * **Invariant (writer-emission-ordering):** `wholeTracks <= sessionStarts`.
 * This is a behavioral invariant of [com.voxmachinaaudio.player.data.sanctum.SanctumWriter],
 * not a schema constraint: every `axis='session' value='whole_track'` row is
 * emitted ONLY after a preceding `axis='session_start'` row for the same
 * logical session. The `coerceIn(0, 10_000)` clamp protects against violation
 * modes such as a process crash between the two writes leaving an orphan
 * whole_track, or a future writer change that emits the rows out of order. If
 * the invariant is ever broken, the clamp prevents a ratio > 100% from being
 * displayed; the underlying defect surfaces via the defensive test case.
 */
fun computeUnhastenedRatio(wholeTracks: Long, sessionStarts: Long): Int? {
    if (sessionStarts < UNHASTENED_FLOOR_STARTS) return null
    if (sessionStarts == 0L) return null // defensive — unreachable given floor above
    return ((wholeTracks.toDouble() * 10_000.0) / sessionStarts.toDouble()).toInt().coerceIn(0, 10_000)
}

