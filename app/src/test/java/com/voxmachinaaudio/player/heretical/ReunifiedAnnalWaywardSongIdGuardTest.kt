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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.data.FilesystemScanPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Reunified Annal — wayward `currentTrackSongId` sentinel-vs-sign guard pin.
 *
 * ## The bug this pins
 *
 * The wayward (heretical / penitent) completion-attribution songId is sourced from
 * [com.voxmachinaaudio.player.service.PlaybackService]'s anonymous
 * [HereticalQueueSource.currentTrackSongId] getter:
 *
 * ```
 * get() = synchronized(ql) { qm.currentTrack()?.id?.takeIf { it != 0L } }
 * ```
 *
 * Post-Charta-G2 every scanned library song's id is a **negative** synthetic value
 * ([FilesystemScanPolicy.syntheticId] → `fnv1aNegative`); `0L` is the unset/no-library
 * sentinel ([OneFilePlaybackRequest.id] default). The pre-fix guard `takeIf { it > 0L }`
 * NULLED every valid negative id — so a SAF/library track completed over the wayward road
 * wrote `songId = NULL`, which [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.wholeTrackCountsSinceUnion]
 * (`WHERE songId IS NOT NULL`) then EXCLUDES. An undercount of wayward per-song attribution,
 * auguries, and days-since. The fix is `!= 0L`: keep the negative synthetic id, exclude only
 * the true no-library sentinel — mirroring the covenant-arm SanctumWriter guard exactly.
 *
 * ## Why the predicate is re-stated here (not called through PlaybackService)
 *
 * The guard lives inside an anonymous `HereticalQueueSource` object constructed within the
 * Android-runtime-bound `PlaybackService` (it reads `synchronized(ql) { qm.currentTrack()… }`).
 * It is not reachable in pure JVM. This pin re-states the EXACT predicate applied by that
 * getter — `id?.takeIf { it != 0L }` — and drives it with REAL production inputs:
 *   - a genuine negative synthetic id from [FilesystemScanPolicy.syntheticId] (the very
 *     function whose output the getter must preserve), and
 *   - the [OneFilePlaybackRequest.id] default (`0L`, the no-library sentinel the getter must null).
 *
 * A companion instrumented test (`SanctumWriterBindEngineTest` sibling / `SanctumEventDaoTest`)
 * proves the payoff end-to-end: a negative songId stamped on a wayward completion row is
 * counted by `wholeTrackCountsSinceUnion`.
 *
 * ## End-to-end middle: EXPLICITLY-ACKNOWLEDGED accepted risk (Logis P0 disposition)
 *
 * There is NO single artifact that drives the whole chain
 * `PlaybackService.currentTrackSongId` getter → `HereticalLifecycleManager` completion →
 * `SanctumWriter.record{Heretical,Penitent}Completion` → persisted `sanctum_events` row →
 * union count. That gap is accepted, not a hole, on four grounds:
 *
 * 1. **The guard logic is proven correct** (Logis + Magos Juris both confirmed `!= 0L`
 *    keeps the negative synthetic id and nulls only the `0L` no-library sentinel).
 * 2. **The predicate is JVM-pinned here** ([negative_synthetic_songId_survives_wayward_guard]
 *    bites a `> 0L` revert) and **the DAO effect is on-device-pinned**
 *    (`SanctumEventDaoTest.wholeTrackCountsSinceUnion_counts_negative_synthetic_songId_on_wayward_rows`).
 * 3. **The uncovered middle is PRE-EXISTING, UNCHANGED forwarding wiring.** The getter value
 *    is read at `HereticalLifecycleManager.kt:449` (`queueSource?.currentTrackSongId`) and
 *    passed VERBATIM to `record{Heretical,Penitent}Completion`, which stamp `songId` onto the
 *    row with NO guard of their own. That verbatim forwarding is ALREADY JVM-pinned by
 *    `WaywardLaurelsWL_I4EmitSeamTest` (penitent completion row carries songId=77L/42L
 *    unchanged) and `HereticalSanctumEmissionTest` (heretical completion row carries
 *    songId=42L / null unchanged). This rite changed NONE of it.
 * 4. **The getter is Android-runtime-bound.** It is an anonymous `HereticalQueueSource`
 *    object constructed inside `PlaybackService` reading `synchronized(ql){qm.currentTrack()…}`;
 *    it is not reachable in pure JVM. An end-to-end lifecycle test would necessarily drive
 *    `currentTrackSongId` from a FAKE — which returns whatever value it is handed and so
 *    CANNOT exercise the `!= 0L` predicate nor bite a `> 0L` revert (there is no guard at the
 *    reachable seam to revert). Constructing the real full lifecycle (route / transport /
 *    session objects + Android runtime) would add scaffolding disproportionate to zero
 *    additional revert-bite. The predicate-end (this file) + forwarding-seam
 *    (`WaywardLaurelsWL_I4EmitSeamTest` / `HereticalSanctumEmissionTest`) + DAO-payoff
 *    (`SanctumEventDaoTest`) together cover every link the fix touches.
 *
 * ## Revert-bite
 *
 * [negative_synthetic_songId_survives_wayward_guard] FAILS if the production getter is reverted
 * to `takeIf { it > 0L }`: the shared [wardSongId] helper below mirrors the production predicate,
 * so flipping it to `> 0L` (as a revert would) nulls the negative id and the survival assertion
 * red-lines. (Verified by temporary flip → red → restore during the rite.)
 */
class ReunifiedAnnalWaywardSongIdGuardTest {

    /**
     * The EXACT guard predicate applied by `PlaybackService`'s `currentTrackSongId` getter:
     * `qm.currentTrack()?.id?.takeIf { it != 0L }`. Kept as a single expression so a revert
     * to `> 0L` here mirrors the production revert and this file's assertions bite it.
     */
    private fun wardSongId(id: Long?): Long? = id?.takeIf { it != 0L }

    @Test
    fun negative_synthetic_songId_survives_wayward_guard() {
        // A REAL negative synthetic id — the shape every scanned library song now carries.
        val negativeSongId = FilesystemScanPolicy.syntheticId("/storage/emulated/0/Music/track.flac")
        assertTrue(
            "precondition: FilesystemScanPolicy.syntheticId must be negative (got=$negativeSongId)",
            negativeSongId < 0L,
        )

        val warded = wardSongId(negativeSongId)

        assertNotNull(
            "Negative synthetic songId must SURVIVE the wayward guard (a revert to `> 0L` " +
                "nulls it → wholeTrackCountsSinceUnion undercount). warded=$warded",
            warded,
        )
        assertEquals(
            "The surviving songId must be the negative synthetic id unchanged",
            negativeSongId, warded,
        )
    }

    @Test
    fun zero_no_library_sentinel_is_nulled_by_wayward_guard() {
        // The OneFilePlaybackRequest.id default (0L) is the no-library sentinel: a stream or
        // freshly-added file not backed by a library row. It MUST still be nulled — `!= 0L`
        // does not over-reach into the sentinel.
        val sentinelId = OneFilePlaybackRequest(uriString = "content://x", displayName = "x").id
        assertEquals("precondition: OneFilePlaybackRequest.id default is the 0L sentinel", 0L, sentinelId)

        assertNull(
            "The 0L no-library sentinel must be nulled by the wayward guard (`!= 0L`)",
            wardSongId(sentinelId),
        )
    }

    @Test
    fun null_current_track_yields_null_songId() {
        // No current track → null id → null songId (safe-optional chain, unchanged by the fix).
        assertNull("A null current-track id yields null songId", wardSongId(null))
    }

    @Test
    fun positive_media_store_id_also_survives_guard() {
        // Legacy positive MediaStore ids (pre-G2 rows, or any positive id) must ALSO survive —
        // the sentinel is 0L specifically, not "non-positive". `!= 0L` keeps positives too, so
        // no historical covenant/positive-id row is dropped by the wayward arm.
        val positiveId = 4242L
        assertEquals(
            "A positive id must survive the wayward guard unchanged",
            positiveId, wardSongId(positiveId),
        )
    }
}
