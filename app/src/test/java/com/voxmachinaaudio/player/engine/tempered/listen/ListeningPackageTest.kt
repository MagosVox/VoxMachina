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

package com.voxmachinaaudio.player.engine.tempered.listen

import com.voxmachinaaudio.player.engine.tempered.listen.ListeningPackage.Comparison
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/**
 * TA1: the excerpt picker, level matching, and the blind package (G3c). TA2: a listener's pairs differ only in what is
 * under test, are matched in loudness, never pass 0 dBTP, and say nothing about which is which until the key is
 * opened. TA3: level within 0.1 dB; null pairs byte-identical; file names, sheet and instructions carry no tier,
 * notch, date or design word.
 *
 * [generateFromEnvironment] is the generator itself and runs only when `tempered.listen.in` (a system property) or
 * the `TEMPERED_LISTEN_IN` environment variable names a folder of WAVs; otherwise it is skipped.
 */
class ListeningPackageTest {

    private val renders = TemperedRenderTest()

    private fun tempDir(): File = Files.createTempDirectory("listen").toFile().also { it.deleteOnExit() }

    // ---- the picker ----------------------------------------------------------------------------------------------

    @Test
    fun `the picker takes the window with the most low band and opens at a rising zero crossing of it`() {
        val fs = 44_100
        val seconds = 40
        val x = FloatArray(seconds * fs * 2)
        for (i in 0 until seconds * fs) {
            val t = i.toDouble() / fs
            val bass = if (t in 22.0..32.0) 0.5 * sin(2.0 * PI * 60.0 * t) else if (t in 3.0..8.0) 0.1 * sin(2.0 * PI * 60.0 * t) else 0.0
            val v = (bass + 0.2 * sin(2.0 * PI * 1000.0 * t)).toFloat()
            x[i * 2] = v
            x[i * 2 + 1] = v
        }
        val e = ExcerptPicker.pick(x, 2, fs, seconds = 10.0)
        assertEquals(10 * fs, e.length)
        assertTrue("start ${e.start.toDouble() / fs} s must cover the loud bass from 22 s", e.start >= 22 * fs && e.start <= 22 * fs + fs / 2)
        assertTrue(e.start + e.length <= x.size / 2)
        // A track shorter than the window is taken whole.
        assertEquals(Excerpt(0, 5 * fs), ExcerptPicker.pick(x.copyOf(5 * fs * 2), 2, fs, seconds = 10.0))
    }

    // ---- level matching ------------------------------------------------------------------------------------------

    @Test
    fun `level matching brings both sides to the target within 0 point 1 dB and lowers both together at the ceiling`() {
        val fs = 48_000
        fun tone(amp: Double) = FloatArray(fs * 6) { (amp * sin(2.0 * PI * 220.0 * (it / 2).toDouble() / fs)).toFloat() }
        val a = tone(0.25)
        val b = tone(0.05)
        val ra = LevelMatch.measure(a, 2, fs)
        val rb = LevelMatch.measure(b, 2, fs)
        val m = LevelMatch.match(ra, rb, ra.lufs)
        assertEquals(0.0, m.gainA, 1e-9)
        assertEquals(0.0, m.commonReductionDb, 1e-9)
        val after = LevelMatch.measure(LevelMatch.apply(b, m.gainB), 2, fs)
        assertEquals(ra.lufs!!, after.lufs!!, 0.1)

        // A target 6 dB above A's own peak headroom: both sides come down together, keeping their level difference.
        val loud = LevelMatch.match(ra, rb, ra.lufs!! + 20.0)
        assertTrue(loud.commonReductionDb > 0.0)
        assertEquals(loud.gainA - loud.gainB, m.gainA - m.gainB, 1e-9)
        val peakA = LevelMatch.measure(LevelMatch.apply(a, loud.gainA), 2, fs).truePeakDbtp
        assertTrue("peak $peakA", peakA <= 0.0)
    }

    // ---- the package ---------------------------------------------------------------------------------------------

    private fun writeInput(dir: File, name: String, fs: Int, seconds: Double, channels: Int): File {
        val x = renders.synthetic(fs, seconds, channels)
        return File(dir, name).also { WavIo.write(it, WavIo.Wav(fs, channels, x)) }
    }

    private fun check(out: File, expectedPairs: Int) {
        val names = out.list()!!.sorted()
        val pairFile = Regex("pair_\\d\\d_[AB]\\.wav")
        assertEquals(expectedPairs * 2, names.count { pairFile.matches(it) })
        assertEquals(listOf("instructions.md", "key.json", "ratings.csv"), names.filter { !pairFile.matches(it) })

        // Nothing but numbers in the file names; nothing that names a tier, notch, design or date in the sheet or the instructions.
        val banned = Regex("tier|notch|dry|synth|shap|lift|gentle|post|filter|elliptic|\\bT[123]\\b|\\b60 ?dB|\\b40 ?dB|2026|sub-?octave", RegexOption.IGNORE_CASE)
        for (n in names.filter { it != "key.json" }) {
            assertFalse("file name $n", banned.containsMatchIn(n))
        }
        for (n in listOf("ratings.csv", "instructions.md")) {
            val text = File(out, n).readText()
            assertFalse("$n leaks: ${banned.find(text)?.value}", banned.containsMatchIn(text))
        }
        val rows = File(out, "ratings.csv").readLines()
        assertEquals("pair,preference_A_B_or_same,confidence_1_to_5,notes", rows[0])
        assertEquals((1..expectedPairs).map { "%02d,,,".format(it) }, rows.drop(1))

        val key = Json.parseToJsonElement(File(out, "key.json").readText()).jsonObject
        val pairs = key["pairs"]!!.jsonArray.map { it.jsonObject }
        assertEquals(expectedPairs, pairs.size)
        for (p in pairs) {
            val n = p["pair"]!!.jsonPrimitive.content
            val a = WavIo.read(File(out, "pair_${n}_A.wav"))
            val b = WavIo.read(File(out, "pair_${n}_B.wav"))
            val raw = File(out, "pair_${n}_A.wav").readBytes().toString(Charsets.ISO_8859_1) + File(out, "pair_${n}_B.wav").readBytes().toString(Charsets.ISO_8859_1).take(60)
            assertFalse("a WAV carries the track name", raw.contains("synth", ignoreCase = true) || raw.contains("track"))
            val la = LevelMatch.measure(a.samples, a.channels, a.sampleRateHz)
            val lb = LevelMatch.measure(b.samples, b.channels, b.sampleRateHz)
            val ceiling = LevelMatch.CEILING_DBTP + 1e-3 // the float word's rounding on write
            assertTrue("pair $n peaks ${la.truePeakDbtp} ${lb.truePeakDbtp}", la.truePeakDbtp <= ceiling && lb.truePeakDbtp <= ceiling)
            val kind = p["kind"]!!.jsonPrimitive.content
            if (kind.startsWith("null")) {
                assertArrayEquals("null pair $n", File(out, "pair_${n}_A.wav").readBytes(), File(out, "pair_${n}_B.wav").readBytes())
            } else {
                assertTrue("pair $n differs", !a.samples.contentEquals(b.samples))
                assertEquals("pair $n level", la.lufs!!, lb.lufs!!, 0.1)
            }
            assertEquals(a.frames, b.frames)
        }
    }

    @Test
    fun `a three-pair dry run on a synthetic WAV writes a complete, level-matched, blind package`() {
        val dir = tempDir()
        val input = writeInput(dir, "song_one.wav", 44_100, 6.0, 2)
        val out = File(dir, "out")
        ListeningPackage.build(listOf(input), out, comparisons = listOf(Comparison.DRY_VS_T1, Comparison.T1_VS_T12, Comparison.NULL), excerptSeconds = 3.0)
        check(out, 3)
        // The same seed writes the same package.
        val again = File(dir, "again")
        ListeningPackage.build(listOf(input), again, comparisons = listOf(Comparison.DRY_VS_T1, Comparison.T1_VS_T12, Comparison.NULL), excerptSeconds = 3.0)
        for (n in out.list()!!) assertArrayEquals(n, File(out, n).readBytes(), File(again, n).readBytes())
    }

    @Test
    fun `the full four-comparison package for two tracks of different rates and channel counts`() {
        val dir = tempDir()
        val a = writeInput(dir, "one.wav", 48_000, 5.0, 2)
        val b = writeInput(dir, "two.wav", 44_100, 4.0, 1)
        val out = File(dir, "out")
        ListeningPackage.build(listOf(a, b), out, excerptSeconds = 2.5)
        check(out, 2 * Comparison.entries.size)
        val key = Json.parseToJsonElement(File(out, "key.json").readText()).jsonObject
        val kinds = key["pairs"]!!.jsonArray.map { (it as JsonObject)["kind"]!!.jsonPrimitive.content }
        assertEquals(Comparison.entries.map { it.kind }.sorted(), kinds.distinct().sorted())
        assertEquals(2, kinds.count { it.startsWith("null") })
        assertTrue(key["pairs"]!!.jsonArray.all { abs((it as JsonObject)["gainA_db"]!!.jsonPrimitive.double) < 60.0 })
    }

    @Test
    fun `a comparison whose sides render identically is left out and recorded, never played as a hidden null`() {
        val dir = tempDir()
        val fs = 44_100
        // No band below the corner: synthesis has nothing to divide, so tier 2 resolves to nothing and every comparison
        // that differs only by tier 2 renders identically.
        val x = FloatArray(fs * 4 * 2) { (0.2 * sin(2.0 * PI * 1000.0 * (it / 2).toDouble() / fs)).toFloat() }
        val input = File(dir, "plain.wav").also { WavIo.write(it, WavIo.Wav(fs, 2, x)) }
        val out = File(dir, "out")
        ListeningPackage.build(listOf(input), out, excerptSeconds = 2.0)
        val key = Json.parseToJsonElement(File(out, "key.json").readText()).jsonObject
        val skipped = key["skipped_identical"]!!.jsonArray.map { (it as JsonObject)["kind"]!!.jsonPrimitive.content }
        assertTrue("skipped $skipped", skipped.containsAll(listOf(Comparison.T1_VS_T12.kind)))
        assertFalse(skipped.contains(Comparison.NULL.kind))
        // What is played: every comparison not skipped, each one audibly different (check asserts it), plus the null.
        check(out, Comparison.entries.size - skipped.size)
        assertTrue(key["skipped_unmeasurable"]!!.jsonArray.isEmpty())
    }

    // ---- the generator -------------------------------------------------------------------------------------------

    /**
     * `gradlew :app:testDebugUnitTest --tests '*ListeningPackageTest.generateFromEnvironment'` with
     * `TEMPERED_LISTEN_IN=C:\t\listen\in` (and optionally `TEMPERED_LISTEN_OUT`, default `C:\t\listen\out`) in the
     * environment, or `-Dtempered.listen.in=` forwarded to the test JVM. Skipped when neither names a folder.
     */
    @Test
    fun generateFromEnvironment() {
        val inDir = System.getProperty("tempered.listen.in") ?: System.getenv("TEMPERED_LISTEN_IN")
        assumeTrue("no listening input folder named", !inDir.isNullOrBlank())
        val outDir = System.getProperty("tempered.listen.out") ?: System.getenv("TEMPERED_LISTEN_OUT") ?: "C:\\t\\listen\\out"
        val inputs = File(inDir!!).listFiles { f -> f.isFile && f.name.endsWith(".wav", ignoreCase = true) }!!.sortedBy { it.name }
        assertTrue("no .wav in $inDir", inputs.isNotEmpty())
        ListeningPackage.build(inputs, File(outDir), log = { println("listen: $it") })
        println("listen: package written to $outDir (${inputs.size} tracks)")
    }
}
