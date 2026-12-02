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

// MIRROR: copied from audio/dsd/DstDecodingDsdByteSource.kt per charter.H1.
// MIRRORED-AT: 2026-06-20. Package changed to heretical.dsd; base class and
// bridge reference changed to heretical.dsd types. All three partial-cycle /
// stale-tail EOF fix sites carried verbatim. charter.H1: imports zero audio.* / engine.*.
package com.voxmachinaaudio.player.heretical.dsd

/**
 * DSD byte source that decodes DST-compressed DSDIFF samples via the native bridge.
 *
 * **Subclass of [DsdByteSource]** — not a peer type. Inheritance is structurally
 * required because `SessionPayload.StreamPayload.dsdByteSource: DsdByteSource`
 * mandates the concrete type, and `chooseDsdByteSource(): DsdByteSource?` returns it.
 * (the same constraint applies to `WavpackDecodingDsdByteSource`.)
 *
 * The base-class `init { require(compressionType == "DSD") }` guard is scoped to
 * `this::class == DsdByteSource::class`. This subclass bypasses it naturally —
 * `this::class` is `DstDecodingDsdByteSource`, not `DsdByteSource`. The subclass IS
 * the dispatch-aware consumer; the base guard is scoped to direct base-class
 * construction only. The magic-byte cross-check at base-class init is a
 * defensive net for the discriminator-corruption case (caller mis-routes a DST DFF
 * to the raw base class).
 *
 * ## Byte layout handoff
 *
 * The native engine emits **BLOCK_PER_CHANNEL** at the JNI boundary —
 * `[ch0 × 4096][ch1 × 4096]` per emission cycle — even though DSDIFF's on-wire layout
 * is BYTE_INTERLEAVED. The native engine de-interleaves FrameDecoder's output
 * (per the byte-layout contract) before crossing the JNI boundary, so
 * this Kotlin layer sees only the emission-cycle shape, mirroring
 * `WavpackDecodingDsdByteSource`.
 *
 * ## Override contract
 *
 * - **[readBytes]** — pulls emission cycles from [DstBridgeApi.readEmissionCycle]
 *   and re-emits decoded raw DSD bytes per the base-class de-interleaved layout
 *   contract (`[ch0 bytes][ch1 bytes]`). Native emits exactly `channels × 4096` bytes
 *   per cycle; the output buffer from callers is sized identically.
 *
 * - **[seekTo]** — overrides the base-class raw-byte-skip with a frame-boundary walk
 *   via [DstBridgeApi.seekTo]. The incoming `dsdByteOffsetPerChannel` is the
 *   uncompressed-equivalent per-channel byte offset (caller-side ms→bytes math via
 *   `ms × dsdBitRateHz / 8000` is unchanged). The native engine locates the enclosing
 *   frame, re-initialises decoder state per spec §10.7.2.3.1, and lands on the
 *   nearest frame-start position ≤ target. Returns the actual aligned offset.
 *   (Polymorphic seek through `SwappableDsdByteSource.seekTo` is
 *   semantically preserved.)
 *
 * ## Handle lifecycle
 *
 * The native handle is acquired in the constructor and released by [close]. The
 * bridge is the sole owner of the detached FD after `DstNativeBridge.open` is called.
 * [close] is idempotent. Exhaustion ([isExhausted]) is set when [readBytes] receives
 * 0 from the native bridge.
 *
 * ## Error handling
 *
 * A negative return from `readEmissionCycle` or `seekTo` surfaces as
 * [DstDecodeFailure]. Construction failure (handle = 0 from `open`) throws at the
 * call site (`chooseDsdByteSource`'s DST arm) — never returns a poisoned instance.
 *
 * @param nativeHandle Opaque handle from [DstNativeBridge.open]. Must be > 0.
 * @param streamInfo [DsdStreamInfo] with `compressionType = "DST "`, populated by
 *   [DffContainerParser]/[DsdHeaderProbe]. Passed to [DsdByteSource] super-constructor
 *   so base-class metadata fields ([channelCount], [dsdRateHz], etc.) are populated.
 */
class DstDecodingDsdByteSource @androidx.annotation.VisibleForTesting internal constructor(
    private val nativeHandle: Long,
    streamInfo: DsdStreamInfo,
    private val nativeBridge: DstBridgeApi,
) : DsdByteSource(
    streamFactory = null,
    stream = java.io.ByteArrayInputStream(ByteArray(0)),
    streamInfo = streamInfo,
) {

    /**
     * Production constructor — delegates to the testing constructor with the singleton
     * [DstNativeBridge] as the bridge implementation. Tests use the internal
     * constructor directly with a [DstBridgeApi] fake.
     */
    constructor(nativeHandle: Long, streamInfo: DsdStreamInfo) :
        this(nativeHandle, streamInfo, DstNativeBridge)

    init {
        require(nativeHandle > 0L) {
            "DstDecodingDsdByteSource: nativeHandle must be > 0 (got $nativeHandle)"
        }
    }

    private val nChannels = streamInfo.channelCount
    private val emissionCycleSize = nChannels * EMISSION_BLOCK_BYTES
    private val emissionBuf = ByteArray(emissionCycleSize)

    // Per-channel position within the current emission cycle (queued < queuedTotal
    // means buffered bytes available; queued == queuedTotal triggers refetch).
    // Bookkeeping in per-channel units, matching WavpackDecodingDsdByteSource.
    private var queued = 0
    private var queuedTotal = 0

    override val isExhausted: Boolean get() = _isExhausted
    override val isSeekable: Boolean get() = true

    /**
     * Read raw DSD bytes from the native DST decoder.
     *
     * Output layout: `[ch0 bytes][ch1 bytes]`, each segment the RETURNED count (a short final read has stride = its count).
     * Native emits 4096 bytes per channel per cycle; this method accumulates cycles
     * until [bytesPerChannel] is satisfied.
     *
     * @param output De-interleaved output buffer. Size must be ≥ [bytesPerChannel] × channelCount.
     * @param bytesPerChannel DSD bytes to deliver per channel.
     * @return Actual bytes per channel delivered, or 0 on exhaustion.
     * @throws DstDecodeFailure on a native error code (negative return from bridge).
     */
    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        if (_isExhausted) return 0

        // Fast path: caller requests exactly one emission cycle and the ring is drained.
        if (bytesPerChannel == EMISSION_BLOCK_BYTES && queued == queuedTotal) {
            return fillDirectCycle(output)
        }

        var deliveredPerChannel = 0
        while (deliveredPerChannel < bytesPerChannel) {
            if (queued >= queuedTotal) {
                val result = nativeBridge.readEmissionCycle(nativeHandle, emissionBuf)
                when {
                    result == 0 -> {
                        _isExhausted = true
                        // The cycles were laid out at the requested stride; the contract's stride is the returned count.
                        repackShortPlanes(output, bytesPerChannel, deliveredPerChannel, nChannels)
                        return deliveredPerChannel.coerceAtLeast(0)
                    }
                    result < 0 -> {
                        val err = nativeBridge.lastError(nativeHandle)
                        throw DstDecodeFailure(
                            "DstDecodingDsdByteSource.readBytes: native error $result${if (err.isNotBlank()) " — $err" else ""}",
                            nativeError = err,
                        )
                    }
                }
                // Native may return a partial cycle (result < EMISSION_BLOCK_BYTES)
                // when end-of-stream falls mid-cycle — see dst_file_engine.cpp:482-484
                // (`kEofUnexpected` returns `delivered_per_ch`). The emissionBuf is
                // reused across cycles, so positions [result, EMISSION_BLOCK_BYTES)
                // per channel hold STALE bytes from the previous cycle. Field defect
                // Seek near end of DST track skipped audio because
                // queuedTotal was unconditionally EMISSION_BLOCK_BYTES, leaking
                // stale prior-frame bytes into output. Track the actual valid prefix
                // and mark exhausted on a partial so the next iteration's refetch
                // sees the EOF return (0) cleanly.
                queuedTotal = result
                queued = 0
                if (result < EMISSION_BLOCK_BYTES) {
                    _isExhausted = true
                }
            }

            val remaining = bytesPerChannel - deliveredPerChannel
            val cycleRem = queuedTotal - queued
            val copy = minOf(remaining, cycleRem)

            for (ch in 0 until nChannels) {
                val src = ch * EMISSION_BLOCK_BYTES + queued
                val dst = ch * bytesPerChannel + deliveredPerChannel
                System.arraycopy(emissionBuf, src, output, dst, copy)
            }

            queued += copy
            deliveredPerChannel += copy
        }
        return deliveredPerChannel
    }

    /**
     * Seek to a per-channel DSD byte offset; snaps to a frame boundary ≤ target.
     *
     * Overrides the base-class stream-reopen/skip seek — incompatible with a
     * frame-compressed source. Delegates to [DstBridgeApi.seekTo] which walks the
     * DSTF index lazily (lazy-on-first-seek). Filter and arithmetic-decoder state
     * are reset per spec §10.7.2.3.1 at the landed frame boundary.
     *
     * @return Actual aligned per-channel byte offset landed on (≥ 0).
     * @throws DstDecodeFailure on a negative native return.
     */
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        val clamped = dsdByteOffsetPerChannel.coerceAtLeast(0L)
        // Invalidate queued emission buffer BEFORE the native call — prevents stale pre-seek bytes leaking into a
        // caller-retry path on a seek-throw outcome.
        queued = 0
        queuedTotal = 0
        val result = nativeBridge.seekTo(nativeHandle, clamped)
        if (result < 0L) {
            val err = nativeBridge.lastError(nativeHandle)
            // kCancelled is NOT exhaustion. A cancelled seek
            // leaves the source readable once the caller acknowledges and chooses to
            // retry or release. All other negative results retain the exhausted-flag
            // + generic DstDecodeFailure behavior.
            if (result == -DstNativeErrorCode.kCancelled.code) {
                throw DstSeekCancelled(
                    "DstDecodingDsdByteSource.seekTo($clamped): cancelled${if (err.isNotBlank()) " — $err" else ""}",
                )
            }
            _isExhausted = true
            throw DstDecodeFailure(
                "DstDecodingDsdByteSource.seekTo($clamped): native error $result${if (err.isNotBlank()) " — $err" else ""}",
                nativeError = err,
            )
        }
        _isExhausted = false
        return result
    }

    /**
     * Cooperative cancellation.
     *
     * Now `override` of the base-class no-op surface so polymorphic callers
     * holding `DsdByteSource` — or, through `SwappableDsdByteSource`, the
     * `DsdByteReader` wrapper — reach the native cancel flag.
     */
    override fun cancel() {
        nativeBridge.cancel(nativeHandle)
    }

    /** Idempotent close. */
    override fun close() {
        _isExhausted = true
        nativeBridge.close(nativeHandle)
        super.close()
    }


    private fun fillDirectCycle(output: ByteArray): Int {
        val result = nativeBridge.readEmissionCycle(nativeHandle, emissionBuf)
        return when {
            result == 0 -> {
                _isExhausted = true
                0
            }
            result < 0 -> {
                val err = nativeBridge.lastError(nativeHandle)
                throw DstDecodeFailure(
                    "DstDecodingDsdByteSource.fillDirectCycle: native error $result${if (err.isNotBlank()) " — $err" else ""}",
                    nativeError = err,
                )
            }
            else -> {
                // Per-channel copy honors the partial-cycle case: native may emit
                // `result < EMISSION_BLOCK_BYTES` per channel on end-of-stream
                // (dst_file_engine.cpp:482-484). The bulk arraycopy below was the
                // seek-skip culprit — for a partial it bled stale bytes
                // from the reused emissionBuf into output. Per-channel slice copy
                // touches only the valid prefix [0, result) per channel, laid out at
                // stride `result` (the readBytes contract: stride EQUALS the returned
                // count; equal to EMISSION_BLOCK_BYTES on a full cycle); mark
                // exhausted so the next call returns 0 cleanly. Full-cycle path
                // (the common case) is unchanged in performance shape — one
                // arraycopy per channel, identical to the partial-aware path.
                for (ch in 0 until nChannels) {
                    System.arraycopy(
                        emissionBuf, ch * EMISSION_BLOCK_BYTES,
                        output, ch * result,
                        result,
                    )
                }
                if (result < EMISSION_BLOCK_BYTES) {
                    _isExhausted = true
                }
                result
            }
        }
    }

    companion object {
        /** Fixed emission-cycle block size per channel. */
        const val EMISSION_BLOCK_BYTES = 4096
    }
}
