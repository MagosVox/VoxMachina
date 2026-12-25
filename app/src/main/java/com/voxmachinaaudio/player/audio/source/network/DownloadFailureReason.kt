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

package com.voxmachinaaudio.player.audio.source.network

import com.voxmachinaaudio.player.common.NETWORK_CONNECTION_LOST_COPY
import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor

/**
 * Typed reason for a failed [NetworkDownloadStream] attempt.
 *
 * Category-distinct failure representation per `charter.§I.1`
 * ("silent failure is structurally impossible"). Parallel to
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason] on the
 * streaming path; this variant covers the download path.
 *
 * Call [userVisibleCopy] to produce the user-facing copy — live in production
 * via [com.voxmachinaaudio.player.service.DownloadErrorBridge], which builds
 * the E16 [com.voxmachinaaudio.player.engine.EngineError] summary from it.
 * Call [displayMessage] for diagnostic logging only.
 */
sealed class DownloadFailureReason {

    /**
     * HTTP-level failure: server returned a non-2xx, non-401 response.
     *
     * @param httpCode The HTTP response code (e.g. 404, 500).
     * @param message The response reason phrase or a descriptive string.
     *   When [message] contains [SsrfGuardInterceptor.REFUSAL_MESSAGE] the
     *   failure is an SSRF guard refusal — see [userVisibleCopy].
     */
    data class NetworkOpenFailed(val httpCode: Int, val message: String) : DownloadFailureReason()

    /**
     * HTTP 401 — server requires authentication.
     *
     * @param realm The `realm` parameter from `WWW-Authenticate`, or null if absent.
     */
    data class NetworkAuthRequired(val realm: String?) : DownloadFailureReason()

    /**
     * Transport-level failure — no HTTP response received (IOException, timeout, DNS failure).
     *
     * @param cause The originating throwable.
     */
    data class NetworkError(val cause: Throwable) : DownloadFailureReason()

    /**
     * WL-30-bis: The GET response is chunked-transfer-encoded with no `Content-Length`
     * header — the server is transcoding or streaming the content rather than serving
     * a static file. Storage-limit gate evaluation requires a known size; the download
     * is refused before any bytes are written to disk.
     *
     * Doctrinal alignment: speculative-write is rejected (Honored Wire 1st Verse
     * deferred-HEAD reasoning).
     */
    data object ContentLengthUnknown : DownloadFailureReason()

    /**
     * `TranscodingDetector` compared the HTTP `Content-Type` against the
     * DIDL `protocolInfo` MIME and returned [TranscodingVerdict.Transcoded].
     * Cached transcoded bytes are not byte-identical across sessions and would corrupt
     * source migration and the Pending → Resolved promotion.
     * The download is refused before any bytes are written to disk.
     *
     * @param advertised The raw (pre-normalization) advertised MIME from DIDL-Lite `protocolInfo`.
     * @param observed The raw (pre-normalization) observed MIME from the HTTP `Content-Type` header.
     */
    data class TranscodingRejected(val advertised: String, val observed: String) : DownloadFailureReason()

    /**
     * The observed HTTP
     * `Content-Type` is `application/octet-stream` where the DIDL-Lite `protocolInfo`
     * advertised a specific audio MIME. Carved from the [TranscodingRejected] cohort —
     * the detector still emits `Transcoded` on this mismatch ([TranscodingDetector]
     * semantics unchanged); the routing site in [NetworkDownloadStream.open] forks on
     * [isOctetStream].
     *
     * The server did not declare a DIFFERENT format (that would be [TranscodingRejected],
     * E15); it erased the MIME evidence entirely, so the fidelity provenance of the
     * delivered bytes cannot be honestly verified. Vox refuses to write a file of
     * unverifiable fidelity to the library — refusal-only, no opt-in, no per-server
     * trust store. Recovery is server-side: firmware
     * update or MIME configuration. Known cohort: Synology MediaServer on older DSM.
     *
     * Surfaced as [com.voxmachinaaudio.player.engine.ErrorCode.NETWORK_MIME_UNVERIFIABLE]
     * (E16) via the canonical AlertDialog
     * ([com.voxmachinaaudio.player.ui.components.MimeUnverifiableDialog]), not the
     * E15 error bubble.
     *
     * @param advertised The raw (pre-normalization) advertised MIME from DIDL-Lite `protocolInfo`.
     * @param serverFriendlyName UPnP `friendlyName` of the serving MediaServer, or null
     *   if unknown — interpolated into the dialog copy so the user knows WHICH server
     *   needs its configuration cured.
     * @param trackDisplayName Display name of the track whose download was refused, or
     *   null when unknown. Constructed null at the [NetworkDownloadStream.open] refusal
     *   site (the stream does not know the track's name); populated via `copy` at the
     *   [com.voxmachinaaudio.player.service.PlaybackService] bridge from the failed
     *   request's `displayName` — interpolated into the dialog body so a delayed
     *   encounter names the causal track.
     */
    data class MimeUnverifiable(
        val advertised: String,
        val serverFriendlyName: String?,
        val trackDisplayName: String? = null,
    ) : DownloadFailureReason()

    /**
     * WL-32-bis: The `<res>` URI returned a 404, 410, or 401 during a Range-resume
     * request — the server has rebooted, rotated a session token, or the Plex token has
     * churned. The partial bytes are abandoned and the coordinator must trigger a
     * re-Browse via [com.voxmachinaaudio.player.network.content.NetworkLibrarySource]
     * to obtain a fresh `<res>` URI before retrying.
     */
    data object ResUriExpired : DownloadFailureReason()

    /**
     * WL-30: The download was refused because the available storage budget is smaller
     * than the expected download size.
     *
     * @param remainingBytes Available bytes remaining within the configured storage budget.
     * @param requiredBytes Expected download size from the GET `Content-Length` header.
     */
    data class StorageInsufficient(
        val remainingBytes: Long,
        val requiredBytes: Long,
    ) : DownloadFailureReason()

    /**
     * Produce a human-readable one-liner suitable for diagnostic logging.
     *
     * For user-visible strings use [userVisibleCopy] instead.
     */
    fun displayMessage(): String = when (this) {
        is NetworkOpenFailed -> "Download open failed: HTTP $httpCode — $message"
        is NetworkAuthRequired -> if (realm != null) {
            "Authentication required (realm: $realm)"
        } else {
            "Authentication required"
        }
        is NetworkError -> "Network error: ${cause.message ?: cause::class.simpleName}"
        is ContentLengthUnknown -> "Download refused: no Content-Length (chunked/transcoded response)"
        // Teaching register, matching ProbeFailureReason.TranscodingRejected: server named as the
        // transformer, evidence in plain words — never key='value' pairs.
        is TranscodingRejected ->
            "Download refused: the server converted the stream — it advertised " +
                "$advertised but delivered $observed."
        is MimeUnverifiable ->
            "Download refused: fidelity unverifiable — observed '$OCTET_STREAM_MIME' " +
                "(advertised='$advertised', server='${serverFriendlyName ?: "unknown"}')"
        is ResUriExpired -> "Download refused: <res> URI expired (404/410/401 on resume)"
        is StorageInsufficient ->
            "Download refused: storage insufficient (remaining=$remainingBytes, required=$requiredBytes)"
    }

    companion object {
        /**
         * The MIME value that discriminates the [MimeUnverifiable] cohort from ordinary
         * [TranscodingRejected] mismatches.
         */
        const val OCTET_STREAM_MIME = "application/octet-stream"

        /**
         * True when [observed] normalizes to [OCTET_STREAM_MIME]. Delegates to
         * [TranscodingDetector.normalizeMime] (a second hand-rolled normalization here would
         * silently drift the moment the detector's alias table grows an octet-stream-adjacent
         * entry) — parameter-strip at the first `;`, lowercase, trim, alias-canonicalize, so
         * `Application/Octet-Stream; charset=binary` matches while any declared audio
         * MIME does not. This admits no additional traffic to the refusal split: the
         * fork it feeds runs only on an already-Transcoded verdict.
         */
        fun isOctetStream(observed: String): Boolean =
            TranscodingDetector.normalizeMime(observed) == OCTET_STREAM_MIME
    }
}

/**
 * Returns a user-visible copy string for this failure reason.
 *
 * Exhaustive over all [DownloadFailureReason] variants. Live on the production
 * error surface: [com.voxmachinaaudio.player.service.DownloadErrorBridge]
 * builds the E16 error summary from it.
 *
 * SSRF detection uses [SsrfGuardInterceptor.REFUSAL_MESSAGE] substring match so
 * the check stays in sync with the interceptor's refusal message without bare-literal
 * coupling — mirroring the precedent in
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.userVisibleCopy].
 */
fun DownloadFailureReason.userVisibleCopy(): String = when (this) {
    is DownloadFailureReason.NetworkOpenFailed -> when {
        message.contains(SsrfGuardInterceptor.REFUSAL_MESSAGE) ->
            "Server redirected to an address outside the local network. " +
                "Vox only downloads from local network sources."
        httpCode == 401 ->
            "Server requires authentication — not yet supported."
        else ->
            "Server returned an error (HTTP $httpCode)."
    }
    is DownloadFailureReason.NetworkAuthRequired -> if (realm != null) {
        "Authentication required by '$realm'. Vox does not yet support credential entry."
    } else {
        "Server requires authentication — not yet supported."
    }
    is DownloadFailureReason.NetworkError ->
        NETWORK_CONNECTION_LOST_COPY
    is DownloadFailureReason.ContentLengthUnknown ->
        "Server is sending a transcoded or chunked stream — cannot be archived."
    // Teaching register, matching ProbeFailureReason.userVisibleCopy's TranscodingRejected arm: the
    // SERVER is named as the transformer, the refusal is stated as fidelity
    // truth, the evidence is stated in plain words (no quoted key='value'
    // pairs), and what WOULD succeed is named.
    //
    // PREFIX-COLLISION TRAP — read before wiring this variant onto any error surface: this copy shares its exact
    // leading sentence ("This server is converting the stream.") with
    // ProbeFailureReason.TranscodingRejected's conversion branch, which
    // PlaybackCoordinator.humanizeRawError's refusal arm matches BY PREFIX and
    // labels ErrorCode.NETWORK_PROBE_FAILED (E15). This variant is dormant today
    // (DownloadErrorBridge wires only MimeUnverifiable); if it is ever
    // routed through humanizeRawError or any shared raw-string error channel,
    // it would be mislabeled E15 instead of a download error code — discriminate
    // before the shared pipe, or diverge the leading sentence.
    is DownloadFailureReason.TranscodingRejected ->
        "This server is converting the stream. It advertised $advertised but is " +
            "sending $observed. The Engine will not archive a converted stream — the " +
            "bytes written would no longer be the bytes in the file. The file can be " +
            "archived once the original bytes are served — many servers can disable " +
            "their conversion option, often named transcoding."
    is DownloadFailureReason.MimeUnverifiable ->
        "The server${serverFriendlyName?.let { " '$it'" } ?: ""} sent this file as " +
            "'${DownloadFailureReason.OCTET_STREAM_MIME}' instead of declaring its audio format. " +
            "Vox will not write a file of unverifiable fidelity to your library."
    is DownloadFailureReason.ResUriExpired ->
        "The server's reference to this track has expired. Re-browsing required."
    is DownloadFailureReason.StorageInsufficient ->
        "Not enough storage to download this track."
}
