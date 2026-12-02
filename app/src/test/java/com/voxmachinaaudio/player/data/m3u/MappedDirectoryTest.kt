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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [mappedDirectoryFor] — the pure mapper behind step 4 of the import's resolution (G1; pins D6's
 * mapping). `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.3 step 4, §7 G1 Tests
 * "mappedDirectoryFor".
 */
class MappedDirectoryTest {

    private val ext = "com.android.externalstorage.documents"

    /**
     * TA1: Maps `primary:Music/Lists/Mix.m3u8` under the externalstorage authority.
     * TA2: A playlist picked from the phone's own storage can find the tracks saved beside it.
     * TA3: Preserves §5.3 step 4 (parent document id through `fromSaf`; `primary` is `/storage/emulated/0`).
     */
    @Test
    fun `a primary-volume file maps to its real directory`() {
        assertEquals("/storage/emulated/0/Music/Lists", mappedDirectoryFor(ext, "primary:Music/Lists/Mix.m3u8"))
    }

    /**
     * TA1: Maps an SD-card volume uuid document.
     * TA2: A playlist picked from an SD card finds the tracks saved beside it on that card.
     * TA3: Preserves §5.3 step 4 (`/storage/<uuid>` volume form).
     */
    @Test
    fun `an SD-card file maps under its uuid`() {
        assertEquals("/storage/1234-5678/Playlists", mappedDirectoryFor(ext, "1234-5678:Playlists/a.m3u8"))
    }

    /**
     * TA1: Maps `home:` documents in both cases.
     * TA2: A playlist from the Documents "home" root is not resolved against a directory that does not
     *   exist; its relative lines are reported as not followed rather than quietly missed.
     * TA3: Preserves §5.3 "the volume id is not home" and the Law XXVI trace (`/storage/home/…` is false).
     */
    @Test
    fun `the home volume is never mapped`() {
        assertNull(mappedDirectoryFor(ext, "home:Docs/a.m3u8"))
        assertNull(mappedDirectoryFor(ext, "HOME:a.m3u8"))
    }

    /**
     * TA1: Maps a document under a Downloads authority and another opaque provider.
     * TA2: A playlist picked from an app's own storage is not given a made-up folder.
     * TA3: Preserves §5.3 "the authority is com.android.externalstorage.documents" (fail closed).
     */
    @Test
    fun `a non-externalstorage authority is never mapped`() {
        assertNull(mappedDirectoryFor("com.android.providers.downloads.documents", "msf:1234"))
        assertNull(mappedDirectoryFor("com.vendor.docs", "primary:Music/a.m3u8"))
    }

    /**
     * TA1: Maps documents sitting at a volume root, on primary and on an SD card.
     * TA2: A playlist saved at the top of the storage still finds the tracks beside it.
     * TA3: Preserves §5.3 (parent of a root document is `"<volume>:"`, mapped to the volume root).
     */
    @Test
    fun `a document at a volume root maps to the volume root`() {
        assertEquals("/storage/emulated/0", mappedDirectoryFor(ext, "primary:Mix.m3u8"))
        assertEquals("/storage/1234-5678", mappedDirectoryFor(ext, "1234-5678:a.m3u8"))
    }

    /**
     * TA1: Maps a bare root id, a colon-less id, and an empty id.
     * TA2: A malformed picker result never produces a guessed directory.
     * TA3: Preserves §5.3 fail-closed discipline (no derivable parent → null).
     */
    @Test
    fun `an id with no derivable parent maps to nothing`() {
        assertNull(mappedDirectoryFor(ext, "primary:"))
        assertNull(mappedDirectoryFor(ext, "primary"))
        assertNull(mappedDirectoryFor(ext, ""))
    }
}
