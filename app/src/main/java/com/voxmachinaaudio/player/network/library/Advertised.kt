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

/**
 * Provenance-typed advertised-format evidence for a [NetworkTrack].
 *
 * A [NetworkTrack] is lane-neutral:
 * its top-level fields carry only what the UI and engine
 * layers actually read (title, artist, album, art, uri, duration). What the
 * originating server's catalog protocol CLAIMS about the resource's format
 * — evidence [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]
 * later audits against decoder truth — is provenance-specific and lives
 * here, tagged by the protocol that produced it.
 *
 * **Why a sealed hierarchy and not a single nullable string:** a future
 * native-lane server (Subsonic/Jellyfin/Plex) will
 * advertise format evidence in its own shape (a JSON `contentType` field,
 * not a DLNA `protocolInfo` string). Collapsing today's DIDL evidence into
 * an untyped string would force that future lane to either fabricate a
 * DIDL-shaped value it does not have, or silently overload the field's
 * meaning. The sealed hierarchy existing — with exactly one concrete
 * variant today IS the seam; no
 * Subsonic/Jellyfin/Plex variant is built until that lane exists to justify
 * its shape.
 *
 * [None] is the honest-absence variant: a lane with no advertised-format
 * evidence at all (nothing to compare against decoder truth). No current
 * lane produces it — [NetworkLibrarySource] (DLNA/UPnP) always produces
 * [Didl] — but consumers (e.g. [NetworkTrack.toPlaybackRequest]) must
 * handle it so the type stays exhaustively lawful the day a second lane
 * lands.
 */
public sealed interface Advertised {

    /**
     * DLNA/UPnP ContentDirectory advertised-format evidence.
     *
     * @property protocolInfo The full DIDL-Lite `<res>` element's
     *   `@protocolInfo` string (e.g.
     *   `"http-get:*:audio/flac:DLNA.ORG_CI=0"`), carried whole rather than
     *   pre-parsed. This is the ONLY field
     *   [com.voxmachinaaudio.player.engine.workflow] resolver derivation
     *   and [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]
     *   consume from DIDL evidence — via
     *   [NetworkTrack.toPlaybackRequest] → `extractMime`, which remains the
     *   single parsing site (byte-identical to the pre-refactor DIDL path).
     * @property allResourcesTranscoded Mirrors
     *   [com.voxmachinaaudio.player.network.content.DIDLItem.allResourcesTranscoded].
     *   Descriptive DIDL evidence only —
     *   [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.compare]
     *   does NOT consult this field (see its KDoc); it is retained here,
     *   not on [NetworkTrack] itself, because no lane-neutral consumer
     *   (UI or engine) reads it — it is DIDL-layer provenance, carried for
     *   the invariant that this field
     *   survives the DIDLItem → NetworkTrack hop unchanged.
     * @property sampleRateHz The selected `<res>` element's `@sampleFrequency`
     *   attribute (Hz), or null when the server did not attest it — DIDL
     *   catalog truth parsed by
     *   [com.voxmachinaaudio.player.network.content.DidlLiteHandler],
     *   Consumed as an ADDITIONAL contradiction trigger against decoder
     *   truth via [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.advertisedFormatContradictsDecoded]
     *   — the same numeric-witness discipline as [SourceFile.samplingRate]
     *   (agreement never grants purity; a mismatch feeds the
     *   corroboration-gated numeric witness — both dimensions confidently
     *   contradicting refuses, a lone-dimension contradiction admits and is
     *   inscribed).
     * @property bitDepth The selected `<res>` element's `@bitsPerSample`
     *   attribute, or null when unattested — companion to [sampleRateHz],
     *   identical provenance and consumption discipline.
     */
    public data class Didl(
        val protocolInfo: String,
        val allResourcesTranscoded: Boolean,
        val sampleRateHz: Int? = null,
        val bitDepth: Int? = null,
    ) : Advertised

    /**
     * Catalog-directory advertised-format evidence for a server-supplied SOURCE
     * FILE (Subsonic Child fields).
     *
     * **Provenance discipline:** these four fields carry
     * SOURCE-FILE truth from the browse/directory response only — NEVER the
     * negotiated output of the `stream` endpoint the engine actually opens. If a
     * native mapper ever populated this variant from a stream response's own
     * headers instead, the downstream [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]
     * comparison would become self-referential (always Clean, silently disarmed —
     * the exact failure mode to avoid. [suffix]/[contentType] describe the catalog's
     * on-disk file; they are populated from the Subsonic Child element's own
     * `suffix`/`contentType`, never from a `stream`/`download` response.
     *
     * @property suffix Source file extension (e.g. `"flac"`, `"dsf"`), Subsonic
     *   Child `suffix`. Used by `NetworkTrack.advertisedMimeType()` as the
     *   fallback MIME source when [contentType] is absent.
     * @property contentType Source file MIME as the server's catalog claims it
     *   (Subsonic Child `contentType`), preferred over [suffix]-derived MIME when
     *   present.
     * @property transcodedContentType Non-null only when the server's catalog
     *   response DECLARES that a player-profile transcode is configured for this
     *   track (Subsonic Child `transcodedContentType`) — i.e. requesting the
     *   default `stream` endpoint (no `format=raw`) for this track would NOT
     *   return [contentType]/[suffix] bytes. This is catalog-time metadata about
     *   server CONFIGURATION, not a witness of what bytes a given request
     *   actually returned.
     * @property transcodedSuffix Companion to [transcodedContentType] — the
     *   suffix the transcoded output would carry (Subsonic Child
     *   `transcodedSuffix`).
     * @property bitDepth OpenSubsonic Child `bitDepth` extension field — the
     *   catalog's own claim about the SOURCE FILE's bit depth, null on a
     *   legacy (non-OpenSubsonic) server or when the server does not attest
     *   it. Consumed at stream-open time as an ADDITIONAL contradiction
     *   trigger against decoder truth
     *   [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.advertisedFormatContradictsDecoded])
     *   — it never substitutes for the byte/header witness; it feeds the
     *   corroboration-gated numeric witness (both dimensions confidently
     *   contradicting refuses, a lone-dimension contradiction admits and is
     *   inscribed).
     * @property samplingRate OpenSubsonic Child `samplingRate` extension
     *   field — companion to [bitDepth], same provenance and consumption
     *   discipline.
     * @property sizeBytes The catalog's own claim about the SOURCE FILE's
     *   byte size (Subsonic Child `size`), or null when the server does not
     *   attest it, same
     *   provenance discipline as every other field here (directory-listing
     *   truth, never a `stream`/`download` response's own headers). CARRIAGE
     *   ONLY today: no comparator consumes it yet. An exact-equality compare
     *   against a delivered `Content-Length` is deliberately NOT built — a
     *   raw `download` fetch can legitimately differ by trailing padding or
     *   tag-carrier bytes, so an honest witness would need a ratified
     *   tolerance, and a fabricated tolerance constant is a worse lie than
     *   an unconsumed field. The evidence is carried so the day a tolerance
     *   is ratified the witness needs only a comparator, not a re-plumb.
     *   Absence is NEVER a refusal (chunked responses carry no length).
     *
     * **The Navidrome DSF caveat (do not
     * weaken):** Navidrome has been field-confirmed to serve a DSF
     * source file as PCM-wrapped-in-FLAC while presenting it as raw — it does
     * NOT populate [transcodedContentType]/[transcodedSuffix] honestly for this
     * case. Server metadata ALONE cannot witness DSD. [transcodeDeclared] being
     * false is therefore NOT proof that DSD-over-Subsonic bytes are clean; the
     * DSD witness is arbitrated at the BYTE level at stream open (DSD marker vs
     * FLAC magic, the engine's existing header-witness posture),
     * a mechanism this file does not implement and does not claim to
     * substitute for. **A byte-witness mismatch is REFUSED TYPED at open — never
     * played under a downgraded classification** (charter §XI cl.1). Never trust
     * the server's account of the bytes.
     */
    public data class SourceFile(
        val suffix: String?,
        val contentType: String?,
        val transcodedContentType: String? = null,
        val transcodedSuffix: String? = null,
        val bitDepth: Int? = null,
        val samplingRate: Int? = null,
        val sizeBytes: Long? = null,
    ) : Advertised {

        /**
         * True when the server's catalog response declares a player-profile
         * transcode is configured for this track ([transcodedContentType] or
         * [transcodedSuffix] non-null).
         *
         * **Deliberately NOT consulted by `NetworkTrack.advertisedMimeType()`:**
         * that function always derives from [contentType]/[suffix] (source-file truth),
         * so that the generic byte-witness comparison at stream open
         * ([com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.compare]
         * against [com.voxmachinaaudio.player.audio.source.network.NetworkInputStream]'s
         * observed `Content-Type`) is never corrupted by a source that legitimately
         * bypassed the declared transcode (the `download`-first /
         * `stream?format=raw`-fallback discipline is designed to do exactly
         * that — substituting the transcoded MIME into the single generic
         * comparison slot would produce a false-positive refusal on every
         * SUCCESSFUL bit-perfect fetch from a server with any transcode profile
         * configured, which is common). [transcodeDeclared] instead exposes the
         * catalog's own admission to a caller that can act on it BEFORE a
         * stream is even opened — wired by
         * [com.voxmachinaaudio.player.network.library.NetworkTrack.toPlaybackRequest]
         * onto [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest.serverDeclaredTranscode],
         * consumed by [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator.probe]
         * and a stronger and cheaper refusal than
         * round-tripping through an HTTP GET only to be refused post-hoc. See [Advertised.SourceFile]
         * KDoc for the Navidrome caveat: this flag is a catalog declaration, not
         * a byte witness.
         */
        public val transcodeDeclared: Boolean
            get() = transcodedContentType != null || transcodedSuffix != null
    }

    /** No advertised-format evidence available for this track's origin lane. */
    public data object None : Advertised
}
