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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import com.voxmachinaaudio.player.engine.session.SessionPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A fixup R2 / R9(ii) - the modulated payload builder and the
 * orchestrator's ownership transfer, run for real.
 *
 * The prewarm lane and the immediate-cut lane both return `buildModulatedPrewarmResult` BEFORE any
 * float producer thread starts, so the decoder has exactly one owner (the reader). The shared builder
 * is run here over an orchestrator holding a never-started pipeline ([ModulatedBuilderHarness]); the
 * two LANE bodies (probe -> orchestrator -> builder) need the native decoders and an Android context,
 * so the ORDER inside them is pinned structurally, the same tier the repo uses for harness-infeasible
 * sites. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedBuilderWiringTest {

    private fun decoder() = ScriptedPcmSource(totalFrames = 441_000L)

    /**
     * TA1 (what tested): Runs the real shared builder over an orchestrator holding a never-started
     *   pipeline over a 44.1 kHz stereo decoder (441 000 frames) with a DSD64 creed regime (88 200 packed
     *   frames per second). The result's payload is a [SessionPayload.ModulatedPayload] targeting DSD64
     *   whose spec carries the decoder's 44 100 Hz; `targetFrames` is 441 000 x 88 200 / 44 100 =
     *   882 000; the regime and source metadata are the ones passed; the pipeline's producer thread is
     *   still NEW (no float producer started); the orchestrator no longer holds the pipeline; the
     *   decoder is not closed by building, is closed exactly once by releasing the payload, and an
     *   orchestrator `cleanup()` afterwards does not close it again.
     * TA2 (user-observable): A skip (cut lane) or a gapless advance (prewarm lane) onto a modulated
     *   track decodes the next track once, on the thread that modulates it; there is no second reader
     *   of the same file, no early close under a live read, and no leaked decoder.
     * TA3 (semantics): The decoder single-ownership law of `ModulatedPayloadFactory` and the claim
     *   contract of `OneFilePlaybackOrchestrator.claimPreparedPipeline`; the duration law
     *   (multiply-first packed frames). Real seam: the bridge's builder, the orchestrator's claim, the
     *   factory and the reader; DECLARED fakes: bridge and orchestrator shells, decoder, unit.
     */
    @Test
    fun `the shared builder claims the pipeline, starts no producer and yields a modulated payload`() {
        val decoder = decoder()
        val pipeline = ModulatedBuilderHarness.pipelineOver(decoder)
        val meta = ModulatedBuilderHarness.meta()
        val orch = ModulatedBuilderHarness.orchestratorHolding(pipeline, meta, targetFrames = 441_000L)

        val result = ModulatedBuilderHarness.runBuilder(ModulatedBuilderHarness.bridge(), orch, meta)

        val payload = result.payload as SessionPayload.ModulatedPayload
        assertEquals(DsdRate.DSD64, payload.dsdRate)
        assertEquals(44_100, payload.spec.sourceRateHz)
        assertEquals(882_000L, result.targetFrames)
        assertEquals(ModulatedBuilderHarness.regime, result.regime)
        assertSame(meta, result.sourceMetadata)
        assertEquals("no float producer may be started over the reader's decoder", Thread.State.NEW, pipeline.producerThread.state)
        assertNull("the orchestrator must not still hold the claimed pipeline", orch.preparedProducerPipeline())
        assertEquals(0, decoder.closes)
        payload.release()
        assertEquals(1, decoder.closes)
        orch.cleanup()
        assertEquals("the orchestrator must not close the decoder a second time", 1, decoder.closes)
    }

    /**
     * TA1 (what tested): `claimPreparedPipeline` on an orchestrator holding a never-started pipeline
     *   returns that very pipeline, nulls the orchestrator's reference (a second claim and
     *   `preparedProducerPipeline()` both return null), leaves the producer thread NEW, and a following
     *   `preparedProducerPipeline()?.stopAndJoin()` finds nothing so the decoder stays open; the CONTROL
     *   orchestrator that was not claimed still hands that same pipeline to a stop path.
     * TA2 (user-observable): When the session lifecycle's stop paths run after a modulated track was
     *   prepared, they cannot reach the decoder the reader is using: no click, no truncated track, no
     *   crash from a decoder closed under a live read.
     * TA3 (semantics): The ownership-transfer contract in `claimPreparedPipeline`'s KDoc (after the
     *   claim, no site that reads `preparedProducerPipeline()` can find the pipeline to start or stop
     *   it); the control leg proves the reach the claim exists to remove.
     */
    @Test
    fun `a claimed pipeline cannot be found by the stop paths, an unclaimed one can`() {
        val decoder = decoder()
        val pipeline = ModulatedBuilderHarness.pipelineOver(decoder)
        val orch = ModulatedBuilderHarness.orchestratorHolding(pipeline, ModulatedBuilderHarness.meta(), 441_000L)
        assertSame(pipeline, orch.preparedProducerPipeline())

        assertSame(pipeline, orch.claimPreparedPipeline())
        assertNull(orch.preparedProducerPipeline())
        assertNull(orch.claimPreparedPipeline())
        assertEquals(Thread.State.NEW, pipeline.producerThread.state)
        orch.preparedProducerPipeline()?.stopAndJoin()
        assertEquals("a stop path found nothing, so the decoder is untouched", 0, decoder.closes)

        val controlPipeline = ModulatedBuilderHarness.pipelineOver(decoder())
        val control = ModulatedBuilderHarness.orchestratorHolding(controlPipeline, ModulatedBuilderHarness.meta(), 441_000L)
        assertSame("unclaimed: a stop path can reach (and stop) the pipeline", controlPipeline, control.preparedProducerPipeline())
    }

    // ---- structural pins (lane bodies are harness-infeasible: native decoders + Android context) ----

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

    /**
     * TA1 (what tested): In `buildPipelineForPrewarm` and in `buildPipelineForImmediateCut` the call
     *   `buildModulatedPrewarmResult(` appears BEFORE the first `producerThread.start()` (the modulated
     *   return precedes any float producer), and the cut lane names the call at all; in the cold builder
     *   `buildModulated` and in `buildModulatedPrewarmResult` the pipeline is taken with
     *   `claimPreparedPipeline()` and `preparedProducerPipeline()` is never read.
     * TA2 (user-observable): A creed track is never decoded by two threads (the float ring producer and
     *   the reader) and no stop path closes its decoder early; a skip within a creed queue is an
     *   in-session cut instead of a transport cycle.
     * TA3 (semantics): Gate 2-A fixup R2 (classify FIRST, one builder, two callers, mirror of the prewarm
     *   lane) and the claim law of `OneFilePlaybackOrchestrator.claimPreparedPipeline`; the order pin
     *   stands where the lane bodies cannot be run (same tier as `BitOrderDrainSwapGateTest`).
     */
    @Test
    fun `both lanes return the modulated builder before a float producer starts, and the builders claim`() {
        val qeb = ShapedBitSources.code(ShapedBitSources.source("engine/queue/QueueEventBridge.kt"))
        for (lane in listOf("private suspend fun buildPipelineForPrewarm(", "private suspend fun buildPipelineForImmediateCut(")) {
            val laneBody = body(qeb, lane)
            val modulated = laneBody.indexOf("buildModulatedPrewarmResult(")
            val producerStart = laneBody.indexOf("producerThread.start()")
            assertTrue("$lane must return buildModulatedPrewarmResult", modulated >= 0)
            assertTrue("$lane must have a float producer start", producerStart >= 0)
            assertTrue("$lane: the modulated return must precede the float producer start", modulated < producerStart)
        }
        val builder = body(qeb, "private fun buildModulatedPrewarmResult(")
        assertTrue(builder.contains("orch.claimPreparedPipeline()"))
        assertFalse(builder.contains("preparedProducerPipeline()"))

        val dispatcher = ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionCreationDispatcher.kt"))
        val cold = body(dispatcher, "private fun buildModulated(")
        assertTrue(cold.contains("orch.claimPreparedPipeline()"))
        assertFalse(cold.contains("preparedProducerPipeline()"))
    }

    /**
     * TA1 (what tested): Every `startAndAwaitFill(` call in the QueueEventBridge and
     *   SessionCreationDispatcher code takes a variable (never a numeric literal) and that variable is
     *   assigned from `PrewarmController.prewarmReadyLatchSecondsFor(` earlier in the same file; there
     *   are exactly three call sites (cold build, immediate cut, drain-swap).
     * TA2 (user-observable): A slow-to-open network track in a creed queue gets the network wait
     *   (8 s), a local track the local one (2 s) at all three transitions, so a skip or a gapless
     *   advance does not degrade to a cold start because of a wait chosen for the wrong source. Only the
     *   drain-swap leg is proven behaviourally (`ModulatedDrainSwapArmTest`); the immediate-cut and
     *   cold-start legs are source-pinned here (the wiring of the budget, not a run of the wait).
     * TA3 (semantics): Gate 2-A fixup R3 (the modulated fill budget mirrors the prewarm latch budget
     *   per source); the behavioral legs are in `ModulatedDrainSwapArmTest` (the swap arm) - the cut
     *   and cold sites are lane bodies the harness cannot run, so they are pinned here.
     */
    @Test
    fun `all three first-fill waits take the per-source budget`() {
        val qeb = ShapedBitSources.code(ShapedBitSources.source("engine/queue/QueueEventBridge.kt"))
        val dispatcher = ShapedBitSources.code(ShapedBitSources.source("engine/session/SessionCreationDispatcher.kt"))
        val call = Regex("""\.startAndAwaitFill\(\s*(\w+)\s*,""")
        val literalCall = Regex("""\.startAndAwaitFill\(\s*\d""")
        var sites = 0
        for (code in listOf(qeb, dispatcher)) {
            assertFalse("a startAndAwaitFill takes a literal", literalCall.containsMatchIn(code))
            for (m in call.findAll(code)) {
                sites++
                val variable = m.groupValues[1]
                val assign = Regex("""val $variable\s*=\s*[\w.\s]*?PrewarmController\s*\.prewarmReadyLatchSecondsFor\(""")
                val found = assign.find(code)
                assertNotNull("$variable is not assigned from prewarmReadyLatchSecondsFor", found)
                assertTrue("$variable must be assigned before its use", found!!.range.first < m.range.first)
            }
        }
        assertEquals(3, sites)
    }
}
