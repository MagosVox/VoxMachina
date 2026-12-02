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

package com.voxmachinaaudio.player.persistence

import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.installTemperedPublisher
import com.voxmachinaaudio.player.engine.installUsbRange
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.gain.setLoudnessLinear
import sun.misc.Unsafe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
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

/**
 * [LoudnessAcquisitionPreferenceStore] — Rite of the Unbidden Level, Gate 5.
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §6.7, §9.1, §9.3,
 * §13 G5.
 *
 * Real DataStore round-trip under Robolectric (composition-test discipline —
 * campaign law: "composition tests RUN assembled machinery").
 *
 * **Per-test isolation via [LoudnessAcquisitionPreferenceStore.clearAllForTest]
 * (Fabricator fixup — a real cross-test leak this suite's own first run
 * surfaced).** `preferencesDataStore`'s underlying file is a `Context`-scoped
 * singleton that Robolectric does NOT wipe between `@Test` methods within the
 * same class run — a "defaults are all OFF" assertion running AFTER a sibling
 * test's write left stale `true` values observed as false "defaults." Cleared
 * explicitly in `@Before`, mirroring [com.voxmachinaaudio.player.data.db.AppDatabase.resetForTest]'s
 * own test-isolation convention for a different persistence layer.
 *
 * **Per-test [CoroutineScope] cancellation in [tearDown] (Veritas [P2]
 * flake fixup, named not re-run-into-green).** Each [newStore] call
 * constructs a fresh `SharingStarted.Eagerly`-backed instance — the
 * `Eagerly` collectors it starts keep running (and keep the underlying
 * DataStore flow subscribed) past the end of the `@Test` method unless the
 * scope that launched them is explicitly cancelled. An orphaned collector
 * from one test racing a later test's own write/read on the SAME shared
 * DataStore file was an observed source of flake; every test-constructed
 * scope is now tracked and cancelled here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LoudnessAcquisitionPreferenceStoreTest {

    private val testScopeJobs = mutableListOf<Job>()

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        runBlocking { LoudnessAcquisitionPreferenceStore.clearAllForTest(RuntimeEnvironment.getApplication()) }
    }

    @After
    fun tearDown() {
        testScopeJobs.forEach { it.cancel() }
        testScopeJobs.clear()
        Dispatchers.resetMain()
    }

    private fun newStore(): LoudnessAcquisitionPreferenceStore {
        val context = RuntimeEnvironment.getApplication()
        val job = SupervisorJob()
        testScopeJobs += job
        val scope = CoroutineScope(UnconfinedTestDispatcher() + job)
        return LoudnessAcquisitionPreferenceStore(context, scope)
    }

    private val unsafe: Unsafe by lazy {
        val f = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    /**
     * Allocate a minimal [PlaybackEngine] with only its [GainController] field
     * injected — enough to exercise [PlaybackEngine.normalizationGainDbForHvc],
     * whose getter reads ONLY `gainController`. `PlaybackEngine` cannot be
     * constructed without a real Android `Context`, so `Unsafe.allocateInstance`
     * (bypassing constructor + property initializers) is the established house
     * pinning strategy — mirrors `PlaybackEnginePrefetchLoudnessGain*Test` /
     * `PlaybackEngineRgTrackBoundaryTest`.
     */
    private fun allocateEngineWith(gc: GainController): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine)
        installTemperedPublisher(engine)
        val f = PlaybackEngine::class.java.getDeclaredField("gainController")
        f.isAccessible = true
        f.set(engine, gc)
        return engine
    }

    @Test
    fun `defaults are all OFF — opt-in per §6_7 Regent ruling`() = runBlocking {
        val store = newStore()
        assertFalse("acquisitionEnabled must default OFF (§6.7: never runs unbidden)", store.acquisitionEnabled.value)
        assertFalse("fullSpeedEnabled must default OFF", store.fullSpeedEnabled.value)
        assertFalse("consentAcknowledged must default false pre-first-flip", store.consentAcknowledged.value)
    }

    @Test
    fun `setAcquisitionEnabled persists independently of consent`() = runBlocking {
        val store = newStore()
        store.setAcquisitionEnabled(true)
        assertTrue(store.acquisitionEnabled.value)
        assertFalse("setAcquisitionEnabled alone must not record consent", store.consentAcknowledged.value)
    }

    @Test
    fun `setFullSpeedEnabled persists independently of acquisitionEnabled`() = runBlocking {
        val store = newStore()
        store.setFullSpeedEnabled(true)
        assertTrue(store.fullSpeedEnabled.value)
        assertFalse("full-speed alone must not imply acquisition is enabled", store.acquisitionEnabled.value)
    }

    @Test
    fun `acceptConsentAndEnableAcquisition sets BOTH flags atomically`() = runBlocking {
        val store = newStore()
        store.acceptConsentAndEnableAcquisition()
        assertTrue("consent must be recorded", store.consentAcknowledged.value)
        assertTrue("acquisition must be enabled by the same consent action (§6.7: Accept -> acquisition enabled + LN active immediately)", store.acquisitionEnabled.value)
    }

    @Test
    fun `readFullSpeedEnabledOnce reads the SAME persisted value the instance-level StateFlow would, without needing a live scope`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        assertFalse(LoudnessAcquisitionPreferenceStore.readFullSpeedEnabledOnce(context))

        val store = newStore()
        store.setFullSpeedEnabled(true)

        assertTrue(
            "the one-shot reader must observe a write made through the instance-level store",
            LoudnessAcquisitionPreferenceStore.readFullSpeedEnabledOnce(context),
        )
    }

    @Test
    fun `readAcquisitionEnabledOnce reads the SAME persisted value the instance-level StateFlow would, without needing a live scope`() = runBlocking {
        // Authoritative-disable cure (Regent field-caught: "the stop needs
        // to be a stop") — BackfillWorker.doWork's own one-shot reader,
        // mirroring readFullSpeedEnabledOnce's test shape exactly.
        val context = RuntimeEnvironment.getApplication()
        assertFalse(LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce(context))

        val store = newStore()
        store.setAcquisitionEnabled(true)

        assertTrue(
            "the one-shot reader must observe a write made through the instance-level store",
            LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce(context),
        )

        store.setAcquisitionEnabled(false)

        assertFalse(
            "the one-shot reader must observe a subsequent disable write too",
            LoudnessAcquisitionPreferenceStore.readAcquisitionEnabledOnce(context),
        )
    }

    @Test
    fun `disabling acquisition after consent does not clear the consent flag — no re-consent on re-enable`() = runBlocking {
        val store = newStore()
        store.acceptConsentAndEnableAcquisition()
        store.setAcquisitionEnabled(false)

        assertFalse(store.acquisitionEnabled.value)
        assertTrue("consent must survive a later kill-switch disable (§6.7: switches independent after consent)", store.consentAcknowledged.value)

        store.setAcquisitionEnabled(true)
        assertTrue(store.acquisitionEnabled.value)
        assertTrue(store.consentAcknowledged.value)
    }

    // =========================================================================
    // Veritas [P0] fixup — NormalizationSource process-restart persistence.
    // "Simulated restart" = a FRESH store/reader instance against the SAME
    // underlying DataStore file (no shared in-memory state carried over) —
    // the closest a JVM/Robolectric unit test can come to a real process
    // death without an actual process boundary.
    // =========================================================================

    @Test
    fun `normalizationSource defaults to REPLAYGAIN for a legacy install with no persisted key`() = runBlocking {
        val store = newStore()
        assertEquals(
            "a never-flipped / pre-fixup install must resolve to the SAME default GainController's own in-memory field carries",
            NormalizationSource.REPLAYGAIN,
            store.normalizationSource.value,
        )
    }

    @Test
    fun `readNormalizationSourceOnce defaults to REPLAYGAIN with no persisted key — no live scope needed`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(NormalizationSource.REPLAYGAIN, LoudnessAcquisitionPreferenceStore.readNormalizationSourceOnce(context))
    }

    @Test
    fun `setNormalizationSource persists LOUDNESS — a FRESH store instance (simulated restart) observes it`() = runBlocking {
        val firstProcessStore = newStore()
        firstProcessStore.setNormalizationSource(NormalizationSource.LOUDNESS)

        // Simulated restart: read via readNormalizationSourceOnce — the SAME
        // one-shot suspend reader PlaybackService.onCreate actually calls on
        // a real process restart — rather than constructing a second
        // `stateIn`-backed store and racing its Eagerly-shared StateFlow's
        // first real collection against this assertion (a genuine race this
        // suite's own first run surfaced: a fresh `stateIn(..., Eagerly,
        // initial)` seeds `.value` with `initial` at construction and only
        // asynchronously catches up to the persisted value, even under
        // UnconfinedTestDispatcher — `.first()` on a StateFlow does not
        // reliably wait for that catch-up either, since StateFlow is
        // conflated and `.first()` may return whatever `.value` already
        // holds). `readNormalizationSourceOnce` has no such race: it is a
        // single cold read straight off the DataStore file, exactly what a
        // freshly-started process actually does.
        assertEquals(
            "LOUDNESS must survive a simulated restart — this is the exact Juris counterexample the fixup closes",
            NormalizationSource.LOUDNESS,
            LoudnessAcquisitionPreferenceStore.readNormalizationSourceOnce(RuntimeEnvironment.getApplication()),
        )
    }

    @Test
    fun `readNormalizationSourceOnce observes a persisted LOUDNESS write — the real PlaybackService_onCreate reader shape`() = runBlocking {
        val store = newStore()
        store.setNormalizationSource(NormalizationSource.LOUDNESS)

        val context = RuntimeEnvironment.getApplication()
        assertEquals(
            "the one-shot reader (PlaybackService.onCreate's actual re-application call) must observe the persisted write",
            NormalizationSource.LOUDNESS,
            LoudnessAcquisitionPreferenceStore.readNormalizationSourceOnce(context),
        )
    }

    @Test
    fun `setNormalizationSource NONE persists and survives a simulated restart too — not just LOUDNESS`() = runBlocking {
        val store = newStore()
        store.setNormalizationSource(NormalizationSource.LOUDNESS)
        store.setNormalizationSource(NormalizationSource.NONE)

        // See the LOUDNESS restart test above for why the one-shot
        // readNormalizationSourceOnce (not a second stateIn-backed store) is
        // the non-racy way to observe a "restart" that actually matches
        // production's own re-application path.
        assertEquals(
            NormalizationSource.NONE,
            LoudnessAcquisitionPreferenceStore.readNormalizationSourceOnce(RuntimeEnvironment.getApplication()),
        )
    }

    @Test
    fun `restoring REPLAYGAIN after LOUDNESS persists correctly — both-on remains impossible by construction`() = runBlocking {
        val store = newStore()
        store.setNormalizationSource(NormalizationSource.LOUDNESS)
        store.setNormalizationSource(NormalizationSource.REPLAYGAIN)

        // A single persisted enum STRING can only ever name one value — the
        // "both-on impossible by construction" claim, proven directly: the
        // restored value is exactly one of the three, never a composite.
        assertEquals(
            NormalizationSource.REPLAYGAIN,
            LoudnessAcquisitionPreferenceStore.readNormalizationSourceOnce(RuntimeEnvironment.getApplication()),
        )
    }

    // =========================================================================
    // Rite of the Steadfast Sink — RgSink process-restart persistence (the
    // fifth key). Same "simulated restart" discipline as the NormalizationSource
    // block above: a fresh one-shot reader against the SAME underlying DataStore
    // file is the closest a JVM/Robolectric test comes to a real process death,
    // and is the EXACT reader PlaybackService.onCreate calls on a real restart.
    // =========================================================================

    @Test
    fun `readRgSinkOnce defaults to DIGITAL for a legacy install with no persisted key`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(
            "a never-flipped / pre-fixup install must resolve to the SAME default GainController's own _rgSink field carries",
            RgSink.DIGITAL,
            LoudnessAcquisitionPreferenceStore.readRgSinkOnce(context),
        )
    }

    @Test
    fun `setRgSink HARDWARE survives a simulated restart — the DVC-off cohort's orphaned-sink cure`() = runBlocking {
        val firstProcessStore = newStore()
        firstProcessStore.setRgSink(RgSink.HARDWARE)

        // The defect this closes: without persistence, rgSink resets to DIGITAL
        // on restart, so a DVC-off listener (whose only LN route is the HARDWARE
        // sink) loses Loudness Normalization entirely. HARDWARE must survive.
        assertEquals(
            RgSink.HARDWARE,
            LoudnessAcquisitionPreferenceStore.readRgSinkOnce(RuntimeEnvironment.getApplication()),
        )
    }

    @Test
    fun `setRgSink round-trips for every sink value — DISABLED, DIGITAL, HARDWARE`() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        for (sink in RgSink.values()) {
            val store = newStore()
            store.setRgSink(sink)
            assertEquals(
                "every RgSink value must round-trip through the persisted fifth key",
                sink,
                LoudnessAcquisitionPreferenceStore.readRgSinkOnce(context),
            )
        }
    }

    @Test
    fun `restoring DIGITAL after HARDWARE persists correctly — a single enum string names exactly one sink`() = runBlocking {
        val store = newStore()
        store.setRgSink(RgSink.HARDWARE)
        store.setRgSink(RgSink.DIGITAL)

        assertEquals(
            RgSink.DIGITAL,
            LoudnessAcquisitionPreferenceStore.readRgSinkOnce(RuntimeEnvironment.getApplication()),
        )
    }

    @Test
    fun `RgSink and NormalizationSource persist independently — the PAIR rehydrates coherently`() = runBlocking {
        // The rite's core claim: the (sink, source) pair is remembered TOGETHER.
        // Before the fifth key, source persisted but sink did not — the exact
        // split this closes. Set LOUDNESS-on-HARDWARE, simulate restart, assert
        // BOTH halves survive from the one store.
        val store = newStore()
        store.setNormalizationSource(NormalizationSource.LOUDNESS)
        store.setRgSink(RgSink.HARDWARE)

        val context = RuntimeEnvironment.getApplication()
        assertEquals(
            "the source half of the pair must survive restart",
            NormalizationSource.LOUDNESS,
            LoudnessAcquisitionPreferenceStore.readNormalizationSourceOnce(context),
        )
        assertEquals(
            "the sink half of the pair must survive restart — the defect this rite closes",
            RgSink.HARDWARE,
            LoudnessAcquisitionPreferenceStore.readRgSinkOnce(context),
        )
    }

    @Test
    fun `the persisted LN-off-after-HARDWARE residual state is gain-inert after a simulated restart`() = runBlocking {
        // Residual state (Magos Juris planning [P2], gate-close Logis [P1]): a
        // listener enables LN on the HARDWARE sink, then toggles LN off. Per
        // NormalizationSiblingFlip INV-LG-A6 the sink is NOT rewritten on LN-off,
        // so the persisted pair is (rgSink=HARDWARE, normalizationSource=NONE) — a
        // state only REACHABLE-AFTER-RESTART now that the sink persists. Prove it
        // is gain-inert: seed a real GainController from the persisted values
        // exactly as the boot seed does, and assert the PCM scalar is unity (NONE
        // zeroes gain regardless of sink — the coherence proof Veritas Juris
        // enumerated, pinned here by test rather than left to inference).
        val store = newStore()
        store.setRgSink(RgSink.HARDWARE)
        store.setNormalizationSource(NormalizationSource.NONE)

        val context = RuntimeEnvironment.getApplication()
        val restoredSink = LoudnessAcquisitionPreferenceStore.readRgSinkOnce(context)
        val restoredSource = LoudnessAcquisitionPreferenceStore.readNormalizationSourceOnce(context)
        assertEquals(RgSink.HARDWARE, restoredSink)
        assertEquals(NormalizationSource.NONE, restoredSource)

        val gc = GainController(dvcEnabled = { true }, onGainChanged = { _, _ -> })
        gc.setRgSink(restoredSink)
        gc.setNormalizationSource(restoredSource)
        gc.setReplayGain(0.5f)   // a non-unity RG value that must NOT leak while source==NONE
        gc.setLoudnessLinear(0.3f) // ditto for loudness

        // PRIMARY assertion — the HARDWARE sink's ACTUAL audible gate. For
        // rgSink=HARDWARE the offset travels via the HVC SET_CUR path, read from
        // PlaybackEngine.normalizationGainDbForHvc — NOT the PCM scalar. This is
        // the gate that must resolve NONE -> 0f; a computeLinearGain assertion
        // alone would be a near-tautology here (its PCM arm is structurally unity
        // for ANY source once rgSink != DIGITAL), so it would pass even if this
        // NONE -> 0f branch were broken (Veritas Logis [P1], cure pass).
        val engine = allocateEngineWith(gc)
        assertEquals(
            "the HARDWARE-sink HVC offset MUST be 0 dB when the restored source is NONE — " +
                "the residual state's real audible gate, independent of the persisted HARDWARE sink",
            0f,
            engine.normalizationGainDbForHvc,
            0.001f,
        )

        // SECONDARY — the DIGITAL/PCM arm is also inert (structurally unity for a
        // non-DIGITAL sink; retained as a completeness check, not the proof).
        val (left, right) = gc.computeLinearGain()
        assertEquals("NONE must also leave the PCM scalar at unity", 1.0f, left, 0.001f)
        assertEquals(1.0f, right, 0.001f)
    }
}
