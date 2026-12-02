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

package com.voxmachinaaudio.player.heretical.session

import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.data.loudness.HereticalGainResolver
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.tempered.StageStress
import com.voxmachinaaudio.player.engine.tempered.TemperedStageTestBase
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Basshead's Benediction G4-I1, from the stage's side: with the stage BUILT and held by the session's chain and its credit 0, the heretical gain resolver's result is the result with NO stage,
 * for every normalization source (NONE, REPLAYGAIN, LOUDNESS), field for field and float for float by raw bits. `HereticalGainCreditTest` proves the resolver's credit arm over the selection cascade; this
 * proves that a session that holds the stage at credit 0 is handed the same gain as a session that holds none, through the factory's own credit rule (pinned to the source text).
 *
 * The resolver takes the credit as an argument and never sees the stage: "no stage" is the credit-0 call with no stage in the chain, "stage, credit 0" is the real chain builder's held stage, a level whose
 * credit is 0 and the factory's credit rule (`level?.takeIf { stage active }?.creditDb`). The control: a level whose credit is above 0 DOES move a measured LOUDNESS gain, so the equality is not vacuous.
 *
 * TA1: behavioural, except the pin on the factory's credit rule line.
 * TA2: BassPrint on a track that gets no level back leaves the track's level exactly as it was.
 * TA3: G4-I1; `HereticalGainResolver.resolve`; `HereticalSessionFactory.buildAudioSource` credit rule.
 */
class HereticalG4FinalShapeCreditZeroTest : TemperedStageTestBase() {

    private class ArraySource(private val data: FloatArray, override val sampleRateHz: Int, override val channelCount: Int = 2) : PcmFloatSource {
        private var at = 0
        override val sourceBitDepth: Int = 24
        override val isExhausted: Boolean get() = at >= data.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, (data.size - at) / channelCount)
            System.arraycopy(data, at, target, 0, n * channelCount)
            at += n * channelCount
            return n
        }
        override fun close() {}
    }

    private val nan = Float.NaN

    private fun chain(build: HereticalTemperedBuild?, x: FloatArray, fs: Int) = HereticalDspChainBuilder.build(
        baseSource = ArraySource(x, fs), sourceSampleRateHz = fs,
        getEqConfiguration = { null }, getConvolverConfiguration = { null }, getLoadedConvolverIr = { null },
        getCrossfeedConfiguration = { null }, getAuditoryCompConfiguration = { null }, temperedBuild = build,
    )

    private fun resolve(source: NormalizationSource, credit: Float, lufs: Double?, tp: Double?): RgComputed =
        HereticalGainResolver.resolve(source, -4.0f, 0.9f, nan, nan, false, true, ReplayGainMode.TRACK, lufs, tp, credit)

    private fun assertSameResult(label: String, expected: RgComputed, actual: RgComputed) {
        assertEquals("$label: linear bits", expected.linear.toRawBits(), actual.linear.toRawBits())
        assertEquals("$label: active", expected.active, actual.active)
        assertEquals("$label: modeLabel", expected.modeLabel, actual.modeLabel)
        assertEquals("$label: source", expected.source, actual.source)
        assertEquals("$label: returnedDb bits", expected.returnedDb.toRawBits(), actual.returnedDb.toRawBits())
        assertEquals("$label: whole result", expected, actual)
    }

    /**
     * TA1 (behavioural): a session whose chain holds the stage (built and active, by the real builder) with a level whose credit is 0: the credit the factory's rule yields is 0 (`temperedLevel?.creditDb`; held = the stage active in the chain,
     *   level.creditDb`); under NONE, REPLAYGAIN and LOUDNESS (Measured with a bounded boost, Measured with no valid peak, a Measured cut, and TagBootstrap/SafeDuck with nothing measured) the resolver's result at
     *   that credit equals its result for the chain with no stage (the credit-0 call), and equals the two-argument default; the control, a level with credit 3 dB on a measured LOUDNESS boost, differs.
     */
    @Test
    fun `G4-I1 a held stage at credit 0 leaves the gain resolver's result as with no stage, for NONE, REPLAYGAIN and LOUDNESS`() {
        val fs = 48_000
        val x = stress(StageStress.KICKS, fs, 0.2, 80.0)
        val res = stressResolution(peaks(x, fs, 80.0), 2.0, 2.0, 80.0, fs)
        val resolution = HereticalTemperedResolution(res.shelfGain, res.headroomLinear, res.sigma, res.shapingGain, res.synthesisCornerHz, upperGain = res.upperGain)
        fun levelAt(credit: Float) = HereticalTemperedLevel(resolution, creditDb = credit, netLevelDb = -3.0, liftDb = res.liftDb, upperLiftDb = com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb(res.upperGain))

        val withStage = chain(HereticalTemperedBuild(resolution, fromRest = true, trackFrame = 0L), x, fs)
        val noStage = chain(null, x, fs)
        assertTrue("the stage is built and held", withStage.third.temperedActive)
        assertTrue("the control chain holds none", !noStage.third.temperedActive)

        /** The factory's own rule (pinned below): the credit of the stage THIS session's chain holds. */
        fun creditOf(state: HereticalDspChainState, level: HereticalTemperedLevel?): Float = level?.takeIf { state.temperedActive }?.creditDb ?: 0f
        val creditHeldZero = creditOf(withStage.third, levelAt(0f))
        val creditNoStage = creditOf(noStage.third, null)
        assertEquals("a held stage whose level carries 0: credit 0", 0f, creditHeldZero, 0f)
        assertEquals("no stage: credit 0", 0f, creditNoStage, 0f)

        data class Cell(val name: String, val lufs: Double?, val tp: Double?)
        val cells = listOf(
            Cell("measured boost, valid peak", -24.0, -3.0),
            Cell("measured boost, no valid peak", -24.0, null),
            Cell("measured cut", -10.0, -1.0),
            Cell("nothing measured (tag bootstrap / safe duck)", null, null),
        )
        var compared = 0
        for (source in NormalizationSource.values()) for (c in cells) {
            val label = "$source / ${c.name}"
            val none = resolve(source, creditNoStage, c.lufs, c.tp)
            val held = resolve(source, creditHeldZero, c.lufs, c.tp)
            val default = HereticalGainResolver.resolve(source, -4.0f, 0.9f, nan, nan, false, true, ReplayGainMode.TRACK, c.lufs, c.tp)
            assertSameResult("$label: held stage at credit 0 vs no stage", none, held)
            assertSameResult("$label: held stage at credit 0 vs the call with no credit argument", default, held)
            compared++
        }
        assertEquals("every source and arm compared", NormalizationSource.values().size * cells.size, compared)

        // the control: a credit above 0 on a measured LOUDNESS boost with peak room (-20 LUFS, -6 dBTP) moves the gain, so the equality above is not vacuous
        val credited = resolve(NormalizationSource.LOUDNESS, creditOf(withStage.third, levelAt(3f)), -20.0, -6.0)
        assertNotEquals("control: a held stage with a 3 dB credit moves a measured LOUDNESS gain (want +2 dB, peak room to +6)", resolve(NormalizationSource.LOUDNESS, 0f, -20.0, -6.0).linear.toRawBits(), credited.linear.toRawBits())
        // NONE and REPLAYGAIN carry no credit arm: even a credit above 0 changes nothing there
        for (source in listOf(NormalizationSource.NONE, NormalizationSource.REPLAYGAIN)) {
            assertSameResult("$source ignores a credit", resolve(source, 0f, -24.0, -3.0), resolve(source, 3f, -24.0, -3.0))
        }
    }

    /**
     * TA1 (PIN, source text: `buildAudioSource` runs only after a decoder): the credit rule the test models is the factory's, line for line, and Penitent gets credit 0 through its source (forced REPLAYGAIN at the service), so the
     *   "stage held, credit 0" session is also what Penitent gets.
     */
    @Test
    fun `source pin - the factory's credit rule is the one modelled`() {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        var text: String? = null
        while (dir != null && text == null) {
            for (f in listOf(java.io.File(dir, "app/src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"), java.io.File(dir, "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))) {
                if (f.exists()) { text = f.readText().replace("\r\n", "\n"); break }
            }
            dir = dir.parentFile
        }
        val src = text ?: error("factory source not found")
        assertTrue(src.contains("val temperedLevel = temperedPlacement.level?.takeIf { dspState.temperedActive }"))
        assertTrue(src.contains("val temperedCreditDb = temperedLevel?.creditDb ?: 0f"))
        assertTrue("the Penitent literal credit-0 commit stays", src.contains("creditDb    = 0f"))
        assertFalse("no policy ternary on the credit (retired: Penitent is REPLAYGAIN, which has no credit arm)", src.contains("if (policy == FidelityPolicy.PENITENT) 0f"))
        assertTrue(src.contains("val sessionCreditDb = sourceResult.temperedCreditDb"))
    }

    /**
     * TA1 (behavioural + PIN): Penitent applies credit 0, structurally. BEHAVIOURAL: the gain resolver's REPLAYGAIN arm (the source Penitent is forced to) ignores `creditDb`: a 3 dB
     *   credit and 0 give the same result on a measured track, so a credit that reached it could change nothing. PIN: the service forces REPLAYGAIN under PENITENT, so the resolver is
     *   never handed another source there, and no policy ternary on the credit remains in the service's refresh (retired as dead: the forced source is the one guarantee).
     */
    @Test
    fun `Penitent applies credit 0 - REPLAYGAIN ignores a credit and the service forces REPLAYGAIN under Penitent`() {
        for ((lufs, tp) in listOf(-24.0 to -3.0, -10.0 to -1.0, -20.0 to -6.0)) {
            assertSameResult("REPLAYGAIN at ($lufs, $tp) ignores a 3 dB credit", resolve(NormalizationSource.REPLAYGAIN, 0f, lufs, tp), resolve(NormalizationSource.REPLAYGAIN, 3f, lufs, tp))
        }
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        var text: String? = null
        while (dir != null && text == null) {
            for (f in listOf(java.io.File(dir, "app/src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"), java.io.File(dir, "src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"))) {
                if (f.exists()) { text = f.readText().replace("\r\n", "\n"); break }
            }
            dir = dir.parentFile
        }
        val svc = text ?: error("service source not found")
        val forced = Regex("""val effectiveNormalizationSource = if \(selectedPolicy\.value == FidelityPolicy\.PENITENT\) \{\s*com\.voxmachinaaudio\.player\.engine\.gain\.NormalizationSource\.REPLAYGAIN\s*\} else \{\s*cachedNormalizationSource\s*\}""")
        assertEquals("the service forces REPLAYGAIN under Penitent, once", 1, forced.findAll(svc).count())
        assertFalse("no policy ternary on the service's credit", svc.contains("creditDb = if (selectedPolicy.value == FidelityPolicy.PENITENT) 0f else creditDb"))
    }
}
