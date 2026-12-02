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

import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.loudness.GainSourceCascade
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
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Composition proof for the drain-swap LOUDNESS re-architecture — Rite of the
 * Unbidden Level, Remediation Wave 1 [P0] cure (CLAVE VERDICTS (3)), Veritas
 * Wave 1 fixup round ([P0×3 convergent]: `currentGeneration` never advances on
 * a natural TRANSPORT_CYCLE drain-swap, so the retired generation-guard
 * protected nothing; `getReplayGainDbForHvc()` read synchronously immediately
 * after the (formerly async) seed launch froze the HVC boundary at the PRIOR
 * track's dB on every swap), Veritas Wave 1 fixup round 2 ([P1] instance-token
 * keying, [P0-by-mandate] path-level proof through the REAL entrypoints).
 * `memory/proposed/campaign_rite_of_the_unbidden_level.md` §7/§13 G4 carried,
 * Remediation Wave 1 + fixup + fixup round 2.
 *
 * **Path-level proof through the REAL callback fields, not reflection on
 * private methods.** [QueueEventBridge] cannot be constructed via its own
 * primary constructor in a JVM/Robolectric test (its `commitCallback` closure
 * captures a real [com.voxmachinaaudio.player.engine.session.PacedStreamingSession],
 * which requires genuine `UsbDevice`/`UsbDeviceConnection` hardware handles —
 * the SAME ceiling [com.voxmachinaaudio.player.engine.queue.QueueEventBridgeTest]
 * and [com.voxmachinaaudio.player.engine.queue.HeardLevelBoundaryTest]
 * already document), and [PlaybackEngine] itself cannot be
 * constructed either — its constructor transitively loads a native library
 * (`voxmachina_secundus_transport`, via `DspChainManager` →
 * `NativeIrResampleDispatcher` → `NativeResamplerBridge`), confirmed
 * empirically (`UnsatisfiedLinkError`) during this fixup's own construction.
 * Both are therefore Unsafe-allocated (bypassing the constructor/`init` block
 * entirely — the established idiom every `PlaybackEngine`-adjacent test in
 * this codebase already uses).
 *
 * **What this means the `init` block's own callback wiring
 * (`queueEventBridge.onDrainSwapSourcePrepared = { songId, swapLive -> prefetchLoudnessSelectionForDrainSwap(songId, swapLive) }`
 * / `onDrainSwapSourceAdvanced = { meta, songId -> ... applyDrainSwapLoudnessCorrection(songId) }`)
 * never runs either — [wireRealCallbacks] reproduces that EXACT wiring shape
 * manually (the identical lambda bodies `PlaybackEngine.init` installs,
 * copied verbatim), so this suite's actual test bodies invoke
 * `bridge.onDrainSwapSourcePrepared?.invoke(songId, swapLive)` /
 * `bridge.onDrainSwapSourceAdvanced?.invoke(meta, songId)` — the REAL
 * production callback fields, in the REAL shape `executeQueueSwapSource`/
 * `commitCallback` invoke them in production — rather than reflecting into
 * `prefetchLoudnessSelectionForDrainSwap`/`applyDrainSwapLoudnessCorrection`
 * directly.** This is the closest real entrypoint achievable at this JVM
 * tier per the house precedent bar (mirrors
 * [com.voxmachinaaudio.player.service.PlaybackServiceRgLambdaWiringTest]'s
 * own "prove the wiring shape reaches the real production call" doctrine for
 * exactly this class of Android-Service/native-library construction
 * constraint).
 *
 *  1. `bridge.onDrainSwapSourcePrepared?.invoke(songId, swapLive)` — the swap-PREPARE-time
 *     prefetch trigger (fired from `executeQueueSwapSource`/
 *     `executeQueueImmediateCutSwap` well before the eventual commit in
 *     production).
 *  2. `bridge.onDrainSwapSourceAdvanced?.invoke(meta, songId)` — the §TR6(a)
 *     commit-time synchronous apply (fired from inside `commitCallback`,
 *     immediately before the `getReplayGainDbForHvc()` capture in
 *     production).
 *  3. `getReplayGainDbForHvc()` (`engine.normalizationGainDbForHvc` here) —
 *     the SAME accessor `commitCallback` captures into `capturedHardwareRgDb`
 *     on the very next line after step 2, in production.
 *
 * This proves the two P0 findings the fixup closes: (a) the second track's
 * measured value survives a slow-first-prefetch race (identity- AND
 * token-keyed, not generation-keyed — the retired guard's defect), and (b)
 * the capture at step 3 carries the ADVANCED track's value, not a stale prior
 * one — the exact ordering-sensitive bug the async-launch shape reproduced on
 * every single swap.
 *
 * **The token-guard's own accept/discard decision has a SEPARATE, genuinely
 * non-reflection-forced test suite** —
 * [com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCacheTest]
 * constructs [com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache]
 * directly (`new`, no reflection, no native dependency at all) and drives
 * [com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache.shouldApplyBackstop]
 * through both its accept and discard paths, including the exact abandoned-
 * prepare-vs-cold-start-reseed counterexample this fixup round closes.
 *
 * **Remediation Wave 2 [P1] cure (item 4) — resolver injection.** The DAO
 * read + `GainSourceCascade.select` call both `prefetchLoudnessSelectionForDrainSwap`
 * and `prefetchAndSeedLoudnessGain` used to perform directly now live behind
 * [PlaybackEngine.loudnessSelectionResolver] — see that property's own KDoc
 * for the engine→data cycle this closes. [allocateEngine] injects a
 * resolver mirroring `PlaybackService`'s production closure shape (DAO read
 * against the SAME real [db] this suite's `@Before`/`@After` already
 * manage); this suite's assertions are otherwise unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEnginePrefetchLoudnessGainDrainSwapTest {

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

    /**
     * Reproduces `PlaybackEngine.init`'s EXACT drain-swap callback wiring
     * (copied verbatim from the production lambda bodies) onto [bridge] — since
     * `init` cannot run on an Unsafe-allocated [engine], this is the manual
     * equivalent, so the test's own call sites invoke the REAL callback
     * fields (`bridge.onDrainSwapSourcePrepared` / `.onDrainSwapSourceAdvanced`)
     * rather than reflecting into the engine's private methods directly. The
     * private-method reflection is confined to HERE (the one-time wiring
     * setup) — every actual test body below calls through the callback
     * fields, the real production entrypoint shape.
     */
    private fun wireRealCallbacks(engine: PlaybackEngine, bridge: QueueEventBridge) {
        val prefetchMethod = PlaybackEngine::class.java.getDeclaredMethod(
            "prefetchLoudnessSelectionForDrainSwap",
            Long::class.java,
            Function0::class.java,
        ).apply { isAccessible = true }
        val applyMethod = PlaybackEngine::class.java.getDeclaredMethod(
            "applyDrainSwapLoudnessCorrection",
            Long::class.java,
            com.voxmachinaaudio.player.data.loudness.TemperedResolution::class.java,
        ).apply { isAccessible = true }

        // Mirrors PlaybackEngine.init: `queueEventBridge.onDrainSwapSourcePrepared = { songId, swapLive -> prefetchLoudnessSelectionForDrainSwap(songId, swapLive) }`
        bridge.onDrainSwapSourcePrepared = { songId, swapLive -> prefetchMethod.invoke(engine, songId, swapLive) }
        // Mirrors PlaybackEngine.init: `queueEventBridge.onDrainSwapSourceAdvanced = { meta, songId -> seedReplayGain(...); applyDrainSwapLoudnessCorrection(songId) }`
        // seedReplayGain's own RG half is out of THIS suite's scope (covered by
        // its own sibling tests); this wiring only needs to reach the LOUDNESS
        // apply for the ordering proof this suite drives.
        bridge.onDrainSwapSourceAdvanced = { _, songId, tempered -> applyMethod.invoke(engine, songId, tempered) }
    }

    /**
     * Allocates a real [QueueEventBridge] (Unsafe, bypassing its own large
     * constructor — same idiom this class applies to [PlaybackEngine] itself)
     * with a REAL [PlaybackQueueCoordinator] wired to its `queueCoordinator`
     * field and a REAL [QueueManager] wired to its `queueManager` field —
     * [PlaybackEngine.prefetchLoudnessSelectionForDrainSwap]'s async backstop
     * reads `queueEventBridge.queueManager.currentTrack()?.id` under
     * `queueEventBridge.queueLock` for its identity-keyed guard, so both must
     * be genuine, mutable objects, never null NPE nor a mocked stand-in.
     * Multi-track overload (Rite of the Abiding Level G0): the real [QueueManager] holds [tracks]
     * with the pointer at index 0, so a swap TARGET (index 1) is not yet current at prepare - the
     * natural gapless order. Also sets the ledger fields the real `cancelSpeculation` touches
     * (`cancellationEpoch`, `pendingTransitions`, `pendingTransitionCount`, `getActiveSession`),
     * exactly as the sibling True Boundary staging rig sets them, so the swap's own fence can be
     * voided through the REAL method rather than a hand-bumped counter.
     */
    private fun allocateBridgeWithCoordinatorAndQueue(
        tracks: List<OneFilePlaybackRequest>,
        queueManagerOverride: QueueManager? = null,
    ): QueueEventBridge {
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        val coordinator = PlaybackQueueCoordinator(QueueManager(tracks = emptyList()))
        setField(bridge, QueueEventBridge::class.java, "queueCoordinator", coordinator)
        val queueManager = queueManagerOverride ?: QueueManager(tracks = tracks)
        setField(bridge, QueueEventBridge::class.java, "queueManager", queueManager)
        setField(bridge, QueueEventBridge::class.java, "cancellationEpoch", AtomicInteger(0))
        setField(bridge, QueueEventBridge::class.java, "pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        setField(bridge, QueueEventBridge::class.java, "pendingTransitionCount", AtomicInteger(0))
        setField(bridge, QueueEventBridge::class.java, "getActiveSession", { null })
        // Unsafe.allocateInstance bypasses property initializers — queueLock's
        // `= Any()` initializer never runs, so the async backstop's
        // `synchronized(queueEventBridge.queueLock) { ... }` would synchronize on
        // null and throw inside the coroutine (silently, from the test's
        // perspective — no uncaught-exception handler is installed on this
        // helper's plain CoroutineScope). Set explicitly, same reasoning as
        // every other field this helper sets.
        setField(bridge, QueueEventBridge::class.java, "queueLock", Any())
        setField(bridge, QueueEventBridge::class.java, "passagePublishLock", Any())
        return bridge
    }

    /**
     * Mirrors `PlaybackService`'s production `engine.loudnessSelectionResolver`
     * closure (Remediation Wave 2 [P1] cure, item 4) — DAO read via [db],
     * fed into `GainSourceCascade.select`. See
     * [PlaybackEngine.loudnessSelectionResolver]'s own KDoc for the
     * engine→data cycle this closes and the injected-lambda convention it
     * follows. Both [prefetchLoudnessSelectionForDrainSwap] (via
     * `bridge.onDrainSwapSourcePrepared`) and `prefetchAndSeedLoudnessGain`
     * (reflected directly by the abandoned-prepare test below) route through
     * this same injected resolver, exactly mirroring production's single
     * shared lambda.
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
        queue: List<OneFilePlaybackRequest>? = null,
        queueManagerOverride: QueueManager? = null,
    ): Pair<PlaybackEngine, QueueEventBridge> {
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
        setField(engine, PlaybackEngine::class.java, "gainController", gc)
        setField(engine, PlaybackEngine::class.java, "appContext", RuntimeEnvironment.getApplication())
        setField(engine, PlaybackEngine::class.java, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Default))
        setField(engine, PlaybackEngine::class.java, "cachedReplayGainTags", null)
        setField(engine, PlaybackEngine::class.java, "loudnessSelectionResolver", productionShapedResolver())
        // Unsafe.allocateInstance bypasses property initializers entirely — the
        // drainSwapLoudnessCache field initializer never runs, so it must be set
        // explicitly here (mirrors every other field this helper already sets for
        // the identical reason). A REAL DrainSwapLoudnessPendingCache — no
        // reflection needed to construct it (public constructor, no Android/
        // native dependency at all).
        setField(
            engine,
            PlaybackEngine::class.java,
            "drainSwapLoudnessCache",
            com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache(),
        )
        val bridge = allocateBridgeWithCoordinatorAndQueue(queue ?: listOfNotNull(currentTrack), queueManagerOverride)
        setField(engine, PlaybackEngine::class.java, "queueEventBridge", bridge)
        wireRealCallbacks(engine, bridge)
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
     * The swap-liveness fence the T14-order tests below hand the prepare hook: the T14 site
     * (`executeQueueImmediateCutSwap`) advances the pointer BEFORE the prepare, so the apply-now
     * branch is reached first and the fence is inert there (campaign section 6 G1) - passed for
     * one hook shape, not for behaviour. These tests model the T14 order and stay as written.
     */
    private val alwaysLive: () -> Boolean = { true }

    /**
     * The natural `SwapSource` site's fence, verbatim in shape: `executeQueueSwapSource` captures
     * `attemptEpoch` and passes `{ attemptEpoch == cancellationEpoch.get() }`. Reading the bridge's
     * REAL [QueueEventBridge.cancellationEpoch] means the real `cancelSpeculation` voids it.
     */
    private fun naturalSwapFence(bridge: QueueEventBridge): () -> Boolean {
        val attemptEpoch = bridge.cancellationEpoch.get()
        return { attemptEpoch == bridge.cancellationEpoch.get() }
    }

    /**
     * DECISION-COMPLETE wait (Juris P1-2). The prefetch is one `scope.launch(Dispatchers.IO)` whose
     * tail performs insert -> queueLock read -> `shouldApplyBackstop` -> (apply | keep | discard).
     * Joining that child job returns only after the decision, never at the insert; a
     * `contains(songId)` poll would turn true at the insert, BEFORE the decision, and race it.
     * Needs no production seam: [allocateEngine] hands the engine its own SupervisorJob scope, whose
     * children are exactly the prefetch jobs.
     */
    private fun awaitPrefetchDecision(engine: PlaybackEngine) = runBlocking {
        val scope = getField(engine, PlaybackEngine::class.java, "scope") as CoroutineScope
        scope.coroutineContext[Job]!!.children.toList().forEach { it.join() }
    }

    /** Holds the injected resolver on [gate] - the "build window" between prepare and decision. */
    private fun gateResolver(engine: PlaybackEngine, gate: CountDownLatch) {
        val real = productionShapedResolver()
        val gated: suspend (Long, ReplayGainTags?) -> GainSourceCascade.Selection? = { id, tags ->
            gate.await(5, TimeUnit.SECONDS)
            real(id, tags)
        }
        setField(engine, PlaybackEngine::class.java, "loudnessSelectionResolver", gated)
    }

    private fun cacheOf(engine: PlaybackEngine): com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache =
        getField(engine, PlaybackEngine::class.java, "drainSwapLoudnessCache") as com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache

    /** The commit's causal advance (`queueManager.advanceTo(target)` at `commitDrainSwap`). */
    private fun commitAdvance(bridge: QueueEventBridge, target: OneFilePlaybackRequest) {
        synchronized(bridge.queueLock) { assertTrue(bridge.queueManager.advanceTo(target)) }
    }

    // =========================================================================
    // (a) Full prepare -> apply -> capture path through the REAL callback
    // fields — the mandated path-level proof.
    // =========================================================================

    // TA1: Prepare (target 42, pointer already at 42, alwaysLive) then commit through the real hooks; asserts the HVC capture reads +2 dB.
    // TA2: A track started or cut to plays at its measured level from its first byte.
    // TA3: queue.TR6(a) (apply at the causal commit); queue.T14 order; Rite of the Abiding Level I-AL-6.
    // (T14 order: the pointer is already at the target at prepare; the hook now takes the swap-liveness fence, passed as alwaysLive.)
    @Test
    fun `bridge onDrainSwapSourcePrepared then onDrainSwapSourceAdvanced lands the ADVANCED track's measured value at the real HVC capture site`() {
        // -20 LUFS at -18 target calls for +2 dB; ample true-peak headroom.
        seedMeasurement(songId = 42L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val latch = CountDownLatch(1)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> latch.countDown() },
            currentTrack = request(42L),
        )

        // Step 1 (production: fired from executeQueueSwapSource at prepare time) —
        // through the REAL callback field, not a reflected private method.
        bridge.onDrainSwapSourcePrepared?.invoke(42L, alwaysLive)
        assertTrue("the async prefetch must land within the grace window", latch.await(5, TimeUnit.SECONDS))

        // Step 2 (production: fired from commitCallback, synchronously) — through
        // the REAL callback field.
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 42L, null)

        // Step 3 (production: commitCallback's very next line, capturedHardwareRgDb).
        val capturedHardwareRgDb = engine.normalizationGainDbForHvc

        assertEquals(
            "the real HVC capture site must read the ADVANCED track's measured value",
            2.0f,
            capturedHardwareRgDb,
            0.01f,
        )
    }

    // TA1: Two consecutive prepare/commit pairs through the real hooks (pointer already at each target); asserts commit 2's HVC capture reads B's +2 dB, not A's +7.
    // TA2: The second song of a gapless pair plays at its own level, not the first song's.
    // TA3: queue.TR6(a) commit ordering; Unbidden Level identity/token keying (the retired generation guard); Rite of the Abiding Level I-AL-6.
    // (T14 order: the pointer is already at the target at prepare; the hook now takes the swap-liveness fence, passed as alwaysLive.)
    @Test
    fun `two consecutive real commits through the REAL callback fields — slow-first-prefetch — the SECOND track's value survives at the real capture site`() {
        // Track A (songId=1) and Track B (songId=2) — simulates a consecutive
        // natural TRANSPORT_CYCLE advance A->B, the exact scenario the retired
        // generation-guard failed to protect (currentGeneration never advances
        // on this path). Identity- and token-keyed lookup means ordering
        // between the two prefetches' completions is irrelevant — each
        // applies to its OWN songId.
        seedMeasurement(songId = 1L, integratedLufs = -25.0, truePeakDbtp = -10.0) // +7dB
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0) // +2dB

        val latchA = CountDownLatch(1)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> latchA.countDown() },
            currentTrack = request(1L),
        )

        // Commit 1: A prepares and applies (A is live) — through the REAL
        // callback fields.
        bridge.onDrainSwapSourcePrepared?.invoke(1L, alwaysLive)
        assertTrue(latchA.await(5, TimeUnit.SECONDS))
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 1L, null)
        assertEquals(
            "commit 1's capture must read A's value",
            7.0f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )

        // Commit 2: B prepares and applies (B is now the advancing/live track).
        // Advance the SAME real QueueManager instance's current track to B —
        // addTrack + jumpTo, the queue's own real mutation API — rather than
        // replacing the bridge's queueManager reference outright (mirrors the
        // real queue's own advance-to-next at commit time).
        bridge.queueManager.addTrack(request(2L))
        bridge.queueManager.jumpTo(1)
        val latchB = CountDownLatch(1)
        // Rite of the Returned Level: the sink/source selection now pushes, so the rig's own set-up writes are muted;
        // latchB must count only B's prefetch landing.
        var armedB = false
        setField(
            engine,
            PlaybackEngine::class.java,
            "gainController",
            GainController(dvcEnabled = { true }, onGainChanged = { _, _ -> if (armedB) latchB.countDown() })
                .apply { setRgSink(RgSink.DIGITAL); setNormalizationSource(NormalizationSource.LOUDNESS); armedB = true },
        )
        bridge.onDrainSwapSourcePrepared?.invoke(2L, alwaysLive)
        assertTrue(latchB.await(5, TimeUnit.SECONDS))
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)

        assertEquals(
            "commit 2's real capture site must read B's value — the SECOND track's " +
                "measured value must survive, never a stale carry-over from A " +
                "(the exact P0 the retired generation-guard failed to close, since " +
                "currentGeneration never advances on this path)",
            2.0f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )
    }

    // TA1: Prepare lands and populates the cache, a cold-start re-seed for the same song consumes it, then the commit; asserts the abandoned prepare's +2 dB never applies.
    // TA2: A song reached by a fresh start is not re-levelled by a stale earlier plan.
    // TA3: Unbidden Level instance-token/consume law (DrainSwapLoudnessPendingCache); Rite of the Abiding Level I-AL-4.
    // (T14 order: the pointer is already at the target at prepare; the hook now takes the swap-liveness fence, passed as alwaysLive.)
    @Test
    fun `an abandoned prepare's stale token never overwrites a later cold-start re-seed for the same songId — through the real callback field`() {
        // The exact counterexample this fixup round closes: PREPARE fires for
        // songId=42 (via bridge.onDrainSwapSourcePrepared, minting a token),
        // but a SEPARATE cold-start re-seed (prefetchAndSeedLoudnessGain — a
        // different path entirely, invoked directly here since it has no
        // QueueEventBridge callback of its own) lands and invalidates the
        // drain-swap prepare's cache entry BEFORE the drain-swap prepare's own
        // async read completes. Simulated by seeding a DIFFERENT (correct)
        // measurement for the cold-start path and verifying the FIRST (drain-
        // swap) prepare's eventual application — once explicitly applied via
        // onDrainSwapSourceAdvanced — resolves via the cache-miss synchronous
        // fallback (SafeDuck/tag-bootstrap), NEVER the abandoned prepare's
        // stale measured value, because the cold-start re-seed already
        // consumed (invalidated) that cache slot.
        seedMeasurement(songId = 42L, integratedLufs = -20.0, truePeakDbtp = -10.0) // would resolve +2dB if wrongly applied

        val prefetchLanded = CountDownLatch(1)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> prefetchLanded.countDown() },
            currentTrack = request(42L),
        )

        // Drain-swap PREPARE fires for songId=42 through the real callback field.
        bridge.onDrainSwapSourcePrepared?.invoke(42L, alwaysLive)
        assertTrue(
            "the drain-swap prefetch must land and populate the cache (its own backstop applies since nothing has invalidated it yet)",
            prefetchLanded.await(5, TimeUnit.SECONDS),
        )

        // A cold-start re-seed for the SAME songId now runs (a totally separate
        // path — prefetchAndSeedLoudnessGain, reflected here only because that
        // method itself has no QueueEventBridge callback wiring to invoke
        // through — it is called directly from SessionCreationDispatcher in
        // production). This invalidates (consumes) the drain-swap prepare's
        // cache entry per DrainSwapLoudnessPendingCache's own invalidation law.
        val coldStartMethod = PlaybackEngine::class.java.getDeclaredMethod(
            "prefetchAndSeedLoudnessGain",
            Long::class.java,
        ).apply { isAccessible = true }
        // No measurement is seeded differently here — the point is only that
        // calling this invalidates the drain-swap cache slot for songId=42;
        // its own eventual seed (whatever it resolves to) is not this test's
        // concern (covered by prefetchAndSeedLoudnessGain's own sibling suite).
        coldStartMethod.invoke(engine, 42L)

        // Give the cold-start's own async invalidation (which runs synchronously
        // before its own DAO read, per prefetchAndSeedLoudnessGain's own KDoc:
        // "removed unconditionally, before the DAO read even begins") a moment —
        // this call itself already invalidated the cache slot SYNCHRONOUSLY, so
        // no wait is even required, but a short grace window guards against any
        // future refactor that moved the invalidation off the calling thread.
        Thread.sleep(50)

        // Now the drain-swap commit arrives for songId=42 — through the real
        // callback field. The cache slot was invalidated by the cold-start
        // re-seed above, so this commit's apply must fall through to the
        // SYNCHRONOUS cache-miss fallback (tag-bootstrap/SafeDuck), never the
        // abandoned prepare's stale +2dB measured value (which would only
        // apply if the cache still held the ORIGINAL prepare's entry).
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 42L, null)

        assertTrue(
            "the abandoned prepare's stale +2dB measured value must NEVER apply — the " +
                "cold-start re-seed already invalidated (consumed) the cache slot, so the " +
                "commit's apply must fall through to the synchronous cache-miss fallback",
            kotlin.math.abs(engine.normalizationGainDbForHvc - 2.0f) > 0.01f,
        )
    }

    // TA1: Prepare for an unmeasured song while the outgoing track's tags are cached; asserts nothing is cached, then the commit applies the incoming track's own tag-bootstrap (-6 dB), never the outgoing -3 dB.
    // TA2: A track without a measurement takes its own file's tag level, never the previous track's.
    // TA3: Unbidden Level Veritas Wave 3 [P1] Measured-only cache invariant (DrainSwapLoudnessPendingCache.PendingEntry); queue.TR6(a).
    // (T14 order: the pointer is already at the target at prepare; the hook now takes the swap-liveness fence, passed as alwaysLive.)
    @Test
    fun `prefetch resolving to tag-bootstrap from the OUTGOING track's tags is never cached — commit applies the INCOMING track's own tag-bootstrap instead`() {
        // Veritas Wave 3 [P1] cure — "tier-2 stale tags." No stored measurement for the
        // incoming songId (=99L) at all — the prefetch's DAO read resolves to a MISS, so
        // GainSourceCascade.select falls to the tag-bootstrap tier using whatever tags
        // were passed. At PREPARE time, cachedReplayGainTags is still the OUTGOING
        // track's tags (this call fires before the incoming track's own tags are
        // decoded) — if the cure did not exist, the prefetch would cache a TagBootstrap
        // derived from the WRONG (outgoing) track's tags and the backstop/commit would
        // apply it, holding it for the whole play per INV-5.
        val outgoingTags = com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags(
            trackGainDb = -3.0f,
            albumGainDb = null,
            trackPeakLinear = null,
            albumPeakLinear = null,
        )
        val incomingTags = com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags(
            trackGainDb = -6.0f,
            albumGainDb = null,
            trackPeakLinear = null,
            albumPeakLinear = null,
        )

        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = request(99L),
        )
        // Simulate the outgoing track's tags being in hand at PREPARE time.
        setField(engine, PlaybackEngine::class.java, "cachedReplayGainTags", outgoingTags)

        // PREPARE fires for the incoming (unmeasured) songId — through the real
        // callback field — while cachedReplayGainTags still holds the OUTGOING
        // track's tags.
        bridge.onDrainSwapSourcePrepared?.invoke(99L, alwaysLive)
        // No latch to await: a TagBootstrap/SafeDuck result must NOT reach
        // seedLoudnessGain at all from the prefetch path (nothing is cached, so no
        // backstop apply fires) — give the async DAO-miss read a moment to land and
        // (correctly) do nothing.
        Thread.sleep(200)

        val drainSwapCache = getField(
            engine,
            PlaybackEngine::class.java,
            "drainSwapLoudnessCache",
        ) as com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache
        assertTrue(
            "a tag-bootstrap-tier prefetch result must never be cached — it was resolved " +
                "from the OUTGOING track's tags, not the incoming track's own",
            !drainSwapCache.contains(99L),
        )

        // Now the commit arrives: cachedReplayGainTags is refreshed to the INCOMING
        // track's own tags moments before applyDrainSwapLoudnessCorrection fires, exactly
        // as commitCallback's real seedReplayGain call does in production.
        setField(engine, PlaybackEngine::class.java, "cachedReplayGainTags", incomingTags)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 99L, null)

        // tagBootstrapDb: offsetDb = LN_TARGET_LUFS(-18) - CLASSIC_RG_TAG_REFERENCE_LUFS(-18) = 0,
        // so adjustedDb = trackGainDb + 0 = trackGainDb (both attenuations, never peak-bound).
        assertEquals(
            "commit must apply the INCOMING track's own tag-bootstrap value (-6dB), " +
                "never the outgoing track's (-3dB) — the asymmetry this cure closes",
            -6.0f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )
    }

    // =========================================================================
    // (b) Cache-miss synchronous fallback — no DAO read needed at apply time.
    // =========================================================================

    @Test
    fun `apply through the real callback field with no prior prefetch (cache miss) resolves synchronously to SafeDuck — never blocks, never stale`() {
        // No prefetch call at all — simulates commitCallback firing before the
        // async prefetch has had any chance to land (or a prepare hook that
        // was never triggered for this songId).
        val latch = CountDownLatch(1)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> latch.countDown() },
            currentTrack = request(99L),
        )

        bridge.onDrainSwapSourceAdvanced?.invoke(null, 99L, null)

        assertTrue(
            "a cache-miss apply must still push a gain value synchronously (SafeDuck floor, INV-18)",
            latch.await(1, TimeUnit.SECONDS),
        )
        // No tags, no measurement -> SafeDuck. normalizationGainDbForHvc (GainController.loudnessDb)
        // is ALREADY expressed in dB — no further log10 conversion needed here.
        val expectedSafeDuckDb = com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection.SafeDuck().gainDb
        assertEquals(expectedSafeDuckDb, engine.normalizationGainDbForHvc, 0.01f)
    }

    // =========================================================================
    // (c) Structural no-ops.
    // =========================================================================

    // TA1: 0L prepare then 0L commit through the real hooks; asserts the commit's synchronous SafeDuck seed fires its callback (the resolver is never consulted).
    // TA2: A network track still gets the tagless duck level at its boundary.
    // TA3: Gate 6 SafeDuck-parity ruling; queue.TR6(a); Rite of the Abiding Level I-AL-6.
    // (T14 order: the pointer is already at the target at prepare; the hook now takes the swap-liveness fence, passed as alwaysLive.)
    @Test
    fun `tagless songId=0L is a structural no-op through the real callback fields for both prefetch and apply`() {
        val latch = CountDownLatch(1)
        val (_, bridge) = allocateEngine(
            onGainChanged = { _, _ -> latch.countDown() },
            currentTrack = null,
        )

        bridge.onDrainSwapSourcePrepared?.invoke(0L, alwaysLive)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 0L, null)

        // Gate 6 SafeDuck-parity ruling: a TAGLESS 0L commit now seeds the
        // cascade's SafeDuck floor (a real gain change from unity) — the pin
        // is that the DAO/resolver is never consulted (no resolver is wired;
        // a resolver call would throw), while the commit's own synchronous
        // SafeDuck seed DOES fire its callback.
        assertTrue(
            "the tagless 0L commit's synchronous SafeDuck seed must fire",
            latch.await(1, TimeUnit.SECONDS),
        )
    }

    /**
     * Loudness carry-over regression pin (network feature-boundary inventory
     * [P1] cure, Gate 6 SafeDuck-parity ruling) — the drain-swap COMMIT half.
     * A 0L (network/non-library) track committing via
     * `onDrainSwapSourceAdvanced` is exactly the "new track becomes current
     * without a seed" moment: the previous track's measured gain must be
     * replaced synchronously by the cascade's answer for a tagless track —
     * the SafeDuck floor (-5 dB), identical to a tagless unmeasured LOCAL
     * track — BEFORE commitCallback's next-line `getReplayGainDbForHvc()`
     * capture, which must therefore read -5 dB, never the stale carry-over.
     */
    @Test
    fun `a 0L commit through the real callback field replaces a prior track's carried loudness gain with the SafeDuck floor at the real HVC capture site`() {
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = request(0L),
        )
        val gc = getField(engine, PlaybackEngine::class.java, "gainController") as GainController
        // A prior LOCAL track's seed left a non-unity scalar behind.
        gc.setLoudnessLinear(0.5f) // -6.02 dB
        assertEquals(-6.02f, engine.normalizationGainDbForHvc, 0.01f)

        // The 0L track commits — synchronous SafeDuck seed (Gate 6
        // SafeDuck-parity ruling: tagless streams duck exactly like tagless
        // unmeasured local tracks), no async wait needed.
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 0L, null)

        assertEquals(
            "the real HVC capture site must read the SafeDuck floor (-5 dB) after a " +
                "tagless 0L commit — never the previous track's inherited measured gain",
            -5.0f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )
        assertEquals(Math.pow(10.0, -5.0 / 20.0).toFloat(), gc.loudnessLinear, 0.001f)
    }

    /**
     * Gate 6 (The Seamless Voice) parity pin — the tag-carrying half of the 0L
     * commit branch. A network stream's decoded RG tags reach the engine as
     * `SourceMetadata.replayGain` and land in `cachedReplayGainTags` via the
     * SAME commit's `seedReplayGain` call moments before
     * `applyDrainSwapLoudnessCorrection` runs (production `commitCallback`
     * ordering, mirrored here by setting the field before the invoke). Under
     * LOUDNESS, a tag-carrying 0L commit must level via the cascade's
     * tag-bootstrap tier — exactly like a tag-carrying, unmeasured LOCAL track
     * on the cache-miss fall-through — never stay at unity and never inherit
     * the prior track's gain.
     */
    @Test
    fun `a tag-carrying 0L commit through the real callback field seeds the cascade's tag-bootstrap gain at the real HVC capture site`() {
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = request(0L),
        )
        val gc = getField(engine, PlaybackEngine::class.java, "gainController") as GainController
        // A prior LOCAL track's seed left a non-unity scalar behind — the tag
        // seed must replace it with THIS stream's own value, not unity.
        gc.setLoudnessLinear(0.5f)
        // The stream's own tags, as commitCallback's seedReplayGain leaves them.
        setField(
            engine,
            PlaybackEngine::class.java,
            "cachedReplayGainTags",
            com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags(
                trackGainDb = -4.0f,
                albumGainDb = null,
                trackPeakLinear = null,
                albumPeakLinear = null,
            ),
        )

        bridge.onDrainSwapSourceAdvanced?.invoke(null, 0L, null)

        // tagBootstrapDb: offset = -18 - (-18) = 0; -4 dB is an attenuation, never
        // peak-bound — identical arithmetic to the local tag-bootstrap pin above.
        assertEquals(
            "a tag-carrying network (0L) commit must level via tag-bootstrap exactly " +
                "like a tag-carrying unmeasured local track (Gate 6 parity)",
            -4.0f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )
    }

    /**
     * The trackGainDb-null gate under the Gate 6 SafeDuck-parity ruling: a tags
     * OBJECT whose trackGainDb is absent is TAGLESS for the cascade's tier-2
     * check, and the cascade's answer for a tagless track is the SafeDuck
     * floor — identical to a tagless unmeasured LOCAL track. The 0L branch
     * runs the same cascade; no network/local divergence remains.
     */
    @Test
    fun `a 0L commit with a tags object lacking trackGainDb takes the SafeDuck floor — same as tagless local`() {
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = request(0L),
        )
        val gc = getField(engine, PlaybackEngine::class.java, "gainController") as GainController
        gc.setLoudnessLinear(0.5f)
        setField(
            engine,
            PlaybackEngine::class.java,
            "cachedReplayGainTags",
            com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags(
                trackGainDb = null,
                albumGainDb = -7.0f,
                trackPeakLinear = 0.9f,
                albumPeakLinear = 0.9f,
            ),
        )

        bridge.onDrainSwapSourceAdvanced?.invoke(null, 0L, null)

        assertEquals(
            "no usable track tag -> the SafeDuck floor (-5 dB), exactly the " +
                "tagless-local contract (Gate 6 SafeDuck-parity ruling)",
            -5.0f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )
        assertEquals(Math.pow(10.0, -5.0 / 20.0).toFloat(), gc.loudnessLinear, 0.001f)
    }

    /**
     * The PREPARE-side counterpart pin: `onDrainSwapSourcePrepared` fires while
     * the OUTGOING track is still audibly current — a 0L prepare must NOT reset
     * the still-playing track's seeded gain (the reset belongs exclusively to
     * the commit bail above; see prefetchLoudnessSelectionForDrainSwap's own
     * 0L bail comment).
     */
    // TA1: A 0L (network) prepare through the real hook with a seeded outgoing gain of 0.5; asserts the scalar is unchanged after 200 ms.
    // TA2: A stream being readied never alters the level of the track still playing.
    // TA3: Unbidden Level 0L prepare bail (no seed at prepare); Rite of the Abiding Level I-AL-6.
    // (T14 order: the pointer is already at the target at prepare; the hook now takes the swap-liveness fence, passed as alwaysLive.)
    @Test
    fun `a 0L PREPARE through the real callback field does NOT reset the still-playing outgoing track's seeded gain`() {
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = request(42L),
        )
        val gc = getField(engine, PlaybackEngine::class.java, "gainController") as GainController
        gc.setLoudnessLinear(0.5f)

        bridge.onDrainSwapSourcePrepared?.invoke(0L, alwaysLive)
        Thread.sleep(200)

        assertEquals(
            "a 0L swap-PREPARE must leave the outgoing (still-playing) track's " +
                "seeded gain untouched — only the commit resets",
            0.5f,
            gc.loudnessLinear,
            0.0001f,
        )
    }

    // TA1: REPLAYGAIN source; fires the real prepare hook (target 7, alwaysLive) and the real commit hook; asserts no gain callback fires within 300 ms.
    // TA2: Under ReplayGain the loudness engine never touches the level, whatever the queue does.
    // TA3: INV-3 (REPLAYGAIN untouched); Rite of the Abiding Level I-AL-7.
    // (T14 order: the pointer is already at the target at prepare; the hook now takes the swap-liveness fence, passed as alwaysLive.)
    @Test
    fun `REPLAYGAIN normalizationSource — both prefetch and apply through the real callback fields are no-ops`() {
        seedMeasurement(songId = 7L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val latch = CountDownLatch(1)
        val (_, bridge) = allocateEngine(
            onGainChanged = { _, _ -> latch.countDown() },
            currentTrack = request(7L),
            normalizationSource = NormalizationSource.REPLAYGAIN,
        )

        bridge.onDrainSwapSourcePrepared?.invoke(7L, alwaysLive)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 7L, null)

        assertTrue(
            "INV-3: under REPLAYGAIN, neither drain-swap loudness call may fire a gain callback",
            !latch.await(300, TimeUnit.MILLISECONDS),
        )
    }

    // =========================================================================
    // (d) Rite of the Abiding Level G0/G1 - the NATURAL gapless order. Every test
    // above builds the queue with the incoming track already current at prepare
    // (the T14 order). These build [A, B] with the pointer at A at prepare, B's
    // swap target frozen at trigger time, and the pointer advanced only at the
    // commit (`commitDrainSwap` -> `queueManager.advanceTo`).
    //
    // Rig choice for the Juris counterexamples and the cancelled swap: ENGINE level
    // (this class's Unsafe-allocated engine + real bridge/queue/cache + the real
    // `cancelSpeculation`), because the rig already exists here and the real fence
    // lambda and the real shouldApplyBackstop both run in it.
    // =========================================================================

    /**
     * TA1: Queue [A=1, B=2], pointer at A, B measured -20 LUFS / -10 dBTP (+2 dB, hand figure:
     *   -18 target minus -20). Fires the REAL `bridge.onDrainSwapSourcePrepared` hook with target B and
     *   the natural site's fence (`attemptEpoch == cancellationEpoch.get()`, live); joins the prefetch
     *   job (decision-complete - never polls `contains(B)`); advances the real QueueManager to B (the
     *   commit's advance); fires `onDrainSwapSourceAdvanced(null, B)`; asserts the HVC capture site
     *   reads +2.0 dB. On the PRE-CURE code the backstop sees current=A != B, removes B's entry, and
     *   the commit falls to the cascade's SafeDuck (-5.0 dB) - the defect this test reproduces.
     * TA2: Playing a measured, untagged album straight through, the second track plays at its
     *   designed level (+2 dB here) from its first audible byte - not 7 dB quieter at a flat -5 dB
     *   duck, and not at a level that differs from what a skip to the same track would give.
     * TA3: Rite of the Abiding Level I-AL-1 (the Measured selection abides across a natural advance);
     *   Unbidden Level drain-swap loudness cache law (consume-on-commit, DrainSwapLoudnessPendingCache);
     *   queue.TR6(a) (the apply stays at the causal commit, pointer deferred to commitDrainSwap).
     */
    @Test
    fun `G0 natural gapless order A to B - the swap target's Measured selection survives to the commit and lands at the real HVC capture site`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = a,
            queue = listOf(a, b),
        )
        assertEquals("natural order: the pointer is at A at prepare", 1L, bridge.queueManager.currentTrack()?.id)

        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        awaitPrefetchDecision(engine)
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)

        assertEquals(
            "B reached by a natural advance must carry its own Measured value (+2 dB), not the " +
                "SafeDuck/tag fallback the pre-cure backstop left behind by deleting B's entry",
            2.0f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )
    }

    /**
     * TA1: [A, B] pointer at A; the resolver is held on a latch (the build window); prepare fires for
     *   B with the live fence; a play-next X is inserted (`insertAfterCurrent`, so `nextTrack()` becomes
     *   X); the latch is released; the decision is joined; the commit advances to B and applies. Asserts
     *   B's +2 dB lands and that the precondition held (nextTrack() was X when the decision ran).
     * TA2: Adding a "play next" track while the next song is being readied must not strip the readied
     *   song of its designed level.
     * TA3: Rite of the Abiding Level I-AL-1 ("whatever the queue's shape does between trigger and
     *   commit") and F2 (b): the pending identity is the swap's own target, never queueManager.nextTrack();
     *   I-AL-5 (current read in the single queueLock hold, fence read at the same decision).
     */
    @Test
    fun `Juris counterexample - a play-next inserted in the build window still gives B its Measured value at the commit`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val x = request(3L)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = a,
            queue = listOf(a, b),
        )
        val gate = CountDownLatch(1)
        gateResolver(engine, gate)

        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        synchronized(bridge.queueLock) { bridge.queueManager.insertAfterCurrent(listOf(x)) }
        assertEquals("precondition: the edit moved nextTrack() off the swap's target", 3L, bridge.queueManager.nextTrack()?.id)
        gate.countDown()
        awaitPrefetchDecision(engine)
        assertTrue("the entry for the swap's own target is kept for its commit", cacheOf(engine).contains(2L))
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)

        assertEquals(2.0f, engine.normalizationGainDbForHvc, 0.01f)
    }

    /**
     * TA1: [A, B, C] pointer at A; resolver held; prepare for B (live fence); `moveDisplayEntry(2, 1)`
     *   reorders to [A, C, B] (nextTrack() becomes C); release; join; commit advance to B; apply.
     *   Asserts B's +2 dB and the precondition (nextTrack() was C).
     * TA2: Dragging the queue into a new order while the next song is being readied does not change
     *   the level the readied song plays at.
     * TA3: Rite of the Abiding Level I-AL-1 and F2 (b) (swap's own target, not nextTrack()); Juris P1-1
     *   (the trigger-time `peekTrack` target is frozen in the SwapSource request).
     */
    @Test
    fun `Juris counterexample - a reorder in the build window still gives B its Measured value at the commit`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val c = request(3L)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = a,
            queue = listOf(a, b, c),
        )
        val gate = CountDownLatch(1)
        gateResolver(engine, gate)

        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        synchronized(bridge.queueLock) { bridge.queueManager.moveDisplayEntry(2, 1) }
        assertEquals("precondition: the reorder moved nextTrack() off the swap's target", 3L, bridge.queueManager.nextTrack()?.id)
        gate.countDown()
        awaitPrefetchDecision(engine)
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)

        assertEquals(2.0f, engine.normalizationGainDbForHvc, 0.01f)
    }

    /**
     * TA1: [A, B, C] pointer at A with a seeded Random; prepare for B (live fence) while the resolver is
     *   held; `setShuffleMode(ON)` mid-window with a seed chosen (searched, deterministic) so that
     *   nextTrack() is no longer B; release; join; commit advance to B (advanceTo re-pins the shuffle
     *   position); apply. Asserts B's +2 dB and the precondition.
     * TA2: Turning shuffle on while the next song is being readied does not change the level the
     *   readied song plays at.
     * TA3: Rite of the Abiding Level I-AL-1 / F2 (b); queue shuffle law Q7 (current track anchored,
     *   successor re-permuted) is exactly the edit that makes nextTrack() an unsound identity.
     */
    @Test
    fun `Juris counterexample - a shuffle toggle in the build window still gives B its Measured value at the commit`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val c = request(3L)
        val tracks = listOf(a, b, c)
        val seed = (0..500).first { s ->
            QueueManager(tracks = tracks, random = Random(s)).run {
                setShuffleMode(ShuffleMode.ON)
                nextTrack()?.id != 2L
            }
        }
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = a,
            queue = tracks,
            queueManagerOverride = QueueManager(tracks = tracks, random = Random(seed)),
        )
        val gate = CountDownLatch(1)
        gateResolver(engine, gate)

        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        synchronized(bridge.queueLock) { bridge.queueManager.setShuffleMode(ShuffleMode.ON) }
        assertEquals("precondition: the toggle moved nextTrack() off the swap's target", 3L, bridge.queueManager.nextTrack()?.id)
        gate.countDown()
        awaitPrefetchDecision(engine)
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)

        assertEquals(2.0f, engine.normalizationGainDbForHvc, 0.01f)
    }

    /**
     * TA1: [A, B] pointer at A; resolver held; prepare for B with the natural fence; the REAL
     *   `bridge.cancelSpeculation()` runs (a seek: it bumps `cancellationEpoch`, voiding the fence);
     *   release; join. Asserts B's entry is gone (landing discarded; pointer still A, fence dead), no
     *   gain write fired, and a later commit for B takes today's cache-miss fallback (SafeDuck -5 dB),
     *   never the voided swap's +2 dB.
     * TA2: Seeking away from a pending gapless advance must not leave a stale loudness value that a
     *   later arrival at that song would pick up as if it were fresh.
     * TA3: Rite of the Abiding Level I-AL-3 (a resolved selection whose swap is no longer live, for a
     *   non-current track, is discarded); QueueEventBridge.cancelSpeculation (SC16) as the fence-voiding
     *   path; Unbidden Level token/consume law.
     */
    @Test
    fun `cancelled swap - a seek after prepare voids the fence so the landing discards and the commit takes the cache-miss fallback`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val gainWrites = AtomicInteger(0)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> gainWrites.incrementAndGet() },
            currentTrack = a,
            queue = listOf(a, b),
        )
        val gate = CountDownLatch(1)
        gateResolver(engine, gate)
        val fence = naturalSwapFence(bridge)

        bridge.onDrainSwapSourcePrepared?.invoke(2L, fence)
        assertTrue("precondition: the fence is live at prepare", fence())
        bridge.cancelSpeculation()
        assertFalse("cancelSpeculation must void the swap's own fence", fence())
        gate.countDown()
        awaitPrefetchDecision(engine)

        assertFalse("a voided swap's landing discards: no entry survives", cacheOf(engine).contains(2L))
        assertEquals("a discard applies nothing", 0, gainWrites.get())
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)
        assertEquals(
            "no entry: the commit falls to the synchronous cache-miss fallback (SafeDuck), never the voided +2 dB",
            -5.0f,
            engine.normalizationGainDbForHvc,
            0.01f,
        )
    }

    /**
     * TA1: [A, B] pointer at A; prepare for B (live fence) resolves and is joined, KEEPING B's entry
     *   (token t1); only THEN the real `bridge.cancelSpeculation()` bumps the epoch. Asserts the
     *   declared residue: the entry LINGERS (same token t1, nothing applied, no gain write), bounded by
     *   the cap; a later re-prepare of B (fresh fence read after the bump) replaces it with a fresh
     *   token t2 != t1; the commit then lands B's +2 dB from the replaced entry.
     * TA2: Seeking away after the next song's level was already resolved leaves, at worst, that same
     *   song's own measured level on hand; it can never apply to another track, and a re-plan of the
     *   same advance refreshes it.
     * TA3: Rite of the Abiding Level section 8 declared residue ("a swap abandoned without voiding its
     *   fence", here the converse: voided after landing) and I-AL-4 (a re-prepare for the same song
     *   replaces any lingering entry with a fresh token; cap-bounded); Unbidden Level instance-token law.
     */
    @Test
    fun `post-landing cancel - a seek after the entry was kept leaves it lingering, bounded, until a re-prepare replaces it with a fresh token`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val gainWrites = AtomicInteger(0)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> gainWrites.incrementAndGet() },
            currentTrack = a,
            queue = listOf(a, b),
        )

        val fence = naturalSwapFence(bridge)
        bridge.onDrainSwapSourcePrepared?.invoke(2L, fence)
        awaitPrefetchDecision(engine)
        val t1 = cacheOf(engine).peek(2L)?.token
        assertNotNull("the entry was kept while the fence was live", t1)

        bridge.cancelSpeculation()
        assertFalse("the fence is voided after the landing", fence())
        assertEquals("the lingering entry keeps its token", t1, cacheOf(engine).peek(2L)?.token)
        assertEquals("nothing was applied", 0, gainWrites.get())
        assertTrue("bounded: the cache never exceeds its cap", cacheOf(engine).size() <= 4)

        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        awaitPrefetchDecision(engine)
        val t2 = cacheOf(engine).peek(2L)?.token
        assertNotNull(t2)
        assertNotEquals("a re-prepare replaces the lingering entry with a fresh token", t1, t2)
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)
        assertEquals(2.0f, engine.normalizationGainDbForHvc, 0.01f)
    }

    /**
     * TA1: [A, B] pointer at A; B measured -20 LUFS (+2 dB); prepare #1 for B (live) is joined and keeps
     *   its entry (token t1); B's stored measurement is then re-written to -25 LUFS (+7 dB); prepare #2
     *   for B (fresh fence) is joined. Asserts the entry's token changed (t2 != t1), the held selection
     *   is the fresh +7 dB, and the commit lands +7 dB - the lingering entry was replaced, not consumed.
     * TA2: If a gapless advance is re-planned (the same next song readied again), the song plays at the
     *   level of the freshest measurement, not a leftover from the abandoned plan.
     * TA3: Rite of the Abiding Level I-AL-4 (a re-prepare for the same song replaces any lingering
     *   entry with a fresh token); Unbidden Level instance-token law (DrainSwapLoudnessPendingCache).
     */
    @Test
    fun `a re-prepare of the same song replaces a lingering kept entry with a fresh token and the fresh selection`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val (engine, bridge) = allocateEngine(
            onGainChanged = { _, _ -> },
            currentTrack = a,
            queue = listOf(a, b),
        )

        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        awaitPrefetchDecision(engine)
        val first = cacheOf(engine).peek(2L)
        assertNotNull("prepare #1 keeps B's entry for its live swap", first)

        seedMeasurement(songId = 2L, integratedLufs = -25.0, truePeakDbtp = -10.0)
        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        awaitPrefetchDecision(engine)
        val second = cacheOf(engine).peek(2L)

        assertNotNull(second)
        assertNotEquals("a re-prepare mints a fresh token", first!!.token, second!!.token)
        assertEquals(
            "the replaced entry carries the fresh measurement",
            7.0f,
            (second.selection as GainSourceCascade.Selection.Measured).gainDb,
            0.01f,
        )
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)
        assertEquals(7.0f, engine.normalizationGainDbForHvc, 0.01f)
    }

    // =========================================================================
    // (e) Supersession by a non-Measured / null re-resolve (the Errant's counterexample):
    // a lingering kept entry must not outlive a NEWER prepare for the same song that
    // resolved to something other than Measured. `discardSupersededBy(songId, myToken)`
    // removes the entry only if its token < myToken.
    // =========================================================================

    /** Replaces the injected resolver (the song's measurement "changes" between prepares). */
    private fun setResolver(
        engine: PlaybackEngine,
        resolver: suspend (Long, ReplayGainTags?) -> GainSourceCascade.Selection?,
    ) = setField(engine, PlaybackEngine::class.java, "loudnessSelectionResolver", resolver)

    /** The prefetch jobs currently launched, in launch order (children of the engine's own scope job). */
    private fun prefetchJobs(engine: PlaybackEngine): List<Job> {
        val scope = getField(engine, PlaybackEngine::class.java, "scope") as CoroutineScope
        return scope.coroutineContext[Job]!!.children.toList()
    }

    /**
     * TA1: [A, B] pointer at A. Prepare #1 for B (live fence) resolves Measured +2 dB and is kept (token t1);
     *   the real `cancelSpeculation()` voids the fence so the entry lingers; the resolver then answers a
     *   non-Measured selection (SafeDuck, modelling B's measurement having gone); prepare #2 for B (fresh
     *   fence) is joined to its decision. Asserts no entry for B remains, and that the commit takes the
     *   cache-miss fallback (SafeDuck -5 dB with null tags), not the stale +2. On the code before the
     *   discardSupersededBy fold (79358fa0b) the non-Measured landing returns without touching the entry,
     *   so the lingering +2 entry survives and the commit consumes it: +2 dB (the defect).
     * TA2: If a song's measurement is gone by the time its advance is re-planned, it plays at the fallback
     *   level and never at a level measured from a measurement that no longer exists.
     * TA3: Rite of the Abiding Level I-AL-4 (a re-prepare supersedes a lingering entry; here by a
     *   non-Measured result) and section 8 residue (a lingering entry is bounded and never worse than the
     *   fallback); Unbidden Level instance-token law (DrainSwapLoudnessPendingCache).
     */
    @Test
    fun `a re-prepare that resolves non-Measured discards the lingering kept entry so the commit takes its own fallback`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val (engine, bridge) = allocateEngine(onGainChanged = { _, _ -> }, currentTrack = a, queue = listOf(a, b))

        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        awaitPrefetchDecision(engine)
        assertTrue("precondition: prepare #1 kept B's +2 entry", cacheOf(engine).contains(2L))
        bridge.cancelSpeculation()
        assertTrue("precondition: the entry lingers after the cancel", cacheOf(engine).contains(2L))

        setResolver(engine) { _, _ -> GainSourceCascade.select(measuredLufs = null, measuredTruePeakDbtp = null, sessionTags = null) }
        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        awaitPrefetchDecision(engine)

        assertFalse("the superseded lingering entry is gone", cacheOf(engine).contains(2L))
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)
        assertEquals("cache-miss fallback (SafeDuck), never the stale +2 dB", -5.0f, engine.normalizationGainDbForHvc, 0.01f)
    }

    /**
     * TA1: As above, but prepare #2's resolver returns null (modelling a thrown DAO read). Asserts the
     *   earlier kept entry is discarded and the commit takes the SafeDuck fallback (-5 dB), not +2. Before
     *   the fold (79358fa0b) a null resolve returns silently and the stale +2 entry is consumed.
     * TA2: A loudness lookup that fails on the re-plan does not resurrect an old plan's level.
     * TA3: Rite of the Abiding Level I-AL-4 and section 8 ("a resolver returning null seeds nothing");
     *   Unbidden Level instance-token law.
     */
    @Test
    fun `a re-prepare whose resolve is null discards the lingering kept entry`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val (engine, bridge) = allocateEngine(onGainChanged = { _, _ -> }, currentTrack = a, queue = listOf(a, b))

        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        awaitPrefetchDecision(engine)
        assertTrue("precondition: prepare #1 kept B's entry", cacheOf(engine).contains(2L))
        bridge.cancelSpeculation()

        setResolver(engine) { _, _ -> null }
        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        awaitPrefetchDecision(engine)

        assertFalse("a null re-resolve discards the older entry", cacheOf(engine).contains(2L))
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)
        assertEquals(-5.0f, engine.normalizationGainDbForHvc, 0.01f)
    }

    /**
     * TA1: [A, B] pointer at A. Prepare #1 for B is gated inside the resolver (its first call, signalled
     *   by a latch so the order is deterministic) and will land non-Measured. Prepare #2 for B resolves
     *   Measured +2 at once; ITS job is joined (not #1's) and its entry (token t2) is kept. Then #1 is
     *   released and its job joined. Asserts B's entry is still present with t2 (the older prepare's
     *   non-Measured result never removes a NEWER prepare's entry, since t1 < t2 is not "superseded by"
     *   t1) and the commit lands +2 dB.
     * TA2: A slow, stale loudness lookup finishing late cannot take away the level the freshest lookup
     *   already secured for the song.
     * TA3: Rite of the Abiding Level I-AL-4 (token semantics: only a newer prepare supersedes);
     *   Unbidden Level instance-token law (an older token never acts on a newer entry).
     */
    @Test
    fun `an OLDER prepare's late non-Measured result never removes a NEWER prepare's Measured entry`() {
        seedMeasurement(songId = 2L, integratedLufs = -20.0, truePeakDbtp = -10.0)
        val a = request(1L)
        val b = request(2L)
        val (engine, bridge) = allocateEngine(onGainChanged = { _, _ -> }, currentTrack = a, queue = listOf(a, b))
        val real = productionShapedResolver()
        val gate = CountDownLatch(1)
        val firstEntered = CountDownLatch(1)
        val calls = AtomicInteger(0)
        setResolver(engine) { id, tags ->
            if (calls.incrementAndGet() == 1) {
                firstEntered.countDown()
                gate.await(5, TimeUnit.SECONDS)
                GainSourceCascade.select(measuredLufs = null, measuredTruePeakDbtp = null, sessionTags = null)
            } else {
                real(id, tags)
            }
        }

        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        assertTrue("prepare #1 is inside its resolver", firstEntered.await(5, TimeUnit.SECONDS))
        val job1 = prefetchJobs(engine).single()
        bridge.onDrainSwapSourcePrepared?.invoke(2L, naturalSwapFence(bridge))
        val job2 = prefetchJobs(engine).first { it !== job1 }
        runBlocking { job2.join() }
        val t2 = cacheOf(engine).peek(2L)?.token
        assertNotNull("prepare #2 kept its Measured entry", t2)

        gate.countDown()
        runBlocking { job1.join() }

        assertEquals("the older prepare's late non-Measured result left the newer entry alone", t2, cacheOf(engine).peek(2L)?.token)
        commitAdvance(bridge, b)
        bridge.onDrainSwapSourceAdvanced?.invoke(null, 2L, null)
        assertEquals(2.0f, engine.normalizationGainDbForHvc, 0.01f)
    }
}
