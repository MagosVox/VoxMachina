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

// MIRROR: copied from audio/dsd/DsdStreamUtils.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: DST and WVDSD are both implemented on this lane: they are decode-domain,
//   decompressing to raw DSD bytes consumed by the heretical decimator, NOT native-DSD transport.
//   Nothing is stubbed with error() in the dispatch; only an unknown codec name reaches the
//   crash-loud `else` arm. deriveDsdEnvelope() remains excluded (SourceEnvelope is a diagnostics
//   dependency not needed in the heretical pipeline).
package com.voxmachinaaudio.player.heretical.dsd

import android.content.Context
import android.net.Uri
import com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdCause
import com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdUnsupportedException
import com.voxmachinaaudio.player.heretical.wavpack.WavpackDecodingDsdByteSource
import com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdBridgeApi
import com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeBridge
import com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeException
import com.voxmachinaaudio.player.heretical.wavpack.WavpackEngineErrorCodes
import java.io.InputStream

/**
 * Shared DSD stream utilities for the heretical DSD→PCM pipeline.
 *
 * Three distinct concerns:
 *
 *  1. **Stream positioning** ([robustSkip], [openAndSkipToData], [openDsdByteSource]) —
 *     the open-and-skip pattern shared across pipeline entry points.
 *
 *  2. **Byte-source dispatch** ([chooseDsdByteSource]) — single source of dispatch truth
 *     for [DsdByteSource] subtype selection per [DsdStreamInfo.compressionType].
 *     Dispatches raw DSD, DST-compressed DSDIFF, and WavPack-compressed DSD (WVDSD).
 *     (DST/WVDSD are decode-domain, admitted.)
 *
 * deriveDsdEnvelope is NOT ported — heretical has no diagnostics.SourceEnvelope dependency.
 */
object DsdStreamUtils {

    /**
     * Skip exactly [count] bytes in the stream, handling partial skips.
     *
     * Falls back to read-and-discard when `skip()` returns 0.
     * Returns the actual number of bytes skipped (may be less on EOF).
     */
    fun robustSkip(stream: InputStream, count: Long): Long {
        var remaining = count
        while (remaining > 0) {
            val skipped = stream.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val n = stream.read()
                if (n < 0) break  // EOF
                remaining--
            }
        }
        return count - remaining
    }

    /**
     * Open a DSD stream and skip to the data offset.
     *
     * @param streamFactory Factory to open a fresh InputStream from the content URI.
     * @param dataOffset The byte offset where DSD data begins.
     * @return The positioned stream, or null if the stream couldn't be opened or
     *   the skip was incomplete.
     */
    fun openAndSkipToData(
        streamFactory: () -> InputStream?,
        dataOffset: Long,
    ): InputStream? {
        val stream = streamFactory() ?: return null
        val skipped = robustSkip(stream, dataOffset)
        if (skipped != dataOffset) {
            stream.close()
            return null
        }
        return stream
    }

    /**
     * Create a seekable [DsdByteSource] with a stream factory.
     *
     * Opens the initial stream, skips to dataOffset, and creates a
     * DsdByteSource backed by the factory for seek support.
     *
     * **Heretical pipeline: raw-DSD-only path.** Compressed-DSD sources (DST, WVDSD)
     * MUST route through [chooseDsdByteSource] — they use the native bridge path, not
     * this stream-based factory path.
     *
     * @return The positioned DsdByteSource, or null on stream-open failure.
     * @throws IllegalStateException if invoked with `compressionType != "DSD"`.
     */
    fun openDsdByteSource(
        streamFactory: () -> InputStream?,
        streamInfo: DsdStreamInfo,
    ): DsdByteSource? {
        check(streamInfo.compressionType.trimEnd() == "DSD") {
            "openDsdByteSource invoked for compressed-DSD source compressionType=" +
                "'${streamInfo.compressionType}'; heretical pipeline: route via " +
                "chooseDsdByteSource for DST/WVDSD (Wayward Fold Gate C)."
        }
        val stream = openAndSkipToData(streamFactory, streamInfo.dataOffset) ?: return null
        return DsdByteSource(
            streamFactory = { streamFactory()!! },
            stream = stream,
            streamInfo = streamInfo,
        )
    }

    /**
     * Single source of dispatch truth for DSD byte-source construction.
     *
     * Dispatches on [DsdStreamInfo.compressionType] to produce the correct
     * [DsdByteSource] subtype.
     *
     * Dispatch arms:
     *  - `"DSD"` (trimEnd) — raw DSF/DFF source; delegates to [openDsdByteSource].
     *  - `"DST"` — DST-compressed DSDIFF; opens via
     *    [android.content.ContentResolver.openFileDescriptor] →
     *    [android.os.ParcelFileDescriptor.detachFd] →
     *    [DstNativeBridge.open] → [DstDecodingDsdByteSource].
     *    `dataOffset = 0L`: the native DST file engine reads the FRM8/PROP/DST/FRTE
     *    envelope itself from the DSDIFF container base; it does NOT accept the
     *    chunk-body offset from [DsdStreamInfo.dataOffset].
     *    DST multichannel (up to 5.1) is supported — no pre-check.
     *  - `"WVDSD"` — WavPack-compressed DSD; opens via the same PFD pattern →
     *    [WavpackDsdNativeBridge.open] → [WavpackDecodingDsdByteSource].
     *    `dataOffset = streamInfo.dataOffset` (WavPack block walker requires the
     *    correct data offset; unlike DST it does not self-walk the container).
     *    **WVDSD multichannel ceiling + authority-divergence guards** (the ceiling is
     *    [WavpackDsdNativeBridge.MAX_CHANNELS], not 2):
     *    [WavpackDsdNativeBridge.MAX_CHANNELS]):
     *     - `streamInfo.channelCount > `[WavpackDsdNativeBridge.MAX_CHANNELS] refuses
     *       BEFORE the native open (and before the FD is opened).
     *     - After a successful native open, `WavpackDsdNativeBridge.channels(handle)`
     *       (native truth) is compared against `streamInfo.channelCount` (probe
     *       truth); divergence refuses and closes the handle — the engine is the
     *       sole authority on channel count.
     *    A third cause fires from within [openWvdsdByteSource]'s post-open-failure
     *    classification: a native `open()` failure carrying `kUnsupportedChannels` /
     *    `kGroupInconsistent` — the file declares no nameable speaker layout at all,
     *    which is NOT a count comparison. All three throw
     *    [MultichannelWvdsdUnsupportedException] (subclass of
     *    [WavpackDsdNativeException]); [MultichannelWvdsdUnsupportedException.refusalCause]
     *    (widened to a three-way enum) discriminates the causes so the factory can map to three distinct,
     *    individually-truthful `RejectionReason` values
     *    (`MULTICHANNEL_WVDSD_UNSUPPORTED` for ceiling-exceeded,
     *    `MULTICHANNEL_WVDSD_LAYOUT_UNNAMEABLE` for the open-time layout refusal,
     *    `MULTICHANNEL_WVDSD_LAYOUT_UNVERIFIABLE` for post-open divergence) — no
     *    message-string inspection required for any of the three.
     *  - `else` — runtime `error()` crash-loud with the codec name.
     *
     * **`compressionType` trailing-space discipline:** comparison is always via
     * `trimEnd()`. The `"DSD "` value is a CMPR-format artifact.
     *
     * @param streamInfo DSD stream metadata. Must carry a supported [DsdStreamInfo.compressionType].
     * @param streamFactory Factory for raw InputStream (used on the `"DSD"` path only).
     * @param context [Context] for ContentResolver on DST/WVDSD paths. Must be non-null
     *   when `compressionType` is `"DST"` or `"WVDSD"`.
     * @param uri Content [Uri] for the source file. Must be non-null for DST/WVDSD paths.
     * @return The constructed [DsdByteSource], or null when the `"DSD"` path fails to
     *   open the stream. DST/WVDSD paths throw on bridge failure — never return null.
     * @throws DstDecodeFailure if the DST native bridge fails to open.
     * @throws WavpackDsdNativeException if the WVDSD native bridge fails to open.
     * @throws MultichannelWvdsdUnsupportedException (subclass of [WavpackDsdNativeException])
     *   if `streamInfo.channelCount` exceeds [WavpackDsdNativeBridge.MAX_CHANNELS], or
     *   if the probe's channel count diverges from what the native engine determines
     *   once opened.
     * @param bridge WVDSD native-bridge implementation. Defaults to the concrete
     *   [WavpackDsdNativeBridge] singleton for all production callers.
     *   Widened onto the interface so this function's open→channels-compare
     *   →refuse wiring — the enforcement point of the authority rule — is
     *   host-JVM testable with a fake, not just the downstream byte source's buffer
     *   math.
     */
    fun chooseDsdByteSource(
        streamInfo: DsdStreamInfo,
        streamFactory: () -> InputStream?,
        context: Context?,
        uri: Uri?,
        bridge: WavpackDsdBridgeApi = WavpackDsdNativeBridge,
    ): DsdByteSource? {
        return when (streamInfo.compressionType.trimEnd()) {
            "DSD" -> openDsdByteSource(streamFactory, streamInfo)

            "DST" -> {
                // DST-compressed DSDIFF.
                // Mirrors the main-line audio/dsd/DsdStreamUtils.kt DST arm.
                // dataOffset = 0L: the native file engine reads FRM8 from the
                // DSDIFF container base and walks the envelope (PROP, DST, FRTE)
                // itself. streamInfo.dataOffset (chunk-body offset) must NOT be
                // passed — the engine would mis-parse from a body offset.
                // DST multichannel (up to 5.1) is supported; no pre-check.
                requireNotNull(context) {
                    "chooseDsdByteSource(DST): context must be non-null for DST dispatch"
                }
                requireNotNull(uri) {
                    "chooseDsdByteSource(DST): uri must be non-null for DST dispatch"
                }
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw DstDecodeFailure(
                        "chooseDsdByteSource(DST): ContentResolver returned null PFD for $uri"
                    )
                val detachedFd = pfd.detachFd()
                val handle = DstNativeBridge.open(
                    detachedFd = detachedFd,
                    dataOffset = 0L,
                )
                if (handle == 0L) {
                    val err = DstNativeBridge.lastError()
                    throw DstDecodeFailure(
                        "chooseDsdByteSource(DST): native bridge open failed for $uri — $err",
                        nativeError = err,
                    )
                }
                DstDecodingDsdByteSource(nativeHandle = handle, streamInfo = streamInfo)
            }

            "WVDSD" -> {
                // WavPack-compressed DSD.
                // Mirrors the main-line audio/dsd/DsdStreamUtils.kt WVDSD arm.
                // dataOffset = streamInfo.dataOffset: unlike DST, the WavPack block
                // walker requires the correct data offset and does NOT self-walk.
                //
                // WVDSD multichannel ceiling (the ceiling is
                // WavpackDsdNativeBridge.MAX_CHANNELS).
                // kUnsupportedChannels never crosses JNI (native collapses
                // all failures to handle 0 + an error string), so this Kotlin pre-check
                // fires BEFORE the native open, before openFileDescriptor/detachFd (the only siting covering all callers reaching this
                // function ahead of classification). The typed
                // MultichannelWvdsdUnsupportedException (subclass of WavpackDsdNativeException)
                // allows HereticalSessionFactory to discriminate by type — no message-string
                // inspection required. DST multichannel is NOT refused here
                // (the DST native decoder supports up to kMaxChannels = 8).
                if (streamInfo.channelCount > WavpackDsdNativeBridge.MAX_CHANNELS) {
                    throw MultichannelWvdsdUnsupportedException(
                        "This WavPack-DSD file cannot be decoded — declares " +
                            "${streamInfo.channelCount} channels, exceeding the Engine's " +
                            "${WavpackDsdNativeBridge.MAX_CHANNELS}-channel ceiling.",
                    )
                }
                requireNotNull(context) {
                    "chooseDsdByteSource(WVDSD): context must be non-null for WVDSD dispatch"
                }
                requireNotNull(uri) {
                    "chooseDsdByteSource(WVDSD): uri must be non-null for WVDSD dispatch"
                }
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw WavpackDsdNativeException(
                        "chooseDsdByteSource(WVDSD): ContentResolver returned null PFD for $uri"
                    )
                val detachedFd = pfd.detachFd()
                openWvdsdByteSource(
                    detachedFd = detachedFd,
                    streamInfo = streamInfo,
                    uri = uri,
                    bridge = bridge,
                )
            }

            else -> error(
                "chooseDsdByteSource: unrecognised compressionType " +
                    "'${streamInfo.compressionType}' — no dispatch arm for this codec. " +
                    "Add a `when` arm in heretical DsdStreamUtils.chooseDsdByteSource."
            )
        }
    }

    /**
     * WVDSD post-open wiring: [bridge].open → handle-zero check → §2
     * authority-divergence compare-and-refuse → byte source construction.
     *
     * Extracted from the WVDSD arm of [chooseDsdByteSource]
     * (a pure extraction, not a behavior change) —
     * so the divergence-refusal enforcement point (the sharpest finding of the
     * "the engine is the sole authority on channel count") is host-JVM
     * testable with a fake [WavpackDsdBridgeApi] and a fabricated [detachedFd],
     * with no real [Context] / [android.content.ContentResolver] /
     * [android.os.ParcelFileDescriptor] involved at all. Robolectric was
     * evaluated for this purpose and rejected: `ParcelFileDescriptor.detachFd()`
     * throws `NoSuchMethodError: FileDescriptor.getOwnerId$()` under this
     * project's Robolectric 4.13 / JDK 21 combination regardless of `@Config`
     * SDK level (28/30/33/34 all reproduce it) — an environment defect
     * independent of this fixup's own wiring, not a route to this test.
     *
     * @param detachedFd Detached FD from `pfd.detachFd()`. Production callers
     *   pass a real detached FD; tests may pass any `Int`, since only [bridge]
     *   consumes it and a fake bridge does not dereference it as a real FD.
     */
    @androidx.annotation.VisibleForTesting
    internal fun openWvdsdByteSource(
        detachedFd: Int,
        streamInfo: DsdStreamInfo,
        uri: Uri?,
        bridge: WavpackDsdBridgeApi,
    ): DsdByteSource {
        val handle = bridge.open(
            detachedFd = detachedFd,
            dataOffset = streamInfo.dataOffset,
        )
        if (handle == 0L) {
            val err = bridge.lastError()
            // An open() failure can BE a channel-layout
            // refusal — every kUnsupportedChannels / kGroupInconsistent
            // refusal is raised inside native OpenFd, so it surfaces here as a 0L handle, not as
            // a distinguishable return path. Without this classification every one of
            // those refusals fell through as a generic WavpackDsdNativeException,
            // which the session factory maps to the uninformative NO_AUDIO_SOURCE
            // reason. Those refusal reasons, listener-ready, never reached the listener. [err] is already listener-ready
            // native prose; it becomes the exception message verbatim
            // rather than being re-paraphrased, so the two can never drift apart.
            //
            // refusalCause=LAYOUT_UNNAMEABLE: this firing
            // site had been folded into the SAME cause as post-open probe-vs-native
            // divergence (causedByDivergence=true for both), which meant the
            // listener-facing text ("the declared channel count does not match what
            // the Engine's decoder determines once the file is opened") described a
            // count COMPARISON that never happened here — native refused because no
            // speaker layout could be named at all, before any count was compared to
            // anything. LAYOUT_UNNAMEABLE is its own third value precisely so this
            // site maps to its own truthful `RejectionReason` instead of borrowing
            // the divergence cause's text. See KDoc on
            // [MultichannelWvdsdUnsupportedException] and [MultichannelWvdsdCause].
            val errorCode = bridge.lastErrorCode(handle)
            if (errorCode == WavpackEngineErrorCodes.UNSUPPORTED_CHANNELS ||
                errorCode == WavpackEngineErrorCodes.GROUP_INCONSISTENT
            ) {
                // The fallback
                // interpolated `$err` INSIDE the `ifBlank` branch that only runs
                // when `err` IS blank — it produced a listener-facing summary
                // ending in a bare em dash with nothing after it. This fallback
                // carries no developer-only detail to preserve (there is none —
                // native reported no error string for this refusal), so it reads
                // as a clean, truthful sentence on its own.
                throw MultichannelWvdsdUnsupportedException(
                    err.ifBlank {
                        "This WavPack-DSD file's speaker layout could not be " +
                            "named by the Engine's decoder, and no further detail " +
                            "was reported."
                    },
                    refusalCause = MultichannelWvdsdCause.LAYOUT_UNNAMEABLE,
                )
            }
            throw WavpackDsdNativeException(
                "chooseDsdByteSource(WVDSD): native bridge open failed for $uri — $err",
                nativeError = err,
            )
        }
        // §2 authority-divergence refusal — the engine is the sole authority on
        // channel count. The probe read only the first physical block; the
        // native engine sums group members. A mask-absent
        // multichannel file's probe count (first-block truth) may under-report
        // relative to the engine's true summed count — a ceiling check alone
        // never fires here, because the under-reported count is still ≤ ceiling.
        val nativeChannelCount = bridge.channels(handle)
        if (nativeChannelCount != streamInfo.channelCount) {
            bridge.close(handle)
            throw MultichannelWvdsdUnsupportedException(
                "This WavPack-DSD file's channel count could not be established — " +
                    "admission declared ${streamInfo.channelCount} channel(s), the " +
                    "native engine reports $nativeChannelCount; refusing rather than " +
                    "playing under an assumed count.",
                refusalCause = MultichannelWvdsdCause.COUNT_DIVERGENCE,
            )
        }
        return try {
            WavpackDecodingDsdByteSource(nativeHandle = handle, streamInfo = streamInfo)
        } catch (e: WavpackDsdNativeException) {
            bridge.close(handle)
            throw e
        }
    }
}
