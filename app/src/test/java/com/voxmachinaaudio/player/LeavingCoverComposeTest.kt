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

package com.voxmachinaaudio.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import com.voxmachinaaudio.player.ui.components.swallowPresses
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Kept Immersion, 1c v3 (Logis delta P1-A): the PRINCIPLE the leaving player's cover relies on, proved on the
 * expected shape (the campaign document's), not on MainActivity. A wrapper Box holds a content child carrying (a) a
 * `clickable` and (b) an Initial-pass observer that ignores consumption, the lyric band's own call
 * (`awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)`, `VerseBand.kt:401`); after it, when
 * covered, the sibling `Box(Modifier.matchParentSize().swallowPresses())` with the REAL helper from `LuminousChrome.kt`.
 * Taps are root touch coordinates at the centre, so the proof is about hit-testing.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LeavingCoverComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private var clicks = 0
    private var observedDowns = 0

    private fun setHost(covered: Boolean) {
        rule.setContent {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier.fillMaxSize()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    observedDowns++
                                }
                            }
                        }
                        .clickable { clicks++ },
                )
                if (covered) {
                    Box(Modifier.matchParentSize().swallowPresses())
                }
            }
        }
    }

    private fun tapCentre() {
        rule.onRoot().performTouchInput { click(Offset(width / 2f, height / 2f)) }
        rule.waitForIdle()
    }

    /**
     * TA1 (what tested): composes the wrapper with the covering sibling `Box(Modifier.matchParentSize().swallowPresses())`
     *   after the content child, taps the centre once, and asserts the child's `clickable` fired 0 times AND its
     *   Initial-pass `awaitFirstDown(requireUnconsumed = false)` observer saw 0 downs.
     * TA2 (user-observable): for the 300 ms after a close, nothing in the fading player reacts to a press at any level,
     *   including listeners that ignore consumption (the lyric band cannot glide a scrolled-away verse back; the faint
     *   chevron cannot drop you to the collapsed player).
     * TA3 (semantics): Rite of the Kept Immersion 1c, VP-1 (the Regent 2026-11-21, "Make it unreachable"), v3 (Logis
     *   delta P1-A): a covering sibling takes the hit, and siblings do not share it, so the content's subtree is never on
     *   the hit path. NOT covered: MainActivity's real shell (`LuminousBottomReachStructureTest` pins the built text; the
     *   device witness is G8 eye item 8); a press already down when the cover appears; semantics / TalkBack.
     */
    @Test
    fun cover_present_noListenerInTheContentFires_evenOneIgnoringConsumption() {
        setHost(covered = true)
        tapCentre()
        assertEquals("the content's clickable never fires under the cover", 0, clicks)
        assertEquals("the consumption-blind Initial observer sees no down under the cover", 0, observedDowns)
    }

    /**
     * TA1 (what tested): the control arm: the same wrapper and child with NO covering sibling, the same centre tap;
     *   asserts the `clickable` fired exactly 1 time and the Initial-pass observer saw exactly 1 down.
     * TA2 (user-observable): the player coming in, with no cover, takes touch at once: its buttons and the lyric
     *   band answer the first tap. On a quick return to it mid-fade the cover is removed in the same composition when
     *   the player is the target again; on an interrupted crossfade the kept order may leave a returning child shadowed
     *   until the fade ends (ruled residue VP-3).
     * TA3 (semantics): Rite of the Kept Immersion 1c, VP-1 / v3: the cover is the ONLY thing that silences the content
     *   (the arm above is not vacuous: the same tap reaches both listeners when the cover is absent). NOT covered: the
     *   shell's `AnimatedContent` itself; semantics.
     */
    @Test
    fun cover_absent_bothListenersFire() {
        setHost(covered = false)
        tapCentre()
        assertEquals("the content's clickable fires once", 1, clicks)
        assertEquals("the Initial observer sees one down", 1, observedDowns)
    }
}
