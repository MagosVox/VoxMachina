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
 * — scenario (b): LOUDNESS selected, seeded value is the true-peak-CLAMPED
 * measured gain. Rite of the Unbidden Level Gate 4 Veritas [P0] cure.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §7/§8/§13 G4,
 * INV-4.
 *
 * **One class per scenario** — see
 * [PlaybackEnginePrefetchLoudnessGainReplayGainNoOpTest]'s KDoc for the full
 * rationale (house precedent:
 * [com.voxmachinaaudio.player.ui.viewmodel.StableAnchorRecoveryHappyPathWiringTest]).
 *
 * Proves the SAME P0 counterexample [com.voxmachinaaudio.player.data.loudness.GainSourceCascadeTest]
 * proves in isolation (−30 LUFS / −0.5 dBTP → +12 dB called for → capped at
 * +0.5 dB), now end-to-end through the real [PlaybackEngine] seam: real
 * [GainController], real cascade, real Room row.
 *
 * **Remediation Wave 2 [P1] cure (item 4) — resolver injection.** The DAO
 * read + `GainSourceCascade.select` call now lives behind
 * [PlaybackEngine.loudnessSelectionResolver] rather than a hardcoded
 * `AppDatabase.getInstance` call inside `prefetchAndSeedLoudnessGain` itself
 * — see that property's own KDoc for the engine→data cycle this closes.
 * [allocateEngine] injects a resolver mirroring `PlaybackService`'s
 * production closure shape (DAO read against the SAME real [db] this
 * suite's `@Before`/`@After` already manage, fed into the cascade) —
 * this test's assertions are otherwise unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEnginePrefetchLoudnessGainClampedBoostTest {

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

    private fun allocateEngine(
        onGainChanged: (Float, Float) -> Unit,
    ): Pair<PlaybackEngine, GainController> {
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
        setField(engine, "queueEventBridge", allocateBridge(currentTrackId = 7L))
        return engine to gc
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
    fun `LOUDNESS source — seeded value is the true-peak-clamped measured gain, reflected in computeLinearGain and normalizationGainDbForHvc`() {
        // -30 LUFS at the ratified -18 target calls for +12 dB; -0.5 dBTP
        // true peak leaves only 0.5 dB headroom — the P0 counterexample.
        seedMeasurement(songId = 7L, integratedLufs = -30.0, truePeakDbtp = -0.5)
        val latch = CountDownLatch(1)
        val (engine, gc) = allocateEngine(onGainChanged = { _, _ -> latch.countDown() })

        invokePrefetch(engine, 7L)
        assertTrue("seed must complete within the bounded wait", latch.await(5, TimeUnit.SECONDS))

        val expectedLinear = Math.pow(10.0, 0.5 / 20.0).toFloat() // +0.5 dB clamped boost
        val (left, right) = gc.computeLinearGain()
        assertEquals("computeLinearGain must reflect the clamped +0.5 dB boost", expectedLinear, left, 0.001f)
        assertEquals(expectedLinear, right, 0.001f)
        // Rite of the Returned Level (L2, ASSERTION MEANING CHANGED): the HVC accessor is the HARDWARE arm, whose bound is the
        // Feature Unit's, not the file's peak. With no DAC range in hand it carries no bound, so the +12 dB want is stated whole
        // (the file's peak ceiling bounds nothing on the unit)...
        assertEquals(
            "HARDWARE arm without a DAC range: the want, unbounded by the file's peak",
            12.0f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )
        // ...and with the DAC's range the unit's own bound applies: a setpoint of -0.5 dB leaves 0.5 dB to unity, so the
        // commanded normalization is the same clamped +0.5 dB this test originally pinned (the unit is never lifted above unity).
        installUsbRange(engine, com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange(usableMinDb = -60f, maxDb = 0f, resDb = 0.5f))
        gc.setHvcVolumeDb(-0.5f)
        assertEquals(
            "normalizationGainDbForHvc is bounded by the unit: headroom to unity",
            0.5f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )
    }
}
