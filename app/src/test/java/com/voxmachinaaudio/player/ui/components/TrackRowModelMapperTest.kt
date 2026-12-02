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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.data.AlbumFidelity
import com.voxmachinaaudio.player.data.FidelityChevron
import com.voxmachinaaudio.player.data.FidelityTier
import com.voxmachinaaudio.player.data.FidelityValue
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.network.library.Advertised
import com.voxmachinaaudio.player.network.library.NetworkTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-mapper pins — Rite of the Mirrored Hand, Gate 2 (network browse UI/UX
 * parity to the LOCAL canon). [Song.toTrackRowModel] and
 * [NetworkTrack.toTrackRowModel] are the two PURE, source-specific mappers onto
 * the shared [TrackRowModel] that [TrackRow] renders from; this suite pins
 * their field mapping AND — the point of the campaign — that each mapper
 * populates ONLY its own source's optional slots, leaving the other source's
 * slots at the "absent" default. A future edit that leaks a local-only slot
 * (selection tint, fidelity stamp, format tag) onto the network mapper, or
 * drops the network-only lane-indicator slot, fails this suite before it
 * reaches a device.
 *
 * TA1/TA2/TA3 blocks per Doctrine/test_attestation_charter.md §7.
 */
class TrackRowModelMapperTest {

    private fun makeSong(
        artist: String = "Real Artist",
        durationMs: Long = 200_000L,
        albumArtUri: String? = "content://art/1",
    ): Song = Song(
        id = 1L,
        title = "Song Title",
        artist = artist,
        album = "Song Album",
        albumId = 1L,
        durationMs = durationMs,
        uri = "content://media/external/audio/media/1",
        albumArtUri = albumArtUri,
        folderPath = "/storage/emulated/0/Music",
        dateAdded = 0L,
    )

    private fun makeTrack(
        artist: String? = "Real Artist",
        album: String? = "Track Album",
        durationMs: Long? = 240_000L,
        albumArtUri: String? = "http://server/art.jpg",
    ): NetworkTrack = NetworkTrack(
        serverId = "server-1",
        id = "item-1",
        uri = "http://server/track.flac",
        title = "Track Title",
        artist = artist,
        album = album,
        albumArtUri = albumArtUri,
        durationMs = durationMs,
        advertised = Advertised.Didl(
            protocolInfo = "http-get:*:audio/flac:DLNA.ORG_CI=0",
            allResourcesTranscoded = false,
        ),
    )

    private val sampleFidelity = AlbumFidelity(
        value = FidelityValue.Lossless(bitDepth = 24, sampleRateHz = 96000),
        tier = FidelityTier.HIRES_OR_DSD,
        chevron = FidelityChevron.BOTH,
    )

    // ---- Song.toTrackRowModel ----

    /**
     * TA1 (what tested): [Song.toTrackRowModel] maps title/artistLine/album/
     *   durationMs/albumArtUri/isPlaying straight from the [Song] fields and the
     *   [isPlaying] argument; `album` is carried as `null` (the LOCAL canon
     *   secondary line is artist-only, never a joined "artist — album" — see
     *   [TrackRowModel] KDoc), even though [Song.album] itself is non-null.
     * TA2 (user-observable): a Library-tab row shows the song's title, artist,
     *   and duration exactly as before the Gate 2 refactor.
     * TA3 (semantics): [SongItem]'s pre-Gate-2 inline field derivation,
     *   preserved verbatim through the mapper extraction.
     */
    @Test
    fun `Song toTrackRowModel maps shared fields, album not carried into a joined line`() {
        val song = makeSong()
        val model = song.toTrackRowModel(isPlaying = true)

        assertEquals(song.uri, model.key)
        assertEquals(song.title, model.title)
        assertEquals(song.artist, model.artistLine)
        assertEquals(song.durationMs, model.durationMs)
        assertEquals(song.albumArtUri, model.albumArtUri)
        assertTrue(model.isPlaying)
        // The canon secondary line is artist-only; album is not folded into it.
        assertNull(model.album)
    }

    /**
     * TA1: the `"<unknown>"` sentinel (Room's null-artist convention) maps to
     *   the display string "Unknown Artist" AND sets [TrackRowModel.artistIsUnknown]
     *   so [TrackRow] renders it in italic — the exact pre-Gate-2 [SongItem]
     *   inline rule (`song.artist == "<unknown>"`), now centralized in the mapper.
     * TA2: a song with no tagged artist shows "Unknown Artist" in italic, same as
     *   before the refactor — no user-visible regression from centralizing the rule.
     * TA3: preserves the exact sentinel-to-display mapping SongItem always applied.
     */
    @Test
    fun `Song toTrackRowModel maps the unknown-artist sentinel to Unknown Artist, italic`() {
        val model = makeSong(artist = "<unknown>").toTrackRowModel(isPlaying = false)
        assertEquals("Unknown Artist", model.artistLine)
        assertTrue(model.artistIsUnknown)
    }

    /**
     * TA1: a real, tagged artist string maps straight through to
     *   [TrackRowModel.artistLine] and [TrackRowModel.artistIsUnknown] stays
     *   `false` — the unknown-marking rule does NOT fire on ordinary tagged data.
     * TA2: a song with a genuine artist name shows that name plainly in the
     *   row's secondary line — never "Unknown Artist", never rendered italic.
     * TA3: the negative-space guard on the sentinel rule above — the
     *   `"<unknown>"` mapping fires ONLY on the sentinel itself and never
     *   over-marks a real, tagged artist as unknown.
     */
    @Test
    fun `Song toTrackRowModel with a real artist is not marked unknown`() {
        val model = makeSong(artist = "Real Artist").toTrackRowModel(isPlaying = false)
        assertEquals("Real Artist", model.artistLine)
        assertFalse(model.artistIsUnknown)
    }

    /**
     * TA1: [Song.toTrackRowModel] threads [isSelected]/[trackFidelity]/[formatTag]
     *   straight from the caller (the LOCAL-only optional slots) and NEVER sets
     *   [TrackRowModel.showNetworkLaneIndicator] — local rows carry no network
     *   lane-provenance glyph.
     * TA2: passing a selection state, a fidelity stamp, and a DSD format tag to
     *   [SongItem] renders the selection tint, the stamp, and the tag exactly as
     *   before Gate 2; the row never grows a stray "NET" glyph.
     * TA3: preserves the local-only slot wall named in the Rite of the Mirrored
     *   Hand campaign doc — these are catalog concepts the network mapper never
     *   populates (see the sibling network-mapper test below).
     */
    @Test
    fun `Song toTrackRowModel carries local-only slots and never sets the network lane indicator`() {
        val model = makeSong().toTrackRowModel(
            isPlaying = false,
            isSelected = true,
            trackFidelity = sampleFidelity,
            formatTag = "DSD",
        )
        assertTrue(model.isSelected)
        assertEquals(sampleFidelity, model.trackFidelity)
        assertEquals("DSD", model.formatTag)
        assertFalse(model.showNetworkLaneIndicator)
    }

    @Test
    fun `Song toTrackRowModel defaults local-only slots to absent`() {
        val model = makeSong().toTrackRowModel(isPlaying = false)
        assertFalse(model.isSelected)
        assertNull(model.trackFidelity)
        assertNull(model.formatTag)
    }

    // ---- NetworkTrack.toTrackRowModel ----

    /**
     * TA1: [NetworkTrack.toTrackRowModel] maps title/artistLine/durationMs/
     *   albumArtUri/isPlaying from the [NetworkTrack] fields, carries `album`
     *   on the model (unlike the pre-Gate-2 `"artist — album"` joined line,
     *   which is RETIRED), and ALWAYS sets [TrackRowModel.showNetworkLaneIndicator]
     *   — every network row keeps its lane-provenance glyph.
     * TA2 (user-observable): a network browse track row shows title, artist
     *   (alone, not joined with the album), duration, and the "NET" glyph —
     *   the Gate 2 visual-delta convergence plus the preserved lane marker.
     * TA3: implements the Gate 2 VISUAL DELTA (secondary line: artist alone,
     *   matching the local canon) while preserving the deliberate lane-glyph
     *   marker (campaign doc: NOT converged toward local).
     */
    @Test
    fun `NetworkTrack toTrackRowModel maps shared fields and always sets the lane indicator`() {
        val track = makeTrack()
        val model = track.toTrackRowModel(isPlaying = true)

        assertEquals("${track.serverId}:${track.id}", model.key)
        assertEquals(track.title, model.title)
        assertEquals(track.artist, model.artistLine)
        assertEquals(track.album, model.album)
        assertEquals(track.durationMs, model.durationMs)
        assertEquals(track.albumArtUri, model.albumArtUri)
        assertTrue(model.isPlaying)
        assertTrue(model.showNetworkLaneIndicator)
    }

    /**
     * TA1: a `null` [NetworkTrack.artist] (network's own honest-absence signal —
     *   it has no `"<unknown>"` sentinel) maps to "Unknown Artist" and sets
     *   [TrackRowModel.artistIsUnknown] — adopting the LOCAL canon's *treatment*
     *   of an unknown artist (italic "Unknown Artist") without inventing a
     *   sentinel network never had.
     * TA2: a network track with no server-reported artist shows "Unknown Artist"
     *   in italic, matching how the local library already renders an untagged
     *   track — the Gate 2 parity goal.
     * TA3: Gate 2 VISUAL DELTA — network adopts the local unknown-artist
     *   treatment via its own null-check, not a borrowed string sentinel.
     */
    @Test
    fun `NetworkTrack toTrackRowModel maps null artist to Unknown Artist, italic`() {
        val model = makeTrack(artist = null).toTrackRowModel(isPlaying = false)
        assertEquals("Unknown Artist", model.artistLine)
        assertTrue(model.artistIsUnknown)
    }

    /**
     * TA1: a real, server-reported artist string maps straight through to
     *   [TrackRowModel.artistLine] and [TrackRowModel.artistIsUnknown] stays
     *   `false` — the unknown-marking rule does NOT fire on ordinary reported data.
     * TA2: a network track with a genuine server-reported artist name shows
     *   that name plainly in the row's secondary line — never "Unknown Artist",
     *   never rendered italic.
     * TA3: the negative-space guard on the null-artist rule above — the
     *   null-to-"Unknown Artist" mapping fires ONLY on a `null` artist and
     *   never over-marks a real, reported artist as unknown.
     */
    @Test
    fun `NetworkTrack toTrackRowModel with a real artist is not marked unknown`() {
        val model = makeTrack(artist = "Real Artist").toTrackRowModel(isPlaying = false)
        assertEquals("Real Artist", model.artistLine)
        assertFalse(model.artistIsUnknown)
    }

    /**
     * TA1: [NetworkTrack.toTrackRowModel] NEVER sets [TrackRowModel.isSelected],
     *   [TrackRowModel.trackFidelity], or [TrackRowModel.formatTag] — the
     *   songId=0L context-gesture wall (no selection, no per-track fidelity
     *   witness, no DSD format tag on network rows).
     * TA2: a network browse row never shows a selection tint, a fidelity
     *   stamp, or a format tag, regardless of what the underlying track data
     *   looks like — these are local-catalog-only affordances.
     * TA3: preserves the deliberate local-only-slot wall named in the Rite of
     *   the Mirrored Hand campaign doc.
     */
    @Test
    fun `NetworkTrack toTrackRowModel never sets local-only slots`() {
        val model = makeTrack().toTrackRowModel(isPlaying = false)
        assertFalse(model.isSelected)
        assertNull(model.trackFidelity)
        assertNull(model.formatTag)
    }

    /**
     * TA1: a `null` [NetworkTrack.durationMs] maps to a `null`
     *   [TrackRowModel.durationMs] — [TrackRow] renders no duration text (not
     *   a fabricated placeholder) when the source never populated it.
     * TA2: a network track whose server never reported a duration shows no
     *   duration text, rather than a misleading "0:00" or "--:--".
     * TA3: charter honest-absence discipline — never fabricate a value the
     *   source didn't provide.
     */
    @Test
    fun `NetworkTrack toTrackRowModel with null durationMs maps to null (no fabricated duration)`() {
        val model = makeTrack(durationMs = null).toTrackRowModel(isPlaying = false)
        assertNull(model.durationMs)
    }

    /**
     * TA1: `isPlaying` on both mappers is a pure pass-through of the caller's
     *   argument — the mapper does no URI comparison itself. The comparison
     *   (`track.uri == currentPlayingUri` / `song.uri == currentPlayingUri`)
     *   lives at the call site (ContentDirectoryBrowseScreen / LibraryScreen),
     *   which is what threads the SAME live `currentPlayingUri` value to both.
     * TA2: whichever row (local or network) matches the live now-playing URI
     *   shows the 3dp accent border + accent title color; all others do not.
     * TA3: Gate 2 requirement — "thread the same live value" — pinned here as
     *   the mapper's contract: it trusts the caller's isPlaying, it does not
     *   re-derive it.
     */
    @Test
    fun `isPlaying is a pure pass-through for both mappers`() {
        assertFalse(makeSong().toTrackRowModel(isPlaying = false).isPlaying)
        assertTrue(makeSong().toTrackRowModel(isPlaying = true).isPlaying)
        assertFalse(makeTrack().toTrackRowModel(isPlaying = false).isPlaying)
        assertTrue(makeTrack().toTrackRowModel(isPlaying = true).isPlaying)
    }
}
