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
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Path-level composition proof for [PlaybackEngine.prefetchAndSeedLoudnessGain]
 * — scenario (a): default REPLAYGAIN source, Rite of the Unbidden Level Gate 4
 * Veritas [P0] cure. `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §7/§8/§13 G4.
 *
 * **Split into one class per scenario (house precedent:
 * [com.voxmachinaaudio.player.ui.viewmodel.StableAnchorRecoveryHappyPathWiringTest]'s
 * own documented "ONE-test-per-class" discipline)** — the process-singleton
 * [AppDatabase] combined with this method's own genuine background-thread
 * `scope.launch(Dispatchers.IO)` dispatch does not tolerate multiple
 * `@Test` methods sharing one Robolectric-hosted JVM fork safely (a cold
 * cross-method connection-pool race surfaced when this was drafted as one
 * multi-method class — matches the precedent's own documented rationale
 * exactly).
 *
 * Drives the REAL apply chain: real [GainController], real
 * [com.voxmachinaaudio.player.data.loudness.GainSourceCascade], real
 * in-Robolectric-backed [AppDatabase]. [PlaybackEngine] itself is allocated
 * via [Unsafe.allocateInstance] (cannot be constructed without a real
 * Android `Context` — mirrors [PlaybackEngineRgTrackBoundaryTest] /
 * [PlaybackEngineHvcRingBufferTest]'s own identical pinning strategy) with
 * only the minimal field set [PlaybackEngine.prefetchAndSeedLoudnessGain]
 * reads injected.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEnginePrefetchLoudnessGainReplayGainNoOpTest {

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

    private fun allocateEngine(
        normalizationSource: NormalizationSource,
        onGainChanged: (Float, Float) -> Unit = { _, _ -> },
    ): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine)
        installTemperedPublisher(engine)
        // Rite of the Returned Level: selecting the sink and the source now pushes the derived factor, so the rig's own set-up
        // writes are muted; the probe counts only the events the test drives.
        var rigArmed = false
        val gc = GainController(dvcEnabled = { true }, onGainChanged = { l, r -> if (rigArmed) onGainChanged(l, r) })
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(normalizationSource)
        rigArmed = true
        setField(engine, "gainController", gc)
        setField(engine, "appContext", RuntimeEnvironment.getApplication())
        setField(engine, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Default))
        setField(engine, "cachedReplayGainTags", null)
        // Unsafe.allocateInstance bypasses property initializers — drainSwapLoudnessCache's
        // own initializer never runs, so it must be set explicitly (mirrors every other
        // field this helper already sets for the identical reason). Not reached under
        // REPLAYGAIN today (prefetchAndSeedLoudnessGain's LOUDNESS guard short-circuits
        // first), but set defensively so this helper stays correct if a future case in
        // this file exercises LOUDNESS.
        setField(engine, "drainSwapLoudnessCache", com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache())
        return engine
    }

    @Test
    fun `default REPLAYGAIN source — prefetch never invokes onGainChanged, normalizationGainDbForHvc equals replayGainDb`() {
        var gainChangedCalls = 0
        val engine = allocateEngine(
            normalizationSource = NormalizationSource.REPLAYGAIN,
            onGainChanged = { _, _ -> gainChangedCalls++ },
        )

        invokePrefetch(engine, 42L)
        // Guarded no-op: normalizationSource != LOUDNESS short-circuits BEFORE
        // any coroutine is launched — a synchronous return, no async work to
        // await. A bounded sleep proves absence rather than a race-prone
        // zero-wait assertion.
        Thread.sleep(200)

        assertEquals(
            "prefetchAndSeedLoudnessGain must be a structural no-op when normalizationSource != LOUDNESS",
            0,
            gainChangedCalls,
        )
        // Remediation Wave 2 [P2] cure (item 7): PlaybackEngine.replayGainDbForHvc
        // was retired (zero production readers post-G4 — normalizationGainDbForHvc
        // superseded it everywhere; single-derivation law). Read the underlying
        // GainController.replayGainDb directly via reflection instead of the
        // retired engine-level accessor — same underlying value this assertion
        // always compared against.
        val gc = PlaybackEngine::class.java.getDeclaredField("gainController").apply { isAccessible = true }.get(engine)
            as GainController
        assertEquals(
            "normalizationGainDbForHvc must equal replayGainDb byte-for-byte while source=REPLAYGAIN",
            gc.replayGainDb,
            engine.normalizationGainDbForHvc,
            0.0f,
        )
    }
}
