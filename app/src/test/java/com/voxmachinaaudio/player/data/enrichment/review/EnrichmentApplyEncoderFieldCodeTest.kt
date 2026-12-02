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

package com.voxmachinaaudio.player.data.enrichment.review

import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes
import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * Pure-Kotlin pin on [EnrichmentApplyEncoder.Real.encode]'s own `fieldCodes`
 * construction — Rite of the Fuller Witness, Gate 3 (§6 G3, FW-INV-4).
 * `memory/proposed/campaign_rite_of_the_fuller_witness.md`.
 *
 * [EnrichmentApplyEncoder.Real.encode] itself is a `suspend` JNI caller
 * (`TaglibNativeBridge.synthesizeDonorBlob`) and cannot be exercised without
 * the native lib loaded — this test instead pins the EXACT `values.entries ->
 * fieldCodes` mapping that encoder builds
 * (`fieldCodes = IntArray(entries.size) { FieldRevertCodes.codeOf(entries[it].key) }`,
 * the "ONE-source builder" the encoder's own KDoc names), so a drift in
 * [FieldRevertCodes.codeOf] for ISRC/COMPOSER would be caught here even
 * though the native round-trip itself is the parallel C++ Fabricator's own
 * gtest coverage.
 */
class EnrichmentApplyEncoderFieldCodeTest {

    /** Mirrors [EnrichmentApplyEncoder.Real.encode]'s own
     *  `entries.toList()` + `IntArray(entries.size) { FieldRevertCodes.codeOf(...) }`
     *  construction verbatim, without touching the native call. */
    private fun fieldCodesFor(values: Map<EnrichmentField, String>): IntArray {
        val entries = values.entries.toList()
        return IntArray(entries.size) { FieldRevertCodes.codeOf(entries[it].key) }
    }

    @Test
    fun `ISRC-only values map produces fieldCode 12`() {
        val codes = fieldCodesFor(mapOf(EnrichmentField.ISRC to "USRC17607839"))
        assertArrayEquals(intArrayOf(12), codes)
    }

    @Test
    fun `COMPOSER-only values map produces fieldCode 13`() {
        val codes = fieldCodesFor(mapOf(EnrichmentField.COMPOSER to "Kevin Shields"))
        assertArrayEquals(intArrayOf(13), codes)
    }

    @Test
    fun `ISRC and COMPOSER together produce both agreed fieldCodes, order-preserved`() {
        val values = linkedMapOf(
            EnrichmentField.ISRC to "USRC17607839",
            EnrichmentField.COMPOSER to "Kevin Shields",
        )
        val codes = fieldCodesFor(values)
        assertArrayEquals(intArrayOf(12, 13), codes)
    }

    @Test
    fun `GENRE alongside ISRC and COMPOSER maps to its own pre-existing code 10`() {
        val values = linkedMapOf(
            EnrichmentField.GENRE to "Shoegaze",
            EnrichmentField.ISRC to "USRC17607839",
            EnrichmentField.COMPOSER to "Kevin Shields",
        )
        val codes = fieldCodesFor(values)
        assertArrayEquals(intArrayOf(10, 12, 13), codes)
    }
}
