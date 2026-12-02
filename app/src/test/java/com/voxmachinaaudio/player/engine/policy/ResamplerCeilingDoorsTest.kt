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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.transform.ResamplerBuildRefusedException
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Rite of the Even Interval, Veritas fixup (P1-3): the resampler memory ceiling is asked UNDER THE SESSION'S FILTER MODE at
 * every door, and every door that refuses a track for it yields the E23 "Track skipped — ..." sentence naming both rates,
 * never the generic playback error (E07).
 *
 * Fixture: Magos Juris's counterexample 3, the pair 2,000,003 -> 96,000 at stereo, whose working set under MATHEMATICAL
 * is 24.8 MB (builds) and under BRICKWALL 37.7 MB (refused; ceiling 32 MB). The native describe is injected as the
 * predicate [brickwallOverCeiling]; the device witness with the REAL native is
 * `ResamplerCeilingDoorsDeviceTest` (androidTest).
 *
 * ## What is driven and what is pinned (stated honestly)
 * Driven behaviourally, with no native library: [SourceAdmissionPolicy.evaluate] with the injected predicate (the
 * mode-qualified refusal and its positive control), [TransformationFactory.applyIfNeeded] (the construction arm),
 * [SessionCreationDispatcher.humanizeSessionError] (the one humanizer every door reaches). The three
 * `QueueEventBridge` probe doors and `PlaybackEngine`'s cold-start probe sit behind live engine state with no
 * JVM-drivable seam for the predicate (the same declared shape as `QueueEventBridgeTeachingCopyDoorPinTest`); their WIRING
 * is pinned from source, each pin TA1-proven by mutating a copy of the source text in the test itself.
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per
 * Doctrine/test_attestation_charter.md.
 */
class ResamplerCeilingDoorsTest {

    private val src = 2_000_003
    private val out = 96_000

    /** Juris counterexample 3 as a predicate: the pair is over the ceiling under BRICKWALL (37.7 MB) and under it for MATHEMATICAL (24.8 MB). */
    private val brickwallOverCeiling: (Int, Int, Int, Int) -> Boolean = { s, t, c, m ->
        s == src && t == out && c == 2 && m == ResamplerFilterMode.BRICKWALL.nativeValue
    }

    /** The pair over the ceiling under EVERY mode (nothing fits): the only case a track is refused for memory. */
    private val noModeFits: (Int, Int, Int, Int) -> Boolean = { s, t, c, _ -> s == src && t == out && c == 2 }

    // TA1: FIT-FIRST (Even Interval G2; flipped from "refused at the door"): a BRICKWALL-preference session's evaluate of the out-of-S pair, which fits only MATHEMATICAL (24.8 MB vs 37.7 MB; ceiling 32 MB), is ADMITTED:
    //      RequiresTransformation whose resample plan names MATHEMATICAL (the mode the build will use) at 2,000,003 -> 96,000; the same pair under a MATHEMATICAL preference gives the same plan (positive control), and the
    //      pre-cure default-mode call shape also admits. The track is refused ONLY when no mode fits: with the predicate over the ceiling for every mode, evaluate is Rejected with exactly [RESAMPLER_MEMORY_CEILING] and a typed
    //      refusal naming "2000003 Hz" and "96000 Hz" (E23 at the doors).
    // TA2: a listener on the sharper filter who plays a track from a 2 MHz library hears it under the filter that fits, and is told (the engine publishes the divergence); only a pair nothing fits is skipped, with the sentence.
    // TA3: F-RS-G (the 32 MB per-handle ceiling is the sole refusal ground); fit-first admission (campaign section 2.3); charter I.2 (policy before runtime).
    @Test
    fun `a BRICKWALL-only overflow is admitted under MATHEMATICAL and only a pair nothing fits is refused`() {
        val format = SourceFormat(src, 2, 24)
        val brick = SourceAdmissionPolicy.evaluate(format, out, 2, ResamplerFilterMode.BRICKWALL, resamplerCeilingExceeded = brickwallOverCeiling)
        assertTrue(brick.toString(), brick is SourceAdmissionResult.RequiresTransformation)
        brick as SourceAdmissionResult.RequiresTransformation
        assertEquals(ResamplerFilterMode.MATHEMATICAL, brick.resamplePlan!!.filterMode)
        assertEquals(src, brick.resamplePlan!!.sourceRateHz); assertEquals(out, brick.resamplePlan!!.targetRateHz)

        val math = SourceAdmissionPolicy.evaluate(format, out, 2, ResamplerFilterMode.MATHEMATICAL, resamplerCeilingExceeded = brickwallOverCeiling)
        assertTrue(math.toString(), math is SourceAdmissionResult.RequiresTransformation)
        assertEquals(ResamplerFilterMode.MATHEMATICAL, (math as SourceAdmissionResult.RequiresTransformation).resamplePlan!!.filterMode)
        val preFix = SourceAdmissionPolicy.evaluate(format, out, 2, resamplerCeilingExceeded = brickwallOverCeiling)
        assertTrue(preFix.toString(), preFix is SourceAdmissionResult.RequiresTransformation)

        val none = SourceAdmissionPolicy.evaluate(format, out, 2, ResamplerFilterMode.BRICKWALL, resamplerCeilingExceeded = noModeFits)
        assertTrue(none.toString(), none is SourceAdmissionResult.Rejected)
        none as SourceAdmissionResult.Rejected
        assertEquals(listOf(AdmissionReason.RESAMPLER_MEMORY_CEILING), none.reasons)
        val refusal = none.resamplerRefusal
        assertNotNull("the rejection carries the typed refusal", refusal)
        assertEquals(AdmissionReason.RESAMPLER_MEMORY_CEILING, refusal!!.reason)
        assertTrue(refusal.message, refusal.message!!.contains("2000003 Hz") && refusal.message!!.contains("96000 Hz"))
        // a MATHEMATICAL preference that does not fit has no safer mode to fall to: refused
        val mathNone = SourceAdmissionPolicy.evaluate(format, out, 2, ResamplerFilterMode.MATHEMATICAL, resamplerCeilingExceeded = noModeFits)
        assertTrue(mathNone is SourceAdmissionResult.Rejected)
    }

    // TA1: a within-ceiling pair (44.1 -> 48 kHz stereo) is admitted for RESAMPLE under BRICKWALL with the same predicate, with no refusal
    //      attached; a ceiling-free Rejected (a zero source rate) carries NO resampler refusal.
    // TA2: a pair that fits must never be turned away; a refusal for another ground must not be dressed as the memory ceiling.
    // TA3: F-RS-G "in-S never refused"; the typed refusal is the ceiling's alone.
    @Test
    fun `a within-ceiling pair is admitted and a non-ceiling rejection carries no resampler refusal`() {
        val ok = SourceAdmissionPolicy.evaluate(SourceFormat(44_100, 2, 24), 48_000, 2, ResamplerFilterMode.BRICKWALL, resamplerCeilingExceeded = brickwallOverCeiling)
        assertTrue(ok.toString(), ok is SourceAdmissionResult.RequiresTransformation)
        val zero = SourceAdmissionPolicy.evaluate(SourceFormat(0, 2, 24), 48_000, 2, ResamplerFilterMode.BRICKWALL, resamplerCeilingExceeded = brickwallOverCeiling)
        assertTrue(zero is SourceAdmissionResult.Rejected)
        assertNull((zero as SourceAdmissionResult.Rejected).resamplerRefusal)
    }

    private val upstream = object : PcmFloatSource {
        override val sampleRateHz = src
        override val channelCount = 2
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() = Unit
    }

    // TA1: the construction arm - TransformationFactory.applyIfNeeded on the ceiling-rejected admission throws the SAME typed refusal object the
    //      admission carried (assertSame), whose humanized form is code E23 (ErrorCode.SKIP_UNSUPPORTED), a summary beginning "Track skipped" that
    //      names both rates; a non-ceiling Rejected still throws IllegalArgumentException (unchanged). The pre-fix collapse (an untyped
    //      Exception("Source rejected"), which is what two queue doors threw) humanizes to a code that is NOT E23.
    // TA2: the skip card a listener sees for an unconvertible track reads "unsupported" with the conversion named, on every door, not "playback error".
    // TA3: E23 SKIP_UNSUPPORTED; SessionCreationDispatcher.humanizeSessionError keyed by CLASS; P1-3 (every door yields the E23 sentence).
    @Test
    fun `the construction arm throws the typed refusal and every door's humanizer yields E23 naming both rates`() {
        val rejected = SourceAdmissionPolicy.evaluate(SourceFormat(src, 2, 24), out, 2, ResamplerFilterMode.BRICKWALL, resamplerCeilingExceeded = noModeFits)
            as SourceAdmissionResult.Rejected
        val thrown = runCatching { TransformationFactory.applyIfNeeded(upstream, rejected) }.exceptionOrNull()
        assertTrue("expected the typed refusal, got $thrown", thrown is ResamplerBuildRefusedException)
        assertSame(rejected.resamplerRefusal, thrown)

        val error = SessionCreationDispatcher.humanizeSessionError(thrown as Exception)
        assertEquals(ErrorCode.SKIP_UNSUPPORTED, error.code)
        assertEquals("E23", error.code)
        assertTrue(error.summary, error.summary.startsWith("Track skipped"))
        assertTrue(error.summary, error.summary.contains("2000003 Hz") && error.summary.contains("96000 Hz"))

        // A rejection for another ground is still the plain argument error.
        val plain = SourceAdmissionResult.Rejected(listOf(AdmissionReason.ZERO_SAMPLE_RATE))
        val plainThrown = runCatching { TransformationFactory.applyIfNeeded(upstream, plain) }.exceptionOrNull()
        assertTrue("got $plainThrown", plainThrown is IllegalArgumentException)

        // The pre-fix door shape (two queue doors threw an untyped Exception("Source rejected")) does NOT reach E23.
        val untyped = SessionCreationDispatcher.humanizeSessionError(Exception("Source rejected"))
        assertFalse("an untyped rejection must not be E23 (that was the defect)", untyped.code == ErrorCode.SKIP_UNSUPPORTED)
    }

    // ---- The doors that cannot be driven: their wiring, pinned from source ----

    private fun sourceOf(relative: String): String {
        val file = listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() }
            ?: run { fail("$relative not found from ${File(".").absolutePath}"); throw AssertionError("unreachable") }
        return file.readText().replace("\r\n", "\n")
    }

    private val base = "src/main/java/com/voxmachinaaudio/player"

    /** Violations of the door wiring in [bridge] (QueueEventBridge.kt), [engine] (PlaybackEngine.kt) and [orch] (OneFilePlaybackOrchestrator.kt); empty when sound. */
    private fun doorViolations(bridge: String, engine: String, orch: String): List<String> {
        val v = ArrayList<String>()
        // Every orchestrator probe call in the bridge and the engine passes the session's live filter mode.
        // A call's argument window: the 240 characters from its opening (the calls are far apart; the longest is ~170).
        fun windows(text: String) = Regex("""orch\.probe\(""").findAll(text).map { text.substring(it.range.first, minOf(text.length, it.range.first + 240)) }.toList()
        val bridgeProbes = windows(bridge)
        if (bridgeProbes.size != 3) v += "QueueEventBridge: expected exactly 3 orch.probe( doors, found ${bridgeProbes.size}"
        bridgeProbes.forEachIndexed { i, w -> if (!w.contains("filterMode = getResamplerFilterMode()")) v += "QueueEventBridge probe door #$i does not pass the session filter mode" }
        val engineProbes = windows(engine)
        if (engineProbes.isEmpty()) v += "PlaybackEngine: no orch.probe( door found"
        engineProbes.forEachIndexed { i, w -> if (!w.contains("filterMode = preferredResamplerFilterMode()")) v += "PlaybackEngine probe door #$i does not pass the PREFERRED filter mode (fit-first falls back; the doors probe the preference)" }
        // No queue door collapses a rejection to an untyped exception.
        if (Regex("""throw Exception\("Source rejected"\)""").containsMatchIn(bridge)) v += "QueueEventBridge: an untyped throw Exception(\"Source rejected\") remains"
        // Both queue doors throw through rejectedProbeException (Chosen Measure G1 folds), whose first ground is probe.resamplerRefusal.
        val typedThrows = Regex("""is ProbeOutcome\.Rejected -> throw rejectedProbeException\(probe, """).findAll(bridge).count()
        if (!Regex("""probe\.resamplerRefusal\s*\?:""").containsMatchIn(bridge)) v += "QueueEventBridge: the rejected-probe exception no longer leads with the typed resampler refusal"
        if (typedThrows != 2) v += "QueueEventBridge: expected 2 typed throw doors (pipeline build, prewarm), found $typedThrows"
        // The cold-start door adds the E23 EngineError through the one humanizer.
        if (!bridge.contains("addCoordinatorEngineError(SessionCreationDispatcher.humanizeSessionError(refusal))")) v += "QueueEventBridge: the StartTrack door does not humanize the typed refusal"
        // The orchestrator evaluates admission under the filter mode it is given and hands the refusal on at both arms.
        val evals = Regex("""SourceAdmissionPolicy\.evaluate\(([^)]*)\)""").findAll(orch).toList()
        if (evals.size != 2) v += "OneFilePlaybackOrchestrator: expected 2 evaluate calls (network, local), found ${evals.size}"
        evals.forEachIndexed { i, m -> if (!m.groupValues[1].contains("filterMode = filterMode")) v += "OneFilePlaybackOrchestrator evaluate #$i is not under the session filter mode" }
        val rejects = Regex("""ProbeOutcome\.Rejected\(admission\.reasons, admission\.resamplerRefusal, [^)]*\)""").findAll(orch).count()
        if (rejects != 2) v += "OneFilePlaybackOrchestrator: expected 2 Rejected(reasons, resamplerRefusal) arms, found $rejects"
        return v
    }

    // TA1: the three QueueEventBridge probe doors (StartTrack, pipeline build, prewarm) and PlaybackEngine's cold-start probe pass the session's
    //      live filter mode; the orchestrator's two evaluate calls run under it and its two Rejected arms carry admission.resamplerRefusal; no
    //      untyped "Source rejected" throw remains; the StartTrack door humanizes the typed refusal. MUTATION (in this test, on copies of the text):
    //      dropping the filter mode from the first bridge probe, restoring the untyped throw, dropping the refusal from an orchestrator arm, and
    //      defaulting an orchestrator evaluate each yield a violation - the pins see what they guard.
    // TA2: a BRICKWALL listener refused at one door but admitted at another would hear a stall at the admitted one; a refusal that reaches the card
    //      untyped reads as a generic playback error.
    // TA3: P1-3 (the probe is evaluated under the session's filter mode at every door; ProbeOutcome.Rejected carries the typed reason); the
    //      declared shape of QueueEventBridgeTeachingCopyDoorPinTest (undrivable doors pinned from source, honestly).
    @Test
    fun `every probe door asks the ceiling under the session's mode and yields the typed refusal`() {
        val bridge = sourceOf("$base/engine/queue/QueueEventBridge.kt")
        val engine = sourceOf("$base/engine/PlaybackEngine.kt")
        val orch = sourceOf("$base/engine/workflow/OneFilePlaybackOrchestrator.kt")
        assertEquals(emptyList<String>(), doorViolations(bridge, engine, orch))

        // Mutations: each must be seen.
        assertTrue(doorViolations(bridge.replaceFirst("filterMode = getResamplerFilterMode(),", ""), engine, orch).isNotEmpty())
        assertTrue(doorViolations(bridge.replaceFirst("is ProbeOutcome.Rejected -> throw rejectedProbeException(probe, command.toTrack)", "is ProbeOutcome.Rejected -> throw Exception(\"Source rejected\")"), engine, orch).isNotEmpty())
        assertTrue(doorViolations(bridge, engine.replaceFirst("filterMode = preferredResamplerFilterMode()", ""), orch).isNotEmpty())
        assertTrue(doorViolations(bridge, engine, orch.replaceFirst("ProbeOutcome.Rejected(admission.reasons, admission.resamplerRefusal, ", "ProbeOutcome.Rejected(admission.reasons, null, ")).isNotEmpty())
        assertTrue(doorViolations(bridge, engine, orch.replaceFirst("filterMode = filterMode,", "")).isNotEmpty())
    }
}
