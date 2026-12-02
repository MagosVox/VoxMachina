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

package com.voxmachinaaudio.player.data

import android.util.Log
import java.net.URLDecoder
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

private const val TAG = "CacheDirectoryManager"

/**
 * Resolves the cache destination for a download: the `friendlyFolder` (server subfolder
 * under `Music/Vox Downloads/`) and the `sanitisedFilename`.
 *
 * **Layout:**
 * ```
 * Music/Vox Downloads/<friendlyFolder>/<sanitisedFilename>
 * ```
 * where `<friendlyFolder>` is the server's UPnP `friendlyName`, sanitised and with a
 * collision suffix if two distinct servers share the same friendly-name. The
 * `<sanitisedFilename>` is derived from the URI's last path-segment via
 * [sanitiseFilename].
 *
 * **No `Build.VERSION.SDK_INT` branches:** API 29 native APIs are used throughout.
 * MediaStore `RELATIVE_PATH` + `IS_PENDING` is API 29 native; minSdk is 29.
 */
open class CacheDirectoryManager(
    private val serverFolderStore: ServerFolderLookup,
) {

    /**
     * Resolves the [CacheDestination] for a network track download.
     *
     * Delegates to [ServerFolderStore] for the `friendlyFolder` resolution, applying
     * collision-suffix mitigation on first download per `sourceServerId`. The
     * [sanitisedFilename] is computed from [urlLastPathSegment] via [sanitiseFilename].
     *
     * @param sourceServerId Authoritative server UUID (I46, WL-27).
     * @param friendlyName Raw UPnP `friendlyName` string. Used to derive the folder
     *   name on first download; ignored on subsequent downloads for the same UUID
     *   (stable-mapping invariant in [ServerFolderStore]).
     * @param urlLastPathSegment The last path segment of the track's HTTP URI. More
     *   stable as a filename seed than the DIDL `<dc:title>` (which can contain special
     *   characters or vary across DIDL refreshes). Example: `"track01.flac"`.
     * @param mimeType Optional MIME type from DIDL `protocolInfo` (e.g. `"audio/flac"`).
     *   Used as a fallback file extension when [urlLastPathSegment] has none.
     * @return [CacheDestination] with the resolved folder, sanitised filename, and
     *   RELATIVE_PATH string for MediaStore insertion.
     */
    open suspend fun resolveCacheDestination(
        sourceServerId: String,
        friendlyName: String,
        urlLastPathSegment: String,
        mimeType: String?,
    ): CacheDestination {
        val friendlyFolder = serverFolderStore.recordFolderForFirstDownload(
            sourceServerId = sourceServerId,
            candidateFriendlyName = friendlyName,
        )
        val mimeExt = mimeType?.let { mimeToExtension(it) }
        val filename = sanitiseFilename(urlLastPathSegment, mimeExt)
        val relativePath = "Music/Vox Downloads/$friendlyFolder/"
        return CacheDestination(
            friendlyFolder = friendlyFolder,
            sanitisedFilename = filename,
            relativePath = relativePath,
        )
    }

    /**
     * Sanitises a URI last-path-segment into a safe filename for MediaStore insertion.
     *
     * **Pipeline (WL-27):**
     * 1. URL-decode (`%2F` → `/`, `%20` → ` `, etc.) using UTF-8.
     * 2. Strip any path-traversal components — keep only the basename after the last `/`.
     * 3. Whitelist `[A-Za-z0-9._-]` — every other character becomes `_`.
     * 4. Truncate to 200 characters.
     * 5. If empty after sanitisation: fallback to
     *    `"track_<8-char-hash-of-original-segment>.<ext>"`.
     *
     * @param urlLastPathSegment The raw last path segment from the track URI. May be
     *   URL-encoded (e.g. `"my%20track%2Fwith%2Fslashes.flac"`).
     * @param mimeTypeFallbackExt File extension to append in the fallback case (without
     *   leading `.`). For example, `"flac"`. Null → no extension in fallback.
     * @return A filesystem-safe filename string, never blank.
     */
    fun sanitiseFilename(urlLastPathSegment: String, mimeTypeFallbackExt: String?): String {
        val decoded = try {
            URLDecoder.decode(urlLastPathSegment, "UTF-8")
        } catch (_: Exception) {
            urlLastPathSegment
        }

        // Step 2: Keep only the basename after the last `/` (path-traversal mitigation).
        val basename = decoded.substringAfterLast('/')

        val whitelisted = basename.map { c ->
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c == '.' || c == '_' || c == '-'
            ) c else '_'
        }.joinToString("")

        val truncated = whitelisted.take(200)

        // Step 5: Fallback if empty.
        if (truncated.isBlank()) {
            val hash = urlLastPathSegment.hashCode().toUInt().toString(16).padStart(8, '0')
            val ext = if (mimeTypeFallbackExt != null) ".$mimeTypeFallbackExt" else ""
            Log.w(TAG, "sanitiseFilename: empty result for segment='$urlLastPathSegment', using fallback")
            return "track_$hash$ext"
        }
        return truncated
    }
}


/**
 * Resolved destination for a single download.
 *
 * @param friendlyFolder The user-visible subfolder name under `Music/Vox Downloads/`
 *   (e.g. `"MinimServer_2"` or `"MinimServer_2_a3f9"` for a collision case; the raw
 *   bracket suffix is re-sanitised through [sanitiseFolderName] so brackets become `_`).
 * @param sanitisedFilename The filesystem-safe filename (e.g. `"track01.flac"`).
 * @param relativePath The MediaStore `RELATIVE_PATH` value —
 *   `"Music/Vox Downloads/<friendlyFolder>/"`. Always ends with `/`.
 */
data class CacheDestination(
    val friendlyFolder: String,
    val sanitisedFilename: String,
    val relativePath: String,
)


/**
 * Rolling 5-second throughput tracker for an active download.
 *
 * Records byte-count samples with timestamps, expiring samples older than
 * [windowMillis]. The [bytesPerSecond] flow emits the rolling-window average
 * every second.
 *
 * **Thread safety:** [recordBytes] is thread-safe via [AtomicLong] + the
 * [ConcurrentLinkedDeque]. [reset] is called from the coordinator coroutine
 * before each new download starts.
 *
 * The throughput value emitted by [bytesPerSecond] is the input to
 * the Source Migration 50%-progress feasibility heuristic.
 */
class DownloadThroughputTracker {

    private val windowMillis: Long = 5_000L

    /** Monotonically accumulating byte count across the current download. */
    private val byteCounter = AtomicLong(0L)

    /**
     * Samples: pairs of (epochMs, cumulativeBytes) recorded at each [recordBytes] call.
     * Old samples are expired on each [bytesPerSecond] emission tick.
     */
    private val samples = ConcurrentLinkedDeque<Pair<Long, Long>>()

    /**
     * Records [byteCount] bytes received in the current download chunk.
     *
     * Called from [NetworkDownloadStream.copyToSink]'s `progressEmitter` callback on
     * the download thread. [AtomicLong] addition is thread-safe without locking.
     */
    fun recordBytes(byteCount: Long) {
        val cumulative = byteCounter.addAndGet(byteCount)
        samples.addLast(System.currentTimeMillis() to cumulative)
    }

    /**
     * Rolling-window bytes-per-second emission.
     *
     * Emits once per second. Each emission computes the byte delta over the last
     * [windowMillis] by comparing the oldest sample within the window against the
     * newest sample. Expired samples (older than `now - windowMillis`) are removed.
     *
     * Returns `0L` when fewer than two samples are present (download just started or
     * stalled). The flow is cold and terminates only when the collector is cancelled.
     */
    fun bytesPerSecond(): Flow<Long> = flow {
        while (true) {
            delay(1_000L)
            val now = System.currentTimeMillis()
            val cutoff = now - windowMillis

            while (samples.peekFirst()?.first?.let { it < cutoff } == true) {
                samples.pollFirst()
            }

            val bps = if (samples.size >= 2) {
                val oldest = samples.peekFirst()
                val newest = samples.peekLast()
                if (oldest != null && newest != null && newest.first > oldest.first) {
                    val bytesDelta = newest.second - oldest.second
                    val timeDeltaMs = newest.first - oldest.first
                    (bytesDelta * 1000L) / timeDeltaMs
                } else {
                    0L
                }
            } else {
                0L
            }

            emit(bps.coerceAtLeast(0L))
        }
    }

    /**
     * Resets all internal state. Called by [DownloadCoordinator] before each new
     * download begins so the throughput window reflects only the current download.
     */
    fun reset() {
        byteCounter.set(0L)
        samples.clear()
    }
}

// ---------------------------------------------------------------------------
// MIME → extension helpers (internal, used by sanitiseFilename fallback)
// ---------------------------------------------------------------------------

/**
 * Best-effort mapping from common audio MIME types to file extensions.
 * Returns null for unrecognised types; caller omits the extension in that case.
 *
 * Not exhaustive — only the MIME types Vox can actually decode are covered.
 */
internal fun mimeToExtension(mimeType: String): String? = when {
    mimeType.contains("flac", ignoreCase = true) -> "flac"
    mimeType.contains("alac", ignoreCase = true) -> "m4a"
    mimeType.contains("mp4", ignoreCase = true) -> "m4a"
    mimeType.contains("aiff", ignoreCase = true) -> "aiff"
    mimeType.contains("wav", ignoreCase = true) -> "wav"
    mimeType.contains("mpeg", ignoreCase = true) -> "mp3"
    mimeType.contains("mp3", ignoreCase = true) -> "mp3"
    mimeType.contains("dsf", ignoreCase = true) -> "dsf"
    mimeType.contains("dsd", ignoreCase = true) -> "dsf"
    mimeType.contains("dff", ignoreCase = true) -> "dff"
    else -> null
}
