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
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessProvenance
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Path-level composition proof for [PlaybackEngine.prefetchAndSeedLoudnessGain]
 * — LOUDNESS source with ample true-peak headroom (boost NOT clamped). Rite
 * of the Unbidden Level Gate 4 Veritas [P0] cure. `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §7/§8/§13 G4, INV-4.
 *
 * Companion to [PlaybackEnginePrefetchLoudnessGainClampedBoostTest] — proves
 * the negative case of the same clamp (a boost well within headroom passes
 * through unclamped), through the same real end-to-end seam. One class per
 * scenario — see that file's KDoc for the isolation rationale.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEnginePrefetchLoudnessGainUnclampedTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        AppDatabase.resetForTest()
    }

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

    /**
     * Mirrors `PlaybackService`'s production `engine.loudnessSelectionResolver`
     * closure (Remediation Wave 2 [P1] cure, item 4) — DAO read via [db],
     * fed into `GainSourceCascade.select`. See
     * [PlaybackEngine.loudnessSelectionResolver]'s own KDoc for the
     * engine→data cycle this closes and the injected-lambda convention it
     * follows.
     */
    private fun productionShapedResolver(): suspend (Long, com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags?) -> com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection? =
        { songId, tags ->
            val stored = db.loudnessMeasurementDao().findBySongId(songId)
            com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select(
                measuredLufs = stored?.integratedLufs,
                measuredTruePeakDbtp = stored?.truePeakDbtp,
                sessionTags = tags,
            )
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
        setField(engine, "loudnessSelectionResolver", productionShapedResolver())
        // Unsafe.allocateInstance bypasses property initializers — drainSwapLoudnessCache's
        // own initializer never runs, so it must be set explicitly (mirrors every other
        // field this helper already sets for the identical reason). prefetchAndSeedLoudnessGain
        // unconditionally consumes this cache (Veritas Wave 1 fixup round 2 [P1] — invalidates
        // any outstanding drain-swap prepare for the same songId), so a real, empty instance
        // is required even though this suite never exercises the drain-swap path itself.
        setField(engine, "drainSwapLoudnessCache", com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache())
        // Logis [P0] stale-landing re-check cure: prefetchAndSeedLoudnessGain's async
        // block now re-reads `queueEventBridge.queueManager.currentTrack()?.id` under
        // `queueEventBridge.queueLock` before seeding, so the lateinit bridge must be
        // a REAL object whose current track matches this suite's prefetch songId —
        // mirrors the drain-swap sibling suite's own bridge harness.
        setField(engine, "queueEventBridge", allocateBridge(currentTrackId = 8L))
        return engine
    }

    /**
     * Real [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]
     * (Unsafe-allocated, same idiom as the engine itself) with a REAL
     * [com.voxmachinaaudio.player.engine.queue.QueueManager] whose current
     * track is [currentTrackId] — required by the Logis [P0] stale-landing
     * re-check (see the note at the `queueEventBridge` setField above).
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

    private fun seedMeasurement(songId: Long, integratedLufs: Double, truePeakDbtp: Double) = runBlocking {
        db.loudnessMeasurementDao().upsert(
            LoudnessMeasurementEntity(
                songId = songId,
                fingerprint = "f-$songId",
                bitDepth = 16,
                sampleRate = 44_100,
                mimeType = "audio/flac",
                fileSize = 1_000L,
                integratedLufs = integratedLufs,
                truePeakDbtp = truePeakDbtp,
                measuredAtMs = 0L,
                provenance = LoudnessProvenance.SCANNED,
            ),
        )
    }

    @Test
    fun `LOUDNESS source with ample headroom — an unclamped boost is seeded and reflected exactly`() {
        // -20 LUFS at -18 target calls for +2 dB; -10 dBTP true peak leaves
        // 10 dB of headroom — well clear of the clamp.
        seedMeasurement(songId = 8L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val latch = CountDownLatch(1)
        val engine = allocateEngine(onGainChanged = { _, _ -> latch.countDown() })

        invokePrefetch(engine, 8L)
        assertTrue(latch.await(5, TimeUnit.SECONDS))

        assertEquals(2.0f, engine.normalizationGainDbForHvc, 0.01f)
    }
}
