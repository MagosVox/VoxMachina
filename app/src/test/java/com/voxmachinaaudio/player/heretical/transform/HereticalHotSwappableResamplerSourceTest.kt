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

package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [HotSwappableResamplerSource] (heretical mirror).
 *
 * This file lives entirely inside the heretical package and has ZERO imports
 * from `com.voxmachinaaudio.player.audio.*` or the engine-side
 * `audio.source.HotSwappableResamplerSource`. Heretical segregation is
 * enforced at import level per Wayward Rite complete-segregation.
 *
 * Mirrors the engine test at `audio/source/HotSwappableResamplerSourceTest.kt`
 * in approach: fake resampler factory injected via the [resamplerFactory]
 * constructor seam so no native JNI is loaded.
 *
 * Invariants under test (heretical copy):
 *
 *   I-0-1: close() destroys the active resampler but NEVER calls inner.close().
 *   I-0-2: When inputRateHz == outputRateHz no resampler is allocated; reads
 *           pass directly to inner.
 *   I-0-3: sampleRateHz always returns outputRateHz.
 *   I-M-3: offerFilterMode(NEW) in active mode — readInterleaved drains the
 *           offer, swaps to a new resampler built with NEW mode, closes the
 *           old, and fires onFilterModeApplied(NEW, sourceRateHz).
 *   I-M-4: offerFilterMode in bypass mode (inputRate == outputRate) — stores
 *           the mode but does NOT build/swap and does NOT fire the callback.
 *   I-M-5: Last-write-wins on rapid successive offerFilterMode calls before drain.
 *
 * Wayward Rite — heretical filter-mode hot-swap (FIX A, Fix 4).
 */
class HereticalHotSwappableResamplerSourceTest {

    // ---- Fakes ----

    /**
     * Minimal [PcmFloatSource] (heretical) that records reads and close calls.
     * [fillValue] is written to the output buffer so tests can confirm which source produced output.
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
     * Fake resampler that wraps [upstream] and records whether it was closed.
     *
     * On reads it overwrites the buffer with [fillValue] so tests can confirm output
     * came from the resampler, not directly from inner.
     *
     * Critically: [close] calls `upstream.close()` — exactly as
     * [NativeResamplingPcmSource] does. This lets tests verify that the
     * [NonOwningWrapper] interposed as upstream absorbs that call (inner stays open).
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

    /** Records every [FakeResampler] created during a test. */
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
        // The ceiling probe is injected too: its DEFAULT is a bound reference to the heretical bridge object, whose static
        // initialiser loads the native library - unavailable on the JVM.
        resamplerCeilingExceeded = { _, _, _, _ -> false },
    )

    // ---- Bypass mode ----

    @Test
    fun `bypass mode - same rates - no resampler allocated, reads delegate to inner`() {
        // I-0-2
        val inner = FakeSource(sampleRateHz = 48_000, fillValue = 1.0f)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking)

        assertTrue("No resampler in bypass mode [I-0-2]", tracking.created.isEmpty())
        assertFalse("isResamplerActive false in bypass", subject.isResamplerActive)
        assertEquals("sampleRateHz == outputRateHz [I-0-3]", 48_000, subject.sampleRateHz)

        val buf = FloatArray(20)
        val frames = subject.readInterleaved(buf, 10)
        assertEquals("Bypass reads from inner", 10, frames)
        assertEquals("Bypass output is inner fill value", 1.0f, buf[0])
        assertFalse("inner not closed after read", inner.closed)
    }

    // ---- Active mode ----

    @Test
    fun `active mode - different rates - resampler allocated, isResamplerActive true`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        assertEquals("One resampler created in active mode", 1, tracking.created.size)
        assertTrue("isResamplerActive true in active mode", subject.isResamplerActive)
        assertEquals("sampleRateHz == outputRateHz [I-0-3]", 48_000, subject.sampleRateHz)

        val buf = FloatArray(20)
        val frames = subject.readInterleaved(buf, 10)
        assertEquals("Active reads 10 frames", 10, frames)
        assertEquals("Active output is resampler fill (targetRateHz)", 48_000.0f, buf[0])
        assertFalse("inner not closed", inner.closed)
    }

    // ---- NonOwningWrapper: inner survives resampler.close() ----

    @Test
    fun `NonOwningWrapper close is no-op - inner not closed when resampler calls upstream close`() {
        // I-0-1
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        val resampler = tracking.created[0]
        val passedUpstream = resampler.capturedUpstream

        assertNotSame(
            "upstream passed to resampler is NonOwningWrapper, not inner",
            inner,
            passedUpstream,
        )

        resampler.close()

        assertTrue("Resampler itself is closed", resampler.closed)
        assertFalse("inner not closed after resampler.close() via NonOwningWrapper [I-0-1]",
            inner.closed)
    }

    // ---- I-M-3: offerFilterMode in active mode ----

    @Test
    fun `offerFilterMode in active mode - readInterleaved drains, swaps resampler, fires callback`() {
        // I-M-3
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(
            inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL,
        )

        assertEquals("Factory called once on construction", 1, tracking.created.size)
        val original = tracking.created[0]
        assertFalse("Original resampler open before offer", original.closed)

        var callbackMode: ResamplerFilterMode? = null
        var callbackSourceRate: Int? = null
        subject.onFilterModeApplied = { mode, sourceRate ->
            callbackMode = mode
            callbackSourceRate = sourceRate
        }

        subject.offerFilterMode(ResamplerFilterMode.BRICKWALL)

        // Even Interval G2: the staged successor is built at the offer and installed at the drain.
        assertEquals("staged build at the offer", 2, tracking.created.size)
        assertNull("Callback not fired before readInterleaved", callbackMode)

        // Pacing thread reads — drain fires.
        subject.readInterleaved(FloatArray(20), 10)

        assertEquals("Factory called once more after drain [I-M-3]", 2, tracking.created.size)
        val newResampler = tracking.created[1]
        assertEquals("New plan uses BRICKWALL [I-M-3]",
            ResamplerFilterMode.BRICKWALL, newResampler.plan.filterMode)
        assertTrue("Old resampler closed [I-M-3, I-0-1]", original.closed)
        assertFalse("New resampler not closed", newResampler.closed)
        assertEquals("Callback fired with BRICKWALL [I-M-3]",
            ResamplerFilterMode.BRICKWALL, callbackMode)
        assertEquals("Callback carries sourceRateHz [I-M-3]", 44_100, callbackSourceRate)
        assertFalse("inner not closed [I-0-1]", inner.closed)
    }

    @Test
    fun `offerFilterMode same as current mode is no-op - no rebuild, no callback`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        var callbackFired = false
        subject.onFilterModeApplied = { _, _ -> callbackFired = true }

        subject.offerFilterMode(ResamplerFilterMode.MATHEMATICAL)
        subject.readInterleaved(FloatArray(20), 10)

        assertEquals("Factory not called again (same-mode guard)", 1, tracking.created.size)
        assertFalse("Callback NOT fired (same-mode guard)", callbackFired)
        assertFalse("Original resampler not closed", tracking.created[0].closed)
    }

    // ---- I-M-4: offerFilterMode in bypass mode ----

    @Test
    fun `offerFilterMode in bypass mode - stores mode, no rebuild, no callback`() {
        // I-M-4
        val inner = FakeSource(sampleRateHz = 48_000)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        assertTrue("No resampler in bypass initially", tracking.created.isEmpty())

        var callbackFired = false
        subject.onFilterModeApplied = { _, _ -> callbackFired = true }

        subject.offerFilterMode(ResamplerFilterMode.APODIZING)

        // Drain fires on read — but bypass → no rebuild, no callback.
        subject.readInterleaved(FloatArray(20), 10)

        assertTrue("Factory still never called in bypass [I-M-4]", tracking.created.isEmpty())
        assertFalse("Callback NOT fired in bypass mode [I-M-4]", callbackFired)

        // Activate resampler via reconfigure — must use the updated mode.
        subject.reconfigure(44_100)

        assertEquals("Factory called once after reconfigure activates resampler", 1, tracking.created.size)
        assertEquals("Activated resampler uses APODIZING (stored by offer) [I-M-4]",
            ResamplerFilterMode.APODIZING, tracking.created[0].plan.filterMode)
    }

    // ---- I-M-5: Last-write-wins ----

    @Test
    fun `rapid offerFilterMode calls - last write wins on single drain`() {
        // I-M-5
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        val callbackModes = mutableListOf<ResamplerFilterMode>()
        subject.onFilterModeApplied = { mode, _ -> callbackModes.add(mode) }

        // Two rapid offers without a readInterleaved between them.
        subject.offerFilterMode(ResamplerFilterMode.APODIZING)
        subject.offerFilterMode(ResamplerFilterMode.BRICKWALL)

        // Single readInterleaved — only BRICKWALL (the last write) should apply.
        subject.readInterleaved(FloatArray(20), 10)

        // 1 (init) + 2 staged (APODIZING superseded by BRICKWALL) = 3 factory calls; the installed kernel is the last.
        assertEquals("init + two staged builds [I-M-5]", 3, tracking.created.size)
        assertTrue("the superseded staged kernel was destroyed", tracking.created[1].closed)
        assertEquals("Drain applied BRICKWALL (last write wins) [I-M-5]",
            ResamplerFilterMode.BRICKWALL, tracking.created[2].plan.filterMode)
        assertEquals("Callback fired once with BRICKWALL [I-M-5]",
            listOf(ResamplerFilterMode.BRICKWALL), callbackModes)
    }

    // ---- Reconfigure invariants (mirrors engine test) ----

    @Test
    fun `reconfigure bypass to active - resampler created with correct plan rates`() {
        val inner = FakeSource(sampleRateHz = 48_000)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking)

        assertTrue("No resampler in bypass initially", tracking.created.isEmpty())

        subject.reconfigure(44_100)

        assertEquals("One resampler after reconfigure", 1, tracking.created.size)
        val resampler = tracking.created[0]
        assertEquals("Plan sourceRateHz", 44_100, resampler.plan.sourceRateHz)
        assertEquals("Plan targetRateHz", 48_000, resampler.plan.targetRateHz)
        assertTrue("isResamplerActive after reconfigure", subject.isResamplerActive)
        assertFalse("inner not closed [I-0-1]", inner.closed)
    }

    @Test
    fun `reconfigure active to bypass - old resampler closed, inner not closed`() {
        // I-0-1
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        val oldResampler = tracking.created[0]

        subject.reconfigure(48_000)

        assertTrue("Old resampler closed on bypass reconfigure [I-0-1]", oldResampler.closed)
        assertFalse("inner not closed [I-0-1]", inner.closed)
        assertFalse("isResamplerActive false after bypass reconfigure", subject.isResamplerActive)
    }

    @Test
    fun `reconfigure same rate active - no rebuild (no-op)`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        assertEquals("Factory called once on construction", 1, tracking.created.size)

        subject.reconfigure(44_100)

        assertEquals("Factory NOT called again on same-rate reconfigure", 1, tracking.created.size)
        assertFalse("Original resampler not closed", tracking.created[0].closed)
    }

    @Test
    fun `close in active mode - resampler closed, inner not closed`() {
        // I-0-1
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking)

        val resampler = tracking.created[0]
        subject.close()

        assertTrue("Resampler closed on subject.close()", resampler.closed)
        assertFalse("inner not closed on close() [I-0-1]", inner.closed)
    }

    @Test
    fun `close in bypass mode - inner not closed`() {
        // I-0-1
        val inner = FakeSource(sampleRateHz = 48_000)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 48_000, outputRateHz = 48_000, tracking)

        subject.close()

        assertFalse("inner not closed on bypass close() [I-0-1]", inner.closed)
    }

    @Test
    fun `filterMode propagated into ResamplePlan given to factory`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MINIMUM_PHASE)

        assertEquals("Plan filterMode matches constructor arg",
            ResamplerFilterMode.MINIMUM_PHASE,
            tracking.created[0].plan.filterMode,
        )
    }

    @Test
    fun `pending offerFilterMode survives same-rate reconfigure no-op and applies on next read`() {
        val inner = FakeSource(sampleRateHz = 44_100)
        val tracking = TrackingFactory()
        val subject = buildSubject(inner, inputRateHz = 44_100, outputRateHz = 48_000, tracking,
            filterMode = ResamplerFilterMode.MATHEMATICAL)

        var callbackMode: ResamplerFilterMode? = null
        subject.onFilterModeApplied = { mode, _ -> callbackMode = mode }

        subject.offerFilterMode(ResamplerFilterMode.BRICKWALL)

        // Same-rate reconfigure is a no-op — pendingFilterModeRef must be untouched.
        subject.reconfigure(44_100)
        assertEquals("Factory not called again by same-rate reconfigure (the offer's staged build is the one extra)", 2, tracking.created.size)
        assertNull("Callback not yet fired", callbackMode)

        // Drain via readInterleaved — BRICKWALL must apply.
        subject.readInterleaved(FloatArray(20), 10)

        assertEquals("Factory called once more after drain", 2, tracking.created.size)
        assertEquals("Drained mode is BRICKWALL (offer survived same-rate reconfigure)",
            ResamplerFilterMode.BRICKWALL, tracking.created[1].plan.filterMode)
        assertEquals("Callback fired with BRICKWALL", ResamplerFilterMode.BRICKWALL, callbackMode)
        assertTrue("Original resampler closed", tracking.created[0].closed)
        assertFalse("inner not closed", inner.closed)
    }
}
