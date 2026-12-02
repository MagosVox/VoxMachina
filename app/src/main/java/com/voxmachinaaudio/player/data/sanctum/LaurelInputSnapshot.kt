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

/**
 * Pure-typed input bundle consumed by [evaluateLineageOneShots] in
 * [SanctumLaurelReducers] and by the below-floor + above-floor branches of
 * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel.computeListenerLaurelsState].
 *
 * The snapshot exists so the reducer predicates can operate on a stable,
 * thread-safe value type — no DAO access, no engine-counter-row field
 * reach-through — and remain unit-testable
 * from a non-Android harness.
 *
 * **Derivation** (each field is computed by [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel]
 * from `sanctum_events` spine queries):
 *
 * @property lifetimeMaxLibrarySize Widest catalog size ever observed. The
 *   size-floor predicate is sticky-once-crossed:
 *   a 500-song moment ever observed means the catalog crossed the floor,
 *   so lifetime-max is the correct snapshot here.
 *   Source: `MAX(intValue) WHERE axis='library_scan_total'`.
 * @property latestLosslessRatioX10000 Lossless-share basis points (0..10000) from
 *   the **most recent** library scan. Naming follows the actual derivation
 *   the **most recent** library scan. Naming follows the actual derivation.
 *   once stamped, so the "latest" snapshot only governs whether the threshold
 *   is currently observable (gating the first-cross stamp).
 *   Source: latest `intValue WHERE axis='library_scan_lossless_ratio'`.
 * @property latestDsdRatioX10000 DSD-share basis points from the most recent scan.
 *   Same naming rationale as [latestLosslessRatioX10000].
 *   Source: latest `intValue WHERE axis='library_scan_dsd_ratio'`.
 * @property oneShotTenTapsAtTs First-grant timestamp for the Ten Taps one-shot;
 *   null when never tapped. Source: `MIN(startTs) WHERE axis='ui_gesture' AND value='ten_taps'`.
 * @property oneShotFirstWatchAtTs `PackageInfo.firstInstallTime` (epoch ms) read
 *   from `PackageManager` at laurel-eval time. Null on
 *   `PackageManager.NameNotFoundException` (vanishingly rare for own-package);
 *   when null the laurel evaluates as undetermined (NOT granted by default) —
 *   silent grant-to-all is the wrong fallback. Lives outside the spine and is
 *   preserved across the targeted Migration script.
 * @property totalAudibleMs Total audible time across every listening interval row.
 *   Source: `SUM(endTs - startTs) WHERE axis IN ('fidelity', 'heretical_listening')`
 *   via [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.sumAllAudibleDurationMsUnion]
 *   (heretical listening unioned). Drives the
 *   universal 5h floor predicate at [LAURELS_FLOOR_MS] and the
 *   [com.voxmachinaaudio.player.ui.viewmodel.WitnessedAudibleState] empty-gate.
 * @property twilightAudibleMs Audible-ms in the evening watch (localHour 20..23 inclusive).
 *   Source: `SUM(endTs - startTs) WHERE axis IN ('fidelity', 'heretical_listening') AND localHour BETWEEN 20 AND 23`
 *   via [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.sumDurationTwilightHoursUnion]
 *   (heretical listening unioned).
 *   Feeds the twilight_watch ladder evaluation.
 * @property bpAudibleMs Bit-Perfect audible-ms (numerator of the Disciplined Hand ratio).
 *   Denominator is [totalAudibleMs]. Stored separately so the per-laurel floor check at
 *   [com.voxmachinaaudio.player.data.sanctum.DISCIPLINED_HAND_FLOOR_MS] (50h) can gate
 *   on [totalAudibleMs] before computing the ratio.
 *   Source: `SUM(endTs - startTs) WHERE axis='fidelity' AND value='BIT_PERFECT'`
 *   via [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.sumDurationWhereFidelityEq].
 * @property wholeTrackCount Whole-track session count (numerator of the Unhastened ratio).
 *   Denominator is [sessionStartCount]. Stored separately for the per-laurel floor at
 *   [com.voxmachinaaudio.player.data.sanctum.UNHASTENED_FLOOR_STARTS] (100 starts).
 *   Source: `COUNT(*) WHERE axis='session' AND value='whole_track'`
 *   via [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.countWholeTrackSessions].
 * @property sessionStartCount Session-start count (denominator of the Unhastened ratio).
 *   Source: `COUNT(*) WHERE axis='session_start'`
 *   via [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.countSessionStarts]
 *   (returns Int at the DAO; cast to Long at the wiring site).
 * @property peakDayAudibleMs Peak single calendar-day audible-ms (start-day-attributed).
 *   Source: `MAX(SUM(endTs-startTs)) GROUP BY dayKey WHERE axis IN ('fidelity', 'heretical_listening')`
 *   via [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.peakSingleDayAudibleMsUnion]
 *   (heretical listening unioned).
 *   Feeds the full_cycle ladder. dayKey attribution follows SanctumWriter.kt start-day convention.
 * @property peakSingleSongPlays Peak whole-track plays of any single song.
 *   Source: `MAX(COUNT(*)) GROUP BY songId WHERE axis IN ('session', 'heretical_completion') AND value='whole_track' AND songId IS NOT NULL`
 *   via [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.peakSingleSongPlaysUnion]
 *   (heretical completions unioned; taste-prediction is fidelity-orthogonal).
 *   Feeds the cantors_anchor ladder.
 */
data class LaurelInputSnapshot(
    val lifetimeMaxLibrarySize: Long,
    val latestLosslessRatioX10000: Int,
    val latestDsdRatioX10000: Int,
    val oneShotTenTapsAtTs: Long?,
    val oneShotFirstWatchAtTs: Long?,
    val totalAudibleMs: Long,
    val twilightAudibleMs: Long,
    val bpAudibleMs: Long,
    val wholeTrackCount: Long,
    val sessionStartCount: Long,
    val peakDayAudibleMs: Long,
    val peakSingleSongPlays: Long,
)
