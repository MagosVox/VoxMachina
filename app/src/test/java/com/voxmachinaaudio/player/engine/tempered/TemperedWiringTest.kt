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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.queue.QueueManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.io.File

/**
 * The Tempered Foundation's publication, wired in the assembled engine (G2a; Scrutator P1-1 of the plumbing's Veritas):
 * the REAL hook installer run on an Unsafe-allocated engine and bridge (the [PlaybackEngineTrueBoundaryStagingTest]
 * idiom: the engine's constructor loads the native transport and cannot run in a JVM test), then the production call
 * sites pinned by source structure, since a hand-driven hook survives the deletion of the call that fires it.
 *
 * TA1: the installer assigns the three bridge hooks to the engine's publisher, and the prepare hook and the join hook
 * carry a scanned row through to a tempered resolution; the sites that fire them (both prepare sites, placeBoundary's
 * first act, the transition's carry, §TR6(b), the T14 cut, the cold start, the service's injection and its nulling)
 * exist once each, in order.
 * TA2: were any link dropped, the stage (G2b) would start every track at identity with no test turning red.
 * TA3: execution doc §5.3a Publication; ruling 3 (the sibling prefetch); `feedback_never_write_off_integration_coverage`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TemperedWiringTest {

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After
    fun tearDown() = scope.cancel()

    private fun setField(target: Any, klass: Class<*>, name: String, value: Any?) {
        klass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    @Test
    fun `the installer wires the publisher, and a prepared row reaches the join tempered`() {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java) as QueueEventBridge
        setField(bridge, QueueEventBridge::class.java, "queueLock", Any())
        setField(bridge, QueueEventBridge::class.java, "queueManager", QueueManager(tracks = emptyList()))
        setField(engine, PlaybackEngine::class.java, "queueEventBridge", bridge)
        val publisher = TemperedPublisher(
            scope = scope,
            currentTrackId = { null },
            slider = { 10 },
            policy = { FidelityPolicy.SOURCE_MATCHING },
        )
        setField(engine, PlaybackEngine::class.java, "temperedPublisher", publisher)
        engine.temperedRowResolver = { TemperedRowRead(TemperedPublisherTest.SCANNED) }

        // The REAL installer `init` calls - not a copy of it.
        engine.installTemperedBoundaryHooks()
        assertNotNull(bridge.onTemperedSwapPrepared)
        assertNotNull(bridge.onTemperedJoin)
        assertNotNull(bridge.onTemperedBoundaryReached)

        bridge.onTemperedSwapPrepared!!.invoke(7L) { true }
        runBlocking { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } }
        val joined = bridge.onTemperedJoin!!.invoke(7L)
        assertTrue("the prepared scanned row is tempered at the join: $joined", joined is TemperedResolution.Tempered)
        bridge.onTemperedBoundaryReached!!.invoke(joined)
        assertEquals(joined, publisher.displayed)
    }

    @Test
    fun `pin - the engine installs the hooks from init and wires the cold start`() {
        val src = productionSource("engine/PlaybackEngine.kt")
        assertEquals(1, "\\n\\s*installTemperedBoundaryHooks\\(\\)".toRegex().findAll(src).count())
        val callIdx = src.indexOf("\n        installTemperedBoundaryHooks()")
        val initIdx = src.lastIndexOf("\n    init {", callIdx)
        assertTrue("the call sits inside an init block", callIdx > 0 && initIdx > 0 && !src.substring(initIdx + 1, callIdx).contains("\n    }"))
        for (hook in listOf("onTemperedSwapPrepared", "onTemperedJoin", "onTemperedBoundaryReached")) {
            assertEquals("one assignment of $hook", 1, "queueEventBridge\\.$hook\\s*=".toRegex().findAll(src).count())
        }
        assertTrue(src.contains("onTemperedColdStart = { songId, fixedDsdRegime, sessionRateHz, assemblyPolicy -> temperedPublisher.coldStart(songId, fixedDsdRegime, sessionRateHz, assemblyPolicy) }"))
        // Returned Level C5: the credit return is guarded, so a throw in it never aborts the reset that follows the lambda.
        val atReset = src.substring(src.indexOf("temperedAtReset = {"), src.indexOf("onTemperedStageUnavailable")).replace(Regex("""\s+"""), " ")
        assertTrue(atReset, atReset.contains("temperedPublisher.atReset().also { runCatching { returnTemperedCreditAtReset(it) }.onFailure {"))
        assertEquals("one assignment of onTemperedResolvableForPrewarm", 1, "queueEventBridge\\.onTemperedResolvableForPrewarm\\s*=".toRegex().findAll(src).count())
        // G2b §5.3b: the slider's crossing of 0 on a DSD session re-stages the successor, and nothing else does.
        val setter = slice(src, "fun setTemperedSlider(notch: Int) {", "\n    }")
        assertTrue(setter.contains("if ((before > 0) != (temperedSlider > 0) && activeSourceIsDsd) {"))
        assertTrue(setter.contains("queueEventBridge.withdrawStagedSuccessorForTemperedCrossing()"))
        assertEquals("the one caller", 1, "withdrawStagedSuccessorForTemperedCrossing\\(\\)".toRegex().findAll(src).count())
    }

    /**
     * Launch NPE ("TemperedPublisher.setOnDisplayedActiveChanged on a null object reference" at
     * `installTemperedBoundaryHooks`, from `PlaybackEngine.<init>`): Kotlin runs property initialisers and `init` blocks
     * in textual order, and `init` calls the installer, which dereferences `temperedPublisher` eagerly. The constructor
     * cannot run in a JVM test (it loads the native transport library), so the construction order is pinned on the
     * source: the publisher's declaration must precede the `init` that installs its hooks.
     */
    @Test
    fun `the tempered publisher is declared before the init that installs its hooks, so construction never dereferences it null`() {
        val src = productionSource("engine/PlaybackEngine.kt")
        val declIdx = src.indexOf("internal val temperedPublisher")
        assertTrue("the publisher declaration exists", declIdx >= 0)
        val callIdx = "\\n\\s*installTemperedBoundaryHooks\\(\\)".toRegex().find(src)?.range?.first ?: -1
        assertTrue("the installer call site exists", callIdx >= 0)
        assertTrue("temperedPublisher (at $declIdx) is declared before the init calling the installer (at $callIdx)", declIdx < callIdx)
    }

    @Test
    fun `pin - the bridge fires the hooks at every site`() {
        val src = productionSource("engine/queue/QueueEventBridge.kt")
        assertEquals("both prepare sites fire the sibling prefetch", 2, "onTemperedSwapPrepared\\?\\.invoke\\(".toRegex().findAll(src).count())
        assertEquals("each prepare site fires it beside normalisation's", 2,
            "onDrainSwapSourcePrepared\\?\\.invoke\\([^\\n]*(\\n[^\\n]*){0,2}\\n\\s*onTemperedSwapPrepared\\?\\.invoke\\(".toRegex().findAll(src).count())
        val wrapper = slice(src, "val placeBoundary: () -> Unit = placeBoundary@{", "val host = session.passageHost")
        assertTrue("publication is placeBoundary's first act", wrapper.trim().endsWith("publishTemperedJoin()"))
        assertTrue(src.contains("temperedAtJoin = runCatching { onTemperedJoin?.invoke(pendingRequest.id) }"))
        assertInOrder(src, "val boundaryTransition = PendingTransition(", "displayedTempered = temperedAtJoin", "pendingTransitions.addLast(boundaryTransition)")
        val apply = slice(src, "private fun applyBoundaryTransition(pending: PendingTransition)", "for (cmd in pending.displayCommands)")
        assertTrue("§TR6(b) shows the carried resolution before the display commands", apply.contains("onTemperedBoundaryReached?.invoke(pending.displayedTempered)"))
        // G2b: the T14 cut publishes B's resolution before the enqueue, carries it to the rite, and shows it after.
        // Gliding Level G3 (TA3 re-evaluation): the seed now has TWO homes in this cut, and a first-match search would silently bind to the wrong one.
        // The rite's `seedAtCut` closure is built after the publication and before the enqueue (it closes over temperedAtCut and the request travels
        // with it); the post-ack copy, which the bridge withholds on the skip route, is anchored on the post-ack block and sits inside the
        // `if (skipFadeFrames == 0L)` guard, before B's resolution is shown.
        assertInOrder(src,
            "temperedAtCut = runCatching { onTemperedJoin?.invoke(command.toTrack.id) }.getOrNull()",
            "val seedAtCut",
            "onDrainSwapSourceAdvanced?.invoke(buildResult.sourceMetadata, command.toTrack.id, temperedAtCut)",
            "currentSession, buildResult, newTargetFrames, command.toTrack.uriString, temperedAtCut,",
            "val currentGenNow = queueCoordinator.currentGeneration.get()",
            "if (skipFadeFrames == 0L) {",
            "onDrainSwapSourceAdvanced?.invoke(buildResult.sourceMetadata, command.toTrack.id, temperedAtCut)",
            "onTemperedBoundaryReached?.invoke(temperedAtCut)",
        )
        assertEquals("the seed's text occurs twice in the cut: the rite's closure and the withheld post-ack copy", 2,
            "onDrainSwapSourceAdvanced?.invoke(buildResult.sourceMetadata, command.toTrack.id, temperedAtCut)".toRegex(RegexOption.LITERAL).findAll(src).count())
        assertEquals("both float arms carry the cut's resolution", 2, "temperedAtCut = temperedAtCut,".toRegex(RegexOption.LITERAL).findAll(src).count())
        assertEquals("and both carry the seed closure", 2, "seedAtCut = seedAtCut,".toRegex(RegexOption.LITERAL).findAll(src).count())
        assertTrue("the join resets the stage from rest on its publication", src.contains("session.resetTemperedStage(temperedAtJoin, fromRest = true, trackFrame = 0L)"))
    }

    @Test
    fun `pin - a stage that fails to construct withdraws the readout through the catch, the callback and the publisher`() {
        val dispatcher = productionSource("engine/session/SessionCreationDispatcher.kt")
        assertEquals("one constructor parameter", 1, "private val onTemperedStageUnavailable: \\(\\) -> Unit = \\{ \\},".toRegex().findAll(dispatcher).count())
        val build = slice(dispatcher, "val temperedProc = if (!ctx.assemblyPolicy.refusesProcessorChain()) {", "} else null")
        assertInOrder(build,
            "TemperedProcessor(ctx.spec.channelCount, ctx.spec.sampleRateHz)",
            "} catch (t: Throwable) {",
            "runCatching { onTemperedStageUnavailable() }",
            "null",
        )
        assertEquals("the callback is called once, in the catch", 1, "onTemperedStageUnavailable\\(\\)".toRegex().findAll(dispatcher).count())
        val engine = productionSource("engine/PlaybackEngine.kt")
        assertInOrder(engine,
            "onTemperedStageUnavailable = {",
            "runCatching { returnTemperedCreditAtReset(temperedPublisher.stageUnavailable()) }",
            ".onFailure { Log.w(TAG, \"onTemperedStageUnavailable: the credit return threw - the withdrawal continues\", it) }",
        )
        val publisher = productionSource("engine/tempered/TemperedPublisher.kt")
        assertTrue("the publisher resets the withdrawal at every cold start", slice(publisher, "fun coldStart(", "var keptHeld").contains("stageUnavailable = false"))
    }

    /**
     * TA1 (what tested): source pins: the dispatcher's runLaunch resolves the cold start with the launch's song id (`launchSongId()`,
     *   Rite of the Resumed Print B.2), the float build seeds and hands over the stage, the seek binder resets mid-track, and the engine
     *   wires the deferral seams and the StartTrack song-id supplier (`activeStartTrackSongId = { queueEventBridge.activeStartTrackSongId }`)
     *   and no command-context relaunch hop (C.3); the service injects and nulls the row read.
     * TA2 (user-observable): BassPrint reaches every track it should, a measured native/DoP DSD track included (it is converted to PCM
     *   with BassPrint sounding instead of always reading as not yet measured).
     * TA3 (semantics): execution doc §5.3a/§5.3b; `campaign_rite_of_the_resumed_print.md` §3 B.2 (one id everywhere, F1) and C.3, I4, I6.
     */
    @Test
    fun `pin - the dispatcher reads the cold start at assembly entry and the service injects the row read`() {
        val dispatcher = productionSource("engine/session/SessionCreationDispatcher.kt")
        val runLaunch = slice(dispatcher, "private fun runLaunch(", "val balanceLeftSnapshot")
        assertTrue(runLaunch.contains("val temperedAtStart = onTemperedColdStart(launchSongId(), isDsdPayload(effectiveSpec), effectiveSpec.sampleRateHz, assemblyPolicy)"))
        // G2b (Scrutator P1, Logis P0-1): the stage built and seeded at the build, handed to the factory, and the seek
        // binder's mid-track reset; every one of these has a null default that would compile and silently no-op.
        val buildFloat = slice(dispatcher, "private fun buildFloat(", "\n    private fun ")
        assertInOrder(buildFloat,
            "val temperedProc = if (!ctx.assemblyPolicy.refusesProcessorChain()) {",
            "TemperedProcessor(ctx.spec.channelCount, ctx.spec.sampleRateHz)",
            ".also { it.reset(ctx.temperedAtStart, fromRest = true, trackFrame = 0L) }",
            "temperedProcessor = temperedProc,",
        )
        assertEquals("the seek binder resets mid-track at the seek's track-relative output frame", 1,
            "paced\\.resetTemperedStage\\(temperedAtReset\\(\\), fromRest = false, trackFrame = trackRelative\\)".toRegex().findAll(dispatcher).count())
        val factory = productionSource("engine/session/SessionFactory.kt")
        assertTrue("the factory hands the stage to the session", factory.contains("temperedProcessor = temperedProcessor,"))
        val session = productionSource("engine/session/PacedStreamingSession.kt")
        assertTrue("the assembler reads the session's stage", session.contains("temperedProcessorProvider = { activeTemperedProcessor },"))
        assertInOrder(session,
            "fun performT14Rite(t14Pending: T14Request): T14RiteOutcome {",
            "T14 (synchronous): unknown swappable type",
            "resetTemperedStage(t14Pending.temperedAtCut, fromRest = true, trackFrame = 0L)",
        )
        assertEquals("the T14 rite resets once, from rest, on the cut's resolution", 1,
            "resetTemperedStage\\(t14Pending\\.temperedAtCut, fromRest = true, trackFrame = 0L\\)".toRegex().findAll(session).count())
        val engine = productionSource("engine/PlaybackEngine.kt")
        for (seam in listOf(
            "temperedLaunchNeedsRead = { songId, policy -> temperedPublisher.launchNeedsRead(songId, policy) },",
            "temperedResolvableHeld = { songId, policy, notch -> temperedPublisher.resolvableHeld(songId, policy, notch = notch) == true },",
            // Rite of the Resumed Print, three cures (L3): the launch's live notch read and the decided notch's write-back.
            "temperedSliderLive = { temperedSlider },",
            "setSessionTemperedRegimeNotch = { sessionTemperedRegimeNotch = it },",
            "temperedReadForLaunch = { songId, then -> temperedPublisher.readForLaunch(songId, then) },",
            "activeStartTrackSongId = { queueEventBridge.activeStartTrackSongId },",
        )) assertTrue("the deferral seam is wired: $seam", engine.contains(seam))
        // Rite of the Resumed Print C.3: the deferred launch re-enters on its read's IO continuation; no command-context hop is wired.
        assertFalse("no relaunch hop is wired", engine.contains("relaunchOnCommandContext"))
        val service = productionSource("service/PlaybackService.kt")
        assertEquals(1, "engine\\.temperedRowResolver = resolver@".toRegex().findAll(service).count())
        assertEquals(1, "engine\\.temperedRowResolver = null".toRegex().findAll(service).count())
        assertTrue(service.contains(".findBySongId(songId)"))
    }

    /**
     * G3b (the Errant's (3)): every MID-FILE start of a track reaches the stage through the seek binder with `fromRest`
     * false, never as a from-rest reset at a position. The from-rest resets are exactly three, each at frame 0 (the
     * build, the join, the T14 cut); every restart-at-position route (the regime rebuild, the restart at the current
     * position, the seek inside the join window, the modulator step-down's admission restart) dispatches
     * `RestartCurrentAtPositionMs` or `RestartCurrentAtFrame`, which the coordinator turns into `StopSession` +
     * `StartTrack(seekPositionMs | seekFrame)`; the bridge keeps that as the pending start seek, and the lifecycle's
     * `dispatchSeekAfterStartAndPreservePause` turns it into `seekTo(trackOffsetFrames + frame)` at the new session's
     * start, which the session posts through `onSeekRequested`, the binder. The pure helper is also run as a rig here:
     * a pending position is converted at the NEW session's rate and seeks exactly once.
     *
     * TA1 (what tested): the source structure above (resets, restart routes, coordinator, bridge, lifecycle; `restartCurrentColdAt` now
     *   returns whether it dispatched, Rite of the Resumed Print A.1) and the pure seek helper run as a rig.
     * TA2 (user-observable): a track restarted part-way (a BassPrint change on DSD, a seek in the join window) resumes where it was with
     *   BassPrint continuous, never re-entering its fade-in from rest.
     * TA3 (semantics): G3b (the Errant's (3)); `campaign_rite_of_the_resumed_print.md` §3 A.1.
     */
    @Test
    fun `pin - every mid-file start reaches the seek binder as a seek, and the only from-rest resets are at frame 0`() {
        val dispatcher = productionSource("engine/session/SessionCreationDispatcher.kt")
        val session = productionSource("engine/session/PacedStreamingSession.kt")
        val bridge = productionSource("engine/queue/QueueEventBridge.kt")
        val engine = productionSource("engine/PlaybackEngine.kt")
        val coordinator = productionSource("engine/queue/PlaybackQueueCoordinator.kt")
        val lifecycle = productionSource("engine/session/SessionLifecycleManager.kt")
        // The from-rest resets: three, each at frame 0, and no other reset of the stage anywhere in production.
        val fromRest = "(resetTemperedStage|\\.reset)\\([^\\n]*fromRest = true, trackFrame = 0L\\)".toRegex()
        assertEquals("one from-rest reset in the dispatcher (the build)", 1, fromRest.findAll(dispatcher).count())
        assertEquals("one from-rest reset in the session (the T14 cut)", 1, fromRest.findAll(session).count())
        assertEquals("one from-rest reset in the bridge (the join)", 1, fromRest.findAll(bridge).count())
        val anyReset = "resetTemperedStage\\(|TemperedProcessor\\(".toRegex()
        assertEquals("no stage, no reset of it, outside the three sites and the binder", 0,
            anyReset.findAll(engine).count() + anyReset.findAll(coordinator).count() + anyReset.findAll(lifecycle).count())
        assertEquals("the one mid-track reset is the binder's", 1, "fromRest = false".toRegex().findAll(dispatcher).count())
        assertEquals(0, "fromRest = false".toRegex().findAll(session).count() + "fromRest = false".toRegex().findAll(bridge).count())
        // Every restart-at-position route dispatches a restart event; none seeks in place or resets the stage.
        val restartCold = slice(engine, "internal fun restartCurrentColdAt(positionMs: Long, reason: String): Boolean {", "\n    }")
        assertTrue(restartCold.contains("dispatchQueueEvent(QueueEvent.RestartCurrentAtPositionMs(positionMs))"))
        for (route in listOf("internal fun restartCurrentColdAtCurrentPosition(reason: String) {", "fun requestRegimeRebuild(")) {
            val body = slice(engine, route, "\n    }")
            assertTrue("$route restarts cold at a position", body.contains("restartCurrentColdAt(positionMs, reason)"))
        }
        val seek = slice(engine, "fun seekTo(trackRelativeFrames: Long) {", "\n    }")
        assertEquals("seekTo's cold routes restart at the frame or the position", 2, "QueueEvent\\.RestartCurrentAtFrame\\(trackRelativeFrames\\)".toRegex().findAll(seek).count())
        assertTrue(seek.contains("restartCurrentColdAt(trackRelativeFrames * 1000L / rateHz, \"Seek inside the join window\")"))
        assertTrue("the modulator's admission restart dispatches a restart event", engine.contains("QueueEvent.RestartCurrentAtFrame(seekFrame)") && engine.contains("QueueEvent.RestartCurrentAtPositionMs(positionMs)"))
        // The coordinator turns each into StopSession + StartTrack carrying the position or frame.
        val atMs = slice(coordinator, "private fun handleRestartCurrentAtPositionMs(", "\n    }")
        assertInOrder(atMs, "commands.add(QueueCommand.StopSession)", "commands.add(QueueCommand.StartTrack(", "seekPositionMs = event.positionMs,")
        val atFrame = slice(coordinator, "private fun handleRestartCurrentAtFrame(", "\n    }")
        assertInOrder(atFrame, "commands.add(QueueCommand.StopSession)", "commands.add(QueueCommand.StartTrack(", "seekFrame = event.trackRelativeFrame,")
        // The bridge keeps the command's seek as the pending start seek; the lifecycle dispatches it at the new start.
        assertTrue(bridge.contains("setPendingStartSeekFrame(originalCommand.seekFrame)"))
        assertTrue(bridge.contains("setPendingStartSeekPositionMs(originalCommand.seekPositionMs)"))
        assertEquals("the lifecycle dispatches the seek-after-start once", 1, "\\n\\s*dispatchSeekAfterStartAndPreservePause\\(".toRegex().findAll(lifecycle).count())
        val helper = slice(lifecycle, "internal fun dispatchSeekAfterStartAndPreservePause(", "\n}")
        assertTrue(helper.contains("seekTo(trackOffsetFrames + seekFrame)"))
        assertTrue(helper.contains("seekTo(trackOffsetFrames + convertedFrame)"))
        // The session posts a seek through onSeekRequested, the binder's hook.
        assertTrue(session.contains("return onSeekRequested?.invoke(claimed.frame)"))
        assertTrue(dispatcher.contains("paced.onSeekRequested = { sessionContinuousFrame ->"))

        // The rig: a pending position is converted at the NEW session's rate and seeks exactly once, then is cleared.
        val seeks = mutableListOf<Long>()
        var pendingMs: Long? = 1_500L
        var pendingFrame: Long? = null
        var paused = false
        com.voxmachinaaudio.player.engine.session.dispatchSeekAfterStartAndPreservePause(
            isDsdSourceSeekable = null,
            getPendingStartSeekFrame = { pendingFrame }, setPendingStartSeekFrame = { pendingFrame = it },
            getPendingStartSeekPositionMs = { pendingMs }, setPendingStartSeekPositionMs = { pendingMs = it },
            getPendingStartPaused = { paused }, setPendingStartPaused = { paused = it },
            getCurrentSampleRateHz = { 96_000 }, trackOffsetFrames = 1_000_000L,
            seekTo = { seeks += it }, pause = {},
        )
        assertEquals(listOf(1_000_000L + 144_000L), seeks)
        assertNull(pendingMs)
    }

    private fun productionSource(relative: String): String {
        val path = "java/com/voxmachinaaudio/player/$relative"
        val file = listOf(File("src/main/$path"), File("app/src/main/$path")).firstOrNull { it.isFile } ?: error("$path not found")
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
}
