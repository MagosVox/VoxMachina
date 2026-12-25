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

// Heretical PCM decode path (MediaExtractor + MediaCodec).
// Implements heretical PcmFloatSource + SeekablePcmSource via android.media.MediaExtractor
// and android.media.MediaCodec. Zero engine.* or audio.* imports.
// Uses only android.*, kotlin.*, and heretical.* types.
package com.voxmachinaaudio.player.heretical.source

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.common.NETWORK_CONNECTION_LOST_COPY
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

/** A network stream stopped giving data well before the end its durations state. */
internal class StreamCutException : IOException(NETWORK_CONNECTION_LOST_COPY)

/**
 * Heretical PCM decode source using [MediaExtractor] + [MediaCodec].
 *
 * Decodes any audio format supported by the Android platform (FLAC, MP3, AAC, WAV,
 * OGG/Vorbis, ALAC, Opus, etc.) and produces interleaved float32 PCM for the heretical
 * DSP chain. This is the default PCM path in
 * [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory]
 * when no external [PcmFloatSource] override is provided.
 *
 * ## Pipeline position
 *
 * ```
 * ContentURI → MediaExtractor → MediaCodec → short/float → float32 → this
 *           → HereticalDspChainBuilder → HotSwappableResamplerSource
 *           → [HereticalDspChainBuilder's output-rate chain] → HereticalGainStage
 *           → HereticalPcmSource → HereticalAudioTrackSink
 * ```
 *
 * ## PCM encoding
 *
 * The codec's output format is inspected after [MediaCodec.INFO_OUTPUT_FORMAT_CHANGED].
 * [MediaFormat.KEY_PCM_ENCODING] (API 24+, minSdk 29) is read to determine the actual
 * encoding. Both PCM_16BIT (most codecs) and PCM_FLOAT (some on API 29+) are handled:
 * - PCM_16BIT: signed little-endian 16-bit shorts → divided by 32768.0f to float32.
 * - PCM_FLOAT: float32 native output → direct copy.
 * - Unknown / absent: default to PCM_16BIT.
 *
 * ## Decode loop / buffering
 *
 * Decoding is pull-based: [readInterleaved] drives the codec loop until enough frames
 * are available. A [PcmFloatBuffer] (ring buffer from the heretical source package) holds
 * decoded frames between codec output boundaries and [readInterleaved] call boundaries.
 * Buffer capacity is [DECODE_BUFFER_FRAMES]; the codec loop refills it on demand.
 *
 * Single-threaded: all methods must be called from a single consumer thread (the heretical
 * pacing thread). The codec decode loop runs inline on the calling thread.
 *
 * ## Seek
 *
 * Implements [SeekablePcmSource]. [seekTo] forwards to [MediaExtractor.seekTo] with
 * [MediaExtractor.SEEK_TO_PREVIOUS_SYNC] so the codec state is consistent from the
 * nearest I-frame boundary. After seek: codec is flushed, ring buffer is reset, EOS
 * state is cleared. Seek accuracy is format-dependent (sample-accurate for FLAC/WAV;
 * I-frame aligned for MP3/AAC).
 *
 * ## Lifecycle
 *
 * Construct via [MediaExtractorPcmSource.open]. [close] must be called exactly once,
 * releasing both codec and extractor. All methods after [close] are no-ops.
 *
 * @param context Application context — used only at construction time in [open].
 * @param uri Content URI string for the audio track to decode.
 */
internal class MediaExtractorPcmSource(
    override val sampleRateHz: Int,
    override val channelCount: Int,
    override val sourceBitDepth: Int,
    /**
     * The **reported** source bit depth —
     * the value `MediaFormat` actually exposed via `bit-depth-per-channel`, or `null` when the
     * container did NOT expose it. This is SOURCE TRUTH, kept distinct from [sourceBitDepth]
     * (which carries a stride-safe `16` default for the float-pipeline buffer geometry).
     *
     * Fed to [com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory.forMediaCodec]
     * so a lossless format reaching the MediaCodec fallback WITHOUT a depth key confesses `null`
     * (honest unknown) rather than fabricating `16`. The SR5 `> 0` gate alone cannot catch a
     * fabricated `16` (16 > 0 passes as a confident depth) — so the absence must travel as null,
     * mirroring the `?: 16 → ?: 0` discipline applied to FlacPcmSource.
     */
    val reportedBitDepth: Int? = null,
    private val extractor: MediaExtractor,
    private val codec: MediaCodec,
    /**
     * Track duration in microseconds as probed from [MediaFormat.KEY_DURATION] at [open] time.
     * -1 when the container did not expose a duration (e.g. live streams, malformed files).
     * Converted to milliseconds and surfaced via [probedDurationMs].
     */
    private val trackDurationUs: Long = -1L,
    /**
     * Human-readable source codec label derived from [MediaFormat.KEY_MIME] at [open] time.
     *
     * Mapped from the raw MIME type to a listener-friendly name:
     *   `audio/flac` / `audio/x-flac` → "FLAC"
     *   `audio/mpeg`      → "MP3"
     *   `audio/mp4a-latm` → "AAC"
     *   `audio/raw`       → "PCM"
     *   `audio/wav` / `audio/x-wav` → "WAV"
     *   `audio/opus`      → "Opus"
     *   `audio/ogg`       → "OGG"   (honest container: codec uninspected)
     *   `audio/vorbis`    → "Vorbis" (explicit codec MIME → canonical name)
     *   `audio/x-wavpack` → "WavPack"
     *   `audio/alac`      → "ALAC"
     *   `audio/wma` / `audio/x-ms-wma` → "WMA" (superset: covenant lacks this entry)
     *   unknown / null    → "PCM"  (safe fallback — not a raw MIME leak)
     *
     * Surfaced via [HereticalDiagnosticsSnapshot.sourceFormatLabel] in the Pipeline Card
     * SOURCE "Codec" row. "PCM" is the terminal fallback.
     */
    val sourceCodecLabel: String = "PCM",
    /**
     * Container-level bitrate in bits/sec probed from [MediaFormat.KEY_BIT_RATE] at [open]
     * time. 0 when the container did not expose a bitrate (some VBR files, FLAC, WAV).
     *
     * Used by [com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory.forMediaCodec]
     * to populate [HereticalDiagnosticsSnapshot.sourceBitrateKbps] for lossy codecs.
     */
    val bitrateBps: Int = 0,
    /** The address is `http` or `https`: the extractor's end of data may be a lost connection. */
    private val networkStream: Boolean = false,
    /** The first sample's time, which positions are measured from. */
    private val firstSampleUs: Long = 0L,
    /** The audio track's MIME type. */
    private val mimeType: String = "",
) : SeekablePcmSource {

    /** The catalog's duration of the track, in ms; ≤ 0 when unknown. Set before the first read. */
    var catalogDurationMs: Long = -1L

    /** The time of the last sample fed to the codec, from the first one; after a seek and before a sample, its target. */
    private var lastSampleUs = 0L

    /** The sample bytes fed since [byteBaseUs], the seek target (0 at open). */
    private var bytesFed = 0L
    private var byteBaseUs = 0L

    /** The data ended short of the track: what was decoded is played out, then every read throws. */
    private var cutShort = false

    /**
     * Track duration in milliseconds, probed at [open] time from [MediaFormat.KEY_DURATION].
     *
     * -1 when the container did not expose a duration. Surfaced via [HereticalStreamingSession]
     * → [HereticalMediaSyncProjection] for the seek bar and lock-screen length.
     */
    val probedDurationMs: Long = if (trackDurationUs > 0L) trackDurationUs / 1000L else -1L

    /**
     * Decoded frame ring buffer. Producer: codec output loop inside [readInterleaved].
     * Consumer: [readInterleaved] caller (heretical pacing thread).
     */
    private val ringBuffer = PcmFloatBuffer(
        channelCount = channelCount,
        capacityFrames = DECODE_BUFFER_FRAMES,
    )

    /** True once the extractor has returned all data to the codec (EOS input sent). */
    private var inputExhausted = false

    /** True once the codec has emitted the EOS output buffer. */
    private var outputEos = false

    /** True after [close] has been called. Guards all subsequent calls. */
    @Volatile
    private var isClosed = false

    /**
     * Actual output encoding — resolved on the first [MediaCodec.INFO_OUTPUT_FORMAT_CHANGED].
     * Starts as PCM_16BIT (the safe default for all compressed formats) and may be updated
     * to PCM_FLOAT if the codec's output format declares it.
     */
    private var resolvedEncoding: Int = AudioFormat.ENCODING_PCM_16BIT

    override val isExhausted: Boolean
        get() = (isClosed || outputEos && !cutShort) && ringBuffer.availableFrames == 0

    /**
     * Read up to [requestedFrames] interleaved float32 frames into [target].
     *
     * Drives the codec loop to fill the ring buffer if needed, then drains frames
     * from the ring buffer into [target]. Returns the number of frames actually written.
     *
     * Returns 0 when no data is currently available (starvation) or the source is
     * exhausted. Check [isExhausted] to distinguish the two cases.
     *
     * @throws StreamCutException on a cut stream, once every decoded frame has been returned, except those of a codec
     *   that does not finish within the drain bound; never 0 before it.
     */
    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (isClosed) return 0

        pumpCodec(requestedFrames)
        if (cutShort) {
            var passes = 0
            while (ringBuffer.availableFrames == 0 && !outputEos && passes++ < MAX_CUT_DRAIN_PASSES) pumpCodec(requestedFrames)
            if (ringBuffer.availableFrames == 0) throw StreamCutException()
        }

        return when (val result = ringBuffer.read(target, 0, requestedFrames)) {
            is PcmIngressResult.Read -> result.frames
            is PcmIngressResult.EndOfStream -> 0
            is PcmIngressResult.Closed -> 0
            else -> 0
        }
    }

    /**
     * Drive the codec loop until [ringBuffer] has at least [neededFrames] available
     * or end-of-stream is reached.
     *
     * Feeds extractor data into codec input buffers, then dequeues and converts output
     * buffers. Both sides are pumped in a single pass.
     */
    private fun pumpCodec(neededFrames: Int) {
        if (outputEos || ringBuffer.availableFrames >= neededFrames) return

        val bufferInfo = MediaCodec.BufferInfo()

        if (!inputExhausted) {
            feedInputToCodec()
        }

        // Output pump: dequeue decoded buffers and write to ring.
        // Safety cap to avoid unbounded looping on starvation.
        var iterations = 0
        val maxIterations = 64
        while (!outputEos && ringBuffer.availableFrames < neededFrames && iterations < maxIterations) {
            iterations++
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, CODEC_TIMEOUT_US)
            when {
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val newFormat = codec.outputFormat
                    resolvedEncoding = resolveOutputEncoding(newFormat)
                    Log.d(TAG, "pumpCodec: INFO_OUTPUT_FORMAT_CHANGED — encoding=$resolvedEncoding")
                }
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    // No output available yet; feed more input if possible, then yield.
                    if (!inputExhausted) feedInputToCodec()
                    break
                }
                outputIndex >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outputIndex)
                    if (outBuf != null && bufferInfo.size > 0) {
                        outBuf.position(bufferInfo.offset)
                        outBuf.limit(bufferInfo.offset + bufferInfo.size)
                        writeDecodedToRing(outBuf, bufferInfo.size)
                    }
                    val eos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (eos) {
                        outputEos = true
                        ringBuffer.signalEndOfStream()
                        Log.d(TAG, "pumpCodec: EOS — ring frames remaining=${ringBuffer.availableFrames}")
                        break
                    }
                }
                else -> {
                    // Unexpected negative index — treat as unrecoverable codec error.
                    Log.e(TAG, "pumpCodec: unexpected dequeueOutputBuffer=$outputIndex — stopping decode")
                    outputEos = true
                    ringBuffer.signalEndOfStream()
                    break
                }
            }
        }
    }

    /**
     * Feed available extractor samples into codec input buffers (non-blocking).
     *
     * Queues up to [MAX_FEED_PER_CALL] input buffers per call. Sets [inputExhausted]
     * when the extractor signals end-of-data.
     */
    private fun feedInputToCodec() {
        var fed = 0
        while (!inputExhausted && fed < MAX_FEED_PER_CALL) {
            val inputIndex = codec.dequeueInputBuffer(0L)
            if (inputIndex < 0) break
            fed++

            val inputBuf = codec.getInputBuffer(inputIndex) ?: break
            inputBuf.clear()

            val sampleSize = extractor.readSampleData(inputBuf, 0)
            if (sampleSize < 0) {
                // Extractor has no more data — signal EOS to the codec.
                codec.queueInputBuffer(
                    inputIndex, 0, 0, 0L,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                )
                inputExhausted = true
                cutShort = networkStream &&
                    endsShort(lastSampleUs, trackDurationUs, catalogDurationMs) &&
                    !allBytesArrived(mimeType, bitrateBps, byteBaseUs, bytesFed, trackDurationUs)
                if (cutShort) {
                    Log.w(TAG, "feedInputToCodec: stream cut at ${lastSampleUs}µs of ${trackDurationUs}µs " +
                        "(catalog ${catalogDurationMs}ms)")
                }
                Log.d(TAG, "feedInputToCodec: extractor exhausted — EOS queued to codec")
            } else {
                val pts = extractor.sampleTime
                lastSampleUs = pts - firstSampleUs
                bytesFed += sampleSize
                codec.queueInputBuffer(inputIndex, 0, sampleSize, pts, 0)
                extractor.advance()
            }
        }
    }

    /**
     * Convert decoded [ByteBuffer] data to float32 and write into [ringBuffer].
     *
     * Handles PCM_16BIT (S16_LE short → float32) and PCM_FLOAT (direct copy).
     * MediaCodec output is always little-endian on Android.
     */
    private fun writeDecodedToRing(buf: ByteBuffer, byteCount: Int) {
        buf.order(ByteOrder.LITTLE_ENDIAN)

        when (resolvedEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val floatCount = byteCount / 4
                val frameCount = floatCount / channelCount
                if (frameCount <= 0) return

                val floats = FloatArray(floatCount)
                buf.asFloatBuffer().get(floats, 0, floatCount)
                writeFloatsToRing(floats, frameCount)
            }
            else -> {
                // PCM_16BIT — the universal fallback for compressed decoders.
                val shortCount = byteCount / 2
                val frameCount = shortCount / channelCount
                if (frameCount <= 0) return

                val shorts = ShortArray(shortCount)
                buf.asShortBuffer().get(shorts, 0, shortCount)

                val floats = FloatArray(shortCount)
                for (i in 0 until shortCount) {
                    floats[i] = shorts[i] / S16_DIVISOR
                }
                writeFloatsToRing(floats, frameCount)
            }
        }
    }

    /**
     * Write [frameCount] interleaved frames from [floats] into [ringBuffer].
     *
     * The ring buffer has [DECODE_BUFFER_FRAMES] capacity. A codec output buffer is
     * typically 1024–4096 frames, well within capacity. Brief back-pressure is handled
     * by a bounded retry with [Thread.yield]; frames are dropped only after [MAX_RING_RETRIES]
     * failed attempts (avoids a deadlock if the consumer thread is also blocked here).
     */
    private fun writeFloatsToRing(floats: FloatArray, frameCount: Int) {
        var written = 0
        var retries = 0
        while (written < frameCount && retries < MAX_RING_RETRIES) {
            val result = ringBuffer.write(floats, written * channelCount, frameCount - written)
            when (result) {
                is PcmIngressResult.Wrote -> written += result.frames
                is PcmIngressResult.BufferFull -> {
                    retries++
                    Thread.yield()
                }
                else -> break
            }
        }
        if (written < frameCount) {
            Log.w(TAG, "writeFloatsToRing: dropped ${frameCount - written} frames " +
                "(ring full after $retries retries)")
        }
    }

    /**
     * Resolve the actual PCM output encoding from the codec output [MediaFormat].
     *
     * Called on [MediaCodec.INFO_OUTPUT_FORMAT_CHANGED]. Returns [AudioFormat.ENCODING_PCM_16BIT]
     * when [MediaFormat.KEY_PCM_ENCODING] is absent (typical for all compressed codecs).
     */
    private fun resolveOutputEncoding(format: MediaFormat): Int {
        if (!format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            return AudioFormat.ENCODING_PCM_16BIT
        }
        return when (val enc = format.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
            AudioFormat.ENCODING_PCM_FLOAT -> {
                Log.d(TAG, "resolveOutputEncoding: codec produces PCM_FLOAT")
                AudioFormat.ENCODING_PCM_FLOAT
            }
            AudioFormat.ENCODING_PCM_16BIT -> {
                Log.d(TAG, "resolveOutputEncoding: codec produces PCM_16BIT")
                AudioFormat.ENCODING_PCM_16BIT
            }
            else -> {
                Log.w(TAG, "resolveOutputEncoding: unknown encoding=$enc — defaulting to PCM_16BIT")
                AudioFormat.ENCODING_PCM_16BIT
            }
        }
    }

    /**
     * Seek to [framePosition] (0-based PCM frames, best-effort).
     *
     * Converts to microseconds and calls [MediaExtractor.seekTo] with
     * [MediaExtractor.SEEK_TO_PREVIOUS_SYNC]. Flushes the codec and resets the ring
     * buffer so subsequent [readInterleaved] calls produce data from the new position.
     *
     * Accuracy is format-dependent: sample-accurate for FLAC/WAV; I-frame-aligned for
     * MP3/AAC (may start a few frames before [framePosition]).
     */
    override fun seekTo(framePosition: Long) {
        if (isClosed) return
        val seekTimeUs = if (sampleRateHz > 0) {
            (framePosition * 1_000_000L) / sampleRateHz
        } else 0L
        Log.d(TAG, "seekTo: framePosition=$framePosition → seekTimeUs=${seekTimeUs}µs")

        extractor.seekTo(seekTimeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()
        ringBuffer.resetForSeek()
        inputExhausted = false
        outputEos = false
        cutShort = false
        lastSampleUs = seekTimeUs
        byteBaseUs = seekTimeUs
        bytesFed = 0L
    }

    /**
     * Release [MediaCodec] and [MediaExtractor] resources. Idempotent.
     *
     * Called from the pacing thread's `finally` block via [HereticalPcmSource.close] →
     * [PcmFloatSource.close]. Safe to call more than once.
     */
    override fun close() {
        if (isClosed) return
        isClosed = true
        try { codec.stop() } catch (e: Exception) {
            Log.w(TAG, "close: codec.stop() threw (benign on already-stopped)", e)
        }
        try { codec.release() } catch (e: Exception) {
            Log.w(TAG, "close: codec.release() threw", e)
        }
        try { extractor.release() } catch (e: Exception) {
            Log.w(TAG, "close: extractor.release() threw", e)
        }
        ringBuffer.close()
        Log.d(TAG, "close: resources released")
    }

    internal companion object {
        private const val TAG = "MediaExtractorPcmSource"

        /**
         * Map an audio MIME type to a listener-friendly codec label.
         *
         * All comparisons are lower-case. Unknown MIMEs default to "PCM" — this is the
         * correct surface for a genuine raw-PCM source (audio/raw) and also serves as a
         * safe fallback for any MIME the mapping does not recognise (not a raw MIME leak).
         *
         * MIRRORED-AT: SourceMetadataFactory.codecNameFromMime — Law SR6
         * (declared divergences: WMA superset, clean else → "PCM" not raw MIME)
         */
        internal fun mimeToCodecLabel(mime: String): String = when (mime.lowercase()) {
            "audio/flac", "audio/x-flac"          -> "FLAC"
            "audio/mpeg", "audio/mp3"             -> "MP3"
            "audio/mp4a-latm", "audio/aac"        -> "AAC"
            "audio/x-aiff", "audio/aiff"          -> "AIFF"
            "audio/raw"                           -> "PCM"
            "audio/wav", "audio/x-wav"            -> "WAV"
            "audio/opus"                          -> "Opus"
            "audio/ogg"                           -> "OGG"        // honest container: codec uninspected
            "audio/vorbis"                        -> "Vorbis"     // explicit codec MIME → canonical name
            "audio/x-wavpack"                     -> "WavPack"
            "audio/alac"                          -> "ALAC"
            "audio/wma", "audio/x-ms-wma"        -> "WMA"        // superset: covenant lacks this entry
            "audio/ac3"                           -> "AC-3"
            "audio/eac3"                          -> "E-AC-3"
            "audio/vnd.dts"                       -> "DTS"
            "audio/vnd.dts.hd"                    -> "DTS-HD"
            "audio/true-hd"                       -> "TrueHD"
            "audio/x-mlp"                         -> "MLP"
            else                                -> "PCM" // safe fallback (not raw MIME — honest unknown)
        }

        /** Ring-buffer capacity in frames. 8192 frames ≈ 170 ms at 48 kHz stereo. */
        private const val DECODE_BUFFER_FRAMES = 8192

        /**
         * The least a stream's data must end short of both durations to count as cut, and how near the extractor's duration
         * MPEG bytes fed must reach to count as all arrived.
         */
        private const val CUT_MARGIN_US = 5_000_000L

        /** A cut stream's codec is waited on for at most this many passes to give its remaining frames. */
        private const val MAX_CUT_DRAIN_PASSES = 200

        /**
         * True when [lastUs] is short of both durations by more than the margin; false when either is unknown. The margin
         * is [CUT_MARGIN_US] or 2% of the extractor's duration, the larger: an MP3's seek table gives positions in 1/256 of
         * the file, so after a seek the sample times can be off by a fraction of the length.
         */
        internal fun endsShort(lastUs: Long, extractorDurationUs: Long, catalogDurationMs: Long): Boolean {
            val margin = maxOf(CUT_MARGIN_US, extractorDurationUs / 50L)
            return extractorDurationUs > 0L && catalogDurationMs > 0L &&
                extractorDurationUs - lastUs > margin &&
                catalogDurationMs * 1000L - lastUs > margin
        }

        /** The position [bytes] past [baseUs] at a constant [bitrateBps] (> 0); the product is split so it cannot overflow. */
        internal fun bytePositionUs(baseUs: Long, bytes: Long, bitrateBps: Int): Long =
            baseUs + bytes / bitrateBps * 8_000_000L + bytes % bitrateBps * 8_000_000L / bitrateBps

        /**
         * MPEG audio without a length header has its duration estimated from its byte count and one bitrate, so a whole
         * file can end short of it in time. True when the bytes fed reach that duration within the margin, on either
         * side: with a header the duration is exact and the byte position unrelated to it, so passing it proves nothing.
         */
        internal fun allBytesArrived(
            mimeType: String,
            bitrateBps: Int,
            baseUs: Long,
            bytes: Long,
            extractorDurationUs: Long,
        ): Boolean =
            mimeType.startsWith("audio/mpeg", ignoreCase = true) && bitrateBps > 0 && extractorDurationUs > 0L &&
                abs(bytePositionUs(baseUs, bytes, bitrateBps) - extractorDurationUs) <= CUT_MARGIN_US

        /** Codec dequeue timeout in microseconds (non-blocking output side). */
        private const val CODEC_TIMEOUT_US = 10_000L

        /** S16→float divisor. */
        private const val S16_DIVISOR = 32768.0f

        /** Maximum codec input buffers fed per [feedInputToCodec] call. */
        private const val MAX_FEED_PER_CALL = 8

        /** Maximum ring-write retries before dropping frames. */
        private const val MAX_RING_RETRIES = 8

        /**
         * Open and configure a [MediaExtractorPcmSource] for [uri].
         *
         * Selects the first audio track, creates a [MediaCodec] decoder for its MIME type,
         * and starts the codec. Returns null on any failure (no audio track, unsupported
         * codec, I/O error, bad URI) so callers can fall through to a rejection path.
         *
         * [MediaFormat.KEY_PCM_ENCODING] is not read here because the output format may
         * not be finalised until the first [MediaCodec.INFO_OUTPUT_FORMAT_CHANGED] event
         * in the decode loop. The resolved encoding defaults to PCM_16BIT and is updated
         * lazily inside [pumpCodec].
         *
         * @param context Application context for [MediaExtractor.setDataSource].
         * @param uri Content URI string (content:// or file://).
         * @return Configured, started source, or null on failure.
         */
        internal fun open(context: Context, uri: String): MediaExtractorPcmSource? {
            return try {
                val extractor = MediaExtractor()
                extractor.setDataSource(context, Uri.parse(uri), null)

                val trackIndex = (0 until extractor.trackCount).firstOrNull { i ->
                    extractor.getTrackFormat(i)
                        .getString(MediaFormat.KEY_MIME)
                        ?.startsWith("audio/") == true
                }
                if (trackIndex == null) {
                    Log.w(TAG, "open: no audio track found — uri=$uri trackCount=${extractor.trackCount}")
                    extractor.release()
                    return null
                }

                extractor.selectTrack(trackIndex)
                val firstSampleUs = extractor.sampleTime.coerceAtLeast(0L)
                val format = extractor.getTrackFormat(trackIndex)

                val mime = format.getString(MediaFormat.KEY_MIME) ?: run {
                    Log.w(TAG, "open: audio track MIME is null — uri=$uri")
                    extractor.release()
                    return null
                }

                val sampleRateHz = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                    format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                else 44100

                val channelCount = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                    format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                else 2

                // Source bit depth from the container format (FLAC honours this; compressed
                // codecs typically leave this absent). KEY_BIT_DEPTH_PER_CHANNEL is API 31+;
                // use the raw string key so we can safely probe it on minSdk 29 without a
                // compile-time reference to the API 31 constant.
                //
                // Split TRUTH from STRIDE. reportedBitDepth is the
                // honest witness — null when the key is absent. sourceBitDepth keeps the `16`
                // stride default for the float-pipeline buffer geometry (sourceBytesPerSample);
                // it is NOT fed to the truth gate. A fabricated 16 must never reach forMediaCodec,
                // because the SR5 `> 0` gate cannot distinguish it from a real 16-bit source.
                val bitDepthKey = "bit-depth-per-channel"
                val reportedBitDepth: Int? = if (format.containsKey(bitDepthKey))
                    format.getInteger(bitDepthKey)
                else null
                val sourceBitDepth = reportedBitDepth ?: 16 // stride-safe default; NOT source truth

                // Probe track duration from the container format.
                // KEY_DURATION is present for FLAC, WAV, AAC, MP3, ALAC, OGG/Vorbis; absent
                // for live streams or malformed files. Value is in microseconds (MediaFormat
                // convention). -1L signals "unknown" to callers.
                val trackDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                    format.getLong(MediaFormat.KEY_DURATION)
                else -1L

                // Container-level bitrate for lossy truth confession.
                // MediaFormat.KEY_BIT_RATE = "bitrate" — present for MP3, AAC, Vorbis, Opus;
                // absent for FLAC, WAV, and some VBR files (0 is the safe sentinel for "absent").
                val bitrateBps = if (format.containsKey(MediaFormat.KEY_BIT_RATE))
                    format.getInteger(MediaFormat.KEY_BIT_RATE)
                else 0

                val codec = try {
                    MediaCodec.createDecoderByType(mime)
                } catch (e: Exception) {
                    Log.e(TAG, "open: no platform decoder for mime=$mime — uri=$uri", e)
                    extractor.release()
                    return null
                }

                codec.configure(format, null, null, 0)
                codec.start()

                // Map MIME → listener-friendly codec label for diagnostics snapshot.
                val codecLabel = mimeToCodecLabel(mime)

                Log.d(TAG, "open: OK — uri=$uri mime=$mime codecLabel=$codecLabel " +
                    "sampleRate=$sampleRateHz channels=$channelCount sourceBits=$sourceBitDepth " +
                    "bitrateBps=$bitrateBps durationUs=$trackDurationUs")

                MediaExtractorPcmSource(
                    sampleRateHz = sampleRateHz,
                    channelCount = channelCount,
                    sourceBitDepth = sourceBitDepth,
                    reportedBitDepth = reportedBitDepth, // honest null when absent
                    extractor = extractor,
                    codec = codec,
                    trackDurationUs = trackDurationUs,
                    sourceCodecLabel = codecLabel,
                    bitrateBps = bitrateBps,
                    networkStream = uri.startsWith("http", ignoreCase = true),
                    firstSampleUs = firstSampleUs,
                    mimeType = mime,
                )
            } catch (e: Exception) {
                Log.e(TAG, "open: failed — uri=$uri", e)
                null
            }
        }
    }
}
