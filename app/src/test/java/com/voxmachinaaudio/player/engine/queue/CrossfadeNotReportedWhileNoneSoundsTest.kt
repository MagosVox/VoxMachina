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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.engine.regime.AdmissionCase
import com.voxmachinaaudio.player.engine.regime.TransportRegime
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Rite of the Woven Passage, G1a/G1b-ii: no event or snapshot reports a crossfade that does not sound. The
 * coordinator is Passage-blind (it holds no L, S or policy) and never assigns CROSSFADE: its stored policy stays
 * PREWARMED_HARD_CUT, and these tests drive the REAL coordinator and pin the queue package's source. The snapshot's
 * label over the mix (a read-only projection of the session's live fact) is proven in [CrossfadeProjectionTest];
 * the bridge's one-shot event restatement at the audible boundary is the third test here.
 * DECLARED fake (TA3): the stub PCM source behind the prewarm payload.
 */
class CrossfadeNotReportedWhileNoneSoundsTest {

    private fun req(n: String) = OneFilePlaybackRequest(uriString = "content://test/$n", displayName = n)

    private val regime = TransportRegime(
        alternateSetting = 2, sampleRateHz = 48000, channelCount = 2, bitResolution = 24, subslotSize = 3,
        payloadFormat = PayloadFormat.S24_3LE, descriptorBitDepth = 24, realizedCase = AdmissionCase.NATIVE,
    )

    private fun payload(): SessionPayload.FloatPayload {
        val src = object : PcmFloatSource {
            override val sampleRateHz = 48000
            override val channelCount = 2
            override val sourceBitDepth = 24
            override val isExhausted = false
            override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        return SessionPayload.FloatPayload(
            BufferedSourcePipeline.Pipeline(
                source = src, producerThread = Thread {}, format = SourceFormat(48000, 2, 24),
                readyLatch = CountDownLatch(0), stopFlag = AtomicBoolean(false), upstream = src,
                buffer = PcmFloatBuffer(channelCount = 2, capacityFrames = 480),
            ),
        )
    }

    /**
     * TA1 (what tested): Drives a real PlaybackQueueCoordinator over a three-track queue through a play,
     *   a same-regime prewarm and drain-swap commit (a natural boundary), a regime-break skip and a
     *   later commit; collects every QueueSnapshot (coordinator.snapshot() and each PublishSnapshot) and
     *   every TrackTransitionEvent emitted; asserts each snapshot.transitionPolicy and each
     *   event.transitionType equals PREWARMED_HARD_CUT, and that at least one snapshot and one event
     *   were seen (so the loop is not vacuous).
     *
     * TA2 (user-observable): Whatever the listener's crossfade setting, a track change the engine itself
     *   records (the queue's own record, with no live mix fact present) is the gapless cut it is: the queue record
     *   never claims a crossfade, so none can be shown for a change that does not blend. The label is projected
     *   only while a real mix sounds (CrossfadeProjectionTest).
     *
     * TA3 (semantics): Preserves the lock's "Close loop, open G1a" delegation as restated at G1b-ii (queue.TP1,
     *   TP2, TP4, C1-C3): the coordinator's _transitionPolicy stays PREWARMED_HARD_CUT always (G1b2-3); no
     *   event or snapshot reports a crossfade that does not sound. Declared fake: the stub PCM source in the
     *   prewarm payload.
     */
    @Test
    fun `snapshots and transition events keep PREWARMED_HARD_CUT through natural and skip transitions`() {
        val seenPolicies = mutableListOf<TransitionPolicy>()
        val seenEvents = mutableListOf<TransitionPolicy>()
        fun collect(cmds: List<QueueCommand>) {
            cmds.filterIsInstance<QueueCommand.PublishSnapshot>().forEach { seenPolicies += it.snapshot.transitionPolicy }
            cmds.filterIsInstance<QueueCommand.EmitTransitionEvent>().forEach { seenEvents += it.event.transitionType }
        }
        val c = PlaybackQueueCoordinator(QueueManager(listOf(req("a"), req("b"), req("c"))))
        collect(c.onEvent(QueueEvent.PlayQueue(listOf(req("a"), req("b"), req("c")))))
        seenPolicies += c.snapshot().transitionPolicy
        val gen = c.currentGeneration.get()
        c.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Ready(req("b"), payload(), regime, TransitionFeasibility.SAME_RENDER_REGIME, gen)))
        collect(c.commitDrainSwap(req("a"), req("b"), gen))
        seenPolicies += c.snapshot().transitionPolicy
        collect(c.onEvent(QueueEvent.SkipNext))
        seenPolicies += c.snapshot().transitionPolicy
        collect(c.onEvent(QueueEvent.SkipPrevious()))
        seenPolicies += c.snapshot().transitionPolicy

        assertTrue("snapshots seen", seenPolicies.isNotEmpty())
        assertTrue("transition events seen", seenEvents.isNotEmpty())
        assertTrue("snapshots: $seenPolicies", seenPolicies.all { it == TransitionPolicy.PREWARMED_HARD_CUT })
        assertTrue("events: $seenEvents", seenEvents.all { it == TransitionPolicy.PREWARMED_HARD_CUT })
        assertFalse(seenPolicies.contains(TransitionPolicy.CROSSFADE))
        assertEquals(TransitionPolicy.PREWARMED_HARD_CUT, c.snapshot().transitionPolicy)
    }

    /**
     * TA1 (what tested): Reads the production sources of the queue package and asserts the only non-comment
     *   lines that qualify TransitionPolicy.CROSSFADE are exactly two: the event's restatement in the bridge's
     *   `reportedAsCrossfade` (a `transitionType =` line) and the coordinator's read-only projection in snapshot()
     *   (a `transitionPolicy =` line); and that PlaybackQueueCoordinator's `_transitionPolicy` still has
     *   exactly one declaration-assignment, to PREWARMED_HARD_CUT. (Amended at G1b-ii from the G1b-i pin of one
     *   line: the snapshot is named CROSSFADE by the coordinator's derived projection while the mix sounds.)
     *
     * TA2 (user-observable): The transition event and the snapshot the app publishes (and the diagnostics export
     *   and screens that show them) name a crossfade only through those two sites, made for a Passage that is
     *   actually mixing; a future wiring edit that flips the policy elsewhere is caught.
     *
     * TA3 (semantics; STRUCTURE ONLY, a text pin proves presence, not behaviour): Preserves queue.TP1/TP2/TP4 as
     *   restated at G1b-ii: "_transitionPolicy stays PREWARMED_HARD_CUT; the event names CROSSFADE at the audible
     *   boundary of an armed, mixing Passage; the snapshot names it as a read-only projection while the mix's
     *   audible end lies ahead" (G1b2-2, G1b2-3). LIMITS (declared): a line-anchored tripwire in the queue package
     *   only; the behaviour is CrossfadeProjectionTest and the call-site guards are in PassageWiringPinTest.
     */
    @Test
    fun `CROSSFADE is named in the queue package only by the bridge's armed restatement and the coordinator's projection`() {
        val root = generateSequence(File(System.getProperty("user.dir") ?: ".").absoluteFile) { it.parentFile }
            .map { listOf(File(it, "app/src/main/java/com/voxmachinaaudio/player/engine/queue"), File(it, "src/main/java/com/voxmachinaaudio/player/engine/queue")) }
            .flatten().first { it.isDirectory }
        val uses = root.listFiles { f -> f.extension == "kt" }!!.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                val code = line.substringBefore("//")
                if (!code.trimStart().startsWith("*") && !code.trimStart().startsWith("/*") &&
                    code.contains("TransitionPolicy.CROSSFADE")) "${f.name}:${i + 1}" else null
            }
        }
        assertTrue("CROSSFADE used outside the event restatement and the snapshot projection: $uses", uses.size == 2 &&
            uses.count { it.startsWith("QueueEventBridge.kt:") } == 1 && uses.count { it.startsWith("PlaybackQueueCoordinator.kt:") } == 1)
        val coordinator = File(root, "PlaybackQueueCoordinator.kt").readLines()
        val assigns = coordinator.filter { Regex("""_transitionPolicy[ ]*(:[^=]*)?=[^=]""").containsMatchIn(it.substringBefore("//")) }
        assertTrue("one declaration, no reassignments: $assigns", assigns.size == 1 && assigns[0].contains("PREWARMED_HARD_CUT"))
    }

    /**
     * TA1 (what tested): Takes the real coordinator's commands for a drain-swap commit (a transition event
     *   and snapshots, all PREWARMED_HARD_CUT), runs the bridge's `reportedAsCrossfade` over them (reflection:
     *   the function is private and field-free), and asserts every restated EmitTransitionEvent carries
     *   CROSSFADE, that every PublishSnapshot is left exactly as the coordinator built it (PREWARMED_HARD_CUT: the
     *   function restates the event only; the snapshot's CROSSFADE is the coordinator's derived projection over
     *   the mix, proven in CrossfadeProjectionTest), that every other field of those commands and every
     *   other command are unchanged, and that the input list is not mutated.
     *
     * TA2 (user-observable): For a transition that really mixes, the transition event the app publishes (and
     *   the flourish it drives) names it as a crossfade at the instant the mix begins to sound, with the same
     *   track and times as the gapless cut would have shown; the label on the screens and in the export is the
     *   coordinator's projection, not this function's.
     *
     * TA3 (semantics): Preserves the G1b-i report row (build list item 6) as restated at G1b-ii: CROSSFADE
     *   restated on the event of the pending transition's pre-built commands, no other change; "report no
     *   crossfade that does not sound" (the caller's armed-and-held guard is pinned in PassageWiringPinTest).
     */
    @Test
    fun `an armed Passage restates the transition event as CROSSFADE and leaves the stored snapshot alone`() {
        val c = PlaybackQueueCoordinator(QueueManager(listOf(req("a"), req("b"), req("c"))))
        c.onEvent(QueueEvent.PlayQueue(listOf(req("a"), req("b"), req("c"))))
        val gen = c.currentGeneration.get()
        c.onEvent(QueueEvent.PrewarmUpdated(PrewarmContext.Ready(req("b"), payload(), regime, TransitionFeasibility.SAME_RENDER_REGIME, gen)))
        val commands = c.commitDrainSwap(req("a"), req("b"), gen)
        val events = commands.filterIsInstance<QueueCommand.EmitTransitionEvent>()
        val snaps = commands.filterIsInstance<QueueCommand.PublishSnapshot>()
        assertTrue("non-vacuous", events.isNotEmpty() && snaps.isNotEmpty())
        assertTrue(events.all { it.event.transitionType == TransitionPolicy.PREWARMED_HARD_CUT })
        assertTrue(snaps.all { it.snapshot.transitionPolicy == TransitionPolicy.PREWARMED_HARD_CUT })

        val unsafeField = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = unsafeField.get(null) as sun.misc.Unsafe
        val bridge = unsafe.allocateInstance(QueueEventBridge::class.java)
        QueueEventBridge::class.java.getDeclaredField("passagePublishLock").also { it.isAccessible = true }.set(bridge, Any())
        val fn = QueueEventBridge::class.java.getDeclaredMethod("reportedAsCrossfade", List::class.java).apply { isAccessible = true }
        val before = commands.toList()
        @Suppress("UNCHECKED_CAST")
        val restated = fn.invoke(bridge, commands) as List<QueueCommand>

        assertEquals(before, commands)
        assertEquals(commands.size, restated.size)
        for ((old, new) in commands.zip(restated)) {
            when (old) {
                is QueueCommand.EmitTransitionEvent -> {
                    assertEquals(old.event.copy(transitionType = TransitionPolicy.CROSSFADE), (new as QueueCommand.EmitTransitionEvent).event)
                }
                is QueueCommand.PublishSnapshot -> {
                    assertEquals("this function leaves the stored snapshot to the coordinator's value", old, new)
                }
                else -> assertEquals(old, new)
            }
        }
        assertTrue(restated.filterIsInstance<QueueCommand.EmitTransitionEvent>().all { it.event.transitionType == TransitionPolicy.CROSSFADE })
        assertTrue(restated.filterIsInstance<QueueCommand.PublishSnapshot>().all { it.snapshot.transitionPolicy == TransitionPolicy.PREWARMED_HARD_CUT })
    }
}
