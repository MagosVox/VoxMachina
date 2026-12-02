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

package com.voxmachinaaudio.player.audio.flac

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxmachinaaudio.player.data.Id3v2Tags
import com.voxmachinaaudio.player.data.Id3WalkMode
import com.voxmachinaaudio.player.data.LeadingId3Detector
import com.voxmachinaaudio.player.data.TrackMetadata
import com.voxmachinaaudio.player.data.VorbisCommentDecoder
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import com.voxmachinaaudio.player.data.extractors.FidelityWitness
import com.voxmachinaaudio.player.data.extractors.PictureWitness
import com.voxmachinaaudio.player.data.extractors.TextWitness
import com.voxmachinaaudio.player.data.extractors.WitnessOverlayMerger
import com.voxmachinaaudio.player.data.extractors.STREAM_BUFFER_BYTES
import com.voxmachinaaudio.player.data.extractors.toTextWitnessId3v2
import com.voxmachinaaudio.player.data.lyrics.lyricCandidates
import com.voxmachinaaudio.player.data.extractors.withPfdInput
import com.voxmachinaaudio.player.data.scan.SafLocator
import java.io.File
import java.io.InputStream
import java.io.PushbackInputStream

/**
 * Born-quartered FLAC metadata extractor.
 *
 * Reads FLAC metadata directly via [FlacMetadataBlockWalker] — bypassing FFmpeg and
 * [com.voxmachinaaudio.player.data.SourceFidelityProbe] for the tag/fidelity fields —
 * so that the `cueSheetRaw` passthrough field can be populated from the FLAC CUESHEET
 * metadata block or from a Vorbis Comment `CUESHEET=` tag value, neither of which is
 * surfaced by FFmpeg or [FlacNativeBridge.getSourceInfo].
 *
 * Priority cascade:
 *  1. **Vorbis Comment block** (FLAC metadata block type 4): title, artist, album, year,
 *     trackNumber, discNumber from Vorbis Comment tags.
 *  2. **Null text fields** when no Vorbis Comment block is present or all text tags are
 *     blank: title/artist/album emitted as null; downstream blank-guard at
 *     `MediaAnnalist.buildEntity` (FS-walker path) supplies stem + `<unknown>`, or
 *     `arbitrateMsSeed` preserves MS truth via the `?:` cascade on the MS-seed path
 *
 * Audio properties (sampleRate, bitDepth, durationMs) always come from STREAMINFO —
 * the authoritative FLAC source. The walker extracts them without any FFmpeg round-trip.
 *
 * Cover art: [TrackMetadata.apicOffset] + [TrackMetadata.apicSize] are set when a PICTURE
 * metadata block is present, pointing at the absolute file offset of the block body.
 * RAF-based cover-art retrieval by [com.voxmachinaaudio.player.audio.metadata.AlbumArtExtractor]
 * reads raw PICTURE block bytes (FLAC PICTURE block structure, §11 — same as
 * `METADATA_BLOCK_PICTURE` Vorbis Comment base64 format, but unencoded).
 *
 * CUE sheet: [TrackMetadata.cueSheetRaw] is set from:
 *  (a) FLAC CUESHEET metadata block (binary → ISO-8859-1 passthrough; block form wins),
 *  (b) Vorbis Comment `CUESHEET=` tag value (text directly).
 * If both are present, the CUESHEET block wins per FLAC spec precedence (already enforced
 * by [FlacMetadataBlockWalker]).
 *
 * **Never returns null** — [TrackMetadata.cueSheetRaw] being the new field, and all
 * extraction paths are best-effort with graceful fallback. Any parse failure returns
 * [uriFallback] / [fileFallback].
 *
 * **Invariant I5:** [TrackMetadata.compressionType] is null for FLAC rows. FLAC is lossless
 * PCM; the `isDsd` and `compressionType` columns are for DSD-specific discrimination.
 *
 */
object FlacExtractor {

    private const val TAG = "FlacExtractor"

    /**
     * Extract FLAC metadata from a [File] (SOURCE_FILESYSTEM / legacy file-path).
     *
     * Never returns null — any failure returns [fileFallback].
     */
    fun extract(file: File, mimeType: String, ctx: ExtractorContext): TrackMetadata {
        return try {
            val meta = file.inputStream().use { stream ->
                buildFromStream(stream, file.nameWithoutExtension, mimeType, ctx.id3WalkMode)
            }
            meta ?: fileFallback(file, mimeType)
        } catch (e: Exception) {
            Log.w(TAG, "flac-extract-file-failed: ${file.name}", e)
            fileFallback(file, mimeType)
        }
    }

    /**
     * Extract FLAC metadata from a [Uri] (SAF-primary path).
     *
     * Never returns null — any failure returns [uriFallback].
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
        return try {
            val meta = ctx.withPfdInput(uri, pfd) { fis, _, _ ->
                buildFromStream(fis.buffered(STREAM_BUFFER_BYTES), stem, mimeType, ctx.id3WalkMode)
            }
            meta ?: uriFallback(displayName, mimeType)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "flac-extract-oom: $displayName", e)
            uriFallback(displayName, mimeType)
        } catch (e: Throwable) {
            Log.w(TAG, "flac-extract-failed: $displayName", e)
            uriFallback(displayName, mimeType)
        }
    }


    /**
     * Shared per-extractor core both [extract] overloads feed (architect-reviewer's
     * "converge the walk" reshape — the same idiom [com.voxmachinaaudio.player.audio.dsd.DsfExtractor]
     * already applies via `buildFromId3`). The File/Uri divergence is reduced to the
     * ONE essential fork — acquiring the stream — before this point; from here there is
     * exactly ONE [LeadingId3Detector.detectAndConsume] call and ONE [FlacMetadataBlockWalker.walk]
     * call, structurally impossible to half-wire.
     *
     * Detects and consumes a leading ID3v2 tag (if present) BEFORE the container walk —
     * retiring the original defect (the naive shape walked at offset 0 and rejected any file with a
     * leading tag before an overlay could ever be built). [stream] is wrapped in a
     * [PushbackInputStream] so a declined/absent tag leaves the stream exactly as it
     * was on entry — the walker still sees `fLaC` at its expected position.
     */
    private fun buildFromStream(
        stream: InputStream,
        stem: String,
        mimeType: String,
        id3Mode: Id3WalkMode,
    ): TrackMetadata? {
        val pushback = PushbackInputStream(stream, LeadingId3Detector.PUSHBACK_BUFFER_BYTES)
        val id3 = LeadingId3Detector.detectAndConsume(pushback, id3Mode)
        val walkResult = FlacMetadataBlockWalker.walk(pushback, fileOffset = id3?.skippedBytes ?: 0L)
            ?: return null
        return buildMetadata(stem, mimeType, walkResult, id3?.tags)
    }


    /**
     * Builds the row from a walked metadata chain. `internal`
     * so [com.voxmachinaaudio.player.audio.ogg.OggExtractor] builds an Ogg-FLAC row
     * through the same path, from the chain it rebuilds out of the Ogg mapping's header
     * packets; it forces the picture outputs off and sets the codec afterwards, so FLAC rows
     * are unchanged here.
     */
    internal fun buildMetadata(
        stem: String,
        mimeType: String,
        result: FlacMetadataBlockWalker.FlacWalkResult,
        id3: Id3v2Tags?,
    ): TrackMetadata {
        val vc: VorbisCommentDecoder.VorbisCommentResult? = result.vorbisComment
        val si = result.streamInfo

        val bitDepth = si.bitsPerSample.takeIf { it > 0 }

        // FLAC PICTURE block: absolute offset is precomputed by the metadata-block walker.
        // No taint flags on this path (FLAC has no unsync analog).
        val pictureWitness: PictureWitness? =
            if (result.pictureFileOffset != null && result.pictureBodySize != null) {
                PictureWitness(
                    absoluteOffset = result.pictureFileOffset,
                    size = result.pictureBodySize,
                )
            } else null

        // Precedence: Vorbis Comment wins; leading ID3v2 fills nulls.
        // Vorbis FIRST so the merger's per-field
        // first-non-null-wins makes the ID3v2 overlay fill ONLY the fields
        // Vorbis left null — a present Vorbis value is never overridden.
        return WitnessOverlayMerger.merge(
            WitnessOverlayMerger.Inputs(
                stem = stem,
                mimeType = mimeType,
                fidelity = FidelityWitness(si.sampleRateHz, bitDepth, si.durationMs),
                textOverlays = listOfNotNull(vc?.toTextWitness(), id3?.toTextWitnessId3v2()),
                pictureWitness = pictureWitness,
                compressionType = null,   // I5: FLAC is PCM-lossless; no DSD discriminator
                cueSheetRaw = result.cueSheetRaw,
                // leading-ID3 candidates, then Vorbis
                // LYRICS / UNSYNCEDLYRICS from `raw`. A verbatim passthrough.
                lyricCandidates = id3?.lyricCandidates.orEmpty() + vc.lyricCandidates(),
            )
            // back-presence threaded via post-merge
            // copy (merger + PictureWitness deliberately untouched).
            // back OFFSET/SIZE threaded the same way. FLAC-native back only
            // (result.pictureFileOffsetBack) — a leading-ID3 back offset is out of
            // scope, mirroring the front slot's own FLAC-native-only capture (the
            // leading ID3 is consulted for text/sawBackCoverApic only, never offsets).
        ).copy(
            apicBackPresent = result.backPicturePresent || id3?.sawBackCoverApic == true,
            apicOffsetBack = result.pictureFileOffsetBack,
            apicSizeBack = result.pictureBodySizeBack,
        )
    }

    /**
     * Adapter — collapses blank text to null. Surfaces title, artist, album,
     * year, trackNumber (from `TRACKNUMBER`), discNumber (from `DISCNUMBER`), and
     * albumArtist (from `ALBUMARTIST` / `ALBUM ARTIST` / `ALBUM_ARTIST`) from the
     * parsed [VorbisCommentDecoder.VorbisCommentResult].
     * Genre and four other fields also surface.
     *
     * albumArtist is passed through directly: the decoder already applies blank-guard
     * and [PlaceholderSentinels.albumArtistOrNull] sentinel-defense at decode time
     *
     * adapter site #2.
     */
    private fun VorbisCommentDecoder.VorbisCommentResult.toTextWitness(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = trackNumber,
        discNumber = discNumber,
        // genre de-carve-out + 4 new fields threading.
        genre = genre,
        albumArtist = albumArtist,
        composer = composer,
        compilation = compilation,
        bpm = bpm,
        initialKey = initialKey,
        // Four discriminator fields from Vorbis
        // Comment (MUSICBRAINZ_ALBUMID / MEDIA / VERSION|SUBTITLE / CATALOGNUMBER).
        albumMbid = albumMbid,
        albumMedia = albumMedia,
        albumVersion = albumVersion,
        albumCatalogNumber = albumCatalogNumber,
        // Two more fields from Vorbis Comment
        // (BARCODE / LABEL|ORGANIZATION).
        albumBarcode = albumBarcode,
        recordLabel = recordLabel,
        // ISRC from
        // Vorbis Comment (ISRC).
        isrc = isrc,
        // Six more
        // fields from Vorbis Comment (ORIGINALDATE/STYLE/RELEASECOUNTRY/PRODUCER/
        // ENGINEER/MIXER).
        releaseDate = releaseDate,
        style = style,
        country = country,
        producer = producer,
        engineer = engineer,
        mixer = mixer,
    )

    // -------------------------------------------------------------------------
    // Fallback helpers
    // -------------------------------------------------------------------------

    private fun fileFallback(file: File, mimeType: String): TrackMetadata = nicheFallback(file.name, mimeType)

    private fun uriFallback(displayName: String, mimeType: String): TrackMetadata = nicheFallback(displayName, mimeType)

    /**
     * Shared fallback body — [fileFallback]/[uriFallback] were byte-identical aside
     * from the logged name.
     */
    private fun nicheFallback(name: String, mimeType: String): TrackMetadata {
        Log.w(TAG, "niche-fallback: $name mime=$mimeType")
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
