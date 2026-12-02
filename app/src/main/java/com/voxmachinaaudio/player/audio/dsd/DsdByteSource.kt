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

import java.io.InputStream

/**
 * Raw DSD byte source for DSD Native and DoP transport.
 *
 * Reads DSD bytes from a container stream (DSF or DFF via [DsdStreamInfo])
 * and provides chunked byte reads. Callers always receive de-interleaved
 * per-channel-sequential data regardless of the container's interleave mode.
 *
 * Handles both:
 * - [DsdInterleaveMode.BLOCK_PER_CHANNEL] (DSF): [ch0_block][ch1_block] repeating
 * - [DsdInterleaveMode.BYTE_INTERLEAVED] (DFF): [ch0_b0][ch1_b0][ch0_b1][ch1_b1]...
 *
 * Respects [DsdStreamInfo.dataSize] to avoid consuming trailing metadata
 * (e.g., ID3 tags appended after the DSD data chunk).
 *
 * No decoding, no conversion — raw 1-bit DSD bitstream pass-through. The
 * "no decoding" assertion is scoped to this base class only
 * introduces `WavpackDecodingDsdByteSource` as a subclass that performs native
 * WavPack-DSD decoding before emitting raw DSD bytes per the base contract.
 *
 * **Defense-in-depth: WVDSD invariant.** Construction
 * of this base class with a compressed-DSD [DsdStreamInfo] is doctrinally forbidden
 * (compressed sources must route through a `compressionType`-aware subclass via
 * `SessionCreationDispatcher.acquireDsdByteSource`). The `init` block throws an
 * `IllegalArgumentException` (via `require`) when the **actual runtime class** is
 * exactly `DsdByteSource` AND `streamInfo.compressionType.trimEnd() != "DSD"` —
 * crash-loud, never silent corruption. Subclasses (e.g. the
 * `WavpackDecodingDsdByteSource`) bypass via `this::class != DsdByteSource::class`
 * because the subclass IS the dispatch-aware consumer; the base-class invariant is
 * scoped to direct base-class construction only. This pattern is standard Kotlin —
 * `init` blocks cannot be skipped, so the predicate gates the runtime check.
 *
 * **Subclass contract** — subclasses constructing with `streamFactory=null` and a placeholder
 * `InputStream` MUST override both `readBytes` and `seekTo` because the base-class
 * implementations will be wired to the placeholder. The base-class `channelQueues` /
 * `readBuffer` allocations are then unused but harmless. `WavpackDecodingDsdByteSource`
 * follows this pattern.
 *
 * Charter Law I.3: no transform needed.
 */
open class DsdByteSource(
    private val streamFactory: (() -> InputStream)?,
    private var stream: InputStream,
    private val streamInfo: DsdStreamInfo,
) : DsdByteReader {

    init {
        // Defense-in-depth. Raw DSD only. Compressed-DSD
        // (WVDSD, DST) sources MUST route through their dispatch-aware
        // subclass. This guard fires loud rather than producing garbage audio
        // if a caller hands the base class a WavPack-DSD or DST stream info.
        //
        // Scoped to direct construction of the base class (this::class ==
        // DsdByteSource::class). Subclasses bypass — they ARE the dispatch-aware
        // consumer (WavpackDecodingDsdByteSource performs native decode then
        // emits raw DSD bytes via the base contract). Subclasses must still call
        // super(...) with a streamInfo whose compressionType field is whatever
        // the upstream probe produced; the runtime predicate is what gates the
        // require. (`init` blocks cannot be conditionally skipped in Kotlin —
        // the predicate is the only correct shape.)
        if (this::class == DsdByteSource::class) {
            require(streamInfo.compressionType.trimEnd() == "DSD") {
                "DsdByteSource is the raw-DSD base class; compressionType=" +
                    "'${streamInfo.compressionType}' (compressed-DSD) must route via " +
                    "SessionCreationDispatcher.acquireDsdByteSource, not direct construction."
            }
            // Container-shape
            // cross-check. Closes the discriminator-corruption seam: a DB hand-edit,
            // encoder bug, or migration-race could declare `compressionType="DSD "`
            // on a DST DFF; without this guard the base class would read compressed
            // bytes as raw 1-bit DSD samples (silent corruption).
            //
            // Semantics:
            //   - Stream MUST support mark()/reset() — if not, passthrough.
            //   - Peek first 4 bytes; on `FRM8`, walk top-level chunk list and
            //     refuse with a Charter B2 truth-bearing typed error if a `DST `
            //     chunk is encountered. On any other magic (DSF `"DSD "`, or
            //     pre-positioned data bytes), passthrough — explicitly named.
            //   - All peeked bytes returned to the downstream consumer via reset().
            //   - Buffer-reuse discipline: single 12-byte chunk-header buffer is
            //     reused across iterations.
            assertContainerShape(stream)
        }
    }

    /**
     * Magic-byte cross-check. See init-block KDoc.
     *
     * The walk reads only what it needs and resets the stream so the downstream
     * consumer sees the original byte sequence. On a successful walk it consumes
     * at most:
     *   - 4 bytes for FRM8 magic; if not FRM8, reset and return.
     *   - 8 bytes for FRM8 size + 4 bytes for form type (16 total).
     *   - 12-byte chunk headers per top-level chunk until first encountered DST
     *     chunk or PROP-chunk boundary. We cap the walk to a reasonable bound
     *     to keep mark() readlimit small.
     *
     * **Layering note:** the PRIMARY defence on
     * production paths is the parser-time reclassify in [DffContainerParser.parse]:
     * when CMPR is absent and a DST frame chunk is observed without an uncompressed
     * DSD body, the parser corrects `compressionType` to `"DST "` before the result
     * is returned. By the time [DsdByteSource] is
     * constructed via [DsdStreamUtils.chooseDsdByteSource], a CMPR-absent DST file
     * will already carry `compressionType="DST "` and will NOT reach this base class
     * — it is dispatched to [DstDecodingDsdByteSource] instead.
     *
     * This guard therefore remains as a **defence-in-depth backstop** for:
     *   - Direct-construction paths where a caller bypasses `chooseDsdByteSource`
     *   - Environments where the stream does support `mark()`/`reset()` (e.g. tests,
     *     future callers with `ByteArrayInputStream`)
     *
     * It is **not load-bearing on the production ContentResolver path**
     * (`markSupported() == false` on ContentResolver streams → early `return`; and
     * the stream is pre-positioned past FRM8 → non-FRM8 passthrough). The
     * parser-layer fix closes the production seam; this guard defends side doors.
     * Do NOT delete or weaken this guard; its presence is intentional.
     */
    private fun assertContainerShape(stream: java.io.InputStream) {
        if (!stream.markSupported()) return
        // ── Bound raised + fail-closed walk ───
        //
        // Previous bound (4 + 12 + 12*32 = 460 bytes) is unrealistically tight: any
        // real DSDIFF PROP chunk (FS + CHNL + CMPR + LSCO + sometimes DIIN) routinely
        // exceeds 460 bytes before the DST chunk header is reached; the legacy walk
        // would silently `return` (passthrough), reopening the discriminator-
        // corruption seam.
        //
        // **New discipline:**
        //  - markLimit = 64 KiB. Covers FRM8 envelope (16 B) + PROP chunk (rarely
        //    > 1 KiB) + DIIN/DICT (rarely > a few KiB) + small ID3-art chunks while
        //    still bounding hostile-stream buffering.
        //  - Walk maintains a `walkedBytes` counter; if traversal exceeds the bound
        //    OR the per-chunk size exceeds the remaining bound OR the 32-chunk cap
        //    is reached without resolving the DST vs raw question, the guard
        //    **fails closed** with a typed `IllegalArgumentException` naming the
        //    bound — NOT a silent passthrough. Fail-closed is the only correct
        //    posture: the guard's job is to refuse possibly-DST-corrupted sources.
        //  - `reset()` IOException re-thrown as `IllegalStateException` instead of
        //    silently swallowed — a failed reset means the downstream consumer
        //    would read from an advanced stream position (silent corruption tail).
        //
        // Closes the `reset()` swallow.
        val markLimit = 65_536  // 64 KiB — see comment above
        stream.mark(markLimit)
        // ── Preserve in-flight throwable ──────
        // If the walk throws (e.g. I17 IAE on DST detection) AND reset() then fails,
        // the original construction-refusal cause must NOT be silently destroyed.
        // Capture the in-flight throwable; attach it as a suppressed exception on
        // the ISE when reset fails. Single-cause path (walk succeeds) is unchanged.
        var inflight: Throwable? = null
        try {
            val magic = ByteArray(4)
            val read = readFully(stream, magic, 4)
            if (read < 4) return  // empty/short stream — passthrough
            if (!(magic[0] == 'F'.code.toByte() &&
                  magic[1] == 'R'.code.toByte() &&
                  magic[2] == 'M'.code.toByte() &&
                  magic[3] == '8'.code.toByte())) {
                return  // not FRM8 — explicit passthrough (DSF "DSD " magic, pre-positioned
                        // data bytes, anything else — never refused by this guard).
            }
            // FRM8 envelope. Read 8-byte size + 4-byte form type.
            val envelope = ByteArray(12)
            if (readFully(stream, envelope, 12) < 12) return
            var walkedBytes = 4 + 12  // bytes consumed past the mark so far
            // Walk top-level chunks looking for a "DST " chunk header. Single
            // pre-allocated 12-byte buffer reused across iterations.
            val chunkHdr = ByteArray(12)
            var walkedChunks = 0
            val maxChunks = 32
            while (true) {
                if (walkedChunks >= maxChunks) {
                    // 32-chunk cap exhausted without resolving — fail closed.
                    throw IllegalArgumentException(
                        "DsdByteSource: I17 guard — container shape unverifiable within bound " +
                            "($maxChunks chunks scanned, no DST and no end-of-PROP-then-DSD-data " +
                            "boundary reached); refusing to admit potentially DST-corrupted source. " +
                            "If this is a legitimate DSDIFF, route via chooseDsdByteSource."
                    )
                }
                if (walkedBytes + 12 > markLimit) {
                    // Next header would exceed the readlimit. Fail closed.
                    throw IllegalArgumentException(
                        "DsdByteSource: I17 guard — container shape unverifiable within bound " +
                            "(${markLimit}-byte scan limit reached at chunk header read); " +
                            "refusing to admit potentially DST-corrupted source. " +
                            "If this is a legitimate DSDIFF, route via chooseDsdByteSource."
                    )
                }
                val r = readFully(stream, chunkHdr, 12)
                if (r < 12) {
                    // Short read — treat as legitimate clean EOF on a small DSDIFF
                    // whose body fit entirely above. We did not see a DST chunk.
                    return
                }
                walkedBytes += 12
                if (chunkHdr[0] == 'D'.code.toByte() &&
                    chunkHdr[1] == 'S'.code.toByte() &&
                    chunkHdr[2] == 'T'.code.toByte() &&
                    chunkHdr[3] == ' '.code.toByte()) {
                    // Charter B2 truth-bearing message: name what was found and the
                    // correct dispatch path.
                    throw IllegalArgumentException(
                        "DsdByteSource: container declares compressionType='DSD ' but " +
                            "contains a DST top-level chunk — route via " +
                            "chooseDsdByteSource with compressionType=\"DST \", not direct construction."
                    )
                }
                // ── No DSD-chunk short-circuit ─────
                // A previous revision exited the walk on encountering the raw DSD data
                // chunk under the assumption that well-formed DSDIFF places DST/DSD
                // chunks in deterministic order. A malformed (or maliciously crafted)
                // container that places a DSD chunk FIRST followed by a stray DST chunk
                // would silently pass the guard and be admitted as raw DSD — reopening
                // the discriminator-corruption seam. The optimization was speculative;
                // the corruption shape makes it unsafe. Continue walking until DST is
                // observed (throw), the cap/bound is hit (fail closed), or the stream
                // is exhausted (clean EOF, passthrough). The cap (32) + bound (64 KiB)
                // keep total work bounded.
                // Compute next chunk-start offset within the *remaining* envelope.
                // chunkHdr[4..11] is the big-endian uint64 size; we skip that many
                // bytes (plus IFF pad byte if odd) to the next chunk header.
                val size = ((chunkHdr[4].toLong() and 0xFF) shl 56) or
                           ((chunkHdr[5].toLong() and 0xFF) shl 48) or
                           ((chunkHdr[6].toLong() and 0xFF) shl 40) or
                           ((chunkHdr[7].toLong() and 0xFF) shl 32) or
                           ((chunkHdr[8].toLong() and 0xFF) shl 24) or
                           ((chunkHdr[9].toLong() and 0xFF) shl 16) or
                           ((chunkHdr[10].toLong() and 0xFF) shl 8) or
                           (chunkHdr[11].toLong() and 0xFF)
                if (size < 0L) {
                    // Malformed envelope — fail closed.
                    throw IllegalArgumentException(
                        "DsdByteSource: I17 guard — malformed top-level chunk size " +
                            "($size); refusing to admit potentially DST-corrupted source."
                    )
                }
                val pad = if (size and 1L == 1L) 1L else 0L
                val toSkip = size + pad
                if (walkedBytes.toLong() + toSkip > markLimit.toLong()) {
                    // Skipping this chunk would exceed the readlimit. Fail closed.
                    throw IllegalArgumentException(
                        "DsdByteSource: I17 guard — top-level chunk body of $size bytes " +
                            "exceeds remaining ${markLimit - walkedBytes}-byte scan budget; " +
                            "refusing to admit potentially DST-corrupted source. " +
                            "If this is a legitimate DSDIFF, route via chooseDsdByteSource."
                    )
                }
                var skipped = 0L
                while (skipped < toSkip) {
                    val s = stream.skip(toSkip - skipped)
                    if (s <= 0) {
                        // Stream cannot advance — unable to verify subsequent chunks.
                        // Fail closed.
                        throw IllegalArgumentException(
                            "DsdByteSource: I17 guard — stream skip() stalled at offset " +
                                "$walkedBytes (skipped=$skipped of $toSkip); refusing to " +
                                "admit potentially DST-corrupted source."
                        )
                    }
                    skipped += s
                }
                walkedBytes += toSkip.toInt()
                walkedChunks++
            }
        } catch (e: Throwable) {
            inflight = e
            throw e
        } finally {
            // Restore stream position so downstream readBytes sees the original byte
            // sequence. A reset() failure means the downstream consumer
            // would read garbage — surface a typed error instead of swallowing.
            // Attach any in-flight throwable as suppressed so
            // the original construction-refusal cause is preserved on compound failure.
            try {
                stream.reset()
            } catch (t: Throwable) {
                val ise = IllegalStateException(
                    "DsdByteSource: I17 guard — stream.reset() failed after container-shape " +
                        "walk; downstream read would operate on advanced stream position. " +
                        "Refusing to construct. (Mark may have expired — provide a " +
                        "BufferedInputStream with sufficient readlimit.)",
                    t,
                )
                inflight?.let { ise.addSuppressed(it) }
                throw ise
            }
        }
    }

    private fun readFully(stream: java.io.InputStream, buf: ByteArray, n: Int): Int {
        var total = 0
        while (total < n) {
            val r = stream.read(buf, total, n - total)
            if (r < 0) break
            total += r
        }
        return total
    }

    /** Legacy constructor: non-seekable source from a pre-positioned stream. */
    constructor(stream: InputStream, streamInfo: DsdStreamInfo) : this(null, stream, streamInfo)

    override val channelCount: Int = streamInfo.channelCount
    override val dsdRateHz: Long = streamInfo.sampleRateHz
    override val dsdRate: DsdRate? = streamInfo.dsdRate

    private val interleaveMode = streamInfo.interleaveMode
    private val blockSize = streamInfo.blockSizePerChannel
    private val dataOffset = streamInfo.dataOffset
    private val dataSize = streamInfo.dataSize

    override val isSeekable: Boolean get() = streamFactory != null

    // Per-channel byte queues (de-interleaved output)
    private val initialQueueSize = when (interleaveMode) {
        DsdInterleaveMode.BLOCK_PER_CHANNEL -> maxOf(blockSize * 2, 8192)
        DsdInterleaveMode.BYTE_INTERLEAVED -> 8192
    }
    private val channelQueues = Array(channelCount) { ByteArray(initialQueueSize) }
    private val channelQueueLen = IntArray(channelCount)
    private val channelQueuePos = IntArray(channelCount)

    // Read buffer sized for one refill operation (one complete block group for DSF)
    private val readChunkSize = when (interleaveMode) {
        DsdInterleaveMode.BLOCK_PER_CHANNEL -> blockSize * channelCount
        DsdInterleaveMode.BYTE_INTERLEAVED -> 4096 * channelCount
    }
    private val readBuffer = ByteArray(readChunkSize)

    /** Remaining DSD payload bytes before trailing metadata. */
    private var remainingDataBytes: Long = if (streamInfo.dataSize > 0) streamInfo.dataSize else Long.MAX_VALUE

    // promoted to `protected` so subclasses (WavpackDecodingDsdByteSource)
    // can access and set this field directly rather than redeclaring a shadowing private.
    //
    // @Volatile. close() may be called from any thread (UI, queue
    // worker, prewarm) while the audio thread is mid-readBytes. Without @Volatile, the
    // audio-thread read at the top of readBytes can observe a stale `false` even after
    // close() set it to true on another thread, allowing one extra native bridge call
    // against a handle whose nativeClose has entered Destroy. The per-handle registry
    // mutex bounds the side effect to a kFdInvalid return rather than a crash, but the
    // visibility gap is a real cross-thread hazard worth closing at zero cost (one
    // volatile store per write).
    @Volatile
    protected var _isExhausted = false
    override val isExhausted: Boolean get() = _isExhausted

    /**
     * Read raw DSD bytes into a de-interleaved output buffer.
     *
     * Output layout: [ch0 bytes][ch1 bytes]...[chN bytes], each segment containing the RETURNED count of bytes
     * (the planar stride equals the returned count, which is below [bytesPerChannel] on a short read).
     *
     * @param output De-interleaved output buffer (must hold bytesPerChannel × channelCount).
     * @param bytesPerChannel DSD bytes to read per channel.
     * @return Actual bytes per channel read. 0 on exhaustion.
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
            // Drain remaining data. Exhaust on NEXT call when available reaches 0.
            // Law A3: source must not claim exhausted while returning valid data.
            return drainChannels(output, available)
        }

        return drainChannels(output, bytesPerChannel)
    }

    /**
     * Packs the planes of a short read down to the returned count. A reader that lays a request out at the
     * requested per-channel stride and then delivers [delivered] < [requested] bytes calls this before it returns,
     * so the [DsdByteReader.readBytes] contract holds: the planar stride EQUALS the returned count. The in-place
     * move is overlap-safe (the destination is always below the source).
     */
    protected fun repackShortPlanes(output: ByteArray, requested: Int, delivered: Int, channels: Int) {
        if (delivered <= 0 || delivered >= requested) return
        for (c in 1 until channels) System.arraycopy(output, c * requested, output, c * delivered, delivered)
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

            // Clamp read to remaining DSD data payload (Finding 2: respect dataSize boundary)
            val maxRead = minOf(readChunkSize.toLong(), remainingDataBytes).toInt()
            if (maxRead <= 0) return false

            // Read from stream, accumulating until full chunk or EOF/boundary
            var totalRead = 0
            while (totalRead < maxRead) {
                val n = stream.read(readBuffer, totalRead, maxRead - totalRead)
                if (n < 0) break
                totalRead += n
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
     * Each block is exactly [blockSize] bytes for one channel.
     *
     * Finding 1 fix: distribute per-block rather than splitting totalRead evenly.
     * This is correct even if totalRead is not a multiple of the block group size
     * (e.g., short read at EOF). Only complete blocks are distributed; any trailing
     * partial block is discarded (DSF pads the last block to blockSize with zeros,
     * so a partial block indicates a truncated file).
     */
    private fun distributeBlockInterleaved(totalRead: Int) {
        val blockGroupSize = blockSize * channelCount
        val completeGroups = totalRead / blockGroupSize

        // Process complete block groups: each group has one block per channel
        for (group in 0 until completeGroups) {
            val groupOffset = group * blockGroupSize
            for (ch in 0 until channelCount) {
                val srcOffset = groupOffset + ch * blockSize
                ensureQueueCapacity(ch, blockSize)
                System.arraycopy(readBuffer, srcOffset, channelQueues[ch], channelQueueLen[ch], blockSize)
                channelQueueLen[ch] += blockSize
            }
        }

        // Handle any remaining bytes after complete groups (partial last group at EOF).
        // Distribute complete per-channel blocks from the partial group.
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
        // Round down to complete channel groups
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
     * Seek to a DSD byte offset per channel. Returns the actual aligned offset.
     *
     * For DSF (block-interleaved): snaps down to the nearest block boundary.
     * For DFF (byte-interleaved): no alignment needed, returns exact offset.
     *
     * Reopens the stream from the content URI via [streamFactory], skips to
     * the computed file-level offset, and resets all channel queues.
     *
     * @param dsdByteOffsetPerChannel Target byte offset per channel (0-based).
     * @return Actual aligned byte offset per channel that the source landed on.
     * @throws IllegalStateException if this source was created without a stream factory.
     */
    // `open` so `WavpackDecodingDsdByteSource` can override
    // to perform compressed-source block-index walking. Base-class semantics
    // (raw-byte seek with block-boundary snap for DSF) remain authoritative for
    // DSF/DFF callers.
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long = seekToBase(dsdByteOffsetPerChannel)

    /**
     * Cooperative cancellation seam.
     *
     * Default no-op for byte sources without cancel support; native-decoder-backed
     * subclasses ([DstDecodingDsdByteSource]) override to signal mid-decode /
     * mid-seek cancellation. Cooperative — observed at the next iteration boundary
     * (frame, seek-index entry, emission cycle), not preemptively. Polymorphic
     * reach is preserved through [SwappableDsdByteSource.cancel] which forwards
     * to both `current.get().cancel()` and any pending swap source.
     */
    override fun cancel() { /* no-op default — overridable by native-decoder subclasses */ }
    // CANCEL CONTRACT: cancel() is cooperative and may be a no-op. The HTTP reader's override
    // closes its call and so unblocks a stalled read; but a content-provider reader (SAF, cloud, NAS: this raw reader over
    // a ContentResolver stream) CAN block in read, and its cancel does nothing. So no thread whose progress the listener
    // hears may read a reader it cannot abandon: the join prewarm pre-reads the incoming track's first chunk on its OWN
    // thread ([primedDsdReader]), and A's producer never reads B before the cross.

    /** Base-class seek body. Overridable indirectly via [seekTo]; a subclass overrides [seekTo] directly. */
    protected open fun seekToBase(dsdByteOffsetPerChannel: Long): Long {
        val factory = streamFactory
            ?: throw IllegalStateException("DsdByteSource is not seekable (no stream factory)")

        // Guard against negative offsets (defensive — upstream should never produce these)
        val clampedOffset = dsdByteOffsetPerChannel.coerceAtLeast(0)

        // Snap to block boundary for DSF (block-interleaved)
        val alignedOffset = when (interleaveMode) {
            DsdInterleaveMode.BLOCK_PER_CHANNEL -> {
                (clampedOffset / blockSize) * blockSize
            }
            DsdInterleaveMode.BYTE_INTERLEAVED -> clampedOffset
        }

        // Compute file-level byte offset
        val fileOffset = when (interleaveMode) {
            DsdInterleaveMode.BLOCK_PER_CHANNEL -> {
                // DSF: blocks are [ch0_block][ch1_block]... repeating
                val targetBlock = alignedOffset / blockSize
                dataOffset + targetBlock * blockSize * channelCount
            }
            DsdInterleaveMode.BYTE_INTERLEAVED -> {
                // DFF: bytes interleaved [ch0_b0][ch1_b0][ch0_b1]...
                dataOffset + alignedOffset * channelCount
            }
        }

        // Reopen stream and skip to target
        stream.close()
        stream = factory()
        val actualSkipped = robustSkip(stream, fileOffset)

        // Verify skip reached target. On short skip (truncated file, provider issue),
        // compute the ACTUAL aligned offset from what was skipped, not the requested target.
        val actualFileOffset = actualSkipped
        val actualAlignedOffset = if (actualFileOffset == fileOffset) {
            alignedOffset
        } else {
            // Short skip — derive actual per-channel offset from where we landed.
            val actualDataOffset = (actualFileOffset - dataOffset).coerceAtLeast(0)
            when (interleaveMode) {
                DsdInterleaveMode.BLOCK_PER_CHANNEL -> {
                    val actualBlock = actualDataOffset / (blockSize * channelCount)
                    actualBlock * blockSize
                }
                DsdInterleaveMode.BYTE_INTERLEAVED -> actualDataOffset / channelCount
            }
        }

        // Reset channel queues
        for (ch in 0 until channelCount) {
            channelQueueLen[ch] = 0
            channelQueuePos[ch] = 0
        }

        // Recalculate remaining data bytes from actual position
        val consumedDataBytes = actualFileOffset - dataOffset
        remainingDataBytes = if (dataSize > 0) (dataSize - consumedDataBytes).coerceAtLeast(0) else Long.MAX_VALUE

        _isExhausted = false

        return actualAlignedOffset
    }

    /** Delegates to [DsdStreamUtils.robustSkip] (single source of truth). */
    private fun robustSkip(s: InputStream, count: Long): Long =
        DsdStreamUtils.robustSkip(s, count)

    override fun close() {
        stream.close()
    }
}
