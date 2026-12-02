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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Discerned Cadence — B4 (F1 gate) proof artifact for
 * [PacedStreamingSession.computeFeedbackDiscoveryPermitted].
 *
 * PacedStreamingSession is not instantiable in unit tests (requires Android +
 * USB), but this helper is extracted into the companion object as a pure
 * function specifically for this purpose (Scrutator SF-2) — call it directly
 * without construction, per the [ClockSelectorSessionPolicyTest] precedent.
 *
 * This function is the SOLE Kotlin boundary enforcing INV-4: a discovered
 * interpretation shift is never the sole rate witness for a session whose
 * clock readback is null. campaign doc §6d.
 */
class FeedbackDiscoveryPermittedTest {

    /**
     * TA1 (what tested): Calls `computeFeedbackDiscoveryPermitted(null, 44_100)`;
     *   asserts `false`.
     *
     * TA2 (user-observable): A UAC1 session, or a UAC2 session whose clock
     *   readback yielded no value, never attempts octave-shift discovery —
     *   its "FB Format" diagnostic and its Clock Proof label never rest a
     *   claim on a discovered-but-uncorroborated interpretation.
     *
     * TA3 (semantics): Campaign doc §2 B4 / §3 INV-4 — a discovered shift is
     *   never the sole rate witness for a readback-null session; the
     *   production-unreachable arm noted in §6d (a genuine readback
     *   mismatch already aborts session creation before the native open,
     *   `Uac2StreamConfigurator.kt:573-578`) — a null readback is the real
     *   UAC1/no-`clockReadbackSupport` case this guards.
     */
    @Test
    fun `null readback is never permitted`() {
        // No independent witness to cross-check a discovered shift against —
        // this is the production-unreachable arm noted in campaign doc §6d
        // (a genuine readback mismatch already aborts session creation before
        // the native open, Uac2StreamConfigurator.kt:573-578; a null readback
        // is the real UAC1/no-clockReadbackSupport case this guards).
        assertFalse(
            PacedStreamingSession.computeFeedbackDiscoveryPermitted(
                clockReadbackRateHz = null,
                requestedRateHz = 44_100,
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `computeFeedbackDiscoveryPermitted(48_000, 44_100)`
     *   (a mismatched non-null readback); asserts `false`.
     *
     * TA2 (user-observable): Defense-in-depth — even in the production-
     *   unreachable case where a mismatched readback somehow reached this
     *   helper, a session would still never attempt discovery on an
     *   already-contradicted clock claim.
     *
     * TA3 (semantics): Campaign doc §6d — production-unreachable arm (a
     *   genuine readback mismatch already aborts session creation upstream,
     *   `Uac2StreamConfigurator.kt:573-578`), asserted as a boundary, not a
     *   claim this path is exercised in production.
     */
    @Test
    fun `mismatched readback is never permitted`() {
        // Production-unreachable arm (campaign doc §6d): a genuine readback
        // mismatch already aborts session creation upstream
        // (Uac2StreamConfigurator.kt:573-578) before this helper would ever
        // see a non-null mismatched value. Asserted anyway as a defense-in-
        // depth boundary, not a claim this path is exercised in production.
        assertFalse(
            PacedStreamingSession.computeFeedbackDiscoveryPermitted(
                clockReadbackRateHz = 48_000,
                requestedRateHz = 44_100,
            ),
        )
    }

    /**
     * TA1 (what tested): Calls `computeFeedbackDiscoveryPermitted(44_100, 44_100)`
     *   (an equal, non-null readback); asserts `true`.
     *
     * TA2 (user-observable): A UAC2 session whose clock readback genuinely
     *   confirms the requested rate is the ONLY population that ever gets
     *   the units-lie cure (octave-shift discovery) — the independent
     *   witness this fold requires is actually present.
     *
     * TA3 (semantics): Campaign doc §2 B4 (F1 ON, Regent-ruled) / INV-4 —
     *   this function is the sole Kotlin boundary enforcing that a
     *   discovered shift is never the sole rate witness.
     */
    @Test
    fun `equal readback and requested rate is permitted`() {
        assertTrue(
            PacedStreamingSession.computeFeedbackDiscoveryPermitted(
                clockReadbackRateHz = 44_100,
                requestedRateHz = 44_100,
            ),
        )
    }
}
