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
import com.voxmachinaaudio.player.data.TrackMetadata
import com.voxmachinaaudio.player.data.db.SongEntity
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
 * Born-quartered DSF metadata extractor.
 *
 * Migrated from [com.voxmachinaaudio.player.data.MediaAnnalist.extractDsf]
 * (file-path) and [com.voxmachinaaudio.player.data.MediaAnnalist.extractDsfUri]
 * (URI-native).
 *
 * **Behavior preservation contract:** this migration is purely structural.
 * All priority-cascade logic, APIC offset arithmetic, blank-guard discipline, and
 * honor-or-uriFallback behavior are preserved verbatim from the legacy bodies.
 *
 * Priority cascade (mirrors legacy [MediaAnnalist.extractDsf]):
 *  1. Embedded ID3v2 chunk ([DsfMetadata.metadataOffset] > 0) — ID3v2 tags + audio props.
 *  2. MMR fallback for tags (audio props always from container).
 *  3. Container-only path: emits null text fields (title/artist/album) with real audio
 *     props; downstream `MediaAnnalist.buildEntity` applies the FS-walker blank-guard
 *     (stem / `<unknown>` × 2), and `arbitrateMsSeed` preserves MS truth via the `?:`
 *     cascade on the MS-seed path. No sentinel synthesis at the extractor boundary
 *
 * **Honor-or-fallthrough invariant I3a:** never returns null. Returns [uriFallback] on any
 * failure — DSD never routes through FFmpeg.
 *
 * **Invariant I5:** [TrackMetadata.compressionType] is null for DSF rows. DSF is structurally
 * uncompressed raw DSD; the `isDsd` derivation uses the MIME set, not compressionType.
 *
 */
object DsfExtractor {

    private const val TAG = "DsfExtractor"

    /**
     * Extract DSF metadata from a [File] (SOURCE_FILESYSTEM path).
     *
     * Migrated from [MediaAnnalist.extractDsf]. Never returns null (I3a).
     */
    fun extract(file: File, mimeType: String, ctx: ExtractorContext): TrackMetadata {
        return try {
            val dsfMeta = file.inputStream().use { stream -> DsfContainerParser.parse(stream) }
                ?: return fallback(file, mimeType)

            // Priority 1: ID3v2 chunk via Id3v2FrameDecoder.
            // hoisted so lyric candidates ride every arm.
            val id3 = if (dsfMeta.metadataOffset > 0) {
                ctx.readAndDecodeId3v2?.invoke(file, dsfMeta.metadataOffset)
            } else null
            val lyrics = id3?.lyricCandidates.orEmpty()
            if (id3 != null && id3.hasUsableTags()) {
                return buildFromId3(file.nameWithoutExtension, mimeType, dsfMeta, id3, rawSidecar = null, lyrics = lyrics)
            }

            // Priority 2: MMR fallback for tags only (audio props from dsfMeta).
            val mmr = ctx.probeMmr?.let { probe ->
                try { probe(file) } catch (_: Exception) { null }
            }
            if (mmr != null && mmr.hasUsableTags()) {
                return buildFromMmr(file.nameWithoutExtension, mimeType, dsfMeta, mmr, rawSidecar = null, lyrics = lyrics)
            }

            // Priority 3: container-only fallback. File-overload has no SAF coords (I11) —
            // no folder-CUE arm, no rawSidecar.
            Log.w(TAG, "niche-mmr-empty: ${file.name} mime=$mimeType (container-parser-only)")
            buildContainerOnly(file.nameWithoutExtension, mimeType, dsfMeta, rawSidecar = null, lyrics = lyrics)
        } catch (e: Exception) {
            fallback(file, mimeType)
        }
    }

    /**
     * Extract DSF metadata from a [Uri] (SAF-primary path).
     *
     * Migrated from [MediaAnnalist.extractDsfUri]. Never returns null (I3a).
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
            val dsfMeta = ctx.withPfdInput(uri, pfd) { fis, _, _ -> DsfContainerParser.parse(fis.buffered(STREAM_BUFFER_BYTES)) }
                ?: return uriFallback(displayName, mimeType)

            // single sidecar lookup at extract entry.
            val cueLookup: FolderCueLookup? = safLocator?.let {
                ctx.findFolderCueByUri?.invoke(it.treeUri, it.parentDocId, displayName)
            }
            val rawSidecar: String? = cueLookup?.rawSidecar

            // The ID3v2 read is hoisted so its lyric
            // candidates ride EVERY arm below — a tag with USLT but no title/artist/album is
            // not "usable" for text, yet its lyrics must still arrive.
            val id3 = if (dsfMeta.metadataOffset > 0) {
                ctx.readAndDecodeId3v2Uri?.invoke(uri, dsfMeta.metadataOffset)
            } else null
            val lyrics = id3?.lyricCandidates.orEmpty()
            if (id3 != null && id3.hasUsableTags()) {
                return buildFromId3(stem, mimeType, dsfMeta, id3, rawSidecar, lyrics)
            }

            val mmr = ctx.probeMmrUri?.let { probe ->
                try { probe(uri) } catch (_: Exception) { null }
            }
            if (mmr != null && mmr.hasUsableTags()) {
                return buildFromMmr(stem, mimeType, dsfMeta, mmr, rawSidecar, lyrics)
            }

            // Priority 2.5 — folder-CUE
            // enrichment. DSF has no DIIN equivalent so the cascade tier numbers differ
            // from DFF; the doctrinal precedence is identical: in-container ID3v2 + MMR >
            // adjacent CUE. Fires when the SAF-or-MS lookup found a matching sheet.
            if (cueLookup?.enrichment != null) {
                return buildFromFolderCue(stem, mimeType, dsfMeta, cueLookup.enrichment, rawSidecar, lyrics)
            }

            Log.w(TAG, "niche-mmr-empty: $displayName mime=$mimeType (container-parser-only)")
            buildContainerOnly(stem, mimeType, dsfMeta, rawSidecar, lyrics)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "annalist-dsf-oom-fallback: $displayName", e)
            uriFallback(displayName, mimeType)
        } catch (e: Throwable) {
            Log.w(TAG, "annalist-dsf-failed-fallback: $displayName", e)
            uriFallback(displayName, mimeType)
        }
    }


    /**
     * Build [TrackMetadata] from a decoded ID3v2 tag.
     *
     * APIC handling: when [com.voxmachinaaudio.player.data.Id3v2Tags.tagLevelUnsyncApplied]
     * is true (v2.3 tag-level unsync) OR [com.voxmachinaaudio.player.data.Id3v2Tags.perFrameUnsyncOnApic]
     * is true (v2.4 per-frame unsync on the APIC frame), apicOffset/apicSize are null
     * (RAF-seek would be into a de-unsync'd buffer, not raw bytes).
     *
     * Offset arithmetic: [DsfContainerParser.DsfMetadata.metadataOffset] is the chunk's
     * absolute file position. [com.voxmachinaaudio.player.data.Id3v2Picture.offsetWithinChunk]
     * from the decoder already includes the 10-byte ID3v2 header as its baseOffset.
     * Absolute file offset = metadataOffset + offsetWithinChunk.
     */
    private fun buildFromId3(
        stem: String,
        mimeType: String,
        dsfMeta: DsfContainerParser.DsfMetadata,
        id3: com.voxmachinaaudio.player.data.Id3v2Tags,
        rawSidecar: String?,
        lyrics: List<LyricCandidate>,
    ): TrackMetadata {
        val pic = id3.picture
        val pictureWitness: PictureWitness? = if (pic != null) {
            PictureWitness(
                absoluteOffset = dsfMeta.metadataOffset + pic.offsetWithinChunk.toLong(),
                size = pic.size,
                tagLevelUnsyncApplied = id3.tagLevelUnsyncApplied,
                perFrameUnsyncOnApic = id3.perFrameUnsyncOnApic,
            )
        } else null

        // Precedence: DSF P1 ID3v2 — single chosen overlay.
        // I7: cueSheetRaw threaded orthogonally — sidecar bytes ride even when in-container wins.
        val merged = WitnessOverlayMerger.merge(merger(stem, mimeType, dsfMeta)
            .copy(
                textOverlays = listOf(id3.toTextWitness()),
                pictureWitness = pictureWitness,
                cueSheetRaw = rawSidecar,
                lyricCandidates = lyrics,
            ))
        // ID3v2 is the sole back-cover witness on
        // the DSF cascade (P1 only; P2 MMR/P3 container-only have no ID3 source, so
        // apicBackPresent stays honestly default-false on those arms). Post-merge
        // .copy() only — NEVER touches WitnessOverlayMerger.
        // back OFFSET/SIZE: same metadataOffset + offsetWithinChunk
        // arithmetic as the front pictureWitness above. Taint:
        // tagLevelUnsyncApplied taints both slots
        // (whole-tag property), but per-frame unsync does NOT — the back frame's OWN
        // perFrameUnsyncOnBackApic flag gates the back offset independently of the
        // front-scoped perFrameUnsyncOnApic.
        val backPic = id3.pictureBack
        val backTainted = id3.tagLevelUnsyncApplied || id3.perFrameUnsyncOnBackApic
        return merged.copy(
            apicBackPresent = id3.sawBackCoverApic,
            apicOffsetBack = backPic?.takeUnless { backTainted }
                ?.let { dsfMeta.metadataOffset + it.offsetWithinChunk.toLong() },
            apicSizeBack = backPic?.takeUnless { backTainted }?.size,
        )
    }

    /** Build [TrackMetadata] from an MMR probe result. Audio props always from [dsfMeta]. */
    private fun buildFromMmr(
        stem: String,
        mimeType: String,
        dsfMeta: DsfContainerParser.DsfMetadata,
        mmr: com.voxmachinaaudio.player.data.MmrResult,
        rawSidecar: String?,
        lyrics: List<LyricCandidate>,
    ): TrackMetadata {
        // Precedence: DSF P2 MMR — single chosen overlay.
        return WitnessOverlayMerger.merge(merger(stem, mimeType, dsfMeta)
            .copy(textOverlays = listOf(mmr.toTextWitness()), cueSheetRaw = rawSidecar, lyricCandidates = lyrics))
    }

    /**
     * Build [TrackMetadata] from a folder-adjacent CUE sheet's per-track enrichment.
     *
     * 5 cascade arm: in-container always wins
     * over adjacent (this only fires when P1 ID3v2 + P2 MMR yielded no usable tags).
     */
    private fun buildFromFolderCue(
        stem: String,
        mimeType: String,
        dsfMeta: DsfContainerParser.DsfMetadata,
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
            // CUE syntax has no composer / compilation /
            // BPM / key fields (Category A structural). Explicit-per-site null discipline.
            composer = null,
            compilation = null,
            bpm = null,
            initialKey = null,
            // CUE syntax has no discriminator axes either.
            albumMbid = null,
            albumMedia = null,
            albumVersion = null,
            albumCatalogNumber = null,
            // CUE syntax has no discriminator/display
            // axes either.
            albumBarcode = null,
            recordLabel = null,
            // CUE sheets DO have a per-track ISRC command, but CueSheetParser
            // parses-and-discards it (CueSheetParser.kt:251, "silently ignored")
            // and CUE parsing is outside the four-tag-decoder
            // scope — so isrc = null here is a KNOWN, TRACKED gap (Category B),
            // not a structural absence.
            isrc = null,
            // CUE syntax has no equivalent for any of the six further tag
            // axes either (Category A structural — no CUE command carries these).
            releaseDate = null,
            style = null,
            country = null,
            producer = null,
            engineer = null,
            mixer = null,
        )
        return WitnessOverlayMerger.merge(merger(stem, mimeType, dsfMeta)
            .copy(textOverlays = listOf(overlay), cueSheetRaw = rawSidecar, lyricCandidates = lyrics))
    }

    /** Build [TrackMetadata] from container data only — no tag source available. */
    private fun buildContainerOnly(
        stem: String,
        mimeType: String,
        dsfMeta: DsfContainerParser.DsfMetadata,
        rawSidecar: String?,
        lyrics: List<LyricCandidate>,
    ): TrackMetadata {
        // Precedence: DSF P3 container-only — no overlays; merger emits null
        // title/artist/album per Phase 2 contract. Downstream buildEntity / arbitrateMsSeed
        // owns the blank-guard policy (T-I1).
        // I7: cueSheetRaw threaded orthogonally even on container-only path.
        return WitnessOverlayMerger.merge(merger(stem, mimeType, dsfMeta)
            .copy(cueSheetRaw = rawSidecar, lyricCandidates = lyrics))
    }

    /**
     * Build the [WitnessOverlayMerger.Inputs] frame with DSF-common fields populated
     * (fidelity from container; [TrackMetadata.compressionType] null per I5 — DSF is
     * structurally uncompressed raw DSD). Callers `.copy()` in the chosen overlay +
     * picture witness + cueSheetRaw.
     *
     * previously inlined at each
     * build path; extracted here to mirror DFF's pattern and to host the cueSheetRaw
     * passthrough surface.
     */
    private fun merger(
        stem: String,
        mimeType: String,
        dsfMeta: DsfContainerParser.DsfMetadata,
    ): WitnessOverlayMerger.Inputs = WitnessOverlayMerger.Inputs(
        stem = stem,
        mimeType = mimeType,
        fidelity = FidelityWitness(
            sampleRate = dsfMeta.sampleRateHz.toInt(),
            bitDepth = null,                              // DSD has no per-sample bit depth (I5)
            durationMs = dsfMeta.durationMs,
        ),
        textOverlays = emptyList(),
        pictureWitness = null,
        compressionType = null,                           // I5: DSF rows carry no compressionType
        cueSheetRaw = null,
    )

    /**
     * Adapter — DSF P1 ID3v2 overlay. Surfaces title, artist, album, year,
     * trackNumber (from `TRCK`), discNumber (from `TPOS`/`TPA`), and
     * albumArtist (from `TPE2`/`TP2`), genre + four other fields.
     *
     * albumArtist blank-guard is belt-and-braces double-defense (decoder already applies
     * [Id3v2FrameDecoder.decodeTextFrame]'s `.ifBlank { null }` + sentinel filters).
     * Sentinel-defense via [PlaceholderSentinels.albumArtistOrNull]
     * composed with [WatermarkSentinels.albumArtistOrNull]
     * at decoder boundary. Composition order: Placeholder first,
     * Watermark second. Adapter site #7.
     *
     */
    private fun com.voxmachinaaudio.player.data.Id3v2Tags.toTextWitness(): TextWitness = TextWitness(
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

    /** Adapter — DSF P2 MMR overlay (title/artist/album/year only).
     * MMR carries none of the wider tag axes (Category B fallback-tier). */
    private fun com.voxmachinaaudio.player.data.MmrResult.toTextWitness(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = null,
        discNumber = null,
        genre = null,
        // MMR carve-out: fallback-tier reserved (Category B scope-choice)
        albumArtist = null,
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
        // MMR fallback tier carries none of the pressing-display axes either.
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


    /** File-path universal fallback. Logs `niche-fallback`. */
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

    /** URI-path universal fallback. Logs `niche-fallback`. */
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
