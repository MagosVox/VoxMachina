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

package com.voxmachinaaudio.player.ui.dialogs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 (U6, pure half): the pins-retired notice's title and body, from the stored pin
 * records. The host's show conditions and acknowledge-only-on-dismiss live in the composable `PinsRetiredNoticeHost`
 * and the ViewModel mirror; the repo has no JVM Compose harness (`createComposeRule` is instrumented-only), so those
 * are DECLARED unreached here, not tested. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class PinsRetiredNoticeBodyTest {

    /**
     * TA1 (what tested): `pinsRetiredNoticeBody` for {bellows rate}, {gauge depth}, {both axes, several rates} and {no
     *   parsable record}; asserts the number-neutral sentence (one wording for every axis mix), that exactly the stored values are listed (as the Annex formats them)
     *   and no other axis, the closing pointer to the Wide policy, and the title constant.
     * TA2 (user-observable): A listener who had fixed 96 kHz in the Annex is told that rate (and only that axis) no longer
     *   applies and where to set one output format now; one with nothing parsable is told without a made-up value.
     * TA3 (semantics): Chosen Measure I-4 / I-7 / CI-7 (the notice names exactly the stored pins); never claim what was not
     *   stored.
     */
    @Test
    fun `the body names exactly the stored pins and where output is set now`() {
        assertEquals("Annex settings retired", PINS_RETIRED_NOTICE_TITLE)
        val rate = pinsRetiredNoticeBody(setOf("bellows:1:2:96000"))
        assertTrue(rate, rate.startsWith("The output format settings you had fixed in the Artificer's Annex (96 kHz) no longer apply."))
        assertFalse(rate, rate.contains("(96 kHz, "))
        val depth = pinsRetiredNoticeBody(setOf("gauge:1:2:24"))
        assertTrue(depth, depth.contains("The output format settings you had fixed") && depth.contains("(24-bit)"))
        assertFalse(depth, depth.contains("kHz"))
        val both = pinsRetiredNoticeBody(setOf("bellows:1:2:44100", "bellows:3:4:96000", "gauge:1:2:16"))
        assertTrue(both, both.contains("44.1 kHz") && both.contains("96 kHz") && both.contains("16-bit"))
        val none = pinsRetiredNoticeBody(setOf("junk", "bellows:1:2:notanumber"))
        assertTrue(none, none.contains("The output format settings you had fixed in the Artificer's Annex no longer apply.") && !none.contains("("))
        for (body in listOf(rate, depth, both, none)) {
            assertTrue(body, body.endsWith("select the Wide policy and set its output beneath it."))
        }
    }
}
