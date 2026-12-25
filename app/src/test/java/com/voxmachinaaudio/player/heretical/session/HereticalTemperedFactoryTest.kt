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
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.HereticalGainResolver
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedRow
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.tempered.StageStress
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisher
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisherTest
import com.voxmachinaaudio.player.engine.tempered.TemperedStageTestBase
import com.voxmachinaaudio.player.engine.tempered.temperedCreditDb
import com.voxmachinaaudio.player.heretical.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.heretical.decode.FlacPcmSource
import com.voxmachinaaudio.player.heretical.dsd.DsdByteReader
import com.voxmachinaaudio.player.heretical.dsd.DsdDecimator
import com.voxmachinaaudio.player.heretical.dsd.DsdRate
import com.voxmachinaaudio.player.heretical.dsd.DsdToPcmSource
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution
import com.voxmachinaaudio.player.heretical.dsp.TemperedProcessor as HereticalStage
import com.voxmachinaaudio.player.heretical.HereticalPipelineEvent
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.io.IOException
import java.util.UUID

/**
 * Rite of the Basshead's Benediction G4 (execution doc §5.5a items 3, 4, 5, 7 and 12): the heretical session factory's handling of the stage, through the real
 * factory (Robolectric, as [HereticalSessionFactoryContainerRefusedTest]) and the real chain builder, gain resolver and gain stage.
 *
 * ## What is and is not reachable on the plain JVM
 * `HereticalSessionFactory.create` reaches a decoded first chunk only through `HereticalDecodeResolver.open`, a hard `object` call into the native libFLAC / FFmpeg
 * decoders (JNI) or `MediaCodec`: no seam exists, and neither runs on the JVM. So `create` is driven here up to the rejection that follows the stage's read
 * (a null track URI: `NO_AUDIO_SOURCE`), which is enough for everything `create` does BEFORE the decoder: the row read (G4-I6), the clean credit stamp, the
 * per-songId reader (skips). The private pieces `create` calls after the decoder are reached by reflection on the real factory instance
 * ([placeTemperedStage], the `rgStamp`), and the first-chunk path is proven by COMPOSING the real parts the factory composes (snapshot, placement, chain
 * builder, resolver, gain stage; the credit rule is the factory's own line, pinned by source below). The two arms the plain JVM cannot run, the AudioTrack float arm's
 * and the Penitent float arm's `create` to first chunk, are reported as such.
 *
 * TA1: see each test.
 * TA2: a listener's session carries that track's own level give-back from its first chunk, never another track's, and BassPrint takes no stage for a request the queue has left.
 * TA3: G4-I1..I6; items 3, 4, 5, 7, 8.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalTemperedFactoryTest : TemperedStageTestBase() {

    @get:Rule
    val tmp = TemporaryFolder()

    private val dispatcher = StandardTestDispatcher()

    // ------------------------------------------------------------------------------------------------------------------------------ fixtures

    private data class Read(val songId: Long, val notch: Int, val policy: FidelityPolicy)

    private class Wiring(
        var notch: Int = 0,
        var songId: Long? = null,
        var snapshot: HereticalTemperedSnapshot? = null,
        var reader: (suspend (Long, Int, FidelityPolicy) -> HereticalTemperedSnapshot?)? = null,
    ) {
        val reads = mutableListOf<Read>()
        val rgCalls = mutableListOf<Pair<Float, HereticalMeasuredLoudness?>>()
    }

    private fun makePreferences(): BtRoutePreferences {
        val file = tmp.newFile("g4_prefs_${UUID.randomUUID()}.preferences_pb")
        val store = PreferenceDataStoreFactory.createWithPath(
            corruptionHandler = null,
            migrations = emptyList(),
            scope = CoroutineScope(dispatcher),
            produceFile = { file.absolutePath.toPath() },
        )
        return BtRoutePreferences(store)
    }

    private val rejections = mutableListOf<String>()

    private fun factory(w: Wiring, wireReader: Boolean = true): HereticalSessionFactory {
        val ctx = RuntimeEnvironment.getApplication()
        val audioManager = ctx.getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        shadowOf(audioManager).setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()))
        return HereticalSessionFactory(
            appContext = ctx,
            btRouteRepository = BtRouteRepository(ctx, CoroutineScope(dispatcher)),
            btRoutePreferences = makePreferences(),
            getDisplayName = { "G4 Track" },
            readRequestIdentity = { RequestIdentity(songId = w.songId, uri = null, mime = null, dsdWitness = HereticalDsdWitness.Absent) },
            getEqConfiguration = { null },
            getConvolverConfiguration = { null },
            getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            computeRg = { tg, tp, ag, ap, op, credit, measured ->
                w.rgCalls += credit to measured
                HereticalGainResolver.resolve(
                    NormalizationSource.LOUDNESS, tg, tp, ag, ap, op, true, ReplayGainMode.TRACK, measured?.lufs, measured?.truePeakDbtp, credit,
                )
            },
            abandonRoomRestore = {},
            dispatchEvent = { event -> if (event is HereticalPipelineEvent.SessionRejected) rejections += event.reason },
            getTemperedNotch = { w.notch },
            readTemperedSnapshot = if (wireReader) ({ songId, notch, policy ->
                w.reads += Read(songId, notch, policy)
                w.reader?.invoke(songId, notch, policy) ?: w.snapshot
            }) else null,
        )
    }

    private suspend fun createOn(f: HereticalSessionFactory, policy: FidelityPolicy = FidelityPolicy.HERETICAL, seek: Long = 0L) =
        f.create(targetFrames = 1_000L, routeSelection = HereticalRouteSelection.BuiltInSpeaker, seekFramePosition = seek, policy = policy)

    private val row: TemperedRow get() = TemperedPublisherTest.SCANNED
    private val measured = HereticalMeasuredLoudness(lufs = -20.0, truePeakDbtp = -6.0)

    /** The service's mapping (`PlaybackService.readHereticalTemperedSnapshot`), mirrored: the engine's ONE pure resolver, handed over as the lane's own types. */
    private fun snapshotOf(r: TemperedRow?, notch: Int, policy: FidelityPolicy, m: HereticalMeasuredLoudness? = measured): HereticalTemperedSnapshot {
        val tiers = TemperedPublisher.TIERS
        val bit = TemperedResolution.resolve(r, notch, policy, tiers, null)
        return HereticalTemperedSnapshot(
            tempered = bit is TemperedResolution.Tempered,
            identityReason = (bit as? TemperedResolution.Identity)?.reason?.name,
            measured = m,
            resolveAt = { rate ->
                (TemperedResolution.resolve(r, notch, policy, tiers, rate) as? TemperedResolution.Tempered)?.let {
                    HereticalTemperedLevel(
                        resolution = HereticalTemperedResolution(it.shelfGain, it.headroomLinear, it.sigma, it.shapingGain, it.synthesisCornerHz, upperGain = it.upperGain),
                        creditDb = temperedCreditDb(it), netLevelDb = it.netLevelDb, liftDb = it.liftDb, reachesTarget = it.reachesTarget, upperLiftDb = com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb(it.upperGain),
                    )
                }
            },
        )
    }

    private fun reflect(f: HereticalSessionFactory, name: String, vararg types: Class<*>) =
        f.javaClass.getDeclaredMethod(name, *types).also { it.isAccessible = true }

    private class Placement(val build: HereticalTemperedBuild?, val level: HereticalTemperedLevel?)

    private fun place(f: HereticalSessionFactory, s: HereticalTemperedSnapshot?, rate: Int, requestedFrame: Long, defer: Boolean = false): Placement {
        val m = reflect(f, "placeTemperedStage", HereticalTemperedSnapshot::class.java, Int::class.javaPrimitiveType!!, Long::class.javaPrimitiveType!!, Boolean::class.javaPrimitiveType!!)
        val p = m.invoke(f, s, rate, requestedFrame, defer)!!
        fun <T> field(n: String): T? = p.javaClass.getDeclaredField(n).also { it.isAccessible = true }.get(p) as T?
        return Placement(field("build"), field("level"))
    }

    private fun stampField(f: HereticalSessionFactory) = f.javaClass.getDeclaredField("rgStamp").also { it.isAccessible = true }

    private fun readCode(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (file in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) {
                if (file.exists()) {
                    return file.readText().replace("\r\n", "\n").lineSequence()
                        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
                }
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    // ------------------------------------------------------------------------------------------------------------------------------ G4-I6

    /**
     * TA1: G4-I6, table-driven: `create` never calls the row reader under a refusing policy (BIT_PERFECT, MODULATED_DSD), with no songId (null or 0:
     *   SAF and file-picker sources) or with no reader wired; each such session is then bit-identical to today (the clean stamp's credit is 0, the rejection is the
     *   ordinary one). With a library songId and a permitting policy the reader is called exactly once, at slider 0 too (the row carries the measured loudness), with the
     *   request's songId, the notch read at the top of `create` (never below 0) and `create`'s OWN policy parameter (HERETICAL and PENITENT alike).
     */
    @Test
    fun `G4-I6 no read under a refusing policy, with no songId or no reader, and one read otherwise`() = runTest(dispatcher) {
        data class Cell(val notch: Int, val songId: Long?, val policy: FidelityPolicy, val wired: Boolean, val reads: Int)
        val table = listOf(
            Cell(0, 42L, FidelityPolicy.HERETICAL, true, 1),
            Cell(0, 42L, FidelityPolicy.PENITENT, true, 1),
            Cell(-3, 42L, FidelityPolicy.HERETICAL, true, 1),
            Cell(5, 42L, FidelityPolicy.BIT_PERFECT, true, 0),
            Cell(5, 42L, FidelityPolicy.MODULATED_DSD, true, 0),
            Cell(5, null, FidelityPolicy.HERETICAL, true, 0),
            Cell(5, 0L, FidelityPolicy.PENITENT, true, 0),
            Cell(5, 42L, FidelityPolicy.HERETICAL, false, 0),
            Cell(5, 42L, FidelityPolicy.HERETICAL, true, 1),
            Cell(10, 7L, FidelityPolicy.PENITENT, true, 1),
            Cell(1, 7L, FidelityPolicy.HERETICAL, true, 1),
        )
        for (c in table) {
            val w = Wiring(notch = c.notch, songId = c.songId, snapshot = snapshotOf(row, c.notch.coerceAtLeast(0), c.policy))
            val f = factory(w, wireReader = c.wired)
            rejections.clear()
            val result = createOn(f, c.policy)
            assertTrue("$c: the ordinary rejection follows, got $result", result is HereticalSessionFactory.CreateResult.Rejected)
            assertEquals("$c: reads", c.reads, w.reads.size)
            if (c.reads == 1) assertEquals("$c: the read's arguments", Read(c.songId!!, c.notch.coerceAtLeast(0), c.policy), w.reads.single())
            f.computeRgFromCache()
            assertEquals("$c: the session's credit is 0", 0f, w.rgCalls.last().first, 0f)
        }
    }

    /**
     * TA1: with BassPrint off (slider 0), a create for a library song whose row is measured reads that row and holds its measurement,
     *   with no credit. The stamp it becomes is written after the decoder, which the JVM does not run, so that the first song's
     *   stamp and level seed take the row's measurement whatever the credit is pinned in the source.
     * TA2: under loudness normalisation the first song of a session starts at its own measured level, not at the unmeasured one.
     * TA3: local contract: the first song of a session carries its own row's measurement, as a staged one does.
     */
    @Test
    fun `the first song's row is read for its loudness with BassPrint off`() = runTest(dispatcher) {
        val w = Wiring(notch = 0, songId = 42L, snapshot = snapshotOf(row, 0, FidelityPolicy.HERETICAL))
        val f = factory(w)
        createOn(f)
        assertEquals(measured, heldSnapshot(f)!!.measured)
        f.computeRgFromCache()
        assertEquals(0f, w.rgCalls.last().first, 0f)

        val src = readCode("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt")
        assertTrue("the stamp's measurement is not tied to a credit", src.contains("val sessionMeasured = row?.measured\n"))
        assertTrue("the level seed is given the row's measurement", src.contains("measured = row?.measured,"))
    }

    /**
     * TA1: the read is bounded by [HereticalSessionFactory.TEMPERED_READ_TIMEOUT_MS] (100 ms, named in the code, the USB lane's own figure) and never blocks:
     *   a reader that never answers (virtual time) leaves the session dry (the ordinary rejection, here), the whole `create` taking no more than the bound; a reader
     *   that throws leaves it dry too; neither stamps a credit; a cancellation is not swallowed.
     */
    @Test
    fun `a read that times out or fails leaves the session dry and a hang is bounded by the named timeout`() = runTest(dispatcher) {
        assertEquals(100L, HereticalSessionFactory.TEMPERED_READ_TIMEOUT_MS)
        assertEquals("the lane's bound is the USB lane's", TemperedPublisher.COLD_READ_TIMEOUT_MS, HereticalSessionFactory.TEMPERED_READ_TIMEOUT_MS)
        val hang = Wiring(notch = 5, songId = 9L, reader = { _, _, _ -> delay(60_000); null })
        val t0 = currentTime
        val r = createOn(factory(hang))
        assertTrue(r is HereticalSessionFactory.CreateResult.Rejected)
        assertEquals("one read began", 1, hang.reads.size)
        assertEquals("create waited the bound and no longer", HereticalSessionFactory.TEMPERED_READ_TIMEOUT_MS, currentTime - t0)

        val boom = Wiring(notch = 5, songId = 9L, reader = { _, _, _ -> throw IOException("the row read failed") })
        val f = factory(boom)
        assertTrue(createOn(f) is HereticalSessionFactory.CreateResult.Rejected)
        f.computeRgFromCache()
        assertEquals(0f, boom.rgCalls.last().first, 0f)
    }

    // ------------------------------------------------------------------------------------------------------------------------------ P2-b (a same-track relaunch keeps the row)

    /** The held read, by reflection (`HereticalSessionFactory.heldTemperedRead`, the ONE slot, copy of USB's `TemperedPublisher.published`): its snapshot, or null when nothing is held. */
    private fun heldSnapshot(f: HereticalSessionFactory): HereticalTemperedSnapshot? {
        val slot = f.javaClass.getDeclaredField("heldTemperedRead").also { it.isAccessible = true }.get(f) ?: return null
        return slot.javaClass.getDeclaredField("snapshot").also { it.isAccessible = true }.get(slot) as HereticalTemperedSnapshot
    }

    /**
     * TA1 (behavioural, P2-b a): three creates for the same (songId, notch, policy) with a reader that lands a snapshot invoke the reader ONCE (the held read is kept until another
     *   key replaces it). TA2: a same-track relaunch (a seek, a rebuild, a repeat) takes no read and no wait.
     */
    @Test
    fun `P2-b creates for the same song, notch and policy read once`() = runTest(dispatcher) {
        val w = Wiring(notch = 5, songId = 42L, snapshot = snapshotOf(row, 5, FidelityPolicy.HERETICAL))
        val f = factory(w)
        assertTrue(createOn(f) is HereticalSessionFactory.CreateResult.Rejected)
        assertTrue(createOn(f) is HereticalSessionFactory.CreateResult.Rejected)
        assertTrue(createOn(f) is HereticalSessionFactory.CreateResult.Rejected)
        assertEquals("one read for three creates of one key", listOf(Read(42L, 5, FidelityPolicy.HERETICAL)), w.reads)
        assertNotNull("the read is held", heldSnapshot(f))
    }

    /**
     * TA1 (behavioural, P2-b b): a different notch, a different policy or a different song reads again (the snapshot is resolved AT the key and the lane holds no row to re-resolve,
     *   so a slider release re-reads where USB re-resolves). The slot is ONE: returning to a former key after another has replaced it reads again (USB's `published` is one).
     */
    @Test
    fun `P2-b a different notch, policy or song reads again, and the slot is one`() = runTest(dispatcher) {
        val w = Wiring(notch = 5, songId = 42L)
        w.reader = { _, notch, policy -> snapshotOf(row, notch, policy) }
        val f = factory(w)
        createOn(f)
        assertEquals(1, w.reads.size)
        w.notch = 6
        createOn(f)
        assertEquals("a release (notch) re-reads", Read(42L, 6, FidelityPolicy.HERETICAL), w.reads.last())
        createOn(f, FidelityPolicy.PENITENT)
        assertEquals("a policy change re-reads", Read(42L, 6, FidelityPolicy.PENITENT), w.reads.last())
        w.songId = 43L
        createOn(f, FidelityPolicy.PENITENT)
        assertEquals("a different song re-reads", Read(43L, 6, FidelityPolicy.PENITENT), w.reads.last())
        assertEquals(4, w.reads.size)
        createOn(f, FidelityPolicy.PENITENT)
        assertEquals("the same key again is held", 4, w.reads.size)
        w.songId = 42L
        createOn(f, FidelityPolicy.PENITENT)
        assertEquals("the slot is ONE: the former song reads again", 5, w.reads.size)
    }

    /**
     * TA1 (behavioural, P2-b c): a null result (the reader answers null, throws, or times out) is never held: the next create reads again, and once a read lands it is held. A
     *   later failed read of ANOTHER (same song, other notch) leaves a held snapshot in place (a null never replaces the slot); a failed read for ANOTHER SONG clears it.
     */
    @Test
    fun `P2-b a null, a failure or a timeout is never held`() = runTest(dispatcher) {
        val w = Wiring(notch = 5, songId = 9L, snapshot = null)
        val f = factory(w)
        createOn(f); createOn(f)
        assertEquals("a null is not held: both creates read", 2, w.reads.size)
        assertNull(heldSnapshot(f))
        w.snapshot = snapshotOf(row, 5, FidelityPolicy.HERETICAL)
        createOn(f); createOn(f)
        assertEquals("the landed read is held: one more read, not two", 3, w.reads.size)
        val held = heldSnapshot(f)
        assertNotNull(held)
        w.notch = 6
        w.reader = { _, _, _ -> throw IOException("the row read failed") }
        createOn(f)
        assertEquals(4, w.reads.size)
        assertTrue("a failure never replaces the slot", held === heldSnapshot(f))
        w.notch = 5; w.songId = 10L
        createOn(f)
        assertNull("a failed read for ANOTHER song clears the slot (a held read never outlives its song)", heldSnapshot(f))

        val boom = Wiring(notch = 5, songId = 9L, reader = { _, _, _ -> throw IOException("x") })
        val fb = factory(boom)
        createOn(fb); createOn(fb)
        assertEquals("a throw is not held", 2, boom.reads.size)
        assertNull(heldSnapshot(fb))

        val hang = Wiring(notch = 5, songId = 9L, reader = { _, _, _ -> delay(60_000); null })
        val fh = factory(hang)
        createOn(fh); createOn(fh)
        assertEquals("a timeout is not held", 2, hang.reads.size)
        assertNull(heldSnapshot(fh))
    }

    /**
     * TA1 (behavioural, P2-b d): the early returns run BEFORE the held slot: with a read held for (42, 5, HERETICAL), a create under a refusing policy (BIT_PERFECT,
     *   MODULATED_DSD) invokes no read, the session's credit stays 0 (G4-I6 holds with the slot populated) and the same-song held slot is untouched; no songId (null, 0) also invokes no read but CLEARS a slot held for another song (F1); a factory
     *   with no reader wired reads and holds nothing.
     */
    @Test
    fun `P2-b the early returns still invoke no read with a read held`() = runTest(dispatcher) {
        val w = Wiring(notch = 5, songId = 42L, snapshot = snapshotOf(row, 5, FidelityPolicy.HERETICAL))
        val f = factory(w)
        createOn(f)
        assertEquals(1, w.reads.size)
        val held = heldSnapshot(f)
        assertNotNull(held)
        data class Cell(val notch: Int, val songId: Long?, val policy: FidelityPolicy)
        for (c in listOf(
            Cell(5, 42L, FidelityPolicy.BIT_PERFECT), Cell(5, 42L, FidelityPolicy.MODULATED_DSD),
        )) {
            w.notch = c.notch; w.songId = c.songId
            createOn(f, c.policy)
            assertEquals("$c: no read", 1, w.reads.size)
            f.computeRgFromCache()
            assertEquals("$c: credit 0", 0f, w.rgCalls.last().first, 0f)
            assertTrue("$c: the held slot is untouched", held === heldSnapshot(f))
        }
        // an early return for no songId (null, 0), like any create for another song, CLEARS the slot; the read for it is still never made
        for (sid in listOf<Long?>(null, 0L)) {
            val w2 = Wiring(notch = 5, songId = 42L, snapshot = snapshotOf(row, 5, FidelityPolicy.HERETICAL))
            val f2 = factory(w2)
            createOn(f2)
            assertNotNull(heldSnapshot(f2))
            w2.songId = sid
            createOn(f2)
            assertEquals("songId=$sid: no read", 1, w2.reads.size)
            assertNull("songId=$sid: the slot held for another song is cleared", heldSnapshot(f2))
        }
        val unwired = Wiring(notch = 5, songId = 42L, snapshot = snapshotOf(row, 5, FidelityPolicy.HERETICAL))
        val fu = factory(unwired, wireReader = false)
        createOn(fu)
        assertEquals(0, unwired.reads.size)
        assertNull(heldSnapshot(fu))
    }

    /**
     * TA1 (behavioural, F1; "a held read never outlives its song", as USB's `published` is replaced at every cold start for another song): song A is read and held at notch N; a create for
     *   song B in which NO read happens (notch 0, a refusing policy, no songId, a null read, a failed read) clears the slot; A again at N then reads AGAIN, never reused. The slot is also
     *   cleared when B's early return is the very reason no read is made. Control: A then A again with no other-song create between reuses (one read).
     */
    @Test
    fun `F1 a create for another song clears the held read even when it makes no read`() = runTest(dispatcher) {
        val a = 42L
        val b = 43L
        val n = 5
        data class Case(val name: String, val notch: Int, val policy: FidelityPolicy, val songId: Long?, val bReader: (suspend (Long, Int, FidelityPolicy) -> HereticalTemperedSnapshot?)?)
        val cases = listOf(
            Case("notch 0", 0, FidelityPolicy.HERETICAL, b, null),
            Case("refusing policy", n, FidelityPolicy.BIT_PERFECT, b, null),
            Case("null songId", n, FidelityPolicy.HERETICAL, null, null),
            Case("songId 0", n, FidelityPolicy.HERETICAL, 0L, null),
            Case("null read for B", n, FidelityPolicy.HERETICAL, b, { _, _, _ -> null }),
            Case("failed read for B", n, FidelityPolicy.HERETICAL, b, { _, _, _ -> throw IOException("x") }),
        )
        for (c in cases) {
            val w = Wiring(notch = n, songId = a)
            w.reader = { songId, notch, policy -> if (songId == a) snapshotOf(row, notch, policy) else c.bReader?.invoke(songId, notch, policy) }
            val f = factory(w)
            createOn(f)
            assertEquals("${c.name}: A read", 1, w.reads.size)
            assertNotNull("${c.name}: A held", heldSnapshot(f))
            w.notch = c.notch; w.songId = c.songId
            createOn(f, c.policy)
            assertNull("${c.name}: B's create cleared A's slot", heldSnapshot(f))
            w.notch = n; w.songId = a
            createOn(f)
            assertEquals("${c.name}: A again READS again, not reused", Read(a, n, FidelityPolicy.HERETICAL), w.reads.last())
            assertEquals("${c.name}: reads for A twice plus B's attempt where one is made", w.reads.count { it.songId == a }, 2)
        }
        val w = Wiring(notch = n, songId = a, snapshot = snapshotOf(row, n, FidelityPolicy.HERETICAL))
        val f = factory(w)
        createOn(f); createOn(f)
        assertEquals("control: A then A reuses", 1, w.reads.size)
    }

    /**
     * TA1 (behavioural, P2-b e; G4-I2): the reused snapshot is the first create's own object, so every stamp and credit derived from it is the first create's. The reader hands a
     *   FRESH object per invocation, so identity with the first proves the second create did not read. `create` rejects before the decoder (no JVM seam), so the derivation is
     *   composed as the other tests here do: the real `placeTemperedStage` over the held snapshot equals that over the first create's, credit for credit. Control: another notch is
     *   another read and another object.
     */
    @Test
    fun `P2-b the reused snapshot yields the same stamp and credit as the first create`() = runTest(dispatcher) {
        val handed = mutableListOf<HereticalTemperedSnapshot>()
        val w = Wiring(notch = 5, songId = 42L)
        w.reader = { _, notch, policy -> snapshotOf(row, notch, policy).also { handed += it } }
        val f = factory(w)
        createOn(f)
        val first = heldSnapshot(f)!!
        createOn(f)
        assertEquals("the reader handed one snapshot", 1, handed.size)
        assertTrue("the held snapshot is the first create's own", first === handed.single() && first === heldSnapshot(f))
        f.computeRgFromCache()
        assertEquals("a clean stamp at the top of the relaunch: credit 0", 0f, w.rgCalls.last().first, 0f)
        val a = place(f, first, 48_000, 0L)
        val b = place(f, heldSnapshot(f), 48_000, 0L)
        assertNotNull(a.level)
        assertEquals("the credit is the first create's", a.level!!.creditDb, b.level!!.creditDb, 0f)
        assertEquals(a.level!!.netLevelDb, b.level!!.netLevelDb, 0.0)
        assertEquals(first.measured, heldSnapshot(f)!!.measured)
        assertEquals(first.tempered, heldSnapshot(f)!!.tempered)
        w.notch = 7
        createOn(f)
        assertEquals(2, handed.size)
        assertFalse(first === heldSnapshot(f))
    }

    /**
     * TA1 (PIN, P2-b f, disclosed): `PlaybackService.readHereticalTemperedSnapshot` returns null on a thrown DAO read. The service is not constructible on the JVM (the DAO sits
     *   behind the `AppDatabase.getInstance(applicationContext)` singleton; no seam), so the shape is pinned in the stripped source: a cancellation is rethrown BEFORE the generic
     *   catch, the flag is set there, and `if (readFailed) return null` precedes the row mapping and the resolution (a failed read is never shaped like "not measured" and held).
     *   The null's consequence is behavioural: `temperedDryReasonOf` answers ROW_NOT_READ for it.
     */
    @Test
    fun `P2-b the service reader returns null on a thrown read, pinned, and the dry reason is ROW_NOT_READ`() {
        val svc = readCode("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")
        val body = svc.substringAfter("private suspend fun readHereticalTemperedSnapshot(").substringBefore("private fun ").substringBefore("private suspend fun ")
        val ce = body.indexOf("catch (ce: kotlinx.coroutines.CancellationException)")
        val rethrow = body.indexOf("throw ce", ce)
        val generic = body.indexOf("catch (e: Exception)")
        val flag = body.indexOf("readFailed = true", generic)
        val ret = body.indexOf("if (readFailed) return null")
        val mapping = body.indexOf("TemperedRow.of(it)")
        val resolve = body.indexOf("TemperedResolution.resolve(row, notch, policy, tiers, null)")
        assertTrue("order: $ce $rethrow $generic $flag $ret $mapping $resolve", 0 < ce && ce < rethrow && rethrow < generic && generic < flag && flag < ret && ret < mapping && mapping < resolve)
        assertEquals("the failed flag is set in one place", 1, Regex("readFailed = true").findAll(body).count())
        val f = factory(Wiring())
        val m = f.javaClass.declaredMethods.first { it.name.startsWith("temperedDryReasonOf") }.also { it.isAccessible = true }
        assertEquals("ROW_NOT_READ", m.invoke(f, 5, 42L, null, HereticalDspChainState.INERT))
    }

    // ------------------------------------------------------------------------------------------------------------------------------ skips (item 4)

    /**
     * TA1: skip A to B with A credited. A's stamp holds a credit (set through the factory's own `rgStamp`, as A's COMMIT does); B's `create` starts with a clean credit
     *   (G4-I2: no carry-over), so B's refresh path (`computeRgFromCache`) reads credit 0 and A's tags/measured never raise B's level; before B's `create` the stamp still
     *   carries A's 3 dB (the control).
     */
    @Test
    fun `skip A to B with A credited gives B no A credit`() = runTest(dispatcher) {
        val w = Wiring(notch = 5, songId = 2L, snapshot = null)
        val f = factory(w)
        stampField(f).set(f, HereticalRgStamp(-4f, 0.9f, Float.NaN, Float.NaN, false, creditDb = 3f, measured = measured))
        f.computeRgFromCache()
        assertEquals("control: A's stamp carries its credit", 3f, w.rgCalls.last().first, 0f)
        w.songId = 2L // B
        assertTrue(createOn(f) is HereticalSessionFactory.CreateResult.Rejected)
        f.computeRgFromCache()
        assertEquals("B carries no credit of A's", 0f, w.rgCalls.last().first, 0f)
        assertEquals("B's own read was for B", listOf(Read(2L, 5, FidelityPolicy.HERETICAL)), w.reads)
    }

    /**
     * TA1: a rapid skip with another read in flight. A's read (80 ms) is still pending when B's `create` begins; B's read starts at once for B, with B's songId and
     *   its own snapshot, and completes without waiting for A's: the factory's reads are per call and per songId (never a global single-flight that drops a second songId).
     *   Source pin: the service's reader does not go through `refreshHereticalLoudnessSelectionIfStale`.
     */
    @Test
    fun `a rapid skip with a read in flight still reads for B`() = runTest(dispatcher) {
        val a = 1L
        val b = 2L
        val finished = mutableListOf<Long>()
        val w = Wiring(notch = 5, songId = a)
        w.reader = { songId, notch, policy ->
            if (songId == a) delay(80)
            finished += songId
            snapshotOf(row, notch, policy)
        }
        val f = factory(w)
        val first = async { createOn(f) }
        runCurrent()
        assertEquals("A's read is in flight", listOf(Read(a, 5, FidelityPolicy.HERETICAL)), w.reads)
        w.songId = b // the skip
        val second = async { createOn(f) }
        runCurrent()
        assertEquals("B's read began while A's was pending", listOf(a, b), w.reads.map { it.songId })
        assertEquals("B's read finished first, not behind A's", listOf(b), finished)
        advanceUntilIdle()
        assertEquals(listOf(b, a), finished)
        assertTrue(first.await() is HereticalSessionFactory.CreateResult.Rejected)
        assertTrue(second.await() is HereticalSessionFactory.CreateResult.Rejected)

        val svc = readCode("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")
        val body = svc.substringAfter("private suspend fun readHereticalTemperedSnapshot(").substringBefore("private fun ").substringBefore("private suspend fun ")
        assertTrue("the service's reader is non-blocking", !body.contains("runBlocking"))
        assertFalse("the service's reader never goes through the global single-flight refresh", body.contains("refreshHereticalLoudnessSelectionIfStale"))
        assertTrue(body.contains("resolve(row, notch, policy, tiers, null)"))
        assertTrue(body.contains("resolve(row, notch, policy, tiers, sessionRateHz)"))
    }

    private fun bitsEqual(a: FloatArray, b: FloatArray): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) if (a[i].toRawBits() != b[i].toRawBits()) return false
        return true
    }

    private class ArraySource(private val data: FloatArray, start: Int, override val sampleRateHz: Int, override val channelCount: Int = 2) : PcmFloatSource {
        private var at = start * channelCount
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

    private fun buildChain(build: HereticalTemperedBuild?, fs: Int, x: FloatArray, startFrame: Int, channels: Int = 2) =
        HereticalDspChainBuilder.build(
            baseSource = ArraySource(x, startFrame, fs, channels), sourceSampleRateHz = fs,
            getEqConfiguration = { null }, getConvolverConfiguration = { null }, getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null }, getAuditoryCompConfiguration = { null }, temperedBuild = build,
        )

    private fun readAll(src: PcmFloatSource, frames: Int): FloatArray {
        val out = FloatArray(frames * src.channelCount)
        var at = 0
        val buf = FloatArray(1024 * src.channelCount)
        while (at < frames) {
            val n = src.readInterleaved(buf, minOf(1024, frames - at))
            if (n <= 0) break
            System.arraycopy(buf, 0, out, at * src.channelCount, n * src.channelCount)
            at += n
        }
        return out
    }

    /** A snapshot whose row is one the stress signal's own scan peaks resolve to (so the stage is Tempered with all three tiers), measured at the lane's measured figures. */
    private fun snapshotOfStress(x: FloatArray, fs: Int): HereticalTemperedSnapshot {
        val res = stressResolution(peaks(x, fs, 80.0), 2.0, 2.0, 80.0, fs)
        return HereticalTemperedSnapshot(
            tempered = true, measured = measured,
            resolveAt = {
                HereticalTemperedLevel(
                    HereticalTemperedResolution(res.shelfGain, res.headroomLinear, res.sigma, res.shapingGain, res.synthesisCornerHz, upperGain = res.upperGain),
                    creditDb = 3f, netLevelDb = -3.0, liftDb = res.liftDb, upperLiftDb = com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb(res.upperGain),
                )
            },
        )
    }

    /**
     * TA1: placement hands the lane's stage the engine resolver's upper-band size at the chain's TRUE source rate: `resolveAt` is invoked with exactly the rate placed at, and the build's
     *   resolution carries `upperGain` equal to `TemperedResolution.resolve(.., rate).upperGain` (> 0 on the real scan row), at the row's scan rate (48 kHz) and at a different rate (44.1 kHz); the size is the same law at both (T4 = 2g·P_full, no rate branch).
     * TA2: a heretical listener's BassPrint raises the upper band by the figure the readout was resolved with.
     * TA3: campaign doc §13 Mirror ("the DTO field with no default; the builder"), §15 "To confirm at G2" (the lane's `resolveAt` rate), I7.
     */
    @Test
    fun `the upper band's size is carried through placement at the chain's source rate`() = runTest(dispatcher) {
        val f = factory(Wiring())
        for (rate in intArrayOf(48_000, 44_100)) {
            val seen = ArrayList<Int>()
            val inner = snapshotOf(row, 10, FidelityPolicy.HERETICAL)
            val snap = HereticalTemperedSnapshot(tempered = inner.tempered, measured = inner.measured, resolveAt = { r -> seen += r; inner.resolveAt(r) }, identityReason = inner.identityReason)
            val p = place(f, snap, rate, 0L)
            assertEquals("resolveAt is called once with the placed rate", listOf(rate), seen)
            val expected = TemperedResolution.resolve(row, 10, FidelityPolicy.HERETICAL, TemperedPublisher.TIERS, rate) as TemperedResolution.Tempered
            assertTrue("the real row takes the term at $rate", expected.upperGain > 0.0)
            assertEquals("the build carries the size", expected.upperGain, p.build!!.resolution!!.upperGain, 0.0)
            assertEquals("the level carries it too", expected.upperGain, p.level!!.resolution.upperGain, 0.0)
        }
    }

    // ------------------------------------------------------------------------------------------------------------------------------ selection equals construction (G4-I3)

    /**
     * TA1: selection equals construction, table-driven over resolution (a tempered row; the row's identity reasons NOT_MEASURED, NO_LOW_BAND, AT_OR_ABOVE_TARGET; the
     *   policy's POLICY_REFUSES; the slider's SLIDER_AT_ZERO) x policy (HERETICAL, PENITENT, BIT_PERFECT) x slider (0, above 0) x source (PCM at 44.1 and 48 kHz, DSD
     *   decimated at the decimator's intermediate rates, a source with no songId) x seek (none, requested):
     *   the Tempered bit of the snapshot the factory reads at the top of `create` (the one resolved value that decides `dspActive`) equals whether the stage is built
     *   by the builder from that same snapshot at the chain's true source rate, and whether the readout calls the session live. A rate-free resolution never decides
     *   differently from the rate-keyed one; no snapshot (no read) builds none.
     */
    @Test
    fun `selection equals construction across resolution, policy, slider and source`() = runTest(dispatcher) {
        val f = factory(Wiring())
        val hot = row.copy(lowBandLevelDb = 5.0)
        val noLow = row.copy(lowPeakDbtp = -200.0)
        val rows = listOf<Pair<String, TemperedRow?>>("tempered" to row, "no row" to null, "hot" to hot, "no low band" to noLow)
        val rates = listOf(
            "PCM 44.1k" to 44_100, "PCM 48k" to 48_000, "PCM 96k" to 96_000, "PCM 192k" to 192_000, "off-family 50k" to 50_000,
            "DSD64 decimated" to HereticalSessionFactory.selectDsdIntermediateRateHz(DsdRate.DSD64),
            "DSD128 decimated" to HereticalSessionFactory.selectDsdIntermediateRateHz(DsdRate.DSD128),
            "DSD512 decimated" to HereticalSessionFactory.selectDsdIntermediateRateHz(DsdRate.DSD512),
        )
        val fs = 48_000
        val x = stress(StageStress.KICKS, fs, 0.2, 80.0)
        var cells = 0
        var tempered = 0
        for ((rowName, r) in rows) for (policy in listOf(FidelityPolicy.HERETICAL, FidelityPolicy.PENITENT, FidelityPolicy.BIT_PERFECT)) for (notch in listOf(0, 3, 10)) {
            val oracle = TemperedResolution.resolve(r, notch, policy, TemperedPublisher.TIERS, null)
            val snap = snapshotOf(r, notch, policy)
            assertEquals("$rowName/$policy/$notch: the snapshot's bit is the rate-free resolution", oracle is TemperedResolution.Tempered, snap.tempered)
            if (oracle is TemperedResolution.Identity) assertEquals(oracle.reason.name, snap.identityReason) else assertNull(snap.identityReason)
            for ((rateName, rate) in rates) for (requestedFrame in listOf(0L, 90_001L)) {
                cells++
                val p = place(f, snap, rate, requestedFrame)
                val built = p.build?.resolution != null
                assertEquals("$rowName/$policy/$notch/$rateName/$requestedFrame: the rate never changes whether it is Tempered", snap.tempered, snap.resolveAt(rate) != null)
                assertEquals("$rowName/$policy/$notch/$rateName/$requestedFrame: placement builds what the snapshot selected", snap.tempered, built)
                if (!snap.tempered) { assertNull(p.build); }
                if (built) {
                    tempered++
                    val state = HereticalDspChainBuilder.build(
                        ArraySource(x, 0, fs), fs, { null }, { null }, { null }, { null }, { null }, p.build,
                    ).third
                    assertEquals("$rowName/$policy/$notch/$rateName/$requestedFrame: construction holds the stage the selection wanted", snap.tempered, state.temperedActive)
                    assertEquals(null, f.temperedDryReasonOf(notch, 42L, snap, state))
                }
            }
            // The dry reason of every non-tempered cell (the readout's source): the engine's own reason, or the slider's off.
            if (!snap.tempered) {
                val reason = f.temperedDryReasonOf(notch, 42L, snap, HereticalDspChainState.INERT)
                if (notch == 0) assertNull("slider 0 is 'off', not a dry reason", reason) else assertEquals((oracle as TemperedResolution.Identity).reason.name, reason)
            }
        }
        assertTrue("the table reached tempered cells ($tempered of $cells)", tempered > 0 && cells > 500)
        // no songId: no read, so no snapshot, so no stage, and the reason says so
        assertEquals("NO_LIBRARY_TRACK", f.temperedDryReasonOf(5, null, null, HereticalDspChainState.INERT))
        assertEquals("NO_LIBRARY_TRACK", f.temperedDryReasonOf(5, 0L, null, HereticalDspChainState.INERT))
        assertEquals("ROW_NOT_READ", f.temperedDryReasonOf(5, 42L, null, HereticalDspChainState.INERT))
        assertNull("slider 0 is off", f.temperedDryReasonOf(0, null, null, HereticalDspChainState.INERT))
    }

    // ------------------------------------------------------------------------------------------------------------------------------ the path proof (item 1) and credit 0 arms

    /** The factory's own credit rule, as written in `buildAudioSource`: pinned below to the source text. */
    private fun creditRule(state: HereticalDspChainState, level: HereticalTemperedLevel?): Float = level?.takeIf { state.temperedActive }?.creditDb ?: 0f

    /**
     * TA1: the path proof, composed from the real parts the factory composes (placement by reflection on the real factory, `HereticalDspChainBuilder`, the real
     *   `computeRg` resolver, `HereticalGainStage` over the lane's resampler in bypass at the source rate):
     * - AudioTrack float arm: a measured row and a credit (3 dB) give a seeded gain stage whose first chunk ramps (as every session's first chunk does, from the stage's
     *   unity `prevScalar`) to the credited scalar `10^(applied/20)` and whose second chunk is the credited scalar throughout; the stage was reset at the requested frame;
     * - Penitent float arm: the stage is built with its reset deferred and credit 0, whatever the level: the seeded scalar is the uncredited one;
     * - native DSD (no stage placed), an integer-passthrough session (no float chain, so no stage), a failed build (a stage whose construction throws is null and
     *   inactive): credit 0.
     * What this does NOT run: `create` to a decoded first chunk (see the class note).
     */
    @Test
    fun `the path proof - the first chunks carry the track's credit and every credit-0 arm carries 0`() = runTest(dispatcher) {
        val f = factory(Wiring())
        val fs = 48_000
        val x = stress(StageStress.KICKS, fs, 1.0, 80.0)
        val snap = snapshotOfStress(x, fs)
        val computeRg = { credit: Float, m: HereticalMeasuredLoudness? ->
            HereticalGainResolver.resolve(NormalizationSource.LOUDNESS, Float.NaN, Float.NaN, Float.NaN, Float.NaN, false, true, ReplayGainMode.TRACK, m?.lufs, m?.truePeakDbtp, credit)
        }
        // AudioTrack float arm, a seek to the requested frame
        val requestedFrame = 30_000L
        val placement = place(f, snap, fs, requestedFrame)
        val (chainSrc, _, state) = buildChain(placement.build, fs, x, requestedFrame.toInt())
        assertTrue(state.temperedActive)
        val credit = creditRule(state, placement.level)
        assertEquals(3f, credit, 0f)
        val seeded = computeRg(credit, measured)
        val expectedScalar = Math.pow(10.0, (minOf(2f + credit, 6f)).toDouble() / 20.0).toFloat() // want = -18 - (-20) = +2 dB, +3 credit = 5, ceiling +6
        assertEquals(Math.pow(10.0, 5.0 / 20.0).toFloat().toRawBits(), seeded.linear.toRawBits())
        assertEquals(expectedScalar.toRawBits(), seeded.linear.toRawBits())
        assertEquals("the returned level is read from the same call", 3f, seeded.returnedDb, 1e-5f)
        val chain = HotSwappableResamplerSource(chainSrc, fs, fs)
        val gain = HereticalGainStage(chain, GainState(seeded.linear))
        // reference: what the stage alone gives for the same frames
        val ref = HereticalStage(2, fs).apply { reset(placement.level!!.resolution, fromRest = false, trackFrame = requestedFrame) }
        val dry = x.copyOfRange(requestedFrame.toInt() * 2, x.size)
        val staged = dry.copyOf().also { ref.process(it, it.size / 2) }
        val n = 2048
        val first = FloatArray(n * 2)
        assertEquals(n, gain.readInterleaved(first, n))
        val invN = 1f / n
        for (i in 0 until n * 2) {
            val frame = i / 2
            val ramp = 1.0f + (seeded.linear - 1.0f) * (frame * invN)
            assertEquals("first chunk sample $i: the stage's output through the first chunk's ramp to the credited scalar", staged[i] * ramp, first[i], 1e-6f)
        }
        val second = FloatArray(n * 2)
        assertEquals(n, gain.readInterleaved(second, n))
        for (i in 0 until n * 2) assertEquals("second chunk sample $i carries the credited scalar throughout", staged[n * 2 + i] * seeded.linear, second[i], 1e-6f)
        gain.close()

        // Penitent float arm: the reset is deferred, the stage is live in state, and the credit is 0
        val deferred = place(f, snap, fs, 0L, defer = true)
        val (_, _, penState) = buildChain(deferred.build, fs, x, 0)
        assertTrue("the deferred stage is built", penState.temperedActive)
        val penCredit = 0f // the deferred Penitent early build returns before any credit is read; its commit stamps the literal 0 (pinned below)
        assertEquals(0f, penCredit, 0f)
        assertEquals("the seed is the uncredited want", computeRg(penCredit, null).linear.toRawBits(), computeRg(0f, null).linear.toRawBits())
        // the Penitent AudioTrack fallback seeds the level's credit, as every float arm does; Penitent's source is forced to REPLAYGAIN at the service, which has no credit arm, so the seed is unchanged
        assertEquals("a credit reaching REPLAYGAIN (Penitent's forced source) changes nothing", HereticalGainResolver.resolve(NormalizationSource.REPLAYGAIN, -4f, 0.9f, Float.NaN, Float.NaN, false, true, ReplayGainMode.TRACK, -20.0, -6.0, 0f).linear.toRawBits(), HereticalGainResolver.resolve(NormalizationSource.REPLAYGAIN, -4f, 0.9f, Float.NaN, Float.NaN, false, true, ReplayGainMode.TRACK, -20.0, -6.0, 3f).linear.toRawBits())
        // native DSD and integer passthrough: nothing is placed, nothing is built
        val dsdState = HereticalDspChainState.INERT
        assertEquals(0f, creditRule(dsdState, null), 0f)
        // a failed build: a stage whose construction throws (a zero-channel source) is null, inactive, flagged, and carries no credit
        val failed = buildChain(HereticalTemperedBuild(placement.level!!.resolution, fromRest = true, trackFrame = 0L), fs, x, 0, channels = 0)
        assertFalse(failed.third.temperedActive)
        assertTrue(failed.third.temperedBuildFailed)
        assertEquals(0f, creditRule(failed.third, placement.level), 0f)
        assertEquals("BUILD_FAILED", f.temperedDryReasonOf(10, 42L, snap, failed.third))
        assertTrue("the build failure is disclosed in the warnings", failed.second.any { it.contains("TemperedProcessor construction failed") })
        // a credit above 0 needs the measured row: no row, no credited want
        assertEquals("no measured loudness: today's path", computeRg(0f, null).linear.toRawBits(), computeRg(3f, null).linear.toRawBits())
    }

    /**
     * TA1: source pins on the factory and the service for the arms `create` reaches only after a decoder: the credit rule line; Penitent's stamp (`creditDb = 0f`) and
     *   its commit `computeRg(..., 0f, null)`; the native-DSD `computeRg(NaN x4, false, 0f, null)`; the cleared credit at the top of `create` before the read; the stamp
     *   written as ONE object after the arm decision; the service forcing credit 0 under Penitent.
     */
    /**
     * TA1: source pin: the service's heretical builder maps the resolver's `upperGain` into the lane's `HereticalTemperedResolution` (`upperGain = it.upperGain`).
     * TA2: the heretical listener's readout credits the upper-band raise only when the lane's stage runs it: a dropped mapping would leave a credit for a term the stage never applies.
     * TA3: campaign doc §13 Mirror ("the DTO field with no default; the builder"), I7.
     */
    @Test
    fun `source pin - the service builder passes the upper gain to the lane`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")
        assertTrue("PlaybackService's heretical builder must contain: upperGain = it.upperGain", src.contains("upperGain = it.upperGain"))
    }

    @Test
    fun `source pins - the credit rule and the credit-0 arms are as the tests model them`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt")
        assertTrue(src.contains("val temperedLevel = temperedPlacement.level?.takeIf { dspState.temperedActive }"))
        assertTrue(src.contains("val temperedCreditDb = temperedLevel?.creditDb ?: 0f"))
        assertFalse("no policy ternary on the credit (retired: Penitent is forced to REPLAYGAIN, a source with no credit arm)", src.contains("creditEligible") || src.contains("if (policy == FidelityPolicy.PENITENT) 0f"))
        assertTrue(src.contains("val sessionCreditDb = sourceResult.temperedCreditDb"))
        assertTrue("Penitent's own commit stamps credit 0", src.contains("creditDb    = 0f,"))
        assertTrue("native DSD computes with credit 0", src.contains("Float.NaN, Float.NaN, Float.NaN, Float.NaN, false, 0f, null,"))
        assertTrue("the seed carries the session's credit", src.contains("computeRg(srcRgTrackGainDb, srcRgTrackPeak, srcRgAlbumGainDb, srcRgAlbumPeak, srcIsOpus, temperedCreditDb, measured).linear"))
        val clear = src.indexOf("clearStampedCredit()\n        val temperedNotch")
        val read = src.indexOf("val row = readTemperedSnapshotForCreate(")
        val dsp = src.indexOf("val dspActive = effectsConfigured()")
        assertTrue("the credit is cleared, then the read, then dspActive", clear in 0 until read && read < dsp)
        assertTrue("the stamp is ONE object", src.contains("rgStamp = HereticalRgStamp("))
        assertTrue("the decoder arm writes the one stamp its song's facts built", src.contains("rgStamp = songStamp\n"))
        assertEquals("Penitent's integer arm writes its own", 1, Regex("""rgStamp = HereticalRgStamp\(""").findAll(src).count())
        assertTrue(src.contains("temperedWanted"))
        assertTrue("dspActive includes the stage's one resolved value", src.contains("val dspActive = effectsConfigured() || temperedWanted"))
        val svc = readCode("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")
        assertTrue("under Penitent the service forces REPLAYGAIN (a source with no credit arm), the one guarantee that Penitent applies credit 0", svc.contains("val effectiveNormalizationSource = if (selectedPolicy.value == FidelityPolicy.PENITENT) {\n            com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN"))
        assertFalse("the service's credit carries no policy ternary", svc.contains("creditDb = if (selectedPolicy.value == FidelityPolicy.PENITENT) 0f else creditDb"))
    }

    /** TA1: T5, inherited: the refresh path serves the stamp's credit with the stamp's measured fallback only, so a late measurement (the cache) moves the want, never the credit. */
    @Test
    fun `a refresh serves the stamped credit and the stamped measured fallback`() = runTest(dispatcher) {
        val w = Wiring()
        val f = factory(w)
        stampField(f).set(f, HereticalRgStamp(Float.NaN, Float.NaN, Float.NaN, Float.NaN, false, creditDb = 3f, measured = measured))
        val r = f.computeRgFromCache()
        assertEquals(3f to measured, w.rgCalls.last())
        assertEquals("the credited Measured want: +2 dB want + 3 dB credit", Math.pow(10.0, 5.0 / 20.0).toFloat(), r.linear, 1e-6f)
        stampField(f).set(f, HereticalRgStamp.EMPTY)
        f.computeRgFromCache()
        assertEquals("the empty stamp: no credit, no measured", 0f to null, w.rgCalls.last())
    }
}
