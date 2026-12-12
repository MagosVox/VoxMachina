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

import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.common.benedictionShaping
import com.voxmachinaaudio.player.common.benedictionSynthesisCornerHz
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.log10

/**
 * Rite of the Whole Print, the readout, the Pipeline Card row and the heretical figures: the DSP heard line and the card row name every tier the running stage runs
 * (S = Quadrature Sub-Octave Synthesis, P = onset shaping, H = the highs term), from the ONE predicate pair (`benedictionSynthesisCornerHz`, `benedictionShaping`).
 *
 * **Hand figures** (all literals below are from the campaign's strings, byte for byte):
 * - `g = 0.48`: `20*log10(1.48) = 3.40524`, prints `+3.4` (as in BenedictionUpperLiftReadoutTest). Lift `+9.9`, net `-5.6`; with `returned = 4.4` and net `-4.4` the whole cost returns
 *   (`|-4.4 + 4.4| < 0.05`); with net `-5.6` the line reads `-5.6 + 4.4 = -1.2`. The corner `63.0` prints `%.0f` = `63`.
 *
 * TA1 (what tested): [deriveBenedictionReadout] on both lanes (a [TemperedResolution.Tempered] on USB; a [HereticalStageTruth] on the heretical path) for all eight S/P/H
 *   combinations in each of the three loudness endings and with the limit clause; shelf-only and shelf-plus-highs stay today's strings; [benedictionCardRowTextOf] and
 *   [benedictionCardRowText] for every combination (the highs segment reads "against the midrange" wherever it shows); the predicate edges (sigma 0, null corner, shapingGain 0,
 *   negative and NaN); [hereticalStageTruthOf] carries both snapshot figures and [hereticalStageExportSummary] names them right after `upperLiftDb`; a source pin that the heretical
 *   factory assigns both snapshot figures at exactly two sites, the Penitent one gated on the live stage as `temperedUpperLiftDb` is.
 * TA2 (user-observable): a listener on BassPrint is told, in one line and one row and on either output path, that bass was synthesized and shaped where the stage does so, and never
 *   told so for a track whose stage does neither (I1); the highs figure on the card stands against the midrange.
 * TA3 (semantics): campaign I1 to I4 (one predicate pair, byte-for-byte shelf-only and shelf-plus-highs, the corner printed is the resolution's own), `ui_canonical_registry.md` section V.
 */
class BenedictionWholePrintReadoutTest {

    private fun upperDb(g: Double) = 20.0 * log10(1.0 + g)

    private fun tempered(
        s: Boolean, p: Boolean, h: Boolean, corner: Double = 63.0, net: Double = -5.6, reaches: Boolean = true,
    ) = TemperedResolution.Tempered(
        liftDb = 9.9, shelfGain = 2.0, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = net, reachesTarget = reaches,
        tiers = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING),
        sigma = if (s) 0.5 else 0.0, shapingGain = if (p) 0.3 else 0.0, synthesisCornerHz = if (s) corner else null,
        upperGain = if (h) 0.48 else 0.0,
    )

    private fun usbLine(r: TemperedResolution, returned: Float = 0f) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = TemperedDisplay(r, 7), liveNotch = 7, sourceIsDsd = false, policyRefuses = false, heretical = false,
            demotesAtRememberedNotch = false, returnedDb = returned, gate = BenedictionGate.OPEN,
        ),
    ).heardLine

    private fun truth(
        s: Boolean, p: Boolean, h: Boolean, corner: Double = 63.0, net: Double = -5.6, returned: Float = 0f, reaches: Boolean = true,
    ) = HereticalStageTruth(
        active = true, liftDb = 9.9, netLevelDb = net, returnedDb = returned, reachesTarget = reaches, dryReason = null, builtNotch = 7,
        upperLiftDb = if (h) upperDb(0.48) else 0.0,
        synthesisCornerHz = if (s) corner else null, shaping = p,
    )

    private fun hereticalLine(t: HereticalStageTruth) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = null, liveNotch = 7, sourceIsDsd = false, policyRefuses = false, heretical = true, demotesAtRememberedNotch = false,
            hereticalStage = t, gate = BenedictionGate.OPEN,
        ),
    ).heardLine

    private val synth = "sub-bass the recording does not hold synthesized below 63 Hz"
    private val none = "Loudness \u22125.6 dB."
    private val whole = "Loudness Normalization returns the level this costs, so loudness is unchanged."
    private val partial = "Loudness \u22121.2 dB after Loudness Normalization returned 4.4 dB."
    private val limit = " The lift has reached its limit, short of the level you chose."

    /** The sentence(s) before the loudness ending, for each S/P/H combination that names tier 2 or 3. */
    private val leads = mapOf(
        Triple(true, false, false) to "Low bass raised +9.9 dB, and $synth.",
        Triple(false, true, false) to "Low bass raised +9.9 dB, and the onset of each stroke of bass shaped.",
        Triple(true, true, false) to "Low bass raised +9.9 dB, and $synth. The onset of each stroke of bass is shaped.",
        Triple(true, false, true) to "Low bass raised +9.9 dB, and $synth. The highs are raised up to +3.4 dB against the midrange.",
        Triple(false, true, true) to "Low bass raised +9.9 dB, and the onset of each stroke of bass shaped; highs up to +3.4 dB against the midrange.",
        Triple(true, true, true) to "Low bass raised +9.9 dB, and $synth. The onset of each stroke of bass is shaped, and the highs raised up to +3.4 dB against the midrange.",
    )

    // ---- the line: all eight combinations, three endings, both lanes ----

    @Test
    fun `the line for every tier-2 or tier-3 combination and each loudness ending, on both lanes`() {
        for ((combo, lead) in leads) {
            val (s, p, h) = combo
            val tag = "S=$s P=$p H=$h"
            assertEquals(tag, "$lead $none", usbLine(tempered(s, p, h)))
            assertEquals(tag, "$lead $whole", usbLine(tempered(s, p, h, net = -4.4), 4.4f))
            assertEquals(tag, "$lead $partial", usbLine(tempered(s, p, h), 4.4f))
            assertEquals("$tag heretical", "$lead $none", hereticalLine(truth(s, p, h)))
            assertEquals("$tag heretical", "$lead $whole", hereticalLine(truth(s, p, h, net = -4.4, returned = 4.4f)))
            assertEquals("$tag heretical", "$lead $partial", hereticalLine(truth(s, p, h, returned = 4.4f)))
        }
    }

    @Test
    fun `shelf-only and shelf-plus-highs lines are today's strings exactly, on both lanes`() {
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.", usbLine(tempered(false, false, false)))
        assertEquals("Low bass raised +9.9 dB, loudness \u22125.6 dB.", hereticalLine(truth(false, false, false)))
        assertEquals(
            "Low bass raised +9.9 dB. Loudness Normalization returns the level this costs, so loudness is unchanged.",
            usbLine(tempered(false, false, false, net = -4.4), 4.4f),
        )
        assertEquals("Low bass raised +9.9 dB, loudness \u22121.2 dB after Loudness Normalization returned 4.4 dB.", hereticalLine(truth(false, false, false, returned = 4.4f)))
        val highs = "Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange"
        assertEquals("$highs; loudness \u22125.6 dB.", usbLine(tempered(false, false, true)))
        assertEquals("$highs; loudness \u22125.6 dB.", hereticalLine(truth(false, false, true)))
        assertEquals("$highs. $whole", usbLine(tempered(false, false, true, net = -4.4), 4.4f))
        assertEquals("$highs; loudness \u22121.2 dB after Loudness Normalization returned 4.4 dB.", hereticalLine(truth(false, false, true, returned = 4.4f)))
    }

    @Test
    fun `the limit clause trails every combination on both lanes`() {
        for (s in listOf(false, true)) for (p in listOf(false, true)) for (h in listOf(false, true)) {
            val usb = usbLine(tempered(s, p, h, reaches = false))
            val her = hereticalLine(truth(s, p, h, reaches = false))
            assertTrue("S=$s P=$p H=$h: $usb", usb.endsWith(limit))
            assertTrue("S=$s P=$p H=$h: $her", her.endsWith(limit))
            assertEquals("the lane-agnostic wording", usb, her)
            assertEquals("exactly once", 1, Regex(Regex.escape("has reached its limit")).findAll(usb).count())
        }
        assertEquals("${leads.getValue(Triple(true, true, true))} $none$limit", usbLine(tempered(true, true, true, reaches = false)))
    }

    @Test
    fun `the corner printed is the resolution's own, to the whole hertz`() {
        for (c in listOf(50.0, 63.0, 80.0, 100.0)) {
            val n = String.format(java.util.Locale.ROOT, "%.0f", c)
            assertTrue(usbLine(tempered(true, false, false, corner = c)).contains("synthesized below $n Hz."))
            assertTrue(hereticalLine(truth(true, false, false, corner = c)).contains("synthesized below $n Hz."))
            assertTrue(benedictionCardRowText(TemperedDisplay(tempered(true, false, false, corner = c), 7))!!.contains("sub-bass synthesized below $n Hz"))
        }
    }

    // ---- the card row ----

    private fun card(s: Boolean, p: Boolean, h: Boolean, returned: Float = 0f) = benedictionCardRowTextOf(
        9.9, -5.6, returned, if (h) upperDb(0.48) else 0.0, synthesisCornerHz = if (s) 63.0 else null, shaping = p,
    )

    @Test
    fun `the card row for each segment combination, one row`() {
        val syn = " · sub-bass synthesized below 63 Hz"
        val sha = " · onsets shaped"
        val hi = " · highs +3.4 dB against the midrange"
        val end = " · loudness \u22125.6 dB"
        assertEquals("+9.9 dB · loudness \u22125.6 dB", card(false, false, false))
        assertEquals("bass +9.9 dB$hi$end", card(false, false, true))
        assertEquals("bass +9.9 dB$syn$end", card(true, false, false))
        assertEquals("bass +9.9 dB$sha$end", card(false, true, false))
        assertEquals("bass +9.9 dB$syn$sha$end", card(true, true, false))
        assertEquals("bass +9.9 dB$syn$hi$end", card(true, false, true))
        assertEquals("bass +9.9 dB$sha$hi$end", card(false, true, true))
        assertEquals("bass +9.9 dB$syn$sha$hi$end", card(true, true, true))
        assertEquals("bass +9.9 dB · sub-bass synthesized below 63 Hz · onsets shaped · highs +3.4 dB against the midrange · loudness \u22125.6 dB", card(true, true, true))
        assertEquals("returned level moves only the loudness figure", "bass +9.9 dB$syn$sha$hi · loudness \u22121.2 dB", card(true, true, true, 4.4f))
        assertEquals("one row", 1, card(true, true, true)!!.lines().size)
        // null inputs stay null with the new arguments
        assertNull(benedictionCardRowTextOf(null, -5.6, 0f, 0.0, 63.0, true))
        assertNull(benedictionCardRowTextOf(9.9, null, 0f, 0.0, 63.0, true))
    }

    @Test
    fun `the engine card reads the figures off the displayed resolution and equals the heretical card`() {
        for (s in listOf(false, true)) for (p in listOf(false, true)) for (h in listOf(false, true)) {
            val engine = benedictionCardRowText(TemperedDisplay(tempered(s, p, h), 7), 4.4f)
            assertEquals("S=$s P=$p H=$h", card(s, p, h, 4.4f), engine)
        }
    }

    // ---- the predicates ----

    @Test
    fun `the predicate edges, and a stage that neither synthesizes nor shapes names neither`() {
        assertEquals(63.0, benedictionSynthesisCornerHz(0.5, 63.0)!!, 0.0)
        assertNull("sigma 0 with a corner", benedictionSynthesisCornerHz(0.0, 63.0))
        assertNull("sigma > 0 with no corner", benedictionSynthesisCornerHz(0.5, null))
        assertNull("negative sigma", benedictionSynthesisCornerHz(-0.1, 63.0))
        assertNull("NaN sigma", benedictionSynthesisCornerHz(Double.NaN, 63.0))
        assertTrue(benedictionShaping(0.3))
        assertTrue("the smallest positive gain", benedictionShaping(Double.MIN_VALUE))
        assertFalse("shapingGain 0", benedictionShaping(0.0))
        assertFalse(benedictionShaping(-0.2))
        // sigma 0 + corner, sigma > 0 + null corner, shapingGain 0: no surface names either tier
        val edge = TemperedResolution.Tempered(
            liftDb = 9.9, shelfGain = 2.0, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = -5.6, reachesTarget = true,
            tiers = setOf(TemperedTier.LIFT), sigma = 0.0, shapingGain = 0.0, synthesisCornerHz = 63.0, upperGain = 0.48,
        )
        for (r in listOf(edge, edge.copy(sigma = 0.5, synthesisCornerHz = null))) {
            val line = usbLine(r)
            val row = benedictionCardRowText(TemperedDisplay(r, 7))!!
            for (word in listOf("synthesi", "shaped", "shaping", "sub-bass", "onset")) {
                assertFalse("'$word' in: $line", line.contains(word))
                assertFalse("'$word' in: $row", row.contains(word))
            }
            assertEquals("Low bass raised +9.9 dB and highs up to +3.4 dB, against the midrange; loudness \u22125.6 dB.", line)
        }
        val heretical = hereticalLine(truth(false, false, false))
        assertFalse(heretical, heretical.contains("synthesi") || heretical.contains("shaped"))
    }

    // ---- the heretical mapping and the export ----

    private fun snapshot() = HereticalDiagnosticsSnapshot(
        codec = BtCodec.UNKNOWN, sampleRateHz = 44_100, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Speaker", profile = null,
        outputRoute = HereticalRoute.Speaker, isNativeDsd = false,
    )

    @Test
    fun `the snapshot's two figures map to the truth, the line, the card and the export`() {
        val snap = snapshot().copy(
            temperedActive = true, temperedLiftDb = 9.9, temperedNetLevelDb = -5.6, temperedReturnedDb = 0f, temperedReachesTarget = true, temperedDryReason = null,
            temperedBuiltNotch = 7, temperedUpperLiftDb = upperDb(0.48), temperedSynthesisCornerHz = 63.0, temperedShaping = true,
        )
        val t = hereticalStageTruthOf(HereticalDiagnostics(snap))!!
        assertEquals(63.0, t.synthesisCornerHz!!, 0.0)
        assertTrue(t.shaping)
        assertEquals(leads.getValue(Triple(true, true, true)) + " " + none, hereticalLine(t))
        assertEquals(card(true, true, true), benedictionCardRowTextOf(t.liftDb, t.netLevelDb, t.returnedDb, t.upperLiftDb, t.synthesisCornerHz, t.shaping))
        val export = hereticalStageExportSummary(t)!!
        assertTrue(export, export.contains("upperLiftDb=${t.upperLiftDb} synthesisCornerHz=63.0 shaping=true"))

        val dry = hereticalStageTruthOf(HereticalDiagnostics(snap.copy(temperedSynthesisCornerHz = null, temperedShaping = false)))!!
        assertNull(dry.synthesisCornerHz)
        assertFalse(dry.shaping)
        assertTrue("the export names the absence rather than going silent", hereticalStageExportSummary(dry)!!.contains("synthesisCornerHz=null shaping=false"))

        // the snapshot's defaults: a session that built no stage carries neither figure
        val fresh = hereticalStageTruthOf(HereticalDiagnostics(snapshot()))!!
        assertNull(fresh.synthesisCornerHz)
        assertFalse(fresh.shaping)
    }

    private val exporter = com.voxmachinaaudio.player.audio.diagnostics.DiagnosticsTextExporter(
        com.voxmachinaaudio.player.audio.diagnostics.ExportEnvironment(
            versionName = "9.9.9", versionCode = 999, buildType = "test", androidRelease = "TestOS", androidSdkInt = 99, brand = "Forge", model = "TestModel",
        ),
        java.time.Clock.fixed(java.time.Instant.parse("2026-04-30T12:00:00Z"), java.time.ZoneOffset.UTC),
    )

    @Test
    fun `the engine diagnostics export names both figures right after upperLiftDb`() {
        val on = exporter.temperedDisplaySummary(TemperedDisplay(tempered(true, true, true), 7, songId = 42L))!!
        assertTrue(on, on.contains("upperLiftDb=${upperDb(0.48)} synthesisCornerHz=63.0 shaping=true notch=7 song=42"))
        val off = exporter.temperedDisplaySummary(TemperedDisplay(tempered(false, false, false), 7, songId = 42L))!!
        assertTrue(off, off.contains("upperLiftDb=0.0 synthesisCornerHz=null shaping=false notch=7 song=42"))
        // sigma 0 with a corner, sigma > 0 with none: neither is exported as running
        val edge = tempered(true, true, true).copy(sigma = 0.0, shapingGain = 0.0)
        assertTrue(exporter.temperedDisplaySummary(TemperedDisplay(edge, 7))!!.contains("synthesisCornerHz=null shaping=false"))
        val noCorner = tempered(true, false, false).copy(synthesisCornerHz = null)
        assertTrue(exporter.temperedDisplaySummary(TemperedDisplay(noCorner, 7))!!.contains("synthesisCornerHz=null shaping=false"))
    }

    // ---- the factory's two sites (source pin, as BenedictionUpperLiftSourcePinTest) ----

    private fun factorySource(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"),
            )) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        error("HereticalSessionFactory.kt not found")
    }

    @Test
    fun `the factory assigns both snapshot figures at exactly two sites, the Penitent one gated on the live stage`() {
        val code = factorySource().replace("\r\n", "\n").lineSequence()
            .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.toList()
        // A site is the assignment line plus its continuation lines, up to the next `tempered... =` argument.
        fun sitesOf(field: String): List<String> = code.indices.filter { Regex("""\b$field\s*=""").containsMatchIn(code[it]) }.map { at ->
            val rest = code.drop(at + 1).takeWhile { !Regex("""^\s*tempered\w+\s*=""").containsMatchIn(it) && !it.trim().startsWith(")") }
            (listOf(code[at]) + rest).joinToString("\n")
        }
        for (field in listOf("temperedSynthesisCornerHz", "temperedShaping")) {
            val sites = sitesOf(field)
            assertEquals("two assignments of $field", 2, sites.size)
            assertEquals("$field: the Penitent site is gated on dsp.temperedActive, as temperedUpperLiftDb is", 1, sites.count { it.contains("takeIf { dsp.temperedActive }") })
            assertEquals("$field: the ordinary site is ungated", 1, sites.count { !it.contains("dsp.temperedActive") })
        }
        // the control: the sibling figure is gated the same way in the same file
        val upper = sitesOf("temperedUpperLiftDb")
        assertEquals(2, upper.size)
        assertEquals(1, upper.count { it.contains("takeIf { dsp.temperedActive }") })
    }
}
