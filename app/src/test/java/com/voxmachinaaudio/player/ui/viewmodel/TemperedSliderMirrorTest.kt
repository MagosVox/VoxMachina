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

import com.voxmachinaaudio.player.persistence.TemperedPreferenceStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Basshead's Benediction G5, build list item 2: what the engine is handed. The UI hands the engine `enabled ? notch : 0`
 * (the engine's 0 ... 10, I1 and every "slider above 0" gate unchanged), through a VM-held mirror shaped like
 * [PassageSliderMirrorTest]'s subject. Attestation standard: `Doctrine/test_attestation_charter.md`.
 *
 * Built API: `TemperedSliderMirror(feed)`, `TemperedPreferenceStore.effectiveNotch` (the Rite of the Gated Print adds the third, gate, parameter;
 * the calls below pass it positionally, open).
 *
 * Built API for the Gated Print tests at the end of this class: `TemperedSliderMirror.commitGate(open: Boolean): Boolean` (true when the gate changed;
 * the gate starts closed; a change before the seed is held and fed once at the seed). (The switch-off-under-BIT_PERFECT
 * truth lives in the Compose test: it is a property of the composable, not of a pure function.)
 */
class TemperedSliderMirrorTest {

    private val fed = mutableListOf<Int>()
    private val mirror = TemperedSliderMirror { n -> fed += n }

    /** The mirror starts gated (Gated Print); the pre-gate tests below run with the gate open, as the view model commits it for Loudness Normalization. */
    private fun openGateAfterSeed() {
        mirror.commitGate(true)
        fed.clear()
    }

    /**
     * TA1 (what tested): the pure feed value over the truth table: (off, 7) -> 0, (on, 7) -> 7, (on, 1) -> 1,
     *   (on, 10) -> 10, (off, 1) -> 0, (off, 10) -> 0; an out-of-range notch is clamped before it is handed on
     *   ((on, 0) -> 1, (on, 11) -> 10).
     * TA2 (user-observable): Off means no stage and a bit-identical stream; on means exactly the notch on the dial.
     * TA3 (semantics): "The UI hands the engine `enabled ? notch : 0`"; I1 (notch 0 = no stage) is owned by the toggle.
     */
    @Test
    fun `engine notch is the notch when enabled and 0 when not`() {
        assertEquals(0, TemperedPreferenceStore.effectiveNotch(false, 7, true))
        assertEquals(7, TemperedPreferenceStore.effectiveNotch(true, 7, true))
        assertEquals(1, TemperedPreferenceStore.effectiveNotch(true, 1, true))
        assertEquals(10, TemperedPreferenceStore.effectiveNotch(true, 10, true))
        assertEquals(0, TemperedPreferenceStore.effectiveNotch(false, 1, true))
        assertEquals(0, TemperedPreferenceStore.effectiveNotch(false, 10, true))
        assertEquals(1, TemperedPreferenceStore.effectiveNotch(true, 0, true))
        assertEquals(10, TemperedPreferenceStore.effectiveNotch(true, 11, true))
    }

    /**
     * TA1 (what tested): `seed(false, 7)` feeds nothing (an untouched seed; the service already seeded the engine);
     *   `commitEnabled(true)` feeds 7; `commitNotch(3)` feeds 3; `commitEnabled(false)` feeds 0 while the mirror's notch
     *   stays 3; `commitNotch(5)` while off feeds 0 (the slider moves, the engine stays off); `commitEnabled(true)`
     *   feeds 5. Fed: [7, 3, 0, 0, 5].
     * TA2 (user-observable): The toggle and the slider each change what the Engine plays at once, and the toggle off
     *   never lets a slider move wake the stage.
     * TA3 (semantics): Build list items 2 and 3 (the notch survives the toggle; off is inert); the PassageSliderMirror
     *   idiom (the engine is fed from the mirror, never from the lagging store flow).
     */
    @Test
    fun `commits feed enabled-or-zero and the notch survives the toggle`() {
        mirror.seed(storedEnabled = false, storedNotch = 7)
        assertTrue("an untouched seed feeds nothing", fed.isEmpty())
        openGateAfterSeed()
        mirror.commitEnabled(true)
        mirror.commitNotch(3)
        mirror.commitEnabled(false)
        assertEquals(3, mirror.notch.value)
        mirror.commitNotch(5)
        mirror.commitEnabled(true)
        assertEquals(listOf(7, 3, 0, 0, 5), fed)
        assertTrue(mirror.enabled.value)
        assertEquals(5, mirror.notch.value)
    }

    /**
     * TA1 (what tested): `commitNotch(99)` and `commitNotch(-5)` return and mirror 10 and 1 (the slider has no 0); a
     *   seed with out-of-range stored values (notch 500, then -4) lands clamped.
     * TA2 (user-observable): The slider can never put the Engine at a notch outside 1 ... 10.
     * TA3 (semantics): The store, the mirror and the engine agree on the range (store clamps on read).
     */
    @Test
    fun `commits and the seed are clamped to 1 through 10`() {
        mirror.seed(storedEnabled = true, storedNotch = 5)
        openGateAfterSeed()
        assertEquals(10, mirror.commitNotch(99))
        assertEquals(1, mirror.commitNotch(-5))
        assertEquals(listOf(10, 1), fed)
        val wildHigh = TemperedSliderMirror { }
        wildHigh.seed(storedEnabled = false, storedNotch = 500)
        assertEquals(10, wildHigh.notch.value)
        val wildLow = TemperedSliderMirror { }
        wildLow.seed(storedEnabled = false, storedNotch = -4)
        assertEquals(1, wildLow.notch.value)
    }

    /**
     * TA1 (what tested): a commit BEFORE the seed feeds nothing and the mirror shows it; the later seed (stored on,
     *   notch 9) never overwrites the committed value, and feeds the settled pair once (committed notch 2 wins over 9;
     *   the stored enabled fills the untouched flag: on, so it feeds 2); a second seed is ignored.
     * TA2 (user-observable): A listener who drags the slider the instant the tab opens does not lose their saved
     *   toggle, and what they have just chosen is never replaced by an older saved value that arrives late.
     * TA3 (semantics): The PassageSliderMirror seed rule ("fills each value the listener has not already committed";
     *   fed once).
     */
    @Test
    fun `a commit before the seed feeds nothing and the seed then feeds the settled pair once`() {
        mirror.commitGate(true)
        mirror.commitNotch(2)
        assertTrue(fed.isEmpty())
        assertEquals(2, mirror.notch.value)
        mirror.seed(storedEnabled = true, storedNotch = 9)
        assertEquals(listOf(2), fed)
        assertEquals(2, mirror.notch.value)
        assertTrue(mirror.enabled.value)
        mirror.seed(storedEnabled = false, storedNotch = 4)
        assertEquals(listOf(2), fed)
        assertEquals(2, mirror.notch.value)
    }

    // ---- Rite of the Gated Print: the gate as the mirror's third input ----

    /**
     * TA1 (what tested): after the seed (stored on, notch 7, gate open: fed nothing), `commitGate(false)` feeds exactly one 0; the same
     *   value again feeds nothing; `commitGate(true)` feeds exactly one 7 (the remembered notch, not 1 or 10); again feeds nothing.
     *   The mirror's own `enabled` and `notch` read on and 7 throughout.
     * TA2 (user-observable): choosing the normalization source switches BassPrint off for the engine at once and back to the listener's
     *   level when Loudness Normalization returns, with the switch and the dial untouched.
     * TA3 (semantics): campaign lock L1/L4 (a change of the source applies at once), I2 (stored state never mutated), I3.
     */
    @Test
    fun `a gate change after the seed feeds once with the new effective notch`() {
        assertTrue(mirror.commitGate(true))
        mirror.seed(storedEnabled = true, storedNotch = 7)
        fed.clear()
        mirror.commitGate(false)
        assertEquals(listOf(0), fed)
        mirror.commitGate(false)
        assertEquals("an unchanged gate feeds nothing", listOf(0), fed)
        mirror.commitGate(true)
        assertEquals(listOf(0, 7), fed)
        mirror.commitGate(true)
        assertEquals(listOf(0, 7), fed)
        assertTrue(mirror.enabled.value)
        assertEquals(7, mirror.notch.value)
    }

    /**
     * TA1 (what tested): a gate change BEFORE the seed feeds nothing; the seed (stored on, 9) then feeds the settled value once (9, the gate
     *   having opened) and the mirror's notch is the stored 9; a second seed is ignored; closing it later feeds 0. A gate opened and closed again before
     *   the seed leaves only gated (0) feeds. The mirror starts gated, so a close before the seed is no change.
     * TA2 (user-observable): a source that is read before the stored pair arrives never lets the engine run BassPrint behind a withheld gate.
     * TA3 (semantics): campaign §5 ("its seeded hold covering a gate change that lands before the seed"); the PassageSliderMirror seed rule.
     */
    @Test
    fun `a gate change before the seed feeds nothing and the seed then feeds the settled value`() {
        assertTrue("the gate starts closed, so closing it is no change", !mirror.commitGate(false))
        assertTrue(mirror.commitGate(true))
        assertTrue("held until seeded", fed.isEmpty())
        mirror.seed(storedEnabled = true, storedNotch = 9)
        assertEquals(listOf(9), fed)
        assertEquals(9, mirror.notch.value)
        mirror.seed(storedEnabled = false, storedNotch = 4)
        assertEquals(listOf(9), fed)
        assertTrue(mirror.commitGate(false))
        assertEquals(listOf(9, 0), fed)
        val closedAtSeed = mutableListOf<Int>()
        val m = TemperedSliderMirror { closedAtSeed += it }
        m.commitGate(true)
        m.commitGate(false)
        m.seed(storedEnabled = true, storedNotch = 9)
        assertTrue("every pre-seed feed is held, and the seed feeds only the gated value: $closedAtSeed", closedAtSeed.all { it == 0 })
    }

    /**
     * TA1 (what tested): while gated, toggling enabled and moving the notch feed only 0 (never a non-zero value, so no stage can wake behind
     *   the gate); the mirror still records the commits (enabled off, notch 3); re-opening feeds the remembered notch (3) only if
     *   enabled is on at that point (here it is, after the last toggle), and feeds 0 where it is off.
     * TA2 (user-observable): nothing the listener does to a withheld BassPrint can start it; what they last left is what returns.
     * TA3 (semantics): I1, I2; lock L2 (the stored toggle and level return as they were left).
     * CONFLICT NOTED FOR THE CALLER: the brief says "feeds 0 only on a real change (no spurious feeds)"; the pinned
     *   `commits feed enabled-or-zero` test above feeds on every commit (its [7, 3, 0, 0, 5] has two 0s). This test asserts the weaker
     *   "only zeros while gated" and leaves the old test alone; a strict no-repeat rule would contradict that pinned list.
     */
    @Test
    fun `toggling and moving while gated feeds only zero and re-opening feeds the remembered notch`() {
        mirror.seed(storedEnabled = true, storedNotch = 7)
        mirror.commitGate(true)
        mirror.commitGate(false)
        fed.clear()
        mirror.commitEnabled(false)
        mirror.commitNotch(3)
        mirror.commitEnabled(true)
        assertTrue("only zeros while gated: $fed", fed.all { it == 0 })
        assertTrue("at most one feed per commit: $fed", fed.size <= 3)
        assertEquals(3, mirror.notch.value)
        assertTrue(mirror.enabled.value)
        fed.clear()
        mirror.commitGate(true)
        assertEquals(listOf(3), fed)
        mirror.commitGate(false)
        mirror.commitEnabled(false)
        fed.clear()
        mirror.commitGate(true)
        assertTrue("off stays off through a re-opening: $fed", fed.all { it == 0 })
        assertEquals(0, mirror.effectiveNotch)
    }

    /**
     * TA1 (what tested): I3 over every (source, Penitent, enabled, notch in {1, 7, 10}): a mirror whose gate is set from the production
     *   predicate feeds, as its last value, exactly `effectiveNotch(enabled, notch, gateOpen(source, penitent))`, and the surface's
     *   gated flag (the predicate negated) is true exactly when the fed value is 0 for an enabled mirror.
     * TA2 (user-observable): the switch the listener sees withheld and the notch the Engine plays never disagree.
     * TA3 (semantics): I3 ("one predicate, every feed").
     */
    @Test
    fun `the surface flag and the fed notch derive from one predicate`() {
        for (source in com.voxmachinaaudio.player.engine.gain.NormalizationSource.entries) for (penitent in listOf(false, true))
            for (enabled in listOf(false, true)) for (n in listOf(1, 7, 10)) {
                val open = TemperedPreferenceStore.gateOpen(source, penitent)
                val out = mutableListOf<Int>()
                val m = TemperedSliderMirror { out += it }
                m.seed(enabled, n)
                m.commitGate(!open)
                m.commitGate(open)
                val label = "$source penitent=$penitent enabled=$enabled notch=$n"
                assertEquals(label, TemperedPreferenceStore.effectiveNotch(enabled, n, open), out.last())
                assertEquals(label, TemperedPreferenceStore.effectiveNotch(enabled, n, open), m.effectiveNotch)
                if (enabled) assertEquals(label, !open, out.last() == 0)
            }
    }
}
