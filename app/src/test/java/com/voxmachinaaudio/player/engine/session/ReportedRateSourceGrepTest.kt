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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pins — Rite of the Reported Rate, G1 (proof artifact (ii) + the
 * INV-RR-1.3 / INV-RR-1.4 pins): `memory/completed/campaign_rite_of_the_reported_rate.md` §6.
 *
 *  - (a) In `PacedStreamingSession.start()`, the record write (`setCurWitness =
 *    uac1Outcome?.witness`) precedes the refused-path throw, and that throw is
 *    discriminated on `witness.verdict ... SetCurWitnessVerdict.Refused` — NEVER on
 *    `succeeded == false`, which UAC2 OPTIONAL also produces. No lie window (INV-RR-1.2).
 *  - (a2) The flat readback and the two UAC1 record fields each have ONE statement-level write
 *    site in `PacedStreamingSession` outside the two `SessionDiagnostics(` windows. LIMITS
 *    (declared, not cured): the pin is line-anchored, so a `;`-joined second assignment, a
 *    single-line `if` / lambda / `.also {}` body, an assignment whose value begins on the line
 *    after the `=`, and an assignment through another receiver (`session.setCurWitness =`) slip past
 *    it; the `this.` and `this@PacedStreamingSession.` forms ARE caught.
 *  - (b) `ClockReadbackHelper.readCurrentRate(` is called exactly once in the UAC2
 *    configurator — the declared asymmetry (no UAC2 re-read loop, INV-RR-1.3).
 *  - (c) Both humanizers call the ONE shared summary (`SetCurRefusalCopy.summarize(`) exactly
 *    once each, and the pre-rite literal lives only in `SetCurRefusalCopy` (INV-RR-1.4).
 *  - (d) The UAC1 configurator issues exactly one `issueSetCurSamplingFrequency(` and
 *    contains no `throw` — delivery belongs to the session (INV-RR-1.3, one SET_CUR per open).
 *  - (e) The Advanced Diagnostics CLOCK section reaches the selector through exactly one call,
 *    `rateWitnessRowFor(diag)`, and the selector itself is invoked only inside that adapter —
 *    the adapter's mapping is exercised by the publisher-chain test, so the call site must not
 *    bypass it. LIMITS (declared, not cured): the pin is a SAME-FILE tripwire, not a global
 *    guarantee. A caller in another file is not scanned; a multi-line `remember(diag) { ... }`
 *    or `derivedStateOf { ... }` wrapper around the call survives it; and a hard-coded
 *    `DiagLine("Rate Witness", ...)` that ignores the adapter's `label` survives it.
 *  - (f) RETIRED at G3 close (campaign §5 G3 row): it counted the four marked tests of
 *    `PacedStreamingSessionTest` that re-ran their own expression and asserted nothing of
 *    production. G3 deleted all four, so there is no marker left to count.
 *
 * The INV-RR ids are the law behind each pin; `charter.E4` is cited only where the record or log is
 * the subject.
 *
 * Mirrors [SessionSetCurUnconditionalSourceGrepTest]'s idiom (comment stripping, whole-file
 * counts, source-order assertions).
 */
class ReportedRateSourceGrepTest {

    /**
     * TA1: reads the comment-stripped `PacedStreamingSession.kt`; asserts the order write-once
     *   (`setCurWitness = uac1Outcome?.witness`) < verdict discriminator
     *   (`as? SetCurWitnessVerdict.Refused`) < the single `SetCurRefusalCopy.rawMessage(` throw
     *   < `sink.notifySetCurResult(`; no throw-shaped token between `configurePostOpen(` and the
     *   write-once; exactly one throw in the delivery window; no `succeeded` discriminator in it;
     *   and `sinkOpened = true` precedes `Uac1StreamConfigurator.configurePostOpen(` in source
     *   (the hoist order pin). Also driven by `PacedStreamingSessionRefusedChainTest` (v)/(viii),
     *   the event-order and throwing-transfer cases, since fixups 9/10; kept as the cheap text
     *   tripwire (Antecessor counsel).
     * TA2: when a USB DAC refuses or never answers the sample-rate request, the refusal record
     *   is present under "Last Witness" and in the dossier once the banner shows, and the next
     *   track start does not meet a DAC still held busy by the failed session. A UAC2 DAC that
     *   stays silent on an optional request is shown no refusal banner.
     * TA3: INV-RR-1.2 (no lie window; the record is written once, before the throw) and
     *   INV-RR-1.1 (fail-closed on a REPORT, refusal discriminated on the verdict); the Ancient
     *   Voice Coda (`memory/completed/campaign_rite_of_the_ancient_voice_coda.md`) R12 (the
     *   `sinkOpened` hoist) and its Invariant 7 (cleanup on a UAC1 throw).
     */
    @Test
    fun `(a) PSS writes the witness before the refused-path throw and discriminates on the verdict, never on succeeded`() {
        val src = stripCommentLines(readSource("engine/session/PacedStreamingSession.kt"))
        val writeIdx = src.indexOf("setCurWitness = uac1Outcome?.witness")
        require(writeIdx >= 0) { "witness write-once site not found" }
        val discriminatorIdx = src.indexOf("as? SetCurWitnessVerdict.Refused", writeIdx)
        require(discriminatorIdx >= 0) { "verdict discriminator not found after the write-once" }
        val throwIdx = src.indexOf("SetCurRefusalCopy.rawMessage(", discriminatorIdx)
        require(throwIdx >= 0) { "refused-path throw not found after the discriminator" }
        val notifyIdx = src.indexOf("sink.notifySetCurResult(setCurSucceeded)", writeIdx)
        require(notifyIdx >= 0) { "notifySetCurResult not found after the write-once" }

        assertTrue("record write must precede the verdict discriminator", writeIdx < discriminatorIdx)
        assertTrue("verdict discriminator must precede the throw", discriminatorIdx < throwIdx)
        assertTrue("the refused-path throw must land before the session is told the SET_CUR result", throwIdx < notifyIdx)

        // The window between the write-once and notifySetCurResult holds exactly one throw,
        // and nothing in it tests `succeeded` to decide it.
        // A throw ADDED before the write-once site would restore the lie window while a later
        // throw still satisfied the ordering above — so pin the count and the position of every
        // raw-message composition in PSS.
        val rawMessageSites = Regex("""SetCurRefusalCopy\.rawMessage\(""").findAll(src).map { it.range.first }.toList()
        assertEquals("exactly one refused-path throw composes the raw message in PSS", 1, rawMessageSites.size)
        assertTrue("no rawMessage( may precede the write-once site", rawMessageSites.single() > writeIdx)
        // Nor may a throw of ANY shape sit between the UAC1 configurator call
        // and the write-once — `throw`, `require(`, `check(`, `error(`, `requireNotNull(`,
        // `checkNotNull(`, `TODO(`, a `!!` assertion, `.getOrThrow()` would all reopen the window
        // without composing a raw message. (A throw inside the callee is pinned separately: the
        // UAC1 configurator contains no `throw` — test (d).)
        val configureIdx = src.indexOf("Uac1StreamConfigurator.configurePostOpen(")
        require(configureIdx in 0 until writeIdx) { "configurePostOpen( must precede the write-once" }
        val hoistIdx = src.indexOf("sinkOpened = true")
        assertTrue(
            "sinkOpened = true must precede configurePostOpen( - a throw before the hoist leaks the native worker",
            hoistIdx in 0 until configureIdx,
        )
        val preWrite = src.substring(configureIdx, writeIdx)
        assertFalse(
            "no throw/require/check/error/requireNotNull/checkNotNull/TODO/!!/getOrThrow may sit " +
                "between configurePostOpen( and the write-once",
            Regex(
                """\bthrow\b|\brequire\(|\bcheck\(|\berror\(|\brequireNotNull\(|\bcheckNotNull\(|\bTODO\(|!!|\.getOrThrow\(""",
            ).containsMatchIn(preWrite),
        )
        val window = src.substring(writeIdx, notifyIdx)
        assertEquals("exactly one throw between the write-once and notifySetCurResult", 1,
            Regex("""\bthrow\b""").findAll(window).count())
        assertEquals("no `succeeded` discriminator in the delivery window (UAC2 OPTIONAL also yields succeeded=false)", 0,
            Regex("""if\s*\(\s*!?\s*(common|uac1Outcome\??)\.succeeded""").findAll(window).count())
        assertEquals("no setCurSucceeded discriminator in the delivery window", 0,
            Regex("""if\s*\(\s*!?\s*setCurSucceeded\b""").findAll(window).count())
    }

    /**
     * TA1: reads the comment-stripped `PacedStreamingSession.kt`; blanks the paren window of
     *   each `SessionDiagnostics(` construction (exactly two) and counts the line-anchored
     *   statement-level assignments of `clockReadbackRateHz`, `setCurWitness` and
     *   `uac1RateSwitchAcceptedHz` outside them (exactly ONE each; the named-argument bindings
     *   inside the windows end with a comma and are not statements); asserts the source holds
     *   the readback feed `clockReadbackRateHz = uac2Outcome?.clockReadbackRateHz ?:
     *   uac1Outcome?.witness?.finalInformativeHz`.
     * TA2: the readback shown in the dossier and the "Rate Witness" line come from one write per
     *   session, so a listener never sees a record that disagrees with the rate the session
     *   actually verified.
     * TA3: INV-RR-1.2 (no lie window, no false verification; the record is written once) and
     *   the Fresh Witness INV-5 (the error snapshot carries what the periodic one carries).
     */
    @Test
    fun `(a2) the flat readback has ONE write site fed by the UAC2 outcome or the witness's final informative read`() {
        val src = stripCommentLines(readSource("engine/session/PacedStreamingSession.kt"))
        assertTrue(src.contains("clockReadbackRateHz = uac2Outcome?.clockReadbackRateHz ?: uac1Outcome?.witness?.finalInformativeHz"))

        // The record and the UAC1 accepted-rate are each written ONCE as a statement. A second
        // `setCurWitness = null` before the error snapshot would erase the record the refusal
        // path just wrote. The windows are the two SessionDiagnostics( constructions, whose
        // named-argument bindings are not statements.
        val outside = blankParenWindows(src, "SessionDiagnostics(", expectedWindows = 2)
        for (field in listOf("setCurWitness", "uac1RateSwitchAcceptedHz", "clockReadbackRateHz")) {
            val statements = Regex(
                """^\s*(?:this(?:@\w+)?\.)?${Regex.escape(field)}\s*=(?!=).*[^,\s]\s*$""",
                RegexOption.MULTILINE,
            ).findAll(outside).count()
            assertEquals("`$field` must have exactly one statement-level assignment in PSS outside SessionDiagnostics(", 1, statements)
        }
    }

    /**
     * TA1: reads the comment-stripped `Uac2StreamConfigurator.kt`; asserts exactly one
     *   `ClockReadbackHelper.readCurrentRate(` call and that `UsbIsoMath.isInformativeReadback(`
     *   precedes the `isClockReadbackMismatch(` check.
     * TA2: a UAC2 DAC is asked for its clock rate once per open -- the listener's track start is
     *   not delayed by a re-read loop -- and an implausible readback is treated as absence, not
     *   as a refusal that stops playback.
     * TA3: INV-RR-1.3 (bounded, declared blocking; no UAC2 re-read loop) and campaign §10
     *   negative scope.
     */
    @Test
    fun `(b) ClockReadbackHelper is called exactly once in the UAC2 configurator - no re-read loop`() {
        val src = stripCommentLines(readSource("engine/session/Uac2StreamConfigurator.kt"))
        assertEquals(1, Regex(Regex.escape("ClockReadbackHelper.readCurrentRate(")).findAll(src).count())
        assertTrue("UAC2 readback passes the plausibility rule before the mismatch check",
            src.indexOf("UsbIsoMath.isInformativeReadback(") in 0 until src.indexOf("isClockReadbackMismatch(clockReadbackRateHz"))
    }

    /**
     * TA1: reads both humanizers (`PlaybackCoordinator.kt`, `SessionCreationDispatcher.kt`) and
     *   asserts exactly one `SetCurRefusalCopy.summarize(` and one `SetCurRefusalCopy.matches(`
     *   call in each; walks the whole main tree and asserts the retained pre-rite literal
     *   ("DAC rejected the sample rate configuration") lives only in `SetCurRefusalCopy.kt`.
     * TA2: whichever route a SET_CUR refusal takes, the E06 banner the listener reads carries
     *   the same one of the three truthful sentences -- no route shows a stale or divergent
     *   wording.
     * TA3: INV-RR-1.4 (copy truth, both paths; both humanizers call the one summary function).
     */
    @Test
    fun `(c) both humanizers call the one shared summary exactly once - the pre-rite literal lives only in SetCurRefusalCopy`() {
        val coordinator = stripCommentLines(readSource("engine/coordinator/PlaybackCoordinator.kt"))
        val dispatcher = stripCommentLines(readSource("engine/session/SessionCreationDispatcher.kt"))
        assertEquals(1, Regex(Regex.escape("SetCurRefusalCopy.summarize(")).findAll(coordinator).count())
        assertEquals(1, Regex(Regex.escape("SetCurRefusalCopy.summarize(")).findAll(dispatcher).count())
        assertEquals(1, Regex(Regex.escape("SetCurRefusalCopy.matches(")).findAll(coordinator).count())
        assertEquals(1, Regex(Regex.escape("SetCurRefusalCopy.matches(")).findAll(dispatcher).count())

        val root = findMainJavaRoot() ?: throw IllegalStateException("app/src/main/java root not found")
        val literal = "DAC rejected the sample rate configuration"
        val holders = root.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { stripCommentLines(it.readText()).contains(literal) }
            .map { it.name }.toList()
        assertEquals("the legacy summary literal must live only in SetCurRefusalCopy.kt", listOf("SetCurRefusalCopy.kt"), holders)
    }

    /**
     * TA1: reads the comment-stripped `Uac1StreamConfigurator.kt`; asserts exactly one
     *   `.issueSetCurSamplingFrequency(`, one `issueGetCurSamplingFrequency(`, zero `throw`, and
     *   none of the UAC2 concepts (`clockSourceId`, `ClockSelector`, `Uac2`, `selector`). Also
     *   driven by `PacedStreamingSessionRefusedChainTest` (vi) and (ix), the terminal-state and
     *   wire-shape cases that run the real configurator (one SET_CUR, no throw out of a refusal),
     *   since fixups 9/10; kept as the cheap text tripwire (Antecessor counsel).
     * TA2: a UAC1 DAC receives exactly one rate request per open, and a refusal produces
     *   exactly one E06 banner.
     * TA3: INV-RR-1.3 (exactly one SET_CUR per open) and the Ancient Voice Coda Invariant 3
     *   (UAC1 / UAC2 version purity).
     */
    @Test
    fun `(d) the UAC1 configurator issues exactly one SET_CUR and never throws`() {
        val src = stripCommentLines(readSource("engine/session/Uac1StreamConfigurator.kt"))
        assertEquals(1, Regex(Regex.escape(".issueSetCurSamplingFrequency(")).findAll(src).count())
        assertEquals(1, Regex(Regex.escape("issueGetCurSamplingFrequency(")).findAll(src).count())
        assertEquals("delivery belongs to the session — the configurator returns REFUSED in-band", 0,
            Regex("""\bthrow\b""").findAll(src).count())
        // Coda Invariant 3 — version purity survives the rewrite.
        for (token in listOf("clockSourceId", "ClockSelector", "Uac2", "selector")) {
            assertEquals("UAC1 configurator must carry no UAC2 concept: '$token'", 0,
                Regex(Regex.escape(token)).findAll(src).count())
        }
    }

    /**
     * TA1: reads the comment-stripped `AdvancedDiagnosticsScreen.kt`; asserts exactly one
     *   non-declaration occurrence of `rateWitnessRowFor(`, that it sits on its own line as
     *   `rateWitnessRowFor(diag)` followed by nothing but whitespace or `?.let {` (a trailing
     *   comment does not satisfy it), and that `selectRateWitnessRow(` appears only as its
     *   declaration and inside the adapter. This establishes only that, in this one file, the
     *   screen reaches the row gate through that single call; it does not establish that the
     *   gate's inputs are true. The gate's inputs are wrong in exactly two declared cases, filed at
     *   `memory/known-issues/defect_slm_collector_republishes_pacing_after_reset.md` and
     *   `memory/known-issues/defect_slm_cleanup_phases_unguarded_skip_reset_session.md`, in which an
     *   earlier session's record shows under the live label; this pin neither detects nor excludes them.
     * TA2: in the ordinary order of events, the line under the label "Rate Witness" in the CLOCK section
     *   never appears for a USB session that is not running, so the listener is not told that
     *   a finished track's sample-rate outcome belongs to the track now playing.
     * TA3: `diag.T3` / `diag.U1` row gate (`diagnostic_surface_charter_decisions.md`, the
     *   `setCurWitnessHistory` entry): the screen reads the published diagnostics through the
     *   one gate and does not re-derive it.
     */
    @Test
    fun `(e) the Advanced Diagnostics CLOCK call site invokes rateWitnessRowFor(diag) exactly once`() {
        val src = stripCommentLines(readSource("ui/screens/AdvancedDiagnosticsScreen.kt"))
        val invocations = Regex(Regex.escape("rateWitnessRowFor(")).findAll(src)
            .filter { !src.substring(0, it.range.first).trimEnd().endsWith("fun") }
            .toList()
        assertEquals("rateWitnessRowFor( is invoked exactly once in the screen source", 1, invocations.size)

        val anchored = Regex(
            """^\s*rateWitnessRowFor\(diag\)\s*(?:\?\.let\s*\{\s*(?:\(label,\s*w\)\s*->)?)?\s*$""",
            RegexOption.MULTILINE,
        ).findAll(src).count()
        assertEquals("the call site is `rateWitnessRowFor(diag)` alone on its line (nothing but `?.let {` after it)", 1, anchored)

        assertEquals(
            "selectRateWitnessRow( appears only as its declaration and inside the adapter",
            2,
            Regex(Regex.escape("selectRateWitnessRow(")).findAll(src).count(),
        )
    }

    // -----------------------------------------------------------------------

    /**
     * Returns [src] with every paren-balanced window opened by [marker] blanked, asserting that
     * exactly [expectedWindows] such windows exist (so a renamed construction cannot make the
     * blanking vacuous).
     */
    private fun blankParenWindows(src: String, marker: String, expectedWindows: Int): String {
        val out = StringBuilder(src)
        var found = 0
        var from = 0
        while (true) {
            val at = src.indexOf(marker, from)
            if (at < 0) break
            val open = at + marker.length - 1
            var depth = 0
            var close = -1
            for (i in open until src.length) {
                if (src[i] == '(') depth++
                if (src[i] == ')') depth--
                if (depth == 0) { close = i; break }
            }
            require(close > open) { "unbalanced $marker window" }
            for (i in open..close) if (out[i] != '\n') out.setCharAt(i, ' ')
            found++
            from = close + 1
        }
        assertEquals("expected $expectedWindows $marker windows in the source", expectedWindows, found)
        return out.toString()
    }

    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/**")) "" else line
        }

    private fun findMainJavaRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }

    private fun readSource(relativePathFromMainJava: String): String {
        val root = findMainJavaRoot() ?: throw IllegalStateException("app/src/main/java root not found")
        val file = File(root, relativePathFromMainJava)
        require(file.exists()) { "source not found: $relativePathFromMainJava" }
        return file.readText()
    }
}
