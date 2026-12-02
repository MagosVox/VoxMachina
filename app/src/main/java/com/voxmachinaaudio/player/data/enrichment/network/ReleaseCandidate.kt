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

package com.voxmachinaaudio.player.data.enrichment.network

/**
 * One release-scoped candidate from a MusicBrainz recording lookup.
 *
 * **Surface candidates, assert nothing.** When a recording returns multiple
 * candidates, the only lawful move is to surface them and assert nothing.
 * One [MusicBrainzRecordingResult.Resolved] recording may carry MANY
 * [ReleaseCandidate]s — every release MusicBrainz's `releases[]` array
 * returned for the resolved recording, in RESPONSE ORDER ([rank]). This
 * class deliberately carries NO computed "best match" score — ranking a
 * candidate set would itself be an auto-pick.
 *
 * **Release-scoped, not recording-scoped** — [fetchedAlbum]/[fetchedAlbumArtist]/[fetchedYear]
 * vary per edition/release; the recording's own `title`/`artist-credit` stay
 * on [MusicBrainzRecordingResult.Resolved.fetchedTitle]/`fetchedArtist`,
 * invariant across every candidate in this list.
 *
 * [artLocator] is null at parse time — the parser is a pure
 * network+classifier layer with no art-sealing of its own; a later pass
 * eager-seals candidate art into this field.
 */
data class ReleaseCandidate(
    /** MusicBrainz's release id for this candidate — never blank (a
     *  candidate with no parseable `id` is dropped during parsing, never
     *  represented as a [ReleaseCandidate] with a blank id). */
    val releaseMbid: String,
    /** This release's own `title` — the album name. Null on an honest
     *  absence (MusicBrainz returned no `title` for this release). */
    val fetchedAlbum: String?,
    /** This release's `artist-credit`, joined into one display string;
     *  falls back to the recording's own artist-credit when this release
     *  carries none of its own (mirrors
     *  [MusicBrainzRecordingResult.Resolved.fetchedAlbumArtist]'s own
     *  fallback rule). */
    val fetchedAlbumArtist: String?,
    /** The first 4 (digit-only) characters of this release's `date`. Null
     *  on an honest absence or a malformed date — never a lossy `Int`
     *  parse. */
    val fetchedYear: String?,
    /** This release's PARENT release-group id (`release-group.id` on the
     *  same `releases[]` entry — present because [MusicBrainzApiClient]'s
     *  `inc` already requests `release-groups`, so carrying it spends no
     *  additional wire budget). Null on an honest absence (no
     *  `release-group` object, or no parseable `id` within it) — never a
     *  fabricated placeholder. The ART stage
     *  ([EnrichmentFetchPass.processArtStage]) uses this as the
     *  release→release-group art fallback key when a release genuinely
     *  carries no front cover of its own but its release-group does. */
    val releaseGroupMbid: String? = null,
    /** Local-file art path once sealed — always null out of the parser;
     *  populated by the art-sealing pass. */
    val artLocator: String? = null,
    /** This candidate's 0-based position in MusicBrainz's own
     *  `releases[]` response order — NOT a computed quality/relevance
     *  score (class KDoc: no ranking). Preserved purely so the UI can
     *  render candidates in the order MusicBrainz itself
     *  returned them, deterministically. */
    val rank: Int,
    /**
     * **The release-grain fields.** Parsed
     * from the SAME single `+media`-extended recording call as every other
     * field on this class — no second request (reuses the
     * existing shared fetch mechanism).
     *
     * [fetchedDiscNumber]/[fetchedTrackNumber]/[fetchedMediaFormat] are
     * **confident-match-gated** —
     * [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient]'s
     * per-release track walk aggregates every `media[].tracks[]` entry MB's
     * own server-side pre-filter attached to this candidate's release for
     * THIS recording; all three are non-null together only when that
     * aggregate is EXACTLY 1 (never `tracks[0]` on a 0- or >1-count release —
     * that class's own `resolveConfidentTrackPosition` KDoc). All three null
     * together on a 0- or ambiguous->1 match, an honest absence/non-
     * confidence, never a guessed position.
     */
    val fetchedDiscNumber: Int? = null,
    /** See [fetchedDiscNumber]'s own KDoc — confident-match-gated together. */
    val fetchedTrackNumber: Int? = null,
    /** See [fetchedDiscNumber]'s own KDoc — confident-match-gated together;
     *  this candidate release's matched media's own `format` (e.g. `"CD"`,
     *  `"Vinyl"`). */
    val fetchedMediaFormat: String? = null,
    /**
     * This release's own `barcode` — FREE (already present in the response
     * body the recording call's pre-existing `inc` already fetches; no
     * confident-match gating, unlike [fetchedDiscNumber] — a release's
     * barcode is a property of the RELEASE itself, not of a matched track).
     * Null on an honest absence.
     */
    val fetchedBarcode: String? = null,
    /** This release's own `country` — FREE, same posture as [fetchedBarcode].
     *  Null on an honest absence. */
    val fetchedCountry: String? = null,
    /**
     * This release's own FULL `date` string — FREE, same posture as
     * [fetchedBarcode]. **Reuses the exact same `date` string
     * [fetchedYear] itself reads, un-truncated** — a MusicBrainz date
     * may be partial (`"1991"`, `"1991-09"`, `"1991-09-10"`); [fetchedYear]
     * takes only the leading 4 digits, this field carries the whole string
     * verbatim. Null on an honest absence.
     */
    val fetchedReleaseDate: String? = null,
)
