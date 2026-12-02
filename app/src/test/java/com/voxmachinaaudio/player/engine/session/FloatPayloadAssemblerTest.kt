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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.HeadroomApplier
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.SwappablePcmSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.engine.dsp.EqProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for [FloatPayloadAssembler] — the float domain chunk assembler.
 *
 * ## Law A3: Starved vs Exhausted
 *
 * Covers the critical Law A3 distinction: transient 0-frame read (buffer
 * temporarily empty) must return [AssembleResult.Starved], not [Exhausted].
 * This prevents false track-skip after seek (ring buffer flushed, producer
 * refilling from new position).
 *
 * ## Headroom Runtime Truth gate
 *
 * Tests 1-7 pin the runtime derivation contract for HeadroomApplier:
 *   - Per-chunk derivation `!bitPerfect && eqProcessorProvider() == null`
 *   - Cold-start initialization (no startup ramp)
 *   - 20 ms clickless ramp on EQ hot-swap transitions
 *   - Ramp reversal mid-transition (P1-A invariant)
 *   - BIT_PERFECT sessions: zero overhead, gain permanently 1.0
 *
 * Note: [EqProcessor] is a final class; these tests construct real instances
 * at `sampleRateHz = 44100`. In the JVM test environment the native library
 * is absent so EqProcessor falls back to its pure Kotlin biquad path — the
 * [eqProcessorProvider] returning a non-null instance is all the assembler
 * needs to treat EQ as active.
 */
class FloatPayloadAssemblerTest {

    private val spec = StreamSpec(
        sampleRateHz = 44100,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 1,
        feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 576,
    )

    /**
     * Build a [BufferedPcmFloatSource] pre-filled with [frames] frames of [value].
     * Not EOS-signalled — readInterleaved returns data, then 0 (Starved).
     */
    private fun filledSource(value: Float, frames: Int): BufferedPcmFloatSource {
        val buffer = PcmFloatBuffer(channelCount = spec.channelCount, capacityFrames = frames + 64)
        val source = BufferedPcmFloatSource(
            format = SourceFormat(sampleRateHz = spec.sampleRateHz, channelCount = spec.channelCount, sourceBitDepth = 32),
            buffer = buffer,
        )
        val floats = FloatArray(frames * spec.channelCount) { value }
        buffer.write(floats, 0, frames)
        return source
    }

    // ---- Law A3: Starved vs Exhausted ----

    @Test
    fun `zero frames from non-exhausted source returns Starved`() {
        // Simulates post-seek empty buffer: producer flushed but hasn't refilled yet.
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val source = BufferedPcmFloatSource(
            format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32),
            buffer = buffer,
        )
        // Buffer is empty, no EOS signalled → isExhausted = false.
        // Use bitPerfect = true so headroom state doesn't interfere.
        val assembler = FloatPayloadAssembler(
            source = source,
            spec = spec,
            framesPerChunk = 64,
            bitPerfect = true,
            eqProcessorProvider = { null },
            ledger = IntegrityLedger(16),
        )
        val packedBuf = ByteArray(64 * 2 * 3)
        val result = assembler.assembleChunk(64, packedBuf)
        assertTrue("Empty buffer with no EOS should return Starved, got $result",
            result is AssembleResult.Starved)
    }

    @Test
    fun `zero frames from exhausted source returns Exhausted`() {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val source = BufferedPcmFloatSource(
            format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32),
            buffer = buffer,
        )
        buffer.signalEndOfStream()
        val assembler = FloatPayloadAssembler(
            source = source,
            spec = spec,
            framesPerChunk = 64,
            bitPerfect = true,
            eqProcessorProvider = { null },
            ledger = IntegrityLedger(16),
        )
        val packedBuf = ByteArray(64 * 2 * 3)
        val result = assembler.assembleChunk(64, packedBuf)
        assertTrue("EOS source should return Exhausted, got $result",
            result is AssembleResult.Exhausted)
    }

    @Test
    fun `non-zero frames returns Produced`() {
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 100)
        val source = BufferedPcmFloatSource(
            format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 32),
            buffer = buffer,
        )
        val floats = FloatArray(20) { 0.5f }
        buffer.write(floats, 0, 10)

        val assembler = FloatPayloadAssembler(
            source = source,
            spec = spec,
            framesPerChunk = 64,
            bitPerfect = true,
            eqProcessorProvider = { null },
            ledger = IntegrityLedger(16),
        )
        val packedBuf = ByteArray(64 * 2 * 3)
        val result = assembler.assembleChunk(64, packedBuf)
        assertTrue("Data available should return Produced, got $result",
            result is AssembleResult.Produced)
        assertEquals(10, (result as AssembleResult.Produced).framesProduced)
    }

    // ---- Headroom Runtime Truth gate — Tests 1-7 ----

    /**
     * Test 1: Cold-start EQ-on.
     *
     * Assembler constructed with [bitPerfect] = false and [eqProcessorProvider]
     * returning a non-null processor. HeadroomApplier must NOT run at construction
     * or on first chunk. Gain must be 1.0, ramp state permanently at 1.0.
     */
    @Test
    fun `cold-start EQ-on - HeadroomApplier stays off, gain is 1_0`() {
        val fakeEq = EqProcessor(sampleRateHz = 44100)
        val assembler = FloatPayloadAssembler(
            source = filledSource(0.9f, 64),
            spec = spec,
            framesPerChunk = 64,
            bitPerfect = false,
            eqProcessorProvider = { fakeEq },
            ledger = IntegrityLedger(16),
        )
        // Cold-start: EQ active → headroomWanted = false → initial gain = 1.0, no ramp.
        assertEquals("Cold-start EQ-on: currentGainLinear must be 1.0",
            1.0f, assembler.currentGainLinear, 0.00001f)
        assertEquals("Cold-start EQ-on: targetGainLinear must be 1.0",
            1.0f, assembler.targetGainLinear, 0.00001f)
        assertEquals("Cold-start EQ-on: rampFramesRemaining must be 0",
            0, assembler.rampFramesRemaining)

        // First chunk: gain must stay at 1.0 — HeadroomApplier does NOT run.
        assembler.assembleChunk(64, ByteArray(64 * 2 * 3))
        assertEquals("After first chunk EQ-on: currentGainLinear must remain 1.0",
            1.0f, assembler.currentGainLinear, 0.00001f)
        assertEquals("After first chunk EQ-on: rampFramesRemaining must remain 0",
            0, assembler.rampFramesRemaining)
    }

    /**
     * Test 2: Cold-start clean (EQ off).
     *
     * Assembler constructed with [bitPerfect] = false and [eqProcessorProvider]
     * returning null. HeadroomApplier runs at [HeadroomApplier.STABLE_HEADROOM_LINEAR]
     * immediately — no startup ramp (rampFramesRemaining = 0 at init).
     */
    @Test
    fun `cold-start EQ-off - HeadroomApplier at STABLE_HEADROOM_LINEAR immediately`() {
        val assembler = FloatPayloadAssembler(
            source = filledSource(0.5f, 64),
            spec = spec,
            framesPerChunk = 64,
            bitPerfect = false,
            eqProcessorProvider = { null },
            ledger = IntegrityLedger(16),
        )
        // Cold-start: EQ absent → headroomWanted = true → initial gain = STABLE_HEADROOM_LINEAR.
        assertEquals("Cold-start EQ-off: currentGainLinear must be STABLE_HEADROOM_LINEAR",
            HeadroomApplier.STABLE_HEADROOM_LINEAR, assembler.currentGainLinear, 0.00001f)
        assertEquals("Cold-start EQ-off: targetGainLinear must be STABLE_HEADROOM_LINEAR",
            HeadroomApplier.STABLE_HEADROOM_LINEAR, assembler.targetGainLinear, 0.00001f)
        assertEquals("Cold-start EQ-off: rampFramesRemaining must be 0 (no startup ramp)",
            0, assembler.rampFramesRemaining)

        // After first chunk: still at STABLE_HEADROOM_LINEAR, no ramp activated.
        assembler.assembleChunk(64, ByteArray(64 * 2 * 3))
        assertEquals("After first chunk EQ-off: gain must remain STABLE_HEADROOM_LINEAR",
            HeadroomApplier.STABLE_HEADROOM_LINEAR, assembler.currentGainLinear, 0.00001f)
        assertEquals("After first chunk EQ-off: rampFramesRemaining must remain 0",
            0, assembler.rampFramesRemaining)
    }

    /**
     * Test 3: Cold-start BIT_PERFECT.
     *
     * [bitPerfect] = true → HeadroomApplier never runs regardless of EQ state.
     * Gain permanently 1.0, zero ramp overhead.
     */
    @Test
    fun `cold-start BP - HeadroomApplier never runs, gain is 1_0`() {
        // BP session with EQ provider — EQ state should be irrelevant.
        val fakeEq = EqProcessor(sampleRateHz = 44100)
        val assembler = FloatPayloadAssembler(
            source = filledSource(0.9f, 512),
            spec = spec,
            framesPerChunk = 64,
            bitPerfect = true,
            eqProcessorProvider = { fakeEq },
            ledger = IntegrityLedger(16),
        )
        assertEquals("BP cold-start: currentGainLinear must be 1.0",
            1.0f, assembler.currentGainLinear, 0.00001f)
        assertEquals("BP cold-start: targetGainLinear must be 1.0",
            1.0f, assembler.targetGainLinear, 0.00001f)
        assertEquals("BP cold-start: rampFramesRemaining must be 0",
            0, assembler.rampFramesRemaining)

        // Multiple chunks — state must never change.
        repeat(3) { i ->
            assembler.assembleChunk(64, ByteArray(64 * 2 * 3))
            assertEquals("BP after chunk $i: currentGainLinear must be 1.0",
                1.0f, assembler.currentGainLinear, 0.00001f)
            assertEquals("BP after chunk $i: rampFramesRemaining must be 0",
                0, assembler.rampFramesRemaining)
        }
    }

    /**
     * Test 4: Hot-swap EQ-disable (Scenario A fix).
     *
     * Start EQ-on (gain 1.0). Flip EQ off mid-session. Ramp from 1.0 to
     * [HeadroomApplier.STABLE_HEADROOM_LINEAR] over [rampBlockFrames].
     * Assert: monotonic descent, final gain == STABLE_HEADROOM_LINEAR.
     */
    @Test
    fun `hot-swap EQ-disable - ramps from 1_0 to STABLE_HEADROOM_LINEAR monotonically`() {
        var eqActive = true
        val fakeEq = EqProcessor(sampleRateHz = 44100)
        val chunkFrames = 64
        val assembler = FloatPayloadAssembler(
            source = filledSource(0.5f, 100_000),
            spec = spec,
            framesPerChunk = chunkFrames,
            bitPerfect = false,
            eqProcessorProvider = { if (eqActive) fakeEq else null },
            ledger = IntegrityLedger(16),
        )
        // Initial state: EQ active → gain = 1.0, no ramp.
        assertEquals(1.0f, assembler.currentGainLinear, 0.00001f)
        assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))

        // Disable EQ — next chunk must initiate ramp toward STABLE_HEADROOM_LINEAR.
        eqActive = false
        assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))
        assertEquals("After EQ-disable, targetGainLinear must be STABLE_HEADROOM_LINEAR",
            HeadroomApplier.STABLE_HEADROOM_LINEAR, assembler.targetGainLinear, 0.00001f)

        // Drive chunks until ramp completes.
        var prevGain = assembler.currentGainLinear
        var chunksProcessed = 0
        val maxChunks = assembler.rampBlockFrames / chunkFrames + 10
        while (assembler.rampFramesRemaining > 0 && chunksProcessed < maxChunks) {
            assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))
            val gain = assembler.currentGainLinear
            // Monotonic: gain must be decreasing or equal (never goes back up toward 1.0).
            assertTrue("Gain must be monotonically non-increasing during ramp: prev=$prevGain curr=$gain",
                gain <= prevGain + 0.00001f)
            prevGain = gain
            chunksProcessed++
        }
        assertEquals("After ramp: currentGainLinear must equal STABLE_HEADROOM_LINEAR",
            HeadroomApplier.STABLE_HEADROOM_LINEAR, assembler.currentGainLinear, 0.001f)
        assertEquals("After ramp: rampFramesRemaining must be 0",
            0, assembler.rampFramesRemaining)
    }

    /**
     * Test 5: Hot-swap EQ-enable (Scenario B fix).
     *
     * Start clean (HeadroomApplier at STABLE_HEADROOM_LINEAR). Flip EQ on.
     * Ramp from STABLE_HEADROOM_LINEAR to 1.0 over [rampBlockFrames].
     * Assert: monotonic ascent, final gain == 1.0.
     */
    @Test
    fun `hot-swap EQ-enable - ramps from STABLE_HEADROOM_LINEAR to 1_0 monotonically`() {
        var eqActive = false
        val fakeEq = EqProcessor(sampleRateHz = 44100)
        val chunkFrames = 64
        val assembler = FloatPayloadAssembler(
            source = filledSource(0.5f, 100_000),
            spec = spec,
            framesPerChunk = chunkFrames,
            bitPerfect = false,
            eqProcessorProvider = { if (eqActive) fakeEq else null },
            ledger = IntegrityLedger(16),
        )
        // Initial state: EQ absent → gain = STABLE_HEADROOM_LINEAR.
        assertEquals(HeadroomApplier.STABLE_HEADROOM_LINEAR, assembler.currentGainLinear, 0.00001f)
        assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))

        // Enable EQ — next chunk must initiate ramp toward 1.0.
        eqActive = true
        assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))
        assertEquals("After EQ-enable, targetGainLinear must be 1.0",
            1.0f, assembler.targetGainLinear, 0.00001f)

        // Drive chunks until ramp completes.
        var prevGain = assembler.currentGainLinear
        var chunksProcessed = 0
        val maxChunks = assembler.rampBlockFrames / chunkFrames + 10
        while (assembler.rampFramesRemaining > 0 && chunksProcessed < maxChunks) {
            assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))
            val gain = assembler.currentGainLinear
            // Monotonic: gain must be non-decreasing (ascending toward 1.0).
            assertTrue("Gain must be monotonically non-decreasing during ramp: prev=$prevGain curr=$gain",
                gain >= prevGain - 0.00001f)
            prevGain = gain
            chunksProcessed++
        }
        assertEquals("After ramp: currentGainLinear must equal 1.0",
            1.0f, assembler.currentGainLinear, 0.001f)
        assertEquals("After ramp: rampFramesRemaining must be 0",
            0, assembler.rampFramesRemaining)
    }

    /**
     * Test 6: Rapid toggle (P1-A invariant).
     *
     * Start clean (gain at STABLE_HEADROOM_LINEAR). Enable EQ (ramp starts toward 1.0).
     * Mid-ramp, flip EQ back off — ramp reverses toward STABLE_HEADROOM_LINEAR from
     * current position. Assert: no overshoot past 1.0, convergence to STABLE_HEADROOM_LINEAR.
     */
    @Test
    fun `rapid toggle mid-ramp - no overshoot, converges to correct target`() {
        var eqActive = false
        val fakeEq = EqProcessor(sampleRateHz = 44100)
        val chunkFrames = 64
        val assembler = FloatPayloadAssembler(
            source = filledSource(0.5f, 100_000),
            spec = spec,
            framesPerChunk = chunkFrames,
            bitPerfect = false,
            eqProcessorProvider = { if (eqActive) fakeEq else null },
            ledger = IntegrityLedger(16),
        )
        // Initial: EQ off → gain = STABLE_HEADROOM_LINEAR.
        assertEquals(HeadroomApplier.STABLE_HEADROOM_LINEAR, assembler.currentGainLinear, 0.00001f)

        // Enable EQ — ramp toward 1.0 starts on next chunk.
        eqActive = true
        assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))
        assertTrue("Ramp toward 1.0 must have started (rampFramesRemaining > 0)",
            assembler.rampFramesRemaining > 0)
        val gainMidRamp = assembler.currentGainLinear
        // Gain must be between STABLE and 1.0 (strictly mid-ramp).
        assertTrue("Mid-ramp gain must be > STABLE_HEADROOM_LINEAR: gain=$gainMidRamp",
            gainMidRamp > HeadroomApplier.STABLE_HEADROOM_LINEAR)
        assertTrue("Mid-ramp gain must be < 1.0: gain=$gainMidRamp",
            gainMidRamp < 1.0f)

        // Flip EQ back off mid-ramp — ramp must reverse toward STABLE_HEADROOM_LINEAR.
        eqActive = false
        assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))
        assertEquals("After reversal, targetGainLinear must be STABLE_HEADROOM_LINEAR",
            HeadroomApplier.STABLE_HEADROOM_LINEAR, assembler.targetGainLinear, 0.00001f)

        // Drive to completion — gain must never exceed 1.0 (no overshoot).
        var maxGainSeen = assembler.currentGainLinear
        var chunksProcessed = 0
        val maxChunks = assembler.rampBlockFrames / chunkFrames + 10
        while (assembler.rampFramesRemaining > 0 && chunksProcessed < maxChunks) {
            assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))
            maxGainSeen = maxOf(maxGainSeen, assembler.currentGainLinear)
            chunksProcessed++
        }
        assertTrue("No overshoot past 1.0 during reversal: maxGain=$maxGainSeen",
            maxGainSeen <= 1.0f + 0.001f)
        assertEquals("After full reversal ramp: gain must equal STABLE_HEADROOM_LINEAR",
            HeadroomApplier.STABLE_HEADROOM_LINEAR, assembler.currentGainLinear, 0.001f)
    }

    /**
     * Test 7: BP dormant.
     *
     * BIT_PERFECT session — ramp state must never update, gain stays at 1.0,
     * no multiply overhead regardless of EQ state (even hypothetically non-null).
     */
    @Test
    fun `BP dormant - ramp state never updates, gain stays 1_0`() {
        var eqActive = false
        val fakeEq = EqProcessor(sampleRateHz = 44100)
        val chunkFrames = 64
        val assembler = FloatPayloadAssembler(
            source = filledSource(0.9f, 100_000),
            spec = spec,
            framesPerChunk = chunkFrames,
            bitPerfect = true,
            eqProcessorProvider = { if (eqActive) fakeEq else null },
            ledger = IntegrityLedger(16),
        )
        // Initial state.
        assertEquals(1.0f, assembler.currentGainLinear, 0.00001f)
        assertEquals(1.0f, assembler.targetGainLinear, 0.00001f)
        assertEquals(0, assembler.rampFramesRemaining)

        // Process chunks while toggling EQ — BP must ignore all EQ state.
        repeat(5) { i ->
            eqActive = !eqActive
            assembler.assembleChunk(chunkFrames, ByteArray(chunkFrames * 2 * 3))
            assertEquals("BP chunk $i: currentGainLinear must stay 1.0",
                1.0f, assembler.currentGainLinear, 0.00001f)
            assertEquals("BP chunk $i: targetGainLinear must stay 1.0",
                1.0f, assembler.targetGainLinear, 0.00001f)
            assertEquals("BP chunk $i: rampFramesRemaining must stay 0",
                0, assembler.rampFramesRemaining)
        }
    }

    // ---- Rite of Adaptive Furnace Gate 1 — clearExhaustion chain (I-1-2) ----

    /**
     * Test 8: clearExhaustion delegates through HotSwappableResamplerSource.
     *
     * Invariant I-1-2: clearExhaustion() with HotSwappableResamplerSource as source
     * reaches SwappablePcmSource.clearBufferEos() → BufferedPcmFloatSource.buffer.resetForSeek().
     *
     * Verified by: signalling EOS on the inner BufferedPcmFloatSource buffer, calling
     * clearExhaustion(), and asserting that isEndOfStream reverts to false.
     *
     * The [HotSwappableResamplerSource] is injected with a no-op [resamplerFactory]
     * to prevent native JNI load (same seam as HotSwappableResamplerSourceTest).
     */
    @Test
    fun `clearExhaustion with HotSwappableResamplerSource reaches inner SwappablePcmSource buffer`() {
        // I-1-2
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 64)
        val innerSource = BufferedPcmFloatSource(
            format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24),
            buffer = buffer,
        )
        val swappable = SwappablePcmSource(innerSource)

        // Same-rate bypass so no resampler is allocated; resamplerFactory is never called.
        // The bypass path in HotSwappableResamplerSource delegates readInterleaved to inner
        // directly, which means clearBufferEos() still reaches swappable as inner. [I-0-2]
        val noOpFactory: (PcmFloatSource, ResamplePlan) -> PcmFloatSource =
            { _, _ -> error("resamplerFactory must not be called in bypass mode") }
        val hotResampler = HotSwappableResamplerSource(
            inner = swappable,
            inputRateHz = 44100,
            outputRateHz = 44100,   // same rate → bypass, no native resampler needed
            resamplerFactory = noOpFactory,
        )

        val assembler = FloatPayloadAssembler(
            source = hotResampler,
            spec = spec,
            framesPerChunk = 64,
            bitPerfect = true,
            eqProcessorProvider = { null },
            ledger = IntegrityLedger(16),
        )

        // Signal EOS so the buffer marks endOfStream.
        buffer.signalEndOfStream()
        assertTrue("Buffer must be EOS after signalEndOfStream", buffer.isEndOfStream)

        // clearExhaustion must propagate: HotSwappableResamplerSource → SwappablePcmSource
        // → BufferedPcmFloatSource.buffer.resetForSeek() → endOfStreamSignalled = false [I-1-2]
        assembler.clearExhaustion()

        assertFalse(
            "Buffer isEndOfStream must be false after clearExhaustion via HotSwappableResamplerSource [I-1-2]",
            buffer.isEndOfStream,
        )
    }

    /**
     * Test 9: clearExhaustion delegates through HotSwappableResamplerSource in ACTIVE mode.
     *
     * Invariant I-1-2 (active-resampler path): clearExhaustion() with HotSwappableResamplerSource
     * in active mode (inputRateHz != outputRateHz, resampler allocated) still reaches
     * SwappablePcmSource.clearBufferEos() → BufferedPcmFloatSource.buffer.resetForSeek().
     *
     * HotSwappableResamplerSource.clearBufferEos() casts [inner] to SwappablePcmSource — [inner]
     * is always the SwappablePcmSource regardless of bypass/active mode, so the delegation chain
     * is identical in both modes. This test confirms the invariant holds in active mode.
     *
     * A fake [resamplerFactory] is injected to prevent native JNI load.
     */
    @Test
    fun `clearExhaustion with HotSwappableResamplerSource in ACTIVE mode reaches inner SwappablePcmSource buffer`() {
        // I-1-2 active path
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 64)
        val innerSource = BufferedPcmFloatSource(
            format = SourceFormat(sampleRateHz = 44100, channelCount = 2, sourceBitDepth = 24),
            buffer = buffer,
        )
        val swappable = SwappablePcmSource(innerSource)

        // Active mode: inputRateHz != outputRateHz → resampler is allocated via factory.
        // The factory returns a minimal PcmFloatSource; native JNI is never loaded.
        val fakeResamplerFactory: (PcmFloatSource, ResamplePlan) -> PcmFloatSource =
            { upstream, plan ->
                object : PcmFloatSource {
                    override val sampleRateHz: Int = plan.targetRateHz
                    override val channelCount: Int = upstream.channelCount
                    override val sourceBitDepth: Int = upstream.sourceBitDepth
                    override val isExhausted: Boolean get() = upstream.isExhausted
                    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int = 0
                    override fun close() = Unit
                }
            }
        val hotResampler = HotSwappableResamplerSource(
            inner = swappable,
            inputRateHz = 44100,
            outputRateHz = 48000,   // different rate → active mode, resampler allocated
            resamplerFactory = fakeResamplerFactory,
        )
        // Confirm active mode is in effect.
        assertTrue("Resampler must be active for 44100→48000 [I-1-2 active path]",
            hotResampler.isResamplerActive)

        val assembler = FloatPayloadAssembler(
            source = hotResampler,
            spec = spec,
            framesPerChunk = 64,
            bitPerfect = true,
            eqProcessorProvider = { null },
            ledger = IntegrityLedger(16),
        )

        // Signal EOS so the buffer marks endOfStream.
        buffer.signalEndOfStream()
        assertTrue("Buffer must be EOS after signalEndOfStream", buffer.isEndOfStream)

        // clearExhaustion must propagate through active-mode HWSS: clearBufferEos()
        // casts inner (always SwappablePcmSource) and calls clearBufferEos() → resetForSeek().
        assembler.clearExhaustion()

        assertFalse(
            "Buffer isEndOfStream must be false after clearExhaustion in active-mode HWSS [I-1-2]",
            buffer.isEndOfStream,
        )
    }
}
