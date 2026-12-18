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

package com.voxmachinaaudio.player.network.subsonic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Compelled Raw (single-gate rite,
 * `memory/proposed/campaign_rite_of_the_compelled_raw.md`), WL-PIN-1
 * (`Doctrine/laws_compendium.md` §pins). Mirrors
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStreamRangeWitnessSourceGrepTest]'s
 * own idiom, but for the OPPOSITE claim: [dossierRangeWitnessSink] is wired
 * at exactly ONE production call site (a Gate C carry deliberately narrowed
 * scope there), while [witnessSubsonicDownloadCapability] is a genuine
 * MULTI-DOOR mechanism — every live playback-open door that can reach a
 * Subsonic `download.view` URL needs the SAME witness, because the wound
 * this rite closes (§1: "the track is unplayable") manifests at WHICHEVER
 * door a given codec/format takes (the FFmpeg float path via
 * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver],
 * the AVIO-integer-bypass path, or either DSD-over-HTTP path — prewarm or
 * cold-start).
 *
 * **Whole-tree census over `app/src/main/java` (cure wave finding W-1, Juris
 * P1 — WL-PIN-1's own "with a whole-tree census" clause taken literally, the
 * SAME technique
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStreamAdvertisedMimeThreadingSourceGrepTest]/
 * [com.voxmachinaaudio.player.network.stream.ServerDeclaredTranscodeThreadingSourceGrepTest]
 * mirror VERBATIM).** An earlier draft of this pin scoped its census to the
 * `engine/` subtree only, reasoning that a whole-tree regex census "cannot
 * distinguish a call site from a doc reference or a declaration without a
 * much heavier parser" — that claim was REFUTED: the two known prose
 * references ([NetworkInputStream]'s own KDoc and
 * [com.voxmachinaaudio.player.network.stream.NetworkOpenGuard]'s KDoc,
 * both mentioning the literal text `NetworkInputStream.open(` in a KDoc body
 * line) are neutralized the same way the sibling pins neutralize their own
 * prose cross-references: [stripCommentLines] blanks every line whose
 * trimmed text begins with `*` or `//` before the regex ever runs, so a KDoc
 * paragraph cannot inflate the count. This file's OWN declaration site —
 * `internal fun witnessSubsonicDownloadCapability(` in
 * [SubsonicDownloadWitnessSink.kt] — is NOT a comment, so comment-stripping
 * alone does not neutralize it; [witnessCallRegex] instead excludes it with a
 * fixed-width negative lookbehind for the literal `fun ` immediately
 * preceding the identifier (every real call site is preceded by `.`, `(`, or
 * whitespace-at-line-start, never by `fun `), the same declaration/call-site
 * distinction [openCallRegex] gets for free from
 * [NetworkInputStream.open]'s own `fun open(` signature never being written
 * as the qualified `NetworkInputStream.open(` this regex requires. Verified
 * against live source 2026-09-02: exactly 7 real call sites of each,
 * whole-tree, matching the engine-scoped census this cure widens.
 *
 * **Re-trued 2026-09-05 — Rite of the Sightless Decoder Gate 2 added THREE
 * lawful `NetworkInputStream.open` reopen call sites (one float-lane in
 * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver],
 * two integer-lane in
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]
 * and [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]),
 * widening the whole-tree play-door census to 10. All three reopens
 * immediately carry their own `witnessSubsonicDownloadCapability(...)` call
 * — verified against live source — so the 1-to-1 census below still
 * balances, at 10:10.**
 *
 * **WL-PIN-1 REDESIGN (Rite of the Unfaltering First §8.4 UF-A4 / §8.9
 * finding 2, Juris P1 — `memory/proposed/campaign_rite_of_the_unfaltering_first.md`).**
 * That rite's eager `probeDownloadCapability` helper
 * ([SubsonicLibrarySource.kt]) adds an 11th whole-tree
 * `NetworkInputStream.open(` call site that is NOT a playback door — it
 * fires once per server on the user's own first browse, never at a render
 * site, and its persistence path is a small direct-DAO `recordWitness` write,
 * not [witnessSubsonicDownloadCapability]. Widening the 1:1 census below to
 * 11:11 would be dishonest (the probe's `open()` genuinely has no
 * `witnessSubsonicDownloadCapability` sibling call — see
 * [SubsonicLibrarySource.probeDownloadCapability]'s own KDoc). The cure,
 * mandated by the campaign doc: (1) EXCLUDE
 * [SubsonicLibrarySource.kt]'s `open(` call from the play-door census — this
 * pin's own KDoc scopes "doors" to playback-open, and that file is a
 * browse-time [com.voxmachinaaudio.player.network.library.LibrarySource],
 * never a playback door (see that class's own "Byte-honesty" KDoc); (2) a
 * NEW dedicated pin, `the eager download-capability probe is wired at
 * exactly one production site`, censusing the probe construct itself —
 * `probeDownloadCapability(` called at exactly one whole-tree site, and its
 * home file carrying exactly one `NetworkInputStream.open(` (the probe's
 * own) and exactly one `recordWitness(` (the probe's own synchronous
 * both-verdicts persist).
 */
class SubsonicDownloadWitnessSourceGrepTest {

    private val openCallRegex = Regex("""NetworkInputStream\.open\(""")
    private val recordWitnessCallRegex = Regex("""recordWitness\(""")

    /**
     * Excludes this mechanism's own `internal fun witnessSubsonicDownloadCapability(`
     * declaration (in `SubsonicDownloadWitnessSink.kt`) via a fixed-width
     * negative lookbehind for `fun ` — every real call site is invoked either
     * qualified (`....subsonic.witnessSubsonicDownloadCapability(`) or bare at
     * statement position (`witnessSubsonicDownloadCapability(context, ...)`),
     * neither of which is preceded by the literal text `fun `.
     */
    private val witnessCallRegex = Regex("""(?<!fun )witnessSubsonicDownloadCapability\(""")

    /**
     * Excludes [SubsonicLibrarySource.probeDownloadCapability]'s own
     * declaration (`private suspend fun probeDownloadCapability(`) the same
     * way [witnessCallRegex] excludes its sibling's — a fixed-width negative
     * lookbehind for `fun `.
     */
    private val probeCallRegex = Regex("""(?<!fun )probeDownloadCapability\(""")

    /** Relative path of the eager probe's home file, whole-tree-anchored —
     *  see the class KDoc "WL-PIN-1 REDESIGN" for why this file is EXCLUDED
     *  from the play-door census below and censused separately instead. */
    private val eagerProbeFileName = "SubsonicLibrarySource.kt"
    private val eagerProbeFileRelativePath = "com/voxmachinaaudio/player/network/subsonic/SubsonicLibrarySource.kt"

    /**
     * Blanks out lines whose trimmed text begins with `*` or `//` (KDoc body
     * lines and line comments) — the SAME technique
     * [com.voxmachinaaudio.player.network.stream.NetworkInputStreamAdvertisedMimeThreadingSourceGrepTest.stripCommentLines]
     * uses, so a prose cross-reference inside a KDoc block cannot be mistaken
     * for a production call site by the whole-tree census.
     */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }

    /**
     * The 3 files carrying this gate's production call sites (10 as of the
     * 2026-09-05 re-truing, up from 7 at this rite's original seal — Rite of
     * the Sightless Decoder Gate 2 widened the count, not the file set) —
     * named here so a REMOVED door (rather than an added one) also fails
     * loudly, and so a reviewer can see the enumerated set at a glance
     * rather than trusting only the aggregate count below.
     */
    private val expectedWiredFiles = listOf(
        "engine/workflow/AndroidPlaybackSourceResolver.kt",
        "engine/queue/QueueEventBridge.kt",
        "engine/session/SessionCreationDispatcher.kt",
    )

    /**
     * TA1 (what tested): Recursively scans every `.kt` file under
     *   `app/src/main/java` (comment-only lines blanked first via
     *   [stripCommentLines]), EXCLUDING [eagerProbeFileName] (Unfaltering
     *   First WL-PIN-1 REDESIGN — see class KDoc; that file's one `open(`
     *   call is a browse-time probe, never a playback door, and is censused
     *   separately by the dedicated eager-probe test below), counts
     *   `NetworkInputStream.open(` occurrences and
     *   `witnessSubsonicDownloadCapability(` occurrences (declaration-excluded)
     *   repo-wide; asserts the totals are equal and equal to 10.
     * TA2 (user-observable): a future change ANYWHERE in the app that adds a new
     *   network-stream-open call site (a new codec path, a new prewarm variant, a
     *   file outside `engine/` entirely) without also wiring this rite's witness
     *   call leaves users on THAT specific door permanently stuck on a
     *   downloads-disabled server, even though every other door self-heals — this
     *   pin turns that silent gap into an immediate build-time failure, whole-tree,
     *   not just within the subtree where doors happened to live at seal time.
     * TA3 (semantics): `Doctrine/laws_compendium.md` WL-PIN-1 (I-NO-SEAL-WITHOUT-PIN),
     *   taken literally per cure wave finding W-1 (Juris P1) — "a whole-tree
     *   census" means `app/src/main/java`, not a subtree chosen because production
     *   doors happen to live there today; scoped to PLAYBACK doors per the
     *   Unfaltering First redesign (class KDoc).
     */
    @Test
    fun `every NetworkInputStream open play-door call site repo-wide threads a witnessSubsonicDownloadCapability call -- 1-to-1 whole-tree census`() {
        val mainRoot = findMainJavaRoot()
        val kotlinFiles = mainRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filterNot { it.name == eagerProbeFileName }
            .toList()
        assertTrue("source tree walk found no .kt files under app/src/main/java -- test harness is broken", kotlinFiles.isNotEmpty())

        var openCount = 0
        var witnessCount = 0
        val perFileOpenCounts = mutableMapOf<String, Int>()
        val perFileWitnessCounts = mutableMapOf<String, Int>()
        for (file in kotlinFiles) {
            val src = stripCommentLines(file.readText())
            val opens = openCallRegex.findAll(src).count()
            val witnesses = witnessCallRegex.findAll(src).count()
            if (opens > 0) perFileOpenCounts[file.relativeTo(mainRoot).path] = opens
            if (witnesses > 0) perFileWitnessCounts[file.relativeTo(mainRoot).path] = witnesses
            openCount += opens
            witnessCount += witnesses
        }

        assertEquals(
            "every NetworkInputStream.open(...) call site must be immediately followed by a " +
                "witnessSubsonicDownloadCapability(...) call at the SAME call site (this rite's " +
                "WL-PIN-1 multi-door wiring) -- open-call sites: $perFileOpenCounts, " +
                "witness-call sites: $perFileWitnessCounts",
            openCount,
            witnessCount,
        )
        assertEquals(
            "this rite wired exactly 10 production NetworkInputStream.open(...) call sites repo-wide " +
                "at seal time -- if this count changed, update this test's own KDoc enumeration rather " +
                "than leaving it stale: $perFileOpenCounts",
            10,
            openCount,
        )
    }

    /**
     * TA1 (what tested): For each of the 3 named files, asserts it exists and contains at
     *   least one `witnessSubsonicDownloadCapability(` occurrence.
     * TA2 (user-observable): names the specific files a reviewer can check by eye —
     *   complements the aggregate census above (which catches drift but does not name
     *   WHICH file lost its wiring at a glance).
     * TA3 (semantics): `Doctrine/laws_compendium.md` WL-PIN-1, same citation as the
     *   aggregate census test above.
     */
    @Test
    fun `the three engine files this rite touched each carry at least one witness call`() {
        val mainRoot = findMainJavaRoot()
        val missing = mutableListOf<String>()
        for (relativePath in expectedWiredFiles) {
            val file = File(mainRoot, "com/voxmachinaaudio/player/$relativePath")
            if (!file.exists() || !witnessCallRegex.containsMatchIn(file.readText())) {
                missing.add(relativePath)
            }
        }
        assertTrue("expected files missing a witnessSubsonicDownloadCapability call: $missing", missing.isEmpty())
    }

    /**
     * TA1 (what tested): NEW dedicated pin — Rite of the Unfaltering First
     *   §8.4 UF-A4 / §8.9 finding 2 (WL-PIN-1 REDESIGN, class KDoc).
     *   Whole-tree census (comment-stripped): `probeDownloadCapability(`
     *   (declaration-excluded) must appear at EXACTLY ONE production call
     *   site (re-trued 2026-09-10 — see this method's own KDoc re-truing
     *   note below); [eagerProbeFileName] must exist and carry EXACTLY ONE
     *   `NetworkInputStream.open(` (the probe's own — never a playback door,
     *   this file has none) and EXACTLY ONE `recordWitness(` (the probe's
     *   own synchronous both-verdicts persist, §8.2/§8.9 convergent-P0 cure —
     *   NOT the sealed [witnessSubsonicDownloadCapability] sink).
     * TA2 (user-observable): a future change that adds a second raw call to
     *   the eager probe outside its own shared caller (double-firing risk),
     *   or that adds a second raw `open(`/`recordWitness(` in this
     *   browse-time file (bypassing the dedicated helper's
     *   best-effort/close-after-probe/supersede-cancel discipline), fails
     *   the build immediately, the same "silent gap becomes build-time
     *   failure" guarantee WL-PIN-1 gives the playback-door census above.
     * TA3 (semantics): `Doctrine/laws_compendium.md` WL-PIN-1
     *   (I-NO-SEAL-WITHOUT-PIN) — the eager-probe mechanism is new
     *   construction as of this rite and gets its own pin rather than
     *   silently riding the play-door census's count.
     *
     * **Re-trued 2026-09-06 — Rite of the Mirrored Hand Gate 5 added a
     * second lawful production CALLER of the eager probe, `browseSearch`,
     * bringing search-sourced tracks to Compelled-Raw fidelity parity with
     * album-sourced tracks; probe caller census widened 1→2, both callers in
     * `SubsonicLibrarySource.kt`.**
     *
     * **Re-trued 2026-09-10 — Rite of the Named Garland, G1 cure wave 4
     * (Reductor P1, Senioris fold-now) FOLDED the three verbatim
     * `probeDownloadCapability(...)` call sites this pin previously censused
     * (one each in `browseAlbumTracks`/`browseSearch`/`browsePlaylistTracks`)
     * into a SINGLE shared `resolveDownloadsDisabled` helper — the literal
     * `probeDownloadCapability(` text now appears at EXACTLY ONE production
     * site (inside that helper), narrowing this test's census from 3→1. The
     * three-caller shape did not disappear; it moved one level up
     * ([com.voxmachinaaudio.player.network.library.ServerPlaylistsSourceGrepTest]'s
     * own `Subsonic dossier fork lives in one helper, consulted at exactly
     * three sites...` pin now censuses `resolveDownloadsDisabled(` called at
     * exactly THREE sites instead — that pin is the correct home for the
     * "three call sites" claim post-fold, not this one).**
     */
    @Test
    fun `the eager download-capability probe is wired at exactly one production site, the shared dossier helper`() {
        val mainRoot = findMainJavaRoot()
        val kotlinFiles = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("source tree walk found no .kt files under app/src/main/java -- test harness is broken", kotlinFiles.isNotEmpty())

        var probeCallCount = 0
        val perFileProbeCounts = mutableMapOf<String, Int>()
        for (file in kotlinFiles) {
            val calls = probeCallRegex.findAll(stripCommentLines(file.readText())).count()
            if (calls > 0) perFileProbeCounts[file.relativeTo(mainRoot).path] = calls
            probeCallCount += calls
        }
        assertEquals(
            "probeDownloadCapability(...) must be called at exactly ONE production site -- inside " +
                "SubsonicLibrarySource.resolveDownloadsDisabled (Named Garland G1 cure wave 4, Reductor " +
                "P1 fold of the prior three verbatim call sites) -- call sites: $perFileProbeCounts",
            1,
            probeCallCount,
        )

        val probeHomeFile = File(mainRoot, eagerProbeFileRelativePath)
        assertTrue("$eagerProbeFileRelativePath not found -- eager-probe pin's home file moved", probeHomeFile.exists())
        val homeSrc = stripCommentLines(probeHomeFile.readText())
        val homeOpenCount = openCallRegex.findAll(homeSrc).count()
        val homeRecordWitnessCount = recordWitnessCallRegex.findAll(homeSrc).count()
        assertEquals(
            "$eagerProbeFileRelativePath must carry exactly one NetworkInputStream.open(...) call " +
                "-- the eager probe's own open, and the only open this browse-time LibrarySource makes " +
                "(never a playback door)",
            1,
            homeOpenCount,
        )
        assertEquals(
            "$eagerProbeFileRelativePath must carry exactly one recordWitness(...) call -- the eager " +
                "download probe's own synchronous both-verdicts persist (NOT the sealed " +
                "witnessSubsonicDownloadCapability sink, which this file never calls); every view check's " +
                "verdict persist is the shared runner's, in ViewCheckRunner.kt",
            1,
            homeRecordWitnessCount,
        )
        val downloadRecord = Regex("""recordWitness\([^)]*?ENDPOINT_CLASS_DOWNLOAD""", RegexOption.DOT_MATCHES_ALL).findAll(homeSrc).count()
        assertEquals("exactly one recordWitness( names the download row", 1, downloadRecord)
        val runnerFile = File(probeHomeFile.parentFile.parentFile, "library/ViewCheckRunner.kt")
        assertTrue("ViewCheckRunner.kt not found", runnerFile.exists())
        val runnerSrc = stripCommentLines(runnerFile.readText())
        assertEquals(
            "exactly one recordWitness( in the shared runner, taking its row from the helper's endpointClass",
            1,
            Regex("""recordWitness\([^)]*?endpointClass = endpointClass""", RegexOption.DOT_MATCHES_ALL).findAll(runnerSrc).count(),
        )
        assertEquals(
            "the shared helper is asked for the paged-search row exactly once",
            1,
            Regex("""readOrProbe\(\s*endpointClass = ENDPOINT_CLASS_SEARCH3_PAGED""").findAll(homeSrc).count(),
        )
        assertEquals(
            "the shared runner asks the helper for each view check's row through one generic call, exactly once",
            1,
            Regex("""readOrProbe\(\s*endpointClass = check\.endpointClass""").findAll(runnerSrc).count(),
        )
        for (row in listOf("ENDPOINT_CLASS_ARTIST_ROLES", "ENDPOINT_CLASS_REAL_FOLDERS")) {
            assertEquals(
                "the view-check table names the $row row exactly once",
                1,
                Regex("""endpointClass = $row,""").findAll(homeSrc).count(),
            )
        }
    }

    /**
     * TA1 (what tested): in the comment-stripped `SubsonicLibrarySource.kt`, the one paged sweep
     *   (`sweepSearch3`) resolves the downloads capability through a memo held across pages
     *   (`downloadsDisabled ?: resolveDownloadsDisabled(`), so it is asked once per sweep and
     *   never per page, and stamps witnesses on each page's songs (`stampWitnesses(songs)`); the
     *   Tracks root (`browseTracksRoot`) runs its songs through that sweep and maps none itself.
     * TA2 (user-observable): a 100,000-song Tracks sweep costs one download probe, not two
     *   hundred, and every gathered song is witnessed exactly as a searched song is.
     * TA3 (semantics): a second song-yielding loop added beside the sweep would have to carry
     *   both calls; this pin fails when the memo or the per-page stamp leaves the sweep.
     */
    @Test
    fun `the paged sweep resolves downloads once per sweep and stamps witnesses per page, and the tracks root only delegates`() {
        val file = File(findMainJavaRoot(), eagerProbeFileRelativePath)
        assertTrue("$eagerProbeFileRelativePath not found", file.exists())
        val src = stripCommentLines(file.readText())

        val sweep = functionBody(src, "sweepSearch3")
        assertTrue("sweepSearch3 not found by signature -- pin's anchor moved", sweep != null)
        assertEquals(
            "sweepSearch3 must hold the downloads verdict in a memo consulted before every resolve (once for songs, once for a performer's kept songs)",
            2,
            Regex("""downloadsDisabled\s*\?:\s*resolveDownloadsDisabled\(""").findAll(sweep!!).count(),
        )
        assertEquals("sweepSearch3 must stamp each page's songs", 1, Regex("""stampWitnesses\(songs\)""").findAll(sweep).count())
        assertEquals("sweepSearch3 must stamp a performer page's kept songs", 1, Regex("""stampWitnesses\(kept\)""").findAll(sweep).count())

        val root = functionBody(src, "browseTracksRoot")
        assertTrue("browseTracksRoot not found by signature -- pin's anchor moved", root != null)
        assertTrue("browseTracksRoot must run its songs through sweepSearch3", root!!.contains("sweepSearch3("))
        assertTrue("browseTracksRoot must not map tracks itself", !root.contains("toNetworkTrack("))
        assertTrue("browseTracksRoot must not probe downloads itself", !root.contains("resolveDownloadsDisabled("))
    }

    private fun functionBody(src: String, functionName: String): String? {
        val declaration = src.indexOf("fun FlowCollector<BrowsePageResult>.$functionName(")
            .takeIf { it >= 0 } ?: src.indexOf("fun $functionName(")
        if (declaration < 0) return null
        val open = src.indexOf('{', src.indexOf(')', declaration).let { close ->
            // skip the parameter list's own parentheses by scanning to the matching close
            var depth = 0
            var i = src.indexOf('(', declaration)
            var end = close
            while (i < src.length) {
                if (src[i] == '(') depth++
                if (src[i] == ')') { depth--; if (depth == 0) { end = i; break } }
                i++
            }
            end
        })
        if (open < 0) return null
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return src.substring(open, i + 1) }
            }
            i++
        }
        return null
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
}
