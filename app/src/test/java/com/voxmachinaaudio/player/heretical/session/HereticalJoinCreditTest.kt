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

import android.content.Context
import android.media.AudioDeviceInfo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.bt.BtRoutePreferences
import com.voxmachinaaudio.player.bt.BtRouteRepository
import com.voxmachinaaudio.player.audio.ReplayGainMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.HereticalGainResolver
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisher
import com.voxmachinaaudio.player.engine.tempered.TemperedPublisherTest
import com.voxmachinaaudio.player.engine.tempered.temperedCreditDb
import com.voxmachinaaudio.player.engine.tempered.temperedUpperLiftDb
import com.voxmachinaaudio.player.heretical.decode.HereticalDecodeResult
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution
import com.voxmachinaaudio.player.heretical.route.HereticalRouteSelection
import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okio.Path.Companion.toPath
import org.junit.After
import org.junit.Assert.assertEquals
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.AudioDeviceInfoBuilder

/** DECLARED FAKE (TA3), at the decoder edge: every URI opens as a short stereo 48 kHz 16-bit tone. */
@Implements(className = "com.voxmachinaaudio.player.heretical.decode.HereticalDecodeResolver", isInAndroidSdk = false)
class ToneDecodeResolver {
    @Implementation(methodName = "open\$app")
    protected fun open(context: Context, uriString: String, containerMimeType: String?): HereticalDecodeResult =
        HereticalDecodeResult(Tone(), "tone", "FLAC", 1_000L, "audio/flac")

    private class Tone : SeekablePcmSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 16
        private var left = 48_000
        override val isExhausted get() = left == 0
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(requestedFrames, left)
            target.fill(0.1f, 0, n * 2)
            left -= n
            return n
        }
        override fun seekTo(frame: Long) { left = (48_000 - frame).toInt().coerceAtLeast(0) }
        override fun close() = Unit
    }
}

/**
 * A song's gain stamp is the same whether it starts the session or is joined to the playing one, and a joined song
 * takes over the one held row read.
 *
 * Real: the factory's `create` and next-song build, the BassPrint resolver and stage, the gain resolver, the session's
 * join seat. DECLARED FAKES (TA3): the decoder (above), the row reader, the request identity, the audio device list
 * and Robolectric's AudioTrack. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ToneDecodeResolver::class])
class HereticalJoinCreditTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob())
    private val sessions = mutableListOf<HereticalStreamingSession>()

    @After
    fun tearDown() {
        sessions.forEach { it.stop() }
        scope.cancel()
    }

    private var playing = 1L
    private var notch = 0
    private var tempered = true
    private val reads = mutableListOf<Long>()

    private fun request(songId: Long) =
        RequestIdentity(songId, "content://song/$songId", "audio/flac", HereticalDsdWitness.Absent)

    private fun next(songId: Long) = HereticalNextTrack(songId, null, "song $songId") { request(songId) }

    /** The service's row mapping, over one real scanned row: each song's measurement carries its own id. */
    private fun snapshot(songId: Long, notch: Int, policy: FidelityPolicy): HereticalTemperedSnapshot {
        val row = TemperedPublisherTest.SCANNED
        val tiers = TemperedPublisher.TIERS
        val bit = TemperedResolution.resolve(row, notch, policy, tiers, null)
        return HereticalTemperedSnapshot(
            tempered = tempered && bit is TemperedResolution.Tempered,
            identityReason = (bit as? TemperedResolution.Identity)?.reason?.name,
            measured = HereticalMeasuredLoudness(-20.0 - songId, -6.0, songId),
            resolveAt = { rate ->
                (TemperedResolution.resolve(row, notch, policy, tiers, rate) as? TemperedResolution.Tempered)
                    ?.takeIf { tempered }?.let {
                        HereticalTemperedLevel(
                            resolution = HereticalTemperedResolution(it.shelfGain, it.headroomLinear, it.sigma, it.shapingGain, it.synthesisCornerHz, upperGain = it.upperGain),
                            creditDb = temperedCreditDb(it), netLevelDb = it.netLevelDb, liftDb = it.liftDb,
                            reachesTarget = it.reachesTarget, upperLiftDb = temperedUpperLiftDb(it.upperGain),
                        )
                    }
            },
        )
    }

    private fun factory(): HereticalSessionFactory {
        val ctx = RuntimeEnvironment.getApplication()
        val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        shadowOf(audio).setOutputDevices(listOf(AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()))
        val file = tmp.newFile("credit${System.nanoTime()}.preferences_pb").also { it.delete() }
        return HereticalSessionFactory(
            appContext = ctx,
            btRouteRepository = BtRouteRepository(ctx, scope),
            btRoutePreferences = BtRoutePreferences(
                PreferenceDataStoreFactory.createWithPath(corruptionHandler = null, migrations = emptyList(), scope = scope, produceFile = { file.absolutePath.toPath() }),
            ),
            getDisplayName = { "song $playing" },
            readRequestIdentity = { request(playing) },
            getEqConfiguration = { null },
            getConvolverConfiguration = { null },
            getLoadedConvolverIr = { null },
            getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null },
            getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            computeRg = { tg, tp, ag, ap, opus, credit, measured ->
                HereticalGainResolver.resolve(
                    NormalizationSource.LOUDNESS, tg, tp, ag, ap, opus, true, ReplayGainMode.TRACK, measured?.lufs, measured?.truePeakDbtp, credit,
                )
            },
            abandonRoomRestore = {},
            dispatchEvent = { },
            getTemperedNotch = { notch },
            readTemperedSnapshot = { songId, n, policy -> reads += songId; snapshot(songId, n, policy) },
        )
    }

    private suspend fun create(f: HereticalSessionFactory, songId: Long): HereticalStreamingSession {
        playing = songId
        val result = f.create(1_000L, HereticalRouteSelection.BuiltInSpeaker, 0L, FidelityPolicy.HERETICAL)
        assertTrue("a session is made: $result", result is HereticalSessionFactory.CreateResult.Success)
        return (result as HereticalSessionFactory.CreateResult.Success).session.also { sessions += it }
    }

    private fun stampOf(f: HereticalSessionFactory) =
        f.javaClass.getDeclaredField("rgStamp").also { it.isAccessible = true }.get(f) as HereticalRgStamp

    /** The stamp and the per-song rows of the diagnostics. */
    private fun facts(s: HereticalRgStamp, d: HereticalDiagnosticsSnapshot): List<Any?> = listOf(
        s.trackGainDb, s.trackPeak, s.albumGainDb, s.albumPeak, s.isOpus, s.creditDb, s.measured,
        d.sourceSampleRateHz, d.sourceBitsPerSample, d.sourceBitrateKbps, d.sourceSampleEncoding, d.dspConstructionWarnings,
        d.temperedActive, d.temperedLiftDb, d.temperedNetLevelDb, d.temperedReachesTarget, d.temperedUpperLiftDb,
        d.temperedSynthesisCornerHz, d.temperedShaping, d.temperedDryReason, d.temperedBuiltNotch, d.sourceFormatLabel,
        d.isDsdSource, d.dsdRateLabel, d.dsdFrequencyHz, d.decoderLabel, d.sourceChannelCount, d.channelConformLabel,
        d.channelOrderWitnessed,
    )

    /**
     * TA1: song 2 is played first in one session, and staged behind song 1 in another, at three settings: BassPrint on
     *   with a net level below 0, on but identity, and off. Each time both roads give the same stamp, per-song
     *   diagnostics and computed gain; the credit is above 0 only where the stage is built.
     * TA2: a song joined to the one before it is as loud as when it is played on its own; what BassPrint took from its
     *   level is given back.
     * TA3: local contract: one song's facts for a session's first song and for a next one.
     */
    @Test
    fun `a joined song is stamped and levelled as the same song played first`() = runBlocking {
        data class Cell(val name: String, val notch: Int, val tempered: Boolean, val built: Boolean)
        for (cell in listOf(Cell("on", 5, true, true), Cell("identity", 5, false, false), Cell("off", 0, true, false))) {
            notch = cell.notch
            tempered = cell.tempered

            val firstFactory = factory()
            val first = create(firstFactory, 2L)
            val asFirst = stampOf(firstFactory)

            val joinedSeat = requireNotNull(create(factory(), 1L).joinSeat) { "a Heretical session can join" }
            val staged = joinedSeat.stage(next(2L), null)
            assertNotNull("${cell.name}: the next song is staged", staged)

            assertEquals("${cell.name}: the stage is built", cell.built, first.diagnosticSnapshot.temperedActive)
            assertEquals("${cell.name}: credit above 0 only with a stage", cell.built, asFirst.creditDb > 0f)
            assertEquals(
                "${cell.name}: stamp and per-song diagnostics",
                facts(asFirst, first.diagnosticSnapshot), facts(staged!!.record.rgStamp, staged.record.diagnostics),
            )
            val s = asFirst
            val gain = HereticalGainResolver.resolve(
                NormalizationSource.LOUDNESS, s.trackGainDb, s.trackPeak, s.albumGainDb, s.albumPeak, s.isOpus, true,
                ReplayGainMode.TRACK, s.measured?.lufs, s.measured?.truePeakDbtp, s.creditDb,
            )
            assertEquals("${cell.name}: the computed gain", gain.linear, joinedSeat.computeGain(staged.record).linear, 0f)
            staged.source.close()
        }
    }

    /**
     * TA1: song 1 is created (one read; a second create of it reads nothing). Song 2 is staged, which holds nothing,
     *   and takes over through the seat's stamp. A create of song 1 then asks the reader again and stamps the new row.
     *   With song 2 taken over and created, a further create of song 2 asks nothing.
     * TA2: a row is never served to a song that was joined in between; a seek in the song playing does not wait on the
     *   database again.
     * TA3: local contract: the one held row read is cleared by a join into another song.
     */
    @Test
    fun `a joined song drops the earlier song's held read`() = runBlocking {
        notch = 5
        val f = factory()
        val seat = requireNotNull(create(f, 1L).joinSeat)
        create(f, 1L)
        assertEquals("a rebuild of the song playing reuses its read", listOf(1L), reads)

        val staged = requireNotNull(seat.stage(next(2L), null))
        seat.stamp(staged.record.rgStamp)
        staged.source.close()
        reads.clear()
        create(f, 1L)
        assertEquals("the earlier song is read again", listOf(1L), reads)
        assertEquals("and its own row serves", 1L, stampOf(f).measured?.songId)

        val again = requireNotNull(seat.stage(next(2L), null))
        seat.stamp(again.record.rgStamp)
        again.source.close()
        create(f, 2L)
        reads.clear()
        create(f, 2L)
        assertEquals("a seek in the joined song reuses its own read", emptyList<Long>(), reads)
    }
}
