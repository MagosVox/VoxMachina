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

package com.voxmachinaaudio.player.data.m3u

import android.net.Uri
import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.enrichment.writeback.DocumentWritePort
import com.voxmachinaaudio.player.data.enrichment.writeback.SafDirEntry
import com.voxmachinaaudio.player.data.lyrics.SidecarStem
import kotlinx.coroutines.CancellationException

/**
 * The playlist transfer layer — bulk export and import orchestration, with no UI and no
 * ViewModel. `PlaybackViewModel.exportPlaylists` and
 * `importPlaylists` are its callers.
 *
 * It owns only the sequencing; the work is done by the pure pieces it composes:
 * [M3uScrollWriter] / [M3uScrollResolver] / [M3uParser] / [M3uTextDecoder], the enrichment
 * write port ([DocumentWritePort.createAndWrite] — create, write, fsync, reap on failure), and
 * `PlaylistRepository.appendImported` behind an injected writer. Everything that touches
 * Android lives behind an injected seam ([DocumentWritePort], the export's folder-listing function,
 * [ImportSource], the MIME string, the row loader), so the chain is testable end to end without a
 * device.
 *
 * Results are sealed outcomes — nothing is ever reported done that was not (`charter.md` §VI.4): a playlist is
 * [ExportResult.Written] only after `createAndWrite` returned a non-null document.
 *
 * **Threading.** [export] and [import] perform blocking provider and file I/O (document
 * listing and writes, bounded reads of the picked files) and must be called off the main
 * thread; the ViewModel dispatches them on `Dispatchers.IO`. Progress ([onProgress]) is reported
 * from whichever thread the caller runs them on.
 *
 * **Two failure vocabularies, never conflated.** [ExportRefusal] is why a whole export run
 * did not start; [ExportFailure] is why one playlist of a run was not written; [ImportFailure] is
 * why one picked file was not imported. The two `WRITE_FAILED` values ([ExportFailure] and
 * [ImportFailure]) name different events — `createAndWrite` returned null, versus the repository
 * write threw — and live in different types.
 *
 * @param loadLibraryRows the library's path identity, `SongDao.loudnessAnchorScanRows()`; null
 *   when the library is not bound yet, and the ViewModel's loader also returns null while the
 *   library has not yet been read, or while a full rescan's rebuild window is open (or the window
 *   moved during the read); a throw reads the same way (typed [ExportRefusal.NOT_READY] /
 *   [ImportFailure.NOT_READY], never silence).
 */
class PlaylistTransfer(
    private val loadLibraryRows: suspend () -> List<LoudnessAnchorScanRow>?,
) {

    /** Why one picked file of an import run was not imported. */
    enum class ImportFailure {
        /**
         * The library or the playlist writer is not bound yet; also returned when the ViewModel's
         * library loader yields null because the library has not yet been read, or a full rescan's
         * rebuild window is open (or the window moved during the read).
         */
        NOT_READY,

        /**
         * The picked file could not be read. An unexpected failure while decoding, parsing or
         * resolving that file also maps here — the reason is "this file could not be brought
         * in", not a verdict on its contents.
         */
        UNREADABLE,

        /** The picked file is longer than [M3uLimits.MAX_BYTES]. */
        TOO_LARGE,

        /** The picked file holds no entry and no non-blank `#PLAYLIST:`. */
        NO_ENTRIES,

        /** The playlist writer threw while creating the imported playlist; the other files are unaffected. */
        WRITE_FAILED,
    }

    /** Why a whole export run did not start. */
    enum class ExportRefusal {
        /** The chosen folder's tree id could not be read, so no parent document exists. */
        FOLDER_UNREADABLE,

        /**
         * The library is not bound yet; also returned when the ViewModel's library loader yields
         * null because the library has not yet been read, or a full rescan's rebuild window is open
         * (or the window moved during the read).
         */
        NOT_READY,
    }

    /** Why one playlist of an export run was not written. */
    enum class ExportFailure {
        /**
         * The folder could not be listed (the transient grant lapsed, the provider went away). The
         * run lists the folder ONCE, to learn which names it carries; when that listing fails, no
         * name can be chosen safely, so this is the fate of every playlist of the run.
         */
        FOLDER_LOST,

        /** `createAndWrite` returned null: a create, rename, write or fsync failure — the document was reaped. */
        WRITE_FAILED,
    }

    /** One playlist's fate in an export run, in the order the playlists were given. */
    sealed interface ExportResult {
        val playlistId: String
        val playlistName: String

        /** Written under [fileName] (the exact name the port verified it landed under). */
        data class Written(
            override val playlistId: String,
            override val playlistName: String,
            val fileName: String,
            val counts: M3uScrollWriter.Counts,
        ) : ExportResult

        data class Failed(
            override val playlistId: String,
            override val playlistName: String,
            val reason: ExportFailure,
        ) : ExportResult
    }

    sealed interface ExportOutcome {
        /** The run happened: [results] holds one entry per requested playlist, in order. */
        data class Completed(val folderName: String?, val results: List<ExportResult>) : ExportOutcome

        /** The run did not start. */
        data class Refused(val reason: ExportRefusal) : ExportOutcome
    }

    /**
     * Writes each of [playlists], one `.m3u8` file per playlist, into [parentDocumentUri],
     * sequentially; one failure never stops the rest.
     *
     * **Choosing a free name.** The Engine lists the folder ONCE per run, lazily at the first
     * playlist (no playlist, no listing), and seeds a set of taken names with every child's display
     * name, [fold]ed (NFC, then lower case — the sidecar leg's own comparison key,
     * [SidecarStem.key]). Each playlist walks `stem`, `stem (2)`, `stem (3)`… to the first name
     * whose folded form is not in that set, and adds its folded name after the write, so the run's
     * own files are never chosen twice. The comparison is folded, not exact, because some of the
     * volumes the provider fronts fold case (Android's emulated storage does) and others may
     * fold Unicode normalization (not sourced); the fold is
     * deliberately the wider test. Were the folder to hold `leg other.m3u8`, an exact lookup of
     * `Leg Other.m3u8` would answer Absent, and the provider would then rename the new document.
     * This does not go through [DocumentWritePort.documentNamed], whose exact match serves the
     * enrichment swap recovery and is left as it is.
     *
     * The port's own refusal stays as the backstop: [DocumentWritePort.createAndWrite] returns null
     * and reaps the document when the provider renames it to a name other than the one asked for,
     * which is what a concurrent writer landing the same name between the listing and the create
     * would cause. That playlist fails as [ExportFailure.WRITE_FAILED]; nothing is overwritten.
     *
     * @param listChildren the destination folder's direct children, or null when the listing failed
     *   — the lister's own contract (`SafChildLister.list`, as `SidecarLrcReader.listChildren`).
     *   A null listing fails EVERY playlist of the run as [ExportFailure.FOLDER_LOST]; it is never
     *   read as an empty folder (an unread folder is not a confirmed-empty one). A throw other than
     *   cancellation maps to the same [ExportFailure.FOLDER_LOST]; a [CancellationException]
     *   propagates.
     * @param parentDocumentUri the destination folder's parent document URI, or null when the
     *   edge could not convert the picked tree ([ExportRefusal.FOLDER_UNREADABLE]).
     * @param folderName the folder's display name for the summary (edge query; may be null).
     * @param mime the MIME for the document, resolved at the edge (`m3u8`'s own MIME, or
     *   `application/octet-stream`) — it is passed through verbatim so the provider does not
     *   coerce the extension.
     * @param onProgress `Working(done, total)` for the ViewModel: called once with
     *   `(0, total)` before the first playlist and once after each playlist finishes, written or
     *   failed — all inside this one call, so the run's taken-name set is never split across
     *   calls. Not called when the run is refused.
     */
    suspend fun export(
        documents: DocumentWritePort,
        listChildren: suspend (parent: Uri) -> List<SafDirEntry>?,
        parentDocumentUri: Uri?,
        folderName: String?,
        playlists: List<Playlist>,
        mime: String,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ExportOutcome {
        if (parentDocumentUri == null) return ExportOutcome.Refused(ExportRefusal.FOLDER_UNREADABLE)
        val rows = loadRowsOrNull() ?: return ExportOutcome.Refused(ExportRefusal.NOT_READY)
        val rowsBySongId = rows.associateBy { it.songId }

        // The folder's names, listed once and lazily: no playlist, no listing. `seeded` records that
        // the one listing ran, so a failed one (taken == null) is not retried per playlist.
        var seeded = false
        var taken: MutableSet<String>? = null
        val results = ArrayList<ExportResult>(playlists.size)
        onProgress(0, playlists.size)
        for (playlist in playlists) {
            if (!seeded) {
                taken = seedTakenNames(listChildren, parentDocumentUri)
                seeded = true
            }
            val names = taken
            results.add(
                if (names == null) {
                    ExportResult.Failed(playlist.id, playlist.name, ExportFailure.FOLDER_LOST)
                } else {
                    exportOne(documents, parentDocumentUri, playlist, rowsBySongId, mime, names)
                },
            )
            onProgress(results.size, playlists.size)
        }
        return ExportOutcome.Completed(folderName, results)
    }

    /**
     * The [fold]ed display names of every child of [parent], or null when the listing failed (a null
     * from [listChildren], or a throw other than cancellation). The set then also receives each name
     * this run writes.
     */
    private suspend fun seedTakenNames(
        listChildren: suspend (Uri) -> List<SafDirEntry>?,
        parent: Uri,
    ): MutableSet<String>? {
        val entries = try {
            listChildren(parent)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return null
        return entries.mapTo(HashSet()) { fold(it.displayName) }
    }

    /** The library rows, or null when none are bound — or when loading them threw (never a crash, never silence). */
    private suspend fun loadRowsOrNull(): List<LoudnessAnchorScanRow>? = try {
        loadLibraryRows()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun exportOne(
        documents: DocumentWritePort,
        parent: Uri,
        playlist: Playlist,
        rowsBySongId: Map<Long, LoudnessAnchorScanRow>,
        mime: String,
        taken: MutableSet<String>,
    ): ExportResult {
        fun failed(reason: ExportFailure) = ExportResult.Failed(playlist.id, playlist.name, reason)
        try {
            val stem = sanitizeFileStem(playlist.name)
            // The first name whose folded form no child of the folder, listed at the run's
            // start, and no file of this run carries (see [export]). The port's refusal of a
            // provider rename stays the backstop against a writer that landed it since the listing.
            var n = 1
            var fileName: String
            while (true) {
                fileName = (if (n == 1) stem else "$stem ($n)") + ".m3u8"
                if (fold(fileName) !in taken) break
                n++
            }
            val scroll = M3uScrollWriter.write(playlist, rowsBySongId)
            val bytes = scroll.text.toByteArray(Charsets.UTF_8)
            documents.createAndWrite(parent, fileName, mime, bytes)
                ?: return failed(ExportFailure.WRITE_FAILED)
            taken.add(fold(fileName))
            return ExportResult.Written(playlist.id, playlist.name, fileName, scroll.counts)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return failed(ExportFailure.WRITE_FAILED)
        }
    }

    /**
     * One picked file as the transfer layer sees it. The production implementation is
     * [M3uEdges.ContentResolverImportSource]; tests inject bytes.
     */
    interface ImportSource {
        /** The document's `OpenableColumns.DISPLAY_NAME`, or null. */
        fun displayName(): String?

        /** The file's directory as a real `/storage/…` path ([mappedDirectoryFor]), or null. */
        fun mappedDirectory(): String?

        /** Reads at most [limit] + 1 bytes and says whether the file fits within [limit]. */
        fun readBounded(limit: Int): BoundedRead
    }

    /** One picked file's fate in an import run. [sourceName] is the file's display name, when known. */
    sealed interface ImportOutcome {
        val sourceName: String?

        /**
         * Created as [playlistName] (the name it finally carries, after the repository's
         * de-duplication) under [playlistId] — the id the write returned, never a lookup by
         * name. [encoding] is the encoding the file was read as; the summary names it
         * whenever it is not UTF-8.
         */
        data class Created(
            override val sourceName: String?,
            val playlistId: String,
            val playlistName: String,
            val counts: M3uScrollResolver.Counts,
            val encoding: M3uTextDecoder.Encoding,
        ) : ImportOutcome

        data class Failed(
            override val sourceName: String?,
            val reason: ImportFailure,
        ) : ImportOutcome
    }

    /**
     * Imports each of [sources], one at a time; one bad file never stops the rest. Import
     * only ever creates a playlist (`library.L1`'s M3U-import exception): [createPlaylist]
     * must be the `PlaylistRepository.importPlaylist` write (the `appendImported` core) and
     * returns the created [Playlist] itself — its id (the one the write produced) and the
     * name it finally carries after de-duplication — which the outcome reports as written
     * (nothing is looked up by name). A throw from it fails that file as
     * [ImportFailure.WRITE_FAILED]; a throw from the library-row loader fails every file as
     * [ImportFailure.NOT_READY]. A read that throws or yields no stream, and an unexpected throw
     * while decoding, parsing or resolving a file, fail that file as [ImportFailure.UNREADABLE].
     * Cancellation is never swallowed.
     *
     * @param createPlaylist null when the repository is not bound yet
     *   ([ImportFailure.NOT_READY] for every file).
     * @param onProgress `Working(done, total)` for the ViewModel: called once with
     *   `(0, total)` before the first file and once after each file finishes, created or failed.
     */
    suspend fun import(
        sources: List<ImportSource>,
        createPlaylist: (suspend (name: String, entries: List<PlaylistEntry>) -> Playlist)?,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<ImportOutcome> {
        // Ready only when the writer is bound AND the library rows loaded; the index is built once
        // for the whole run. One nullable value, so the loop below tests readiness once.
        val ready = createPlaylist?.let { create ->
            loadRowsOrNull()?.let { rows -> ImportRun(M3uScrollResolver.LibraryIndex(rows), create) }
        }
        val outcomes = ArrayList<ImportOutcome>(sources.size)
        onProgress(0, sources.size)
        for (source in sources) {
            outcomes.add(
                if (ready == null) {
                    ImportOutcome.Failed(safeDisplayName(source), ImportFailure.NOT_READY)
                } else {
                    importOne(source, ready.index, ready.createPlaylist)
                },
            )
            onProgress(outcomes.size, sources.size)
        }
        return outcomes
    }

    private suspend fun importOne(
        source: ImportSource,
        index: M3uScrollResolver.LibraryIndex,
        createPlaylist: suspend (String, List<PlaylistEntry>) -> Playlist,
    ): ImportOutcome {
        val sourceName = safeDisplayName(source)
        fun failed(reason: ImportFailure) = ImportOutcome.Failed(sourceName, reason)

        val read = try {
            source.readBounded(M3uLimits.MAX_BYTES)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return failed(ImportFailure.UNREADABLE)
        }
        val bytes = when (read) {
            is BoundedRead.Bytes -> read.bytes
            BoundedRead.TooLarge -> return failed(ImportFailure.TOO_LARGE)
            BoundedRead.Unreadable -> return failed(ImportFailure.UNREADABLE)
        }

        // The pure per-file steps. An unexpected throw while decoding, parsing or resolving fails
        // THIS file only — it must never abort the batch and lose the outcomes already made.
        // (A `mappedDirectory()` throw is absorbed to null below, not failed.)
        val prepared = try {
            val decoded = M3uTextDecoder.decode(bytes)
            val parsed = M3uParser.parse(decoded.text) ?: return failed(ImportFailure.NO_ENTRIES)

            val name = parsed.playlistName
                ?: sourceName?.let { M3uParser.extractFilename(it) }?.takeIf { it.isNotBlank() }
                ?: DEFAULT_NAME

            val mappedDirectory = try {
                source.mappedDirectory()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            PreparedFile(name, M3uScrollResolver.resolve(index, mappedDirectory, parsed.entries), decoded.encoding)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return failed(ImportFailure.UNREADABLE)
        }

        val created = try {
            createPlaylist(prepared.name, prepared.resolution.entries)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return failed(ImportFailure.WRITE_FAILED)
        }
        return ImportOutcome.Created(
            sourceName,
            created.id,
            created.name,
            prepared.resolution.counts,
            prepared.encoding,
        )
    }

    /** What an import run needs to start: the library's path index and the bound playlist writer. */
    private class ImportRun(
        val index: M3uScrollResolver.LibraryIndex,
        val createPlaylist: suspend (String, List<PlaylistEntry>) -> Playlist,
    )

    /** What [importOne]'s pure steps produced for one file: the name to create, its entries, the encoding read. */
    private class PreparedFile(
        val name: String,
        val resolution: M3uScrollResolver.Resolution,
        val encoding: M3uTextDecoder.Encoding,
    )

    private fun safeDisplayName(source: ImportSource): String? = try {
        source.displayName()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        /** The name of a file with neither a `#PLAYLIST:` nor a usable display name. */
        const val DEFAULT_NAME = "Imported Playlist"

        /**
         * The comparison key of a whole file name for the run's taken-name set: NFC, then lower case
         * — exactly [SidecarStem.key], the fold the sidecar leg uses to match a folder's names
         * (`SidecarLrc.kt`). That function is stem-named but total over any string, so it is reused
         * for the full name (extension included) rather than mirrored. The seed, the candidate test
         * and the add after a write all use this one function.
         */
        private fun fold(fileName: String): String = SidecarStem.key(fileName)

        private const val STEM_MAX_UTF8_BYTES = 200
        private const val FALLBACK_STEM = "Playlist"
        private const val UNSAFE_NAME_CHARS = "/\\:*?\"<>|"

        /**
         * The file name stem (no extension) for a playlist called [name]:
         * `/ \ : * ? " < > |` and framing-class characters become `_`; leading and trailing
         * dots and spaces are trimmed; the result is capped at 200 UTF-8 bytes on a code-point
         * boundary (leaving room under the 255-byte limit for a ` (n)` suffix and `.m3u8`);
         * "Playlist" when nothing is left. The cap can expose a trailing space or dot, so the
         * trim is applied again after it.
         */
        internal fun sanitizeFileStem(name: String): String {
            val replaced = buildString(name.length) {
                for (ch in name) {
                    append(if (ch in UNSAFE_NAME_CHARS || M3uFraming.isFramingChar(ch)) '_' else ch)
                }
            }
            val trimmed = replaced.trim { it == '.' || it == ' ' }
            val capped = capUtf8(trimmed, STEM_MAX_UTF8_BYTES).trim { it == '.' || it == ' ' }
            return capped.ifEmpty { FALLBACK_STEM }
        }

        /** [text] cut to at most [maxBytes] UTF-8 bytes, never splitting a code point. */
        private fun capUtf8(text: String, maxBytes: Int): String {
            var bytes = 0
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val width = Character.charCount(cp)
                val cost = when {
                    cp < 0x80 -> 1
                    cp < 0x800 -> 2
                    cp < 0x10000 -> 3
                    else -> 4
                }
                if (bytes + cost > maxBytes) break
                bytes += cost
                i += width
            }
            return text.substring(0, i)
        }
    }
}
