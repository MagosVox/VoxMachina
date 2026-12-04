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

import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.data.loudness.GainSourceCascade
import com.voxmachinaaudio.player.engine.gain.DisplayedNormalization
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache
import com.voxmachinaaudio.player.engine.gain.LoudnessLevel
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.NO_CEILING_DB
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.NormalizationWrite
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.engine.queue.PlaybackQueueCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.QueueCommand
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.pow

/**
 * Rite of the True Boundary G2 - the engine-side wiring of the digital normalization
 * staging (`memory/proposed/campaign_rite_of_the_true_boundary.md` section 6 G2; I-TB-3, F6 (a)).
 *
 * **Reach.** [QueueEventBridge]'s `commitCallback` and `applyBoundaryTransition` run on the
 * pacing thread inside a real [com.voxmachinaaudio.player.engine.session.PacedStreamingSession]
 * and cannot be driven from a JVM test (the same ceiling
 * [com.voxmachinaaudio.player.engine.queue.HeardLevelBoundaryTest] and
 * [PlaybackEnginePrefetchLoudnessGainDrainSwapTest] document); [PlaybackEngine]'s own
 * constructor loads the native transport library and cannot run either. This suite therefore
 * follows the sibling idiom: an Unsafe-allocated [PlaybackEngine] and [QueueEventBridge], the
 * engine's REAL hook installer (`installNormalizationBoundaryHooks`, the body `init` calls) run
 * on them, and the bodies drive the REAL hook fields on the bridge in the sequence
 * `commitCallback` performs. Because [drainSwapCommit] is a hand-mirror of that sequence (a
 * mirror survives deletion of the production wiring it imitates), the LAST section of this file
 * pins the production call sites themselves by source structure (the
 * `PlaybackServiceRgLambdaWiringTest` precedent): order and presence of every hook call in
 * `commitCallback`, `handleBoundaryEvent`, `applyBoundaryTransition`, `cancelSpeculation`, the
 * T14 site, the session's write-mode mapping, the dispatcher's new-transport capture, and the
 * native entry points' calls. `cancelSpeculation`, the SC24 discard path of `handleBoundaryEvent`
 * and the async prefetch backstop are driven for real.
 *
 * Expected scalars are hand-computed ([rg]: 10^((tagDb - 5)/20), the classic-RG to R128 offset
 * and no peak gate for attenuation), never read from `ReplayGainScalar`.
 *
 * Each test carries its own TA1 / TA2 / TA3 (Doctrine/test_attestation_charter.md).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEngineTrueBoundaryStagingTest {

    private data class NormWrite(val linear: Float, val write: NormalizationWrite, val ceiling: Float = NO_CEILING_DB)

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

    private val norms = mutableListOf<NormWrite>()
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
        scopes.clear()
    }

    /** Whitespace-tolerant `contains`: any run of whitespace in [literal] matches any run (or none) in [src]. */
    private fun looseContains(src: String, literal: String): Boolean =
        literal.trim().split(Regex("\\s+")).joinToString("\\s*") { Regex.escape(it) }.toRegex().containsMatchIn(src)
    private val pairs = mutableListOf<Pair<Float, Float>>()

    private class Rig(val engine: PlaybackEngine, val gc: GainController, val bridge: QueueEventBridge)

    private fun request(id: Long) = OneFilePlaybackRequest(id = id, uriString = "content://stub/$id", displayName = "Track $id")

    /** Hand ReplayGain scalar of a tag in dB: 10^((tag - 5)/20) (attenuation only, so no peak gate). */
    private fun rg(tagDb: Double): Float = 10f.pow((tagDb.toFloat() + (-5.0f)) / 20f)

    /**
     * An Unsafe-allocated bridge with the fields the driven paths touch (`cancelSpeculation`,
     * `handleBoundaryEvent`'s SC24 discard, the backstop's queue read) set as production
     * initialises them.
     */
    private fun allocateBridge(currentTrack: OneFilePlaybackRequest?): QueueEventBridge {
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        setField(bridge, QueueEventBridge::class.java, "pendingTransitions", ConcurrentLinkedDeque<QueueEventBridge.PendingTransition>())
        setField(bridge, QueueEventBridge::class.java, "pendingTransitionCount", AtomicInteger(0))
        setField(bridge, QueueEventBridge::class.java, "_isPrewarmActive", kotlinx.coroutines.flow.MutableStateFlow(false))
        setField(bridge, QueueEventBridge::class.java, "cancellationEpoch", AtomicInteger(0))
        setField(bridge, QueueEventBridge::class.java, "getActiveSession", { null })
        setField(bridge, QueueEventBridge::class.java, "getActiveFidelityPolicy", { com.voxmachinaaudio.player.common.FidelityPolicy.WIDE })
        setField(bridge, QueueEventBridge::class.java, "queueCoordinator", PlaybackQueueCoordinator(QueueManager(tracks = emptyList())))
        setField(bridge, QueueEventBridge::class.java, "queueManager", QueueManager(tracks = listOfNotNull(currentTrack)))
        setField(bridge, QueueEventBridge::class.java, "queueLock", Any())
        setField(bridge, QueueEventBridge::class.java, "passagePublishLock", Any())
        return bridge
    }

    /**
     * The engine's ONE split-opted GainController with the engine's RG state live and in TRACK
     * mode, its pending window derived from the bridge's own count exactly as the production
     * constructor site wires it (pinned structurally below), and the REAL hook installer run.
     */
    private fun allocateRig(
        currentTrack: OneFilePlaybackRequest? = null,
        normalizationSource: NormalizationSource = NormalizationSource.REPLAYGAIN,
        resolver: (suspend (Long, ReplayGainTags?) -> GainSourceCascade.Selection?)? = null,
    ): Rig {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine)
        installTemperedPublisher(engine)
        val bridge = allocateBridge(currentTrack)
        val gc = GainController(
            dvcEnabled = { true },
            onGainChanged = { l, r -> pairs.add(l to r) },
            onNormalizationChanged = { linear, write -> synchronized(norms) { norms.add(NormWrite(linear.factor, write, linear.ceiling)) } },
            pendingBoundaries = { bridge.pendingTransitionCount.get() },
        )
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(normalizationSource)
        setField(engine, PlaybackEngine::class.java, "gainController", gc)
        setField(engine, PlaybackEngine::class.java, "queueEventBridge", bridge)
        setField(engine, PlaybackEngine::class.java, "replayGainEnabledLive", true)
        setField(engine, PlaybackEngine::class.java, "replayGainModeLive", ReplayGainMode.TRACK)
        setField(engine, PlaybackEngine::class.java, "cachedReplayGainTags", null)
        setField(engine, PlaybackEngine::class.java, "appContext", RuntimeEnvironment.getApplication())
        val rigScope = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scopes.add(it) }
        setField(engine, PlaybackEngine::class.java, "scope", rigScope)
        setField(engine, PlaybackEngine::class.java, "drainSwapLoudnessCache", DrainSwapLoudnessPendingCache())
        setField(engine, PlaybackEngine::class.java, "loudnessSelectionResolver", resolver)
        // The REAL wiring body `init` calls - not a copy of it.
        engine.installNormalizationBoundaryHooks()
        return Rig(engine, gc, bridge)
    }

    private fun tags(trackGainDb: Float) =
        ReplayGainTags(trackGainDb = trackGainDb, albumGainDb = null, trackPeakLinear = 0.5f, albumPeakLinear = null)

    /**
     * `commitCallback`'s own sequence through the REAL hooks: the engine's shared seed (HW
     * suppressed) under the bracket, [beforePush] in the span the controller's arm alone covers,
     * then the PendingTransition pushed with the captured display state, the count raised right
     * after the push, and the pushed hook in a `finally` over the whole span. A hand-mirror: the
     * structural pins at the end of this file hold the production order.
     */
    private fun drainSwapCommit(
        rig: Rig,
        incoming: ReplayGainTags,
        generation: Long = 0L,
        beforePush: () -> Unit = {},
    ): QueueEventBridge.PendingTransition {
        try {
            val bracket = rig.bridge.stageNormalizationAround!!
            val captured = bracket {
                rig.engine.seedReplayGain(incoming, isOpus = false, suppressHardwareBoundary = true)
            }
            beforePush()
            val pt = QueueEventBridge.PendingTransition(
                generation = generation, newTrackOffsetFrames = 0L, newDurationFrames = 1000L,
                trackName = "incoming", request = request(7L), sourceMetadata = null, fileDurationMs = null,
                fromTrack = null, epoch = rig.bridge.cancellationEpoch.get(), displayCommands = emptyList(),
                displayedNormalization = captured,
            )
            rig.bridge.pendingTransitions.addLast(pt)
            rig.bridge.pendingTransitionCount.incrementAndGet()
            return pt
        } finally {
            rig.bridge.onNormalizationBoundaryPushed!!.invoke()
        }
    }

    /** `handleBoundaryEvent` -> `applyBoundaryTransition`'s own order for the applied path:
     *  pop, decrement, then the REAL reached hook with the transition's captured state. */
    private fun boundaryApplied(rig: Rig, pt: QueueEventBridge.PendingTransition) {
        assertEquals(pt, rig.bridge.pendingTransitions.pollFirst())
        rig.bridge.pendingTransitionCount.decrementAndGet()
        rig.bridge.onNormalizationBoundaryReached!!.invoke(pt.displayedNormalization)
    }

    // =====================================================================================
    // Wiring presence (Scrutator P1)
    // =====================================================================================

    /**
     * TA1: the engine's REAL hook installer leaves all four bridge hooks non-null, and the bracket
     * reached THROUGH the bridge's field produces exactly one STAGE (-6 dB tag, hand value) and
     * returns the incoming display state; the pushed / reached / cleared hooks each reach the
     * controller (arm drops; displayed publishes; arm re-drops on clear).
     * TA2: gapless albums of differing gain change level at the record's boundary; were a hook
     * assignment dropped, every write would land LIVE and the old track's tail would be re-levelled
     * up to 30 s early with the feature silently inert.
     * TA3: I-TB-3 (staged at the commit, promoted at the boundary); the hooks are null-safe
     * `?.invoke`, so presence is the only proof the feature is on.
     * Fails if: any of the four assignments in `installNormalizationBoundaryHooks` is deleted or
     * points at the wrong controller method.
     */
    @Test
    fun `installNormalizationBoundaryHooks wires all four hooks and the bridge bracket stages exactly once`() {
        val rig = allocateRig()
        assertNotNull(rig.bridge.stageNormalizationAround)
        assertNotNull(rig.bridge.onNormalizationBoundaryPushed)
        assertNotNull(rig.bridge.onNormalizationBoundaryReached)
        assertNotNull(rig.bridge.onNormalizationBoundaryCleared)

        assertEquals("sanity: the hand scalar is the documented dB law (-6 tag, -5 dB R128 offset)", 10.0.pow(-11.0 / 20.0).toFloat(), rg(-6.0), 1e-6f)
        rig.engine.seedReplayGain(tags(0f), isOpus = false)
        norms.clear()
        val captured = rig.bridge.stageNormalizationAround!!.invoke {
            rig.engine.seedReplayGain(tags(-6f), isOpus = false, suppressHardwareBoundary = true)
        }
        assertEquals(listOf(NormWrite(rg(-6.0), NormalizationWrite.STAGE_AT_BOUNDARY)), norms)
        assertEquals(DisplayedNormalization(NormalizationSource.REPLAYGAIN, RgSink.DIGITAL, rg(-6.0), LoudnessLevel.UNITY), captured)
        assertTrue("armed until the push", rig.gc.boundaryStagingArmed)

        // The other three hooks reach the controller too.
        rig.bridge.pendingTransitionCount.incrementAndGet()
        rig.bridge.onNormalizationBoundaryPushed!!.invoke()
        assertFalse(rig.gc.boundaryStagingArmed)
        rig.bridge.pendingTransitionCount.decrementAndGet()
        rig.bridge.onNormalizationBoundaryReached!!.invoke(captured)
        assertEquals(rg(-6.0), rig.gc.displayedReplayGainLinear,1e-6f)
        rig.bridge.stageNormalizationAround!!.invoke { }
        assertTrue(rig.gc.boundaryStagingArmed)
        rig.bridge.onNormalizationBoundaryCleared!!.invoke()
        assertFalse(rig.gc.boundaryStagingArmed)
    }

    /**
     * TA1 (the one link a JVM test cannot run - `init` itself): PlaybackEngine's source calls
     * `installNormalizationBoundaryHooks()` from its `init` block exactly once, and the installer
     * assigns each of the four bridge hooks exactly once.
     * TA2: as the test above - a feature that is wired in the installer but never called from
     * `init` is inert on every device.
     * TA3: I-TB-3; the `PlaybackServiceRgLambdaWiringTest` structural-pin precedent.
     * Fails if: the call is removed from `init`, moved out of the block, or duplicated.
     */
    @Test
    fun `init calls installNormalizationBoundaryHooks and the installer assigns all four hooks`() {
        val src = productionSource("java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        assertEquals(1, "\\n\\s*installNormalizationBoundaryHooks\\(\\)".toRegex().findAll(src).count())
        val callIdx = src.indexOf("\n        installNormalizationBoundaryHooks()")
        assertTrue("the call is at init-body indentation", callIdx > 0)
        val initIdx = src.lastIndexOf("\n    init {", callIdx)
        assertTrue("an init block opens before the call", initIdx > 0)
        assertTrue("the call sits inside that init block (no block close between)", !src.substring(initIdx + 1, callIdx).contains("\n    }"))
        for (hook in listOf("stageNormalizationAround", "onNormalizationBoundaryPushed", "onNormalizationBoundaryReached", "onNormalizationBoundaryCleared")) {
            assertEquals("one assignment of $hook", 1, "queueEventBridge\\.$hook\\s*=".toRegex().findAll(src).count())
        }
    }

    // =====================================================================================
    // The commit, the toggles, the clears
    // =====================================================================================

    /**
     * TA1: a cold-start seed writes LIVE; the drain-swap bracket then stages exactly once with the
     * incoming scalar (tag -6 dB, hand value), counts one pending boundary, captures the incoming
     * track's display state on the PendingTransition, and the card still shows the outgoing track.
     * TA2: on a gapless change the new track's normalization level is committed once, at the
     * record's boundary, while the card keeps naming the track still audible.
     * TA3: I-TB-3; F6 (a); queue_charter section TR6(a) item 5.
     * Fails if: the seed is not routed through the bracket (writes LIVE) or stages twice.
     */
    @Test
    fun `drain-swap commit stages exactly once with the incoming track's scalar`() {
        val rig = allocateRig()
        rig.engine.seedReplayGain(tags(0f), isOpus = false)                 // cold start: LIVE
        assertEquals(NormalizationWrite.LIVE, norms.last().write)
        norms.clear()

        val pt = drainSwapCommit(rig, tags(-6f))

        assertEquals(listOf(NormWrite(rg(-6.0), NormalizationWrite.STAGE_AT_BOUNDARY)), norms)
        assertEquals(1, rig.bridge.pendingTransitionCount.get())
        assertEquals("the captured display state is the incoming track's", rg(-6.0), pt.displayedNormalization!!.replayGainLinear,1e-6f)
        assertEquals("the card still shows the outgoing track", rg(0.0), rig.gc.displayedReplayGainLinear,1e-6f)
    }

    /**
     * TA1: the T14 path - `cancelSpeculation` (which fires the cleared hook, as the T14 site's own
     * call does; that call is pinned structurally below) and then the SAME seed with NO bracket -
     * writes LIVE (-3 dB tag) and the card follows at once.
     * TA2: a tap-to-cut that flushes the ring re-levels the new track immediately; nothing waits for a boundary that was
     * flushed away. (A faded skip does not flush: its seed lands in the unplaced entry and B is levelled from the crossfade's edge;
     * that route is GainControllerSkipFadeRouteTest and GlidingLevelRitePinTest.)
     * TA3: I-TB-3 (the flush route only: the reservoir is flushed first, so at-once is exact; Gliding Level G3 re-evaluated, scope narrowed
     * to the flush fallback); the shared callback `onDrainSwapSourceAdvanced` must not stage.
     * Fails if: the bracket-less seed stops writing LIVE (a path without `stageNormalizationAround` begins
     * to stage). It calls `seedReplayGain` directly, so it CANNOT detect staging moving into the shared
     * `onDrainSwapSourceAdvanced` callback; structural pin 1 is what catches that.
     */
    @Test
    fun `T14 path has no bracket - its seed is a live write`() {
        val rig = allocateRig()
        drainSwapCommit(rig, tags(-6f))                                      // a superseded gapless commit
        norms.clear()

        rig.bridge.cancelSpeculation()
        rig.engine.seedReplayGain(tags(-3f), isOpus = false, suppressHardwareBoundary = true)

        assertEquals(listOf(NormWrite(rg(-3.0), NormalizationWrite.LIVE)), norms)
        assertEquals(rg(-3.0), rig.gc.displayedReplayGainLinear,1e-6f)
    }

    /**
     * TA1: a mode toggle (TRACK to ALBUM and back) while a boundary is pending, through the
     * engine's own setter, is UPDATE_PENDING each time with the hand value of the selected mode
     * (album tag -9 dB, track tag -6 dB), never LIVE.
     * TA2: flipping album/track mode mid-song re-levels the NEXT track, not the one playing.
     * TA3: I-TB-4 (one owner for every writer); Juris: a toggle inside the window writes pending.
     * Fails if: `setReplayGainMode` bypasses the controller owner or the window is not honoured.
     */
    @Test
    fun `mode toggle while pending updates the pending entry`() {
        val rig = allocateRig()
        val incoming = ReplayGainTags(trackGainDb = -6f, albumGainDb = -9f, trackPeakLinear = 0.5f, albumPeakLinear = 0.5f)
        drainSwapCommit(rig, incoming)
        norms.clear()

        rig.engine.setReplayGainMode(ReplayGainMode.ALBUM)
        assertEquals(listOf(NormWrite(rg(-9.0), NormalizationWrite.UPDATE_PENDING)), norms)
        rig.engine.setReplayGainMode(ReplayGainMode.TRACK)
        assertEquals(NormWrite(rg(-6.0), NormalizationWrite.UPDATE_PENDING), norms.last())
        assertEquals(1, rig.bridge.pendingTransitionCount.get())
    }

    /**
     * TA1 (the F6 selector sub-case at the engine): a RG-to-LOUDNESS flip 5 s into the window,
     * through the engine's own setters, leaves the card's label and value the outgoing track's
     * (REPLAYGAIN, tag -2 dB) until the boundary; the loudness write is UPDATE_PENDING; at the
     * boundary the card is LOUDNESS and the HVC dB reads the landed +2 dB.
     * TA2: toggling the normalization source mid-track does not relabel or re-figure the card while
     * the outgoing track's gain is what is heard.
     * TA3: F6 (a) selector sub-case (Juris P1); I-TB-5.
     * Fails if: the card reads the live selector instead of the displayed state.
     */
    @Test
    fun `RG to LOUDNESS flip inside the window - card keeps the outgoing label and value until the boundary`() {
        val rig = allocateRig()
        rig.engine.seedReplayGain(tags(-2f), isOpus = false)
        val pt = drainSwapCommit(rig, tags(-6f))
        norms.clear()

        rig.engine.setNormalizationSource(NormalizationSource.LOUDNESS)
        rig.engine.seedLoudnessGain(GainSourceCascade.select(measuredLufs = -20.0, measuredTruePeakDbtp = -10.0, sessionTags = null), suppressHardwareBoundary = true, songId = 1L)
        assertEquals(NormalizationWrite.UPDATE_PENDING, norms.last().write)
        assertEquals(NormalizationSource.REPLAYGAIN to rg(-2.0), rig.gc.activeDigitalNormalization)
        assertEquals(NormalizationSource.REPLAYGAIN, rig.gc.displayedNormalizationSource)

        boundaryApplied(rig, pt)                                             // the last boundary: displayed := live
        assertEquals(NormalizationSource.LOUDNESS, rig.gc.activeDigitalNormalization!!.first)
        assertEquals(2.0f, rig.engine.normalizationGainDbForHvc, 0.01f)
    }

    /**
     * TA1: Juris's counterexample - gains tag 0 and tag -6, a skip 5 s after the commit:
     * `cancelSpeculation` on the REAL bridge zeroes its ledger and fires the cleared hook, nothing
     * stays pending, displayed == live == the -6 tag, and the next write is LIVE.
     * TA2: skipping or seeking soon after a gapless commit leaves the next track at its own level,
     * not stranded at the previous track's level for its whole length.
     * TA3: I-TB-3 (marker loss: nothing stranded).
     * Fails if: `cancelSpeculation` stops calling `onNormalizationBoundaryCleared`.
     */
    @Test
    fun `skip after the commit - cancelSpeculation clears the window - nothing stranded`() {
        val rig = allocateRig()
        rig.engine.seedReplayGain(tags(0f), isOpus = false)
        drainSwapCommit(rig, tags(-6f))
        assertEquals(1, rig.bridge.pendingTransitionCount.get())

        rig.bridge.cancelSpeculation()                                       // skipNext / seek with pending / jump / stop

        assertEquals(0, rig.bridge.pendingTransitionCount.get())
        assertFalse(rig.gc.boundaryStagingArmed)
        assertEquals(rg(-6.0), rig.gc.displayedReplayGainLinear,1e-6f)
        norms.clear()
        rig.engine.seedReplayGain(tags(-1f), isOpus = false)
        assertEquals(NormalizationWrite.LIVE, norms.last().write)
    }

    /**
     * TA1 (G2 final fixup): through the REAL hooks and the engine's REAL setters - an ALBUM-mode
     * writer on another thread, released by a latch BETWEEN the bracket's close and the bridge's
     * push (count 0, deque empty), is routed UPDATE_PENDING carrying ITS value (album tag -9 dB)
     * because the controller is still armed; liveness: the writer is observed done before the
     * push. A throw before the push (the commit site's `finally`, mirrored) leaves count and deque
     * at zero and the arm down, so the next write is LIVE.
     * TA2: a mode toggle in the microseconds between a gapless commit's stage and its push never
     * steps the outgoing track early; a commit that fails before its push leaves no phantom
     * boundary for the next skip or seek to trip on.
     * TA3: push, then count, then marker - queue_charter.md section TR6(a) item 5 / TR6(b) item 6 (F5); the §SC23 commit-site comment, QueueEventBridge.kt:4696; I-TB-3 / I-TB-4.
     * Fails if: the arm is dropped by the bracket instead of by the pushed hook, or the pushed
     * hook is not called from the `finally`.
     */
    @Test
    fun `writer between the seed and the push is UPDATE_PENDING - a throw before the push leaves count and deque at zero`() {
        val rig = allocateRig()
        rig.engine.seedReplayGain(tags(-2f), isOpus = false)
        norms.clear()
        val incoming = ReplayGainTags(trackGainDb = -6f, albumGainDb = -9f, trackPeakLinear = 0.5f, albumPeakLinear = 0.5f)
        val betweenSeedAndPush = CountDownLatch(1)
        val writerDone = CountDownLatch(1)
        val writer = Thread {
            betweenSeedAndPush.await(5, TimeUnit.SECONDS)
            rig.engine.setReplayGainMode(ReplayGainMode.ALBUM)                // the engine's own setter
            writerDone.countDown()
        }
        writer.start()

        val pt = drainSwapCommit(rig, incoming, beforePush = {
            assertTrue("armed across the span before the push", rig.gc.boundaryStagingArmed)
            assertEquals(0, rig.bridge.pendingTransitionCount.get())
            betweenSeedAndPush.countDown()
            assertTrue("liveness: the writer ran inside the gap", writerDone.await(5, TimeUnit.SECONDS))
        })
        writer.join(5000)

        val writes = synchronized(norms) { norms.toList() }
        assertEquals(
            listOf(
                NormWrite(rg(-6.0), NormalizationWrite.STAGE_AT_BOUNDARY),
                NormWrite(rg(-9.0), NormalizationWrite.UPDATE_PENDING),
            ),
            writes,
        )
        assertFalse(rig.gc.boundaryStagingArmed)
        assertEquals(1, rig.bridge.pendingTransitionCount.get())
        assertEquals(1, rig.bridge.pendingTransitions.size)
        boundaryApplied(rig, pt)

        // A throw before the push: nothing pushed, nothing counted, the arm down.
        synchronized(norms) { norms.clear() }
        try {
            drainSwapCommit(rig, tags(-9f), beforePush = { throw IllegalStateException("push pre-empted") })
        } catch (expected: IllegalStateException) { /* the commit site rethrows after its finally */ }
        assertEquals(0, rig.bridge.pendingTransitionCount.get())
        assertEquals(0, rig.bridge.pendingTransitions.size)
        assertFalse(rig.gc.boundaryStagingArmed)
        rig.engine.seedReplayGain(tags(-1f), isOpus = false)
        assertEquals(NormalizationWrite.LIVE, synchronized(norms) { norms.last().write })
    }

    /**
     * TA1: `PendingTransition` carries the captured display state and each boundary publishes its
     * own (stacked: B's boundary shows B (tag -6) while C is still pending; C's shows C (tag -12)).
     * TA2: through two consecutive gapless changes the card follows each track as it is heard.
     * TA3: F6 (a); I-TB-3 (stacked swaps).
     * Fails if: `displayedNormalization` is not threaded onto the PendingTransition or the reached
     * hook is not given it.
     */
    @Test
    fun `PendingTransition carries the display state and each boundary publishes its own`() {
        val rig = allocateRig()
        rig.engine.seedReplayGain(tags(0f), isOpus = false)
        val ptB = drainSwapCommit(rig, tags(-6f))
        val ptC = drainSwapCommit(rig, tags(-12f))
        assertEquals(2, rig.bridge.pendingTransitionCount.get())
        assertEquals(rg(0.0), rig.gc.displayedReplayGainLinear,1e-6f)
        boundaryApplied(rig, ptB)
        assertEquals(rg(-6.0), rig.gc.displayedReplayGainLinear,1e-6f)
        boundaryApplied(rig, ptC)
        assertEquals(rg(-12.0), rig.gc.displayedReplayGainLinear,1e-6f)
        assertEquals(0, rig.bridge.pendingTransitionCount.get())
    }

    /**
     * TA1: the SC24 stale-generation discard, through the REAL `handleBoundaryEvent`: the ledger is
     * decremented, the reached hook fires with `null`, the window closes and displayed collapses to
     * live (tag -6) even though the display phase is discarded; the next write is LIVE.
     * TA2: a boundary whose queue changed underneath it still leaves the card and the level
     * consistent with what is playing.
     * TA3: the §SC24 generation-guard comment, QueueEventBridge.kt:1120; queue_charter.md section TR6(a) item 5 / TR6(b) item 6 (F5); F6 (a).
     * Fails if: `handleBoundaryEvent`'s discard branch stops calling the reached hook.
     */
    @Test
    fun `stale-generation boundary through the real handleBoundaryEvent closes the window`() {
        val rig = allocateRig()
        rig.engine.seedReplayGain(tags(0f), isOpus = false)
        drainSwapCommit(rig, tags(-6f), generation = 99L)                   // the coordinator is at generation 0
        assertEquals(rg(0.0), rig.gc.displayedReplayGainLinear,1e-6f)

        rig.bridge.handleBoundaryEvent(epoch = rig.bridge.cancellationEpoch.get())

        assertEquals(0, rig.bridge.pendingTransitionCount.get())
        assertTrue(rig.bridge.pendingTransitions.isEmpty())
        assertEquals("discarded boundary: displayed collapses to live", rg(-6.0), rig.gc.displayedReplayGainLinear,1e-6f)
        norms.clear()
        rig.engine.seedReplayGain(tags(-1f), isOpus = false)
        assertEquals(NormalizationWrite.LIVE, norms.last().write)
    }

    // =====================================================================================
    // The async backstop landing after the commit (Juris P1)
    // =====================================================================================

    /**
     * TA1: the prefetch backstop - the REAL `prefetchLoudnessSelectionForDrainSwap` with an injected
     * resolver held on a latch - lands AFTER the TR6(a) commit (the REAL
     * `applyDrainSwapLoudnessCorrection` inside the bracket): the commit's write is the single
     * STAGE, the backstop's late value (+2 dB measured) is UPDATE_PENDING (never LIVE), and the
     * engine's HVC capture reads it. Liveness: the landing is awaited and asserted. T14 order: the pointer
     * is already at the target, so the prepare hook's swap fence is passed inert (`{ true }`, one hook shape).
     * TA2: a loudness measurement that finishes a moment after a gapless commit never steps the
     * outgoing track's level early.
     * TA3: I-TB-3 / I-TB-4; Juris P1 (backstop after the commit).
     * Fails if: the backstop's write is not routed through the controller owner.
     */
    @Test
    fun `backstop landing after the commit is routed UPDATE_PENDING through the split-wired controller`() {
        val gate = CountDownLatch(1)
        val rig = allocateRig(
            currentTrack = request(42L),
            normalizationSource = NormalizationSource.LOUDNESS,
            resolver = { _, _ ->
                gate.await(5, TimeUnit.SECONDS)
                GainSourceCascade.select(measuredLufs = -20.0, measuredTruePeakDbtp = -10.0, sessionTags = null)   // +2 dB
            },
        )
        val prefetch = PlaybackEngine::class.java.getDeclaredMethod("prefetchLoudnessSelectionForDrainSwap", Long::class.java, Function0::class.java).apply { isAccessible = true }
        val apply = PlaybackEngine::class.java.getDeclaredMethod("applyDrainSwapLoudnessCorrection", Long::class.java, TemperedResolution::class.java).apply { isAccessible = true }

        // Prepare: the backstop is in flight, blocked on the resolver.
        prefetch.invoke(rig.engine, 42L, { true })
        norms.clear()
        // Commit, under the REAL bracket, as commitCallback's seed does (RG seed then the correction).
        rig.bridge.stageNormalizationAround!!.invoke {
            rig.engine.seedReplayGain(null, isOpus = false, suppressHardwareBoundary = true)
            apply.invoke(rig.engine, 42L, null)
        }
        rig.bridge.pendingTransitionCount.incrementAndGet()                 // the push + count
        rig.bridge.onNormalizationBoundaryPushed!!.invoke()
        assertEquals(1, synchronized(norms) { norms.count { it.write == NormalizationWrite.STAGE_AT_BOUNDARY } })
        assertTrue(synchronized(norms) { norms.none { it.write == NormalizationWrite.LIVE } })

        // Release the backstop: it lands after the commit.
        val landed = CountDownLatch(1)
        val before = synchronized(norms) { norms.size }
        val watcher = Thread {
            while (synchronized(norms) { norms.size } == before) Thread.sleep(5)
            landed.countDown()
        }
        watcher.start()
        gate.countDown()
        assertTrue("liveness: the backstop must land within the grace window", landed.await(5, TimeUnit.SECONDS))

        val last = synchronized(norms) { norms.last() }
        assertEquals(NormalizationWrite.UPDATE_PENDING, last.write)
        assertEquals(10.0.pow(2.0 / 20.0).toFloat(), last.linear, 1e-4f)
        assertEquals(2.0f, rig.engine.normalizationGainDbForHvc, 0.01f)
        assertEquals("exactly one STAGE, the backstop added none", 1, synchronized(norms) { norms.count { it.write == NormalizationWrite.STAGE_AT_BOUNDARY } })
    }

    // =====================================================================================
    // The natural gapless order (Rite of the Abiding Level G1 - the ONE end-to-end assertion)
    // =====================================================================================

    /**
     * TA1: Queue [A=1, B=2] with the pointer at A at prepare (the natural order; the case above is
     *   the T14 order, pointer already at the target). The REAL `prefetchLoudnessSelectionForDrainSwap(B,
     *   fence)` runs with an injected resolver held on a latch and B's measurement (-20 LUFS / -10 dBTP,
     *   +2 dB hand figure); the latch is released BEFORE the commit and the prefetch job is joined
     *   (decision-complete wait - the job's tail ends at the backstop decision, never polled at the
     *   insert); only then the pointer advances to B and the REAL `applyDrainSwapLoudnessCorrection(B)`
     *   runs inside the REAL bracket. Asserts exactly one STAGE, no LIVE write, and that the window folded (the STAGE
     *   starts the pending entry, each later UPDATE_PENDING replaces its factor) ends at B's Measured factor
     *   (10^(2/20)), and the HVC capture reads +2 dB. On the PRE-CURE code the backstop
     *   deletes B's entry (current = A), the commit falls to SafeDuck, and the
     *   folded factor would be 10^(-5/20) (cache miss, no tags, SafeDuck) - the defect.
     * TA2: At a gapless boundary the second track's level steps to its designed, measured value at its
     *   first audible byte and stays there - not to a flat -5 dB duck 7 dB below what it should be.
     * TA3: Rite of the Abiding Level I-AL-1 (Measured abides across a natural advance on DIGITAL and
     *   HARDWARE alike); I-TB-3 (staged at the commit, promoted at the boundary); queue.TR6(a)
     *   (the apply stays at the causal commit).
     */
    @Test
    fun `natural order - the prefetch resolves before the commit with the pointer still at A - B's Measured factor is the staged entry`() {
        val gate = CountDownLatch(1)
        val rig = allocateRig(
            currentTrack = request(1L),
            normalizationSource = NormalizationSource.LOUDNESS,
            resolver = { _, _ ->
                gate.await(5, TimeUnit.SECONDS)
                GainSourceCascade.select(measuredLufs = -20.0, measuredTruePeakDbtp = -10.0, sessionTags = null)   // +2 dB
            },
        )
        val b = request(2L)
        rig.bridge.queueManager.addTrack(b)
        assertEquals("natural order: the pointer is at A at prepare", 1L, rig.bridge.queueManager.currentTrack()?.id)
        val prefetch = PlaybackEngine::class.java.getDeclaredMethod("prefetchLoudnessSelectionForDrainSwap", Long::class.java, Function0::class.java).apply { isAccessible = true }
        val apply = PlaybackEngine::class.java.getDeclaredMethod("applyDrainSwapLoudnessCorrection", Long::class.java, TemperedResolution::class.java).apply { isAccessible = true }

        // Prepare, with the natural SwapSource site's fence shape (live: nothing cancelled).
        val attemptEpoch = rig.bridge.cancellationEpoch.get()
        val swapLive: () -> Boolean = { attemptEpoch == rig.bridge.cancellationEpoch.get() }
        prefetch.invoke(rig.engine, 2L, swapLive)
        // The resolver lands BEFORE the commit; wait for the DECISION, not the insert.
        gate.countDown()
        runBlocking { scopes.last().coroutineContext[Job]!!.children.toList().forEach { it.join() } }

        norms.clear()
        // The commit: the pointer advances to B, then the apply under the REAL bracket.
        synchronized(rig.bridge.queueLock) { assertTrue(rig.bridge.queueManager.advanceTo(b)) }
        rig.bridge.stageNormalizationAround!!.invoke {
            rig.engine.seedReplayGain(null, isOpus = false, suppressHardwareBoundary = true)
            apply.invoke(rig.engine, 2L, null)
        }
        rig.bridge.pendingTransitionCount.incrementAndGet()                 // the push + count
        rig.bridge.onNormalizationBoundaryPushed!!.invoke()

        val window = synchronized(norms) { norms.toList() }
        assertEquals("exactly one STAGE at the commit", 1, window.count { it.write == NormalizationWrite.STAGE_AT_BOUNDARY })
        assertEquals("the window opens with the STAGE", NormalizationWrite.STAGE_AT_BOUNDARY, window.first().write)
        assertTrue("no LIVE write in the window", window.none { it.write == NormalizationWrite.LIVE })
        // Fold the window: the STAGE starts the native pending entry (here carrying the outgoing, unseeded
        // 1.0 from seedReplayGain(null) under LOUDNESS); each later UPDATE_PENDING replaces its factor.
        val folded = window.last { it.write == NormalizationWrite.STAGE_AT_BOUNDARY || it.write == NormalizationWrite.UPDATE_PENDING }.linear
        assertEquals(
            "the pending entry's final factor is B's Measured +2 dB, not the SafeDuck -5 dB the pre-cure backstop left behind",
            10.0.pow(2.0 / 20.0).toFloat(),
            folded,
            1e-4f,
        )
        assertEquals(2.0f, rig.engine.normalizationGainDbForHvc, 0.01f)
    }

    // =====================================================================================
    // Production call-site pins (the hand-mirrored drainSwapCommit survives deleting these)
    // =====================================================================================

    /** Production source with comment-only lines removed, so a pin matches code, never prose. */
    private fun productionSource(relativeUnderMain: String): String {
        val candidates = listOf(File("src/main/$relativeUnderMain"), File("app/src/main/$relativeUnderMain"))
        val file = candidates.firstOrNull { it.isFile } ?: error("$relativeUnderMain not found from ${File(".").absolutePath}")
        return file.readLines()
            .filter { val t = it.trim(); !t.startsWith("//") && !t.startsWith("*") && !t.startsWith("/*") }
            .joinToString("\n")
    }

    private fun slice(src: String, from: String, to: String): String {
        val a = src.indexOf(from)
        assertTrue("anchor not found: $from", a >= 0)
        val b = src.indexOf(to, a + from.length)
        assertTrue("anchor not found after '$from': $to", b > a)
        return src.substring(a, b)
    }

    private fun assertInOrder(body: String, vararg needles: String) {
        var at = -1
        for (n in needles) {
            val i = body.indexOf(n, at + 1)
            assertTrue("missing or out of order: $n", i > at)
            at = i
        }
    }

    /**
     * TA1: structural pin on `QueueEventBridge.executeQueueSwapSource` (the natural gapless site): the
     * attempt's epoch is captured (`val attemptEpoch = cancellationEpoch.get()`) BEFORE the single
     * `onDrainSwapSourcePrepared?.invoke(command.request.id)` call, and the fence that call carries is
     * exactly `{ attemptEpoch == cancellationEpoch.get() }`, the same fence its generationFn reads.
     * TA2: a seek or skip during a gapless advance voids the readied song's pending loudness value, and
     * an untouched advance keeps it; a fence changed to a constant would keep a dead plan's value
     * forever or discard a live one (the song then plays 7 dB-class too quiet at the boundary).
     * TA3: Rite of the Abiding Level section 6 G1 (natural site passes its own cancellation fence),
     * I-AL-1 / I-AL-3; QueueEventBridge.cancelSpeculation (SC16) bumps the same epoch.
     * Fails if: the fence is replaced by a constant, reads another counter, or the capture moves after the call.
     */
    @Test
    fun `pin - the natural SwapSource site passes the attempt-epoch fence to the prepare hook`() {
        val src = productionSource("java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt")
        val body = slice(src, "private fun executeQueueSwapSource", "private fun executeQueueBeginPrewarm")
        val invoke = "onDrainSwapSourcePrepared\\?\\.invoke\\(command\\.request\\.id\\)\\s*\\{\\s*attemptEpoch == cancellationEpoch\\.get\\(\\)\\s*\\}".toRegex()
        assertEquals("exactly one prepare call, carrying the attempt-epoch fence", 1, invoke.findAll(body).count())
        assertEquals("one prepare call in the function", 1, "onDrainSwapSourcePrepared\\?\\.invoke".toRegex().findAll(body).count())
        assertTrue(
            "the epoch is captured before the call",
            body.indexOf("val attemptEpoch = cancellationEpoch.get()") in 0 until invoke.find(body)!!.range.first,
        )
    }

    /**
     * TA1: structural pin on `QueueEventBridge.executeQueueImmediateCutSwap` (the T14 site): the
     * single prepare call carries `queueCoordinator.currentGeneration.get() == capturedGeneration`, with
     * `capturedGeneration` declared before it.
     * TA2: a skip or cut still readies the incoming song's level exactly as before; the hook shape is
     * uniform and the fence is inert there (the pointer is already at the target).
     * TA3: Rite of the Abiding Level section 6 G1 (the T14 site passes its own attempt fence in the same
     * shape), I-AL-6 (T14 unchanged in behaviour); queue.T14.
     * Fails if: the fence is dropped, constant, or reads a different generation expression.
     */
    @Test
    fun `pin - the T14 ImmediateCutSwap site passes its attempt-generation fence to the prepare hook`() {
        val src = productionSource("java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt")
        val body = slice(src, "private fun executeQueueImmediateCutSwap", "private fun executeQueueSwapSource")
        val invoke = ("onDrainSwapSourcePrepared\\?\\.invoke\\(command\\.toTrack\\.id\\)\\s*\\{\\s*" +
            "queueCoordinator\\.currentGeneration\\.get\\(\\) == capturedGeneration\\s*\\}").toRegex()
        assertEquals("exactly one prepare call, carrying the attempt-generation fence", 1, invoke.findAll(body).count())
        assertEquals("one prepare call in the function", 1, "onDrainSwapSourcePrepared\\?\\.invoke".toRegex().findAll(body).count())
        assertTrue(
            "capturedGeneration is declared before the call",
            body.indexOf("val capturedGeneration = command.generation") in 0 until invoke.find(body)!!.range.first,
        )
    }

    /**
     * TA1: structural pin on `PlaybackEngine.init`'s wiring: the `onDrainSwapSourcePrepared` assignment
     * takes `songId, swapLive` and forwards BOTH to `prefetchLoudnessSelectionForDrainSwap`.
     * TA2: the fence the bridge builds actually reaches the loudness decision; were `swapLive` dropped
     * (or replaced by a constant) the readied song's level would be lost, or kept after a seek.
     * TA3: Rite of the Abiding Level section 6 G1 (the prefetch carries the fence to the IO tail), I-AL-1;
     * the tests' hand-mirrored `wireRealCallbacks` is only as good as this pin.
     * Fails if: the lambda ignores swapLive or passes anything but swapLive.
     */
    @Test
    fun `pin - engine init forwards the swap fence from the prepare hook to the prefetch`() {
        val src = productionSource("java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        val wiring = "queueEventBridge\\.onDrainSwapSourcePrepared = \\{ songId, swapLive ->\\s*prefetchLoudnessSelectionForDrainSwap\\(songId, swapLive\\)\\s*\\}".toRegex()
        assertEquals("the init wiring forwards swapLive", 1, wiring.findAll(src).count())
    }

    /**
     * TA1: structural pin on `prefetchLoudnessSelectionForDrainSwap`'s IO tail: the current-track read
     * under `queueEventBridge.queueLock` comes first, then `swapLive()` is read once, then both feed
     * `shouldApplyBackstop(myToken, songId, currentTrackSongId, swapStillPending)`.
     * TA2: the readied song's value is kept only if the swap is still live at the moment the pointer
     * is read; a fence read before the pointer, or never passed on, would apply or drop it wrongly.
     * TA3: Rite of the Abiding Level I-AL-5 (current read in the single queueLock hold, fence read at
     * the same decision) and section 6 G1 (the caller computes swapStillPending = swapLive() at the decision).
     * Fails if: the fence is read before the lock read, read twice, or not passed to the cache.
     */
    @Test
    fun `pin - the prefetch reads the fence after the queueLock current-track read and passes it to shouldApplyBackstop`() {
        val src = productionSource("java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        val body = slice(src, "private fun prefetchLoudnessSelectionForDrainSwap", "internal fun reseedLoudnessGainForCurrentTrack")
        assertInOrder(
            body,
            "synchronized(queueEventBridge.queueLock)",
            "queueEventBridge.queueManager.currentTrack()?.id",
            "val swapStillPending = swapLive()",
            "shouldApplyBackstop(myToken, songId, currentTrackSongId, swapStillPending)",
        )
        assertEquals("the fence is read once", 1, "swapLive\\(\\)".toRegex().findAll(body).count())
    }

    /**
     * TA1: structural pin on `QueueEventBridge.commitCallback` as re-cut by the True Boundary Veritas fixup (P1-2): the ledger count is raised
     * ONCE at the commit; the position-bearing acts are one unit, `placeBoundary`, whose first act inside its try is the seed lambda and the bracket
     * (`stageNormalizationAround`), then the PendingTransition push carrying `displayedNormalization = capturedDisplayedNormalization`, `pushed = true`,
     * the boundary marker, then a `finally` that takes the count back if nothing was pushed and calls `onNormalizationBoundaryPushed`; the seed runs
     * inside the bracket (`seedUnderBracket`), not outside it; and the unit is registered at the audible boundary for a float payload
     * (`outgoingGate.atOutgoingEnd(placeBoundary)`) and run at once otherwise (`placeBoundary()`), AFTER its definition.
     * TA2: the factor is staged on the cursor the marker is set at (no seam), the count is raised before the boundary is placed (a seek in the gap
     * cannot orphan an entry) and is taken back when the push never happens, and a throw cannot leave the player armed.
     * TA3: push, count, marker - queue_charter.md section TR6(a) item 5 / TR6(b) item 6 (F5); the §SC23 commit-site comment; I-TB-3; G2 final fixup; P1-2.
     * TA3 (G1b-i; G4 re-evaluated, not weakened: the read is now `var levelA` assigned with the outgoing snapshot in ONE `underPassageNormLock` hold, still before the bracket): the try also opens with the Passage's `levelA` read, A's level (gA) taken BEFORE `stageNormalizationAround` stages B's. The unit is now `placeBody` (G1b-i split it from the `placeBoundary` entry point), so the order starts at `val placeBody`.
     * Fails if: the bracket, the capture, the order, the `finally`, or the registration at the outgoing end is removed or reordered.
     */
    @Test
    fun `pin - commitCallback brackets the seed, pushes with the capture, counts, marks, and always calls pushed`() {
        val src = productionSource("java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt")
        val body = slice(src, "val commitCallback: (Long) -> Unit", "causal commit")
        assertTrue(
            "placeBoundary's try opens with the seed lambda and the bracket",
            "var pushed = false\\s*try \\{\\s*(//[^\\n]*\\s*)*var levelA = [^\\n]*\\s*var outgoingSnapshot[^\\n]*\\s*if \\(armHost != null\\) underPassageNormLock \\{\\s*levelA = [^\\n]*\\s*outgoingSnapshot = [^\\n]*\\s*\\}\\s*val seedUnderBracket".toRegex().containsMatchIn(body) &&
                "val bracket = stageNormalizationAround".toRegex().containsMatchIn(body),
        )
        assertTrue("the seed is the bracket's argument", "bracket\\(seedUnderBracket\\)".toRegex().containsMatchIn(body))
        assertInOrder(
            body,
            "pendingTransitionCount.incrementAndGet()",
            "val placeBody",
            "val seedUnderBracket",
            "bracket(seedUnderBracket)",
            "val boundaryTransition = PendingTransition(",
            "displayedNormalization = capturedDisplayedNormalization",
            "pendingTransitions.addLast(boundaryTransition)",
            "pushed = true",
            "session.setBoundaryMarker(epoch)",
            "} finally {",
            "rollbackUnpushedBoundary(epoch, toEntryId)",   // RE-CAST 2026-11-05: formerly "(epoch)"; the G1 fold added toEntryId
            "onNormalizationBoundaryPushed?.invoke()",
            "outgoingGate.atOutgoingEnd(placeBoundary)",
        )
        assertTrue("the non-float payloads place at once", "else placeBoundary\\(\\)".toRegex().containsMatchIn(body))
        assertEquals("the count is raised once", 1, "pendingTransitionCount\\.incrementAndGet\\(\\)".toRegex().findAll(body).count())
    }

    /**
     * TA1: structural pin on the boundary and clear sites: `handleBoundaryEvent` decrements the
     * count BEFORE its discard branch calls the reached hook with null; `applyBoundaryTransition`
     * calls the reached hook with the transition's capture BEFORE the display commands; the reached
     * call is inside its own try/catch; `cancelSpeculation` zeroes the count then calls the cleared
     * hook; the T14 site calls the cleared hook immediately before the shared seed callback (Gliding Level G3: that pair has two homes, the
     * rite's `seedAtCut` closure for a skip-fade request and the post-ack copy inside `if (skipFadeFrames == 0L)`; both are pinned below).
     * TA2: the card changes at the audible boundary and the published snapshot already carries the
     * incoming gain; a skip/seek/cut never leaves the card or the level frozen on the old track.
     * TA3: F6 (a); I-TB-3 marker-loss rule; Logis P2 (reached before the display loop).
     * Fails if: any of these calls is deleted, moved after the display loop, or un-guarded.
     */
    @Test
    fun `pin - boundary, discard, cancel and T14 sites call the controller hooks in order`() {
        val src = productionSource("java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt")

        val handle = slice(src, "internal fun handleBoundaryEvent", "applyBoundaryTransition(pending)")
        assertInOrder(handle, "pendingTransitionCount.decrementAndGet()", "onNormalizationBoundaryReached?.invoke(null)")

        val apply = slice(src, "private fun applyBoundaryTransition", "Boundary transition applied")
        assertTrue(
            "reached hook is guarded by its own try/catch",
            "try \\{\\s*onNormalizationBoundaryReached\\?\\.invoke\\(pending\\.displayedNormalization\\)\\s*\\} catch".toRegex().containsMatchIn(apply),
        )
        assertInOrder(apply, "onNormalizationBoundaryReached?.invoke(pending.displayedNormalization)", "for (cmd in pending.displayCommands)")

        val cancel = slice(src, "internal fun cancelSpeculation()", "internal fun handleBoundaryEvent")
        assertInOrder(cancel, "pendingTransitionCount.set(0)", "clearBoundaryMarkers()", "onNormalizationBoundaryCleared?.invoke()")

        assertTrue(
            "T14 site: cleared hook, then the (unbracketed) seed, carrying the resolution the cut returned (Returned Level, I2)",
            ("onNormalizationBoundaryCleared\\?\\.invoke\\(\\)\\s*onDrainSwapSourceAdvanced\\?\\.invoke\\(buildResult\\.sourceMetadata, command\\.toTrack\\.id, temperedAtCut\\)")
                .toRegex().containsMatchIn(slice(src, "val currentGenNow = queueCoordinator.currentGeneration.get()", "onTemperedBoundaryReached?.invoke(temperedAtCut)")),
        )
        // Gliding Level G3 (TA3 re-evaluation): the pair above is the POST-ACK copy (anchored on the post-ack block, inside the `skipFadeFrames == 0L`
        // guard); a skip-fade request seeds the same pair inside the rite through the `seedAtCut` closure, each call isolated in its own try. The unanchored
        // search this pin used to make would now be satisfied by either home alone.
        val postAck = slice(src, "val currentGenNow = queueCoordinator.currentGeneration.get()", "onTemperedBoundaryReached?.invoke(temperedAtCut)")
        assertInOrder(postAck, "if (skipFadeFrames == 0L) {", "onNormalizationBoundaryCleared?.invoke()", "onDrainSwapSourceAdvanced?.invoke(buildResult.sourceMetadata, command.toTrack.id, temperedAtCut)")
        val closure = slice(src, "val seedAtCut: () -> Unit = {", "t14Ack = enqueueImmediateCutUnderGuard(")
        assertInOrder(closure, "onNormalizationBoundaryCleared?.invoke()", "catch (t: Throwable)", "onDrainSwapSourceAdvanced?.invoke(buildResult.sourceMetadata, command.toTrack.id, temperedAtCut)", "catch (t: Throwable)")
    }

    /**
     * TA1: structural pin on the engine construction site and the session: the controller's pending
     * window is the bridge's own count, the channel reaches `setNativeNormalization`, the diagnostic
     * card/rows read the DISPLAYED getters; `PacedStreamingSession.setNativeNormalization` maps
     * LIVE / STAGE_AT_BOUNDARY / UPDATE_PENDING to the three distinct sink calls and replays the
     * cached factor LIVE at open; the dispatcher clears the window and then reads the factor under
     * the lock for the new transport.
     * TA2: a staged factor is never written live (early step); a restarted session starts at the
     * right level; the Legible Gain rows show what is heard.
     * TA3: I-TB-3 / I-TB-5; architect P1-A (the ledger is derived, never a second count).
     * Fails if: any mapping arm, the derivation, the displayed reads, or the dispatcher's order is
     * changed.
     */
    @Test
    fun `pin - engine wiring, session write-mode mapping, replay at open and dispatcher capture`() {
        val engine = productionSource("java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        assertTrue(looseContains(engine, "pendingBoundaries = { queueEventBridge.pendingTransitionCount.get() }"))
        assertTrue(looseContains(engine, "?.setNativeNormalization(pair, write)"))
        assertTrue(looseContains(engine, "getReplayGainLinear = { gainController.displayedReplayGainLinear }"))
        assertTrue(looseContains(engine, "getLoudnessApplied = { gainController.displayedLoudnessApplied(hvcVolumeRange.takeIf { hvcPresent }) }"))
        assertTrue(looseContains(engine, "getRgSink = { gainController.displayedRgSink }"))
        assertTrue(looseContains(engine, "getNormalizationSource = { gainController.displayedNormalizationSource }"))

        val session = productionSource("java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt")
        val mapping = slice(session, "fun setNativeNormalization(", "fun ")
        assertTrue(looseContains(mapping, "pendingNormalization = pair"))
        assertTrue(looseContains(mapping, "NormalizationWrite.LIVE -> nativeSink.setNormalization(pair.factor, pair.ceiling)"))
        assertTrue(looseContains(mapping, "NormalizationWrite.STAGE_AT_BOUNDARY -> nativeSink.stageNormalizationAtBoundary(pair.factor, pair.ceiling)"))
        assertTrue(looseContains(mapping, "NormalizationWrite.UPDATE_PENDING -> nativeSink.updatePendingNormalization(pair.factor, pair.ceiling)"))
        assertTrue(session.contains("pendingNormalization.let { (sink as? NativeUsbByteSink)?.setNormalization(it.factor, it.ceiling) }"))

        val dispatcher = productionSource("java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt")
        assertTrue(
            "the window closes, then the factor is read under the lock for the new transport",
            "gainController\\.boundaryCleared\\(\\)\\s*it\\.pendingNormalization = gainController\\.effectiveNormalizationPairLocked\\(\\)".toRegex()
                .containsMatchIn(dispatcher),
        )

        val sink = productionSource("java/com/voxmachinaaudio/player/audio/NativeUsbByteSink.kt")
        assertTrue(sink.contains("UsbIsoJniBridge.nativeSetNormalization(factor, ceiling)"))
        assertTrue(sink.contains("UsbIsoJniBridge.nativeStageNormalizationAtBoundary(factor, ceiling)"))
        assertTrue(sink.contains("UsbIsoJniBridge.nativeUpdatePendingNormalization(factor, ceiling)"))
    }

    /**
     * TA1: structural pin on the native transport (the on-device gtest is the behavioural proof;
     * this holds the wiring in the JVM suite): the worker assembles through
     * `ApplyGainAcrossPendingNorm(packet_buffer, actual_read, norm_drained_before)` and no longer
     * calls bare `ApplyGain` on the chunk; the drain cursor is captured under the reservoir mutex
     * BEFORE it advances; the flush re-bases it and calls the promote-newest; the boundary-marker
     * clear does NOT promote; the stage reads the written cursor under the reservoir mutex; the
     * effective gain is lever x factor with the unity bypass on the product; the diagnostics report
     * the product; open and reset empty the FIFO; open and reconfigure frame-align the capacity.
     * TA2: the level change lands at the record's boundary byte; a plain (flushing) skip re-levels at the cut and
     * not a dispatch latency early, and a faded skip levels the new track from the crossfade's edge (Gliding Level G3, pinned in
     * GlidingLevelRitePinTest); nothing is cut off mid-frame.
     * TA3: I-TB-3 / I-TB-5; the Frame-law check at nativeWrite* (usb_iso_transport.cpp, WriteIsoQueuedLocked); G2 final fixup (the clear does not promote).
     *   Rite of the True Reservoir (edited assertion): the G2 frame-alignment pin on the open's inline align and the reconfigure's align is re-trued to the one sizer
     *   (ReservoirCapacityFor aligns both branches; the open sizes by it) because both former sites are struck; the guarantee, whole-frame ring capacity, is unchanged.
     * Fails if: any of those lines is deleted or the clear starts to promote.
     */
    @Test
    fun `pin - native transport assembles through the split, re-bases on flush, and the clear does not promote`() {
        val cpp = productionSource("cpp/usb_iso_transport.cpp")

        assertTrue(cpp.contains("ApplyGainAcrossPendingNorm(packet_buffer, actual_read, norm_drained_before);"))
        assertFalse("the worker must not apply gain to the chunk unsplit", cpp.contains("ApplyGain(packet_buffer, chunk_bytes)"))
        assertInOrder(
            cpp,
            "int actual_read = ReadFromReservoir(packet_buffer, chunk_bytes, &norm_drained_before);",
            "ApplyGainAcrossPendingNorm(packet_buffer, actual_read, norm_drained_before);",
        )

        val read = slice(cpp, "static int ReadFromReservoir(", "static void FlushReservoir()")
        assertInOrder(
            read,
            "std::lock_guard<std::mutex> lock(g_reservoir.mutex);",
            "if (drained_before_out) *drained_before_out = g_cumulative_drained_bytes;",
            "g_cumulative_drained_bytes += to_read;",
        )

        val flushInternal = slice(cpp, "static void FlushReservoir()", "g_integrity_eligible")
        assertInOrder(flushInternal, "g_cumulative_written_bytes -= flushed_bytes;", "g_cumulative_drained_bytes = g_cumulative_written_bytes;")

        val nativeFlush = slice(cpp, "UsbIsoJniBridge_nativeFlushReservoir(", "UsbIsoJniBridge_native")
        assertTrue(nativeFlush.contains("FlushReservoir();"))
        assertTrue(nativeFlush.contains("PromoteNewestPendingNormLocked();"))
        assertInOrder(nativeFlush, "FlushReservoir();", "PromoteNewestPendingNormLocked();")

        val clear = slice(cpp, "UsbIsoJniBridge_nativeClearBoundaryMarkers(", "Boundary markers cleared")
        assertFalse("the marker clear must not promote (it runs ahead of the flush)", clear.contains("PromoteNewestPendingNorm"))
        assertFalse(clear.contains("g_pending_norm"))
        assertTrue("positive anchor: the slice is the real clear body", clear.contains("g_boundary_markers.clear()"))

        val stage = slice(cpp, "static void StageNormalizationAtWrittenLocked(float factor, float ceiling) {", "static long long MoveNewestPendingNormByLocked(")
        assertInOrder(stage, "std::lock_guard<std::mutex> reservoir_lock(g_reservoir.mutex);", "written = g_cumulative_written_bytes;", "g_pending_norm.back().moved = true;", "g_pending_norm.push_back({written, factor, ceiling, false});")

        val applyGain = slice(cpp, "static void ApplyGain(uint8_t* buffer, int length)", "int frames = length / g_bytes_per_frame;")
        assertInOrder(
            applyGain,
            "UnpackNorm(g_norm_live.load(std::memory_order_relaxed), &norm, &ceiling);",
            "FormEffectiveGains(norm, ceiling,",
            "g_gain_left.load(std::memory_order_relaxed), g_gain_right.load(std::memory_order_relaxed)",
            "if (gain_left == 1.0f && gain_right == 1.0f) return;",
        )

        assertTrue(cpp.contains("FormEffectiveGains(diag_norm, diag_ceiling,"))
        assertTrue(cpp.contains("diag_left * 65536.0f"))
        assertTrue(cpp.contains("diag_right * 65536.0f"))

        val reset = slice(cpp, "static void ResetTransportLocked()", "g_gain_applicable = false;")
        assertTrue(reset.contains("g_norm_live.store(PackNorm(1.0f, kNormCeilingNone)"))
        assertTrue(reset.contains("g_pending_norm.clear();"))
        assertTrue(reset.contains("g_cumulative_drained_bytes = 0;"))
        assertTrue(
            "open: unity factor, empty FIFO, then the gain-applicable flag",
            ("g_norm_live\\.store\\(PackNorm\\(1\\.0f, kNormCeilingNone\\), std::memory_order_relaxed\\);[^\\n]*\\n\\s*g_pending_norm\\.clear\\(\\);\\s*g_gain_applicable = \\(pipeline_domain == 0\\);")
                .toRegex().containsMatchIn(cpp),
        )

        // Rite of the True Reservoir (re-trued; the open's inline align and the reconfigure's align are struck):
        // the frame alignment lives in the one sizer, on both of its branches, and the open sizes by it.
        val sizer = slice(cpp, "static int ReservoirCapacityFor(", "\n}")
        assertEquals("both branches of the sizer align to whole frames", 2, Regex("""AlignReservoirCapacityToFrame\(""").findAll(sizer).count())
        assertInOrder(
            cpp,
            "int reservoir_capacity = ReservoirCapacityFor(bytes_per_ms, bytes_per_frame,",
            "int effective_capacity_ms",
        )
    }
}
