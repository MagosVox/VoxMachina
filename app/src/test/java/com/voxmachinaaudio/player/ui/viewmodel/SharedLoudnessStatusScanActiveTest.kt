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

import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Released Measure G3b (W2, W10, invariants I26, I16): [chooseSharedLoudnessStatus] with the
 * `scanActiveRecently` input, and the coverage poll's per-cycle guard and bounded WorkManager read.
 */
class SharedLoudnessStatusScanActiveTest {

    private fun snap(total: Long, measured: Int, stale: Int = 0) = LoudnessCoverageWitness.Snapshot(
        totalTracks = total, measuredTracks = measured, unreadableTracks = 0, staleLowBandTracks = stale,
    )

    private val admitted = ScanGovernor.Verdict.Admitted(workerCeiling = 1)
    private val charger = ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.NOT_CHARGING)

    /** Unmeasured work remains, so the queue branch is the one under test (stale lanes untouched). */
    private val partial = snap(100, 40)

    private fun choose(
        queue: LoudnessAcquisitionStatus,
        verdict: ScanGovernor.Verdict,
        running: Boolean,
        active: Boolean,
        s: LoudnessCoverageWitness.Snapshot = partial,
    ) = chooseSharedLoudnessStatus(s, true, queue, verdict, running, scanActiveRecently = active)

    /** I26: no scan claim recently, queue says MEASURING: the Backfill reading speaks instead. */
    @Test
    fun `queue MEASURING with no recent scan takes the backfill reading`() {
        val m = LoudnessAcquisitionStatus.MEASURING
        assertEquals(LoudnessAcquisitionStatus.MEASURING, choose(m, admitted, running = true, active = false))
        assertEquals(LoudnessAcquisitionStatus.WAITING_TO_RESUME, choose(m, admitted, running = false, active = false))
    }

    @Test
    fun `queue MEASURING with no recent scan and a halted backfill keeps the backfill halt reason`() {
        val m = LoudnessAcquisitionStatus.MEASURING
        assertEquals(LoudnessAcquisitionStatus.WAITING_FOR_CHARGER, choose(m, charger, running = true, active = false))
        assertEquals(LoudnessAcquisitionStatus.WAITING_FOR_CHARGER, choose(m, charger, running = false, active = false))
    }

    /** I26: while a scan is active (or recent) the queue's MEASURING stands, whatever Backfill says. */
    @Test
    fun `queue MEASURING with a recent scan stays MEASURING`() {
        val m = LoudnessAcquisitionStatus.MEASURING
        for (v in listOf(admitted, charger)) for (r in listOf(true, false)) {
            assertEquals(m, choose(m, v, running = r, active = true))
        }
    }

    /** I26: a queue Halt reason is never replaced, active or not. */
    @Test
    fun `a queue halt is never replaced`() {
        val halts = listOf(
            LoudnessAcquisitionStatus.PAUSED_FOR_HEAT,
            LoudnessAcquisitionStatus.WAITING_FOR_CHARGER,
            LoudnessAcquisitionStatus.PAUSED_DURING_PLAYBACK,
        )
        for (h in halts) for (active in listOf(true, false)) for (v in listOf(admitted, charger)) for (r in listOf(true, false)) {
            assertEquals("$h active=$active v=$v running=$r", h, choose(h, v, running = r, active = active))
        }
    }

    /** The default (true) leaves a caller that does not pass the input on the prior behaviour. */
    @Test
    fun `the default leaves the queue status untouched`() {
        assertEquals(
            LoudnessAcquisitionStatus.MEASURING,
            chooseSharedLoudnessStatus(partial, true, LoudnessAcquisitionStatus.MEASURING, charger, false),
        )
    }

    /** The replacement never resurrects a status the earlier branches nulled. */
    @Test
    fun `disabled or nothing remaining is still null whatever scanActiveRecently says`() {
        for (active in listOf(true, false)) {
            assertNull(chooseSharedLoudnessStatus(partial, false, LoudnessAcquisitionStatus.MEASURING, admitted, true, active))
            assertNull(chooseSharedLoudnessStatus(snap(100, 100), true, LoudnessAcquisitionStatus.MEASURING, admitted, true, active))
        }
    }

    /** Only-stale work already took the Backfill reading; scanActiveRecently does not move it. */
    @Test
    fun `only stale work is unmoved by scanActiveRecently`() {
        val s = snap(100, 100, stale = 5)
        for (active in listOf(true, false)) {
            assertEquals(LoudnessAcquisitionStatus.MEASURING, choose(LoudnessAcquisitionStatus.PAUSED_FOR_HEAT, admitted, true, active, s))
            assertEquals(LoudnessAcquisitionStatus.WAITING_FOR_CHARGER, choose(LoudnessAcquisitionStatus.MEASURING, charger, false, active, s))
        }
    }

    // ---- I16 coverage poll: no behavioural seam on the JVM (the poll is an inline viewModelScope coroutine in
    // PlaybackViewModel, constructed over the engine and Room singletons), so these are source pins, comments stripped.

    private val vmSource: String by lazy {
        readCode("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
    }

    private fun pollBody(): String {
        val start = vmSource.indexOf("val backfillGovernorShell")
        assertTrue("poll anchor present", start >= 0)
        val end = vmSource.indexOf("LOUDNESS_COVERAGE_POLL_MS)", start)
        assertTrue("poll delay present", end > start)
        return vmSource.substring(start, end)
    }

    /** I16: the loop body is runGuardedPollCycle as its first statement; the delay sits outside the guarded lambda. */
    @Test
    fun `the coverage poll body is runGuardedPollCycle with the delay outside`() {
        val body = pollBody()
        val whileIdx = body.indexOf("while (true) {")
        val guardIdx = body.indexOf("runGuardedPollCycle(\"LoudnessCoveragePoll\") {")
        assertTrue("guard opens inside the loop, first statement", whileIdx >= 0 && guardIdx > whileIdx)
        assertTrue("nothing but whitespace between while and guard", body.substring(whileIdx + "while (true) {".length, guardIdx).isBlank())
        assertTrue("the status assignment sits inside the guard", body.indexOf("_loudnessAcquisitionStatus.value") > guardIdx)
        assertTrue("the count reads sit inside the guard", body.indexOf("songDaoRef.countAll()") > guardIdx)
        assertTrue("the delay follows the guard (the loop continues)", body.trimEnd().endsWith("kotlinx.coroutines.delay("))
        assertTrue("the guard closes before the delay", body.lastIndexOf("}") > body.indexOf("scanActiveRecently ="))
        assertTrue("no try in the poll body", !body.contains("try {"))
    }

    /** I16/W10: the WorkManager read goes through readBoundedOrFalse with the 5 s constant. */
    @Test
    fun `the WorkManager read is bounded by readBoundedOrFalse`() {
        val body = pollBody()
        val re = Regex(
            """val backfillRunning = readBoundedOrFalse\(BACKFILL_RUNNING_READ_TIMEOUT_MS\)\s*\{\s*""" +
                """com\.voxmachinaaudio\.player\.data\.loudness\.scan\.BackfillWorkerInitializer\s*""" +
                """\.isBackfillRunning\(context\.applicationContext\)\s*\}""",
        )
        assertTrue("isBackfillRunning wrapped in readBoundedOrFalse(...)", re.containsMatchIn(body))
        // Rite of the Abiding Measure: the poll's bound is the re-kick's bound, one shared constant (the alias is followed).
        assertTrue(
            "the poll's timeout aliases the shared run-state bound",
            Regex(
                """BACKFILL_RUNNING_READ_TIMEOUT_MS\s*=\s*com\.voxmachinaaudio\.player\.data\.loudness\.scan\.""" +
                    """BackfillWorkerInitializer\.RUN_STATE_READ_TIMEOUT_MS""",
            ).containsMatchIn(vmSource),
        )
        assertEquals(
            "timeout constant is 5 s",
            5_000L,
            com.voxmachinaaudio.player.data.loudness.scan.BackfillWorkerInitializer.RUN_STATE_READ_TIMEOUT_MS,
        )
    }

    /** The helpers' shape: cancellation rethrown ahead of the catch-all; the read is withTimeoutOrNull ?: false. */
    @Test
    fun `the helpers keep their shape`() {
        val g = vmSource.substring(vmSource.indexOf("internal suspend fun runGuardedPollCycle"))
        val c1 = g.indexOf("catch (e: kotlinx.coroutines.CancellationException)")
        val c2 = g.indexOf("catch (e: Exception)")
        assertTrue(c1 in 0 until c2 && g.substring(c1, c2).contains("throw e"))
        assertTrue(Regex("""withTimeoutOrNull\(timeoutMs\)\s*\{\s*read\(\)\s*\}\s*\?:\s*false""").containsMatchIn(vmSource))
    }

    /** I26: the poll hands the broker's reading to the chooser. */
    @Test
    fun `the poll passes the shared broker scanActiveRecently to the chooser`() {
        assertTrue(
            pollBody().contains(
                "scanActiveRecently = com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.shared.scanActiveRecently",
            ),
        )
    }

    /** The poll cadence is the broker's named interval, not a second literal. */
    @Test
    fun `the poll cadence is the broker COVERAGE_POLL_INTERVAL_MS`() {
        assertTrue(
            Regex(
                """LOUDNESS_COVERAGE_POLL_MS\s*=\s*com\.voxmachinaaudio\.player\.data\.loudness\.scan\.""" +
                    """LoudnessDecodeBroker\.COVERAGE_POLL_INTERVAL_MS""",
            ).containsMatchIn(vmSource),
        )
    }

    private fun readCode(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) {
                if (f.exists()) return f.readText().lineSequence()
                    .filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }
                    .joinToString("\n")
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }
}
