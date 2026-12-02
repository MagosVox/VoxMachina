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

import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.gain.setLoudnessLinear
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Path-level composition proof for [PlaybackEngine.prefetchAndSeedLoudnessGain]
 * — `songId == 0L` short-circuits before any DAO query, for the
 * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.id]
 * non-library-caller default. Rite of the Unbidden Level Gate 4 Veritas
 * [P0] cure. `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §7/§8/§13 G4.
 *
 * No [AppDatabase] lifecycle needed here — the whole point of this test is
 * that the DAO is never even reached.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEnginePrefetchLoudnessGainZeroSongIdTest {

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

    private fun invokePrefetch(engine: PlaybackEngine, songId: Long) {
        val m = PlaybackEngine::class.java.getDeclaredMethod("prefetchAndSeedLoudnessGain", Long::class.java)
        m.isAccessible = true
        m.invoke(engine, songId)
    }

    private fun allocateEngine(onGainChanged: (Float, Float) -> Unit): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine)
        installTemperedPublisher(engine)
        // Rite of the Returned Level: selecting the sink and the source now pushes the derived factor, so the rig's own set-up
        // writes are muted; the probe counts only the events the test drives.
        var rigArmed = false
        val gc = GainController(dvcEnabled = { true }, onGainChanged = { l, r -> if (rigArmed) onGainChanged(l, r) })
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        rigArmed = true
        setField(engine, "gainController", gc)
        setField(engine, "appContext", RuntimeEnvironment.getApplication())
        setField(engine, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Default))
        setField(engine, "cachedReplayGainTags", null)
        return engine
    }

    /**
     * Real [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]
     * (Unsafe-allocated, same idiom as the engine itself) with a REAL
     * [com.voxmachinaaudio.player.engine.queue.QueueManager] whose current
     * track is [currentTrackId] — required since the Logis [P0] stale-landing
     * re-check cure: prefetchAndSeedLoudnessGain's async block re-reads
     * `queueEventBridge.queueManager.currentTrack()?.id` under
     * `queueEventBridge.queueLock` before seeding (mirrors the drain-swap
     * sibling suite's own bridge harness).
     */
    private fun allocateBridge(currentTrackId: Long): com.voxmachinaaudio.player.engine.queue.QueueEventBridge {
        val bridge = unsafe.allocateInstance(com.voxmachinaaudio.player.engine.queue.QueueEventBridge::class.java)
            as com.voxmachinaaudio.player.engine.queue.QueueEventBridge
        fun set(name: String, value: Any?) {
            val f = com.voxmachinaaudio.player.engine.queue.QueueEventBridge::class.java.getDeclaredField(name)
            f.isAccessible = true
            f.set(bridge, value)
        }
        set("passagePublishLock", Any()) // Unsafe skips initialisers; publishPassageConfig synchronizes on it
        set(
            "queueCoordinator",
            com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator(
                com.voxmachinaaudio.player.engine.queue.QueueManager(tracks = emptyList()),
            ),
        )
        set(
            "queueManager",
            com.voxmachinaaudio.player.engine.queue.QueueManager(
                tracks = listOf(
                    com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest(
                        id = currentTrackId,
                        uriString = "content://stub/$currentTrackId",
                        displayName = "Track $currentTrackId",
                    ),
                ),
            ),
        )
        // Unsafe.allocateInstance bypasses the `= Any()` initializer — set explicitly
        // or the re-check's synchronized(queueLock) throws inside the coroutine.
        set("queueLock", Any())
        return bridge
    }

    @Test
    fun `songId 0L short-circuits before any DAO query — synchronous cascade seed, no resolver`() {
        var gainChangedCalls = 0
        val engine = allocateEngine(onGainChanged = { _, _ -> gainChangedCalls++ })

        invokePrefetch(engine, 0L)
        Thread.sleep(200)

        // Gate 6 SafeDuck-parity ruling: the tagless 0L bail now seeds the
        // cascade's SafeDuck floor synchronously (one gain change from unity),
        // and the DAO/resolver is still never reached (no resolver is wired —
        // a resolver call would NPE/throw, so completing at exactly one change
        // IS the short-circuit proof).
        assertEquals("exactly the synchronous SafeDuck seed must fire for songId == 0L", 1, gainChangedCalls)
    }

    /**
     * Loudness carry-over regression pin (network feature-boundary inventory
     * [P1] cure). Before the cure, the `songId == 0L` bail left
     * [GainController.loudnessLinear] holding the PREVIOUS local track's
     * measured gain — a network (0L) track audibly inherited it for its whole
     * play. The cure (a synchronous `GainSourceCascade.select` seed at the
     * bail — Gate 6 cascade parity) makes the 0L track level from its OWN
     * tags, falling to the SafeDuck floor when tagless — the same law a
     * tagless unmeasured LOCAL track already obeys, and the same
     * per-track-recompute discipline the RG sibling carries
     * ([com.voxmachinaaudio.player.audio.ReplayGainScalar.compute],
     * recomputed unconditionally per track).
     */
    @Test
    fun `regression pin — a 0L track resets a prior local track's carried loudness gain to unity, and a later measured track re-seeds`() {
        val gc = GainController(dvcEnabled = { true }, onGainChanged = { _, _ -> })
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine)
        installTemperedPublisher(engine)
        setField(engine, "gainController", gc)
        setField(engine, "appContext", RuntimeEnvironment.getApplication())
        setField(engine, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Default))
        setField(engine, "cachedReplayGainTags", null)
        // Unsafe.allocateInstance bypasses property initializers — the nonzero-songId
        // leg below reaches drainSwapLoudnessCache.consumeOnCommit synchronously, so
        // the cache must be set explicitly (same idiom as the drain-swap sibling suite).
        setField(
            engine,
            "drainSwapLoudnessCache",
            com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache(),
        )
        // Stub resolver mirroring production's injected-lambda shape: songId=42L
        // resolves to a Measured +2 dB selection; everything else misses.
        val resolver: suspend (Long, com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags?) -> com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection? =
            { songId, _ ->
                if (songId == 42L) {
                    com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection.Measured(gainDb = 2.0f, ceilingDb = 3.0f)
                } else {
                    null
                }
            }
        setField(engine, "loudnessSelectionResolver", resolver)
        // Logis [P0] stale-landing re-check cure: the async seed now re-reads the
        // current track through the (lateinit) bridge before applying — wire a real
        // one whose current track matches the measured leg's songId.
        setField(engine, "queueEventBridge", allocateBridge(currentTrackId = 42L))

        // 1. A prior LOCAL track's seed left a non-unity scalar behind
        //    (simulates seedLoudnessGain's setLoudnessGain write).
        gc.setLoudnessLinear(0.5f)
        assertEquals(0.5f, gc.loudnessLinear, 0.0001f)

        // 2. A 0L (non-library / network) track becomes current — the bail must
        //    replace the carried gain SYNCHRONOUSLY with the cascade's answer
        //    for a tagless track: the SafeDuck floor (Gate 6 SafeDuck-parity
        //    ruling — identical to a tagless unmeasured local track).
        invokePrefetch(engine, 0L)
        val safeDuckLinear = Math.pow(10.0, -5.0 / 20.0).toFloat()
        assertEquals(
            "a 0L track must never inherit the previous track's measured gain — " +
                "a tagless stream takes the SafeDuck floor, same as tagless local",
            safeDuckLinear,
            gc.loudnessLinear,
            0.001f,
        )

        // 3. Transition back to a measured local track — the async seed must
        //    re-seed to +2 dB (linear 10^(2/20)); the reset must not wedge the
        //    seed path.
        invokePrefetch(engine, 42L)
        val expectedLinear = Math.pow(10.0, 2.0 / 20.0).toFloat()
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline &&
            Math.abs(gc.loudnessLinear - expectedLinear) > 0.001f
        ) {
            Thread.sleep(20)
        }
        assertEquals(
            "a subsequent measured track must re-seed after a 0L reset",
            expectedLinear,
            gc.loudnessLinear,
            0.001f,
        )
    }

    /**
     * Stale-landing regression pin (Logis [P0] cure — site 1 async race). The
     * EXACT interleave: a SLOW resolve for measured track 42L is launched, a
     * subsequent 0L track's SYNCHRONOUS unity reset then runs, and only THEN
     * does 42L's resolve land. Before the cure, the async block applied
     * unconditionally — reinstating 42L's stale gain (with an unsuppressed
     * HARDWARE boundary dispatch) while the 0L stream audibly played. The cure's
     * generation re-check ([PlaybackEngine.prefetchAndSeedLoudnessGain]'s
     * "Stale-landing re-check", check (a)) discards the late landing.
     *
     * Harness deliberately keeps the bridge's current track at 42L throughout —
     * the harshest configuration (the 0L stream is NOT queue-managed, so the
     * current-track re-check (b) alone would NOT catch this): the generation
     * token must kill it unassisted. HARDWARE sink + an [PlaybackEngine.onRgTrackBoundary]
     * counter pin the boundary half: the 0L reset's own unsuppressed dispatch
     * fires exactly once, and NO second dispatch ever carries 42L's stale gain.
     */
    @Test
    fun `stale-landing pin — a slow measured resolve launched before a 0L unity reset is DISCARDED when it lands after the reset`() {
        val gc = GainController(dvcEnabled = { true }, onGainChanged = { _, _ -> })
        gc.setRgSink(RgSink.HARDWARE)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine)
        installTemperedPublisher(engine)
        setField(engine, "gainController", gc)
        setField(engine, "appContext", RuntimeEnvironment.getApplication())
        setField(engine, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Default))
        setField(engine, "cachedReplayGainTags", null)
        setField(
            engine,
            "drainSwapLoudnessCache",
            com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache(),
        )
        setField(engine, "queueEventBridge", allocateBridge(currentTrackId = 42L))
        var boundaryDispatches = 0
        engine.onRgTrackBoundary = { boundaryDispatches++ }

        val resolverEntered = java.util.concurrent.CountDownLatch(1)
        val releaseResolver = java.util.concurrent.CountDownLatch(1)
        val resolverReturned = java.util.concurrent.CountDownLatch(1)
        // GATED slow resolver: 42L blocks (off the test thread, on Dispatchers.IO)
        // until the test releases it — simulating a slow DAO read still in flight
        // when the 0L track's synchronous unity reset runs.
        val gatedResolver: suspend (Long, com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags?) -> com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection? =
            { songId, _ ->
                if (songId == 42L) {
                    resolverEntered.countDown()
                    releaseResolver.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    resolverReturned.countDown()
                    com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection.Measured(gainDb = 2.0f, ceilingDb = 3.0f)
                } else {
                    null
                }
            }
        setField(engine, "loudnessSelectionResolver", gatedResolver)

        // A prior local track's seed left a non-unity scalar behind.
        gc.setLoudnessLinear(0.5f)

        // 1. Prefetch for measured 42L launches; its resolve is gated (in flight).
        invokePrefetch(engine, 42L)
        assertTrue("gated resolver must be entered for 42L", resolverEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

        // 2. A 0L track becomes current — synchronous SafeDuck seed (Gate 6
        //    SafeDuck-parity ruling), with its own (legitimate, unsuppressed)
        //    HARDWARE boundary dispatch.
        invokePrefetch(engine, 0L)
        val safeDuckLinear = Math.pow(10.0, -5.0 / 20.0).toFloat()
        assertEquals(safeDuckLinear, gc.loudnessLinear, 0.001f)
        assertEquals("the 0L seed's own boundary dispatch fires exactly once", 1, boundaryDispatches)

        // 3. Release the gate — 42L's stale resolve now lands AFTER the reset.
        //    The generation re-check must discard it silently.
        releaseResolver.countDown()
        assertTrue(resolverReturned.await(5, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(300)

        assertEquals(
            "the stale 42L seed must NOT be reinstated over the 0L seed — gain remains SafeDuck",
            safeDuckLinear,
            gc.loudnessLinear,
            0.001f,
        )
        assertEquals(
            "no boundary dispatch may carry 42L's stale gain after the reset",
            1,
            boundaryDispatches,
        )
    }
}
