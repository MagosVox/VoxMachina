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

package com.voxmachinaaudio.player.service

import android.graphics.Bitmap
import java.io.File

/**
 * The URI-plus-freshness-token memo backing
 * [PlaybackService.loadAlbumArtIfNeeded]'s decoded album-art bitmap cache.
 *
 * Extracted out of [PlaybackService] as a testable unit because [PlaybackService]
 * extends [android.app.Service] and cannot be constructed standalone on the JVM test
 * runner — mirrors the [SleepTimerController] extraction pattern. Holds only the memo
 * state (no I/O of its own); [PlaybackService] calls [freshnessToken] on
 * [kotlinx.coroutines.Dispatchers.IO] to compute the token before consulting [get].
 *
 * ## Why a freshness token, not just a URI
 * The atomic unique-temp writes and the data-layer liveness sweep restore a
 * dead-but-latched `cacheDir/art/{id}.jpg` by REWRITING IT IN PLACE — same path string,
 * new bytes, new mtime. A URI-string-only memo cannot see that, so a healed file would
 * never be re-read for the lifetime of the service instance's cache: the notification,
 * lock-screen, AND home-screen widget (fed the same decoded bitmap via
 * `MediaSession.metadata` → `onMetadataChanged` → `LesserWitnessController.persistAlbumArt`)
 * would all keep serving the stale pre-heal bitmap indefinitely.
 */
internal class ArtBitmapMemo {

    private var cachedUri: String? = null
    private var cachedToken: Long = 0L
    private var cachedBitmap: Bitmap? = null

    /**
     * Returns the cached bitmap iff both [uri] and [token] match the memo (a HIT),
     * else `null` (a MISS — caller must re-decode).
     */
    fun get(uri: String, token: Long): Bitmap? =
        if (uri == cachedUri && token == cachedToken) cachedBitmap else null

    /**
     * Advances the memo to [uri]/[token]/[bitmap]. Callers gate this call on a non-null
     * decode result (the null-decode retry-suppression guard) — this class does not
     * enforce that itself, it only stores what it is given.
     */
    fun store(uri: String, token: Long, bitmap: Bitmap) {
        cachedUri = uri
        cachedToken = token
        cachedBitmap = bitmap
    }

    /** Resets the memo to empty — used when the current track has no art (`artUri == null`). */
    fun clear() {
        cachedUri = null
        cachedToken = 0L
        cachedBitmap = null
    }

    companion object {
        /**
         * Freshness token for [uri] given [artCacheDir] (this app's `cacheDir/art`).
         *
         * Only local files under [artCacheDir] are eligible (the one directory the healing
         * writers atomically rewrite in place); any other absolute path or a `content://`
         * URI returns `0L`, preserving the URI-string-only memo behavior for
         * those cases (there is nothing local to go stale — a `content://` MediaStore art
         * URI rotation is a different string entirely and already busts the old memo).
         * `File.lastModified()` returns `0L` for a nonexistent file, which also correctly
         * busts the memo (a since-deleted cache file must not keep serving a stale bitmap).
         *
         * Eligibility is gated on [File.isAbsolute] rather than a hardcoded `"/"` prefix
         * check — on Android (POSIX paths) these are equivalent (a `content://` URI is
         * never absolute; a `cacheDir`-derived path always is), and
         * it lets this gate be exercised against
         * a real filesystem from a non-POSIX JVM test host.
         *
         * This is filesystem I/O (`File.lastModified()` stats the file) — callers must
         * invoke it off the main thread (see [PlaybackService.loadAlbumArtIfNeeded]).
         */
        fun freshnessToken(artCacheDir: File, uri: String): Long {
            val file = File(uri)
            if (!file.isAbsolute) return 0L
            val artCacheDirPath = artCacheDir.path + File.separator
            if (!file.path.startsWith(artCacheDirPath)) return 0L
            return file.lastModified()
        }
    }
}
