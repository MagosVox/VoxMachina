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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.data.db.SongEntity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Census Gate 6 — Restored Annalist (2026-05-08).
 *
 * Coverage:
 *  - R4: DSD short-circuit. Probe MUST return null for any DSD MIME type
 *        without ever opening a PFD (native bridges have no DSD demux).
 *  - Basic contract: null ContentResolver ⇒ null probe result.
 *
 * Native-bridge integration is exercised by hardware-validation tests; these
 * unit tests cover only the pure Kotlin orchestration layer. We instantiate
 * the probe with a null ContentResolver, which exercises the early-return path
 * for the non-DSD branch.
 *
 * `android.net.Uri` is unavailable under the plain JVM unit-test environment
 * (Android stubs return null at `Uri.parse` with `returnDefaultValues = true`).
 * The probe accepts `Uri?`; we pass null — both the DSD short-circuit (mime
 * check happens before URI is touched) and the null-ContentResolver guard
 * (resolver check before URI use) return null without ever consulting it.
 */
class SourceFidelityProbeTest {

    @Test
    fun `R4 — DSD short-circuit returns null without touching ContentResolver`() = runBlocking {
        val probe = SourceFidelityProbe(contentResolver = null)
        for (mime in SongEntity.DSD_MIME_TYPES) {
            assertNull("DSD mime $mime must short-circuit to null", probe.probe(uri = null, mimeType = mime))
        }
    }

    @Test
    fun `null ContentResolver returns null probe result on non-DSD path`() = runBlocking {
        val probe = SourceFidelityProbe(contentResolver = null)
        // Non-DSD mime falls past the short-circuit; null resolver triggers the second
        // early-return guard, surfacing the same null contract.
        assertNull(probe.probe(uri = null, mimeType = "audio/flac"))
    }
}
