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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteSourcePipeline
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-B - the pins that tie the cost verdict's inputs and the Engine seat's
 * call sites to their sources. The dispatcher's build arm and the Engine's seat are not constructible
 * on the JVM (USB types, native decoders), so their wiring is pinned at source level, the tier of
 * `ModulatedBuilderWiringTest`. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatorCostPinsTest {

    private fun body(code: String, signature: String): String {
        val start = code.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val open = code.indexOf('{', code.indexOf(')', start))
        var depth = 0
        var i = open
        while (i < code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return code.substring(start, i + 1) }
            }
            i++
        }
        throw AssertionError("unbalanced body for $signature")
    }

    private val dispatcher: String by lazy {
        ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionCreationDispatcher.kt"))
    }

    private class IdleReader : DsdByteReader {
        override val channelCount = 2
        override val dsdRateHz = DsdRate.DSD64.bitRateHz
        override val dsdRate: DsdRate? = DsdRate.DSD64
        override val isSeekable = false
        override val isExhausted = false
        override fun readBytes(output: ByteArray, bytesPerChannel: Int) = 0
        override fun seekTo(dsdByteOffsetPerChannel: Long) = 0L
        override fun close() {}
    }

    /**
     * TA1 (what tested): A pipeline wrapped with minReadyFrames = 176 400 over a DSD64 reader reports
     *   `fillTargetFrames` 176 400 and `fillAudioNanos` = 176 400 x 8 x 10^9 / 2 822 400 =
     *   500 000 000; the production default fill target (dsdRateHz / 16 = 2 822 400 / 16 = 176 400)
     *   is therefore 0.5 s of audio.
     * TA2 (user-observable): The pre-admission threshold (FILL_OVERRUN_FACTOR 1.2 x fill audio 0.5 s =
     *   0.6 s, hand-figured) is a statement about seconds of music, not about bytes.
     * TA3 (semantics): The pipeline's fill-audio figure is the same arithmetic as
     *   `ModulatedTimeline.nanosForBytes`, over the fill target the pipeline was built with.
     */
    @Test
    fun `the pipeline reports its fill target as half a second of audio`() {
        val pipeline = BufferedDsdByteSourcePipeline.wrap(
            upstream = IdleReader(), channelCount = 2, dsdRateHz = DsdRate.DSD64.bitRateHz, dsdRate = DsdRate.DSD64,
            bufferCapacityFrames = 1 shl 20, minReadyFrames = 176_400, threadName = "fill-audio-pin",
        )
        assertEquals(176_400, pipeline.fillTargetFrames)
        assertEquals(500_000_000L, pipeline.fillAudioNanos)
        assertEquals((DsdRate.DSD64.bitRateHz / 16).toInt(), 176_400)
    }

    /**
     * TA1 (what tested): In `buildModulated` (comments stripped): the prewarm is adopted only through
     *   `ModulatedPayloadFactory.adoptOrClose(` (the idempotent guard; a foreign or other-rate prewarm was already
     *   released and the orchestrator cold-built by the dispatcher's one foreign-prewarm rule before this arm runs,
     *   `releaseForeignPrewarm`, whose behaviour and call sites are pinned in `ForeignPrewarmRebuildTest`), the first-fill verdict `evaluatePreAdmission(` is called AFTER
     *   `startAndAwaitFill(` and BEFORE `SwappableDsdByteSource(`, and an unsustainable fill throws
     *   `ModulatorUnsustainableAtAdmission(`; `buildModulated` never reads `preparedProducerPipeline()`; and
     *   the verdict receives the producer's warm-up baseline (`warmup = warmupBaseline`, built from
     *   `dsdPipeline.warmupSnapshot` only beside the fill snapshot) so the load is measured excluding the
     *   unit's warm-up.
     * TA2 (user-observable): A rate the device cannot carry is refused before the session is built; a
     *   prewarm baked at another rate is never adopted.
     * TA3 (semantics): Gate 2-B items 0a and 3 at the one cold-build arm; the claim law
     *   (`claimPreparedPipeline`) of `ModulatedBuilderWiringTest`.
     */
    @Test
    fun `the build arm adopts by rate and judges its first fill before the session is built`() {
        val build = body(dispatcher, "private fun buildModulated(")
        val adopt = build.indexOf("ModulatedPayloadFactory.adoptOrClose(")
        val fill = build.indexOf("startAndAwaitFill(")
        val verdict = build.indexOf("evaluatePreAdmission(")
        val swappable = build.indexOf("SwappableDsdByteSource(")
        assertTrue("adoptOrClose must be used", adopt >= 0)
        assertTrue("startAndAwaitFill must be used", fill >= 0)
        assertTrue("the verdict must follow the fill", verdict > fill)
        assertTrue("the verdict must precede the swappable", swappable > verdict)
        assertTrue(build.contains("ModulatorUnsustainableAtAdmission("))
        assertTrue(!build.contains("preparedProducerPipeline()"))
        assertTrue(build.contains("warmup = warmupBaseline"))
        assertTrue(build.contains("dsdPipeline.warmupSnapshot"))
        assertTrue(build.indexOf("dsdPipeline.warmupSnapshot") in fill until verdict)
    }

    /**
     * TA1 (what tested): `modulatedAdmissionStepDown(` is invoked in exactly one place in the dispatcher
     *   (comments stripped) - inside `failLaunch`, in its live (not cancelled) branch - and the parameter
     *   that carries it is declared once; `recordClassifyRejection(` is invoked at exactly two sites (the
     *   baseline reject site and `skipTrackAfterSourceRateRefusal`), with the baseline halt message receiving
     *   `baselineRejectTrip.allCreedRefusals` and `finishLaunchAsSkip` reading `trip.allCreedRefusals`.
     * TA2 (user-observable): A superseded launch never steps the Engine down (the listener already moved
     *   on), and a creed refusal run halts with the creed's words.
     * TA3 (semantics): Single Lifecycle A4 item 3 (the fault classifier is the one place a launch's
     *   fault is consulted against its guard); the Walked Seam law for the ladder verdict.
     */
    @Test
    fun `the admission step-down and the classification door are each used at one site`() {
        val failLaunch = body(dispatcher, "private fun failLaunch(")
        assertEquals(1, Regex("""modulatedAdmissionStepDown\(""").findAll(failLaunch).count())
        // one declaration (a property of function type) + one use inside failLaunch
        assertEquals(2, Regex("""modulatedAdmissionStepDown\b""").findAll(dispatcher).count())
        // three sites: the baseline reject site, the decoder-rate refusal route (skipTrackAfterSourceRateRefusal), and (RE-POINTED by the Rite of the
        // Concordant Postures G1, D6, Veritas cure C3. TA1: the early DSP-override refusal now records its typed reason. TA2: the rejection ladder
        // counts that skip by its true cause, as it does the others. TA3: the Walked Seam law for the ladder verdict) the early DSP-override refusal
        assertEquals(3, Regex("""recordClassifyRejection\(""").findAll(dispatcher).count())
        assertTrue(dispatcher.substringAfter("earlyOverrideResult is DspOverrideResult.Refused").take(3000).contains("recordClassifyRejection(earlyOverrideResult.reason)"))
        assertTrue(body(dispatcher, "private fun skipTrackAfterSourceRateRefusal(").contains("recordClassifyRejection("))
        assertTrue(dispatcher.contains("baselineRejectTrip.allCreedRefusals"))
        assertTrue(body(dispatcher, "private fun finishLaunchAsSkip(").contains("trip.allCreedRefusals"))
    }

    private val engine: String by lazy { ShapedBitSources.code(ShapedBitSources.source("engine/PlaybackEngine.kt")) }
    private val slm: String by lazy {
        ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionLifecycleManager.kt"))
    }
    private val bridge: String by lazy {
        ShapedBitSources.code(ShapedBitSources.source("engine/queue/QueueEventBridge.kt"))
    }

    /** The one declaration line of constructor parameter [name]; fails when it is absent or carries a default. */
    private fun requiredParam(code: String, name: String): String {
        val line = code.lines().firstOrNull { Regex("""^\s*private val ${Regex.escape(name)}:""").containsMatchIn(it) }
            ?: throw AssertionError("constructor parameter $name must be declared")
        assertTrue("$name must be REQUIRED (no default): $line", !line.contains(" = "))
        return line
    }

    /**
     * TA1 (what tested): The dispatcher's `modulatedTargetDsdRateEffective`, `setSessionModulatedTargetDsdRate`
     *   and `modulatedAdmissionStepDown`, the SLM's `onModulatorCostVerdict`, `onModulatorOverload`
     *   and `onModulatorNonFinite`, and the bridge's `getModulatedTargetDsdRateEffective`
     *   are each declared once as constructor parameters with NO default value; and the SLM declares NO
     *   `onModulatorClip` (the clip arm has no listener-facing seam; Coda of the Shaped Bit).
     * TA2 (user-observable): A missing Engine binding is a compile error, never a silent no-op that would
     *   let a starving modulated session starve forever or halt every unsustainable launch at its first step.
     * TA3 (semantics): The Walked Seam law: a seam lambda that the rite depends on has no inert default
     *   (a lambda defaulted to `{}` passed every behavioural test and did nothing in production); the
     *   Coda of the Shaped Bit, the Counted Clamp: the clip count is diagnostics-only, so no seam carries it.
     */
    @Test
    fun `the seam lambdas of the step-down chain are required constructor parameters`() {
        requiredParam(dispatcher, "modulatedTargetDsdRateEffective")
        requiredParam(dispatcher, "setSessionModulatedTargetDsdRate")
        requiredParam(dispatcher, "modulatedAdmissionStepDown")
        requiredParam(slm, "onModulatorCostVerdict")
        requiredParam(slm, "onModulatorOverload")
        requiredParam(slm, "onModulatorNonFinite")
        requiredParam(bridge, "getModulatedTargetDsdRateEffective")
        assertFalse("the clip arm has no listener seam", slm.contains("onModulatorClip"))
    }

    /**
     * TA1 (what tested): In `PlaybackEngine` (comments stripped): `onModulatorCostVerdict =
     *   ::handleModulatorCostVerdict`, `modulatedAdmissionStepDown = ::stepDownModulatorAtAdmission`, an
     *   `onModulatorOverload = {` binding that raises `modulatorOverloadError()` through the coordinator,
     *   and the E41 non-finite arm, `onModulatorNonFinite = {` raising `modulatorNonFiniteError()` (the
     *   engine binds no `onModulatorClip` and names no `modulatorClipError`: the clip count is counted in
     *   the diagnostics only, Coda of the Shaped Bit),
     *   the dispatcher's and the bridge's effective-rate lambdas bound to `modulatedTargetDsdRateEffective(`,
     *   and `onConnectionScopedReset = ::clearModulatedRateCap`.
     * TA2 (user-observable): The chain from a starving transport to a lowered rate and a bubble is wired
     *   in the production Engine, not only in a test double.
     * TA3 (semantics): Wiring pins at the tier of `ModulatedBuilderWiringTest` (the Engine is not
     *   constructible on the JVM); the behavioural half is `ModulatedDsdEngineAdmissionTest`.
     */
    @Test
    fun `the engine wires every step-down seam`() {
        assertTrue(engine.contains("onModulatorCostVerdict = ::handleModulatorCostVerdict"))
        assertTrue(engine.contains("modulatedAdmissionStepDown = ::stepDownModulatorAtAdmission"))
        assertTrue(Regex("""onModulatorOverload = \{[^}]*modulatorOverloadError\(\)""").containsMatchIn(engine))
        assertFalse(engine.contains("onModulatorClip"))
        assertFalse(engine.contains("modulatorClipError"))
        assertTrue(Regex("""onModulatorNonFinite = \{[^}]*modulatorNonFiniteError\(\)""").containsMatchIn(engine))
        assertEquals(
            2,
            Regex("""(getModulatedTargetDsdRateEffective|modulatedTargetDsdRateEffective) = \{ sourceRateHz -> modulatedTargetDsdRateEffective\(sourceRateHz\) \}""")
                .findAll(engine).count(),
        )
        assertTrue(engine.contains("usbConnectionManager.onConnectionScopedReset = ::clearModulatedRateCap"))
    }

    /**
     * TA1 (what tested): `handleModulatorCostVerdict` (comments stripped) runs its act inside
     *   `runOnCommandContext`, compares BOTH `queueCoordinator.currentGeneration` and
     *   `queueSessionGeneration` with the judged generation before acting, and acts through
     *   `modulatorStepDown.onVerdict(` whose restart lambda is `requestRegimeRebuild(`;
     *   `newModulatorStepDown` reads the SESSION's rate (`sessionModulatedTargetDsdRate`) for `sessionRate`.
     * TA2 (user-observable): A verdict about a session that has since been replaced never restarts the
     *   new one; the restart is the same mid-track mechanism the Living Volume uses.
     * TA3 (semantics): The generation guard at the seat (Gate 2-B fixup item 15b), the command-context
     *   hop (item 10), and the step-from-the-session law (item 2).
     */
    @Test
    fun `the verdict handler hops to the command context guards both generations and restarts through the regime rebuild`() {
        val handler = body(engine, "internal fun handleModulatorCostVerdict(")
        assertTrue(handler.contains("runOnCommandContext"))
        assertTrue(handler.contains("queueCoordinator.currentGeneration.get() != generation"))
        assertTrue(handler.contains("queueSessionGeneration.get() != generation"))
        assertTrue(handler.contains("modulatorStepDown.onVerdict(verdict)"))
        assertTrue(handler.contains("requestRegimeRebuild(reason)"))
        val wiring = engine.substring(engine.indexOf("internal fun newModulatorStepDown("))
        assertTrue(wiring.contains("sessionRate = { sessionModulatedTargetDsdRate }"))
    }

    /**
     * TA1 (what tested): In `failLaunch` (comments stripped) the live branch consults, in this order,
     *   `is PrewarmColdBuildFailed` (-> `skipTrackAfterColdBuildFailure(launch)`), `is
     *   ModulatedSourceRateRefused` (-> `skipTrackAfterSourceRateRefusal(launch, error)`) and `is
     *   ModulatorUnsustainableAtAdmission`, all BEFORE the generic `humanizeSessionError(error)` path; the
     *   cold-failure route files its card through `humanizedPipelineSkipMessage`, pushes ONE rejection
     *   with a null reason (`recordRejection(null)`) and ends in `finishLaunchAsSkip`; the one cold-rebuild
     *   rule `releaseForeignPrewarm` (run once in `runLaunch` for every arm, and at the float arm's door) throws
     *   `PrewarmColdBuildFailed(rebuilt)` when the cold build of a foreign prewarm is not `Ready`.
     * TA2 (user-observable): A track whose pipeline cannot be rebuilt, or whose decoder opened at another
     *   rate, is SKIPPED with its card like any other unreadable track; it never halts the queue as a
     *   bare engine fault (E07).
     * TA3 (semantics): Gate 2-B ITEM 15d and ITEM 13c at the dispatcher (the dispatcher is not
     *   constructible on the JVM, so the routes are pinned at source; the throwing halves are behavioural
     *   in `ModulatedPayloadFactoryTest`).
     */
    @Test
    fun `typed cold-path failures are routed to the skip card ahead of the generic halt`() {
        val failLaunch = body(dispatcher, "private fun failLaunch(")
        val cold = failLaunch.indexOf("is PrewarmColdBuildFailed")
        val rate = failLaunch.indexOf("is ModulatedSourceRateRefused")
        val admission = failLaunch.indexOf("is ModulatorUnsustainableAtAdmission")
        val generic = failLaunch.indexOf("humanizeSessionError(error)")
        assertTrue("all four arms must exist", cold >= 0 && rate >= 0 && admission >= 0 && generic >= 0)
        assertTrue("cold < rate < admission < generic", cold < rate && rate < admission && admission < generic)
        assertTrue(failLaunch.contains("skipTrackAfterColdBuildFailure(launch)"))
        assertTrue(failLaunch.contains("skipTrackAfterSourceRateRefusal(launch, error)"))

        val coldRoute = body(dispatcher, "private fun skipTrackAfterColdBuildFailure(")
        assertTrue(coldRoute.contains("humanizedPipelineSkipMessage("))
        assertTrue(coldRoute.contains("finishLaunchAsSkip(launch, recordRejection(null))"))

        val rebuild = body(dispatcher, "internal fun releaseForeignPrewarm(")
        assertTrue(rebuild.contains("throw PrewarmColdBuildFailed(rebuilt)"))
        assertTrue(rebuild.contains("!= com.voxmachinaaudio.player.engine.workflow.PipelineOutcome.Ready"))
    }

    /**
     * TA1 (what tested): `UsbConnectionManager` (comments stripped) calls `onConnectionScopedReset?.invoke()`
     *   exactly once, on the line directly after the connection-scoped reset of
     *   `provisionalRejectedRates = emptySet()`, inside the device-attach path.
     * TA2 (user-observable): A step-down cap learned on one DAC never follows the listener to the next
     *   one; a new connection starts at the rate the listener chose.
     * TA3 (semantics): The cap is connection-scoped (Gate 2-B ITEM 8) by the same hook that already
     *   resets the provisional rate rejections; the behavioural half is `clearModulatedRateCap` in
     *   `ModulatedDsdEngineAdmissionTest`.
     */
    @Test
    fun `the connection reset hook sits beside the provisional rate reset`() {
        val usb = ShapedBitSources.code(ShapedBitSources.source("engine/usb/UsbConnectionManager.kt"))
        assertEquals(1, Regex("""onConnectionScopedReset\?\.invoke\(\)""").findAll(usb).count())
        assertTrue(
            Regex("""provisionalRejectedRates = emptySet\(\)[^\n]*\n\s*onConnectionScopedReset\?\.invoke\(\)""")
                .containsMatchIn(usb),
        )
    }
}
