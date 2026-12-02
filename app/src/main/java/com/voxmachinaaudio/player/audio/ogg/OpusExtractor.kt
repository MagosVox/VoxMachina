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

package com.voxmachinaaudio.player.audio.ogg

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
 * Born-quartered Opus metadata extractor.
 *
 * Reads Vorbis Comment–style tags from an OGG/Opus stream by:
 *  1. Reassembling the first two OGG packets via [OggPageWalker].
 *  2. Parsing packet 1 (the OpusHead identification header) per RFC 7845 §5.1:
 *     - magic `OpusHead` (8 bytes)
 *     - version (1 byte)
 *     - channelCount (1 byte)
 *     - pre-skip (2 bytes LE, skipped)
 *     - inputSampleRate (4 bytes LE) — original (pre-encode) rate; Opus always decodes at 48 kHz
 *     - output_gain (2 bytes LE, skipped)
 *     - mapping_family (1 byte, skipped)
 *  3. Parsing packet 2 (the OpusTags comment header) per RFC 7845 §5.2:
 *     - magic `OpusTags` (8 bytes)
 *     - vendor-string length (4 bytes LE) + vendor-string bytes
 *     - comment vector: exactly the Vorbis Comment format from offset 8
 *     Passed to [VorbisCommentDecoder.decode] at offset 8.
 *
 * sampleRate: Opus always decodes at 48 000 Hz regardless of the inputSampleRate field.
 * [TrackMetadata.sampleRate] is set to 48 000 unconditionally for Opus files.
 *
 * Duration: same constraint as [OggExtractor] — requires last-page granule seek. Deferred.
 * Duration falls back to 0L; [com.voxmachinaaudio.player.data.SourceFidelityProbe] or
 * MediaStore seeds carry the authoritative value.
 *
 * **Never returns null** — any failure returns [uriFallback] / [fileFallback].
 *
 * **Invariant:** [TrackMetadata.compressionType] is null for Opus rows.
 */
object OpusExtractor {

    private const val TAG = "OpusExtractor"
    private const val OPUS_SAMPLE_RATE_HZ = 48_000

    private val OPUS_HEAD_MAGIC = "OpusHead".toByteArray(Charsets.US_ASCII)  // 8 bytes
    private val OPUS_TAGS_MAGIC = "OpusTags".toByteArray(Charsets.US_ASCII)  // 8 bytes

    /**
     * Extract Opus metadata from a [File] (SOURCE_FILESYSTEM / legacy file-path).
     *
     * Never returns null.
     */
    fun extract(file: File, mimeType: String, ctx: ExtractorContext): TrackMetadata {
        return try {
            val meta = file.inputStream().use { stream -> buildFromStream(stream, file.nameWithoutExtension, mimeType, ctx.id3WalkMode) }
            meta ?: fileFallback(file, mimeType)
        } catch (e: Exception) {
            Log.w(TAG, "opus-extract-file-failed: ${file.name}", e)
            fileFallback(file, mimeType)
        }
    }

    /**
     * Extract Opus metadata from a [Uri] (SAF-primary path).
     *
     * Never returns null.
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
            val base = ctx.withPfdInput(uri, pfd) { fis, _, _ ->
                buildFromStream(fis.buffered(STREAM_BUFFER_BYTES), stem, mimeType, ctx.id3WalkMode)
            } ?: return uriFallback(displayName, mimeType)
            // Witness-bypasses-Probe fidelity-completeness corollary — OpusExtractor hasn't
            // earned full bypass until last-page granule seek lands (future gate); probe
            // carries duration only.
            val durationMs = ctx.sourceFidelityProbe?.probe(uri, mimeType)?.durationMs ?: 0L
            if (durationMs > 0L) base.copy(durationMs = durationMs) else base
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "opus-extract-oom: $displayName", e)
            uriFallback(displayName, mimeType)
        } catch (e: Throwable) {
            Log.w(TAG, "opus-extract-failed: $displayName", e)
            uriFallback(displayName, mimeType)
        }
    }


    /**
     * Shared per-extractor core both [extract] overloads feed.
     * Detects and consumes a leading ID3v2 tag (if
     * present) BEFORE [OggPageWalker.readPackets]. [OggPageWalker]
     * has no absolute-offset state (it checks `OggS` at the CURRENT stream position),
     * so pre-skipping the leading tag is sufficient — no walker change needed. [stream]
     * is wrapped in a [PushbackInputStream] so a declined/absent tag leaves the stream
     * exactly as it was on entry.
     */
    private fun buildFromStream(
        stream: InputStream,
        stem: String,
        mimeType: String,
        id3Mode: Id3WalkMode,
    ): TrackMetadata? {
        val pushback = PushbackInputStream(stream, LeadingId3Detector.PUSHBACK_BUFFER_BYTES)
        val id3 = LeadingId3Detector.detectAndConsume(pushback, id3Mode)
        val packets = OggPageWalker.readPackets(pushback, 2)
        return buildFromPackets(packets, stem, mimeType, id3?.tags)
    }


    /**
     * Decode OpusHead (packet 0) + OpusTags (packet 1) headers.
     *
     * Returns null if the packet count is insufficient or headers are malformed.
     */
    private fun buildFromPackets(packets: List<ByteArray>, stem: String, mimeType: String, id3: Id3v2Tags?): TrackMetadata? {
        if (packets.size < 2) return null

        val headPacket = packets[0]
        val tagsPacket = packets[1]

        if (headPacket.size < 8) return null
        if (!headPacket.sliceArray(0..7).contentEquals(OPUS_HEAD_MAGIC)) return null

        if (tagsPacket.size < 8) return null
        if (!tagsPacket.sliceArray(0..7).contentEquals(OPUS_TAGS_MAGIC)) return null

        // Vorbis Comment vector starts at offset 8 (right after `OpusTags` magic)
        val vc = VorbisCommentDecoder.decode(tagsPacket, offset = 8)

        // Vorbis Comment (OpusTags) wins; leading ID3v2 fills nulls.
        // Vorbis FIRST so the merger's per-field
        // first-non-null-wins makes the ID3v2 overlay fill ONLY the
        // fields Vorbis left null — a present Vorbis value is never overridden.
        return WitnessOverlayMerger.merge(
            WitnessOverlayMerger.Inputs(
                stem = stem,
                mimeType = mimeType,
                fidelity = FidelityWitness(
                    sampleRate = OPUS_SAMPLE_RATE_HZ, // Opus always decodes at 48 kHz (RFC 7845)
                    bitDepth = null,                  // Opus is lossy; no meaningful bit depth
                    durationMs = 0L,                  // requires last-page granule seek — deferred
                ),
                textOverlays = listOfNotNull(vc?.toTextWitness(), id3?.toTextWitnessId3v2()),
                pictureWitness = null,
                compressionType = null,               // I5: Opus rows carry no DSD discriminator
                cueSheetRaw = vc?.cueSheetRaw,
                // Leading-ID3 candidates, then Vorbis
                // LYRICS / UNSYNCEDLYRICS from `raw`. A verbatim passthrough.
                lyricCandidates = id3?.lyricCandidates.orEmpty() + vc.lyricCandidates(),
            )
        )
    }

    /**
     * Adapter — collapses blank text to null. Surfaces title, artist, album,
     * year, trackNumber (from `TRACKNUMBER`), discNumber (from `DISCNUMBER`), and
     * albumArtist (from `ALBUMARTIST` / `ALBUM ARTIST` / `ALBUM_ARTIST`).
     * Genre and four other fields also surface.
     *
     * albumArtist is passed through directly: the decoder already applies blank-guard
     * and [PlaceholderSentinels.albumArtistOrNull] sentinel-defense at decode time.
     */
    private fun VorbisCommentDecoder.VorbisCommentResult.toTextWitness(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = trackNumber,
        discNumber = discNumber,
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


    private fun fileFallback(file: File, mimeType: String): TrackMetadata = nicheFallback(file.name, mimeType)

    private fun uriFallback(displayName: String, mimeType: String): TrackMetadata = nicheFallback(displayName, mimeType)

    /**
     * Shared fallback body; [fileFallback]/[uriFallback] differ only in the logged name.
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
