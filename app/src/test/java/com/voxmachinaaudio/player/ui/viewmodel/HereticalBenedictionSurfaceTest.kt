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
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.bt.BtCodec
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Basshead's Benediction G4 (execution doc §5.5a item 9 and item 12, "The surface arms"), the pure arms.
 *
 * TA1:
 * - [benedictionGiveBackCanFlow]'s heretical arm: the give-back flows iff Loudness Normalization is the source and the policy is not Penitent; the sink and DVC
 *   terms do not apply on that lane (every sink x DVC x HVC cell); the USB arm is unchanged;
 * - the kept passive note and its tap-through (source pin; the behaviour itself is in `BenedictionSubSectionComposeTest`). Rite of the Gated Print: the dialog
 *   predicate's and the Penitent note's tests are retired with the code they pinned (deleted, campaign section 5); the Penitent path's line is `BenedictionGatedReadoutTest`'s;
 * - the heretical readout lines: off, no track, the lifted line in its three returned-level cases and the limit clause, every dry reason (the engine's identity reasons
 *   in the USB lane's own words; the lane's three; a build failure; settling), and the applying signal from the session's built notch;
 * - the policy a session was built under is named when it refuses ("this playback began with"), and a stage kept under a new refusing policy says so and is never read
 *   as "withheld";
 * - one set of figures: the line, the Pipeline Card row and the export line all read the same [HereticalStageTruth], mapped from the snapshot.
 *
 * TA2: a listener on the heretical path is told what the stage in its own chain does, what level came back, and why a track plays untouched, in one wording with the USB path.
 * TA3: G4-I5 (displayed equals applied); items 8 and 9. (The Penitent note rulings it once cited are reversed by the Rite of the Gated Print and no longer tested here.)
 */
class HereticalBenedictionSurfaceTest {

    // ---- the give-back arm ----

    @Test
    fun `the heretical give-back flows exactly when the source is LOUDNESS and the policy is not Penitent, whatever the sink, DVC or HVC`() {
        for (source in NormalizationSource.entries) for (penitent in listOf(false, true)) for (sink in RgSink.entries) for (dvc in listOf(false, true)) for (hvc in listOf(false, true)) {
            val flows = benedictionGiveBackCanFlow(source, sink, dvc, hvc, heretical = true, penitent = penitent)
            assertEquals("source=$source penitent=$penitent sink=$sink dvc=$dvc hvc=$hvc", source == NormalizationSource.LOUDNESS && !penitent, flows)
        }
    }

    @Test
    fun `the USB arm is unchanged by the new parameters`() {
        val loud = NormalizationSource.LOUDNESS
        assertTrue(benedictionGiveBackCanFlow(loud, RgSink.DIGITAL, dvcEffective = true, hvcUsable = false))
        assertFalse(benedictionGiveBackCanFlow(loud, RgSink.DIGITAL, dvcEffective = false, hvcUsable = true))
        assertTrue(benedictionGiveBackCanFlow(loud, RgSink.HARDWARE, dvcEffective = false, hvcUsable = true))
        assertFalse(benedictionGiveBackCanFlow(loud, RgSink.HARDWARE, dvcEffective = true, hvcUsable = false))
        assertFalse(benedictionGiveBackCanFlow(loud, RgSink.DISABLED, dvcEffective = true, hvcUsable = true))
        assertFalse(benedictionGiveBackCanFlow(NormalizationSource.REPLAYGAIN, RgSink.DIGITAL, dvcEffective = true, hvcUsable = true))
        // Penitent without the heretical flag (never produced by the view model) does not change the USB arm.
        assertTrue(benedictionGiveBackCanFlow(loud, RgSink.DIGITAL, dvcEffective = true, hvcUsable = false, heretical = false, penitent = true))
    }

    private fun readCode(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) {
                if (f.exists()) {
                    return f.readText().replace("\r\n", "\n").lineSequence()
                        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
                }
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    /**
     * TA1: source pin on `BenedictionSubSection.kt` (comments stripped): the kept passive note's block (`if (benedictionShowsGiveBackNote(...)) {`) draws the
     *   one note and the one tap-through (an unselected `VoxChip(selected = false, onClick = onOpenNormalizationSettings, ...)`, `BENEDICTION_GIVE_BACK_NOTE_LINK`), with no condition on the path
     *   in the link; and the Penitent wording of the note, the dialog predicate and the once-ever flag's consumer are gone.
     * TA2: a listener whose gate is open but whose level cannot be returned still reads the quiet note with its way out; on Penitent the gate's own line
     *   speaks and no note is drawn there.
     * TA3: Rite of the Gated Print lock L5 (the note kept, unchanged) and section 5's closed deletion list; replaces the pin of the retired dialog predicate.
     */
    @Test
    fun `source pin - the kept note keeps its tap-through and the dialog predicate is gone`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/ui/screens/dsp/BenedictionSubSection.kt")
        assertFalse(src.contains("benedictionOwesGiveBackDialog"))
        assertFalse(src.contains("onGiveBackDialogShown"))
        assertFalse(src.contains("BENEDICTION_GIVE_BACK_NOTE_PENITENT"))
        val noteAt = src.indexOf("if (benedictionShowsGiveBackNote(")
        assertTrue(noteAt >= 0)
        val noteBlock = src.substring(noteAt, src.indexOf("Spacer(modifier = Modifier.height(voxDims.spacerSm))", noteAt))
        assertTrue("the note's own text is drawn", Regex("BENEDICTION_GIVE_BACK_NOTE(?![A-Z_])").containsMatchIn(noteBlock))
        assertTrue("the tap-through is the note's VoxChip", Regex("VoxChip\\([^)]*onClick = onOpenNormalizationSettings").containsMatchIn(noteBlock))
        assertFalse("the note's link is no longer a TextButton", noteBlock.contains("TextButton"))
        assertTrue(noteBlock.contains("BENEDICTION_GIVE_BACK_NOTE_LINK"))
        assertFalse("the link is not conditioned on the path", noteBlock.substringAfter("VoxChip(").contains("penitent"))
    }

    /**
     * TA1: the kept note names its cause ("the present output cannot carry it") and the shared link text is "Open normalization settings".
     * TA2: the quiet note names why the level is not returned, with the setting one tap away.
     * TA3: Rite of the Gated Print lock L5; split from the retired Penitent-note test, which also held these still-true assertions.
     */
    @Test
    fun `the kept note keeps its cause and its link text`() {
        assertTrue("the note names its cause", BENEDICTION_GIVE_BACK_NOTE.contains("because the present output cannot carry it"))
        assertEquals("the tap-through text is shared", "Open normalization settings", BENEDICTION_GIVE_BACK_NOTE_LINK)
    }

    // ---- the heretical readout ----

    private fun lifted(liftDb: Double = 3.2, netDb: Double = -4.0, reaches: Boolean = true) = TemperedResolution.Tempered(
        liftDb = liftDb, shelfGain = 0.45, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = netDb,
        reachesTarget = reaches, tiers = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING),
    )

    private fun truth(
        active: Boolean = true, lift: Double? = 3.2, net: Double? = -4.0, returned: Float = 0f, reaches: Boolean = true, dry: String? = null, built: Int = 7,
    ) = HereticalStageTruth(active, lift, net, returned, reaches, upperLiftDb = null, dryReason = dry, builtNotch = built)

    private fun inputs(stage: HereticalStageTruth?, live: Int = 7, policyRefuses: Boolean = false, enabled: Boolean = true) = BenedictionReadoutInputs(
        enabled = enabled, display = null, liveNotch = live, sourceIsDsd = false, policyRefuses = policyRefuses,
        heretical = true, demotesAtRememberedNotch = false, hereticalStage = stage, gate = BenedictionGate.OPEN,
    )

    private fun heard(stage: HereticalStageTruth?, live: Int = 7) = deriveBenedictionReadout(inputs(stage, live)).heardLine

    private fun usbLine(resolution: TemperedResolution, returned: Float = 0f) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = TemperedDisplay(resolution, 7), liveNotch = 7, sourceIsDsd = false, policyRefuses = false, heretical = false,
            demotesAtRememberedNotch = false, returnedDb = returned, gate = BenedictionGate.OPEN,
        ),
    ).heardLine

    @Test
    fun `off, and no track, are stated before any stage truth`() {
        assertEquals("BassPrint is off, and leaves this track unaltered.", heard(truth(), live = 0))
        assertEquals("BassPrint is off, and leaves this track unaltered.", heard(null, live = 0))
        assertEquals("BassPrint takes effect when a track begins to play.", heard(null))
    }

    @Test
    fun `the lifted line is the USB lane's wording in its three returned-level cases and the limit clause`() {
        assertEquals("Low bass raised +3.2 dB, loudness \u22124.0 dB.", heard(truth(returned = 0f)))
        assertEquals(usbLine(lifted(), 0f), heard(truth(returned = 0f)))
        assertEquals("Low bass raised +3.2 dB. Loudness Normalization returns the level this costs, so loudness is unchanged.", heard(truth(returned = 4f)))
        assertEquals(usbLine(lifted(), 4f), heard(truth(returned = 4f)))
        assertEquals("Low bass raised +3.2 dB, loudness \u22122.5 dB after Loudness Normalization returned 1.5 dB.", heard(truth(returned = 1.5f)))
        assertEquals(usbLine(lifted(), 1.5f), heard(truth(returned = 1.5f)))
        assertEquals(usbLine(lifted(reaches = false), 0f), heard(truth(reaches = false)))
        assertTrue(heard(truth(reaches = false)).endsWith("The lift has reached its limit, short of the level you chose."))
    }

    @Test
    fun `a stage not live says why, in the USB lane's own words for the engine's reasons and the lane's own for the rest`() {
        for (reason in IdentityReason.entries) {
            val line = heard(truth(active = false, lift = null, net = null, dry = reason.name))
            assertTrue("$reason", line.isNotBlank())
            assertEquals("$reason: the same words as the USB lane", usbLine(TemperedResolution.Identity(reason)), line)
        }
        val own = listOf("NO_LIBRARY_TRACK", "ROW_NOT_READ").map { heard(truth(active = false, lift = null, net = null, dry = it)) }
        assertEquals("the lane's two are distinct", 2, own.toSet().size)
        for (l in own) for (reason in IdentityReason.entries) assertNotEquals(usbLine(TemperedResolution.Identity(reason)), l)
        assertEquals("BassPrint reaches only the tracks of your library, and leaves this one unaltered.", own[0])
        assertEquals("This track's measurement could not be read in time; BassPrint leaves it unaltered until the next track or seek.", own[1])
        assertEquals("a build failure reads as the stage being unavailable", usbLine(TemperedResolution.Identity(IdentityReason.STAGE_UNAVAILABLE)), heard(truth(active = false, lift = null, net = null, dry = "BUILD_FAILED")))
        assertEquals("BassPrint takes effect as this track settles.", heard(truth(active = false, lift = null, net = null, dry = null)))
        assertEquals("an unknown reason leaves the track unaltered, never blank and never \"settling\" (G4 cure, B7)", "BassPrint leaves this track unaltered.", heard(truth(active = false, lift = null, net = null, dry = "SOMETHING_NEW")))
    }

    @Test
    fun `applying is the stale-rail compare of the built notch on the heretical lane`() {
        fun applying(built: Int, live: Int, stage: Boolean = true, refuses: Boolean = false) =
            deriveBenedictionReadout(inputs(if (stage) truth(built = built) else null, live, refuses)).applying
        assertFalse(applying(7, 7))
        assertTrue(applying(7, 5))
        assertTrue("a release to 0 is a rebuild too", applying(7, 0))
        assertTrue("a first turning on at a new session", applying(0, 7))
        assertFalse("no stage truth yet", applying(7, 5, stage = false))
        assertFalse("a refusing policy", applying(7, 5, refuses = true))
        // the USB lane's own table is unchanged: a PCM release shows nothing
        assertFalse(
            deriveBenedictionReadout(
                BenedictionReadoutInputs(true, TemperedDisplay(lifted(), 7), 5, sourceIsDsd = false, policyRefuses = false, heretical = false, demotesAtRememberedNotch = false, gate = BenedictionGate.OPEN),
            ).applying,
        )
    }

    // ---- item 11a on the readout ----

    @Test
    fun `a session built under a refusing policy names the policy it began with, and a stage kept under a new refusing policy says so`() {
        val builtUnderRefusal = deriveBenedictionReadout(
            BenedictionReadoutInputs(true, TemperedDisplay(TemperedResolution.Identity(IdentityReason.POLICY_REFUSES), 7), 7, false, policyRefuses = false, heretical = false, demotesAtRememberedNotch = false, gate = BenedictionGate.OPEN),
        ).heardLine
        assertEquals("Withheld under the fidelity policy this playback began with, which permits no alteration of the signal.", builtUnderRefusal)
        val presentRefusal = deriveBenedictionReadout(
            BenedictionReadoutInputs(true, null, 7, false, policyRefuses = true, heretical = false, demotesAtRememberedNotch = false, gate = BenedictionGate.OPEN),
        ).heardLine
        assertEquals("Withheld under the present fidelity policy, which permits no alteration of the signal.", presentRefusal)
        val kept = deriveBenedictionReadout(
            BenedictionReadoutInputs(true, TemperedDisplay(lifted(), 7), 7, false, policyRefuses = true, heretical = false, demotesAtRememberedNotch = false, returnedDb = 1.5f, gate = BenedictionGate.OPEN),
        ).heardLine
        assertEquals(usbLine(lifted(), 1.5f) + " The fidelity policy now in force withholds BassPrint from the next track.", kept)
        assertFalse("never read as withheld while the stage plays", kept.contains("Withheld"))
        // an identity display under a refusing policy is the present refusal, not a kept stage
        val idRefusing = deriveBenedictionReadout(
            BenedictionReadoutInputs(true, TemperedDisplay(TemperedResolution.Identity(IdentityReason.NOT_MEASURED), 7), 7, false, policyRefuses = true, heretical = false, demotesAtRememberedNotch = false, gate = BenedictionGate.OPEN),
        ).heardLine
        assertEquals(presentRefusal, idRefusing)
    }

    // ---- one set of figures: line, card, export, from one snapshot ----

    private fun snapshot() = HereticalDiagnosticsSnapshot(
        codec = BtCodec.UNKNOWN, sampleRateHz = 44_100, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Speaker", profile = null,
        outputRoute = HereticalRoute.Speaker, isNativeDsd = false,
    )

    @Test
    fun `the line, the card row and the export read one truth, mapped from the snapshot`() {
        assertNull(hereticalStageTruthOf(null))
        val snap = snapshot().copy(
            temperedActive = true, temperedLiftDb = 3.2, temperedNetLevelDb = -4.0, temperedReturnedDb = 1.5f, temperedReachesTarget = true,
            temperedDryReason = null, temperedBuiltNotch = 7,
        )
        val t = hereticalStageTruthOf(HereticalDiagnostics(snap))!!
        assertEquals(truth(returned = 1.5f), t)
        val line = heard(t)
        val card = benedictionCardRowTextOf(t.liftDb, t.netLevelDb, t.returnedDb, null)
        assertEquals("+3.2 dB · loudness \u22122.5 dB", card)
        assertTrue("line and card agree on the applied level \u22122.5", line.contains("\u22122.5") && card!!.contains("\u22122.5"))
        val export = hereticalStageExportSummary(t)!!
        assertTrue(export, export.contains("active=true") && export.contains("liftDb=3.2") && export.contains("netLevelDb=-4.0") && export.contains("returnedDb=1.5") && export.contains("builtNotch=7"))
        assertNull(hereticalStageExportSummary(null))
        // the engine card's wording is the same function's
        assertEquals(card, benedictionCardRowText(TemperedDisplay(lifted(), 7), 1.5f))
        assertNull(benedictionCardRowTextOf(null, -4.0, 0f, null))
        assertNull(benedictionCardRowTextOf(3.2, null, 0f, null))
        // a dry session maps its reason through
        val dry = hereticalStageTruthOf(HereticalDiagnostics(snapshot().copy(temperedDryReason = "ROW_NOT_READ", temperedBuiltNotch = 4)))!!
        assertEquals(false, dry.active)
        assertEquals("ROW_NOT_READ", dry.dryReason)
        assertEquals(4, dry.builtNotch)
    }
}
