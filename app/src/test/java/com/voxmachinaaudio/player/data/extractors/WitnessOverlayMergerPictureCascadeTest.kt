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

package com.voxmachinaaudio.player.data.extractors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Six Closures HC-6 — picture-overlay cascade tests for [WitnessOverlayMerger].
 *
 * The cascade rule under test:
 *   1. First untainted entry from [WitnessOverlayMerger.Inputs.pictureOverlays] wins.
 *   2. Else legacy `pictureWitness` (untainted preferred).
 *   3. Tainted-only candidates emit null APIC fields (legacy contract preserved).
 *
 * **Backward compatibility.** Extractors that have not adopted the multi-overlay
 * cascade continue to pass `pictureOverlays = emptyList()`; the legacy single-witness
 * field is the fallback and behaves identically to pre-HC-6.
 */
class WitnessOverlayMergerPictureCascadeTest {

    private fun fid() = FidelityWitness(sampleRate = 44_100, bitDepth = 16, durationMs = 60_000L)

    private fun mergeWith(
        pictureWitness: PictureWitness? = null,
        pictureOverlays: List<PictureWitness> = emptyList(),
    ) = WitnessOverlayMerger.merge(
        WitnessOverlayMerger.Inputs(
            stem = "t",
            mimeType = "audio/mpeg",
            fidelity = fid(),
            textOverlays = emptyList(),
            pictureWitness = pictureWitness,
            compressionType = null,
            cueSheetRaw = null,
            pictureOverlays = pictureOverlays,
        )
    )

    /**
     * G3-T1 — two overlays: tainted ID3v2 + clean APEv2 (in that order). Cascade
     * emits the APEv2 picture. Pre-fix the ID3v2 taint would have suppressed all
     * art.
     */
    @Test
    fun `G3-T1 firstUntaintedFromOverlayListWins`() {
        val id3 = PictureWitness(
            absoluteOffset = 100L,
            size = 4096,
            tagLevelUnsyncApplied = true,  // taints
        )
        val ape = PictureWitness(absoluteOffset = 999_000L, size = 8192)
        val out = mergeWith(pictureOverlays = listOf(id3, ape))
        assertEquals(999_000L, out.apicOffset)
        assertEquals(8192, out.apicSize)
    }

    /**
     * G3-T2 — both overlays tainted AND legacy `pictureWitness` tainted. Merger
     * emits null APIC, preserving the tainted-emit-null contract.
     */
    @Test
    fun `G3-T2 allTaintedFallsBackToLegacyField`() {
        val tainted1 = PictureWitness(absoluteOffset = 100L, size = 1, tagLevelUnsyncApplied = true)
        val tainted2 = PictureWitness(absoluteOffset = 200L, size = 2, perFrameUnsyncOnApic = true)
        val legacyTainted = PictureWitness(
            absoluteOffset = 300L, size = 3, mp4CovrCorruptTypeIndicator = true,
        )
        val out = mergeWith(
            pictureWitness = legacyTainted,
            pictureOverlays = listOf(tainted1, tainted2),
        )
        assertNull(out.apicOffset)
        assertNull(out.apicSize)
    }

    /**
     * G3-T3 — empty overlay list + non-null legacy `pictureWitness` (untainted).
     * Merger emits the legacy witness verbatim (backward-compat for extractors
     * that have not adopted the cascade).
     */
    @Test
    fun `G3-T3 emptyOverlayListUsesLegacyField`() {
        val legacy = PictureWitness(absoluteOffset = 555L, size = 2048)
        val out = mergeWith(pictureWitness = legacy)
        assertEquals(555L, out.apicOffset)
        assertEquals(2048, out.apicSize)
    }
}
