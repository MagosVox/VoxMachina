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

package com.voxmachinaaudio.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [PlaylistPaneSelection] — the Twin Naves Gate 3 (S3) Playlists
 * two-pane right-pane selection encoding.
 *
 * Covers:
 *  - Auto-select-first ordering: `decode(null)` (no saved selection) resolves
 *    to [PlaylistPaneSelection.BitPerfect] — the producer-attestation rule
 *    ("auto-select only when no saved selection exists") falls out of this
 *    default directly, with no separate effect needed.
 *  - Saved-selection precedence: once a raw key IS present, it always wins
 *    over the auto-select-first default, for all three selection kinds.
 *  - Round-trip fidelity: encode → decode reproduces the original value,
 *    including a title containing the delimiter-adjacent characters a
 *    naive split-on-plain-character delimiter would mishandle.
 */
class PlaylistPaneSelectionTest {

    // ── Auto-select-first ordering (producer attestation §9) ─────────────────

    @Test
    fun `no saved selection decodes to BitPerfect (auto-select-first)`() {
        assertEquals(PlaylistPaneSelection.BitPerfect, PlaylistPaneSelection.decode(null))
    }

    @Test
    fun `DEFAULT constant is BitPerfect`() {
        assertEquals(PlaylistPaneSelection.BitPerfect, PlaylistPaneSelection.DEFAULT)
    }

    // ── Saved-selection precedence ────────────────────────────────────────────

    @Test
    fun `a saved BitPerfect selection round-trips and wins over the default`() {
        val encoded = PlaylistPaneSelection.BitPerfect.encode()
        assertEquals(PlaylistPaneSelection.BitPerfect, PlaylistPaneSelection.decode(encoded))
    }

    @Test
    fun `a saved Manual selection round-trips and wins over the default`() {
        val original = PlaylistPaneSelection.Manual(playlistId = "playlist-42")
        val decoded = PlaylistPaneSelection.decode(original.encode())
        assertEquals(original, decoded)
    }

    @Test
    fun `a saved Augury selection round-trips and wins over the default`() {
        val original = PlaylistPaneSelection.Augury(
            slug = "late_night_lofi",
            dayKey = "2026-07-12",
            title = "Late Night Lo-Fi",
        )
        val decoded = PlaylistPaneSelection.decode(original.encode())
        assertEquals(original, decoded)
    }

    // ── Round-trip edge cases ─────────────────────────────────────────────────

    @Test
    fun `Augury selection with a null title round-trips to a null title`() {
        val original = PlaylistPaneSelection.Augury(
            slug = "chunk_vibe",
            dayKey = "2026-07-01",
            title = null,
        )
        val decoded = PlaylistPaneSelection.decode(original.encode()) as PlaylistPaneSelection.Augury
        assertNull(decoded.title)
        assertEquals(original, decoded)
    }

    @Test
    fun `Augury title containing colon and slash characters round-trips exactly`() {
        // A naive "a:" prefix / "/" delimiter scheme would mis-split a title
        // containing those characters — the unit-separator delimiter must not.
        val original = PlaylistPaneSelection.Augury(
            slug = "drum_and_bass",
            dayKey = "2026-06-15",
            title = "Drum & Bass: A/B Sides",
        )
        val decoded = PlaylistPaneSelection.decode(original.encode())
        assertEquals(original, decoded)
    }

    @Test
    fun `Manual playlist id containing a colon round-trips exactly`() {
        val original = PlaylistPaneSelection.Manual(playlistId = "uuid:abc-123")
        val decoded = PlaylistPaneSelection.decode(original.encode())
        assertEquals(original, decoded)
    }

    @Test
    fun `an unrecognized raw key falls back to the auto-select-first default`() {
        assertEquals(PlaylistPaneSelection.BitPerfect, PlaylistPaneSelection.decode("garbage"))
    }

    // ── Folder playlists (Rite of the Rooted Scroll, G2, key `r:<id>`) ───────────

    /**
     * TA1: Encodes a folder playlist's selection, with a plain id, an id holding a colon and a UUID-shaped id, and decodes
     *   each back; asserts the key is `r:` followed by the id and the decoded value equals the original.
     * TA2: Rotating the phone to landscape, or reopening after the system killed the app, puts the listener back on the
     *   folder playlist they were looking at, in the right-hand pane.
     * TA3: Preserves INV-3c (the selection key round-trips rotation and process death) and the G2 selection key `r:<id>`.
     *   Catches the mutation that drops the `r:` branch of `decode` (it would fall to the default) or of `encode`.
     */
    @Test
    fun `a saved Rooted selection round-trips and wins over the default`() {
        for (id in listOf("r1", "uuid:abc-123", "0f8fad5b-d9cb-469f-a165-70867728950e")) {
            val original = PlaylistPaneSelection.Rooted(scrollId = id)
            assertEquals("r:$id", original.encode())
            assertEquals(original, PlaylistPaneSelection.decode(original.encode()))
        }
    }

    /** What the PRE-G2 build did with a saved key: the same `decode`, without the `r:` branch (the code at the G1 commit). */
    private fun olderBuildDecode(raw: String?): PlaylistPaneSelection = when {
        raw == null -> PlaylistPaneSelection.DEFAULT
        raw == "bp" -> PlaylistPaneSelection.BitPerfect
        raw.startsWith("m:") -> PlaylistPaneSelection.Manual(raw.removePrefix("m:"))
        raw.startsWith("a:") -> {
            // Reproduced, not delegated: the same split on the unit separator (0x1F) the current decode uses.
            val parts = raw.removePrefix("a:").split("\u001F")
            PlaylistPaneSelection.Augury(
                slug = parts.getOrElse(0) { "" },
                dayKey = parts.getOrElse(1) { "" },
                title = parts.getOrElse(2) { "" }.ifEmpty { null },
            )
        }
        else -> PlaylistPaneSelection.DEFAULT
    }

    /**
     * TA1: Takes the key a folder playlist's selection saves, and decodes it by the older build's rules (the pre-G2
     *   `decode`, reproduced above branch by branch, none delegating to the current `decode`: `bp`, `m:`, `a:` and a default), then by the current rules;
     *   also the keys of the three older kinds by both.
     * TA2: A phone that the app is downgraded on, with a saved folder-playlist selection, opens on the Bit-Perfect
     *   playlist and not on a manual playlist that does not exist; and the current build reads the older kinds' keys
     *   exactly as before. (What is provable here is the older build's decode, not the older build itself; the older
     *   decode is the code as it stood at the G1 commit.)
     * TA3: Preserves "disturb nothing that works" (the three older keys decode unchanged) and the `Rooted` KDoc ("an
     *   older build reads `r:` as DEFAULT"). Catches the mutation that renames the key to one the older decode would
     *   read as a manual playlist (`m:`-prefixed).
     */
    @Test
    fun `an older build reads the folder playlist key as the default and the older keys are unchanged`() {
        val key = PlaylistPaneSelection.Rooted("r1").encode()
        assertEquals(PlaylistPaneSelection.DEFAULT, olderBuildDecode(key))
        assertEquals(PlaylistPaneSelection.Rooted("r1"), PlaylistPaneSelection.decode(key))
        for (older in listOf(
            PlaylistPaneSelection.BitPerfect,
            PlaylistPaneSelection.Manual("p-1"),
            PlaylistPaneSelection.Augury("slug", "2026-07-12", "Title"),
        )) {
            assertEquals(older, PlaylistPaneSelection.decode(older.encode()))
            assertEquals(older, olderBuildDecode(older.encode()))
        }
    }

    /**
     * TA1: Decodes an `r:` key with nothing after it, an unrecognised prefix, and the default's own saved key.
     * TA2: A folder playlist selection that names nothing opens a page that finds no playlist and falls back to the
     *   default (the missing-rule rule), and a key of an unknown kind opens the default at once.
     * TA3: Preserves Ergonomicus ruling 1 (a missing playlist falls back to the default selection) and the existing
     *   fallback for an unrecognised key. Catches the mutation that makes an unknown prefix decode to a folder playlist.
     */
    @Test
    fun `the fallback for an empty folder key, an unknown key and the default itself`() {
        assertEquals(PlaylistPaneSelection.Rooted(""), PlaylistPaneSelection.decode("r:"))
        assertEquals(PlaylistPaneSelection.DEFAULT, PlaylistPaneSelection.decode("x:whatever"))
        assertEquals(PlaylistPaneSelection.DEFAULT, PlaylistPaneSelection.decode(PlaylistPaneSelection.DEFAULT.encode()))
    }
}
