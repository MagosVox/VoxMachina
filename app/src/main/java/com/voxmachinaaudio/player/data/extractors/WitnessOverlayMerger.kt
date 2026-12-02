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

package com.voxmachinaaudio.player.data.extractors

import com.voxmachinaaudio.player.data.TrackMetadata
import com.voxmachinaaudio.player.data.lyrics.LyricCandidate

/**
 * Single seam consolidating the 4-source overlay cascade that 10 forge-owned extractors
 * (9 I3a + 1 I3b WavPack-DSD path) each carried inline.
 *
 * **Doctrinal frame (Charter A1).** The field-by-field cascade lives in [merge]
 * (native-fidelity + native-text + recursed-ID3 + blank-guard, with a per-extractor
 * precedence); each extractor produces its *witness inputs* (a [FidelityWitness], an
 * ordered list of [TextWitness] overlays, a [PictureWitness], and per-extractor stem +
 * MIME + compressionType + cueSheetRaw passthroughs) and the merger emits the final
 * [TrackMetadata] at one site.
 *
 * **Per-extractor precedence.** [Inputs.textOverlays] is ordered HIGHEST-PRECEDENCE
 * FIRST *per the calling extractor's cascade*. The merger walks left-to-right via
 * [firstNotNullOfOrNull] over each field. The merger does NOT impose a global ordering;
 * each extractor declares its precedence in a one-line comment at the call site. The
 * eight current orderings:
 *  - WAV: `listOfNotNull(id3, info)` — embedded-ID3 wins over LIST-INFO.
 *  - AIFF: `listOfNotNull(id3, native)` — embedded-ID3 wins over NAME/AUTH/(c)/ANNO.
 *  - MP3: `listOfNotNull(id3v2, apev2, id3v1)` — ID3v2 → APEv2 → ID3v1.
 *  - WavPack-DSD: `listOfNotNull(ape, mmr)` — APEv2 → MMR.
 *  - FLAC / Ogg / Opus: `listOfNotNull(vorbisComment, leadingId3v2)` — Vorbis Comment
 *    wins; a leading ID3v2 tag (if present) fills nulls only.
 *  - MP4: `listOfNotNull(ilst)` — single source.
 *  - DSF: priority-cascade pre-resolved at extractor (Priority 1 ID3v2 → Priority 2 MMR
 *    → Priority 3 container-only); extractor flattens to a single chosen overlay.
 *  - DFF: priority-cascade pre-resolved at extractor (P1 ID3v2 → P2 DIIN → P3 MMR → P4
 *    container-only); extractor flattens to a single chosen overlay.
 *
 * **Nullable witness contract.** The merger has no final blank-guard fallback layer.
 * Witnesses yield null when they have nothing
 * to say. The downstream blank-guard site is [com.voxmachinaaudio.player.data.MediaAnnalist.buildEntity]
 * for the FS-walker path and [com.voxmachinaaudio.player.data.MediaAnnalist.arbitrateMsSeed]
 * for the MS-seed path. The merger's role is restricted to the field-by-field cascade
 * over [Inputs.textOverlays].
 *
 * **Picture-witness owns refusal.** [PictureWitness.tainted] is consulted at one
 * site; tainted witnesses emit `apicOffset=null/apicSize=null`. Untainted witnesses thread
 * their absolute-offset value through unchanged.
 *
 * **compressionType is extractor-emitted.** The merger writes [Inputs.compressionType]
 * through verbatim — never derived. WavpackExtractor (DSD path) + DffExtractor emit values;
 * all others emit null. DsfExtractor emits null structurally (raw DSD).
 *
 * **FidelityWitness completeness.** A non-null [Inputs.fidelity] asserts the extractor
 * has resolved all fidelity fields. A null [Inputs.fidelity] writes
 * `sampleRate=null/bitDepth=null/durationMs=0L` through.
 *
 * **I3b gate upstream.** I3b extractors (WavpackExtractor) gate the merger call at
 * `extract()` entry; the merger never receives an "I3b not-mine" signal. The PCM-WavPack
 * null short-circuit lives on the extractor, not at the merger boundary.
 */
object WitnessOverlayMerger {

    /**
     * One witness slice's worth of inputs to the merger.
     *
     * Field semantics:
     *  - [stem]: filename without extension. Use [displayNameSubstring] (`displayName.substringBeforeLast('.', ...)`)
     *    at the extractor boundary.
     *  - [mimeType]: written verbatim onto [TrackMetadata.mimeType].
     *  - [fidelity]: resolved by the extractor.
     *  - [textOverlays]: ordered HIGHEST-PRECEDENCE FIRST.
     *  - [pictureWitness]: extractor-computed absolute offset + taint flags.
     *  - [compressionType]: extractor-emitted.
     *  - [cueSheetRaw]: passthrough (FLAC CUESHEET block / Vorbis Comment / APEv2
     *    `Cuesheet`).
     */
    data class Inputs(
        val stem: String,
        val mimeType: String,
        val fidelity: FidelityWitness?,
        val textOverlays: List<TextWitness>,
        val pictureWitness: PictureWitness?,
        val compressionType: String?,
        val cueSheetRaw: String?,
        /**
         * **Picture cascade.**
         *
         * `pictureOverlays` is the multi-source picture cascade. **Currently populated
         * by `Mp3Extractor` only** — other extractors continue to use the legacy
         * [pictureWitness] field and default `pictureOverlays = emptyList()`. The
         * first untainted picture in the overlay list wins; the legacy field is the
         * fallback when overlays are empty or all-tainted. A tainted single-witness
         * still emits null APIC fields per the existing contract.
         */
        val pictureOverlays: List<PictureWitness> = emptyList(),
        /**
         * Lyric candidates: a verbatim passthrough
         * like [cueSheetRaw] — never merged, never normalised, written straight onto
         * [TrackMetadata.lyricCandidates] in the order the extractor collected them.
         */
        val lyricCandidates: List<LyricCandidate> = emptyList(),
    )

    /**
     * Walk the overlays left-to-right and assemble the final [TrackMetadata].
     *
     * **Contract:** null bottoms out as null. When all overlays produce null for
     * a text field, the merger emits null on [TrackMetadata]. The downstream blank-guard
     * sites ([MediaAnnalist.buildEntity], [MediaAnnalist.arbitrateMsSeed]) own the
     * synthesis policy. [Inputs.stem] is kept on the inputs shape for future use but
     * is not consumed at this seam.
     */
    fun merge(inputs: Inputs): TrackMetadata {
        val overlays = inputs.textOverlays

        val title: String? = overlays.firstNotNullOfOrNull { it.title }
        val artist: String? = overlays.firstNotNullOfOrNull { it.artist }
        val album: String? = overlays.firstNotNullOfOrNull { it.album }
        val year: Int? = overlays.firstNotNullOfOrNull { it.year }
        val trackNumber: Int? = overlays.firstNotNullOfOrNull { it.trackNumber }
        val discNumber: Int? = overlays.firstNotNullOfOrNull { it.discNumber }
        val genre: String? = overlays.firstNotNullOfOrNull { it.genre }
        val albumArtist: String? = overlays.firstNotNullOfOrNull { it.albumArtist }
        val composer: String? = overlays.firstNotNullOfOrNull { it.composer }
        val compilation: Boolean? = overlays.firstNotNullOfOrNull { it.compilation }
        val bpm: Int? = overlays.firstNotNullOfOrNull { it.bpm }
        val initialKey: String? = overlays.firstNotNullOfOrNull { it.initialKey }
        val albumMbid: String? = overlays.firstNotNullOfOrNull { it.albumMbid }
        val albumMedia: String? = overlays.firstNotNullOfOrNull { it.albumMedia }
        val albumVersion: String? = overlays.firstNotNullOfOrNull { it.albumVersion }
        val albumCatalogNumber: String? = overlays.firstNotNullOfOrNull { it.albumCatalogNumber }
        val albumBarcode: String? = overlays.firstNotNullOfOrNull { it.albumBarcode }
        val recordLabel: String? = overlays.firstNotNullOfOrNull { it.recordLabel }
        val isrc: String? = overlays.firstNotNullOfOrNull { it.isrc }
        val releaseDate: String? = overlays.firstNotNullOfOrNull { it.releaseDate }
        val style: String? = overlays.firstNotNullOfOrNull { it.style }
        val country: String? = overlays.firstNotNullOfOrNull { it.country }
        val producer: String? = overlays.firstNotNullOfOrNull { it.producer }
        val engineer: String? = overlays.firstNotNullOfOrNull { it.engineer }
        val mixer: String? = overlays.firstNotNullOfOrNull { it.mixer }

        // Picture cascade.
        //   1. First untainted entry from `pictureOverlays` wins.
        //   2. Else legacy single-witness `pictureWitness` if untainted.
        //   3. Else fall back to the legacy field even if tainted, so the tainted-emit-null
        //      behavior below is preserved exactly for single-witness extractors.
        val pic: PictureWitness? = inputs.pictureOverlays.firstOrNull { !it.tainted }
            ?: inputs.pictureWitness?.takeUnless { it.tainted }
            ?: inputs.pictureWitness
        val apicOffset: Long? = if (pic == null || pic.tainted) null else pic.absoluteOffset
        val apicSize: Int? = if (pic == null || pic.tainted) null else pic.size

        val fid = inputs.fidelity
        return TrackMetadata(
            title = title,
            artist = artist,
            album = album,
            durationMs = fid?.durationMs ?: 0L,
            mimeType = inputs.mimeType,
            bitDepth = fid?.bitDepth,
            sampleRate = fid?.sampleRate,
            apicOffset = apicOffset,
            apicSize = apicSize,
            year = year,
            compressionType = inputs.compressionType,
            cueSheetRaw = inputs.cueSheetRaw,
            trackNumber = trackNumber,
            discNumber = discNumber,
            genre = genre,
            albumArtist = albumArtist,
            composer = composer,
            compilation = compilation,
            bpm = bpm,
            initialKey = initialKey,
            albumMbid = albumMbid,
            albumMedia = albumMedia,
            albumVersion = albumVersion,
            albumCatalogNumber = albumCatalogNumber,
            albumBarcode = albumBarcode,
            recordLabel = recordLabel,
            isrc = isrc,
            releaseDate = releaseDate,
            style = style,
            country = country,
            producer = producer,
            engineer = engineer,
            mixer = mixer,
            lyricCandidates = inputs.lyricCandidates,
        )
    }
}
