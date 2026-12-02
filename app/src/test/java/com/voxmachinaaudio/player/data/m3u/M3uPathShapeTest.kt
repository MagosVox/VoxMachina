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

import com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
import com.voxmachinaaudio.player.data.scan.joinPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The path-shape predicates of the G1 layer that the playlist detail screen now asks (Rite of the Borne
 * Scroll, §5.1 "the identity is opaque and never displayed"; S15): [M3uScrollWriter.isRealRootedPath] — the one
 * definition of a rooted path that is not the false `home:` mapping, shared by `isNameable` — and
 * [M3uScrollResolver.isPathShaped] — whether a Ghost's identity reads as a path at all. JVM-only.
 * Attestation charter: `Doctrine/test_attestation_charter.md`.
 */
class M3uPathShapeTest {

    /**
     * TA1: Asks `isRealRootedPath` of rooted paths, the `/storage/home` root itself, a path beneath it, a
     *   look-alike sibling (`/storage/homestead`), and non-rooted strings.
     * TA2: A song in the Downloads-style `home:` location is never named as a file path in an exported playlist
     *   (it does not exist as one), while its look-alikes and ordinary storage paths are.
     * TA3: Preserves §5.2 (nameable only when rooted and not under `/storage/home`) by pinning the one shared
     *   definition both `isNameable` and the display predicate use.
     */
    @Test
    fun `isRealRootedPath refuses only non-rooted strings and the false home mapping`() {
        assertTrue(M3uScrollWriter.isRealRootedPath("/storage/emulated/0/Music"))
        assertTrue(M3uScrollWriter.isRealRootedPath("/storage/homestead/Music"))
        assertTrue(M3uScrollWriter.isRealRootedPath("/"))
        assertFalse(M3uScrollWriter.isRealRootedPath("/storage/home"))
        assertFalse(M3uScrollWriter.isRealRootedPath("/storage/home/Music"))
        assertFalse(M3uScrollWriter.isRealRootedPath("saf:auth:doc"))
        assertFalse(M3uScrollWriter.isRealRootedPath("primary:Music"))
        assertFalse(M3uScrollWriter.isRealRootedPath(""))
    }

    /**
     * TA1: Builds a row for each of five directories (rooted, the home root, beneath the home root, a SAF
     *   location, a volume-prefixed location), each with a clean file name, and asserts three things per
     *   directory: `isNameable(row)` equals `isRealRootedPath(directory)`; `isNameable(row)` equals
     *   `isPathShaped` of the identity the writer would write for that row (`joinPath(directory, fileName)`); and
     *   both equal the literal expectation.
     * TA2: The same song is classified the same way whether the export decides to write its path or the
     *   Unavailable Tracks dialog decides to show a path — no song is written as a path yet hidden when it reaches
     *   another device, or hidden yet written.
     * TA3: Preserves §5.2 and the "no second predicate" discipline: the extraction did not change `isNameable`, and
     *   on the five directories listed here - the only shapes the Engine's own `canonicalLocation` takes - the display
     *   predicate (`isPathShaped`) agrees with the writer's. It does NOT agree outside that domain: for a
     *   drive-letter or a relative directory `isNameable` refuses (not rooted) while `isPathShaped` shows (a
     *   foreign path is the listener's own); the Engine never stores such a directory.
     */
    @Test
    fun `isNameable agrees with the shared rooted-path rule and with the display predicate on the directory`() {
        val expected = mapOf(
            "/storage/emulated/0/Music" to true,
            "/storage/home" to false,
            "/storage/home/Music" to false,
            "saf:auth:doc" to false,
            "primary:Music" to false,
        )
        expected.forEach { (dir, nameable) ->
            val row = anchorRow(1, dir = dir)
            assertEquals("'$dir' isNameable", nameable, M3uScrollWriter.isNameable(row))
            assertEquals("'$dir' vs isRealRootedPath", M3uScrollWriter.isRealRootedPath(dir), M3uScrollWriter.isNameable(row))
            assertEquals(
                "'$dir' vs isPathShaped of the written identity",
                M3uScrollResolver.isPathShaped(joinPath(row.canonicalLocation, row.fileName)),
                M3uScrollWriter.isNameable(row),
            )
        }
    }

    /**
     * TA1: Asks `isPathShaped` of rooted paths, drive-letter paths (slash and backslash), relative paths, URLs
     *   (`http://`, `https://`, `file:///`, an upper-case `HTTP://`, a scheme with `+ . -` in it) and of `saf:`, `<volume>:<relPath>`,
     *   `/storage/home…`, an empty and a blank identity; plus the declared limit — a relative path whose first
     *   segment holds a colon — and a scheme-less `host:port/…` (opaque, same limit).
     * TA2: Real file paths appear in the Unavailable Tracks dialog, and so does a URL a listener's own player
     *   wrote; identities of this device's own making do not, and an empty one shows nothing — the listener never
     *   reads an internal identifier, and never loses the line they brought.
     * TA3: Preserves §5.1 / S15 (only the Engine's own identities are opaque; the URL clause is reached only by
     *   non-rooted identities, and the Engine's own `saf:<authority>:…` and `<volume>:<relPath>` identities have
     *   their `/` runs collapsed by `CanonicalLocationSynthesizer.normalize`, so neither is followed by `//` — the
     *   scheme pattern alone would match an authority beginning with `//`; guarded by the synthesizer test below),
     *   including the declared limits: a first-segment colon and a scheme form without `//` (a missing line, never
     *   a wrong one); and the scheme test is case-blind to its letters (`HTTP://` is a URL).
     */
    @Test
    fun `isPathShaped separates real paths from opaque identities`() {
        listOf("/storage/emulated/0/a.flac", "C:/Music/a.flac", "C:\\Music\\a.flac", "Music/a.flac", "a.flac", "..\\a.flac")
            .forEach { assertTrue("'$it'", M3uScrollResolver.isPathShaped(it)) }
        listOf("saf:a:b/x.flac", "primary:Music/x.flac", "vol:rel/x.flac", "/storage/home/x.flac", "", " ")
            .forEach { assertFalse("'$it'", M3uScrollResolver.isPathShaped(it)) }
        // A listener's own URL stays visible (no non-rooted identity the Engine builds forms "<scheme>://").
        listOf(
            "http://nas/a.mp3",
            "HTTP://nas/a.mp3",
            "https://nas.local:8080/Music/a.mp3?x=1",
            "file:///storage/emulated/0/Music/a.mp3",
            "smb://nas/Music/a.mp3",
            "vlc-stream+x.y://host/a.mp3",
        ).forEach { assertTrue("'$it'", M3uScrollResolver.isPathShaped(it)) }
        // No scheme separator, no URL: still opaque.
        assertFalse(M3uScrollResolver.isPathShaped("nas:8080/a.mp3"))
        // Declared limit: a legal relative path with a colon in its first segment reads as opaque.
        assertEquals(false, M3uScrollResolver.isPathShaped("Rock: Live/x.mp3"))
        assertEquals(true, M3uScrollResolver.isPathShaped("Music/Rock: Live/x.mp3"))
        // Declared limit: a scheme form without "//" is opaque too (not "://"), a missing line and never a wrong one.
        assertFalse(M3uScrollResolver.isPathShaped("file:/storage/emulated/0/Music/x.mp3"))
        assertFalse(M3uScrollResolver.isPathShaped("urn:uuid:1234/x.mp3"))
    }

    /**
     * TA1: Feeds REAL `CanonicalLocationSynthesizer` output through `isPathShaped(joinPath(location, "x.flac"))`:
     *   `fromSaf` with opaque authorities (an ordinary one, and one whose text begins `//`) and doc ids holding
     *   `//` runs; `fromMediaStore` fallbacks (`volumeName` + `relativePath`) whose relative path starts with and
     *   contains `//`; and the rooted forms (`fromSaf` with the external-storage authority on the primary and a
     *   secondary volume, `fromMediaStore` with a DATA path holding `//`). For each, asserts the predicate equals
     *   `isRealRootedPath(location)` and equals the literal expectation.
     * TA2: Whatever the library's scanners store for a directory, an internal identifier (`saf:…`, `volume:path`) is
     *   never shown to the listener as a file path, while a real storage path is — so the URL rule that shows a
     *   listener's own `http://…` line cannot expose one of the Engine's identifiers.
     * TA3: Guards §5.1 / S15 against its premise: the URL clause is safe only because `normalize` collapses `/` runs
     *   in what the synthesizer emits. If `normalize` stopped collapsing, an opaque authority or volume followed by
     *   `//` would read as a URL and be shown; this test fails then. A provider's `fileName` is not covered (it is an
     *   unconstrained assumption, see the `isPathShaped` KDoc).
     */
    @Test
    fun `real synthesizer output is shown only when it is a rooted path`() {
        val authority = "com.vendor.docs"
        val cases = linkedMapOf(
            "fromSaf opaque authority, docId with //" to (CanonicalLocationSynthesizer.fromSaf(authority, "root//a//b") to false),
            "fromSaf opaque authority, docId starting //" to (CanonicalLocationSynthesizer.fromSaf(authority, "//root/a") to false),
            "fromSaf authority starting //, docId with //" to (CanonicalLocationSynthesizer.fromSaf("//vendor", "doc//x") to false),
            "fromMediaStore volume, relative path starting //" to (CanonicalLocationSynthesizer.fromMediaStore(null, "//Music/Rock/", "vol") to false),
            "fromMediaStore volume, relative path containing //" to (CanonicalLocationSynthesizer.fromMediaStore(null, "Music//Rock//", "1234-5678") to false),
            "fromSaf external storage, primary" to (CanonicalLocationSynthesizer.fromSaf(CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY, "primary:Music//Rock") to true),
            "fromSaf external storage, secondary" to (CanonicalLocationSynthesizer.fromSaf(CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY, "1234-5678:Albums//Jazz") to true),
            "fromMediaStore DATA path with //" to (CanonicalLocationSynthesizer.fromMediaStore("/storage/emulated/0/Music//Rock//a.flac", null, null) to true),
        )
        cases.forEach { (label, pair) ->
            val (location, shown) = pair
            assertTrue("$label: the synthesizer produced a location", location.isNotEmpty())
            val identity = joinPath(location, "x.flac")
            assertEquals("$label ('$identity') vs isRealRootedPath", M3uScrollWriter.isRealRootedPath(location), M3uScrollResolver.isPathShaped(identity))
            assertEquals("$label ('$identity') literal", shown, M3uScrollResolver.isPathShaped(identity))
        }
    }
}
