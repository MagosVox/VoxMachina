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

import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Basshead's Benediction G5, build list items 3, 6 and 7: the heard-track line, the "applying" signal (both fields of
 * [deriveBenedictionReadout]) and the Pipeline Card's one row ([benedictionCardRowText]).
 *
 * The words belong to Linguistica; these tests pin structure (one line per reason, distinct, carrying the figures) and
 * the few literals the spec states ("short of target" in some case, the three untouched readings kept apart).
 */
class BenedictionReadoutTest {

    private fun lifted(liftDb: Double = 3.2, netDb: Double = -0.6, reaches: Boolean = true) = TemperedResolution.Tempered(
        liftDb = liftDb, shelfGain = 0.45, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = netDb,
        reachesTarget = reaches, tiers = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING),
    )

    private fun shown(r: TemperedResolution, notch: Int = 7) = TemperedDisplay(r, notch)

    private fun inputs(
        display: TemperedDisplay? = shown(lifted()),
        enabled: Boolean = true,
        liveNotch: Int = 7,
        sourceIsDsd: Boolean = false,
        policyRefuses: Boolean = false,
        heretical: Boolean = false,
        demotes: Boolean = false,
    ) = BenedictionReadoutInputs(
        enabled = enabled, display = display, liveNotch = liveNotch, sourceIsDsd = sourceIsDsd, policyRefuses = policyRefuses,
        heretical = heretical, demotesAtRememberedNotch = demotes, gate = BenedictionGate.OPEN,
    )

    private fun derive(i: BenedictionReadoutInputs) = deriveBenedictionReadout(i)

    /**
     * TA1 (what tested): every [IdentityReason] (iterated over `entries`, so a ninth reason fails here until it is
     *   worded) derives a non-blank heard line, and the lines are pairwise distinct across the reasons; the three
     *   untouched readings (SLIDER_AT_ZERO, NOT_MEASURED, AT_OR_ABOVE_TARGET) are three different lines.
     * TA2 (user-observable): Whatever the Engine did or declined to do to the heard track, the line says which, in its
     *   own words; no two situations share a sentence.
     * TA3 (semantics): "an exhaustive `when` over `IdentityReason`"; Ergonomicus P1-3; "a release that changes nothing
     *   shows why on this line".
     */
    @Test
    fun `every identity reason has its own non-blank line`() {
        val lines = IdentityReason.entries.associateWith { r ->
            derive(inputs(display = shown(TemperedResolution.Identity(r)))).heardLine.also { assertTrue("$r", it.isNotBlank()) }
        }
        assertEquals("no two reasons share a sentence", lines.size, lines.values.toSet().size)
    }

    /**
     * TA1 (what tested): a lifted track (lift 3.2, net level -0.6, reaches target) reads with "+3.2" and "-0.6" and no
     *   "short of the target"; at the shelf bound (reachesTarget false) the line keeps both figures and adds "Short of
     *   the target"; no display and the toggle on says the lift begins when a track plays; with the toggle off, "The lift is off".
     * TA2 (user-observable): The listener reads what was done and what it cost in level, and is told when the lift
     *   fell short of what the dial asked.
     * TA3 (semantics): "show the lift and its level cost, and 'short of target' when the shelf bound is hit".
     */
    @Test
    fun `a lifted track shows the lift, its level cost and short of target at the bound`() {
        val reached = derive(inputs(display = shown(lifted()))).heardLine
        assertTrue(reached, reached.contains("+3.2") && reached.contains("\u22120.6"))
        assertFalse(reached.contains("short of the level you chose", ignoreCase = true))
        val short = derive(inputs(display = shown(lifted(reaches = false)))).heardLine
        assertTrue(short, short.contains("+3.2") && short.contains("\u22120.6"))
        assertTrue(short, short.contains("short of the level you chose", ignoreCase = true))
        assertTrue(derive(inputs(display = null, enabled = true)).heardLine.isNotBlank())
        assertTrue(derive(inputs(display = null, enabled = false)).heardLine.startsWith("BassPrint is off"))
    }

    /**
     * TA1 (what tested): the demotion clause: with `demotes` true the line gains the clause (the line is longer and ends
     *   with it) for a lifted track, for the toggle-off reading (SLIDER_AT_ZERO) and for NOT_MEASURED; with false it
     *   does not. The clause is withheld under a refusing policy, on the heretical path and for FIXED_DSD_REGIME (where
     *   the session already holds DSD).
     * TA2 (user-observable): A listener on native DSD is told, on the same line and with the Benediction off too, that
     *   this track would play as PCM at the notch they have chosen; where that cannot be true, nothing is said.
     * TA3 (semantics): "Clause on the line"; "only on a track that would demote at the REMEMBERED notch ... shows with
     *   the toggle off too".
     */
    @Test
    fun `the demotion clause rides the line only where it can be true`() {
        val bases = listOf(
            shown(lifted()),
            shown(TemperedResolution.Identity(IdentityReason.SLIDER_AT_ZERO), notch = 0),
            shown(TemperedResolution.Identity(IdentityReason.NOT_MEASURED)),
        )
        for (d in bases) {
            val without = derive(inputs(display = d, demotes = false)).heardLine
            val with = derive(inputs(display = d, demotes = true)).heardLine
            assertTrue("$d", with.length > without.length && with.startsWith(without))
        }
        val fixed = shown(TemperedResolution.Identity(IdentityReason.FIXED_DSD_REGIME))
        assertEquals(derive(inputs(display = fixed, demotes = false)).heardLine, derive(inputs(display = fixed, demotes = true)).heardLine)
        assertEquals(derive(inputs(policyRefuses = true, demotes = false)).heardLine, derive(inputs(policyRefuses = true, demotes = true)).heardLine)
        assertEquals(derive(inputs(heretical = true, demotes = false)).heardLine, derive(inputs(heretical = true, demotes = true)).heardLine)
    }

    /**
     * TA1 (what tested): applying over its table, on a DSD source: live 5 vs stamped 5 -> not shown; live 5 vs stamped 7
     *   -> shown; live 0 (toggle off) vs stamped 7 -> shown; a PCM source with a differing notch -> not shown (the
     *   100 ms rewind shows nothing); no display -> not shown; a refusing policy or the heretical path -> not shown.
     *   Sequenced as ticks over the same pure function (stamp 4 / live 6 shown; stamp catches up not shown; a re-tick
     *   with identical inputs stays not shown; the dial moves again shown; the source leaves DSD not shown): nothing is
     *   latched.
     * TA2 (user-observable): "Applying" appears only while a DSD regime rebuild leaves the heard stage behind the dial,
     *   goes dark by itself when the rebuild lands, and a seek (a re-tick) never clears or resurrects it.
     * TA3 (semantics): "live notch != the notch stamped on `displayed`, no hold timer"; masked to the DSD route; "derived,
     *   never latched" (Quenched Cog); P2-2.
     */
    @Test
    fun `applying is the stale-rail compare on a DSD source, derived per tick`() {
        fun applying(live: Int, stamp: Int?, dsd: Boolean = true, policyRefuses: Boolean = false, heretical: Boolean = false) =
            derive(
                inputs(
                    display = stamp?.let { shown(lifted(), it) }, liveNotch = live, sourceIsDsd = dsd,
                    policyRefuses = policyRefuses, heretical = heretical,
                ),
            ).applying
        assertFalse(applying(5, 5))
        assertTrue(applying(5, 7))
        assertTrue(applying(0, 7))
        assertFalse(applying(5, 7, dsd = false))
        assertFalse(applying(5, null))
        assertFalse(applying(5, 7, policyRefuses = true))
        assertFalse(applying(5, 7, heretical = true))
        val ticks = listOf(Triple(6, 4, true), Triple(6, 6, true), Triple(6, 6, true), Triple(8, 6, true), Triple(8, 6, false))
        assertEquals(listOf(true, false, false, true, false), ticks.map { (l, s, d) -> applying(l, s, d) })
    }

    /**
     * TA1 (what tested): the Pipeline Card text: a Tempered display derives "+3.2 dB · loudness -0.6 dB"; every Identity
     *   reason and a null display derive null (no row).
     * TA2 (user-observable): The card confesses the Benediction's lift and its level cost in one row, only when the stage
     *   runs.
     * TA3 (semantics): "One Pipeline Card row ... the lift and its level cost"; no per-tier text.
     */
    @Test
    fun `the card row text is the lift and its level cost only for a running stage`() {
        assertEquals("+3.2 dB · loudness \u22120.6 dB", benedictionCardRowText(shown(lifted())))
        assertNull(benedictionCardRowText(null))
        for (r in IdentityReason.entries) assertNull("$r", benedictionCardRowText(shown(TemperedResolution.Identity(r))))
        assertEquals("BassPrint", BENEDICTION_LABEL)
        assertEquals("BASSPRINT", BENEDICTION_CARD_STAGE)
        assertEquals("Lift", BENEDICTION_CARD_ROW_LABEL)
    }

    /**
     * TA1 (what tested): source pin on RenderPipelineCard.kt (comments stripped): one stage titled by
     *   BENEDICTION_CARD_STAGE with one row labelled BENEDICTION_CARD_ROW_LABEL fed by `temperedBassText`, gated on
     *   `temperedActive`; the stage stands BEFORE the EQ stage; no per-tier PipelineRow ("Synthesis", "Shaping").
     * TA2 (user-observable): A listener with only the Benediction on still sees its stage, ahead of the EQ it precedes in
     *   the chain.
     * TA3 (semantics): "Bass ... shown when TEMPERED is in the chain. No per-tier rows"; the stage runs first in the
     *   float chain.
     */
    @Test
    fun `the pipeline card source places one Bass stage before EQ`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/ui/components/RenderPipelineCard.kt")
        val bass = src.indexOf("PipelineStage(BENEDICTION_CARD_STAGE)")
        assertTrue("the Bass stage exists", bass >= 0)
        assertTrue(src.contains("PipelineRow(BENEDICTION_CARD_ROW_LABEL, bassText)"))
        assertTrue(src.contains("pipelineCardRowsState.temperedActive && bassText != null"))
        val eq = src.indexOf("PipelineStage(\"EQ\")")
        assertTrue("the BassPrint stage precedes the EQ stage", eq > 0 && bass < eq)
        val preGain = src.indexOf("PipelineStage(\"PRE-GAIN\")")
        assertTrue("PRE-GAIN stage exists", preGain > 0)
        assertTrue("the BassPrint block precedes PRE-GAIN", bass < preGain)
        val headroom = src.indexOf("PipelineStage(\"HEADROOM\")")
        assertTrue("the BassPrint block precedes HEADROOM (the chain order of arch.DSP.1(d)(i))", headroom < 0 || bass < headroom)
        assertFalse(src.contains("PipelineRow(\"Synthesis\""))
        assertFalse(src.contains("PipelineRow(\"Shaping\""))
    }

    /**
     * TA1 (what tested): the awaiting-re-measure line: for NOT_MEASURED with `heardTrackHasStaleRow` true the line is the
     *   "awaits renewal" reading and differs from the plain NOT_MEASURED line; with the flag false the plain line
     *   stands; the flag changes NO other reason's line (checked over every other IdentityReason) and does not change a
     *   lifted track's line.
     * TA2 (user-observable): A track measured before the lift existed is told it awaits renewal, not that it has
     *   "not been measured"; every other situation keeps its own sentence.
     * TA3 (semantics): the ruled awaiting-re-measure reading (`heardTrackHasStaleRow`, read only with NOT_MEASURED).
     */
    @Test
    fun `the awaiting re-measure line shows only for a stale row with NOT_MEASURED`() {
        val notMeasured = shown(TemperedResolution.Identity(IdentityReason.NOT_MEASURED))
        val stale = derive(inputs(display = notMeasured).copy(heardTrackHasStaleRow = true)).heardLine
        val plain = derive(inputs(display = notMeasured).copy(heardTrackHasStaleRow = false)).heardLine
        assertTrue(stale, stale.contains("awaits renewal"))
        assertFalse(plain.contains("awaits renewal"))
        assertTrue(stale != plain)
        for (r in IdentityReason.entries.filter { it != IdentityReason.NOT_MEASURED }) {
            val d = shown(TemperedResolution.Identity(r))
            assertEquals("$r", derive(inputs(display = d)).heardLine, derive(inputs(display = d).copy(heardTrackHasStaleRow = true)).heardLine)
        }
        assertEquals(derive(inputs(display = shown(lifted()))).heardLine, derive(inputs(display = shown(lifted())).copy(heardTrackHasStaleRow = true)).heardLine)
    }

    /**
     * TA1 (what tested): the words (the Gated Print's two lines, the kept note and its link included): every string literal in BenedictionReadout.kt and BenedictionSubSection.kt (comments
     *   stripped), and the derived heard lines for every IdentityReason and for lifted and short-of-level cases (plus the
     *   DSD clause and the awaiting line), contain none of "notch", "stage", "session", "rebuilt", "target" or
     *   "Management" (case-insensitive). The label and applying text are "BassPrint" and "Taking effect on this track…".
     * TA2 (user-observable): The listener reads plain words about their music, never the Engine's internals.
     * TA3 (semantics): ui_canonical_registry section V (voice by text role: elevated, precise, no internal terms).
     */
    @Test
    fun `no user-facing string carries an internal term`() {
        val banned = listOf("notch", "stage", "session", "rebuilt", "target", "Management", "track level")
        val literals = listOf("ui/viewmodel/BenedictionReadout.kt", "ui/screens/dsp/BenedictionSubSection.kt").flatMap { rel ->
            // BENEDICTION_PURPOSE alone is exempt from this sweep: its "target" is the Regent's own ruled text (Inscribed Print L1, "Exactly as written",
            // 2026-11-17), overruling the internal-term ban for that line only. Its literals are cut from the source read; every other literal keeps the ban.
            readCode("src/main/java/com/voxmachinaaudio/player/$rel")
                .replace(Regex("internal const val BENEDICTION_PURPOSE =[\\s\\S]*?\\r?\\n\\r?\\n"), "").lines().flatMap { line ->
                Regex("\"([^\"\\\\]*)\"").findAll(line).map { it.groupValues[1].replace(Regex("\\$\\{[^}]*\\}"), "") }.toList() // template substitutions are code, not words
            }
        }
        assertTrue("literals were read", literals.size > 20)
        val derived = IdentityReason.entries.map { derive(inputs(display = shown(TemperedResolution.Identity(it)), demotes = true)).heardLine } +
            listOf(lifted(), lifted(reaches = false)).map { derive(inputs(display = shown(it))).heardLine } +
            derive(inputs(display = shown(TemperedResolution.Identity(IdentityReason.NOT_MEASURED))).copy(heardTrackHasStaleRow = true)).heardLine +
            derive(inputs(display = null, enabled = true)).heardLine + derive(inputs(display = null, enabled = false)).heardLine +
            derive(inputs(policyRefuses = true)).heardLine + derive(inputs(heretical = true)).heardLine +
            // Rite of the Gated Print: the two gated lines, derived and by their literals, are swept like every other line.
            listOf(BenedictionGate.NOT_LOUDNESS, BenedictionGate.PENITENT).map { g -> derive(inputs().copy(gate = g)).heardLine } +
            listOf("BassPrint requires Loudness Normalization to be enabled, and reaches each track once it has been measured.", "BassPrint is withheld under the Penitent fidelity policy.") +
            listOf(BENEDICTION_GATED_LINE, BENEDICTION_GATED_PENITENT_LINE, BENEDICTION_GIVE_BACK_NOTE, BENEDICTION_GIVE_BACK_NOTE_LINK) +
            listOf(BENEDICTION_LABEL, BENEDICTION_TAGLINE, BENEDICTION_APPLYING_TEXT, BENEDICTION_SOFT_GATE_TEXT, BENEDICTION_SOFT_GATE_LINK, BENEDICTION_HIGH_SPEED_HINT) // BENEDICTION_PURPOSE exempt (L1)
        for (s in literals + derived) for (b in banned) {
            assertFalse("\"$s\" contains \"$b\"", s.contains(b, ignoreCase = true))
        }
        assertEquals("Powered by the Engine's own QSS (Quadrature Sub-Octave Synthesis)", BENEDICTION_TAGLINE)
        assertEquals("BassPrint", BENEDICTION_LABEL)
        assertEquals(
            "BassPrint, through the mysteries of the Quadrature, alters each measured track according to its own sonic signature, " +
                "in two ways: first, it seamlessly raises, synthesizes, and shapes the sacred bass and sub-bass frequencies, " +
                "and second, proportionally lifts the highs to preserve clarity and detail. " +
                "It likewise labors in tandem with Loudness Normalization in order to preserve the same volume across tracks." +
                "\n\n" +
                "BassPrint only ever elevates to a preset target level, which can be set below.",
            BENEDICTION_PURPOSE,
        )
        assertEquals("Taking effect on this track…", BENEDICTION_APPLYING_TEXT)
    }

    /**
     * TA1 (what tested): the ruled wording, exact: the lifted heard line "Low bass raised +3.2 dB, loudness -0.6 dB."
     *   (short of the level: the same plus "The lift has reached its limit, short of the level you chose."); NO_TIER_ENABLED
     *   "BassPrint has nothing to apply here, and leaves this track unaltered."; the awaiting line "This track's measurement is
     *   out of date and awaits renewal; BassPrint leaves it unaltered."; the soft gate "Loudness Measurement is not in operation,
     *   so BassPrint reaches only the tracks already measured."; the DSD clause "Engaging BassPrint converts native DSD to PCM."
     * TA2 (user-observable): The listener reads exactly the sentences Linguistica ruled.
     * TA3 (semantics): the 2026-11-14 wording rulings ("loudness", not "track level"; "not in operation").
     */
    @Test
    fun `the ruled sentences are exact`() {
        assertEquals("Low bass raised +3.2 dB, loudness \u22120.6 dB.", derive(inputs(display = shown(lifted()))).heardLine)
        assertEquals(
            "Low bass raised +3.2 dB, loudness \u22120.6 dB. The lift has reached its limit, short of the level you chose.",
            derive(inputs(display = shown(lifted(reaches = false)))).heardLine,
        )
        assertEquals(
            "BassPrint has nothing to apply here, and leaves this track unaltered.",
            derive(inputs(display = shown(TemperedResolution.Identity(IdentityReason.NO_TIER_ENABLED)))).heardLine,
        )
        assertEquals(
            "This track's measurement is out of date and awaits renewal; BassPrint leaves it unaltered.",
            derive(inputs(display = shown(TemperedResolution.Identity(IdentityReason.NOT_MEASURED))).copy(heardTrackHasStaleRow = true)).heardLine,
        )
        assertEquals("Loudness Measurement is not in operation, so BassPrint reaches only the tracks already measured.", BENEDICTION_SOFT_GATE_TEXT)
        assertTrue(derive(inputs(display = shown(lifted()), demotes = true)).heardLine.endsWith("Engaging BassPrint converts native DSD to PCM."))
    }

    /**
     * TA1 (what tested): no BassPrint wording ("untouched" is retired) in any readout line (every IdentityReason, lifted, short
     *   of level, awaiting, no track on/off, refused, heretical, with the DSD clause) nor in the constants and the literals of
     *   the two sources.
     * TA2 (user-observable): The listener never reads "untouched"; BassPrint "leaves it unaltered".
     * TA3 (semantics): the Regent's ruled elevated copy.
     */
    @Test
    fun `no readout line says untouched`() {
        val lines = IdentityReason.entries.map { derive(inputs(display = shown(TemperedResolution.Identity(it)), demotes = true)).heardLine } +
            listOf(lifted(), lifted(reaches = false)).map { derive(inputs(display = shown(it), demotes = true)).heardLine } +
            derive(inputs(display = shown(TemperedResolution.Identity(IdentityReason.NOT_MEASURED))).copy(heardTrackHasStaleRow = true)).heardLine +
            derive(inputs(display = null, enabled = true)).heardLine + derive(inputs(display = null, enabled = false)).heardLine +
            derive(inputs(policyRefuses = true)).heardLine + derive(inputs(heretical = true)).heardLine +
            listOf(BenedictionGate.NOT_LOUDNESS, BenedictionGate.PENITENT).map { g -> derive(inputs().copy(gate = g)).heardLine } +
            listOf(BENEDICTION_LABEL, BENEDICTION_TAGLINE, BENEDICTION_PURPOSE, BENEDICTION_APPLYING_TEXT, BENEDICTION_SOFT_GATE_TEXT, BENEDICTION_HIGH_SPEED_HINT)
        for (l in lines) assertFalse("\"$l\"", l.contains("untouched", ignoreCase = true))
        for (rel in listOf("ui/viewmodel/BenedictionReadout.kt", "ui/screens/dsp/BenedictionSubSection.kt")) {
            val strings = readCode("src/main/java/com/voxmachinaaudio/player/$rel").lines().flatMap { line ->
                Regex("\"([^\"\\\\]*)\"").findAll(line).map { it.groupValues[1] }.toList()
            }
            for (s in strings) assertFalse("\"$s\" in $rel", s.contains("untouched", ignoreCase = true))
        }
    }

    /**
     * TA1 (what tested): source pin on BenedictionSubSection.kt (comments stripped): the Text drawing `readout.heardLine` and
     *   the Text drawing `readyLine` each carry `textAlign = TextAlign.Center` in their argument list.
     * TA2 (user-observable): The heard line and the readiness count sit centred under the slider.
     * TA3 (semantics): the Regent's ruled layout of the elevated copy.
     */
    @Test
    fun `the heard line and the readiness line are centred`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/ui/screens/dsp/BenedictionSubSection.kt")
        for (subject in listOf("readout.heardLine", "readyLine")) {
            val at = src.indexOf("$subject,")
            val start = src.lastIndexOf("Text(", at)
            val end = src.indexOf("modifier", at)
            assertTrue("$subject: a Text( call was found", at >= 0 && start >= 0 && end > at)
            assertTrue("$subject is centred", src.substring(start, end).contains("textAlign = TextAlign.Center"))
        }
    }

    private fun readCode(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) {
                if (f.exists()) return f.readText().lineSequence().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }.joinToString("\n")
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
