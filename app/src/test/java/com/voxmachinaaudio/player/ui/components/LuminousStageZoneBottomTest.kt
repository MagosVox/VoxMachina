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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * R77 -- the lower stage zone's bottom edge, [stageZoneBottomPx], and the seek Box's widened ring, [widenedRingPx], as the pure
 * functions they are. The screen reads the first inside the zone's layout lambda (`LuminousWholeScreenStageComposeTest` runs it
 * through a real zone); this pins the branches, their precedence and the ring's arithmetic. No Compose, no Robolectric.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
class LuminousStageZoneBottomTest {

    /**
     * TA1 (what tested): with the controls summoned and no ring (`seekbarRingPx = 0`) the bottom is the seekbar's top, whether or not a
     *   verse host is measured (the summoned branch wins even over a measured verse host), and whatever the host's height.
     * TA2 (user-observable): while the controls are up, a tap or swipe in the gap above the seekbar is the stage's, and the
     *   seekbar and the transport below keep their own touches, lyrics or no lyrics.
     * TA3 (semantics): R77 11.2 / the doc's 9.1 ("the zone's bottom, controls up, is the seekbar's top"); F4 (the control block
     *   stays as it is).
     */
    @Test
    fun controlsSummoned_theBottomIsTheSeekbarsTop_evenWithAVerseHostMeasured() {
        assertEquals(330, stageZoneBottomPx(controlsSummoned = true, seekbarTopPx = 330, seekbarRingPx = 0, verseHostTopPx = NO_VERSE_HOST, hostHeightPx = 470))
        assertEquals(330, stageZoneBottomPx(controlsSummoned = true, seekbarTopPx = 330, seekbarRingPx = 0, verseHostTopPx = 406, hostHeightPx = 470))
        assertEquals(0, stageZoneBottomPx(controlsSummoned = true, seekbarTopPx = 0, seekbarRingPx = 0, verseHostTopPx = 406, hostHeightPx = 470))
    }

    /**
     * TA1 (what tested): summoned, the bottom is the seekbar's top MINUS the widened ring (330 - 4 = 326; 330 - 12 = 318), with or without a
     *   verse host measured; the two hidden branches (verse top measured; host height) ignore the ring entirely.
     * TA2 (user-observable): while the controls are up the stage stops where the seek track's own touch target begins, so a drag begun just
     *   above the drawn track scrubs; while they are hidden the stage's lower edge does not move.
     * TA3 (semantics): R77 cure 1 ("Send both", the Regent 2026-11-15): the zone ends at `seekbarTopPx - seekbarRingPx`, the hidden-state
     *   bottom is unchanged (R77 11.2).
     */
    @Test
    fun summoned_theRingIsTakenOffTheSeekbarsTop_theHiddenBranchesIgnoreIt() {
        assertEquals(326, stageZoneBottomPx(controlsSummoned = true, seekbarTopPx = 330, seekbarRingPx = 4, verseHostTopPx = NO_VERSE_HOST, hostHeightPx = 470))
        assertEquals(318, stageZoneBottomPx(controlsSummoned = true, seekbarTopPx = 330, seekbarRingPx = 12, verseHostTopPx = 406, hostHeightPx = 470))
        assertEquals(406, stageZoneBottomPx(controlsSummoned = false, seekbarTopPx = 330, seekbarRingPx = 12, verseHostTopPx = 406, hostHeightPx = 470))
        assertEquals(470, stageZoneBottomPx(controlsSummoned = false, seekbarTopPx = 330, seekbarRingPx = 12, verseHostTopPx = NO_VERSE_HOST, hostHeightPx = 470))
    }

    /**
     * TA1 (what tested): [widenedRingPx]: 40 under a 48 minimum -> 4; 24 under 48 -> 12; an odd shortfall rounds UP (41 under 48 -> 4, 39 -> 5);
     *   at the minimum or over it -> 0 (never negative).
     * TA2 (user-observable): the band above the seek track that the framework adds to a short touch target is measured exactly, to the pixel,
     *   on phone (40 dp) and tablet landscape (24 dp) figures.
     * TA3 (semantics): R77 cure 1: the framework widens a sub-minimum pointer node by half the shortfall each side (rounded up); a hand
     *   figure of `(minimum - height + 1) / 2`.
     */
    @Test
    fun widenedRingPx_isHalfTheShortfallRoundedUp_andNeverNegative() {
        assertEquals(4, widenedRingPx(heightPx = 40, minimumTouchTargetPx = 48))
        assertEquals(12, widenedRingPx(heightPx = 24, minimumTouchTargetPx = 48))
        assertEquals(4, widenedRingPx(heightPx = 41, minimumTouchTargetPx = 48))
        assertEquals(5, widenedRingPx(heightPx = 39, minimumTouchTargetPx = 48))
        assertEquals(0, widenedRingPx(heightPx = 48, minimumTouchTargetPx = 48))
        assertEquals(0, widenedRingPx(heightPx = 60, minimumTouchTargetPx = 48))
    }

    /**
     * TA1 (what tested): with the controls not summoned and a verse host measured, the bottom is the verse host's top, not the
     *   seekbar's and not the host's bottom.
     * TA2 (user-observable): with the controls hidden on a track that has lyrics, the whole screen above the lyric footprint is
     *   the stage, and the footprint (the lyric toggle, the band) is never covered.
     * TA3 (semantics): the ruled "Whole footprint" (F6, the Regent 2026-11-15); R77 11.2 (the verse host's top, a rest position
     *   with the wrapper's descent added at read).
     */
    @Test
    fun notSummoned_withAVerseHost_theBottomIsTheVerseHostsTop() {
        assertEquals(406, stageZoneBottomPx(controlsSummoned = false, seekbarTopPx = 330, seekbarRingPx = 0, verseHostTopPx = 406, hostHeightPx = 470))
        assertEquals(290, stageZoneBottomPx(controlsSummoned = false, seekbarTopPx = 230, seekbarRingPx = 0, verseHostTopPx = 290, hostHeightPx = 470))
    }

    /**
     * TA1 (what tested): with the controls not summoned and NO verse host ([NO_VERSE_HOST]) the bottom is the host's height;
     *   `NO_VERSE_HOST` is `Int.MIN_VALUE` (never a plausible measured top).
     * TA2 (user-observable): with the controls hidden and no lyric control on the track, the entire screen down to its bottom
     *   edge is the stage.
     * TA3 (semantics): the ask ("the entire screen in immersive can do the tap to reveal controls, but can also swipe tracks");
     *   R77 4.3 as corrected by 9.1.
     */
    @Test
    fun notSummoned_noVerseHost_theBottomIsTheHostsBottom() {
        assertEquals(Int.MIN_VALUE, NO_VERSE_HOST)
        assertEquals(470, stageZoneBottomPx(controlsSummoned = false, seekbarTopPx = 330, seekbarRingPx = 0, verseHostTopPx = NO_VERSE_HOST, hostHeightPx = 470))
        assertEquals(1000, stageZoneBottomPx(controlsSummoned = false, seekbarTopPx = 0, seekbarRingPx = 0, verseHostTopPx = NO_VERSE_HOST, hostHeightPx = 1000))
    }

    /**
     * TA1 (what tested): the precedence, exhaustively over the two booleans of state (summoned; verse host measured): the four
     *   answers are seekbar, seekbar, verse top, host bottom, and the three figures are distinct so no branch can pass by
     *   coincidence.
     * TA2 (user-observable): no combination of controls state and lyrics state leaves the stage over a control or a lyric
     *   control, or leaves a stage-free strip.
     * TA3 (semantics): R77 11.2 (one expression for the bottom; the stage never leaves composition, only its edge moves).
     */
    @Test
    fun precedence_summonedThenVerseHostThenHostBottom() {
        val seek = 111
        val verse = 222
        val host = 333
        assertNotEquals(seek, verse)
        assertNotEquals(verse, host)
        val answers = listOf(
            stageZoneBottomPx(true, seek, 0, NO_VERSE_HOST, host),
            stageZoneBottomPx(true, seek, 0, verse, host),
            stageZoneBottomPx(false, seek, 0, verse, host),
            stageZoneBottomPx(false, seek, 0, NO_VERSE_HOST, host),
        )
        assertEquals(listOf(seek, seek, verse, host), answers)
    }
}
