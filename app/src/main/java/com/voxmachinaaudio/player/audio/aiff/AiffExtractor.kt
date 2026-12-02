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

package com.voxmachinaaudio.player.audio.aiff

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxmachinaaudio.player.data.AiffCommFidelity
import com.voxmachinaaudio.player.data.AiffMetadataDecoder
import com.voxmachinaaudio.player.data.AiffTags
import com.voxmachinaaudio.player.data.FidelityProbeResult
import com.voxmachinaaudio.player.data.Id3v2FrameDecoder
import com.voxmachinaaudio.player.data.Id3v2Tags
import com.voxmachinaaudio.player.data.TrackMetadata
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import com.voxmachinaaudio.player.data.extractors.FidelityWitness
import com.voxmachinaaudio.player.data.extractors.PictureWitness
import com.voxmachinaaudio.player.data.extractors.TextWitness
import com.voxmachinaaudio.player.data.extractors.WitnessOverlayMerger
import com.voxmachinaaudio.player.data.extractors.withPfdInput
import com.voxmachinaaudio.player.data.scan.SafLocator
import java.io.File

/**
 * Born-quartered AIFF / AIFF-C metadata extractor.
 *
 * **Cascade (four-source inline):**
 *  1. [AiffChunkWalker.walk] — locate `COMM`, `NAME`/`AUTH`/`(c) `/`ANNO`,
 *     embedded `ID3 `, and `SSND` chunk header.
 *  2. [AiffMetadataDecoder.decode] — parse `COMM` (fidelity via 80-bit IEEE-754
 *     extended-float, I4) + native text chunks (I5).
 *  3. [Id3v2FrameDecoder.decode] — decode embedded `ID3 ` chunk body.
 *  4. Null-armed TrackMetadata on every failure path (I7); downstream blank-guard
 *     at `MediaAnnalist.buildEntity` / `arbitrateMsSeed` applies the fallback per
 *     the attestation rule.
 *
 * **Field precedence (I6):** embedded `ID3 ` wins over native AIFF chunks
 * (NAME/AUTH/(c) /ANNO) for text fields when both are present. APIC always
 * sourced from `ID3 ` if present.
 *
 * **APIC absolute-offset arithmetic (I6 — LOAD-BEARING):** the embedded `ID3 `
 * chunk floats inside the AIFF FORM tree at an arbitrary offset (same hazard
 * class as WAV, unlike MP3 where ID3v2 is at file offset 0).
 * `apicOffset = id3ChunkBodyAbsoluteFileOffset + picture.offsetWithinChunk`.
 *
 * **I8 `compressionType=null` ALWAYS:** AIFC compression-type 4CC is parsed for
 * diagnostics only — that field is reserved exclusively for the DSD container
 * discriminators. NEVER written to `TrackMetadata.compressionType`.
 *
 * **I7 (I3a contract):** never returns null to dispatch. Malformed AIFF
 * (bad magic, truncated `COMM`, out-of-bounds chunk) → null-armed [TrackMetadata]
 * (title/artist/album all null); downstream blank-guard at
 * `MediaAnnalist.buildEntity` (FS-walker path) supplies stem + `<unknown>`,
 * or `arbitrateMsSeed` preserves MS truth via the `?:` cascade on the MS-seed
 * path. NO `?: extractViaFfmpegUri` at the dispatch site
 *
 * **I/O discipline:** one [withPfdInput] open per [extract] call.
 *
 */
object AiffExtractor {

    private const val TAG = "AiffExtractor"

    suspend fun extract(
        uri: Uri,
        displayName: String,
        mimeType: String,
        ctx: ExtractorContext,
        @Suppress("UNUSED_PARAMETER") safLocator: SafLocator? = null,
        pfd: ParcelFileDescriptor? = null,
    ): TrackMetadata {
        val stem = displayName.substringBeforeLast('.', displayName)
        val result: AiffChunkWalker.AiffWalkResult? = ctx.withPfdInput(uri, pfd) { _, channel, fileSize ->
            AiffChunkWalker.walk(channel, fileSize)
        }

        val tags: AiffTags? = result?.let {
            AiffMetadataDecoder.decode(
                formType = it.formType,
                commBody = it.commChunk,
                nameBody = it.nameChunk,
                authBody = it.authChunk,
                copyBody = it.copyChunk,
                annoBody = it.annoChunk,
            )
        }
        val comm: AiffCommFidelity? = tags?.commFidelity

        val sampleRate: Int?
        val bitDepth: Int?
        val durationMs: Long
        // The decoder name of the probe the non-PCM branches
        // already open (sanitized at the probe), for a 4CC the name table does not list.
        var probeCodec: String? = null
        if (comm != null && comm.isPcmEquivalent) {
            sampleRate = comm.sampleRate
            bitDepth = comm.bitDepth
            durationMs = computeDurationMs(comm.numSampleFrames, comm.sampleRate)
        } else if (comm != null) {
            // Non-PCM AIFC variant: bitDepth honest null; probe for replacement fidelity.
            val probe = probeFidelity(ctx, uri, mimeType)
            probeCodec = probe?.codecName
            sampleRate = probe?.sampleRateHz ?: comm.sampleRate
            bitDepth = probe?.bitDepth
            durationMs = probe?.durationMs ?: computeDurationMs(comm.numSampleFrames, comm.sampleRate)
        } else {
            val probe = probeFidelity(ctx, uri, mimeType)
            probeCodec = probe?.codecName
            sampleRate = probe?.sampleRateHz
            bitDepth = probe?.bitDepth
            durationMs = probe?.durationMs ?: 0L
        }

        val id3: Id3v2Tags? = result?.id3ChunkBody?.let { Id3v2FrameDecoder.decode(it, ctx.id3WalkMode) }
        val id3ChunkAbsOffset = result?.id3ChunkBodyAbsoluteFileOffset

        return buildMetadata(
            stem = stem,
            mimeType = mimeType,
            tags = tags,
            id3 = id3,
            id3ChunkAbsOffset = id3ChunkAbsOffset,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            durationMs = durationMs,
        // PCM (plain AIFF and the PCM-equivalent 4CCs) is named
        // by width and byte order, a listed compressed 4CC by its FFmpeg name, and anything
        // else by the name of the probe opened above, if it gave one. Post-merge copy only.
        ).copy(codec = AiffMetadataDecoder.codecName(comm) ?: probeCodec)
    }

    /** File-path overload for symmetry. Routes via [Uri.fromFile]. */
    suspend fun extract(file: File, mimeType: String, ctx: ExtractorContext): TrackMetadata {
        val uri = try { Uri.fromFile(file) } catch (_: Throwable) { null }
            ?: return blankGuard(file.nameWithoutExtension, mimeType)
        return extract(uri, file.name, mimeType, ctx)
    }

    // ─────────────────────────────────────────────────────────── build

    internal fun buildMetadata(
        stem: String,
        mimeType: String,
        tags: AiffTags?,
        id3: Id3v2Tags?,
        id3ChunkAbsOffset: Long?,
        sampleRate: Int?,
        bitDepth: Int?,
        durationMs: Long,
    ): TrackMetadata {
        // I6 absolute-offset arithmetic — computed here; merger receives the final value
        // Mirrors WAV / FLAC pictureFileOffset / Mp3 tailFileOffset.
        val pic = id3?.picture
        val pictureWitness: PictureWitness? =
            if (pic != null && id3ChunkAbsOffset != null) {
                PictureWitness(
                    absoluteOffset = id3ChunkAbsOffset + pic.offsetWithinChunk.toLong(),
                    size = pic.size,
                    tagLevelUnsyncApplied = id3.tagLevelUnsyncApplied,
                    perFrameUnsyncOnApic = id3.perFrameUnsyncOnApic,
                )
            } else null

        // Precedence: embedded ID3 wins over NAME/AUTH/(c)/ANNO.
        val merged = WitnessOverlayMerger.merge(
            WitnessOverlayMerger.Inputs(
                stem = stem,
                mimeType = mimeType,
                fidelity = FidelityWitness(sampleRate, bitDepth, durationMs),
                textOverlays = listOfNotNull(id3?.toTextWitness(), tags?.toTextWitness()),
                pictureWitness = pictureWitness,
                // I8: compressionType=null ALWAYS. Reserved for the DSD container
                // discriminators. AIFC 4CC stays in AiffCommFidelity diagnostics.
                compressionType = null,
                cueSheetRaw = null,
                // embedded-ID3 USLT/SYLT, verbatim.
                lyricCandidates = id3?.lyricCandidates.orEmpty(),
            )
        )
        // embedded ID3 is the sole back-cover
        // witness on this cascade (native AIFF chunks carry no picture). Post-merge
        // .copy() only — NEVER touches WitnessOverlayMerger.
        // back OFFSET/SIZE: same id3ChunkAbsOffset + offsetWithinChunk
        // arithmetic as the front pictureWitness above. Taint:
        // tagLevelUnsyncApplied taints both slots
        // (whole-tag property), but per-frame unsync does NOT — the back frame's OWN
        // perFrameUnsyncOnBackApic flag gates the back offset independently of the
        // front-scoped perFrameUnsyncOnApic.
        val backPic = id3?.pictureBack
        val backTainted = id3?.tagLevelUnsyncApplied == true || id3?.perFrameUnsyncOnBackApic == true
        return merged.copy(
            apicBackPresent = id3?.sawBackCoverApic == true,
            apicOffsetBack = if (backPic != null && id3ChunkAbsOffset != null && !backTainted) {
                id3ChunkAbsOffset + backPic.offsetWithinChunk.toLong()
            } else null,
            apicSizeBack = if (backPic != null && id3ChunkAbsOffset != null && !backTainted) backPic.size else null,
        )
    }

    /**
     * Adapter — collapses blank strings to null. Surfaces title, artist,
     * album, year, trackNumber (TRCK), discNumber (TPOS/TPA), and albumArtist (TPE2/TP2).
     * genre + composer + compilation + bpm + initialKey surfaced.
     *
     * albumArtist blank-guard is belt-and-braces double-defense (decoder already applies
     * [Id3v2FrameDecoder.decodeTextFrame]'s `.ifBlank { null }` + sentinel filters).
     * Sentinel-defense via [PlaceholderSentinels.albumArtistOrNull]
     * composed with [WatermarkSentinels.albumArtistOrNull]
     * at decoder boundary. Composition order: Placeholder first,
     * Watermark second. Adapter site #6.
     */
    private fun Id3v2Tags.toTextWitness(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = trackNumber,
        discNumber = discNumber,
        // genre de-carve-out + 4 new fields.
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
     * Adapter — collapses blank strings to null. AIFF has NO native album
     * chunk; [TextWitness.album] is structurally null on this overlay (field-level
     * structural-gap discipline).
     *
     * AIFF native chunks have none of the wider tag axes
     * (Category A structural).
     */
    private fun AiffTags.toTextWitness(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = null,                              // AIFF has no native album chunk
        year = year,
        trackNumber = null,
        discNumber = null,
        genre = null,
        // AIFF native chunks carve-out: AIFF/AIFF-C spec has no native album-artist chunk (Category A structural-impossibility)
        albumArtist = null,
        composer = null,
        compilation = null,
        bpm = null,
        initialKey = null,
        // AIFF native chunks carry none of the discriminator
        // axes either (Category A structural).
        albumMbid = null,
        albumMedia = null,
        albumVersion = null,
        albumCatalogNumber = null,
        // AIFF native chunks carry none of the pressing-discriminator axes
        // either (Category A structural).
        albumBarcode = null,
        recordLabel = null,
        // AIFF native chunks carry no ISRC chunk either (Category A structural).
        isrc = null,
        // AIFF native chunks carry none of the further tag axes either
        // (Category A structural).
        releaseDate = null,
        style = null,
        country = null,
        producer = null,
        engineer = null,
        mixer = null,
    )

    private fun blankGuard(stem: String, mimeType: String): TrackMetadata {
        // T-I1: extractors never synthesize sentinels. Null title/artist/album reach the
        // downstream blank-guard site (buildEntity FS-walker / arbitrateMsSeed MS-seed).
        Log.w(TAG, "aiff-fallback: $stem mime=$mimeType")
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

    private fun computeDurationMs(numSampleFrames: Long, sampleRate: Int): Long {
        if (numSampleFrames <= 0L || sampleRate <= 0) return 0L
        return numSampleFrames * 1000L / sampleRate.toLong()
    }

    private suspend fun probeFidelity(ctx: ExtractorContext, uri: Uri, mimeType: String): FidelityProbeResult? = try {
        ctx.sourceFidelityProbe?.probe(uri, mimeType)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
}
