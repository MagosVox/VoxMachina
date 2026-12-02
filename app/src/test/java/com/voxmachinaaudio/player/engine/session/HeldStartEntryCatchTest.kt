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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorCommand
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorSessionState
import com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator
import com.voxmachinaaudio.player.engine.queue.QueueEvent
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Held Start (`memory/proposed/campaign_rite_of_the_held_start.md`): the entry catch of
 * `SessionCreationDispatcher.executeCreateSession` ends a launch whose synchronous pre-launch throws after its record exists,
 * on the held release (I1, I2) and the nested BASELINE_LOCKED re-entry (I1), and rethrows a throw before the record (§3.1).
 *
 * Harness: the REAL dispatcher entry on the [WideDispatcherShell], whose `dispatchCoordinatorEvent` seam is wired, as
 * `PlaybackEngine.dispatchEvent` wires it, to a REAL [PlaybackCoordinator] (`onEvent`, then each command: `CreateSession` runs
 * the real `executeCreateSession` on the publishing thread, `StopSession` runs the real `cancelSessionCreationJob`, as
 * `SessionLifecycleManager.executeStopSession` does first), and `isLaunchAborted` to the coordinator's own. The pre-launch fault
 * is raised ONCE by the `consumePendingDvSnapshot` seam (the first statement after the record, the guards and the spec
 * consumption, before the provisional probe's section); one-shot, because the entry catch's skip calls the seam again to clear
 * the snapshot. DECLARED fakes (TA3): those of [WideDispatcherShell]; the recording `dispatchQueueEvent`, `addCoordinatorError`
 * and `recordRejection` seams (a null trip: below the halt threshold); the old session's pacing `finally` (modelled as the
 * SessionLifecycleManager's two statements: its launch gate, then its queue `SessionTerminated`); an Unsafe orchestrator holding
 * only a request (the track the skip card names); a do-nothing `StreamingSession`.
 */
class HeldStartEntryCatchTest {

    private val unsafe: Unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    private val profiles: List<DescriptorProfile> = listOf(
        TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000)),
        TestProfiles.alt2S24().copy(sampleRates = setOf(48_000, 96_000)),
    )
    private val sourceMeta = SourceMetadata(
        codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 48_000, bitDepth = 24, channelCount = 2,
        durationMs = 60_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )
    private var shell: WideDispatcherShell? = null
    private val coordinator = PlaybackCoordinator()
    private val coordinatorTerminals = CopyOnWriteArrayList<SessionOutcome>()
    private val queueTerminals = CopyOnWriteArrayList<SessionOutcome>()
    private val cards = CopyOnWriteArrayList<String>()
    private val rejections = CopyOnWriteArrayList<ProbeFailureReason?>()
    /** Raised once by the DV snapshot seam on the [faultOnCall]-th call (taken as it is raised). */
    private val fault = AtomicReference<(() -> Exception)?>(null)
    @Volatile private var faultOnCall = 1
    private val dvConsumes = AtomicInteger(0)
    /** Holds launch 1's coroutine at its stopping seam, so its record stays open for the gate. */
    private val parked = CountDownLatch(1)
    private val releaseParked = CountDownLatch(1)
    @Volatile private var orchestrator: OneFilePlaybackOrchestrator? = null

    @After fun tearDown() { releaseParked.countDown(); shell?.scope?.cancel() }

    private fun classify(target: WideOutputTarget): RegimeSelection.Selected =
        RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE, sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
            wideOutputTarget = target,
        ) as RegimeSelection.Selected

    private fun seam(s: WideDispatcherShell, name: String, value: Any?) =
        SessionCreationDispatcher::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(s.dispatcher, value)

    /** A Wide shell on a UAC2 DAC whose track is classified at [target], with the recording seams. */
    private fun shell(target: WideOutputTarget, withMeta: Boolean): WideDispatcherShell {
        val selection = classify(target)
        val s = WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = true),
            baselineSpec = classify(WideOutputTarget.AUTO).streamSpec,
            live = target,
            sourceMeta = if (withMeta) sourceMeta else null,
        ).also { it.regime = selection; it.overrideSpec = selection.streamSpec; shell = it }
        seam(s, "consumePendingDvSnapshot", {
            val n = dvConsumes.incrementAndGet()
            if (n >= faultOnCall) fault.getAndSet(null)?.let { throw it() }
            null as Boolean?
        })
        seam(s, "dispatchQueueEvent", { e: QueueEvent -> if (e is QueueEvent.SessionTerminated) queueTerminals.add(e.outcome); Unit })
        seam(s, "addCoordinatorError", { m: String -> cards.add(m); Unit })
        seam(s, "recordRejection", { r: ProbeFailureReason? ->
            rejections.add(r); null as com.voxmachinaaudio.player.engine.queue.RejectionLadder.TripVerdict?
        })
        return s
    }

    /** `PlaybackEngine.dispatchEvent`: the coordinator's transition, then its commands, on the dispatching thread. */
    private fun engineDispatch(s: WideDispatcherShell, e: CoordinatorEvent) {
        if (e is CoordinatorEvent.SessionTerminated) coordinatorTerminals.add(e.outcome)
        for (command in coordinator.onEvent(e)) when (command) {
            is CoordinatorCommand.CreateSession -> s.dispatcher.executeCreateSession(command.epoch)
            is CoordinatorCommand.StopSession -> s.dispatcher.cancelSessionCreationJob()
            else -> Unit
        }
    }

    private fun namedOrchestrator(request: OneFilePlaybackRequest): OneFilePlaybackOrchestrator =
        (unsafe.allocateInstance(OneFilePlaybackOrchestrator::class.java) as OneFilePlaybackOrchestrator).also {
            OneFilePlaybackOrchestrator::class.java.getDeclaredField("request").also { f -> f.isAccessible = true }.set(it, request)
        }

    private val idleSession = object : StreamingSession {
        override val state: StateFlow<SessionState> = MutableStateFlow(SessionState.IDLE)
        override val snapshots: StateFlow<SessionSnapshot?> = MutableStateFlow(null)
        override fun start() {}
        override fun stop() {}
        override fun pause() {}
        override fun resume() {}
        override fun seekTo(framePosition: Long) {}
        override fun terminalOutcome(): SessionOutcome? = null
        override fun lastError(): String? = null
    }

    /**
     * TA1 (what tested): the real coordinator runs launch 1 (its coroutine held at the stopping seam, its record open), takes it
     *   to RUNNING, then a stop (STOPPING) and a start, which the coordinator HOLDS. The old session's pacing `finally` is run as
     *   the SessionLifecycleManager runs it: the launch gate (`currentLaunchTerminalGate()`, CANCELLED for a stop), then its queue leg, which dispatches only while
     *   `getQueueSessionGeneration() == getCurrentGeneration()` (SessionLifecycleManager.kt:1020-1028; the generations modelled).
     *   Inside the gate's publish the coordinator releases the held start, and the successor's whole pre-launch runs on that
     *   thread and throws after its record exists. Requires: nothing escapes the gate; the old finally REACHES its
     *   queue leg, which the generation check then drops (the successor's SKIPPED advanced the queue); coordinator terminals
     *   exactly [CANCELLED, SKIPPED]; exactly one queue SKIPPED from the dispatcher;
     *   the coordinator out of STARTING (TERMINAL_COMPLETED); one skip card naming the track; one ladder rejection, untyped; the
     *   pending DV snapshot cleared (launch 1's read, the successor's throwing read, the skip's clear). On 00c6fcf12 the throw
     *   unwinds through the gate: the old finally never reaches its leg and the coordinator stays STARTING with no terminal.
     * TA2 (user-observable): a track whose start was held behind a stop and then failed before launch (the DAC refusing the probe)
     *   is skipped with the skip card naming it, and the queue moves on, where before the engine stayed "starting", silent.
     * TA3 (semantics): campaign §4 first item; invariants I1 (held release) and I2; §3.3. DECLARED fakes: class KDoc.
     */
    @Test
    fun `a held successor whose pre-launch throws is skipped once and the old session's finally reaches its queue leg`() {
        val s = shell(WideOutputTarget.AUTO, withMeta = false)
        seam(s, "dispatchCoordinatorEvent", { e: CoordinatorEvent -> engineDispatch(s, e) })
        seam(s, "isLaunchAborted", { epoch: Long -> coordinator.isLaunchAborted(epoch) })
        seam(s, "orchestrator", { orchestrator })
        seam(s, "prewarmSourceMetadata", {
            parked.countDown()
            releaseParked.await(10, TimeUnit.SECONDS)
            throw WideDispatcherShell.StopHere()
        })
        coordinator.onEvent(CoordinatorEvent.DeviceAttached("dev1", "Test Device"))
        coordinator.onEvent(CoordinatorEvent.PermissionGranted)
        coordinator.onEvent(CoordinatorEvent.ScanCompleted(profiles, s.usb.currentSpec))

        engineDispatch(s, CoordinatorEvent.StartRequested)
        assertTrue("launch 1 reached its stopping seam, its record open", parked.await(10, TimeUnit.SECONDS))
        engineDispatch(s, CoordinatorEvent.SessionCreated(idleSession))
        val gate = s.dispatcher.currentLaunchTerminalGate()
        assertTrue("launch 1's gate, as executeStartSession reads it", gate != null)
        engineDispatch(s, CoordinatorEvent.StopRequested)
        engineDispatch(s, CoordinatorEvent.StartRequested)
        assertEquals("the start is held behind the stop", CoordinatorSessionState.STOPPING, coordinator.snapshot().sessionState)

        orchestrator = namedOrchestrator(OneFilePlaybackRequest(id = 9, uriString = "file:///h.flac", displayName = "Held", artist = "Artist"))
        fault.set { IllegalStateException("provisional probe fault") }
        // The queue's generations, modelled explicitly (DECLARED): the successor's StartTrack stamped its generation on the bridge
        // (`queueSessionGeneration`, QueueEventBridge.kt:2645) at the queue's current one; the dispatcher's SKIPPED then advances the
        // queue to the next track (`PlaybackQueueCoordinator.handleSessionTerminated`, `currentGeneration.incrementAndGet()`).
        val currentGeneration = java.util.concurrent.atomic.AtomicLong(2L)
        val queueSessionGeneration = java.util.concurrent.atomic.AtomicLong(2L)
        seam(s, "dispatchQueueEvent", { e: QueueEvent ->
            if (e is QueueEvent.SessionTerminated) { queueTerminals.add(e.outcome); currentGeneration.incrementAndGet() }
            Unit
        })
        var legReached = false
        val oldQueueLeg = CopyOnWriteArrayList<SessionOutcome>()
        val escaped = runCatching {
            // SessionLifecycleManager.kt:1011-1028, the pacing finally of a stopped session: the gate, then the queue leg.
            gate!!(SessionOutcome.CANCELLED, null)
            legReached = true
            if (queueSessionGeneration.get() == currentGeneration.get()) oldQueueLeg.add(SessionOutcome.CANCELLED)
        }.exceptionOrNull()

        assertNull("the successor's throw does not escape into the old session's finally: $escaped", escaped)
        assertTrue("the old session's finally reaches its queue leg", legReached)
        assertTrue("whose generation check drops it once the successor's SKIPPED advanced the queue: $oldQueueLeg", oldQueueLeg.isEmpty())
        assertEquals("the old terminal, then exactly one for the successor", listOf(SessionOutcome.CANCELLED, SessionOutcome.SKIPPED),
            coordinatorTerminals.toList())
        assertEquals("the queue's matching terminal", listOf(SessionOutcome.SKIPPED), queueTerminals.toList())
        assertEquals("the coordinator left STARTING", CoordinatorSessionState.TERMINAL_COMPLETED, coordinator.snapshot().sessionState)
        assertEquals("the skip card names the track", listOf("Track skipped: Held - Artist - file missing or deleted. Refresh the Census."),
            cards.toList())
        assertEquals("one ladder rejection, untyped", listOf<ProbeFailureReason?>(null), rejections.toList())
        assertEquals("the skip clears the pending DV snapshot", 3, dvConsumes.get())
    }

    /**
     * TA1 (what tested): a Wide 96 kHz track on a UAC2 DAC whose real provisional clock write fails: the real baseline re-classify
     *   and the nested BASELINE_LOCKED re-entry (its own record, same epoch), whose pre-launch throws (the second DV snapshot read).
     *   Requires: nothing escapes the outer `executeCreateSession`; exactly one coordinator terminal, SKIPPED; exactly one queue
     *   SKIPPED; the skip card; one rejection; the refused rate recorded; no spec opened. On 00c6fcf12 the throw unwinds through
     *   the outer launch to the caller and nothing is published.
     * TA2 (user-observable): a track whose DAC refused its rate and whose baseline retry then failed before launch is skipped with
     *   the skip card, and the queue moves on, never left "starting".
     * TA3 (semantics): campaign §3.3 ("each nested BASELINE_LOCKED re-entry ... is ended by its own entry catch. The caller sees
     *   no throw") and I1. DECLARED fakes: class KDoc; the orchestrator is the shell's (no request: the unnamed card).
     */
    @Test
    fun `a nested BASELINE_LOCKED re-entry that throws ends in exactly one terminal`() {
        val s = shell(WideOutputTarget(96_000, 16), withMeta = true)
        faultOnCall = 2
        fault.set { IllegalStateException("re-entry fault") }
        val escaped = runCatching { s.dispatcher.executeCreateSession(1L) }.exceptionOrNull()

        assertNull("the caller sees no throw: $escaped", escaped)
        assertEquals("the probe was refused and re-classified", setOf(96_000), s.usb.provisionalRejectedRates)
        assertEquals("exactly one coordinator terminal, SKIPPED", listOf("SKIPPED"), s.terminals.toList())
        assertEquals("the queue's matching terminal", listOf(SessionOutcome.SKIPPED), queueTerminals.toList())
        assertEquals("the skip card", listOf("Track skipped - the file is missing or was deleted. Refresh the Census."), cards.toList())
        assertEquals("one ladder rejection", 1, rejections.size)
        assertTrue("nothing opened: ${s.opened}", s.opened.isEmpty())
        assertEquals("outer read, re-entry's throwing read, the skip's clear", 3, dvConsumes.get())
    }

    /**
     * TA1 (what tested): a throw before the launch's record exists (the per-track spec read in `deferForTemperedRead`, the
     *   first statement of a fresh launch) is RETHROWN to the caller unchanged; nothing is published, carded, rejected or claimed.
     * TA2 (user-observable): none new: on the inline path the bridge's catch still ends such a start exactly as before.
     * TA3 (semantics): campaign §3.1 ("If no record of this epoch is open ... log and RETHROW to the caller, exactly as before
     *   this rite"); I3. A non-regression pin: it passes on 00c6fcf12 too, by construction.
     */
    @Test
    fun `a throw before the record exists is rethrown to the caller and publishes nothing`() {
        val s = shell(WideOutputTarget.AUTO, withMeta = false)
        val raised = IllegalStateException("field read before the record")
        seam(s, "getSessionOverrideSpec", { throw raised })
        val claims = AtomicInteger(0)
        seam(s, "claimPrewarmPayload", { claims.incrementAndGet(); null as SessionPayload? })
        val escaped = runCatching { s.dispatcher.executeCreateSession(1L) }.exceptionOrNull()

        assertSame("the same throw reaches the caller", raised, escaped)
        assertTrue("no coordinator terminal: ${s.terminals}", s.terminals.isEmpty())
        assertTrue("no queue terminal, card or rejection", queueTerminals.isEmpty() && cards.isEmpty() && rejections.isEmpty())
        assertEquals("nothing claimed", 0, claims.get())
    }
}
