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

import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.persistence.AnnexPinRetirementSweep
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G2 fold 1 (V1, V3 tags): when the pins notice shows, and that the dialog parses the records
 * the sweep writes. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class PinsRetiredNoticeShownTest {

    /**
     * TA1 (what tested): `pinsRetiredNoticeShown` for head PINS_RETIRED, null, and every other cause.
     * TA2 (user-observable): The pins dialog appears only when it is the notice due; while a legacy cause is first, the
     *   toast shows it and the dialog stays away, so the two never compete for one cause.
     * TA3 (semantics): Chosen Measure I-7 / CI-7 (legacy causes sort first; the dialog hosts PINS_RETIRED alone).
     */
    @Test
    fun `the dialog shows only when pins retired is the head`() {
        assertTrue(pinsRetiredNoticeShown(CreedConsumedCause.PINS_RETIRED))
        assertFalse(pinsRetiredNoticeShown(null))
        for (cause in CreedConsumedCause.values()) {
            if (cause != CreedConsumedCause.PINS_RETIRED) assertFalse("$cause", pinsRetiredNoticeShown(cause))
        }
    }

    /**
     * TA1 (what tested): Builds records in the sweep's own shape ("tag:key suffix:value") from
     *   `AnnexPinRetirementSweep.BELLOWS_RECORD_TAG` / `GAUGE_RECORD_TAG` and feeds them to `pinsRetiredNoticeBody`;
     *   requires the rate (96 kHz) and depth (24-bit) to appear, i.e. the dialog's parser reads the sweep's tags; an
     *   unknown tag prints no values.
     * TA2 (user-observable): The values a listener had fixed are the values the notice names; a tag drift between the
     *   sweep and the dialog would silently print a values-less notice.
     * TA3 (semantics): Chosen Measure I-7 (the notice names exactly the stored pins); one pair of tag constants, no
     *   second literal (Reductor P2-4).
     */
    @Test
    fun `the body parses records written with the sweep tags`() {
        val body = pinsRetiredNoticeBody(
            setOf(
                "${AnnexPinRetirementSweep.BELLOWS_RECORD_TAG}:1234:5678:96000",
                "${AnnexPinRetirementSweep.GAUGE_RECORD_TAG}:1234:5678:24",
            ),
        )
        assertTrue(body, body.contains("96 kHz") && body.contains("24-bit"))
        assertFalse(pinsRetiredNoticeBody(setOf("other:1:2:3")).contains("("))
    }
}
