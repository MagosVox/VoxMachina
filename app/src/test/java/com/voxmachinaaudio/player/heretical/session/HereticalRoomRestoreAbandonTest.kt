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
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.HereticalGainResolver
import com.voxmachinaaudio.player.engine.dsp.ConvolverConfiguration
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.ConvolverIrLoader
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.dsp.FakeIrPeakGainMeasurer
import com.voxmachinaaudio.player.engine.dsp.IrResampleDispatcher
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Founded Chain, Build 6 (the heretical lane abandons a pending restore at create): the REAL [HereticalSessionFactory] (Robolectric, the
 * [HereticalTemperedFactoryTest] fixture) with `abandonRoomRestore` wired as the service wires it, over a REAL engine [DspChainManager].
 * `create` is driven to the ordinary rejection that follows the room read (a null track URI: the decoder is unreachable on the JVM), so what is
 * observed is everything `create` does BEFORE the decoder: the abandon, then the room read. Nothing waits (virtual time does not move).
 *
 * DECLARED LIMIT: the session `create` would build with the room is not reached (it needs the native decoders); "reads the IR" is the factory's own
 * `getLoadedConvolverIr` read, observed at its call.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalRoomRestoreAbandonTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()
    private val dspScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @After fun tearDown() { dspScope.cancel() }

    private val identity = object : IrResampleDispatcher {
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray = samples
    }

    private fun engineDsp(armed: Boolean = true): DspChainManager {
        val d = DspChainManager(dspScope, {}, {}, { null }, { FidelityPolicy.HERETICAL }, { 2 }, EngineDiagnosticsPublisher(), identity, FakeIrPeakGainMeasurer())
        if (armed) {
            d.seedDspSettings(null, null, null, ConvolverConfiguration(true, URI, NAME))
            assertTrue(d.armRoomRestore())
        }
        return d
    }

    private fun room() = ConvolverIr(
        samples = FloatArray(8) { 0.5f }, taps = 8, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000, peakGainDb = 0f,
        displayName = NAME, sourceUri = URI, rawSamples = FloatArray(8) { 0.5f },
    )

    private fun makePreferences(): BtRoutePreferences {
        val file = tmp.newFile("rr_prefs_${UUID.randomUUID()}.preferences_pb")
        val store = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = CoroutineScope(dispatcher),
            produceFile = { file.absolutePath.toPath() },
        )
        return BtRoutePreferences(store)
    }

    private val rejections = mutableListOf<String>()

    private fun factory(abandonRoomRestore: () -> Unit, getLoadedIr: () -> ConvolverIr?, wired: Boolean = true): HereticalSessionFactory {
        val ctx = RuntimeEnvironment.getApplication()
        val audioManager = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        shadowOf(audioManager).setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()))
        val common = HereticalSessionFactory(
            appContext = ctx,
            btRouteRepository = BtRouteRepository(ctx, CoroutineScope(dispatcher)),
            btRoutePreferences = makePreferences(),
            getDisplayName = { "Room Track" },
            readRequestIdentity = { RequestIdentity(songId = null, uri = null, mime = null, dsdWitness = HereticalDsdWitness.Absent) },
            getEqConfiguration = { null },
            getConvolverConfiguration = { com.voxmachinaaudio.player.heretical.dsp.ConvolverConfiguration(true, URI, NAME) },
            getLoadedConvolverIr = { getLoadedIr()?.let(::toLane) },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            computeRg = { tg, tp, ag, ap, op, credit, measured ->
                HereticalGainResolver.resolve(
                    NormalizationSource.LOUDNESS, tg, tp, ag, ap, op, true, ReplayGainMode.TRACK, measured?.lufs, measured?.truePeakDbtp, credit,
                )
            },
            dispatchEvent = { event -> if (event is HereticalPipelineEvent.SessionRejected) rejections += event.reason },
            abandonRoomRestore = abandonRoomRestore,
        )
        return common
    }

    private suspend fun createOn(f: HereticalSessionFactory, policy: FidelityPolicy = FidelityPolicy.HERETICAL) =
        f.create(targetFrames = 1_000L, routeSelection = HereticalRouteSelection.BuiltInSpeaker, seekFramePosition = 0L, policy = policy)

    // ---- create abandons a pending restore before it reads the room; nothing waits ----

    @Test
    fun `create abandons a pending restore before it reads the room, and builds dry with no wait`() = runTest(dispatcher) {
        val d = engineDsp()
        val abandons = AtomicInteger(0)
        val seenAtRead = mutableListOf<Pair<Boolean, ConvolverIr?>>()
        val f = factory(
            abandonRoomRestore = { abandons.incrementAndGet(); d.abandonRoomRestore() },
            getLoadedIr = { d.loadedConvolverIr.also { seenAtRead += d.roomRestorePendingForTest to it } },
        )
        val t0 = currentTime
        assertTrue(createOn(f) is HereticalSessionFactory.CreateResult.Rejected)
        assertEquals("nothing waited: no virtual time passed", t0, currentTime)
        assertEquals(1, abandons.get())
        assertEquals("abandoned (no longer pending) BEFORE the room was read, which was dry", listOf<Pair<Boolean, ConvolverIr?>>(false to null), seenAtRead)
        assertEquals(ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME, d.roomRestoreFailure.value!!.reason)
        assertEquals(NAME, d.roomRestoreFailure.value!!.name)
        // No rebuild: a late result is refused and nothing re-enters create.
        assertFalse(d.restoreRoom(room()))
        assertNull(d.loadedConvolverIr)
        advanceUntilIdle()
        assertEquals(1, seenAtRead.size)
    }

    @Test
    fun `a restore that committed before create is carried by it`() = runTest(dispatcher) {
        val d = engineDsp()
        val restored = room()
        assertTrue(d.restoreRoom(restored))
        val seen = mutableListOf<ConvolverIr?>()
        val f = factory(abandonRoomRestore = { d.abandonRoomRestore() }, getLoadedIr = { d.loadedConvolverIr.also { seen += it } })
        assertTrue(createOn(f) is HereticalSessionFactory.CreateResult.Rejected)
        assertSame("create read the restored room", restored, seen.single())
        assertFalse("the commit ended the restore", d.roomRestorePendingForTest)
        assertNull("nothing stated", d.roomRestoreFailure.value)
    }

    @Test
    fun `a refusing policy still abandons`() = runTest(dispatcher) {
        for (policy in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.MODULATED_DSD)) {
            val d = engineDsp()
            val abandons = AtomicInteger(0)
            val f = factory(abandonRoomRestore = { abandons.incrementAndGet(); d.abandonRoomRestore() }, getLoadedIr = { d.loadedConvolverIr })
            assertTrue(createOn(f, policy) is HereticalSessionFactory.CreateResult.Rejected)
            assertEquals("$policy: abandoned", 1, abandons.get())
            assertFalse("$policy: no longer pending", d.roomRestorePendingForTest)
            assertFalse("$policy: no commit lands during that session", d.restoreRoom(room()))
        }
    }

    @Test
    fun `a pick made before create outranks the restore and create reads the pick`() = runTest(dispatcher) {
        val d = engineDsp()
        val pick = room().copy(displayName = "Pick")
        d.loadRoom(pick, "Pick", "content://pick")
        val seen = mutableListOf<ConvolverIr?>()
        val f = factory(abandonRoomRestore = { d.abandonRoomRestore() }, getLoadedIr = { d.loadedConvolverIr.also { seen += it } })
        createOn(f)
        assertSame(pick, seen.single())
        assertFalse("the pick ended the restore", d.roomRestorePendingForTest)
        assertNull("no false sentence over a loaded room", d.roomRestoreFailure.value)
    }

    // ---- Source pin (the placement in create, and the lane's wiring), with mutant controls ----

    @Test
    fun `the abandon sits unconditionally after the tempered read and before every room read (source pin)`() {
        val src = code(readMain("heretical/session/HereticalSessionFactory.kt"))
        val create = src.substring(src.indexOf("suspend fun create("))
        val call = "        abandonRoomRestore()\n"
        fun ordered(t: String): Boolean {
            val identity = t.indexOf("readRequestIdentity()")
            val tempered = t.indexOf("readTemperedSnapshotForCreate(temperedNotch")
            val abandon = t.indexOf(call)
            val effects = t.indexOf("val dspActive = effectsConfigured()")
            return identity in 0 until tempered && tempered < abandon && abandon < effects
        }
        assertTrue("the placement: after the tempered read, before the eq / convolver reads", ordered(create))
        assertEquals("exactly one abandon call in create", 1, Regex("abandonRoomRestore\\(\\)").findAll(create).count())
        val without = create.replace(call, "")
        assertFalse("mutant: deleted", ordered(without))
        val atTop = without.replace("val request = readRequestIdentity()", "abandonRoomRestore()\n        val request = readRequestIdentity()")
        assertTrue("control: the mutant edit landed", atTop.contains(call))
        assertFalse("mutant: back at the top of create (ahead of the tempered read)", ordered(atTop))
        val afterEq = without.replace("val dspActive = effectsConfigured() || temperedWanted", "val dspActive = effectsConfigured() || temperedWanted\n        abandonRoomRestore()")
        assertTrue("control: the mutant edit landed", afterEq.contains(call))
        assertFalse("mutant: moved after the effect reads", ordered(afterEq))
        val reads = src.substringAfter("private fun effectsConfigured(): Boolean {").substringBefore("\n    }")
        for (read in listOf("getEqConfiguration()", "getConvolverConfiguration()", "getLoadedConvolverIr()")) {
            assertTrue("the effect reads include $read", reads.contains(read))
        }
        assertFalse("no wait remains in the factory", src.contains("awaitRoomRestore"))
        val pipeline = code(readMain("heretical/HereticalPipeline.kt"))
        assertEquals("the pipeline threads it to the factory", 1, Regex("abandonRoomRestore = abandonRoomRestore").findAll(pipeline).count())
        assertTrue("and requires it", pipeline.contains("private val abandonRoomRestore: () -> Unit,"))
        val service = code(readMain("service/PlaybackService.kt"))
        assertTrue("the service wires the engine's abandon", service.contains("abandonRoomRestore = { engine.abandonRoomRestore() }"))
        assertFalse("mutant control", service.replace("abandonRoomRestore = { engine.abandonRoomRestore() }", "").contains("abandonRoomRestore = { engine.abandonRoomRestore() }"))
    }

    private fun code(src: String): String = src.replace(Regex("/\\*[\\s\\S]*?\\*/"), "").replace(Regex("//[^\\n]*"), "")

    private fun toLane(src: ConvolverIr) = com.voxmachinaaudio.player.heretical.dsp.ConvolverIr(
        samples = src.samples, taps = src.taps, channels = src.channels, originalRateHz = src.originalRateHz, finalRateHz = src.finalRateHz,
        peakGainDb = src.peakGainDb, displayName = src.displayName, sourceUri = src.sourceUri, rawSamples = src.rawSamples, spectrumDb = src.spectrumDb,
    )

    private fun readMain(rel: String): String {
        val path = "src/main/java/com/voxmachinaaudio/player/$rel"
        return listOf(java.io.File(path), java.io.File("app/$path"), java.io.File("../app/$path")).first { it.exists() }.readText().replace("\r\n", "\n")
    }

    companion object {
        private const val URI = "content://room/1"
        private const val NAME = "Cathedral"
    }
}
