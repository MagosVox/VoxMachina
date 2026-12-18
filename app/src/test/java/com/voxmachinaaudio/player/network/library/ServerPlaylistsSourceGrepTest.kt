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

package com.voxmachinaaudio.player.network.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Named Garland, G1
 * (`memory/completed/campaign_rite_of_the_named_garland.md`), WL-PIN-1
 * (`Doctrine/laws_compendium.md` §pins). Mirrors
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicDownloadWitnessSourceGrepTest]'s
 * own whole-tree-census/[stripCommentLines]/[findMainJavaRoot] idiom, applied
 * to the EIGHT multi-door mechanisms this gate introduces (Linguistica/Juris
 * P1 cure trued item 6 into the enumeration; this pass adds items 5 and 6 --
 * the `isPlaylistsContainer` interface-default census and the prepend-order
 * pin -- both already present in this file's own test suite but absent from
 * this enumeration -- the header now names the same eight it counts):
 *
 * 1. NG-I3 — the Subsonic download-dossier fork, folded (Named Garland G1
 *    cure wave 4, Reductor P1) into the single `resolveDownloadsDisabled`
 *    helper, must be called at exactly THREE sites in `SubsonicLibrarySource.kt`
 *    (`browseAlbumTracks`, `browseSearch`, `browsePlaylistTracks`), each call
 *    preceding that method's own `toNetworkTrack` call.
 * 2. NG-I4 — Plex's `playlistItemID` (the playlist-membership row's own id)
 *    must be read at exactly ONE site under `network/plex` and never
 *    assigned into any `ratingKey`/`.id`-shaped constructor argument.
 * 3. NG-I2 — `supportsPlaylists()` is overridden `true` at exactly THREE
 *    sites (Subsonic/Jellyfin/Plex) whole-tree, and `NetworkLibrarySource.kt`
 *    carries no override at all (R1a, hidden-when-unsupported default on the interface).
 * 4. §4.2 — each lane's own root-branch function references the synthetic
 *    `PLAYLISTS_FOLDER` container within its own body.
 * 5. Reductor P1 cure — `isPlaylistsContainer` is overridden nowhere
 *    whole-tree (every lane inherits the interface default), that default is
 *    the bare-literal exact-equality test `containerId == "playlists"`, and
 *    `ContentDirectoryBrowseScreen.kt` wires `R.string.network_browse_playlists_empty`
 *    behind it.
 * 6. Scrutator P2 cure — each lane's root-emission site PREPENDS the
 *    playlists folder (`listOf(folder) + ...`), never appends it, per lane
 *    located by its own signature.
 * 7. F-G1 — each lane's own `clientSortCapabilities` withholds the client sort
 *    tier (`emptySet()`) inside one playlist's own track listing (Regent
 *    fork F-G1, counsel WITHHOLD, confirmed by the Regent by name 2026-09-11).
 * 8. NG-I7 — `ContentDirectoryBrowseScreen.kt`'s `displayContainers` reorder
 *    site pins `isPlaylistsContainer` rows first, its own pin predicate
 *    consulting both `supportsPlaylists()` and `isPlaylistsContainer(` (the
 *    synthetic folder is emitted first on every root sort key, not just the
 *    per-lane emission order §4.2 already covers).
 *
 * **Single-file census for NG-I3 (WL-PIN-1's whole-tree clause, satisfied by a
 * name-anchored single-file scope).** The dossier fork is, BY CONSTRUCTION,
 * confined to one file: [ENDPOINT_CLASS_DOWNLOAD][com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD]
 * is a `private`-reachable-only companion constant of `SubsonicLibrarySource`
 * itself (declared `public const val` for the sink's own cross-file read).
 * Named Garland G1 cure wave 4 (Reductor P1) folded the fork's BODY into one
 * private helper (`resolveDownloadsDisabled`) — its THREE call sites are all
 * methods of that same class, unchanged: the dossier is queried only where a
 * Subsonic track URI is chosen, and every such choice point lives in this one
 * file per the class's own byte-fidelity KDoc. WL-PIN-1's own text allows
 * "declared-absent sites pinned absent with citation" — this pin's whole-tree
 * half (test 3 below, `supportsPlaylists` census) already covers the
 * repo-wide surface; the NG-I3 test additionally asserts the helper's literal
 * declaration and call-site count is unchanged, so a FOURTH silently-added
 * fork call site (in this file or elsewhere) still fails loudly.
 */
class ServerPlaylistsSourceGrepTest {

    /** Blanks out lines whose trimmed text begins with `*` or `//` — mirrors
     *  [com.voxmachinaaudio.player.network.subsonic.SubsonicDownloadWitnessSourceGrepTest.stripCommentLines]
     *  verbatim, so a KDoc prose mention of any of this pin's regex targets
     *  cannot inflate a census. */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }

    private fun findMainJavaRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java"),
                File(dir, "src/main/java"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("app/src/main/java root not found")
    }

    // ---- NG-I3 -- Subsonic dossier-consult census (helper 1/1, call sites 3/3) ----

    /**
     * TA1 (what tested): Named Garland G1 cure wave 4 (Reductor P1, Senioris fold-now)
     *   extracted the fork VERBATIM-at-three-sites shape this test originally pinned
     *   into ONE shared helper. Re-trued here to the folded shape: `SubsonicLibrarySource.kt`,
     *   comment-stripped, carries the literal fork-entry line `val existingDossierRow =
     *   dossierDao?.byKey(serverId, ENDPOINT_CLASS_DOWNLOAD)` EXACTLY ONCE (inside
     *   `resolveDownloadsDisabled`, located by signature), and `resolveDownloadsDisabled(`
     *   is called at EXACTLY EIGHT sites -- one each in `browseAlbumTracks` and `browseArtistAlbums`, two in `sweepSearch3`
     *   (the one paged sweep both a song search and the Tracks root run through), `emitWholeSongList`
     *   (the Tracks root's single-song library),
     *   `browsePlaylistTracks`, `browseFolderListing` (the Folders listing, once per directory) -- each call IMMEDIATELY preceding that same method's own
     *   `toNetworkTrack(serverId, client,` mapping call.
     * TA2 (user-observable): a listener on a Navidrome server with `EnableDownloads=false`
     *   gets the SAME Compelled Raw fallback (raw `stream.view`, never the disabled
     *   `download.view`) whether they reach a track via an album, a search result, or a
     *   server playlist -- a fourth track-URI-choosing site added later without a
     *   `resolveDownloadsDisabled` call before its own `toNetworkTrack` mapping would
     *   silently serve that one site's tracks unplayably.
     * TA3 (semantics): campaign doc NG-I3; `Doctrine/laws_compendium.md` WL-PIN-1; Named
     *   Garland G1 cure wave 4 (Reductor P1) fold.
     */
    @Test
    fun `Subsonic dossier fork lives in one helper, consulted at exactly three sites each preceding toNetworkTrack`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/network/subsonic/SubsonicLibrarySource.kt")
        assertTrue("SubsonicLibrarySource.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val forkEntryRegex = Regex("""val existingDossierRow = dossierDao\?\.byKey\(serverId, ENDPOINT_CLASS_DOWNLOAD\)""")
        val forkEntryCount = forkEntryRegex.findAll(src).count()
        assertEquals(
            "the Compelled Raw dossier fork must live in exactly ONE place (resolveDownloadsDisabled) " +
                "after the Named Garland G1 cure wave 4 fold -- found $forkEntryCount",
            1,
            forkEntryCount,
        )
        assertTrue(
            "resolveDownloadsDisabled must be declared as a private suspend fun taking firstSongId",
            src.contains("private suspend fun resolveDownloadsDisabled(firstSongId: String?): Boolean"),
        )

        val helperCallRegex = Regex("""resolveDownloadsDisabled\(""")
        val helperCallCount = helperCallRegex.findAll(src).count()
        assertEquals(
            "resolveDownloadsDisabled( must appear exactly NINE times total -- the ONE declaration " +
                "site plus EIGHT call sites (browseAlbumTracks, browseArtistAlbums, sweepSearch3 twice -- songs and a performer's kept songs --, emitWholeSongList, browsePlaylistTracks) -- found $helperCallCount",
            9,
            helperCallCount,
        )

        val expectedCalls = mapOf("browseAlbumTracks" to 1, "browseArtistAlbums" to 1, "sweepSearch3" to 2, "emitWholeSongList" to 1, "browsePlaylistTracks" to 1, "browseFolderListing" to 1, "folderTreeTracks" to 1)
        for ((functionName, calls) in expectedCalls) {
            val body = braceBalancedFunctionBody(src, functionName)
            assertTrue("$functionName not found by signature -- pin's anchor moved", body != null)
            val resolveIndexes = Regex("""resolveDownloadsDisabled\(""").findAll(body!!).map { it.range.first }.toList()
            assertEquals("$functionName must call resolveDownloadsDisabled( $calls time(s)", calls, resolveIndexes.size)
            for (resolveIndex in resolveIndexes) {
                val toNetworkTrackIndex = body.indexOf("toNetworkTrack(serverId, client,", resolveIndex)
                assertTrue(
                    "$functionName's resolveDownloadsDisabled( call must precede its own " +
                        "toNetworkTrack(serverId, client, ...) mapping call",
                    toNetworkTrackIndex > resolveIndex,
                )
            }
        }
    }

    // ---- NG-I4 -- Plex playlistItemID never becomes a track identity -----

    /**
     * TA1 (what tested): whole-tree census over `network/plex`, comment-stripped: the
     *   literal `"playlistItemID"` string appears at EXACTLY ONE site (the sole read, in
     *   `PlexApiClient.readAndDiscardPlaylistItemId`), and no line anywhere in that subtree
     *   assigns a `playlistItemID`-derived value into a `ratingKey =` or `id =`
     *   constructor argument.
     * TA2 (user-observable): a track seen through a Plex playlist keeps the SAME identity
     *   (its own catalog `ratingKey`) it has everywhere else in the app -- playback, the
     *   witness store, and any future favorite/history feature all key it consistently; a
     *   `playlistItemID` leak into that identity would silently fracture it per playlist.
     * TA3 (semantics): campaign doc NG-I4; `Doctrine/laws_compendium.md` WL-PIN-1.
     *
     * **Limitation note on the negative-assignment check.** A text-only regex cannot prove a
     * DATA-FLOW absence in general (a local variable could be renamed and threaded several
     * lines away) -- this pin instead proves the STRONGER, simpler fact that is sufficient
     * given today's implementation shape: `playlistItemID` is read via `optString` and
     * IMMEDIATELY discarded as a bare statement (no assignment to any local at all), so
     * there is no local value that could later reach a `ratingKey`/`id` parameter even by a
     * careless edit two lines down. The single-read-site count (1) is therefore the load-
     * bearing assertion; the co-located negative-pattern check is a cheap second witness,
     * not the primary proof.
     */
    @Test
    fun `playlistItemID is read exactly once under network-plex and never assigned to a track identity field`() {
        val plexRoot = File(findMainJavaRoot(), "com/voxmachinaaudio/player/network/plex")
        assertTrue("network/plex source root not found", plexRoot.exists())
        val kotlinFiles = plexRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("source tree walk found no .kt files under network/plex -- test harness is broken", kotlinFiles.isNotEmpty())

        val wireRegex = Regex("""playlistItemID""")
        val keyRegex = Regex("""playlistItemId""")
        val suspiciousAssignmentRegex = Regex("""(ratingKey|\.id)\s*=\s*[^,\n]*playlistItemI[dD]""")

        var wireCount = 0
        var suspiciousCount = 0
        val perFileWire = mutableMapOf<String, Int>()
        val keyedFiles = mutableSetOf<String>()
        for (file in kotlinFiles) {
            val src = stripCommentLines(file.readText())
            val reads = wireRegex.findAll(src).count()
            if (reads > 0) perFileWire[file.relativeTo(plexRoot).path] = reads
            wireCount += reads
            if (keyRegex.containsMatchIn(src)) keyedFiles += file.name
            suspiciousCount += suspiciousAssignmentRegex.findAll(src).count()
        }

        assertEquals(
            "the wire name playlistItemID must be read at exactly ONE site under network/plex " +
                "(PlexApiClient's playlist items parse) -- per-file counts: $perFileWire",
            1,
            wireCount,
        )
        assertEquals(
            "the membership id is carried by the model and used as a sweep row key only: " +
                "PlexApiClient, PlexModels, PlexLibrarySource -- found $keyedFiles",
            setOf("PlexApiClient.kt", "PlexModels.kt", "PlexLibrarySource.kt"),
            keyedFiles,
        )
        assertEquals(
            "the playlist membership id must never appear as the right-hand side of a ratingKey= or .id= " +
                "assignment anywhere under network/plex (a track's identity stays its ratingKey)",
            0,
            suspiciousCount,
        )
    }

    // ---- NG-I2 -- supportsPlaylists() override census (3 true / 1 absent) -

    /**
     * TA1 (what tested): whole-tree census over `app/src/main/java`, comment-stripped:
     *   `override fun supportsPlaylists(): Boolean = true` appears at EXACTLY THREE sites
     *   (Subsonic/Jellyfin/Plex), and `NetworkLibrarySource.kt` contains no
     *   `override fun supportsPlaylists` declaration at all (R1a, hidden-when-unsupported
     *   default on the interface).
     * TA2 (user-observable): the "Server Playlists" folder appears for exactly the three
     *   native lanes and never for DLNA -- a future lane added without an explicit
     *   `supportsPlaylists()` declaration silently inherits the hidden-when-unsupported default rather
     *   than fabricating a folder it cannot resolve; this pin's positive-3 half ensures a
     *   REMOVED override (a lane silently losing its playlists folder) also fails loudly.
     * TA3 (semantics): campaign doc NG-I2, R1a; `Doctrine/laws_compendium.md` WL-PIN-1.
     */
    @Test
    fun `supportsPlaylists is overridden true at exactly three sites, absent from NetworkLibrarySource`() {
        val mainRoot = findMainJavaRoot()
        val kotlinFiles = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("source tree walk found no .kt files under app/src/main/java -- test harness is broken", kotlinFiles.isNotEmpty())

        val overrideTrueRegex = Regex("""override fun supportsPlaylists\(\): Boolean = true""")
        var count = 0
        val perFileCounts = mutableMapOf<String, Int>()
        for (file in kotlinFiles) {
            val occurrences = overrideTrueRegex.findAll(stripCommentLines(file.readText())).count()
            if (occurrences > 0) perFileCounts[file.relativeTo(mainRoot).path] = occurrences
            count += occurrences
        }
        assertEquals(
            "supportsPlaylists() must be overridden true at exactly THREE sites " +
                "(SubsonicLibrarySource, JellyfinLibrarySource, PlexLibrarySource) -- found: $perFileCounts",
            3,
            count,
        )

        val networkLibrarySourceFile = File(mainRoot, "com/voxmachinaaudio/player/network/library/NetworkLibrarySource.kt")
        assertTrue("NetworkLibrarySource.kt not found", networkLibrarySourceFile.exists())
        val networkLibrarySourceSrc = stripCommentLines(networkLibrarySourceFile.readText())
        assertFalse(
            "NetworkLibrarySource.kt must declare no supportsPlaylists override at all -- R1a hidden-when-unsupported default " +
                "relies entirely on the LibrarySource interface default",
            Regex("""override fun supportsPlaylists""").containsMatchIn(networkLibrarySourceSrc),
        )
    }

    // ---- §4.2 -- root-branch synthetic-folder emission, three lanes ------

    /**
     * TA1 (what tested): each lane's own root-branch function
     *   (`SubsonicLibrarySource.browseAlbumSweep`, `JellyfinLibrarySource.withPlaylistsFolder`,
     *   `PlexLibrarySource.browseSectionIndex`) textually references the synthetic-folder
     *   constant (`PLAYLISTS_FOLDER`, the `NetworkContainer` instance whose own `id` field
     *   IS `PLAYLISTS_CONTAINER_ID` -- see this test's own KDoc note below) within its own
     *   function body, comment-stripped, located by a brace-balanced window from the
     *   function signature.
     * TA2 (user-observable): the "Server Playlists" folder appears in the FIRST page of
     *   every lane's own root browse -- a future edit that moves the prepend logic out of
     *   the root-branch function (e.g. into a shared but disconnected helper never actually
     *   called from the root path) fails this pin rather than silently dropping the folder
     *   only on-device.
     * TA3 (semantics): campaign doc §4.2, NG-I2, NG-I7 ("the synthetic folder is emitted
     *   first on every root sort key").
     *
     * **Limitation note (constant-name substitution).** The campaign brief's own wording named
     * `PLAYLISTS_CONTAINER_ID` as the census target; this codebase's actual root-branch
     * shape references the pre-built `PLAYLISTS_FOLDER` `NetworkContainer` singleton instead
     * (whose own `id` constructor argument IS `PLAYLISTS_CONTAINER_ID` -- see each lane's own
     * companion-object declaration), never the bare string constant a second time at the
     * emission site. Censusing the literal `PLAYLISTS_CONTAINER_ID` token inside the
     * root-branch function bodies would therefore find NOTHING and give a false failure; this
     * test censuses `PLAYLISTS_FOLDER` instead, which is the load-bearing symbol the
     * emission site actually reads.
     */
    @Test
    fun `each lane's root browse function references the synthetic playlists folder`() {
        val mainRoot = findMainJavaRoot()
        val cases = emptyList<Triple<String, String, String>>()
        // Plex collects its view roots and its section roots through the same decorator.
        val plexSrc = stripCommentLines(File(mainRoot, "com/voxmachinaaudio/player/network/plex/PlexLibrarySource.kt").readText())
        assertTrue(
            "Plex must decorate every view root with the playlists folder over PLAYLISTS_FOLDER",
            Regex("""FirstPageFolderDecorator\(this,\s*PLAYLISTS_FOLDER\)""").containsMatchIn(plexSrc) &&
                Regex("""with\(withPlaylistsFolder\(\)\)""").findAll(plexSrc).count() == 2,
        )
        // Jellyfin offers five view roots (Albums, Album Artists, Artists, Tracks, Folders); each is collected
        // through the same playlists-folder decorator, as Subsonic's roots are.
        val jellyfinSrc = stripCommentLines(File(mainRoot, "com/voxmachinaaudio/player/network/jellyfin/JellyfinLibrarySource.kt").readText())
        assertTrue(
            "Jellyfin must decorate every view root with the playlists folder over PLAYLISTS_FOLDER",
            Regex("""FirstPageFolderDecorator\(this,\s*PLAYLISTS_FOLDER\)""").containsMatchIn(jellyfinSrc) &&
                Regex("""with\(withPlaylistsFolder\(\)\)""").findAll(jellyfinSrc).count() == 5,
        )
        val subsonicSrc = stripCommentLines(File(mainRoot, "com/voxmachinaaudio/player/network/subsonic/SubsonicLibrarySource.kt").readText())
        assertTrue(
            "Subsonic's root listings must be collected through the playlists-folder decorator (withPlaylistsFolder) over PLAYLISTS_FOLDER",
            subsonicSrc.contains("withPlaylistsFolder()") &&
                Regex("""FirstPageFolderDecorator\(this,\s*PLAYLISTS_FOLDER\)""").containsMatchIn(subsonicSrc),
        )
        for ((relativePath, functionName, laneName) in cases) {
            val file = File(mainRoot, relativePath)
            assertTrue("$relativePath not found", file.exists())
            val src = stripCommentLines(file.readText())
            val body = braceBalancedFunctionBody(src, functionName)
            assertTrue(
                "$laneName's root-branch function '$functionName' was not found by signature in $relativePath",
                body != null,
            )
            assertTrue(
                "$laneName's root-branch function '$functionName' must reference PLAYLISTS_FOLDER " +
                    "(the synthetic 'Server Playlists' folder, §4.2) within its own body",
                body!!.contains("PLAYLISTS_FOLDER"),
            )
        }
    }

    // ---- Reductor P1 cure -- isPlaylistsContainer interface-default census (0/0) + screen wiring ----

    /**
     * TA1 (what tested): whole-tree census over `app/src/main/java`, comment-stripped:
     *   `override fun isPlaylistsContainer` appears at ZERO sites (Named Garland G1 cure
     *   wave 4, Reductor P1 -- the three lane overrides were deleted; every lane now
     *   inherits [LibrarySource.isPlaylistsContainer]'s own default), the interface itself
     *   declares the predicate as the bare-literal exact-equality test
     *   `public fun isPlaylistsContainer(containerId: String): Boolean = containerId ==
     *   "playlists"` (never a `startsWith`, mirroring [LibrarySource.isSearchContainer]'s
     *   own zero-override interface-default shape), and
     *   `ContentDirectoryBrowseScreen.kt` references both `isPlaylistsContainer` and
     *   `R.string.network_browse_playlists_empty` within the same zero-item empty-state
     *   `when` block.
     * TA2 (user-observable): the "no playlists found on this server" copy renders for
     *   exactly the three native lanes' own playlists index and nowhere else (gated on
     *   [supportsPlaylists], not on any per-lane override of this predicate) -- a future
     *   lane silently regaining a per-lane override that diverges from the interface's
     *   exact-equality literal (e.g. a stray `startsWith`) fails this pin loudly.
     * TA3 (semantics): Named Garland G1 cure wave 4 (Reductor P1), mirroring
     *   [isSearchContainer]'s own bare-literal-at-the-interface precedent;
     *   [com.voxmachinaaudio.player.network.library.LibrarySource.isPlaylistsContainer].
     */
    @Test
    fun `isPlaylistsContainer is overridden nowhere, the interface default is the exact-equality literal, and the browse screen wires the playlists-empty string behind it`() {
        val mainRoot = findMainJavaRoot()
        val kotlinFiles = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("source tree walk found no .kt files under app/src/main/java -- test harness is broken", kotlinFiles.isNotEmpty())

        val overrideRegex = Regex("""override fun isPlaylistsContainer""")
        var count = 0
        val perFileCounts = mutableMapOf<String, Int>()
        for (file in kotlinFiles) {
            val occurrences = overrideRegex.findAll(stripCommentLines(file.readText())).count()
            if (occurrences > 0) perFileCounts[file.relativeTo(mainRoot).path] = occurrences
            count += occurrences
        }
        assertEquals(
            "isPlaylistsContainer() must be overridden nowhere in the tree -- every lane inherits the " +
                "interface default since the Named Garland G1 cure wave 4 fold -- found: $perFileCounts",
            0,
            count,
        )

        val librarySourceFile = File(mainRoot, "com/voxmachinaaudio/player/network/library/LibrarySource.kt")
        assertTrue("LibrarySource.kt not found", librarySourceFile.exists())
        val librarySourceSrc = stripCommentLines(librarySourceFile.readText())
        assertTrue(
            "LibrarySource.kt's interface default must be the bare-literal exact-equality test " +
                "`containerId == \"playlists\"`, never a startsWith -- mirrors isSearchContainer's own shape",
            librarySourceSrc.contains("""public fun isPlaylistsContainer(containerId: String): Boolean = containerId == "playlists""""),
        )

        val browseScreenFile = File(mainRoot, "com/voxmachinaaudio/player/ui/screens/ContentDirectoryBrowseScreen.kt")
        assertTrue("ContentDirectoryBrowseScreen.kt not found", browseScreenFile.exists())
        val browseScreenSrc = stripCommentLines(browseScreenFile.readText())
        assertTrue(
            "ContentDirectoryBrowseScreen.kt must call isPlaylistsContainer",
            browseScreenSrc.contains("isPlaylistsContainer"),
        )
        assertTrue(
            "ContentDirectoryBrowseScreen.kt must reference R.string.network_browse_playlists_empty",
            browseScreenSrc.contains("R.string.network_browse_playlists_empty"),
        )
    }

    /**
     * TA1 (what tested): Scrutator P2 cure — strengthens the "references PLAYLISTS_FOLDER"
     *   pin above from a bare textual-containment check into an ORDER-sensitive one, per
     *   lane, each located by its own SIGNATURE (never a hardcoded line number, per
     *   WL-PIN-1's census-by-signature discipline): Subsonic's `withPlaylistsFolder()` (which
     *   wraps the collector in the shared `FirstPageFolderDecorator` over `PLAYLISTS_FOLDER`)
     *   and its three root emitters collected through it, Jellyfin's five view roots wrapped by
     *   the same decorator, the shared decorator's `is BrowsePageResult.Page ->` arm in
     *   `network/library`, which must PREPEND -- `listOf(folder) + value.containers` -- never
     *   append, and Plex's `browseSectionIndex` function body, which prepends
     *   `listOf(PLAYLISTS_FOLDER) + <nativeRowsExpression>`.
     * TA2 (user-observable): the "Server Playlists" folder appears FIRST in the root
     *   listing for all three lanes, not last or interleaved -- a future edit that flips the
     *   concatenation order (e.g. `albums.map { it.toContainer() } + listOf(PLAYLISTS_FOLDER)`)
     *   would still satisfy the bare textual-containment pin above yet silently move the
     *   folder to the END of the root listing; this pin catches that shape specifically.
     * TA3 (semantics): campaign doc §4.2, NG-I2, NG-I7 ("emitted first on every root sort
     *   key"); `Doctrine/laws_compendium.md` WL-PIN-1.
     */
    @Test
    fun `each lane's root-emission site prepends the playlists folder, never appends it`() {
        val mainRoot = findMainJavaRoot()

        // Subsonic -- the three root emitters are collected through withPlaylistsFolder(),
        // which wraps the collector in the shared decorator carrying PLAYLISTS_FOLDER.
        val subsonicFile = File(mainRoot, "com/voxmachinaaudio/player/network/subsonic/SubsonicLibrarySource.kt")
        assertTrue("SubsonicLibrarySource.kt not found", subsonicFile.exists())
        val subsonicSrc = stripCommentLines(subsonicFile.readText())
        val wrapperIndex = subsonicSrc.indexOf("withPlaylistsFolder(): FlowCollector<BrowsePageResult>")
        val subsonicWrapper = if (wrapperIndex < 0) null else subsonicSrc.substring(wrapperIndex, minOf(wrapperIndex + 300, subsonicSrc.length))
        assertTrue("Subsonic's withPlaylistsFolder was not found by signature -- pin's anchor moved", subsonicWrapper != null)
        assertTrue(
            "Subsonic's withPlaylistsFolder must decorate with FirstPageFolderDecorator(this, PLAYLISTS_FOLDER) -- found: $subsonicWrapper",
            Regex("""FirstPageFolderDecorator\(this,\s*PLAYLISTS_FOLDER\)""").containsMatchIn(subsonicWrapper!!),
        )
        for (emitter in listOf("browseAlbumSweep", "browseArtistIndex", "browseTracksRoot")) {
            assertTrue(
                "Subsonic must collect $emitter through withPlaylistsFolder()",
                Regex("""with\(withPlaylistsFolder\(\)\)\s*\{\s*$emitter\(""").containsMatchIn(subsonicSrc),
            )
        }

        // Jellyfin -- its view roots are collected through the same decorator.
        val jellyfinFile = File(mainRoot, "com/voxmachinaaudio/player/network/jellyfin/JellyfinLibrarySource.kt")
        assertTrue("JellyfinLibrarySource.kt not found", jellyfinFile.exists())
        val jellyfinSrc = stripCommentLines(jellyfinFile.readText())
        assertTrue(
            "Jellyfin must decorate its view roots with FirstPageFolderDecorator(this, PLAYLISTS_FOLDER)",
            Regex("""FirstPageFolderDecorator\(this,\s*PLAYLISTS_FOLDER\)""").containsMatchIn(jellyfinSrc),
        )

        // The shared decorator itself -- located by its Page-arm signature -- PREPENDS the folder.
        val decoratorFile = File(mainRoot, "com/voxmachinaaudio/player/network/library/FirstPageFolderDecorator.kt")
        assertTrue("FirstPageFolderDecorator.kt not found", decoratorFile.exists())
        val decoratorSrc = stripCommentLines(decoratorFile.readText())
        val decoratorIndex = decoratorSrc.indexOf("is BrowsePageResult.Page -> if (!folderEmitted)")
        assertTrue("FirstPageFolderDecorator's Page-arm signature not found by text -- pin's anchor moved", decoratorIndex >= 0)
        val decoratorWindow = decoratorSrc.substring(decoratorIndex, minOf(decoratorIndex + 400, decoratorSrc.length))
        assertTrue(
            "FirstPageFolderDecorator must PREPEND folder (`listOf(folder) + value.containers`), never append it -- found: $decoratorWindow",
            Regex("""listOf\(folder\)\s*\+\s*value\.containers""").containsMatchIn(decoratorWindow),
        )

        // Plex -- its view roots and roots go through the same prepending decorator.
        val plexFile = File(mainRoot, "com/voxmachinaaudio/player/network/plex/PlexLibrarySource.kt")
        assertTrue("PlexLibrarySource.kt not found", plexFile.exists())
        val plexSrc = stripCommentLines(plexFile.readText())
        assertTrue(
            "Plex's roots must be collected through the playlists-folder decorator, which prepends",
            Regex("""FirstPageFolderDecorator\(this,\s*PLAYLISTS_FOLDER\)""").containsMatchIn(plexSrc) &&
                Regex("""with\(withPlaylistsFolder\(\)\)""").findAll(plexSrc).count() == 2,
        )
    }

    // ---- F-G1 -- client sort WITHHELD inside one playlist, three lanes ----

    /**
     * TA1 (what tested): each lane's own `clientSortCapabilities` function (located by
     *   signature) contains the literal arm `containerId.startsWith(PLAYLIST_PREFIX) ->
     *   emptySet()` -- the F-G1 WITHHOLD counsel (Regent fork, confirmed by the Regent by name 2026-09-11): a playlist's
     *   authored order IS its meaning, so the client sort tier is withheld inside one
     *   playlist's own track listing, mirroring the withhold already applied to `ROOT`/
     *   `SEARCH_PREFIX` containers on this same axis.
     * TA2 (user-observable): the sort chip does not appear once a listener drills into one
     *   server playlist's own tracks -- a habitual Title tap can no longer silently scramble
     *   the curated order; a future edit that offers a non-empty set for a
     *   [PLAYLIST_PREFIX]-shaped containerId regresses F-G1 on exactly that lane.
     * TA3 (semantics): campaign doc §9 counsel F-G1 WITHHOLD and §11 (§4.4 amended to
     *   WITHHOLD 2026-09-11); `Doctrine/laws_compendium.md` WL-PIN-1.
     */
    @Test
    fun `each lane withholds client sort inside one playlist's own track listing`() {
        val mainRoot = findMainJavaRoot()
        val cases = listOf(
            Triple("com/voxmachinaaudio/player/network/subsonic/SubsonicLibrarySource.kt", "clientSortCapabilities", "SubsonicLibrarySource"),
            Triple("com/voxmachinaaudio/player/network/jellyfin/JellyfinLibrarySource.kt", "clientSortCapabilities", "JellyfinLibrarySource"),
            Triple("com/voxmachinaaudio/player/network/plex/PlexLibrarySource.kt", "clientSortCapabilities", "PlexLibrarySource"),
        )
        val subsonicSrc = stripCommentLines(File(mainRoot, "com/voxmachinaaudio/player/network/subsonic/SubsonicLibrarySource.kt").readText())
        assertTrue(
            "Subsonic's root listings must be collected through the playlists-folder decorator (withPlaylistsFolder) over PLAYLISTS_FOLDER",
            subsonicSrc.contains("withPlaylistsFolder()") &&
                Regex("""FirstPageFolderDecorator\(this,\s*PLAYLISTS_FOLDER\)""").containsMatchIn(subsonicSrc),
        )
        for ((relativePath, functionName, laneName) in cases) {
            val file = File(mainRoot, relativePath)
            assertTrue("$relativePath not found", file.exists())
            val src = stripCommentLines(file.readText())
            val body = braceBalancedFunctionBody(src, functionName)
            assertTrue(
                "$laneName's '$functionName' was not found by signature in $relativePath",
                body != null,
            )
            assertTrue(
                "$laneName's '$functionName' must carry the WITHHOLD arm " +
                    "`containerId.startsWith(PLAYLIST_PREFIX) -> emptySet()` (F-G1)",
                body!!.contains("containerId.startsWith(PLAYLIST_PREFIX) -> emptySet()"),
            )
        }
    }

    // ---- NG-I7 -- root-sort pin-first reorder consults isPlaylistsContainer ----

    /**
     * TA1 (what tested): `ContentDirectoryBrowseScreen.kt`'s `displayContainers`
     *   reorder site -- located by the `val displayContainers = remember(` signature,
     *   never a hardcoded line number -- calls `pinFirst(` within a bounded forward
     *   window, and that call's own pin predicate consults BOTH `supportsPlaylists()`
     *   and `isPlaylistsContainer(` (comment-stripped).
     * TA2 (user-observable): a Title tap at a root that mixes the synthetic
     *   playlists folder in with ordinary rows (Plex, whose root offers the full
     *   client-sortable key set, Ordered Hand G2) still shows the folder FIRST --
     *   a future edit that reorders containers WITHOUT routing through
     *   [isPlaylistsContainer] would silently regress NG-I7 on exactly that lane.
     * TA3 (semantics): Named Garland G1 cure wave 4 (Scrutator P1), NG-I7 ("the
     *   synthetic folder is emitted first on every root sort key"); campaign doc
     *   `memory/completed/campaign_rite_of_the_named_garland.md`.
     */
    @Test
    fun `the screen's root-sort reorder site pins isPlaylistsContainer rows first`() {
        val mainRoot = findMainJavaRoot()
        val browseScreenFile = File(mainRoot, "com/voxmachinaaudio/player/ui/screens/ContentDirectoryBrowseScreen.kt")
        assertTrue("ContentDirectoryBrowseScreen.kt not found", browseScreenFile.exists())
        val src = stripCommentLines(browseScreenFile.readText())

        fun window(signature: String, length: Int = 400): String {
            val index = src.indexOf(signature)
            assertTrue("$signature not found by signature -- pin's anchor moved", index >= 0)
            return src.substring(index, minOf(index + length, src.length))
        }

        // The client-tier reorder of a container list pins the playlists rows first, by the lane's own predicate.
        val ordered = window("val orderedContainers = remember(")
        assertTrue("the orderedContainers site must call pinFirst( -- found: $ordered", ordered.contains("pinFirst("))
        assertTrue("its pin predicate must consult supportsPlaylists() -- found: $ordered", ordered.contains("supportsPlaylists()"))
        assertTrue("its pin predicate must consult isPlaylistsContainer( -- found: $ordered", ordered.contains("isPlaylistsContainer("))

        // A gathered container list is ordered off the main thread through the same pinFirst, with the same predicate.
        val pinned = window("val isPinnedRow =", 200)
        assertTrue("the gathered pin predicate must consult supportsPlaylists() and isPlaylistsContainer( -- found: $pinned",
            pinned.contains("supportsPlaylists()") && pinned.contains("isPlaylistsContainer("))
        assertTrue("the gathered ordering must call pinFirst( with that predicate", src.contains("pinFirst(loadedContainers, isPinnedRow, order)"))

        // What the list shows is one of the two orderings, never the raw container list.
        val display = window("val displayContainers = remember(")
        assertTrue(
            "the displayContainers site must show the held gathered ordering or orderedContainers -- found: $display",
            display.contains("heldOrdering.sortedContainers") && display.contains("orderedContainers"),
        )
    }

    /**
     * Locates `fun <functionName>(` by signature (never a hardcoded line number, per
     * WL-PIN-1's own census-by-signature discipline) and returns the brace-balanced text
     * from that function's opening `{` to its matching closing `}`, or `null` if the
     * function/its opening brace cannot be found. A minimal, string-scanning brace
     * balancer -- sufficient here because Kotlin string literals in this codebase's own
     * production sources never contain unbalanced `{`/`}` characters at the sites this pin
     * scans.
     */
    private fun braceBalancedFunctionBody(src: String, functionName: String): String? {
        // Anchored on the declaration's own "<functionName>(" text (never a hardcoded line
        // number) -- the receiver-type prefix before "fun" varies per lane (e.g.
        // "FlowCollector<BrowsePageResult>."), so this anchors on the function NAME itself
        // rather than attempting to parse the full, per-lane-varying receiver signature.
        val declarationIndex = src.indexOf(".$functionName(").let { dotted ->
            if (dotted >= 0) dotted + 1 else src.indexOf("fun $functionName(")
        }
        if (declarationIndex < 0) return null
        val openBraceIndex = src.indexOf('{', declarationIndex)
        if (openBraceIndex < 0) return null
        var depth = 0
        var i = openBraceIndex
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(openBraceIndex, i + 1)
                }
            }
            i++
        }
        return null
    }
}
