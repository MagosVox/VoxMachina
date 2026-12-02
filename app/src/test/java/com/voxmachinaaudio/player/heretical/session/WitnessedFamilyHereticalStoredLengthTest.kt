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

import android.media.AudioFormat
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalMediaSyncProjection
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Witnessed Family G3, cure order: on Heretical the library's stored length is SHOWN when neither the
 * probe nor the opened source states one (a raw TrueHD or MLP stream), and it never bounds content.
 *
 * DECLARED SEAMS: the Robolectric sdk-34 runner. The display half is the real [HereticalMediaSyncProjection] over an
 * in-test [HereticalQueueSource]. The content half is the real [HereticalStreamingSession.start] over the real
 * [HereticalAudioTrackSink] and [HereticalDspChainSource] (the HereticalRoomTailAdmissionTest idiom), run with the
 * worker's unknown ceiling. The production adapter's display rule is its companion function, called directly.
 * Hand figures: 3,106 ms stored (the `g3cut` row); 10,000 content frames at 48 kHz; ceiling Long.MAX_VALUE / 2.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WitnessedFamilyHereticalStoredLengthTest {

    private class Queue(private val stored: Long, private val queueMs: Long = -1L) : HereticalQueueSource {
        override val currentTrackUri: String? = "u"
        override val currentTrackTitle: String? = "t"
        override val currentTrackArtist: String? = "a"
        override val currentTrackAlbumArtUri: String? = null
        override val currentTrackDurationMs: Long = queueMs
        override val currentTrackStoredDurationMs: Long = stored
        override fun advance() {}
        override fun previous() {}
    }

    private fun shown(probedOrSourceMs: Long, storedMs: Long): Pair<Long, Long> {
        val p = HereticalMediaSyncProjection(Queue(storedMs))
        p.update(HereticalSessionSnapshot(48_000L, 0, HereticalSessionState.PLAYING), 48_000, probedOrSourceMs)
        val playing = p.state.value.durationMs
        p.reset()
        return playing to p.state.value.durationMs
    }

    /**
     * TA1 (what tested): the projection's shown duration: probe/source -1 with 3,106 stored shows 3,106; probe/source
     *   9,000 shows 9,000 over a stored 3,106; nothing stated anywhere stays -1; reset() publishes the queue's
     *   `currentTrackDurationMs` as before G3 (-1 in production), never the stored length.
     * TA2 (user-observable): a raw TrueHD/MLP track on Heretical shows its own length while it plays, never the previous
     *   track's; the stopped state is what it was before G3.
     * TA3 (semantics): order probe > source > stored (the source's length arrives as the probed duration, §3.4.1); the
     *   cure order's E9 (reset reverted).
     */
    @Test
    fun `the stored length is shown only when the probe and the source state none`() {
        assertEquals(3_106L, shown(-1L, 3_106L).first)
        assertEquals(9_000L, shown(9_000L, 3_106L).first)
        assertEquals(-1L, shown(-1L, -1L).first)
        assertEquals("reset publishes the queue's -1, not the stored length", -1L, shown(-1L, 3_106L).second)
        val p = HereticalMediaSyncProjection(Queue(stored = 3_106L, queueMs = 7_000L))
        p.reset()
        assertEquals("reset publishes currentTrackDurationMs", 7_000L, p.state.value.durationMs)
    }

    private fun scrobble(durationMs: Long) = com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata(
        artist = "a", trackTitle = "t", album = null, albumArtist = null, durationMs = durationMs, trackNumber = null,
    )

    private fun shownPlaying(storedMs: Long, probedOrSourceMs: Long): Long =
        HereticalMediaSyncProjection(Queue(storedMs)).also {
            it.update(HereticalSessionSnapshot(48_000L, 0, HereticalSessionState.PLAYING), 48_000, probedOrSourceMs)
        }.state.value.durationMs

    /**
     * TA1 (what tested): the production adapter's display rule ([com.voxmachinaaudio.player.service.PlaybackService]
     *   `hereticalStoredDisplayLengthMs`, the one function its `currentTrackStoredDurationMs` returns): a local row
     *   (content URI, scrobble metadata 6,003 ms) gives 6,003; a request durationMs alone gives -1; a network track
     *   (http URI) with a server length in BOTH its scrobble metadata (fromDidl) and its durationMs gives -1, so the real
     *   projection then shows exactly what it showed before G3 (the source's 240,000, else the queue's -1); no track -1.
     * TA2 (user-observable): a network stream on Heretical shows the same length as before; only a local library raw
     *   TrueHD/MLP row gains its stored length.
     * TA3 (semantics): the cure order's E8 (exactly the lock's reach: local library rows).
     */
    @Test
    fun `only a local library row lends its stored length to the display`() {
        val fn = com.voxmachinaaudio.player.service.PlaybackService.Companion::hereticalStoredDisplayLengthMs
        fun req(uri: String, meta: com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata?, ms: Long? = null) =
            com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest(
                uriString = uri, displayName = "t", scrobbleMetadata = meta, durationMs = ms,
            )
        assertEquals(6_003L, fn(req("content://com.android.externalstorage.documents/document/x.thd", scrobble(6_003L))))
        assertEquals("the request durationMs is never read", -1L, fn(req("content://media/external/audio/media/1", null, 6_003L)))
        val network = req(
            "http://192.168.1.2:8200/MediaItems/9.thd",
            com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata.fromDidl("t", "a", null, 240_000L),
            240_000L,
        )
        assertEquals("the network track carries its server length", 240_000L, network.scrobbleMetadata?.durationMs)
        assertEquals("a network track lends none", -1L, fn(network))
        assertEquals(-1L, fn(null))
        assertEquals("before G3: no source length shows the queue's -1", -1L, shownPlaying(fn(network), -1L))
        assertEquals("before G3: the source's length", 240_000L, shownPlaying(fn(network), 240_000L))
    }

    private class Upstream(private var frames: Int) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted: Boolean get() = frames == 0
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            val n = minOf(frames, requestedFrames)
            java.util.Arrays.fill(target, 0, n * 2, 0.25f)
            frames -= n
            return n
        }
        override fun close() {}
    }

    private class ChainBytes(val outer: PcmFloatSource) : HereticalAudioSource {
        var frames = 0L
        private val tmp = FloatArray(4096 * 2)
        override val isExhausted: Boolean get() = outer.isExhausted
        override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
            val n = outer.readInterleaved(tmp, minOf(maxBytes / 4, 4096))
            if (n <= 0) return 0
            frames += n
            return n * 4
        }
        override fun close() {}
    }

    /**
     * TA1 (what tested): the real session run with the unknown ceiling (the worker's one content target, proven by
     *   [com.voxmachinaaudio.player.heretical.HereticalQueueWorkerUnknownCeilingTest]) over 10,000 content frames
     *   (the stored 3,106 ms would be 149,088 frames, the figure is irrelevant to it) pulls all 10,000 and COMPLETES.
     * TA2 (user-observable): the track still plays to its last sample, whatever length is shown.
     * TA3 (semantics): I9 on Heretical; §3.4.3 "it never bounds content".
     */
    @Test
    fun `the content target stays the unknown ceiling and the session plays to the source's end`() {
        val ceiling = Long.MAX_VALUE / 2
        val upstream = Upstream(10_000)
        val chain = HereticalDspChainSource(upstream, null, null, null, null)
        val bytes = ChainBytes(chain)
        val session = HereticalStreamingSession(
            sink = HereticalAudioTrackSink(
                format = HereticalAudioFormat(48_000, AudioFormat.ENCODING_PCM_16BIT, 4096), preferredDevice = null,
                onRoutingChanged = { _, _ -> },
            ),
            source = bytes, targetFrames = ceiling, sampleRateHz = 48_000, wakeLock = null,
            diagnosticSnapshot = HereticalDiagnosticsSnapshot(
                codec = null, sampleRateHz = 48_000, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Fake",
                profile = null, isDsdSource = false, dsdRateLabel = null, dsdFrequencyHz = 0L, sourceFormatLabel = "TrueHD",
                sourceBitsPerSample = 16,
            ),
            dispatchEvent = { }, sessionSource = chain,
        )
        session.start()
        assertEquals("every source frame played", 10_000L, bytes.frames)
        assertEquals(SessionOutcome.COMPLETED, session.terminalOutcome())
    }

    // ── G2 I5 on Heretical: the completion event carries the decoder's end reason (Testificator cure) ──────────────

    private fun witness(ended: Boolean) = object : com.voxmachinaaudio.player.common.DecodeEndWitness {
        override val endedAtShapeChange = ended
    }

    /** A real session over [frames] content frames whose decoder answers [ended], launched by the real lifecycle manager. */
    private fun completionEvent(ended: Boolean): com.voxmachinaaudio.player.heretical.HereticalPipelineEvent =
        kotlinx.coroutines.runBlocking {
            val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
            try {
                val upstream = Upstream(2_000)
                val chain = HereticalDspChainSource(upstream, null, null, null, null)
                val session = HereticalStreamingSession(
                    sink = HereticalAudioTrackSink(
                        format = HereticalAudioFormat(48_000, AudioFormat.ENCODING_PCM_16BIT, 4096), preferredDevice = null,
                        onRoutingChanged = { _, _ -> },
                    ),
                    source = ChainBytes(chain), targetFrames = Long.MAX_VALUE / 2, sampleRateHz = 48_000, wakeLock = null,
                    diagnosticSnapshot = HereticalDiagnosticsSnapshot(
                        codec = null, sampleRateHz = 48_000, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Fake",
                        profile = null, isDsdSource = false, dsdRateLabel = null, dsdFrequencyHz = 0L, sourceFormatLabel = "AC-3",
                        sourceBitsPerSample = 16,
                    ),
                    dispatchEvent = { }, sessionSource = chain, decodeEndWitness = witness(ended),
                )
                val hlm = com.voxmachinaaudio.player.heretical.HereticalLifecycleManager(
                    scope = scope,
                    controller = com.voxmachinaaudio.player.heretical.HereticalController(),
                    mediaSyncProjection = HereticalMediaSyncProjection(Queue(-1L)),
                )
                val done = kotlinx.coroutines.CompletableDeferred<com.voxmachinaaudio.player.heretical.HereticalPipelineEvent>()
                hlm.launchSession(session, com.voxmachinaaudio.player.heretical.WaywardCredit.HERETICAL) { done.complete(it) }
                kotlinx.coroutines.withTimeout(20_000) { done.await() }
            } finally {
                scope.cancel()
            }
        }

    /**
     * TA1 (what tested): the real [com.voxmachinaaudio.player.heretical.HereticalLifecycleManager.launchSession] runs a
     *   real [HereticalStreamingSession] (2,000 content frames, the worker's ceiling) whose decoder witness answers true,
     *   then false; asserts the completion event is `SessionCompleted` carrying `endedAtShapeChange` true, then false.
     * TA2 (user-observable): on Heretical a file that ends early at a change of shape (the AC-3 capture that used to crash
     *   the app) ends like any track, and the event that lets the service raise "File could not be decoded [E03]" once
     *   carries the reason; a natural end carries none. (The service's `addError` on that flag stays a source pin in
     *   [com.voxmachinaaudio.player.data.WitnessedFamilyDecoderWordTest].)
     * TA3 (semantics): lock I5 on the Heretical lane; ruling "Notice, then move on". Mutation caught that the source pin
     *   did not: the event built with a constant, or read from a witness other than the session's.
     */
    @Test
    fun `the Heretical completion event carries the decoder's end reason`() {
        val changed = completionEvent(ended = true)
        assertEquals(true, (changed as com.voxmachinaaudio.player.heretical.HereticalPipelineEvent.SessionCompleted).endedAtShapeChange)
        val natural = completionEvent(ended = false)
        assertEquals(false, (natural as com.voxmachinaaudio.player.heretical.HereticalPipelineEvent.SessionCompleted).endedAtShapeChange)
    }
}
