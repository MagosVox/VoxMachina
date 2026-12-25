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

package com.voxmachinaaudio.player.heretical.session

import android.media.AudioDeviceInfo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.HereticalGainResolver
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.tempered.StageStress
import com.voxmachinaaudio.player.engine.tempered.TemperedStageTestBase
import com.voxmachinaaudio.player.heretical.HereticalController
import com.voxmachinaaudio.player.heretical.HereticalLifecycleManager
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import com.voxmachinaaudio.player.heretical.HereticalQueueWorker
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Rite of the Basshead's Benediction G4, the audit cures that live in the heretical factory and its worker (cure items B1, B5, B7), through the real factory under Robolectric.
 *
 * ## What is and is not reachable on the plain JVM
 * `HereticalSessionFactory.create` reaches the decoder only through `HereticalDecodeResolver.open`, a hard `object` call into native libFLAC / FFmpeg or MediaCodec (no seam,
 * and neither runs on the JVM), so `create` is driven up to the rejection that precedes it (a null track URI). The cures that act AFTER the decoder (the Penitent readout gates) are proven by (a) calling the factory's own private pieces by reflection on the real
 * instance (`temperedDryReasonOf`), (b) composing the real parts the factory composes for the result they decide
 * (the chain builder, the credit rule), and (c) source pins on the lines that join them, as the sibling `HereticalTemperedFactoryTest` does.
 *
 * TA1: see each test.
 * TA2: a listener who skips tracks quickly never has one track's stage, credit or tags on another's audio; a skip-previous never builds its session on the main thread.
 * TA3: cure items B1, B5, B7; G4-I1..I6 unchanged.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalG4CureFactoryTest : TemperedStageTestBase() {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    // ------------------------------------------------------------------------------------------------------------------------------ fixtures

    private class Live(
        @Volatile var uri: String? = null,
        @Volatile var songId: Long? = null,
        @Volatile var notch: Int = 0,
    ) {
        val identityReads = java.util.concurrent.atomic.AtomicInteger()
        val notchThreads = CopyOnWriteArrayList<String>()
        val reads = CopyOnWriteArrayList<Long>()
        val rgCalls = CopyOnWriteArrayList<Pair<Float, HereticalMeasuredLoudness?>>()
    }

    private fun makePreferences(scope: CoroutineScope): BtRoutePreferences {
        val file = tmp.newFile("g4cure_prefs_${UUID.randomUUID()}.preferences_pb")
        val store = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = scope,
            produceFile = { file.absolutePath.toPath() },
        )
        return BtRoutePreferences(store)
    }

    private fun factory(live: Live, scope: CoroutineScope = CoroutineScope(dispatcher), rejections: MutableList<String> = mutableListOf()): HereticalSessionFactory {
        val ctx = RuntimeEnvironment.getApplication()
        val audioManager = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        shadowOf(audioManager).setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()))
        return HereticalSessionFactory(
            appContext = ctx,
            btRouteRepository = BtRouteRepository(ctx, scope),
            btRoutePreferences = makePreferences(scope),
            getDisplayName = { "G4 cure track" },
            readRequestIdentity = { live.identityReads.incrementAndGet(); RequestIdentity(songId = live.songId, uri = live.uri, mime = null, dsdWitness = HereticalDsdWitness.Absent) },
            getEqConfiguration = { null },
            getConvolverConfiguration = { null },
            getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            computeRg = { tg, tp, ag, ap, op, credit, measured ->
                live.rgCalls += credit to measured
                HereticalGainResolver.resolve(NormalizationSource.LOUDNESS, tg, tp, ag, ap, op, true, ReplayGainMode.TRACK, measured?.lufs, measured?.truePeakDbtp, credit)
            },
            abandonRoomRestore = {},
            dispatchEvent = { event -> if (event is HereticalPipelineEvent.SessionRejected) rejections += event.reason },
            getTemperedNotch = { live.notchThreads += Thread.currentThread().name; live.notch },
            readTemperedSnapshot = { songId, _, _ -> live.reads += songId; delay(80); null }, // pending in virtual time, so a test can move the queue under it
        )
    }

    private fun method(f: Any, name: String, vararg types: Class<*>) = f.javaClass.getDeclaredMethod(name, *types).also { it.isAccessible = true }


    private fun readFile(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (file in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) if (file.exists()) return file.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    private fun readCode(rel: String): String = readFile(rel).lineSequence()
        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")

    private val factorySrc get() = readCode("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt")

    private class ArraySource(private val data: FloatArray, override val sampleRateHz: Int, override val channelCount: Int = 2) : com.voxmachinaaudio.player.heretical.source.PcmFloatSource {
        private var at = 0
        override val sourceBitDepth: Int = 24
        override val isExhausted: Boolean get() = at >= data.size
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, (data.size - at) / channelCount)
            System.arraycopy(data, at, target, 0, n * channelCount)
            at += n * channelCount
            return n
        }
        override fun close() {}
    }

    // ------------------------------------------------------------------------------------------------------------------------------ B1

    /**
     * TA1 (B1, behavioural): the request's identity is taken ONCE at the top of `create` (ONE call of the injected `readRequestIdentity` for the whole call, whatever the queue does
     *   while the row read is pending), and the row read is asked for the REQUEST's songId even though the queue has moved on (A's `create` resumes after the queue moved to C).
     *   The guard that once refused a stage to a request the queue had left is retired (the Regent: "Retire, record residue"); the one read is the invariant that remains.
     */
    @Test
    fun `B1 the request's identity is taken once, and the row read is for the request, not the queue that moved on`() = runTest(dispatcher) {
        val live = Live(uri = null, songId = 11L, notch = 5)
        val f = factory(live)
        live.identityReads.set(0)
        val result = async {
            // A's create; the queue moves to C while A's row read is (virtually) pending
            f.create(targetFrames = 1_000L, routeSelection = HereticalRouteSelection.BuiltInSpeaker, seekFramePosition = 0L, policy = FidelityPolicy.HERETICAL)
        }
        runCurrent()
        live.songId = 33L // the skip to C, after A's identity was taken
        advanceUntilIdle()
        assertTrue(result.await() is HereticalSessionFactory.CreateResult.Rejected)
        assertEquals("the row read was for A, the request, not C", listOf(11L), live.reads)
        assertEquals("the identity was read exactly once by the whole call", 1, live.identityReads.get())
    }

    /**
     * TA1 (B1, behavioural + pin): the measured fallback travels with the songId of the track it was read for. The stamp holds the measured loudness WITH its songId, the refresh path
     *   hands the service exactly that (never the live queue's), and the service keys the fallback by it (`snapshotMeasured?.songId ?: hereticalQueueSourceRef.currentTrackSongId`,
     *   the cache's currency and the refresh both following it). The stamp itself holds no songId (retired: the measured loudness is the one carrier).
     */
    @Test
    fun `B1 the measured fallback is keyed by the songId it was read for, and the service follows it`() = runTest(dispatcher) {
        val live = Live()
        val f = factory(live)
        val measured = HereticalMeasuredLoudness(lufs = -20.0, truePeakDbtp = -6.0, songId = 41L)
        val field = f.javaClass.getDeclaredField("rgStamp").also { it.isAccessible = true }
        field.set(f, HereticalRgStamp(-4f, 0.9f, Float.NaN, Float.NaN, false, creditDb = 3f, measured = measured))
        live.songId = 99L // the live queue has moved to another track; the stamp has not
        f.computeRgFromCache()
        val (credit, passed) = live.rgCalls.last()
        assertEquals(3f, credit, 0f)
        assertEquals("the measured fallback keeps the songId of the track it was read for", 41L, passed!!.songId)
        assertNotEquals("and never the live queue's", live.songId, passed.songId)

        val svc = readCode("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")
        val body = svc.substringAfter("private fun computeHereticalGain(").substringBefore("\n    private suspend fun readHereticalTemperedSnapshot(")
        assertTrue(body.contains("val songId = if (snapshotMeasured != null) snapshotMeasured.songId else hereticalQueueSourceRef.currentTrackSongId"))
        assertTrue("the refresh follows the session's own track", body.contains("refreshHereticalLoudnessSelectionIfStale(songId)"))
        assertTrue("the cache's currency is the session's own track", body.contains("val cacheIsCurrent = songId != null && cachedHereticalLoudnessSongId == songId"))
        assertTrue("the live pointer is read in exactly one place, as the fallback", Regex("""hereticalQueueSourceRef\.currentTrackSongId""").findAll(body).count() == 1)
        val reader = svc.substringAfter("private suspend fun readHereticalTemperedSnapshot(")
        assertTrue("the service's reader stamps the measured loudness with the songId it read for", reader.contains("HereticalMeasuredLoudness(it.integratedLufs, it.truePeakDbtp, songId)"))
    }

    // ------------------------------------------------------------------------------------------------------------------------------ B5

    private class FakeQueue(var uri: String?) : HereticalQueueSource {
        override val currentTrackUri: String? get() = uri
        override val currentTrackTitle: String? = "T"
        override val currentTrackArtist: String? = "A"
        override val currentTrackAlbumArtUri: String? = null
        override val currentTrackDurationMs: Long = 60_000L
        var previousCalls = 0
        override fun advance() {}
        override fun previous() { previousCalls++ }
    }

    /**
     * TA1 (B5): `HereticalQueueWorker.previous()` runs the factory's `create` on a `Dispatchers.IO` thread, though the caller is another thread (the service's Main scope in
     *   production; this test's own thread here). The thread `create` ran on is RECORDED by the factory's `getTemperedNotch` lambda, the first thing `create` reads after its
     *   credit clear, never inferred from the source. The control: `launchStartTrack` (the one build owner `play` and the natural advance use; `startTrack` itself is now
     *   private) runs `create` on an IO thread too, so the two paths agree; and the queue did retreat once.
     */
    @Test
    fun `B5 previous reaches create on an IO thread`() {
        val live = Live(uri = null, songId = null, notch = 0)
        val rejections = mutableListOf<String>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val f = factory(live, scope, rejections)
        val queue = FakeQueue("content://prev")
        val controller = HereticalController()
        val worker = HereticalQueueWorker(
            scope = scope,
            queueSource = queue,
            sessionFactory = f,
            lifecycleManager = HereticalLifecycleManager(scope = scope, controller = controller, mediaSyncProjection = HereticalMediaSyncProjection(queue)),
            btRoutePreferencesFlow = kotlinx.coroutines.flow.emptyFlow(),
        )
        val events = CopyOnWriteArrayList<HereticalPipelineEvent>()
        // the coroutine debug agent appends " @coroutine#N" to a thread's name while a coroutine runs on it
        fun base(name: String) = name.substringBefore(" @coroutine")
        val caller = base(Thread.currentThread().name)
        // control: the build owner (launchStartTrack) runs create on an IO thread, not the caller's; the test awaits the worker's build job
        worker.launchStartTrack(HereticalRouteSelection.BuiltInSpeaker, 48_000, 0L) { events += it }
        val buildField = HereticalQueueWorker::class.java.getDeclaredField("build").also { it.isAccessible = true }
        runBlocking { withTimeout(10_000) { (buildField.get(worker) as kotlinx.coroutines.Job).join() } }
        assertEquals("control: the owner's build ran create once", 1, live.notchThreads.size)
        assertTrue("control: on an IO worker thread, not the caller's", base(live.notchThreads.single()).startsWith("DefaultDispatcher-worker") && base(live.notchThreads.single()) != caller)
        live.notchThreads.clear()
        runBlocking { worker.previous(HereticalRouteSelection.BuiltInSpeaker) { events += it } }
        assertEquals("the queue retreated once", 1, queue.previousCalls)
        assertEquals("create ran once for the skip", 1, live.notchThreads.size)
        val ran = base(live.notchThreads.single())
        assertNotEquals("not the caller's thread", caller, ran)
        assertTrue("a Dispatchers.IO (DefaultDispatcher) worker thread: $ran", ran.startsWith("DefaultDispatcher-worker"))
        assertTrue("the skip's create was rejected the ordinary way (no audio source), so the call returned", events.any { it is HereticalPipelineEvent.SessionRejected })
    }

    // ------------------------------------------------------------------------------------------------------------------------------ B7

    /**
     * TA1 (B7): the Penitent early-build path reads `temperedReachesTarget` through the same gate its siblings use (`takeIf { dsp.temperedActive }`): a failed Penitent
     *   build is not live, so it reports no unreached target. Modelled on the factory's own expression with a level that does NOT reach its target, over a live and an inactive
     *   state, and pinned to the Penitent commit's snapshot (the same four-field gate on lift, net level, returned level and reaches-target).
     */
    @Test
    fun `B7 the Penitent early-build path gates reaches-target on the live stage, as its siblings do`() {
        val short = HereticalTemperedLevel(HereticalTemperedResolution(0.3, 0.9, 2.0, 0.1, 80.0, upperGain = 0.0), creditDb = 0f, netLevelDb = -2.0, liftDb = 3.0, reachesTarget = false, upperLiftDb = 0.0)
        fun reaches(level: HereticalTemperedLevel?, active: Boolean) = level?.takeIf { active }?.reachesTarget ?: true
        assertFalse("a live stage that fell short says so", reaches(short, active = true))
        assertTrue("an inactive (failed-build) stage reports no shortfall", reaches(short, active = false))
        assertTrue("no level", reaches(null, active = true))

        val src = factorySrc
        val gated = "sourceResult.temperedLevel?.takeIf { dsp.temperedActive }?.reachesTarget ?: true"
        assertEquals("the Penitent commit gates reaches-target on the live stage", 1, Regex(Regex.escape("temperedReachesTarget = $gated")).findAll(src).count())
        for (field in listOf("liftDb", "netLevelDb")) {
            assertTrue("its siblings are gated alike: $field", src.contains("sourceResult.temperedLevel?.takeIf { dsp.temperedActive }?.$field"))
        }
    }
}
