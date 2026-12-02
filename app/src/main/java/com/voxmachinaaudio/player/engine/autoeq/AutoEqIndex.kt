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

package com.voxmachinaaudio.player.engine.autoeq

import android.content.Context
import androidx.annotation.WorkerThread
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runtime reader for the bundled AutoEQ GraphicEQ database.
 *
 * Asset format (produced by scripts/bundle_autoeq.py):
 *   autoeq_index.bin   — entry table: name, source, offset, length
 *   autoeq_profiles.bin — concatenated GraphicEQ profile text (UTF-8)
 *
 * The index is loaded once and cached in memory (~437 KB). Profile text
 * is read on demand via individual asset-stream seeks.
 *
 * All public methods are @WorkerThread — call from a coroutine or background thread.
 */
object AutoEqIndex {

    private const val INDEX_ASSET    = "autoeq_index.bin"
    private const val PROFILES_ASSET = "autoeq_profiles.bin"

    private const val MAGIC   = "AEQI"
    private const val VERSION = 1

    /** Represents one headphone + measurement-source entry in the index. */
    data class Entry(
        val name: String,
        val source: String,
        /** Byte offset of this profile's text in autoeq_profiles.bin. */
        val offset: Long,
        /** Byte length of this profile's text. */
        val length: Int,
    )

    @Volatile private var cachedIndex: List<Entry>? = null

    /**
     * Load and cache the full index. Safe to call multiple times — returns the
     * cached copy after first load.
     *
     * @throws IOException if the asset is missing or corrupt.
     */
    @WorkerThread
    @Throws(IOException::class)
    fun loadIndex(context: Context): List<Entry> {
        cachedIndex?.let { return it }
        val entries = parseIndex(context)
        cachedIndex = entries
        return entries
    }

    /**
     * Case-insensitive substring search over headphone names.
     * Loads the index on first call.
     *
     * @param query Substring to search for (empty string returns all entries).
     * @return Matching entries in index order (name-sorted).
     */
    @WorkerThread
    @Throws(IOException::class)
    fun search(context: Context, query: String): List<Entry> {
        val index = loadIndex(context)
        if (query.isEmpty()) return index
        val q = query.lowercase()
        return index.filter { it.name.lowercase().contains(q) }
    }

    /**
     * Load the raw GraphicEQ profile text for a given entry.
     *
     * Each profile is a single "GraphicEQ: freq gain; ..." line parseable by
     * [com.voxmachinaaudio.player.engine.dsp.GraphicEqParser].
     *
     * @throws IOException if the asset cannot be read.
     */
    @WorkerThread
    @Throws(IOException::class)
    fun loadProfile(context: Context, entry: Entry): String {
        context.assets.open(PROFILES_ASSET).use { stream ->
            val skipped = stream.skip(entry.offset)
            if (skipped != entry.offset) {
                throw IOException(
                    "Could not seek to offset ${entry.offset} in $PROFILES_ASSET " +
                        "(skipped $skipped)"
                )
            }
            val buf = ByteArray(entry.length)
            var read = 0
            while (read < entry.length) {
                val n = stream.read(buf, read, entry.length - read)
                if (n < 0) throw IOException("Unexpected EOF in $PROFILES_ASSET at offset ${entry.offset + read}")
                read += n
            }
            return buf.toString(Charsets.UTF_8)
        }
    }

    /** Drop the cached index (e.g. in low-memory conditions). */
    fun clearCache() {
        cachedIndex = null
    }


    @WorkerThread
    private fun parseIndex(context: Context): List<Entry> {
        val bytes = context.assets.open(INDEX_ASSET).use { it.readBytes() }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        // Magic
        val magic = ByteArray(4)
        bb.get(magic)
        val magicStr = magic.toString(Charsets.US_ASCII)
        if (magicStr != MAGIC) {
            throw IOException("Bad magic in $INDEX_ASSET: '$magicStr' (expected '$MAGIC')")
        }

        // Version
        val version = bb.int
        if (version != VERSION) {
            throw IOException("Unsupported $INDEX_ASSET version $version (expected $VERSION)")
        }

        // Entry count
        val count = bb.int
        val entries = ArrayList<Entry>(count)

        repeat(count) {
            val nameLen = bb.short.toInt() and 0xFFFF
            val name = ByteArray(nameLen).also { bb.get(it) }.toString(Charsets.UTF_8)

            val sourceLen = bb.short.toInt() and 0xFFFF
            val source = ByteArray(sourceLen).also { bb.get(it) }.toString(Charsets.UTF_8)

            val offset = bb.long
            val length = bb.int

            entries += Entry(name, source, offset, length)
        }

        return entries
    }
}
