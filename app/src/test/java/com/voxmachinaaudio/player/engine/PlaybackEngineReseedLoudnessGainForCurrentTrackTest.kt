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
import com.voxmachinaaudio.player.engine.gain.setLoudnessLinear
import com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * Composition proof for the Rite of the Immediate Level, Option A (rev3) —
 * `memory/proposed/campaign_rite_of_the_immediate_level.md` §6. Mirrors
 * [PlaybackEnginePrefetchLoudnessGainDrainSwapTest]'s harness exactly:
 * [PlaybackEngine] and [QueueEventBridge] are both Unsafe-allocated (bypassing
 * their constructors — both transitively require Android/native handles this
 * JVM/Robolectric tier cannot supply), with a REAL [PlaybackQueueCoordinator],
 * [QueueManager], and [GainController] wired onto the allocated instance so
 * [PlaybackEngine.reseedLoudnessGainForCurrentTrack]'s
 * `synchronized(queueEventBridge.queueLock)` reads and [GainController] gain
 * pushes are genuine, not mocked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEngineReseedLoudnessGainForCurrentTrackTest {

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

    private fun setField(target: Any, klass: Class<*>, name: String, value: Any?) {
        val f = klass.getDeclaredField(name)
        f.isAccessible = true
        f.set(target, value)
    }

    private fun getField(target: Any, klass: Class<*>, name: String): Any? {
        val f = klass.getDeclaredField(name)
        f.isAccessible = true
        return f.get(target)
    }

    private fun allocateBridgeWithCoordinatorAndQueue(currentTrack: OneFilePlaybackRequest?): QueueEventBridge {
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        val coordinator = PlaybackQueueCoordinator(QueueManager(tracks = emptyList()))
        setField(bridge, QueueEventBridge::class.java, "queueCoordinator", coordinator)
        val queueManager = if (currentTrack != null) {
            QueueManager(tracks = listOf(currentTrack))
        } else {
            QueueManager(tracks = emptyList())
        }
        setField(bridge, QueueEventBridge::class.java, "queueManager", queueManager)
        setField(bridge, QueueEventBridge::class.java, "queueLock", Any())
        setField(bridge, QueueEventBridge::class.java, "passagePublishLock", Any())
        return bridge
    }

    /**
     * Mirrors `PlaybackService`'s production `engine.loudnessSelectionResolver` closure —
     * DAO read via [db], fed into `GainSourceCascade.select`.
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
        currentTrack: OneFilePlaybackRequest?,
        normalizationSource: NormalizationSource = NormalizationSource.LOUDNESS,
        rgSink: RgSink = RgSink.DIGITAL,
        resolver: (suspend (Long, com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags?) -> com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection?)? = productionShapedResolver(),
        cachedTags: com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags? = null,
    ): Pair<PlaybackEngine, QueueEventBridge> {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine)
        installTemperedPublisher(engine)
        // Rite of the Returned Level: selecting the sink and the source now pushes the derived factor, so the rig's own set-up
        // writes are muted; the probe counts only the events the test drives.
        var rigArmed = false
        val gc = GainController(dvcEnabled = { true }, onGainChanged = { l, r -> if (rigArmed) onGainChanged(l, r) })
        gc.setRgSink(rgSink)
        gc.setNormalizationSource(normalizationSource)
        rigArmed = true
        setField(engine, PlaybackEngine::class.java, "gainController", gc)
        setField(engine, PlaybackEngine::class.java, "appContext", RuntimeEnvironment.getApplication())
        setField(engine, PlaybackEngine::class.java, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Default))
        setField(engine, PlaybackEngine::class.java, "cachedReplayGainTags", cachedTags)
        setField(engine, PlaybackEngine::class.java, "loudnessSelectionResolver", resolver)
        setField(
            engine,
            PlaybackEngine::class.java,
            "drainSwapLoudnessCache",
            com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache(),
        )
        val bridge = allocateBridgeWithCoordinatorAndQueue(currentTrack)
        setField(engine, PlaybackEngine::class.java, "queueEventBridge", bridge)
        return engine to bridge
    }

    private fun request(id: Long) = OneFilePlaybackRequest(
        id = id,
        uriString = "content://stub/$id",
        displayName = "Track $id",
    )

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

    /**
     * [PlaybackEngine.reseedLoudnessGainForCurrentTrack] is `internal` — Kotlin mangles
     * internal members' JVM names with a `-<hash>` suffix, so a bare
     * `getDeclaredMethod("reseedLoudnessGainForCurrentTrack")` does not resolve. Look it
     * up by name-prefix among the class's own declared methods instead (mirrors how the
     * house handles reflection onto `internal` members elsewhere — `private` members,
     * like `prefetchAndSeedLoudnessGain`, are NOT mangled and resolve with a bare name).
     */
    private fun reseedMethod() =
        PlaybackEngine::class.java.declaredMethods
            .first { it.name.startsWith("reseedLoudnessGainForCurrentTrack") }
            .apply { isAccessible = true }

    private fun invokeReseed(engine: PlaybackEngine) {
        reseedMethod().invoke(engine)
    }

    // =========================================================================
    // 1. DIGITAL flip immediacy — core proof.
    // =========================================================================

    @Test
    fun `flip-to-LOUDNESS mid-track reseeds loudnessLinear from the current track's measurement`() {
        // -20 LUFS at -18 target calls for +2 dB.
        seedMeasurement(songId = 42L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val latch = CountDownLatch(1)
        val (engine, _) = allocateEngine(
            onGainChanged = { _, _ -> latch.countDown() },
            currentTrack = request(42L),
        )

        invokeReseed(engine)

        assertTrue("the async reseed must land within the grace window", latch.await(5, TimeUnit.SECONDS))
        assertEquals(2.0f, engine.normalizationGainDbForHvc, 0.01f)
    }

    // =========================================================================
    // 2. HARDWARE-sink flip — late correction fires on change, not on no-change.
    // =========================================================================

    @Test
    fun `HARDWARE sink flip fires onLoudnessLateSeedCorrection when the reseed changes the applied value`() {
        seedMeasurement(songId = 42L, integratedLufs = -20.0, truePeakDbtp = -10.0) // +2dB
        val latch = CountDownLatch(1)
        val (engine, _) = allocateEngine(
            onGainChanged = { _, _ -> latch.countDown() },
            currentTrack = request(42L),
            rgSink = RgSink.HARDWARE,
        )
        val correctionFired = CountDownLatch(1)
        engine.onLoudnessLateSeedCorrection = { correctionFired.countDown() }

        invokeReseed(engine)

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        assertTrue(
            "the late correction must fire — loudnessDb changed from unity(0dB) to +2dB under HARDWARE",
            correctionFired.await(5, TimeUnit.SECONDS),
        )
    }

    @Test
    fun `HARDWARE sink flip does NOT fire onLoudnessLateSeedCorrection when the reseed does not change the value`() {
        // 0.0 dB target: -18 LUFS measured at -18 target => 0dB adjustment (matches the
        // GainController's own unity default, so previousDb == loudnessDb after the seed).
        seedMeasurement(songId = 42L, integratedLufs = -18.0, truePeakDbtp = -10.0)
        val latch = CountDownLatch(1)
        val (engine, _) = allocateEngine(
            onGainChanged = { _, _ -> latch.countDown() },
            currentTrack = request(42L),
            rgSink = RgSink.HARDWARE,
        )
        var correctionFired = false
        engine.onLoudnessLateSeedCorrection = { correctionFired = true }

        invokeReseed(engine)

        assertTrue(latch.await(5, TimeUnit.SECONDS))
        Thread.sleep(200)
        assertFalse(
            "no late correction when previousDb == loudnessDb (change-detected)",
            correctionFired,
        )
    }

    // =========================================================================
    // 3. INV-IL-3 / INV-3 — no-op when source != LOUDNESS.
    // =========================================================================

    @Test
    fun `no-op when normalizationSource is not LOUDNESS`() {
        seedMeasurement(songId = 42L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val latch = CountDownLatch(1)
        val (engine, _) = allocateEngine(
            onGainChanged = { _, _ -> latch.countDown() },
            currentTrack = request(42L),
            normalizationSource = NormalizationSource.REPLAYGAIN,
        )
        var correctionFired = false
        engine.onLoudnessLateSeedCorrection = { correctionFired = true }

        invokeReseed(engine)

        assertFalse(
            "no seed callback must fire under REPLAYGAIN",
            latch.await(300, TimeUnit.MILLISECONDS),
        )
        assertFalse(correctionFired)
    }

    // =========================================================================
    // 4. INV-IL-7 — null current track guard / songId==0L cascade seed.
    // =========================================================================

    @Test
    fun `no-op with no crash and no DAO query when the queue has no current track`() {
        val latch = CountDownLatch(1)
        val (engine, _) = allocateEngine(
            onGainChanged = { _, _ -> latch.countDown() },
            currentTrack = null,
        )

        invokeReseed(engine)

        assertFalse(
            "empty queue must never reach the seed",
            latch.await(300, TimeUnit.MILLISECONDS),
        )
    }

    /**
     * Loudness carry-over regression pin (network feature-boundary inventory
     * [P1] cure, re-authored under the Gate 6 cascade-parity mechanical cure —
     * the flip-to-LOUDNESS half, third 0L site). When the CURRENT track is the
     * 0L non-library sentinel (e.g. a network stream), whatever loudnessLinear
     * holds is a prior local track's stale seed — the flip must re-level
     * SYNCHRONOUSLY from the cascade, never audibly apply the carry-over and
     * never park the stream at unity while its tagless local siblings duck:
     * tagless takes the SafeDuck floor (-5 dB), a tag-carrying stream takes
     * its own tag-bootstrap gain — identical to a local unmeasured track.
     */
    @Test
    fun `flip-to-LOUDNESS while a tagless 0L track is current replaces a prior track's carried gain with the SafeDuck floor`() {
        val (engine, _) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = request(0L),
        )
        val gc = getField(engine, PlaybackEngine::class.java, "gainController")
            as com.voxmachinaaudio.player.engine.gain.GainController
        // A prior LOCAL track's seed left a non-unity scalar behind.
        gc.setLoudnessLinear(0.5f)

        invokeReseed(engine)

        // SafeDuck = -5 dB => linear 10^(-5/20) = 10^(-0.25).
        val safeDuckLinear = Math.pow(10.0, -0.25).toFloat()
        assertEquals(
            "the flip must replace the carried gain with the cascade's SafeDuck floor for a " +
                "tagless 0L current track — never a stale carry-over, never unity parity-break",
            safeDuckLinear,
            gc.loudnessLinear,
            0.0001f,
        )
        assertEquals(-5.0f, gc.loudnessDb, 0.001f)
    }

    @Test
    fun `flip-to-LOUDNESS while a tag-carrying 0L track is current seeds its own tag-bootstrap gain`() {
        val (engine, _) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = request(0L),
            // A -3 dB cut needs no peak to apply (boosts are peak-gated, cuts never are).
            cachedTags = com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags(
                trackGainDb = -3.0f,
                albumGainDb = null,
                trackPeakLinear = null,
                albumPeakLinear = null,
            ),
        )
        val gc = getField(engine, PlaybackEngine::class.java, "gainController")
            as com.voxmachinaaudio.player.engine.gain.GainController
        // A prior LOCAL track's seed left a non-unity scalar behind.
        gc.setLoudnessLinear(0.5f)

        invokeReseed(engine)

        assertEquals(
            "the flip must seed the 0L track's OWN tag-bootstrap gain (-3 dB), not unity " +
                "and not the SafeDuck floor",
            -3.0f,
            gc.loudnessDb,
            0.001f,
        )
    }

    /**
     * Stale-boundary regression pin (Logis [P0] cure — site 3; re-authored
     * under the Gate 6 cascade-parity cure). The normalizationSourceFlow
     * collector's SYNCHRONOUS
     * `dispatchHvcResyncCoalesced("normalization-source-toggle")` fires BEFORE
     * this reseed runs, reading the stale PRE-seed loudnessDb — and before
     * the cure, the 0L branch's suppressed seed issued no correction, so
     * under HARDWARE the FU held the prior track's dB indefinitely. The cure
     * gives the 0L branch the same change-detected
     * [PlaybackEngine.onLoudnessLateSeedCorrection] follow-up the non-0L
     * branch's async tail already carries — a LATER-generation
     * "loudness-late-seed" dispatch that wins the collector's coalescing gate.
     */
    @Test
    fun `HARDWARE flip with a 0L current track fires onLoudnessLateSeedCorrection when the cascade seed changes the value`() {
        val (engine, _) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = request(0L),
            rgSink = RgSink.HARDWARE,
        )
        val gc = getField(engine, PlaybackEngine::class.java, "gainController")
            as com.voxmachinaaudio.player.engine.gain.GainController
        var correctionFired = 0
        engine.onLoudnessLateSeedCorrection = { correctionFired++ }
        // A prior LOCAL track's seed left a non-unity scalar behind (0.5 linear ≈ -6.02 dB;
        // the tagless cascade's SafeDuck floor is -5 dB — a real change the FU must learn).
        gc.setLoudnessLinear(0.5f)

        invokeReseed(engine)

        // The 0L branch is fully synchronous — no grace window needed.
        assertEquals(
            "the correction must fire exactly once — the toggle dispatch already read the " +
                "stale pre-seed dB, and only this later-generation dispatch converges the FU",
            1,
            correctionFired,
        )
        assertEquals(
            "hardware-facing loudness dB must read the SafeDuck floor (-5 dB) after the seed",
            -5.0f,
            gc.loudnessDb,
            0.001f,
        )
        assertEquals(Math.pow(10.0, -0.25).toFloat(), gc.loudnessLinear, 0.0001f)
    }

    /**
     * Change-gating half of the same pin: a scalar already holding the
     * cascade's answer (the SafeDuck floor here — tagless) sees no dB change
     * from the seed, so no correction dispatch may fire (mirrors the non-0L
     * branch's own no-change test above).
     */
    @Test
    fun `HARDWARE flip with a 0L current track does NOT fire onLoudnessLateSeedCorrection when already at the cascade's value`() {
        val (engine, _) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = request(0L),
            rgSink = RgSink.HARDWARE,
        )
        val gc = getField(engine, PlaybackEngine::class.java, "gainController")
            as com.voxmachinaaudio.player.engine.gain.GainController
        // Already at the tagless cascade's own answer: the SafeDuck floor.
        gc.setLoudnessLinear(Math.pow(10.0, -0.25).toFloat())
        var correctionFired = false
        engine.onLoudnessLateSeedCorrection = { correctionFired = true }

        invokeReseed(engine)

        assertFalse(
            "no correction when the seed does not change the value (already at SafeDuck)",
            correctionFired,
        )
    }

    // =========================================================================
    // 5. INV-IL-9 — mid-hop boundary re-check; track advances during the IO hop.
    // =========================================================================

    @Test
    fun `mid-hop track advance between flip-time capture and resolver landing SKIPS the seed`() {
        // Track A (42L) is current at flip time; the resolver is slow (gated on a
        // latch we hold open), and by the time it lands the REAL QueueManager's
        // current track has moved on to B (99L) — the reseed must not apply A's
        // value onto B.
        seedMeasurement(songId = 42L, integratedLufs = -20.0, truePeakDbtp = -10.0) // +2dB, would wrongly land on B if unguarded
        seedMeasurement(songId = 99L, integratedLufs = -18.0, truePeakDbtp = -10.0) // 0dB — B's own true value

        val resolverEntered = CountDownLatch(1)
        val releaseResolver = CountDownLatch(1)
        val gainChanged = CountDownLatch(1)

        val gatedResolver: suspend (Long, com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags?) -> com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection? =
            { songId, tags ->
                resolverEntered.countDown()
                // Block this coroutine (on Dispatchers.IO, off the test thread) until the
                // test has advanced the queue's current track — simulates the IO hop
                // taking long enough for a natural track boundary to land inside it.
                releaseResolver.await(5, TimeUnit.SECONDS)
                val stored = db.loudnessMeasurementDao().findBySongId(songId)
                com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select(
                    measuredLufs = stored?.integratedLufs,
                    measuredTruePeakDbtp = stored?.truePeakDbtp,
                    sessionTags = tags,
                )
            }

        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> gainChanged.countDown() },
            currentTrack = request(42L),
            resolver = gatedResolver,
        )

        invokeReseed(engine)
        assertTrue("resolver must be entered (captured songId=42)", resolverEntered.await(5, TimeUnit.SECONDS))

        // Advance the SAME real QueueManager to track B (99L) while the resolver is
        // still gated — the natural-boundary "owns the seed" scenario INV-IL-9 guards.
        bridge.queueManager.addTrack(request(99L))
        bridge.queueManager.jumpTo(1)

        // Release the resolver — it now lands with songId=42's Selection, but the
        // mid-hop re-check must find current track == 99L != 42L and skip the seed.
        releaseResolver.countDown()

        assertFalse(
            "the seed must be SKIPPED — a mid-hop boundary re-check must never apply " +
                "the outgoing track's (42L) value onto the now-current track (99L)",
            gainChanged.await(1, TimeUnit.SECONDS),
        )
    }

    // =========================================================================
    // 6. INV-IL-8 — arity preservation is asserted by the EXISTING 7 reflection
    // tests (PlaybackEnginePrefetchLoudnessGain*Test) continuing to resolve
    // getDeclaredMethod("prefetchAndSeedLoudnessGain", Long::class.java). This
    // suite adds a direct confirmation that the single-arg overload still
    // resolves distinctly from the new no-arg method.
    // =========================================================================

    @Test
    fun `prefetchAndSeedLoudnessGain single-Long-arg reflection lookup still resolves — arity untouched`() {
        val m = PlaybackEngine::class.java.getDeclaredMethod(
            "prefetchAndSeedLoudnessGain",
            Long::class.java,
        )
        assertEquals(1, m.parameterCount)
        assertEquals(Long::class.java, m.parameterTypes[0])

        val reseed = reseedMethod()
        assertEquals(0, reseed.parameterCount)
    }
}
