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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.ScannerResult
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteSource
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.coordinator.CoordinatorEvent
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import com.voxmachinaaudio.player.engine.session.SessionPayload
import com.voxmachinaaudio.player.engine.session.WideDispatcherShell
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Rite of the Resumed Print, item B (I4, I5): the dispatcher names the song of the StartTrack request that passed the
 * generation check, through the bridge's sidecar, when the launch has no orchestrator.
 *
 * Harness: the [WideChainProductionPathRigTest] chain. The REAL `QueueEventBridge.executeQueueStartTrack` runs a DSD StartTrack
 * whose payload is a `StreamPayload` (DoP over an empty stream): the bridge skips the orchestrator probe and sets no
 * orchestrator, exactly the arm a cold-built native/DoP payload takes once the cold start has built it (the cold build's
 * `command.copy(payload = ...)` joins this arm before the classify; the DSF header parse and byte-source open upstream of it are
 * not run here, declared). The bridge classifies the track (real `RegimeClassifier`), passes the generation check and writes the
 * sidecar at the production site; then the REAL `SessionCreationDispatcher.executeCreateSession` ([WideDispatcherShell], no
 * orchestrator) reads it through its `activeStartTrackSongId` supplier, wired to the bridge field exactly as `PlaybackEngine`
 * wires it (`activeStartTrackSongId = { queueEventBridge.activeStartTrackSongId }`, pinned in `TemperedWiringTest`), decides the
 * demotion in the real `maybeOverrideDsdSpecForDsp`, and opens the spec. DECLARED fakes (TA3): the Unsafe bridge and dispatcher
 * shells and their seam lambdas; the DAC (descriptor profiles); the tempered row-in-hand seams, keyed on the song id (a measured
 * row is in hand for [measured] only; every other id, 0 and the queue's own id 1 included, has none).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ResumedPrintSongIdBridgeTest {

    private val measured = 4_242L
    private val dsd64Info = DsdStreamInfo(
        sampleRateHz = 2_822_400L, channelCount = 2, sampleCountPerChannel = 2_822_400L * 300, dsdRate = DsdRate.DSD64,
        durationMs = 300_000, blockSizePerChannel = 4096, dataOffset = 92, dataSize = 2_822_400L * 300 / 8 * 2,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL, bitOrder = DsdBitOrder.LSB_FIRST,
    )
    private val pcmAlt: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(48_000, 96_000, 192_000))
    private val dopAlt: DescriptorProfile = TestProfiles.alt2S24().copy(sampleRates = setOf(176_400))
    private val dopCaps = DsdCapabilityScanner.DacDsdProfile(dopCapableRates = setOf(DsdRate.DSD64), dopProfiles = mapOf(DsdRate.DSD64 to dopAlt))
    private val scope = CoroutineScope(SupervisorJob())
    private var shell: WideDispatcherShell? = null
    /** The song ids the dispatcher asked the tempered seams about. */
    private val asked = CopyOnWriteArrayList<Long>()
    /** Every orchestrator the bridge itself set during a StartTrack (a DSD StreamPayload must set none: [NONE]). */
    private val orchestratorsSet = CopyOnWriteArrayList<Any>()

    @After fun tearDown() { shell?.scope?.cancel(); scope.cancel() }

    private fun field(target: Any, owner: Class<*>, name: String) = owner.getDeclaredField(name).also { it.isAccessible = true }

    /** A Source Matching shell on the DoP-capable DAC, with the tempered seams keyed on the song id. */
    private fun dsdShell(sourceMeta: SourceMetadata? = null): WideDispatcherShell {
        val profiles = listOf(pcmAlt, dopAlt)
        val baseline = (RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.SOURCE_MATCHING,
            sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
        ) as RegimeSelection.Selected).streamSpec
        val s = WideDispatcherShell(
            profiles = profiles,
            scanner = ScannerResult(profiles = profiles, logLines = emptyList(), clockRangeQuerySucceeded = false),
            baselineSpec = baseline, live = WideOutputTarget.AUTO, policy = FidelityPolicy.SOURCE_MATCHING,
            dsdInfo = dsd64Info, dsdProfile = dopCaps, dvEnabled = false, sourceMeta = sourceMeta,
        ).also { shell = it }
        seam(s, "temperedLaunchNeedsRead", { id: Long, _: FidelityPolicy -> asked.add(id); false })
        seam(s, "temperedResolvableHeld", { id: Long, _: FidelityPolicy, _: Int -> asked.add(id); id == measured })
        return s
    }

    private fun seam(s: WideDispatcherShell, name: String, value: Any?) =
        field(s.dispatcher, SessionCreationDispatcher::class.java, name).set(s.dispatcher, value)

    /** The bridge over [s]'s engine cells, with the post-generation-check seams the StartTrack reaches before StartRequested. */
    private fun bridgeOver(s: WideDispatcherShell, startRequested: CountDownLatch): QueueEventBridge {
        val bridge = WideBridgeRig.bridgeOver(s, scope, WideOutputTarget.AUTO, appContext = RuntimeEnvironment.getApplication())
        fun set(name: String, value: Any?) = field(bridge, QueueEventBridge::class.java, name).set(bridge, value)
        var orch: OneFilePlaybackOrchestrator? = null
        set("getOrchestrator", { orch })
        set("setOrchestrator", { o: OneFilePlaybackOrchestrator? -> orch = o; orchestratorsSet.add(o ?: NONE) })
        set("setFileMode", { _: Boolean -> })
        set("queueSessionGeneration", java.util.concurrent.atomic.AtomicLong(0L))
        set("setSessionDescription", { _: String? -> })
        set("setActiveScrobbleMetadata", { _: com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata? -> })
        set("setPendingDvSnapshot", { _: Boolean? -> })
        set("publishWorkflowSnapshot", { })
        set("dispatchCoordinatorEvent", { e: CoordinatorEvent -> if (e is CoordinatorEvent.StartRequested) startRequested.countDown() })
        return bridge
    }

    private fun dopPayload() =
        SessionPayload.DopPayload(DsdByteSource(java.io.ByteArrayInputStream(ByteArray(0)), dsd64Info), dsd64Info, DsdRate.DSD64)

    private fun startTrack(bridge: QueueEventBridge, id: Long, generation: Long? = null) {
        val coordinator = field(bridge, QueueEventBridge::class.java, "queueCoordinator").get(bridge) as PlaybackQueueCoordinator
        val command = QueueCommand.StartTrack(
            request = OneFilePlaybackRequest(id = id, uriString = "file:///a.dsf", displayName = "A"),
            payload = dopPayload(), generation = generation ?: coordinator.currentGeneration.get(),
        )
        QueueEventBridge::class.java.getDeclaredMethod("executeQueueStartTrack", QueueCommand.StartTrack::class.java)
            .also { it.isAccessible = true }.invoke(bridge, command)
    }

    /** Runs the StartTrack for [id] through the bridge, then the dispatcher's launch reading the bridge's sidecar; the opened spec. */
    private fun launch(id: Long): com.voxmachinaaudio.player.audio.StreamSpec {
        val s = dsdShell()
        val started = CountDownLatch(1)
        val bridge = bridgeOver(s, started)
        startTrack(bridge, id)
        assertTrue("the StartTrack passed the generation check and requested its session", started.await(20, TimeUnit.SECONDS))
        assertEquals("the bridge stamped the request's song id", id, bridge.activeStartTrackSongId)
        assertEquals("the bridge classified the track DoP", PayloadFormat.DOP_24, s.overrideSpec?.payloadFormat)
        assertEquals("the bridge itself set NO orchestrator for the DSD StreamPayload", listOf<Any?>(NONE), orchestratorsSet.toList())
        orchestratorsSet.clear()
        seam(s, "activeStartTrackSongId", { bridge.activeStartTrackSongId })
        assertTrue("the launch reached its stopping seam", s.createSession())
        return s.opened.single()
    }

    /**
     * TA1 (what tested): a DSD StartTrack for song 4242 with no orchestrator runs through the real bridge (classify DoP, generation
     *   check, the sidecar write), then the real dispatcher launch with no orchestrator: every tempered seam is asked about 4242
     *   (never 0), the measured row in hand for it makes `maybeOverrideDsdSpecForDsp` demote, and the opened spec is PCM, not DoP.
     *   Control: the same chain for song 77 (no row in hand) opens DoP, the stage asked about 77.
     * TA2 (user-observable): under Source Matching with BassPrint on, a measured DSD track is converted to PCM with BassPrint sounding
     *   (and its readout shows its true line), where before it always stayed native and read as not yet measured; an unmeasured DSD
     *   track still plays native.
     * TA3 (semantics): `campaign_rite_of_the_resumed_print.md` §3 B.1-B.3 and invariant I4 (the request whose StartTrack passed the
     *   generation check, never a pointer read: 4242 is not the queue's own id 1); Benediction LB3 ("Demote to PCM, shown").
     *   DECLARED fakes: class KDoc.
     */
    @Test
    fun `a measured DSD track started with no orchestrator is named by its StartTrack and demotes to PCM`() {
        val opened = launch(measured)
        assertTrue("the tempered seams were asked about the StartTrack's song: $asked", asked.isNotEmpty() && asked.all { it == measured })
        assertTrue("the measured track was demoted to PCM: $opened",
            opened.payloadFormat != PayloadFormat.DOP_24 && opened.payloadFormat != PayloadFormat.DSD_RAW)

        asked.clear()
        shell?.scope?.cancel()
        val unmeasured = launch(77L)
        assertTrue("asked about 77: $asked", asked.isNotEmpty() && asked.all { it == 77L })
        assertEquals("an unmeasured DSD track stays on its DSD transport", PayloadFormat.DOP_24, unmeasured.payloadFormat)
    }

    /**
     * TA1 (what tested): a StartTrack that is STALE at the generation check (generation 99) discards before the sidecar: the song id
     *   the bridge holds (4242, from the accepted StartTrack before it) is unchanged.
     * TA2 (user-observable): a skip or seek that supersedes a starting track never makes the playing track's BassPrint decision read
     *   the superseded track's measurement.
     * TA3 (semantics): campaign §3 B.1 (the same terms as `activeStartTrackLibraryResolution`: after the generation check) and I4.
     */
    @Test
    fun `a stale StartTrack leaves the stamped song id untouched`() {
        val s = dsdShell()
        val started = CountDownLatch(1)
        val bridge = bridgeOver(s, started)
        startTrack(bridge, measured)
        assertTrue(started.await(20, TimeUnit.SECONDS))
        val classifiedAgain = CountDownLatch(1)
        field(bridge, QueueEventBridge::class.java, "setSessionOverrideSpec")
            .set(bridge, { o: com.voxmachinaaudio.player.audio.StreamSpec? -> s.overrideSpec = o; classifiedAgain.countDown() })
        startTrack(bridge, 77L, generation = 99L)
        assertTrue("the stale StartTrack ran to its classify", classifiedAgain.await(20, TimeUnit.SECONDS))
        val job = field(bridge, QueueEventBridge::class.java, "queueStartTrackJob").get(bridge) as kotlinx.coroutines.Job
        kotlinx.coroutines.runBlocking { job.join() }
        assertEquals("the stale request did not overwrite the song id", measured, bridge.activeStartTrackSongId)
    }

    /**
     * TA1 (what tested): the real dispatcher launch WITH an orchestrator: holding request 77, every tempered seam is asked about 77
     *   although the bridge's sidecar holds 4242; holding no request, they are asked about 0 (the sidecar is never read when an
     *   orchestrator exists).
     * TA2 (user-observable): PCM tracks and Wide's DSD launches (which keep an orchestrator) are decided exactly as before: nothing a
     *   listener hears on them changes.
     * TA3 (semantics): campaign §3 B.2 and invariant I5 (with an orchestrator present every site reads what it reads today).
     *   DECLARED fakes: class KDoc; the orchestrator is the [ModulatedBuilderHarness] one with its request set by reflection.
     */
    @Test
    fun `with an orchestrator the launch reads the orchestrator's request id, never the sidecar`() {
        val meta = SourceMetadata(
            codec = "DSF", codecClass = CodecClass.UNCOMPRESSED, sampleRateHz = 48_000, bitDepth = null, channelCount = 2,
            durationMs = null, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
        )
        for ((request, expected) in listOf(OneFilePlaybackRequest(id = 77L, uriString = "file:///b.dsf", displayName = "B") to 77L, null to 0L)) {
            asked.clear()
            shell?.scope?.cancel()
            val s = dsdShell(sourceMeta = meta)
            @Suppress("UNCHECKED_CAST")
            val orchestrator = (field(s.dispatcher, SessionCreationDispatcher::class.java, "orchestrator").get(s.dispatcher) as () -> OneFilePlaybackOrchestrator?)()!!
            field(orchestrator, OneFilePlaybackOrchestrator::class.java, "request").set(orchestrator, request)
            seam(s, "activeStartTrackSongId", { measured })
            s.overrideSpec = (RegimeClassifier.classify(
                profiles = s.profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.SOURCE_MATCHING,
                sourceFormat = SourceFormat(2_822_400, 2, 1, encoding = com.voxmachinaaudio.player.audio.source.SourceEncoding.DSD, dsdRateMultiplier = 64),
                codecClass = CodecClass.UNCOMPRESSED, dacDsdProfile = dopCaps,
            ) as RegimeSelection.Selected).streamSpec
            assertTrue(s.createSession())
            assertTrue("asked about $expected: $asked", asked.isNotEmpty() && asked.all { it == expected })
        }
    }

    /** Marks a null orchestrator in [orchestratorsSet], so the assertion message reads plainly. */
    private object NONE { override fun toString() = "no orchestrator" }

    /** The dispatcher's ONE song-id accessor, `launchSongId()`, which every build arm hands to `SessionBuild.songId`. */
    private fun launchSongId(s: WideDispatcherShell): Long =
        SessionCreationDispatcher::class.java.getDeclaredMethod("launchSongId").also { it.isAccessible = true }.invoke(s.dispatcher) as Long

    private fun productionCode(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(java.io.File(dir, "app/src/main/java/com/voxmachinaaudio/player/$rel"), java.io.File(dir, "src/main/java/com/voxmachinaaudio/player/$rel"))) {
                if (f.exists()) return f.readText().replace("\r\n", "\n").lineSequence()
                    .filterNot { val t = it.trimStart(); t.startsWith("*") || t.startsWith("//") || t.startsWith("/*") }.joinToString("\n")
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    /**
     * TA1 (what tested): behavioural hops, then the last hop pinned. (a) A DSD StartTrack for song 4242 runs through the real bridge
     *   (DoP classify, generation check, sidecar write; the bridge itself sets no orchestrator), the dispatcher's supplier is wired to
     *   the bridge field, and the real dispatcher's `launchSongId()` (the value the DoP and native build arms put in
     *   `SessionBuild.songId`) returns 4242, not 0. (b) With an orchestrator holding request 77 and the sidecar holding 4242 it
     *   returns 77; holding no request, 0. (c) Source pins: `buildDop` and `buildNative` each set `songId = launchSongId(),` once and
     *   read no request id of their own; `launchSongId()` is the dispatcher's only `request()?.id` read; the installer calls
     *   `onSessionSongIdReady(build.songId)` once; the engine binds that to `::prefetchAndSeedLoudnessGain`.
     * TA2 (user-observable): under Loudness Normalization with the DAC's own volume, a native or DoP DSD track's DAC level is set
     *   from its measured loudness (as every PCM track's is), not from its tags or the SafeDuck value; PCM and Wide tracks are
     *   unchanged.
     * TA3 (semantics): `campaign_rite_of_the_resumed_print.md` §7 F1 ("One id everywhere"), §3 B.2, invariants I4, I5 and I7.
     *   DECLARED fakes: class KDoc. NOT run (declared): the DoP and native build arms themselves, whose `SessionFactory` construction
     *   opens the native USB isochronous sink and cannot run on the JVM; their `songId` argument and the installer's hand-off are
     *   pinned on the source (c), and the value they read is the one (a) and (b) drive.
     */
    @Test
    fun `the DoP and native builds hand onSessionSongIdReady the StartTrack's song id, or the orchestrator's`() {
        // (a) no orchestrator: the bridge's sidecar
        val s = dsdShell()
        val started = CountDownLatch(1)
        val bridge = bridgeOver(s, started)
        startTrack(bridge, measured)
        assertTrue(started.await(20, TimeUnit.SECONDS))
        assertEquals("the bridge itself set NO orchestrator for the DSD StreamPayload", listOf<Any?>(NONE), orchestratorsSet.toList())
        seam(s, "activeStartTrackSongId", { bridge.activeStartTrackSongId })
        assertEquals("a native/DoP build with no orchestrator names the StartTrack's song", measured, launchSongId(s))

        // (b) with an orchestrator: its request id, never the sidecar
        val meta = SourceMetadata(
            codec = "DSF", codecClass = CodecClass.UNCOMPRESSED, sampleRateHz = 48_000, bitDepth = null, channelCount = 2,
            durationMs = null, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
        )
        for ((request, expected) in listOf(OneFilePlaybackRequest(id = 77L, uriString = "file:///b.dsf", displayName = "B") to 77L, null to 0L)) {
            shell?.scope?.cancel()
            val o = dsdShell(sourceMeta = meta)
            @Suppress("UNCHECKED_CAST")
            val orchestrator = (field(o.dispatcher, SessionCreationDispatcher::class.java, "orchestrator").get(o.dispatcher) as () -> OneFilePlaybackOrchestrator?)()!!
            field(orchestrator, OneFilePlaybackOrchestrator::class.java, "request").set(orchestrator, request)
            seam(o, "activeStartTrackSongId", { measured })
            assertEquals("with an orchestrator holding ${request?.id}", expected, launchSongId(o))
        }

        // (c) the build arms and the installer, pinned
        val dispatcher = productionCode("engine/session/SessionCreationDispatcher.kt")
        val dop = dispatcher.substring(dispatcher.indexOf("private fun buildDop("), dispatcher.indexOf("private fun buildNative("))
        val native = dispatcher.substring(dispatcher.indexOf("private fun buildNative("), dispatcher.indexOf("private fun buildModulated("))
        for ((name, body) in listOf("buildDop" to dop, "buildNative" to native)) {
            assertEquals("$name hands the accessor's id to its build", 1, Regex("""songId = launchSongId\(\),""").findAll(body).count())
            assertTrue("$name reads no request id of its own", !body.contains("request()?.id"))
        }
        assertEquals("launchSongId() is the dispatcher's only request-id read", 1, Regex("""request\(\)\?\.id""").findAll(dispatcher).count())
        val accessor = dispatcher.substring(dispatcher.indexOf("private fun launchSongId(): Long {")).substringBefore("\n    }")
        assertTrue(accessor.contains("orchestrator() ?: return activeStartTrackSongId()"))
        val installer = dispatcher.substring(dispatcher.indexOf("private fun installBuild("), dispatcher.indexOf("private fun buildDop("))
        assertEquals("the installer seeds the build's song id once", 1, Regex("""onSessionSongIdReady\(build\.songId\)""").findAll(installer).count())
        val engine = productionCode("engine/PlaybackEngine.kt")
        assertTrue("the engine seeds the loudness level from it", engine.contains("onSessionSongIdReady = ::prefetchAndSeedLoudnessGain,"))
    }
}
