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

import android.content.Context
import android.net.Uri
import com.voxmachinaaudio.player.audio.wavpack.MultichannelWvdsdCause
import com.voxmachinaaudio.player.audio.wavpack.MultichannelWvdsdUnsupportedException
import com.voxmachinaaudio.player.audio.wavpack.WavpackDecodingDsdByteSource
import com.voxmachinaaudio.player.audio.wavpack.WavpackDsdBridgeApi
import com.voxmachinaaudio.player.audio.wavpack.WavpackDsdNativeBridge
import com.voxmachinaaudio.player.audio.wavpack.WavpackDsdNativeException
import com.voxmachinaaudio.player.audio.wavpack.WavpackEngineErrorCodes
import java.io.InputStream

/**
 * Shared DSD stream utilities — single object hosting three distinct concerns for the
 * DSD pipeline, co-located so prewarm / cold-start / session-creation paths share one
 * source of truth per concern.
 *
 *  1. **Stream positioning** ([robustSkip], [openAndSkipToData], [openDsdByteSource]) —
 *     the open-and-skip pattern shared across prewarm, cold start, and session creation.
 *     Open a fresh InputStream from the URI factory, skip to the byte offset, return the
 *     positioned stream. Original concern of this file pre-Folded-Cadence.
 *
 *  2. **Byte-source dispatch** ([chooseDsdByteSource]) — single source of dispatch truth
 *     for [DsdByteSource] subtype selection per [DsdStreamInfo.compressionType]
 *     (`"DSD"` → raw, `"WVDSD"` → WavPack-DSD native bridge, `"DST"` → DST native bridge).
 *     Extracted to this file to enforce
 *     C1 code-level discipline across cold-start and prewarm paths. Crash-loud on
 *     unrecognized `compressionType` (exhaustive-dispatch invariant).
 *
 *  3. **Envelope derivation** ([deriveDsdEnvelope]) — single source of envelope-axis
 *     truth for the four DSD `forDsd` call sites (Dispatcher × 1 + QueueEventBridge × 3).
 *     Trivial passthrough of the parser-stamped [DsdStreamInfo.dsdContainer]
 *     Retires the
 *     earlier`compressionType + interleaveMode` discriminator-chain anti-pattern;
 *     each DSD parser owns its own envelope identity at construction time.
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
     * **C1 code-level reinforcement.** This function is the
     * raw-DSD-only path. Compressed-DSD sources (WVDSD,
     * future DST) MUST route through `SessionCreationDispatcher.acquireDsdByteSource`'s
     * `when`-on-`compressionType` dispatch — not through this function. The
     * guard below fires a typed [IllegalStateException] if invoked with a
     * compressed-DSD [streamInfo], rather than letting the base class's
     * `init { require }` fire as an opaque `IllegalArgumentException`. Doctrine
     * + code, not doctrine alone.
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
                "'${streamInfo.compressionType}'; route via " +
                "SessionCreationDispatcher.acquireDsdByteSource (Folded Cadence G4 dispatch)"
        }
        val stream = openAndSkipToData(streamFactory, streamInfo.dataOffset) ?: return null
        // Wrap the non-null factory for the DsdByteSource constructor.
        // The factory may return null from ContentResolver; the DsdByteSource
        // constructor requires non-null, so we use !! (will crash on seek if
        // the content URI becomes invalid — acceptable, same as any FD-based source).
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
     * [DsdByteSource] subtype. **Every site that constructs a [DsdByteSource] over
     * a DSD stream MUST route through this function** — direct construction bypasses
     * the compressed-DSD dispatch and violates C1.
     * `chooseDsdByteSource` lives in this file as the single
     * source of dispatch truth for both cold-start and prewarm paths.
     *
     * Dispatch arms:
     *  - `"DSD"` (trimEnd) — raw DSF/DFF source; delegates to [openDsdByteSource].
     *  - `"WVDSD"` — WavPack-compressed DSD; opens the file via
     *    [ContentResolver.openFileDescriptor] → [ParcelFileDescriptor.detachFd] →
     *    [WavpackDsdNativeBridge.open] → [WavpackDecodingDsdByteSource].
     *    **Multichannel ceiling + authority-divergence guards:**
     *     - `streamInfo.channelCount > `[WavpackDsdNativeBridge.MAX_CHANNELS] refuses
     *       BEFORE the FD is opened — the only siting that covers all three callers
     *       reaching this function ahead of classification (cold-start, DoP/native
     *       prewarm, and [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDecoder]'s
     *       direct call).
     *     - After a successful native open, `WavpackDsdNativeBridge.channels(handle)`
     *       (native truth) is compared against `streamInfo.channelCount` (probe
     *       truth, first-physical-block-only). Divergence — e.g. a mask-absent
     *       multichannel file the probe under-reads as 2ch but the engine sums to a
     *       higher true count — refuses and closes the handle. A ceiling check alone
     *       never catches this case, since the under-reported count is still under
     *       ceiling.
     *    Both fire [MultichannelWvdsdUnsupportedException] (subclass of
     *    [WavpackDsdNativeException]) — never a silent fallback to an assumed count.
     *  - `"DST"` — DST-compressed DSDIFF; opens the file via
     *    [ContentResolver.openFileDescriptor] → [ParcelFileDescriptor.detachFd] →
     *    [DstNativeBridge.open] → [DstDecodingDsdByteSource].
     *    The exhaustive `when` is runtime-enforced (I3).
     *  - `else` — runtime `error()` crash-loud with the codec name. No silent
     *    fall-through to FFmpeg PCM. (exhaustive `when`.)
     *
     * **`compressionType` trailing-space discipline:** comparison is always via
     * `trimEnd()`. The `"DSD "` value is a CMPR-format artifact; do not rely on
     * the trailing space for semantic identity.
     *
     * @param streamInfo DSD stream metadata from [WavpackHeaderProbe] or the DSF/DFF
     *   parsers. Must carry a supported [DsdStreamInfo.compressionType].
     * @param streamFactory Factory for raw InputStream (used on the `"DSD"` path only;
     *   the WVDSD path opens its own FD via [context] + [uri]).
     * @param context [Context] for [ContentResolver.openFileDescriptor] on the WVDSD path.
     * @param uri Content [Uri] for the source file (used on the WVDSD path).
     * @return The constructed [DsdByteSource], or null when the `"DSD"` path fails to
     *   open the stream. The WVDSD path throws [WavpackDsdNativeException] on bridge
     *   failure (never returns null — bridge errors are hard failures).
     * @throws WavpackDsdNativeException if the WVDSD native bridge fails to open.
     * @throws MultichannelWvdsdUnsupportedException (subclass of
     *   [WavpackDsdNativeException]) if `streamInfo.channelCount` exceeds
     *   [WavpackDsdNativeBridge.MAX_CHANNELS], or if the probe's channel count
     *   diverges from what the native engine determines once opened.
     * @throws IllegalStateException if `compressionType` is unrecognized (crash-loud,
     *   exhaustive `else` arm).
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

            "WVDSD" -> {
                // Ceiling check — probe truth, fires BEFORE openFileDescriptor/detachFd
                // (the only siting that
                // covers all three callers reaching this function ahead of
                // classification — cold-start, prewarm, and LoudnessMeasurementDecoder's
                // direct call).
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

            "DST" -> {
                // Dispatch arm.
                // Mirrors the WVDSD arm exactly: PFD detach → native bridge open
                // with (detachedFd, dataOffset). The DST file engine reads the
                // FRM8/PROP/DST/FRTE envelope itself; the dataOffset argument is
                // the base offset of the DSDIFF container (typically 0).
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
                // `dataOffset = 0L` design intent.
                // The native DST file engine reads the FRM8 magic from this
                // absolute offset and walks the container envelope itself
                // (PROP, DST, FRTE) starting there. Standalone `.dff` files
                // place FRM8 at byte 0 of the file, so 0L is correct for every
                // current production path. The `streamInfo.dataOffset` field
                // (set by DffContainerParser to point at the DST chunk body)
                // is intentionally NOT passed here — the engine does its own
                // envelope walk and would mis-parse if handed a body offset.
                //
                // Future use case (DFF embedded in a container, e.g. an
                // archive wrapper): pass the container-base offset of the
                // embedded DSDIFF instead of 0L; the engine contract holds.
                // (No change required today.)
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

            else -> error(
                "chooseDsdByteSource: unrecognised compressionType " +
                    "'${streamInfo.compressionType}' — no dispatch arm for this codec. " +
                    "Add a `when` arm in DsdStreamUtils.chooseDsdByteSource. " +
                    "(Folded Cadence G4 I3 exhaustive-dispatch invariant.)"
            )
        }
    }

    /**
     * WVDSD post-open wiring: [bridge].open → handle-zero check → §2
     * authority-divergence compare-and-refuse → byte source construction.
     *
     * Extracted from the WVDSD arm of [chooseDsdByteSource]
     * — a pure extraction, not a behavior change —
     * so the divergence-refusal enforcement point (the sharpest finding of the
     * work: "the engine is the sole authority on channel count") is host-JVM
     * testable with a fake [WavpackDsdBridgeApi] and a fabricated [detachedFd],
     * with no real [Context] / [android.content.ContentResolver] /
     * [android.os.ParcelFileDescriptor] involved at all. Robolectric was
     * evaluated for this purpose and rejected: `ParcelFileDescriptor.detachFd()`
     * throws `NoSuchMethodError: FileDescriptor.getOwnerId$()` under this
     * project's Robolectric 4.13 / JDK 21 combination regardless of `@Config`
     * SDK level (28/30/33/34 all reproduce it) — an environment defect
     * independent of its own wiring, not a route to this test.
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
            // refusal — the native layer moved every kUnsupportedChannels / kGroupInconsistent
            // refusal into native OpenFd, so it surfaces here as a 0L handle, not as
            // a distinguishable return path. Without this classification every one of
            // those refusals fell through as a generic WavpackDsdNativeException,
            // which humanizeSessionError cannot map to a named summary — the
            // intended deliverable (listener-ready refusal reasons) never
            // reached the listener. [err] is already listener-ready native prose
            // it becomes the exception message verbatim rather than
            // being re-paraphrased, so the two can never drift apart.
            //
            // refusalCause=LAYOUT_UNNAMEABLE: this field is unread on the sovereign
            // path today (see the class KDoc — kept in sync with the heretical
            // mirror so the two never diverge in shape). LAYOUT_UNNAMEABLE is the
            // truthful value: this open-time refusal never compares a probe count
            // against a native count (that's COUNT_DIVERGENCE, below) — it fires
            // because native could not name a speaker layout at all.
            val errorCode = bridge.lastErrorCode(handle)
            if (errorCode == WavpackEngineErrorCodes.UNSUPPORTED_CHANNELS ||
                errorCode == WavpackEngineErrorCodes.GROUP_INCONSISTENT
            ) {
                // The prior fallback
                // interpolated `$err` INSIDE the `ifBlank` branch that only runs
                // when `err` IS blank — it produced a summary ending in a bare em
                // dash with nothing after it. No developer-only detail is lost by
                // this fallback: native reported no error string for this refusal.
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
        // native engine sums group members . A mask-absent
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

    /**
     * Single source of envelope-axis truth for the four DSD `forDsd` call sites.
     *
     * Trivial passthrough of the parser-stamped
     * [DsdStreamInfo.dsdContainer] field.
     * Each DSD parser stamps the canonical envelope at construction; this helper
     * surfaces the verdict for the four invocation sites:
     *  - [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.buildDsdSourceMeta]
     *  - `QueueEventBridge.kt:2577` (event-bridge cold-start)
     *  - `QueueEventBridge.kt:6195` (DSD decimator prewarm)
     *  - `QueueEventBridge.kt:6481` (DoP and Native DSD payload)
     *
     * Returns null when no parser has stamped the field (older construction
     * paths or future DSD-class containers without a parser update). Surface
     * elides cleanly (mixed-provenance benign-degrade).
     *
     * **Witness-only operation** — does not consume `interleaveMode`,
     * `compressionType`, or any other field for derivation. The parser owns the
     * verdict; the helper is a one-line getter. (retires the
     * earlier`compressionType + interleaveMode` discriminator-chain
     * anti-pattern.)
     */
    fun deriveDsdEnvelope(
        streamInfo: DsdStreamInfo,
    ): com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope? = streamInfo.dsdContainer
}
