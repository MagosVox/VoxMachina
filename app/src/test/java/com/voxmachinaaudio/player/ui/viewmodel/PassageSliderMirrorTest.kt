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

package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Woven Passage, G3 fold 1: BEHAVIOUR tests of [PassageSliderMirror], the pure mirror that holds the
 * engine feed until the persisted pair has landed (cures Logis F4: the race was previously untestable because it
 * lived in the view model behind a live Context). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class PassageSliderMirrorTest {

    private val fed = mutableListOf<Pair<Int, Int>>()
    private val mirror = PassageSliderMirror { l, s -> fed += l to s }

    /**
     * TA1 (what tested): `commitTransition(8)` BEFORE `seed(stored L = 3, stored S = 2)`: nothing is fed to the
     *   engine; the mirror shows L = 8; then `seed` runs: exactly one feed, `(8, 2)` (the committed value kept, the
     *   sibling taken from the store); the mirror ends `(8, 2)`. The same for a skip commit before the seed.
     * TA2 (user-observable): A listener who drags the transition slider the instant Settings opens does not lose
     *   their saved skip length: the Engine never plays with the skip fade silently reset to Seamless, and the length
     *   they dragged to is the length they hear.
     * TA3 (semantics): G3 gate audit fold 1 (Logis F1/F2/F4; the Antecessor's race flag): the engine is fed from the
     *   mirror, never from the lagging store flow, and never before the seed.
     */
    @Test
    fun `a commit before the seed feeds nothing and the seed then feeds the settled pair once`() {
        mirror.commitTransition(8)
        assertTrue("nothing is fed before the seed", fed.isEmpty())
        assertEquals(8, mirror.transition.value)

        mirror.seed(storedTransition = 3, storedSkip = 2)
        assertEquals(listOf(8 to 2), fed)
        assertEquals(8, mirror.transition.value)
        assertEquals(2, mirror.skip.value)

        fed.clear()
        val other = PassageSliderMirror { l, s -> fed += l to s }
        other.commitSkip(1)
        assertTrue(fed.isEmpty())
        other.seed(storedTransition = 5, storedSkip = 3)
        assertEquals(listOf(5 to 1), fed)
        assertEquals(1, other.skip.value)
    }

    /**
     * TA1 (what tested): `seed(4, 1)` (no prior commit: fed nothing), then `commitTransition(9)`, `commitSkip(2)`: the feeds are
     *   `(9,1)`, `(9,2)` only: each commit feeds BOTH mirror values, the untouched sibling at its latest value.
     * TA2 (user-observable): Moving either slider changes what the Engine plays at once, and never snaps the other
     *   slider's length back to an old value.
     * TA3 (semantics): G3 build lock "feeds setPassageSliders from a VM-held mirror, never from the flow's .value";
     *   an untouched seed feeds nothing because the service already seeded the engine with the persisted pair.
     */
    @Test
    fun `after the seed each commit feeds both mirror values`() {
        mirror.seed(4, 1)
        assertTrue("an untouched seed feeds nothing", fed.isEmpty())
        mirror.commitTransition(9)
        mirror.commitSkip(2)
        assertEquals(listOf(9 to 1, 9 to 2), fed)
    }

    /**
     * TA1 (what tested): commits above, below and at the range ends are clamped to L 0..12 and S 0..3 (99 -> 12 and
     *   3, -5 -> 0), the return value is the clamped value, the mirror and the feed carry the clamped value; a seed
     *   with out-of-range stored values is clamped the same way.
     * TA2 (user-observable): The sliders can never put the Engine at a length outside the range the surface offers;
     *   a damaged saved value cannot produce an absurd fade.
     * TA3 (semantics): `TransitionPreferenceStore` clamps (the mirror, the engine and the store agree on the range).
     */
    @Test
    fun `commits and the seed are clamped to the slider ranges`() {
        mirror.seed(0, 0)
        fed.clear()
        assertEquals(12, mirror.commitTransition(99))
        assertEquals(3, mirror.commitSkip(99))
        assertEquals(0, mirror.commitTransition(-5))
        assertEquals(0, mirror.commitSkip(-5))
        assertEquals(listOf(12 to 0, 12 to 3, 0 to 3, 0 to 0), fed)

        val wild = PassageSliderMirror { _, _ -> }
        wild.seed(500, -4)
        assertEquals(12, wild.transition.value)
        assertEquals(0, wild.skip.value)
    }

    /**
     * TA1 (what tested): both values committed (L = 6, S = 1) before `seed(2, 3)`: the seed overwrites neither (the
     *   mirror stays `(6, 1)`) and feeds `(6, 1)` once; a second `seed(...)` call is ignored (no second feed, no
     *   change); a commit of 0 before the seed counts as touched (the stored 7 does not overwrite it).
     * TA2 (user-observable): What the listener has just chosen is never replaced by an older saved value that happens
     *   to arrive late, including a deliberate choice of Seamless (0).
     * TA3 (semantics): G3 fold 1 seed rule ("fills each value the listener has not already committed"); the engine
     *   is fed the settled pair exactly once.
     */
    @Test
    fun `the seed never overwrites a touched value and lands once`() {
        mirror.commitTransition(6)
        mirror.commitSkip(1)
        mirror.seed(2, 3)
        assertEquals(6, mirror.transition.value)
        assertEquals(1, mirror.skip.value)
        assertEquals(listOf(6 to 1), fed)
        mirror.seed(9, 0)
        assertEquals(listOf(6 to 1), fed)
        assertEquals(6, mirror.transition.value)

        val zero = PassageSliderMirror { _, _ -> }
        zero.commitTransition(0)
        zero.seed(7, 2)
        assertEquals(0, zero.transition.value)
        assertEquals(2, zero.skip.value)
    }

    /**
     * TA1 (what tested): `seed(5, 2)` with NO prior commit: the mirror shows `(5, 2)`, nothing is fed to the engine; a
     *   later `commitSkip(1)` then feeds `(5, 1)` (the seed has landed, so commits feed, and the sibling keeps its
     *   seeded value).
     * TA2 (user-observable): Opening Settings without touching a slider changes nothing in the Engine (it was already
     *   given the saved lengths at service start); the first slider move afterwards keeps the other length as saved.
     * TA3 (semantics): G3 fold 1 seed rule (an untouched seed feeds nothing; the engine call is never made from a bind
     *   that no listener gesture preceded, so an engine not yet built is never reached).
     */
    @Test
    fun `an untouched seed fills the mirror and feeds nothing`() {
        mirror.seed(5, 2)
        assertTrue(fed.isEmpty())
        assertEquals(5, mirror.transition.value)
        assertEquals(2, mirror.skip.value)
        mirror.commitSkip(1)
        assertEquals(listOf(5 to 1), fed)
    }
}
