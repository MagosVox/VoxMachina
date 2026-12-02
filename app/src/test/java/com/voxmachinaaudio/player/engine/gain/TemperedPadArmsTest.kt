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

package com.voxmachinaaudio.player.engine.gain

import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.data.loudness.GainSourceCascade
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.log10
import kotlin.math.pow

/**
 * Rite of the Basshead's Benediction G4, item 11b ("Pad every arm", the Regent 2026-11-15), the arms `TemperedClipMarginTest` does not run: the loudness cascade's OWN
 * selections (a SafeDuck and a tag-bootstrap, from the real [GainSourceCascade.select]) carry the pad exactly as a measured one does; the native pair equals the display on
 * each.
 *
 * The level is built from a selection exactly as `PlaybackEngine.seedLoudnessGain` builds it (songId, the selection's want, 0 credit, the selection's ceiling and peak
 * validity, creditable only for a Measured one), with the pad as its margin.
 *
 * TA1 (hand figures, pad 0.248 dB, lever 1, DIGITAL, DVC on):
 * - SafeDuck: want -5 dB, no ceiling: applied -5.248 dB (a cut carries the pad);
 * - tag-bootstrap cut (tag gain -6 dB, re-referenced by the cascade): `want - 0.248`;
 * - tag-bootstrap boost held by its peak (tag +8, peak 0.5, ceiling +6.02 dB): `min(want, 6.02) - 0.248`;
 * - tag-bootstrap with no valid peak (a boost refused, ceiling 0): `0 - 0.248`;
 * - on each, the wire pair's `min(factor, ceiling)` in dB equals the display's applied level, `loudnessLinear` and `effectiveNormalization` (one value).
 *
 * TA1 (ruling 4's NONE and REPLAYGAIN arms): the RULED RESIDUE, pinned as built in [PadResidueOnNonLoudnessSourcesTest] (the pad is built for the LOUDNESS source only).
 *
 * TA2: a stage that may overshoot the file's peak across rate families cannot clip on a cascade arm that carries no credit.
 * TA3: execution doc 5.5a 11b; Regent ruling 4.
 */
class TemperedPadArmsTest {

    private val pad = 0.248f

    private fun lin(db: Double) = 10.0.pow(db / 20.0)

    private fun controller(source: NormalizationSource = NormalizationSource.LOUDNESS) = GainController(
        dvcEnabled = { true },
        onGainChanged = { _, _ -> },
        onNormalizationChanged = { _, _ -> },
    ).also {
        it.setNormalizationSource(source)
        it.setRgSink(RgSink.DIGITAL)
    }

    /** The engine's own mapping of a selection to the controller's level (`PlaybackEngine.seedLoudnessGain`). */
    private fun levelOf(s: GainSourceCascade.Selection) = LoudnessLevel(
        songId = 7L, wantDb = s.wantDb, creditDb = 0f, ceilingDb = s.ceilingDb, peakValid = s.peakValid,
        creditable = s is GainSourceCascade.Selection.Measured,
    )

    private fun expectedDb(s: GainSourceCascade.Selection): Float =
        (if (s.wantDb <= 0f) s.wantDb else minOf(s.wantDb, s.ceilingDb)) - pad

    private fun assertOneValue(name: String, s: GainSourceCascade.Selection, expected: Float) {
        val gc = controller()
        gc.setLoudnessLevel(levelOf(s), margin = { pad })
        val pair = gc.effectiveNormalizationPair()
        val nativeDb = 20.0 * log10(minOf(pair.factor, pair.ceiling).toDouble())
        val shown = gc.liveAppliedNormalization(RgSink.DIGITAL, null)
        assertEquals("$name: the display's applied level", expected, shown.appliedDb, 1e-4f)
        assertEquals("$name: the native min of the pair equals the display", shown.appliedDb.toDouble(), nativeDb, 1e-4)
        assertEquals("$name: loudnessLinear", lin(expected.toDouble()).toFloat(), gc.loudnessLinear, 1e-6f)
        assertEquals("$name: the applied scalar", gc.loudnessLinear, gc.effectiveNormalization(), 0f)
        // the same level, unpadded, is `pad` louder: the pad is the whole difference
        val bare = controller().also { it.setLoudnessLevel(levelOf(s)) }
        assertEquals("$name: the pad is exactly the difference", pad, bare.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb - shown.appliedDb, 1e-4f)
    }

    @Test
    fun `a SafeDuck carries the pad`() {
        val s = GainSourceCascade.select(measuredLufs = null, measuredTruePeakDbtp = null, sessionTags = null)
        assertTrue(s is GainSourceCascade.Selection.SafeDuck)
        assertEquals(-5f, s.wantDb, 0f)
        assertOneValue("SafeDuck", s, -5f - pad)
    }

    @Test
    fun `a tag-bootstrap cut carries the pad`() {
        val s = GainSourceCascade.select(null, null, ReplayGainTags(trackGainDb = -6f, albumGainDb = null, trackPeakLinear = 0.9f, albumPeakLinear = null))
        assertTrue(s is GainSourceCascade.Selection.TagBootstrap)
        assertTrue("a cut: want ${s.wantDb}", s.wantDb < 0f)
        assertOneValue("TagBootstrap cut", s, s.wantDb - pad)
        assertEquals(expectedDb(s), s.wantDb - pad, 1e-6f)
    }

    @Test
    fun `a tag-bootstrap boost held by its peak carries the pad on the ceiling-bounded level`() {
        val s = GainSourceCascade.select(null, null, ReplayGainTags(trackGainDb = 8f, albumGainDb = null, trackPeakLinear = 0.5f, albumPeakLinear = null))
        assertTrue(s is GainSourceCascade.Selection.TagBootstrap)
        assertTrue("a boost: want ${s.wantDb}", s.wantDb > 0f)
        assertEquals("the ceiling is the peak's headroom, +6.02 dB", 6.0206f, s.ceilingDb, 1e-3f)
        assertTrue("the ceiling holds it: want ${s.wantDb} > ceiling ${s.ceilingDb}", s.wantDb > s.ceilingDb)
        assertOneValue("TagBootstrap boost at its ceiling", s, s.ceilingDb - pad)
    }

    @Test
    fun `a tag-bootstrap boost with no valid peak is refused and still carries the pad`() {
        val s = GainSourceCascade.select(null, null, ReplayGainTags(trackGainDb = 8f, albumGainDb = null, trackPeakLinear = null, albumPeakLinear = null))
        assertTrue(s is GainSourceCascade.Selection.TagBootstrap)
        assertEquals("no peak: the 0 dB ceiling", 0f, s.ceilingDb, 0f)
        assertOneValue("TagBootstrap no peak", s, 0f - pad)
    }

    @Test
    fun `a tag-bootstrap and a SafeDuck carry no credit, so the pad is their only change`() {
        for (s in listOf(
            GainSourceCascade.select(null, null, ReplayGainTags(-6f, null, 0.9f, null)),
            GainSourceCascade.Selection.SafeDuck(),
        )) {
            val gc = controller()
            gc.setLoudnessLevel(levelOf(s), margin = { pad }, credit = { 3f })
            assertEquals("not creditable: the want alone", s.wantDb, gc.loudnessDb, 0f)
        }
    }
}

/**
 * The RULED RESIDUE of ruling 4 ("Pad every arm", the Regent 2026-11-15), pinned as built: the pad lives in the loudness level, so it exists only where that level is the
 * live source and a digital normalisation scalar carries it. NONE and REPLAYGAIN write no per-track level (`PlaybackEngine.seedLoudnessGain` seeds one only under LOUDNESS), so on
 * those sources the DIGITAL scalar and the wire pair carry NO pad, even on a controller that holds a level with a margin. On those sessions the premise rests on the default float
 * headroom as before (`known_issue_tier3_cross_family_follower_grid`, "Where the pad does not reach", reopen terms inside; execution doc 5.5a item 11b). A change that closes
 * the residue must change these assertions, deliberately.
 *
 * Observed figures, pad 0.248 dB held in the level: NONE applies 1.0 (a padded unity would be 0.9719); REPLAYGAIN at -2 dB applies 0.7943 (a padded one would be 0.7720).
 */
class PadResidueOnNonLoudnessSourcesTest {

    private val pad = 0.248f

    private fun lin(db: Double) = 10.0.pow(db / 20.0)

    private fun controller(source: NormalizationSource) = GainController(
        dvcEnabled = { true },
        onGainChanged = { _, _ -> },
        onNormalizationChanged = { _, _ -> },
    ).also {
        it.setNormalizationSource(source)
        it.setRgSink(RgSink.DIGITAL)
        it.setLoudnessLevel(LoudnessLevel(7L, -3f, 0f, NO_CEILING_DB, peakValid = true, creditable = false), margin = { pad })
    }

    @Test
    fun `under NONE the pad is not applied (ruled residue)`() {
        val gc = controller(NormalizationSource.NONE)
        assertEquals(1.0f, gc.effectiveNormalization(), 0f)
        assertEquals(1.0f, gc.effectiveNormalizationPair().factor, 0f)
        assertEquals(0f, gc.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb, 0f)
    }

    @Test
    fun `under REPLAYGAIN the pad is not applied (ruled residue)`() {
        val gc = controller(NormalizationSource.REPLAYGAIN)
        gc.setReplayGain(lin(-2.0).toFloat())
        assertEquals(lin(-2.0).toFloat(), gc.effectiveNormalization(), 1e-6f)
        assertEquals(lin(-2.0).toFloat(), gc.effectiveNormalizationPair().factor, 1e-6f)
        assertEquals(-2f, gc.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb, 1e-4f)
    }

    @Test
    fun `the same level under LOUDNESS is padded, so the residue is the source's and not the controller's`() {
        val gc = controller(NormalizationSource.LOUDNESS)
        assertEquals(-3f - pad, gc.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb, 1e-4f)
    }
}
