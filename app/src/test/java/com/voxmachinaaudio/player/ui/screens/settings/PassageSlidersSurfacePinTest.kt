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

package com.voxmachinaaudio.player.ui.screens.settings

import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Woven Passage, G3 (the surface): source pins for the seams the JVM cannot render. The rows are
 * Compose (the repo has no Compose JVM harness and the Regent's ruling is plain JVM as the proof), so presence,
 * order and gating are pinned as text. DECLARED LIMIT (TA3 for every test here): a pin reads text; it proves the
 * cited statements exist in the cited places, not how they draw. The gate's logic is
 * [PassageSlidersGateTest]; the Regent's eye owns the look. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class PassageSlidersSurfacePinTest {

    private fun code(rel: String) = ShapedBitSources.code(ShapedBitSources.source(rel)).replace("\r\n", "\n")

    /** The balanced-parenthesis argument text of every call of [name] (declarations, `fun name(`, excluded). */
    private fun calls(src: String, name: String): List<String> =
        Regex("""(?<!fun )\b${Regex.escape(name)}\(""").findAll(src).map { m ->
            var depth = 1
            var i = m.range.last + 1
            while (i < src.length && depth > 0) {
                when (src[i]) { '(' -> depth++; ')' -> depth-- }
                i++
            }
            src.substring(m.range.last + 1, i - 1)
        }.toList()

    private val sliderArgs = listOf(
        "transitionSeconds = transitionSeconds",
        "skipSeconds = skipSeconds",
        "onTransitionSecondsChange = onTransitionSecondsChange",
        "onSkipSecondsChange = onSkipSecondsChange",
    )

    /**
     * TA1 (what tested): `SettingsScreen.kt` calls `SettingsPlaybackSection(` at exactly two sites (the two-pane layout
     *   and the single-pane layout) and BOTH pass all four slider inputs (`transitionSeconds`, `skipSeconds`,
     *   `onTransitionSecondsChange`, `onSkipSecondsChange`) from the screen's own parameters; `MainActivity` hands the
     *   screen the view model's two mirrors (`settingsVm.transitionSeconds` / `settingsVm.skipSeconds`, collected) and
     *   the two setters.
     * TA2 (user-observable): The crossfade sliders appear and respond on the phone layout and on the tablet layout alike,
     *   and what a listener sets is what the Engine plays; neither layout silently shows dead sliders at zero.
     * TA3 (semantics): sibling-surface parity (the repo's two-pane/single-pane rule: a control wired in one pane is
     *   wired in both) and the G3 build lock. Fails if either call site drops an input (each input defaults to zero or
     *   a no-op, so a dropped one compiles and the slider would be dead).
     */
    @Test
    fun `both SettingsPlaybackSection call sites pass the slider inputs`() {
        val screen = code("ui/screens/SettingsScreen.kt")
        val sites = calls(screen, "SettingsPlaybackSection")
        assertEquals("the two layouts", 2, sites.size)
        sites.forEachIndexed { n, args ->
            for (a in sliderArgs) assertTrue("call site #$n lacks `$a`", args.contains(a))
            assertTrue("call site #$n lacks isSessionActive", args.contains("isSessionActive = isSessionActive"))
            assertTrue("call site #$n lacks the session policy", args.contains("sessionPolicy = lockSessionPolicy"))
        }

        val main = code("MainActivity.kt")
        assertTrue(main.contains("transitionSeconds = settingsVm.transitionSeconds.collectAsStateWithLifecycle().value"))
        assertTrue(main.contains("skipSeconds = settingsVm.skipSeconds.collectAsStateWithLifecycle().value"))
        assertTrue(main.contains("settingsVm.setTransitionSeconds("))
        assertTrue(main.contains("settingsVm.setSkipSeconds("))
    }

    /**
     * TA1 (what tested): in `SettingsPlaybackSection.kt` the two `PassageSliderRow(` calls and the "takes effect at the
     *   next track." caption sit in one `crossfadeLengths` block, rows always enabled, called exactly twice: inside the
     *   `if (currentPolicy == FidelityPolicy.WIDE) {` block as the trailing content of `WideOutputSubBlock(`, and inside the
     *   `if (currentPolicy == FidelityPolicy.HERETICAL) {` block after the route picker. In `WideOutputPicker.kt` that
     *   trailing content (`afterPickers()`) follows the two-column picker `Row` and precedes the reason lines; nothing in
     *   the main tree names `passageSlidersDisabledReason` or `passageReason`; no slider or caption is in the Transition
     *   Policy block.
     * TA2 (user-observable): The crossfade length and skip-fade sliders appear under Wide and under Heretical while that
     *   policy is selected; on every other policy they are absent (not greyed).
     * TA3 (semantics): one stored pair of lengths, offered under both crossfading policies and keyed like the pickers. A
     *   source pin: it proves placement, not rendering.
     */
    @Test
    fun `the sliders render only under Wide and Heretical and none remain in the Transition block`() {
        val section = code("ui/screens/settings/SettingsPlaybackSection.kt")
        val rows = Regex("""(?<!fun )\bPassageSliderRow\(""").findAll(section).map { it.range.first }.toList()
        assertEquals("two rows: L and S", 2, rows.size)

        val lambda = section.indexOf("val crossfadeLengths: @Composable () -> Unit = {")
        val paths = section.indexOf("""SectionHeader("FIDELITY PATHS")""")
        assertTrue("the shared block exists", lambda in 0 until paths)
        assertTrue("both rows are in the shared block", rows.all { it > lambda && it < paths })
        val caption = section.indexOf("takes effect at the next track.")
        assertTrue("the caption follows the second row, in the shared block", caption > rows.last() && caption < paths)
        assertEquals(1, Regex("""takes effect at the next track\.""").findAll(section).count())
        assertEquals("both rows are always enabled where they exist", 2, Regex("""enabled = true""").findAll(section.substring(lambda, paths)).count())

        val calls = Regex("""\bcrossfadeLengths\(\)""").findAll(section).map { it.range.first }.toList()
        assertEquals("shown in two places", 2, calls.size)
        val wideIf = section.indexOf("if (currentPolicy == FidelityPolicy.WIDE) {")
        val subBlock = section.indexOf("WideOutputSubBlock(", wideIf)
        val sourceMatching = section.indexOf("""name = "Source Matching"""")
        assertTrue("the Wide condition exists", wideIf >= 0)
        assertTrue("first under Wide, after the sub-block opens", calls[0] > subBlock && calls[0] < sourceMatching)
        val hereticalIf = section.indexOf("if (currentPolicy == FidelityPolicy.HERETICAL) {", sourceMatching)
        val routes = section.indexOf("OutputDevicePicker(", hereticalIf)
        val transitionAt = section.indexOf("""Text("Transition Policy"""")
        assertTrue("then under Heretical, after its route picker", hereticalIf >= 0 && calls[1] > routes && calls[1] < transitionAt)

        val picker = code("ui/screens/settings/WideOutputPicker.kt")
        val row = picker.indexOf("Row(Modifier.fillMaxWidth(), horizontalArrangement")
        val rate = picker.indexOf("""label = "Sample rate"""")
        val depth = picker.indexOf("""label = "Bit depth"""")
        val after = picker.indexOf("afterPickers()")
        val reason = picker.indexOf("val reason = when {")
        assertTrue("two columns in one Row, rate then depth", row in 0 until rate && rate < depth)
        assertEquals("each picker is an equal-weight column", 2, Regex("""modifier = Modifier\.weight\(1f\)""").findAll(picker.substring(row, after)).count())
        assertTrue("the trailing content follows both pickers and precedes the reason lines", depth < after && after < reason)
        assertEquals("afterPickers is called once", 1, Regex("""\bafterPickers\(\)""").findAll(picker).count())

        val sliders = code("ui/screens/settings/PassageSliders.kt")
        for (retired in listOf("passageSlidersDisabledReason", "passageReason")) {
            assertFalse("$retired is retired", ShapedBitSources.allMainKotlin().any { ShapedBitSources.code(it.readText()).contains(retired) })
        }
        assertFalse("PassageSliderRow draws no reason", sliders.contains("disabledReason"))

        val transition = section.substring(section.indexOf("""Text("Transition Policy""""))
        assertFalse("no slider row in the Transition block", transition.contains("PassageSliderRow(") || transition.contains("crossfadeLengths()"))
        assertFalse("no slider caption in the Transition block", transition.contains("takes effect at the next track."))
        assertFalse("no reason line in the Transition block", transition.contains("Text(\n                passageReason"))
    }

    /**
     * TA1 (what tested): in `SettingsPlaybackSection.kt` the heading is derived: `wideLocked` is exactly
     *   `lockPolicy == FidelityPolicy.WIDE`, `crossfadeHeading` is `wideLocked && transitionSeconds > 0`, `skipOnlyFade` is
     *   `wideLocked && transitionSeconds == 0 && skipSeconds > 0`, `slidersShown` is `currentPolicy == FidelityPolicy.WIDE`;
     *   the label `when` takes `PASSAGE_TRANSITION_LABEL` ("Crossfade") on `crossfadeHeading` FIRST, then
     *   `PASSAGE_SEAMLESS_LABEL` on `skipOnlyFade` SECOND (ahead of the `isHeretical()` "Handoff", the creed's
     *   `ModulatedDsdCopy.TRANSITION_LABEL` and the "Seamless" else); the body takes the crossfade body (`PASSAGE_TRANSITION_BODY`
     *   when `slidersShown`, else `PASSAGE_TRANSITION_BODY_UNDER_WIDE`) on `crossfadeHeading`, then `seamlessBody` plus the skip
     *   clause (`PASSAGE_SKIP_CLAUSE` / `PASSAGE_SKIP_CLAUSE_UNDER_WIDE`) on `skipOnlyFade`, then keeps the Heretical text,
     *   `ModulatedDsdCopy.TRANSITION_BODY` and plain `seamlessBody`; `seamlessBody` still holds the "decoded and staged" text;
     *   the constants say "set above" (sliders shown) and "set under Wide" (sliders hidden).
     *   With Heretical selected and a transition length above 0 it says Crossfade over its own body.
     * TA2 (user-observable): The Transition Policy heading says Crossfade while Heretical is selected with a length, or a Wide session has a crossfade length
     *   above zero, says Seamless with a skip clause while it has only a skip length, and points to the sliders only when
     *   they are on screen; on every other path the heading and text are the ones the listener has always read.
     * TA3 (semantics): the Regent's 2026-11-05 rulings "the heading is derived" and the skip-only clause; the static
     *   Seamless / Handoff text stays as it is (ModulatedDsdCopyTest owns TRANSITION_BODY); `ui_canonical_registry.md` lock
     *   base. A source pin: the rendered cases are `SettingsPlaybackTransitionHeadingComposeTest` (instrumented).
     */
    @Test
    fun `the heading is Crossfade or a skip clause only on Wide and is otherwise unchanged`() {
        val section = code("ui/screens/settings/SettingsPlaybackSection.kt")
        fun once(r: String) = assertEquals(r, 1, Regex(r).findAll(section).count())
        once("""val wideLocked = lockPolicy == FidelityPolicy\.WIDE\n""")
        once("""val crossfadeHeading = wideLocked && transitionSeconds > 0\n""")
        once("""val skipOnlyFade = wideLocked && transitionSeconds == 0 && skipSeconds > 0\n""")
        once("""val slidersShown = currentPolicy == FidelityPolicy\.WIDE \|\| currentPolicy == FidelityPolicy\.HERETICAL\n""")
        once("""val hereticalCrossfade = currentPolicy == FidelityPolicy\.HERETICAL && transitionSeconds > 0\n""")
        val label = section.substringAfter("val transitionLabel = when {").substringBefore("\n        }")
        val branches = label.lines().map { it.trim() }.filter { it.isNotEmpty() }
        assertEquals(
            listOf(
                "crossfadeHeading -> PASSAGE_TRANSITION_LABEL",
                "skipOnlyFade -> PASSAGE_SEAMLESS_LABEL",
                "hereticalCrossfade -> PASSAGE_TRANSITION_LABEL",
                "currentPolicy == FidelityPolicy.HERETICAL -> \"Seamless\"",
                "currentPolicy.isHeretical() -> \"Handoff\"",
                "creedCurrent -> ModulatedDsdCopy.TRANSITION_LABEL",
                "else -> \"Seamless\"",
            ),
            branches,
        )
        assertEquals(2, Regex("""PASSAGE_TRANSITION_LABEL""").findAll(section).count())

        val seamlessDecl = section.substringAfter("val seamlessBody = ").substringBefore("val transitionBody")
        assertTrue(seamlessDecl.contains("The next track is decoded and staged before the current one ends."))
        val body = section.substringAfter("val transitionBody = ").substringBefore("Text(").replace(Regex("\\s+"), " ")
        assertTrue(body.trimStart().startsWith("if (crossfadeHeading) {"))
        assertTrue(body.contains("if (slidersShown) PASSAGE_TRANSITION_BODY else PASSAGE_TRANSITION_BODY_UNDER_WIDE"))
        assertTrue(body.contains("} else if (skipOnlyFade) { seamlessBody + if (slidersShown) PASSAGE_SKIP_CLAUSE else PASSAGE_SKIP_CLAUSE_UNDER_WIDE }"))
        assertTrue("skip-only precedes the heretical body", body.indexOf("skipOnlyFade") < body.indexOf("currentPolicy.isHeretical()"))
        assertTrue(body.contains("The Engine hands off one track at a time, and goes no further."))
        assertTrue(body.contains("ModulatedDsdCopy.TRANSITION_BODY"))
        assertTrue("the plain else is the unchanged Seamless body", body.trimEnd().endsWith("} else { seamlessBody }"))

        val consts = code("ui/screens/settings/PassageSliders.kt")
        assertTrue(consts.contains("""internal const val PASSAGE_TRANSITION_LABEL = "Crossfade""""))
        assertTrue("the body points up to the sliders", consts.contains("for up to the transition length set above."))
        assertTrue(consts.contains("for up to the transition length set under Wide or Heretical."))
        assertTrue(body.contains("} else if (hereticalCrossfade) { PASSAGE_TRANSITION_BODY_HERETICAL }"))
        assertTrue(consts.contains("set above. Native DSD requires a brief restart. Where DSD is converted to PCM, DST and rates above DSD128 are joined without a blend."))
        assertTrue(consts.contains("""" A skip is blended into the next track for up to the skip length set above.""""))
        assertTrue(consts.contains("""" A skip is blended into the next track for up to the skip length set under Wide or Heretical.""""))
    }

    /**
     * TA1 (what tested): the lock base is ONE value, computed once by the screen and handed down. In `SettingsScreen.kt`
     *   `val lockSessionPolicy = sessionPolicy.takeIf { usbPipelineActive }` (the WITNESS, `StaticDiagnostics.sessionPolicy`, handed in as the screen's required `sessionPolicy: FidelityPolicy?` parameter, declared once with NO default; Concordant Postures G2, G4) appears exactly once and
     *   `.takeIf { usbPipelineActive }` nowhere else; `usbPipelineActive` appears exactly twice (the screen's parameter and
     *   that one use); BOTH `SettingsPlaybackSection(` sites and BOTH `SettingsOutputSection(` sites pass exactly
     *   `sessionPolicy = lockSessionPolicy` once, and no call site passes a raw `device?.regimeSelection?.policy`;
     *   `MainActivity` hands the screen `usbPipelineActive = viewModel.hasCoherenceGateZero.collectAsStateWithLifecycle().value`;
     *   the playback section's own lock line is still `val lockPolicy = if (sessionActive) sessionPolicy ?: currentPolicy else currentPolicy`.
     *   In `SettingsOutputSection.kt` the signature carries `sessionPolicy: FidelityPolicy?` exactly once with NO default,
     *   neither `takeIf` nor `usbPipelineActive` appears, `sessionPolicy = sessionPolicy,` is passed to DvcSection once, and the
     *   DvcSection `val lockPolicy = if (isSessionActiveState.value) sessionPolicy ?: currentPolicy else currentPolicy`
     *   exists once and verbatim.
     * TA2 (user-observable): A Heretical listener with a DAC attached no longer reads "Crossfade" or a skip clause for a
     *   stale scan-time Wide stamp, and no longer finds the Digital Volume Control switch greyed by a stale scan-time
     *   stamp the Heretical session never ran under; the heading and the DVC can never disagree about which policy locks
     *   them, because they read one value; the EQ and convolver lockouts behave exactly as they always have.
     * TA3 (semantics): the lock-base law (`ui_canonical_registry.md`: a greyed control keys to the SESSION's policy) and
     *   the Regent's 2026-11-05 rulings "Derive it" (the heading's base) and "Cure it" (stale stamp, the DVC's base,
     *   `crusade_of_the_chosen_measure.md` Post-seal rulings); the EQ and convolver lockouts stand. A source pin: it proves
     *   where the gate sits and that the parameter is required (a forgotten call site fails to compile), not how it
     *   renders (the rendered cases are `SettingsPlaybackTransitionHeadingComposeTest`); the base is the session WITNESS since the Concordant Postures G2 (C1). ASSUMPTION: the local is named
     *   `lockSessionPolicy`; a rename must move this pin with it.
     */
    @Test
    fun `the lock base is one gated value handed to the heading and the DVC and the DVC lock line is untouched`() {
        val screen = code("ui/screens/SettingsScreen.kt")
        val decl = "val lockSessionPolicy = sessionPolicy.takeIf { usbPipelineActive }"
        assertEquals("the lock base is computed once", 1, Regex(Regex.escape(decl)).findAll(screen).count())
        assertEquals("the witness arrives as one required parameter", 1, Regex("""sessionPolicy: FidelityPolicy\?,""").findAll(screen).count())
        assertEquals("the witness parameter carries no default", 0, Regex("""sessionPolicy: FidelityPolicy\? = null""").findAll(screen).count())
        assertFalse("the screen reads no stamp itself", screen.contains("regimeSelection"))
        assertEquals("no other takeIf on the pipeline signal", 1, Regex(Regex.escape(".takeIf { usbPipelineActive }")).findAll(screen).count())
        assertEquals("the screen's parameter and the one use, nothing else", 2, Regex("""\busbPipelineActive\b""").findAll(screen).count())
        val handed = "sessionPolicy = lockSessionPolicy"
        for (name in listOf("SettingsPlaybackSection", "SettingsOutputSection")) {
            val sites = calls(screen, name)
            assertEquals("$name sites", 2, sites.size)
            sites.forEachIndexed { n, args ->
                assertEquals("$name site #$n hands over the lock base once", 1, Regex(Regex.escape(handed) + """\b""").findAll(args).count())
                assertFalse("$name site #$n passes no raw stamp", args.contains("device?.regimeSelection?.policy"))
            }
        }

        val main = code("MainActivity.kt")
        assertTrue(main.contains("usbPipelineActive = viewModel.hasCoherenceGateZero.collectAsStateWithLifecycle().value"))
        assertTrue("MainActivity hands the screen the witness", main.contains("sessionPolicy = staticDiag.sessionPolicy,"))

        val playback = code("ui/screens/settings/SettingsPlaybackSection.kt")
        assertEquals(1, Regex(Regex.escape("val lockPolicy = if (sessionActive) sessionPolicy ?: currentPolicy else currentPolicy")).findAll(playback).count())

        val output = code("ui/screens/settings/SettingsOutputSection.kt")
        val signature = output.substringAfter("fun SettingsOutputSection(").substringBefore("\n) {")
        assertEquals("the section's signature has the required parameter, no default", 1, Regex("""\bsessionPolicy: FidelityPolicy\?,""").findAll(signature).count())
        assertEquals("no defaulted sessionPolicy in that signature", 0, Regex("""\bsessionPolicy: FidelityPolicy\?\s*=""").findAll(signature).count())
        assertFalse("the section does no gating", output.contains(".takeIf { usbPipelineActive }"))
        assertFalse("the section knows no pipeline signal", output.contains("usbPipelineActive"))
        assertEquals("DvcSection receives the one value", 1, Regex(Regex.escape("sessionPolicy = sessionPolicy,")).findAll(output).count())
        assertEquals(
            "the DVC lockPolicy is verbatim, once", 1,
            Regex(Regex.escape("val lockPolicy = if (isSessionActiveState.value) sessionPolicy ?: currentPolicy else currentPolicy")).findAll(output).count(),
        )
    }

    /**
     * TA1 (what tested): in `AdvancedDiagnosticsScreen.kt`'s `DiagSection("TRANSITION")` block, exactly one
     *   `DiagLine("Mixing", ...)` exists; it is reached only under `diag.queue?.transitionPolicy ==
     *   TransitionPolicy.CROSSFADE` (an `if` guards it; the comparison is `==`, so PREWARMED_HARD_CUT, null and
     *   every other value show no line); the existing "Feasibility" line is kept; the line is read from the queue
     *   snapshot's published label and nowhere else in the file.
     * TA2 (user-observable): Advanced Diagnostics states "Mixing" while a crossfade is really sounding, and shows no
     *   such line at any other time (a gapless boundary, a hard cut, nothing playing), so the line is a true witness.
     * TA3 (semantics): the Regent's 2026-11-05 ruling "Diagnostics line" (one plain line in the TRANSITION section
     *   reading QueueSnapshot.transitionPolicy, shown while the label is CROSSFADE; no new state; the Pipeline Card
     *   untouched); `diag.*` (a readout reads the published snapshot).
     */
    @Test
    fun `the Mixing line shows only while the transition label is CROSSFADE`() {
        val diag = code("ui/screens/AdvancedDiagnosticsScreen.kt")
        val section = diag.substringAfter("""DiagSection("TRANSITION") {""").substringBefore("DiagSection(\"TRANSPORT\")")
        assertEquals(1, Regex("""DiagLine\("Crossfade", "Mixing"\)""").findAll(section).count())
        assertEquals("the line appears nowhere outside the section", 1, Regex("""DiagLine\("Crossfade", "Mixing"\)""").findAll(diag).count())
        assertTrue(section.contains("""DiagLine("Feasibility", feasibilityLabel)"""))
        val before = section.substringBefore("""DiagLine("Crossfade", "Mixing")""")
        val guard = before.substringAfterLast("if (")
        assertTrue("guard reads the queue label", guard.contains("diag.queue?.transitionPolicy"))
        assertTrue(
            "guard is an equality on CROSSFADE",
            Regex("""== (?:[\w.]*\.)?TransitionPolicy\.CROSSFADE\)""").containsMatchIn(guard.replace(Regex("\\s+"), " ")),
        )
        assertFalse("guard is not negated or widened", guard.contains("!=") || guard.contains("||"))
        assertEquals(1, Regex("""TransitionPolicy\.CROSSFADE""").findAll(section).count())
    }
}
