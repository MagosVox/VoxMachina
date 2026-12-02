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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Founded Chain, Builds 1, 3 and the engine's policy hook: source pins for the paths a JVM test cannot run (the service's `onCreate` needs a
 * live Android service; `PlaybackEngine.setFidelityPolicy` needs the whole engine). Each pin pairs a mutant control: the same predicate over the source
 * with the property deleted or moved must fail.
 *
 * DECLARED: these prove the TEXT and its ORDER, not the run. The run is the G8 launch witness (mandatory: this edits PlaybackService construction).
 * The behaviours they call are proven on the real engine in `RoomStartupRestoreStateTest`, `RoomStartupRestoreBodyTest` and `RoomStartupAbandonLaunchTest`.
 */
class PlaybackServiceFoundedChainWiringTest {

    private fun main(rel: String): String {
        val path = "src/main/java/com/voxmachinaaudio/player/$rel"
        return listOf(File(path), File("app/$path"), File("../app/$path")).first { it.exists() }.readText().replace("\r\n", "\n")
    }

    /** Code lines only, trimmed: statement positions, never comment mentions. */
    private fun codeLines(src: String): List<String> =
        src.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") && !it.startsWith("*") && !it.startsWith("/*") }

    private fun idx(lines: List<String>, needle: String) = lines.indexOfFirst { it.contains(needle) }

    private val order = listOf(
        "creedWitnessTrigger.coldStart(policy)",
        "engine.restoreLastKnownOutputRate(",
        "seedSavedDspSettings(",
        "startRoomRestore()",
        "registerUsbReceivers()",
        "fullyInitialized = true",
    )

    private fun inOrder(lines: List<String>): Boolean {
        val at = order.map { idx(lines, it) }
        return at.all { it >= 0 } && at.zipWithNext().all { (a, b) -> a < b }
    }

    @Test
    fun `onCreate seeds the four settings after the policy and rate seeds, restores the room, and both precede the receivers and fullyInitialized`() {
        val lines = codeLines(main("service/PlaybackService.kt"))
        assertTrue("seed, then restore, between the policy/rate seeds and registerUsbReceivers", inOrder(lines))
        // Mutants: the seed moved above the policy seed; the restore moved after the receivers; the seed deleted.
        val seedLine = lines.first { it.contains("seedSavedDspSettings(") }
        val aboveCold = lines.toMutableList().also { it.remove(seedLine); it.add(idx(lines, "creedWitnessTrigger.coldStart(policy)"), seedLine) }
        assertFalse("mutant: seed before the policy seed", inOrder(aboveCold))
        val afterReceivers = lines.toMutableList().also { it.remove("startRoomRestore()"); it.add(idx(lines, "registerUsbReceivers()") + 1, "startRoomRestore()") }
        assertFalse("mutant: restore after the receivers", inOrder(afterReceivers))
        assertFalse("mutant: no seed", inOrder(lines.filterNot { it.contains("seedSavedDspSettings(") }))
        // The seed hands the engine's one act and reads all four stores.
        val src = main("service/PlaybackService.kt")
        val block = src.substring(src.indexOf("seedSavedDspSettings("), src.indexOf("startRoomRestore()", src.indexOf("seedSavedDspSettings(")))
        for (needle in listOf("seed = engine::seedDspSettings", "eqStore.configuration.first()", "roomStore.configuration.first()", "crossfeedStore.configuration.first()", "auditoryCompStore.configuration.first()")) {
            assertTrue("seed block names $needle", block.contains(needle))
        }
    }

    @Test
    fun `the restore is a plain IO launch from the service scope, after arming (source pin)`() {
        val src = main("service/PlaybackService.kt")
        val body = src.substring(src.indexOf("private fun startRoomRestore()"), src.indexOf("private fun registerUsbReceivers()"))
        val code = body.lines().filterNot { it.trim().startsWith("//") || it.trim().startsWith("*") || it.trim().startsWith("/*") }.joinToString("\n")
        val launchCall = "serviceScope.launch(Dispatchers.IO) {"
        fun ok(t: String): Boolean {
            val arm = t.indexOf("if (!engine.armRoomRestore()) return")
            val launch = t.indexOf(launchCall)
            return arm in 0 until launch
        }
        assertTrue(ok(code))
        assertFalse("mutant: armed after the launch", ok(code.replace("if (!engine.armRoomRestore()) return", "").replace(launchCall, "$launchCall\nif (!engine.armRoomRestore()) return")))
        assertFalse("mutant: no launch", ok(code.replace(launchCall, "run {")))
        // Absence pins: no start mode, no job handed to the engine (the restore is first-wins on the manager's flag, not a cancellable job).
        assertFalse("no ATOMIC start", code.contains("ATOMIC") || code.contains("CoroutineStart"))
        assertFalse("no job handed over", code.contains("attachRoomRestoreJob"))
        assertTrue("control: the predicate sees a planted ATOMIC", (code + "\nstart =CoroutineStart.ATOMIC").contains("ATOMIC"))
        assertTrue("the fit rate: current rate, else the last known output rate, else 48000",
            code.contains("engine.currentSampleRateHz ?: engine.lastKnownOutputRateHz.takeIf { it > 0 } ?: 48000"))
        assertTrue("the restore never marks Apply Now", !code.contains("markDirty"))
    }

    @Test
    fun `the EQ idle readout is republished once by the ViewModel at bind, not by setFidelityPolicy (source pin)`() {
        val eng = main("engine/PlaybackEngine.kt")
        val from = eng.indexOf("fun setFidelityPolicy(")
        val body = eng.substring(from, eng.indexOf("\n    }\n", from))
        assertFalse("setFidelityPolicy no longer republishes", body.contains("republishEqDiagnostics"))
        assertTrue("control: the predicate sees a planted call", (body + "\ndspChainManager.republishEqDiagnostics()").contains("republishEqDiagnostics"))
        val vm = main("ui/viewmodel/PlaybackViewModel.kt").lines().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        assertEquals("the ViewModel republishes once", 1, Regex("eng[.]republishEqDiagnostics[(][)]").findAll(vm).count())
        assertFalse("mutant: deleted", vm.replace("eng.republishEqDiagnostics()", "").contains("eng.republishEqDiagnostics()"))
        assertTrue(eng.contains("fun republishEqDiagnostics() = dspChainManager.republishEqDiagnostics()"))
    }

    @Test
    fun `seedRoom is gone at both layers, the private seedRoomIntent stands, and abortedLaunchEpoch is volatile (source pin)`() {
        val dsp = main("engine/dsp/DspChainManager.kt")
        val eng = main("engine/PlaybackEngine.kt")
        assertFalse(Regex("fun seedRoom[(]").containsMatchIn(dsp)); assertFalse(Regex("fun seedRoom[(]").containsMatchIn(eng))
        assertTrue(dsp.contains("private fun seedRoomIntent("))
        assertTrue("control", Regex("fun seedRoom[(]").containsMatchIn(dsp +"\nfun seedRoom(c: X)"))
        val coord = main("engine/coordinator/PlaybackCoordinator.kt")
        assertTrue(coord.contains("@Volatile private var abortedLaunchEpoch: Long"))
        assertFalse("mutant control", coord.replace("@Volatile private var abortedLaunchEpoch", "private var abortedLaunchEpoch").contains("@Volatile private var abortedLaunchEpoch"))
    }

    @Test
    fun `the engine's seed, failure and restore entries delegate to the one manager (source pin)`() {
        val src = main("engine/PlaybackEngine.kt")
        for (needle in listOf(
            "= dspChainManager.seedDspSettings(eq, crossfeed, auditoryComp, room)",
            "get() = dspChainManager.roomSeedFromStore",
            "get() = dspChainManager.roomRestoreFailure",
            "fun armRoomRestore(): Boolean = dspChainManager.armRoomRestore()",
            "fun abandonRoomRestore() = dspChainManager.abandonRoomRestore()",
        )) assertTrue("engine delegates: $needle", src.contains(needle))
        assertFalse("the engine no longer carries the job hand-over", src.contains("attachRoomRestoreJob"))
    }
}
