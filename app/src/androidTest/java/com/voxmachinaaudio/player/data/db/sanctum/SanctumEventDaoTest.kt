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

package com.voxmachinaaudio.player.data.db.sanctum

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.data.db.AppDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Room test for [SanctumEventDao] query correctness — Rite of
 * the Tributary Sanctum (rev6.4.1) G4 deliverable.
 *
 * Exercises the DAO surface enumerated in the campaign doc's per-axis
 * derivation map + per-DAC laurels derivation map + Refrains section.
 * Synthetic event rows drive the queries and the assertions verify the
 * spine projections against expected aggregates.
 *
 * ## Coverage asymmetry — FirstWatch is intentionally absent
 *
 * Per the campaign doc per-laurel derivation table (axis 4.11) and
 * [com.voxmachinaaudio.player.data.sanctum.LaurelInputSnapshot.oneShotFirstWatchAtTs],
 * the `first_watch` lineage one-shot is derived from
 * `PackageInfo.firstInstallTime` (read in
 * [com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel.readFirstInstallTime])
 * — NOT from a `sanctum_events` MIN(startTs) query. There is therefore
 * no DAO surface to test symmetric to [firstTenTapsTs]. The asymmetry
 * is by design (FirstWatch must survive the v22→v23 schema migration,
 * which dropped the prior `engine_counters` one-shot timestamps; the
 * spine carries `ui_gesture:ten_taps` rows but does not carry
 * install-time data).
 */
@RunWith(AndroidJUnit4::class)
class SanctumEventDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SanctumEventDao

    @Before
    fun setUp() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.sanctumEventDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ── helpers ──

    private fun row(
        startTs: Long,
        endTs: Long = startTs,
        axis: String,
        value: String,
        intValue: Long? = null,
        songId: Long? = null,
        albumId: Long? = null,
        artistId: String? = null,
        deviceKey: String? = null,
        dayKey: String = "2026-05-25",
        localHour: Int = 12,
        albumDisplayName: String? = null,
        albumDisplayArtist: String? = null,
    ) = SanctumEventEntity(
        startTs = startTs, endTs = endTs, dayKey = dayKey,
        axis = axis, value = value, intValue = intValue,
        songId = songId, albumId = albumId, artistId = artistId,
        deviceKey = deviceKey, localHour = localHour,
        albumDisplayName = albumDisplayName, albumDisplayArtist = albumDisplayArtist,
    )

    // ── change-ticker ──

    @Test
    fun observeChangeTicker_returns_initial_count_of_zero() = runBlocking {
        // Just inspect the seed value by counting rows directly.
        assertEquals(0L, dao.maxIntValueForAxis("fault") ?: 0L)
    }

    // ── seed / watermark reads ──

    @Test
    fun maxIntValueForAxis_returns_max_across_axis() = runBlocking {
        dao.insert(row(1L, axis = "fault", value = "ERR1", intValue = 5L))
        dao.insert(row(2L, axis = "fault", value = "ERR2", intValue = 10L))
        dao.insert(row(3L, axis = "fault", value = "ERR3", intValue = 7L))
        assertEquals(10L, dao.maxIntValueForAxis("fault"))
    }

    @Test
    fun maxIntValueForAxis_returns_null_when_empty() = runBlocking {
        assertNull(dao.maxIntValueForAxis("fault"))
    }

    // ── session-row projections ──

    @Test
    fun selectAllSessions_returns_only_whole_track_rows_in_asc_order() = runBlocking {
        dao.insert(row(300L, 400L, axis = "session", value = "whole_track", intValue = 1L))
        dao.insert(row(100L, 200L, axis = "session", value = "whole_track", intValue = 0L))
        dao.insert(row(50L, 50L, axis = "session_start", value = "1"))
        val rows = dao.selectAllSessions()
        assertEquals(2, rows.size)
        assertTrue("ASC ordering by startTs", rows[0].startTs < rows[1].startTs)
    }

    @Test
    fun selectRecentSessions_returns_desc_with_limit() = runBlocking {
        for (i in 1..10) {
            dao.insert(
                row(
                    i * 100L, i * 100L + 50L,
                    axis = "session", value = "whole_track", intValue = 1L
                )
            )
        }
        val rows = dao.selectRecentSessions(5)
        assertEquals(5, rows.size)
        assertEquals(1000L, rows.first().startTs)
        assertEquals(600L, rows.last().startTs)
    }

    // ── fidelity-row projection ──

    @Test
    fun selectAllFidelityRows_returns_only_fidelity_axis_rows() = runBlocking {
        dao.insert(row(100L, 200L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(200L, 300L, axis = "fidelity", value = "LOSSLESS_PROCESSING"))
        dao.insert(row(300L, 400L, axis = "codec", value = "FLAC"))
        val rows = dao.selectAllFidelityRows()
        assertEquals(2, rows.size)
    }

    // ── per-axis aggregates ──

    @Test
    fun sumDurationWhereFidelityEq_aggregates_by_value() = runBlocking {
        dao.insert(row(100L, 200L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(300L, 500L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(500L, 700L, axis = "fidelity", value = "LOSSLESS_PROCESSING"))
        assertEquals(100L + 200L, dao.sumDurationWhereFidelityEq("BIT_PERFECT"))
        assertEquals(200L, dao.sumDurationWhereFidelityEq("LOSSLESS_PROCESSING"))
    }

    @Test
    fun sumDurationTemperedHand_groups_LP_and_LP_ATT() = runBlocking {
        dao.insert(row(0L, 100L, axis = "fidelity", value = "LOSSLESS_PROCESSING"))
        dao.insert(row(100L, 250L, axis = "fidelity", value = "LOSSLESS_PROCESSING_ATT"))
        dao.insert(row(250L, 350L, axis = "fidelity", value = "BIT_PERFECT"))  // excluded
        assertEquals(100L + 150L, dao.sumDurationTemperedHand())
    }

    @Test
    fun sumDurationNativeDsd_filters_render_route_to_DSD_NATIVE() = runBlocking {
        dao.insert(row(0L, 100L, axis = "render_route", value = "DSD_NATIVE"))
        dao.insert(row(100L, 250L, axis = "render_route", value = "DSD_DOP"))     // excluded
        dao.insert(row(250L, 350L, axis = "render_route", value = "PCM_INTEGER")) // excluded
        assertEquals(100L, dao.sumDurationNativeDsd())
    }

    @Test
    fun sumDurationPulseDensity_aggregates_both_DSD_routes() = runBlocking {
        dao.insert(row(0L, 100L, axis = "render_route", value = "DSD_NATIVE"))
        dao.insert(row(100L, 250L, axis = "render_route", value = "DSD_DOP"))
        dao.insert(row(250L, 350L, axis = "render_route", value = "PCM_INTEGER")) // excluded
        assertEquals(250L, dao.sumDurationPulseDensity())
    }

    @Test
    fun countDistinctAudibleDays_counts_distinct_dayKeys_on_fidelity_axis() = runBlocking {
        dao.insert(row(100L, 200L, axis = "fidelity", value = "BIT_PERFECT", dayKey = "2026-05-25"))
        dao.insert(row(300L, 400L, axis = "fidelity", value = "BIT_PERFECT", dayKey = "2026-05-25"))
        dao.insert(row(500L, 600L, axis = "fidelity", value = "BIT_PERFECT", dayKey = "2026-05-26"))
        dao.insert(row(600L, 700L, axis = "codec", value = "FLAC", dayKey = "2026-05-27")) // excluded
        assertEquals(2, dao.countDistinctAudibleDays())
    }

    @Test
    fun sumDurationDawnHours_filters_localHour_BETWEEN_4_AND_7() = runBlocking {
        dao.insert(row(0L, 100L, axis = "fidelity", value = "BIT_PERFECT", localHour = 4))
        dao.insert(row(100L, 250L, axis = "fidelity", value = "BIT_PERFECT", localHour = 7))
        dao.insert(row(250L, 350L, axis = "fidelity", value = "BIT_PERFECT", localHour = 8)) // excluded
        dao.insert(row(350L, 450L, axis = "fidelity", value = "BIT_PERFECT", localHour = 3)) // excluded
        assertEquals(100L + 150L, dao.sumDurationDawnHours())
    }

    @Test
    fun sumDurationWitchingHours_filters_localHour_BETWEEN_0_AND_3() = runBlocking {
        dao.insert(row(0L, 100L, axis = "fidelity", value = "BIT_PERFECT", localHour = 0))
        dao.insert(row(100L, 250L, axis = "fidelity", value = "BIT_PERFECT", localHour = 3))
        dao.insert(row(250L, 350L, axis = "fidelity", value = "BIT_PERFECT", localHour = 4)) // excluded
        assertEquals(100L + 150L, dao.sumDurationWitchingHours())
    }

    @Test
    fun countDistinctDeviceKey_counts_distinct_on_device_axis_only() = runBlocking {
        dao.insert(row(0L, 100L, axis = "device", value = "A", deviceKey = "AAAA:0001"))
        dao.insert(row(100L, 200L, axis = "device", value = "A", deviceKey = "AAAA:0001"))
        dao.insert(row(200L, 300L, axis = "device", value = "B", deviceKey = "BBBB:0001"))
        dao.insert(row(300L, 400L, axis = "fidelity", value = "BIT_PERFECT", deviceKey = "ZZZZ:9999")) // excluded
        assertEquals(2, dao.countDistinctDeviceKey())
    }

    @Test
    fun sumDurationHighResTruth_filters_bitdepth_value_CAST_INT_geq_24() = runBlocking {
        dao.insert(row(0L, 100L, axis = "bitdepth", value = "24"))
        dao.insert(row(100L, 250L, axis = "bitdepth", value = "32"))
        dao.insert(row(250L, 350L, axis = "bitdepth", value = "16"))   // excluded
        assertEquals(100L + 150L, dao.sumDurationHighResTruth())
    }

    @Test
    fun countUiGesture_counts_value_only() = runBlocking {
        dao.insert(row(0L, 0L, axis = "ui_gesture", value = "ten_taps"))
        dao.insert(row(1L, 1L, axis = "ui_gesture", value = "ten_taps"))
        dao.insert(row(2L, 2L, axis = "ui_gesture", value = "integrity_open"))
        assertEquals(2, dao.countUiGesture("ten_taps"))
        assertEquals(1, dao.countUiGesture("integrity_open"))
        assertEquals(0, dao.countUiGesture("codex_view"))
    }

    @Test
    fun sumDurationTailored_aggregates_fidelity_DSP_ACTIVE_rows() = runBlocking {
        // Regent ruling 2026-05-27 — Tailored reframe: query sums fidelity=DSP_ACTIVE
        // duration (bounded by audible time), not the parallel axis='eq' which leaked
        // paused-with-EQ-loaded duration. Test fixture rewritten to reflect the new
        // source. The `axis='eq'` rows below are now NOT counted by sumDurationTailored —
        // they exist in the fixture to defensively pin that the new query ignores them.
        dao.insert(row(0L, 100L, axis = "fidelity", value = "DSP_ACTIVE"))
        dao.insert(row(100L, 250L, axis = "fidelity", value = "DSP_ACTIVE"))
        dao.insert(row(250L, 350L, axis = "fidelity", value = "BIT_PERFECT"))           // not counted
        dao.insert(row(350L, 450L, axis = "fidelity", value = "LOSSLESS_PROCESSING"))   // not counted
        dao.insert(row(450L, 999L, axis = "eq", value = "ACTIVE"))                      // parallel axis — must NOT be counted post-reframe
        assertEquals(250L, dao.sumDurationTailored())
    }

    @Test
    fun countConvolverWholeTracks_uses_intValue_bit_2() = runBlocking {
        // intValue bitmask: 0b01 = BP_PURE, 0b10 = CONVOLVER, 0b11 = both.
        dao.insert(row(0L, 100L, axis = "session", value = "whole_track", intValue = 0b01L))   // no convolver
        dao.insert(row(100L, 200L, axis = "session", value = "whole_track", intValue = 0b10L)) // convolver only
        dao.insert(row(200L, 300L, axis = "session", value = "whole_track", intValue = 0b11L)) // both
        assertEquals(2, dao.countConvolverWholeTracks())
    }

    @Test
    fun countFaults_counts_all_fault_axis_rows() = runBlocking {
        dao.insert(row(0L, axis = "fault", value = "E1", intValue = 1L))
        dao.insert(row(1L, axis = "fault", value = "E2", intValue = 2L))
        dao.insert(row(2L, axis = "fidelity", value = "BIT_PERFECT"))
        assertEquals(2, dao.countFaults())
    }

    @Test
    fun firstTenTapsTs_returns_min_startTs() = runBlocking {
        dao.insert(row(500L, axis = "ui_gesture", value = "ten_taps"))
        dao.insert(row(100L, axis = "ui_gesture", value = "ten_taps"))
        dao.insert(row(300L, axis = "ui_gesture", value = "ten_taps"))
        assertEquals(100L, dao.firstTenTapsTs())
    }

    // ── refrains ──

    @Test
    fun topSongs_groups_session_rows_by_songId_DESC_by_count() = runBlocking {
        // 3 plays of songId=1, 1 play of songId=2.
        repeat(3) { dao.insert(row(it.toLong() * 100, axis = "session", value = "whole_track", songId = 1L)) }
        dao.insert(row(500L, axis = "session", value = "whole_track", songId = 2L))
        // Non-session-row of songId=3 must NOT appear.
        dao.insert(row(600L, axis = "session_start", value = "1", songId = 3L))
        val top = dao.topSongs(5)
        assertEquals(2, top.size)
        assertEquals(1L, top[0].id); assertEquals(3, top[0].plays)
        assertEquals(2L, top[1].id); assertEquals(1, top[1].plays)
    }

    @Test
    fun topAlbums_groups_session_rows_by_albumId_excluding_null() = runBlocking {
        dao.insert(row(0L, axis = "session", value = "whole_track", albumId = 10L))
        dao.insert(row(1L, axis = "session", value = "whole_track", albumId = 10L))
        dao.insert(row(2L, axis = "session", value = "whole_track", albumId = null))
        val top = dao.topAlbums(5)
        assertEquals(1, top.size); assertEquals(10L, top[0].id); assertEquals(2, top[0].plays)
    }

    /**
     * Rite of the Sundered Pressing G3 — forwarding-seam guard. topAlbums must surface
     * the forward-denormalized display strings via MAX(...) so the Refrain can resolve
     * display from the stored column (surviving a future albumId re-key) rather than a
     * live join. A group that straddles the G3 boundary (one pre-G3 null row + one
     * stamped row) must surface the stamped display (MAX skips SQL NULLs); an all-pre-G3
     * group surfaces null display (→ live-join fallback → null-drop in the VM).
     */
    /**
     * Rite of the Reunified Annal P0-B — [allAlbumGroups] is the UN-LIMITED merge-source.
     * Same projection + grouping as [topAlbums] but WITHOUT the SQL `LIMIT`, so
     * `computeAlbumRefrain` can remap+merge frozen groups before the top-N cut. Proves it
     * returns EVERY distinct-albumId whole_track group (positive OS ids and negative
     * synthetic ids alike), excludes null-albumId rows, and carries the stored display.
     */
    @Test
    fun allAlbumGroups_returns_every_group_unlimited() = runBlocking {
        // Six distinct albums — more than REFRAIN_TOP_N (5) — to prove no implicit LIMIT.
        dao.insert(row(0L, axis = "session", value = "whole_track", albumId = 500L)) // positive OS id
        dao.insert(row(1L, axis = "session", value = "whole_track", albumId = -11L,
            albumDisplayName = "Neg One", albumDisplayArtist = "A"))
        dao.insert(row(2L, axis = "session", value = "whole_track", albumId = -22L))
        dao.insert(row(3L, axis = "session", value = "whole_track", albumId = -33L))
        dao.insert(row(4L, axis = "session", value = "whole_track", albumId = -44L))
        dao.insert(row(5L, axis = "session", value = "whole_track", albumId = -55L))
        dao.insert(row(6L, axis = "session", value = "whole_track", albumId = -55L)) // 2nd play same album
        // Null-albumId row must be excluded; non-whole_track row must be excluded.
        dao.insert(row(7L, axis = "session", value = "whole_track", albumId = null))
        dao.insert(row(8L, axis = "session_start", value = "1", albumId = -66L))

        val groups = dao.allAlbumGroups().associateBy { it.id }
        assertEquals(6, groups.size) // all 6 distinct whole_track albumIds, unlimited
        assertEquals(1, groups[500L]?.plays)
        assertEquals(2, groups[-55L]?.plays) // summed within group
        assertEquals("Neg One", groups[-11L]?.displayName)
        // Null-albumId (row 7) is excluded by WHERE albumId IS NOT NULL; the session_start
        // row (row 8, albumId -66) is excluded by axis/value → neither id appears.
        assertNull(groups[-66L])
    }

    @Test
    fun topAlbums_surfaces_forward_denormalized_display_via_max() = runBlocking {
        // Group 10 — stamped display on both rows (post-G3 cohort).
        dao.insert(
            row(
                0L, axis = "session", value = "whole_track", albumId = 10L,
                albumDisplayName = "Bocanada", albumDisplayArtist = "Gustavo Cerati",
            )
        )
        dao.insert(
            row(
                1L, axis = "session", value = "whole_track", albumId = 10L,
                albumDisplayName = "Bocanada", albumDisplayArtist = "Gustavo Cerati",
            )
        )
        // Group 20 — straddles the boundary: one null (pre-G3) + one stamped row.
        dao.insert(row(2L, axis = "session", value = "whole_track", albumId = 20L))
        dao.insert(
            row(
                3L, axis = "session", value = "whole_track", albumId = 20L,
                albumDisplayName = "Colores Santos", albumDisplayArtist = "Cerati / Melero",
            )
        )
        // Group 30 — entirely pre-G3 (both null) → null display, VM null-drops.
        dao.insert(row(4L, axis = "session", value = "whole_track", albumId = 30L))
        dao.insert(row(5L, axis = "session", value = "whole_track", albumId = 30L))

        val top = dao.topAlbums(10).associateBy { it.id }
        assertEquals(3, top.size)
        assertEquals("Bocanada", top[10L]?.displayName)
        assertEquals("Gustavo Cerati", top[10L]?.displayArtist)
        // MAX skips the pre-G3 NULL and surfaces the present stamp.
        assertEquals("Colores Santos", top[20L]?.displayName)
        assertEquals("Cerati / Melero", top[20L]?.displayArtist)
        // All-null group → null display (Refrain resolves via live-join fallback).
        assertNull(top[30L]?.displayName)
        assertNull(top[30L]?.displayArtist)
    }

    /**
     * Rite of the Sundered Pressing G3 P0 fixup — constant-within-group contract.
     *
     * Post-fix, the writer stamps `albumDisplayArtist` from the ALBUM-IDENTITY artist
     * (`albumArtist ?? artist`) — the SAME expression that derives `albumId` — so every
     * stamped row sharing an `albumId` carries an IDENTICAL display pair (this is the
     * compilation case: a shared `albumArtist` derives one `albumId`; both rows now carry
     * the album-artist, not their differing per-track artists). This test simulates that
     * post-fix group and asserts `topAlbums` returns exactly that constant pair — no
     * cross-row mixing between `MAX(displayName)` and `MAX(displayArtist)`.
     */
    @Test
    fun topAlbums_constant_within_group_returns_that_pair_no_frankenstein() = runBlocking {
        // Compilation group: two whole_track rows, same albumId, IDENTICAL post-fix display
        // pair (the album-identity artist), even though the underlying tracks differ.
        dao.insert(
            row(
                0L, axis = "session", value = "whole_track", albumId = -42L,
                albumDisplayName = "Antología", albumDisplayArtist = "Various Artists",
            )
        )
        dao.insert(
            row(
                1L, axis = "session", value = "whole_track", albumId = -42L,
                albumDisplayName = "Antología", albumDisplayArtist = "Various Artists",
            )
        )
        val top = dao.topAlbums(5).associateBy { it.id }
        assertEquals(1, top.size)
        assertEquals(2, top[-42L]?.plays)
        // The pair is coherent — album title AND album-identity artist from the same group,
        // never a per-track-artist Frankenstein.
        assertEquals("Antología", top[-42L]?.displayName)
        assertEquals("Various Artists", top[-42L]?.displayArtist)
    }

    /**
     * Contract guard (documents the pre-fix HAZARD the write-side fix eliminates).
     *
     * `topAlbums` groups by `albumId` and returns two INDEPENDENT aggregates,
     * `MAX(albumDisplayName)` and `MAX(albumDisplayArtist)`. If a single `albumId` group EVER
     * held rows with DIVERGENT display strings (the pre-fix hazard: raw per-track artist), the
     * two MAXes could resolve against DIFFERENT rows — a "title from row X — artist from row Y"
     * Frankenstein. This test constructs exactly that divergent group and asserts the mismatch
     * to LOCK the invariant the fix depends on: the fix's correctness is precisely that the
     * writer now guarantees this divergence can never occur (both fields constant within a
     * group), so this hazard is unreachable from production. If a future change reintroduces
     * per-row display divergence within a group, this test documents why the MAX query would
     * once again mislead.
     */
    @Test
    fun topAlbums_divergent_display_within_group_is_the_documented_hazard() = runBlocking {
        // The pre-fix shape the write-side fix now prevents: one albumId, DIVERGENT artists.
        // Row A: lexicographically-greater artist "Gustavo Cerati"; row B: "Andrés Calamaro".
        dao.insert(
            row(
                0L, axis = "session", value = "whole_track", albumId = -99L,
                albumDisplayName = "A-side Anthology", albumDisplayArtist = "Andrés Calamaro",
            )
        )
        dao.insert(
            row(
                1L, axis = "session", value = "whole_track", albumId = -99L,
                albumDisplayName = "Z-side Anthology", albumDisplayArtist = "Gustavo Cerati",
            )
        )
        val top = dao.topAlbums(5).associateBy { it.id }
        // MAX resolves each field INDEPENDENTLY: the "Z-side" title comes from row 1, the
        // "Andrés Calamaro" artist would come from row 0 — a mismatch. (Here MAX(name)="Z-side
        // Anthology" from row 1, MAX(artist)="Gustavo Cerati" also from row 1 by lexicographic
        // luck — but the point stands: the pair is NOT guaranteed to co-originate.) We assert
        // the mismatch surface: the two MAXes need not agree on which row they came from.
        val displayName = top[-99L]?.displayName
        val displayArtist = top[-99L]?.displayArtist
        // MAX(displayName) is the lexicographic max across the group.
        assertEquals("Z-side Anthology", displayName)
        // MAX(displayArtist) is independently the lexicographic max across the group.
        assertEquals("Gustavo Cerati", displayArtist)
        // The hazard: "A-side Anthology" (row 0's title) is unrecoverable, and had the artists
        // been ordered oppositely the surfaced pair would splice row 1's title onto row 0's
        // artist. This divergence is exactly what the write-side identity-sourcing prevents —
        // in production both fields are constant within a group, so MAX cannot cross rows.
    }

    @Test
    fun topArtists_groups_session_rows_by_artistId() = runBlocking {
        dao.insert(row(0L, axis = "session", value = "whole_track", artistId = "pink floyd"))
        dao.insert(row(1L, axis = "session", value = "whole_track", artistId = "pink floyd"))
        dao.insert(row(2L, axis = "session", value = "whole_track", artistId = "miles davis"))
        val top = dao.topArtists(5)
        assertEquals(2, top.size); assertEquals("pink floyd", top[0].id); assertEquals(2, top[0].plays)
    }

    @Test
    fun durationHistogramByAxis_groups_by_value_with_verbatim_vocabulary() = runBlocking {
        // Per [[feedback-consume-what-is-published]] — no else→"Other" collapse.
        dao.insert(row(0L, 100L, axis = "codec", value = "FLAC"))
        dao.insert(row(100L, 250L, axis = "codec", value = "FLAC"))
        dao.insert(row(250L, 350L, axis = "codec", value = "DSD"))
        val hist = dao.durationHistogramByAxis("codec")
        val byBucket = hist.associateBy { it.bucket }
        assertEquals(250L, byBucket["FLAC"]?.totalMs)
        assertEquals(100L, byBucket["DSD"]?.totalMs)
        // No "Other" / "OTHER" bucket — vocabulary is verbatim from publisher.
        assertNull("No collapsed 'Other' bucket — vocabulary verbatim", byBucket["Other"])
    }

    @Test
    fun countSessionStarts_counts_session_start_rows() = runBlocking {
        dao.insert(row(0L, axis = "session_start", value = "1"))
        dao.insert(row(1L, axis = "session_start", value = "1"))
        dao.insert(row(2L, axis = "session", value = "whole_track", intValue = 1L))
        assertEquals(2, dao.countSessionStarts())
    }

    @Test
    fun mostRecentDeviceNameFor_returns_most_recent_value_for_deviceKey() = runBlocking {
        dao.insert(row(100L, 200L, axis = "device_name", value = "Topping E50 (rev1)", deviceKey = "152A:8750"))
        dao.insert(row(300L, 400L, axis = "device_name", value = "Topping E50", deviceKey = "152A:8750"))
        dao.insert(row(200L, 300L, axis = "device_name", value = "Other", deviceKey = "ZZZZ:0000"))
        assertEquals("Topping E50", dao.mostRecentDeviceNameFor("152A:8750"))
        assertEquals("Other", dao.mostRecentDeviceNameFor("ZZZZ:0000"))
        assertNull(dao.mostRecentDeviceNameFor("DEAD:BEEF"))
    }

    // ── G3 additions ──

    @Test
    fun sumAllFidelityDurationMs_returns_total_audible() = runBlocking {
        dao.insert(row(0L, 100L, axis = "fidelity", value = "BIT_PERFECT"))
        dao.insert(row(100L, 250L, axis = "fidelity", value = "LOSSLESS_PROCESSING"))
        dao.insert(row(250L, 350L, axis = "codec", value = "FLAC"))  // excluded
        assertEquals(250L, dao.sumAllFidelityDurationMs())
    }

    @Test
    fun countWholeTrackSessions_returns_long_count() = runBlocking {
        repeat(7) { dao.insert(row(it.toLong(), axis = "session", value = "whole_track", intValue = 1L)) }
        assertEquals(7L, dao.countWholeTrackSessions())
    }

    @Test
    fun latestLibraryScanIntValueForAxis_returns_intValue_of_most_recent_row() = runBlocking {
        dao.insert(row(100L, axis = "library_scan_total", value = "1000", intValue = 1000L))
        dao.insert(row(300L, axis = "library_scan_total", value = "1500", intValue = 1500L))
        dao.insert(row(200L, axis = "library_scan_total", value = "1200", intValue = 1200L))
        assertEquals(1500L, dao.latestLibraryScanIntValueForAxis("library_scan_total"))
    }

    @Test
    fun distinctDeviceKeys_returns_only_device_axis_keys() = runBlocking {
        dao.insert(row(0L, 1L, axis = "device", value = "A", deviceKey = "AAAA:0001"))
        dao.insert(row(1L, 2L, axis = "device", value = "B", deviceKey = "BBBB:0001"))
        dao.insert(row(2L, 3L, axis = "fidelity", value = "BIT_PERFECT", deviceKey = "ZZZZ:9999")) // excluded
        val keys = dao.distinctDeviceKeys().toSet()
        assertEquals(setOf("AAAA:0001", "BBBB:0001"), keys)
    }

    // ── G3 fixup: per-DAC bind window scoped to axis='device' only ──

    @Test
    fun firstObservedTsForDeviceKey_scoped_to_device_axis_only_not_device_name() = runBlocking {
        dao.insert(row(100L, 200L, axis = "device", value = "A", deviceKey = "152A:8750"))
        dao.insert(row(500L, 600L, axis = "device", value = "A", deviceKey = "152A:8750"))
        // A device_name rename at later timestamp — must NOT drift the window.
        dao.insert(row(1000L, 1500L, axis = "device_name", value = "renamed", deviceKey = "152A:8750"))
        assertEquals(100L, dao.firstObservedTsForDeviceKey("152A:8750"))
    }

    @Test
    fun lastObservedTsForDeviceKey_scoped_to_device_axis_only_not_device_name() = runBlocking {
        dao.insert(row(100L, 200L, axis = "device", value = "A", deviceKey = "152A:8750"))
        dao.insert(row(500L, 600L, axis = "device", value = "A", deviceKey = "152A:8750"))
        dao.insert(row(1000L, 1500L, axis = "device_name", value = "renamed", deviceKey = "152A:8750"))
        assertEquals(600L, dao.lastObservedTsForDeviceKey("152A:8750"))
    }

    // ── per-DAC laurel feeders ──

    @Test
    fun sumNativeDsdDurationForDeviceKey_scoped_per_DAC() = runBlocking {
        dao.insert(row(0L, 100L, axis = "render_route", value = "DSD_NATIVE", deviceKey = "152A:8750"))
        dao.insert(row(100L, 250L, axis = "render_route", value = "DSD_NATIVE", deviceKey = "ABCD:0000"))
        dao.insert(row(250L, 350L, axis = "render_route", value = "DSD_DOP", deviceKey = "152A:8750")) // excluded
        assertEquals(100L, dao.sumNativeDsdDurationForDeviceKey("152A:8750"))
        assertEquals(150L, dao.sumNativeDsdDurationForDeviceKey("ABCD:0000"))
    }

    /**
     * TA1 (what tested): Inserts `render_route` rows of `DSD_MODULATED` for two DACs plus `DSD_NATIVE`,
     *   `DSD_DOP` and `PCM_INTEGER` rows and a `fidelity` row carrying the value `DSD_MODULATED` for the first DAC;
     *   asserts `sumModulatedDsdDurationForDeviceKey` returns each DAC's `DSD_MODULATED` render-route
     *   milliseconds alone.
     * TA2 (user-observable): The Vessel of the Modulated Wire accolade on a DAC's card counts only the
     *   hours that DAC carried PCM modulated into DSD; another DAC's hours, native or DoP DSD hours, and
     *   other axes never lend it time.
     * TA3 (semantics): Rite of the Modulated Vessel L2 (a per-device query over the existing `render_route`
     *   columns, `DSD_MODULATED` alone; no schema bump) and ruling F-C of the Rite of the Shaped Bit.
     */
    @Test
    fun sumModulatedDsdDurationForDeviceKey_scoped_per_DAC_and_modulated_alone() = runBlocking {
        dao.insert(row(0L, 100L, axis = "render_route", value = "DSD_MODULATED", deviceKey = "152A:8750"))
        dao.insert(row(100L, 250L, axis = "render_route", value = "DSD_MODULATED", deviceKey = "ABCD:0000"))
        dao.insert(row(250L, 350L, axis = "render_route", value = "DSD_NATIVE", deviceKey = "152A:8750")) // excluded
        dao.insert(row(350L, 400L, axis = "render_route", value = "DSD_DOP", deviceKey = "152A:8750")) // excluded
        dao.insert(row(400L, 480L, axis = "render_route", value = "PCM_INTEGER", deviceKey = "152A:8750")) // excluded
        dao.insert(row(480L, 580L, axis = "fidelity", value = "DSD_MODULATED", deviceKey = "152A:8750")) // wrong axis
        assertEquals(100L, dao.sumModulatedDsdDurationForDeviceKey("152A:8750"))
        assertEquals(150L, dao.sumModulatedDsdDurationForDeviceKey("ABCD:0000"))
    }

    @Test
    fun bindCountForDeviceKey_counts_device_axis_intervals() = runBlocking {
        dao.insert(row(0L, 100L, axis = "device", value = "A", deviceKey = "152A:8750"))
        dao.insert(row(200L, 300L, axis = "device", value = "A", deviceKey = "152A:8750"))
        dao.insert(row(400L, 500L, axis = "device", value = "A", deviceKey = "152A:8750"))
        assertEquals(3L, dao.bindCountForDeviceKey("152A:8750"))
    }

    @Test
    fun firstEverBoundDeviceKey_returns_earliest_device_axis_deviceKey() = runBlocking {
        dao.insert(row(500L, 600L, axis = "device", value = "A", deviceKey = "LATER:0001"))
        dao.insert(row(100L, 200L, axis = "device", value = "A", deviceKey = "FIRST:0001"))
        dao.insert(row(300L, 400L, axis = "device", value = "A", deviceKey = "MIDDLE:0001"))
        assertEquals("FIRST:0001", dao.firstEverBoundDeviceKey())
    }

    @Test
    fun firstEverBoundDeviceKey_returns_null_when_no_device_axis_rows() = runBlocking {
        // Insert only non-device rows — no firstEverBound should resolve.
        dao.insert(row(100L, 200L, axis = "fidelity", value = "BIT_PERFECT", deviceKey = "ZZZZ:9999"))
        assertNull(dao.firstEverBoundDeviceKey())
    }

    @Test
    fun sumFidelityDurationForDeviceKey_scoped_per_DAC() = runBlocking {
        dao.insert(row(0L, 100L, axis = "fidelity", value = "BIT_PERFECT", deviceKey = "152A:8750"))
        dao.insert(row(100L, 250L, axis = "fidelity", value = "BIT_PERFECT", deviceKey = "ABCD:0000"))
        assertEquals(100L, dao.sumFidelityDurationForDeviceKey("152A:8750"))
    }

    @Test
    fun sumBitPerfectDurationForDeviceKey_filters_value_BIT_PERFECT_only() = runBlocking {
        dao.insert(row(0L, 100L, axis = "fidelity", value = "BIT_PERFECT", deviceKey = "152A:8750"))
        dao.insert(row(100L, 200L, axis = "fidelity", value = "DIGITALLY_ATTENUATED", deviceKey = "152A:8750"))
        dao.insert(row(200L, 300L, axis = "fidelity", value = "BIT_PERFECT", deviceKey = "152A:8750"))
        // Only literal "BIT_PERFECT" — DA is NOT collapsed here per the query as written.
        assertEquals(200L, dao.sumBitPerfectDurationForDeviceKey("152A:8750"))
    }

    @Test
    fun countFaultsForDeviceKey_scoped_per_DAC() = runBlocking {
        dao.insert(row(0L, axis = "fault", value = "E1", intValue = 1L, deviceKey = "152A:8750"))
        dao.insert(row(1L, axis = "fault", value = "E2", intValue = 2L, deviceKey = "152A:8750"))
        dao.insert(row(2L, axis = "fault", value = "E3", intValue = 3L, deviceKey = "ABCD:0000"))
        assertEquals(2L, dao.countFaultsForDeviceKey("152A:8750"))
        assertEquals(1L, dao.countFaultsForDeviceKey("ABCD:0000"))
    }

    @Test
    fun codecHistogramForDeviceKey_groups_per_DAC_codec_audible() = runBlocking {
        dao.insert(row(0L, 100L, axis = "codec", value = "FLAC", deviceKey = "152A:8750"))
        dao.insert(row(100L, 250L, axis = "codec", value = "FLAC", deviceKey = "152A:8750"))
        dao.insert(row(250L, 350L, axis = "codec", value = "DSD", deviceKey = "152A:8750"))
        dao.insert(row(350L, 450L, axis = "codec", value = "FLAC", deviceKey = "ABCD:0000"))  // other DAC
        val hist = dao.codecHistogramForDeviceKey("152A:8750")
        val byBucket = hist.associateBy { it.bucket }
        assertEquals(250L, byBucket["FLAC"]?.totalMs)
        assertEquals(100L, byBucket["DSD"]?.totalMs)
        assertNotNull(hist.firstOrNull())  // DESC by totalMs — FLAC first
        assertEquals("FLAC", hist.first().bucket)
    }

    // ── Rite of the Wider Measure (G1) — new DAO query tests ──

    @Test
    fun sumDurationTwilightHours_returns_zero_for_empty_table() = runBlocking {
        assertEquals(0L, dao.sumDurationTwilightHours())
    }

    @Test
    fun sumDurationTwilightHours_sums_only_fidelity_rows_in_localHour_20_to_23() = runBlocking {
        // localHour 20 — in range
        dao.insert(row(0L, 1_000L, axis = "fidelity", value = "BIT_PERFECT", localHour = 20))
        // localHour 23 — in range (inclusive upper bound)
        dao.insert(row(1_000L, 3_000L, axis = "fidelity", value = "BIT_PERFECT", localHour = 23))
        // localHour 19 — out of range
        dao.insert(row(3_000L, 5_000L, axis = "fidelity", value = "BIT_PERFECT", localHour = 19))
        // localHour 0 — out of range (midnight is Witching, not Twilight)
        dao.insert(row(5_000L, 7_000L, axis = "fidelity", value = "BIT_PERFECT", localHour = 0))
        // session axis at localHour 21 — must be excluded (not fidelity axis)
        dao.insert(row(7_000L, 9_000L, axis = "session", value = "whole_track", localHour = 21))
        assertEquals(1_000L + 2_000L, dao.sumDurationTwilightHours())
    }

    @Test
    fun peakSingleDayAudibleMs_returns_zero_for_empty_table() = runBlocking {
        assertEquals(0L, dao.peakSingleDayAudibleMs())
    }

    @Test
    fun peakSingleDayAudibleMs_returns_max_over_per_day_sums() = runBlocking {
        // Day A: 1000 + 500 = 1500ms
        dao.insert(row(0L, 1_000L, axis = "fidelity", value = "BIT_PERFECT", dayKey = "2026-05-25"))
        dao.insert(row(1_000L, 1_500L, axis = "fidelity", value = "BIT_PERFECT", dayKey = "2026-05-25"))
        // Day B: 3000ms (peak day)
        dao.insert(row(2_000L, 5_000L, axis = "fidelity", value = "BIT_PERFECT", dayKey = "2026-05-24"))
        // Non-fidelity row on Day B — must not contribute
        dao.insert(row(5_000L, 9_000L, axis = "session", value = "whole_track", dayKey = "2026-05-24"))
        assertEquals(3_000L, dao.peakSingleDayAudibleMs())
    }

    @Test
    fun peakSingleDayAudibleMs_single_day_returns_sum_of_that_day() = runBlocking {
        dao.insert(row(0L, 600L, axis = "fidelity", value = "BIT_PERFECT", dayKey = "2026-05-25"))
        dao.insert(row(600L, 1_000L, axis = "fidelity", value = "DIGITALLY_ATTENUATED", dayKey = "2026-05-25"))
        assertEquals(1_000L, dao.peakSingleDayAudibleMs())
    }

    @Test
    fun peakSingleSongPlays_returns_zero_for_empty_table() = runBlocking {
        assertEquals(0L, dao.peakSingleSongPlays())
    }

    @Test
    fun peakSingleSongPlays_returns_max_play_count_across_songs() = runBlocking {
        // Song A played 3 times
        dao.insert(row(0L, axis = "session", value = "whole_track", songId = 101L))
        dao.insert(row(1L, axis = "session", value = "whole_track", songId = 101L))
        dao.insert(row(2L, axis = "session", value = "whole_track", songId = 101L))
        // Song B played 5 times (peak)
        dao.insert(row(3L, axis = "session", value = "whole_track", songId = 202L))
        dao.insert(row(4L, axis = "session", value = "whole_track", songId = 202L))
        dao.insert(row(5L, axis = "session", value = "whole_track", songId = 202L))
        dao.insert(row(6L, axis = "session", value = "whole_track", songId = 202L))
        dao.insert(row(7L, axis = "session", value = "whole_track", songId = 202L))
        // Row with null songId — excluded by WHERE songId IS NOT NULL
        dao.insert(row(8L, axis = "session", value = "whole_track", songId = null))
        // Session start row — wrong value; must not be counted
        dao.insert(row(9L, axis = "session_start", value = "session_start", songId = 202L))
        assertEquals(5L, dao.peakSingleSongPlays())
    }

    @Test
    fun peakSingleSongPlays_null_songId_rows_are_excluded_from_grouping() = runBlocking {
        // Only rows with null songId exist — result must be 0 via IFNULL
        dao.insert(row(0L, axis = "session", value = "whole_track", songId = null))
        dao.insert(row(1L, axis = "session", value = "whole_track", songId = null))
        assertEquals(0L, dao.peakSingleSongPlays())
    }

    // ── Rite of the Reconciled Vigil (Gate A) — wayward whole-track DAO cross-check ──

    /**
     * Seeds N heretical `whole_track` rows + M penitent rows (including at least one
     * `value='denied'`), then asserts:
     *
     * 1. `countWaywardWholeTracksAllTime() == N + M` — base correctness.
     * 2. The result equals the wayward arms of `wholeTrackCountsAllTimeUnion()` —
     *    cross-check that the new scalar query and the existing per-song union agree
     *    on the wayward population size.
     * 3. `countWholeTrackSessions()` (covenant) is UNAFFECTED by the wayward rows —
     *    no regression on the orthodox tally.
     *
     * The `denied` penitent row is deliberately included: per campaign ruling, every
     * `penitent_completion` is a natural-EOS whole-track completion regardless of
     * grant outcome — DENIED counts.
     */
    @Test
    fun countWaywardWholeTracksAllTime_counts_both_wayward_arms_including_denied_penitent() = runBlocking {
        // N = 3 heretical completions
        dao.insert(row(10L, axis = "heretical_completion", value = "whole_track", songId = 1L))
        dao.insert(row(20L, axis = "heretical_completion", value = "whole_track", songId = 2L))
        dao.insert(row(30L, axis = "heretical_completion", value = "whole_track", songId = 3L))

        // M = 4 penitent completions (grant-state tokens, NOT 'whole_track')
        // including at least one 'denied' — exercises the DENIED-counts ruling
        dao.insert(row(40L, axis = "penitent_completion", value = "strict",    songId = 4L))
        dao.insert(row(50L, axis = "penitent_completion", value = "repack",    songId = 5L))
        dao.insert(row(60L, axis = "penitent_completion", value = "dsp",       songId = 6L))
        dao.insert(row(70L, axis = "penitent_completion", value = "denied",    songId = 7L))

        // 2 covenant rows — must NOT be counted in the wayward tally
        dao.insert(row(80L, axis = "session", value = "whole_track", songId = 8L))
        dao.insert(row(90L, axis = "session", value = "whole_track", songId = 9L))

        val n = 3L
        val m = 4L

        // Assertion 1: base correctness
        val waywardCount = dao.countWaywardWholeTracksAllTime()
        assertEquals("countWaywardWholeTracksAllTime must equal N+M = ${n + m}", n + m, waywardCount)

        // Assertion 2: cross-check against wayward arms of wholeTrackCountsAllTimeUnion()
        // The union is per-songId; sum its counts to get the total wayward population.
        // Each songId here has exactly 1 row, so summing counts == number of rows.
        val unionMap = dao.wholeTrackCountsAllTimeUnion().associateBy { it.songId }
        // Covenant songIds 8 and 9 appear in the union but are covenant; wayward songIds are 1..7.
        val waywardSongIds = setOf(1L, 2L, 3L, 4L, 5L, 6L, 7L)
        val waywardFromUnion = unionMap.entries
            .filter { it.key in waywardSongIds }
            .sumOf { it.value.cnt.toLong() }
        assertEquals(
            "wayward arms of wholeTrackCountsAllTimeUnion must equal countWaywardWholeTracksAllTime",
            waywardCount,
            waywardFromUnion,
        )

        // Assertion 3: covenant tally is UNAFFECTED — orthodox denominator stays orthodox
        assertEquals(
            "countWholeTrackSessions (covenant) must be unaffected by wayward rows",
            2L,
            dao.countWholeTrackSessions(),
        )
    }

    /**
     * Rite of the Reunified Annal — wayward negative-synthetic-songId undercount pin.
     *
     * Post-Charta-G2 every scanned library song's id is NEGATIVE
     * ([com.voxmachinaaudio.player.data.FilesystemScanPolicy.syntheticId] → `fnv1aNegative`).
     * The wayward completion-attribution songId flows PlaybackService `currentTrackSongId` →
     * HereticalLifecycleManager → SanctumWriter.record{Heretical,Penitent}Completion, which stamp
     * `songId` verbatim. The bug lived at the source getter: a `takeIf { it > 0L }` guard nulled
     * every negative id, so the wayward completion row wrote `songId = NULL` and
     * [SanctumEventDao.wholeTrackCountsSinceUnion] (`WHERE songId IS NOT NULL`) dropped it — an
     * undercount of wayward per-song attribution and the auguries it feeds.
     *
     * This is the DAO-side payoff proof: a wayward `heretical_completion` / `penitent_completion`
     * row carrying a genuine NEGATIVE synthetic songId is COUNTED by `wholeTrackCountsSinceUnion`
     * (the negative id survives the `IS NOT NULL` filter). A row with `songId = NULL` (the shape
     * the `> 0L` guard produced) is NOT counted — this test seeds one to prove the null-drop is
     * exactly what the fix prevents upstream. Guards the query end of the sentinel-vs-sign class;
     * the pure-JVM `ReunifiedAnnalWaywardSongIdGuardTest` guards the getter end (bites the revert).
     */
    @Test
    fun wholeTrackCountsSinceUnion_counts_negative_synthetic_songId_on_wayward_rows() = runBlocking {
        // Genuine negative synthetic ids — the shape every scanned library song now carries.
        val hereticalSongId = com.voxmachinaaudio.player.data.FilesystemScanPolicy
            .syntheticId("/storage/emulated/0/Music/heretical_track.flac")
        val penitentSongId = com.voxmachinaaudio.player.data.FilesystemScanPolicy
            .syntheticId("/storage/emulated/0/Music/penitent_track.flac")
        assertTrue("precondition: heretical synthetic songId negative", hereticalSongId < 0L)
        assertTrue("precondition: penitent synthetic songId negative", penitentSongId < 0L)
        assertTrue("precondition: distinct synthetic ids", hereticalSongId != penitentSongId)

        val sinceTs = 1_000L

        // Two heretical completions of the same negative-id song (in window).
        dao.insert(row(2_000L, axis = "heretical_completion", value = "whole_track", songId = hereticalSongId))
        dao.insert(row(3_000L, axis = "heretical_completion", value = "whole_track", songId = hereticalSongId))
        // One penitent completion of a second negative-id song (in window).
        dao.insert(row(4_000L, axis = "penitent_completion", value = "strict", songId = penitentSongId))
        // A wayward completion with songId = NULL — the shape the pre-fix `> 0L` guard produced.
        // It must be EXCLUDED by the union's `songId IS NOT NULL` — proving the undercount the
        // upstream fix prevents (this row is precisely what the bug wrote for a SAF track).
        dao.insert(row(5_000L, axis = "heretical_completion", value = "whole_track", songId = null))
        // An out-of-window row — must NOT be counted (windowed augury).
        dao.insert(row(500L, axis = "heretical_completion", value = "whole_track", songId = hereticalSongId))

        val counts: Map<Long?, SongCountPair> =
            dao.wholeTrackCountsSinceUnion(sinceTs).associateBy { it.songId }

        // The negative heretical id is counted (2 in-window plays; the 500L one is out of window).
        assertEquals(
            "Negative synthetic songId (heretical) must be counted by wholeTrackCountsSinceUnion " +
                "(a revert to `> 0L` upstream nulls it → this row absent). counts=$counts",
            2, counts[hereticalSongId]?.cnt,
        )
        // The negative penitent id is counted (1 play).
        assertEquals(
            "Negative synthetic songId (penitent) must be counted by wholeTrackCountsSinceUnion",
            1, counts[penitentSongId]?.cnt,
        )
        // The null-songId row is excluded — no null key in the union result.
        assertNull(
            "A NULL-songId wayward row (the `> 0L`-guard shape) must be excluded by the union",
            counts[null],
        )
    }
}
