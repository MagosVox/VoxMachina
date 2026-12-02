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

package com.voxmachinaaudio.player.network.library

import android.util.Log
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest

/** Log tag for native-lane witness diagnostics in this mapping file. */
private const val TAG = "NetworkExtensions"

/**
 * Maps a [NetworkTrack] to the engine's [OneFilePlaybackRequest].
 *
 * This is the ONLY mapping site from [NetworkTrack] to [OneFilePlaybackRequest].
 * Execution is deferred to the ViewModel tap handler, which
 * always proceeds to playback: transcoded streams are refused at stream-open.
 *
 * [source] supplies [LibrarySource.friendlyName] which is propagated to
 * [OneFilePlaybackRequest.sourceFriendlyName] so that [SourceMetadataFactory.forHttpStream]
 * can construct `sourceIdentifier = "$friendlyName / $title"`.
 *
 * Scrobble metadata:
 * built via [ScrobbleMetadata.fromDidl] from the track's own
 * fields, which are the best available truth at this tap-time mapping site (no
 * decode has run yet, and the engine never surfaces decoded stream tags back
 * onto the request). Tracks whose fields lack artist or title map to null
 * metadata and remain honestly non-scrobbleable — no placeholder substitution.
 * **The `nativeSongId` producer wire:**
 * [scrobbleMetadataForTrack] additionally passes this track's own [NetworkTrack.id]
 * as [ScrobbleMetadata.fromDidl]'s `nativeSongId` argument whenever [advertised]
 * is [Advertised.SourceFile] (native-lane provenance — Subsonic/Jellyfin/Plex);
 * DLNA ([Advertised.Didl]) and lane-neutral ([Advertised.None]) tracks pass no
 * argument and stay null. This is the ONLY site that produces a
 * non-null [ScrobbleMetadata.nativeSongId] — see that field's own KDoc.
 *
 * Accepts [LibrarySource], the protocol-agnostic interface, for friendlyName
 * plumbing; this mapper only
 * ever reads [LibrarySource.serverId]/[LibrarySource.friendlyName].
 *
 * **DIDL-derivation site:**
 * [mimeType] is the one place [Advertised.Didl.protocolInfo] is unwrapped —
 * via [extractMime] — into the plain string that
 * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]
 * and [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.compare]
 * consume downstream. [Advertised.None] (no lane produces it yet) maps to a
 * null [mimeType] — the engine falls back to extension-based decoder
 * selection, same as any local URI with no MediaStore MIME.
 */
internal fun NetworkTrack.toPlaybackRequest(source: LibrarySource): OneFilePlaybackRequest =
    OneFilePlaybackRequest(
        id = 0L,
        uriString = uri,
        displayName = title,
        artist = artist,
        album = album,
        albumArtUri = albumArtUri,
        mimeType = advertisedMimeType(),
        scrobbleMetadata = scrobbleMetadataForTrack(source.serverId),
        sourceFriendlyName = source.friendlyName,
        sourceServerId = source.serverId,
        durationMs = durationMs,
        serverDeclaredTranscode = advertisedTranscodeDeclared(),
        advertisedBitDepth = advertisedBitDepth(),
        advertisedSamplingRate = advertisedSamplingRate(),
    )

/**
 * Fallback overload for [NetworkTrack.toPlaybackRequest] when the owning
 * [LibrarySource] is no longer available (e.g. source left the network
 * between tap and playback start). Sets [OneFilePlaybackRequest.sourceFriendlyName]
 * to null — the pipeline card source row will render the track title alone.
 *
 * This is an internal safety net; callers should prefer the source-supplying overload.
 *
 * @param serverId Canonical server UUID — not stored on the resulting
 *   request's `sourceFriendlyName` seam (that stays null, this overload's own
 *   purpose), but threaded into [scrobbleMetadataForTrack] so a
 *   fallback-path native track's
 *   [ScrobbleMetadata.sourceServerId] is populated exactly as the
 *   source-supplying overload's is. **Also threaded onto
 *   [OneFilePlaybackRequest.sourceServerId] itself.**
 *   That request-level field, not the
 *   scrobble-metadata field of the same name, is what
 *   [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]
 *   threads to [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open]
 *   as the auth-identity `serverId` that resolves a
 *   [com.voxmachinaaudio.player.network.credential.CredentialProvider].
 *   Without it, a fallback-path request would open unauthenticated
 *   regardless of [serverId]: an enrolled server's stream would answer
 *   with an error or a transcoded envelope that would be misreported as a
 *   transport failure rather than the auth rejection it actually was. This
 *   overload carries parity with the source-supplying overload on both
 *   fields it can populate without a [LibrarySource].
 */
internal fun NetworkTrack.toPlaybackRequest(serverId: String): OneFilePlaybackRequest =
    OneFilePlaybackRequest(
        id = 0L,
        uriString = uri,
        displayName = title,
        artist = artist,
        album = album,
        albumArtUri = albumArtUri,
        mimeType = advertisedMimeType(),
        scrobbleMetadata = scrobbleMetadataForTrack(serverId),
        sourceFriendlyName = null,
        sourceServerId = serverId,
        durationMs = durationMs,
        serverDeclaredTranscode = advertisedTranscodeDeclared(),
        advertisedBitDepth = advertisedBitDepth(),
        advertisedSamplingRate = advertisedSamplingRate(),
    )

/**
 * Unwraps [NetworkTrack.advertised] into the plain MIME string consumed
 * downstream by the engine. [Advertised.Didl]
 * derives via [extractMime] on its `protocolInfo` — byte-identical to the
 * direct `extractMime(selectedResource.protocolInfo)` call.
 * [Advertised.None] (no lane produces it yet) has no MIME evidence to unwrap.
 *
 * **[Advertised.SourceFile] derivation:**
 * always [Advertised.SourceFile.contentType] if present, else
 * [Advertised.SourceFile.suffix] mapped via [mimeFromSourceFileSuffix] — SOURCE-FILE
 * truth only. [Advertised.SourceFile.transcodedContentType]/
 * [Advertised.SourceFile.transcodedSuffix] are DELIBERATELY never consulted here —
 * see [Advertised.SourceFile.transcodeDeclared] KDoc for the full reasoning
 * (substituting the declared-transcode MIME into this single generic
 * byte-witness comparison slot would false-refuse every legitimately
 * transcode-bypassing fetch, which the download-first/raw-fallback
 * discipline is built to produce as the common case). A caller that needs to
 * act on the server's transcode declaration itself (e.g. to refuse BEFORE
 * opening a stream at all) consults [Advertised.SourceFile.transcodeDeclared]
 * directly — that accessor is the exposed seam, not this function's return
 * value. [advertisedTranscodeDeclared] is that seam's own carrier onto
 * [OneFilePlaybackRequest.serverDeclaredTranscode].
 */
private fun NetworkTrack.advertisedMimeType(): String? = when (val a = advertised) {
    is Advertised.Didl -> extractMime(a.protocolInfo)
    is Advertised.SourceFile -> a.contentType ?: a.suffix?.let(::mimeFromSourceFileSuffix)
    Advertised.None -> null
}

/**
 * Surfaces [Advertised.SourceFile.transcodeDeclared] onto
 * [OneFilePlaybackRequest.serverDeclaredTranscode] — the exposed pre-open seam
 * documented on that accessor.
 * [Advertised.Didl] and [Advertised.None] have no catalog-declared-transcode
 * evidence to carry — both map to false, matching [advertisedMimeType]'s
 * exhaustive-but-lane-scoped posture (DLNA produces only [Advertised.Didl],
 * never this variant, so its byte-witness-only refusal path is untouched).
 */
private fun NetworkTrack.advertisedTranscodeDeclared(): Boolean = when (val a = advertised) {
    is Advertised.SourceFile -> a.transcodeDeclared
    is Advertised.Didl, Advertised.None -> false
}

/**
 * Surfaces catalog-attested bit depth onto
 * [OneFilePlaybackRequest.advertisedBitDepth].
 * [Advertised.SourceFile.bitDepth] carries the OpenSubsonic Child claim;
 * [Advertised.Didl.bitDepth] carries the selected `<res>` element's
 * `@bitsPerSample` attribute, which
 * [com.voxmachinaaudio.player.network.content.DidlLiteHandler] parses.
 * Both feed the same numeric contradiction witness
 * ([com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.advertisedFormatContradictsDecoded],
 * resolver Step 6-ter). [Advertised.None] has no catalog evidence and maps to
 * null.
 */
private fun NetworkTrack.advertisedBitDepth(): Int? = when (val a = advertised) {
    is Advertised.SourceFile -> a.bitDepth
    is Advertised.Didl -> a.bitDepth
    Advertised.None -> null
}

/**
 * Surfaces catalog-attested sample rate onto
 * [OneFilePlaybackRequest.advertisedSamplingRate] — companion to
 * [advertisedBitDepth], identical provenance and lane-scoping discipline
 * ([Advertised.Didl.sampleRateHz] is the DIDL `@sampleFrequency` attribute).
 */
private fun NetworkTrack.advertisedSamplingRate(): Int? = when (val a = advertised) {
    is Advertised.SourceFile -> a.samplingRate
    is Advertised.Didl -> a.sampleRateHz
    Advertised.None -> null
}

/**
 * Source-file container extension → MIME map for [Advertised.SourceFile]
 * derivation (native lane MIME coverage beyond the DLNA table). Keys
 * are matched case-insensitively (Subsonic Child `suffix` is observed
 * lowercase in practice but this is defensive, not attested). Unknown
 * suffixes return null — conservative by construction, matching
 * [extractMime]'s malformed-input posture; an unrecognized suffix is honest
 * absence of evidence, not a fabricated guess.
 *
 * Canonical (non-`x-`) forms are used throughout so that
 * [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]'s
 * alias table need not additionally canonicalize suffix-derived values
 * (they are already in canonical form on construction).
 */
private val SOURCE_FILE_SUFFIX_TO_MIME: Map<String, String> = mapOf(
    "flac" to "audio/flac",
    "wav" to "audio/wav",
    "dsf" to "audio/dsf",
    "dff" to "audio/dff",
    "aiff" to "audio/aiff",
    "aif" to "audio/aiff",
    "ape" to "audio/ape",
    "wv" to "audio/wavpack",
    "mp3" to "audio/mpeg",
    "m4a" to "audio/mp4",
    "mp4" to "audio/mp4",
    "ogg" to "audio/ogg",
    "oga" to "audio/ogg",
    "opus" to "audio/opus",
    // Container coverage gaps. A missing suffix left the advertised
    // MIME null, which disarms BOTH witness legs and forces the peek row to "could not verify";
    // filling them lets the open-time witness actually run for these formats.
    //   - aac / wma resolve to MIMEs TranscodingDetector already models (audio/aac, audio/wma
    //     in EXPECTED_CODECS; their x-forms — audio/x-aac, audio/x-ms-wma — are already
    //     canonicalized in MIME_ALIAS_CANONICAL, so a differently-spelled same-format observed
    //     type normalizes equal → Clean, never a false Transcoded).
    //   - dsdiff is the DSDIFF container (alt extension of dff) → audio/dff; compare()'s DSD
    //     short-circuit routes any DSD pair straight to Clean, so this is refusal-proof.
    //   - mpc (Musepack) / tak / shn (Shorten) have NO IANA-registered form; these de-facto
    //     canonicals are paired with x-form aliases in TranscodingDetector.MIME_ALIAS_CANONICAL
    //     so a server's x-spelling of the SAME format normalizes equal. The open-path
    //     octet-stream carve (AndroidPlaybackSourceResolver Step 3-bis) is the safety net: a
    //     server that erases the type to octet-stream reads Unverifiable, never refused.
    "aac" to "audio/aac",
    "wma" to "audio/wma",
    "mpc" to "audio/musepack",
    "tak" to "audio/tak",
    "shn" to "audio/shorten",
    "dsdiff" to "audio/dff",
)

/**
 * Looks up [suffix] (case-insensitive) in [SOURCE_FILE_SUFFIX_TO_MIME].
 * Internal-visible for direct unit coverage of the map without going through
 * the private [advertisedMimeType] derivation.
 */
internal fun mimeFromSourceFileSuffix(suffix: String): String? {
    val mime = SOURCE_FILE_SUFFIX_TO_MIME[suffix.lowercase()]
    if (mime == null && suffix.isNotBlank()) {
        // A native-lane suffix we do not yet map leaves the advertised
        // MIME null, disarming the witness legs so the peek row reads "could not verify" for
        // this track. Log the miss so the table can grow from field evidence — never a
        // fabricated guess. Info-level: the suffix is a file extension, not sensitive.
        Log.i(TAG, "native-lane source suffix not in MIME table: '$suffix' — advertised MIME unresolved")
    }
    return mime
}

/**
 * Every advertised MIME the suffix table can produce, as `(suffix, mime)` pairs.
 * Internal-visible SOLELY so a unit test can walk the real table (not a
 * hand-maintained mirror of it) to guard this file's load-bearing invariant —
 * that every advertised MIME is already in canonical (non-`x-`) form, so
 * [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]
 * never has to canonicalize the advertised side of a comparison (see this
 * map's own KDoc, and `TranscodingDetectorTest`'s two-table-lockstep guard).
 * Follows the same private-map / internal-accessor shape [mimeFromSourceFileSuffix]
 * already established — the map stays private; only this narrow view escapes.
 */
internal fun sourceFileSuffixMimeEntries(): List<Pair<String, String>> =
    SOURCE_FILE_SUFFIX_TO_MIME.map { it.key to it.value }

/**
 * Single derivation of a network track's [ScrobbleMetadata] — shared by both
 * [toPlaybackRequest] overloads so the two mapping expressions cannot drift.
 * Delegates admission (blank artist/title → null) and duration-absent handling
 * (null → 0L → tracker's 4-minute arm) to [ScrobbleMetadata.fromDidl].
 *
 * **`nativeSongId` producer wire.** Passes
 * this track's [id] through as [ScrobbleMetadata.fromDidl]'s `nativeSongId`
 * argument iff [advertised] is [Advertised.SourceFile] — the native-lane
 * provenance marker (Subsonic/Jellyfin/Plex directory listings). [id] here is
 * the server-native catalog object id from the DIRECTORY listing (this
 * class's own `id` field, never decoder output) — exactly the value
 * [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTarget]
 * and [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPass.submitSubsonic]
 * need for `scrobble.view`'s `id` parameter. [Advertised.Didl] (DLNA) and
 * [Advertised.None] (no lane-neutral provenance) pass no `nativeSongId`
 * argument and so stay null: DLNA content object ids are not
 * Subsonic-shaped catalog ids and must never be misrepresented as one.
 *
 * **`sourceServerId`.** Gated
 * IDENTICALLY to `nativeSongId` — [sourceServerId] is passed through only
 * when [advertised] is [Advertised.SourceFile], so the two fields are always
 * both-null or both-populated together. See [ScrobbleMetadata.sourceServerId]'s
 * own KDoc for why: a [SubsonicScrobbleTarget][com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTarget]
 * needs it to scope its `isInterested` gate to its own server.
 *
 * **`mbid`.** Gated
 * IDENTICALLY to `nativeSongId`/`sourceServerId` — [NetworkTrack.mbid] is
 * passed through only when [advertised] is [Advertised.SourceFile], the same
 * native-lane provenance gate every other field on this call already uses.
 * See [ScrobbleMetadata.fromDidl]'s own `@param mbid` KDoc for the
 * admissibility discipline (directory-listing provenance).
 */
private fun NetworkTrack.scrobbleMetadataForTrack(sourceServerId: String?): ScrobbleMetadata? =
    ScrobbleMetadata.fromDidl(
        title = title,
        artist = artist,
        album = album,
        durationMs = durationMs,
        nativeSongId = if (advertised is Advertised.SourceFile) id else null,
        sourceServerId = if (advertised is Advertised.SourceFile) sourceServerId else null,
        mbid = if (advertised is Advertised.SourceFile) mbid else null,
    )

/**
 * Extracts the MIME type from a DLNA `protocolInfo` string.
 *
 * The `protocolInfo` format is `protocol:network:contentFormat:additionalInfo`
 * (e.g. `"http-get:*:audio/flac:DLNA.ORG_CI=0"`). The MIME type occupies index 2
 * (zero-based). Returns null if the string has fewer than 3 colon-separated segments
 * or the segment at index 2 is empty (malformed server response).
 *
 * @param protocolInfo Full DLNA protocolInfo string from [DIDLResource.protocolInfo].
 * @return MIME type string (e.g. `"audio/flac"`) or null.
 */
internal fun extractMime(protocolInfo: String): String? =
    protocolInfo.split(":").getOrNull(2)?.takeIf { it.isNotEmpty() }
