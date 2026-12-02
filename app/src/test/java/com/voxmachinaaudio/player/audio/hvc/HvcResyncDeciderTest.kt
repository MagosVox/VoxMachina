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

package com.voxmachinaaudio.player.audio.hvc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Law XIV path-level proof for [HvcResyncDecider.shouldResync].
 *
 * Covers the I-SESSION-RESUME-RESYNC decision boundary: each guard condition that
 * prevents SET_CUR issuance is exercised in isolation, plus the happy-path that
 * permits issuance. Pure-JVM — no Android types required.
 *
 * Cases:
 * - capability null → false (no device attached / scan not complete)
 * - capability HVC_DEGENERATE → false (non-usable verdict)
 * - capability HVC_CAPABLE_MASTER + null fuId → false (legacy bare-name cache entry)
 * - capability HVC_CAPABLE_MASTER + non-null fuId + null acInterfaceNumber → false
 * - capability HVC_CAPABLE_MASTER + fuId=5 + acInterfaceNumber=2 → true
 */
class HvcResyncDeciderTest {

    /**
     * Null capability: no device attached or scan not complete.
     * shouldResync must return false.
     */
    @Test
    fun `capability null — shouldResync returns false`() {
        assertFalse(
            HvcResyncDecider.shouldResync(
                capability         = null,
                fuId               = 5,
                acInterfaceNumber  = 2,
            )
        )
    }

    /**
     * HVC_DEGENERATE capability: range validation failed at classification time.
     * shouldResync must return false — SET_CUR to a degenerate FU is forbidden (I-SAFE-ATTACH).
     */
    @Test
    fun `capability HVC_DEGENERATE — shouldResync returns false`() {
        assertFalse(
            HvcResyncDecider.shouldResync(
                capability         = HvcCapability.HVC_DEGENERATE,
                fuId               = 5,
                acInterfaceNumber  = 2,
            )
        )
    }

    /**
     * HVC_ABSENT capability: no usable FU found during classification.
     * shouldResync must return false.
     */
    @Test
    fun `capability HVC_ABSENT — shouldResync returns false`() {
        assertFalse(
            HvcResyncDecider.shouldResync(
                capability         = HvcCapability.HVC_ABSENT,
                fuId               = 5,
                acInterfaceNumber  = 2,
            )
        )
    }

    /**
     * Usable capability but null fuId: legacy bare-name cache entry written before the G2
     * schema extension, or a degenerate cache-hit decode. shouldResync must return false.
     */
    @Test
    fun `capability HVC_CAPABLE_MASTER with null fuId — shouldResync returns false`() {
        assertFalse(
            HvcResyncDecider.shouldResync(
                capability         = HvcCapability.HVC_CAPABLE_MASTER,
                fuId               = null,
                acInterfaceNumber  = 2,
            )
        )
    }

    /**
     * Usable capability and non-null fuId but null acInterfaceNumber: should not occur in
     * normal operation (descriptor parse always yields a non-negative AC interface number),
     * but the guard must hold regardless. shouldResync must return false.
     */
    @Test
    fun `capability HVC_CAPABLE_MASTER with null acInterfaceNumber — shouldResync returns false`() {
        assertFalse(
            HvcResyncDecider.shouldResync(
                capability         = HvcCapability.HVC_CAPABLE_MASTER,
                fuId               = 5,
                acInterfaceNumber  = null,
            )
        )
    }

    /**
     * Happy path: all guards satisfied — usable capability, non-null fuId, non-null
     * acInterfaceNumber. shouldResync must return true.
     */
    @Test
    fun `capability HVC_CAPABLE_MASTER fuId=5 acInterfaceNumber=2 — shouldResync returns true`() {
        assertTrue(
            HvcResyncDecider.shouldResync(
                capability         = HvcCapability.HVC_CAPABLE_MASTER,
                fuId               = 5,
                acInterfaceNumber  = 2,
            )
        )
    }

    /**
     * Per-channel capability happy path: HVC_CAPABLE_PER_CHANNEL is also usable.
     * shouldResync must return true.
     */
    @Test
    fun `capability HVC_CAPABLE_PER_CHANNEL fuId=3 acInterfaceNumber=1 — shouldResync returns true`() {
        assertTrue(
            HvcResyncDecider.shouldResync(
                capability         = HvcCapability.HVC_CAPABLE_PER_CHANNEL,
                fuId               = 3,
                acInterfaceNumber  = 1,
            )
        )
    }
}
