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

import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.m3u.M3uParser.M3uEntry
import com.voxmachinaaudio.player.data.scan.joinPath
import java.text.Normalizer
import java.util.Locale

/**
 * Pure Kotlin import resolver — parsed M3U entries to [PlaylistEntry]s over the library's own
 * path identity. No Android dependencies — JVM-testable. It resolves granted-folder tracks as
 * well as MediaStore ones, and relative paths against the picked file's directory.
 *
 * **The maps.** A [LibraryIndex], built once from the [LoudnessAnchorScanRow]s — once per import
 * run, not once per file ([resolve] with a prebuilt index; the rows overload builds one for a
 * single call) — the same `(canonicalLocation, fileName)` pair the `songs` unique index treats as a file's identity:
 *  - **exact**: `NFC(joinPath(canonicalLocation, fileName))`;
 *  - **case-folded**: the same key, `lowercase(Locale.ROOT)`;
 *  - **filename**: `NFC(fileName)` case-folded.
 *
 * A key produced by more than one row is **ambiguous** and never resolves. Rows with a blank
 * `fileName` name no file and enter no map (a path ending in `/` must not land on one).
 *
 * **A Track entry** (input path NFC-normalized; an ambiguous hit at any step ends resolution
 * as a Ghost, with no fall-through):
 *  1. exact; 2. case-folded; 3. path aliases (`/sdcard/`, `/mnt/sdcard/` ↔ `/storage/emulated/0/`)
 *  on both maps; 4. relative to the picked file's directory (relative = neither `/`-leading,
 *  drive-letter-leading, nor a URL), when a [mappedDirectory] is known; 5. a unique filename (the input's
 *  last segment must be non-blank); 6. otherwise a Ghost carrying `#EXTINF`'s title and artist.
 *
 * **An Unavailable entry** tries steps 1–3 only, never the filename step. A hit is
 * Resolved — a same-device return or a heal; otherwise a Ghost with exactly its `#VOX-*`
 * fields. An empty identity is a Ghost with an empty path.
 *
 * **Heals.** The record shape does not say whether an identity came from a present song that
 * could not be named (it returns here, unchanged) or from a Ghost whose path now names a
 * library track (a heal). The two are told apart by the row the identity resolved to: this
 * device's own writer ([M3uScrollWriter.isNameable]) would have written a Track record for a
 * nameable row, so an Unavailable record that resolves to one can only be a former Ghost.
 * [Counts.healed] counts exactly those.
 */
object M3uScrollResolver {

    /**
     * What a resolve produced. [resolved] and [ghosts] partition the entries; [healed] is the
     * part of [resolved] that were former Ghosts (see the class KDoc); [relativeUnmapped]
     * counts Track entries with a relative path that reached step 4 with no [mappedDirectory]
     * to resolve against — the summary names it only when non-zero.
     */
    data class Counts(
        val resolved: Int,
        val ghosts: Int,
        val healed: Int,
        val relativeUnmapped: Int,
    )

    data class Resolution(val entries: List<PlaylistEntry>, val counts: Counts)

    private val DRIVE_LETTER = Regex("^[A-Za-z]:/")

    /**
     * A URL scheme followed by `://` (`http://`, `file:///`) — a listener's own foreign line. An Engine
     * identity does not meet it, given `CanonicalLocationSynthesizer.normalize` and the rooted-first
     * branch (see [isPathShaped]); that a provider's `fileName` holds no `/` stays an assumption.
     */
    private val URL_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*://")

    private val ALIASES = listOf(
        "/sdcard/" to "/storage/emulated/0/",
        "/storage/emulated/0/" to "/sdcard/",
        "/mnt/sdcard/" to "/storage/emulated/0/",
        "/storage/emulated/0/" to "/mnt/sdcard/",
    )

    private const val PRIMARY_ROOT_SEGMENTS = 3 // storage / emulated / 0
    private const val SECONDARY_ROOT_SEGMENTS = 2 // storage / <uuid>

    /** One map lookup's verdict. */
    internal sealed interface Lookup {
        data class Hit(val row: LoudnessAnchorScanRow) : Lookup
        data object Ambiguous : Lookup
        data object Miss : Lookup
    }

    internal class KeyMap {
        private val rows = HashMap<String, LoudnessAnchorScanRow>()
        private val ambiguous = HashSet<String>()

        fun add(key: String, row: LoudnessAnchorScanRow) {
            if (key in ambiguous) return
            if (rows.containsKey(key)) {
                rows.remove(key)
                ambiguous.add(key)
            } else {
                rows[key] = row
            }
        }

        fun get(key: String): Lookup = when {
            key in ambiguous -> Lookup.Ambiguous
            else -> rows[key]?.let { Lookup.Hit(it) } ?: Lookup.Miss
        }
    }

    /**
     * The library's path maps (see the class KDoc), built once from [rows] and reused for every
     * file of an import run. Immutable after construction.
     */
    class LibraryIndex(rows: List<LoudnessAnchorScanRow>) {
        private val exact = KeyMap()
        private val folded = KeyMap()
        private val byName = KeyMap()

        init {
            for (row in rows) {
                if (row.fileName.isBlank()) continue
                val key = nfc(joinPath(row.canonicalLocation, row.fileName))
                exact.add(key, row)
                folded.add(key.lowercase(Locale.ROOT), row)
                byName.add(nfc(row.fileName).lowercase(Locale.ROOT), row)
            }
        }

        /** Steps 1–3 for an NFC-normalized absolute-style [path]. */
        internal fun byPath(path: String): Lookup {
            exact.get(path).let { if (it !is Lookup.Miss) return it }
            folded.get(path.lowercase(Locale.ROOT)).let { if (it !is Lookup.Miss) return it }
            for ((from, to) in ALIASES) {
                if (!path.startsWith(from, ignoreCase = true)) continue
                val aliased = to + path.substring(from.length)
                exact.get(aliased).let { if (it !is Lookup.Miss) return it }
                folded.get(aliased.lowercase(Locale.ROOT)).let { if (it !is Lookup.Miss) return it }
            }
            return Lookup.Miss
        }

        /** Step 5: the unique-filename lookup for the last segment [fileName] of an NFC-normalized input path (lower-cased here). */
        internal fun byFilename(fileName: String): Lookup = byName.get(fileName.lowercase(Locale.ROOT))
    }

    /**
     * Resolves [entries] (file order) against [rows], building a [LibraryIndex] for this one
     * call. An import run of several files builds the index once and calls the [LibraryIndex]
     * overload for each.
     */
    fun resolve(
        rows: List<LoudnessAnchorScanRow>,
        mappedDirectory: String?,
        entries: List<M3uEntry>,
    ): Resolution = resolve(LibraryIndex(rows), mappedDirectory, entries)

    /**
     * Resolves [entries] (file order) against a prebuilt [index]. [mappedDirectory] is the
     * picked file's directory as a real `/storage/…` path (see [mappedDirectoryFor]), or null
     * when it cannot be mapped; it is used only for relative Track paths.
     */
    fun resolve(
        index: LibraryIndex,
        mappedDirectory: String?,
        entries: List<M3uEntry>,
    ): Resolution {
        val out = ArrayList<PlaylistEntry>(entries.size)
        var resolved = 0
        var ghosts = 0
        var healed = 0
        var relativeUnmapped = 0

        for (entry in entries) {
            when (entry) {
                is M3uEntry.Track -> {
                    val track = entry.track
                    val outcome = resolveTrack(index, nfc(track.path), mappedDirectory)
                    if (outcome.relativeUnmapped) relativeUnmapped++
                    val row = outcome.row
                    if (row != null) {
                        out.add(PlaylistEntry.Resolved(row.songId))
                        resolved++
                    } else {
                        out.add(
                            PlaylistEntry.Ghost(
                                originalPath = track.path,
                                // A path ending in '/' has no file name to show: no title, not "".
                                displayTitle = track.title
                                    ?: M3uParser.extractFilename(track.path).takeIf { it.isNotBlank() },
                                displayArtist = track.artist,
                            ),
                        )
                        ghosts++
                    }
                }
                is M3uEntry.Unavailable -> {
                    val hit = if (entry.identity.isEmpty()) null else (index.byPath(nfc(entry.identity)) as? Lookup.Hit)?.row
                    if (hit != null) {
                        out.add(PlaylistEntry.Resolved(hit.songId))
                        resolved++
                        if (M3uScrollWriter.isNameable(hit)) healed++
                    } else {
                        out.add(PlaylistEntry.Ghost(entry.identity, entry.title, entry.artist))
                        ghosts++
                    }
                }
            }
        }
        return Resolution(out, Counts(resolved, ghosts, healed, relativeUnmapped))
    }

    private class TrackOutcome(val row: LoudnessAnchorScanRow?, val relativeUnmapped: Boolean)

    private fun resolveTrack(index: LibraryIndex, path: String, mappedDirectory: String?): TrackOutcome {
        // Steps 1–3.
        when (val hit = index.byPath(path)) {
            is Lookup.Hit -> return TrackOutcome(hit.row, false)
            Lookup.Ambiguous -> return TrackOutcome(null, false)
            Lookup.Miss -> Unit
        }

        // Step 4 — relative to the picked file's directory.
        var relativeUnmapped = false
        if (isRelative(path)) {
            if (mappedDirectory == null) {
                relativeUnmapped = true
            } else {
                val joined = resolveRelative(mappedDirectory, path)
                if (joined != null) {
                    when (val hit = index.byPath(nfc(joined))) {
                        is Lookup.Hit -> return TrackOutcome(hit.row, false)
                        Lookup.Ambiguous -> return TrackOutcome(null, false)
                        Lookup.Miss -> Unit
                    }
                }
            }
        }

        // Step 5 — a unique filename. An input ending in "/" names a directory, not a file. The
        // guard is a short-circuit only: a blank name could not hit anyway, since a blank-named row
        // never enters the map, so dropping it changes no result (an equivalent mutant).
        val last = path.substringAfterLast('/')
        if (last.isNotBlank()) {
            when (val hit = index.byFilename(last)) {
                is Lookup.Hit -> return TrackOutcome(hit.row, relativeUnmapped)
                Lookup.Ambiguous, Lookup.Miss -> Unit
            }
        }
        return TrackOutcome(null, relativeUnmapped)
    }

    /**
     * Relative = neither `/`-leading, drive-letter-leading (`^[A-Za-z]:/`, after the parser's backslash
     * rewrite), nor a URL ([URL_SCHEME]). A URL (`http://nas/a.mp3`) is a foreign absolute spelling,
     * not a path to follow from the playlist's folder: it is neither joined with the mapped directory
     * nor counted in [Counts.relativeUnmapped] (the summary names "relative paths" only when
     * the file had some). It still passes steps 1–3 and 5 unchanged. A scheme-less path whose first
     * segment holds a `:` (`Rock: Live/x.mp3`) stays relative. Declared limit: a scheme form
     * without `//` (`file:/storage/x.mp3`, `urn:…`) does NOT match [URL_SCHEME], so it stays relative and,
     * when no directory is mapped (the only case [Counts.relativeUnmapped] counts), is counted — widening
     * the scheme test to `:/` would capture `Rock:/x`.
     */
    private fun isRelative(path: String): Boolean =
        !path.startsWith("/") && !DRIVE_LETTER.containsMatchIn(path) && !URL_SCHEME.containsMatchIn(path)

    /**
     * Whether a Ghost's [identity] reads as a path a listener may be shown (the identity of
     * a `THIS_DEVICE_ONLY` song is "opaque and never displayed"). True for a real rooted
     * path ([M3uScrollWriter.isRealRootedPath]), a drive-letter path (a foreign Windows path,
     * backslashes included), a URL (`^[A-Za-z][A-Za-z0-9+.-]*://` — `http://nas/a.mp3`,
     * `file:///storage/emulated/0/Music/a.mp3`, as VLC and Kodi write them), and a relative path.
     * False for an empty identity, for the false `/storage/home` mapping, and for the
     * document-shaped identities the library's `canonicalLocation` takes when it is not a
     * filesystem path — `saf:<authority>:<docId>/…` and `<volume>:<relPath>/…`: their first
     * segment holds a `:` that no drive letter explains.
     *
     * That rule protects only the Engine's OWN opaque identities, and the URL clause never meets one.
     * It is reached only by NON-ROOTED identities — every rooted one (each MediaStore DATA parent,
     * the un-normalized `File(c).parent` fallback in `LibrarySyncManager`, the mapped
     * external-storage SAF path) takes the `startsWith("/")` branch first. The Engine's non-rooted
     * identities are `saf:<authority>:<docId>…` and `<volume>:<relPath>…`:
     *  - `saf:<authority>:<docId>` WOULD match [URL_SCHEME] by itself whenever the authority began
     *    with `//` (`saf://x:<docId>`: `SafAdmissionPolicy.isAdmissibleAuthority` admits any non-blank,
     *    non-deny-listed authority). It is built by `CanonicalLocationSynthesizer.fromSaf`, which
     *    runs `normalize` on BOTH its branches (the external-storage mapping and the opaque `saf:`
     *    one), and `normalize` collapses every `/` run to one `/`, so `saf:` is never followed by
     *    `//` (the regression guard is `M3uPathShapeTest`);
     *  - `<volume>:<relPath>` is built by `CanonicalLocationSynthesizer.fromMediaStore` through its
     *    `normalize`, which collapses every `/` run to one `/`, so its first `:` is never followed
     *    by `//` (the regression guard is `M3uPathShapeTest`).
     * A listener's own URL therefore stays visible. That `fileName` holds no `/` is an ASSUMPTION
     * about providers (a SAF display name is the provider's own string, unconstrained by the
     * Engine), never relied on as a fact above.
     *
     * Declared limits: a relative path whose FIRST segment holds a `:` (`Rock: Live/x.mp3`, legal on
     * some filesystems) is read as opaque, as is a scheme form without `//` (`file:/storage/x.mp3`,
     * `urn:…`) — the dialog shows its title and no path line, a missing line, never a wrong one; a
     * URL is shown as the file spelled it, query string and all.
     */
    internal fun isPathShaped(identity: String): Boolean {
        if (identity.isBlank()) return false
        if (identity.startsWith("/")) return M3uScrollWriter.isRealRootedPath(identity)
        if (DRIVE_LETTER.containsMatchIn(identity.replace('\\', '/'))) return true
        if (URL_SCHEME.containsMatchIn(identity)) return true
        return !identity.substringBefore('/').contains(':')
    }

    /**
     * [relative] resolved against [directory], `.` and `..` normalized, or null when it would
     * escape the volume root (`/storage/emulated/0` for the primary volume, `/storage/<uuid>`
     * otherwise) — an escape is refused, never clamped.
     */
    private fun resolveRelative(directory: String, relative: String): String? {
        val stack = directory.split('/').filter { it.isNotEmpty() }.toMutableList()
        if (stack.firstOrNull() != "storage") return null
        val rootSegments = if (stack.size >= PRIMARY_ROOT_SEGMENTS &&
            stack[1] == "emulated" && stack[2] == "0"
        ) {
            PRIMARY_ROOT_SEGMENTS
        } else {
            SECONDARY_ROOT_SEGMENTS
        }
        for (segment in relative.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (stack.size <= rootSegments) return null
                    stack.removeAt(stack.size - 1)
                }
                else -> stack.add(segment)
            }
        }
        return "/" + stack.joinToString("/")
    }

    private fun nfc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
}
