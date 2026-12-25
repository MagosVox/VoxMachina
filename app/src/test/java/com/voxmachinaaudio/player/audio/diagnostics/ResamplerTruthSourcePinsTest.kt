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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.ui.screens.dsp.modeExplanation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Even Interval G2: source pins on the truth surfaces, by whole-of-main sweep (not a curated subset), comment
 * lines excluded where the pin is about code and string literals included where it is about words.
 */
class ResamplerTruthSourcePinsTest {

    private val mainRoot: File = listOf(File("app/src/main"), File("src/main")).first { it.isDirectory }
    private val javaRoot = File(mainRoot, "java")
    private val kotlinFiles: List<File> by lazy { javaRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
    private fun read(rel: String): String = File(javaRoot, "com/voxmachinaaudio/player/$rel").readText().replace("\r\n", "\n")
    private fun codeLines(text: String): List<String> =
        text.lineSequence().filterNot { it.trimStart().let { l -> l.startsWith("*") || l.startsWith("//") || l.startsWith("/*") } }.toList()

    // TA1: ResamplerConfiguration is constructed in exactly ONE file -- its own (the `of` builder: two construction sites, the described and the undescribed): no other file under app/src/main
    //   contains `ResamplerConfiguration(` as a constructor call. (Before G2 three literal builders -- SessionCreationDispatcher, HereticalSessionFactory, the engine's seed -- each wrote 8192 taps,
    //   Blackman-Harris and 0.95 by hand.) None of `8192`, `"Blackman-Harris"`, `0.95` remains as a literal in SessionFactory, SessionCreationDispatcher or HereticalSessionFactory (code lines).
    // TA2: a figure on the card is derived from the built resampler, so a literal cannot outlive its kernel.
    // TA3: ResamplerConfiguration.of is the one builder (campaign section 2.4); Law: no literal figure of a retired kernel.
    @Test
    fun `the three literal builders are gone and no retired-kernel literal remains in the session builders`() {
        val ctor = Regex("""(?<!class )\bResamplerConfiguration\(""")
        val offenders = kotlinFiles.filter { it.name != "ResamplerConfiguration.kt" }
            .filter { f -> codeLines(f.readText()).any { ctor.containsMatchIn(it) } }
            .map { it.name }
        assertEquals("constructor calls outside ResamplerConfiguration.kt", emptyList<String>(), offenders)

        val own = codeLines(File(javaRoot, "com/voxmachinaaudio/player/audio/diagnostics/ResamplerConfiguration.kt").readText())
            .count { ctor.containsMatchIn(it) }
        assertEquals("the one file builds the configuration at its two sites", 2, own)

        for (rel in listOf("engine/session/SessionFactory.kt", "engine/session/SessionCreationDispatcher.kt", "heretical/session/HereticalSessionFactory.kt")) {
            val code = codeLines(read(rel))
            for (lit in listOf("8192", "\"Blackman-Harris\"", "0.95")) {
                assertFalse("$rel still carries the literal $lit", code.any { it.contains(lit) })
            }
        }
        // the control that the sweep reads the right tree
        assertTrue(kotlinFiles.any { it.name == "SessionCreationDispatcher.kt" })
    }

    /** Kotlin string concatenation across lines (`" +\n "`) joined, and runs of whitespace collapsed: a phrase split over two literals is still the phrase. */
    private fun normalised(text: String): String =
        text.replace("\r\n", "\n").replace(Regex("\"\\s*\\+\\s*\n\\s*\""), "").replace(Regex("\\s+"), " ")

    // TA1: the false phrases are gone from every Kotlin file under app/src/main (string literals included, with `" +\n "` concatenation joined first, so "perceptually " / "transparent" split over two literals is still found):
    //   "beyond 120 dB", "150 dB stopband is lossless", "8192-tap", "8,192 taps", "Blackman-Harris", "92 dB", "drums snap harder", and "Meridian" other than the codec name "Meridian Lossless Packing"; and
    //   "perceptually transparent" within 300 CHARACTERS of any mention of the resampler. THE LIMIT, stated: a transparency claim farther than 300 characters (roughly three lines of Codex prose) from a word starting "resampl" is
    //   not this pin's subject and slips it -- the tier's own definition says "transparent" about other things and is outside; the ONE exempted sentence is the convolver paragraph's "an arbitrary user-supplied filter is perceptually transparent" (named in the code). The control: the sweep finds the resampler Codex paragraph ("libsoxr"),
    //   and a synthetic split phrase is caught (the normaliser's own mutation test below).
    // TA2: the Codex and the pickers do not promise what the resampler is not measured to deliver.
    // TA3: campaign section 2.3 (re-enumerated by grep, not by memory); L4 "what is claimed is what is measured".
    @Test
    fun `the banned false phrases remain nowhere in main`() {
        val banned = listOf("beyond 120 dB", "150 dB stopband is lossless", "8192-tap", "8,192 taps", "Blackman-Harris", "92 dB", "drums snap harder")
        var sawLibsoxr = false
        for (f in kotlinFiles) {
            val text = normalised(f.readText())
            if (text.contains("libsoxr")) sawLibsoxr = true
            for (b in banned) assertFalse("${f.name} contains '$b'", text.contains(b, ignoreCase = true))
            assertFalse("${f.name} names Meridian outside the codec", Regex("Meridian(?! Lossless Packing)").containsMatchIn(text))
            var from = 0
            while (true) {
                val i = text.indexOf("perceptually transparent", from, ignoreCase = true)
                if (i < 0) break
                // the one lawful use: the convolver paragraph's "cannot prove an arbitrary user-supplied filter is perceptually transparent" (about a user's filter, not the resampler)
                if (text.substring(maxOf(0, i - 60), i).contains("user-supplied filter is")) { from = i + 1; continue }
                val near = text.substring(maxOf(0, i - 300), minOf(text.length, i + 324))
                assertFalse("${f.name} calls the resampler perceptually transparent: ...${near.take(200)}...", near.contains("esampl", ignoreCase = true))
                from = i + 1
            }
        }
        assertTrue("the sweep reaches the resampler Codex paragraph", sawLibsoxr)
    }

    // TA1: the normaliser sees through concatenation: the text `"The resampler is perceptually " +<newline>    "transparent."` normalises to a string containing the phrase, which the unnormalised search would have missed; whitespace runs collapse.
    // TA2/TA3: the banned-phrase sweep's own mutation test (a phrase split across literals cannot slip it).
    @Test
    fun `a phrase split across concatenated literals is still seen`() {
        val raw = "val t = \"The resampler is perceptually \" +\n        \"transparent.\""
        assertFalse(raw.contains("perceptually transparent"))
        assertTrue(normalised(raw).contains("perceptually transparent"))
    }

    /** The Codex cost pin's predicate: the list of what the cost passage gets wrong (empty when it says the measured figures and confesses the excess). [codex] is the normalised source. */
    private fun codexCostViolations(codex: String): List<String> {
        val bad = ArrayList<String>()
        val m = Regex("""costs about ([0-9.]+) to ([0-9.]+) times what VHQ costs""").find(codex) ?: return listOf("no cost sentence")
        if (m.groupValues[1].toDoubleOrNull() != 0.98) bad.add("low end ${m.groupValues[1]} is not the lowest median of record, 0.98 (E0 0.975)")
        if (m.groupValues[2].toDoubleOrNull() != 1.10) bad.add("high end ${m.groupValues[2]} is not the highest median of record, 1.10 (E1 1.102)")
        if (!codex.contains("(the median of each mode across the measured pairs, on one device)")) bad.add("the range is not said to be per-mode medians on one device")
        if (!codex.contains(CODEX_EXCESS_CLAUSE)) bad.add("the excess clause / confession is missing")
        return bad
    }

    private val CODEX_EXCESS_CLAUSE = "in three modes the median exceeds VHQ’s cost, and in every mode some pairs do; the Engine records this excess and does not conceal it"

    /** Hand literals: the device medians of record (the G8 run of 2026-11-09 on the Surpassing Measure resampler, tools/resampler_bench/device_cost_2026-11-09/: E0 0.975, E1 1.102, E2 1.062, E3 1.067, rounded to two places) and its counts above 1.0 (106 / 174 / 141 / 198 of 272). */
    private val PICKER_COST_SENTENCE = mapOf(
        ResamplerFilterMode.MATHEMATICAL to "its cost is about 0.98 times VHQ’s at the median, on one device, and above VHQ’s on 106 of the 272 pairs.",
        ResamplerFilterMode.MINIMUM_PHASE to "its cost is about 1.10 times VHQ’s at the median, on one device, and above VHQ’s on 174 of 272 rate pairs.",
        ResamplerFilterMode.APODIZING to "Its cost is about 1.06 times VHQ’s at the median, on one device, and above VHQ’s on 141 of 272 rate pairs.",
        ResamplerFilterMode.BRICKWALL to "It is held as Mathematical is held. Its cost is about 1.07 times VHQ’s at the median, on one device, and above VHQ’s on 198 of 272 rate pairs.",
    )

    /** The declaration each minimum-phase mode's base explanation must END with. */
    private val PICKER_DECLARATION_END = mapOf(
        ResamplerFilterMode.MINIMUM_PHASE to "its −3 dB point and its phase deviation as measured.",
        ResamplerFilterMode.APODIZING to "its −3 dB point and its phase deviation, as measured.",
    )

    /**
     * The picker cost pins' predicate over the four base explanations: what they get wrong (empty when every mode states its own cost with the hand literals, BRICKWALL keeps
     * "It is held as Mathematical is held." as its own sentence before its cost, and the two minimum-phase modes END with their "as measured." declaration, after their cost).
     */
    private fun pickerCostViolations(texts: Map<ResamplerFilterMode, String>): List<String> {
        val bad = ArrayList<String>()
        for ((mode, sentence) in PICKER_COST_SENTENCE) {
            val text = texts.getValue(mode)
            val at = text.indexOf(sentence)
            if (at < 0) bad.add("${mode.name}: its own cost sentence '$sentence' is missing")
            if (text.contains("1.1 to 1.2")) bad.add("${mode.name}: the G1-B range 1.1 to 1.2")
            val decl = PICKER_DECLARATION_END[mode] ?: continue
            if (!text.endsWith(decl)) bad.add("${mode.name}: the base explanation does not END with its declaration '$decl'")
            if (at >= 0 && text.indexOf(decl) >= 0 && at > text.indexOf(decl)) bad.add("${mode.name}: the cost sentence comes after the declaration")
        }
        return bad
    }

    // TA1: (re-bound at G1-C to the AFTER measurement: the G1-B premise "never faster than VHQ" is false by measurement -- MATHEMATICAL's device median is 0.954, and 0.975 on the Surpassing Measure resampler, G8 2026-11-09.) codexCostViolations is EMPTY on
    //   the Codex: it says the cascade costs "about <a> to <b> times what VHQ costs" with a = 0.98 and b = 1.10 EXACTLY (hand literals: the extremes of the four per-mode device medians of record,
    //   E0 0.975 -> 0.98, E1 1.102 -> 1.10; E2 1.062 and E3 1.067 lie between), names them "the median of each mode ... on one device", and carries "in three modes the median exceeds VHQ’s cost,
    //   and in every mode some pairs do; the Engine records this excess and does not conceal it" (619 cells above 1.0: E0 106 / E1 174 / E2 141 / E3 198, G8 2026-11-09).
    //   pickerCostViolations is EMPTY on the four base explanations (modeExplanation(mode) with no figures): each contains its OWN cost sentence exactly (the last G1-C wave's wording) --
    //   MATHEMATICAL "its cost is about 0.98 ... on 106 of the 272 pairs.", MINIMUM_PHASE "its cost is about 1.10 ... on 174 of 272 rate pairs.", APODIZING "Its cost is about 1.06 ... on 141 of
    //   272 rate pairs.", BRICKWALL "It is held as Mathematical is held. Its cost is about 1.07 ... on 198 of 272 rate pairs." (the held-as clause its own sentence); none says "1.1 to 1.2"; and
    //   MINIMUM_PHASE and APODIZING END with their "phase deviation(,) as measured." declaration, the cost sentence before it. With per-pair figures supplied, modeExplanation(MINIMUM_PHASE /
    //   APODIZING, f) ends "as measured. " + f (f = the production line "For the pair that plays, these figures are unmeasured."): the figures line follows the declaration directly.
    // TA2: a listener is told the true cost of the filter they pick, for that filter -- not the old 1.1-1.2, not one mode's cost under another's name, not a bare "0.98" reading as "always cheaper"
    //   while 619 pair-mode cells cost more; and the per-pair figures line ("these figures are unmeasured", or the measured ripple) reads as the continuation of the declaration it belongs to, not
    //   as a remark about the cost (the defect a fresh Linguistica found when the cost sentence sat last).
    // TA3: CodexScreen resampler article; ResamplerSubSection.modeExplanation / modeExplanationBase; invariant I-C4 (cost measured on the G8, medians and counts per mode); Linguistica P1 Option A
    //   (§11.51: every mode states its own cost); L4 "what is claimed is what is measured"; PEER PARITY IS THE FLOOR -- the excess is confessed while it stands.
    @Test
    fun `the Codex states the measured cost relation to VHQ and confesses the excess`() {
        val codex = normalised(read("ui/screens/CodexScreen.kt")).replace("\\u2019", "’")
        assertEquals("Codex cost passage", emptyList<String>(), codexCostViolations(codex))
        val base = ResamplerFilterMode.entries.associateWith { normalised(modeExplanation(it)) }
        assertEquals("picker cost sentences", emptyList<String>(), pickerCostViolations(base))
        for (mode in listOf(ResamplerFilterMode.MINIMUM_PHASE, ResamplerFilterMode.APODIZING)) {
            val withFigures = modeExplanation(mode, "For the pair that plays, these figures are unmeasured.")
            assertTrue("${mode.name}: the figures line follows the declaration: $withFigures",
                withFigures.endsWith("as measured. For the pair that plays, these figures are unmeasured."))
        }
    }

    // TA1: POSITIVE CONTROL that RUNS the two predicates above on planted texts and sees each fail (the real texts give none, the test above, so each failure is the planted defect's):
    //   (i) the Codex passage with the G1-B range "1.1 to 1.2" -> both ends reported; (ii) the right range with the confession cut off; (iii) the first G1-C clause ("in three modes the median exceeds
    //   VHQ’s, in every mode some pairs do, and the Engine records ..."); (iv) MINIMUM_PHASE's cost sentence BORROWING Mathematical's figures (0.98 / 106); (v) MINIMUM_PHASE, and separately
    //   APODIZING, with its cost sentence moved AFTER the declaration (the order the fresh Linguistica flagged); (vi) BRICKWALL with "held as Mathematical is held; its cost" (the held-as clause folded into the cost sentence).
    // TA2: guards the cost pins from passing blind: a listener could otherwise be shown the old 1.1-1.2 range, a cost with no confession of the 619 cells above VHQ, one mode's cost under another's
    //   name, or a cost sentence that leaves "these figures are unmeasured" reading as the cost -- while the pins read green.
    // TA3: the PositiveControl_ precedent; Logis P2-2 / P2-6 (§11.51: a control runs the pin's own predicate; its TA2 states the protection it guards).
    @Test
    fun `positive control - the cost pins reject the old range, a missing confession, a borrowed figure and a cost after the declaration`() {
        val good = normalised(read("ui/screens/CodexScreen.kt")).replace("\\u2019", "’")
        assertEquals(emptyList<String>(), codexCostViolations(good))
        val oldRange = good.replace("costs about 0.98 to 1.10 times", "costs about 1.1 to 1.2 times")
        assertEquals("(i) the old range is caught at both ends: ${codexCostViolations(oldRange)}", 2, codexCostViolations(oldRange).count { it.contains(" end ") })
        assertTrue("(ii) a missing confession", codexCostViolations(good.replace(CODEX_EXCESS_CLAUSE, "in three modes the median exceeds VHQ’s cost")).isNotEmpty())
        assertTrue("(iii) the first G1-C clause", codexCostViolations(good.replace(CODEX_EXCESS_CLAUSE,
            "in three modes the median exceeds VHQ’s, in every mode some pairs do, and the Engine records this excess and does not conceal it")).isNotEmpty())

        val base = ResamplerFilterMode.entries.associateWith { normalised(modeExplanation(it)) }
        assertEquals(emptyList<String>(), pickerCostViolations(base))
        val min = base.getValue(ResamplerFilterMode.MINIMUM_PHASE)
        val minCost = PICKER_COST_SENTENCE.getValue(ResamplerFilterMode.MINIMUM_PHASE)
        val borrowed = base + (ResamplerFilterMode.MINIMUM_PHASE to min.replace(minCost, PICKER_COST_SENTENCE.getValue(ResamplerFilterMode.MATHEMATICAL)))
        assertTrue("(iv) a borrowed figure: ${pickerCostViolations(borrowed)}", pickerCostViolations(borrowed).any { it.startsWith("MINIMUM_PHASE") && it.contains("missing") })
        assertTrue("(v) the planted text must still carry the cost sentence once", min.contains(minCost))
        val costLast = base + (ResamplerFilterMode.MINIMUM_PHASE to (min.replace("; $minCost", ".") + " " + minCost))
        assertTrue("(v) a cost sentence after the declaration: ${pickerCostViolations(costLast)}", pickerCostViolations(costLast).any { it.contains("does not END") })
        val apod = base.getValue(ResamplerFilterMode.APODIZING)
        val apodCost = PICKER_COST_SENTENCE.getValue(ResamplerFilterMode.APODIZING)
        assertTrue("(v) the planted APODIZING text must carry its cost sentence", apod.contains(" $apodCost"))
        val apodCostLast = base + (ResamplerFilterMode.APODIZING to (apod.replace(" $apodCost", "") + " " + apodCost))
        assertTrue("(v) APODIZING with its cost after the declaration: ${pickerCostViolations(apodCostLast)}",
            pickerCostViolations(apodCostLast).any { it.startsWith("APODIZING") && it.contains("does not END") })
        val brickOneSentence = base + (ResamplerFilterMode.BRICKWALL to base.getValue(ResamplerFilterMode.BRICKWALL).replace("is held. Its cost", "is held; its cost"))
        assertTrue("(vi) BRICKWALL's held-as clause folded into the cost sentence", pickerCostViolations(brickOneSentence).any { it.startsWith("BRICKWALL") })
    }

    // TA1: the picker's per-mode explanation (modeExplanation) names each mode's HELD cells and nothing it has not measured: the two linear modes say "Linear phase" and "parity or better" (Brickwall: "same
    //   cascade ... held as Mathematical is held"); the two minimum-phase modes say "Minimum phase" and "stopband, images, alias and distortion", and Minimum Phase DECLARES its passband ripple, -3 dB point and phase deviation as measured. None names
    //   "Blackman-Harris", "92 dB", "8192", "120 dB", "150 dB", "taste" or "audib" (no taste, no audibility claim), and the four texts are distinct.
    // TA2: the listener picking a filter reads exactly what is held and what is only measured.
    // TA3: ResamplerSubSection.modeExplanation; L1 amended, L4.
    @Test
    fun `the picker explanations are mode-qualified and name the held cells`() {
        val ex = ResamplerFilterMode.entries.associateWith { modeExplanation(it) }
        assertEquals(4, ex.values.toSet().size)
        for ((m, t) in ex) for (b in listOf("Blackman-Harris", "92 dB", "8192", "120 dB", "150 dB", "taste", "audib")) {
            assertFalse("${m.name}: '$b' in '$t'", t.contains(b, ignoreCase = true))
        }
        for (m in listOf(ResamplerFilterMode.MATHEMATICAL, ResamplerFilterMode.BRICKWALL)) assertTrue(m.name, ex[m]!!.startsWith("Linear phase"))
        assertTrue(ex[ResamplerFilterMode.MATHEMATICAL]!!.contains("no quality measure it is held to is inferior to libsoxr") && ex[ResamplerFilterMode.MATHEMATICAL]!!.contains("beyond the bench"))
        assertTrue(ex[ResamplerFilterMode.BRICKWALL]!!.contains("held as Mathematical is held"))
        for (m in listOf(ResamplerFilterMode.MINIMUM_PHASE, ResamplerFilterMode.APODIZING)) {
            assertTrue(m.name, ex[m]!!.contains("inimum phase"))
            assertTrue(m.name, ex[m]!!.contains("stopband, images, alias and distortion"))
        }
        // G1-B: Minimum Phase no longer disclaims; it DECLARES its passband ripple, -3 dB point and phase deviation as measured (the figures arrive from describe v3 and are appended when known)
        val minPhase = ex[ResamplerFilterMode.MINIMUM_PHASE]!!
        assertFalse("Minimum Phase must not disclaim what the Engine now declares", minPhase.contains("no claim"))
        assertTrue("Minimum Phase declares its figures as measured", minPhase.contains("declares its passband ripple") && minPhase.contains("phase deviation as measured"))
        assertTrue("declared figures are appended verbatim when supplied", modeExplanation(ResamplerFilterMode.MINIMUM_PHASE, "ripple 0.001 dB").endsWith(" ripple 0.001 dB"))
    }

    // TA1: the doors probe the listener's PREFERENCE and fit-first falls back (Even Interval G2, Ergonomicus cure; supersedes the earlier "doors ask the running mode" truth): PlaybackEngine passes `preferredResamplerFilterMode()` as the queue bridge's
    //   getResamplerFilterMode and for the file-prep probe, QueueEventBridge reads its probes' filterMode only from getResamplerFilterMode() and never the stored preference field, SourceAdmissionPolicy admits a pair the preference
    //   does not fit under MATHEMATICAL (fit-first; behaviour tested in ResamplerCeilingDoorsTest and HotSwappableResamplerStagedBuildTest), the wrapper publishes the fall-back through onModeFallback which the dispatcher wires,
    //   the diagnostics configuration is built from the applied or the session resampler's RUNNING mode (updateDiagnosticsResamplerConfig names `appliedMode ?: sessionResampler?.filterMode`), and the ViewModel derives the divergence from
    //   live lane state (recomputeResamplerDivergence) against the lane's running mode. The heretical door derives from the heretical lane's running mode.
    // TA2: a stored BRICKWALL never makes a rare pair unplayable; and what the card shows is the filter that plays.
    // TA3: PlaybackEngine.preferredResamplerFilterMode / runningResamplerFilterMode; QueueEventBridge door sites; SessionCreationDispatcher.updateDiagnosticsResamplerConfig / onModeFallback.
    @Test
    fun `the doors probe the preference with fit-first and the diagnostics derive the mode from the running resampler`() {
        val engine = codeLines(read("engine/PlaybackEngine.kt")).joinToString("\n")
        assertTrue(engine.contains("getResamplerFilterMode = { preferredResamplerFilterMode() }"))
        // G1 fold 5 (Reductor P2-3): the file-prep door (onFileSelected) is DEAD (no caller); it passes no Wide fold admission
        // (the default false) rather than wiring a new entrance to a dead door. The three queue doors pass it (WideProbeDoorCensusTest).
        assertTrue(Regex("""orch\.probe\(\s*spec\.sampleRateHz, spec\.channelCount, filterMode = preferredResamplerFilterMode\(\),?\s*\)""").containsMatchIn(engine))
        assertFalse("the dead file-prep door carries no fold admission", engine.contains("foldToMonoAdmitted"))
        assertTrue(engine.contains("sessionCreationDispatcher.sessionResampler?.preferredFilterMode ?: resamplerFilterModeLive"))
        assertTrue(engine.contains("sessionCreationDispatcher.sessionResampler?.filterMode ?: resamplerFilterModeLive"))
        assertFalse("no probe asks the stored field directly", Regex("""probe\([^)]*resamplerFilterModeLive""").containsMatchIn(engine))

        val bridge = codeLines(read("engine/queue/QueueEventBridge.kt")).joinToString("\n")
        assertFalse("the queue doors never read the stored preference field", bridge.contains("resamplerFilterModeLive"))
        assertTrue(Regex("""filterMode = getResamplerFilterMode\(\)""").findAll(bridge).count() >= 3)

        val policy = codeLines(read("engine/policy/SourceAdmissionPolicy.kt")).joinToString("\n")
        assertTrue("fit-first admission under MATHEMATICAL", policy.contains("filterMode != safe && !resamplerCeilingExceeded(sourceRate, targetRate, channels, safe.nativeValue)"))

        val dispatcher = codeLines(read("engine/session/SessionCreationDispatcher.kt")).joinToString("\n")
        assertTrue(dispatcher.contains("appliedMode ?: sessionResampler?.filterMode ?: resamplerFilterModeLive()"))
        assertTrue(dispatcher.contains("updateDiagnosticsResamplerConfig(sourceRateHz, appliedMode)"))
        assertTrue(dispatcher.contains("hotResampler.onModeFallback = "))

        val vm = codeLines(read("ui/viewmodel/PlaybackViewModel.kt")).joinToString("\n")
        assertTrue(vm.contains("private fun recomputeResamplerDivergence()"))
        assertTrue(vm.contains("playbackService?.hereticalRunningResamplerFilterMode()"))
        assertTrue(vm.contains("engine?.runningResamplerFilterMode()"))
    }

    // TA1: H2 is MOOT, declared: the heretical lane's seek is restart-based. HereticalPipeline.seekTo delegates to HereticalLifecycleManager.seekTo, which (inside the session mutex) stops the active session
    //   (stopActiveSession), sets the controller stopped and invokes the restart callback that opens a NEW session; so no in-place resampler reset exists to leave a stale toggle splice, and the splice ends
    //   by construction. Pinned by those three calls in order, and by the absence of any call to the wrapper's resetResamplerForSeek in the heretical tree.
    // TA2: a listener who seeks after a toggle never hears the previous mode's tail.
    // TA3: Even Interval G2 H2 declaration (verified/declared by the Primus).
    @Test
    fun `H2 is moot - the heretical seek stops the session and restarts a new one`() {
        val pipeline = codeLines(read("heretical/HereticalPipeline.kt")).joinToString("\n")
        assertTrue(pipeline.contains("lifecycleManager.seekTo(framePosition)"))
        val manager = read("heretical/HereticalLifecycleManager.kt")
        val body = manager.substring(manager.indexOf("suspend fun seekTo(framePosition: Long)"))
            .let { it.substring(0, it.indexOf("\n    }\n")) }
        val iStop = body.indexOf("stopActiveSession()")
        val iSet = body.indexOf("controller.setStopped()")
        val iRestart = body.indexOf("restartFn(if (skipping) 0L else framePosition)")
        assertTrue("stop, then stopped, then restart: $iStop $iSet $iRestart", iStop in 0 until iSet && iSet < iRestart)
        val heretical = kotlinFiles.filter { it.path.replace('\\', '/').contains("/heretical/") }
        assertFalse(heretical.any { f -> codeLines(f.readText()).any { it.contains("resetResamplerForSeek") && !it.contains("fun ") } && f.name != "HotSwappableResamplerSource.kt" })
    }
    // TA1: every confession has a RENDER SITE: the kept-mode line (`keptModeLine`, fed by the ViewModel's `resamplerModeDivergence`) and the F-RS-F line (`persistedModeFallbackLine`, fed by `persistedModeFallback`) are each
    //   called from at least one file under app/src/main other than their definition (ResamplerConfigurationCopy.kt) and the ViewModel that publishes their data, and the Pipeline Card's clip confession (`confessionText`)
    //   is rendered at the HEADROOM row and the clip stage (two call sites). A confession whose text exists and whose data is published but which no surface draws is silence about a fact the Engine knows.
    // TA2: a listener whose filter choice was refused, or whose stored choice was unreadable, is TOLD on a surface, not only in a log.
    // TA3: campaign section 2.4 (the kept-mode line, I15 F-RS-F, I13b); diag.X1 (silence is data).
    @Test
    fun `every confession has a render site`() {
        fun users(token: String): List<String> = kotlinFiles
            .filter { it.name != "ResamplerConfigurationCopy.kt" && it.name != "PlaybackViewModel.kt" }
            .filter { f -> codeLines(f.readText()).any { it.contains(token) } }
            .map { it.name }
        assertTrue("keptModeLine has no render site", users("keptModeLine(").isNotEmpty())
        assertTrue("persistedModeFallbackLine has no render site", users("persistedModeFallbackLine(").isNotEmpty())
        val card = codeLines(read("ui/components/RenderPipelineCard.kt")).count { it.contains("confessionText()") }
        assertTrue("the Pipeline Card renders the clip confession at two sites (found $card)", card >= 2)
    }
}
