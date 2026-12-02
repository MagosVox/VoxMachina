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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Basshead's Benediction G4, the Magos Errant's P2-a ("a release during a build is never lost"; the Regent, 2026-11-15: "Cure both as USB does"): the heretical lane's
 * copy of USB's `!wasReservoir && isReservoir` edge. The install stamps the session's birth (`sessionStartTs`) on its snapshot; the view model's heretical diagnostics collector fires on a NEW
 * stamp (one local, as USB's) and re-marks TEMPERED dirty only where the built notch is not the live notch; the existing `shouldRetryTemperedApply` retry then applies.
 *
 * ## What is a pin here, and why (disclosed)
 * The collector lives inside `PlaybackViewModel.bindService(service: PlaybackService, ...)`, one lambda inside a ~1000-line binding of a concrete Android service; no test in this tree drives
 * `bindService` against a fake (see `PlaybackViewModelReseatCollectorGuardTest`, `QuietSurfaceViewModelWiringTest`), the project carries no mocking library, and the decision has no pure seam
 * (the existing `BenedictionProducerSeamsTest` pins the USB sibling the same way). A behavioural drive needs a production extraction (a pure `bornSessionNeedsTemperedRemark(...)`), which this
 * test lane may not make: so the five rules are pinned clause by clause on the comment-stripped source of the one collector, in the order the block runs them. The stamp's carriage is
 * BEHAVIOURAL in `HereticalPipelineLiveFieldsTest` (the install wiring and `withLiveFields`); the install sites are pinned here (the lifecycle manager needs a live `HereticalStreamingSession`
 * and a device route, which no JVM seam builds).
 *
 * TA1: every test below is a PIN. TA2: a listener who releases the slider while a track is being built has the release applied once the session lands, never lost, never looping.
 * TA3: G4 P2-a (a) the defect, (b) a re-emit never re-marks, (c) equal notch marks nothing, (d) NO_LIBRARY_TRACK exempt, (e) stamp 0 ignored; the three install sites.
 */
class HereticalBirthStampPinsTest {

    private fun readCode(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (file in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) {
                if (file.exists()) {
                    return file.readText().replace("\r\n", "\n").lineSequence()
                        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
                }
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    private val main = "src/main/java/com/voxmachinaaudio/player"

    /** The collector's body: from its one local to the existing retry. */
    private fun collector(): String {
        val vm = readCode("$main/ui/viewmodel/PlaybackViewModel.kt")
        val start = vm.indexOf("var lastSessionStamp = 0L")
        assertTrue("the collector's one local exists", start > 0)
        val retry = vm.indexOf("shouldRetryTemperedApply(", start)
        assertTrue("the retry follows", retry > start)
        return vm.substring(start, retry)
    }

    /**
     * TA1 (PIN, P2-a a and b): the stamp is ONE local declared in the launched collector (not a field: it dies with the collector and is reseated with it), compared by inequality to the
     *   snapshot's stamp and assigned INSIDE the guard, before the notch compare, so a re-emit carrying the same stamp (route, gain, filter, the 275 ms settle) is a no-op by construction and
     *   the stamp cannot be left stale by an early exit. The re-mark is inside the compare's braces, the single TEMPERED mark before the retry.
     */
    @Test
    fun `the collector fires once per new stamp and records it before comparing`() {
        val c = collector()
        val guard = c.indexOf("born.sessionStartTs != lastSessionStamp")
        val record = c.indexOf("lastSessionStamp = born.sessionStartTs")
        val compare = c.indexOf("born.temperedBuiltNotch != liveNotch")
        val mark = c.indexOf("dspApplyOrchestrator.markDirty(DspApplyStage.TEMPERED)")
        assertTrue("order: guard $guard record $record compare $compare mark $mark", 0 < guard && guard < record && record < compare && compare < mark)
        assertEquals("the stamp is assigned in one place besides its declaration", 1, Regex("lastSessionStamp = ").findAll(c.substringAfter("var lastSessionStamp = 0L")).count())
        assertEquals("exactly one TEMPERED re-mark in the collector before the retry", 1, Regex("markDirty\\(DspApplyStage\\.TEMPERED\\)").findAll(c).count())
        assertFalse("no other stage is cleaned or marked here", c.contains("markAllClean") || c.contains("markClean") || Regex("markDirty\\(DspApplyStage\\.(?!TEMPERED)").containsMatchIn(c))
        val vm = readCode("$main/ui/viewmodel/PlaybackViewModel.kt")
        assertFalse("the stamp is a local, never a field", Regex("(private|internal)\\s+(var|val)\\s+lastSessionStamp").containsMatchIn(vm))
        assertEquals("one declaration of the stamp in the file", 1, Regex("lastSessionStamp = 0L").findAll(vm).count())
    }

    /**
     * TA1 (PIN, P2-a c, d, e): in the one guard, stamp 0 is ignored (`!= 0L`, a snapshot that is not a session's birth); the re-mark requires a live notch (`engine?.temperedSlider` non-null),
     *   exempts `NO_LIBRARY_TRACK` (the readout masks it and the rebuild arm skips it) and is made only where the built notch differs from the live notch (equal marks nothing). The three
     *   are one conjunction, so no branch re-marks without all of them.
     */
    @Test
    fun `stamp zero, NO_LIBRARY_TRACK and an equal notch mark nothing`() {
        val c = collector()
        assertTrue("stamp 0 is ignored", c.contains("born.sessionStartTs != 0L && born.sessionStartTs != lastSessionStamp"))
        assertTrue("the live notch is the engine's slider, read now", c.contains("val liveNotch = engine?.temperedSlider"))
        assertTrue(
            "the re-mark's one conjunction: a live notch, not NO_LIBRARY_TRACK, a differing built notch",
            c.contains("liveNotch != null && born.temperedDryReason != \"NO_LIBRARY_TRACK\" && born.temperedBuiltNotch != liveNotch"),
        )
        val markAt = c.indexOf("dspApplyOrchestrator.markDirty(DspApplyStage.TEMPERED)")
        val ifAt = c.lastIndexOf("if (", markAt)
        assertTrue("the re-mark sits directly under the conjunction", c.substring(ifAt, markAt).count { it == '\n' } == 1)
        assertTrue("born is the heretical snapshot or null", c.contains("(diag as? com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics)?.snapshot"))
    }

    /**
     * TA1 (PIN, P2-a, the retry): the collector's block is followed by the one retry (the USB idiom's `dirty && hasPacing`), so a re-mark made here is applied in the same emission:
     *   `shouldRetryTemperedApply(isDirty(TEMPERED), diag is HereticalDiagnostics)` then `applyTemperedNow()`.
     */
    @Test
    fun `the re-mark is followed by the retry in the same emission`() {
        val vm = readCode("$main/ui/viewmodel/PlaybackViewModel.kt")
        val mark = vm.indexOf("dspApplyOrchestrator.markDirty(DspApplyStage.TEMPERED)", vm.indexOf("var lastSessionStamp = 0L"))
        val retry = vm.indexOf("shouldRetryTemperedApply(", mark)
        val apply = vm.indexOf("applyTemperedNow()", retry)
        assertTrue("order: $mark $retry $apply", 0 < mark && mark < retry && retry < apply)
        val between = vm.substring(retry, apply)
        assertTrue(between.contains("dspApplyOrchestrator.isDirty(DspApplyStage.TEMPERED)"))
        assertTrue(between.contains("hasPacing = diag is com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics"))
    }

    /**
     * TA1 (PIN, P2-a, install sites): each of the three installs (PCM, AAudio, DSD) mints `sessionStartTs` from the clock (`System.currentTimeMillis()`, never 0 in practice) and hands
     *   the pipeline the session's snapshot WITH that same stamp: three `onSessionInstalled` invocations, each `.copy(sessionStartTs = sessionStartTs)`, each after its own mint and in the
     *   same function as the mint (so the stamp the view model sees is the one the Wayward session-start event carries). No install site invokes it bare.
     */
    @Test
    fun `every install site hands the pipeline a snapshot with the minted stamp`() {
        val lm = readCode("$main/heretical/HereticalLifecycleManager.kt")
        val invokes = Regex("onSessionInstalled\\?\\.invoke\\(([^\n]*)\\)").findAll(lm).toList()
        assertEquals("three installs", 3, invokes.size)
        for (m in invokes) assertTrue("the install carries the stamp: ${m.value}", m.groupValues[1].contains("session.currentDiagSnapshot().copy(sessionStartTs = sessionStartTs)"))
        val mints = Regex("val sessionStartTs = System\\.currentTimeMillis\\(\\)").findAll(lm).toList()
        assertEquals("three mints", 3, mints.size)
        for ((i, inv) in invokes.withIndex()) {
            val mint = mints[i].range.last + 1
            assertTrue("install $i follows its own mint", mint < inv.range.first)
            val between = lm.substring(mint, inv.range.first)
            assertFalse("install $i uses its own mint (no other mint between)", between.contains("val sessionStartTs = "))
            assertTrue("install $i: the mint also feeds the session-start event", between.contains("emitWaywardSessionStart(credit, session, sessionStartTs)"))
            assertTrue("install $i: the mint is the manager's current stamp", between.contains("currentSessionStartTs = sessionStartTs"))
        }
    }

    /**
     * TA1 (PIN, P2-a, the carriage): the snapshot's `sessionStartTs` defaults to 0 (a snapshot that is not an install's is never a birth), and `withLiveFields` copies the live value
     *   through. Its behaviour is witnessed in `HereticalPipelineLiveFieldsTest`; this pins the default and the line.
     */
    @Test
    fun `the stamp defaults to zero and withLiveFields carries it`() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null, sampleRateHz = 48_000, bitsPerSample = 24, isCodecWitnessed = false, deviceProductName = "x", profile = null,
        )
        assertEquals("a snapshot that is not an install's is unstamped", 0L, snap.sessionStartTs)
        val pipeline = readCode("$main/heretical/HereticalPipeline.kt")
        assertTrue(pipeline.contains("sessionStartTs = live.sessionStartTs,"))
    }
}
