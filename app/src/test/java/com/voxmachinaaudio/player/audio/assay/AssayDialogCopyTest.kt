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

package com.voxmachinaaudio.player.audio.assay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Charta Unbound — Gate 3.
 *
 * **PI2 (grep-verifiable forbidden-substring sweep).** No copy emitted by
 * [AssayDialogCopy] — or any row value from [AssayRowFormat] — may ever
 * contain "fake" / "genuine" (except as the honest adverb naming the
 * counterexample master, never a verdict about the current file) / "lossy" /
 * "transcode". This test exercises the actual runtime output of every
 * public copy function across a representative input matrix (not just the
 * source file's string literals — a source-grep is necessarily static and
 * would miss a runtime-assembled leak) and asserts the forbidden substrings
 * are absent from every emitted string.
 *
 * **PI5 spot-checks.** The bandwidth/effective-bit-depth hedges pair the
 * upsampling/padding possibility with the genuine-master counterexample, and
 * the −130 dBFS floor validation caveat is present.
 *
 * **Vocabulary-leak sweep (Veritas P1, Linguistica).** "witnessed" is
 * internal-doctrine register (Tier-1 EI2/EI3 language) — user-facing copy
 * uses plain measurement register ("detected" / "found") instead. Folded
 * into the same forbidden-substring sweep as the PI2 doctrinal words.
 */
class AssayDialogCopyTest {

    private val forbidden = listOf("fake", "lossy", "transcode", "witnessed")

    private fun assertGrepClean(label: String, text: String) {
        val lower = text.lowercase()
        forbidden.forEach { word ->
            assertFalse(
                "$label emitted the forbidden substring \"$word\": $text",
                lower.contains(word),
            )
        }
    }

    @Test
    fun `every dialog copy function is grep-clean across a representative input matrix`() {
        val bitDepthInputs = listOf(
            AssayDialogCopy.effectiveBitDepth(strictBits = 16, floorBits = 16, declaredBits = 16),
            AssayDialogCopy.effectiveBitDepth(strictBits = 24, floorBits = 16, declaredBits = 24),
            AssayDialogCopy.effectiveBitDepth(strictBits = null, floorBits = null, declaredBits = null),
        )
        val bandwidthInputs = listOf(
            AssayDialogCopy.effectiveBandwidth(edgeHz = 22_050.0, floorDbfs = -130.0),
            AssayDialogCopy.effectiveBandwidth(edgeHz = 16_000.0, floorDbfs = -130.0),
            AssayDialogCopy.effectiveBandwidth(edgeHz = null, floorDbfs = null),
        )
        val spectralEdgeInputs = listOf(
            AssayDialogCopy.spectralEdge(edgeHz = 20_000.0),
            AssayDialogCopy.spectralEdge(edgeHz = null),
        )
        val allCopy = bitDepthInputs + bandwidthInputs + spectralEdgeInputs + listOf(
            AssayDialogCopy.noiseFloor(),
            AssayDialogCopy.peak(),
            AssayDialogCopy.rms(),
            AssayDialogCopy.crestFactor(),
            AssayDialogCopy.integratedLoudness(),
            AssayDialogCopy.loudnessRange(),
            AssayDialogCopy.truePeak(),
            AssayDialogCopy.dcOffset(),
            AssayDialogCopy.monoInStereo(),
            AssayDialogCopy.phase(),
            AssayDialogCopy.correlation(),
            AssayDialogCopy.clipping(),
            AssayDialogCopy.silencePadding(),
        )

        assertTrue("expected at least the ~15 authored dialogs in the matrix", allCopy.size >= 15)
        allCopy.forEachIndexed { index, text -> assertGrepClean("dialog[$index]", text) }
    }

    @Test
    fun `row values across a representative AssayResult matrix are grep-clean`() {
        val results = listOf(
            AssayResult(sealed = true, isDsd = false, effectiveBitDepthFloor = 16, spectralEdgeHz = 16_000.0),
            AssayResult(sealed = true, isDsd = true, dsdFormatLabel = "DSD64 / 2.8224 MHz / 1-bit"),
            AssayResult(sealed = true, isDsd = false, clippedSampleCount = 5L, monoInStereo = true, outOfPhase = true),
        )
        results.forEach { result ->
            val rowValues = listOfNotNull(
                AssayRowFormat.effectiveBitDepthRowValue(result),
                AssayRowFormat.effectiveBandwidthRowValue(result),
                AssayRowFormat.spectralEdgeRowValue(result),
                AssayRowFormat.noiseFloorRowValue(result),
                AssayRowFormat.peakRowValue(result),
                AssayRowFormat.rmsRowValue(result),
                AssayRowFormat.crestFactorRowValue(result),
                AssayRowFormat.integratedLoudnessRowValue(result),
                AssayRowFormat.loudnessRangeRowValue(result),
                AssayRowFormat.truePeakRowValue(result),
                AssayRowFormat.dcOffsetRowValue(result),
                AssayRowFormat.monoInStereoRowValue(result),
                AssayRowFormat.phaseRowValue(result),
                AssayRowFormat.correlationRowValue(result),
                AssayRowFormat.clippingRowValue(result),
                AssayRowFormat.silencePaddingRowValue(result, 44_100),
            )
            rowValues.forEachIndexed { i, value -> assertGrepClean("row[$i]", value) }
        }
    }

    @Test
    fun `bandwidth hedge pairs the upsampling possibility with the genuine-master counterexample`() {
        val copy = AssayDialogCopy.effectiveBandwidth(edgeHz = 16_000.0, floorDbfs = -130.0)
        // Possibility-hedge markers — the copy must frame upsampling as a
        // possibility, never a verdict. "can mean" is the Engine-voice marker
        // after the Linguistica re-voicing (Regent 2026-07-03); the earlier
        // draft used "may indicate". Either satisfies the PI5 hedge intent.
        assertTrue(
            "expected an upsampling hedge",
            copy.contains("may indicate", ignoreCase = true) ||
                copy.contains("can mean", ignoreCase = true) ||
                copy.contains("possibility", ignoreCase = true) ||
                copy.contains("possible", ignoreCase = true),
        )
        assertTrue("expected the band-limited-master counterexample", copy.contains("genuine masters", ignoreCase = true))
        assertTrue("expected the floor value stated (EI6)", copy.contains("-130") || copy.contains("dBFS"))
        assertTrue("expected the not-yet-field-validated caveat (EI6 open item)", copy.contains("not yet", ignoreCase = true) || copy.contains("has not", ignoreCase = true))
    }

    @Test
    fun `effective bit depth hedge names padding as one of two possibilities, never a verdict`() {
        val copy = AssayDialogCopy.effectiveBitDepth(strictBits = 24, floorBits = 16, declaredBits = 24)
        assertTrue(copy.contains("padded", ignoreCase = true))
        assertTrue("expected the quiet-recording counterexample", copy.contains("quiet", ignoreCase = true) || copy.contains("dynamic range", ignoreCase = true))
    }

    @Test
    fun `Veritas P0 - effective bit depth hedge fires UNCONDITIONALLY with declaredBits null`() {
        // The exact case that was dead code before the fix: the sole Gate-3
        // call site passes declaredBits = null, so the hedge must not depend
        // on a non-null declaredBits to fire. A quiet, genuine 24-bit master
        // (strictBits=24, floorBits=16, declaredBits=null) must still read
        // the padding/quiet-master hedge, not a bare unhedged "16-bit".
        val copy = AssayDialogCopy.effectiveBitDepth(strictBits = 24, floorBits = 16, declaredBits = null)
        assertTrue("expected the padding possibility even with declaredBits=null", copy.contains("padded", ignoreCase = true))
        assertTrue(
            "expected the quiet-master counterexample even with declaredBits=null",
            copy.contains("quiet", ignoreCase = true) || copy.contains("dynamic range", ignoreCase = true),
        )
        assertTrue(
            "expected the measurement-cannot-separate-the-two non-verdict close",
            copy.contains("cannot separate the two", ignoreCase = true),
        )
    }

    @Test
    fun `effective bit depth hedge is absent when strict and floor bits agree (no gap)`() {
        val copy = AssayDialogCopy.effectiveBitDepth(strictBits = 16, floorBits = 16, declaredBits = null)
        assertFalse("no gap means no padding hedge is warranted", copy.contains("padded", ignoreCase = true))
    }

    @Test
    fun `declared-value sentence is additive to the hedge, not its sole carrier`() {
        val withDeclared = AssayDialogCopy.effectiveBitDepth(strictBits = 24, floorBits = 16, declaredBits = 24)
        val withoutDeclared = AssayDialogCopy.effectiveBitDepth(strictBits = 24, floorBits = 16, declaredBits = null)
        assertTrue(withDeclared.contains("padded", ignoreCase = true))
        assertTrue(withoutDeclared.contains("padded", ignoreCase = true))
        assertTrue("declared context is additive only", withDeclared.contains("declares itself as 24-bit"))
        assertFalse("no declared sentence when declaredBits is null", withoutDeclared.contains("declares itself"))
    }

    @Test
    fun `spectral edge copy never claims a distinct sharpness figure`() {
        val copy = AssayDialogCopy.spectralEdge(edgeHz = 20_000.0)
        assertTrue(copy.contains("no separate sharpness figure", ignoreCase = true))
    }

    @Test
    fun `spectral edge copy discloses left-channel-only measurement`() {
        val copy = AssayDialogCopy.spectralEdge(edgeHz = 20_000.0)
        assertTrue(copy.contains("left channel", ignoreCase = true))
    }

    @Test
    fun `no emitted copy string assembles the word GENUINE except as the master counterexample`() {
        // Belt-and-suspenders static check alongside the runtime sweep above,
        // scoped to actual runtime output (not KDoc prose, which legitimately
        // discusses the forbidden words as doctrine) — every AssayDialogCopy
        // function's live return value is checked here for "genuine" used
        // any way other than the fixed "genuine master(s)" counterexample
        // phrase.
        val liveCopy = listOf(
            AssayDialogCopy.effectiveBitDepth(24, 16, 24),
            AssayDialogCopy.effectiveBandwidth(16_000.0, -130.0),
            AssayDialogCopy.spectralEdge(20_000.0),
            AssayDialogCopy.noiseFloor(),
            AssayDialogCopy.peak(),
            AssayDialogCopy.rms(),
            AssayDialogCopy.crestFactor(),
            AssayDialogCopy.integratedLoudness(),
            AssayDialogCopy.loudnessRange(),
            AssayDialogCopy.truePeak(),
            AssayDialogCopy.dcOffset(),
            AssayDialogCopy.monoInStereo(),
            AssayDialogCopy.phase(),
            AssayDialogCopy.correlation(),
            AssayDialogCopy.clipping(),
            AssayDialogCopy.silencePadding(),
        )
        liveCopy.forEach { text ->
            val occurrences = Regex("genuine", RegexOption.IGNORE_CASE).findAll(text)
            occurrences.forEach { match ->
                val windowEnd = (match.range.last + 1 + 20).coerceAtMost(text.length)
                val window = text.substring(match.range.first, windowEnd)
                assertTrue(
                    "\"genuine\" must only appear as \"genuine master(s)\" — found: $window",
                    Regex("genuine\\s+(band-limited\\s+)?masters?", RegexOption.IGNORE_CASE).containsMatchIn(window),
                )
            }
        }
    }
}
