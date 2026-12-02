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

package com.voxmachinaaudio.player.data.enrichment

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Local byte-cache for fetched cover art.
 *
 * Downloading and caching the actual art bytes is left to this cache by
 * [CoverArtArchiveClient]: the pipeline downloads the governed bytes and hands them here to be
 * decoded/downsampled/compressed and written to an app-private file, so the
 * review UI displays the art from a LOCAL path with **zero view-time network**.
 *
 * **Injected collaborator, not a raw Context.** The concrete
 * [EnrichmentArtCacheImpl] holds the `cacheDir`; it is passed into
 * [EnrichmentFetchPass.run] as a plain parameter so the pass stays JVM-testable
 * (fakes substitute a no-op/deterministic cache) — the same "thin shell / fat
 * testable core" posture the pass already keeps for its DAO/network seams.
 *
 * **Separate keyspace from the library art cache.**
 * Reuses `LibrarySyncManager`'s decode→downsample→compress idiom but
 * writes to `cacheDir/enrichment_art/`, NOT the library's own
 * `cacheDir/art/{songId}.jpg` — proposed, un-accepted cover art must never land
 * in the keyspace the library/player reads as a song's REAL art (that would
 * display fetched art as the song's own before the listener consents). Keyed by
 * releaseMbid (album-cluster), matching the one-fetch-per-release dedup.
 */
interface EnrichmentArtCache {
    /**
     * Decode/downsample/compress [bytes] and write to the [key]-keyed local
     * file. Returns its absolute path, or `null` on any decode/write failure
     * (a corrupt or non-decodable payload is never cached). [key] is the
     * releaseMbid.
     */
    suspend fun store(key: String, bytes: ByteArray): String?

    /** The local path for [key] if a non-empty cached file exists, else null. */
    fun pathFor(key: String): String?
}

class EnrichmentArtCacheImpl(private val cacheDir: File) : EnrichmentArtCache {

    private val artDir: File get() = File(cacheDir, DIR_NAME)

    override fun pathFor(key: String): String? {
        val f = fileFor(key)
        return if (f.exists() && f.length() > 0L) f.absolutePath else null
    }

    override suspend fun store(key: String, bytes: ByteArray): String? = withContext(Dispatchers.IO) {
        try {
            val bitmap = decodeDownsampled(bytes) ?: return@withContext null
            try {
                artDir.mkdirs()
                val target = fileFor(key)
                // Crash-atomic write (LibrarySyncManager idiom): compress to a
                // temp sibling, then rename — a half-written .jpg is never read
                // back as a valid cached path.
                val tmp = File(artDir, "${target.name}.tmp")
                FileOutputStream(tmp).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                }
                if (tmp.renameTo(target)) {
                    target.absolutePath
                } else {
                    tmp.delete()
                    null
                }
            } finally {
                bitmap.recycle()
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun fileFor(key: String): File {
        // releaseMbid is a UUID, but sanitize defensively — never let a key
        // escape the enrichment_art directory.
        val safe = key.replace(UNSAFE_KEY_CHARS, "_")
        return File(artDir, "$safe.jpg")
    }

    private fun decodeDownsampled(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while (w / sample > MAX_EDGE_PX || h / sample > MAX_EDGE_PX) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    companion object {
        const val DIR_NAME = "enrichment_art"
        const val MAX_EDGE_PX = 512
        const val JPEG_QUALITY = 85
        private val UNSAFE_KEY_CHARS = Regex("[^A-Za-z0-9._-]")
    }
}
