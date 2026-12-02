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

package com.voxmachinaaudio.player.audio.dsd

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxmachinaaudio.player.audio.metadata.CueTrackEnrichment
import com.voxmachinaaudio.player.data.FolderCueLookup
import com.voxmachinaaudio.player.data.Id3v2Tags
import com.voxmachinaaudio.player.data.MmrResult
import com.voxmachinaaudio.player.data.TrackMetadata
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import com.voxmachinaaudio.player.data.extractors.FidelityWitness
import com.voxmachinaaudio.player.data.extractors.PictureWitness
import com.voxmachinaaudio.player.data.extractors.TextWitness
import com.voxmachinaaudio.player.data.extractors.WitnessOverlayMerger
import com.voxmachinaaudio.player.data.extractors.STREAM_BUFFER_BYTES
import com.voxmachinaaudio.player.data.extractors.withPfdInput
import com.voxmachinaaudio.player.data.lyrics.LyricCandidate
import com.voxmachinaaudio.player.data.scan.SafLocator
import java.io.File

/**
 * Born-quartered DFF/DSDIFF metadata extractor.
 *
 * Migrated from [com.voxmachinaaudio.player.data.MediaAnnalist.extractDff]
 * (file-path) and [com.voxmachinaaudio.player.data.MediaAnnalist.extractDffUri]
 * (URI-native).
 *
 * **Behavior preservation contract:** purely structural relocation. All
 * priority-cascade logic, APIC offset arithmetic, DIIN mining, COMT album convention,
 * and honor-or-uriFallback behavior are preserved verbatim from the legacy bodies.
 *
 * Priority cascade (mirrors legacy [MediaAnnalist.extractDff]):
 *  1. Embedded ID3v2 chunk ([DffContainerParser.DffMetadata.id3v2ChunkOffset] non-null).
 *  2. DSDIFF-native DIIN chunks (DITI title / DIAR artist non-blank).
 *  3. MMR fallback for tags (audio props always from container).
 *  4. Container-only path: emits null text fields (title/artist/album) with real audio
 *     props; downstream `MediaAnnalist.buildEntity` applies the FS-walker blank-guard
 *     (stem / `<unknown>` × 2), and `arbitrateMsSeed` preserves MS truth via the `?:`
 *     cascade on the MS-seed path. No sentinel synthesis at the extractor boundary
 *
 * **Honor-or-fallthrough invariant I3a:** never returns null. Returns [uriFallback] on any
 * failure — DSD never routes through FFmpeg.
 *
 * **Invariant I5:** [TrackMetadata.compressionType] propagates from the CMPR chunk via
 * [DffContainerParser.DffMetadata.compressionType] for all four build paths.
 *
 */
object DffExtractor {

    private const val TAG = "DffExtractor"

    /**
     * Anchored regex matching sacd_extract's COMT album-provenance convention.
     * Group 1 captures the album text; trim + blank-rejection by [mineSacdExtractAlbum].
     *
     * Migrated from [MediaAnnalist.SACD_EXTRACT_ALBUM_PREFIX].
     */
    private val SACD_EXTRACT_ALBUM_PREFIX = Regex("^Material ripped from SACD: (.+)$")

    /**
     * Extract DFF metadata from a [File] (SOURCE_FILESYSTEM path).
     *
     * Migrated from [MediaAnnalist.extractDff]. Never returns null (I3a).
     */
    fun extract(file: File, mimeType: String, ctx: ExtractorContext): TrackMetadata {
        return try {
            val dffMeta = file.inputStream().use { stream -> DffContainerParser.parse(stream, file.length()) }
                ?: return fallback(file, mimeType)

            // Priority 1: embedded ID3v2 chunk (rare Sonore/Tascam encoder variant).
            // hoisted so lyric candidates ride every arm.
            val id3 = if (dffMeta.id3v2ChunkOffset != null && dffMeta.id3v2ChunkSize != null) {
                ctx.readAndDecodeId3v2?.invoke(file, dffMeta.id3v2ChunkOffset)
            } else null
            val lyrics = id3?.lyricCandidates.orEmpty()
            if (id3 != null && id3.hasUsableTags()) {
                return buildFromId3(file.nameWithoutExtension, mimeType, dffMeta, id3, rawSidecar = null, lyrics = lyrics)
            }

            // Priority 2: DSDIFF-native DIIN chunks (DITI/DIAR).
            if (!dffMeta.title.isNullOrBlank() || !dffMeta.artist.isNullOrBlank()) {
                return buildFromDiin(file.nameWithoutExtension, mimeType, dffMeta, rawSidecar = null, lyrics = lyrics)
            }

            // Priority 3: MMR fallback for tags only.
            val mmr = ctx.probeMmr?.let { probe ->
                try { probe(file) } catch (_: Exception) { null }
            }
            if (mmr != null && mmr.hasUsableTags()) {
                return buildFromMmr(file.nameWithoutExtension, mimeType, dffMeta, mmr, rawSidecar = null, lyrics = lyrics)
            }

            // Priority 4: container-only fallback.
            // File-overload has no SAF coords (I11) — no folder-CUE arm and no rawSidecar.
            Log.w(TAG, "niche-mmr-empty: ${file.name} mime=$mimeType (container-parser-only)")
            buildContainerOnly(file.nameWithoutExtension, mimeType, dffMeta, rawSidecar = null, lyrics = lyrics)
        } catch (e: Exception) {
            fallback(file, mimeType)
        }
    }

    /**
     * Extract DFF metadata from a [Uri] (SAF-primary path).
     *
     * Migrated from [MediaAnnalist.extractDffUri]. Never returns null (I3a).
     */
    suspend fun extract(
        uri: Uri,
        displayName: String,
        mimeType: String,
        ctx: ExtractorContext,
        safLocator: SafLocator? = null,
        pfd: ParcelFileDescriptor? = null,
    ): TrackMetadata {
        val stem = displayName.substringBeforeLast('.', displayName)
        return try {
            val dffMeta = ctx.withPfdInput(uri, pfd) { fis, _, size -> DffContainerParser.parse(fis.buffered(STREAM_BUFFER_BYTES), size) }
                ?: return uriFallback(displayName, mimeType)

            // single sidecar lookup at extract
            // entry, orthogonal to the text-overlay cascade. Single cache hit per cascade-arm
            // path via the collapsed FolderCueLookup pair (I18).
            val cueLookup: FolderCueLookup? = safLocator?.let {
                ctx.findFolderCueByUri?.invoke(it.treeUri, it.parentDocId, displayName)
            }
            val rawSidecar: String? = cueLookup?.rawSidecar

            // The ID3v2 read is hoisted so its lyric
            // candidates ride EVERY arm below (a tag with USLT but no title/artist/album is
            // not "usable" for text, yet its lyrics must still arrive).
            val id3 = if (dffMeta.id3v2ChunkOffset != null && dffMeta.id3v2ChunkSize != null) {
                ctx.readAndDecodeId3v2Uri?.invoke(uri, dffMeta.id3v2ChunkOffset)
            } else null
            val lyrics = id3?.lyricCandidates.orEmpty()
            if (id3 != null && id3.hasUsableTags()) {
                return buildFromId3(stem, mimeType, dffMeta, id3, rawSidecar, lyrics)
            }

            if (!dffMeta.title.isNullOrBlank() || !dffMeta.artist.isNullOrBlank()) {
                return buildFromDiin(stem, mimeType, dffMeta, rawSidecar, lyrics)
            }

            val mmr = ctx.probeMmrUri?.let { probe ->
                try { probe(uri) } catch (_: Exception) { null }
            }
            if (mmr != null && mmr.hasUsableTags()) {
                return buildFromMmr(stem, mimeType, dffMeta, mmr, rawSidecar, lyrics)
            }

            // Priority 3.5 — folder-CUE
            // enrichment. Slots between MMR and container-only (P4). In-container
            // ID3v2/DIIN always wins over adjacent CUE (I3). Fires when either SAF or MS
            // coords are present AND the lookup found a matching sheet.
            if (cueLookup?.enrichment != null) {
                return buildFromFolderCue(stem, mimeType, dffMeta, cueLookup.enrichment, rawSidecar, lyrics)
            }

            Log.w(TAG, "niche-mmr-empty: $displayName mime=$mimeType (container-parser-only)")
            buildContainerOnly(stem, mimeType, dffMeta, rawSidecar, lyrics)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "annalist-dff-oom-fallback: $displayName", e)
            uriFallback(displayName, mimeType)
        } catch (e: Throwable) {
            Log.w(TAG, "annalist-dff-failed-fallback: $displayName", e)
            uriFallback(displayName, mimeType)
        }
    }


    /**
     * Build [TrackMetadata] from a decoded ID3v2 tag found in a DFF file.
     *
     * APIC handling mirrors [DsfExtractor]: unsync variants zero out the offset.
     * Offset arithmetic: [DffContainerParser.DffMetadata.id3v2ChunkOffset] is the IFF
     * body's absolute file position (IFF header already consumed by parser).
     * [com.voxmachinaaudio.player.data.Id3v2Picture.offsetWithinChunk] from the
     * decoder already includes the 10-byte ID3v2 header. Absolute offset = chunkOffset + within.
     *
     * [TrackMetadata.compressionType] propagates from [DffContainerParser.DffMetadata.compressionType]
     * (I5 — DFF rows carry the CMPR 4CC discriminator).
     */
    private fun buildFromId3(
        stem: String,
        mimeType: String,
        dffMeta: DffContainerParser.DffMetadata,
        id3: Id3v2Tags,
        rawSidecar: String?,
        lyrics: List<LyricCandidate>,
    ): TrackMetadata {
        val pic = id3.picture
        val pictureWitness: PictureWitness? = if (pic != null) {
            PictureWitness(
                absoluteOffset = dffMeta.id3v2ChunkOffset!! + pic.offsetWithinChunk.toLong(),
                size = pic.size,
                tagLevelUnsyncApplied = id3.tagLevelUnsyncApplied,
                perFrameUnsyncOnApic = id3.perFrameUnsyncOnApic,
            )
        } else null

        // Precedence: DFF P1 ID3v2 — single chosen overlay.
        // I7: cueSheetRaw threaded orthogonally — sidecar bytes ride even when in-container wins.
        val merged = WitnessOverlayMerger.merge(merger(stem, mimeType, dffMeta)
            .copy(
                textOverlays = listOf(id3.toTextWitness()),
                pictureWitness = pictureWitness,
                cueSheetRaw = rawSidecar,
                lyricCandidates = lyrics,
            ))
        // ID3v2 is the sole back-cover witness on
        // the DFF cascade (P1 only; P2 DIIN/P3 MMR/P4 container-only have no ID3
        // source, so apicBackPresent stays honestly default-false on those arms).
        // Post-merge .copy() only — NEVER touches WitnessOverlayMerger.
        // back OFFSET/SIZE: same id3v2ChunkOffset + offsetWithinChunk
        // arithmetic as the front pictureWitness above. Taint:
        // tagLevelUnsyncApplied taints both slots
        // (whole-tag property), but per-frame unsync does NOT — the back frame's OWN
        // perFrameUnsyncOnBackApic flag gates the back offset independently of the
        // front-scoped perFrameUnsyncOnApic.
        val backPic = id3.pictureBack
        val backTainted = id3.tagLevelUnsyncApplied || id3.perFrameUnsyncOnBackApic
        val id3v2ChunkOffsetBack = dffMeta.id3v2ChunkOffset
        return merged.copy(
            apicBackPresent = id3.sawBackCoverApic,
            apicOffsetBack = if (backPic != null && id3v2ChunkOffsetBack != null && !backTainted) {
                id3v2ChunkOffsetBack + backPic.offsetWithinChunk.toLong()
            } else null,
            apicSizeBack = if (backPic != null && id3v2ChunkOffsetBack != null && !backTainted) backPic.size else null,
        )
    }

    /**
     * Build [TrackMetadata] from DSDIFF-native DIIN tag chunks (DITI/DIAR).
     *
     * Album is mined from sacd_extract COMT convention via [mineSacdExtractAlbum].
     * No year field in DIIN; [year] is null. No APIC (DIIN image bytes have no
     * stable offset guarantee vs. the well-defined ID3v2 APIC frame).
     */
    private fun buildFromDiin(
        stem: String,
        mimeType: String,
        dffMeta: DffContainerParser.DffMetadata,
        rawSidecar: String?,
        lyrics: List<LyricCandidate>,
    ): TrackMetadata {
        // Precedence: DFF P2 DIIN — single chosen overlay built from DITI/DIAR/COMT.
        val diin = TextWitness(
            title = dffMeta.title?.takeUnless { it.isBlank() },
            artist = dffMeta.artist?.takeUnless { it.isBlank() },
            album = mineSacdExtractAlbum(dffMeta.comments)?.takeUnless { it.isBlank() },
            year = null,                                  // no year field in DIIN
            trackNumber = null,
            discNumber = null,
            genre = null,
            // DIIN/COMT carve-out: DSDIFF spec has no widely-standardized album-artist key (Category A structural-impossibility)
            albumArtist = null,
            // DIIN/COMT spec has no composer/compilation/BPM/key.
            composer = null,
            compilation = null,
            bpm = null,
            initialKey = null,
            // DIIN/COMT spec has no discriminator axes either.
            albumMbid = null,
            albumMedia = null,
            albumVersion = null,
            albumCatalogNumber = null,
            // DIIN/COMT spec has no discriminator/display
            // axes either.
            albumBarcode = null,
            recordLabel = null,
            // DIIN/COMT spec has no ISRC field either (Category A structural).
            isrc = null,
            // DIIN/COMT spec has none of the further tag axes either
            // (Category A structural).
            releaseDate = null,
            style = null,
            country = null,
            producer = null,
            engineer = null,
            mixer = null,
        )
        return WitnessOverlayMerger.merge(merger(stem, mimeType, dffMeta)
            .copy(textOverlays = listOf(diin), cueSheetRaw = rawSidecar, lyricCandidates = lyrics))
    }

    /** Build [TrackMetadata] from an MMR probe result. Audio props always from [dffMeta]. */
    private fun buildFromMmr(
        stem: String,
        mimeType: String,
        dffMeta: DffContainerParser.DffMetadata,
        mmr: MmrResult,
        rawSidecar: String?,
        lyrics: List<LyricCandidate>,
    ): TrackMetadata {
        // Precedence: DFF P3 MMR — single chosen overlay.
        val mmrOverlay = TextWitness(
            title = mmr.title?.takeUnless { it.isBlank() },
            artist = mmr.artist?.takeUnless { it.isBlank() },
            album = mmr.album?.takeUnless { it.isBlank() },
            year = mmr.year,
            trackNumber = null,
            discNumber = null,
            genre = null,
            // MMR carve-out: fallback-tier reserved (Category B scope-choice)
            albumArtist = null,
            // MMR fallback tier carries none.
            composer = null,
            compilation = null,
            bpm = null,
            initialKey = null,
            // MMR fallback tier carries none of the
            // discriminator axes either.
            albumMbid = null,
            albumMedia = null,
            albumVersion = null,
            albumCatalogNumber = null,
            // MMR fallback tier carries none of the pressing-display axes
            // either.
            albumBarcode = null,
            recordLabel = null,
            // MMR fallback tier carries no ISRC field either.
            isrc = null,
            // MMR fallback tier carries none of the further tag axes either.
            releaseDate = null,
            style = null,
            country = null,
            producer = null,
            engineer = null,
            mixer = null,
        )
        return WitnessOverlayMerger.merge(merger(stem, mimeType, dffMeta)
            .copy(textOverlays = listOf(mmrOverlay), cueSheetRaw = rawSidecar, lyricCandidates = lyrics))
    }

    /**
     * Build [TrackMetadata] from a folder-adjacent CUE sheet's per-track enrichment.
     *
     * 5: in-container always wins over adjacent
     * (this only fires when P1 ID3v2 + P2 DIIN + P3 MMR all yielded no usable tags).
     */
    private fun buildFromFolderCue(
        stem: String,
        mimeType: String,
        dffMeta: DffContainerParser.DffMetadata,
        enrichment: CueTrackEnrichment,
        rawSidecar: String?,
        lyrics: List<LyricCandidate>,
    ): TrackMetadata {
        val overlay = TextWitness(
            title = enrichment.trackTitle?.takeUnless { it.isBlank() },
            artist = enrichment.trackArtist?.takeUnless { it.isBlank() },
            album = enrichment.albumTitle?.takeUnless { it.isBlank() },
            year = enrichment.year,
            trackNumber = enrichment.trackNumber,
            // I8: multi-disc CUE-flatten left to Concordat.
            discNumber = null,
            genre = enrichment.genre?.takeUnless { it.isBlank() },
            albumArtist = enrichment.albumArtist?.takeUnless { it.isBlank() },
            // CUE syntax carries none of the new axes.
            composer = null,
            compilation = null,
            bpm = null,
            initialKey = null,
            // CUE syntax carries none of the
            // discriminator axes either.
            albumMbid = null,
            albumMedia = null,
            albumVersion = null,
            albumCatalogNumber = null,
            // CUE syntax carries none of the
            // discriminator/display axes either.
            albumBarcode = null,
            recordLabel = null,
            // CUE sheets DO have a per-track ISRC command, but CueSheetParser
            // parses-and-discards it (CueSheetParser.kt:251, "silently ignored")
            // and CUE parsing is outside the four-tag-decoder
            // scope — so isrc = null here is a KNOWN, TRACKED gap (Category B),
            // not a structural absence.
            isrc = null,
            // CUE syntax carries none of the six further tag axes either
            // (Category A structural — no CUE command carries these).
            releaseDate = null,
            style = null,
            country = null,
            producer = null,
            engineer = null,
            mixer = null,
        )
        return WitnessOverlayMerger.merge(merger(stem, mimeType, dffMeta)
            .copy(textOverlays = listOf(overlay), cueSheetRaw = rawSidecar, lyricCandidates = lyrics))
    }

    /** Build [TrackMetadata] from container data only — no tag source available. */
    private fun buildContainerOnly(
        stem: String,
        mimeType: String,
        dffMeta: DffContainerParser.DffMetadata,
        rawSidecar: String?,
        lyrics: List<LyricCandidate>,
    ): TrackMetadata {
        // Precedence: DFF P4 container-only — no overlays. 
        // the merger applies no blank-guard tail; it emits nulls for the three text
        // fields. Downstream blank-guard fires at MediaAnnalist.buildEntity (FS-walker path)
        // or at arbitrateMsSeed via the `?:` cascade (MS-seed path).
        // I7: cueSheetRaw threaded orthogonally even on container-only path.
        return WitnessOverlayMerger.merge(merger(stem, mimeType, dffMeta)
            .copy(cueSheetRaw = rawSidecar, lyricCandidates = lyrics))
    }

    /**
     * Build the [WitnessOverlayMerger.Inputs] frame with DFF-common fields populated
     * (fidelity from container, [TrackMetadata.compressionType] from CMPR 4CC per I5).
     * Callers `.copy()` in the chosen overlay + picture witness.
     */
    private fun merger(
        stem: String,
        mimeType: String,
        dffMeta: DffContainerParser.DffMetadata,
    ): WitnessOverlayMerger.Inputs = WitnessOverlayMerger.Inputs(
        stem = stem,
        mimeType = mimeType,
        fidelity = FidelityWitness(
            sampleRate = dffMeta.sampleRateHz.toInt(),
            bitDepth = null,                              // DSD is inherently 1-bit
            durationMs = dffMeta.durationMs,
        ),
        textOverlays = emptyList(),
        pictureWitness = null,
        compressionType = dffMeta.compressionType,        // I5: CMPR 4CC discriminator
        cueSheetRaw = null,
    )

    /**
     * Adapter — DFF P1 ID3v2 overlay. Surfaces title, artist, album, year,
     * trackNumber (from `TRCK`), discNumber (from `TPOS`/`TPA`), and
     * albumArtist (from `TPE2`/`TP2`), genre + four other fields.
     *
     * albumArtist blank-guard is belt-and-braces double-defense (decoder already applies
     * [Id3v2FrameDecoder.decodeTextFrame]'s `.ifBlank { null }` + sentinel filters).
     * Sentinel-defense via [PlaceholderSentinels.albumArtistOrNull]
     * composed with [WatermarkSentinels.albumArtistOrNull]
     * at decoder boundary. Composition order: Placeholder first,
     * Watermark second. Adapter site #8.
     *
     */
    private fun Id3v2Tags.toTextWitness(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = trackNumber,
        discNumber = discNumber,
        // genre de-carve-out + 4 new fields threading.
        genre = genre?.takeUnless { it.isBlank() },
        albumArtist = albumArtist?.takeUnless { it.isBlank() },
        composer = composer?.takeUnless { it.isBlank() },
        compilation = compilation,
        bpm = bpm,
        initialKey = initialKey?.takeUnless { it.isBlank() },
        // Four discriminator fields from ID3v2
        // TXXX (desc-dispatched) / TMED (direct frame-id).
        albumMbid = albumMbid?.takeUnless { it.isBlank() },
        albumMedia = albumMedia?.takeUnless { it.isBlank() },
        albumVersion = albumVersion?.takeUnless { it.isBlank() },
        albumCatalogNumber = albumCatalogNumber?.takeUnless { it.isBlank() },
        // Two more fields from ID3v2 TXXX
        // (desc-dispatched) / TPUB (direct frame).
        albumBarcode = albumBarcode?.takeUnless { it.isBlank() },
        recordLabel = recordLabel?.takeUnless { it.isBlank() },
        // ISRC from
        // embedded ID3v2 TSRC/TRC.
        isrc = isrc?.takeUnless { it.isBlank() },
        // Six more
        // fields from embedded ID3v2 TDOR/TORY (direct frame) / TXXX (desc-dispatched).
        releaseDate = releaseDate?.takeUnless { it.isBlank() },
        style = style?.takeUnless { it.isBlank() },
        country = country?.takeUnless { it.isBlank() },
        producer = producer?.takeUnless { it.isBlank() },
        engineer = engineer?.takeUnless { it.isBlank() },
        mixer = mixer?.takeUnless { it.isBlank() },
    )


    /**
     * Mine an album name from sacd_extract-convention COMT entries.
     *
     * Migrated from [MediaAnnalist.mineSacdExtractAlbum]. Behavior identical.
     * sacd_extract writes `"Material ripped from SACD: <album>"`. First match wins.
     */
    private fun mineSacdExtractAlbum(comments: List<DffContainerParser.DffComment>?): String? {
        if (comments.isNullOrEmpty()) return null
        for (c in comments) {
            val m = SACD_EXTRACT_ALBUM_PREFIX.matchEntire(c.text)
            if (m != null) {
                val album = m.groupValues[1].trim()
                if (album.isNotEmpty()) return album
            }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Fallback helpers
    // -------------------------------------------------------------------------

    private fun fallback(file: File, mimeType: String): TrackMetadata {
        Log.w(TAG, "niche-fallback: ${file.name} mime=$mimeType")
        return TrackMetadata(
            title = null,
            artist = null,
            album = null,
            durationMs = 0L,
            mimeType = mimeType,
            bitDepth = null,
            sampleRate = null,
            year = null,
        )
    }

    private fun uriFallback(displayName: String, mimeType: String): TrackMetadata {
        Log.w(TAG, "niche-fallback: $displayName mime=$mimeType")
        return TrackMetadata(
            title = null,
            artist = null,
            album = null,
            durationMs = 0L,
            mimeType = mimeType,
            bitDepth = null,
            sampleRate = null,
            year = null,
        )
    }
}
