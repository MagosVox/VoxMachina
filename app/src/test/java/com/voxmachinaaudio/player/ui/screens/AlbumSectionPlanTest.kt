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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.data.AlbumFidelityClassifier
import com.voxmachinaaudio.player.data.FidelityValue
import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [sectionPlan] — Rite of the Cloven Shelf, Gate 1 (Detection + partition).
 * Full list per the campaign doc `memory/proposed/campaign_rite_of_the_cloven_shelf.md` §7
 * Gate 1. No Compose runtime, no Android, no DB — pure JVM.
 *
 * Verifies the two governing invariants:
 *  - **G1-I1:** non-`Flat` output is always an exact partition of the input.
 *  - **G1-I2:** a non-`Flat` result exists only under the full gate + classify + exact-cover
 *    conjunction — any single missing leg declines to [SectionPlan.Flat].
 */
class AlbumSectionPlanTest {

    private fun song(
        id: Long,
        title: String,
        artist: String,
        track: Int?,
        disc: Int? = null,
        depth: Int? = null,
        rate: Int? = null,
        dsd: Boolean = false,
        mime: String? = null,
    ): Song = Song(
        id = id,
        title = title,
        artist = artist,
        album = "Album",
        albumId = 1L,
        durationMs = 1000L,
        uri = "content://track/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
        bitDepth = depth,
        sampleRate = rate,
        mimeType = mime,
        isDsd = dsd,
        trackNumber = track,
        discNumber = disc,
    )

    /** One "copy" of a `count`-track album: sequential track numbers, shared titles/artist. */
    private fun copyTracks(
        startId: Long,
        count: Int,
        disc: Int? = 1,
        depth: Int? = null,
        rate: Int? = null,
        dsd: Boolean = false,
        mime: String? = null,
        titlePrefix: String = "Track",
        artist: String = "Artist",
    ): List<Song> = (1..count).map { n ->
        song(
            id = startId + n,
            title = "$titlePrefix $n",
            artist = artist,
            track = n,
            disc = disc,
            depth = depth,
            rate = rate,
            dsd = dsd,
            mime = mime,
        )
    }

    /**
     * G1-I1 property assertion: union of section tracks equals [input] as a multiset,
     * sections are pairwise disjoint (no id repeats across sections), and every section is
     * non-empty. Reused by every positive-result test (list item 14).
     */
    private fun assertExactPartition(input: List<Song>, plan: SectionPlan.QualitySections) {
        val sectionedIds = plan.sections.flatMap { it.tracks }.map { it.id }
        assertEquals(
            "union of section tracks must equal input as a multiset",
            input.map { it.id }.sorted(),
            sectionedIds.sorted(),
        )
        assertEquals(
            "sections must be pairwise disjoint",
            sectionedIds.size,
            sectionedIds.toSet().size,
        )
        assertTrue("every section must be non-empty", plan.sections.all { it.tracks.isNotEmpty() })
    }

    // ── 1. Specimen shape — 14 slots × 2 copies ───────────────────────────────

    @Test
    fun `specimen shape 14 slots two copies splits into two quality sections`() {
        val copyA = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100)
        val copyB = copyTracks(startId = 100, count = 14, depth = 24, rate = 96_000)
        val tracks = copyA + copyB

        val plan = sectionPlan(tracks)

        assertTrue(plan is SectionPlan.QualitySections)
        plan as SectionPlan.QualitySections
        assertEquals(2, plan.sections.size)
        assertTrue(plan.sections.all { it.tracks.size == 14 })
        assertEquals(FidelityValue.Lossless(16, 44_100), plan.sections[0].value)
        assertEquals(FidelityValue.Lossless(24, 96_000), plan.sections[1].value)
        assertExactPartition(tracks, plan)
    }

    // ── 2. N=3 quality split ───────────────────────────────────────────────────

    @Test
    fun `three quality copies split into three sections`() {
        val copyA = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100)
        val copyB = copyTracks(startId = 100, count = 14, depth = 24, rate = 96_000)
        val copyC = copyTracks(startId = 200, count = 14, depth = 24, rate = 192_000)
        val tracks = copyA + copyB + copyC

        val plan = sectionPlan(tracks)

        assertTrue(plan is SectionPlan.QualitySections)
        plan as SectionPlan.QualitySections
        assertEquals(3, plan.sections.size)
        assertEquals(FidelityValue.Lossless(16, 44_100), plan.sections[0].value)
        assertEquals(FidelityValue.Lossless(24, 96_000), plan.sections[1].value)
        assertEquals(FidelityValue.Lossless(24, 192_000), plan.sections[2].value)
        assertExactPartition(tracks, plan)
    }

    // ── 3. DSD+PCM duplicate pair (§5b finding-1 regression) ──────────────────

    @Test
    fun `DSD and PCM duplicate pair splits into two sections`() {
        val copyA = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100)
        val copyB = copyTracks(startId = 100, count = 14, dsd = true, depth = null, rate = 2_822_400)
        val tracks = copyA + copyB

        val plan = sectionPlan(tracks)

        assertTrue(plan is SectionPlan.QualitySections)
        plan as SectionPlan.QualitySections
        assertEquals(2, plan.sections.size)
        assertEquals(FidelityValue.Lossless(16, 44_100), plan.sections[0].value)
        assertEquals(FidelityValue.Dsd(2_822_400), plan.sections[1].value)
        assertExactPartition(tracks, plan)
    }

    // ── 4. Uniform-null corrupt second copy (§5b finding-2 regression) ────────

    @Test
    fun `uniform-null corrupt second copy declines to flat`() {
        val copyA = copyTracks(startId = 0, count = 14, depth = 24, rate = 96_000)
        val copyB = copyTracks(startId = 100, count = 14, depth = null, rate = null, dsd = false)
        val tracks = copyA + copyB

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 5. Lossy codec pairs ────────────────────────────────────────────────────

    @Test
    fun `MP3 and AAC lossy pair splits into two codec sections`() {
        val copyA = copyTracks(startId = 0, count = 5, rate = 44_100, mime = "audio/mpeg")
        val copyB = copyTracks(startId = 100, count = 5, rate = 44_100, mime = "audio/mp4a-latm")
        val tracks = copyA + copyB

        val plan = sectionPlan(tracks)

        assertTrue(plan is SectionPlan.QualitySections)
        plan as SectionPlan.QualitySections
        assertEquals(2, plan.sections.size)
        val values = plan.sections.map { it.value }.toSet()
        assertEquals(
            setOf(FidelityValue.Lossy("audio/mpeg"), FidelityValue.Lossy("audio/mp4a-latm")),
            values,
        )
        assertExactPartition(tracks, plan)
    }

    @Test
    fun `same-codec lossy pair declines to flat`() {
        val copyA = copyTracks(startId = 0, count = 5, rate = 44_100, mime = "audio/mpeg")
        val copyB = copyTracks(startId = 100, count = 5, rate = 44_100, mime = "audio/mpeg")
        val tracks = copyA + copyB

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 6. Identical-quality copies decline to flat ────────────────────────────

    @Test
    fun `identical-quality copies decline to flat`() {
        val copyA = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100)
        val copyB = copyTracks(startId = 100, count = 14, depth = 16, rate = 44_100)
        val tracks = copyA + copyB

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 7. Errant classical-box construction (§5a regression) ─────────────────

    @Test
    fun `untagged-disc classical box with uniform quality declines to flat`() {
        val movements = listOf("Allegro", "Andante", "Menuetto", "Presto")
        val tracks = (1..6).flatMap { group ->
            movements.mapIndexed { idx, movement ->
                song(
                    id = group * 10L + idx,
                    title = movement,
                    artist = "Composer",
                    track = idx + 1,
                    disc = null,
                    depth = 16,
                    rate = 44_100,
                )
            }
        }

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 8. Untagged copy declines to flat ──────────────────────────────────────

    @Test
    fun `untagged copy with null track numbers declines to flat`() {
        val copyA = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100)
        val copyB = copyTracks(startId = 100, count = 14, depth = 24, rate = 96_000)
            .map { it.copy(trackNumber = null) }
        val tracks = copyA + copyB

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 9. Untagged multi-disc single copy declines to flat ───────────────────

    @Test
    fun `untagged multi-disc single copy with differing titles declines to flat`() {
        val discOne = (1..5).map { n ->
            song(id = n.toLong(), title = "A$n", artist = "Artist", track = n, disc = null)
        }
        val discTwo = (1..5).map { n ->
            song(id = 100L + n, title = "B$n", artist = "Artist", track = n, disc = null)
        }
        val tracks = discOne + discTwo

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 10. Tagged live-disc deluxe declines to flat ───────────────────────────

    @Test
    fun `tagged live-disc deluxe with witnessed distinct disc numbers declines to flat`() {
        val discOne = (1..5).map { n ->
            song(id = n.toLong(), title = "Track $n", artist = "Artist", track = n, disc = 1)
        }
        val discTwo = (1..5).map { n ->
            song(id = 100L + n, title = "Track $n", artist = "Artist", track = n, disc = 2)
        }
        val tracks = discOne + discTwo

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 11. Bonus/missing-track asymmetric declines to flat ───────────────────

    @Test
    fun `asymmetric copy counts decline to flat`() {
        val copyA = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100)
        val copyB = copyTracks(startId = 100, count = 11, depth = 24, rate = 96_000)
        val tracks = copyA + copyB

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 12. Single unwitnessed row poisons the whole album ─────────────────────

    @Test
    fun `single unwitnessed row poisons the whole album to flat`() {
        val copyA = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100)
        val copyB = copyTracks(startId = 100, count = 14, depth = 24, rate = 96_000)
            .mapIndexed { idx, s -> if (idx == 0) s.copy(sampleRate = null) else s }
        val tracks = copyA + copyB

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 13. Case-variant titles still fire (fold) ──────────────────────────────

    @Test
    fun `case-variant titles across copies still fire via case-fold`() {
        val copyA = listOf(
            song(1, "Cochise", "Audioslave", track = 1, depth = 16, rate = 44_100),
            song(2, "Show Me How to Live", "Audioslave", track = 2, depth = 16, rate = 44_100),
        )
        val copyB = listOf(
            song(3, "COCHISE ", "AUDIOSLAVE", track = 1, depth = 24, rate = 96_000),
            song(4, " show me how to live", "audioslave", track = 2, depth = 24, rate = 96_000),
        )
        val tracks = copyA + copyB

        val plan = sectionPlan(tracks)

        assertTrue(plan is SectionPlan.QualitySections)
        plan as SectionPlan.QualitySections
        assertEquals(2, plan.sections.size)
        assertTrue(plan.sections.all { it.tracks.size == 2 })
        assertExactPartition(tracks, plan)
    }

    // ── 14. G1-I1 exact-partition property check across multiple constructions ─

    @Test
    fun `G1-I1 exact partition holds across every positive construction`() {
        val specimen = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100) +
            copyTracks(startId = 100, count = 14, depth = 24, rate = 96_000)
        val threeWay = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100) +
            copyTracks(startId = 100, count = 14, depth = 24, rate = 96_000) +
            copyTracks(startId = 200, count = 14, depth = 24, rate = 192_000)
        val dsdPcm = copyTracks(startId = 0, count = 14, depth = 16, rate = 44_100) +
            copyTracks(startId = 100, count = 14, dsd = true, depth = null, rate = 2_822_400)

        for (input in listOf(specimen, threeWay, dsdPcm)) {
            val plan = sectionPlan(input)
            assertTrue("expected a split for this construction", plan is SectionPlan.QualitySections)
            assertExactPartition(input, plan as SectionPlan.QualitySections)
        }
    }

    // ── 15. Case-variant lossy MIME across copies declines to flat (P1 fixup) ─────
    // Rite of the Cloven Shelf — Gate 1 Veritas close P1: FidelityValue.Lossy used to key
    // on the RAW witnessed mimeType, so ingest casing noise ("audio/mpeg" vs "Audio/MPEG")
    // split one identically-tagged, identically-lossy album into a spurious two-section
    // split. AlbumFidelityClassifier now normalizes the MIME before constructing the
    // Lossy value; both copies classify to the SAME FidelityValue.Lossy, so the album is
    // uniform-quality and declines to Flat exactly as the same-codec case (test 5b) does.

    @Test
    fun `case-variant lossy MIME across copies is one value and declines to flat`() {
        val copyA = copyTracks(startId = 0, count = 5, rate = 44_100, mime = "audio/mpeg")
        val copyB = copyTracks(startId = 100, count = 5, rate = 44_100, mime = "Audio/MPEG")
        val tracks = copyA + copyB

        // Both rows must classify to the identical FidelityValue — the equality-bearing
        // key the P1 defect split on casing alone.
        val classifiedA = AlbumFidelityClassifier.classifyTrack(copyA.first())
        val classifiedB = AlbumFidelityClassifier.classifyTrack(copyB.first())
        assertEquals(classifiedA?.value, classifiedB?.value)
        assertEquals(FidelityValue.Lossy("audio/mpeg"), classifiedA?.value)

        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }

    // ── 16. Degenerate inputs decline to flat ──────────────────────────────────

    @Test
    fun `empty track list declines to flat`() {
        assertEquals(SectionPlan.Flat, sectionPlan(emptyList()))
    }

    @Test
    fun `single-track album declines to flat`() {
        val tracks = listOf(song(1, "Solo", "Artist", track = 1, depth = 16, rate = 44_100))
        assertEquals(SectionPlan.Flat, sectionPlan(tracks))
    }
}
