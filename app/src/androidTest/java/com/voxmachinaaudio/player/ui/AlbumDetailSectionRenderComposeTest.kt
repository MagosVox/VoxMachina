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

package com.voxmachinaaudio.player.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.data.AlbumSummary
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.ui.screens.AlbumDetailScreen
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose UI test for [AlbumDetailScreen]'s sections-outer/discs-inner render
 * boundary (Rite of the Cloven Shelf — Gate 2, Logis P0 remediation). Mirrors the structure
 * of [AlbumDetailReanchorComposeTest].
 *
 * **Harness note (CORRECTED 2026-07-11):** an earlier note claimed the Compose instrumented
 * harness was "broken project-wide" after a `createComposeRule` → "No compose hierarchies
 * found" failure on the LG G8. That was **device-specific, not project-wide** — this test
 * was RUN and PASSES on-device on the Galaxy S25 Ultra (SM-S938B, Android 16) 2026-07-11.
 * The compile-only acceptance the stale note licensed had masked two over-broad "+"-substring
 * header counts (they matched the screen-title VoxScreenHeader glyph too); the real device run
 * exposed and corrected them. Lesson: on-device run beats compile-proof — see the campaign
 * doc §7a. Every pure-derivation axis it witnesses is ALSO proven at the JVM level by
 * `AlbumSectionPlanTest` (split detection, Gate 1), `AlbumSectionRenderTest` (render-plan
 * derivation, Gate 2), and `AlbumDetailDiscGroupTest` (disc grouping) — this instrumented
 * test closes the remaining rendering-boundary axis Gate 2's Logis P0 finding identified:
 * no test previously reached the composable boundary where [AlbumDetailScreen] actually
 * mounts `sectionPlan(tracks)` → `renderSections(...)` → the LazyColumn.
 *
 * **What this test protects:**
 * (i)  Flat-plan boundary: a single-copy, multi-disc album renders NO section header (only
 *      the two legacy "DISC n" dividers survive — the G2-I1 "one section, no header, legacy
 *      key" guarantee actually reaches the screen, not just the pure [renderSections] call).
 * (ii) Split-plan boundary: two complete tagged copies at distinct witnessed fidelities
 *      (16-bit/44.1kHz, 24-bit/96kHz) render exactly two section headers labeled with the
 *      verbatim `formatFidelityValue` string, sections-outer ordered (Lossless ascending by
 *      bit depth per the Gate 1 `SECTION_ORDER_COMPARATOR`), each with its own track rows.
 * (iii) **Gate 3 (Section-scoped playback, campaign doc §4)** — added at Gate 3: the Flat
 *      fixture still renders the album-level Play All / Shuffle All controls (unchanged),
 *      while the split fixture renders NEITHER album-level control and instead renders one
 *      Play + one Shuffle control PER section, content-described with that section's own
 *      `formatFidelityValue` label.
 * (iv) **Gate 3 Logis P0 remediation (2026-07-11) — dispatch-payload proof.** (iii) above only
 *      proved presence/absence/labels of the section controls; it never proved that tapping
 *      one actually dispatches THAT section's own tracks + label (G3-I1). The tests below
 *      `performClick()` each control with capturing callbacks and assert the captured payload
 *      is EXACTLY the tapped section's `RenderSection.tracks` + `formatFidelityValue` label —
 *      never the other section's list (the cross-section-leak guard), never the flat
 *      interleaved list, never album scope. Covers: split-fixture per-section Play click,
 *      per-section Shuffle click, split-fixture track-tap (section-scoped queue + label
 *      override), Flat-fixture track-tap (album-scope fallback, `null` label — unchanged), and
 *      Flat-fixture Play All (album-level dispatch, `onPlaySection` never invoked).
 */
@RunWith(AndroidJUnit4::class)
class AlbumDetailSectionRenderComposeTest {

    @get:Rule
    val composeRule = createComposeRule()

    // ── Helpers ──────────────────────────────────────────────────────────────────

    private fun makeSong(
        id: Long,
        title: String,
        albumId: Long,
        trackNumber: Int,
        discNumber: Int? = null,
        bitDepth: Int? = null,
        sampleRate: Int? = null,
    ): Song = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = albumId,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = "content://media/art/$albumId",
        folderPath = "/music",
        dateAdded = 0L,
        trackNumber = trackNumber,
        discNumber = discNumber,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
    )

    private fun makeAlbum(albumId: Long, name: String, trackCount: Int): AlbumSummary = AlbumSummary(
        albumName = name,
        albumId = albumId,
        artistName = "Artist",
        albumArtUri = "content://media/art/$albumId",
        trackCount = trackCount,
        totalDurationMs = trackCount * 180_000L,
    )

    // ── Flat-plan fixture: single-copy album, multi-disc ─────────────────────────

    /**
     * A single-copy, two-disc album (no duplicate slot keys — [sectionPlan] declines to Flat
     * by construction). Asserts: no section-header node renders (only the two legacy "DISC n"
     * header nodes exist — counted via the "+" glyph flanking every [VoxScreenHeader] title),
     * both disc headers render with legacy text, and every track title is displayed.
     */
    @Test
    fun flatPlanRendersLegacyDiscHeadersAndNoSectionHeader() {
        val album = makeAlbum(1L, "Flat Album", 4)
        val tracks = listOf(
            makeSong(1L, "Disc One Track One", 1L, trackNumber = 1, discNumber = 1),
            makeSong(2L, "Disc One Track Two", 1L, trackNumber = 2, discNumber = 1),
            makeSong(3L, "Disc Two Track One", 1L, trackNumber = 1, discNumber = 2),
            makeSong(4L, "Disc Two Track Two", 1L, trackNumber = 2, discNumber = 2),
        )

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AlbumDetailScreen(
                    album = album,
                    tracks = tracks,
                    currentPlayingUri = null,
                    onTrackTap = { _, _, _ -> },
                    onPlayAll = {},
                    onShuffleAll = {},
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()

        // Exactly two DISC header nodes exist — the two legacy dividers — and NO fidelity
        // section header. (The screen title is itself a VoxScreenHeader rendered "+ title +",
        // so a naive "+"-substring count would also catch the title; we match the specific
        // header content instead.) A wrongly-rendered split would surface a "N-bit"-labelled
        // section header, caught by the zero-count below.
        composeRule.onAllNodesWithText("DISC ", substring = true).assertCountEquals(2)
        composeRule.onAllNodesWithText("-bit", substring = true).assertCountEquals(0)

        composeRule.onNodeWithText("+ DISC 1 +").assertIsDisplayed()
        composeRule.onNodeWithText("+ DISC 2 +").assertIsDisplayed()

        tracks.forEach { song ->
            composeRule.onNodeWithText(song.title).assertIsDisplayed()
        }

        // Gate 3: a Flat album still renders the album-level Play All / Shuffle All controls,
        // unchanged (no onPlaySection/onShuffleSection were supplied, and none render either —
        // there is no split section to attach them to).
        composeRule.onNodeWithContentDescription("Play All").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Shuffle All").assertIsDisplayed()
    }

    // ── Split-plan fixture: two complete copies, 16/44.1 + 24/96 ─────────────────

    /**
     * Two complete, identically tagged copies of a two-track, single-disc list — one copy
     * witnessed 16-bit/44.1kHz, the other 24-bit/96kHz (Gate 1 exact-cover semantics — see
     * `AlbumSectionPlanTest`). Single-disc-per-section suppresses the nested "DISC n" header
     * ([RenderSection.showDiscHeaders]), so the only header nodes are the two section headers,
     * cleanly countable. Asserts: two section-header nodes labeled with the verbatim
     * `formatFidelityValue` string, sections-outer ordered ascending by bit depth (16-bit
     * section's header renders above the 24-bit section's per the Gate 1
     * `SECTION_ORDER_COMPARATOR`), and each copy's track rows render (by title, once per copy).
     */
    @Test
    fun splitPlanRendersTwoOrderedSectionHeadersWithTracksUnderEach() {
        val album = makeAlbum(2L, "Split Album", 4)
        val copy16 = listOf(
            makeSong(11L, "Shared Track One", 2L, trackNumber = 1, discNumber = 1, bitDepth = 16, sampleRate = 44_100),
            makeSong(12L, "Shared Track Two", 2L, trackNumber = 2, discNumber = 1, bitDepth = 16, sampleRate = 44_100),
        )
        val copy24 = listOf(
            makeSong(21L, "Shared Track One", 2L, trackNumber = 1, discNumber = 1, bitDepth = 24, sampleRate = 96_000),
            makeSong(22L, "Shared Track Two", 2L, trackNumber = 2, discNumber = 1, bitDepth = 24, sampleRate = 96_000),
        )
        val tracks = copy16 + copy24

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AlbumDetailScreen(
                    album = album,
                    tracks = tracks,
                    currentPlayingUri = null,
                    onTrackTap = { _, _, _ -> },
                    onPlayAll = {},
                    onShuffleAll = {},
                    // Gate 3: non-null so the split album's per-section controls render —
                    // asserted PRESENT below, content-described by section label.
                    onPlaySection = { _, _ -> },
                    onShuffleSection = { _, _ -> },
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()

        // Exactly two fidelity section headers — matched by the "-bit" substring unique to a
        // formatFidelityValue Lossless label (the screen title "+ Split Album +" is also a
        // VoxScreenHeader glyph, so a naive "+"-substring count would spuriously find three).
        // Single-disc-per-copy suppresses the nested disc header, so no "DISC" node intrudes.
        composeRule.onAllNodesWithText("-bit", substring = true).assertCountEquals(2)

        val label16 = "+ 16-bit · 44.1 kHz +"
        val label24 = "+ 24-bit · 96 kHz +"
        composeRule.onNodeWithText(label16).assertIsDisplayed()
        composeRule.onNodeWithText(label24).assertIsDisplayed()

        // Sections-outer ordering: the 16-bit section's header sits above the 24-bit section's
        // (Gate 1 SECTION_ORDER_COMPARATOR — Lossless ascending by bit depth).
        val top16 = composeRule.onNodeWithText(label16).fetchSemanticsNode().boundsInRoot.top
        val top24 = composeRule.onNodeWithText(label24).fetchSemanticsNode().boundsInRoot.top
        assertTrue("16-bit section header must render above the 24-bit section header", top16 < top24)

        // Track rows present under both sections — same slot titles are duplicated by design
        // (two witnessed copies of the same tracklist), so each title node appears twice.
        composeRule.onAllNodesWithText("Shared Track One").assertCountEquals(2)
        composeRule.onAllNodesWithText("Shared Track Two").assertCountEquals(2)

        // Gate 3 (campaign doc §4): a split album renders NO album-level Play All / Shuffle
        // All — the listener picks a section instead.
        composeRule.onNodeWithContentDescription("Play All").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Shuffle All").assertDoesNotExist()

        // Gate 3: each section renders its OWN play + shuffle control, content-described by
        // that section's own `formatFidelityValue` label — one Play/Shuffle pair per section,
        // never a shared/ambiguous control.
        composeRule.onNodeWithContentDescription("Play 16-bit · 44.1 kHz").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Shuffle 16-bit · 44.1 kHz").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Play 24-bit · 96 kHz").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Shuffle 24-bit · 96 kHz").assertIsDisplayed()
    }

    // ── Gate 3 Logis P0 remediation: dispatch-payload proof ──────────────────────
    //
    // The tests above prove PRESENCE/ABSENCE/labels of the section controls at the rendering
    // boundary. They never prove the boundary EFFECT a FORCER gate exists to prove: that
    // tapping a control actually dispatches that section's own exact track list + label
    // (G3-I1), and never leaks a sibling section's payload. The tests below close that axis
    // by mounting with capturing callbacks and asserting the captured payload after
    // `performClick()`.

    /**
     * Split fixture, per-section Play + Shuffle clicks (G3-I1, cross-section-leak guard).
     * Tapping section A's ("16-bit · 44.1 kHz") Play control dispatches EXACTLY [copy16] +
     * that section's own label — never [copy24] and never a synthesized label. Tapping
     * section B's ("24-bit · 96 kHz") Play control likewise dispatches EXACTLY [copy24] +
     * its own label, and does not retroactively alter or duplicate section A's already-captured
     * payload (the cross-section-leak guard). Shuffle is asserted identically, independently,
     * against the same fixture.
     */
    @Test
    fun splitPlanSectionPlayAndShuffleClicksDispatchExactlyThatSectionsTracksAndLabel() {
        val album = makeAlbum(3L, "Split Album Clicks", 4)
        val copy16 = listOf(
            makeSong(31L, "Click Track One", 3L, trackNumber = 1, discNumber = 1, bitDepth = 16, sampleRate = 44_100),
            makeSong(32L, "Click Track Two", 3L, trackNumber = 2, discNumber = 1, bitDepth = 16, sampleRate = 44_100),
        )
        val copy24 = listOf(
            makeSong(41L, "Click Track One", 3L, trackNumber = 1, discNumber = 1, bitDepth = 24, sampleRate = 96_000),
            makeSong(42L, "Click Track Two", 3L, trackNumber = 2, discNumber = 1, bitDepth = 24, sampleRate = 96_000),
        )
        val tracks = copy16 + copy24

        val playCalls = mutableListOf<Pair<List<Song>, String>>()
        val shuffleCalls = mutableListOf<Pair<List<Song>, String>>()

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AlbumDetailScreen(
                    album = album,
                    tracks = tracks,
                    currentPlayingUri = null,
                    onTrackTap = { _, _, _ -> },
                    onPlayAll = {},
                    onShuffleAll = {},
                    onPlaySection = { sectionTracks, label -> playCalls.add(sectionTracks to label) },
                    onShuffleSection = { sectionTracks, label -> shuffleCalls.add(sectionTracks to label) },
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()

        val label16 = "16-bit · 44.1 kHz"
        val label24 = "24-bit · 96 kHz"

        // Section A (16-bit) Play — dispatches exactly copy16 + its own label.
        composeRule.onNodeWithContentDescription("Play $label16").performClick()
        composeRule.waitForIdle()
        assertEquals(1, playCalls.size)
        assertEquals(copy16, playCalls[0].first)
        assertEquals(label16, playCalls[0].second)

        // Section B (24-bit) Play — dispatches exactly copy24 + its own label, and does NOT
        // retroactively touch or duplicate section A's already-captured payload (the
        // cross-section-leak guard).
        composeRule.onNodeWithContentDescription("Play $label24").performClick()
        composeRule.waitForIdle()
        assertEquals(2, playCalls.size)
        assertEquals(copy16, playCalls[0].first)
        assertEquals(label16, playCalls[0].second)
        assertEquals(copy24, playCalls[1].first)
        assertEquals(label24, playCalls[1].second)
        assertTrue(
            "section B's dispatched list must not equal section A's",
            playCalls[1].first != playCalls[0].first,
        )

        // Same guard, independently, for Shuffle.
        composeRule.onNodeWithContentDescription("Shuffle $label16").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("Shuffle $label24").performClick()
        composeRule.waitForIdle()
        assertEquals(2, shuffleCalls.size)
        assertEquals(copy16, shuffleCalls[0].first)
        assertEquals(label16, shuffleCalls[0].second)
        assertEquals(copy24, shuffleCalls[1].first)
        assertEquals(label24, shuffleCalls[1].second)
    }

    /**
     * Split fixture, track-tap (G3-I1). The two sections share identical track TITLES by
     * design (two witnessed copies of the same tracklist), so [onAllNodesWithText] returns one
     * node per copy in render order — section A (16-bit, asserted above the 24-bit section's
     * header) first, section B (24-bit) second. Tapping the SECOND node (a track row physically
     * inside section B) must dispatch that exact song + [copy24] + the 24-bit label — never the
     * flat interleaved [tracks] list, never album scope (`null` label), and never section A's
     * list.
     */
    @Test
    fun splitPlanTrackTapDispatchesTappedSectionsTracksAndLabel() {
        val album = makeAlbum(4L, "Split Album Track Tap", 4)
        val copy16 = listOf(
            makeSong(51L, "Tap Track One", 4L, trackNumber = 1, discNumber = 1, bitDepth = 16, sampleRate = 44_100),
            makeSong(52L, "Tap Track Two", 4L, trackNumber = 2, discNumber = 1, bitDepth = 16, sampleRate = 44_100),
        )
        val copy24 = listOf(
            makeSong(61L, "Tap Track One", 4L, trackNumber = 1, discNumber = 1, bitDepth = 24, sampleRate = 96_000),
            makeSong(62L, "Tap Track Two", 4L, trackNumber = 2, discNumber = 1, bitDepth = 24, sampleRate = 96_000),
        )
        val tracks = copy16 + copy24

        data class TapCapture(val song: Song, val sectionTracks: List<Song>, val label: String?)
        val tapCalls = mutableListOf<TapCapture>()

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AlbumDetailScreen(
                    album = album,
                    tracks = tracks,
                    currentPlayingUri = null,
                    onTrackTap = { song, sectionTracks, label -> tapCalls.add(TapCapture(song, sectionTracks, label)) },
                    onPlayAll = {},
                    onShuffleAll = {},
                    onPlaySection = { _, _ -> },
                    onShuffleSection = { _, _ -> },
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()

        // Index 1 is section B's (24-bit) copy of "Tap Track One" — render order matches the
        // sections-outer bit-depth-ascending order the split-fixture test above independently
        // proves via boundsInRoot.top.
        composeRule.onAllNodesWithText("Tap Track One")[1].performClick()
        composeRule.waitForIdle()

        assertEquals(1, tapCalls.size)
        assertEquals(copy24[0], tapCalls[0].song)
        assertEquals(copy24, tapCalls[0].sectionTracks)
        assertEquals("24-bit · 96 kHz", tapCalls[0].label)
        assertTrue(
            "the dispatched section tracks must not be section A's copy",
            tapCalls[0].sectionTracks != copy16,
        )
    }

    /**
     * Flat fixture, track-tap (unchanged Flat path). A single-copy album has exactly one
     * implicit Flat section whose `RenderSection.tracks` equals the full incoming [tracks] list
     * and whose `headerLabel` is `null`; the tap dispatch must equal the flat album list with a
     * `null` label override — the pre-Gate-3 album-scope dispatch, preserved as a special case.
     */
    @Test
    fun flatPlanTrackTapDispatchesFullAlbumListWithNullLabel() {
        val album = makeAlbum(5L, "Flat Album Track Tap", 2)
        val tracks = listOf(
            makeSong(71L, "Flat Tap Track One", 5L, trackNumber = 1),
            makeSong(72L, "Flat Tap Track Two", 5L, trackNumber = 2),
        )

        data class TapCapture(val song: Song, val sectionTracks: List<Song>, val label: String?)
        val tapCalls = mutableListOf<TapCapture>()

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AlbumDetailScreen(
                    album = album,
                    tracks = tracks,
                    currentPlayingUri = null,
                    onTrackTap = { song, sectionTracks, label -> tapCalls.add(TapCapture(song, sectionTracks, label)) },
                    onPlayAll = {},
                    onShuffleAll = {},
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()

        composeRule.onNodeWithText("Flat Tap Track One").performClick()
        composeRule.waitForIdle()

        assertEquals(1, tapCalls.size)
        assertEquals(tracks[0], tapCalls[0].song)
        assertEquals(tracks, tapCalls[0].sectionTracks)
        assertNull(tapCalls[0].label)
    }

    /**
     * Flat fixture, album-level Play All click. A Flat album's Play All control dispatches
     * [onPlayAll] (album-level, not section-scoped); [onPlaySection] must never fire on a Flat
     * album — there is no section to attach it to, and the render loop never emits the
     * per-section control block when [RenderSection.headerLabel] is `null` (see
     * `AlbumDetailScreen.kt`'s `onPlaySection != null || onShuffleSection != null` guard,
     * which is nested inside the `sectionHeaderKey != null` branch that a Flat section never
     * enters).
     */
    @Test
    fun flatPlanPlayAllClickInvokesOnPlayAllAndNeverOnPlaySection() {
        val album = makeAlbum(6L, "Flat Album Play All", 2)
        val tracks = listOf(
            makeSong(81L, "Flat All Track One", 6L, trackNumber = 1),
            makeSong(82L, "Flat All Track Two", 6L, trackNumber = 2),
        )

        var playAllCalls = 0
        var playSectionCalls = 0

        composeRule.setContent {
            VoxMachinaSecundusTheme {
                AlbumDetailScreen(
                    album = album,
                    tracks = tracks,
                    currentPlayingUri = null,
                    onTrackTap = { _, _, _ -> },
                    onPlayAll = { playAllCalls += 1 },
                    onShuffleAll = {},
                    onPlaySection = { _, _ -> playSectionCalls += 1 },
                    onShuffleSection = { _, _ -> },
                    onBack = {},
                )
            }
        }

        composeRule.waitForIdle()

        composeRule.onNodeWithContentDescription("Play All").performClick()
        composeRule.waitForIdle()

        assertEquals(1, playAllCalls)
        assertEquals(0, playSectionCalls)
    }
}
