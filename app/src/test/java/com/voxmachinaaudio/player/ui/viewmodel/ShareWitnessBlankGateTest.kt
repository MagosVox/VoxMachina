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

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch

/**
 * Rite of the Shared Witness, G1: the blank gate. Lock section 3 G1.2 ("Share is greyed in place while the screen's card
 * cannot be shown whole ... re-checked from live view-model state at the tap itself, never trusted from the composed enabled
 * flag") and Proof "the blank gate: Share greyed while `source` is null (cold-start and T14 clears), while `device` is null,
 * and with no Heretical session; enabled otherwise; a tap in the frame after a clear is refused by the tap-time re-check".
 *
 * Two layers: the pure predicate ([seamShareEnabled], a literal truth table written from the lock), and the tap-time
 * re-check through the real VM: [ShareRig.tapShare] calls `startShareWitness()` directly (there is no `canShareNow`) after the
 * live state is cleared, and the test asserts the tap's OUTCOME and that the composed flag `shareAvailable` is greyed.
 * Production names are behind the adapter (ShareWitnessSeams.kt: S3, S4, S12, S14).
 *
 * NAMED MUTANTS: G1 the predicate ignores `device`; G2 the predicate ignores `source` (the T14 source-only clear);
 * G3 Heretical treats the private sentinel snapshot as a session; G4 the tap trusts the composed flag and does not
 * re-read live state (the `shareCardWhole` re-check inside `startShareWitness` deleted).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [33])
class ShareWitnessBlankGateTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        resetShareOwnerForTest()
    }

    /** Amendment B.7: every fake's latch opened, the owner reset (the craft is process-wide), then Main restored. */
    @After
    fun tearDown() {
        releaseShareLatches()
        resetShareOwnerForTest()
        quiesceShareRigs()
        Dispatchers.resetMain()
    }

    /**
     * TA1: evaluates the Share enable predicate over every combination of (USB source present, DAC present) and the two
     *   Heretical states; asserts it is true only when the screen's card can be shown whole.
     * TA2: Share is greyed, not struck on a blank card, exactly while the Pipeline Card on screen is blank (before a
     *   session fills `source`, after a source-only clear between tracks, after the DAC detaches, and before any
     *   Heretical session).
     * TA3: lock G1.2 (the three blank conditions); I3 (no card is struck while the screen's card is blank); "gated = greyed
     *   in place, never hidden". BITE: G1 (device ignored) fails the `(true, false)` row; G2 (source ignored) fails
     *   `(false, true)`; G3 fails the Heretical no-session row.
     */
    @Test
    fun theEnablePredicateIsTrueOnlyWhenTheScreensCardIsWhole() {
        assertTrue(seamShareEnabled(heretical = false, hasSource = true, hasDevice = true, hereticalHasSession = false))
        assertFalse("cold-start and T14 source clear", seamShareEnabled(false, hasSource = false, hasDevice = true, hereticalHasSession = false))
        assertFalse("detached DAC: the screen dismisses its card", seamShareEnabled(false, hasSource = true, hasDevice = false, hereticalHasSession = false))
        assertFalse(seamShareEnabled(false, hasSource = false, hasDevice = false, hereticalHasSession = false))
        // Heretical: only the session marker matters; the USB inputs are not read.
        assertTrue(seamShareEnabled(heretical = true, hasSource = false, hasDevice = false, hereticalHasSession = true))
        assertFalse("no session installed (the sentinel snapshot)", seamShareEnabled(true, hasSource = true, hasDevice = true, hereticalHasSession = false))
    }

    /**
     * TA1: the screen's card is whole (Share enabled), then `source` is cleared in the live state with NO recomposition; a
     *   Share tap is refused: no craft starts, no decode runs, no toast fires, the state stays IDLE. Repeated for a cleared
     *   `device` and for a Heretical session that is absent.
     * TA2: a tap landing in the frame after the card blanks does nothing and says nothing; it never produces a card
     *   missing its SOURCE to DECODE stage.
     * TA3: lock G1.2 ("re-checked from live view-model state at the tap itself, never trusted from the composed enabled
     *   flag"); I3. BITE: G4 (the tap trusts a cached enabled flag) starts a craft and fails every assertion.
     */
    @Test
    fun aTapInTheFrameAfterAClearIsRefusedByTheTapTimeRecheck() {
        data class Clear(val label: String, val heretical: Boolean, val usb: Boolean, val dev: Boolean, val session: Boolean)
        listOf(
            Clear("source cleared (cold start, T14)", heretical = false, usb = false, dev = true, session = false),
            Clear("device cleared (DAC detached)", heretical = false, usb = true, dev = false, session = false),
            Clear("no Heretical session", heretical = true, usb = true, dev = true, session = false),
        ).forEach { c ->
            val rig = ShareRig()
            rig.seat(seamSong(1L))
            rig.setScreenCardState(heretical = c.heretical, usbSourcePresent = true, devicePresent = true, hereticalHasSession = true)
            assertTrue("${c.label}: precondition, enabled", rig.awaitAvailable(true))
            val ledger = DecodeLedger()

            rig.setScreenCardState(heretical = c.heretical, usbSourcePresent = c.usb, devicePresent = c.dev, hereticalHasSession = c.session)
            val started = rig.tapShare(holdingDriver(ledger, CountDownLatch(1), openLatch(), RESULT_A))

            assertFalse("${c.label}: refused (the tap itself re-checks the live state)", started)
            assertTrue("${c.label}: the composed flag is greyed", rig.awaitAvailable(false))
            assertEquals("${c.label}: no decode", 0, ledger.calls.get())
            assertEquals("${c.label}: no toast", emptyList<SeamToast>(), rig.toasts())
            assertEquals("${c.label}: idle", SeamCraftState.IDLE, rig.craftState())
        }
    }

    /**
     * TA1: with the screen's card whole, Share is enabled and a tap starts a craft (the positive control that gives the
     *   refusals above their meaning); after a clear and a refill the same rig enables again.
     * TA2: the greyed button comes back when the card is whole again.
     * TA3: lock G1.2 ("enabled otherwise"). BITE: a gate that latches off after one clear fails the re-enable assertion;
     *   a gate stuck off fails the tap assertion (a vacuity guard on the refusal test).
     */
    @Test
    fun aWholeCardEnablesAndStartsACraft_andReEnablesAfterARefill() {
        val rig = ShareRig()
        rig.seat(seamSong(1L))
        rig.setScreenCardState(heretical = false, usbSourcePresent = false, devicePresent = true, hereticalHasSession = false)
        assertTrue(rig.awaitAvailable(false))

        rig.setScreenCardState(heretical = false, usbSourcePresent = true, devicePresent = true, hereticalHasSession = false)

        assertTrue(rig.awaitAvailable(true))
        assertTrue(rig.tapShare(holdingDriver(DecodeLedger(), CountDownLatch(1), openLatch(), RESULT_A)))
    }
}
