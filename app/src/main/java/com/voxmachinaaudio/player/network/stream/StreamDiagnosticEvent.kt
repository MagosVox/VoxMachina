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

package com.voxmachinaaudio.player.network.stream

/**
 * Tier-T3 event sealed class for observable state transitions in the network streaming path.
 *
 * **Reachable variants (five):**
 *
 * 1. [SeekRangeRequest] — a Range HTTP request was issued by [NetworkInputStream.seek].
 *    Emitted for both 206 and 200 responses; the event means "a Range request fired over
 *    the wire", not "the server honoured it".
 *
 * 2. [SeekUnsupported] — emitted exactly once per [NetworkInputStream] instance when the
 *    server returns HTTP 200 to a Range request, indicating Range is not supported. Gate is
 *    the `false→true` transition of [NetworkInputStream.rangeUnsupported]; single-caller
 *    discipline on the AVIO decoder thread guarantees monotonicity without atomic CAS.
 *
 * 3. [TranscodingDetected] — emitted by
 *    [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]
 *    at four sites, each carrying its own evidence:
 *    - Step 4, header evidence: [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.compare]
 *      returns [com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict.Transcoded];
 *      the event carries the original (pre-normalisation) advertised and observed MIME strings.
 *    - Step 6-bis, post-decode codec identity: the decoded codec name contradicts the
 *      advertised MIME; observed is the decoded codec name.
 *    - Step 6-bis-D, decoder-reported DSD: the decoder reported a DSD codec; observed is the
 *      decoded codec name and advertised may be the literal "no declared format".
 *    - Step 6-ter, numeric description: the advertised bit depth and sample rate contradict
 *      decode truth; advertised and observed are numeric descriptions, not MIME strings.
 *    No production code collects this flow today.
 *
 * 4. [TranscodingUnverifiable] — emitted when the comparator returns
 *    [com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict.Unverifiable]
 *    because the server omitted the `Content-Type` header. The advertised MIME from the
 *    DIDL-Lite `protocolInfo` may itself be null if the ContentDirectory did not provide it.
 *
 * 5. [NumericAttestationContradiction] — emitted when a LONE numeric catalog attestation
 *    (bit depth or sample rate, not both) contradicts decode truth and the stream is
 *    ADMITTED rather than refused (corroboration-weighted
 *    numeric witness). Inscribes the admitted-with-contradiction
 *    cohort so it stays measurable rather than silently swallowed.
 *
 * **Explicitly withdrawn variants (do NOT re-introduce):**
 * - `Starvation` — predicated on the ring-buffered `HttpStreamBuffer`, which does not exist.
 *   There is no ring buffer, no writer thread, no starvation condition at the byte-streaming layer.
 * - `BufferLevel(availableMs: Long)` — same dependency; eliminated alongside `Starvation`.
 *
 * **Diagnostic classification:** `diag.T3` — each variant is an observable state transition,
 * not a static snapshot (`diag.T1`) or periodic measurement (`diag.T2`/`diag.T4`).
 *
 * **Transport:** emitted via [StreamDiagnosticsPublisher.tryEmit] (non-blocking). Overflow
 * drops the oldest event per the publisher's explicit `BufferOverflow.DROP_OLDEST` policy.
 * Events are ephemeral diagnostic telemetry; no persistent log is maintained.
 */
sealed class StreamDiagnosticEvent {

    /**
     * A Range HTTP request was issued by [NetworkInputStream.seek] for [byteOffset].
     *
     * Emitted immediately before the HTTP call, after the zero-offset no-op guard —
     * i.e. only when a request actually goes over the wire. Both 206 and 200 server
     * responses follow this event; [SeekUnsupported] is a further event on the 200 path.
     */
    data class SeekRangeRequest(val byteOffset: Long) : StreamDiagnosticEvent()

    /**
     * The server returned HTTP 200 to a Range request, indicating Range is not supported.
     *
     * Emitted at most once per [NetworkInputStream] lifetime — on the `false→true`
     * transition of [NetworkInputStream.rangeUnsupported]. Monotonicity is guaranteed
     * by single-caller discipline: the FFmpeg AVIO layer invokes seek on a single decoder
     * thread per session; concurrent `seek()` on the same instance is not part of the
     * architectural contract.
     */
    data object SeekUnsupported : StreamDiagnosticEvent()

    /**
     * The stream's observed evidence contradicts what the catalog advertised, emitted at four
     * resolver sites (see the class KDoc, item 3).
     *
     * @param advertised By emission site: the MIME type from the DIDL-Lite `protocolInfo`
     *   field (pre-normalisation; Step 4, Step 6-bis); the same, or the literal
     *   "no declared format" when nothing was advertised (Step 6-bis-D, decoder-reported
     *   DSD); or a numeric description of the advertised bit depth and sample rate
     *   (Step 6-ter).
     * @param observed The contradicting evidence, by emission site: the `Content-Type`
     *   header value from the HTTP response (pre-normalisation; Step 4 header mismatch);
     *   the decoded FFmpeg codec name, e.g. "mp3" (Step 6-bis post-decode codec-identity
     *   check: the header was absent or erased, so the decoded
     *   bytes are the witness; and Step 6-bis-D, a DSD codec name); or a numeric description
     *   of the decoded bit depth and sample rate (Step 6-ter).
     */
    data class TranscodingDetected(
        val advertised: String,
        val observed: String,
    ) : StreamDiagnosticEvent()

    /**
     * The server omitted the `Content-Type` header; transcoding cannot be verified.
     *
     * @param advertised The MIME type from the DIDL-Lite `protocolInfo` field, or null if
     *   the ContentDirectory also omitted it.
     */
    data class TranscodingUnverifiable(val advertised: String?) : StreamDiagnosticEvent()

    /**
     * A LONE numeric catalog attestation contradicted decode truth on exactly
     * one dimension, and the stream was ADMITTED (
     * corroboration-weighted
     * witness: an uncorroborated single-dimension contradiction never
     * refuses, because lone catalog numerics — DIDL `@bitsPerSample`
     * foremost — are the least reliable attestation class in the field).
     * The contradiction is inscribed here rather than swallowed, so the
     * admitted-with-contradiction cohort stays measurable and a field report
     * maps to evidence.
     *
     * @param description The lone-mismatch description from
     *   [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.advertisedFormatLoneMismatch].
     */
    data class NumericAttestationContradiction(val description: String) : StreamDiagnosticEvent()
}
