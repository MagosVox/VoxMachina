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
import android.util.Log
import com.voxmachinaaudio.player.audio.wavpack.WavpackHeaderProbe
import kotlinx.coroutines.CancellationException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.URLDecoder

/**
 * Parse a DSF/DFF header from a URI per the witness law (scoped below).
 *
 * Returns [DsdStreamInfo] when the file is a recognized DSD container; null otherwise.
 *
 * **Witness law (single doctrine):** label witnesses (MIME,
 * URI-path-segment extension, displayName extension) are *positive admissions*. If any
 * container-specific label witness fires, the file is admitted to its declared container
 * path (DSF or DFF) and the magic-byte sniff is **not** consulted as a witness. Since R4
 * as amended the label-positive path peeks the
 * opened stream's first four bytes on that SAME open and routes a mislabelled SIBLING DSD
 * container (`.dsf` label on `FRM8` bytes, `.dff` on `DSD `, either on `wvpk`) to its real
 * parser; a non-DSD magic under a DSD label keeps the label's parser and its plain
 * mismatch → null. Magic is the silent-witness fallback — fires when every
 * container-specific label witness is silent (or when the container-ambiguous `audio/dsd`
 * MIME is present).
 *
 * Order of consultation:
 *   1. **Container-specific MIME** ([DSD_DSF_MIMES] / [DSD_DFF_MIMES])
 *   2. **URI path-segment extension** (`Uri.lastPathSegment` ending `.dsf`/`.dff`)
 *   3. **`displayName` extension** (existing, retained for back-compat)
 *   4. **Container-ambiguous MIME ([DSD_GENERIC_MIMES]) OR all-silent fallback** → magic
 *      sniff. `"DSD "` → DSF, `"FRM8"` → DFF, `"wvpk"` → WavPack-DSD via
 *      [WavpackHeaderProbe.parseFromStream], anything else → null.
 *
 * **wvpk arm wired.** The `wvpk` magic-byte arm is live as of
 * [WavpackDecodingDsdByteSource] and [DsdStreamUtils.chooseDsdByteSource] are
 * in place, so a non-null WVDSD [DsdStreamInfo] returned from this probe is safe to
 * hand to `chooseDsdByteSource` without reaching the raw [DsdStreamUtils.openDsdByteSource]
 * guard. The WavPack-DSD probe requires a [Context] for [WavpackHeaderProbe.parse];
 * callers that have a [Context] (prewarm paths) receive WVDSD info; label-positive `.wv`
 * paths in [DsdHeaderProbe.parseDsdHeader] dispatch through [WavpackHeaderProbe.parseFromStream]
 * when available.
 *
 * Positive non-DSD MIMEs (e.g. `audio/flac`, `audio/mpeg`) short-circuit to null without
 * any IO — the trust-positive-labels doctrine forbids the sniff overturning a positive
 * non-DSD label. Scope (Charter §XI.1 — received bytes are
 * witnessed before any fidelity claim, and §XI.1 outranks the label doctrine): the doctrine
 * holds only where the label is a locally-witnessed fact, and is excluded on two lanes.
 * (1) Where the label is a server's claim (the HTTP branch of
 * `QueueEventBridge.tryParseDsdHeaderSuspending`) the caller passes `trustPositiveLabels =
 * false` and the magic-byte sniff runs regardless. (2) Where a local file's label cannot be
 * verified by the Engine's own witness — its container refused by the in-house parser after
 * the magic was recognised, or its DSD rate outside the table the Engine models — the label
 * is never trusted through to a decoder that accepts on magic alone: an opted-in caller
 * (`rethrowStructuralReject`) receives a typed refusal, and a null `dsdRate` is refused by
 * the consumer (R5), never a silent null that FFmpeg then decodes to PCM. On either lane a
 * label naming the wrong DSD container is routed by the bytes' real magic (R4 as amended).
 * An opted-in caller (rethrowStructuralReject) receives a typed refusal; callers that keep
 * the default still receive a plain null.
 *
 * **IO injection:** [openStream] is the test seam — production callers pass
 * `appContext.contentResolver::openInputStream`; tests inject a fake `(Uri) -> InputStream?`
 * lambda. The function-typed parameter sidesteps the final-method limitation on Android's
 * `ContentResolver.openInputStream` stub (the project has no MockK/Mockito) and yields
 * the cleanest possible test seam: pure-JVM unit tests with no subclassing required.
 *
 * **Cancellation discipline (lambda injection):** [ensureActive] is
 * invoked at function entry, between sniff-close and re-open, AND before parser
 * invocation. The lambda contract is `() -> Unit` where the implementation **MUST throw
 * `CancellationException` on cancellation** — passive `Job.isActive` checks that return
 * Unit silently are doctrinally insufficient.
 *
 * The outer `catch (e: Exception)` rethrows `CancellationException` before logging and
 * returning null — without this guard, the swallow-trap silently absorbs the cancel
 * signal (the calling coroutine never observes cancellation).
 *
 */
internal fun parseDsdHeader(
    uriString: String,
    displayName: String,
    mimeType: String? = null,
    openStream: (String) -> InputStream?,
    /**
     * Resolves a URI string to file size in bytes, returning `-1L` on failure / non-regular
     * FD / unknown-size SAF or content-provider FD. Default returns `-1L` (unknown-size
     * sentinel handled by [DffContainerParser.parse]'s I3 carve-out).
     *
     */
    openSize: (String) -> Long = { -1L },
    ensureActive: () -> Unit = {},
    /**
     * DFF classification strategy (
     * the DFF header-probe reroute; reshaped to the function-typed collaborator-seam
     * idiom of [openStream]/[openSize]/[ensureActive]).
     *
     * The default routes through the full [DffContainerParser.parse] — byte-identical
     * behavior for every local caller. The single HTTP probe call site
     * (`QueueEventBridge.tryParseDsdHeaderSuspending`) overrides to the
     * forward-minimal [DffContainerParser.locateDataChunk] walk
     * (`DffSelfWitness.toStreamInfo`): parse()'s data-chunk arm skips the ENTIRE
     * audio payload, which EOFs inside the HTTP probe's 512-byte capture for any
     * real `.dff` file — so DFF-over-HTTP never classified as DSD (the earlier
     * truncation defect the reroute cures). [openSize] is consulted only by
     * the default full-parse route — locateDataChunk trusts the FRM8-declared
     * formDataSize, which a header-only walk never exceeds. DSF and wvpk arms are
     * untouched — their parsers are already forward-minimal within the capture.
     */
    dffClassify: (InputStream) -> DsdStreamInfo = { s ->
        DffContainerParser.parse(s, openSize(uriString)).toStreamInfo()
    },
    /**
     * Provenance switch for the trust-positive-labels short-circuit
     * `true` (default) keeps the short-circuit — byte-identical for
     * every local caller, whose label is a locally-witnessed fact. `false` is passed ONLY
     * where the label is a server's unauthenticated claim (the HTTP branch of
     * `QueueEventBridge.tryParseDsdHeaderSuspending`): a positive non-DSD MIME then no
     * longer suppresses the magic-byte sniff, so a mislabelled network DSD is witnessed by
     * its bytes (Charter §XI.1).
     */
    trustPositiveLabels: Boolean = true,
    /**
     * Opt-in typed signal for a STRUCTURAL parse reject
     * `false` (default) is byte-identical to the historical behaviour for every
     * consumer — the probe's own catch logs and returns `null`, so `Assay` and `Loudness` are
     * untouched (the playback service's heretical host witness opts in). `true`
     * rethrows a reject the in-house parser raised AFTER recognising the container's magic
     * ([DsfParseException.structural] / [DffParseException.structural]) as
     * [DsdStructuralRejectException], so the caller can
     * refuse the track with a witnessed readout instead of letting `null` fall through to
     * FFmpeg, whose magic-only probe accepts what our strict parser refuses. R4 as amended:
     * a magic mismatch against a SIBLING DSD magic (`.dsf` label on
     * `FRM8` bytes, `.dff` on `DSD `, either on `wvpk`) routes by the real magic on the
     * label-positive path; a non-DSD magic under a DSD label stays plain `null` (R4: it
     * means "not DSD"); a truncated read also stays plain `null` - the read ended before the
     * container's shape could be judged, so it is neither accepted nor refused as structure.
     * An unmodelled DSD *rate* is never a
     * structural reject here — it is consumed as a null rate by callers (R5).
     */
    rethrowStructuralReject: Boolean = false,
): DsdStreamInfo? {
    // ── Witness 1: container-specific MIME ────────────────────────────────────
    // Parameterised spellings (`audio/x-dsf; charset=binary`) are matched on the bare
    // media type: strip any `;` parameters and trim before the modelled-set lookups.
    val mime = mimeType?.substringBefore(';')?.trim()?.lowercase()
    val isDsfByMime = mime in DSD_DSF_MIMES
    val isDffByMime = mime in DSD_DFF_MIMES
    val isDsdGenericMime = mime in DSD_GENERIC_MIMES

    // ── Witness 2: URI path-segment extension ────────────────────────────────
    // Pure-JVM string parsing — avoids `android.net.Uri.parse` which is unstubbed in
    // unit tests (`isReturnDefaultValues=true` returns null, then `.lastPathSegment`
    // would NPE). For SAF document URIs and file:// URIs, the last `/`-segment carries
    // the filename. For MediaStore content URIs (content://media/external/audio/media/N),
    // it returns the numeric ID — silent witness for the tester's pathology.
    val uriLastSegment = uriString.substringBeforeLast('?').substringBeforeLast('#')
        .substringAfterLast('/')
        .let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
    val isDsfByUri = uriLastSegment.endsWith(".dsf", ignoreCase = true)
    val isDffByUri = uriLastSegment.endsWith(".dff", ignoreCase = true)

    val isDsfByDisplayName = displayName.endsWith(".dsf", ignoreCase = true)
    val isDffByDisplayName = displayName.endsWith(".dff", ignoreCase = true)

    val isDsf = isDsfByMime || ((isDsfByUri || isDsfByDisplayName) && !isDffByMime)
    val isDff = isDffByMime || ((isDffByUri || isDffByDisplayName) && !isDsfByMime)

    // ── Witness 4: magic-byte sniff (universal fallback) ─────────────────────
    // R4 as amended: the label-positive path
    // below ALSO peeks the first four bytes of its single open, so a label naming the
    // wrong SIBLING DSD container is routed by the real magic; a non-DSD magic under a
    // DSD label stays the label parser's plain mismatch → null, never structural.
    val needsMagicSniff = !isDsf && !isDff
    // WavPack MIMEs are sniff-eligible — the `wvpk` magic arm routes
    // them to WavpackHeaderProbe. Do not short-circuit them.
    val isWavpackMime = mime in WAVPACK_SNIFFABLE_MIMES
    if (trustPositiveLabels && needsMagicSniff && !isDsdGenericMime && !isWavpackMime &&
        mime != null && !mime.startsWith("application/octet-stream")
    ) {
        // Trust-positive-labels short-circuit: when MIME positively asserts a non-DSD
        // codec (audio/flac, audio/mpeg, etc.), skip the sniff IO. The sniff cannot
        // overturn a positive non-DSD label under the witness doctrine. Saves one
        // binder IPC per non-DSD track on null-MIME-rare-case paths.
        return null
    }

    return try {
        // Cancellation checkpoint at entry — sniff path performs IO; honor cancel
        // before opening any stream.
        ensureActive()

        if (needsMagicSniff || isDsdGenericMime) {
            val sniffStream = openStream(uriString) ?: return null
            val resolvedKind: SniffedKind = sniffStream.use { s ->
                val magic = ByteArray(4)
                val n = s.read(magic)
                if (n < 4) return@use null
                when (String(magic, Charsets.US_ASCII)) {
                    "DSD " -> SniffedKind.DSF
                    "FRM8" -> SniffedKind.DFF
                    // wvpk arm: WavpackDecodingDsdByteSource + chooseDsdByteSource
                    // handle it, so surfacing WVDSD info through this chain does not reach
                    // openDsdByteSource's compressed-DSD guard.
                    "wvpk" -> SniffedKind.WAVPACK
                    else -> null
                }
            } ?: return null

            // Cancellation checkpoint between sniff-close and re-open — cooperative
            // termination point per I13. Lambda MUST throw CancellationException.
            ensureActive()

            val freshStream = openStream(uriString) ?: return null
            return freshStream.use { fs ->
                // Cancellation checkpoint before parser invocation — second I13 point.
                ensureActive()
                when (resolvedKind) {
                    SniffedKind.DSF -> DsfContainerParser.parse(fs).toStreamInfo()
                    SniffedKind.DFF -> dffClassify(fs)
                    SniffedKind.WAVPACK -> {
                        // parseFromStream does not need a Context — operates on the
                        // already-opened stream. fileSize unknown at this point (-1).
                        WavpackHeaderProbe.parseFromStream(fs, fileSize = -1L)
                    }
                }
            }
        }

        // Label-positive path (witnesses 1-3): MIME, URI ext, or displayName ext fired.
        //
        // R4 as amended: the label chooses
        // the parser ONLY when the bytes do not name a sibling DSD container. The first four
        // bytes are peeked on the SAME open and pushed back — a label that matches its bytes
        // takes the parser it always took, with zero extra opens. A `.dsf` label on
        // `FRM8` bytes (or `.dff` on `DSD `, either on `wvpk`) is routed by the real magic
        // instead of dying in the wrong parser's plain magic mismatch → null → FFmpeg decoding
        // it silently (the failure class this probe prevents). A non-DSD magic under a DSD label is NOT
        // made structural: it keeps the pre-existing label dispatch, whose plain mismatch lands
        // in the catch below as null (R4: it means "not DSD"). A read shorter than four bytes
        // likewise keeps the label dispatch, whose EOF is plain.
        //
        // The peek is a PushbackInputStream, deliberately NOT a BufferedInputStream
        // mark/reset. A BufferedInputStream keeps its mark live until its 8 KiB buffer is
        // exhausted, and while it is live `skip()` returns 0 at end of file where the raw
        // FileInputStream skipped n; the DSDIFF parser skips the data chunk by its DECLARED
        // size, so a local DFF under 8 KiB that declares more audio than it holds parsed to an
        // info object on the raw stream and to a plain EOF null behind the buffer. A
        // PushbackInputStream delegates `skip()` to the underlying stream once its four pushed-back
        // bytes are consumed, so the parser sees the raw stream's behaviour.
        val labelStream = openStream(uriString) ?: return null
        PushbackInputStream(labelStream, 4).use { s ->
            val peek = ByteArray(4)
            var peeked = 0
            while (peeked < 4) {
                val r = s.read(peek, peeked, 4 - peeked)
                if (r < 0) break
                peeked += r
            }
            s.unread(peek, 0, peeked)
            val realMagic = if (peeked == 4) String(peek, Charsets.US_ASCII) else null
            when (realMagic) {
                "DSD " -> DsfContainerParser.parse(s).toStreamInfo()
                "FRM8" -> dffClassify(s)
                "wvpk" -> WavpackHeaderProbe.parseFromStream(s, fileSize = -1L)
                else -> if (isDsf) {
                    DsfContainerParser.parse(s).toStreamInfo()
                } else {
                    // DFF strategy seam — see the [dffClassify] parameter KDoc.
                    dffClassify(s)
                }
            }
        }
    } catch (e: Exception) {
        // rethrow CancellationException so the
        // calling coroutine observes cancellation. Without this guard, the
        // CancellationException is silently absorbed (it is an Exception subclass
        // in Kotlin) and the function returns null — the prewarm marches forward
        // on a cancelled job.
        if (e is CancellationException) throw e
        if (rethrowStructuralReject && e.isStructuralDsdReject()) {
            Log.w("DsdHeaderProbe", "DSD header structurally rejected for $displayName: ${e.message}")
            throw DsdStructuralRejectException(e.message ?: "malformed DSD container", e)
        }
        Log.w("DsdHeaderProbe", "DSD header parse failed for $displayName: ${e.message}")
        null
    }
}

/**
 * Thrown by [parseDsdHeader] ONLY when the caller opted in via `rethrowStructuralReject`
 * and the in-house DSF/DSDIFF parser refused a container whose magic it had recognised
 * (the typed marker for "DSD, but structurally
 * refused"). [cause] is the original parser exception; [message] carries its diagnostic
 * text, which is for logs only and is never listener copy.
 */
internal class DsdStructuralRejectException(
    message: String,
    cause: Throwable,
) : Exception(message, cause)

private fun Exception.isStructuralDsdReject(): Boolean =
    (this is DsfParseException && structural) || (this is DffParseException && structural)

/**
 * Magic-byte sniff result — tri-state distinguishing DSF, DFF, and WavPack-DSD.
 *
 * `WAVPACK` arm added. The previous Boolean encoded only
 * DSF (true) vs DFF (false); a sealed enum cleanly expresses the three-way branch.
 */
internal enum class SniffedKind { DSF, DFF, WAVPACK }

/** DSD MIME types recognized by MediaStore. Mirrors SongEntity / QueueEventBridge. */
internal val DSD_DSF_MIMES = setOf("audio/dsf", "application/dsf", "audio/x-dsf")
internal val DSD_DFF_MIMES = setOf("audio/dff", "application/dff", "audio/x-dff")
// `audio/x-dsd` is a container-ambiguous DSD MIME (peer of `audio/dsd`) — admitted to
// the generic-sniffable set so it triggers magic-byte sniff for DSF/DFF disambiguation.
// Rationale: `SongEntity.DSD_MIME_TYPES` accepts it on read and `LibraryScreen` UI
// displays it as DSD; without this admission, a stored row with `mimeType = audio/x-dsd`
// would hit the trust-positive-labels short-circuit and never reach the DSD path.
// Single DSD MIME doctrine from ingress through playback (Charter B3).
internal val DSD_GENERIC_MIMES = setOf("audio/dsd", "audio/x-dsd")

/**
 * WavPack MIME types that admit to the magic-byte sniff path.
 *
 * When a track arrives with one of these MIMEs and no container-specific label witness,
 * the sniff fires and `wvpk` magic routes to [WavpackHeaderProbe.parseFromStream].
 * These are not included in [DSD_GENERIC_MIMES] — the WavPack-DSD sniff dispatches
 * via [SniffedKind.WAVPACK], not through DSF/DFF disambiguation.
 */
internal val WAVPACK_SNIFFABLE_MIMES = setOf("audio/x-wavpack", "audio/wavpack")
