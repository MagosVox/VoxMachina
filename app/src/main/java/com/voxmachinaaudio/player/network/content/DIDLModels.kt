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

package com.voxmachinaaudio.player.network.content

/**
 * Represents a UPnP ContentDirectory container (artist, album, or folder).
 *
 * Containers are navigable nodes in the ContentDirectory hierarchy; they hold
 * child containers and/or items. [childCount] is advisory and may be null if
 * the server did not advertise it.
 *
 * @property id ContentDirectory object ID for this container.
 * @property parentId Object ID of the parent container (`"-1"` for the root).
 * @property title Human-readable container title from `dc:title`.
 * @property childCount Advisory number of direct children, or null if not
 *   advertised by the server.
 */
public data class DIDLContainer(
    val id: String,
    val parentId: String,
    val title: String,
    val childCount: Int?,
)

/**
 * Represents a UPnP ContentDirectory item (a playable track).
 *
 * Every item carries at least one [DIDLResource] with a non-null URI.
 * Items with zero surviving resources after DTCP-IP filtering and
 * URI validation are dropped at parse time and never appear in [BrowseResult.items].
 *
 * @property id ContentDirectory object ID for this item.
 * @property parentId Object ID of the parent container.
 * @property title Track title from `dc:title`.
 * @property artist Artist from `upnp:artist` or `dc:creator`, or null.
 * @property album Album from `upnp:album`, or null.
 * @property albumArtUri URI of cover art from `upnp:albumArtURI`, or null.
 * @property resources All surviving `<res>` elements. Non-empty by invariant.
 * @property allResourcesTranscoded True if every `<res>` has `DLNA.ORG_CI=1`
 *   (i.e. all resources are server-transcoded). Descriptive DIDL evidence only: transcoded streams are refused
 *   absolutely at stream-open by the HTTP-evidence comparator, not admitted through any
 *   opt-in tier.
 *   False means at least one CI=0 (non-transcoded) resource exists.
 */
public data class DIDLItem(
    val id: String,
    val parentId: String,
    val title: String,
    val artist: String?,
    val album: String?,
    val albumArtUri: String?,
    val resources: List<DIDLResource>,
    val allResourcesTranscoded: Boolean,
)

/**
 * Represents one `<res>` element within a [DIDLItem].
 *
 * All resource fields sourced from DIDL-Lite attributes; unknown values are null
 * (never fabricated — `charter.A1` / `diag.P4`). [uri] is non-nullable: resources
 * with missing or empty URI text are filtered out before this type is constructed.
 *
 * [protocolInfo] carries the full `protocol:network:mime:extra` string from the
 * `@protocolInfo` attribute, which is parsed elsewhere for `DLNA.ORG_CI` and
 * `DLNA.ORG_FLAGS` inspection.
 *
 * @property uri Absolute HTTP(S) URI for the resource stream. Non-null by invariant.
 * @property protocolInfo Full DLNA `protocolInfo` string (e.g.
 *   `"http-get:*:audio/flac:DLNA.ORG_PN=FLAC;DLNA.ORG_OP=01;DLNA.ORG_CI=0"`).
 * @property durationMs Track duration in milliseconds from `@duration` attribute
 *   (`"HH:MM:SS.mmm"` format parsed to ms), or null.
 * @property sizeBytes Resource size in bytes from `@size`, or null.
 * @property sampleRateHz Sample rate in Hz from `@sampleFrequency`, or null.
 * @property bitDepth Bits per sample from `@bitsPerSample`, or null.
 * @property channelCount Number of audio channels from `@nrAudioChannels`, or null.
 * @property bitrateKbps Bitrate in kbps from `@bitrate` (which is in bytes/s per
 *   DIDL-Lite spec; converted to kbps on parse), or null.
 */
public data class DIDLResource(
    val uri: String,
    val protocolInfo: String,
    val durationMs: Long?,
    val sizeBytes: Long?,
    val sampleRateHz: Int?,
    val bitDepth: Int?,
    val channelCount: Int?,
    val bitrateKbps: Int?,
)

/**
 * Result of a single ContentDirectory `Browse` action call.
 *
 * [totalMatches] is normalized: if the server returns a negative value
 * (server-side advisory for "unknown total"), it is stored as [Int.MAX_VALUE].
 * Callers must not rely on [totalMatches] for termination; use
 * `numberReturned < requestedCount` as the primary pagination stop condition.
 *
 * @property items Track items found in this page.
 * @property containers Child containers found in this page.
 * @property totalMatches Total matching objects on the server for this container
 *   (advisory; may be [Int.MAX_VALUE] when unknown).
 * @property numberReturned Actual number of objects returned in this page.
 *   Pagination stop condition: `numberReturned < requestedCount`.
 */
public data class BrowseResult(
    val items: List<DIDLItem>,
    val containers: List<DIDLContainer>,
    val totalMatches: Int,
    val numberReturned: Int,
)
