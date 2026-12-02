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

package com.voxmachinaaudio.player.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 fold 1 (V2): the pure decisions behind the ViewModel's creed-notice mirror
 * ([mirrorAfterAcknowledge], [mirrorOnStoreEmit]), which `PlaybackViewModel` calls. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class CreedNoticeMirrorTest {

    private val legacy = CreedConsumedCause.NO_NATIVE_DSD
    private val pins = CreedConsumedCause.PINS_RETIRED

    /**
     * TA1 (what tested): `mirrorAfterAcknowledge` on a mirror whose head is PINS_RETIRED, acknowledging PINS_RETIRED, then
     *   a shown cause that is NOT the head (the race: a legacy cause rose during the dismissal).
     *   Requires head cleared and the cause masked in the first case, the mirror unchanged in the second.
     * TA2 (user-observable): Dismissing the pins notice removes it at once and it does not reappear on a stale echo of the
     *   store; a different cause that surfaced meanwhile is not swallowed.
     * TA3 (semantics): Chosen Measure I-7 / CI-7 (acknowledge only what was shown; a cause is never lost).
     */
    @Test
    fun `acknowledging the head clears the mirror and a non head cause leaves it`() {
        val after = mirrorAfterAcknowledge(CreedNoticeMirror(pins, null), pins)
        assertNull(after.head)
        assertEquals(pins, after.acknowledged)
        val raced = CreedNoticeMirror(legacy, null)
        assertEquals(raced, mirrorAfterAcknowledge(raced, pins))
    }

    /**
     * TA1 (what tested): Walks the store-emit sequences: (a) legacy shown and acknowledged, the store then re-emits the
     *   remaining head PINS_RETIRED; (b) PINS_RETIRED acknowledged, the store echoes PINS_RETIRED again (stale), then
     *   reports none, then PINS_RETIRED once more (a genuine new raise).
     *   Requires (a) the mirror opens PINS_RETIRED; (b) the stale echo stays masked (head null), and after the store
     *   reports none the mask lapses so the new raise shows.
     * TA2 (user-observable): After the legacy toast the listener still gets the pins dialog; after dismissing the pins
     *   dialog it does not pop up again from a stale store echo, yet a later genuine notice is shown.
     * TA3 (semantics): Chosen Measure CI-7 (the notice is as durable as the rewrite; shown once per raise).
     */
    @Test
    fun `a legacy ack opens the pins notice and a stale echo after dismissal stays masked`() {
        val afterLegacy = mirrorAfterAcknowledge(CreedNoticeMirror(legacy, null), legacy)
        assertNull(afterLegacy.head)
        val opened = mirrorOnStoreEmit(afterLegacy, pins)
        assertEquals(pins, opened.head)

        val dismissed = mirrorAfterAcknowledge(CreedNoticeMirror(pins, null), pins)
        val echo = mirrorOnStoreEmit(dismissed, pins)
        assertNull("stale echo masked", echo.head)
        val cleared = mirrorOnStoreEmit(echo, null)
        assertNull(cleared.head)
        assertNull(cleared.acknowledged)
        assertEquals("a genuine new raise shows", pins, mirrorOnStoreEmit(cleared, pins).head)
    }
}
