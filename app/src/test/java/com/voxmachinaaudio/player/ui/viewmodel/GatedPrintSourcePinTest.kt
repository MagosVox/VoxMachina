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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Gated Print: source pins for what no JVM test can drive (the service's constructor, the view model's collectors, the
 * Compose root). Comments are stripped before every scan. The pure behaviour is pinned elsewhere (`TemperedGateTruthTest`,
 * `TemperedGateReadersTest`, `TemperedSliderMirrorTest`, `BenedictionGatedReadoutTest`, `BenedictionGatedComposeTest`).
 *
 * GUESSED NAMES, view-model side only (the view model was not yet built when these were authored): `temperedMirror.commitGate(` is the mirror's call
 * from a view-model collector, and `applyTemperedNow()` follows it within the block. Everything else is a name read from the built production code.
 */
class GatedPrintSourcePinTest {

    private fun root(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (c in listOf(File(dir, "app/src/main/java/com/voxmachinaaudio/player"), File(dir, "src/main/java/com/voxmachinaaudio/player"))) if (c.isDirectory) return c
            dir = dir.parentFile
        }
        error("production source root not found")
    }

    private fun code(rel: String): String = strip(File(root(), rel).readText())

    private fun strip(text: String) = text.replace("\r\n", "\n").lineSequence()
        .filterNot { val t = it.trimStart(); t.startsWith("*") || t.startsWith("//") || t.startsWith("/*") }.joinToString("\n")

    private fun slice(src: String, from: String, to: String): String {
        val a = src.indexOf(from)
        assertTrue("anchor not found: $from", a >= 0)
        val b = src.indexOf(to, a + from.length)
        assertTrue("anchor not found after '$from': $to", b > a)
        return src.substring(a, b)
    }

    private val service get() = code("service/PlaybackService.kt")

    /**
     * TA1 (what tested): in `PlaybackService.onCreate`, in order: the engine is constructed, the persisted source is read and handed to the engine
     *   (`persistedNormalizationSource` then `engine.setNormalizationSource(persistedNormalizationSource)`), the toggle and notch are read, and the seed
     *   `engine.setTemperedSlider(` is handed `effectiveNotch(...)` carrying `gateOpen(persistedNormalizationSource, penitent = false)`; all of it
     *   precedes the `engine.profilesPresent` collector; two gate calls in `onCreate` (the seed's and the lane lambda's).
     * TA2 (user-observable): a widget's headless first play, with ReplayGain as the source, starts with no BassPrint at its first track, and with Loudness
     *   Normalization at the saved level; the seed never runs ahead of the source it depends on (the launch-witness hazard, campaign section 5).
     * TA3 (semantics): campaign section 4 ("the service reads the persisted source BEFORE it seeds the notch"), section 5 launch witness; the G2b censure's
     *   order discipline. The construction itself cannot run on the JVM (native transport), so the order is pinned on the source.
     */
    @Test
    fun `onCreate reads the persisted source before it seeds the gated notch`() {
        val src = service
        val onCreate = src.indexOf("override fun onCreate() {")
        val onStart = src.indexOf("override fun onStartCommand(", onCreate)
        assertTrue(onCreate > 0 && onStart > onCreate)
        val body = src.substring(onCreate, onStart)
        val ctor = body.indexOf("engine = PlaybackEngine(")
        val readSource = body.indexOf("val persistedNormalizationSource")
        val seedSource = body.indexOf("engine.setNormalizationSource(persistedNormalizationSource)")
        val readEnabled = body.indexOf("TemperedPreferenceStore.readEnabledOnce(applicationContext)")
        val seed = body.indexOf("engine.setTemperedSlider(")
        val gate = body.indexOf("TemperedPreferenceStore.gateOpen(persistedNormalizationSource, penitent = false)")
        val profiles = body.indexOf("engine.profilesPresent")
        assertTrue(
            "ordered: ctor $ctor, read $readSource, seed source $seedSource, reads $readEnabled, seed $seed, gate $gate, profiles $profiles",
            ctor in 0 until readSource && readSource < seedSource && seedSource < readEnabled && readEnabled < seed && seed < gate && gate < profiles,
        )
        assertTrue("the gate is an argument of the seed's effectiveNotch", slice(body.substring(seed), "effectiveNotch(", "profilesPresent").contains("gateOpen("))
        assertEquals("two gate calls in onCreate: the seed and the lane lambda", 2, "TemperedPreferenceStore\\.gateOpen\\(".toRegex().findAll(body).count())
    }

    /**
     * TA1 (what tested): the heretical lane's `getTemperedNotch` is a LAMBDA (braces, evaluated per create, never at construction) that applies the
     *   Penitent term with the predicate: `gateOpen(engine.normalizationSourceFlow.value, penitent = selectedPolicy.value == FidelityPolicy.PENITENT)`
     *   guarding `engine.temperedSlider`, else 0. The service holds exactly two calls of the predicate (the seed and this lambda).
     * TA2 (user-observable): on the Penitent path, where ReplayGain is forced, a stored Loudness Normalization source plus BassPrint on does not lift a
     *   heretical track; off Penitent the lane plays the dial.
     * TA3 (semantics): campaign section 4 ("the lane's lambda runs per create with the policy at hand"), L3, I3; the initialisation-order discipline: the
     *   lambda reads `engine` and `selectedPolicy` at call time, so no new declaration-order dependency is added to construction.
     */
    @Test
    fun `the heretical lane applies the Penitent term in its per-create lambda`() {
        val src = service
        val lane = slice(src, "getTemperedNotch = {", "readTemperedSnapshot =")
        assertTrue(lane, lane.contains("TemperedPreferenceStore.gateOpen("))
        assertTrue(lane, lane.contains("engine.normalizationSourceFlow.value"))
        assertTrue(lane, lane.contains("selectedPolicy.value == FidelityPolicy.PENITENT"))
        assertTrue(lane, lane.contains("engine.temperedSlider") && lane.contains("else 0"))
        assertFalse("no second derivation of the source", lane.contains("NormalizationSource.LOUDNESS"))
        assertEquals("the seed and the lane's lambda, no more", 2, "TemperedPreferenceStore\\.gateOpen\\(".toRegex().findAll(src).count())
    }

    /**
     * TA1 (what tested): no feed or surface file derives the stage's gate from the source on its own: the service, the mirror and the section hold no
     *   `NormalizationSource.LOUDNESS` or `== LOUDNESS`; every `effectiveNotch(` call outside the store carries a gate argument (a `gate` token in
     *   its argument list); and `benedictionGateOf` (the readout's gate) calls `TemperedPreferenceStore.gateOpen(`. `benedictionGiveBackCanFlow`
     *   keeps its own `LOUDNESS` test (it decides the note, not the stage) and is not scanned.
     * TA2 (user-observable): the switch the listener sees withheld and the notch the Engine plays never disagree.
     * TA3 (semantics): I3 ("one predicate, every feed").
     */
    @Test
    fun `every feed and the surface derive the gate from the one predicate`() {
        val svc = service
        val onCreateOnly = svc.substring(svc.indexOf("override fun onCreate() {"), svc.indexOf("override fun onStartCommand("))
        for ((rel, src) in listOf(
            "service/PlaybackService.kt onCreate" to onCreateOnly,
            "ui/viewmodel/TemperedSliderMirror.kt" to code("ui/viewmodel/TemperedSliderMirror.kt"),
            "ui/screens/dsp/BenedictionSubSection.kt" to code("ui/screens/dsp/BenedictionSubSection.kt"),
        )) {
            assertFalse("$rel derives the source test itself", Regex("""NormalizationSource\.LOUDNESS|==\s*LOUDNESS""").containsMatchIn(src))
        }
        var calls = 0
        root().walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "TemperedPreferenceStore.kt" }.forEach { f ->
            val src = strip(f.readText())
            "effectiveNotch\\(".toRegex().findAll(src).forEach { m ->
                calls++
                val window = src.substring(m.range.first, minOf(src.length, m.range.first + 220))
                assertTrue("${f.name}: an effectiveNotch call without a gate: $window", window.contains("ate", ignoreCase = true))
            }
        }
        assertTrue("the feeds were found", calls >= 3)
        val readout = code("ui/viewmodel/BenedictionReadout.kt")
        assertTrue(slice(readout, "fun benedictionGateOf(", "BenedictionGate.OPEN ->").contains("TemperedPreferenceStore.gateOpen("))
    }

    /**
     * TA1 (what tested): the view model commits the gate into the mirror from a collector and applies a change as a slider release is applied:
     *   the collector's `temperedMirror.commitGate(open)` is followed within the same block by `applyTemperedNow()` (a Penitent session is only marked clean: the lane's per-create read already holds 0); and the block calls no store writer
     *   (`setEnabled(`, `setNotch(`, `commitEnabled(`, `commitNotch(`). The mirror file itself holds no store writer either.
     * TA2 (user-observable): choosing Loudness Normalization, or leaving it, changes what is heard at once (the 100 ms rewind and its fade, or the
     *   DSD rebuild), and the listener's toggle and level are exactly as they left them.
     * TA3 (semantics): campaign L4 (F4a, "applies at once"), I2 (stored state never mutated); arch.DSP.1(d)(iii) (a gate change joins the mid-track
     *   reset sites). HALF of I2 is behavioural (`TemperedGateStoreTest`); this half is source: the gate path writes nothing.
     */
    @Test
    fun `a gate change is applied at once and writes no stored state`() {
        val vm = code("ui/viewmodel/PlaybackViewModel.kt")
        val at = vm.indexOf("temperedMirror.commitGate(open)")
        assertTrue("the view model commits the gate", at > 0)
        val block = vm.substring(at, minOf(vm.length, at + 700))
        val applyAt = block.indexOf("applyTemperedNow()")
        assertTrue("applyTemperedNow follows the gate commit: $block", applyAt > 0)
        val upToApply = block.substring(0, applyAt)
        for (banned in listOf("setEnabled(", "setNotch(", "commitEnabled(", "commitNotch(")) assertFalse("gate path calls $banned", upToApply.contains(banned))
        val mirror = code("ui/viewmodel/TemperedSliderMirror.kt")
        for (banned in listOf(".setEnabled(", ".setNotch(", "TemperedPreferenceStore(")) assertFalse("mirror calls $banned", mirror.contains(banned))
    }
}
