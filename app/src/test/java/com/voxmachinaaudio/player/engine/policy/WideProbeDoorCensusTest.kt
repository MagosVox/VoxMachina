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

package com.voxmachinaaudio.player.engine.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Chosen Measure Campaign I, G1 fold 5 (T22, Juris P1): the Pinned Doors census for the Wide fold-to-mono admission. The
 * queue doors that probe a track (cold StartTrack, T14 immediate-cut build, prewarm build) cannot be driven from a plain
 * JVM (they run on the bridge's coroutines over a USB session), so their wiring is pinned from source, in the shape of
 * `ResamplerCeilingDoorsTest` (the filter-mode door census): every `orch.probe(` in `app/src/main` outside the dead
 * `PlaybackEngine.onFileSelected` must pass `foldToMonoAdmitted = wideStereoConformApplies(<its door's policy key>)`.
 * The admission itself is pinned behaviourally in `WideMonoAdmissionTest`. Attestation: `Doctrine/test_attestation_charter.md`.
 */
class WideProbeDoorCensusTest {

    private val base = "src/main/java/com/voxmachinaaudio/player"

    private fun sourceOf(relative: String): String {
        val file = listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() }
            ?: run { fail("$relative not found from ${File(".").absolutePath}"); throw AssertionError("unreachable") }
        return file.readText().replace("\r\n", "\n")
    }

    private val argument = Regex("""foldToMonoAdmitted = wideStereoConformApplies\((\w+)\(\)\),?""")

    /** Start index of every `orch.probe(` call in [text], in source order. */
    private fun probeStarts(text: String): List<Int> = Regex("""orch\.probe\(""").findAll(text).map { it.range.first }.toList()

    /** A call's argument window: from its opening to the next call (or 400 characters; the calls are far apart, the longest ~200). */
    private fun window(text: String, starts: List<Int>, i: Int): String =
        text.substring(starts[i], minOf(text.length, starts[i] + 400, starts.getOrElse(i + 1) { Int.MAX_VALUE }))

    /** The keys the bridge doors must pass, in source order: cold StartTrack, then the T14 build, then the prewarm build. */
    private val expectedBridgeKeys = listOf("coldConformPolicy", "swapConformPolicy", "swapConformPolicy")

    /** Violations of the census in [bridge] (QueueEventBridge.kt) and [engine] (PlaybackEngine.kt); empty when sound. */
    private fun violations(bridge: String, engine: String): List<String> = buildList {
        val starts = probeStarts(bridge)
        if (starts.size != expectedBridgeKeys.size) add("QueueEventBridge: expected ${expectedBridgeKeys.size} orch.probe( doors, found ${starts.size}")
        else expectedBridgeKeys.forEachIndexed { i, key ->
            val found = argument.find(window(bridge, starts, i))?.groupValues?.get(1)
            if (found != key) add("QueueEventBridge probe door #$i passes foldToMonoAdmitted = wideStereoConformApplies(${found ?: "<absent>"}()), expected $key()")
        }
        // The engine's probe is the dead file-prep door: it carries no admission (retired, not wired anew).
        val engineStarts = probeStarts(engine)
        if (engineStarts.isEmpty()) add("PlaybackEngine: the file-prep probe door is gone (update the census if it was retired)")
        engineStarts.forEachIndexed { i, _ -> if (argument.containsMatchIn(window(engine, engineStarts, i))) add("PlaybackEngine probe door #$i passes the Wide fold admission (it is dead; do not wire it)") }
    }

    /** [text] with the real argument text of the [door]-th probe REMOVED. */
    private fun withoutArgument(text: String, door: Int): String {
        val starts = probeStarts(text)
        val m = argument.find(text, starts[door])!!
        return text.removeRange(m.range)
    }

    /** [text] with the real key of the [door]-th probe ALTERED to [replacement]. */
    private fun withKey(text: String, door: Int, replacement: String): String {
        val starts = probeStarts(text)
        val m = argument.find(text, starts[door])!!
        val key = m.groups[1]!!
        return text.replaceRange(key.range, replacement)
    }

    /**
     * TA1 (what tested): reads QueueEventBridge.kt and PlaybackEngine.kt as text and asserts the bridge holds exactly three
     *   `orch.probe(` doors, in order passing `foldToMonoAdmitted = wideStereoConformApplies(coldConformPolicy())`, then
     *   `swapConformPolicy()` twice; and that the engine's (dead) probe carries no such argument. Mutation self-proof on
     *   copies of the REAL text: removing the argument at each of the three doors, and altering the cold door's key to
     *   `swapConformPolicy` and each swap door's key to `coldConformPolicy`, is each reported (six mutations).
     * TA2 (user-observable): on a mono-only DAC under Wide, a stereo or surround track is admitted at every door that can
     *   start or cut to it; a door that forgot the argument would refuse the track at that one door (a skip, or a refused
     *   prewarm) while another door played it.
     * TA3 (semantics): Chosen Measure G1 fold 4 (the fold-to-mono admission) and fold 5 item 7 (the dead door reverted);
     *   `ResamplerCeilingDoorsTest` (the Pinned Doors shape); `WideMonoAdmissionTest` (the admission behaviour). Not
     *   provable on the JVM: that a live cut under the wrong policy key would misbehave on a device; the census pins the
     *   key text, `WideMonoAdmissionTest` pins what each key's gate admits.
     */
    @Test
    fun `T22 every queue probe door passes the Wide fold admission under its own policy key and the dead door does not`() {
        val bridge = sourceOf("$base/engine/queue/QueueEventBridge.kt")
        val engine = sourceOf("$base/engine/PlaybackEngine.kt")
        assertEquals(emptyList<String>(), violations(bridge, engine))

        for (door in 0 until 3) {
            assertTrue("dropped argument at door $door detected", violations(withoutArgument(bridge, door), engine).isNotEmpty())
        }
        assertTrue("cold door under the swap key detected", violations(withKey(bridge, 0, "swapConformPolicy"), engine).isNotEmpty())
        assertTrue("swap door under the cold key detected", violations(withKey(bridge, 1, "coldConformPolicy"), engine).isNotEmpty())
        assertTrue("prewarm door under the cold key detected", violations(withKey(bridge, 2, "coldConformPolicy"), engine).isNotEmpty())
    }
}
