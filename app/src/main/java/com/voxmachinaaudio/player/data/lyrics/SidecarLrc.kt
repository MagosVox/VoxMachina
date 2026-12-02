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

package com.voxmachinaaudio.player.data.lyrics

import android.net.Uri
import com.voxmachinaaudio.player.audio.metadata.CueSheetParser
import com.voxmachinaaudio.player.data.enrichment.writeback.SafDirEntry
import java.io.IOException
import java.text.Normalizer
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * What the sidecar leg found for one track — a tri-state, never a Boolean (the
 * `Undetermined != Absent` discipline of
 * `DocumentWritePort.DocumentLookupResult`).
 */
internal sealed interface SidecarLrcResult {
    /** A sibling `.lrc` was read and decoded; [text] holds at least one non-blank character. */
    data class Found(val text: String) : SidecarLrcResult

    /**
     * The folder was listed and holds no usable sibling `.lrc`: none by that stem, an
     * over-cap file (skipped, nothing shown from it), or a blank one.
     */
    data object Absent : SidecarLrcResult

    /**
     * The leg could not look: the parent document did not resolve (a legacy `file://` row, a
     * MediaStore row without coordinates, a revoked grant), the listing failed, or the read
     * failed. Fails closed — the embedded candidates stand — and is not a statement that no
     * sidecar exists.
     */
    data object Undetermined : SidecarLrcResult
}

/**
 * The facade's composition rule, in one place: a [SidecarLrcResult.Found] becomes the
 * [LyricCarrier.SIDECAR_LRC] candidate; [SidecarLrcResult.Absent] and
 * [SidecarLrcResult.Undetermined] add no candidate (the embedded ones stand). Used by
 * `LibrarySyncManager.readLyricCandidatesForSong` and asserted by `SidecarLrcTest`.
 */
internal fun SidecarLrcResult.toCandidate(): LyricCandidate? =
    (this as? SidecarLrcResult.Found)?.let { LyricCandidate(LyricCarrier.SIDECAR_LRC, it.text) }

/**
 * The pure sidecar name match: which child of a folder is the track's `<stem>.lrc`.
 *
 * The extension is matched case-insensitively and the stem by its **NFC form, ignoring
 * case** — a Mac-written decomposed name matches a precomposed track name, and `Song.LRC`
 * beside `song.flac` is found on a case-insensitive store (the stem rule `FolderArtFinder`
 * applies by lowercasing the cursor name). When several children match, the one whose NFC
 * stem is byte-equal to the track's wins, else the first in listing order.
 */
internal object SidecarStem {

    private const val LRC_SUFFIX = ".lrc"

    /** The comparison key of a stem: NFC, case-folded. */
    internal fun key(stem: String): String =
        Normalizer.normalize(stem, Normalizer.Form.NFC).lowercase()

    /** [fileName] without its final `.ext`; the whole name when it has no extension. */
    internal fun stemOf(fileName: String): String = fileName.substringBeforeLast('.', fileName)

    /** The child of [entries] that is [trackFileName]'s sibling `.lrc`, or `null`. */
    fun findLrc(entries: List<SafDirEntry>, trackFileName: String): SafDirEntry? {
        val trackStem = stemOf(trackFileName)
        val trackKey = key(trackStem)
        val matches = entries.filter { entry ->
            entry.displayName.length > LRC_SUFFIX.length &&
                entry.displayName.endsWith(LRC_SUFFIX, ignoreCase = true) &&
                key(entry.displayName.dropLast(LRC_SUFFIX.length)) == trackKey
        }
        if (matches.size <= 1) return matches.firstOrNull()
        val exact = Normalizer.normalize(trackStem, Normalizer.Form.NFC)
        return matches.firstOrNull {
            Normalizer.normalize(it.displayName.dropLast(LRC_SUFFIX.length), Normalizer.Form.NFC) == exact
        } ?: matches.first()
    }
}

/**
 * The sidecar leg of the play-time lyric reader.
 *
 * One call: resolve the track's parent document → list its children → match `<stem>.lrc` →
 * read at most 256 KiB → decode: BOM → strict UTF-8 ([CueSheetParser.decodeUnicodeOrNull], the
 * Unicode half of the one chain the Engine owns) → the bounded legacy-CJK sniff
 * ([LegacyCjkSniff]) →
 * Windows-1252. The `.cue` chain is NOT given the sniff.
 *
 * The three seams are functions so the leg is JVM-testable without a provider; production
 * wiring lives in `LibrarySyncManager` (the sole lawful constructor — the resolver is built
 * from LSM's own `resolveTreeUriFor`, the listing is the read-side `SafChildLister`, the read
 * is `FolderCueFinder.readBoundedBytes` at `MAX_CUE_BYTES`).
 *
 * **Reach (the resolver's, not re-derived here):** SAF rows through their document-shaped
 * `uri`; MediaStore rows through their `(treeAuthority, parentDocId)` coordinates; a row with
 * neither — including a legacy `file://` row — resolves no parent and is [SidecarLrcResult.Undetermined].
 *
 * @param parentDocumentUriFor the track's parent document, or `null` (fails closed).
 * @param listChildren the folder's direct children, or `null` when the listing failed (a
 *   missing provider answer, a malformed cursor, a throw at any point of the walk — the
 *   lister's own contract). Production wiring answers it through the facade's one-entry,
 *   single-flight slot and its deadline: the reader neither knows nor cares
 *   how long the folder took.
 * @param readBytes the sidecar's bytes; `null` when the file exceeds the read cap (skipped);
 *   throws [IOException] / [SecurityException] when it cannot be read.
 */
internal class SidecarLrcReader(
    private val parentDocumentUriFor: suspend (songId: Long) -> Uri?,
    private val listChildren: suspend (parent: Uri) -> List<SafDirEntry>?,
    private val readBytes: suspend (sidecar: Uri) -> ByteArray?,
) {

    /** Reads the sidecar for [songId], whose audio file is named [trackFileName]. */
    suspend fun read(songId: Long, trackFileName: String): SidecarLrcResult {
        val parent = parentDocumentUriFor(songId) ?: return SidecarLrcResult.Undetermined
        val entries = listChildren(parent) ?: return SidecarLrcResult.Undetermined
        val sidecar = SidecarStem.findLrc(entries, trackFileName) ?: return SidecarLrcResult.Absent
        currentCoroutineContext().ensureActive() // a skipped track stops before the read, not after
        val bytes = try {
            readBytes(sidecar.uri)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return SidecarLrcResult.Undetermined
        } catch (_: SecurityException) {
            return SidecarLrcResult.Undetermined
        } ?: return SidecarLrcResult.Absent // over the cap: skipped, nothing shown from it
        val text = CueSheetParser.decodeUnicodeOrNull(bytes)
            ?: LegacyCjkSniff.decodeOrNull(bytes)
            ?: String(bytes, CueSheetParser.WINDOWS_1252)
        return if (text.isNullOrBlank()) SidecarLrcResult.Absent else SidecarLrcResult.Found(text)
    }
}
