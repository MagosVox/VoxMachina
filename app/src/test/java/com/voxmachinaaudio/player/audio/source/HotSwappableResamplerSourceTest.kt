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

package com.voxmachinaaudio.player.audio.source

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [HotSwappableResamplerSource].
 *
 * No native JNI is loaded. [HotSwappableResamplerSource.resamplerFactory] is injected
 * via the constructor parameter so the seam is in place before the `init` block fires its
 * initial [HotSwappableResamplerSource.reconfigure] call. This prevents any attempt to load
 * `NativeResamplingPcmSource` during test execution.
 *
 * Invariants under test:
 *   I-0-1: reconfigure() with rate change closes old resampler; inner is never closed.
 *   I-0-2: When inputRateHz == outputRateHz, readInterleaved delegates directly to inner;
 *          no resampler allocated.
 *   I-0-3: sampleRateHz always returns outputRateHz.
 */
class HotSwappableResamplerSourceTest {

    // ---- Fakes ----

    /**
     * Minimal [PcmFloatSource] that records reads and close calls.
     * [fillValue] is written to the output buffer so tests can confirm which source produced
     * output.
     */
    private class FakeSource(
        override val sampleRateHz: Int = 48_000,
        override val channelCount: Int = 2,
        override val sourceBitDepth: Int = 24,
        private val fillValue: Float = sampleRateHz.toFloat(),
        private val exhaustAfterFrames: Int = Int.MAX_VALUE,
    ) : PcmFloatSource {
        var closed = false
            private set
        private var framesRead = 0

        override val isExhausted: Boolean
            get() = framesRead >= exhaustAfterFrames

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (isExhausted) return 0
            val frames = requestedFrames.coerceAtMost(exhaustAfterFrames - framesRead)
            target.fill(fillValue, 0, frames * channelCount)
            framesRead += frames
            return frames
        }

        override fun close() { closed = true }
    }

    /**
     * A fake resampler that wraps [upstream] and records whether it was closed.
     * On reads it overwrites the buffer with [fillValue] to allow tests to confirm that
     * output came from the resampler and not directly from inner.
     *
     * Critically: [close] calls `upstream.close()` — exactly as [NativeResamplingPcmSource]
     * does. This lets Test 9 verify that [NonOwningWrapper.close] absorbs that call.
     */
    private class FakeResampler(
        private val upstream: PcmFloatSource,
        val plan: ResamplePlan,
        private val fillValue: Float = plan.targetRateHz.toFloat(),
    ) : PcmFloatSource {
        var closed = false
            private set

        override val sampleRateHz: Int get() = plan.targetRateHz
        override val channelCount: Int get() = upstream.channelCount
        override val sourceBitDepth: Int get() = upstream.sourceBitDepth
        override val isExhausted: Boolean get() = upstream.isExhausted

        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val frames = upstream.readInterleaved(target, requestedFrames)
            if (frames > 0) target.fill(fillValue, 0, frames * channelCount)
            return frames
        }

        /** Mirrors NativeResamplingPcmSource: calls upstream.close() (NonOwningWrapper = no-op). */
        override fun close() {
            closed = true
            upstream.close()
        }

        val capturedUpstream: PcmFloatSource get() = upstream
    }

    /**
     * Factory that records every [FakeResampler] created during a test.
     */
    private class TrackingFactory {
        val created = mutableListOf<FakeResampler>()

        val fn: (PcmFloatSource, ResamplePlan) -> PcmFloatSource = { up, plan ->
            FakeResampler(up, plan).also { created.add(it) }
        }
    }

    /** Build a subject with the tracking factory injected before init fires. */
    private fun buildSubject(
        inner: PcmFloatSource,
        inputRateHz: Int,
        outputRateHz: Int,
        tracking: TrackingFactory,
        filterMode: ResamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
    ): HotSwappableResamplerSource = HotSwappableResamplerSource(
        inner = inner,
        inputRateHz = inputRateHz,
        outputRateHz = outputRateHz,
        filterMode = filterMode,
        resamplerFactory = tracking.fn,
        replayWindow = { _, _, _, _ -> 1_000 },  // gives the pair a ring: without one the staged toggle has nothing to share and never installs (see report)
        stageExecutor = java.util.concurrent.Executor { it.run() },  // a DIRECT executor: the staged build runs at the offer, so the toggle drains at the next read
    )

    // ---- Test 1: Bypass mode — same rates ----

    @Test
    fun `bypass mode - same rates - reads delegate to inner, no resampler allocated`() {
        // I-0-2
        val inner = FakeSource(sampleRateHz = 48_000, fillValue = 1.0f)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking)

        assertTrue("No resampler created in bypass mode [I-0-2]", tracking.created.isEmpty())
        assertFalse("isResamplerActive false in bypass mode", subject.isResamplerActive)

        // I-0-3
        assertEquals("sampleRateHz == outputRateHz in bypass [I-0-3]", 48_000, subject.sampleRateHz)

        val buf = FloatArray(20)
        val frames = subject.readInterleaved(buf, 10)
        assertEquals("Bypass reads from inner", 10, frames)
        assertEquals("Bypass output is inner fill value", 1.0f, buf[0])
        assertFalse("inner not closed after read", inner.closed)
    }

    // ---- Test 2: Active mode — different rates ----

    @Test
    fun `active mode - different rates - reads delegate to fake resampler, isResamplerActive true`() {
        val inner = FakeSource(sampleRateHz = 44_100, fillValue = 44100.0f)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        assertEquals("One resampler created in active mode", 1, tracking.created.size)
        assertTrue("isResamplerActive true in active mode", subject.isResamplerActive)

        // I-0-3
        assertEquals("sampleRateHz == outputRateHz in active [I-0-3]", 48_000, subject.sampleRateHz)

        // FakeResampler overwrites buffer with targetRateHz = 48000
        val buf = FloatArray(20)
        val frames = subject.readInterleaved(buf, 10)
        assertEquals("Active mode reads 10 frames", 10, frames)
        assertEquals("Active mode output is resampler fill value (targetRateHz)", 48_000.0f, buf[0])
        assertFalse("inner not closed", inner.closed)
    }

    // ---- Test 3: reconfigure bypass → active ----

    @Test
    fun `reconfigure bypass to active - fake resampler created with correct rates`() {
        val inner = FakeSource(sampleRateHz = 48_000)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking)

        assertTrue("No resampler in bypass initially", tracking.created.isEmpty())

        // Simulate new track arriving at 44100 while outputRateHz stays 48000
        subject.reconfigure(44_100)

        assertEquals("One resampler created after reconfigure", 1, tracking.created.size)
        val resampler = tracking.created[0]
        assertEquals("Plan sourceRateHz", 44_100, resampler.plan.sourceRateHz)
        assertEquals("Plan targetRateHz", 48_000, resampler.plan.targetRateHz)
        assertTrue("isResamplerActive after reconfigure to active", subject.isResamplerActive)
        assertFalse("inner not closed after reconfigure [I-0-1]", inner.closed)
        assertFalse("New resampler not closed", resampler.closed)
    }

    // ---- Test 4: reconfigure active → bypass ----

    @Test
    fun `reconfigure active to bypass - old resampler closed, inner not closed`() {
        // I-0-1
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        val oldResampler = tracking.created[0]
        assertFalse("Old resampler open initially", oldResampler.closed)

        // Switch to same-rate bypass
        subject.reconfigure(48_000)

        assertTrue("Old resampler closed on bypass reconfigure [I-0-1]", oldResampler.closed)
        assertFalse("inner not closed [I-0-1]", inner.closed)
        assertFalse("isResamplerActive false after bypass reconfigure", subject.isResamplerActive)
        assertEquals("No new resampler created for bypass", 1, tracking.created.size)
    }

    // ---- Test 5: reconfigure active → active (rate change) ----

    @Test
    fun `reconfigure active to active - old closed, new created, inner not closed`() {
        // I-0-1
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 96_000, tracking)

        val oldResampler = tracking.created[0]

        // New track at 88200, same session output rate of 96000
        subject.reconfigure(88_200)

        assertEquals("Two resamplers created total", 2, tracking.created.size)
        val newResampler = tracking.created[1]

        assertTrue("Old resampler closed [I-0-1]", oldResampler.closed)
        assertFalse("New resampler not closed", newResampler.closed)
        assertFalse("inner not closed [I-0-1]", inner.closed)
        assertTrue("isResamplerActive after rate-change reconfigure", subject.isResamplerActive)
        assertEquals("New plan sourceRateHz", 88_200, newResampler.plan.sourceRateHz)
        assertEquals("New plan targetRateHz", 96_000, newResampler.plan.targetRateHz)
    }

    /**
     * TA1: Constructs the real hot-swappable wrapper with a tracking fake resampler
     * at 352.8->192 kHz, reconfigures to 705.6 kHz, and checks the old kernel closes
     * and the new plan carries 705.6->192 kHz. This does not prove native audio output.
     * TA2: A gapless DSD advance keeps the incoming track's correct playback speed.
     * TA3: G1-D I-D1; queue.TR6 per-track ratio installation before causal commit.
     */
    @Test
    fun `G1 D DSD fallback collision reconfigure replaces the retained ratio`() {
        // A 48 kHz-family fallback can classify DSD64 and DSD256 into the same
        // 192 kHz transport regime although their decimator outputs are 352.8 and
        // 705.6 kHz. Retaining the first plan would play the second track at the
        // wrong speed; the drain-swap arm must call this reconfigure before commit.
        val inner = FakeSource(sampleRateHz = 352_800)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 352_800, outputRateHz = 192_000, tracking)
        val dsd64Plan = tracking.created.single()

        subject.reconfigure(705_600)

        assertTrue("the DSD64 ratio is retired", dsd64Plan.closed)
        val dsd256Plan = tracking.created.last()
        assertEquals("incoming DSD256 decimator rate", 705_600, dsd256Plan.plan.sourceRateHz)
        assertEquals("shared PCM fallback output rate", 192_000, dsd256Plan.plan.targetRateHz)
        assertTrue("the new ratio remains active", subject.isResamplerActive)
    }

    // ---- Test 6: close() in bypass mode ----

    @Test
    fun `close in bypass mode - inner not closed`() {
        // I-0-1
        val inner = FakeSource(sampleRateHz = 48_000)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking)

        subject.close()

        assertFalse("inner not closed on close() in bypass [I-0-1]", inner.closed)
        assertFalse("isResamplerActive false after close", subject.isResamplerActive)
    }

    // ---- Test 7: close() in active mode ----

    @Test
    fun `close in active mode - resampler closed, inner not closed`() {
        // I-0-1
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        val resampler = tracking.created[0]
        assertFalse("Resampler open before close", resampler.closed)

        subject.close()

        assertTrue("Resampler closed on subject.close()", resampler.closed)
        assertFalse("inner not closed on close() in active mode [I-0-1]", inner.closed)
    }

    // ---- Test 8: clearBufferEos() delegates to inner SwappablePcmSource ----

    @Test
    fun `clearBufferEos delegates to inner SwappablePcmSource without closing it`() {
        // Wrap a FakeSource inside a SwappablePcmSource; hold direct reference to FakeSource
        // so we can check its closed state independently of the SwappablePcmSource wrapper.
        val underlying = FakeSource(sampleRateHz = 48_000)
        val swappableInner = SwappablePcmSource(underlying)
        val tracking = TrackingFactory()

        val subject = HotSwappableResamplerSource(
            inner = swappableInner,
            inputRateHz = 48_000,
            outputRateHz = 48_000,
            resamplerFactory = tracking.fn,
        )

        // clearBufferEos must not throw and must not close the inner source
        subject.clearBufferEos()

        assertFalse("underlying FakeSource not closed after clearBufferEos", underlying.closed)
        // Verify the subject is still operable
        assertEquals("sampleRateHz still correct after clearBufferEos", 48_000, subject.sampleRateHz)
    }

    // ---- Test 9: NonOwningWrapper.close() is a no-op — inner survives resampler close ----

    @Test
    fun `NonOwningWrapper close is no-op - inner not closed when resampler calls upstream close`() {
        // FakeResampler.close() calls upstream.close() — mirroring NativeResamplingPcmSource.
        // The upstream passed to FakeResampler is a NonOwningWrapper whose close() is a no-op.
        // Therefore inner must remain open.
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        val resampler = tracking.created[0]
        val passedUpstream = resampler.capturedUpstream

        // Confirm NonOwningWrapper is interposed (not inner itself)
        assertNotSame(
            "upstream passed to resampler is NonOwningWrapper, not inner",
            inner,
            passedUpstream,
        )

        // Close the resampler directly (calls passedUpstream.close() = NonOwningWrapper.close = no-op)
        resampler.close()

        assertTrue("Resampler itself is closed", resampler.closed)
        assertFalse("inner not closed after resampler.close() via NonOwningWrapper [I-0-1]",
            inner.closed)
    }

    // ---- Test 10: isExhausted in bypass delegates to inner ----

    @Test
    fun `isExhausted in bypass mode delegates to inner`() {
        val inner = FakeSource(sampleRateHz = 48_000, exhaustAfterFrames = 0)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking)

        assertTrue("isExhausted delegates to inner in bypass", subject.isExhausted)
    }

    // ---- Test 11: isExhausted in active mode delegates through resampler ----

    @Test
    fun `isExhausted in active mode delegates through active resampler to inner`() {
        // FakeResampler.isExhausted delegates to its upstream (NonOwningWrapper → inner).
        val inner = FakeSource(sampleRateHz = 44_100, exhaustAfterFrames = 0)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        assertTrue("isExhausted in active mode delegates through resampler", subject.isExhausted)
    }

    // ---- Test 12: channelCount and sourceBitDepth delegate to inner ----

    @Test
    fun `channelCount and sourceBitDepth always delegate to inner`() {
        val inner = FakeSource(sampleRateHz = 44_100, channelCount = 2, sourceBitDepth = 32)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        assertEquals("channelCount from inner", 2, subject.channelCount)
        assertEquals("sourceBitDepth from inner", 32, subject.sourceBitDepth)
    }

    // ---- Test 13: sampleRateHz is always outputRateHz (I-0-3) ----

    @Test
    fun `sampleRateHz always returns outputRateHz in bypass, active, and after reconfigure`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 96_000, tracking)

        // Active mode
        assertEquals("sampleRateHz in active mode [I-0-3]", 96_000, subject.sampleRateHz)

        // Reconfigure to bypass
        subject.reconfigure(96_000)
        assertEquals("sampleRateHz after reconfigure to bypass [I-0-3]", 96_000, subject.sampleRateHz)

        // Reconfigure back to active
        subject.reconfigure(44_100)
        assertEquals("sampleRateHz after reconfigure to active [I-0-3]", 96_000, subject.sampleRateHz)
    }

    // ---- Test 14: filterMode propagated to ResamplePlan ----

    @Test
    fun `filterMode is propagated into the ResamplePlan given to the factory`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(
            inner,
            inputRateHz = 44_100,
            outputRateHz = 48_000,
            tracking,
            filterMode = ResamplerFilterMode.MINIMUM_PHASE,
        )

        assertEquals("Plan filterMode matches constructor arg",
            ResamplerFilterMode.MINIMUM_PHASE,
            tracking.created[0].plan.filterMode,
        )
    }

    // ---- Test 16: reconfigure same rate (active) — no rebuild (§I-0-3) ----

    @Test
    fun `reconfigure_sameRate_doesNotRebuildResampler`() {
        // §I-0-3: after construction with a cross-rate, calling reconfigure with the same
        // inputRateHz again must not invoke the factory a second time and must leave the
        // activeResampler instance unchanged.
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        // Construction fires init → reconfigure(44100) → factory called once.
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        assertEquals("Factory called exactly once during construction", 1, tracking.created.size)
        val resamplerBeforeSecondCall = tracking.created[0]

        // Call reconfigure with the same rate again (simulates drain-swap to same-rate track).
        subject.reconfigure(44_100)

        assertEquals("Factory not called a second time [§I-0-3]", 1, tracking.created.size)
        // The active resampler reference must be the same object — no rebuild.
        // We verify via the factory not having created a new entry; the same instance is live.
        assertFalse("Original resampler must not be closed [§I-0-3]", resamplerBeforeSecondCall.closed)
        assertTrue("isResamplerActive still true", subject.isResamplerActive)
    }

    // ---- Test 17: reconfigure same rate (bypass) — no rebuild (§I-0-3) ----

    @Test
    fun `reconfigure_sameRateBypass_doesNotRebuildBypass`() {
        // §I-0-3: bypass mode constructed (inputRate == outputRate), then reconfigure called
        // again with the same rate. Factory must be called zero times total.
        val inner = FakeSource(sampleRateHz = 48_000)
        val tracking = TrackingFactory()
        // Construction fires init → reconfigure(48000) → bypass branch, factory never called.
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking)

        assertTrue("Factory called zero times in bypass construction", tracking.created.isEmpty())

        // Call reconfigure with the same bypass rate again.
        subject.reconfigure(48_000)

        assertTrue("Factory still called zero times after same-rate bypass reconfigure [§I-0-3]",
            tracking.created.isEmpty())
        assertFalse("isResamplerActive false — still in bypass", subject.isResamplerActive)
        assertFalse("inner not closed", inner.closed)
    }

    // ---- Test 18: offerFilterMode with active resampler rebuilds and fires callback ----

    @Test
    fun `offerFilterMode with active resampler rebuilds resampler and fires onFilterModeApplied`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        assertEquals("Factory called once on construction", 1, tracking.created.size)
        val original = tracking.created[0]
        assertFalse("Original resampler open", original.closed)

        var callbackMode: ResamplerFilterMode? = null
        // Component 2 (Truthful Cadence): callback now receives (mode, sourceRateHz)
        subject.onFilterModeApplied = { mode, _ -> callbackMode = mode }

        subject.offerFilterMode(ResamplerFilterMode.BRICKWALL)

        // Even Interval G2 (staged build): the successor is BUILT at the offer (off the pacing thread; a direct executor here) and INSTALLED at the drain.
        assertEquals("the staged successor is built at the offer, not yet installed", 2, tracking.created.size)
        assertFalse("the running resampler is untouched until the drain", original.closed)
        assertNull("Callback not yet fired before readInterleaved", callbackMode)

        // Pacing thread reads — drain fires
        subject.readInterleaved(FloatArray(20), 10)

        assertEquals("Factory called once more after readInterleaved", 2, tracking.created.size)
        val newResampler = tracking.created[1]
        assertEquals("New plan uses BRICKWALL", ResamplerFilterMode.BRICKWALL, newResampler.plan.filterMode)
        assertTrue("Old resampler closed", original.closed)
        assertFalse("New resampler not closed", newResampler.closed)
        assertEquals("Callback fired with BRICKWALL", ResamplerFilterMode.BRICKWALL, callbackMode)
        assertFalse("inner not closed", inner.closed)
    }

    // ---- Test 19: offerFilterMode in bypass mode updates field without rebuild or callback ----

    @Test
    fun `offerFilterMode in bypass mode updates filterMode field without rebuild or callback`() {
        // inputRate == outputRate → bypass on construction
        val inner = FakeSource(sampleRateHz = 48_000)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        assertTrue("No resampler in bypass initially", tracking.created.isEmpty())

        var callbackFired = false
        // Component 2 (Truthful Cadence): callback now receives (mode, sourceRateHz)
        subject.onFilterModeApplied = { _, _ -> callbackFired = true }

        subject.offerFilterMode(ResamplerFilterMode.APODIZING)

        // Drain fires on read — but bypass → no rebuild, no callback
        subject.readInterleaved(FloatArray(20), 10)

        assertTrue("Factory still never called in bypass", tracking.created.isEmpty())
        assertFalse("Callback NOT fired in bypass mode (I-M-4)", callbackFired)

        // Now activate resampler via reconfigure — must use the updated mode
        subject.reconfigure(44_100)

        assertEquals("Factory called once after reconfigure activates resampler", 1, tracking.created.size)
        assertEquals("Activated resampler uses APODIZING (updated filterMode)", ResamplerFilterMode.APODIZING,
            tracking.created[0].plan.filterMode)
    }

    // ---- Test 20: Rapid offerFilterMode calls apply last mode only ----

    @Test
    fun `rapid offerFilterMode calls apply last mode only (last-write-wins)`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        val callbackModes = mutableListOf<ResamplerFilterMode>()
        // Component 2 (Truthful Cadence): callback now receives (mode, sourceRateHz)
        subject.onFilterModeApplied = { mode, _ -> callbackModes.add(mode) }

        // Two rapid offers without a readInterleaved between them
        subject.offerFilterMode(ResamplerFilterMode.APODIZING)
        subject.offerFilterMode(ResamplerFilterMode.BRICKWALL)

        // Single readInterleaved — only BRICKWALL (the last write) should apply
        subject.readInterleaved(FloatArray(20), 10)

        assertEquals("1 init + 2 staged (the APODIZING one superseded)", 3, tracking.created.size)
        assertTrue("the superseded staged kernel was destroyed", tracking.created[1].closed)
        assertEquals("Drain applied BRICKWALL (last write wins)", ResamplerFilterMode.BRICKWALL,
            tracking.created[2].plan.filterMode)
        assertEquals("Callback fired once with BRICKWALL", listOf(ResamplerFilterMode.BRICKWALL), callbackModes)
    }

    // ---- Test 21: offerFilterMode same as current mode is a no-op ----

    @Test
    fun `offerFilterMode same as current mode is no-op (no rebuild, no callback)`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        var callbackFired = false
        // Component 2 (Truthful Cadence): callback now receives (mode, sourceRateHz)
        subject.onFilterModeApplied = { _, _ -> callbackFired = true }

        // Offer the same mode already active
        subject.offerFilterMode(ResamplerFilterMode.MATHEMATICAL)
        subject.readInterleaved(FloatArray(20), 10)

        assertEquals("Factory not called again (same-mode guard)", 1, tracking.created.size)
        assertFalse("Callback NOT fired (same-mode guard)", callbackFired)
        assertFalse("Original resampler not closed", tracking.created[0].closed)
    }

    // ---- Test 22: offerFilterMode interleaved with reconfigure preserves mode ----

    @Test
    fun `offerFilterMode interleaved with reconfigure - mode survives rate change`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        // Offer BRICKWALL before readInterleaved (pendingFilterModeRef has BRICKWALL)
        subject.offerFilterMode(ResamplerFilterMode.BRICKWALL)

        // Even Interval G2: the offer is the listener's PREFERENCE (fit-first), staged at once for 44.1 kHz (init + staged = 2). The rate change
        // builds the new pair inline under the preference BRICKWALL (it fits), destroys the now-unmatched staged kernel, and the drain then finds
        // the running mode already equal to the offer: the mode survives the rate change with no further build.
        subject.reconfigure(88_200)
        assertEquals("init + staged(44.1k) + the rate change's inline build", 3, tracking.created.size)
        assertEquals("the rate change built under the preference, which fits", ResamplerFilterMode.BRICKWALL, tracking.created[2].plan.filterMode)
        assertEquals(88_200, tracking.created[2].plan.sourceRateHz)

        subject.readInterleaved(FloatArray(20), 10)

        assertEquals("the drain builds nothing: the running mode is already the offer", 3, tracking.created.size)
        assertEquals(ResamplerFilterMode.BRICKWALL, subject.filterMode)
    }

    // ---- Test 23: Integration sequencing test (ordering doctrine lock) ----

    @Test
    fun `integration sequencing - offerFilterMode before readInterleaved applies on first read after offer`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        val buf = FloatArray(20)

        // Step 3: readInterleaved × 3 (drain-fill phase, no pending mode)
        val factoryCountAfterInit = tracking.created.size  // = 1
        subject.readInterleaved(buf, 10)
        subject.readInterleaved(buf, 10)
        subject.readInterleaved(buf, 10)
        assertEquals("Factory call count unchanged after 3 reads with no pending mode",
            factoryCountAfterInit, tracking.created.size)

        // Step 4: offer filter mode — writes AtomicRef only
        subject.offerFilterMode(ResamplerFilterMode.BRICKWALL)
        assertEquals("the staged successor is built at the offer (one more), installed only at the read",
            factoryCountAfterInit + 1, tracking.created.size)

        // Step 5: first readInterleaved after offer — drainPendingFilterMode triggers rebuild
        subject.readInterleaved(buf, 10)
        assertEquals("Factory called once more with BRICKWALL plan",
            factoryCountAfterInit + 1, tracking.created.size)
        assertEquals("New resampler uses BRICKWALL",
            ResamplerFilterMode.BRICKWALL, tracking.created.last().plan.filterMode)
        assertTrue("BRICKWALL resampler is the active instance (previous closed)",
            tracking.created[factoryCountAfterInit - 1].closed)
        assertFalse("New BRICKWALL resampler not closed", tracking.created.last().closed)
    }

    // ---- Test 24: pending offerFilterMode survives a same-rate reconfigure no-op ----

    @Test
    fun `pending offerFilterMode survives same-rate reconfigure no-op and applies on next read`() {
        // §I-0-4: reconfigure(sameRate) is a no-op — it returns early without rebuilding the
        // resampler or touching pendingFilterModeRef. A pending offer placed BEFORE that no-op
        // reconfigure must survive and be drained on the next readInterleaved.
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        assertEquals("Factory called once on construction", 1, tracking.created.size)

        var callbackMode: ResamplerFilterMode? = null
        // Component 2 (Truthful Cadence): callback now receives (mode, sourceRateHz)
        subject.onFilterModeApplied = { mode, _ -> callbackMode = mode }

        // Offer a new mode — writes AtomicRef only, drain has not fired
        subject.offerFilterMode(ResamplerFilterMode.BRICKWALL)

        // Same-rate reconfigure — must be a no-op; pendingFilterModeRef must be untouched
        subject.reconfigure(44_100)
        assertEquals("Factory not called again by same-rate reconfigure [§I-0-3] (the offer's staged build is the one extra)", 2, tracking.created.size)
        assertNull("Callback not yet fired after same-rate reconfigure", callbackMode)

        // Now drain via readInterleaved — BRICKWALL must apply
        subject.readInterleaved(FloatArray(20), 10)

        assertEquals("Factory called once more after drain", 2, tracking.created.size)
        assertEquals("Drained mode is BRICKWALL (offer survived same-rate reconfigure)",
            ResamplerFilterMode.BRICKWALL, tracking.created[1].plan.filterMode)
        assertEquals("Callback fired with BRICKWALL", ResamplerFilterMode.BRICKWALL, callbackMode)
        assertTrue("Original resampler closed", tracking.created[0].closed)
        assertFalse("New BRICKWALL resampler not closed", tracking.created[1].closed)
        assertFalse("inner not closed", inner.closed)
    }

    // ---- Test 15: clearBufferEos() cascades to BufferedPcmFloatSource in non-queueMode ----

    @Test
    fun `clearBufferEos cascades to BufferedPcmFloatSource when inner is not SwappablePcmSource`() {
        // Seam 10 fix (Scrutator): post-Gate-1, HWSS.clearBufferEos() is the sole §SC6 egress
        // point. In non-queueMode, inner is BufferedPcmFloatSource (not SwappablePcmSource).
        // Without the fix, clearBufferEos() was a no-op for this path — seek-after-EOS stuck.
        val buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 64)
        val format = SourceFormat(sampleRateHz = 48_000, channelCount = 2, sourceBitDepth = 16)
        val bufferedInner = BufferedPcmFloatSource(format, buffer)
        val tracking = TrackingFactory()

        val subject = HotSwappableResamplerSource(
            inner = bufferedInner,
            inputRateHz = 48_000,
            outputRateHz = 48_000,   // bypass mode — no JNI resampler
            resamplerFactory = tracking.fn,
        )

        // Signal EOS on the buffer (simulates end-of-track marker from producer thread).
        buffer.signalEndOfStream()
        assertTrue("buffer.isEndOfStream before clearBufferEos", buffer.isEndOfStream)

        // clearBufferEos() must reach buffer.resetForSeek() via the BufferedPcmFloatSource branch.
        subject.clearBufferEos()

        assertFalse(
            "buffer.isEndOfStream must be false after clearBufferEos [Seam 10 / §SC6]",
            buffer.isEndOfStream,
        )
    }
}
