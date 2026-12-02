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

import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [renderSections] / [suppressTracksDivider] / [RenderSection.discHeaderKey] /
 * [showAlbumLevelActions] — Rite of the Cloven Shelf, Gate 2 (Render) + Gate 3 (Section-scoped
 * playback). No Compose runtime — pure JVM, same posture as [AlbumDetailDiscGroupTest] and
 * [AlbumSectionPlanTest].
 *
 * Verifies the governing invariants (campaign doc §7):
 *  - **G2-I1:** a Flat [SectionPlan] yields exactly one [RenderSection] with no header,
 *    the legacy disc-header key form, and disc grouping identical to [groupTracksByDisc]
 *    called directly — i.e. render output structurally equivalent to pre-Gate-2 production.
 *  - **G2-I2:** all LazyColumn item keys (section headers, disc headers, tracks) are unique
 *    across sections × discs × tracks for a split plan.
 *  - **G3-I1 (Gate 3):** [RenderSection.tracks] on a Flat plan equals the full album list
 *    (there is only one section — the album-level dispatch and the section dispatch coincide
 *    by construction); on a split plan each section's [RenderSection.tracks] equals exactly
 *    that section's own rows, is disjoint from every other section's, and their union
 *    equals the full input — so a track-tap/play/shuffle built from `section.tracks` can
 *    never queue the interleaved flat list or a cross-section mixture.
 *    [showAlbumLevelActions] is `true` iff the plan is Flat — the pure predicate behind the
 *    album-level Play All / Shuffle All Row's suppression when split.
 */
class AlbumSectionRenderTest {

    private fun song(
        id: Long,
        title: String = "Track $id",
        artist: String = "Artist",
        track: Int? = null,
        disc: Int? = null,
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
        trackNumber = track,
        discNumber = disc,
    )

    // ── Flat plan → one section, no header, legacy disc keys (G2-I1) ───────────

    @Test
    fun `flat plan yields one section with no header`() {
        val tracks = listOf(song(1, disc = 1), song(2, disc = 1))
        val sections = renderSections(SectionPlan.Flat, tracks)

        assertEquals(1, sections.size)
        val section = sections.single()
        assertFalse(section.isSplit)
        assertNull(section.headerKey)
        assertNull(section.headerLabel)
        assertEquals(0, section.sectionIndex)
    }

    @Test
    fun `flat plan disc grouping matches groupTracksByDisc directly`() {
        val tracks = listOf(
            song(1, disc = 1), song(2, disc = 1),
            song(3, disc = 2),
        )
        val sections = renderSections(SectionPlan.Flat, tracks)
        val section = sections.single()

        assertEquals(groupTracksByDisc(tracks), section.discGroups)
        assertEquals(hasMultipleDiscs(groupTracksByDisc(tracks)), section.showDiscHeaders)
    }

    @Test
    fun `flat plan disc header key stays the legacy unnamespaced form`() {
        val tracks = listOf(song(1, disc = 1), song(2, disc = 2))
        val section = renderSections(SectionPlan.Flat, tracks).single()

        assertEquals("disc_header_1", section.discHeaderKey(1))
        assertEquals("disc_header_2", section.discHeaderKey(2))
    }

    @Test
    fun `flat plan on single-disc album suppresses disc headers same as before`() {
        val tracks = listOf(song(1, disc = 1), song(2, disc = 1))
        val section = renderSections(SectionPlan.Flat, tracks).single()
        assertFalse(section.showDiscHeaders)
    }

    @Test
    fun `empty tracks under flat plan yields one empty section`() {
        val sections = renderSections(SectionPlan.Flat, emptyList())
        assertEquals(1, sections.size)
        assertTrue(sections.single().discGroups.isEmpty())
        assertFalse(sections.single().showDiscHeaders)
    }

    // ── QualitySections plan → N sections, headers, namespaced keys (G2-I2) ────

    private val lossless16 = com.voxmachinaaudio.player.data.FidelityValue.Lossless(16, 44_100)
    private val lossless24 = com.voxmachinaaudio.player.data.FidelityValue.Lossless(24, 96_000)

    @Test
    fun `quality sections plan yields N sections with headers and formatFidelityValue labels`() {
        val copyA = listOf(song(1, disc = 1, track = 1), song(2, disc = 1, track = 2))
        val copyB = listOf(song(3, disc = 1, track = 1), song(4, disc = 1, track = 2))
        val plan = SectionPlan.QualitySections(
            listOf(
                QualitySection(lossless16, copyA),
                QualitySection(lossless24, copyB),
            ),
        )
        val tracks = copyA + copyB

        val sections = renderSections(plan, tracks)

        assertEquals(2, sections.size)
        assertTrue(sections.all { it.isSplit })
        assertEquals(listOf(0, 1), sections.map { it.sectionIndex })
        assertEquals(listOf("section_header_0", "section_header_1"), sections.map { it.headerKey })
        assertEquals(
            listOf("16-bit · 44.1 kHz", "24-bit · 96 kHz"),
            sections.map { it.headerLabel },
        )
    }

    @Test
    fun `quality sections plan namespaces disc-header keys by sectionIndex`() {
        val copyA = listOf(song(1, disc = 1, track = 1), song(2, disc = 2, track = 1))
        val copyB = listOf(song(3, disc = 1, track = 1), song(4, disc = 2, track = 1))
        val plan = SectionPlan.QualitySections(
            listOf(
                QualitySection(lossless16, copyA),
                QualitySection(lossless24, copyB),
            ),
        )
        val tracks = copyA + copyB

        val sections = renderSections(plan, tracks)

        // Both sections span 2 discs, so both render disc headers.
        assertTrue(sections.all { it.showDiscHeaders })

        val section0DiscKeys = sections[0].discGroups.map { sections[0].discHeaderKey(it.discNumber) }
        val section1DiscKeys = sections[1].discGroups.map { sections[1].discHeaderKey(it.discNumber) }

        assertEquals(listOf("disc_0_1", "disc_0_2"), section0DiscKeys)
        assertEquals(listOf("disc_1_1", "disc_1_2"), section1DiscKeys)

        // Same disc numbers across sections never collide — the namespacing's whole point.
        assertTrue((section0DiscKeys + section1DiscKeys).toSet().size == 4)
    }

    @Test
    fun `multi-disc split fixture has a fully unique key set across sections discs and tracks`() {
        // 2 sections x 2 discs x 2 tracks/disc = 8 tracks; every key must be globally unique.
        val copyA = listOf(
            song(1, disc = 1, track = 1), song(2, disc = 1, track = 2),
            song(3, disc = 2, track = 1), song(4, disc = 2, track = 2),
        )
        val copyB = listOf(
            song(5, disc = 1, track = 1), song(6, disc = 1, track = 2),
            song(7, disc = 2, track = 1), song(8, disc = 2, track = 2),
        )
        val plan = SectionPlan.QualitySections(
            listOf(
                QualitySection(lossless16, copyA),
                QualitySection(lossless24, copyB),
            ),
        )
        val tracks = copyA + copyB

        val sections = renderSections(plan, tracks)

        val sectionHeaderKeys = sections.mapNotNull { it.headerKey }
        val discHeaderKeys = sections.flatMap { s -> s.discGroups.map { s.discHeaderKey(it.discNumber) } }
        val trackKeys = tracks.map { it.id }

        val allKeys = sectionHeaderKeys + discHeaderKeys + trackKeys
        assertEquals(2, sectionHeaderKeys.size)
        assertEquals(4, discHeaderKeys.size)
        assertEquals(8, trackKeys.size)
        assertEquals(allKeys.size, allKeys.toSet().size)
    }

    @Test
    fun `quality section spanning a single disc suppresses that sections disc header`() {
        val copyA = listOf(song(1, disc = 1, track = 1), song(2, disc = 1, track = 2))
        val copyB = listOf(song(3, disc = 1, track = 1), song(4, disc = 1, track = 2))
        val plan = SectionPlan.QualitySections(
            listOf(
                QualitySection(lossless16, copyA),
                QualitySection(lossless24, copyB),
            ),
        )
        val sections = renderSections(plan, copyA + copyB)
        assertTrue(sections.all { !it.showDiscHeaders })
    }

    // ── suppressTracksDivider (section-aware, replaces the old !showDiscHeaders read) ──

    @Test
    fun `flat single-disc section does not suppress the tracks divider`() {
        val section = renderSections(SectionPlan.Flat, listOf(song(1, disc = 1))).let(::suppressTracksDivider)
        assertFalse(section)
    }

    @Test
    fun `flat multi-disc section suppresses the tracks divider same as before`() {
        val tracks = listOf(song(1, disc = 1), song(2, disc = 2))
        assertTrue(suppressTracksDivider(renderSections(SectionPlan.Flat, tracks)))
    }

    @Test
    fun `split plan suppresses the tracks divider unconditionally even single-disc sections`() {
        val copyA = listOf(song(1, disc = 1, track = 1))
        val copyB = listOf(song(2, disc = 1, track = 1))
        val plan = SectionPlan.QualitySections(
            listOf(
                QualitySection(lossless16, copyA),
                QualitySection(lossless24, copyB),
            ),
        )
        val sections = renderSections(plan, copyA + copyB)
        assertTrue(suppressTracksDivider(sections))
    }

    @Test
    fun `suppressTracksDivider on empty sections list is false`() {
        assertFalse(suppressTracksDivider(emptyList()))
    }

    // ── Gate 3 (Section-scoped playback) — RenderSection.tracks / showAlbumLevelActions ──

    @Test
    fun `flat section tracks equals the full album track list (G3-I1 trivial case)`() {
        val tracks = listOf(song(1, disc = 1), song(2, disc = 1), song(3, disc = 2))
        val section = renderSections(SectionPlan.Flat, tracks).single()

        assertEquals(tracks, section.tracks)
    }

    @Test
    fun `split section tracks equals exactly that sections own rows, never the flat pile`() {
        val copyA = listOf(song(1, disc = 1, track = 1), song(2, disc = 1, track = 2))
        val copyB = listOf(song(3, disc = 1, track = 1), song(4, disc = 1, track = 2))
        val plan = SectionPlan.QualitySections(
            listOf(
                QualitySection(lossless16, copyA),
                QualitySection(lossless24, copyB),
            ),
        )
        val tracks = copyA + copyB

        val sections = renderSections(plan, tracks)

        // G3-I1: each section's dispatch-ready track list is exactly that section's own rows —
        // never the flat interleaved pile, never the other section's rows.
        assertEquals(copyA, sections[0].tracks)
        assertEquals(copyB, sections[1].tracks)
        assertTrue(sections[0].tracks.none { it in sections[1].tracks })

        // Union across sections reconstructs the full input (Gate 1's exact-partition
        // guarantee, G1-I1, surfacing at the Gate 3 dispatch boundary).
        assertEquals(tracks.toSet(), (sections[0].tracks + sections[1].tracks).toSet())
    }

    @Test
    fun `split section headerLabel doubles as its own queue scope label, never null`() {
        val copyA = listOf(song(1, disc = 1, track = 1))
        val copyB = listOf(song(2, disc = 1, track = 1))
        val plan = SectionPlan.QualitySections(
            listOf(
                QualitySection(lossless16, copyA),
                QualitySection(lossless24, copyB),
            ),
        )
        val sections = renderSections(plan, copyA + copyB)

        assertEquals("16-bit · 44.1 kHz", sections[0].headerLabel)
        assertEquals("24-bit · 96 kHz", sections[1].headerLabel)
    }

    @Test
    fun `showAlbumLevelActions is true for a flat plan`() {
        val tracks = listOf(song(1, disc = 1), song(2, disc = 1))
        assertTrue(showAlbumLevelActions(renderSections(SectionPlan.Flat, tracks)))
    }

    @Test
    fun `showAlbumLevelActions is false for a split plan`() {
        val copyA = listOf(song(1, disc = 1, track = 1))
        val copyB = listOf(song(2, disc = 1, track = 1))
        val plan = SectionPlan.QualitySections(
            listOf(
                QualitySection(lossless16, copyA),
                QualitySection(lossless24, copyB),
            ),
        )
        assertFalse(showAlbumLevelActions(renderSections(plan, copyA + copyB)))
    }

    @Test
    fun `showAlbumLevelActions on empty sections list is true (vacuously no split section)`() {
        assertTrue(showAlbumLevelActions(emptyList()))
    }
}
