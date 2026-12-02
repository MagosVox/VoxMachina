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

package com.voxmachinaaudio.player.data.m3u.edge

import android.net.Uri
import android.webkit.MimeTypeMap
import com.voxmachinaaudio.player.data.m3u.M3uEdges
import com.voxmachinaaudio.player.data.m3u.M3uLimits
import com.voxmachinaaudio.player.data.m3u.BoundedRead
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/**
 * [M3uEdges] — the thin Android-touching adapters of the playlist transfer, under Robolectric in
 * their own package slice (known-issue: the full suite dies in the Robolectric SQLite finaliser, so
 * this slice is run by class name). G1. `memory/completed/campaign_rite_of_the_borne_scroll.md` §5.6
 * "Edge adapters", §7 G1 Tests "Edge adapters". What stays for the device leg: the MIME's effect on
 * the landed name, provider fsync, the picker's authorities, the DISPLAY_NAME and folder-name queries,
 * the transient grant's lifetime.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class M3uEdgesTest {

    private val ext = "content://com.android.externalstorage.documents"

    /**
     * TA1: Converts a sub-folder tree URI, a volume-root tree URI and a malformed URI to a parent
     *   document URI.
     * TA2: Picking a folder in the system picker yields a destination the Engine can actually create
     *   files in — a tree URI itself would fail on a real device while a JVM test stayed green.
     * TA3: Preserves §5.4.3 / §5.6 (`buildDocumentUriUsingTree(tree, extractTreeDocId(tree))`; a null
     *   tree id is the typed failure) and the Scrutator's v2 reach finding.
     */
    @Test
    fun `a picked tree converts to its parent document uri`() {
        assertEquals(
            Uri.parse("$ext/tree/primary%3AMusic/document/primary%3AMusic"),
            M3uEdges.parentDocumentUriFor(Uri.parse("$ext/tree/primary%3AMusic")),
        )
        assertEquals(
            Uri.parse("$ext/tree/1234-5678%3A/document/1234-5678%3A"),
            M3uEdges.parentDocumentUriFor(Uri.parse("$ext/tree/1234-5678%3A")),
        )
        assertNull(M3uEdges.parentDocumentUriFor(Uri.parse("content://x/y")))
    }

    /**
     * TA1: Reads streams of exactly the production cap and cap + 1 bytes through a registered
     *   `ContentResolver` stream.
     * TA2: A 16 MiB playlist file imports; one byte more is refused as too large, over the real
     *   resolver path and not only a plain stream.
     * TA3: Preserves §5.3 "At most 16 MiB + 1 byte is read. A longer file is a typed TOO_LARGE failure".
     */
    @Test
    fun `the bounded reader accepts the cap and refuses cap plus one`() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val shadow = Shadows.shadowOf(resolver)

        val atCap = Uri.parse("content://fake.playlists/at-cap")
        shadow.registerInputStream(atCap, ByteArrayInputStream(ByteArray(M3uLimits.MAX_BYTES)))
        val r1 = M3uEdges.readBounded(resolver, atCap)
        assertEquals(M3uLimits.MAX_BYTES, (r1 as BoundedRead.Bytes).bytes.size)

        val over = Uri.parse("content://fake.playlists/over-cap")
        shadow.registerInputStream(over, ByteArrayInputStream(ByteArray(M3uLimits.MAX_BYTES + 1)))
        assertEquals(BoundedRead.TooLarge, M3uEdges.readBounded(resolver, over))
    }

    /**
     * TA1: Reads a URI no provider answers for.
     * TA2: A file that cannot be opened is reported as unreadable, not as an empty playlist.
     * TA3: Preserves §5.3/§5.6 typed `UNREADABLE` (the adapter never throws into the transfer).
     */
    @Test
    fun `an unopenable uri is Unreadable`() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        assertEquals(BoundedRead.Unreadable, M3uEdges.readBounded(resolver, Uri.parse("content://nobody.home/doc/1")))
    }

    /**
     * TA1: Builds an import source over a document URI under the externalstorage authority, and one
     *   under another authority, and asks each for its mapped directory.
     * TA2: A playlist picked from internal storage follows its relative paths from its own folder; one
     *   picked from an app's private provider is not given an invented folder.
     * TA3: Preserves §5.3 step 4 end to end through the adapter (`uri.authority` + `extractDocumentId`
     *   → `mappedDirectoryFor`); D6.
     */
    @Test
    fun `the import source maps its own directory from the document uri`() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val mapped = M3uEdges.ContentResolverImportSource(
            resolver,
            Uri.parse("$ext/document/primary%3AMusic%2FLists%2Fmix.m3u8"),
        )
        assertEquals("/storage/emulated/0/Music/Lists", mapped.mappedDirectory())
        val other = M3uEdges.ContentResolverImportSource(
            resolver,
            Uri.parse("content://com.android.providers.downloads.documents/document/msf%3A12"),
        )
        assertNull(other.mappedDirectory())
    }

    /**
     * TA1: Clears the platform's extension map under Robolectric and resolves the `.m3u8` MIME at the edge
     *   (it must be the neutral fallback `application/octet-stream`), then registers `audio/x-mpegurl` for
     *   `m3u8` and resolves again (it must be that registered MIME, passed through verbatim).
     * TA2: The file is created under the MIME the platform knows for `.m3u8` when it knows one, or the
     *   neutral fallback when it knows none — never an empty string that a provider would reject.
     * TA3: Preserves §5.4.4 "MIME … resolved at the edge and passed in as a string" (its effect on the
     *   landed name is the device leg's).
     */
    @Test
    fun `the m3u8 MIME is the platform's answer, else the neutral fallback`() {
        val map = Shadows.shadowOf(MimeTypeMap.getSingleton())
        map.clearMappings()
        assertEquals(M3uEdges.FALLBACK_MIME, M3uEdges.m3u8Mime())
        map.addExtensionMimeTypeMapping("m3u8", "audio/x-mpegurl")
        assertEquals("audio/x-mpegurl", M3uEdges.m3u8Mime())
    }
}
