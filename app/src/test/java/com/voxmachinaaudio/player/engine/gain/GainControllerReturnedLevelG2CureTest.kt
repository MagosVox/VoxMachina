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

package com.voxmachinaaudio.player.engine.gain

import com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.io.File
import java.util.Collections
import kotlin.math.pow

/**
 * Rite of the Returned Level, G2 cure pass: the Kotlin proofs of N1 (the duck), N3 (the one formation), N4 (the failing-closed ceiling),
 * N5 (the lever flow), N6.1 / N6.2 (the displayed HARDWARE level) and N6.3 (the contained credit return).
 *
 * TA1: each cure by behaviour where the controller reaches it, by source pin where the seam is a native object, a Compose key list or a
 *   constructor-embedded lambda (stated per test).
 * TA2: a phone call's duck is never refunded by the normalizer; a corrupt ceiling can only hold the level at unity; the boost disclosure
 *   re-reads when the volume or the balance moves; the hardware level shown is the level the unit lands.
 * TA3: Returned Level N1, N3, N4, N5, N6.1, N6.2, N6.3; L5 (displayed = applied).
 */
class GainControllerReturnedLevelG2CureTest {

    private val events = Collections.synchronizedList(mutableListOf<String>())
    private var dvcOn = true

    private fun controller() = GainController(
        dvcEnabled = { dvcOn },
        onGainChanged = { l, r -> events.add("lever") },
        onNormalizationChanged = { _, _ -> events.add("norm") },
        onDuckScaleChanged = { s -> events.add("scale:" + s) },
    )

    private fun lin(db: Double): Float = 10.0.pow(db / 20.0).toFloat()

    private fun source(relativeUnderMain: String): String {
        val candidates = listOf(File("src/main/$relativeUnderMain"), File("app/src/main/$relativeUnderMain"))
        val file = candidates.firstOrNull { it.isFile } ?: error("$relativeUnderMain not found from ${File(".").absolutePath}")
        return file.readLines().filter { val t = it.trim(); !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*") }.joinToString("\n")
    }

    // ---- N1: the duck (Kotlin) ----

    @Test
    fun `N1 duck pushes the scale before the lever and unduck the lever before the scale`() {
        val gc = controller()
        events.clear()
        gc.duck()
        assertEquals(listOf("scale:" + lin(-12.0), "lever"), events.toList())
        events.clear()
        gc.unduck()
        assertEquals(listOf("lever", "scale:1.0"), events.toList())
        assertEquals(1.0f, gc.duckScaleLinear(), 0f)
    }

    @Test
    fun `N1 digitalLeverMax excludes the duck, is 1 with DVC off, and the displayed give-back is unchanged by a duck`() {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.DIGITAL)
        gc.setLoudnessLevel(LoudnessLevel(1L, 8f, 0f, 3f, true, false))
        gc.setDigitalVolumeDb(-10f)
        val before = gc.digitalLeverMax()
        assertEquals("the user lever, volume only", lin(-10.0), before, 1e-6f)
        val shownBefore = gc.displayedLoudnessApplied(null)
        val linearBefore = gc.effectiveNormalization()
        gc.duck()
        assertEquals("a duck never enters the divisor", before, gc.digitalLeverMax(), 0f)
        assertEquals("the displayed give-back is the same during a duck", shownBefore, gc.displayedLoudnessApplied(null))
        assertEquals(linearBefore, gc.effectiveNormalization(), 0f)
        assertEquals(lin(-12.0), gc.duckScaleLinear(), 1e-6f)
        gc.unduck()
        dvcOn = false
        assertEquals("DVC off: no lever exists", 1.0f, gc.digitalLeverMax(), 0f)
    }

    @Test
    fun `N1 the session caches the duck scale and the dispatcher captures duckScaleLinear for a new transport`() {
        val field = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }
        val unsafe = field.get(null) as Unsafe
        val session = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
        session.setNativeDuckScale(0.25f)
        assertEquals(0.25f, session.pendingDuckScale, 0f)
        session.setNativeDuckScale(1.0f)
        assertEquals(1.0f, session.pendingDuckScale, 0f)
        val dispatcher = source("java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt")
        assertTrue("the dispatcher captures the duck beside the pair", dispatcher.contains("it.pendingDuckScale = gainController.duckScaleLinear()"))
        val pacedSource = source("java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt")
        assertTrue("the open re-pushes the scale before the lever", pacedSource.indexOf("setDuckScale(pendingDuckScale)") in 0 until pacedSource.indexOf("setGain(pendingGainLeft, pendingGainRight)"))
        val engine = source("java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        assertTrue(engine.contains("?.setNativeDuckScale(scale)"))
    }

    // ---- N3: the one formation (native source, pinned) ----

    @Test
    fun `N3 ApplyGain, the diagnostics and the harness probe each call FormEffectiveGains and nothing else forms lever x norm`() {
        val cppFile = listOf(File("src/main/cpp/usb_iso_transport.cpp"), File("app/src/main/cpp/usb_iso_transport.cpp")).first { it.isFile }
        // C++: only whole-line // comments are stripped (a line may legitimately begin with a dereference, `*gain_left = ...`)
        val cpp = cppFile.readLines().filter { !it.trim().startsWith("//") }.joinToString("\n")
        assertEquals("definition + ApplyGain + diagnostics + probe", 4, "FormEffectiveGains\\(".toRegex().findAll(cpp).count())
        fun slice(from: String, to: String): String {
            val a = cpp.indexOf(from)
            assertTrue("anchor: $from", a >= 0)
            val b = cpp.indexOf(to, a + from.length)
            assertTrue("anchor after: $to", b > a)
            return cpp.substring(a, b)
        }
        assertTrue(slice("static void ApplyGain(uint8_t* buffer, int length) {", "int frames = length / g_bytes_per_frame;").contains("FormEffectiveGains("))
        assertTrue(slice("static void FillDiagnosticsArrayLocked(jlong* arr, jsize len) {", "arr[kDiagNativeGainRight]").contains("FormEffectiveGains("))
        assertTrue(slice("void TestHarness_EffectiveGainPairLive(", "float TestHarness_EffectiveNormLive").contains("FormEffectiveGains("))
        assertEquals("lever x norm is formed in exactly one place", 1, "lever_left \\* norm".toRegex().findAll(cpp).count())
        assertEquals(0, "g_gain_left\\.load\\(std::memory_order_relaxed\\) \\* (diag_)?norm".toRegex().findAll(cpp).count())
    }

    // ---- N4: the ceiling fails closed ----

    @Test
    fun `N4 a boost with an overflowing, infinite, NaN or sentinel ceilingDb carries ceiling 1_0 and displays a 0 dB ceiling`() {
        for (ceilingDb in listOf(NO_CEILING_DB, Float.POSITIVE_INFINITY, Float.NaN, 900f)) {
            val gc = controller()
            gc.setNormalizationSource(NormalizationSource.LOUDNESS)
            gc.setRgSink(RgSink.DIGITAL)
            gc.setLoudnessLevel(LoudnessLevel(1L, 8f, 0f, ceilingDb, true, false))
            val pair = gc.effectiveNormalizationPair()
            assertEquals("ceilingDb=$ceilingDb: the unbounded factor", lin(8.0), pair.factor, 0f)
            assertEquals("ceilingDb=$ceilingDb: fails closed to 1.0, never the sentinel", 1.0f, pair.ceiling, 0f)
            assertEquals("displayed = applied: a 0 dB ceiling", 0f, gc.displayedLoudnessApplied(null).appliedDb, 0f)
            assertEquals(1.0f, gc.effectiveNormalization(), 0f)
        }
        val cut = controller()
        cut.setNormalizationSource(NormalizationSource.LOUDNESS)
        cut.setRgSink(RgSink.DIGITAL)
        cut.setLoudnessLevel(LoudnessLevel(1L, -6f, 0f, Float.NaN, true, false))
        assertEquals("a cut still carries the sentinel", Float.MAX_VALUE, cut.effectiveNormalizationPair().ceiling, 0f)
    }

    @Test
    fun `N4 REPLAYGAIN still carries the sentinel and displays unbounded`() {
        val gc = controller()
        gc.setRgSink(RgSink.DIGITAL)
        gc.setReplayGain(lin(3.0))
        assertEquals(NormalizationPair(lin(3.0), Float.MAX_VALUE), gc.effectiveNormalizationPair())
        assertEquals("the RG boost is its own peak-limited scalar: unbounded", 3f, gc.liveAppliedNormalization(RgSink.DIGITAL, null).appliedDb, 1e-4f)
    }

    // ---- N5: the lever flow ----

    @Test
    fun `N5 digitalLeverMaxFlow emits on a volume change, a balance change and a normalization push`() {
        val gc = controller()
        assertEquals(1.0f, gc.digitalLeverMaxFlow.value, 0f)
        gc.setDigitalVolumeDb(-10f)
        assertEquals("volume", lin(-10.0), gc.digitalLeverMaxFlow.value, 1e-6f)
        gc.setDigitalVolumeDb(0f)
        gc.setChannelBalanceDb(-6f, -6f)
        assertEquals("balance", lin(-6.0), gc.digitalLeverMaxFlow.value, 1e-6f)
        gc.setChannelBalanceDb(0f, 0f)
        gc.setDigitalVolumeDb(-20f)
        dvcOn = false                                    // the DVC gate is session-captured: it changes under the flow, not through a lever push
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setLoudnessLevel(LoudnessLevel(1L, 8f, 0f, 3f, true, false))   // a normalization push refreshes the flow
        assertEquals("a normalization push re-reads the lever (DVC off: 1)", 1.0f, gc.digitalLeverMaxFlow.value, 0f)
    }

    @Test
    fun `N5 both produceState sites key on the lever flow and MainActivity on the sink (source pin)`() {
        val now = source("java/com/voxmachinaaudio/player/ui/screens/NowPlayingScreen.kt")
        val a = now.indexOf("val measuredSourceProvenance by produceState")
        assertTrue(a >= 0)
        val nowKeys = now.substring(a, now.indexOf(") {", a))
        for (key in listOf("normalizationSource", "rgSink", "digitalLeverMax")) assertTrue("NowPlayingScreen key $key", nowKeys.contains(key))
        val main = source("java/com/voxmachinaaudio/player/MainActivity.kt")
        val b = main.indexOf("val measuredSourceProvenanceForLufs by")
        assertTrue(b >= 0)
        val mainKeys = main.substring(b, main.indexOf(") {", b))
        for (key in listOf("normSourceForLufs", "rgSinkForLufs", "leverMaxForLufs")) assertTrue("MainActivity key $key", mainKeys.contains(key))
        val vm = source("java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
        assertTrue("the view model mirrors the engine flow", vm.contains("eng.digitalLeverMaxFlow.collect { _digitalLeverMax.value = it }"))
        val engine = source("java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        assertTrue(engine.contains("get() = gainController.digitalLeverMaxFlow"))
    }

    // ---- N6.1 / N6.2: the displayed HARDWARE level ----

    private fun hardwareShown(range: HvcVolumeRange?, volumeDb: Float, wantDb: Float, ceilingDb: Float = 20f): Float {
        val gc = controller()
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        gc.setRgSink(RgSink.HARDWARE)
        gc.setHvcVolumeDb(volumeDb)
        gc.setLoudnessLevel(LoudnessLevel(1L, wantDb, 0f, ceilingDb, true, false))
        return gc.displayedLoudnessApplied(range).appliedDb
    }

    /** What the dispatch lands: the bounded norm added to the setpoint, clamped and snapped at the ceiling (a zero offset: the setpoint alone), minus the setpoint. */
    private fun dispatchLanded(range: HvcVolumeRange, volumeDb: Float, wantDb: Float): Float {
        val bounded = HvcRangeClamp.boundedNormalizationDb(wantDb, volumeDb, range)
        val ceiling = HvcRangeClamp.normalizationCeilingDb(volumeDb, range)
        val landed = if (bounded == 0f) HvcRangeClamp.clampAndSnap(volumeDb, range) else HvcRangeClamp.clampAndSnap(volumeDb + bounded, range, ceiling)
        return landed - volumeDb
    }

    @Test
    fun `N6_1 the displayed HARDWARE level equals what the dispatch lands on 1 dB and 0_5 dB grids, with the ceiling floor`() {
        for (res in listOf(1.0f, 0.5f)) {
            val range = HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = res)
            var volume = -60f
            while (volume <= 0f) {
                for (want in listOf(-7.3f, -0.4f, 0.0f, 0.6f, 2.3f, 3.4f, 9.9f)) {
                    assertEquals("res=$res volume=$volume want=$want", dispatchLanded(range, volume, want), hardwareShown(range, volume, want), 1e-4f)
                }
                volume += 7f * res * 2f   // on-grid setpoints only: the unit's setpoints are snapped
            }
        }
        // hand figures: step 1, setpoint -20, want +3.4: raw -16.6 snaps to -17 (offset +3.0); step 0.5: -16.5 (offset +3.5)
        assertEquals(3.0f, hardwareShown(HvcVolumeRange(-60f, 0f, 1.0f), -20f, 3.4f), 1e-4f)
        assertEquals(3.5f, hardwareShown(HvcVolumeRange(-60f, 0f, 0.5f), -20f, 3.4f), 1e-4f)
        // the ceiling bound: setpoint -1 on a 1 dB grid, want +3 is held at the unit's 0 dB (offset +1)
        assertEquals(1.0f, hardwareShown(HvcVolumeRange(-60f, 0f, 1.0f), -1f, 3f), 1e-4f)
        // the ceiling FLOOR on a grid that does not divide the range: step 0.7 from -50, setpoint -9.4 (on grid), want +9.4 bounds to 0 dB raw,
        // the last grid point at or below 0 is -0.3, so the unit lands +9.1, not +9.4
        assertEquals(9.1f, hardwareShown(HvcVolumeRange(-50f, 0f, 0.7f), -9.4f, 9.4f), 1e-3f)
        // zero offset unchanged: no want, no landing arithmetic
        assertEquals(0f, hardwareShown(HvcVolumeRange(-60f, 0f, 1.0f), -20f, 0f), 0f)
    }

    @Test
    fun `N6_2 HARDWARE displays 0 with a null range, and the give-back cannot flow without a usable HVC`() {
        assertEquals("a null range: no unit to land a boost", 0f, hardwareShown(null, -20f, 3.4f), 0f)
        val readout = source("java/com/voxmachinaaudio/player/ui/viewmodel/BenedictionReadout.kt")
        assertTrue(readout.contains("(sink != com.voxmachinaaudio.player.engine.gain.RgSink.HARDWARE || hvcUsable)"))
    }

    // ---- N6.3: the contained credit return (source pin; the lambda is constructor-embedded) ----

    @Test
    fun `N6_3 a throwing credit return in onTemperedStageUnavailable never escapes the withdrawal (source pin)`() {
        val engine = source("java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        val a = engine.indexOf("onTemperedStageUnavailable = {")
        assertTrue(a >= 0)
        val body = engine.substring(a, engine.indexOf("temperedLaunchNeedsRead", a))
        assertTrue("runCatching wraps the credit return", body.contains("runCatching { returnTemperedCreditAtReset(temperedPublisher.stageUnavailable()) }"))
        assertTrue("and the failure is logged, not rethrown", body.contains(".onFailure {") && !body.contains("throw "))
        val dispatcher = source("java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt")
        assertTrue("the dispatcher's own call is contained too", dispatcher.contains("runCatching { onTemperedStageUnavailable() }"))
    }
}
