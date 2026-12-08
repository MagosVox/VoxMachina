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
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Local byte-cache for fetched cover art.
 *
 * The pipeline downloads the governed art bytes and hands them here. Each
 * release key holds up to two files in an app-private directory:
 *
 * - the 512px display preview (`{key}.jpg`), decoded/downsampled/compressed
 *   from the bytes, which the review UI displays from a LOCAL path with **zero
 *   view-time network**;
 * - optionally the downloaded original bytes (`{key}.orig`, written only for
 *   an exact-pressing cover that fits the embedded-picture budget), which the
 *   accept step reads instead of downloading the cover again.
 *
 * Both live in the purgeable `cacheDir`, so a reader must treat a missing file
 * as a normal case. [sweep] removes every file no unreviewed candidate row
 * points to, and is the only deleter of stored previews and originals; each
 * store removes only its own temp file on failure, and the OS may purge the
 * cache directory at any time.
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

    /**
     * Write [bytes] untouched as the [key]-keyed original beside the preview.
     * Returns its absolute path, or `null` on any write failure (the partial
     * temp file is deleted; never throws). Default: stores nothing.
     */
    suspend fun storeOriginal(key: String, bytes: ByteArray): String? = null

    /** The local path of the [key]-keyed original if a non-empty file exists,
     *  else null. Default: none. */
    fun originalPathFor(key: String): String? = null

    /**
     * Delete every cached preview, original and temp file whose stem (the file
     * name without `.jpg`, `.orig`, `.jpg.tmp` or `.orig.tmp`) is not in the
     * set [keptStems] returns. [keptStems] is called only when the directory
     * holds at least one such file, so an empty cache costs no query. Default:
     * deletes nothing.
     */
    suspend fun sweep(keptStems: suspend () -> Set<String>) {}
}

class EnrichmentArtCacheImpl(private val cacheDir: File) : EnrichmentArtCache {

    private val artDir: File get() = File(cacheDir, DIR_NAME)

    override fun pathFor(key: String): String? {
        val f = fileFor(key)
        return if (f.exists() && f.length() > 0L) f.absolutePath else null
    }

    override fun originalPathFor(key: String): String? {
        val f = originalFileFor(key)
        return if (f.exists() && f.length() > 0L) f.absolutePath else null
    }

    override suspend fun storeOriginal(key: String, bytes: ByteArray): String? = withContext(Dispatchers.IO) {
        val target = originalFileFor(key)
        val tmp = File(artDir, "${target.name}.tmp")
        try {
            artDir.mkdirs()
            // Same crash-atomic write as the preview: a half-written original is
            // never read back as a valid one.
            FileOutputStream(tmp).use { it.write(bytes) }
            if (tmp.renameTo(target)) {
                target.absolutePath
            } else {
                tmp.delete()
                null
            }
        } catch (e: CancellationException) {
            tmp.delete()
            throw e
        } catch (e: Exception) {
            tmp.delete()
            null
        }
    }

    override suspend fun sweep(keptStems: suspend () -> Set<String>) = withContext(Dispatchers.IO) {
        val files = artDir.listFiles { f -> f.isFile && stemOf(f.name) != null }
        if (files.isNullOrEmpty()) return@withContext
        val kept = keptStems()
        for (f in files) {
            if (stemOf(f.name) !in kept) f.delete()
        }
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

    private fun fileFor(key: String): File = File(artDir, "${safeStem(key)}.jpg")

    private fun originalFileFor(key: String): File = File(artDir, "${safeStem(key)}.orig")

    // releaseMbid is a UUID, but sanitize defensively — never let a key
    // escape the enrichment_art directory.
    private fun safeStem(key: String): String = key.replace(UNSAFE_KEY_CHARS, "_")

    /** The key stem of a cache file name, or null when it is not a cache file. */
    private fun stemOf(name: String): String? =
        FILE_SUFFIXES.firstOrNull { name.endsWith(it) }?.let { name.removeSuffix(it) }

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
        private val FILE_SUFFIXES = listOf(".jpg.tmp", ".orig.tmp", ".jpg", ".orig")
    }
}
