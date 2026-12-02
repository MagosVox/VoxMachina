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

package com.voxmachinaaudio.player.audio.mp4

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxmachinaaudio.player.data.FidelityProbeResult
import com.voxmachinaaudio.player.data.FilesystemScanPolicy
import com.voxmachinaaudio.player.data.Mp4IlstDecoder
import com.voxmachinaaudio.player.data.Mp4IlstTags
import com.voxmachinaaudio.player.data.Mp4Mp4aFidelity
import com.voxmachinaaudio.player.data.Mp4StsdDecoder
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
 * Born-quartered MP4 / M4A / AAC metadata extractor.
 *
 * **Cascade:**
 *  1. [Mp4AtomWalker.walk] — locate `moov.udta.meta.ilst`, `stsd`, `mdhd`, and
 *     the `covr` payload absolute file offset.
 *  2. [Mp4IlstDecoder.decode] — decode iTunes text + numeric tags from `ilst`.
 *  3. [Mp4StsdDecoder.decode] — decode codec 4CC + sampleRate (+ bitDepth for
 *     `alac` / `fLaC`; null for `mp4a`).
 *  4. Null-armed TrackMetadata on every failure path; downstream blank-guard
 *     at `MediaAnnalist.buildEntity` / `arbitrateMsSeed` applies the fallback.
 *
 * **Two-source independence:** `ilst`-absent + `mdhd`/`stsd`-present →
 * blank-guard tags + native fidelity; `ilst`-present + `mdhd`/`stsd`-absent →
 * tags surface + probe-threaded fidelity. Decoder layer never short-circuits
 * one source on another's failure.
 *
 * **`compressionType=null` ALWAYS:** for ALL MP4 variants regardless of codec
 * (`mp4a`/`alac`/`fLaC`/`mhm1`/etc.). The field is reserved
 * for DSD discriminators. The stsd codec routes fidelity decisions; it never
 * lands on [TrackMetadata.compressionType].
 *
 * **Contract:** never returns null to dispatch. Malformed MP4
 * (bad ftyp, missing moov, walker rejects) OR raw ADTS `.aac` files
 * (no top-level MP4 atoms — walker returns null) → null-armed [TrackMetadata]
 * (title/artist/album all null); downstream blank-guard at
 * `MediaAnnalist.buildEntity` (FS-walker path) supplies stem + `<unknown>`, or
 * `arbitrateMsSeed` preserves MS truth via the `?:` cascade on the MS-seed
 * path. NO `?: extractViaFfmpegUri` at the dispatch site for any of the three
 * extensions.
 *
 * **Fidelity bypass:** full bypass for `mp4a`/`alac`/`fLaC` stsd codec arms.
 * Unrecognized stsd codecs (`mhm1`/`mha1`/other) fall back to
 * [com.voxmachinaaudio.player.data.SourceFidelityProbe] for sampleRate +
 * durationMs with `bitDepth=null`. Raw ADTS `.aac` → walker returns null →
 * blank-guard with probe-threaded fidelity (partial-bypass shape).
 */
object Mp4Extractor {

    private const val TAG = "Mp4Extractor"
    // The entries whose fidelity this reader takes from `stsd` alone. `ac-3`, `ec-3` and `mlpa`
    // are named by [codecName] but stay out: the probe still supplies their rate, depth and
    // duration as before (TrueHD's true depth comes from it).
    private val RECOGNIZED_CODECS = setOf("mp4a", "alac", "fLaC")

    suspend fun extract(
        uri: Uri,
        displayName: String,
        mimeType: String,
        ctx: ExtractorContext,
        @Suppress("UNUSED_PARAMETER") safLocator: SafLocator? = null,
        pfd: ParcelFileDescriptor? = null,
    ): TrackMetadata {
        val stem = displayName.substringBeforeLast('.', displayName)
        val walkResult: Mp4AtomWalker.Mp4WalkResult? = ctx.withPfdInput(uri, pfd) { _, channel, fileSize ->
            Mp4AtomWalker.walk(channel, fileSize)
        }

        val ilst: Mp4IlstTags? = walkResult?.ilstBody?.let { Mp4IlstDecoder.decode(it) }
        val fidelity: Mp4Mp4aFidelity? =
            walkResult?.let { Mp4StsdDecoder.decode(it.stsdBody, it.mdhdBody) }

        val needsProbe = walkResult == null || fidelity == null ||
            fidelity.codec4cc !in RECOGNIZED_CODECS
        val probe: FidelityProbeResult? = if (needsProbe) probeFidelity(ctx, uri, mimeType) else null

        val sampleRate: Int? = fidelity?.sampleRate ?: probe?.sampleRateHz
        // I16: `mp4a` bitDepth null regardless — probe does NOT overwrite null with a synthesized value.
        val bitDepth: Int? = when (fidelity?.codec4cc) {
            "mp4a" -> null
            "alac", "fLaC" -> fidelity.bitDepth
            else -> probe?.bitDepth
        }
        val durationMs: Long = when {
            fidelity != null && fidelity.durationMs > 0L -> fidelity.durationMs
            else -> probe?.durationMs ?: 0L
        }

        return buildMetadata(
            stem = stem,
            mimeType = mimeType,
            ilst = ilst,
            walkResult = walkResult,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            durationMs = durationMs,
        ).copy(codec = codecName(fidelity?.codec4cc, probe?.codecName))
    }

    /**
     * The codec this reader stores for the first `stsd` entry, in FFmpeg's names. The entries
     * it names itself: `alac` → `"alac"`, `mp4a` → `"aac"`, `fLaC` → `"flac"`;
     * `ac-3` → `"ac3"`, `ec-3` → `"eac3"`, `mlpa` → `"truehd"`.
     * For any other entry (the DTS entries `dtsc`/`dtsh`/`dtsl`/`dtse`
     * included) it is [probeCodec], the codec of the FFmpeg probe [extract] already ran for that
     * entry, only when it is a codec of the witnessed family
     * ([FilesystemScanPolicy.isWitnessedFamilyCodec]); any other probe codec (Opus, PCM) and no
     * probe (the Patient Witness pass, which then asks FFmpeg itself) yield null.
     * Null when the walk found no entry, whatever the probe said. Post-merge `.copy()`
     * only, as the back-cover fields are; [WitnessOverlayMerger] is untouched. Every `mp4a`
     * entry is named `"aac"` whatever its object type: MP3-in-MP4 files as Lossy (as it would
     * by name), and MPEG-4 ALS, which is lossless, files as Lossy with no depth;
     * a DTS stream a muxer wrote under `mp4a` is stored `"aac"` too.
     */
    internal fun codecName(codec4cc: String?, probeCodec: String? = null): String? = when (codec4cc) {
        null -> null
        "alac" -> "alac"
        "mp4a" -> "aac"
        "fLaC" -> "flac"
        "ac-3" -> "ac3"
        "ec-3" -> "eac3"
        "mlpa" -> "truehd"
        else -> probeCodec?.takeIf { FilesystemScanPolicy.isWitnessedFamilyCodec(it) }
    }

    /** File-path overload for symmetry. Routes via [Uri.fromFile] (Folded Cadence pattern). */
    suspend fun extract(file: File, mimeType: String, ctx: ExtractorContext): TrackMetadata {
        val uri = try { Uri.fromFile(file) } catch (_: Throwable) { null }
            ?: return blankGuard(file.nameWithoutExtension, mimeType)
        return extract(uri, file.name, mimeType, ctx)
    }


    internal fun buildMetadata(
        stem: String,
        mimeType: String,
        ilst: Mp4IlstTags?,
        walkResult: Mp4AtomWalker.Mp4WalkResult?,
        sampleRate: Int?,
        bitDepth: Int?,
        durationMs: Long,
    ): TrackMetadata {
        // I5: covr absolute file offset captured by walker; apicSize = data.size - 16.
        // No taint flags on this path today; mp4CovrCorruptTypeIndicator hook reserved
        // per C-I4 for future Mp4AtomWalker corruption detection on covr type indicator.
        val pictureWitness: PictureWitness? =
            if (walkResult?.covrPayloadAbsoluteFileOffset != null && walkResult.covrPayloadSize != null) {
                PictureWitness(
                    absoluteOffset = walkResult.covrPayloadAbsoluteFileOffset,
                    size = walkResult.covrPayloadSize,
                )
            } else null

        // Back-cover: `covr` entry[1], positional
        // convention — [walkResult] already captured it via
        // [Mp4AtomWalker]'s widened `covr` walk. The persisted-vs-reparsed
        // defensive check happens at READ time in [LibrarySyncManager.resolveArt],
        // NOT here — this is the write-time (scan-time) capture of the offset to
        // persist; the read-time re-parse-and-diff is a separate, later act.
        // Computed OUTSIDE WitnessOverlayMerger — a local
        // PictureWitness reuses the SAME taint contract via `.tainted` without ever
        // being passed to the merger.
        val pictureWitnessBack: PictureWitness? =
            if (walkResult?.covrPayloadAbsoluteFileOffsetBack != null &&
                walkResult.covrPayloadSizeBack != null
            ) {
                PictureWitness(
                    absoluteOffset = walkResult.covrPayloadAbsoluteFileOffsetBack,
                    size = walkResult.covrPayloadSizeBack,
                )
            } else null

        // C-I2 precedence: ilst is the sole text source for MP4.
        val merged = WitnessOverlayMerger.merge(
            WitnessOverlayMerger.Inputs(
                stem = stem,
                mimeType = mimeType,
                fidelity = FidelityWitness(sampleRate, bitDepth, durationMs),
                textOverlays = listOfNotNull(ilst?.toTextWitness()),
                pictureWitness = pictureWitness,
                // compressionType=null ALWAYS regardless of stsd codec. Reserved for
                // DSD discriminators. AAC/ALAC/FLAC codec identity
                // routes via LosslessContainerOracle.classifyCodec.
                compressionType = null,
                cueSheetRaw = null,
                // `©lyr`, verbatim passthrough.
                lyricCandidates = ilst?.lyricCandidates.orEmpty(),
            )
        )
        // Post-merge .copy() only, NEVER touches
        // WitnessOverlayMerger (same discipline as apicBackPresent).
        return merged.copy(
            apicOffsetBack = pictureWitnessBack?.takeUnless { it.tainted }?.absoluteOffset,
            apicSizeBack = pictureWitnessBack?.takeUnless { it.tainted }?.size,
            apicBackPresent = pictureWitnessBack != null,
        )
    }

    /**
     * Adapter — MP4 title/artist/album are NOT blank-collapsed, so an
     * empty string survives verbatim into the cascade: the adapter does NOT apply
     * `takeUnless { isBlank() }`. The merger's `firstNotNullOfOrNull` then writes the
     * (possibly empty) string through.
     */
    private fun Mp4IlstTags.toTextWitness(): TextWitness = TextWitness(
        title = title,
        artist = artist,
        album = album,
        year = year,
        trackNumber = trackNumber,
        discNumber = discNumber,
        genre = genre,
        albumArtist = albumArtist,
        // 4 fields from MP4 `©wrt`/`cpil`/`tmpo`/(none for key).
        // MP4 ilst has no widely-standardized initial-key atom; initialKey is structurally null.
        composer = composer,
        compilation = compilation,
        bpm = bpm,
        initialKey = null,
        // Four discriminator fields from MP4
        // `----` freeform atoms (mean=com.apple.iTunes / name=<key>).
        albumMbid = albumMbid,
        albumMedia = albumMedia,
        albumVersion = albumVersion,
        albumCatalogNumber = albumCatalogNumber,
        // Two more fields from MP4 `----`
        // freeform atoms (mean=com.apple.iTunes / name=BARCODE|LABEL).
        albumBarcode = albumBarcode,
        recordLabel = recordLabel,
        // ISRC from MP4
        // `----` freeform atom (mean=com.apple.iTunes / name=ISRC).
        isrc = isrc,
        // Six more
        // fields from MP4 `----` freeform atoms (mean=com.apple.iTunes /
        // name=ORIGINALDATE|STYLE|MusicBrainz Album Release Country|PRODUCER|
        // ENGINEER|MIXER).
        releaseDate = releaseDate,
        style = style,
        country = country,
        producer = producer,
        engineer = engineer,
        mixer = mixer,
    )

    private fun blankGuard(stem: String, mimeType: String): TrackMetadata {
        Log.w(TAG, "mp4-fallback: $stem mime=$mimeType")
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

    private suspend fun probeFidelity(ctx: ExtractorContext, uri: Uri, mimeType: String): FidelityProbeResult? = try {
        ctx.sourceFidelityProbe?.probe(uri, mimeType)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
}
