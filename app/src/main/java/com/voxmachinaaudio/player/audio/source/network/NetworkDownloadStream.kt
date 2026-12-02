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

import android.util.Log
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor
import com.voxmachinaaudio.player.network.util.EgressPolicy
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.IOException

private const val TAG = "NetworkDownloadStream"

/**
 * Blocking HTTP-to-file downloader — sibling of
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStream] on the download path.
 *
 * **Two-connection architecture:**
 * [NetworkDownloadStream] and [NetworkInputStream] each own an independent OkHttp [Call]
 * with independent [Call.cancel] teardown contracts. The stream connection uses
 * [VoxNetworkModule.streamingClient]; the download connection uses [VoxNetworkModule.downloadClient].
 * Both share the same [okhttp3.ConnectionPool] (TLS + LAN handshake reuse).
 *
 * **Identity encoding on download:**
 * Every HTTP request issued by this class — initial GET and every `Range: bytes=N-` resume —
 * carries `Accept-Encoding: identity`. A misconfigured proxy that injects
 * `Content-Encoding: gzip` on a streaming response would silently corrupt the cached audio
 * bytes AND break `Content-Length` semantics for Range-resume. The same rule is already mandated for [NetworkInputStream].
 *
 * **Content-Length required:**
 * [open] refuses with [DownloadFailureReason.ContentLengthUnknown] when the GET response
 * carries no `Content-Length` header (chunked-transfer-encoded / transcoded mode). The
 * storage-limit gate requires a known download size; speculative writes are rejected.
 *
 * **Transcoding refused:**
 * [open] calls [TranscodingDetector.compare] on the `Content-Type` response header against
 * [advertisedMimeType] (from DIDL `protocolInfo`). On [TranscodingVerdict.Transcoded] the
 * download is refused with [DownloadFailureReason.TranscodingRejected] before any bytes are
 * written. Cached transcoded bytes are not byte-identical across sessions and would corrupt
 * source migration and Pending → Resolved promotion.
 *
 * **Synchronous read-write loop:**
 * [copyToSink] uses a synchronous `inputStream.read()` → `outputStream.write()` loop with no
 * async write queue. This means cancel is byte-aligned: the partial bytes at the sink are always a
 * valid prefix of the intended content — no torn write.
 *
 * **Teardown contract (cancel-only):**
 * Callers MUST call [close] when done or on cancellation. [Call.cancel] is the sole and
 * authoritative release — it force-closes the socket and unblocks any in-flight
 * [copyToSink] read with an [IOException]; the response body and output stream are then
 * released by the reader's own `use` blocks as that exception unwinds. [close] never
 * touches [ResponseBody.close] (a cross-thread body close racing an active read throws
 * from okio's thread-affine AsyncTimeout — see [close]). The partial bytes are the
 * surviving artifact at whatever the [DownloadSink] implementation persists them.
 *
 * [close] is idempotent and thread-safe.
 *
 * **SSRF defense-in-depth:**
 * [open] performs an inline [EgressPolicy.isAdmitted] check on the originating [url] before
 * the OkHttp [Call] is constructed — the same two-sub-mechanism admission [VoxNetworkModule]'s
 * clients enforce at the network-interceptor layer: (a1) the connected address is
 * private-space-routable (the original, unchanged LAN-trust check) OR (a2) the URL authority
 * matches an enrolled native-tongue server's `hostAuthority` (plain HTTP restricted to a
 * private-space connected address; enrolled-remote implies HTTPS). This mirrors the pattern in
 * [NetworkInputStream.open] and is defense-in-depth: the primary SSRF surface is
 * [SsrfGuardInterceptor] registered as a network interceptor on [VoxNetworkModule.httpClient]
 * (which [downloadClient] inherits via `newBuilder()`). The inline check refuses the URL
 * fast-path before any TCP handshake.
 *
 * @param url Absolute HTTP(S) URL of the track resource. Retained for Range-resume requests.
 * @param downloadClient OkHttp client to use. Defaults to [VoxNetworkModule.downloadClient]
 *   which inherits [SsrfGuardInterceptor], uses `readTimeout(15s)` (no callTimeout —
 *   large-file transfers can legitimately exceed any reasonable wall-clock cap; readTimeout
 *   alone handles stall detection), and `maxRequestsPerHost=1`.
 * @param advertisedMimeType Raw MIME string from DIDL-Lite `protocolInfo`. Used by
 *   [TranscodingDetector] to detect server-side transcoding.
 * @param sink Destination sink for the downloaded bytes. The caller is responsible for
 *   providing a correctly-configured sink. [DownloadSink.openForWrite] is called once per
 *   [copyToSink] invocation. A partial write may persist at the sink if [close] is called
 *   before [copyToSink] completes — [DownloadSink.currentByteCount] is then the resume offset.
 *
 * Production uses `MediaStoreDownloadSink` as [sink]: it writes
 * into shared external storage under `Music/Vox Downloads/`.
 */
class NetworkDownloadStream(
    private val url: String,
    private val downloadClient: OkHttpClient = VoxNetworkModule.downloadClient,
    private val advertisedMimeType: String,
    val sink: DownloadSink,
    /**
     * UPnP `friendlyName` of the serving MediaServer, or null when unknown. Carried
     * into [DownloadFailureReason.MimeUnverifiable] so the E16 dialog can name the
     * server whose MIME configuration needs curing.
     */
    private val serverFriendlyName: String? = null,
) {

    @Volatile
    private var call: Call? = null

    @Volatile
    private var responseBody: ResponseBody? = null

    @Volatile
    private var closed: Boolean = false


    /**
     * Outcome of [open]. Either a [Success] with the server-declared content length
     * or a [Failed] with a typed [DownloadFailureReason].
     */
    sealed class OpenOutcome {
        /**
         * The HTTP GET was accepted and the response body is ready to be consumed
         * by [copyToSink].
         *
         * @param contentLength Bytes declared by `Content-Length` in the response.
         *   Always positive — [open] refuses responses without a `Content-Length` header.
         */
        data class Success(val contentLength: Long) : OpenOutcome()

        /**
         * The download cannot proceed. No bytes have been written to [sink].
         *
         * @param reason Typed failure category with diagnostic and user-visible copy.
         */
        data class Failed(val reason: DownloadFailureReason) : OpenOutcome()
    }


    /**
     * Opens an HTTP GET (or Range-resume GET) connection to [url] and validates the response.
     *
     * **Never throws.** All failure paths produce a typed [OpenOutcome.Failed] variant.
     *
     * **Refuse paths (in order):**
     * 1. [url] is not LAN-routable → [DownloadFailureReason.NetworkOpenFailed] (403, SSRF).
     * 2. [SsrfGuardInterceptor.SyntheticSsrfRefusalException] during [Call.execute] (a
     *    mid-request or redirect-hop SSRF refusal) → [DownloadFailureReason.NetworkOpenFailed]
     *    (403, SSRF) — the same shape as refuse path 1 (cure-wave-6).
     * 3. Any other [IOException] during [Call.execute] → [DownloadFailureReason.NetworkError].
     * 4. HTTP 401 → [DownloadFailureReason.NetworkAuthRequired] (realm parsed from
     *    `WWW-Authenticate`).
     * 5. HTTP 4xx/5xx (non-401) → [DownloadFailureReason.NetworkOpenFailed].
     * 6. No `Content-Length` header (chunked/transcoded) → [DownloadFailureReason.ContentLengthUnknown]
     *    (WL-30-bis). Zero bytes written.
     * 7. [TranscodingDetector.compare] returns [TranscodingVerdict.Transcoded] →
     *    [DownloadFailureReason.TranscodingRejected] (WL-30-ter). Zero bytes written.
     * 8. Otherwise → [OpenOutcome.Success] with the parsed `Content-Length`.
     *
     * [open] may be called with [rangeStart] > 0 to resume a partial download. The
     * `Range: bytes=$rangeStart-` and `Accept-Encoding: identity` headers are always both
     * present on resume requests (WL-26-bis).
     *
     * @param rangeStart Byte offset for a Range-resume request. `0` (default) issues a
     *   plain GET with no Range header. Positive values add `Range: bytes=$rangeStart-`.
     * @return [OpenOutcome.Success] on a valid response, [OpenOutcome.Failed] on any error.
     */
    fun open(rangeStart: Long = 0L): OpenOutcome {
        // Defense-in-depth egress guard on the originating URL. The primary SSRF surface is
        // SsrfGuardInterceptor registered as a network interceptor on downloadClient — it fires per hop
        // after redirect resolution. This inline check is the fast-path: it refuses
        // the originating URL before the OkHttp Call is even constructed. Downloads
        // are dormant — only the admission check is
        // wired here, no CredentialProvider machinery.
        if (!EgressPolicy.isAdmitted(url)) {
            return OpenOutcome.Failed(
                DownloadFailureReason.NetworkOpenFailed(
                    httpCode = 403,
                    message = SsrfGuardInterceptor.REFUSAL_MESSAGE,
                ),
            )
        }

        val requestBuilder = Request.Builder()
            .url(url)
            // WL-26-bis: identity encoding mandatory on initial GET and every Range resume.
            // A misconfigured proxy injecting Content-Encoding: gzip would corrupt cached
            // audio bytes and break Content-Length semantics for Range-resume.
            .header("Accept-Encoding", "identity")

        if (rangeStart > 0L) {
            requestBuilder.header("Range", "bytes=$rangeStart-")
        }

        val newCall = downloadClient.newCall(requestBuilder.get().build())
        call = newCall

        val response = try {
            newCall.execute()
        } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
            // SsrfGuardInterceptor throws this exception (a ProtocolException /
            // IOException subclass) on a mid-request or redirect-hop refusal, instead
            // of fabricating a 403 Response. This catch arm MUST precede the generic
            // `catch (e: IOException)` below or it is unreachable: otherwise a mid-request
            // SSRF refusal falls through to the generic arm and renders
            // the "Network error — connection lost or server unreachable." copy
            // instead of the SSRF-specific teaching copy. Returned in the same shape
            // as the pre-flight `EgressPolicy.isAdmitted` refusal above (httpCode =
            // 403, REFUSAL_MESSAGE) so `DownloadFailureReason.userVisibleCopy()`'s
            // `message.contains(SsrfGuardInterceptor.REFUSAL_MESSAGE)` branch renders
            // for both legs, as in NetworkInputStream.
            return OpenOutcome.Failed(
                DownloadFailureReason.NetworkOpenFailed(
                    httpCode = 403,
                    message = SsrfGuardInterceptor.REFUSAL_MESSAGE,
                ),
            )
        } catch (e: IOException) {
            return OpenOutcome.Failed(DownloadFailureReason.NetworkError(e))
        } catch (e: Exception) {
            return OpenOutcome.Failed(DownloadFailureReason.NetworkError(e))
        }


        if (response.code == 401) {
            val realm = response.header("WWW-Authenticate")?.let { parseRealm(it) }
            response.close()
            return OpenOutcome.Failed(DownloadFailureReason.NetworkAuthRequired(realm))
        }

        if (!response.isSuccessful) {
            val message = response.message.ifEmpty { "HTTP ${response.code}" }
            response.close()
            return OpenOutcome.Failed(
                DownloadFailureReason.NetworkOpenFailed(response.code, message),
            )
        }

        // WL-30-bis: Content-Length required. Chunked or transcoded responses have no
        // Content-Length; refuse without writing any bytes to disk.
        val contentLengthHeader = response.header("Content-Length")
        val contentLength = contentLengthHeader?.toLongOrNull()
        if (contentLength == null || contentLength < 0L) {
            response.close()
            return OpenOutcome.Failed(DownloadFailureReason.ContentLengthUnknown)
        }

        // WL-30-ter: Transcoding guard. Compare observed Content-Type against DIDL advertised
        // MIME. On Transcoded verdict, refuse without writing any bytes to disk.
        val observedContentType = response.header("Content-Type")
        when (val verdict = TranscodingDetector.compare(advertisedMimeType, observedContentType)) {
            is TranscodingVerdict.Transcoded -> {
                response.close()
                // Carve the unverifiable-fidelity cohort from the
                // Transcoded verdict. Detector semantics untouched: the
                // fork lives here, at the routing site. observed == octet-stream means
                // the server ERASED the MIME evidence rather than declaring a different
                // format — E16 dialog surface. Any other mismatch keeps the existing
                // E15 TranscodingRejected path byte-identically.
                return OpenOutcome.Failed(
                    if (DownloadFailureReason.isOctetStream(verdict.observed)) {
                        DownloadFailureReason.MimeUnverifiable(
                            advertised = verdict.advertised,
                            serverFriendlyName = serverFriendlyName,
                        )
                    } else {
                        DownloadFailureReason.TranscodingRejected(
                            advertised = verdict.advertised,
                            observed = verdict.observed,
                        )
                    },
                )
            }
            // Clean or Unverifiable — proceed. Unverifiable means one side is absent;
            // we do not refuse on absent evidence (null Content-Type from server is unusual
            // but not necessarily transcoding). TranscodingDetector.compare() returns
            // Unverifiable when either side is null.
            else -> { /* proceed */ }
        }

        val body = response.body
        responseBody = body

        return OpenOutcome.Success(contentLength = contentLength)
    }


    /**
     * Synchronously reads the HTTP response body opened by [open] and writes bytes to
     * [sink], invoking [progressEmitter] after each write.
     *
     * **Must be called after a successful [open].** Calling [copyToSink] before [open]
     * or after a failed [open] will throw [IOException].
     *
     * **Synchronous write loop:** There is no async write queue. Read-then-write is
     * byte-aligned so a [close] call from any thread produces a partial write that is
     * always a valid byte-prefix of the intended content. [DownloadSink.currentByteCount]
     * after an interrupted copy is the correct resume offset for the next [open] call.
     *
     * **Append semantics:** When [open] was called with `rangeStart > 0`, [DownloadSink.openForWrite]
     * receives the same positive offset so the sink implementation opens in append mode,
     * appending resumed bytes after the existing partial content. When `rangeStart == 0`,
     * the sink is opened in truncate (overwrite) mode.
     *
     * **Cancellation:** [close] may be called concurrently from any thread. It calls
     * [Call.cancel], which interrupts the blocked [read] call and surfaces as [IOException]
     * from this method. The partial bytes at the sink are the surviving artifact.
     *
     * @param rangeStart Must match the `rangeStart` value passed to [open]. Forwarded to
     *   [DownloadSink.openForWrite] to control append vs. overwrite mode.
     * @param progressEmitter Callback invoked after each successful write with the
     *   cumulative bytes written since this [copyToSink] call began. Defaults to no-op.
     *   Invoked on the calling thread — must not block.
     * @throws IOException on network failure, [close] during copy, or missing response body.
     */
    fun copyToSink(
        rangeStart: Long = 0L,
        progressEmitter: (bytesRead: Long) -> Unit = {},
    ) {
        val body = responseBody
            ?: throw IOException("copyToSink called but no response body — open() succeeded?")

        var totalBytesWritten = 0L
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)

        sink.openForWrite(rangeStart).use { outputStream ->
            body.byteStream().use { inputStream ->
                var n: Int
                while (inputStream.read(buffer).also { n = it } != -1) {
                    outputStream.write(buffer, 0, n)
                    totalBytesWritten += n
                    progressEmitter(totalBytesWritten)
                }
                outputStream.flush()
            }
        }

        Log.d(TAG, "copyToSink complete: $totalBytesWritten bytes written")
    }


    /**
     * Cancels the active OkHttp [Call], which is the sole and authoritative release.
     *
     * **Teardown contract (shared with the sibling
     * [com.voxmachinaaudio.player.network.stream.NetworkInputStream.close]):**
     * [Call.cancel] is OkHttp's safe cross-thread cancellation primitive — it force-closes
     * the underlying socket, evicts the connection, and unblocks any in-flight
     * [copyToSink] read with an [java.io.IOException] that propagates out through the
     * `use` blocks, closing the output stream. No [ResponseBody.close] is attempted here:
     * a body close racing an active read re-enters the reader's thread-affine okio
     * AsyncTimeout and throws IllegalStateException("Unbalanced enter/exit") — witnessed
     * escaping a cancel coroutine and poisoning the JVM's uncaught handler.
     * The sibling resolved the same race the same way; cancellation
     * releases everything the courtesy close would have.
     *
     * The partial bytes at [sink] are the surviving artifact after cancellation.
     * [DownloadSink.currentByteCount] is the resume offset for a future Range-resume
     * request.
     *
     * Idempotent: multiple calls are safe and do not throw. Thread-safe: may be called
     * from any thread while [copyToSink] is running on another thread.
     */
    fun close() {
        if (closed) return
        synchronized(this) {
            if (closed) return
            closed = true
            call?.cancel()
        }
    }


    /**
     * Extracts the `realm` value from a `WWW-Authenticate` header string.
     * Handles both quoted (`realm="x"`) and unquoted (`realm=x`) forms.
     * Returns null if no realm is present.
     *
     * Mirrors [com.voxmachinaaudio.player.network.stream.NetworkInputStream.extractRealm].
     */
    private fun parseRealm(wwwAuthenticate: String): String? {
        val match = REALM_PATTERN.find(wwwAuthenticate) ?: return null
        return match.groupValues.getOrNull(1)?.ifEmpty { null }
            ?: match.groupValues.getOrNull(2)?.ifEmpty { null }
    }

    companion object {
        private val REALM_PATTERN = Regex(
            """realm=(?:"([^"]*)"|([^\s,]+))""",
            RegexOption.IGNORE_CASE,
        )

        private const val DEFAULT_BUFFER_SIZE = 8 * 1024 // 8 KiB
    }
}
