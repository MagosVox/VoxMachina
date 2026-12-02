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

package com.voxmachinaaudio.player.audio.wav

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxmachinaaudio.player.data.FidelityProbeResult
import com.voxmachinaaudio.player.data.Id3v2FrameDecoder
import com.voxmachinaaudio.player.data.Id3v2Tags
import com.voxmachinaaudio.player.data.RiffInfoDecoder
import com.voxmachinaaudio.player.data.RiffInfoTags
import com.voxmachinaaudio.player.data.TrackMetadata
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import com.voxmachinaaudio.player.data.extractors.FidelityWitness
import com.voxmachinaaudio.player.data.extractors.PictureWitness
import com.voxmachinaaudio.player.data.extractors.TextWitness
import com.voxmachinaaudio.player.data.extractors.WitnessOverlayMerger
import com.voxmachinaaudio.player.data.extractors.withPfdInput
import com.voxmachinaaudio.player.data.scan.SafLocator
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Born-quartered WAV metadata extractor.
 *
 * **Cascade (four-source inline):**
 *  1. [RiffChunkWalker.walk] — locate `fmt `, `LIST INFO`, embedded `ID3 `,
 *     and `data` chunk header.
 *  2. Parse `fmt ` body for native audio fidelity (sampleRate / bitDepth /
 *     durationMs from `data` chunk size). `channelCount` is parsed but not
 *     surfaced on TrackMetadata — it flows through BitPerfectScanner.SourceSpec
 *     at engine-level. Three-field bypass.
 *  3. [RiffInfoDecoder.decode] — decode `LIST INFO` text sub-chunks.
 *  4. [Id3v2FrameDecoder.decode] — decode embedded `ID3 ` chunk body.
 *
 * **Field precedence:** embedded `ID3 ` wins over `LIST INFO` for
 * text fields when both are present. APIC always sourced from `ID3 ` if
 * present.
 *
 * **APIC absolute-offset arithmetic (LOAD-BEARING):** the embedded
 * `ID3 ` chunk floats inside the RIFF tree at an arbitrary offset, unlike
 * MP3 where ID3v2 is at file offset 0. `apicOffset` is computed as
 * `id3ChunkBodyAbsoluteFileOffset + id3Picture.offsetWithinChunk`; a zero or chunk-relative base offset reads the wrong bytes.
 *
 * **Witness-bypasses-Probe three-field bypass:** when `fmt ` parses
 * cleanly as PCM family, `sampleRate` / `bitDepth` / `durationMs` come from native parsing
 * without consulting [com.voxmachinaaudio.player.data.SourceFidelityProbe].
 * When `fmt ` is missing or unparseable, the probe is threaded for those
 * three fields. `channelCount` flows through `BitPerfectScanner.SourceSpec`
 * for `SongEntity.channels` and is not carried on [TrackMetadata].
 *
 * **Never null.** Malformed RIFF emits a
 * null-armed [TrackMetadata] (title/artist/album all null); downstream
 * blank-guard at `MediaAnnalist.buildEntity` (FS-walker path) supplies stem +
 * `<unknown>`, or `arbitrateMsSeed` preserves MS truth via the `?:` cascade on
 * the MS-seed path. The dispatch arm carries no `?: extractViaFfmpegUri`.
 *
 * **I/O discipline:** one [withPfdInput] open per [extract] call. All chunk
 * reads share the single PFD lifecycle.
 *
 * **Compressed-WAV variants:** non-PCM `wFormatTag` values, and an EXTENSIBLE sub-format
 * that is neither PCM nor float, fall back to
 * [com.voxmachinaaudio.player.data.SourceFidelityProbe] for the fidelity fields, depth
 * included; with no probe the depth is null. The stored codec is the tag's name in
 * [NON_PCM_CODEC_NAMES] when listed (it outranks the probe's), else the probe's, null with no
 * probe.
 */
object WavExtractor {

    private const val TAG = "WavExtractor"

    private const val WAVE_FORMAT_PCM = 0x0001
    private const val WAVE_FORMAT_IEEE_FLOAT = 0x0003
    private const val WAVE_FORMAT_EXTENSIBLE = 0xFFFE

    /**
     * Non-PCM `wFormatTag` values → FFmpeg codec names (as FFmpeg's `riff.c` pairs them), the
     * codec this reader records for a compressed WAV. Only
     * names the lossless container oracle's codec table classifies are listed (a closure test pins each
     * one inside `LosslessContainerOracle.classifyCodec`). An unlisted non-PCM tag records no
     * codec: a null codec classifies by MIME exactly as before, where an unknown name would
     * turn the row UNKNOWN. PCM-family tags are named by [pcmCodecName].
     */
    internal val NON_PCM_CODEC_NAMES: Map<Int, String> = mapOf(
        0x0002 to "adpcm_ms",        // WAVE_FORMAT_ADPCM (Microsoft ADPCM)
        0x0006 to "pcm_alaw",        // WAVE_FORMAT_ALAW (G.711 A-law)
        0x0007 to "pcm_mulaw",       // WAVE_FORMAT_MULAW (G.711 μ-law)
        0x0011 to "adpcm_ima_wav",   // WAVE_FORMAT_IMA_ADPCM (IMA / DVI ADPCM)
        0x0020 to "adpcm_yamaha",    // WAVE_FORMAT_YAMAHA_ADPCM
    )

    /**
     * Extract WAV metadata from a [Uri] (SAF-primary path).
     *
     * Nullable signature for dispatch-shape parity; in practice never returns null
     * (never-null contract: emits null-armed TrackMetadata on every failure path; downstream
     * blank-guard at buildEntity/arbitrateMsSeed applies the fallback).
     */
    suspend fun extract(
        uri: Uri,
        displayName: String,
        mimeType: String,
        ctx: ExtractorContext,
        @Suppress("UNUSED_PARAMETER") safLocator: SafLocator? = null,
        pfd: ParcelFileDescriptor? = null,
    ): TrackMetadata {
        val stem = displayName.substringBeforeLast('.', displayName)
        val result: RiffChunkWalker.RiffWalkResult? = ctx.withPfdInput(uri, pfd) { _, channel, fileSize ->
            RiffChunkWalker.walk(channel, fileSize)
        }

        val fmt = result?.fmtChunk?.let { parseFmt(it) }

        // Audio fidelity: when fmt parses cleanly, native witness wins (three-field
        // bypass). Otherwise thread the probe.
        val sampleRate: Int?
        val bitDepth: Int?
        val durationMs: Long
        // The decoder name of the probe this branch already opened (sanitized at the probe), for a tag the name table does not list.
        var probeCodec: String? = null
        if (fmt != null && fmt.isPcmFamily) {
            sampleRate = fmt.sampleRate
            bitDepth = fmt.bitDepth
            durationMs = computeDurationMs(result.dataChunkSize, fmt.byteRate)
        } else {
            val probe = probeFidelity(ctx, uri, mimeType)
            probeCodec = probe?.codecName
            sampleRate = probe?.sampleRateHz ?: fmt?.sampleRate
            // Compressed-WAV variants (ADPCM / ALAW / MULAW): honest null bitDepth.
            bitDepth = probe?.bitDepth
            durationMs = probe?.durationMs ?: computeDurationMs(result?.dataChunkSize, fmt?.byteRate)
        }

        val info: RiffInfoTags? = result?.listInfoChunk?.let { RiffInfoDecoder.decode(it) }
        val id3: Id3v2Tags? = result?.id3ChunkBody?.let { Id3v2FrameDecoder.decode(it, ctx.id3WalkMode) }
        val id3ChunkAbsOffset = result?.id3ChunkBodyAbsoluteFileOffset

        return buildMetadata(
            stem = stem,
            mimeType = mimeType,
            info = info,
            id3 = id3,
            id3ChunkAbsOffset = id3ChunkAbsOffset,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            durationMs = durationMs,
        ).copy(codec = codecName(fmt) ?: probeCodec)
    }

    /**
     * The codec a parsed `fmt ` chunk names: for a PCM-family
     * tag, [pcmCodecName]; otherwise the FFmpeg name of a listed non-PCM `wFormatTag`
     * ([NON_PCM_CODEC_NAMES]). Null for an unlisted tag, a PCM width with no FFmpeg name, and no
     * chunk. A PCM read thus names PCM, so the witness cascade overwrites a stale lossy
     * codec. Post-merge `.copy()` only; WitnessOverlayMerger is untouched.
     */
    internal fun codecName(fmt: FmtChunk?): String? = when {
        fmt == null -> null
        fmt.isPcmFamily -> pcmCodecName(fmt)
        else -> NON_PCM_CODEC_NAMES[fmt.wFormatTag]
    }

    /**
     * FFmpeg's name for a PCM-family WAV, chosen as FFmpeg's `riff.c` chooses it: by the
     * container width (`wBitsPerSample` rounded up to whole bytes, not the valid bits), integer
     * or IEEE float (the tag, or for EXTENSIBLE its sub-format), little-endian; one byte is
     * unsigned (`pcm_u8`). Null for a width or sub-format with no name in the lossless container oracle's
     * codec table.
     */
    internal fun pcmCodecName(fmt: FmtChunk): String? {
        val bytes = (fmt.containerBits + 7) / 8
        return when (fmt.pcmSampleFormat) {
            PcmSampleFormat.INTEGER -> when (bytes) {
                1 -> "pcm_u8"
                2 -> "pcm_s16le"
                3 -> "pcm_s24le"
                4 -> "pcm_s32le"
                8 -> "pcm_s64le"
                else -> null
            }
            PcmSampleFormat.FLOAT -> when (bytes) {
                4 -> "pcm_f32le"
                8 -> "pcm_f64le"
                else -> null
            }
            null -> null
        }
    }

    /** A PCM-family WAV's sample format: integer or IEEE float. */
    internal enum class PcmSampleFormat { INTEGER, FLOAT }

    /** File-path overload for symmetry. Routes via [Uri.fromFile] (Folded Cadence pattern). */
    suspend fun extract(file: File, mimeType: String, ctx: ExtractorContext): TrackMetadata {
        val uri = try { Uri.fromFile(file) } catch (_: Throwable) { null }
            ?: return blankGuard(file.nameWithoutExtension, mimeType, null, null, null, 0L)
        return extract(uri, file.name, mimeType, ctx)
    }


    /**
     * Assemble the [TrackMetadata]. ID3v2 wins over LIST INFO for text fields when both
     * present. APIC sourced from ID3 if present, with absolute-offset arithmetic
     * (I9: `apicOffset = id3ChunkAbsOffset + picture.offsetWithinChunk`).
     */
    internal fun buildMetadata(
        stem: String,
        mimeType: String,
        info: RiffInfoTags?,
        id3: Id3v2Tags?,
        id3ChunkAbsOffset: Long?,
        sampleRate: Int?,
        bitDepth: Int?,
        durationMs: Long,
    ): TrackMetadata {
        // I9 absolute-offset arithmetic — computed here because the extractor knows the
        // chunk base offset. Merger receives a final absolute value (C-I4).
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

        // Embedded ID3 wins over LIST INFO for text fields.
        val merged = WitnessOverlayMerger.merge(
            WitnessOverlayMerger.Inputs(
                stem = stem,
                mimeType = mimeType,
                fidelity = FidelityWitness(sampleRate, bitDepth, durationMs),
                textOverlays = listOfNotNull(id3?.toTextWitness(), info?.toTextWitness()),
                pictureWitness = pictureWitness,
                compressionType = null,           // I5 + I6 SubFormat note
                cueSheetRaw = null,               // I11
                // Embedded-ID3 USLT/SYLT, verbatim.
                lyricCandidates = id3?.lyricCandidates.orEmpty(),
            )
        )
        // Embedded ID3 is the sole back-cover witness on this cascade (RIFF INFO has no picture subchunk).
        // Post-merge .copy() only — NEVER touches WitnessOverlayMerger.
        // Back OFFSET/SIZE: same id3ChunkAbsOffset + offsetWithinChunk arithmetic as the front pictureWitness
        // above. Taint: tagLevelUnsyncApplied taints both slots (whole-tag property), but per-frame unsync does
        // NOT — the back frame's OWN perFrameUnsyncOnBackApic flag gates the back offset independently of the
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
     * Adapter — WAV ID3v2 overlay. Surfaces title, artist, album, year, trackNumber
     * (TRCK), discNumber (TPOS/TPA), and albumArtist (TPE2/TP2).
     * genre + composer + compilation + bpm + initialKey are surfaced as well.
     *
     * albumArtist blank-guard is belt-and-braces double-defense (decoder already applies
     * [Id3v2FrameDecoder.decodeTextFrame]'s `.ifBlank { null }` + sentinel filters).
     * Sentinel-defense via [PlaceholderSentinels.albumArtistOrNull] composed with
     * [WatermarkSentinels.albumArtistOrNull] at decoder boundary. Composition order: Placeholder first,
     * Watermark second. Adapter site #5.
     */
    private fun Id3v2Tags.toTextWitness(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = trackNumber,
        discNumber = discNumber,
        // Genre: sentinel-defended at decoder boundary.
        genre = genre?.takeUnless { it.isBlank() },
        albumArtist = albumArtist?.takeUnless { it.isBlank() },
        composer = composer?.takeUnless { it.isBlank() },
        compilation = compilation,
        bpm = bpm,
        initialKey = initialKey?.takeUnless { it.isBlank() },
        // Four discriminator fields from ID3v2 TXXX (desc-dispatched) / TMED (direct frame-id).
        albumMbid = albumMbid?.takeUnless { it.isBlank() },
        albumMedia = albumMedia?.takeUnless { it.isBlank() },
        albumVersion = albumVersion?.takeUnless { it.isBlank() },
        albumCatalogNumber = albumCatalogNumber?.takeUnless { it.isBlank() },
        // Two more fields from ID3v2 TXXX (desc-dispatched) / TPUB (direct frame).
        albumBarcode = albumBarcode?.takeUnless { it.isBlank() },
        recordLabel = recordLabel?.takeUnless { it.isBlank() },
        // ISRC from embedded ID3v2 TSRC/TRC.
        isrc = isrc?.takeUnless { it.isBlank() },
        // Six more fields from embedded ID3v2 TDOR/TORY (direct frame) / TXXX (desc-dispatched).
        releaseDate = releaseDate?.takeUnless { it.isBlank() },
        style = style?.takeUnless { it.isBlank() },
        country = country?.takeUnless { it.isBlank() },
        producer = producer?.takeUnless { it.isBlank() },
        engineer = engineer?.takeUnless { it.isBlank() },
        mixer = mixer?.takeUnless { it.isBlank() },
    )

    /** Adapter — collapses blank strings to null (cascade parity).
     * Surfaces RIFF IGNR (`genre`); other new fields structurally
     * absent from RIFF INFO (no composer / compilation / BPM / key subchunks). */
    private fun RiffInfoTags.toTextWitness(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = trackNumber,
        discNumber = null,
        // Surface RIFF INFO IGNR; merger's firstNotNullOfOrNull cascades [id3, info] so IGNR fills when ID3v2
        // TCON is absent. RIFF INFO spec has no sentinel-axis distinction — pass through with blank-guard.
        genre = genre?.takeUnless { it.isBlank() },
        // RIFF INFO carve-out: RIFF INFO spec has no album-artist subchunk (Category A structural-impossibility)
        albumArtist = null,
        // RIFF INFO spec has no composer / compilation / BPM / key subchunks (Category A structural).
        composer = null,
        compilation = null,
        bpm = null,
        initialKey = null,
        // RIFF INFO spec has no discriminator subchunks either (Category A structural).
        albumMbid = null,
        albumMedia = null,
        albumVersion = null,
        albumCatalogNumber = null,
        // RIFF INFO spec has no pressing-provenance subchunks either (Category A structural).
        albumBarcode = null,
        recordLabel = null,
        // RIFF INFO spec has no ISRC subchunk either (Category A structural).
        isrc = null,
        // RIFF INFO spec has none of these additional fields either (structural).
        releaseDate = null,
        style = null,
        country = null,
        producer = null,
        engineer = null,
        mixer = null,
    )

    /** Blank-guard helper for outermost failure paths (Uri-construction failure, etc.). */
    private fun blankGuard(
        stem: String,
        mimeType: String,
        sampleRate: Int?,
        bitDepth: Int?,
        @Suppress("UNUSED_PARAMETER") apicOffset: Long?,
        durationMs: Long,
    ): TrackMetadata {
        Log.w(TAG, "wav-fallback: $stem mime=$mimeType")
        return TrackMetadata(
            title = null,
            artist = null,
            album = null,
            durationMs = durationMs,
            mimeType = mimeType,
            bitDepth = bitDepth,
            sampleRate = sampleRate,
            year = null,
        )
    }


    /** Parsed fields from a WAV `fmt ` chunk body. */
    internal data class FmtChunk(
        val wFormatTag: Int,
        val sampleRate: Int,
        val byteRate: Int,
        val bitDepth: Int?,
        val isPcmFamily: Boolean,
        /** `wBitsPerSample`, the container width. */
        val containerBits: Int = 0,
        /**
         * Integer or float for a PCM-family tag (EXTENSIBLE by its sub-format GUID); null for a non-PCM tag,
         * an EXTENSIBLE sub-format that is neither (not PCM family), and an EXTENSIBLE body too short to carry a
         * sub-format.
         */
        val pcmSampleFormat: PcmSampleFormat? = null,
    )

    /**
     * Parse a `fmt ` chunk body. Returns null on truncation.
     *
     * For [WAVE_FORMAT_EXTENSIBLE] the `wValidBitsPerSample` (offset 18 of body) is
     * used in preference to `wBitsPerSample` (offset 14) — closes the 24-in-32 case.
     */
    internal fun parseFmt(body: ByteArray): FmtChunk? {
        if (body.size < 16) return null
        val buf = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        val wFormatTag = buf.short.toInt() and 0xFFFF
        @Suppress("UNUSED_VARIABLE")
        val nChannels = buf.short.toInt() and 0xFFFF
        val sampleRate = buf.int
        val byteRate = buf.int
        @Suppress("UNUSED_VARIABLE")
        val nBlockAlign = buf.short.toInt() and 0xFFFF
        val wBitsPerSample = buf.short.toInt() and 0xFFFF

        // The EXTENSIBLE sub-format GUID's first two bytes (offset 24 of body) carry its format
        // tag; null when the body is too short to carry them.
        val subFormatTag: Int? = if (wFormatTag == WAVE_FORMAT_EXTENSIBLE && body.size >= 26) {
            ByteBuffer.wrap(body, 24, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
        } else {
            null
        }

        // An EXTENSIBLE `fmt ` whose sub-format is present and is neither PCM nor IEEE float (DTS, AC-3, or any
        // other) is not PCM family, so it takes the probe branch. One too short to carry a sub-format stays PCM
        // family.
        val isPcmFamily = wFormatTag == WAVE_FORMAT_PCM ||
            wFormatTag == WAVE_FORMAT_IEEE_FLOAT ||
            (wFormatTag == WAVE_FORMAT_EXTENSIBLE &&
                (subFormatTag == null || subFormatTag == WAVE_FORMAT_PCM || subFormatTag == WAVE_FORMAT_IEEE_FLOAT))

        val bitDepth: Int? = when {
            !isPcmFamily -> null
            wFormatTag == WAVE_FORMAT_EXTENSIBLE && body.size >= 20 -> {
                // wValidBitsPerSample at offset 18 of body (start of the Extensible
                // extension after cbSize at offset 16).
                val valid = ByteBuffer.wrap(body, 18, 2).order(ByteOrder.LITTLE_ENDIAN)
                    .short.toInt() and 0xFFFF
                if (valid > 0) valid else wBitsPerSample.takeIf { it > 0 }
            }
            else -> wBitsPerSample.takeIf { it > 0 }
        }

        val pcmSampleFormat: PcmSampleFormat? = when (wFormatTag) {
            WAVE_FORMAT_PCM -> PcmSampleFormat.INTEGER
            WAVE_FORMAT_IEEE_FLOAT -> PcmSampleFormat.FLOAT
            WAVE_FORMAT_EXTENSIBLE -> when (subFormatTag) {
                WAVE_FORMAT_PCM -> PcmSampleFormat.INTEGER
                WAVE_FORMAT_IEEE_FLOAT -> PcmSampleFormat.FLOAT
                else -> null
            }
            else -> null
        }

        return FmtChunk(
            wFormatTag = wFormatTag,
            sampleRate = sampleRate.takeIf { it > 0 } ?: return null,
            byteRate = byteRate,
            bitDepth = bitDepth,
            isPcmFamily = isPcmFamily,
            containerBits = wBitsPerSample,
            pcmSampleFormat = pcmSampleFormat,
        )
    }

    /** `durationMs = dataChunkSize * 1000 / byteRate`. */
    private fun computeDurationMs(dataChunkSize: Long?, byteRate: Int?): Long {
        if (dataChunkSize == null || dataChunkSize <= 0L) return 0L
        if (byteRate == null || byteRate <= 0) return 0L
        return dataChunkSize * 1000L / byteRate.toLong()
    }

    private suspend fun probeFidelity(ctx: ExtractorContext, uri: Uri, mimeType: String): FidelityProbeResult? = try {
        ctx.sourceFidelityProbe?.probe(uri, mimeType)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
}
