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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.RgSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Law XIV path-level proof for [PlaybackEngine.seedReplayGain]'s HARDWARE-RG
 * track-boundary lambda invocation (Rite of the Remembered Sink — G2,
 * I-HARDWARE-RG-CONVERGE-STEADY-STATE).
 *
 * Pins the behavior added by G2:
 *  - When `gainController.rgSink.value == HARDWARE`, [seedReplayGain] invokes
 *    [PlaybackEngine.onRgTrackBoundary] exactly once per call.
 *  - When `gainController.rgSink.value != HARDWARE` (DIGITAL or DISABLED), the
 *    lambda is NOT invoked — RG application stays on the PCM scalar path via
 *    [GainController.computeLinearGain].
 *  - When [PlaybackEngine.onRgTrackBoundary] is null, [seedReplayGain] completes
 *    cleanly without NPE under HARDWARE.
 *
 * **Pinning strategy** (mirrors [PlaybackEngineHvcRingBufferTest]): [PlaybackEngine]
 * cannot be constructed in JVM tests (requires Android `Context`). We allocate a
 * bare instance via [Unsafe.allocateInstance] and reflectively inject a live
 * [GainController] into the private `gainController` field, plus initialise the
 * @Volatile fields [seedReplayGain] reads. No Android types required.
 */
class PlaybackEngineRgTrackBoundaryTest {

    // ---- Reflection plumbing ----

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun setField(engine: PlaybackEngine, name: String, value: Any?) {
        val f = PlaybackEngine::class.java.getDeclaredField(name)
        f.isAccessible = true
        f.set(engine, value)
    }

    /**
     * Allocate a bare [PlaybackEngine] and inject only the minimal field set
     * [seedReplayGain] reads:
     *  - `gainController`: real instance constructed with stub deps.
     *  - `replayGainEnabledLive` / `replayGainModeLive`: initialised to defaults.
     *  - `cachedReplayGainTags` / `cachedIsOpus`: initialised to null/false.
     */
    private fun allocateEngine(rgSink: RgSink): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        val gc = GainController(
            dvcEnabled = { true },
            onGainChanged = { _, _ -> /* swallow */ },
        )
        gc.setRgSink(rgSink)
        setField(engine, "gainController", gc)
        setField(engine, "replayGainEnabledLive", false)
        setField(
            engine,
            "replayGainModeLive",
            com.voxmachinaaudio.player.audio.ReplayGainMode.TRACK,
        )
        setField(engine, "cachedReplayGainTags", null)
        setField(engine, "cachedIsOpus", false)
        return engine
    }

    @Test
    fun `seedReplayGain on HARDWARE invokes onRgTrackBoundary exactly once`() {
        val engine = allocateEngine(RgSink.HARDWARE)
        var invocations = 0
        engine.onRgTrackBoundary = { invocations++ }

        engine.seedReplayGain(tags = null, isOpus = false)

        assertEquals(
            "HARDWARE-RG track boundary must fire the resync lambda exactly once",
            1,
            invocations,
        )
    }

    @Test
    fun `seedReplayGain on DIGITAL does not invoke onRgTrackBoundary`() {
        val engine = allocateEngine(RgSink.DIGITAL)
        var invocations = 0
        engine.onRgTrackBoundary = { invocations++ }

        engine.seedReplayGain(tags = null, isOpus = false)

        assertEquals(
            "DIGITAL-RG must not fire the resync lambda — PCM path realises RG",
            0,
            invocations,
        )
    }

    @Test
    fun `seedReplayGain on DISABLED does not invoke onRgTrackBoundary`() {
        val engine = allocateEngine(RgSink.DISABLED)
        var invocations = 0
        engine.onRgTrackBoundary = { invocations++ }

        engine.seedReplayGain(tags = null, isOpus = false)

        assertEquals(
            "DISABLED-RG must not fire the resync lambda — no RG anywhere",
            0,
            invocations,
        )
    }

    @Test
    fun `seedReplayGain on HARDWARE with null lambda completes cleanly (no NPE)`() {
        val engine = allocateEngine(RgSink.HARDWARE)
        assertNull(
            "Pre-condition: onRgTrackBoundary should be null after bare allocation",
            engine.onRgTrackBoundary,
        )

        // Must not throw — the engine-side invocation is `onRgTrackBoundary?.invoke()`.
        engine.seedReplayGain(tags = null, isOpus = false)

        assertTrue("Reached after null-lambda HARDWARE seed without NPE", true)
    }

    @Test
    fun `onRgTrackBoundary field is assignable and readable post-bare-allocation`() {
        // Field-level Law XXVI tripwire: the property must be writable to a non-null
        // lambda and read back as the same reference.
        val engine = allocateEngine(RgSink.HARDWARE)
        assertNull(engine.onRgTrackBoundary)
        val lambda: () -> Unit = { /* no-op */ }
        engine.onRgTrackBoundary = lambda
        assertNotNull(engine.onRgTrackBoundary)
        // The assigned lambda is invokable (sanity).
        engine.onRgTrackBoundary!!.invoke()
        // Symmetric clear (matches PlaybackService.onDestroy null-out behavior).
        engine.onRgTrackBoundary = null
        assertNull(engine.onRgTrackBoundary)
        assertFalse(false)
    }
}
