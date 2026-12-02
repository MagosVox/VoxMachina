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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Released Measure, G3a: source pins for what no JVM path can show behaviourally. Plain JVM, no Robolectric;
 * each pin reads the production source with comment lines blanked and checks structure, never a line number, so it
 * survives drift. Each carries a positive control: a planted good text must pass and a planted bad one must fail, so the
 * pin cannot be satisfied by a regex that matches nothing.
 *
 * Idiom: `LoudnessMeasurementDecoderReleasedMeasureTest`'s source pin and `DsdDecimatorConstructionCensusSourceGrepTest`.
 *
 * What these pin: I20a (the playback resolver is untouched: it never names the pool), that every blocking open the
 * decoder and the assay make sits inside a bounded call, and the DSD arm's wiring of I21 (the loop reads the bounded
 * source, whose split close is the decimator's `closeByteSource` and `closeDecimator`, with no direct decimator close).
 */
class ReleasedMeasureG3aSourcePinsTest {

    private val root: File = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    private fun code(rel: String): String =
        File(root, "com/voxmachinaaudio/player/$rel").readLines()
            .filterNot { it.trimStart().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
            .joinToString("\n")

    /**
     * The spans `[start, end)` of every call of [name] with a trailing lambda: from the call keyword to the closing brace
     * of that lambda, found by balancing parentheses (the argument list) then braces. A declaration (`fun name`) is not a
     * call.
     */
    private fun callSpans(src: String, name: String): List<IntRange> {
        val spans = mutableListOf<IntRange>()
        var from = 0
        while (true) {
            val i = src.indexOf(name, from)
            if (i < 0) break
            from = i + name.length
            if (i >= 4 && src.substring(i - 4, i) == "fun ") continue
            if (i > 0 && (src[i - 1].isLetterOrDigit() || src[i - 1] == '_')) continue
            var p = src.indexOf('(', from)
            if (p < 0) continue
            var depth = 0
            var j = p
            while (j < src.length) {
                if (src[j] == '(') depth++ else if (src[j] == ')') { depth--; if (depth == 0) break }
                j++
            }
            var k = j + 1
            while (k < src.length && src[k].isWhitespace()) k++
            if (k >= src.length || src[k] != '{') continue
            var bd = 0
            var e = k
            while (e < src.length) {
                if (src[e] == '{') bd++ else if (src[e] == '}') { bd--; if (bd == 0) break }
                e++
            }
            spans += i..e
        }
        return spans
    }

    /** Offsets of every call of [token] (a regex) in [src] that is not a declaration. */
    private fun callSites(src: String, token: Regex): List<Int> =
        token.findAll(src).map { it.range.first }.filter { i -> !(i >= 4 && src.substring(i - 4, i) == "fun ") }.toList()

    private fun outside(src: String, sites: List<Int>, spans: List<IntRange>) = sites.filter { s -> spans.none { s in it } }

    // TA1: STRUCTURAL. Reads AndroidPlaybackSourceResolver.kt with comments blanked and asserts it names none of
    //      BoundedCallPool, BoundedOutcome, BoundedPcmFloatSource, BoundedCallException, discardUnstartedPipeline or
    //      AbandonToken, and imports nothing from data.loudness. Positive control: the same checks flag a planted file
    //      that names the pool.
    // TA2: playback opens exactly as it did before the rite: the Engine's own open path gains no ceiling, no pool and no
    //      new failure mode; the bound sits at the measurement callers only.
    // TA3: I20a (playback's open path is unchanged, pinned in the source).
    @Test
    fun `the playback resolver does not reference the bounded-call machinery`() {
        val banned = listOf(
            "BoundedCallPool", "BoundedOutcome", "BoundedPcmFloatSource", "BoundedCallException",
            "discardUnstartedPipeline", "AbandonToken",
        )
        fun violations(text: String) = banned.filter { text.contains(it) } +
            (if (text.contains("player.data.loudness")) listOf("import of data.loudness") else emptyList())

        assertTrue("positive control", violations("import x.BoundedCallPool\nval p = BoundedCallPool.shared").isNotEmpty())
        assertTrue("positive control (package)", violations("import com.voxmachinaaudio.player.data.loudness.Foo").isNotEmpty())
        assertTrue("negative control", violations("class Clean { fun probeMimeType() = 1 }").isEmpty())

        val resolver = code("engine/workflow/AndroidPlaybackSourceResolver.kt")
        assertTrue("the resolver file is non-trivial", resolver.length > 2_000)
        assertEquals("the playback resolver must not reference the bounded-call machinery", emptyList<String>(), violations(resolver))
    }

    // TA1: STRUCTURAL. In LoudnessMeasurementDecoder.kt (comments blanked) every call on the resolver (`resolver.xxx(`),
    //      every parseDsdHeader( and every chooseDsdByteSource( call lies inside an openBounded { ... } span, and there
    //      are exactly four such spans' worth of work: the MIME probe, the pipeline builders, the header parse and the
    //      byte-source open. Positive control: a planted call outside a span is reported and one inside is not.
    // TA2: no blocking open of the measurement can be added, or moved out of its bound, without this failing; a provider
    //      that never answers can hold no scan thread.
    // TA3: I20 (every blocking open of the decoder is one bounded call).
    @Test
    fun `every open the loudness decoder makes sits inside a bounded call`() {
        val good = "val m = openBounded<String?>(\"a\", n) { resolver.probeMimeType(u, m) }"
        val bad = "val m = resolver.probeMimeType(u, m)\nval n = openBounded<String?>(\"a\", n) { 1 }"
        val sites = Regex("""\bresolver\.\w+\(|(?<!fun )\bparseDsdHeader\(|\bchooseDsdByteSource\(""")
        assertEquals(0, outside(good, callSites(good, sites), callSpans(good, "openBounded")).size)
        assertEquals(1, outside(bad, callSites(bad, sites), callSpans(bad, "openBounded")).size)

        val decoder = code("data/loudness/LoudnessMeasurementDecoder.kt")
        val spans = callSpans(decoder, "openBounded")
        val all = callSites(decoder, sites)
        assertTrue("the decoder makes resolver and DSD opens at all", all.size >= 5)
        assertEquals(
            "an open outside openBounded: " + outside(decoder, all, spans).map { decoder.substring(it, minOf(decoder.length, it + 60)) },
            0, outside(decoder, all, spans).size,
        )
        assertTrue("one bounded call per open site (probe, pipeline, header, byte source)", spans.size >= 4)
        assertTrue("the bound is the injected pool", decoder.contains("calls.call("))
    }

    // TA1: STRUCTURAL. In AssayDecodeDriver.kt (comments blanked) the `openPipeline()` call and the
    //      AssayDsdFormatLabel.derive( call each lie inside a `calls.call` span. Positive control as above.
    // TA2: the assay's opens cannot hold the governor's assay slot: both are bounded.
    // TA3: I20, I22 (every assay open is bounded, so every assay reaches its finally).
    @Test
    fun `the assay's pipeline open and DSD header probe sit inside a bounded call`() {
        val sites = Regex("""(?<!fun )\bopenPipeline\(\)|\bAssayDsdFormatLabel\.derive\(""")
        val good = "val b = calls.call<P?>(c, f) { openPipeline() }"
        val bad = "val b = openPipeline()\ncalls.call<P?>(c, f) { 1 }"
        assertEquals(0, outside(good, callSites(good, sites), callSpans(good, "calls.call")).size)
        assertEquals(1, outside(bad, callSites(bad, sites), callSpans(bad, "calls.call")).size)

        val assay = code("audio/assay/AssayDecodeDriver.kt")
        val spans = callSpans(assay, "calls.call")
        val all = callSites(assay, sites)
        assertEquals("the pipeline open and the DSD header probe", 2, all.size)
        assertEquals(
            "an assay open outside calls.call: " + outside(assay, all, spans).map { assay.substring(it, minOf(assay.length, it + 60)) },
            0, outside(assay, all, spans).size,
        )
    }

    // TA1: STRUCTURAL. In the decoder's DSD arm (comments blanked): runAccumulationLoop receives `boundedSource` as its
    //      source, the bounded source is built over the decimator source with closeUnblock = decimatorSource::closeByteSource
    //      and closeLast = decimatorSource::closeDecimator, the loop's quiesce and the trailing close both call
    //      boundedSource.close(), and the decimator source is never closed directly (no decimatorSource.close()).
    //      Positive control: a planted direct close is flagged.
    // TA2: a stalled DSD read can be abandoned without freeing the native decimator under it, and no caller path closes it
    //      behind the bounded source's back.
    // TA3: I21 (a blocked DSD read releases the scan), the close rule's wiring.
    @Test
    fun `the DSD arm reads and closes through the bounded source and never closes the decimator directly`() {
        val direct = Regex("""\bdecimatorSource\.close\(\)""")
        assertTrue("positive control", direct.containsMatchIn("try { decimatorSource.close() } catch (_: Exception) {}"))
        assertFalse("negative control", direct.containsMatchIn("boundedSource.close()"))

        val decoder = code("data/loudness/LoudnessMeasurementDecoder.kt")
        assertFalse("the decimator source is never closed directly", direct.containsMatchIn(decoder))
        assertTrue(Regex("""BoundedPcmFloatSource\(\s*inner\s*=\s*decimatorSource""").containsMatchIn(decoder))
        assertTrue(Regex("""closeUnblock\s*=\s*decimatorSource::closeByteSource""").containsMatchIn(decoder))
        assertTrue(Regex("""closeLast\s*=\s*decimatorSource::closeDecimator""").containsMatchIn(decoder))
        assertTrue(
            "the loop reads the bounded source",
            Regex("""runAccumulationLoop\(\s*boundedSource\s*,""").containsMatchIn(decoder),
        )
        assertEquals("the loop's quiesce and the trailing close", 2, Regex("""\bboundedSource\.close\(\)""").findAll(decoder).count())
    }
}
