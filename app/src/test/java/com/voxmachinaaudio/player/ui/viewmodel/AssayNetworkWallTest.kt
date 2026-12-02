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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins for [assayEligibleForCharta] — the assay's deliberate network wall
 * (SNC Resurrection II, Gate 5).
 *
 * [PlaybackViewModel.triggerAssay] consults this predicate before any driver
 * construction: a network track (sentinel id 0L) never reaches
 * `AssayDecodeDriver` — the measurement would require decoding the entire file
 * over the connection, and the Charta states that one absence in a line
 * (`NETWORK_ASSAY_ABSENCE_LINE`) instead. Extracted pure per the house idiom
 * ([computeApplyEqInChain] precedent) — a full [PlaybackViewModel] cannot be
 * constructed on the JVM tier.
 */
class AssayNetworkWallTest {

    @Test
    fun `network sentinel id 0L never invokes the driver`() {
        assertFalse(assayEligibleForCharta(0L))
    }

    @Test
    fun `positive library ids are eligible`() {
        assertTrue(assayEligibleForCharta(1L))
        assertTrue(assayEligibleForCharta(Long.MAX_VALUE))
    }

    @Test
    fun `negative synthetic filesystem ids are eligible`() {
        // Filesystem-origin songs carry negative synthetic ids and ARE local
        // files the assay can decode — the wall is the 0L sentinel only.
        assertTrue(assayEligibleForCharta(-42L))
    }

    // ------------------------------------------------------------------------
    // chartaLibraryCarrierEligible — sibling wall for the library-carrier DAO
    // reads (chartaProvenance / versoCarrier). Gate 5 Veritas cure (Logis P1:
    // the inline 0L guards carried no coverage); same discriminator, its own
    // question — "does a library row exist to read?"
    // ------------------------------------------------------------------------

    @Test
    fun `library-carrier reads are walled for the network sentinel id 0L`() {
        assertFalse(chartaLibraryCarrierEligible(0L))
    }

    @Test
    fun `library-carrier reads proceed for positive and negative synthetic ids`() {
        assertTrue(chartaLibraryCarrierEligible(1L))
        assertTrue(chartaLibraryCarrierEligible(Long.MAX_VALUE))
        // Negative synthetic filesystem ids are real library rows.
        assertTrue(chartaLibraryCarrierEligible(-42L))
    }
}
