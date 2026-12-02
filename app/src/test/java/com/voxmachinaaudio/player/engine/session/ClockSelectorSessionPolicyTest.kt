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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.device.SetCurBehavior
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * REQUIRED-abort proof artifact for selector failure policy in [PacedStreamingSession].
 *
 * Verifies [PacedStreamingSession.shouldAbortOnSelectorFailure] without needing a
 * live USB connection. Tests the decision surface only — applyPath() dispatch
 * details are covered by [com.voxmachinaaudio.player.audio.ClockSelectorHelperTest].
 *
 * Policy contract (matches existing REQUIRED gate for issueSetCurSampleRate):
 *   REQUIRED → abort (selector failure leaves sample-rate SET_CUR targeting the wrong source)
 *   OPTIONAL → continue (device likely defaults to USB clock; best-effort is safe)
 *   SKIP     → never reaches shouldAbortOnSelectorFailure (guarded upstream)
 */
class ClockSelectorSessionPolicyTest {

    // PacedStreamingSession is not instantiable in unit tests (requires Android + USB),
    // but shouldAbortOnSelectorFailure is extracted into the companion object as a pure
    // function specifically for this purpose — call it directly without construction.

    @Test
    fun applyPathFails_REQUIRED_shouldAbort() {
        // When applyPath() returns false and setCurBehavior == REQUIRED,
        // shouldAbortOnSelectorFailure must return true.
        assertTrue(PacedStreamingSession.shouldAbortOnSelectorFailure(SetCurBehavior.REQUIRED))
    }

    @Test
    fun applyPathFails_OPTIONAL_shouldNotAbort() {
        // When applyPath() returns false and setCurBehavior == OPTIONAL,
        // shouldAbortOnSelectorFailure must return false.
        assertFalse(PacedStreamingSession.shouldAbortOnSelectorFailure(SetCurBehavior.OPTIONAL))
    }

    @Test
    fun applyPathSucceeds_REQUIRED_noAbortDecisionNeeded() {
        // When applyPath() returns true, the abort branch is not taken regardless.
        // We verify that REQUIRED only triggers on failure (false result from applyPath),
        // not on success — the guard is `!selectorOk && shouldAbortOnSelectorFailure(...)`.
        // shouldAbortOnSelectorFailure itself returns true for REQUIRED, but the outer
        // `!selectorOk` condition prevents the throw when applyPath succeeds.
        // This test documents the policy: REQUIRED means "abort on failure", not "always abort".
        assertTrue(PacedStreamingSession.shouldAbortOnSelectorFailure(SetCurBehavior.REQUIRED))
        // Caller is responsible for the `!selectorOk &&` guard — tested at integration level.
    }

    @Test
    fun applyPathFails_SKIP_notReached() {
        // SKIP devices never reach shouldAbortOnSelectorFailure because the
        // `profile.selectorControls.isNotEmpty()` block is only entered inside
        // the REQUIRED/OPTIONAL branch of the outer `when (setCurBehavior)`.
        // This test documents that expectation. SKIP is never passed to this function
        // in production; if it were, it should return false (non-aborting).
        assertFalse(PacedStreamingSession.shouldAbortOnSelectorFailure(SetCurBehavior.SKIP))
    }
}
