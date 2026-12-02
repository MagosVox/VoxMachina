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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Doubted Tongue, Gate 2 correction wave (W10, Juris P1) — the WL-PIN-1 caller
 * census of the DSD header probe, pinned by source structure.
 *
 * Campaign: `memory/completed/campaign_rite_of_the_doubted_tongue.md`. Attestation standard:
 * `Doctrine/test_attestation_charter.md`. Idiom:
 * [com.voxmachinaaudio.player.engine.workflow.SummaryDetailSplitSourceGrepTest] (whole-tree
 * census over `app/src/main/java`, comment lines blanked before counting).
 *
 * **Why a census.** The probe's two opt-in seams (`rethrowStructuralReject`,
 * `trustPositiveLabels`) and the bridge's failure sink change the behaviour of EVERY caller
 * that passes them and of none that does not. The rite's invariants (INV-DT-1 byte-identical
 * default; INV-DT-2 the HTTP arm alone withdraws label trust; INV-DT-3 only opted-in callers
 * refuse; G7-P1 only the shared builder helper owns a capturing sink) therefore rest on the
 * exact set of call sites. A new caller — or a seam flag at a new site — must register here;
 * the Conductus spec-grading record (the count of structural throw sites per parser) is
 * likewise pinned so a change re-grades.
 */
class DsdHeaderProbeCallerCensusSourceGrepTest {

    private val mainRoot: File by lazy {
        listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: throw AssertionError("app/src/main/java not found from ${File(".").absolutePath}")
    }

    private val pkg = "com/voxmachinaaudio/player"

    private fun source(relative: String): String = File(mainRoot, "$pkg/$relative").readText()

    /** Blanks comment-only lines (line comments, KDoc body and opener lines) so KDoc mentions never count as code. */
    private fun code(text: String): String = text.lines().joinToString("\n") { line ->
        val t = line.trimStart()
        if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) "" else line
    }

    private fun allMainKotlin(): List<File> =
        mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    private fun relativeOf(file: File): String =
        file.relativeTo(mainRoot).path.replace('\\', '/').removePrefix("$pkg/")

    /** Whole-tree census: relative path → count of [regex] matches in code (comments blanked). */
    private fun census(regex: Regex): Map<String, Int> =
        allMainKotlin().associate { relativeOf(it) to regex.findAll(code(it.readText())).count() }
            .filterValues { it > 0 }

    /** The text of the balanced-parenthesis argument list opening at [openParen]. */
    private fun argumentsAt(text: String, openParen: Int): String {
        var depth = 0
        var i = openParen
        while (i < text.length) {
            when (text[i]) {
                '(' -> depth++
                ')' -> { depth--; if (depth == 0) return text.substring(openParen + 1, i) }
            }
            i++
        }
        throw AssertionError("unbalanced parentheses from index $openParen")
    }

    private val qeb = "engine/queue/QueueEventBridge.kt"
    private val scanner = "data/BitPerfectScanner.kt"

    private fun suspendingProbeBody(qebSrc: String): String {
        val start = qebSrc.indexOf("internal suspend fun tryParseDsdHeaderSuspending(")
        val end = qebSrc.indexOf("private suspend fun openHttpDsdHeaderStream(", start)
        assertTrue("tryParseDsdHeaderSuspending must be delimited", start in 0 until end)
        return qebSrc.substring(start, end)
    }

    /**
     * TA1 (what tested): Censuses `rethrowStructuralReject = true` across every main Kotlin
     *   source (comment lines blanked); asserts exactly four sites — two inside the bridge's
     *   suspending probe (the local arm before the HTTP open, the HTTP arm after it), one
     *   in the bit-perfect scanner's probe call, and one in the playback service's heretical
     *   host witness (added at G3-C, ruling F-G3-4) — and that the two default-calling consumers
     *   (assay label, loudness decoder) each call the probe without the flag, with the reason
     *   for each recorded here.
     * TA2 (user-observable): The playback start paths (both playback modes) and the bit-perfect
     *   filter refuse a malformed DSD file; the format badge and loudness measurement keep
     *   treating such a file exactly as they always did.
     * TA3 (semantics): INV-DT-1 and INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md`; R2
     *   (the scanner opts in; Assay/Loudness are declared absent) as amended by G3-C (the
     *   playback service's heretical host witness opts in so the processing-active mode refuses a
     *   malformed container typed, as the USB lane does); WL-PIN-1.
     */
    @Test
    fun `rethrowStructuralReject is opted in at exactly four sites, and declared absent at two`() {
        val found = census(Regex("""rethrowStructuralReject\s*=\s*true"""))
        assertEquals(
            "exactly two opt-in sites in the bridge, one in the scanner and one in the playback " +
                "service's heretical host witness — a new opt-in registers here",
            mapOf(qeb to 2, scanner to 1, "service/PlaybackService.kt" to 1),
            found,
        )
        val body = code(suspendingProbeBody(source(qeb)))
        val httpOpen = body.indexOf("openHttpDsdHeaderStream(")
        assertTrue("the HTTP header open must be inside the suspending probe", httpOpen >= 0)
        val optIns = Regex("""rethrowStructuralReject\s*=\s*true""").findAll(body).map { it.range.first }.toList()
        assertEquals("both bridge opt-ins live inside the suspending probe", 2, optIns.size)
        assertTrue("one opt-in is the LOCAL arm (before the HTTP open)", optIns.any { it < httpOpen })
        assertTrue("one opt-in is the HTTP arm (after the HTTP open)", optIns.any { it > httpOpen })

        // Declared absent, with the reason each stays on the default (byte-identical, R2):
        val declaredAbsent = mapOf(
            // Reads a format label for the library badge; a malformed file keeps its badge from the tags.
            "audio/assay/AssayDsdFormatLabel.kt" to "assay label is a readout, not a gate",
            // Measures loudness for ReplayGain; a null probe falls to the PCM measurement path as before.
            "data/loudness/LoudnessMeasurementDecoder.kt" to "loudness measurement is not a playback gate",
        )
        for ((relative, reason) in declaredAbsent) {
            val src = code(source(relative))
            assertTrue("$relative must still call the probe ($reason)", Regex("""(?<![A-Za-z])parseDsdHeader\(""").containsMatchIn(src))
            assertFalse("$relative must stay on the default ($reason)", src.contains("rethrowStructuralReject"))
        }
    }

    /**
     * TA1 (what tested): Censuses `trustPositiveLabels = false` across every main Kotlin source
     *   (comment lines blanked); asserts exactly one site, in the bridge's suspending probe,
     *   textually after the HTTP header open (the HTTP arm).
     * TA2 (user-observable): Only a server's content type is doubted; a local file whose label
     *   the Engine itself witnessed is never re-read against its label.
     * TA3 (semantics): INV-DT-2 (the HTTP arm is the SOLE override) and INV-DT-1 of
     *   `campaign_rite_of_the_doubted_tongue.md`.
     */
    @Test
    fun `trustPositiveLabels is withdrawn at exactly one site -- the bridge's HTTP arm`() {
        val found = census(Regex("""trustPositiveLabels\s*=\s*false"""))
        assertEquals("the HTTP arm is the sole override", mapOf(qeb to 1), found)
        val body = code(suspendingProbeBody(source(qeb)))
        val site = Regex("""trustPositiveLabels\s*=\s*false""").find(body)
        assertTrue("the override lives inside the suspending probe", site != null)
        val httpOpen = body.indexOf("openHttpDsdHeaderStream(")
        assertTrue("the HTTP header open must be inside the suspending probe", httpOpen >= 0)
        assertTrue("the override follows the HTTP header open (HTTP arm)", site!!.range.first > httpOpen)
    }

    /**
     * TA1 (what tested): Finds every call of `tryParseDsdHeaderSuspending(` in main sources
     *   (declaration and comments excluded; dot-qualified calls from another class COUNT, so a
     *   cross-class caller cannot escape the census); asserts exactly three, all in the bridge; that
     *   exactly one passes `failureSink =` and that it lies inside `probeDsdHeaderOrRefuse`;
     *   and that the two cold-start sites pass no sink at all (the default).
     * TA2 (user-observable): Only the track the listener started can show a refusal on the
     *   error band; preparing the next track ahead, or skipping to a track, never writes the
     *   error shown for the current one.
     * TA3 (semantics): G7-P1 (cold-start-owned field; the shared helper's capturing sink) and
     *   D6-A of `campaign_rite_of_the_doubted_tongue.md`.
     */
    @Test
    fun `the suspending probe has three callers -- two cold-start sites with the default sink, one helper with a capturing sink`() {
        val callRegex = Regex("""(?<![\w])(?<!fun )tryParseDsdHeaderSuspending\(""")
        val found = census(callRegex)
        assertEquals("all callers live in the bridge", mapOf(qeb to 3), found)
        val src = code(source(qeb))
        val calls = callRegex.findAll(src).map { argumentsAt(src, it.range.last) }.toList()
        assertEquals(3, calls.size)
        val withSink = calls.filter { it.contains("failureSink =") }
        assertEquals("exactly one caller passes a sink", 1, withSink.size)
        assertEquals("the two cold-start sites pass no sink (default)", 2, calls.count { !it.contains("failureSink") })

        val helperStart = src.indexOf("private suspend fun probeDsdHeaderOrRefuse(")
        val helperEnd = src.indexOf("private suspend fun buildPipelineForPrewarm(", helperStart)
        assertTrue(helperStart in 0 until helperEnd)
        val helper = src.substring(helperStart, helperEnd)
        assertTrue("the sink-passing call is the helper's", helper.contains("failureSink = { reason -> refusal = reason }"))
        // G2B: the payload builder names its sink too, at two call sites (cold start and the
        // shared prewarm/immediate-cut helper), so `failureSink =` appears three times in all:
        // the probe helper's capturing sink and the two builder calls (pinned by name in the
        // payload-builder test below).
        assertEquals(
            "`failureSink =` appears exactly three times in the bridge's code - the probe helper " +
                "and the two payload-builder calls",
            3,
            Regex("""failureSink\s*=[^=]""").findAll(src).count(),
        )
    }

    /**
     * TA1 (what tested): Censuses every call of the top-level `parseDsdHeader(` across main
     *   sources (declaration, `tryParseDsdHeader(` and comments excluded); asserts the exact
     *   caller map — assay label, bit-perfect scanner, loudness decoder, playback service, and
     *   two in the bridge (the synchronous local wrapper and the HTTP arm) — six in all.
     * TA2 (user-observable): Every place the Engine decides whether a file is DSD is known and
     *   governed; a new decision point cannot appear without being brought under the same
     *   witness law.
     * TA3 (semantics): WL-PIN-1 (the probe's caller set is law) and INV-DT-1 of
     *   `campaign_rite_of_the_doubted_tongue.md`.
     */
    @Test
    fun `whole-tree census -- parseDsdHeader has exactly six call sites`() {
        val found = census(Regex("""(?<![A-Za-z])(?<!fun )parseDsdHeader\("""))
        assertEquals(
            "a new caller of the DSD header probe must register here",
            mapOf(
                "audio/assay/AssayDsdFormatLabel.kt" to 1,
                scanner to 1,
                "data/loudness/LoudnessMeasurementDecoder.kt" to 1,
                qeb to 2,
                "service/PlaybackService.kt" to 1,
            ),
            found,
        )
        assertEquals(6, found.values.sum())
    }

    /**
     * TA1 (what tested): Counts `.structural(` throw-site factories in the DSF parser, the DFF
     *   parser and the DFF self-witness conversion (comment lines blanked); asserts 13, 32 and
     *   2 respectively.
     * TA2 (user-observable): The set of container defects the Engine refuses as malformed is
     *   fixed and reviewed; a parser change cannot silently widen or narrow what a listener
     *   sees refused.
     * TA3 (semantics): The Conductus spec grading of the G2 Veritas (which parser rejects are
     *   structural per DSF v1.01 / DSDIFF 1.5) and R4 of
     *   `campaign_rite_of_the_doubted_tongue.md` — a change to these counts must re-grade.
     *
     * **Ledger.** G2 graded 13 DSF + 29 DFF + 2 `DsdStreamInfo` sites. G2B (item c) added THREE
     * DFF sites, all post-magic and so structural: the PROP sub-chunk body guard in
     * `readPropBody` (an FS body under 4 bytes, a CHNL body under 2, a CMPR body under 4, or a
     * body beyond a JVM array), the negative PROP sub-chunk size guard in
     * `requireNonNegativeSubSize`, and the generic declared-size guard in the Long-count
     * `readExact`. The DSF parser has NO added site: every one of its reads is a fixed-size
     * header read whose length is a constant, so no declared size can overrun a buffer there.
     */
    @Test
    fun `the structural throw-site record -- DSF 13, DFF 32, self-witness 2`() {
        val structural = Regex("""\.structural\(""")
        assertEquals(13, structural.findAll(code(source("audio/dsd/DsfContainerParser.kt"))).count())
        assertEquals(32, structural.findAll(code(source("audio/dsd/DffContainerParser.kt"))).count())
        assertEquals(2, structural.findAll(code(source("audio/dsd/DsdStreamInfo.kt"))).count())
    }

    /** The brace-balanced body of the first function whose declaration contains [signature]. */
    private fun functionBody(src: String, signature: String): String {
        val start = src.indexOf(signature)
        require(start >= 0) { "function not found: $signature" }
        val open = src.indexOf('{', argumentsEndHint(src, start))
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return src.substring(open, i + 1) }
            }
            i++
        }
        throw AssertionError("unbalanced braces from $signature")
    }

    /** Index at which a signature's parameter list ends (the balanced close of its first paren). */
    private fun argumentsEndHint(src: String, start: Int): Int {
        val paren = src.indexOf('(', start)
        var depth = 0
        var i = paren
        while (i < src.length) {
            when (src[i]) {
                '(' -> depth++
                ')' -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        throw AssertionError("unbalanced parentheses from $start")
    }

    /**
     * TA1 (what tested): Takes the bridge's code (comments blanked), extracts the brace-balanced
     *   body of `buildDsdStreamPayload`, and asserts it contains zero `recordDsdParseFailure(`
     *   calls and exactly nine `failureSink(` reports; then finds every `buildDsdStreamPayload(`
     *   call (the declaration excluded) and asserts there are exactly two and each names
     *   `failureSink =`.
     * TA2 (user-observable): A failed attempt to prepare another track (a server error while
     *   fetching its DSD, or an immediate skip's failed open) can never replace the error shown
     *   for the track the listener is actually starting; each attempt reports only its own
     *   failure.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md` at G2B item (b)
     *   (the shared field's un-isolated writers are sink-routed) and G7-P1 (the field is
     *   cold-start-owned); Logis counterexample 4; WL-PIN-1.
     */
    @Test
    fun `the DSD payload builder reports only through a named sink -- zero direct stamps, nine reports, two named callers`() {
        val src = code(source(qeb))
        val body = functionBody(src, "private fun buildDsdStreamPayload(")
        assertEquals(
            "buildDsdStreamPayload must not stamp the shared field directly",
            0,
            Regex("""recordDsdParseFailure\(""").findAll(body).count(),
        )
        assertEquals(
            "the builder's nine refusal arms (rate, compressed, seven HTTP/positioning) each report through the sink",
            9,
            Regex("""(?<![\w.])failureSink\(""").findAll(body).count(),
        )
        val callRegex = Regex("""(?<![\w])(?<!fun )buildDsdStreamPayload\(""")
        val calls = callRegex.findAll(src).map { argumentsAt(src, it.range.last) }.toList()
        assertEquals("cold start and the shared prewarm/immediate-cut helper", 2, calls.size)
        for (args in calls) {
            assertTrue("every buildDsdStreamPayload call names its sink: $args", args.contains("failureSink ="))
        }
    }

    /**
     * TA1 (what tested): Censuses the bridge's code (comments blanked) for assignments to the
     *   cold-start-owned `lastDsdParseFailure` field and for calls of its guarded writer
     *   `recordDsdParseFailure(`; asserts the field is assigned exactly once repo-wide (inside the
     *   writer) and that the writer has exactly two callers - the probe's clear and the
     *   cold-start sink factory.
     * TA2 (user-observable): The one error shown for a DSD track the listener started comes
     *   only from that track's own start; no stale failure from an earlier or background
     *   attempt can appear in it.
     * TA3 (semantics): INV-DT-3 of `campaign_rite_of_the_doubted_tongue.md` at G2B items (b) and
     *   (d) (the dead unguarded writer is retired; cold start's probe sink and builder sink are
     *   the only writers besides the clear); G7-P1; WL-PIN-1.
     */
    @Test
    fun `lastDsdParseFailure has one assignment and its guarded writer has two callers`() {
        val assignments = census(Regex("""lastDsdParseFailure\s*=[^=]"""))
        assertEquals("one assignment, inside recordDsdParseFailure, in the whole tree", mapOf(qeb to 1), assignments)
        val src = code(source(qeb))
        val writer = functionBody(src, "private fun recordDsdParseFailure(")
        assertTrue("the sole assignment lives inside the guarded writer", writer.contains("lastDsdParseFailure = reason"))
        val callers = Regex("""(?<![\w])(?<!fun )recordDsdParseFailure\(""").findAll(src).count()
        assertEquals(
            "the probe's clear (recordDsdParseFailure(null, ...)) and coldStartFailureSink - no other caller",
            2,
            callers,
        )
        assertFalse(
            "the dead direct-writer parseDsdStreamFromStream must stay retired",
            src.contains("parseDsdStreamFromStream"),
        )
    }
}
