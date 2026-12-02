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

package com.voxmachinaaudio.player.audio.dsd

import android.util.Log
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import java.io.IOException

/**
 * HTTP/HTTPS-backed [DsdByteReader] for network DSD sources.
 *
 * Wraps a [NetworkInputStream] as a forward-streaming DSD byte source. Implements the
 * same read contract as [DsdByteSource] but without seek support ([isSeekable] = false).
 *
 * Does NOT route through [DsdStreamUtils.openDsdByteSource] (which uses
 * `streamFactory()!!` — incompatible with typed HTTP failure surfacing).
 * Constructed directly from [buildDsdStreamPayload] on the HTTP path.
 *
 * `isSeekable = false`. In-track seek
 * over network DSD requires a Range-request-capable byte source — deferred to the
 * follow-up work. `seekTo` is a no-op that returns the
 * requested offset (precedent: [GeneratedDsdSilenceSource.seekTo]).
 *
 * **Positioning — read-from-zero self-witness, fully consulted:**
 * [openAndPosition] does not
 * seek the render connection to a `dataOffset` a SIBLING probe connection parsed
 * and handed over (seek-and-trust — a self-witness violation: a server that
 * transcoded DSD→PCM behind a DSD-advertised catalog entry would be seeked past
 * its own absent DSD header straight into decoded PCM bytes, unwitnessed, and fed
 * to the decimator). Instead it runs the SAME forward-only container parser
 * ([DsfContainerParser.parse] / [DffContainerParser.locateDataChunk]) the header
 * probe uses, DIRECTLY against this render connection's own delivered bytes, from
 * byte 0.
 *
 * **The render's own parse result is CONSULTED, not merely run-and-discarded.**
 * The classifying probe MUST run pre-open — regime selection (Native/DoP/PCM)
 * needs `dsdRate` before the render pipeline is built, so the session is already
 * committed to the probe-classified shape by the time this function runs. The
 * lawful closure is therefore: **the probe classifies; the render witnesses and
 * confirms-or-refuses.** [openAndPosition] compares the render's freshly-parsed
 * `channelCount`/`sampleRateHz`/`dataSize` against the SAME fields on [streamInfo]
 * (the classification basis) — a genuine second GET from a load-balanced or
 * flaky server that returns a structurally DIFFERENT DSD stream (different
 * channel count, different data boundary) is caught here, not silently
 * de-interleaved with the wrong channel count or read past its true data
 * boundary into trailing metadata. On ANY contradiction, [openAndPosition] throws
 * [DsdSelfWitnessRefusedException] — the render delivered a DSD structure
 * inconsistent with what was classified, refused, never silently mis-decoded. On
 * a match (the overwhelming common case — normal servers deliver identical bytes
 * on both connections), [openAndPosition] proceeds exactly as before this cure.
 *
 * A parse failure (container magic mismatch, malformed structure) is the
 * self-witness's OTHER tooth, unchanged by this cure: [openAndPosition] throws
 * [DsdSelfWitnessRefusedException] rather than seeking past it — the caller
 * routes this into the same typed
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected]
 * refusal wired at every other door. A successful parse has ALREADY consumed
 * exactly the header bytes the old seek targeted (both parsers stop the instant the
 * data-chunk header is read — see [DffContainerParser.locateDataChunk]'s KDoc), so the
 * stream is positioned correctly at `dataOffset` with ZERO extra I/O — cheaper than the
 * seek it replaces, and genuinely self-witnessing: **no fidelity
 * verdict is inherited from the probe connection that produced [streamInfo]** — the
 * render's own bytes, both their container magic AND their structural parameters, are
 * what adjudicate admission.
 *
 * (Considered and declined: comparing `dataOffset` itself. Unlike `channelCount`/
 * `sampleRateHz`/`dataSize` — all three flow directly into the constructed
 * [HttpDsdByteSource]'s de-interleaving/boundary behavior via [streamInfo] — the
 * render's `dataOffset` is never adopted from [streamInfo] at all: this function's
 * own forward parse positions the stream unconditionally, so there is no
 * "trust `streamInfo.dataOffset`" pathway left open to close. Comparing it would
 * add a field with no corresponding admitted-trust hazard.)
 *
 * A raw [IOException] during the forward read (transport fault, not a witnessed
 * contradiction) still yields a null return, preserving the prior positioning-failure
 * contract for genuine network faults.
 *
 * **Read contract**: [readBytes] reads from the HTTP response body via the wrapped
 * [NetworkInputStream], producing de-interleaved per-channel output identical to
 * [DsdByteSource]. TCP delivers bytes in order; no buffering artifacts can flip bytes.
 *
 * **Close contract**: [close] delegates to [NetworkInputStream.close], which calls
 * [okhttp3.Call.cancel] — unblocking any thread blocked in [readBytes] within
 * OkHttp's cancellable window (not the 30 s readTimeout floor).
 *
 */
internal class HttpDsdByteSource(
    private val networkStream: NetworkInputStream,
    private val streamInfo: DsdStreamInfo,
) : DsdByteReader {

    companion object {
        private const val TAG = "HttpDsdByteSource"

        /**
         * Open and position an [HttpDsdByteSource] for the given [streamInfo].
         *
         * Read-from-zero self-witness (see class KDoc "Positioning" section):
         * runs [DsfContainerParser.parse] or [DffContainerParser.locateDataChunk]
         * directly against [networkStream] from byte 0 — [streamInfo.interleaveMode]
         * selects which (DSF's [DsdInterleaveMode.BLOCK_PER_CHANNEL] default vs DFF's
         * explicit [DsdInterleaveMode.BYTE_INTERLEAVED] — the same discriminator
         * [DsfContainerParser.DsfMetadata.toStreamInfo]/[DffContainerParser.DffMetadata.toStreamInfo]
         * already stamp). This selection is a structural label (which parser
         * algorithm to run), not a trust of delivered content — the actual witness is
         * TWO-FOLD: whether that parser's own magic/structure check
         * SUCCEEDS against the bytes the render connection itself delivered, AND
         * (once it succeeds) whether the render's own parsed `channelCount`/
         * `sampleRateHz`/`dataSize` MATCH [streamInfo]'s — the classification basis
         * that already committed the session/regime. A successful, matching parse
         * leaves the stream positioned exactly at `dataOffset` with no further
         * action needed.
         *
         * @param networkStream Already-opened [NetworkInputStream] positioned at byte 0.
         * @param streamInfo DSD stream metadata (interleaveMode selects the parser;
         *   channelCount/sampleRateHz/dataSize are the classification basis the
         *   render's own parse is compared against — see class KDoc "Positioning"
         *   section; dataOffset is carried through unchanged but not itself compared,
         *   per that section's rationale).
         * @return A positioned [HttpDsdByteSource], or null on a transport-level
         *   positioning failure ([IOException] during the forward read — not a
         *   witnessed contradiction).
         * @throws DsdSelfWitnessRefusedException if the render connection's own
         *   delivered bytes do not conform to the expected DSD container (a witnessed
         *   transcode or corrupt/spoofed stream), OR if they conform but their
         *   structural parameters contradict [streamInfo] (a divergent render
         *   connection — e.g. a load-balanced/flaky server delivering a
         *   different-shaped stream on the second GET) — callers MUST route either
         *   case into
         *   [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected],
         *   never feed the decimator, and never treat it as a generic transport failure.
         */
        fun openAndPosition(
            networkStream: NetworkInputStream,
            streamInfo: DsdStreamInfo,
        ): HttpDsdByteSource? {
            val isDsf = streamInfo.interleaveMode == DsdInterleaveMode.BLOCK_PER_CHANNEL
            val advertisedContainer = if (isDsf) "audio/dsf" else "audio/dff"

            // The parse's own return value is CONSULTED below — never
            // discarded. This try/catch wraps ONLY the parse call; the compare-and-refuse
            // step runs OUTSIDE it (its DsdSelfWitnessRefusedException, itself an
            // IOException subtype, would otherwise be misrouted into the generic
            // `catch (e: IOException)` transport-fault branch below and returned as a
            // silent null instead of propagating as the typed refusal it is).
            val witnessedChannelCount: Int
            val witnessedSampleRateHz: Long
            val witnessedDataSize: Long
            try {
                if (isDsf) {
                    val observed = DsfContainerParser.parse(networkStream)
                    witnessedChannelCount = observed.channelCount
                    witnessedSampleRateHz = observed.sampleRateHz
                    witnessedDataSize = observed.dataSize
                } else {
                    val observed = DffContainerParser.locateDataChunk(networkStream)
                    witnessedChannelCount = observed.channelCount
                    witnessedSampleRateHz = observed.sampleRateHz
                    witnessedDataSize = observed.dataSize
                }
            } catch (e: DsfParseException) {
                Log.w(TAG, "HTTP DSD: self-witness refused — delivered bytes did not conform to DSF: ${e.message}")
                networkStream.close()
                throw DsdSelfWitnessRefusedException(
                    advertised = advertisedContainer,
                    observed = e.message ?: "malformed or non-DSF bytes",
                )
            } catch (e: DffParseException) {
                Log.w(TAG, "HTTP DSD: self-witness refused — delivered bytes did not conform to DFF: ${e.message}")
                networkStream.close()
                throw DsdSelfWitnessRefusedException(
                    advertised = advertisedContainer,
                    observed = e.message ?: "malformed or non-DFF bytes",
                )
            } catch (e: IOException) {
                // Transport fault during the forward read — not a witnessed
                // contradiction. Preserves the prior seek-failure null-return contract.
                Log.w(TAG, "HTTP DSD: self-witness read failed (transport error): ${e.message}")
                networkStream.close()
                return null
            }

            // Compare-and-refuse. The render's own structurally-parsed
            // channelCount/sampleRateHz/dataSize must match the classification basis
            // (streamInfo) that already committed the session/regime — see class KDoc
            // "Positioning" section. A DFF whose PROP preceded its data chunk (the
            // universal real-world ordering — see [DffContainerParser.locateDataChunk]
            // "Ordering" note) yields real witnessed values here; an ordering-defying
            // file yields 0/0L, which mismatches any non-zero classified value and
            // refuses (fail-closed, never a silent unwitnessed admission).
            val mismatches = buildList {
                if (witnessedChannelCount != streamInfo.channelCount) {
                    add("channelCount: classified=${streamInfo.channelCount} render=$witnessedChannelCount")
                }
                if (witnessedSampleRateHz != streamInfo.sampleRateHz) {
                    add("sampleRateHz: classified=${streamInfo.sampleRateHz} render=$witnessedSampleRateHz")
                }
                if (witnessedDataSize != streamInfo.dataSize) {
                    add("dataSize: classified=${streamInfo.dataSize} render=$witnessedDataSize")
                }
            }
            if (mismatches.isNotEmpty()) {
                val detail = mismatches.joinToString("; ")
                Log.w(TAG, "HTTP DSD: self-witness refused — render connection's structural parameters contradict classification: $detail")
                networkStream.close()
                throw DsdSelfWitnessRefusedException(
                    advertised = advertisedContainer,
                    observed = detail,
                )
            }

            return HttpDsdByteSource(networkStream, streamInfo)
        }
    }

    override val channelCount: Int = streamInfo.channelCount
    override val dsdRateHz: Long = streamInfo.sampleRateHz
    override val dsdRate: DsdRate? = streamInfo.dsdRate

    private val interleaveMode = streamInfo.interleaveMode
    private val blockSize = streamInfo.blockSizePerChannel
    private val dataSize = streamInfo.dataSize

    /** Network DSD sources are forward-only. */
    override val isSeekable: Boolean get() = false

    // Per-channel byte queues — identical de-interleaving logic to DsdByteSource.
    private val initialQueueSize = when (interleaveMode) {
        DsdInterleaveMode.BLOCK_PER_CHANNEL -> maxOf(blockSize * 2, 8192)
        DsdInterleaveMode.BYTE_INTERLEAVED -> 8192
    }
    private val channelQueues = Array(channelCount) { ByteArray(initialQueueSize) }
    private val channelQueueLen = IntArray(channelCount)
    private val channelQueuePos = IntArray(channelCount)

    private val readChunkSize = when (interleaveMode) {
        DsdInterleaveMode.BLOCK_PER_CHANNEL -> blockSize * channelCount
        DsdInterleaveMode.BYTE_INTERLEAVED -> 4096 * channelCount
    }
    private val readBuffer = ByteArray(readChunkSize)

    /** Remaining DSD payload bytes before trailing container metadata. */
    private var remainingDataBytes: Long = if (dataSize > 0) dataSize else Long.MAX_VALUE

    private var _isExhausted = false
    override val isExhausted: Boolean get() = _isExhausted

    /**
     * Read raw DSD bytes into a de-interleaved output buffer.
     *
     * Output layout: [ch0 bytes][ch1 bytes]...[chN bytes].
     * Byte-shape identical to [DsdByteSource.readBytes].
     *
     * Blocks on network I/O until data arrives or EOF. On network error ([IOException]),
     * marks the source as exhausted and returns 0 — the pacing loop treats exhaustion
     * as end-of-track.
     */
    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        if (_isExhausted) return 0

        if (!ensureChannelData(bytesPerChannel)) {
            val available = (0 until channelCount).minOf { ch ->
                channelQueueLen[ch] - channelQueuePos[ch]
            }
            if (available <= 0) {
                _isExhausted = true
                return 0
            }
            return drainChannels(output, available)
        }

        return drainChannels(output, bytesPerChannel)
    }

    private fun drainChannels(output: ByteArray, bytesPerChannel: Int): Int {
        for (ch in 0 until channelCount) {
            System.arraycopy(
                channelQueues[ch], channelQueuePos[ch],
                output, ch * bytesPerChannel,
                bytesPerChannel,
            )
            channelQueuePos[ch] += bytesPerChannel
        }
        return bytesPerChannel
    }

    private fun ensureChannelData(bytesPerChannel: Int): Boolean {
        while (true) {
            val allSufficient = (0 until channelCount).all { ch ->
                channelQueueLen[ch] - channelQueuePos[ch] >= bytesPerChannel
            }
            if (allSufficient) return true

            // Compact queues
            for (ch in 0 until channelCount) {
                val remaining = channelQueueLen[ch] - channelQueuePos[ch]
                if (remaining > 0 && channelQueuePos[ch] > 0) {
                    System.arraycopy(channelQueues[ch], channelQueuePos[ch], channelQueues[ch], 0, remaining)
                }
                channelQueueLen[ch] = remaining
                channelQueuePos[ch] = 0
            }

            val maxRead = minOf(readChunkSize.toLong(), remainingDataBytes).toInt()
            if (maxRead <= 0) return false

            var totalRead = 0
            try {
                while (totalRead < maxRead) {
                    val n = networkStream.read(readBuffer, totalRead, maxRead - totalRead)
                    if (n < 0) break
                    totalRead += n
                }
            } catch (e: IOException) {
                // Network failure during read — treat as exhaustion so the pacing
                // loop terminates cleanly. Log for diagnostics.
                Log.w(TAG, "HTTP DSD: read IOException (stream closed or network error): ${e.message}")
                _isExhausted = true
                return false
            }

            if (totalRead == 0) return false
            remainingDataBytes -= totalRead

            when (interleaveMode) {
                DsdInterleaveMode.BLOCK_PER_CHANNEL -> distributeBlockInterleaved(totalRead)
                DsdInterleaveMode.BYTE_INTERLEAVED -> distributeByteInterleaved(totalRead)
            }
        }
    }

    /**
     * DSF: data is laid out as repeating block groups [ch0_block][ch1_block]...
     * Identical logic to [DsdByteSource.distributeBlockInterleaved].
     */
    private fun distributeBlockInterleaved(totalRead: Int) {
        val blockGroupSize = blockSize * channelCount
        val completeGroups = totalRead / blockGroupSize

        for (group in 0 until completeGroups) {
            val groupOffset = group * blockGroupSize
            for (ch in 0 until channelCount) {
                val srcOffset = groupOffset + ch * blockSize
                ensureQueueCapacity(ch, blockSize)
                System.arraycopy(readBuffer, srcOffset, channelQueues[ch], channelQueueLen[ch], blockSize)
                channelQueueLen[ch] += blockSize
            }
        }

        val remainderOffset = completeGroups * blockGroupSize
        val remainderBytes = totalRead - remainderOffset
        if (remainderBytes > 0) {
            val completeBlocksInRemainder = remainderBytes / blockSize
            for (ch in 0 until minOf(completeBlocksInRemainder, channelCount)) {
                val srcOffset = remainderOffset + ch * blockSize
                ensureQueueCapacity(ch, blockSize)
                System.arraycopy(readBuffer, srcOffset, channelQueues[ch], channelQueueLen[ch], blockSize)
                channelQueueLen[ch] += blockSize
            }
        }
    }

    /** DFF: [ch0_b0][ch1_b0][ch0_b1][ch1_b1]... — channels alternate per byte. */
    private fun distributeByteInterleaved(totalRead: Int) {
        val completeBytes = (totalRead / channelCount) * channelCount
        val bytesPerChannel = completeBytes / channelCount
        for (ch in 0 until channelCount) {
            ensureQueueCapacity(ch, bytesPerChannel)
        }
        for (i in 0 until completeBytes) {
            val ch = i % channelCount
            channelQueues[ch][channelQueueLen[ch]++] = readBuffer[i]
        }
    }

    private fun ensureQueueCapacity(ch: Int, additionalBytes: Int) {
        val needed = channelQueueLen[ch] + additionalBytes
        if (needed > channelQueues[ch].size) {
            channelQueues[ch] = channelQueues[ch].copyOf(needed * 2)
        }
    }

    /**
     * No-op seek for forward-only network DSD sources.
     *
     * Returns the requested offset unchanged. In-track seek over network DSD
     * requires a Range-request-capable implementation — deferred to the
     * follow-up work.
     *
     * Precedent: [GeneratedDsdSilenceSource.seekTo] returns its argument unchanged.
     */
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long = dsdByteOffsetPerChannel

    /**
     * Close the underlying [NetworkInputStream], which calls [okhttp3.Call.cancel].
     *
     * Idempotent per [NetworkInputStream.close] contract. Unblocks any thread
     * blocked in [readBytes] within OkHttp's cancellable window.
     */
    override fun close() {
        networkStream.close()
    }

    /**
     * Cooperative cancellation of a read in flight: for a network source the only lever that unblocks a blocked
     * [readBytes] is the call cancel, which [close] performs. A cancelled source is finished (its reads then fail and it
     * reports exhausted); the prewarm guard's cancel closes a stalled first-chunk pre-read through [close].
     */
    override fun cancel() {
        networkStream.close()
    }
}

/**
 * Thrown by [HttpDsdByteSource.openAndPosition] when the read-from-zero
 * self-witness's forward container parse fails against the render connection's own
 * delivered bytes — the server did not deliver bytes conforming to the DSD container
 * the track was expected to serve (a witnessed transcode, or a corrupt/spoofed
 * stream). Distinct from a plain `null` return (reserved for genuine transport-level
 * [IOException]s during the forward read, mirroring the prior seek-failure contract)
 * so callers can route this specific failure through
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected]
 * rather than the generic `NetworkError` path — never feeding the decimator on this
 * branch.
 *
 * @param advertised Short MIME-shaped label of the expected container (`"audio/dsf"`
 *   or `"audio/dff"`), fed to [ProbeFailureReason.TranscodingRejected]'s `advertised`
 *   field.
 * @param observed The parse failure's own detail message — the witness evidence.
 *
 */
internal class DsdSelfWitnessRefusedException(
    val advertised: String,
    val observed: String,
) : IOException("DSD self-witness refused: advertised=$advertised observed=$observed")
