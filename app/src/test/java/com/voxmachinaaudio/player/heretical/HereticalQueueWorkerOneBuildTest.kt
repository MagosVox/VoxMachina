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

package com.voxmachinaaudio.player.heretical

import android.media.AudioDeviceInfo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.session.CountingDsdReader
import com.voxmachinaaudio.player.heretical.session.HereticalAudioFormat
import com.voxmachinaaudio.player.heretical.session.HereticalAudioTrackSink
import com.voxmachinaaudio.player.heretical.session.HereticalDsdStreamingSession
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import com.voxmachinaaudio.player.heretical.session.RequestIdentity
import com.voxmachinaaudio.player.heretical.session.HereticalStreamingSession
import com.voxmachinaaudio.player.heretical.session.PcmFixtureSource
import com.voxmachinaaudio.player.heretical.session.RecordingDsdSink
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Rite of the Basshead's Benediction G4, the Errant cure ("Cure as USB does"): the heretical worker owns ONE build, and the unreachable state is tested unreachable.
 *
 * ## What is reachable on the plain JVM
 * The REAL [HereticalQueueWorker], REAL [HereticalSessionFactory] and REAL [HereticalLifecycleManager] are driven. `create` cannot reach the decoder on the JVM (a hard native
 * `object` call), and [HereticalStreamingSession] / the factory are final with no seam, so `create` is driven to the rejection that precedes the decoder (the request's track
 * URI is null). The create for track N is SUSPENDED at the factory's stage-row read (`readTemperedSnapshot`, the first suspension in `create`, gated per songId by a
 * [CompletableDeferred] and made non-cancellable so the create RETURNS after a cancel, as a create past its last cancellable point does). What is observable is therefore:
 *  - the order of the creates (enter / exit of each create, whether the prior build had ended when the next create began),
 *  - which builds ever began a create (a build cancelled while waiting never does),
 *  - the events handed over: a superseded create's rejection emits NOTHING, the live build's rejection emits once,
 *  - whether a build is alive (the worker's private `build` job).
 * NOT observable here, disclosed: a launched live session (`Success*` needs a real decode) and the loudness stamp (written only after the decoder). Those two are covered by the
 * ordering proof (B's create begins only after A's create has ended, so every A stamp write precedes B's clear) and by the source pins on the superseded hand-off branches.
 *
 * TA1: each test. TA2: a listener who skips during a slow build never hears the superseded track or has its loudness on the successor.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalQueueWorkerOneBuildTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob())

    @After
    fun tearDown() { scope.cancel() }

    // ------------------------------------------------------------------------------------------------------------------------------ fixtures

    private class Queue(val songIds: List<Long>, var index: Int = 0) : HereticalQueueSource {
        val songId: Long get() = songIds[index]
        /** Test hooks: [nullUri] makes the queue empty (as an emptied queue); [onUriRead] runs on each read of the URI (before it is returned). */
        @Volatile var nullUri = false
        @Volatile var onUriRead: (() -> Unit)? = null
        override val currentTrackUri: String? get() { onUriRead?.invoke(); return if (nullUri) null else "content://track/${songId}" }
        override val currentTrackTitle: String? = "T"
        override val currentTrackArtist: String? = "A"
        override val currentTrackAlbumArtUri: String? = null
        override val currentTrackDurationMs: Long = 60_000L
        override fun hasNext(): Boolean = index < songIds.lastIndex
        override fun advance() { if (index < songIds.lastIndex) index++ }
        override fun previous() { if (index > 0) index-- }
    }

    private class Rig(val worker: HereticalQueueWorker, val queue: Queue, val gates: Map<Long, CompletableDeferred<Unit>>, val controller: HereticalController) {
        val entered: Map<Long, CompletableDeferred<Unit>> = gates.keys.associateWith { CompletableDeferred() }
        /** Ordered record: "enter N", "exit N" (the create for songId N passed its gate), "enter N | prior build ended=bool". */
        val log = CopyOnWriteArrayList<String>()
        val events = CopyOnWriteArrayList<HereticalPipelineEvent>()
        /** Every snapshot the lifecycle manager's `onSessionInstalled` was handed (it is invoked only when a session is installed). */
        val installed = CopyOnWriteArrayList<Any>()
        val onEvent: (HereticalPipelineEvent) -> Unit = { events += it }
        /** The build Job of the track that is ahead of the one entering (set by the test before it launches the successor). */
        @Volatile var watched: Job? = null

        /** The worker's private current build job. */
        fun build(): Job? = HereticalQueueWorker::class.java.getDeclaredField("build").also { it.isAccessible = true }.get(worker) as Job?

        fun launch() = worker.launchStartTrack(HereticalRouteSelection.BuiltInSpeaker, 48_000, 0L, onEvent)

        /** The next() sequence of the pipeline: stop, advance, launch (`HereticalPipeline.next`). */
        suspend fun next() {
            worker.stop()
            queue.advance()
            launch()
        }

        /** The natural advance: the private `advanceOrStop`, as a session's SessionCompleted event reaches it. */
        fun naturalAdvance() {
            val m = HereticalQueueWorker::class.java.getDeclaredMethod(
                "advanceOrStop", HereticalRouteSelection::class.java, Int::class.javaPrimitiveType, Function1::class.java,
            ).also { it.isAccessible = true }
            m.invoke(worker, HereticalRouteSelection.BuiltInSpeaker, 48_000, onEvent)
        }
    }

    /** Songs [songIds]; every gate starts CLOSED except those in [open]. */
    private fun rig(songIds: List<Long>, open: Set<Long> = emptySet()): Rig {
        val gates = songIds.associateWith { CompletableDeferred<Unit>().also { g -> if (it in open) g.complete(Unit) } }
        val queue = Queue(songIds)
        lateinit var rig: Rig
        val ctx = RuntimeEnvironment.getApplication()
        val audioManager = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        shadowOf(audioManager).setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()))
        val file = tmp.newFile("onebuild_prefs_${UUID.randomUUID()}.preferences_pb")
        val prefs = BtRoutePreferences(
            PreferenceDataStoreFactory.createWithPath(corruptionHandler = null, migrations = emptyList(), scope = scope, produceFile = { file.absolutePath.toPath() }),
        )
        val factory = HereticalSessionFactory(
            appContext = ctx,
            btRouteRepository = BtRouteRepository(ctx, scope),
            btRoutePreferences = prefs,
            getDisplayName = { "one build" },
            readRequestIdentity = { RequestIdentity(songId = queue.songId, uri = null, mime = null, dsdWitness = HereticalDsdWitness.Absent) }, // the request has no URI: create rejects ordinarily, AFTER the stage's row read (the decoder is never reached)
            getEqConfiguration = { null },
            getConvolverConfiguration = { null },
            getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            abandonRoomRestore = {},
            dispatchEvent = { },
            getTemperedNotch = { 1 }, // above 0, so the row read is invoked
            readTemperedSnapshot = { songId, _, _ ->
                val ended = rig.watched?.isCompleted
                rig.log += if (ended == null) "enter $songId" else "enter $songId | prior build ended=$ended"
                rig.entered.getValue(songId).complete(Unit)
                // non-cancellable: a cancel cannot interrupt the create here, so it RETURNS after the gate opens and the worker's hand-off decides what to do with it
                withContext(NonCancellable) { gates.getValue(songId).await() }
                rig.log += "exit $songId"
                null
            },
        )
        val controller = HereticalController()
        val worker = HereticalQueueWorker(
            scope = scope,
            queueSource = queue,
            sessionFactory = factory,
            lifecycleManager = HereticalLifecycleManager(scope = scope, controller = controller, mediaSyncProjection = HereticalMediaSyncProjection(queue), onSessionInstalled = { rig.installed += it }),
            btRoutePreferencesFlow = kotlinx.coroutines.flow.emptyFlow(),
        )
        rig = Rig(worker, queue, gates, controller)
        return rig
    }

    private fun <T> within(block: suspend CoroutineScope.() -> T): T = runBlocking { withTimeout(10_000) { block() } }

    private suspend fun Rig.awaitBuildEnd() { build()?.join() }

    private fun rejections(events: List<HereticalPipelineEvent>) = events.filterIsInstance<HereticalPipelineEvent.SessionRejected>()

    // ------------------------------------------------------------------------------------------------------------------------------ tests

    /**
     * TA1: the manager holds the mark that the restart is to run without a next song; the restart's build is launched and cancelled
     *   before its create returns: the mark is gone, so a later song's build does not take it.
     * TA2: after a broken next file and a quick skip, the song skipped to still runs into its successor.
     * TA3: local contract: the mark belongs to the build it was made for.
     */
    @Test
    fun `the mark to run without a next song does not outlive a cancelled restart build`() = within {
        val r = rig(listOf(1L))
        val manager = HereticalQueueWorker::class.java.getDeclaredField("lifecycleManager").also { it.isAccessible = true }
            .get(r.worker) as HereticalLifecycleManager
        HereticalLifecycleManager::class.java.getDeclaredField("skipNextJoin").also { it.isAccessible = true }.setBoolean(manager, true)
        r.launch()
        r.build()!!.cancel()
        r.gates.getValue(1L).complete(Unit)
        r.awaitBuildEnd()
        assertFalse(manager.takeSkipJoin())
    }

    /**
     * TA1 (d, control): a single unraced build runs its create once and hands its (ordinary) rejection over once; no build is alive afterwards.
     */
    @Test
    fun `control a single unraced build creates once and hands its result over`() = within {
        val r = rig(listOf(1L, 2L), open = setOf(1L))
        r.launch()
        r.awaitBuildEnd()
        assertEquals(listOf("enter 1", "exit 1"), r.log.toList())
        assertEquals("the live build's rejection is emitted once", 1, rejections(r.events).size)
        assertTrue("no build is alive after it ended", r.build()!!.isCompleted)
    }

    /**
     * TA1 (a): the Errant's counterexample. A's create is suspended; the next() sequence (stop, advance, launch B) runs; A's gate then opens. B's create must not begin until A's
     * create has ended (B waits on the join), A's superseded rejection emits nothing, B's emits once, and the stop does not return while A is still building.
     * A launched session is not observable on the JVM (disclosed above): A's result here is a Rejected, which the code drops silently when superseded; the superseded
     * Success branches are pinned below.
     */
    @Test
    fun `a skip during a slow build never overlaps creates and the superseded create emits nothing`() = within {
        val r = rig(listOf(1L, 2L), open = setOf(2L))
        r.launch()
        r.entered.getValue(1L).await()
        r.watched = r.build() // A's build job: B's create must find it ended
        val skip = async(Dispatchers.IO) { r.next() }
        delay(300)
        assertFalse("stop() does not return while the prior build is still creating", skip.isCompleted)
        assertFalse("B's create has not begun while A's is in flight", r.entered.getValue(2L).isCompleted)
        r.gates.getValue(1L).complete(Unit)
        skip.await()
        r.awaitBuildEnd()
        assertEquals(
            "creates are serialised: A enters and exits, THEN B enters having seen A's build ended",
            listOf("enter 1", "exit 1", "enter 2 | prior build ended=true", "exit 2"), r.log.toList(),
        )
        assertEquals("only B's rejection is emitted; A's superseded one emitted nothing", 1, rejections(r.events).size)
        assertTrue("one build at most is alive at the end (the last one has ended)", r.build()!!.isCompleted)
    }

    /**
     * TA1 (b): a natural advance (the private advanceOrStop a SessionCompleted reaches) racing a user next(). A is in flight; the natural advance launches B's build, which is
     * waiting on A; the user's next() then supersedes B before B ever began, and launches C. B's create NEVER begins; only A and C create, A before C, and only C's
     * rejection is emitted.
     */
    @Test
    fun `a natural advance racing a user skip never begins the superseded build`() = within {
        val r = rig(listOf(1L, 2L, 3L), open = setOf(2L, 3L))
        r.launch()
        r.entered.getValue(1L).await()
        r.watched = r.build()
        r.naturalAdvance() // B (song 2) is launched, and waits behind A
        assertEquals("the natural advance moved the queue to B", 2L, r.queue.songId)
        val skip = async(Dispatchers.IO) { r.next() } // supersedes B, launches C (song 3)
        delay(300)
        assertFalse("the user's skip is held behind the build chain", skip.isCompleted)
        assertFalse(r.entered.getValue(2L).isCompleted)
        assertFalse(r.entered.getValue(3L).isCompleted)
        r.gates.getValue(1L).complete(Unit)
        skip.await()
        r.awaitBuildEnd()
        assertFalse("the superseded natural-advance build never began a create", r.entered.getValue(2L).isCompleted)
        assertEquals(listOf("enter 1", "exit 1", "enter 3 | prior build ended=true", "exit 3"), r.log.toList())
        assertEquals("only the live build's rejection is emitted", 1, rejections(r.events).size)
    }

    /**
     * TA1 (c): stop() during an in-flight build returns only when that build has ended; afterwards no build is alive and nothing is emitted or launched, however long we wait.
     */
    @Test
    fun `stop during an in-flight build returns after the build ended and nothing follows`() = within {
        val r = rig(listOf(1L, 2L))
        r.launch()
        r.entered.getValue(1L).await()
        val job = r.build()!!
        val stop = async(Dispatchers.IO) { r.worker.stop() }
        delay(300)
        assertFalse("stop() waits for the in-flight create to end", stop.isCompleted)
        assertTrue("the build was cancelled at once", job.isCancelled)
        r.gates.getValue(1L).complete(Unit)
        stop.await()
        assertTrue("after stop() returns the build has ended", job.isCompleted)
        assertTrue("and no build is alive", r.build()!!.isCompleted)
        delay(300)
        assertEquals("the superseded create handed nothing over (no rejection, no session event)", emptyList<HereticalPipelineEvent>(), r.events.toList())
        assertEquals(listOf("enter 1", "exit 1"), r.log.toList())
    }

    /**
     * TA1 (a'): the cancellable form: a build still WAITING behind a prior build when stop() lands never begins its create at all.
     */
    @Test
    fun `a build waiting behind another is ended by stop without ever creating`() = within {
        val r = rig(listOf(1L, 2L), open = setOf(2L))
        r.launch()
        r.entered.getValue(1L).await()
        r.queue.advance()
        r.launch() // B, waiting behind A
        val stop = async(Dispatchers.IO) { r.worker.stop() }
        delay(300)
        r.gates.getValue(1L).complete(Unit)
        stop.await()
        assertFalse("B never began a create", r.entered.getValue(2L).isCompleted)
        assertEquals(emptyList<HereticalPipelineEvent>(), r.events.toList())
        assertNotNull(r.build())
        assertTrue(r.build()!!.isCompleted)
    }


    /**
     * TA1 (c, control): a LIVE build that finds the queue empty emits SessionEmpty once (the Empty Vigil path is unchanged).
     */
    @Test
    fun `control a live build on an empty queue emits SessionEmpty`() = within {
        val r = rig(listOf(1L))
        r.queue.nullUri = true
        r.launch()
        r.awaitBuildEnd()
        assertEquals(listOf<HereticalPipelineEvent>(HereticalPipelineEvent.SessionEmpty), r.events.toList())
    }

    /**
     * TA1 (c): a build CANCELLED by the time it finds the queue empty emits NO SessionEmpty (it would reset the successor's controller to Idle). The cancel is landed
     * deterministically from inside the build: the queue's URI read (the first thing `startTrack` does) cancels the worker's own build job, under the worker's build lock
     * (so the read cannot race the launcher assigning the job), then reports no track.
     */
    @Test
    fun `a cancelled build on an empty queue emits no SessionEmpty`() = within {
        val r = rig(listOf(1L))
        r.queue.nullUri = true
        val lockField = HereticalQueueWorker::class.java.getDeclaredField("buildLock").also { it.isAccessible = true }
        val reads = java.util.concurrent.atomic.AtomicInteger(0)
        r.queue.onUriRead = {
            reads.incrementAndGet()
            synchronized(lockField.get(r.worker)) { r.build()?.cancel() }
        }
        r.launch()
        r.awaitBuildEnd()
        assertEquals("the build did read the queue (the probe reached the check)", 1, reads.get())
        assertTrue("the build ended cancelled", r.build()!!.isCancelled)
        assertEquals("a cancelled build emits nothing", emptyList<HereticalPipelineEvent>(), r.events.toList())
    }

    // ------------------------------------------------------------------------------------------------------------------------------ the in-place release

    /**
     * The worker's private `releaseSuperseded`, invoked by reflection (DISCLOSED). A live `Success*` cannot be produced on the JVM: the factory and the sessions are final
     * and `create` reaches a native decoder (a hard `object` call), with no mocking library. The `CreateResult` is therefore built directly around a REAL session and handed
     * to the private function the hand-off calls for a build cancelled after its create returned. The worker's lifecycle manager and controller are the REAL ones: what they
     * did NOT do is observed (the controller never left Idle and no event was emitted). A Sanctum row is not observable here (no database in the rig), disclosed; the
     * source pin below proves the hand-off reaches `releaseSuperseded` and never a `launch*Session` for a cancelled build.
     */
    private fun release(r: Rig, result: HereticalSessionFactory.CreateResult) {
        HereticalQueueWorker::class.java.getDeclaredMethod("releaseSuperseded", HereticalSessionFactory.CreateResult::class.java)
            .also { it.isAccessible = true }.invoke(r.worker, result)
    }

    private fun diag(dsd: Boolean) = HereticalDiagnosticsSnapshot(
        codec = null, sampleRateHz = if (dsd) 352_800 else 48_000, bitsPerSample = if (dsd) 1 else 16, isCodecWitnessed = false, deviceProductName = "FakeDevice", profile = null,
        isDsdSource = dsd, dsdRateLabel = if (dsd) "DSD64" else null, dsdFrequencyHz = if (dsd) 2_822_400L else 0L,
        sourceFormatLabel = if (dsd) "DSD64" else "FLAC", sourceBitsPerSample = if (dsd) 1 else 16,
    )

    /** TA1 (b, AudioTrack): a superseded `Success` is released in place: sink never started, source closed, outcome CANCELLED, no controller change, no event. */
    @Test
    fun `releaseSuperseded of an AudioTrack session releases it without launching`() = within {
        val r = rig(listOf(1L))
        val routed = CopyOnWriteArrayList<Any>()
        val source = PcmFixtureSource()
        val sink = HereticalAudioTrackSink(
            format = HereticalAudioFormat(48_000, android.media.AudioFormat.ENCODING_PCM_16BIT, 4096), preferredDevice = null,
            onRoutingChanged = { route, _ -> routed += route },
        )
        val session = HereticalStreamingSession(sink = sink, source = source, targetFrames = 48_000L, sampleRateHz = 48_000, wakeLock = null, diagnosticSnapshot = diag(false), dispatchEvent = { })
        release(r, HereticalSessionFactory.CreateResult.Success(session))
        assertTrue("the sink was never started", routed.isEmpty())
        assertEquals("the source was closed once", 1, source.closeCount.get())
        assertEquals(com.voxmachinaaudio.player.heretical.session.SessionOutcome.CANCELLED, session.terminalOutcome())
        assertEquals("the controller never left Idle (no Playing, no Stopped flash)", HereticalControllerState.Idle, r.controller.state.value)
        assertEquals("nothing was emitted", emptyList<HereticalPipelineEvent>(), r.events.toList())
        assertTrue("no session was installed (onSessionInstalled never fired)", r.installed.isEmpty())
    }

    /** TA1 (b, DSD): a superseded `SuccessDsd` is released in place: sink never opened or started, closed; source closed; CANCELLED; no controller change, no event. */
    @Test
    fun `releaseSuperseded of a DSD session releases it without launching`() = within {
        val r = rig(listOf(1L))
        val sink = RecordingDsdSink()
        val reader = CountingDsdReader(totalBytesPerChannel = 0)
        val session = HereticalDsdStreamingSession(
            sink = sink, source = com.voxmachinaaudio.player.heretical.dsd.HereticalNativeDsdSource(reader, com.voxmachinaaudio.player.heretical.dsd.DsdBitOrder.MSB_FIRST),
            targetFrames = Long.MAX_VALUE / 2, sampleRateHz = 352_800, bitClockHz = 2_822_400, wakeLock = null, diagnosticSnapshot = diag(true), dispatchEvent = { },
        )
        release(r, HereticalSessionFactory.CreateResult.SuccessDsd(session))
        assertFalse(sink.openCalled)
        assertFalse(sink.startCalled)
        assertTrue("the sink was released", sink.closeCalled)
        assertEquals("the source was closed once", 1, reader.closeCount.get())
        assertEquals(com.voxmachinaaudio.player.heretical.session.SessionOutcome.CANCELLED, session.terminalOutcome())
        assertEquals(HereticalControllerState.Idle, r.controller.state.value)
        assertEquals(emptyList<HereticalPipelineEvent>(), r.events.toList())
        assertTrue("no session was installed (onSessionInstalled never fired)", r.installed.isEmpty())
    }

    /** TA1 (b, Rejected): a superseded rejection owns nothing and emits nothing; the controller stays Idle. */
    @Test
    fun `releaseSuperseded of a rejection does nothing`() = within {
        val r = rig(listOf(1L))
        release(r, HereticalSessionFactory.CreateResult.Rejected(HereticalSessionFactory.RejectionReason.NO_AUDIO_SOURCE))
        assertEquals(HereticalControllerState.Idle, r.controller.state.value)
        assertEquals(emptyList<HereticalPipelineEvent>(), r.events.toList())
        assertTrue("no session was installed (onSessionInstalled never fired)", r.installed.isEmpty())
    }

    // ------------------------------------------------------------------------------------------------------------------------------ pins

    private fun readFile(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (file in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) if (file.exists()) return file.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    private fun code(text: String): List<String> = text.lines().filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }

    /**
     * TA1 (pin, item 3): no production call site starts a track except through the one build owner. Every code line under `heretical/` that calls `startTrack(` is the
     * definition or sits inside `launchBuild`; the pipeline's `play` calls `launchStartTrack` and never launches `startTrack` itself; and the superseded hand-off (release in place, never a launch)
     * (release in place before any launch, a cancelled build silent) and `stop()`'s order (end the build, then the session) are present.
     */
    @Test
    fun `pin no production path launches startTrack except through launchBuild`() {
        val root = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile.let { d ->
            generateSequence(d) { it.parentFile }.map { java.io.File(it, "app/src/main/java/com/voxmachinaaudio/player/heretical") }.firstOrNull { it.isDirectory }
                ?: generateSequence(d) { it.parentFile }.map { java.io.File(it, "src/main/java/com/voxmachinaaudio/player/heretical") }.first { it.isDirectory }
        }
        val callSites = root.walkTopDown().filter { it.extension == "kt" }.flatMap { f ->
            code(f.readText().replace("\r\n", "\n")).filter { Regex("""\bstartTrack\(""").containsMatchIn(it) }.map { f.name to it.trim() }
        }.toList()
        val definition = callSites.filter { it.second.contains("fun startTrack(") }
        val calls = callSites - definition.toSet()
        assertEquals("exactly one definition", 1, definition.size)
        assertEquals("exactly two call sites: launchStartTrack and previous, both inside launchBuild: $calls", 2, calls.size)
        assertTrue("both are in the worker: $calls", calls.all { it.first == "HereticalQueueWorker.kt" })

        val worker = readFile("src/main/java/com/voxmachinaaudio/player/heretical/HereticalQueueWorker.kt").replace("\r\n", "\n")
        val body = code(worker).joinToString("\n")
        assertEquals("launchStartTrack and previous each call startTrack inside launchBuild", 2, Regex("""launchBuild\s*\{\s*startTrack\(""").findAll(body).count())
        assertTrue("no scope.launch anywhere that is not launchBuild's own", Regex("""scope\.launch""").findAll(body).count() == 1)
        assertEquals("a build is launched ATOMIC", 1, Regex("""CoroutineStart\.ATOMIC""").findAll(body).count())
        // the superseded hand-off (pass 2): the build's own Job is captured BEFORE the non-cancellable block, and the FIRST statement inside it releases in place and returns
        assertTrue("startTrack is private (no caller can bypass the one owner)", Regex("""private suspend fun startTrack\(""").containsMatchIn(body))
        assertTrue("launchStartTrack is internal", Regex("""internal fun launchStartTrack\(""").containsMatchIn(body))
        assertTrue(
            "the build's Job is captured before the non-cancellable hand-off, whose first statement is the superseded release",
            Regex("""val buildJob = currentCoroutineContext\(\)\[Job\]!!\s*\n\s*withContext\(NonCancellable\) \{\s*\n\s*if \(!buildJob\.isActive\) \{\s*\n\s*releaseSuperseded\(result\)\s*\n\s*return@withContext""").containsMatchIn(body),
        )
        assertEquals("the superseded release is called exactly once, from the hand-off", 1, Regex("""\breleaseSuperseded\(result\)""").findAll(body).count())
        val handOff = body.substring(body.indexOf("if (!buildJob.isActive)"))
        val guardEnd = handOff.indexOf("releaseSuperseded(result)")
        for (launch in listOf("lifecycleManager.launchAAudioSession(", "lifecycleManager.launchDsdSession(", "lifecycleManager.launchSession(")) {
            assertEquals("$launch is called once", 1, Regex(Regex.escape(launch)).findAll(handOff).count())
            assertTrue("$launch comes after the superseded guard", handOff.indexOf(launch) > guardEnd)
        }
        // releaseSuperseded never reaches the lifecycle manager or a launch*Session, and releases each kind in place
        val releaseBody = body.substring(body.indexOf("private fun releaseSuperseded("), body.indexOf("private fun advanceOrStop("))
        assertFalse("releaseSuperseded never touches the lifecycle manager or a launch", Regex("""lifecycleManager|launch\w*Session|onEvent""").containsMatchIn(releaseBody))
        assertTrue("Rejected releases nothing", releaseBody.contains("is CreateResult.Rejected -> Unit"))
        assertTrue("AAudio is close()d", releaseBody.contains("is CreateResult.SuccessAAudio -> result.session.close()"))
        assertTrue("DSD is stopped then started in place", releaseBody.contains("is CreateResult.SuccessDsd -> result.session.run { stop(); start() }"))
        assertTrue("AudioTrack is stopped then started in place", releaseBody.contains("is CreateResult.Success -> result.session.run { stop(); start() }"))
        // a cancelled build emits no SessionEmpty
        assertTrue(
            "a cancelled build is silent before SessionEmpty",
            Regex("""if \(!currentCoroutineContext\(\)\.isActive\) return\s*\n\s*Log\.i\(TAG, "startTrack: no current track[^\n]*\n\s*onEvent\(HereticalPipelineEvent\.SessionEmpty\)""").containsMatchIn(body),
        )
        // the session side: a stopped-before-start session runs only its finally (inside its try, before the priority raise and before the sink opens)
        for (name in listOf("HereticalStreamingSession.kt", "HereticalDsdStreamingSession.kt")) {
            val src = code(readFile("src/main/java/com/voxmachinaaudio/player/heretical/session/$name").replace("\r\n", "\n")).joinToString("\n")
            val start = src.indexOf("fun start() {")
            val tryAt = src.indexOf("try {", start)
            val guard = src.indexOf("if (stopRequested) return", start)
            assertTrue("$name: the stopRequested guard exists in start()", guard > 0)
            assertTrue("$name: the guard is inside the try (so the finally release runs)", guard > tryAt)
            assertTrue("$name: the guard precedes the thread-priority raise", guard < src.indexOf("Process.setThreadPriority", start))
            assertTrue("$name: the guard precedes sink.open()", guard < src.indexOf("sink.open()", start))
        }
        assertTrue("stop() ends the build before it tears the session down", Regex("""endBuild\(\)[^\n]*\n\s*lifecycleManager\.stop\(\)""").containsMatchIn(body))

        val pipeline = code(readFile("src/main/java/com/voxmachinaaudio/player/heretical/HereticalPipeline.kt").replace("\r\n", "\n")).joinToString("\n")
        assertTrue("play launches through the worker's one owner", pipeline.contains("queueWorker.launchStartTrack("))
        assertFalse("play no longer launches startTrack itself", Regex("""launch\s*\([^)]*\)\s*\{\s*queueWorker\.startTrack""").containsMatchIn(pipeline))
        assertFalse(pipeline.contains("queueWorker.startTrack("))
    }
}
