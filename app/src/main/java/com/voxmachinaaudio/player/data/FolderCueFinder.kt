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

import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.voxmachinaaudio.player.audio.metadata.CueSheet
import com.voxmachinaaudio.player.audio.metadata.CueSheetParser
import com.voxmachinaaudio.player.audio.metadata.CueTrackEnrichment
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-directory CUE sidecar finder.
 *
 * Sibling to [FolderArtFinder]. Walks a SAF directory once per scan, parses every `.cue`
 * file found via [CueSheetParser], and answers per-track enrichment lookups keyed on the
 * audio file's `displayName`. Cache key `"saf:<authority>:<parentDocId>"`; cache lifetime
 * reset at scan completion via [clearCache].
 *
 * **Single cache lookup per cascade-arm:** [findCueLookupForFolder]
 * returns a [FolderCueLookup] pair `(enrichment, rawSidecar)` from one cache traversal.
 * Both fields nullable; null result = no FILE-match for this displayName in any sheet in
 * this folder.
 *
 * **Sidecar surfacing discipline:** rawSidecar bytes ride only when the sheet's FILE
 * list references `displayName` — a co-located CUE that doesn't reference this file is NOT
 * surfaced (foreign-CUE-bytes hazard ruled out).
 */
class FolderCueFinder(
    private val context: android.content.Context,
    private val parser: CueSheetParser = CueSheetParser,
) {

    /**
     * One parsed-CUE entry per folder. `parsedSheets` may be empty (sentinel for
     * "walked the folder, found no parseable CUE"); `rawTextsByIndex` maps each
     * parsed-sheet index to its raw text bytes.
     */
    private data class FolderCueCacheEntry(
        val parsedSheets: List<CueSheet>,
        val rawTextsByIndex: Map<Int, String>,
    )

    private val cache = ConcurrentHashMap<String, FolderCueCacheEntry>()

    /**
     * Resolve the per-track enrichment + raw-sidecar pair for [displayName] in the SAF folder
     * addressed by ([treeUri], [parentDocId]). Single cache lookup; both fields of
     * [FolderCueLookup] are nullable. Returns null only when the folder walk failed at the
     * authority-resolve seam (treeUri authority blank).
     */
    fun findCueLookupForFolder(
        treeUri: Uri,
        parentDocId: String,
        displayName: String,
    ): FolderCueLookup? {
        val entry = loadOrWalkSaf(treeUri, parentDocId) ?: return null
        return resolveLookup(entry, displayName)
    }

    private fun resolveLookup(entry: FolderCueCacheEntry, displayName: String): FolderCueLookup? {
        if (entry.parsedSheets.isEmpty()) return null
        entry.parsedSheets.forEachIndexed { idx, sheet ->
            val enrichment = sheet.findTrackForFile(displayName)
            if (enrichment != null) {
                return FolderCueLookup(enrichment = enrichment, rawSidecar = entry.rawTextsByIndex[idx])
            }
        }
        return null
    }


    private fun loadOrWalkSaf(treeUri: Uri, parentDocId: String): FolderCueCacheEntry? {
        val authority = treeUri.authority ?: return null
        val key = "saf:$authority:$parentDocId"
        val cached = cache[key]
        if (cached != null) return cached
        val walked = walkSafFolder(treeUri, parentDocId)
        cache[key] = walked
        return walked
    }

    private fun walkSafFolder(treeUri: Uri, parentDocId: String): FolderCueCacheEntry {
        val childUri = try {
            DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "buildChild failed: $parentDocId", e)
            return EMPTY_ENTRY
        }

        val cueDocIds = mutableListOf<String>()
        try {
            context.contentResolver.query(
                childUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null, null, null,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "query SecurityException at $parentDocId", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "query IllegalArgumentException at $parentDocId", e)
            null
        }?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            if (idIdx < 0 || nameIdx < 0) return@use
            while (cursor.moveToNext()) {
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val name = cursor.getString(nameIdx) ?: continue
                if (!name.lowercase().endsWith(".cue")) continue
                val docId = cursor.getString(idIdx) ?: continue
                cueDocIds += docId
            }
        }

        if (cueDocIds.isEmpty()) return EMPTY_ENTRY

        return parseSheets(cueDocIds) { docId ->
            val docUri = try {
                DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            } catch (e: IllegalArgumentException) {
                Log.d(TAG, "buildDocUri failed: $docId", e)
                null
            }
            docUri?.let { readSidecarBytes(it, label = docId) }
        }
    }


    /**
     * Parse a list of CUE-sidecar references into a [FolderCueCacheEntry]. The
     * [byteSource] lambda yields raw bytes for each reference (or null on failure);
     * I15 mandates [readBoundedBytes] + [MAX_CUE_BYTES] cap +
     * OOM defense.
     */
    private fun parseSheets(
        refs: List<String>,
        byteSource: (String) -> ByteArray?,
    ): FolderCueCacheEntry {
        val sheets = mutableListOf<CueSheet>()
        val rawTexts = mutableMapOf<Int, String>()
        for (ref in refs) {
            val bytes = byteSource(ref) ?: continue
            val sheet = parser.parse(bytes)
            if (sheet == null) {
                Log.d(TAG, "cue-parse-failed: $ref")
                continue
            }
            val raw = try { decodeBytesLenient(bytes) } catch (_: Throwable) { null }
            val idx = sheets.size
            sheets += sheet
            if (raw != null) rawTexts[idx] = raw
        }
        return FolderCueCacheEntry(sheets.toList(), rawTexts.toMap())
    }

    /** Read sidecar bytes via [readBoundedBytes] with the I15 OOM-defense pattern. */
    private fun readSidecarBytes(uri: Uri, label: String): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                readBoundedBytes(stream, MAX_CUE_BYTES)
            }
        } catch (e: SecurityException) {
            Log.d(TAG, "openInputStream SecurityException: $label", e)
            null
        } catch (e: java.io.IOException) {
            Log.d(TAG, "openInputStream IOException: $label", e)
            null
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "openInputStream OOM-fallback: $label", e)
            null
        }
    }

    /**
     * Decode CUE bytes for `cueSheetRaw` passthrough. Delegates to [CueSheetParser.decodeBytes]
     * so the raw-text site uses the exact same charset precedence (BOM → UTF-8 validation →
     * Windows-1252) as the parsed-sheet site — preventing the windows-1252 corruption seam.
     * Returns null for empty input only; otherwise
     * always succeeds (Windows-1252 fallback maps every byte).
     */
    private fun decodeBytesLenient(bytes: ByteArray): String? = parser.decodeBytes(bytes)

    /**
     * Clear the SAF cache. Must be called at the end of each scan so that folder-contents
     * changes on the next scan are reflected.
     */
    fun clearCache() {
        cache.clear()
    }

    companion object {
        private const val TAG = "FolderCueFinder"

        private val EMPTY_ENTRY = FolderCueCacheEntry(emptyList(), emptyMap())

        /**
         * Upper bound on bytes ingested per `.cue` sidecar. CUE files are plain text
         * describing track boundaries; in the wild they rarely exceed a few KB. Cap
         * generously at 256 KB so the listener's worst-case sidecar still rides
         * through, but a pathological / accidental giant file (multi-GB rip-log
         * misnamed `.cue`, byte-bomb, etc.) cannot OOM the scan process.
         *
         * Hardening parity with art-extraction's `ART_BYTES_MAX` cohort.
         */
        internal const val MAX_CUE_BYTES: Int = 256 * 1024

        /**
         * Read up to [cap] bytes from [stream] into a fresh ByteArray; returns null
         * if the stream provides more than [cap] bytes (treated as malformed input,
         * parser never sees it). The buffer is sized to the actual byte count read,
         * so well-behaved small sidecars don't pay the cap-sized allocation.
         */
        @JvmStatic
        internal fun readBoundedBytes(stream: java.io.InputStream, cap: Int): ByteArray? {
            val buf = ByteArray(cap + 1)
            var total = 0
            while (total <= cap) {
                val n = stream.read(buf, total, buf.size - total)
                if (n <= 0) break
                total += n
            }
            if (total > cap) {
                Log.d(TAG, "cue exceeds $cap bytes; rejected")
                return null
            }
            return buf.copyOf(total)
        }
    }
}

/**
 * Result of a folder-CUE lookup: enrichment for the per-track text-overlay cascade arm,
 * and the raw sidecar bytes for the orthogonal cueSheetRaw passthrough.
 *
 * Both fields nullable; null instance returned by the lookup methods = no FILE-match
 * in any sheet in this folder.
 */
data class FolderCueLookup(
    val enrichment: CueTrackEnrichment?,
    val rawSidecar: String?,
)
