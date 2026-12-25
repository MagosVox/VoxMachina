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
import android.media.AudioTrack
import com.voxmachinaaudio.player.common.PassageBeats
import com.voxmachinaaudio.player.engine.queue.QueueManager
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.heretical.HereticalQueueSource
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.dsp.HereticalTemperedResolution
import com.voxmachinaaudio.player.heretical.dsp.TemperedProcessor
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import com.voxmachinaaudio.player.heretical.source.SwappablePcmSource
import com.voxmachinaaudio.player.heretical.transform.HotSwappableResamplerSource
import com.voxmachinaaudio.player.heretical.transform.ResamplePlan
import com.voxmachinaaudio.player.heretical.transform.ResamplerBuildRefusedException
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.heretical.transform.ResamplerRefusalReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowAudioTrack
import kotlin.random.Random

/** What the scripted output says: its raw 32-bit play head, how often it was flushed, and a write that fails once. */
internal object ScriptedOutput {
    @Volatile var head: () -> Long = { 0L }
    @Volatile var flushes = 0
    /** The next write answers this error once (0: writes succeed). */
    @Volatile var writeError = 0
    /** The track's own capacity in frames. */
    @Volatile var bufferFrames = 1024
    var onFlush: () -> Unit = {}
    /** Where float writes are delivered. */
    @Volatile var onFloats: (FloatArray, Int, Int) -> Unit = { _, _, _ -> }

    fun reset() {
        head = { 0L }
        flushes = 0
        writeError = 0
        bufferFrames = 1024
        onFlush = {}
        onFloats = { _, _, _ -> }
    }
}

/** Robolectric's AudioTrack with the play head, flush and write failure scripted by [ScriptedOutput]. */
@Implements(AudioTrack::class)
class ScriptedAudioTrack : ShadowAudioTrack() {
    @Implementation
    override fun getPlaybackHeadPosition(): Int = ScriptedOutput.head().toInt()

    @Implementation
    protected fun getBufferSizeInFrames(): Int = ScriptedOutput.bufferFrames

    @Implementation
    override fun flush() {
        ScriptedOutput.flushes++
        ScriptedOutput.onFlush()
    }

    /** The float write has no shadow of its own: without this the session would see nothing accepted. */
    @Implementation
    protected fun native_write_float(audioData: FloatArray, offsetInFloats: Int, sizeInFloats: Int, format: Int, isBlocking: Boolean): Int {
        ScriptedOutput.onFloats(audioData, offsetInFloats, sizeInFloats)
        return sizeInFloats
    }

    @Implementation
    override fun native_write_byte(
        audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, format: Int, isBlocking: Boolean,
    ): Int {
        val error = ScriptedOutput.writeError
        if (error != 0) {
            ScriptedOutput.writeError = 0
            return error
        }
        return super.native_write_byte(audioData, offsetInBytes, sizeInBytes, format, isBlocking)
    }
}

/** One song: [frames] frames at [rate], left channel [value], right its negation, levelled by [gain]. */
internal class SongSpec(
    val frames: Int,
    val rate: Int = 48_000,
    val gain: Float = 1.0f,
    /** Reads that give nothing before the first frames, as a decoder filling its buffers does. */
    val leadingZeros: Int = 0,
    val value: (Int) -> Float,
) {
    /** The length the container declares, which is what the fade is sized on; [frames] is what the decoder gives. */
    var declaredFrames: Int = frames
    /** Set for a DSD song: its DSD rate in Hz and the decoder that names itself in the readout. */
    var dsd: Pair<Long, String>? = null
    /** The song record's DST mark. */
    var dst = false
    var onClose: (() -> Unit)? = null
    /** Set for a stream that is cut: after [frames] the decoder is not exhausted, and its next read throws this. */
    var cut: (() -> Throwable)? = null
}

/** The typed failure a network stream that ends short gives, and the sentence it carries. */
internal fun cutFailure(): java.io.IOException = com.voxmachinaaudio.player.heretical.source.StreamCutException()
internal const val CUT_SENTENCE = "Network error \u2014 connection lost or server unreachable."

/** The one place the tests give a stage its answer to "does the track still hold enough to read ahead?". */
internal fun HereticalCrossfadeSource.supplyRoom(answer: () -> Boolean) { trackHoldsEnough = answer }

/** The decoder edge. */
internal class FakeDecoder(private val spec: SongSpec) : PcmFloatSource {
    private var at = 0
    private var zeros = spec.leadingZeros
    @Volatile var closes = 0
    /** While this answers true, a read gives nothing although the song has not ended. */
    @Volatile var stalled: () -> Boolean = { false }
    override val sampleRateHz = spec.rate
    override val channelCount = 2
    override val sourceBitDepth = 24
    override val isExhausted: Boolean get() = at >= spec.frames && spec.cut == null
    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (at >= spec.frames) spec.cut?.let { throw it() }
        if (stalled()) return 0
        if (zeros > 0) { zeros--; return 0 }
        val n = minOf(requestedFrames, spec.frames - at)
        for (i in 0 until n) { target[i * 2] = spec.value(at + i); target[i * 2 + 1] = -spec.value(at + i) }
        at += n
        return n
    }
    override fun close() {
        spec.onClose?.invoke()
        closes++
    }
}

/**
 * The resampler kernel edge (the native one does not load on the JVM): every frame [factor] times. Frames that arrive after its
 * source changed rate are the next song's and pass as they are, as the native kernel hands them back.
 */
internal class RatioKernel(private val up: PcmFloatSource, private val plan: ResamplePlan, private val factor: Int) : PcmFloatSource {
    private val tmp = FloatArray(4096 * 2)
    private var carry: FloatArray? = null
    override val sampleRateHz: Int get() = plan.targetRateHz
    override val channelCount = 2
    override val sourceBitDepth = 24
    override val isExhausted: Boolean get() = carry == null && up.isExhausted
    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        var out = 0
        carry?.let { target[0] = it[0]; target[1] = it[1]; out = 1; carry = null }
        val want = minOf((requestedFrames - out + factor - 1) / factor, 4096)
        val n = if (want > 0) up.readInterleaved(tmp, want) else 0
        val times = if (up.sampleRateHz == plan.sourceRateHz) factor else 1
        for (i in 0 until n) repeat(times) {
            if (out < requestedFrames) {
                target[out * 2] = tmp[i * 2]; target[out * 2 + 1] = tmp[i * 2 + 1]; out++
            } else {
                carry = floatArrayOf(tmp[i * 2], tmp[i * 2 + 1])
            }
        }
        return out
    }
    override fun close() {}
}

/** A ringing effect above the join: y[n] = x[n] + 0.5 x[n - [delay]], its memory running from song into song. */
internal class Echo(private val up: PcmFloatSource, private val delay: Int) : PcmFloatSource by up {
    private val line = FloatArray(delay * 2)
    private var at = 0
    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val n = up.readInterleaved(target, requestedFrames)
        for (i in 0 until n * 2) {
            val x = target[i]
            target[i] = x + 0.5f * line[at]
            line[at] = x
            at = (at + 1) % line.size
        }
        return n
    }
}

/** An effect whose output is its input [delay] frames late. */
internal class Delay(private val up: PcmFloatSource, private val delay: Int) : PcmFloatSource by up {
    private val line = FloatArray(delay * 2)
    private var at = 0
    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        val n = up.readInterleaved(target, requestedFrames)
        for (i in 0 until n * 2) {
            val x = target[i]
            target[i] = line[at]
            line[at] = x
            at = (at + 1) % line.size
        }
        return n
    }
}

/** A real low-end stage (shelf only), whose filters ring on after the input ends. */
internal fun lowEndStage(rate: Int) = TemperedProcessor(2, rate).apply {
    reset(
        HereticalTemperedResolution(shelfGain = 1.0, headroomLinear = 1.0, sigma = 0.0, shapingGain = 0.0, synthesisCornerHz = null, upperGain = 0.0),
        fromRest = true, trackFrame = 0L,
    )
}

/**
 * A resampler by duplication that keeps the last [hold] output frames back until more input arrives or the input ends,
 * so the outgoing song still owes output when the next one is put under it.
 */
internal class HoldingKernel(private val up: PcmFloatSource, plan: ResamplePlan, private val factor: Int, private val hold: Int) : PcmFloatSource by up {
    override val sampleRateHz: Int = plan.targetRateHz
    private val queue = ArrayDeque<Float>()
    private val scratch = FloatArray(4096 * 2)
    override val isExhausted: Boolean get() = up.isExhausted && queue.isEmpty()
    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        while (queue.size / 2 < hold + requestedFrames) {
            val n = up.readInterleaved(scratch, minOf(requestedFrames, 4096))
            if (n <= 0) break
            for (i in 0 until n) repeat(factor) { queue.addLast(scratch[i * 2]); queue.addLast(scratch[i * 2 + 1]) }
        }
        val free = if (up.isExhausted) queue.size / 2 else queue.size / 2 - hold
        val n = minOf(requestedFrames, free).coerceAtLeast(0)
        for (i in 0 until n * 2) target[i] = queue.removeFirst()
        return n
    }
}

/** A real [QueueManager] behind the queue seam, forwarding as the service's adapter does. */
internal class ManagedQueue(val qm: QueueManager) : HereticalQueueSource {
    /** Every entry the pointer was handed to, in order. */
    val handOvers = ArrayList<Long>()
    override val currentTrackUri: String? get() = qm.currentTrack()?.uriString
    override val currentTrackTitle: String? get() = qm.currentTrack()?.displayName
    override val currentTrackArtist: String? get() = qm.currentTrack()?.artist
    override val currentTrackAlbumArtUri: String? get() = null
    override val currentTrackDurationMs: Long get() = -1L
    override val currentTrackSongId: Long? get() = qm.currentTrack()?.id
    override fun hasNext(): Boolean = qm.nextTrack() != null
    override fun advance() = qm.advance()
    override fun previous() = qm.retreat()
    override val currentEntryId: Long? get() = qm.currentEntryId()
    override val publishedNextEntryId: Long? get() = qm.publishedNextEntryId
    override fun advanceIfNext(from: Long, to: Long): Boolean = qm.advanceIfNext(from, to).also { if (it) handOvers += to }
}

internal fun request(n: Int) = OneFilePlaybackRequest(id = 100L + n, uriString = "content://song/$n", displayName = "song $n")

internal fun snapshot(label: String, rate: Int) = HereticalDiagnosticsSnapshot(
    codec = null, sampleRateHz = rate, bitsPerSample = 16, isCodecWitnessed = false, deviceProductName = "Fake", profile = null,
    isDsdSource = false, dsdRateLabel = null, dsdFrequencyHz = 0L, sourceFormatLabel = label, sourceBitsPerSample = 16,
)

/**
 * A whole session over [songs] (song n is queue entry n): the real [HereticalStreamingSession], [HereticalJoin],
 * [SwappablePcmSource], [HotSwappableResamplerSource], effects wrapper, gain stage, [QueueManager] and AudioTrack sink.
 * Fakes only at the decoder, the resampler kernel, the last (quantizing) step, which records the float frames, the AudioTrack's
 * head, and the factory's build of the next song (it cannot pass the native decoder on the JVM).
 */
internal class JoinRig(
    private val songs: List<SongSpec>,
    private val outRate: Int = 48_000,
    repeatMode: RepeatMode = RepeatMode.OFF,
    shuffleRandom: Random = Random.Default,
    echoDelay: Int = 0,
    /** Frames the play head stands behind what was written. */
    var lag: Int = 0,
    private val refuseKernelForRate: Int? = null,
    /** Frames an effect above the join holds each frame back by. */
    effectDelay: Int = 0,
    /** Songs whose chain carries the low-end stage, which rings out after its input ends. */
    private val tempered: Set<Int> = emptySet(),
    /** Output frames the resampler holds back, as a real kernel's look-ahead does. */
    private val kernelHold: Int = 0,
    stageExecutor: java.util.concurrent.Executor = java.util.concurrent.Executor { it.run() },
    /** The 32-bit float path of the session, through the real quantizer, instead of the 16-bit byte path. */
    private val float: Boolean = false,
    /** The transition length in seconds; 0 sets no crossfade. */
    @Volatile var fadeSeconds: Int = 0,
    /** The skip length in seconds; 0 sets no skip fade. */
    @Volatile var skipSeconds: Int = 0,
    /** Both songs' beats, handed to every staged song's fade. */
    private val beats: PassageBeats? = null,
    /** The beats handed to every staged song's skip. */
    private val skipBeats: HereticalSkipBeats? = null,
) {
    /** Runs at the start of every resampler build, on the building thread. */
    @Volatile var onKernelBuild: () -> Unit = {}
    /** While true every further resampler build is refused. */
    @Volatile var refuseKernels = false
    val qm = QueueManager(songs.indices.map(::request), repeatMode, ShuffleMode.OFF, shuffleRandom)
    val queue = ManagedQueue(qm)
    val scope = CoroutineScope(SupervisorJob())

    /** Every decoder built, by song, the first included. */
    val decoders = LinkedHashMap<Int, MutableList<FakeDecoder>>()
    val stageCalls = ArrayList<Long>()
    val heardChanges = ArrayList<Pair<Long?, Long?>>()
    @Volatile var mayJoin = true
    /** What the factory does for the next song before it builds; may suspend, refuse (false) or throw. */
    var beforeStage: suspend (HereticalNextTrack) -> Boolean = { true }
    /** When true every read first waits for a build in flight, so the next look at it finds it finished. */
    var awaitStaging = true
    /** Set for a head that keeps moving after the writing has stopped. */
    @Volatile var headKeepsMoving = false
    var beforeRead: (read: Int) -> Unit = {}
    /** The stage's answer, given before every read; null leaves what the session itself bound. */
    var room: (() -> Boolean)? = { true }
    /** The length staged songs' fades are built for, when not the one set at staging. */
    var storeSeconds: Int? = null

    private val written = ArrayList<Float>()
    val frames: Int get() = written.size / 2
    fun left() = FloatArray(frames) { written[it * 2] }
    /** Between the hand-over and the hearing: the next song is being written and the head is still in the first. */
    val inUnheardWindow: Boolean get() = frames > songs[0].frames && frames - lag < songs[0].frames

    private fun decoder(n: Int) = FakeDecoder(songs[n]).also { decoders.getOrPut(n) { ArrayList() } += it }
    fun chain(d: FakeDecoder, n: Int) = HereticalDspChainSource(
        d, null, null, null, null,
        temperedStage = if (n in tempered) lowEndStage(songs[n].rate) else null,
    )

    private fun songRows(n: Int): HereticalDiagnosticsSnapshot {
        val rows = snapshot("song $n", outRate)
        val dsd = songs[n].dsd ?: return rows
        return rows.copy(isDsdSource = true, dsdFrequencyHz = dsd.first, decoderLabel = dsd.second)
    }

    // Set by name: the first song's record is the session's own.
    private fun markDst(n: Int, record: HereticalSongRecord) {
        if (songs[n].dst) HereticalSongRecord::class.java.getDeclaredField("isDst").apply { isAccessible = true }.setBoolean(record, true)
    }

    private fun record(n: Int, entryId: Long?, chain: HereticalDspChainSource) = HereticalSongRecord(
        entryId = entryId, songId = 100L + n, chain = chain, seekBaseFrames = 0L,
        probedDurationMs = songs[n].declaredFrames * 1000L / songs[n].rate,
        diagnostics = songRows(n),
        decodeEndWitness = null,
        // The level rides in the track-gain field: computeGain below reads it back as the linear scalar.
        rgStamp = HereticalRgStamp(songs[n].gain, 1f, 0f, 1f, false, 0f, null),
        originDepthBits = 24,
    )

    private fun kernel(up: PcmFloatSource, plan: ResamplePlan): PcmFloatSource {
        onKernelBuild()
        if (refuseKernels || plan.sourceRateHz == refuseKernelForRate) {
            throw ResamplerBuildRefusedException(ResamplerRefusalReason.BUILD_FAILED, plan.sourceRateHz, plan.targetRateHz)
        }
        // 1:1 for a source rate that does not divide the output rate: the frame count is then the only thing proven.
        val factor = if (plan.targetRateHz % plan.sourceRateHz == 0) plan.targetRateHz / plan.sourceRateHz else 1
        return if (kernelHold > 0) HoldingKernel(up, plan, factor, kernelHold) else RatioKernel(up, plan, factor)
    }

    private val firstChain = chain(decoder(0), 0)
    val swappable = SwappablePcmSource(firstChain)
    val resampler = HotSwappableResamplerSource(
        inner = swappable, inputRateHz = songs[0].rate, outputRateHz = outRate, filterMode = ResamplerFilterMode.MATHEMATICAL,
        resamplerFactory = ::kernel,
        resamplerCeilingExceeded = { _, _, _, _ -> false },
        replayWindow = { _, _, _, _ -> null },
        stageExecutor = stageExecutor,
    )
    private val effects = HereticalDspChainSource(
        when {
            echoDelay > 0 -> Echo(resampler, echoDelay)
            effectDelay > 0 -> Delay(resampler, effectDelay)
            else -> resampler
        },
        null, null, null, null,
    )
    val crossfade = HereticalCrossfadeSource(effects)
    private val gain = HereticalGainStage(crossfade, GainState(songs[0].gain))

    private val recorder = object : HereticalAudioSource {
        private val tmp = FloatArray(4096 * 2)
        private var reads = 0
        override val isExhausted: Boolean get() = gain.isExhausted
        override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int {
            if (awaitStaging) settle()
            room?.let { crossfade.supplyRoom(it) }
            beforeRead(reads++)
            val n = gain.readInterleaved(tmp, minOf(maxBytes / 4, 4096))
            if (n <= 0) return 0
            for (i in 0 until n * 2) written.add(tmp[i])
            return n * 4
        }
        override fun close() = gain.close()
    }

    /** The float path's hook: the session reads the real quantizer's float read, so the pause point is above it. */
    private val tap = object : PcmFloatSource by gain {
        private var reads = 0
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            if (awaitStaging) settle()
            room?.let { crossfade.supplyRoom(it) }
            beforeRead(reads++)
            return gain.readInterleaved(target, requestedFrames)
        }
    }

    private val encoding = if (float) AudioFormat.ENCODING_PCM_FLOAT else AudioFormat.ENCODING_PCM_16BIT
    private val source: HereticalAudioSource = if (!float) recorder else HereticalPcmSource(
        upstream = tap, framesPerChunk = HereticalStreamingSession.CHUNK_FRAMES,
        outputEncoding = OutputEncoding.fromAudioFormatEncoding(encoding),
        clipLedger = com.voxmachinaaudio.player.common.SessionClipLedger(),
    )

    val session = HereticalStreamingSession(
        sink = HereticalAudioTrackSink(
            format = HereticalAudioFormat(outRate, encoding, 4096), preferredDevice = null,
            onRoutingChanged = { _, _ -> },
        ),
        source = source, targetFrames = Long.MAX_VALUE / 2, sampleRateHz = outRate, wakeLock = null,
        diagnosticSnapshot = songRows(0), probedDurationMs = songs[0].declaredFrames * 1000L / songs[0].rate,
        dispatchEvent = {}, gainStage = gain, outputEncoding = encoding, sessionSource = swappable, resolvedDeviceKey = "1234:abcd",
        songId = 100L, firstChain = firstChain,
    )

    /** When set, the level the settings give every song from now on. */
    @Volatile var levelOverride: Float? = null

    val seat = HereticalJoinSeat(
        swappable = swappable, resampler = resampler, gainStage = gain,
        stage = { next, _ -> build(next) },
        computeGain = { RgComputed(levelOverride ?: it.rgStamp.trackGainDb, true, "Track") },
        stamp = {},
        crossfade = crossfade,
        transitionSeconds = { fadeSeconds },
        skipSeconds = { skipSeconds },
    )

    val readNextTrack: () -> HereticalNextTrack? = {
        qm.trueNextEntryId()?.let { id ->
            val track = qm.trackOfEntryId(id)!!
            HereticalNextTrack(id, track.uriString, track.displayName) { error("the factory edge is faked") }
        }
    }

    val join = HereticalJoin(
        seat = seat, first = session.heard.record, entryId = qm.currentEntryId(), queue = queue, readNextTrack = readNextTrack,
        mayJoin = { mayJoin }, scope = scope, sampleRateHz = outRate,
    )

    init {
        markDst(0, session.heard.record)
        session.joinSeat = seat
        session.join = join
        session.onSongHeard = { previous -> heardChanges += previous.entryId to session.heard.record.entryId }
        ScriptedOutput.reset()
        ScriptedOutput.onFloats = { data, offset, size -> for (k in offset until offset + size) written.add(data[k]) }
        var last = -1
        var idle = 0
        ScriptedOutput.head = {
            val f = frames
            if (headKeepsMoving && f == last) idle++ else { idle = 0; last = f }
            minOf(f.toLong(), maxOf(0L, (f - lag).toLong()) + idle * 1000L)
        }
    }

    private suspend fun build(next: HereticalNextTrack): HereticalStagedSong? {
        stageCalls += next.entryId
        if (!beforeStage(next)) return null
        val n = next.uri!!.substringAfterLast('/').toInt()
        if (n >= songs.size) return null
        val built = chain(decoder(n), n)
        val primed = PrimedPcmFloatSource.prime(built, HereticalStreamingSession.CHUNK_FRAMES) ?: return null
        val fade = HereticalFadeStore.of((storeSeconds ?: fadeSeconds).toLong() * outRate, beats, outRate, crossfade.capacityFrames)
        return HereticalStagedSong(primed, record(n, next.entryId, built).also { markDst(n, it) }, songs[n].rate, songs[n].declaredFrames.toLong(), fade, skipBeats)
    }

    /** Wait for every build in flight. */
    fun settle() = runBlocking {
        withTimeout(10_000) { scope.coroutineContext[Job]!!.children.toList().joinAll() }
    }

    fun closesOf(song: Int): List<Int> = decoders[song].orEmpty().map { it.closes }
}
