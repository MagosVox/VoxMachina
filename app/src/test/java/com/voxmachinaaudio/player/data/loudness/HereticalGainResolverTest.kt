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

package com.voxmachinaaudio.player.data.loudness

import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decision-table tests for [HereticalGainResolver] — Rite of the Unbidden Level,
 * Remediation Wave 1 [P0] cure (CLAVE VERDICTS (4), Warmaster-ruled BUILD).
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §7/§8/§13 G4 carried.
 *
 * Plain JVM, no Android/Room dependency — [HereticalGainResolver.resolve] is a
 * side-effect-free function of its inputs, exactly mirroring
 * [GainSourceCascadeTest]'s own "no Room, no coroutines" posture.
 *
 * The cure this closes: `PlaybackService`'s heretical `computeRg` seam was
 * selector-blind (applied ReplayGain regardless of the live NormalizationSource).
 * These tests pin the source-aware dispatch (LOUDNESS applies measured value;
 * REPLAYGAIN unchanged; NONE unity) through the REAL `computeRg` seam SHAPE —
 * the same five-float-plus-mode-plus-cache-parameter signature
 * `PlaybackService.computeHereticalGain` calls this object with.
 */
class HereticalGainResolverTest {

    // NaN = absent tag (mirrors ReplayGainTagParser.fromNativeFloats' own convention).
    private val noTags = Float.NaN

    // =========================================================================
    // NONE — unity regardless of any other input
    // =========================================================================

    @Test
    fun `NONE resolves to unity, inactive, no label — even with tags and a measurement present`() {
        val result = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.NONE,
            trackGainDb = 5.0f,
            trackPeak = 0.9f,
            albumGainDb = noTags,
            albumPeak = noTags,
            isOpus = false,
            rgEnabled = true,
            rgMode = ReplayGainMode.TRACK,
            measuredLufs = -23.0,
            measuredTruePeakDbtp = -10.0,
        )
        assertEquals(1.0f, result.linear, 0.0001f)
        assertFalse(result.active)
        assertNull(result.modeLabel)
    }

    // =========================================================================
    // REPLAYGAIN — byte-for-byte the prior (pre-cure) behavior
    // =========================================================================

    @Test
    fun `REPLAYGAIN applies the tag-derived scalar exactly as before, ignoring any cached measurement`() {
        // A measurement IS cached (as if a stray/leftover LOUDNESS resolve landed) —
        // REPLAYGAIN must never consult it (INV-3: at most one source fires).
        val result = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.REPLAYGAIN,
            trackGainDb = -4.0f,
            trackPeak = 0.9f,
            albumGainDb = noTags,
            albumPeak = noTags,
            isOpus = false,
            rgEnabled = true,
            rgMode = ReplayGainMode.TRACK,
            measuredLufs = -30.0, // would call for a large boost if (wrongly) consulted
            measuredTruePeakDbtp = -1.0,
        )
        assertTrue(result.active)
        assertEquals("Track", result.modeLabel)
        // Ground truth via the same ReplayGainScalar.compute call the pre-cure
        // lambda made directly — proves this arm is byte-for-byte unchanged,
        // without this test re-deriving ReplayGainScalar's own dB-offset/
        // peak-clamp arithmetic independently (that arithmetic is
        // ReplayGainScalarTest's job, not this decision-table's).
        val tags = com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTagParser.fromNativeFloats(
            trackGain = -4.0f, albumGain = noTags, trackPeak = 0.9f, albumPeak = noTags,
        )
        val expected = com.voxmachinaaudio.player.audio.ReplayGainScalar.compute(true, ReplayGainMode.TRACK, tags, false)
        assertEquals(expected, result.linear, 0.0001f)
    }

    @Test
    fun `REPLAYGAIN disabled resolves to unity regardless of tags`() {
        val result = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.REPLAYGAIN,
            trackGainDb = -4.0f,
            trackPeak = 0.9f,
            albumGainDb = noTags,
            albumPeak = noTags,
            isOpus = false,
            rgEnabled = false,
            rgMode = ReplayGainMode.TRACK,
            measuredLufs = null,
            measuredTruePeakDbtp = null,
        )
        assertEquals(1.0f, result.linear, 0.0001f)
        assertFalse(result.active)
        assertNull(result.modeLabel)
    }

    @Test
    fun `REPLAYGAIN with no tags at all resolves to unity`() {
        val result = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.REPLAYGAIN,
            trackGainDb = noTags,
            trackPeak = noTags,
            albumGainDb = noTags,
            albumPeak = noTags,
            isOpus = false,
            rgEnabled = true,
            rgMode = ReplayGainMode.TRACK,
            measuredLufs = null,
            measuredTruePeakDbtp = null,
        )
        assertEquals(1.0f, result.linear, 0.0001f)
        assertFalse(result.active)
    }

    // =========================================================================
    // LOUDNESS — applies the pre-resolved measured value (the P0 fix itself)
    // =========================================================================

    @Test
    fun `LOUDNESS applies the cached measured value — the P0 fix itself`() {
        // -23 LUFS at -18 target calls for +5 dB; ample true-peak headroom.
        val result = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.LOUDNESS,
            trackGainDb = noTags, // no RG tags on this track at all
            trackPeak = noTags,
            albumGainDb = noTags,
            albumPeak = noTags,
            isOpus = false,
            rgEnabled = false, // RG disabled entirely — LOUDNESS does not care
            rgMode = ReplayGainMode.TRACK,
            measuredLufs = -23.0,
            measuredTruePeakDbtp = -10.0,
        )
        assertTrue(
            "LOUDNESS must apply the measured value — this is the exact defect the " +
                "clave found: the heretical arm never applied LOUDNESS at all",
            result.active,
        )
        assertEquals("Loudness", result.modeLabel)
        assertEquals(5.0f, 20f * kotlin.math.log10(result.linear.toDouble()).toFloat(), 0.01f)
    }

    @Test
    fun `LOUDNESS ignores REPLAYGAIN's cached enabled+mode state entirely`() {
        // rgEnabled=true / mode=ALBUM are both irrelevant under LOUDNESS (INV-3).
        val result = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.LOUDNESS,
            trackGainDb = -4.0f, // a present RG tag that must NOT drive the result
            trackPeak = 0.9f,
            albumGainDb = noTags,
            albumPeak = noTags,
            isOpus = false,
            rgEnabled = true,
            rgMode = ReplayGainMode.ALBUM,
            measuredLufs = -18.0, // exactly at target -> unity
            measuredTruePeakDbtp = -1.0,
        )
        assertEquals(1.0f, result.linear, 0.001f)
        assertFalse(result.active)
        assertNull("no label" , result.modeLabel)
    }

    @Test
    fun `LOUDNESS with no cached measurement falls through to tag-bootstrap using this call's own tags`() {
        // Cache miss (measuredLufs=null) — a present RG tag must still drive
        // tag-bootstrap, preserving Measured > TagBootstrap > SafeDuck order
        // rather than collapsing straight to unity/SafeDuck.
        val result = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.LOUDNESS,
            trackGainDb = -6.0f,
            trackPeak = 0.9f,
            albumGainDb = noTags,
            albumPeak = noTags,
            isOpus = false,
            rgEnabled = false,
            rgMode = ReplayGainMode.TRACK,
            measuredLufs = null,
            measuredTruePeakDbtp = null,
        )
        assertTrue(
            "a cache miss must fall through to tag-bootstrap (the tag is present), " +
                "never silently to unity",
            result.active,
        )
        assertEquals("Loudness", result.modeLabel)
    }

    @Test
    fun `LOUDNESS with no cached measurement and no tags falls through to SafeDuck`() {
        val result = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.LOUDNESS,
            trackGainDb = noTags,
            trackPeak = noTags,
            albumGainDb = noTags,
            albumPeak = noTags,
            isOpus = false,
            rgEnabled = false,
            rgMode = ReplayGainMode.TRACK,
            measuredLufs = null,
            measuredTruePeakDbtp = null,
        )
        // SafeDuck's own dB constant, applied via the cascade — not unity by
        // construction of this resolver, but whatever GainSourceCascade.select's
        // SafeDuck tier resolves to.
        val expectedSafeDuckLinear = GainSourceCascade.Selection.SafeDuck().gainLinear
        assertEquals(expectedSafeDuckLinear, result.linear, 0.0001f)
    }

    // =========================================================================
    // Mutual-exclusion truth table — exactly one source's inputs ever drive
    // the result, regardless of what the OTHER sources' cached state holds.
    // =========================================================================

    @Test
    fun `mutual-exclusion truth table — each source ignores the others' would-be-active state`() {
        val commonTrackGainDb = -4.0f // present RG tag
        val commonMeasuredLufs = -23.0 // present measurement, would call for +5dB

        val none = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.NONE,
            trackGainDb = commonTrackGainDb, trackPeak = 0.9f, albumGainDb = noTags, albumPeak = noTags,
            isOpus = false, rgEnabled = true, rgMode = ReplayGainMode.TRACK,
            measuredLufs = commonMeasuredLufs, measuredTruePeakDbtp = -10.0,
        )
        val rg = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.REPLAYGAIN,
            trackGainDb = commonTrackGainDb, trackPeak = 0.9f, albumGainDb = noTags, albumPeak = noTags,
            isOpus = false, rgEnabled = true, rgMode = ReplayGainMode.TRACK,
            measuredLufs = commonMeasuredLufs, measuredTruePeakDbtp = -10.0,
        )
        val loudness = HereticalGainResolver.resolve(
            normalizationSource = NormalizationSource.LOUDNESS,
            trackGainDb = commonTrackGainDb, trackPeak = 0.9f, albumGainDb = noTags, albumPeak = noTags,
            isOpus = false, rgEnabled = true, rgMode = ReplayGainMode.TRACK,
            measuredLufs = commonMeasuredLufs, measuredTruePeakDbtp = -10.0,
        )

        assertFalse("NONE must never be active", none.active)
        assertTrue("REPLAYGAIN must apply the TAG (not the measurement)", rg.active)
        assertEquals("Track", rg.modeLabel)
        assertTrue("LOUDNESS must apply the MEASUREMENT (not merely the tag)", loudness.active)
        assertEquals("Loudness", loudness.modeLabel)
        // REPLAYGAIN's result (tag-derived, -4dB) must differ from LOUDNESS's
        // result (measurement-derived, +5dB) — proving they are NOT reading
        // the same input, i.e. genuine source-isolation, not a coincidental match.
        assertTrue(
            "RG and LOUDNESS must resolve to DIFFERENT gains here (they read " +
                "different inputs) — rg=${rg.linear} loudness=${loudness.linear}",
            Math.abs(rg.linear - loudness.linear) > 0.01f,
        )
    }
}
