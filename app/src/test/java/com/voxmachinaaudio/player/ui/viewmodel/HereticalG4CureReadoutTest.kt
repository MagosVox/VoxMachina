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
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Basshead's Benediction G4, the audit cures that reach the readout and the view model (cure items B2, B6, B7).
 *
 * TA1:
 * - B2: a session that stepped aside for the MediaCodec fallback reads as the stage being unavailable, in the USB lane's own
 *   `STAGE_UNAVAILABLE` words ("could not begin"), never as settling or as a bare identity;
 * - B7: an UNKNOWN dry reason (a future reason, an empty one, a mis-spelled one) reads as the neutral "unaltered" line, never as "settling" (which promises an effect);
 *   the ROW_NOT_READ line promises nothing "for now", and says when it ends ("until the next track or seek");
 * - B6: a heretical session whose dry reason is NO_LIBRARY_TRACK is never "applying" (a rebuild would change nothing, and none is sent), whatever the notch compare says; every
 *   other dry reason and a live stage are "applying" exactly when the built notch is not the live one; the view model cleans the stage only when the rebuild was dispatched
 *   (source pin: the method cannot be driven on the plain JVM, the view model needing the whole service graph).
 *
 * TA2: a listener's label never claims "Taking effect" for a change that was never sent, and never reads "settling" for a track BassPrint will not touch.
 * TA3: execution doc 5.5a items 6 and 9; cure items B2, B6, B7.
 */
class HereticalG4CureReadoutTest {

    private fun truth(dry: String?, active: Boolean = false, built: Int = 7) =
        HereticalStageTruth(active = active, liftDb = if (active) 3.2 else null, netLevelDb = if (active) -4.0 else null, returnedDb = 0f, reachesTarget = true, upperLiftDb = null, dryReason = dry, builtNotch = built)

    private fun readout(stage: HereticalStageTruth?, live: Int = 7) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = null, liveNotch = live, sourceIsDsd = false, policyRefuses = false,
            heretical = true, demotesAtRememberedNotch = false, hereticalStage = stage, gate = BenedictionGate.OPEN,
        ),
    )

    private fun usbLine(reason: IdentityReason) = deriveBenedictionReadout(
        BenedictionReadoutInputs(
            enabled = true, display = com.voxmachinaaudio.player.data.loudness.TemperedDisplay(TemperedResolution.Identity(reason), 7), liveNotch = 7, sourceIsDsd = false,
            policyRefuses = false, heretical = false, demotesAtRememberedNotch = false, gate = BenedictionGate.OPEN,
        ),
    ).heardLine

    // ---- B2 ----

    @Test
    fun `a failed stage build reads as the stage being unavailable, in the USB lane's words`() {
        val unavailable = usbLine(IdentityReason.STAGE_UNAVAILABLE)
        assertTrue(unavailable, unavailable.contains("could not begin"))
        for (reason in listOf("BUILD_FAILED")) {
            assertEquals(reason, unavailable, readout(truth(reason)).heardLine)
        }
        // and none of them is the settling line, the unaltered line or the stand-aside line
        for (reason in listOf("BUILD_FAILED")) {
            val line = readout(truth(reason)).heardLine
            assertNotEquals("BassPrint takes effect as this track settles.", line)
            assertNotEquals("BassPrint leaves this track unaltered.", line)
            assertFalse(line.contains("stands aside"))
        }
    }

    // ---- B7 ----

    @Test
    fun `an unknown dry reason is the neutral unaltered line, never settling`() {
        val neutral = "BassPrint leaves this track unaltered."
        for (reason in listOf("SOMETHING_NEW", "", " ", "row_not_read", "NO_LIBRARY_TRACK ", "UNKNOWN", "REQUEST_SUPERSEDED")) {
            val line = readout(truth(reason)).heardLine
            assertEquals("'$reason'", neutral, line)
            assertNotEquals("settling promises an effect that will not come", "BassPrint takes effect as this track settles.", line)
        }
        // a null reason with no live stage is the one case that IS settling (the session has not yet published its stage)
        assertEquals("BassPrint takes effect as this track settles.", readout(truth(null)).heardLine)
    }

    @Test
    fun `the ROW_NOT_READ line promises nothing for now and says when it ends`() {
        val line = readout(truth("ROW_NOT_READ")).heardLine
        assertEquals("This track's measurement could not be read in time; BassPrint leaves it unaltered until the next track or seek.", line)
        assertFalse(line, line.contains("for now"))
        assertTrue(line, line.contains("until the next track or seek"))
    }

    // ---- B6 ----

    @Test
    fun `a NO_LIBRARY_TRACK session is never applying, and every other session is applying exactly when its built notch is not the live one`() {
        // the mask: built 7, live 3 (a release since): applying everywhere but the notch-independent reason
        assertFalse("NO_LIBRARY_TRACK is notch-independent", readout(truth("NO_LIBRARY_TRACK", built = 7), live = 3).applying)
        assertFalse(readout(truth("NO_LIBRARY_TRACK", built = 0), live = 5).applying)
        for (reason in listOf("ROW_NOT_READ", "BUILD_FAILED", "NOT_MEASURED", "SOMETHING_NEW", null)) {
            assertTrue("$reason: built 7, live 3", readout(truth(reason, built = 7), live = 3).applying)
            assertFalse("$reason: built = live", readout(truth(reason, built = 7), live = 7).applying)
        }
        assertTrue("a live stage at another notch is applying", readout(truth(null, active = true, built = 7), live = 3).applying)
        assertFalse("a live stage at its notch is not", readout(truth(null, active = true, built = 7), live = 7).applying)
        assertFalse("no stage truth yet", readout(null, live = 3).applying)
    }

    @Test
    fun `source pin - the view model cleans the stage only when the rebuild was dispatched, and sends none for NO_LIBRARY_TRACK`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
        val at = src.indexOf("ApplyTemperedRoute.HERETICAL_REBUILD -> {")
        assertTrue(at >= 0)
        val block = src.substring(at, src.indexOf("ApplyTemperedRoute.DSD_REGIME_REBUILD", at))
        assertTrue(block.contains("val dryReason = hereticalStageTruthOf(_pipelineDiagnostics.value)?.dryReason"))
        assertTrue("clean only when the rebuild was dispatched, or none is owed", block.contains("if (dryReason == \"NO_LIBRARY_TRACK\" || notifyHereticalDspConfigChanged()) {"))
        assertEquals("one markClean in the heretical arm, behind that condition", 1, Regex("""markClean""").findAll(block).count())
        assertTrue("the dispatch is not unconditional", !Regex("""^\s*notifyHereticalDspConfigChanged\(\)\s*$""", RegexOption.MULTILINE).containsMatchIn(block))
        val fn = src.substringAfter("private fun notifyHereticalDspConfigChanged(): Boolean {").substringBefore("\n    }\n")
        assertTrue("false when the policy is not heretical", fn.contains("if (!_fidelityPolicy.value.isHeretical()) return false"))
        assertTrue("false when no service is bound", fn.contains("val svc = playbackService ?: return false"))
        assertTrue("true only after the rebuild was scheduled", fn.contains("svc.requestHereticalRebuildForDspChange()") && fn.trimEnd().endsWith("return true"))
    }

    // ---- helpers ----

    private fun file(rel: String): java.io.File {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) if (f.exists()) return f
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    private fun readFile(rel: String) = file(rel).readText().replace("\r\n", "\n")

    private fun readCode(rel: String): String = readFile(rel).lineSequence()
        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
}
