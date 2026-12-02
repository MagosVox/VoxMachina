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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.audio.diagnostics.LibraryResolutionDiagnostics
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleMetadata

/**
 * Immutable user intent to play one audio file.
 *
 * Pure Kotlin data — no Android framework types. The [uriString] is the
 * string form of the content URI; resolution to a real Android [android.net.Uri]
 * is pushed to the [PlaybackSourceResolver] at the Android edge.
 */
data class OneFilePlaybackRequest(
    /** MediaStore row ID. Stable identity for carousel keying. Default 0 for non-library callers. */
    val id: Long = 0,
    val uriString: String,
    val displayName: String,
    /** Artist name for UI display. Pure Kotlin string — no Android types (§I.6). */
    val artist: String? = null,
    /** Album name for UI display. */
    val album: String? = null,
    /** Album art content URI as string. Resolved by UI layer via Coil or AlbumArtExtractor. */
    val albumArtUri: String? = null,
    /**
     * MIME type from MediaStore (e.g., "audio/flac", "audio/mpeg").
     * Used for decoder selection in integer drain-swap path where the orchestrator's
     * current-track metadata is unavailable. Null for non-MediaStore URIs — falls
     * back to extension-based selection.
     */
    val mimeType: String? = null,
    /**
     * Scrobble attestation metadata. Constructed at request-construction time —
     * from the Song object for library tracks (queue-push time) and from DIDL-Lite
     * fields for network tracks ([ScrobbleMetadata.fromDidl] at the tap-time
     * mapping site). Null for the file
     * picker and for network tracks whose DIDL lacks artist or title. The scrobble
     * orchestrator discards sessions with null metadata immediately — no tracker
     * is armed.
     */
    val scrobbleMetadata: ScrobbleMetadata? = null,
    /**
     * Optional diagnostic carrier for graceful-fallback library resolution.
     * Populated by the ViewModel-layer resolver when the original songId was
     * dead and a surviving sibling within the logical group was substituted.
     * Forwarded verbatim (including null) by the engine into the published
     * [com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics]
     * snapshot at session-build time. Static tier per `diag.T1`.
     */
    val libraryResolution: LibraryResolutionDiagnostics? = null,
    /**
     * Human-readable server label for network sessions. Carries the UPnP [friendlyName]
     * of the originating [com.voxmachinaaudio.player.network.library.NetworkLibrarySource]
     * so that [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory.forHttpStream]
     * can construct `sourceIdentifier = "$sourceFriendlyName / $displayName"`.
     *
     * Nullable with a null default: all local-file construction sites compile unchanged.
     * Not a stable key — display label only. Duplicate track titles from the same server
     * will produce identical sourceIdentifiers, which is acceptable for a display field.
     */
    val sourceFriendlyName: String? = null,
    /**
     * Canonical server UUID for network sessions. Carries [DiscoveredDevice.uuid] /
     * [NetworkLibrarySource.serverId] from library-tap time through to engine-open time.
     *
     * This is the authoritative server-identity key: consumers
     * key on this UUID, never on the HTTP URI authority (a host:port string that does
     * not survive server restarts or match the discovery identity). Current consumers:
     * the download path ([DownloadCoordinator] dedup/cancel, [ServerFolderStore]
     * folder mapping, [DownloadErrorBridge] damping) and the network-playback session
     * guard.
     *
     * Nullable with a null default: all local-file construction sites compile unchanged.
     * Non-null for every [NetworkTrack]-originated request.
     */
    val sourceServerId: String? = null,
    /**
     * Pre-decoder duration hint from the source library (DIDL `@duration` for network
     * tracks; null for local-file paths which compute duration from decoder truth).
     *
     * **Hint-only — not authoritative.** charter.§I.1 (decoder truth supersedes framework
     * estimate) applies: the orchestrator MUST prefer FFmpeg's `totalFrames`-derived
     * duration when available. This field is consulted only as a defensive fallback
     * for the unusual case where the decoder cannot determine duration (e.g. truncated
     * stream metadata, server emits a chunk-encoded body without container duration).
     *
     * Local-file callers leave this null; their duration is computed in
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator.buildPipeline]
     * from the actual decoder, or, when the FFmpeg decoder states none (a raw TrueHD or MLP
     * stream, or a raw DTS-HD Master Audio or High Resolution stream), from the library's stored
     * length on [scrobbleMetadata], which is shown and seeds the seek bar but never bounds content
     */
    val durationMs: Long? = null,
    /**
     * True when the originating server's catalog response DECLARED a
     * player-profile transcode is configured for this track — surfaced
     * from [com.voxmachinaaudio.player.network.library.Advertised.SourceFile.transcodeDeclared]
     * by the mapping site ([com.voxmachinaaudio.player.network.library.NetworkTrack.toPlaybackRequest]).
     * Always false for local-file/DLNA-DIDL/[com.voxmachinaaudio.player.network.library.Advertised.None]
     * origins — no lane other than a catalog-directory lane (Subsonic and
     * future kin) produces this evidence.
     *
     * **Consumed at [OneFilePlaybackOrchestrator.probe]'s HTTP dispatch, BEFORE
     * [PlaybackSourceResolver.openNetworkPipeline] is called:** true refuses the
     * track typed, pre-open — no HTTP request is issued. This is the ONLY consumer; the field does not otherwise flow
     * through the engine.
     *
     * **Scope — the HONEST-declaration case only.** A server that declares no
     * transcode here but transcodes anyway is a LYING server; this flag stays
     * false for it and the existing post-open byte-witness machinery
     * ([AndroidPlaybackSourceResolver.openNetworkPipeline] Steps 3/5/6-bis,
     * [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector])
     * remains untouched and is the sole arbiter of that case — this field never
     * substitutes for it, per the charter §XI cl.1 rule, stated here as:
     * "a byte-witness mismatch is REFUSED TYPED at open — never played under a
     * downgraded classification."
     */
    val serverDeclaredTranscode: Boolean = false,
    /**
     * Catalog-claimed source bit depth / sample rate (Hz) — surfaced from
     * [com.voxmachinaaudio.player.network.library.Advertised.SourceFile.bitDepth]/
     * [com.voxmachinaaudio.player.network.library.Advertised.SourceFile.samplingRate]
     * (OpenSubsonic Child extension fields) or from
     * [com.voxmachinaaudio.player.network.library.Advertised.Didl.bitDepth]/
     * [com.voxmachinaaudio.player.network.library.Advertised.Didl.sampleRateHz]
     * (the selected DLNA `<res>` element's `@bitsPerSample`/`@sampleFrequency`
     * attributes) by the mapping site
     * ([com.voxmachinaaudio.player.network.library.NetworkTrack.toPlaybackRequest]).
     * Null for local-file/[com.voxmachinaaudio.player.network.library.Advertised.None]
     * origins and wherever the serving catalog does not attest the value.
     *
     * **Consumed at [AndroidPlaybackSourceResolver.openNetworkPipeline]'s
     * post-decode Step 6-ter, ALONGSIDE Step 6-bis's codec-identity check —
     * never a substitute for it.** A mismatch against decoder truth
     * ([com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.advertisedFormatContradictsDecoded])
     * is refused typed exactly as a codec contradiction is
     * ([ProbeFailureReason.TranscodingRejected]) — never a silent downgrade
     * and never, on its own, a claim of BIT_PERFECT purity (the
     * byte/header witness remains the sole arbiter of that claim; these
     * fields only ever ADD a contradiction trigger).
     */
    val advertisedBitDepth: Int? = null,
    val advertisedSamplingRate: Int? = null,
) {
    /**
     * Stable Compose keying identity for this track.
     *
     * [uriString] is unique for every distinct track regardless of origin:
     * - Local tracks: `content://media/...` rows differ per file.
     * - Network tracks: HTTP URI supplied by the server's DIDL `<res>` element.
     *
     * Unlike [id], which is 0L for all network tracks (no MediaStore row),
     * [trackKey] is collision-free across network → network transitions.
     * Use this wherever Compose `remember(key)` or animation state is keyed
     * on track identity. Do NOT key on [id] for that purpose.
     */
    val trackKey: String get() = uriString

    /**
     * Long-typed seed for the [BitPerfectBadge] dissolve animation.
     *
     * The badge's deterministic RNG uses [Long] arithmetic (xor + ushr). This
     * property derives a Long from [trackKey]'s hash so that:
     * - The badge resets and replays its dissolve on every track change.
     * - The dissolve texture is unique per track (different URIs → different seeds).
     * - Local tracks with large [id] values and network tracks with [id]=0 both
     *   produce distinct, well-distributed seeds.
     *
     * Collision probability: negligible for playlist sizes. Two tracks with the
     * same 32-bit `hashCode` would share the same dissolve pattern — not a
     * correctness issue, just a cosmetic coincidence.
     */
    val badgeKey: Long get() = uriString.hashCode().toLong()
}
