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

import android.util.Log
import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor
import com.voxmachinaaudio.player.network.util.EgressPolicy
import com.voxmachinaaudio.player.network.util.FidelityWitness
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.IOException
import java.io.InputStream

/**
 * Thin blocking [InputStream] backed by an HTTP response body obtained via OkHttp.
 *
 * **No ring buffer.**
 * This class is a thin wrapper with no compressed-byte ring buffer. The
 * 30-second decoded PCM reservoir downstream of the decoder is the jitter absorber;
 * kernel TCP + OkHttp/Okio buffers handle bytes-domain buffering. Blocking `read()`
 * is the correct contract: the decoder thread parks on a stalled network read while
 * the pacer continues draining already-decoded PCM from the reservoir.
 *
 * **Blocking `read()` semantics:**
 * - Returns byte count on progress.
 * - Returns `-1` on genuine HTTP body EOF.
 * - Blocks on a slow or stalled network connection (no `AVERROR(EAGAIN)` mapping).
 * - Throws [IOException] on network failure.
 *
 * **Instance identity across seeks:**
 * [seek] replaces the underlying [ResponseBody] and byte-stream, but the
 * [NetworkInputStream] instance itself is not recreated. [rangeUnsupported] and
 * [observedContentType] survive seeks — the former accumulates truth across seeks;
 * the latter is captured once at [open] and does not change.
 *
 * **Close/cancel contract (`charter.D3` / `charter.F2`):**
 * [close] is idempotent, thread-safe, and unblocks a blocked [read] on another
 * thread within a bounded time. [close] calls [Call.cancel] on the active OkHttp
 * [Call] AND on any [pendingCall] — the not-yet-installed [Call] of a [seek] or
 * mid-stream reconnect whose HTTP request phase is still in flight ([pendingCall]
 * is assigned BEFORE `execute()` in [issueRangeRequestAndSwap], so the request
 * phase itself is close-responsive). Cancellation
 * immediately interrupts any thread blocked in [read] or in the request phase —
 * the blocked call surfaces as [IOException] on that thread. Every wait in this
 * class is therefore genuinely close-bounded: backoff waits by the 100ms slice
 * re-check, body reads and request phases by [Call.cancel].
 * Call.cancel() does not attempt body drain (unlike ResponseBody.close()), making it
 * safe to call from a thread concurrent with an active read. The IO callback adapter
 * maps that [IOException] to a clean decode-loop termination. Omitting
 * [close] at session teardown causes a stall of up to `readTimeout` (30 s) on healthy
 * streams — [close] is MANDATORY in the session teardown sequence.
 *
 * **Construction:**
 * Do not call the constructor directly. Use [NetworkInputStream.open] which issues
 * the HTTP GET, validates the response, and returns a [StreamOpenOutcome].
 *
 * @param url Absolute HTTP(S) URL of the stream resource. Retained for [seek].
 * @param client OkHttp client to use for the initial request and any seek requests.
 * @param initialCall The [Call] that produced [initialBody]. Retained for [close].
 * @param initialBody The [ResponseBody] from the initial successful HTTP GET.
 * @param contentType Value of the `Content-Type` response header, or null if absent.
 * @param publisher Optional [StreamDiagnosticsPublisher] for emitting diagnostic
 *   events ([StreamDiagnosticEvent.SeekRangeRequest], [StreamDiagnosticEvent.SeekUnsupported]).
 *   Null-safe: when null (default — tests, local sessions), no events are emitted and no
 *   crash occurs. Production call path injects the app-scoped singleton via the safe-cast
 *   pattern in [AndroidPlaybackSourceResolver.openNetworkPipeline].
 */
internal class NetworkInputStream(
    private val url: String,
    private val client: OkHttpClient,
    initialCall: Call,
    initialBody: ResponseBody,
    contentType: String?,
    /**
     * `ETag` header value from the initial [open] response, or null if the server
     * omitted it. Reconnect-only content validator :
     * compared against the reconnect Range response by [requireResourceUnchanged]
     * so bytes from a CHANGED resource are never spliced into the decode
     * mid-stream (fidelity truth — no transformation crossing a seam
     * uninspected). NOT consulted on user [seek] — see [issueRangeRequestAndSwap].
     */
    private val openEtag: String? = null,
    /** `Last-Modified` sibling of [openEtag] — same capture point, same reconnect-only role. */
    private val openLastModified: String? = null,
    /**
     * `Content-Length` from the initial [open] response, or null when the server
     * omitted it (chunked bodies). Reconnect-only length validator (R-11): a 206
     * reconnect response whose `Content-Range` complete-length diverges from this
     * value means the resource changed size under us — a shorter changed resource
     * must not masquerade as early EOF. Compared in [verifyContentRange].
     */
    private val openContentLength: Long? = null,
    private val publisher: StreamDiagnosticsPublisher? = null,
    /**
     * Backoff between mid-stream reconnect attempts.
     * Injectable for tests only — production call
     * sites take the default [MID_STREAM_RECONNECT_BACKOFF_MS].
     */
    private val midStreamReconnectBackoffMs: Long = MID_STREAM_RECONNECT_BACKOFF_MS,
    /**
     * Stable server identity used to resolve a [CredentialProvider] via
     * [CredentialProviderRegistry].
     * `null`
     * (default) preserves today's unauthenticated DLNA behaviour
     * byte-identically : [resolveCredentialProvider] returns `null`
     * for a `null` [serverId] without touching the registry. A non-null
     * [serverId] that misses the registry (unenrolled)
     * resolves to `null` identically — a registry miss is NOT
     * distinguished from "unauthenticated by design." Resolution happens
     * FRESH at open (by the companion [open] factory), at every [seek], and
     * at every mid-stream reconnect ([reconnectAndRead]) — never cached by
     * this class, so a credential registered/rotated/unregistered mid-session
     * is picked up (or drops out) on the very next call. See
     * [resolveCredentialProvider], [buildRangeRequest], and the auth-retry
     * block in [issueRangeRequestAndSwap]. Engine layers pass ONLY this
     * string — a [CredentialProvider] reference never crosses into this
     * class from outside.
     */
    private val serverId: String? = null,
    /**
     * Optional witness sink consulted at every Range-adjudication observation
     * point in [issueRangeRequestAndSwap].
     * `null` for every DLNA/Subsonic
     * construction site today — this class
     * stays LANE-AGNOSTIC by construction: it knows nothing about `serverId`/
     * `endpointClass`/`lane`/[com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao]
     * itself, it only invokes [RangeWitnessSink.onRangeWitness] with the
     * verdict it just adjudicated. The CALLER that constructs a
     * [NetworkInputStream] for a Jellyfin stream endpoint is the one that
     * decides to supply a non-null sink (a closure already bound to that
     * call's own `serverId`/[com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource.ENDPOINT_CLASS_STREAM]/
     * server-version context) — see [DossierRangeWitnessSink.kt]'s
     * `dossierRangeWitnessSink` factory for the reusable, lane-agnostic
     * production shape of such a closure.
     *
     * **Seam placement justification.** [issueRangeRequestAndSwap] is the
     * ONE place in this class (and, per this class's own KDoc, "exactly as
     * it is for every lane today") where a live 206-vs-200 HTTP response is
     * adjudicated — [JellyfinLibrarySource]'s own KDoc on
     * `ENDPOINT_CLASS_STREAM` names this exact seek-adjudication site as
     * where the wiring belongs, since no lane's actual streaming call site
     * consults or writes the dossier. Both the
     * initial [open] (no Range header issued, [rangeSupported][NetworkInputStream.rangeUnsupported]
     * is not evaluated there per that method's own KDoc) and every
     * subsequent [seek]/reconnect share this ONE adjudication core, so
     * wiring here — rather than duplicating a witness call at [open] and at
     * every reconnect site — covers every observation opportunity this class
     * has with a single call site, matching [refuseIfContentLengthZero]'s/
     * [verifyContentRange]'s own "adjudicate once, in the shared core"
     * discipline.
     *
     * **Room writes NEVER on the stream thread.** This class calls
     * [RangeWitnessSink.onRangeWitness] SYNCHRONOUSLY and expects the
     * implementation to hand off any actual persistence to its own
     * [kotlinx.coroutines.CoroutineScope] immediately — the interface's own
     * KDoc states this contract; [issueRangeRequestAndSwap] runs on the
     * decoder thread and must never block on a Room transaction.
     */
    private val rangeWitnessSink: RangeWitnessSink? = null,
) : InputStream() {

    /**
     * Witness sink for a single Range-adjudication verdict — see the
     * [rangeWitnessSink] constructor parameter's own KDoc for the seam
     * rationale. A `fun interface` so a production call site can supply a
     * plain lambda/closure without a dedicated class.
     */
    fun interface RangeWitnessSink {
        /**
         * Called synchronously from [issueRangeRequestAndSwap] with the
         * verdict just adjudicated — `true`/[AttestationSource.LIVE_PROBE]
         * for an honoured 206, `false`/[AttestationSource.INFERRED_200_FALLBACK]
         * for a Range-ignored 200 (mirrors [AttestationSource]'s own KDoc:
         * "a bare 200 on a ranged request ... falls back to treating the
         * endpoint as unsupported"). MUST NOT block or perform I/O on the
         * calling thread — see [rangeWitnessSink] KDoc "Room writes NEVER on
         * the stream thread".
         */
        fun onRangeWitness(rangeSupported: Boolean, attestationSource: AttestationSource)
    }

    /**
     * Fresh registry lookup by [serverId] — never cached (see [serverId]'s
     * KDoc). Called once per [open]/[seek]/reconnect attempt, immediately
     * before the headers/URL decoration that consumes its result.
     */
    private fun resolveCredentialProvider(): CredentialProvider? =
        CredentialProviderRegistry.lookup(serverId)

    /**
     * Byte position of the next [read], from the start of the resource —
     * the positional truth the
     * bounded mid-stream reconnect re-opens at.
     *
     * Advanced by delivered bytes on every successful [read]; rewritten to the
     * seek offset by every honoured [seek] (both the 206 path and the
     * 200-fallback path — [seek]'s uniform positional contract guarantees the
     * next read delivers the byte at the offset on ANY normal return).
     * Single-writer: the decoder thread owns both [read] and [seek] per the
     * architectural contract (see [seek]'s monotonicity note); `@Volatile`
     * supplies visibility for diagnostics-shaped readers only.
     *
     * The zero-offset seek no-op early-returns before this field is touched —
     * it is only reachable before any prior seek, and it leaves both the body
     * and this counter untouched (positionally coherent either way).
     */
    @Volatile
    private var position: Long = 0L

    /**
     * Public read-only view of [position] — the byte offset of the *next* [read],
     * from the start of the resource.
     *
     * The libFLAC `init_stream` tell
     * callback ([StreamHandleBridge.streamHandleTell]) needs exactly this value —
     * "the position of the next byte to be read" is libFLAC's tell contract, and
     * [position] already carries that meaning (see its own KDoc). No new
     * bookkeeping; this is a read-only accessor over the existing field.
     */
    val currentPosition: Long get() = position

    /**
     * Public read-only view of [openContentLength], converted to libFLAC's
     * length-callback sentinel convention: `-1L` means "unknown" (chunked
     * transfer, or the server omitted `Content-Length`), matching
     * [StreamHandleBridge.streamHandleLength]'s contract directly.
     *
     * [openContentLength] is captured
     * once at [open] and does not change across [seek] — see its own KDoc.
     */
    val contentLength: Long get() = openContentLength ?: -1L

    /**
     * Public read-only EOF signal for libFLAC's `init_stream` eof callback
     * ([StreamHandleBridge.streamHandleEof]).
     *
     * **EOF is read-driven, never size-driven.**
     * It returns `false`
     * unconditionally and never asserts EOF at this layer. The sole EOF
     * authority is the read callback's `-1` sentinel
     * ([StreamHandleBridge.streamHandleRead]), mirroring the proven ffmpeg AVIO
     * path (`http_read` returning 0/EOF is what drives ffmpeg's EOF, not a
     * size comparison). A server-declared `Content-Length`
     * ([openContentLength]) is deliberately NOT trusted as an EOF oracle: a
     * silent on-the-fly transcode that keeps `Content-Type: audio/flac` while
     * re-encoding, or a proxy that estimates length from the source file
     * rather than the actual response body, can UNDERSTATE the true byte
     * count. A size-driven `position >= length` check would then fire `true`
     * before the real end of the body — and libFLAC's `read_callback_`
     * (`stream_decoder.c`) checks the eof callback BEFORE attempting a read,
     * short-circuiting straight to `END_OF_STREAM` on `true` without even
     * calling the read callback. A false-positive here therefore TRUNCATES
     * AUDIO, not merely reports EOF late — exactly the fidelity hazard this
     * engine exists to witness against. [currentPosition] and [contentLength]
     * remain exactly as declared: Tell and Length still need the true
     * position and the server's declared length (or `-1L` when unknown) —
     * only EOF stops trusting the declared length as an oracle.
     */
    val atEndOfStream: Boolean get() = false

    /**
     * `Content-Type` header value from the initial HTTP GET response, or null if
     * the server omitted the header. Captured once at [open]; does not change
     * across [seek] calls.
     *
     * Used by `TranscodingDetector` to compare observed MIME against the
     * DIDL-Lite advertised `protocolInfo`.
     */
    val observedContentType: String? = contentType

    /**
     * Whether this server does not honour HTTP `Range` requests.
     *
     * Initially `false`. Set to `true` on the first [seek] that receives HTTP 200
     * (full-content response) instead of the expected HTTP 206 (partial-content).
     * Once set to `true`, it never resets within the lifetime of this instance
     * (instance-scoped, not session-persistent).
     *
     * This flag is DIAGNOSTIC, not a positional caveat: [seek] itself discards
     * the pre-offset bytes of a range-unsupported fallback body before
     * returning, so the post-seek read position is `byteOffset` regardless of
     * this flag's value (see [seek]'s "Range-unsupported detection" section).
     *
     * `NetworkStreamDescriptor` carries this flag to the session-build
     * admission path.
     */
    @Volatile
    var rangeUnsupported: Boolean = false
        private set

    @Volatile
    private var closed: Boolean = false

    /**
     * Set to `true` on the first [seek] call that issues an HTTP request. Used to
     * implement the zero-offset no-op: a seek to byte 0 on a freshly opened stream
     * (before any prior seek) saves a redundant round-trip because the initial body
     * is already positioned at 0.
     */
    @Volatile
    private var hasSeekedSinceOpen: Boolean = false

    // Current Call, response body, and its byte stream. `@Volatile` ensures the
    // decoder thread's read() call always observes the reference installed by
    // the most recent swapBody() call without a separate synchronization barrier
    // on the read path. close() and the body-swap step of seek() share
    // `synchronized(this)`; the HTTP request itself is not held under the monitor
    // to avoid blocking close() for the duration of a network round-trip.
    //
    // currentCall is used exclusively by close() to cancel the active in-flight
    // request. Call.cancel() is the canonical OkHttp cross-thread interruption
    // primitive: it does not attempt body drain, making it safe to call concurrent
    // with an active read() on another thread (unlike ResponseBody.close() which
    // attempts drain and collides with AsyncTimeout on the reader thread in OkHttp 5).
    @Volatile
    private var currentCall: Call = initialCall

    /**
     * The [Call] of a [seek]/reconnect HTTP request that is in its request phase —
     * issued but not yet installed as [currentCall].
     * Assigned in [issueRangeRequestAndSwap] BEFORE
     * `execute()` and cleared (identity-guarded) in its `finally`, so a [close]
     * racing the request phase can cancel it: without this, a close during the
     * connect/headers phase of a reconnect attempt had nothing to cancel and the
     * decoder thread stayed stranded for up to the full transport timeout.
     */
    @Volatile
    private var pendingCall: Call? = null

    @Volatile
    private var currentBody: ResponseBody = initialBody

    @Volatile
    private var currentStream: InputStream = initialBody.byteStream()

    /**
     * Reads up to [len] bytes from the HTTP response body into [buf] starting at
     * [off]. Blocks if no bytes are available due to network congestion.
     *
     * **Bounded mid-stream reconnect :**
     * an [IOException] out of the underlying body read — a mid-play transport
     * failure (WiFi drop, server reset, read-timeout), NOT a failure during
     * [open] — triggers up to [MID_STREAM_RECONNECT_ATTEMPTS] re-opens at the
     * current byte [position] via the existing Range machinery
     * ([issueRangeRequestAndSwap], the same core [seek] uses — including the
     * range-unsupported HTTP-200 discard fallback), each preceded by a
     * close-responsive [midStreamReconnectBackoffMs] backoff. On success the
     * read resumes at the exact byte where the wire broke — byte-identical
     * continuity, invisible to the FFmpeg AVIO layer above (the read
     * simply blocked longer, which is this stream's documented contract). On
     * exhaustion the MOST RECENT attempt's failure propagates, with the
     * original read failure attached as a suppressed exception (both truths in
     * the log trail) — the AVIO bridge's existing
     * `IOException → AVERROR(EIO)` mapping and the session's typed error path
     * are unchanged. A concurrent [close] (flag set before the Call cancel)
     * suppresses reconnection entirely: teardown must stay teardown.
     *
     * Network sessions only, structurally: this class exists only on the
     * network path.
     *
     * @return Number of bytes read, or `-1` on genuine HTTP body EOF.
     * @throws IOException on unrecovered network failure or if [close] was
     *   called concurrently.
     */
    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        // Post-close contract enforcement: Call.cancel() alone does not purge
        // bytes OkHttp already buffered, so without this guard a read after
        // close() could still serve residual buffered data — violating the
        // class contract ("-1 or IOException after close"). Best-effort by
        // design: a close() racing PAST this check is caught by the cancel
        // surfacing the blocked read as IOException; the sequential
        // close-then-read case is made deterministic here.
        if (closed) return -1
        val n = try {
            currentStream.read(buf, off, len)
        } catch (e: IOException) {
            reconnectAndRead(buf, off, len, e)
        }
        if (n > 0) position += n
        return n
    }

    /**
     * Reads a single byte from the HTTP response body. Blocks if no bytes are
     * available. Prefer [read] with a buffer for efficiency.
     *
     * No mid-stream reconnect on this overload — every bulk consumer (the AVIO
     * bridge, [discardExactly], the DSD byte sources) reads through the buffered
     * overload; wiring the retry here would duplicate the machinery for a path
     * that carries no audio.
     *
     * @return The byte read (0–255), or `-1` on genuine HTTP body EOF.
     * @throws IOException on network failure or if [close] was called concurrently.
     */
    override fun read(): Int {
        // Same post-close contract guard as the buffered overload.
        if (closed) return -1
        val b = currentStream.read()
        if (b >= 0) position += 1
        return b
    }

    /**
     * Bounded reconnect after a mid-stream read failure — the receive-side sibling of the
     * wired-disconnect
     * bounded-reconnect precedent (N attempts, short backoff, then the normal
     * error path; every wait close-responsive — never unbounded).
     *
     * Runs on the decoder thread (the only [read] caller). Each attempt:
     * 1. Backoff in 100ms slices, re-checking [closed] between slices — a
     *    concurrent teardown aborts the wait immediately with the original
     *    failure (cancel-only teardown discipline, `charter.D3`/`charter.F2`).
     *    Backoff GROWS with the attempt index (attempt × [midStreamReconnectBackoffMs]:
     *    ~1s/2s/3s/4s at the production base, attempts landing ≈ t=1,3,6,10s) —
     *    sized for real AP-roam outages (1–4s+, longer when a DHCP renewal is
     *    involved), well inside the 30s network starvation ceiling so the
     *    transport still gets its full chance.
     * 2. Re-open at [position] via [issueRangeRequestAndSwap] with content
     *    validators armed — the reconnect response's `ETag`/`Last-Modified`
     *    must match the values captured at [open] when the server supplied any;
     *    a mismatch means the resource CHANGED under us, and splicing its bytes
     *    into the decode would be silent corruption — the retry loop aborts
     *    outright ([ResourceChangedException] → original failure surfaced).
     * 3. Retry the blocked read on the fresh body.
     *
     * **Auth-rejection abort :** a 401/403 during a reconnect attempt
     * — when [resolveCredentialProvider] resolves non-null — is handled
     * inline by [issueRangeRequestAndSwap] (one refresh + one retry); if that
     * retry is
     * ALSO rejected, [StreamAuthRejectedException] propagates and this loop
     * aborts immediately (no further attempts, no budget spent chasing a
     * doomed credential — see this method's catch clause).
     *
     * **Latched range-unsupported skip (known-quirk economics, minidlna-class
     * servers):** when [rangeUnsupported] is already latched, reconnection is
     * SKIPPED entirely and the original failure surfaces immediately. Such a
     * server can only "resume" by re-sending the whole body from byte 0 and
     * discarding to [position] — for a deep position that discard alone consumes
     * the session's entire 30s starvation budget on an attempt that was doomed
     * as a recovery strategy. Honest fast failure beats a doomed slow one.
     *
     * No diagnostic SeekRangeRequest emission — that event means "a caller
     * asked to seek"; a reconnect is not a seek. The recovery is witnessed in
     * logcat; the stall window itself is typed on the diagnostics surface
     * (`PlaybackDiagnostics.streamStallPhase`) by the pacing loop.
     *
     * @param cause The original read failure — rethrown verbatim on the [closed]
     *   and latched-range-unsupported and [ResourceChangedException] aborts. On
     *   natural exhaustion the MOST RECENT attempt's failure propagates, with
     *   [cause] attached as a suppressed exception (when distinct) so the log
     *   trail keeps both truths (IOException semantics preserved for the AVIO
     *   mapping either way).
     * @throws IOException always, unless an attempt succeeds.
     */
    private fun reconnectAndRead(buf: ByteArray, off: Int, len: Int, cause: IOException): Int {
        if (closed) throw cause
        if (rangeUnsupported) {
            // Latched range-unsupported skip — see this method's KDoc. A reconnect
            // against such a server would re-send from byte 0 and discard to
            // position: a doomed attempt that burns the starvation budget.
            Log.w(
                TAG,
                "Mid-stream read failed at byte $position but server is range-unsupported " +
                    "(latched) — skipping reconnect, surfacing the original failure",
            )
            throw cause
        }
        Log.w(
            TAG,
            "Mid-stream read failed at byte $position (${cause.javaClass.simpleName}: " +
                "${cause.message}) — attempting bounded reconnect",
        )
        var lastFailure: IOException = cause
        for (attempt in 1..MID_STREAM_RECONNECT_ATTEMPTS) {
            // Close-responsive growing backoff: attempt × base, 100ms slices,
            // closed re-checked between slices.
            val deadlineNs = System.nanoTime() +
                attempt * midStreamReconnectBackoffMs * 1_000_000L
            while (System.nanoTime() < deadlineNs) {
                if (closed) throw cause
                try {
                    Thread.sleep(BACKOFF_SLICE_MS)
                } catch (ie: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw cause
                }
            }
            if (closed) throw cause
            try {
                issueRangeRequestAndSwap(position, validateResourceIdentity = true)
                val n = currentStream.read(buf, off, len)
                Log.i(TAG, "Mid-stream reconnect succeeded at byte $position (attempt $attempt)")
                return n
            } catch (e: StreamAuthRejectedException) {
                // Auth-rejection is terminal — no further reconnect
                // attempts spend the 4x budget on a doomed credential. The
                // typed auth failure surfaces AS-IS (not the original read
                // failure) — a more specific, more actionable truth than
                // "network hiccup". Never logs header/credential material
                // — only e.message, which StreamAuthRejectedException
                // constructs from byte offset + HTTP code alone.
                Log.w(TAG, "Mid-stream reconnect aborted: authentication rejected — ${e.message}")
                throw e
            } catch (e: ResourceChangedException) {
                // The resource changed under us mid-play. No retry can make its
                // bytes spliceable — abort the loop, surface the ORIGINAL failure
                // (same typed path as exhaustion; fidelity truth over continuity).
                Log.w(TAG, "Mid-stream reconnect aborted: ${e.message}")
                throw cause
            } catch (e: IOException) {
                lastFailure = e
                if (closed) throw e
                Log.w(
                    TAG,
                    "Mid-stream reconnect attempt $attempt/$MID_STREAM_RECONNECT_ATTEMPTS " +
                        "failed: ${e.javaClass.simpleName}: ${e.message}",
                )
            }
        }
        // Natural exhaustion: the most recent failure is the freshest truth for
        // the AVIO mapping; the ORIGINAL failure rides along as suppressed so
        // the log trail keeps both.
        if (lastFailure !== cause) lastFailure.addSuppressed(cause)
        throw lastFailure
    }

    /**
     * Seeks the stream to [byteOffset] by issuing a new HTTP request with a
     * `Range: bytes=byteOffset-` header.
     *
     * **Range-unsupported detection:**
     * If the server responds with HTTP 200 (full-content, ignoring the Range
     * header) instead of HTTP 206 (partial-content), [rangeUnsupported] is set
     * to `true`, the new body (positioned at 0) replaces the current body, and
     * this method then DISCARDS exactly [byteOffset] bytes from it before
     * returning ([discardExactly]) — so the positional contract is uniform: on
     * ANY normal return from this method, the next [read] delivers the byte at
     * [byteOffset]. Callers ([StreamHandleBridge.streamHandleSeek] reporting
     * `position == byteOffset` to FFmpeg's AVIO layer) rely on that contract
     * and perform no discarding of their own. The discard is chunked and
     * interruptible: a concurrent [close] cancels the in-flight [Call], which
     * surfaces as [IOException] out of this method mid-discard — same
     * termination path as a [close] during a blocked [read]. If the body ends
     * before [byteOffset] bytes exist (offset beyond the resource end on a
     * range-unsupported server), [RangeNotSatisfiableException] is thrown —
     * the same typed outcome a Range-honouring server signals via HTTP 416.
     *
     * **Zero-offset no-op:**
     * A seek to offset 0 is a no-op (no HTTP request is issued) only while the
     * stream is still at byte 0: no prior seek has run and no byte has been
     * read from the initial body ([position] is 0). Otherwise a seek to 0 is NOT
     * a no-op: it re-opens from the beginning, whether a prior seek replaced the
     * body or reads have advanced it.
     *
     * @param byteOffset Byte offset from the start of the resource.
     * @throws IOException if the seek request fails (non-206/non-200 response,
     *   network error, or stream already closed).
     */
    fun seek(byteOffset: Long) {
        if (closed) throw IOException("NetworkInputStream is closed")

        // Zero-offset no-op: skip the HTTP round-trip only while the stream is
        // still at byte 0 (never seeked, nothing read from the initial body).
        if (byteOffset == 0L && !hasSeekedSinceOpen && position == 0L) return

        // Emit SeekRangeRequest before the HTTP call — the Range request is about to go
        // over the wire. Null-safe: no emission when publisher is absent (tests, local sessions).
        // The emission stays HERE, not in the extracted core: the event means "a
        // caller asked to seek", and the mid-stream reconnect (which shares the
        // core) is not a seek.
        publisher?.tryEmit(StreamDiagnosticEvent.SeekRangeRequest(byteOffset))

        issueRangeRequestAndSwap(byteOffset)
    }

    /**
     * The strict seek : [seek] with one difference.
     * An HTTP 200 to a request at a non-zero [byteOffset] is refused before the body
     * swap: the new call is cancelled, then its response closed, and an [IOException]
     * is thrown. The old body and [position] are kept; [rangeUnsupported] and
     * [hasSeekedSinceOpen] are not latched, no [StreamDiagnosticEvent.SeekUnsupported]
     * is emitted, no range witness is written and nothing is discarded.
     *
     * At offset 0 a 200 is the bytes asked for: its body is swapped in at position 0,
     * with no discard, no latch and no witness. The zero-offset no-op of [seek] is
     * kept. A 206 behaves exactly as in [seek].
     *
     * Used only by the native FFmpeg wrapper for its own repositions during the open
     * of an Ogg stream ([StreamHandleBridge.streamHandleSeekStrict]).
     */
    fun seekStrict(byteOffset: Long) {
        if (closed) throw IOException("NetworkInputStream is closed")
        if (byteOffset == 0L && !hasSeekedSinceOpen && position == 0L) return
        publisher?.tryEmit(StreamDiagnosticEvent.SeekRangeRequest(byteOffset))
        issueRangeRequestAndSwap(byteOffset, strict = true)
    }

    /**
     * Builds a `Range: bytes=byteOffset-` GET request: [resolveCredentialProvider]
     * is looked up fresh, its [CredentialProvider.decorateUrl] applied inline
     * to the URL, and its [CredentialProvider.currentHeaders]
     * attached when the lookup is non-null. Shared by [issueRangeRequestAndSwap]'s
     * initial request and its auth-retry request — every ranged request
     * (seek, reconnect, and the auth-retry) carries freshly re-resolved
     * auth (never cached by this class).
     */
    private fun buildRangeRequest(byteOffset: Long): Request {
        val provider = resolveCredentialProvider()
        return Request.Builder()
            // decorateUrl's return value is passed INLINE here and
            // nowhere else — never assigned to a stored/cached property. A
            // null provider (or its default-identity decorateUrl) leaves the
            // URL unchanged.
            .url(provider?.decorateUrl(url) ?: url)
            .header("Range", "bytes=$byteOffset-")
            // Carry Accept-Encoding: identity on Range requests as well as the
            // initial open() GET. A misconfigured proxy that injected Content-Encoding: gzip
            // on the initial response would do the same on Range responses — OkHttp's
            // transparent decompression would then corrupt the byte stream and break the
            // byte-identical contract on the seek path.
            .header("Accept-Encoding", "identity")
            .apply {
                provider?.currentHeaders()?.forEach { (name, value) -> header(name, value) }
            }
            .get()
            .build()
    }

    /**
     * Core of [seek], extracted for the bounded mid-stream reconnect
     * ([reconnectAndRead]). Issues
     * the ranged GET, adjudicates 206/200/416, swaps the body, performs the
     * range-unsupported pre-offset discard, and settles [position] to
     * [byteOffset] on every normal return. The [SeekRangeRequest] emission stays
     * at the [seek] call site (a reconnect is not a seek).
     *
     * **Close-responsive request phase :** [pendingCall]
     * is assigned BEFORE `execute()` and cleared (identity-guarded) in a
     * `finally`, so a concurrent [close] cancels even a request still in its
     * connect/headers phase — otherwise nothing references that call until
     * `execute()` returns, stranding the thread for up to the transport timeout.
     *
     * @param validateResourceIdentity `true` on mid-stream RECONNECT requests
     *   only: enforce [requireResourceUnchanged] against the validators captured
     *   at [open]. Deliberately `false` (default) on user [seek]s, to
     *   bound scope and because the two differ in kind: a seek is a
     *   user-attributable action whose outcome the user witnesses, while a
     *   reconnect is a SILENT splice into an ongoing decode — the silent path is
     *   where an unnoticed resource swap would corrupt fidelity truth.
     *
     * **Auth handling :** when [resolveCredentialProvider]
     * resolves non-null and the first response is 401/403,
     * [CredentialProvider.onAuthRejected] is called EXACTLY ONCE and a
     * SINGLE retry is issued with a fresh [buildRangeRequest] call (fresh
     * [CredentialProvider.currentHeaders] AND fresh [CredentialProvider.decorateUrl]).
     * If that retry is ALSO 401/403, [StreamAuthRejectedException] is
     * thrown — terminal, not folded into the generic non-2xx `else` branch
     * below. A registry miss (resolves `null`) leaves a 401/403 response to
     * fall through unchanged into the existing `else` branch (plain
     * [IOException], the unauthenticated behaviour).
     *
     * @param strict `true` only from [seekStrict]: a 200 at a non-zero offset is
     *   refused before the swap, and a 200 at offset 0 is swapped in with no latch,
     *   no witness and no discard (see [seekStrict]).
     */
    private fun issueRangeRequestAndSwap(
        byteOffset: Long,
        validateResourceIdentity: Boolean = false,
        strict: Boolean = false,
    ) {
        var newCall = client.newCall(buildRangeRequest(byteOffset))
        // Publish the in-flight call BEFORE execute() so a racing close() can
        // cancel it; the re-check below closes the assignment-vs-close window.
        pendingCall = newCall
        if (closed) {
            pendingCall = null
            newCall.cancel()
            throw IOException("closed before seek/reconnect request to $byteOffset")
        }
        var response: Response = try {
            newCall.execute()
        } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
            // The guard THROWS rather than fabricating a Response — this refusal never
            // reached the network. Classified by exception TYPE, not a
            // response-tag readback
            // (see SsrfGuardInterceptor.SyntheticSsrfRefusalException's own
            // KDoc). Never an auth rejection: this catch fires before a
            // Response exists, so the auth-retry gate below is structurally
            // never reached for a guard refusal.
            throw IOException("Seek to $byteOffset refused by egress guard: ${e.message}", e)
        } catch (e: IOException) {
            throw IOException("Seek to $byteOffset failed: network error — ${e.message}", e)
        } finally {
            // Identity-guarded: never clobber a later request's pendingCall.
            if (pendingCall === newCall) pendingCall = null
        }

        // Fresh registry lookup for this attempt's auth-retry gate — see
        // resolveCredentialProvider's KDoc (never cached; buildRangeRequest
        // above already performed its own independent fresh lookup for the
        // initial request's headers/URL decoration).
        val provider = resolveCredentialProvider()
        // A synthetic SsrfGuardInterceptor refusal cannot reach this point as a
        // Response — it is thrown (and caught above) before newCall.execute()
        // ever returns one. No response-shape exclusion is needed here.
        if (provider != null && (response.code == 401 || response.code == 403)) {
            // Exactly one refresh, exactly one retry, then typed abort.
            // No header/credential material appears in any log or
            // exception message below — only byte offset and HTTP code.
            provider.onAuthRejected()
            response.close()
            val retryCall = client.newCall(buildRangeRequest(byteOffset))
            pendingCall = retryCall
            if (closed) {
                pendingCall = null
                retryCall.cancel()
                throw IOException("closed before auth-retry request to $byteOffset")
            }
            val retryResponse: Response = try {
                retryCall.execute()
            } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
                // A guard refusal on the RETRY leg never reached the network
                // either — same exception-type classification as the initial
                // leg above, never a StreamAuthRejectedException auth FACT.
                throw IOException("Seek to $byteOffset refused by egress guard on auth retry: ${e.message}", e)
            } catch (e: IOException) {
                throw IOException(
                    "Seek to $byteOffset failed: network error on auth retry — ${e.message}",
                    e,
                )
            } finally {
                if (pendingCall === retryCall) pendingCall = null
            }
            // A synthetic SsrfGuardInterceptor refusal on the retry leg is thrown (and
            // caught above) before retryCall.execute() returns a Response, so
            // no response-shape exclusion is needed here either.
            if (retryResponse.code == 401 || retryResponse.code == 403) {
                retryResponse.close()
                throw StreamAuthRejectedException(
                    "Authentication rejected at byte $byteOffset after one refresh " +
                        "and retry (HTTP ${retryResponse.code})",
                    httpCode = retryResponse.code,
                )
            }
            newCall = retryCall
            response = retryResponse
        }

        if (validateResourceIdentity) requireResourceUnchanged(newCall, response, byteOffset)
        // Refuse a reconnect body whose Content-Type names a
        // DIFFERENT container than the one witnessed at open — no cross-container splice
        // into an ongoing decode. Fail-open on an absent / octet-stream reconnect type.
        if (validateResourceIdentity) requireContainerUnchanged(newCall, response, byteOffset)

        when (response.code) {
            206 -> {
                // Verify the server's own positional claim before any splice.
                verifyContentRange(newCall, response, byteOffset, validateResourceIdentity)
                // A 206 declaring Content-Length: 0 is the same HAZARD CLASS open() already
                // refuses at Success-mapping time (reverse-proxy
                // misconfiguration, a zero-byte file, a permission failure
                // on the direct-play path) — refuse it HERE too, before any
                // swap, rather than installing a body whose first read()
                // silently returns -1 (EOF) as if the resource genuinely
                // ended at byteOffset. jellyfin#13082 is the adjacent
                // pathology that MOTIVATED this class of refusal, not an
                // empirical match for a seek/reconnect response shape (its
                // own repro is transcode-path-specific).
                refuseIfContentLengthZero(newCall, response, byteOffset, validateResourceIdentity)
                // Server honoured the Range request — swap body.
                val newBody = response.body
                    ?: throw IOException("Seek to $byteOffset returned 206 with null body")
                hasSeekedSinceOpen = true
                swapBodyUnderLock(newCall, newBody)
                // Positional-truth settlement : a Range-honoured
                // body starts at byteOffset by HTTP semantics — settle HERE,
                // immediately after the swap installs it, not at the bottom of
                // this method. swapBodyUnderLock only reaches this line on a
                // successful install (its own closed-check throws before
                // mutating currentStream), so position and currentStream are
                // updated atomically from this thread's point of view.
                position = byteOffset
                // rangeUnsupported remains unchanged (already false or already true).
                // No SeekUnsupported emission — this was a successful Range response.
                // Dossier witness (see rangeWitnessSink
                // KDoc): a real 206 was just witnessed on the wire.
                rangeWitnessSink?.onRangeWitness(true, AttestationSource.LIVE_PROBE)
            }
            200 -> {
                // Server ignored the Range header and returned the full resource.
                // Emit SeekUnsupported on the false→true transition only (monotonicity
                // guaranteed by single-caller discipline: the FFmpeg AVIO layer calls
                // seek() on a single decoder thread per session; concurrent seek() on
                // the same NetworkInputStream instance is not part of the architectural
                // contract). Edge-detect by reading rangeUnsupported before writing it.
                // Same Content-Length: 0 refusal as the 206 branch above —
                // a range-unsupported fallback body declaring zero length is equally
                // pathological (nothing to discard/seek within), refused before swap.
                // Strict seek (seekStrict): a 200 at a non-zero offset is refused here,
                // before the swap, with the call cancelled before its response is closed.
                if (strict && byteOffset != 0L) {
                    newCall.cancel()
                    response.close()
                    throw IOException(
                        "Strict seek to $byteOffset refused: HTTP 200 (server ignored Range)",
                    )
                }
                refuseIfContentLengthZero(newCall, response, byteOffset, validateResourceIdentity)
                val newBody = response.body
                    ?: throw IOException("Seek to $byteOffset returned 200 with null body")
                if (strict) {
                    // Strict seek to 0: the full body is the bytes asked for. Swapped in
                    // at position 0; no latch, no SeekUnsupported, no witness, no discard.
                    swapBodyUnderLock(newCall, newBody)
                    position = 0L
                    return
                }
                val wasAlreadyUnsupported = rangeUnsupported
                rangeUnsupported = true
                hasSeekedSinceOpen = true
                swapBodyUnderLock(newCall, newBody)
                // Positional-truth settlement : the fresh
                // fallback body is TRULY positioned at byte 0 the instant the
                // swap above installs it — settle position to that TRUE value
                // here, not to byteOffset. discardExactly (below) then ADVANCES
                // position by the bytes it actually consumes, so a discard that
                // throws partway (RangeNotSatisfiableException on a
                // seek-beyond-resource-end) leaves position at the real cursor
                // of the now-installed currentStream, never stale at a
                // pre-swap value. On normal discardExactly return position has
                // advanced by exactly byteOffset bytes and therefore already
                // equals byteOffset — the uniform "next read delivers the byte
                // at byteOffset" contract this method's KDoc documents holds on
                // BOTH the success and the discard-failure exit from this branch.
                position = 0L
                if (!wasAlreadyUnsupported) {
                    publisher?.tryEmit(StreamDiagnosticEvent.SeekUnsupported)
                }
                // Dossier witness (see rangeWitnessSink
                // KDoc): the server ignored Range and returned 200 — an inferred,
                // not directly-observed, unsupported verdict (AttestationSource's
                // own KDoc: RFC 7233 does not force the server's hand on a bare
                // 200). Emitted on every occurrence, not just the false→true edge
                // (unlike SeekUnsupported above) — recordWitness's own contract
                // always reflects the MOST RECENT probe and accumulates
                // witnessCount on every call, so a caller wiring a real sink wants
                // every witness, not just the first.
                rangeWitnessSink?.onRangeWitness(false, AttestationSource.INFERRED_200_FALLBACK)
                // Positional-truth contract: the fallback body is positioned at 0,
                // but this method's caller reports position == byteOffset. Discard
                // the pre-offset bytes HERE so the contract holds on every normal
                // return — nobody downstream discards (see this method's KDoc).
                // discardExactly itself advances `position` byte-for-byte as it
                // consumes the discard — see that method's own KDoc.
                discardExactly(byteOffset)
            }
            416 -> {
                // HTTP 416 Range Not Satisfiable — typed subclass of IOException
                // so Kotlin-side callers can distinguish end-of-resource from generic network
                // failure, while the FFmpeg AVIO bridge continues to map it to AVERROR(EIO)
                // via its existing IOException catch without modification.
                response.close()
                throw RangeNotSatisfiableException(
                    "HTTP 416 Range Not Satisfiable for offset $byteOffset",
                )
            }
            else -> {
                response.close()
                throw IOException(
                    "Seek to $byteOffset failed: HTTP ${response.code} ${response.message}",
                )
            }
        }
        // Positional truth (settlement in each
        // branch): on ANY normal return from this method the
        // next read delivers the byte at byteOffset — 206 settles position
        // immediately after its swap, 200 settles to the swap's TRUE position
        // (0) and then advances it exactly as discardExactly consumes bytes, so
        // a discard-failure exit leaves position at the real cursor rather than
        // a stale pre-seek value. See the 206 and 200 branches above for the
        // per-branch settlement and its exit-path argument.
    }

    /**
     * Cancels the active OkHttp [Call] and releases the underlying HTTP response body.
     *
     * Idempotent: multiple calls are safe and do not throw. Thread-safe:
     * a `close()` call from one thread while another thread is blocked in [read]
     * cancels the active [Call] via [Call.cancel], which immediately interrupts the
     * blocked read. [Call.cancel] does not attempt body drain — it is the safe
     * cross-thread cancellation primitive in OkHttp 5 (`charter.D3` / `charter.F2`).
     *
     * Post-close, subsequent [read] calls either return `-1` or throw [IOException]
     * per the standard [InputStream.close] contract.
     */
    override fun close() {
        if (closed) return
        synchronized(this) {
            if (closed) return
            closed = true
            currentCall.cancel()
            // A seek/reconnect request still in its request phase (executed but
            // not yet installed as currentCall) — cancel it too, or the thread
            // inside execute() stays stranded until the transport timeout.
            pendingCall?.cancel()
        }
    }

    /**
     * Discards exactly [byteOffset] bytes from the freshly swapped-in
     * range-unsupported fallback body, so a [seek] that fell back to a
     * full-content HTTP 200 response still returns with the read position at
     * [byteOffset] — the positional-truth half of [seek]'s uniform contract.
     *
     * **Iteration-bounded and interruptible — NOT wall-clock-bounded.** The
     * loop reads in [DISCARD_CHUNK_BYTES] chunks and re-checks [closed] between
     * chunks: a concurrent [close] either trips the flag check here or cancels
     * the active [Call], surfacing the blocked chunk read as [IOException] —
     * both terminate the discard with an [IOException] out of [seek] (mapped to
     * the seek-failure sentinel by the AVIO bridge). Each chunk read is
     * individually bounded by the client's `readTimeout`, and the ITERATION
     * COUNT is bounded by [byteOffset] — but `readTimeout` is per-read, so a
     * TRICKLING server (one that keeps delivering a few bytes inside each
     * timeout window) can stretch the total discard indefinitely: wall-clock
     * time is bounded only by [close]/cancel, per the cancel-only
     * teardown discipline. This is accepted design, not an oversight — the
     * discard stays close-responsive per chunk, and the cancel path (not a
     * deadline) is the house's teardown authority for network streams.
     *
     * **Positional honesty on a failed discard :** [position]
     * is advanced by exactly [n] on every chunk consumed, BEFORE checking
     * whether more remains — not settled once at the end. The caller
     * ([issueRangeRequestAndSwap]'s 200-fallback branch) sets [position] to
     * `0L` (the fresh body's TRUE position) immediately after the swap and
     * before calling this method, so on a throw partway through — the body
     * ends before [byteOffset] bytes exist, or [close] races the discard —
     * [position] holds the REAL cursor of the currently-installed
     * [currentStream] (the count of bytes actually consumed), never a stale
     * pre-seek value. A subsequent Tell ([StreamHandleBridge.streamHandleTell])
     * therefore always agrees with the true state of the installed body,
     * exit-by-exception included.
     *
     * @throws IOException if [close] runs concurrently (flag or cancelled call).
     * @throws RangeNotSatisfiableException if the body reaches EOF before
     *   [byteOffset] bytes were discarded — the offset lies beyond the resource
     *   end, the same condition a Range-honouring server reports as HTTP 416.
     */
    private fun discardExactly(byteOffset: Long) {
        if (byteOffset == 0L) return
        val chunk = ByteArray(DISCARD_CHUNK_BYTES)
        var remaining = byteOffset
        while (remaining > 0L) {
            if (closed) throw IOException("closed during range-unsupported discard to $byteOffset")
            val want = minOf(remaining, chunk.size.toLong()).toInt()
            val n = currentStream.read(chunk, 0, want)
            if (n < 0) {
                throw RangeNotSatisfiableException(
                    "Range-unsupported fallback body ended before offset $byteOffset " +
                        "(${byteOffset - remaining} bytes available)",
                )
            }
            // Positional honesty : advance position by the bytes just
            // consumed BEFORE the loop condition is re-evaluated, so a throw on
            // the NEXT iteration (RangeNotSatisfiableException above, or a
            // concurrent close at the top of this loop) still leaves position
            // reflecting every byte genuinely discarded so far.
            position += n
            remaining -= n
        }
    }

    /**
     * Reconnect-only content-identity gate : refuses to
     * splice bytes from a resource that CHANGED between [open] and a mid-stream
     * reconnect. Compares the reconnect response's `ETag` / `Last-Modified`
     * against the values captured at [open], for each validator the original
     * response supplied. Any divergence — a different value, or the reconnect
     * response omitting a validator the open supplied — throws
     * [ResourceChangedException] after cancelling [newCall] and closing
     * [response] (no body left half-consumed).
     *
     * Design notes:
     * - **Plain Range + post-compare, NOT `If-Range`:** an `If-Range` mismatch
     *   answers with HTTP 200 (full body) — indistinguishable from the
     *   range-unsupported 200 fallback this class must also honour. Comparing
     *   after a plain Range request keeps the two conditions typed apart.
     * - **Server supplied NO validators at [open]:** the reconnect proceeds
     *   unverified — an honest residual, not a guarantee. A validator-less
     *   server gives us nothing to compare; refusing to reconnect at all would
     *   punish the common embedded-DLNA case for a header it never sends. The
     *   positional contract still holds; content identity is simply unattested.
     * - Exact string comparison (weak ETags compare textually) — a weak-vs-strong
     *   flip on the same tag is itself evidence of regeneration.
     * - Only 206/200 responses are inspected — every other code is refused by
     *   [issueRangeRequestAndSwap]'s own adjudication before any splice.
     */
    private fun requireResourceUnchanged(newCall: Call, response: Response, byteOffset: Long) {
        if (openEtag == null && openLastModified == null) return
        if (response.code != 206 && response.code != 200) return
        val etagNow = response.header("ETag")
        val lastModifiedNow = response.header("Last-Modified")
        val etagChanged = openEtag != null && etagNow != openEtag
        val lastModifiedChanged = openLastModified != null && lastModifiedNow != openLastModified
        if (etagChanged || lastModifiedChanged) {
            newCall.cancel()
            response.close()
            throw ResourceChangedException(
                "Resource changed under mid-stream reconnect at byte $byteOffset — " +
                    "ETag: ${openEtag ?: "-"} -> ${etagNow ?: "-"}, " +
                    "Last-Modified: ${openLastModified ?: "-"} -> ${lastModifiedNow ?: "-"}; " +
                    "refusing to splice bytes from a changed resource",
            )
        }
    }

    /**
     * Reconnect-only container-identity gate : refuses to splice a
     * reconnect body whose `Content-Type` names a DIFFERENT container than the one witnessed
     * at [open]. A mid-stream reconnect (seek, or a dropped-connection resume) that the server
     * answers with a re-encoded body — FLAC opened, MP3 spliced back on the Range retry —
     * would otherwise feed a different codec into an ongoing decode with NO witness: the
     * [open]-time transcoding check ([AndroidPlaybackSourceResolver] Steps 3/6-bis) never runs
     * again on a reconnect. This is the reconnect-side sibling of that open-time witness.
     *
     * Compares the reconnect response's `Content-Type` against [observedContentType] captured
     * at [open], through the SAME normalization [TranscodingDetector] uses on the open path so
     * the two comparisons cannot drift as the alias table grows.
     *
     * **Fail-open.** The reconnect proceeds unrefused when the evidence
     * is absent or erased — matching the open path's octet-stream carve and the peek row's
     * "could not verify" posture (absence of evidence is not evidence of a splice):
     *  - [open] captured no `Content-Type` → nothing to compare (early return).
     *  - the reconnect omits `Content-Type` → fail-open (early return).
     *  - the reconnect erased it to `application/octet-stream` → fail-open (the server hid the
     *    type rather than declaring a different one; [DownloadFailureReason.isOctetStream]).
     *  - either side is a DSD-family MIME → proceed, parity with [TranscodingDetector.compare]'s
     *    DSD short-circuit (DSD has no DLNA profile to compare against).
     *
     * Only a PRESENT, non-octet, non-DSD reconnect `Content-Type` that normalizes to a
     * DIFFERENT value than the open-time type is refused — cancelling [newCall] and closing
     * [response] so no body is left half-consumed, then throwing [ResourceChangedException]
     * (a changed container IS a changed resource for splice purposes; the caught-exception
     * contract upstream is unchanged). Only 206/200 responses are inspected — every other code
     * is refused by [issueRangeRequestAndSwap]'s own adjudication before any splice.
     */
    private fun requireContainerUnchanged(newCall: Call, response: Response, byteOffset: Long) {
        val openType = observedContentType ?: return
        if (response.code != 206 && response.code != 200) return
        val reconnectType = response.header("Content-Type") ?: return
        // Fail-open on erased evidence, and on DSD either side (open-path parity).
        if (DownloadFailureReason.isOctetStream(reconnectType)) return
        if (TranscodingDetector.isDsdFamily(openType) || TranscodingDetector.isDsdFamily(reconnectType)) return
        val openNorm = TranscodingDetector.normalizeMime(openType)
        val reconnectNorm = TranscodingDetector.normalizeMime(reconnectType)
        if (openNorm != reconnectNorm) {
            newCall.cancel()
            response.close()
            throw ResourceChangedException(
                "Container changed under mid-stream reconnect at byte $byteOffset — " +
                    "Content-Type: $openType -> $reconnectType; refusing to splice a " +
                    "different container into an ongoing decode",
            )
        }
    }

    /**
     * Refuses a seek/reconnect swap whose response declares `Content-Length:
     * 0`,
     * the seek/reconnect-side sibling of [open]'s own inline
     * `Content-Length: 0` typed refusal (see that method's KDoc).
     * This refusal guards a HAZARD CLASS — reverse-proxy misconfiguration,
     * a zero-byte file on the direct-play path, a permission failure the
     * server answers 2xx-with-empty-body rather than a proper error status
     * — not a single empirically-observed repro; jellyfin#13082 is cited as
     * the ADJACENT pathology that motivated widening this check, not as an
     * empirical match for a seek/reconnect response shape (that issue's own
     * repro is specific to the transcode path, which this class's
     * `static=true`/Range requests never traverse). Lane-agnostic and
     * safe by the same construction argument [open]'s own comment
     * makes: no currently succeeding seek/reconnect on any lane presents
     * this header/body shape, because a genuine zero-byte mid-resource
     * range does not exist. Without this refusal, such a response would silently
     * install as the active body and the very next [read] would return `-1`
     * — indistinguishable from a legitimate end-of-resource EOF, when it is
     * in fact a server-side contradiction (a 206/200 that claims to have
     * bytes at [byteOffset] but declares none).
     *
     * Refusal typing follows [verifyContentRange]'s own two-caller fork:
     * user seek ([validateResourceIdentity] `false`) throws a plain
     * [IOException]; mid-stream reconnect ([validateResourceIdentity]
     * `true`) throws [ResourceChangedException] so [reconnectAndRead]
     * aborts the retry loop outright rather than burning its budget on a
     * server that will keep declaring the same empty length. [newCall] is
     * cancelled and [response] closed before the throw, mirroring
     * [verifyContentRange]'s own no-half-consumed-body discipline.
     *
     * A chunked (absent `Content-Length`) or genuinely non-empty response is
     * untouched — only an explicit, literal `"0"` value triggers refusal.
     */
    private fun refuseIfContentLengthZero(
        newCall: Call,
        response: Response,
        byteOffset: Long,
        validateResourceIdentity: Boolean,
    ) {
        if (response.header("Content-Length") != "0") return
        newCall.cancel()
        response.close()
        val message = "Seek/reconnect to $byteOffset returned HTTP ${response.code} with " +
            "Content-Length: 0 (empty body) — refusing to install a permanently-empty swap body"
        if (validateResourceIdentity) throw ResourceChangedException(message)
        throw IOException(message)
    }

    /**
     * Verifies the `Content-Range` header of a 206 response against the
     * requested [byteOffset] (R-3) and, on reconnects, against the open-time
     * `Content-Length` (R-11). RFC 7233 §4.2 requires every 206 to carry
     * `Content-Range: bytes S-E/T`; a server that CLAMPED the start (S !=
     * byteOffset) while still answering 206 would otherwise be installed with
     * `position = byteOffset` asserted — silently wrong bytes under the decode.
     *
     * Refusal typing follows the two callers' existing error paths:
     * - User seek (`validateResourceIdentity == false`): plain [IOException] —
     *   the AVIO bridge maps it to the honest seek-failure sentinel (-1).
     * - Mid-stream reconnect (`validateResourceIdentity == true`):
     *   [ResourceChangedException] — [reconnectAndRead] aborts the retry loop
     *   outright and surfaces the ORIGINAL failure, the same typed path as a
     *   validator mismatch (no splice, no further attempts).
     *
     * **Absent or unparseable header — accept with log (documented choice):**
     * the lie this check catches is only detectable when the header is present;
     * refusing every validator-less embedded-DLNA server would punish the common
     * case for a header it never sends (same posture as [requireResourceUnchanged]'s
     * no-validator residual).
     *
     * On refusal, [newCall] is cancelled and [response] closed before the throw
     * (no body left half-consumed — mirrors [requireResourceUnchanged]).
     */
    private fun verifyContentRange(
        newCall: Call,
        response: Response,
        byteOffset: Long,
        validateResourceIdentity: Boolean,
    ) {
        val header = response.header("Content-Range")
        val match = header?.let { CONTENT_RANGE_PATTERN.find(it) }
        if (match == null) {
            Log.w(
                TAG,
                "206 at offset $byteOffset without parseable Content-Range " +
                    "(header=${header ?: "-"}) — accepting positionally on trust",
            )
            return
        }
        val start = match.groupValues[1].toLongOrNull()
        val total = match.groupValues[3].takeIf { it != "*" }?.toLongOrNull()
        if (start != null && start != byteOffset) {
            newCall.cancel()
            response.close()
            val message = "206 Content-Range start $start != requested offset $byteOffset " +
                "($header) — refusing silently mispositioned bytes"
            if (validateResourceIdentity) throw ResourceChangedException(message)
            throw IOException("Seek to $byteOffset failed: $message")
        }
        // On reconnect, a changed complete-length is a changed resource —
        // a shorter replacement must not masquerade as early EOF.
        if (validateResourceIdentity &&
            total != null && openContentLength != null && total != openContentLength
        ) {
            newCall.cancel()
            response.close()
            throw ResourceChangedException(
                "Resource length changed under mid-stream reconnect at byte $byteOffset — " +
                    "Content-Range total $total != open-time Content-Length $openContentLength; " +
                    "refusing to splice bytes from a changed resource",
            )
        }
    }

    /**
     * Installs [newBody] (from [newCall]) as the active response body under
     * `synchronized(this)`.
     *
     * [close] and [seek]'s body-swap step both hold this monitor, making
     * close-during-swap deterministic. The HTTP request that produced [newBody]
     * is issued *before* acquiring the monitor — avoiding a network round-trip
     * inside the critical section. If [close] ran while the HTTP request was in
     * flight and set [closed] to `true`, [newBody] is immediately closed and an
     * [IOException] is thrown to prevent a socket/FD leak.
     */
    private fun swapBodyUnderLock(newCall: Call, newBody: ResponseBody) {
        synchronized(this) {
            if (closed) {
                newCall.cancel()
                newBody.close()
                throw IOException("closed concurrently during seek")
            }
            val oldCall = currentCall
            val oldBody = currentBody
            currentCall = newCall
            currentBody = newBody
            currentStream = newBody.byteStream()
            oldCall.cancel()
            oldBody.close()
        }
    }

    /**
     * Thrown by [seek] when the server returns HTTP 416 Range Not Satisfiable (RFC 7233 §4.4).
     *
     * Subclasses [IOException] so the FFmpeg AVIO bridge's existing
     * `catch (IOException)` → `AVERROR(EIO)` mapping continues to work without
     * modification. Kotlin-side seek callers can distinguish end-of-resource from
     * generic network failures by catching this specific type.
     *
     * @param message Diagnostic message including the requested byte offset.
     */
    class RangeNotSatisfiableException(message: String? = null) : IOException(message)

    /**
     * Thrown by [requireResourceUnchanged] when a mid-stream reconnect response's
     * content validators (`ETag` / `Last-Modified`) diverge from the values
     * captured at [open] — the resource changed under us, and its bytes must not
     * be spliced into the ongoing decode.
     *
     * Subclasses [IOException] so an escape would still map to `AVERROR(EIO)`
     * via the AVIO bridge; in practice [reconnectAndRead] catches it, aborts the
     * retry loop outright (no further attempts against a changed resource), and
     * surfaces the ORIGINAL read failure — the same typed path as exhaustion.
     */
    class ResourceChangedException(message: String? = null) : IOException(message)

    /**
     * Thrown when a 401/403 response is STILL rejected after one
     * [CredentialProvider.onAuthRejected] refresh attempt and one retry.
     * Sibling of
     * [ResourceChangedException]: same placement, same idiom (nested,
     * message-only, [IOException] subclass so the FFmpeg AVIO bridge's
     * existing `catch (IOException)` mapping needs no change).
     *
     * On the mid-stream reconnect path ([reconnectAndRead]) this is TERMINAL
     * — caught ahead of the generic retry-loop `catch (IOException)` clause,
     * so a doomed credential never burns the remaining reconnect budget.
     * On the [open] path it is surfaced wrapped as
     * `StreamOpenOutcome.AuthRejected(httpCode, cause = StreamAuthRejectedException(...))`
     * — a DISTINCT sealed variant, never folded into `StreamOpenOutcome.NetworkError(cause = ...)`:
     * a NetworkError cause is indistinguishable at the outcome-type level from a genuine transport
     * failure, and a consumer that builds `ProbeFailureReason.NetworkError` from it without inspecting
     * its runtime type would silently fold the auth FACT back into "connection lost" copy.
     * [open]'s own "never throws" contract is preserved, and Kotlin's exhaustive `when` over the
     * sealed [StreamOpenOutcome] forces every consumer to handle [StreamOpenOutcome.AuthRejected]
     * explicitly (the structural anti-regression guard: a consumer added without an `AuthRejected` arm
     * fails to COMPILE, not merely to behave correctly).
     *
     * The message carries only the byte offset (or "at open") and the
     * rejecting HTTP code — never header names, header values, or any
     * credential material.
     *
     * @param httpCode 401 vs 403 differentiated copy:
     *   the rejecting HTTP status from the SECOND (retry) response — the
     *   auth-retry gate only ever rejects on 401 or 403 (see
     *   [issueRangeRequestAndSwap] and [Companion.open]'s own `code == 401 ||
     *   code == 403` gates), so this is exactly the two-valued discriminator
     *   [ProbeFailureReason.NetworkAuthRejected.userVisibleCopy] switches on.
     *   Defaulted to `401` so no other
     *   construction site is forced to change.
     */
    class StreamAuthRejectedException(message: String? = null, val httpCode: Int = 401) : IOException(message)

    companion object {

        private const val TAG = "NetworkInputStream"

        /**
         * Bounded mid-stream reconnect budget, mirroring the wired-disconnect bounded-
         * reconnect precedent's shape: N attempts, bounded backoff, then the
         * normal error path. Backoff GROWS per attempt (attempt ×
         * [MID_STREAM_RECONNECT_BACKOFF_MS]: 1s/2s/3s/4s, attempts landing
         * ≈ t=1,3,6,10s). A 2 × 1s budget would under-cover a real AP roam —
         * field reassociation runs 1–4s+, and a DHCP renewal stretches it
         * further; ~10s of total patience sits well inside the 30s network
         * starvation ceiling, so the transport still gets its full chance
         * before the session declares death.
         */
        internal const val MID_STREAM_RECONNECT_ATTEMPTS = 4

        /**
         * BASE backoff between mid-stream reconnect attempts; attempt N waits
         * N × this value. See [MID_STREAM_RECONNECT_ATTEMPTS] for the budget math.
         */
        internal const val MID_STREAM_RECONNECT_BACKOFF_MS = 1_000L

        /** Close-responsiveness slice for the reconnect backoff wait. */
        private const val BACKOFF_SLICE_MS = 100L

        /**
         * `Content-Range: bytes S-E/T` per RFC 7233 §4.2 (R-3). Group 1 = first
         * byte pos S, group 2 = last byte pos E, group 3 = complete length T or
         * `*` (unknown). The unsatisfied-range form (asterisk in place of S-E)
         * never accompanies a 206 and deliberately does not match — it falls
         * into the accept-with-log branch of [verifyContentRange].
         */
        private val CONTENT_RANGE_PATTERN = Regex(
            """bytes\s+(\d+)-(\d+)/(\d+|\*)""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Chunk size for [discardExactly]'s pre-offset discard loop on a
         * range-unsupported seek fallback. 64 KiB balances per-chunk close-flag
         * responsiveness against read-call overhead for large offsets.
         */
        private const val DISCARD_CHUNK_BYTES = 64 * 1024

        /**
         * Opens an HTTP GET connection to [url] and returns a [StreamOpenOutcome].
         *
         * **Never throws.** All failure paths produce a typed [StreamOpenOutcome] variant:
         * - HTTP 2xx → [StreamOpenOutcome.Success] with a [NetworkInputStream] whose
         *   [observedContentType] is captured from the `Content-Type` response header.
         * - HTTP 2xx with null body (e.g. 204 No Content) → [StreamOpenOutcome.Failed]
         *   with the HTTP code and a descriptive reason. (Defensive guard; OkHttp 5
         *   annotates `Response.body` as `@NonNull`, so this path is unreachable on the
         *   current dependency — retained as a forward-compat barrier.)
         * - HTTP 401 with no [CredentialProvider] resolved for [serverId] →
         *   [StreamOpenOutcome.AuthRequired] with the `realm` from
         *   `WWW-Authenticate`, or null if the header is absent.
         * - HTTP 401/403 with a [CredentialProvider] resolved, STILL rejected after
         *   one refresh-and-retry cycle → [StreamOpenOutcome.AuthRejected] — an auth
         *   FACT (a credential was presented and refused), never folded into
         *   [StreamOpenOutcome.NetworkError]. See "Auth handling" below.
         * - HTTP 4xx (non-401) / 5xx → [StreamOpenOutcome.Failed] with [httpCode]
         *   and [reason] from the response.
         * - [IOException] or other transport failure → [StreamOpenOutcome.NetworkError].
         * - A witnessed server-side transcode (declared or header-contradicted) →
         *   [StreamOpenOutcome.TranscodingRefused]. See "Fidelity witness" below.
         *
         * **No Range header on initial open.** [NetworkInputStream.rangeUnsupported]
         * is evaluated only on the first [seek] call, not here.
         *
         * **Fidelity witness.**
         * This is the shared funnel every network playback open BY THE ENGINE passes
         * through (the wayward lane, `HERETICAL`/`PENITENT`, opens its own through the
         * platform decoder; charter.md, Charter XI rider) —
         * the chokepoint the fidelity oracle,
         * [com.voxmachinaaudio.player.network.util.FidelityWitness], is consulted
         * from, exactly as [EgressPolicy] already is. Two legs, both unconditional
         * (no [com.voxmachinaaudio.player.common.FidelityPolicy] input):
         * 1. [FidelityWitness.declaredTranscodeRefusal] — [serverDeclaredTranscode],
         *    checked BEFORE [client]'s `Call` is even constructed
         *    Zero HTTP I/O. The same refusal as
         *    at [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator.probe]
         *    applies to every calling lane that threads the flag.
         * 2. [FidelityWitness.headerMimeRefusal] — the observed `Content-Type` from
         *    THIS response against [advertisedMimeType], checked immediately once
         *    headers are available (Step-3-class, the header-level half of
         *    [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]'s
         *    byte-witness ladder). The codec-identity / bit-depth / sample-rate
         *    decode-truth legs (Steps 6-bis/6-ter) are NOT hosted here — decoder
         *    truth is born one layer up, after a decoder opens; that is each
         *    render site's concern, deliberately not built here.
         * A lane that does not yet have [advertisedMimeType]/[serverDeclaredTranscode]
         * in scope at its call site (leaves both at their `null`/`false` defaults) is
         * unchanged for that leg — safe by
         * construction, not merely by observation.
         *
         * **Auth handling.** [serverId] is resolved via
         * [CredentialProviderRegistry] once at the top of this function; when
         * that resolves non-null, [CredentialProvider.currentHeaders] (and,
         * [CredentialProvider.decorateUrl]) is attached to the
         * request; a 401/403 response then triggers EXACTLY ONE
         * [CredentialProvider.onAuthRejected] call and ONE retry with fresh
         * headers/decoration ([buildOpenRequest] re-resolves the registry for
         * the retry too). If the retry is ALSO 401/403, [open] does NOT throw
         * (the "never throws" contract above is preserved) — it returns the
         * typed [StreamOpenOutcome.AuthRejected], carrying the rejecting
         * [retryResponse]'s HTTP code and a [StreamAuthRejectedException]
         * `cause` : a credential was presented and
         * refused after one refresh-and-retry cycle is an auth FACT, not a
         * transport failure, and must never be folded into
         * [StreamOpenOutcome.NetworkError] — that classification reads as
         * "connection lost" to the listener, which this outcome is not. A
         * `null`/unresolved [serverId] leaves 401 mapped to
         * [StreamOpenOutcome.AuthRequired].
         *
         * @param url Absolute HTTP(S) URL of the stream resource.
         * @param client OkHttp client to use. Defaults to [VoxNetworkModule.streamingClient],
         *   which derives from the shared [VoxNetworkModule.httpClient] pool with a 30 s
         *   read timeout appropriate for streaming bodies.
         * @param publisher Optional [StreamDiagnosticsPublisher] injected by
         *   [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]
         *   for event emission. Null in tests and non-network sessions — null-safe,
         *   no emission occurs when absent.
         * @param serverId Stable server identity resolved via
         *   [CredentialProviderRegistry].
         *   `null` (default)
         *   is today's unauthenticated DLNA behaviour, byte-identical;
         *   a non-null value that misses the registry resolves the
         *   same way.
         */
        fun open(
            url: String,
            client: OkHttpClient = VoxNetworkModule.streamingClient,
            publisher: StreamDiagnosticsPublisher? = null,
            /** Test seam only — see the constructor parameter of the same name. */
            midStreamReconnectBackoffMs: Long = MID_STREAM_RECONNECT_BACKOFF_MS,
            /**
             * Supersession hook covering ONLY the blocking `execute()` window below.
             * See [NetworkOpenGuard] — registered before execute, disarmed the moment
             * execute returns; a caller lane's supersede cancels the in-flight call
             * instead of waiting out its full timeout.
             * NOT covered: DNS resolution (the SSRF guard's getByName precedes
             * registration; OkHttp's own lookup is not cancel-interruptible) —
             * see [NetworkOpenGuard]'s covered-phases disclosure.
             */
            openGuard: NetworkOpenGuard? = null,
            serverId: String? = null,
            /** See the [NetworkInputStream] constructor parameter of the same
             *  name. `null` (default) preserves today's behavior on every
             *  lane byte-identically. */
            rangeWitnessSink: RangeWitnessSink? = null,
            /**
             * The requesting lane's advertised source MIME (typically
             * `OneFilePlaybackRequest.mimeType`), consulted by
             * [FidelityWitness.headerMimeRefusal] against the response's own
             * `Content-Type` once headers are available. `null` (default) disarms
             * that leg honestly — see this function's "Fidelity witness" KDoc
             * section.
             */
            advertisedMimeType: String? = null,
            /**
             * True when the requesting lane's own catalog response DECLARED a
             * player-profile transcode is configured for this track
             * (`OneFilePlaybackRequest.serverDeclaredTranscode`). Consulted by
             * [FidelityWitness.declaredTranscodeRefusal] BEFORE any HTTP request
             * is issued. `false` (default) disarms that leg honestly.
             */
            serverDeclaredTranscode: Boolean = false,
        ): StreamOpenOutcome {
            // Single registry lookup for this open() call.
            // The resolved provider instance is reused across the
            // initial request and (if needed) the auth-retry request, but
            // buildOpenRequest calls decorateUrl/currentHeaders on it FRESH
            // each time (mirrors resolveCredentialProvider's instance-side
            // discipline; never cached headers/URL, only the provider
            // reference itself).
            val credentialProvider = CredentialProviderRegistry.lookup(serverId)
            // WL-10: egress admission on the originating URL (defense-in-depth). The primary SSRF surface for
            // this client is SsrfGuardInterceptor registered as a network
            // interceptor on VoxNetworkModule.httpClient — it fires per hop on
            // every redirect class (301/302/303/307/308) after RetryAndFollowUpInterceptor
            // resolves redirects, including HTTP↔HTTPS cross-protocol redirects. This inline
            // check is defense-in-depth: it refuses the originating URL before the OkHttp
            // Call is even constructed, defending against future drive-by code that might
            // bypass the client-level interceptor. ContentDirectoryClient (SOAP Browse) does
            // not have an inline guard here; it inherits EgressPolicy coverage via the
            // base httpClient network interceptor.
            if (!EgressPolicy.isAdmitted(url)) {
                // This pre-flight refusal routes to the SAME REFUSAL_MESSAGE-keyed copy branch as
                // the redirect-hop catch below. ProbeFailureReason.userVisibleCopy's SSRF wording is
                // redirect-agnostic ("This address is outside the local network. The Engine only
                // streams from local-network sources.") so it reads true for BOTH legs: a
                // redirect-hop refusal (discovered mid-request) and this originating-URL refusal
                // (discovered before any request is sent, no redirect involved). A distinct literal
                // here would not match REFUSAL_MESSAGE and would fall through to the generic
                // "Server returned an error (HTTP 0)." copy, misattributing the Engine's own security
                // refusal as an anonymous server error.
                return StreamOpenOutcome.Failed(
                    httpCode = 0,
                    reason = SsrfGuardInterceptor.REFUSAL_MESSAGE,
                )
            }

            // FidelityWitness Leg 1. Zero HTTP I/O: consulted before client.newCall below is ever
            // constructed. The same refusal as at OneFilePlaybackOrchestrator.probe, applied to every
            // calling lane via the shared funnel every open() call passes through. See this function's
            // own "Fidelity witness" KDoc section.
            FidelityWitness.declaredTranscodeRefusal(serverDeclaredTranscode, advertisedMimeType)?.let { refusal ->
                return StreamOpenOutcome.TranscodingRefused(advertised = refusal.advertised, observed = refusal.observed)
            }

            var call = client.newCall(buildOpenRequest(url, credentialProvider))
            openGuard?.onCallCreated(call)
            var response = try {
                call.execute()
            } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
                // The guard THROWS rather than fabricating a Response, so this
                // refusal is classified by exception TYPE here — before any
                // Response exists, so it can never reach the 401/403
                // auth-retry gate below. Returned as Failed(httpCode = 0,
                // reason = REFUSAL_MESSAGE) — the shape userVisibleCopy()'s
                // REFUSAL_MESSAGE substring match keys on — so an SSRF refusal
                // discovered at the network-interceptor layer (redirect-
                // resolved hop, DNS-TOCTOU re-check) renders the specific
                // "outside the local network" teaching copy, never the
                // generic "connection lost" NetworkError copy.
                return StreamOpenOutcome.Failed(httpCode = 0, reason = SsrfGuardInterceptor.REFUSAL_MESSAGE)
            } catch (e: IOException) {
                return StreamOpenOutcome.NetworkError(cause = e)
            } catch (e: Exception) {
                return StreamOpenOutcome.NetworkError(cause = e)
            } finally {
                // Guard scope ends with execute(): from here the response lifecycle
                // belongs to the returned stream (close() cancels pendingCall) or is
                // released on the failure arms below. A late supersede cancel() must
                // not reach an adopted call. Identity-checked:
                // disarming THIS call can never erase a concurrent body's registration.
                openGuard?.disarm(call)
            }

            // A synthetic SsrfGuardInterceptor refusal cannot reach this point as a
            // Response — it is thrown (and caught above) before call.execute()
            // ever returns one, so no response-shape exclusion is needed here.
            if (credentialProvider != null && (response.code == 401 || response.code == 403)) {
                // Exactly one refresh, exactly one retry, then a typed
                // (not thrown) abort — see this function's KDoc auth section.
                // No header/credential material in the exception message.
                credentialProvider.onAuthRejected()
                response.close()
                val retryCall = client.newCall(buildOpenRequest(url, credentialProvider))
                openGuard?.onCallCreated(retryCall)
                val retryResponse = try {
                    retryCall.execute()
                } catch (e: SsrfGuardInterceptor.SyntheticSsrfRefusalException) {
                    // A guard refusal on the RETRY leg never reached the
                    // network either — same exception-type classification as
                    // the initial leg above, never AuthRejected.
                    return StreamOpenOutcome.Failed(httpCode = 0, reason = SsrfGuardInterceptor.REFUSAL_MESSAGE)
                } catch (e: IOException) {
                    return StreamOpenOutcome.NetworkError(cause = e)
                } catch (e: Exception) {
                    return StreamOpenOutcome.NetworkError(cause = e)
                } finally {
                    openGuard?.disarm(retryCall)
                }
                // The retry leg's guard refusal is thrown (and caught above) before
                // retryCall.execute() returns a Response, so no response-shape
                // exclusion is needed here either.
                if (retryResponse.code == 401 || retryResponse.code == 403) {
                    retryResponse.close()
                    // Typed AuthRejected outcome, not
                    // NetworkError(cause = StreamAuthRejectedException(...)) — see
                    // StreamAuthRejectedException's own KDoc "On the open path" note.
                    return StreamOpenOutcome.AuthRejected(
                        httpCode = retryResponse.code,
                        cause = StreamAuthRejectedException(
                            "Authentication rejected at open after one refresh and retry " +
                                "(HTTP ${retryResponse.code})",
                            httpCode = retryResponse.code,
                        ),
                    )
                }
                call = retryCall
                response = retryResponse
            }

            return when {
                response.code == 401 -> {
                    val realm = response.header("WWW-Authenticate")?.let { extractRealm(it) }
                    response.close()
                    StreamOpenOutcome.AuthRequired(realm = realm)
                }

                response.isSuccessful -> {
                    val contentType = response.header("Content-Type")
                    // FidelityWitness Leg 2.
                    // Header-level MIME comparison, the "Step-3-class" half of the
                    // resolver's own byte-witness ladder, hosted here so all seven
                    // NetworkInputStream.open sites gain the check for free. The
                    // codec-identity / bit-depth / sample-rate decode-truth legs
                    // (Steps 6-bis/6-ter) remain per-render-site work — they
                    // structurally cannot live at this layer. See this function's
                    // own "Fidelity witness" KDoc section.
                    FidelityWitness.headerMimeRefusal(advertisedMimeType, contentType)?.let { refusal ->
                        response.close()
                        return StreamOpenOutcome.TranscodingRefused(advertised = refusal.advertised, observed = refusal.observed)
                    }
                    // A 200 response declaring `Content-Length: 0` is a typed open failure,
                    // never a Success carrying a permanently-empty body.
                    // This guards a HAZARD CLASS on the direct-play path —
                    // reverse-proxy misconfiguration, a zero-byte file, a
                    // permission failure the server answers 2xx-with-empty-
                    // body for instead of a proper non-2xx status — not a
                    // single empirically-reproduced case against this exact
                    // URL shape. jellyfin#13082 is cited as the ADJACENT
                    // pathology that motivated widening this check to every
                    // lane, not as an empirical match: that issue's own
                    // repro is transcode-path-specific and structurally
                    // cannot fire on a `static=true` request (this class's
                    // own `/Audio/{id}/stream?static=true` request never
                    // enters a transcode path — see [JellyfinApiClient.buildStreamUrl]).
                    // Refused HERE, at the single earliest point every
                    // lane's `open()` sees response headers, rather than
                    // duplicated per-lane.
                    //
                    // **Lane-agnostic by construction, safe by
                    // construction, not merely by observation**: a
                    // `Content-Length: 0` 200 response is pathological on
                    // every lane this class serves (DLNA/UPnP, Subsonic,
                    // Jellyfin alike) — no currently-succeeding connection on
                    // any lane presents this header/body shape, because a
                    // genuine zero-byte audio resource does not exist. Without it,
                    // such a response would silently become a `Success`
                    // whose `read()` would immediately return -1 (EOF) — the
                    // decoder would still open and then fail with an opaque
                    // "no data" codec error several layers downstream, an
                    // equally dead path but typed far later and far less
                    // legibly than this refusal. The check changes no successful open;
                    // pinned by [NetworkInputStreamContentLengthTest]
                    // (Jellyfin-flavored regression case) and the existing
                    // `open_with_2xx_returns_Success_*` cohort in
                    // [NetworkInputStreamTest] (every one of which declares a
                    // non-zero or absent `Content-Length`, so the check
                    // touches none of them).
                    val contentLengthHeader = response.header("Content-Length")
                    if (contentLengthHeader == "0") {
                        response.close()
                        return StreamOpenOutcome.Failed(
                            httpCode = response.code,
                            reason = "Server declared Content-Length: 0 (empty body) for a 2xx response",
                        )
                    }
                    // OkHttp 5 annotates Response.body as @NonNull, so the null branch
                    // is unreachable on the current dependency. The guard is retained as
                    // a forward-compat defensive barrier against any future OkHttp API
                    // change or interop with OkHttp 4 at compile time.
                    @Suppress("SENSELESS_COMPARISON")
                    val body = response.body ?: run {
                        response.close()
                        return StreamOpenOutcome.Failed(
                            httpCode = response.code,
                            reason = "2xx response with null body",
                        )
                    }
                    StreamOpenOutcome.Success(
                        stream = NetworkInputStream(
                            url = url,
                            client = client,
                            initialCall = call,
                            initialBody = body,
                            contentType = contentType,
                            // Content validators for the reconnect-only identity
                            // gate (requireResourceUnchanged) — null when the
                            // server omits them, which disarms the gate honestly.
                            openEtag = response.header("ETag"),
                            openLastModified = response.header("Last-Modified"),
                            // Length validator for the reconnect-only check —
                            // null when absent (chunked), which disarms it honestly.
                            openContentLength = response.header("Content-Length")
                                ?.toLongOrNull()?.takeIf { it >= 0 },
                            publisher = publisher,
                            midStreamReconnectBackoffMs = midStreamReconnectBackoffMs,
                            serverId = serverId,
                            rangeWitnessSink = rangeWitnessSink,
                        ),
                    )
                }

                else -> {
                    val reason = response.message.ifEmpty { "HTTP ${response.code}" }
                    response.close()
                    StreamOpenOutcome.Failed(
                        httpCode = response.code,
                        reason = reason,
                    )
                }
            }
        }

        /**
         * Builds the initial-open GET request: [CredentialProvider.decorateUrl]
         * applied INLINE to the URL and [CredentialProvider.currentHeaders]
         * attached, both when [credentialProvider] is non-null. Shared by [open]'s
         * initial request and its auth-retry request — both calls invoke
         * [CredentialProvider.decorateUrl]/[CredentialProvider.currentHeaders]
         * fresh on the SAME resolved provider instance (never cached).
         */
        private fun buildOpenRequest(url: String, credentialProvider: CredentialProvider?): Request =
            Request.Builder()
                // decorateUrl's return value is passed INLINE here and
                // nowhere else — never assigned to a stored/cached property.
                .url(credentialProvider?.decorateUrl(url) ?: url)
                // Suppress transparent gzip decoding on misconfigured proxies.
                // Some proxy stacks inject Content-Encoding: gzip on lossless audio bodies,
                // causing OkHttp's transparent decompression to corrupt the byte stream
                // and break the byte-identical contract. Requesting `identity`
                // encoding prevents this on every outbound NetworkInputStream request —
                // both the initial GET here and the Range GET issued by seek() carry the
                // header, so all codec paths (float, integer, DSD, album art) are covered.
                .header("Accept-Encoding", "identity")
                .apply {
                    credentialProvider?.currentHeaders()?.forEach { (name, value) -> header(name, value) }
                }
                .get()
                .build()

        /**
         * Alternation handles both quoted (`realm="x"`) and unquoted (`realm=x`) forms.
         * Group 1 = quoted; group 2 = unquoted token.
         */
        private val REALM_PATTERN = Regex(
            """realm=(?:"([^"]*)"|([^\s,]+))""",
            RegexOption.IGNORE_CASE,
        )

        private fun extractRealm(wwwAuthenticate: String): String? {
            val match = REALM_PATTERN.find(wwwAuthenticate) ?: return null
            return match.groupValues.getOrNull(1)?.ifEmpty { null }
                ?: match.groupValues.getOrNull(2)?.ifEmpty { null }
        }
    }
}
