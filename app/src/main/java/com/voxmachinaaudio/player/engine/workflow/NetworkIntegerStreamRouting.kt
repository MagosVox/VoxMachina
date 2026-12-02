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

package com.voxmachinaaudio.player.engine.workflow

import android.util.Log
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource
import com.voxmachinaaudio.player.audio.source.network.HttpFlacIntegerStreamSource
import com.voxmachinaaudio.player.audio.source.network.HttpIntegerStreamSource
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.NetworkOpenGuard
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry

/**
 * Integer-lane network routing funnel.
 *
 * Anti-triplication: [SessionCreationDispatcher.tryBuildIntegerSession]'s
 * `isHttpUri` branch and [QueueEventBridge.tryBuildIntegerPipelineForPrewarm]'s `isHttpUri`
 * branch both need the identical "consult [shouldRouteNetworkStreamToFlac] on the already-open
 * stream; FLAC-eligible → open [HttpFlacIntegerStreamSource] with libFLAC-first/ffmpeg-fallback
 * reopen (mirrors [AndroidPlaybackSourceResolver.openNetworkPipeline]'s float-lane reopen); else
 * open [HttpIntegerStreamSource]" shape — factored into this ONE package-level helper rather than
 * duplicated at both call sites. **Census pin:**
 * this funnel is now the sole sanctioned construction site for the two concrete
 * integer-bypass source classes ([HttpIntegerStreamSource], [HttpFlacIntegerStreamSource]) —
 * `HttpIntegerStreamRoutingSourceGrepTest` census-pins that a future direct-construction
 * site cannot bypass the funnel's libFLAC-first/ffmpeg-fallback shape or the
 * mislabel handling that depends on callers never constructing these classes
 * themselves. **Scope note (no false claim):** this pin covers ONLY the integer-lane
 * funnel — the resolver's float-lane `HttpFlacStreamSource`/`HttpPcmStreamSource`
 * construction sites are a separate, single-call-site-each shape the pin is inapplicable
 * to; they are NOT censused by this pin.
 *
 * [SeekablePcmByteSource] is the shared CONTRACT (interface-free for the
 * *decode-truth* helper) — this function itself is the one place the two
 * concrete integer source classes are constructed side-by-side; callers never need to know
 * which one was built beyond [HttpIntegerRouteResult.usedLibFlac] and
 * [HttpIntegerRouteResult.codecName].
 */
internal object NetworkIntegerStreamRouting {
    private const val TAG = "NetworkIntegerStreamRouting"

    /**
     * Result of [openHttpIntegerStreamWithFlacFallback] — the opened source plus which
     * decoder actually produced it, for label selection at the caller
     * (`forFlac(...)` iff [usedLibFlac], else `forFfmpeg(...)`).
     */
    data class HttpIntegerRouteResult(
        val source: SeekablePcmByteSource,
        val usedLibFlac: Boolean,
        /** Decode-truth codec string — `"flac"` (libFLAC arm) or the ffmpeg-reported
         *  codec name (ffmpeg arm), for the existing inline decode-truth witnesses. */
        val codecName: String,
    )

    /**
     * Open an HTTP(S) integer-bypass PCM byte source, preferring native libFLAC when the
     * seekability pre-gate ([shouldRouteNetworkStreamToFlac]) admits it, falling back to
     * ffmpeg ([HttpIntegerStreamSource]) on any libFLAC-side open failure.
     *
     * **libFLAC-first, ffmpeg-fallback (mirrors the float lane's reopen exactly):**
     * a libFLAC open failure has already consumed STREAMINFO off the socket, so the SAME
     * stream cannot be handed to ffmpeg — [networkStream] is closed and [reopenNetworkStream]
     * is invoked to obtain a FRESH stream for the ffmpeg arm. **Exactly-once:** the fallback
     * never re-enters; an ffmpeg-side open failure on the reopened stream returns `null`
     * exactly as a first-attempt ffmpeg failure would (never an infinite ladder).
     *
     * @param networkStream The ALREADY-OPENED stream (the caller's Step-1 network open has
     *   already happened — same contract [HttpIntegerStreamSource]'s existing call sites use).
     *   Closed by this function on every failure path; ownership transfers to the returned
     *   [HttpIntegerRouteResult.source] on success.
     * @param registry Stream handle registry (network module).
     * @param routingMimeType Advertised MIME (preferred) or observed Content-Type — same
     *   fallback order [AndroidPlaybackSourceResolver.openNetworkPipeline] applies, consulted
     *   by [shouldRouteNetworkStreamToFlac].
     * @param reopenNetworkStream Invoked ONLY on a libFLAC open failure — must perform a FRESH
     *   [NetworkInputStream.open] with the SAME in-scope params as the original call (mirrors
     *   the resolver's reopen) and return the resulting stream, or `null` on any reopen-side
     *   failure (already logged/witnessed by the caller — this function does not log the
     *   reopen's own network failure, only the libFLAC-side failure that triggered it). Never
     *   invoked more than once.
     * @param logTag Caller's own log tag, so failure messages read as "Integer session: ..." /
     *   "Integer prewarm: ..." per the caller's established idiom rather than this helper's.
     * @param openGuard The guard that covered the caller's network open, threaded on: the
     *   ffmpeg arm's native open registers the stream with it for its length
     *   ([openFfmpegIntegerSource]).
     * @return the opened source + which decoder built it, or `null` if neither decoder could
     *   open the stream ([networkStream] and any reopened stream are already closed on this
     *   outcome — no leak on any exit path).
     */
    fun openHttpIntegerStreamWithFlacFallback(
        networkStream: NetworkInputStream,
        registry: StreamHandleRegistry,
        routingMimeType: String?,
        logTag: String,
        // Test seam only (mirrors shouldRouteNetworkStreamToFlac's own injected
        // flacNativeAvailable rationale — the JVM test runner always observes the
        // real bridge as unavailable, which would make the true-branch dead for
        // in-process tests otherwise). Production call sites never pass this;
        // the default is the real, non-injectable availability check.
        flacNativeAvailable: Boolean = FlacNativeBridge.isAvailable(),
        openGuard: NetworkOpenGuard?,
        reopenNetworkStream: () -> NetworkInputStream?,
    ): HttpIntegerRouteResult? {
        val routeToFlac = shouldRouteNetworkStreamToFlac(
            routingMimeType = routingMimeType,
            flacNativeAvailable = flacNativeAvailable,
            contentLength = networkStream.contentLength,
        )

        if (!routeToFlac) {
            return openFfmpegIntegerSource(networkStream, registry, logTag, openGuard)?.let { source ->
                HttpIntegerRouteResult(source, usedLibFlac = false, codecName = source.codecName)
            }
        }

        val candidateFlac = HttpFlacIntegerStreamSource(networkStream, registry)
        return try {
            candidateFlac.open()
            HttpIntegerRouteResult(candidateFlac, usedLibFlac = true, codecName = candidateFlac.codecName)
        } catch (e: Exception) {
            // The reopen, integer-lane
            // mirror of the resolver's float-lane fallback. The failed libFLAC init
            // already consumed STREAMINFO off the socket — close it, obtain a FRESH
            // stream via [reopenNetworkStream], and fall into the ffmpeg arm below.
            Log.w(logTag, "libFLAC integer network open failed, falling back to ffmpeg: ${e.message}")
            candidateFlac.close()

            val reopened = reopenNetworkStream() ?: return null
            openFfmpegIntegerSource(reopened, registry, logTag, openGuard)?.let { source ->
                HttpIntegerRouteResult(source, usedLibFlac = false, codecName = source.codecName)
            }
        }
    }

    private fun openFfmpegIntegerSource(
        networkStream: NetworkInputStream,
        registry: StreamHandleRegistry,
        logTag: String,
        openGuard: NetworkOpenGuard?,
    ): HttpIntegerStreamSource? {
        // NetworkOpenGuard "Post-open closeable extension": the native open
        // of an Ogg stream may read past the open (the peek, the tail check, the walk of a
        // chained file, its light opens), so the stream is
        // registered with the SAME openGuard that covered its open() for the length of the
        // native open: a supersede closes it, and the blocked reads end promptly.
        openGuard?.registerCloseable(networkStream)
        return try {
            HttpIntegerStreamSource(networkStream, registry).also { it.open() }
        } catch (e: Exception) {
            Log.w(logTag, "Integer network source (ffmpeg) open failed: ${e.message}")
            // Belt-and-suspenders: close the network stream in case the source's own
            // open() failure path (isAvailable gate or unforeseen exception) did not.
            // HttpIntegerStreamSource.open() closes networkInputStream on all documented
            // failure paths; this catch block is a final safety net.
            try { networkStream.close() } catch (_: Exception) { }
            null
        } finally {
            openGuard?.unregisterCloseable(networkStream)
        }
    }
}
