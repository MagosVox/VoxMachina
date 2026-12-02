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

// MIRROR: copied from audio/wavpack/WavpackDecodingDsdByteSource.kt per charter.H1.
// MIRRORED-AT: 2026-06-20. Package changed to heretical.wavpack; base class changed to
// heretical.dsd.DsdByteSource; bridge reference changed to heretical.wavpack.WavpackDsdNativeBridge.
// All three partial-cycle / stale-tail EOF fix sites carried verbatim.
// C1: imports zero audio.* / engine.*.
package com.voxmachinaaudio.player.heretical.wavpack

import android.util.Log
import com.voxmachinaaudio.player.heretical.dsd.DsdByteSource
import com.voxmachinaaudio.player.heretical.dsd.DsdStreamInfo

/**
 * DSD byte source that decodes WavPack-compressed DSD samples via the native bridge.
 *
 * **Subclass of [DsdByteSource]** — not a peer type. Inheritance is structurally
 * required because `SessionPayload.StreamPayload.dsdByteSource: DsdByteSource`
 * mandates the concrete type, and `acquireDsdByteSource(): DsdByteSource` returns it.
 *
 * The base-class `init { require(compressionType == "DSD") }` guard is scoped to
 * `this::class == DsdByteSource::class`. This subclass bypasses it naturally —
 * `this::class` is `WavpackDecodingDsdByteSource`, not `DsdByteSource`. The
 * subclass IS the dispatch-aware consumer; the guard is scoped to direct base-class
 * construction only. This pattern is standard Kotlin: `init` blocks cannot be
 * conditionally skipped, so the predicate governs the runtime check.
 *
 * ## Override contract
 *
 * - **[readBytes]** — pulls emission cycles from [WavpackDsdNativeBridge.readEmissionCycle]
 *   and re-emits decoded raw DSD bytes per the BLOCK_PER_CHANNEL layout contract.
 *   The native decoder emits exactly `channels × 4096` bytes per cycle (the
 *   byte-layout handoff contract). The output buffer from callers is sized identically:
 *   `bytesPerChannel × channelCount = 4096 × channelCount`.
 *
 * - **[seekTo]** — overrides the base-class raw-byte-skip seek with a block-index
 *   walk via [WavpackDsdNativeBridge.seekTo]. The incoming `dsdByteOffsetPerChannel`
 *   is the uncompressed-equivalent per-channel byte offset (caller-side ms→bytes
 *   math via `ms × dsdBitRateHz / 8000` is unchanged). The native bridge locates
 *   the enclosing compressed block, decodes from there, and discards leading samples.
 *   Returns the actual aligned per-channel byte offset landed on.
 *   (Polymorphic seek through
 *   [com.voxmachinaaudio.player.heretical.dsd.DsdByteSource.seekTo] is
 *   semantically preserved.)
 *
 * ## Handle lifecycle
 *
 * The native handle is acquired in the constructor and released by [close]. The
 * bridge is the sole owner of the detached FD after [WavpackDsdNativeBridge.open]
 * is called. [close] is idempotent. Exhaustion ([isExhausted]) is set when
 * [readBytes] receives 0 from the native bridge.
 *
 * ## Error handling
 *
 * A negative return from [readEmissionCycle] or a negative return from [seekTo]
 * surfaces as [WavpackDsdNativeException]. Construction failure (handle = 0 from
 * [open], or a channel count that cannot be established) also throws
 * [WavpackDsdNativeException] at the call site — never returns a poisoned/half-open
 * instance.
 *
 * @param nativeHandle Opaque handle from [WavpackDsdNativeBridge.open]. Must be > 0.
 * @param streamInfo [DsdStreamInfo] with `compressionType = "WVDSD"`, populated by
 *   [WavpackHeaderProbe]. Passed to [DsdByteSource] super-constructor so base-class
 *   metadata fields ([dsdRateHz] etc.) are populated correctly. **[channelCount] is
 *   NOT taken from [streamInfo]** — this subclass overrides it with native truth:
 *   the engine is the sole authority on channel count; see [nChannels].
 *
 * **Cancellation surface.** No `cancel()` override — the WavPack
 * bridge has no cancel surface today. Inherits the no-op default from
 * [DsdByteSource.cancel].
 */
class WavpackDecodingDsdByteSource @androidx.annotation.VisibleForTesting internal constructor(
    private val nativeHandle: Long,
    streamInfo: DsdStreamInfo,
    private val nativeBridge: WavpackDsdBridgeApi,
) : DsdByteSource(
    streamFactory = null,
    stream = java.io.ByteArrayInputStream(ByteArray(0)),
    streamInfo = streamInfo,
) {

    /**
     * Production constructor — delegates to the testing constructor with the singleton
     * [WavpackDsdNativeBridge] as the bridge implementation. Tests use the internal
     * constructor directly with a [WavpackDsdBridgeApi] fake to exercise the
     * multi-cycle accumulation loop without `System.loadLibrary`.
     */
    constructor(nativeHandle: Long, streamInfo: DsdStreamInfo) :
        this(nativeHandle, streamInfo, WavpackDsdNativeBridge)

    init {
        require(nativeHandle > 0L) {
            "WavpackDecodingDsdByteSource: nativeHandle must be > 0 (got $nativeHandle)"
        }
    }

    /**
     * Channel count established from the **native engine**, not from
     * [streamInfo.channelCount] (probe truth).
     * The probe reads only the first physical block and cannot see a group's
     * true summed channel count when `ID_CHANNEL_INFO` is absent from that block, but
     * the native engine sums group members when decoding. Sizing [emissionBuf] from probe
     * truth would refuse every read on a mask-absent multichannel file (buffer too
     * small for what the engine actually emits).
     *
     * Never assumes 2 on failure — a channel count that cannot be established is a
     * construction-time refusal ([WavpackDsdNativeException]), not a silent fallback.
     */
    private val nChannels: Int = run {
        val n = nativeBridge.channels(nativeHandle)
        if (n <= 0) {
            throw WavpackDsdNativeException(
                "WavpackDecodingDsdByteSource: nativeBridge.channels($nativeHandle) " +
                    "returned $n — channel count could not be established; refusing to " +
                    "construct rather than assuming a fabricated width",
                nativeError = nativeBridge.lastError(nativeHandle),
            )
        }
        n
    }

    /**
     * Public channel count — overrides [DsdByteSource.channelCount] (probe truth) with
     * native truth. Closes the second authority seam:
     * downstream consumers reading this property polymorphically (`DsdToPcmSource`,
     * `LoudnessMeasurementDecoder` via the decimator) now size correctly even when the
     * probe under- or over-counted at admission.
     *
     * A computed getter, not a stored-val initializer — [DsdByteSource]'s own
     * constructor reads `channelCount` (virtual dispatch) to size its now-unused
     * per-channel queue arrays BEFORE this subclass's own property initializers run;
     * a stored-val override would read [nChannels] as its JVM-default 0 at that point.
     * A getter instead defers evaluation until first *actual* read, by which time
     * [nativeHandle] and [nativeBridge] (constructor-parameter properties, assigned
     * immediately after the super() call per Kotlin initialization order) are already
     * set — see [nChannels]'s own construction-time validation for the only genuine
     * evaluation during construction, which happens after super() returns.
     */
    override val channelCount: Int get() = nChannels

    /** Each emission cycle is exactly 4096 bytes per channel (byte-layout contract). */
    private val emissionCycleSize = nChannels * EMISSION_BLOCK_BYTES

    /** Reusable emission buffer; owned by this instance, C++-side state is authoritative. */
    private val emissionBuf = ByteArray(emissionCycleSize)

    // Per-channel queues re-used from the base class are bypassed — we manage our own
    // because the base-class ensureChannelData / distributeBlockInterleaved machinery
    // reads from a stream; we read from native. We expose data via readBytes override
    // and use the queues only as pass-through staging.
    //
    // Bookkeeping is in PER-CHANNEL units: [queued] is the per-channel byte position
    // within the current emission cycle (0..EMISSION_BLOCK_BYTES). [queuedTotal] is the
    // per-channel bytes currently available in [emissionBuf] (EMISSION_BLOCK_BYTES after
    // a successful fetch, 0 before fetch and at exhaustion). Refetch fires when
    // queued >= queuedTotal — the channels are filled lock-step inside the buffer
    // (`[ch0:0..4095][ch1:4096..8191]`) so per-channel accounting is sufficient.
    //
    // queuedTotal must stay per-channel: if it were [emissionCycleSize] = nChannels × EMISSION_BLOCK_BYTES,
    // the refetch check `queued >= queuedTotal` would never trip, and stereo readers
    // would recycle the same cycle's ch0 bytes when the caller requests > EMISSION_BLOCK_BYTES,
    // feeding the DAC at half the expected byte rate (50% playback speed).
    private var queued = 0      // per-channel byte position within current cycle
    private var queuedTotal = 0 // per-channel bytes available in emissionBuf

    /**
     * Whether this source has been exhausted (native returned 0 / EOF) or closed.
     *
     * Delegates to the base-class `_isExhausted` field (`protected`).
     * Kotlin's `override val` produces virtual dispatch; the
     * base-class property is correctly replaced for subclass instances.
     */
    override val isExhausted: Boolean get() = _isExhausted

    /**
     * Seekability: always true — the native bridge supports block-index walking.
     */
    override val isSeekable: Boolean get() = true

    /**
     * Read raw DSD bytes from the native WavPack-DSD decoder.
     *
     * Output layout matches the base-class contract: `[ch0 bytes][ch1 bytes]`,
     * each segment the RETURNED count (a short final read has stride = its count). The native decoder emits
     * 4096 bytes per channel per cycle; this method accumulates cycles until
     * the requested [bytesPerChannel] is satisfied.
     *
     * @param output De-interleaved output buffer. Size must be ≥ [bytesPerChannel] × channelCount.
     * @param bytesPerChannel DSD bytes to deliver per channel (caller-specified, typically 4096).
     * @return Actual bytes per channel delivered, or 0 on exhaustion.
     * @throws WavpackDsdNativeException on a native error code (negative return from bridge).
     */
    override fun readBytes(output: ByteArray, bytesPerChannel: Int): Int {
        if (_isExhausted) return 0

        // Fast path: if bytesPerChannel matches our emission cycle exactly, deliver directly.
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
                        throw WavpackDsdNativeException(
                            "WavpackDecodingDsdByteSource.readBytes: native error $result",
                            nativeError = err,
                        )
                    }
                }
                // Native may legally return a positive value LESS than
                // EMISSION_BLOCK_BYTES on the final partial cycle when the
                // audio extent ends mid-cycle (ReadEmissionCycle breaks out
                // of its accumulation loop on kEofUnexpected with whatever
                // it had emitted). Trust `result`: pinning it
                // to EMISSION_BLOCK_BYTES would re-emit stale tail bytes from the
                // reused emissionBuf on the very last cycle.
                queuedTotal = result
                queued = 0
            }

            // Copy from emissionBuf to output — per-channel segments.
            // emissionBuf layout: [ch0:0..EMISSION_BLOCK_BYTES-1][ch1:EMISSION_BLOCK_BYTES..]
            val remaining = bytesPerChannel - deliveredPerChannel
            val cycleRemPerChannel = queuedTotal - queued
            val copyPerChannel = minOf(remaining, cycleRemPerChannel)

            for (ch in 0 until nChannels) {
                val src = ch * EMISSION_BLOCK_BYTES + queued
                val dst = ch * bytesPerChannel + deliveredPerChannel
                System.arraycopy(emissionBuf, src, output, dst, copyPerChannel)
            }

            queued += copyPerChannel
            deliveredPerChannel += copyPerChannel
        }

        return deliveredPerChannel
    }

    /**
     * Seek to a raw-equivalent DSD per-channel byte offset.
     *
     * Overrides the base-class stream-reopen/skip seek — incompatible with a
     * compressed source. Delegates to [WavpackDsdNativeBridge.seekTo] which walks
     * the WavPack block index.
     *
     * Caller-side ms→bytes math (`ms × dsdBitRateHz / 8000`) is unchanged;
     * the semantics diverge inside this override only.
     * (Polymorphic via [com.voxmachinaaudio.player.heretical.dsd.DsdByteSource].)
     *
     * @param dsdByteOffsetPerChannel Target per-channel byte offset (uncompressed-
     *   equivalent, 0-based).
     * @return Actual aligned per-channel byte offset landed on (≥ 0).
     * @throws WavpackDsdNativeException if the native seek reports an error.
     */
    override fun seekTo(dsdByteOffsetPerChannel: Long): Long {
        val clamped = dsdByteOffsetPerChannel.coerceAtLeast(0L)
        // Invalidate queued emission buffer BEFORE the native call.
        // If the bridge throws, prior queued/queuedTotal values from the pre-seek logical
        // position must not survive into a caller-retry path — the next readBytes would
        // otherwise copy 3072 stale bytes from emissionBuf before refetching, mixing
        // pre-seek and post-seek (or pre-seek-error) bytes into the output.
        queued = 0
        queuedTotal = 0
        val result = nativeBridge.seekTo(nativeHandle, clamped)
        if (result < 0L) {
            // Native seek failed — cursor state is undefined; force exhaustion so a
            // caller-retry returns 0 (EOF) rather than emitting garbage from a half-seeked
            // engine. Caller is expected to close-on-exception per the lifecycle contract;
            // this is defense-in-depth.
            _isExhausted = true
            val err = nativeBridge.lastError(nativeHandle)
            throw WavpackDsdNativeException(
                "WavpackDecodingDsdByteSource.seekTo($clamped): native error $result",
                nativeError = err,
            )
        }
        _isExhausted = false
        return result
    }

    /**
     * Close the native decoder and release the FD.
     *
     * Idempotent — safe to call multiple times.
     */
    override fun close() {
        _isExhausted = true
        nativeBridge.close(nativeHandle)
        // Chain to base-class close() — currently a no-op (closes placeholder
        // ByteArrayInputStream) but future base-class evolution (e.g., a registry-
        // unregister hook) would silently bypass subclass instances without this call.
        // Defensive forward compatibility.
        super.close()
    }

    /**
     * Optimized direct-fill when the caller requests exactly one emission cycle.
     *
     * Avoids per-byte copy overhead when [bytesPerChannel] == 4096.
     */
    private fun fillDirectCycle(output: ByteArray): Int {
        val result = nativeBridge.readEmissionCycle(nativeHandle, emissionBuf)
        return when {
            result == 0 -> {
                _isExhausted = true
                0
            }
            result < 0 -> {
                val err = nativeBridge.lastError(nativeHandle)
                throw WavpackDsdNativeException(
                    "WavpackDecodingDsdByteSource.fillDirectCycle: native error $result",
                    nativeError = err,
                )
            }
            result == EMISSION_BLOCK_BYTES -> {
                // Full cycle — bulk copy. Layout matches: both emissionBuf
                // and output are [ch0 4096B][ch1 4096B] for stereo.
                // Use the semantically-named `emissionCycleSize` field
                // `emissionBuf.size` happens to equal it
                // by construction at line 160, but pins the intent and prevents
                // a future call-site that passes a smaller `output` buffer from
                // ArrayIndexOutOfBoundsException at a confusing site.
                System.arraycopy(emissionBuf, 0, output, 0, emissionCycleSize)
                EMISSION_BLOCK_BYTES
            }
            else -> {
                // Short positive — final partial cycle at audio extent end.
                // emissionBuf still strides per channel by EMISSION_BLOCK_BYTES,
                // but only the first `result` bytes per channel are valid;
                // the remaining (EMISSION_BLOCK_BYTES - result) bytes of each
                // channel slot are stale from a prior full cycle. Copy only
                // the valid bytes per channel into the corresponding slots
                // in `output` at stride `result` (the readBytes contract: the planar
                // stride EQUALS the returned count; the caller has sized `output` to
                // one full cycle because bytesPerChannel == EMISSION_BLOCK_BYTES here).
                // A plain System.arraycopy of the
                // whole emissionBuf would re-emit stale tail bytes and the fast
                // path would always report EMISSION_BLOCK_BYTES regardless of
                // actual native delivery.
                for (ch in 0 until nChannels) {
                    System.arraycopy(
                        emissionBuf, ch * EMISSION_BLOCK_BYTES,
                        output, ch * result,
                        result,
                    )
                }
                result
            }
        }
    }

    companion object {
        /** Fixed emission-cycle block size per channel (byte-layout handoff contract). */
        const val EMISSION_BLOCK_BYTES = 4096
    }
}
