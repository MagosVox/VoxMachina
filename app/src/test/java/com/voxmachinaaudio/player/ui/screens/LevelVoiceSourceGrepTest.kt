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

package com.voxmachinaaudio.player.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin -- Rite of the Level Voice (cure wave 1)
 * (`memory/proposed/campaign_rite_of_the_level_voice.md`), WL-PIN-1
 * (`Doctrine/laws_compendium.md` §pins). Regent ruling of record: 2026-09-10
 * *"Voice should always be level"* narrowed by role (navigation stays plain;
 * explanatory prose, dialog bodies, and bare facts are elevated), RATIFIED
 * 2026-09-11 ("Those are fine. We're clear to go").
 *
 * Mirrors [com.voxmachinaaudio.player.network.library.ServerPlaylistsSourceGrepTest]'s
 * own [stripCommentLines]/[findMainJavaRoot] idiom.
 *
 * **Why a source-grep pin and not a Compose UI test.** Eight of the rite's eleven
 * sites (all but the three already covered by
 * `LibraryFilterEmptyStateComposeTest` / `ManageDuplicatesEmptyStateTest`) have
 * no existing render harness, and standing up JVM Compose render for each is
 * infeasible per the house record on JVM Compose UI test limits (see
 * `memory/reference_compose_ui_test_true_state.md`). This test instead proves
 * the STRUCTURAL fact -- the ratified literal is present at its named site, the
 * retired literal is absent from the whole file -- which is the load-bearing
 * guarantee a copy-wording rite needs. **Any future re-voicing of one of these
 * eleven lines must true this test in the same commit** (change the pin's
 * expected literal alongside the source line), or the pin fails loudly.
 *
 * **Gate 2 (campaign doc §11, the local census, RATIFIED 2026-09-11).** Five
 * further sites (rows 1-5; six source lines, the EqScreen import literal
 * lives at two) are pinned below in the same idiom -- brace-balanced body
 * where the site is a whole function, bounded forward window from a unique
 * signature otherwise. The same true-in-the-same-commit obligation applies.
 *
 * **Gate 3 (campaign doc §12, the EQ error siblings, RATIFIED by the Regent
 * 2026-09-11).** Seven further sites (rows 1-7; six in `EqScreen.kt`, one in
 * `EqDialogs.kt`) are pinned below in the same idiom -- bounded forward window
 * from a unique signature. Four of the seven (rows 3, 4, 6, 7) retire a raw
 * `${e.message}` from the user line; each such pin also asserts the window
 * carries an `android.util.Log.w(` call, so the detail moves to the log rather
 * than vanishing. Gate 3 close (Law XXVII clause 3, §12.1 C1/C2/C3): rows 6
 * and 7 additionally pin a `CancellationException` rethrow guard that sits
 * BEFORE the `Log.w` in each catch (a cancelled coroutine is not a failure and
 * must not paint the failure line), and row 4 pins the failure toast's
 * `Toast.LENGTH_LONG` duration alongside its next-step hint. The same
 * true-in-the-same-commit obligation applies.
 */
class LevelVoiceSourceGrepTest {

    /** Blanks out lines whose trimmed text begins with `*` or `//` -- mirrors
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

    private fun findStringsXml(): File {
        val mainJava = findMainJavaRoot()
        // app/src/main/java -> app/src/main/res/values/strings.xml
        val appMain = mainJava.parentFile ?: throw IllegalStateException("app/src/main not found from $mainJava")
        val file = File(appMain, "res/values/strings.xml")
        if (!file.exists()) throw IllegalStateException("strings.xml not found at $file")
        return file
    }

    /** Forward window of [length] characters starting at [anchorIndex], clamped to the
     *  string's own bounds -- the same bounded-window idiom `ServerPlaylistsSourceGrepTest`
     *  uses for its non-brace-balanced `when`-arm pins. */
    private fun window(src: String, anchorIndex: Int, length: Int = 600): String =
        src.substring(anchorIndex, minOf(anchorIndex + length, src.length))

    /** Locates `fun <functionName>(` by signature (never a hardcoded line number, per
     *  WL-PIN-1's own census-by-signature discipline) and returns the brace-balanced text
     *  from that function's opening `{` to its matching closing `}`, or `null` if the
     *  function/its opening brace cannot be found. Copied verbatim from
     *  [com.voxmachinaaudio.player.network.library.ServerPlaylistsSourceGrepTest.braceBalancedFunctionBody]
     *  (Scrutator P2 cure wave, that helper is `private` and cannot be shared across files). */
    private fun braceBalancedFunctionBody(src: String, functionName: String): String? {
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

    // ---- Sites 1-3 -- LibraryScreen.kt (Archives-voiced empty states) ----

    /**
     * TA1 (what tested): `AlbumListContent`, located by its own `private fun
     *   AlbumListContent(` signature, carries the ratified literal
     *   "The Archives hold no albums." within a bounded forward window of its own
     *   signature; the retired "No albums found." is absent from the whole file.
     * TA2 (user-observable): a listener with a scanned, album-empty library reads
     *   the elevated line, never the retired plain one.
     * TA3 (semantics): campaign doc §3 row 1; registry.V1 (role-split register).
     */
    @Test
    fun `LibraryScreen Albums empty state carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/LibraryScreen.kt")
        assertTrue("LibraryScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "private fun AlbumListContent("
        val anchorIndex = src.indexOf(anchor)
        assertTrue("AlbumListContent signature not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "AlbumListContent's empty-state Text must carry \"The Archives hold no albums.\"",
            window(src, anchorIndex, 1200).contains("The Archives hold no albums."),
        )
        assertFalse(
            "the retired literal \"No albums found.\" must not appear anywhere in LibraryScreen.kt",
            src.contains("No albums found."),
        )
    }

    /**
     * TA1 (what tested): `ArtistListContent`, located by its own `private fun
     *   ArtistListContent(` signature, carries the ratified literal
     *   "The Archives hold no artists." within a bounded forward window of its own
     *   signature; the retired "No artists found." is absent from the whole file.
     * TA2 (user-observable): a listener with a scanned, artist-empty library reads
     *   the elevated line, never the retired plain one.
     * TA3 (semantics): campaign doc §3 row 2; registry.V1.
     */
    @Test
    fun `LibraryScreen Artists empty state carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/LibraryScreen.kt")
        assertTrue("LibraryScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "private fun ArtistListContent("
        val anchorIndex = src.indexOf(anchor)
        assertTrue("ArtistListContent signature not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "ArtistListContent's empty-state Text must carry \"The Archives hold no artists.\"",
            window(src, anchorIndex, 1200).contains("The Archives hold no artists."),
        )
        assertFalse(
            "the retired literal \"No artists found.\" must not appear anywhere in LibraryScreen.kt",
            src.contains("No artists found."),
        )
    }

    /**
     * TA1 (what tested): `FilterEmptyState`, located by its own `private fun
     *   FilterEmptyState(` signature, carries the ratified literal "Nothing in the
     *   Archives answers these filters." within a bounded forward window of its own
     *   signature; the retired "No tracks match these filters" is absent from the
     *   whole file.
     * TA2 (user-observable): a listener whose active filter narrows Tracks to zero
     *   rows reads the elevated line, never the retired plain one.
     * TA3 (semantics): campaign doc §3 row 3; registry.V1, V2 (legibility guard --
     *   the fact ["Nothing ... answers"] lands in the first clause).
     */
    @Test
    fun `LibraryScreen FilterEmptyState carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/LibraryScreen.kt")
        assertTrue("LibraryScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "private fun FilterEmptyState("
        val anchorIndex = src.indexOf(anchor)
        assertTrue("FilterEmptyState signature not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "FilterEmptyState's Text must carry \"Nothing in the Archives answers these filters.\"",
            window(src, anchorIndex, 1200).contains("Nothing in the Archives answers these filters."),
        )
        assertFalse(
            "the retired literal \"No tracks match these filters\" must not appear anywhere in LibraryScreen.kt",
            src.contains("No tracks match these filters"),
        )
    }

    // ---- Sites 4-6 -- strings.xml (network browse empty states) ----

    /**
     * TA1 (what tested): `res/values/strings.xml` declares `network_browse_empty`,
     *   `network_browse_search_empty`, and `network_browse_playlists_empty` with
     *   their current values -- the search and playlists values are RATIFIED
     *   (Level Voice G1, sealed `c2b98eb7c`); the folder-empty value is the F-LV1
     *   rendering CONFIRMED by the Regent by name 2026-09-11. None of the three retired values appears
     *   anywhere in the file.
     * TA2 (user-observable): a listener browsing an empty network folder, an
     *   empty search, or a server with no playlists reads the elevated line.
     * TA3 (semantics): campaign doc §3 rows 4-6; registry.V1.
     * TA note: `ServerPlaylistsSourceGrepTest` already pins these three resource
     *   NAMEs (untouched by this rite); this pin covers the VALUEs only.
     */
    @Test
    fun `strings xml network-browse empty-state resources carry their ratified or confirmed values`() {
        val file = findStringsXml()
        val src = file.readText()

        val expectations = mapOf(
            "network_browse_empty" to "This folder holds no audio.",
            "network_browse_search_empty" to "Nothing answers this search.",
            "network_browse_playlists_empty" to "This server holds no playlists.",
        )
        // F-LV1's folder-empty rendering was confirmed by the Regent by name
        // 2026-09-11; the search and playlists values are Level Voice G1 ratified.
        val confirmedNames = setOf("network_browse_empty")
        for ((name, value) in expectations) {
            val descriptor = if (name in confirmedNames) "confirmed" else "ratified"
            assertTrue(
                "strings.xml's <string name=\"$name\"> must carry the $descriptor value \"$value\"",
                src.contains("<string name=\"$name\">$value</string>"),
            )
        }

        val retiredValues = listOf(
            "No audio files found in this location.",
            "No matches found for this search.",
            "No playlists found on this server.",
            // F-LV1 (confirmed by the Regent by name 2026-09-11): the rite's own first
            // rendering is itself retired in favor of the surface's own noun.
            "This place holds no audio.",
        )
        for (retired in retiredValues) {
            assertFalse(
                "the retired value \"$retired\" must not appear anywhere in strings.xml",
                src.contains(retired),
            )
        }
    }

    // ---- Sites 7-8 -- ManageDuplicatesScreen.kt ----

    /**
     * TA1 (what tested): the post-scan zero-groups branch, located by the
     *   `} else if (groups.isEmpty())` signature, carries the ratified literal
     *   "No duplicates have been found." within a bounded forward window; the
     *   retired "No duplicate groups detected." is absent from the whole file.
     * TA2 (user-observable): a listener who scans a library with no duplicate
     *   groups reads the elevated line.
     * TA3 (semantics): campaign doc §3 row 7; registry.V1.
     */
    @Test
    fun `ManageDuplicatesScreen post-scan zero-groups state carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ManageDuplicatesScreen.kt")
        assertTrue("ManageDuplicatesScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "} else if (groups.isEmpty())"
        val anchorIndex = src.indexOf(anchor)
        assertTrue("groups.isEmpty() branch not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "the post-scan zero-groups Text must carry \"No duplicates have been found.\"",
            window(src, anchorIndex).contains("No duplicates have been found."),
        )
        assertFalse(
            "the retired literal \"No duplicate groups detected.\" must not appear anywhere in ManageDuplicatesScreen.kt",
            src.contains("No duplicate groups detected."),
        )
    }

    /**
     * TA1 (what tested): the filtered-search zero-groups branch, located by the
     *   `if (filteredSortedGroups.isEmpty())` signature, carries the ratified
     *   literal "Nothing answers this search." within a bounded forward window;
     *   the retired "No groups match your search." is absent from the whole file.
     * TA2 (user-observable): a listener whose duplicate-groups search narrows to
     *   zero rows reads the elevated line.
     * TA3 (semantics): campaign doc §3 row 8; registry.V1.
     */
    @Test
    fun `ManageDuplicatesScreen filtered zero-groups state carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ManageDuplicatesScreen.kt")
        assertTrue("ManageDuplicatesScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "if (filteredSortedGroups.isEmpty())"
        val anchorIndex = src.indexOf(anchor)
        assertTrue("filteredSortedGroups.isEmpty() branch not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "the filtered zero-groups Text must carry \"Nothing answers this search.\"",
            window(src, anchorIndex).contains("Nothing answers this search."),
        )
        assertFalse(
            "the retired literal \"No groups match your search.\" must not appear anywhere in ManageDuplicatesScreen.kt",
            src.contains("No groups match your search."),
        )
    }

    // ---- Sites 9-11 -- ServersSectionSettings.kt ----

    /**
     * TA1 (what tested): the no-servers-enrolled branch, located by the
     *   `if (servers.isEmpty())` signature, carries the ratified literal
     *   "No server has been enrolled. Add one below to browse and play a Subsonic,
     *   Jellyfin or Plex library." within a bounded forward window; the retired
     *   "No servers enrolled." is absent from the whole file.
     * TA2 (user-observable): a listener with no enrolled server reads the
     *   elevated line.
     * TA3 (semantics): campaign doc §3 row 9; registry.V1.
     */
    @Test
    fun `ServersSectionSettings no-servers-enrolled state carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt")
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "if (servers.isEmpty())"
        val anchorIndex = src.indexOf(anchor)
        assertTrue("servers.isEmpty() branch not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "the no-servers-enrolled Text must carry the ratified line",
            window(src, anchorIndex).contains(
                "No server has been enrolled. Add one below to browse and play a Subsonic, Jellyfin or Plex library.",
            ),
        )
        assertFalse(
            "the retired literal \"No servers enrolled.\" must not appear anywhere in ServersSectionSettings.kt",
            src.contains("No servers enrolled."),
        )
    }

    /**
     * TA1 (what tested): the shared pointer-free discovery-empty arm (brace-
     *   balanced idiom, anchored on `private fun PlexDiscoveryArea(`), located
     *   by its own `else -> Text(` signature within that body -- carries the
     *   ratified literal "Nothing on your network has answered. Enter the
     *   server's address directly." within a bounded forward window; both
     *   retired forms -- "No servers found on your network yet" and "Your
     *   network has yet to answer" -- are absent from the whole file (C1,
     *   Juris P1: a completed one-shot GDM discovery window with zero results
     *   means the network DID answer, with nothing -- "has yet to answer" is
     *   false). Retrued by the Rite of the Cleared Dockets, G1 pass 6, Fixup 6
     *   Q1/Q2c: the former `mode == PlexCredentialMode.TOKEN_PASTE` arm this
     *   pin used to anchor on was MERGED into this one shared `else` arm (the
     *   literal is now written exactly once for both the token-paste vessel
     *   and every pre-approval PIN substate -- see the AwaitingApproval-arm
     *   pin below for the substate enumeration this split from).
     * TA2 (user-observable): a listener pasting a Plex token, or waiting on an
     *   as-yet-unapproved PIN, on an unanswered network reads the corrected,
     *   non-false line.
     * TA3 (semantics): campaign doc §3 row 10; Juris P1 (Charter §I.1 truth);
     *   Rite of the Cleared Dockets, G1 pass 6, Fixup 6 Q1.
     */
    @Test
    fun `ServersSectionSettings Plex pointer-free discovery-empty arm carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt")
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val body = braceBalancedFunctionBody(src, "PlexDiscoveryArea")
        assertTrue("PlexDiscoveryArea signature not found by signature -- pin's anchor moved", body != null)
        val anchor = "else -> Text("
        val anchorIndex = body!!.indexOf(anchor)
        assertTrue("else when-arm not found within PlexDiscoveryArea -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "the pointer-free arm's Text must carry the ratified line",
            window(body, anchorIndex).contains(
                "Nothing on your network has answered. Enter the server's address directly.",
            ),
        )
        assertFalse(
            "the retired literal \"No servers found on your network yet\" must not appear anywhere in ServersSectionSettings.kt",
            src.contains("No servers found on your network yet"),
        )
        assertFalse(
            "the retired literal \"Your network has yet to answer\" must not appear anywhere in ServersSectionSettings.kt " +
                "(C1, Juris P1 -- false after a completed zero-result discovery window)",
            src.contains("Your network has yet to answer"),
        )
    }

    /**
     * TA1 (what tested): the PIN-pending discovery-empty arm (brace-balanced
     *   idiom, anchored on `private fun PlexDiscoveryArea(`), located by its
     *   own `pinState is PlexPinUiState.AwaitingApproval -> Column {`
     *   signature within that body (Rite of the Cleared Dockets II, Gate B,
     *   call 6/A1 retrue -- the arm gained a "Search again" `TextButton`
     *   beneath the `Text`, so the bare `-> Text(` anchor became `-> Column {`)
     *   -- carries the ratified concatenated pair "Nothing
     *   on your network has answered. Approve the code below to check your
     *   Plex " + "account, or enter the server's address directly." within a
     *   bounded forward window (Cleared Dockets, G1 pass 4, M2 — the fifth
     *   sibling harmonized into the "the server's address" family; "below"
     *   not "above" per G1 pass 5, Fixup 5 N1 — the pointer was false, this
     *   area composes BEFORE the PIN code it refers to); the retired
     *   "No servers found yet." is absent from the whole file. Retrued by the
     *   Rite of the Cleared Dockets, G1 pass 6, Fixup 6 Q1: the arm this pin
     *   anchors on used to be the catch-all `else` (rendering this same line,
     *   falsely, in five of six `PlexPinUiState` substates -- `Idle`,
     *   `Initiating`, `InitiateFailed`, `ApprovalExpired`, `PollInterrupted`);
     *   it now fires ONLY when `pinState is PlexPinUiState.AwaitingApproval`,
     *   the one substate where a code is actually on screen for the operator
     *   to approve.
     * TA2 (user-observable): a listener waiting on Plex PIN approval on an
     *   unanswered network reads the corrected, non-false line -- parity with
     *   the pointer-free arm (row 10) -- and ONLY while a code is actually
     *   displayed.
     * TA3 (semantics): campaign doc §3 row 11 (sibling of row 10, parity); Juris
     *   P1 (Charter §I.1 truth); Rite of the Cleared Dockets, G1 pass 6,
     *   Fixup 6 Q1 (the AwaitingApproval-only gate).
     */
    @Test
    fun `ServersSectionSettings PIN-pending discovery-empty arm carries the ratified pair`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt")
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val body = braceBalancedFunctionBody(src, "PlexDiscoveryArea")
        assertTrue("PlexDiscoveryArea signature not found by signature -- pin's anchor moved", body != null)
        val anchor = "pinState is PlexPinUiState.AwaitingApproval -> Column {"
        val anchorIndex = body!!.indexOf(anchor)
        assertTrue("AwaitingApproval when-arm not found within PlexDiscoveryArea -- pin's anchor moved", anchorIndex >= 0)
        val armWindow = window(body, anchorIndex, 600)
        assertTrue(
            "the PIN-pending arm's Text must carry the ratified first half",
            armWindow.contains("Nothing on your network has answered. Approve the code below to check your Plex "),
        )
        assertTrue(
            "the PIN-pending arm's Text must carry the ratified second half",
            armWindow.contains("account, or enter the server's address directly."),
        )
        assertFalse(
            "the retired literal \"No servers found yet.\" must not appear anywhere in ServersSectionSettings.kt",
            src.contains("No servers found yet."),
        )
    }

    // ---- Sites 12-14 -- F-LV2 wave 2 (confirmed by the Regent by name 2026-09-11) ----

    /**
     * TA1 (what tested): Scrutator P2 cure (hardened from a bare bounded-window
     *   pin to the brace-balanced function-body idiom, anchored on
     *   `private fun PlexDiscoveryArea(`) -- the Plex `searching` arm
     *   (Rite of the Cleared Dockets, G1, Fixup 3, K5 -- renamed from
     *   `probing`, the racing boolean of that name struck entirely), located
     *   within `PlexDiscoveryArea`'s own brace-balanced body, carries the C2
     *   re-voiced literal "Searching your network for Plex Media Servers…"
     *   (an active-probe verb -- GDM sends, then collects replies); both the
     *   F-LV2 retired "Listening for Plex Media Servers on your network…" and
     *   the earlier "Checking your network for Plex Media Servers…" are absent
     *   from the whole file.
     * TA2 (user-observable): a listener with a Plex discovery probe in flight reads
     *   the elevated, verb-true line.
     * TA3 (semantics): cure wave C2 (verb truth, active-probe parity with
     *   Jellyfin's own `searching` arm); campaign doc §9 F-LV2; registry.V1.
     */
    @Test
    fun `ServersSectionSettings Plex probing arm carries the confirmed line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt")
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val body = braceBalancedFunctionBody(src, "PlexDiscoveryArea")
        assertTrue("PlexDiscoveryArea signature not found by signature -- pin's anchor moved", body != null)
        // Rite of the Cleared Dockets, G1, Fixup 3, K5 -- the racing `probing`
        // boolean parameter was struck; the area's own `when` arm is now
        // keyed on `searching` (derived `!ran` at the call site), so the
        // anchor this pin greps for is retrued to match.
        val armAnchor = "searching -> Text("
        val armIndex = body!!.indexOf(armAnchor)
        assertTrue("searching when-arm not found within PlexDiscoveryArea -- pin's anchor moved", armIndex >= 0)
        assertTrue(
            "the probing arm's Text must carry the confirmed line \"Searching your network for Plex Media Servers…\"",
            window(body, armIndex).contains("Searching your network for Plex Media Servers…"),
        )
        assertFalse(
            "the retired literal \"Listening for Plex\" must not appear anywhere in ServersSectionSettings.kt",
            src.contains("Listening for Plex"),
        )
    }

    /**
     * TA1 (what tested): Scrutator P2 cure (hardened to the brace-balanced
     *   function-body idiom, anchored on `private fun PlexDiscoveryArea(`) --
     *   the `pinState is PlexPinUiState.Approved` arm (retrued to
     *   `-> Column {` by the Rite of the Cleared Dockets II, Gate B, call
     *   6/A1 -- the arm gained a "Search again" `TextButton` beneath the
     *   `Text`), located within `PlexDiscoveryArea`'s own brace-balanced
     *   body, carries the C3 re-voiced
     *   literal "Your Plex account offers no server this app can reach. Enter
     *   the " + "server's address directly." (true both when the account listed
     *   only relay-routed servers the app excludes by policy, and when it
     *   listed none -- "names no server within reach" falsely implied the
     *   account had literally named nothing); the retired "names no server
     *   within reach" is absent from the whole file.
     * TA2 (user-observable): a listener whose Plex account offers no reachable
     *   server reads the corrected, non-false line.
     * TA3 (semantics): cure wave C3 (Charter §I.1 truth); campaign doc §9 F-LV2;
     *   registry.V1.
     */
    @Test
    fun `ServersSectionSettings Plex Approved-zero arm carries the confirmed line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt")
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val body = braceBalancedFunctionBody(src, "PlexDiscoveryArea")
        assertTrue("PlexDiscoveryArea signature not found by signature -- pin's anchor moved", body != null)
        val anchor = "pinState is PlexPinUiState.Approved -> Column {"
        val anchorIndex = body!!.indexOf(anchor)
        assertTrue("Approved-zero when-arm not found within PlexDiscoveryArea -- pin's anchor moved", anchorIndex >= 0)
        val armWindow = window(body, anchorIndex)
        assertTrue(
            "the Approved-zero arm's Text must carry the confirmed first half",
            armWindow.contains("Your Plex account offers no server this app can reach. Enter the "),
        )
        assertTrue(
            "the Approved-zero arm's Text must carry the confirmed second half",
            armWindow.contains("server's address directly."),
        )
        assertFalse(
            "the retired literal \"names no server within reach\" must not appear anywhere in ServersSectionSettings.kt",
            src.contains("names no server within reach"),
        )
    }

    /**
     * TA1 (what tested): Scrutator P2 cure (new pin, C2 twin parity) -- the
     *   Jellyfin `searching` arm (Rite of the Cleared Dockets, G1, Fixup 3,
     *   K5 -- renamed from `probing`, same strike as the Plex twin above),
     *   located within `JellyfinDiscoveryArea`'s own brace-balanced body
     *   (anchored on `private fun JellyfinDiscoveryArea(`),
     *   carries the C2 re-voiced literal "Searching your network for Jellyfin
     *   servers…" (SSDP is likewise an active probe -- send, then collect
     *   replies -- so this arm now shares its verb with the Plex twin above);
     *   the retired "Checking your network for Jellyfin servers…" is absent
     *   from the whole file.
     * TA2 (user-observable): a listener with a Jellyfin discovery probe in
     *   flight reads the same active-probe verb the Plex lane uses.
     * TA3 (semantics): cure wave C2 (verb truth, twin parity between the Plex
     *   and Jellyfin discovery areas); registry.V1.
     */
    @Test
    fun `ServersSectionSettings Jellyfin probing arm carries the confirmed line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt")
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val body = braceBalancedFunctionBody(src, "JellyfinDiscoveryArea")
        assertTrue("JellyfinDiscoveryArea signature not found by signature -- pin's anchor moved", body != null)
        // Rite of the Cleared Dockets, G1, Fixup 3, K5 -- same retrue as the
        // Plex twin above: `probing` was struck in favour of `searching`.
        val armAnchor = "searching -> Text("
        val armIndex = body!!.indexOf(armAnchor)
        assertTrue("searching when-arm not found within JellyfinDiscoveryArea -- pin's anchor moved", armIndex >= 0)
        assertTrue(
            "the probing arm's Text must carry the confirmed line \"Searching your network for Jellyfin servers…\"",
            window(body, armIndex).contains("Searching your network for Jellyfin servers…"),
        )
        assertFalse(
            "the retired literal \"Checking your network for Jellyfin\" must not appear anywhere in ServersSectionSettings.kt",
            src.contains("Checking your network for Jellyfin"),
        )
    }

    /**
     * TA1 (what tested): `StreamingLibraryContent.kt`'s settled-empty body,
     *   located by the `text = "` occurrence anchored on the empty-state Column
     *   (`} else {` settled branch), carries the F-LV3 literal "Nothing
     *   on your network has answered." (confirmed by the Regent by name
     *   2026-09-11) within a bounded
     *   forward window; the retired "No network servers discovered." is absent
     *   from the whole file. The teaching subtext line below and the status
     *   strip's own "No servers found" readout (declared OUT, pinned separately
     *   below) stay byte-identical.
     * TA2 (user-observable): a listener whose settled network scan finds nothing
     *   reads the elevated line in the list body.
     * TA3 (semantics): campaign doc §9 F-LV3; registry.V1.
     */
    @Test
    fun `StreamingLibraryContent settled-empty body carries the confirmed line`() {
        val file = File(
            findMainJavaRoot(),
            "com/voxmachinaaudio/player/ui/screens/library/StreamingLibraryContent.kt",
        )
        assertTrue("StreamingLibraryContent.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        assertTrue(
            "StreamingLibraryContent.kt must carry \"Nothing on your network has answered.\"",
            src.contains("Nothing on your network has answered."),
        )
        assertFalse(
            "the retired literal \"No network servers discovered.\" must not appear anywhere in StreamingLibraryContent.kt",
            src.contains("No network servers discovered."),
        )
        // Status strip readout stays byte-identical -- declared OUT, pinned below.
        assertTrue(
            "the teaching subtext line below the settled-empty body must remain unchanged",
            src.contains("Tap Scan to search your local network for machines that share music, such as a home media server."),
        )
    }

    // ---- Negative sibling pin -- declared OUT, left plain ----

    /**
     * TA1 (what tested): `StreamingLibraryContent.kt`'s scan-status strip still
     *   contains the plain literal "No servers found" -- the campaign's own §3
     *   OUT table entry (status READOUT beside a Scan control, reads as
     *   navigation-adjacent, ruling owed from the Regent).
     * TA2 (user-observable): nothing changes here by this rite; a future
     *   Regent ruling that pulls this site INTO the voiced set must consciously
     *   true this pin (flip it from a presence check to an absence check) in the
     *   same commit as the source edit -- it must not drift un-noticed.
     * TA3 (semantics): campaign doc §3 OUT row; WL-PIN-1 (declared-absent sites
     *   pinned with citation).
     */
    @Test
    fun `StreamingLibraryContent scan-status strip is declared OUT and remains plain`() {
        val file = File(
            findMainJavaRoot(),
            "com/voxmachinaaudio/player/ui/screens/library/StreamingLibraryContent.kt",
        )
        assertTrue("StreamingLibraryContent.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        assertTrue(
            "StreamingLibraryContent.kt's scan-status strip must still carry the plain literal " +
                "\"No servers found\" -- this site is declared OUT of the Rite of the Level Voice " +
                "(campaign doc §3 OUT row), ruling owed from the Regent; a future re-voicing here " +
                "must true this pin in the same commit",
            src.contains("\"No servers found\""),
        )
    }

    // ---- Gate 2, §11 rows 1-5 -- the local census ----

    /**
     * TA1 (what tested): `ManageDuplicatesScreen.kt`'s pre-Scan branch, located by
     *   the `if (!anyMembershipsExist) {` signature, carries the ratified literal
     *   "The Archives have not yet been searched for duplicates. Tap Scan to begin."
     *   within a bounded forward window; the retired "Tap Scan to detect
     *   duplicates in your library." is absent from the whole file.
     * TA2 (user-observable): a listener on a fresh install, before any Scan, reads
     *   the elevated line -- the fact (the Archives are unsearched) lands in the
     *   first clause, the affordance (Tap Scan) follows.
     * TA3 (semantics): campaign doc §11 row 1; registry.V1.
     */
    @Test
    fun `ManageDuplicatesScreen pre-scan caption carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ManageDuplicatesScreen.kt")
        assertTrue("ManageDuplicatesScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "if (!anyMembershipsExist) {"
        val anchorIndex = src.indexOf(anchor)
        assertTrue("pre-Scan branch not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "the pre-Scan caption Text must carry the ratified line",
            window(src, anchorIndex).contains(
                "The Archives have not yet been searched for duplicates. Tap Scan to begin.",
            ),
        )
        assertFalse(
            "the retired literal \"Tap Scan to detect duplicates in your library.\" must not appear anywhere in ManageDuplicatesScreen.kt",
            src.contains("Tap Scan to detect duplicates in your library."),
        )
    }

    /**
     * TA1 (what tested): `EqScreen.kt`'s import launcher, located by the
     *   `val importLauncher = rememberLauncherForActivityResult(` signature,
     *   carries the ratified literal "This file yields no usable bands." at BOTH
     *   parser-null sites -- the `EqFileFormat.PARAMETRIC -> {` and
     *   `EqFileFormat.GRAPHIC -> {` arms, each located within a bounded forward
     *   window of the launcher signature; the retired "No valid bands found in
     *   file" is absent from the whole file.
     * TA2 (user-observable): a listener importing a parametric or graphic EQ
     *   file that parses to nothing reads the elevated line in either lane.
     * TA3 (semantics): campaign doc §11 row 2 (×2 sites); registry.V1.
     */
    @Test
    fun `EqScreen import no-bands error carries the ratified line at both sites`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/EqScreen.kt")
        assertTrue("EqScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val launcherAnchor = "val importLauncher = rememberLauncherForActivityResult("
        val launcherIndex = src.indexOf(launcherAnchor)
        assertTrue("importLauncher signature not found by text -- pin's anchor moved", launcherIndex >= 0)
        val launcherWindow = window(src, launcherIndex, 2400)

        val ratified = "This file yields no usable bands."
        for (arm in listOf("EqFileFormat.PARAMETRIC -> {", "EqFileFormat.GRAPHIC -> {")) {
            val armIndex = launcherWindow.indexOf(arm)
            assertTrue("$arm not found within the import launcher -- pin's anchor moved", armIndex >= 0)
            assertTrue(
                "the $arm arm's importError must carry \"$ratified\"",
                window(launcherWindow, armIndex, 300).contains("importError = \"$ratified\""),
            )
        }
        assertFalse(
            "the retired literal \"No valid bands found in file\" must not appear anywhere in EqScreen.kt",
            src.contains("No valid bands found in file"),
        )
    }

    /**
     * TA1 (what tested): `EqScreen.kt`'s export handler, located by the
     *   `onExportFile = {` signature, carries the ratified toast literal
     *   "There is no curve to export." within a bounded forward window; the
     *   retired "No EQ to export." is absent from the whole file.
     * TA2 (user-observable): a listener who taps Export with an empty band set
     *   reads the elevated toast.
     * TA3 (semantics): campaign doc §11 row 3; registry.V1.
     */
    @Test
    fun `EqScreen export toast carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/EqScreen.kt")
        assertTrue("EqScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "onExportFile = {"
        val anchorIndex = src.indexOf(anchor)
        assertTrue("onExportFile handler not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "the export toast must carry \"There is no curve to export.\"",
            window(src, anchorIndex).contains("There is no curve to export."),
        )
        assertFalse(
            "the retired literal \"No EQ to export.\" must not appear anywhere in EqScreen.kt",
            src.contains("No EQ to export."),
        )
    }

    /**
     * TA1 (what tested): `EqDialogs.kt`'s AutoEq profile-search zero-results arm,
     *   located by the `query.length >= 2 && results.isEmpty() ->` signature,
     *   carries the ratified literal "Nothing answers this search." within a
     *   bounded forward window; the retired "No profiles found." is absent from
     *   the whole file.
     * TA2 (user-observable): a listener whose headphone/IEM search returns no
     *   AutoEq profile reads the elevated line -- the same line the Archives'
     *   own search-empty states use (rows 5 and 8 of §3).
     * TA3 (semantics): campaign doc §11 row 4; registry.V1.
     */
    @Test
    fun `EqDialogs profile search empty state carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/eq/EqDialogs.kt")
        assertTrue("EqDialogs.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "query.length >= 2 && results.isEmpty() ->"
        val anchorIndex = src.indexOf(anchor)
        assertTrue("profile-search zero-results arm not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "the profile-search zero-results Text must carry \"Nothing answers this search.\"",
            window(src, anchorIndex).contains("Nothing answers this search."),
        )
        assertFalse(
            "the retired literal \"No profiles found.\" must not appear anywhere in EqDialogs.kt",
            src.contains("No profiles found."),
        )
    }

    /**
     * TA1 (what tested): `CleanupDuplicatesDialog`, located within its own brace-balanced body (anchored on
     *   `fun CleanupDuplicatesDialog(`), carries the ratified literal "This playlist holds no cross-song
     *   duplicates." within a bounded forward window of its `if (!hasWork) {` arm; the sentence "Same-song
     *   repeats (added twice intentionally) are kept." is absent from the whole file (it became false when
     *   cleanup began removing repeats); the retired "No cross-song duplicates detected in this playlist."
     *   and the scope-dropping "This playlist holds no duplicates." are absent too. String pin only; the
     *   gate behaviour is proved by the composer tests.
     * TA2 (user-observable): a listener who opens Clean Up Duplicates on a playlist with nothing to clean
     *   reads the elevated dialog body, which no longer tells them that repeats are kept.
     * TA3 (semantics): campaign doc B4 / Ruling F5 (empty state left as is, save the cut sentence);
     *   registry.V1.
     */
    @Test
    fun `CleanupDuplicatesDialog empty preview carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/components/CleanupDuplicatesDialog.kt")
        assertTrue("CleanupDuplicatesDialog.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val body = braceBalancedFunctionBody(src, "CleanupDuplicatesDialog")
        assertTrue("CleanupDuplicatesDialog signature not found by signature -- pin's anchor moved", body != null)
        val armAnchor = "if (!hasWork) {"
        val armIndex = body!!.indexOf(armAnchor)
        assertTrue("!hasWork arm not found within CleanupDuplicatesDialog -- pin's anchor moved", armIndex >= 0)
        assertTrue(
            "the empty-preview Text must carry \"This playlist holds no cross-song duplicates.\"",
            window(body, armIndex).contains("\"This playlist holds no cross-song duplicates.\""),
        )
        assertFalse(
            "the false sentence \"Same-song repeats (added twice intentionally) are kept.\" must not appear in CleanupDuplicatesDialog.kt",
            src.contains("Same-song repeats (added twice intentionally) are kept."),
        )
        assertFalse(
            "the retired literal \"No cross-song duplicates detected in this playlist.\" must not appear anywhere in CleanupDuplicatesDialog.kt",
            src.contains("No cross-song duplicates detected in this playlist."),
        )
        assertFalse(
            "the scope-dropping literal \"This playlist holds no duplicates.\" must not appear anywhere in CleanupDuplicatesDialog.kt",
            src.contains("This playlist holds no duplicates."),
        )
    }

    /**
     * TA1 (what tested): in `CleanupDuplicatesDialog.kt`'s body, (a) `hasWork` is defined as
     *   `!preview.isEmpty` (the pure type's single predicate, not a second hand-written one); (b) the Apply
     *   `TextButton` sits under `if (hasWork)`; (c) the count line reads `preview.removedEntryCount` (the
     *   composer's exact count, not a re-summation in the dialog); (d) the repeat rows render from
     *   `preview.repeats` with a "(first copy)" Keep line.
     * TA2 (user-observable): a playlist holding only a repeated track offers Apply, and the "would be
     *   removed" line states exactly the number of entries Apply removes.
     * TA3 (semantics): campaign doc B4 and Veritas R1/R2 (one predicate, truthful count) and library.L1
     *   (every removal named before Apply). Source pin only; behaviour proved by the composer tests.
     */
    @Test
    fun `CleanupDuplicatesDialog Apply gate and count line cover both lists`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/components/CleanupDuplicatesDialog.kt")
        assertTrue("CleanupDuplicatesDialog.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())
        val body = braceBalancedFunctionBody(src, "CleanupDuplicatesDialog")
        assertTrue("CleanupDuplicatesDialog signature not found by signature -- pin's anchor moved", body != null)
        val flat = body!!.replace(Regex("\\s+"), " ")

        assertTrue(
            "hasWork must be the pure type's predicate `!preview.isEmpty`",
            flat.contains("val hasWork = !preview.isEmpty"),
        )
        val applyAt = flat.indexOf("TextButton(onClick = onApply)")
        assertTrue("Apply button not found", applyAt >= 0)
        assertTrue(
            "the Apply button must be gated by `if (hasWork)`",
            flat.substring(maxOf(0, applyAt - 40), applyAt).contains("if (hasWork)"),
        )
        assertTrue(
            "the count line must read the composer's exact count",
            flat.contains("val totalRemoved = preview.removedEntryCount"),
        )
        assertTrue("repeat rows must be listed from preview.repeats", flat.contains("in preview.repeats"))
        assertTrue("repeat rows must carry a Keep line", flat.contains("(first copy)"))
    }

    /**
     * TA1 (what tested): in `MainActivity.kt`, the cleanup dialog's preview effect still begins with the
     *   pinned text `LaunchedEffect(playlist.id, pending) { if (!pending) preview =
     *   viewModel.computeCleanupPreview(playlist.id)` and is followed, inside the same effect, by the line
     *   `if (!pending && preview == null) showCleanupPreview = false` (a failed store read closes the dialog).
     * TA2 (user-observable): if reading the playlist fails when Clean Up Duplicates opens, the dialog closes
     *   and shows nothing; it never claims the playlist has no duplicates.
     * TA3 (semantics): Veritas R4 and Ruling F4 (nothing shown on failure), with the pinned call text of
     *   `RestoredGhostFlashWiringGrepTest` left intact. Source pin only.
     */
    @Test
    fun `cleanup preview effect keeps its pinned prefix and closes the dialog on a null preview`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/MainActivity.kt")
        assertTrue("MainActivity.kt not found -- pin's home file moved", file.exists())
        val flat = stripCommentLines(file.readText()).replace(Regex("\\s+"), " ")
        val anchor = "LaunchedEffect(playlist.id, pending) { if (!pending) preview = viewModel.computeCleanupPreview(playlist.id)"
        val at = flat.indexOf(anchor)
        assertTrue("the pinned preview-effect prefix is gone or altered", at >= 0)
        val tail = flat.substring(at + anchor.length, minOf(flat.length, at + anchor.length + 160))
        assertTrue(
            "the effect must close the dialog when the preview comes back null",
            tail.contains("if (!pending && preview == null) showCleanupPreview = false"),
        )
    }

    // ---- Gate 3, §12 rows 1-7 -- the EQ error siblings ----

    /**
     * TA1 (what tested): `EqScreen.kt`'s import launcher, located by the
     *   `val importLauncher = rememberLauncherForActivityResult(` signature,
     *   carries -- within a bounded forward window of that signature, inside the
     *   `EqFileFormat.GRAPHIC -> {` arm's unsupported-count branch -- the ratified
     *   concatenation "This file carries ${result.bands.size} bands. " + "The
     *   Engine accepts " + a `dropLast(1)`/`" or "` tail over `graphicCounts`
     *   (renders "5, 7, 10, 15 or 31" from the list at its declaration; never a
     *   hardcoded list); the retired "GraphicEQ file has" and "supported counts
     *   are" are absent from the whole file.
     * TA2 (user-observable): a listener importing a GraphicEQ file with a band
     *   count the Engine's count picker cannot seat reads the elevated line, with
     *   the accepted counts still enumerated from the live list.
     * TA3 (semantics): campaign doc §12 row 1; registry.V1/V2.
     */
    @Test
    fun `EqScreen graphic unsupported-count error carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/EqScreen.kt")
        assertTrue("EqScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val launcherAnchor = "val importLauncher = rememberLauncherForActivityResult("
        val launcherIndex = src.indexOf(launcherAnchor)
        assertTrue("importLauncher signature not found by text -- pin's anchor moved", launcherIndex >= 0)
        val launcherWindow = window(src, launcherIndex, 3200)

        val armIndex = launcherWindow.indexOf("EqFileFormat.GRAPHIC -> {")
        assertTrue("EqFileFormat.GRAPHIC arm not found within the import launcher -- pin's anchor moved", armIndex >= 0)
        val armWindow = window(launcherWindow, armIndex, 900)
        assertTrue(
            "the GRAPHIC arm's unsupported-count importError must carry \"This file carries \${result.bands.size} bands. \"",
            armWindow.contains("\"This file carries \${result.bands.size} bands. \""),
        )
        assertTrue(
            "the GRAPHIC arm's unsupported-count importError must carry \"The Engine accepts \"",
            armWindow.contains("\"The Engine accepts \""),
        )
        assertTrue(
            "the accepted-counts tail must be built from graphicCounts with the dropLast(1) / \" or \" shape (never hardcoded)",
            armWindow.contains("graphicCounts.dropLast(1).joinToString(\", \") + \" or \" + graphicCounts.last()"),
        )
        assertFalse(
            "the retired literal \"GraphicEQ file has\" must not appear anywhere in EqScreen.kt",
            src.contains("GraphicEQ file has"),
        )
        assertFalse(
            "the retired literal \"supported counts are\" must not appear anywhere in EqScreen.kt",
            src.contains("supported counts are"),
        )
    }

    /**
     * TA1 (what tested): `EqScreen.kt`'s import launcher, located by the
     *   `val importLauncher = rememberLauncherForActivityResult(` signature,
     *   carries the ratified literal "This file is neither a ParametricEQ nor a
     *   GraphicEQ export." within a bounded forward window, inside the
     *   `EqFileFormat.UNKNOWN -> {` arm; the retired "Unknown file format." is
     *   absent from the whole file.
     * TA2 (user-observable): a listener importing a file the format sniffer
     *   cannot place reads the elevated line, which names both accepted exports.
     * TA3 (semantics): campaign doc §12 row 2; registry.V1/V2.
     */
    @Test
    fun `EqScreen unknown-format error carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/EqScreen.kt")
        assertTrue("EqScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val launcherAnchor = "val importLauncher = rememberLauncherForActivityResult("
        val launcherIndex = src.indexOf(launcherAnchor)
        assertTrue("importLauncher signature not found by text -- pin's anchor moved", launcherIndex >= 0)
        val launcherWindow = window(src, launcherIndex, 3200)

        val armIndex = launcherWindow.indexOf("EqFileFormat.UNKNOWN -> {")
        assertTrue("EqFileFormat.UNKNOWN arm not found within the import launcher -- pin's anchor moved", armIndex >= 0)
        assertTrue(
            "the UNKNOWN arm's importError must carry \"This file is neither a ParametricEQ nor a GraphicEQ export.\"",
            window(launcherWindow, armIndex, 300).contains(
                "importError = \"This file is neither a ParametricEQ nor a GraphicEQ export.\"",
            ),
        )
        assertFalse(
            "the retired literal \"Unknown file format.\" must not appear anywhere in EqScreen.kt",
            src.contains("Unknown file format."),
        )
    }

    /**
     * TA1 (what tested): `EqScreen.kt`'s import launcher, located by the
     *   `val importLauncher = rememberLauncherForActivityResult(` signature,
     *   carries the ratified literal "This file could not be read." in its
     *   `catch (e: Exception)` block within a bounded forward window, and that
     *   same window carries an `android.util.Log.w(` call (the raw
     *   `${e.message}` moves from the user line to the log); the retired
     *   "Import failed:" is absent from the whole file.
     * TA2 (user-observable): a listener whose import throws (unreadable Uri,
     *   provider failure) reads the elevated line with no raw OS/JVM text; the
     *   detail is still in logcat.
     * TA3 (semantics): campaign doc §12 row 3; registry.V1/V2.
     */
    @Test
    fun `EqScreen import catch error carries the ratified line and logs the detail`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/EqScreen.kt")
        assertTrue("EqScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val launcherAnchor = "val importLauncher = rememberLauncherForActivityResult("
        val launcherIndex = src.indexOf(launcherAnchor)
        assertTrue("importLauncher signature not found by text -- pin's anchor moved", launcherIndex >= 0)
        val launcherWindow = window(src, launcherIndex, 3200)

        assertTrue(
            "the import launcher's catch must carry \"This file could not be read.\"",
            launcherWindow.contains("importError = \"This file could not be read.\""),
        )
        assertTrue(
            "the import launcher's catch must keep the detail via android.util.Log.w(",
            launcherWindow.contains("android.util.Log.w("),
        )
        assertFalse(
            "the retired literal \"Import failed:\" must not appear anywhere in EqScreen.kt",
            src.contains("Import failed:"),
        )
    }

    /**
     * TA1 (what tested): `EqScreen.kt`'s export launcher, located by the
     *   `val exportLauncher = rememberLauncherForActivityResult(` signature
     *   (the launcher precedes the `onExportFile = {` handler of the Gate 2 pin
     *   in source by roughly ten thousand characters, so a forward window from
     *   `onExportFile` cannot reach the launcher's catch, which sits earlier in
     *   the file; the launcher's own signature is the bounded anchor here),
     *   carries the ratified toast literal "The curve could not be written.
     *   Check that the destination has space and allows writing, then try
     *   again." in its `catch (e: Exception)` block within a bounded forward
     *   window, that same window carries an `android.util.Log.w(` call and the
     *   failure toast's `Toast.LENGTH_LONG` duration (the sibling at
     *   `MainActivity.kt`'s export failure uses LONG plus a hint; the success
     *   toast just above stays SHORT); the retired "Export failed:" is absent
     *   from the whole file. The same window orders `out.use {` before
     *   `runCatching {` before the success literal `"Current settings exported
     *   as`, so the landed-name lookup is fenced by `runCatching` after the
     *   write and the failure toast is true only when the write itself failed
     *   (cure C5, clause 3, disclosed).
     * TA2 (user-observable): a listener whose export write throws reads the
     *   elevated toast, held long enough to read its next step, with no raw
     *   OS/JVM text; the detail is still in logcat.
     * TA3 (semantics): campaign doc §12 row 4; registry.V1/V2; cured at gate
     *   close under Law XXVII clause 3 (§12.1 C1/C2/C3), disclosed for the
     *   Regent's overrule. The landed-name lookup is fenced by `runCatching`
     *   so the failure toast is true only when the write itself failed
     *   (cure C5, clause 3, disclosed; Charter §I.1).
     */
    @Test
    fun `EqScreen export catch toast carries the ratified line and logs the detail`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/EqScreen.kt")
        assertTrue("EqScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "val exportLauncher = rememberLauncherForActivityResult("
        val anchorIndex = src.indexOf(anchor)
        assertTrue("exportLauncher signature not found by text -- pin's anchor moved", anchorIndex >= 0)
        val launcherWindow = window(src, anchorIndex, 1500)
        assertTrue(
            "the export launcher's catch toast must carry the ratified line with its next-step hint",
            launcherWindow.contains(
                "\"The curve could not be written. Check that the destination has space and allows writing, then try again.\"",
            ),
        )
        assertTrue(
            "the export launcher's catch must keep the detail via android.util.Log.w(",
            launcherWindow.contains("android.util.Log.w("),
        )
        assertTrue(
            "the export launcher's failure toast must use Toast.LENGTH_LONG (C3 -- a next-step hint needs the longer dwell)",
            launcherWindow.contains("Toast.LENGTH_LONG"),
        )
        assertFalse(
            "the retired literal \"Export failed:\" must not appear anywhere in EqScreen.kt",
            src.contains("Export failed:"),
        )
        // C5: the landed-name lookup sits after the write and inside runCatching,
        // so a lookup failure alone cannot reach the failure toast.
        val writeIndex = launcherWindow.indexOf("out.use {")
        val fenceIndex = launcherWindow.indexOf("runCatching {")
        val successIndex = launcherWindow.indexOf("\"Current settings exported as")
        assertTrue("the export launcher's write `out.use {` not found in window", writeIndex >= 0)
        assertTrue("the export launcher's landed-name fence `runCatching {` not found in window", fenceIndex >= 0)
        assertTrue("the export launcher's success literal not found in window", successIndex >= 0)
        assertTrue(
            "C5: the write must precede the runCatching fence on the landed-name lookup",
            writeIndex < fenceIndex,
        )
        assertTrue(
            "C5: the runCatching fence must precede the success toast so a lookup failure falls back to \"file\"",
            fenceIndex < successIndex,
        )
    }

    /**
     * TA1 (what tested): `EqScreen.kt`'s `loadAutoEqProfile`, located by its own
     *   `fun loadAutoEqProfile(` signature, carries the ratified literal "This
     *   AutoEQ profile yields no usable bands." at its parser-null/empty branch
     *   within a bounded forward window; the retired "AutoEQ profile could not
     *   be parsed" is absent from the whole file.
     * TA2 (user-observable): a listener whose chosen AutoEQ profile parses to
     *   nothing reads the elevated line -- sibling of the import no-bands line
     *   (§11 row 2), scoped to the profile.
     * TA3 (semantics): campaign doc §12 row 5; registry.V1/V2.
     */
    @Test
    fun `EqScreen AutoEQ no-bands error carries the ratified line`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/EqScreen.kt")
        assertTrue("EqScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "fun loadAutoEqProfile("
        val anchorIndex = src.indexOf(anchor)
        assertTrue("loadAutoEqProfile signature not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "loadAutoEqProfile's parser-null branch must carry \"This AutoEQ profile yields no usable bands.\"",
            window(src, anchorIndex, 1800).contains("importError = \"This AutoEQ profile yields no usable bands.\""),
        )
        assertFalse(
            "the retired literal \"AutoEQ profile could not be parsed\" must not appear anywhere in EqScreen.kt",
            src.contains("AutoEQ profile could not be parsed"),
        )
    }

    /**
     * TA1 (what tested): `EqScreen.kt`'s `loadAutoEqProfile`, located by its own
     *   `fun loadAutoEqProfile(` signature, carries the ratified literal "This
     *   AutoEQ profile could not be read." in its `catch (e: Exception)` block
     *   within a bounded forward window (the profile is a BUNDLED APK asset --
     *   `AutoEqIndex.loadProfile` opens `context.assets` and never the network
     *   -- so "fetched" would invite a listener to check Wi-Fi for a local
     *   file); that same window carries a `is
     *   kotlinx.coroutines.CancellationException) throw e` guard positioned
     *   BEFORE its `android.util.Log.w(` call (a cancelled load must neither
     *   log nor paint the failure line); the retired "AutoEQ load failed:" and
     *   the Gate 3 pre-cure "could not be fetched" are absent from the whole
     *   file.
     * TA2 (user-observable): a listener whose profile read throws (asset
     *   failure) reads the elevated line with no raw OS/JVM text; the detail is
     *   still in logcat. A listener who leaves the screen mid-load sees no
     *   failure line at all.
     * TA3 (semantics): campaign doc §12 row 6; registry.V1/V2; cured at gate
     *   close under Law XXVII clause 3 (§12.1 C1/C2/C3), disclosed for the
     *   Regent's overrule.
     */
    @Test
    fun `EqScreen AutoEQ load catch error carries the ratified line and logs the detail`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/EqScreen.kt")
        assertTrue("EqScreen.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "fun loadAutoEqProfile("
        val anchorIndex = src.indexOf(anchor)
        assertTrue("loadAutoEqProfile signature not found by text -- pin's anchor moved", anchorIndex >= 0)
        val bodyWindow = window(src, anchorIndex, 1800)
        assertTrue(
            "loadAutoEqProfile's catch must carry \"This AutoEQ profile could not be read.\"",
            bodyWindow.contains("importError = \"This AutoEQ profile could not be read.\""),
        )
        val guardIndex = bodyWindow.indexOf("is kotlinx.coroutines.CancellationException) throw e")
        val logIndex = bodyWindow.indexOf("android.util.Log.w(")
        assertTrue(
            "loadAutoEqProfile's catch must rethrow CancellationException (C2 -- a cancelled load is not a failure)",
            guardIndex >= 0,
        )
        assertTrue(
            "loadAutoEqProfile's catch must keep the detail via android.util.Log.w(",
            logIndex >= 0,
        )
        assertTrue(
            "the CancellationException rethrow must precede android.util.Log.w( in loadAutoEqProfile's catch",
            guardIndex < logIndex,
        )
        assertFalse(
            "the retired literal \"AutoEQ load failed:\" must not appear anywhere in EqScreen.kt",
            src.contains("AutoEQ load failed:"),
        )
        assertFalse(
            "the retired Gate 3 literal \"could not be fetched\" must not appear anywhere in EqScreen.kt (the profile is a bundled asset)",
            src.contains("could not be fetched"),
        )
    }

    /**
     * TA1 (what tested): `EqDialogs.kt`'s AutoEq search effect, located by the
     *   `LaunchedEffect(query) {` signature, carries the ratified literal "The
     *   AutoEQ profiles could not be searched." in its `catch (e: Exception)`
     *   block within a bounded forward window (the search reads a BUNDLED APK
     *   asset -- `AutoEqIndex.search` opens `context.assets` and never the
     *   network -- so "reached" invited a Wi-Fi check for a local file, and
     *   "index" leaked the class name); that same window carries a `is
     *   kotlinx.coroutines.CancellationException) throw e` guard positioned
     *   BEFORE its `android.util.Log.w(` call (a retype that cancels the
     *   in-flight search must neither log nor paint the failure line); the
     *   retired "Search unavailable:" and the Gate 3 pre-cure "AutoEQ index"
     *   are absent from the whole file.
     * TA2 (user-observable): a listener whose headphone/IEM search throws reads
     *   the elevated line with no raw OS/JVM text; the detail is still in
     *   logcat. A listener who retypes quickly or dismisses the dialog mid-search
     *   sees no failure line at all.
     * TA3 (semantics): campaign doc §12 row 7; registry.V1/V2; cured at gate
     *   close under Law XXVII clause 3 (§12.1 C1/C2/C3), disclosed for the
     *   Regent's overrule.
     */
    @Test
    fun `EqDialogs profile search catch error carries the ratified line and logs the detail`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/eq/EqDialogs.kt")
        assertTrue("EqDialogs.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "LaunchedEffect(query) {"
        val anchorIndex = src.indexOf(anchor)
        assertTrue("LaunchedEffect(query) not found by text -- pin's anchor moved", anchorIndex >= 0)
        val effectWindow = window(src, anchorIndex, 800)
        assertTrue(
            "the search effect's catch must carry \"The AutoEQ profiles could not be searched.\"",
            effectWindow.contains("searchError = \"The AutoEQ profiles could not be searched.\""),
        )
        val guardIndex = effectWindow.indexOf("is kotlinx.coroutines.CancellationException) throw e")
        val logIndex = effectWindow.indexOf("android.util.Log.w(")
        assertTrue(
            "the search effect's catch must rethrow CancellationException (C2 -- a cancelled search is not a failure)",
            guardIndex >= 0,
        )
        assertTrue(
            "the search effect's catch must keep the detail via android.util.Log.w(",
            logIndex >= 0,
        )
        assertTrue(
            "the CancellationException rethrow must precede android.util.Log.w( in the search effect's catch",
            guardIndex < logIndex,
        )
        assertFalse(
            "the retired literal \"Search unavailable:\" must not appear anywhere in EqDialogs.kt",
            src.contains("Search unavailable:"),
        )
        assertFalse(
            "the retired Gate 3 literal \"AutoEQ index\" must not appear anywhere in EqDialogs.kt (class-name leak; the profiles are a bundled asset)",
            src.contains("AutoEQ index"),
        )
    }

    // ---- Rite of the Cleared Dockets II, Gate B -- F-CD-1 "Search again" ----
    // (call 6, registry.V role: control label, plain register) + D-CD-9 the
    // Subsonic no-discovery line's call site (call 8) ----

    /**
     * TA1 (what tested): `JellyfinDiscoveryArea`'s own brace-balanced body
     *   (anchored on `private fun JellyfinDiscoveryArea(`) carries the plain
     *   control label "Search again" on BOTH its terminal empty-state arms --
     *   `outcome is DiscoveryPrefillOutcome.CouldNotSearch -> Column {` and
     *   `else -> Column {` -- each within a bounded forward window of its own
     *   arm anchor.
     * TA2 (user-observable): a listener whose Jellyfin search drew a local
     *   fault OR simply found nothing sees an in-place "Search again" control
     *   under either empty-state readout, never a dead end.
     * TA3 (semantics): campaign doc (Cleared Dockets II) §3 call 6; registry.V
     *   (a control label takes the plain register, unlike the elevated prose
     *   around it).
     */
    @Test
    fun `JellyfinDiscoveryArea carries Search again on both empty-state arms`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt")
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val body = braceBalancedFunctionBody(src, "JellyfinDiscoveryArea")
        assertTrue("JellyfinDiscoveryArea signature not found by signature -- pin's anchor moved", body != null)

        for (armAnchor in listOf(
            "outcome is DiscoveryPrefillOutcome.CouldNotSearch -> Column {",
            "else -> Column {",
        )) {
            val armIndex = body!!.indexOf(armAnchor)
            assertTrue("$armAnchor not found within JellyfinDiscoveryArea -- pin's anchor moved", armIndex >= 0)
            assertTrue(
                "the $armAnchor arm must carry a \"Search again\" TextButton",
                window(body, armIndex, 500).contains("TextButton(onClick = onSearchAgain") &&
                    window(body, armIndex, 500).contains("\"Search again\""),
            )
        }
    }

    /**
     * TA1 (what tested): `PlexDiscoveryArea`'s own brace-balanced body
     *   (anchored on `private fun PlexDiscoveryArea(`) carries the plain
     *   control label "Search again" on its four eligible arms --
     *   `gdmOutcome is DiscoveryPrefillOutcome.CouldNotSearch -> Column {`,
     *   `pinState is PlexPinUiState.Approved -> Column {`,
     *   `pinState is PlexPinUiState.AwaitingApproval -> Column {`, and
     *   `pinState == PlexPinUiState.Idle || pinState == PlexPinUiState.Initiating -> Column {`
     *   -- each within a forward window SIZED TO THAT ARM'S OWN BODY (Gate B
     *   Fixup 1, Logis P2 -- a prior single 700-char window shared by every
     *   arm over-reached 68-177 chars into the NEXT eligible arm's own
     *   button; a mutation deleting one arm's button while its neighbour's
     *   stayed intact would have false-passed. Each window below is sized
     *   from its arm's measured own-body length, comfortably short of the
     *   next arm anchor, so the pin now discriminates per arm); the final
     *   bare `else -> Text(` arm (the three excluded PIN substates,
     *   design-stage Ergonomicus A1) does NOT carry it within its own
     *   window. The `CouldNotSearch` arm's `TextButton` is now RUNTIME-
     *   CONDITIONAL on `pinState` (Gate B Fixup 1, A1 amended) -- this is a
     *   source-grep pin, so it asserts the literal is textually present in
     *   that arm's source, which it still is; the pin does not (and cannot)
     *   assert the runtime condition -- that is the instrumented collision
     *   pin's job (`ServerEnrollDiscoveryOutcomeComposeTest`).
     * TA2 (user-observable): a listener sees "Search again" on the Plex lane
     *   wherever no fault-scoped retry already answers the same substate,
     *   and never a redundant second control under `InitiateFailed`/
     *   `ApprovalExpired`/`PollInterrupted` (where `PlexCredentialFields`'s
     *   own `onRetryPin` already renders one) -- including now the joint
     *   `CouldNotSearch × {those three}` state Gate B Fixup 1 cured.
     * TA3 (semantics): campaign doc (Cleared Dockets II) §3 calls 6/A1,
     *   Fixup 1; registry.V.
     */
    @Test
    fun `PlexDiscoveryArea carries Search again on its four eligible arms, never on the excluded bare arm`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt")
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val body = braceBalancedFunctionBody(src, "PlexDiscoveryArea")
        assertTrue("PlexDiscoveryArea signature not found by signature -- pin's anchor moved", body != null)

        // Per-arm window sizes, each measured to cover ONLY that arm's own
        // brace-balanced body (its own closing `}`) and no further -- narrow
        // enough that no arm's window reaches the next eligible arm's own
        // "Search again" TextButton (Gate B Fixup 1, Logis P2).
        for ((armAnchor, armWindowSize) in listOf(
            "gdmOutcome is DiscoveryPrefillOutcome.CouldNotSearch -> Column {" to 740,
            "pinState is PlexPinUiState.Approved -> Column {" to 568,
            "pinState is PlexPinUiState.AwaitingApproval -> Column {" to 615,
            "pinState == PlexPinUiState.Idle || pinState == PlexPinUiState.Initiating -> Column {" to 562,
        )) {
            val armIndex = body!!.indexOf(armAnchor)
            assertTrue("$armAnchor not found within PlexDiscoveryArea -- pin's anchor moved", armIndex >= 0)
            val armWindow = window(body, armIndex, armWindowSize)
            assertTrue(
                "the $armAnchor arm must carry a \"Search again\" TextButton",
                armWindow.contains("TextButton(onClick = onSearchAgain") && armWindow.contains("\"Search again\""),
            )
        }

        val bareElseAnchor = "else -> Text("
        val bareElseIndex = body!!.indexOf(bareElseAnchor)
        assertTrue("$bareElseAnchor not found within PlexDiscoveryArea -- pin's anchor moved", bareElseIndex >= 0)
        assertFalse(
            "the excluded bare else arm (InitiateFailed/ApprovalExpired/PollInterrupted) must NOT carry \"Search again\"",
            window(body, bareElseIndex, 400).contains("Search again"),
        )
    }

    /**
     * TA1 (what tested): `ServerEnrollDialog`'s discovery co-presentation
     *   block, located by the `if (lane == ServerLane.SUBSONIC && showBaseUrlField)`
     *   signature, carries `ServersSectionCopy.SUBSONIC_NO_DISCOVERY` within a
     *   bounded forward window -- the Subsonic lane's own no-discovery slot
     *   actually renders the pinned constant, not a duplicated literal.
     * TA2 (user-observable): a listener adding a Subsonic server sees the
     *   ratified SUBSONIC_NO_DISCOVERY sentence, sourced from the one
     *   canonical constant `ServersSectionCopyTest` also pins.
     * TA3 (semantics): campaign doc (Cleared Dockets II) §3 call 8 (D-CD-9).
     */
    @Test
    fun `Subsonic lane's no-discovery slot renders SUBSONIC_NO_DISCOVERY`() {
        val file = File(findMainJavaRoot(), "com/voxmachinaaudio/player/ui/screens/ServersSectionSettings.kt")
        assertTrue("ServersSectionSettings.kt not found -- pin's home file moved", file.exists())
        val src = stripCommentLines(file.readText())

        val anchor = "if (lane == ServerLane.SUBSONIC && showBaseUrlField) {"
        val anchorIndex = src.indexOf(anchor)
        assertTrue("Subsonic no-discovery slot not found by text -- pin's anchor moved", anchorIndex >= 0)
        assertTrue(
            "the Subsonic no-discovery slot must render ServersSectionCopy.SUBSONIC_NO_DISCOVERY",
            window(src, anchorIndex, 300).contains("ServersSectionCopy.SUBSONIC_NO_DISCOVERY"),
        )
    }
}
