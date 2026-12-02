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

import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The playlist JSON serializer golden (G1, I9) — [PlaylistRepository.serializePlaylistsJson] pinned
 * byte for byte. Runs under Robolectric so the framework's own `org.json` (insertion-ordered keys,
 * `\/` escaping) is the one measured, not a desktop JSON library's ordering.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §5 I9, §7 G1 "Serializer golden".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaylistRepositorySerializerGoldenTest {

    private val golden =
        """[{"id":"id-1","name":"Rock","entries":[{"type":"resolved","id":7},""" +
            """{"type":"ghost","path":"\/a\/b.flac","title":"T","artist":"A"},""" +
            """{"type":"ghost","path":"\/c.flac"},{"type":"resolved","id":-5}]},""" +
            """{"id":"id-2","name":"Empty","entries":[]}]"""

    private val fixture = listOf(
        Playlist(
            "id-1",
            "Rock",
            listOf(
                PlaylistEntry.Resolved(7),
                PlaylistEntry.Ghost("/a/b.flac", "T", "A"),
                PlaylistEntry.Ghost("/c.flac", null, null),
                PlaylistEntry.Resolved(-5),
            ),
        ),
        Playlist("id-2", "Empty", emptyList()),
    )

    /**
     * TA1: Serializes a fixture of two playlists (a resolved id, a negative synthetic id, a Ghost with
     *   and without title and artist, an empty playlist) and compares with the hand-written JSON.
     * TA2: The playlists the listener already has on disk keep loading, and a backup made before this
     *   release restores after it, because the stored format has not changed by a byte.
     * TA3: Preserves I9 (the playlist JSON is unchanged; the golden pins it) and the Eternal Ledger's
     *   backward-compatible "entries" format.
     */
    @Test
    fun `the serializer writes exactly the golden bytes`() {
        assertEquals(golden, PlaylistRepository.serializePlaylistsJson(fixture))
    }

    /**
     * TA1: Parses the golden with the shipped deserializer and re-serializes it.
     * TA2: A playlist saved, read back and saved again does not drift.
     * TA3: Preserves I9 (serialize and parse are exact inverses over the golden).
     */
    @Test
    fun `the golden parses back to the fixture and re-serializes identically`() {
        val parsed = PlaylistRepository.parseForTest(golden)
        assertEquals(fixture, parsed)
        assertEquals(golden, PlaylistRepository.serializePlaylistsJson(parsed))
    }
}
