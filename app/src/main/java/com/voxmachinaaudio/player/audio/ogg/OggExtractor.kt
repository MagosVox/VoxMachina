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
import com.voxmachinaaudio.player.audio.flac.FlacExtractor
import com.voxmachinaaudio.player.audio.flac.FlacMetadataBlockWalker
import com.voxmachinaaudio.player.data.scan.SafLocator
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.PushbackInputStream

/**
 * Born-quartered OGG metadata extractor for the two codecs an `.ogg`/`.oga` file carries
 * here: Vorbis and FLAC (Ogg-FLAC). Both are read from the first two OGG packets,
 * reassembled by [OggPageWalker]; packet 0 decides which.
 *
 * **Vorbis** (packet 0 passes the `0x01 vorbis` check):
 *  1. Packet 0, the Vorbis identification header (per Vorbis I spec §5.2.1):
 *     - packet_type (1 byte) = 0x01
 *     - `vorbis` magic (6 bytes)
 *     - version (4 bytes LE) = 0
 *     - channelCount (1 byte)
 *     - sampleRateHz (4 bytes LE)
 *     - bitrate_maximum, bitrate_nominal, bitrate_minimum (4+4+4 bytes LE, skipped)
 *     - blocksize (1 byte, skipped)
 *     - framing_bit (1 byte, skipped)
 *  2. Packet 1, the Vorbis Comment header, after the 7-byte magic (`\x03vorbis`); the rest
 *     goes to [VorbisCommentDecoder.decode].
 *
 * **Ogg-FLAC** (Xiph's FLAC-to-Ogg mapping,
 * https://xiph.org/flac/ogg_mapping.html): packet 0 is the 51-byte mapping header
 * (`0x7F`, `FLAC`, major version 1, minor version, a 2-byte header-packet count, the native
 * `fLaC` signature at offset 9, and the STREAMINFO block, header included, at offset 13).
 * Packet 1 is, by the mapping's rule, the VORBIS_COMMENT block. The two are rebuilt in
 * memory into a native FLAC metadata chain and read by [FlacMetadataBlockWalker] and
 * [FlacExtractor.buildMetadata], so tags, true bit depth, rate and duration come from the
 * same code as a `.flac` file. A packet 1 that is not a type-4 block of exactly its declared
 * length gives a STREAMINFO-only row. The CUESHEET block is not read (a `CUESHEET=` comment
 * tag reaches the row as for Vorbis), and the picture outputs are forced off, so cover art
 * keeps the Ogg posture (MMR and folder art). The pre-2004 layout (a bare `fLaC` stream in
 * Ogg, flac < 1.1.1) is not recognised: it takes the nameless fallback.
 *
 * Duration: Vorbis carries none in its headers (it needs the last page's granule
 * position), so a Vorbis row's duration is the probe's, else 0L. An Ogg-FLAC row's is
 * STREAMINFO's, unless the probe reports one above zero, which wins (0L when the encoder
 * left the total sample count unknown).
 *
 * Codec witness ([TrackMetadata.codec]): `vorbis` for Vorbis, `flac` for Ogg-FLAC, set only
 * after the header check passed; a fallback row carries none.
 *
 * **Never returns null** — any failure returns [uriFallback] / [fileFallback].
 *
 * **Invariant:** [TrackMetadata.compressionType] is null for OGG rows.
 */
object OggExtractor {

    private const val TAG = "OggExtractor"

    private const val VORBIS_ID_PACKET_TYPE: Byte = 0x01
    private const val VORBIS_COMMENT_PACKET_TYPE: Byte = 0x03
    private val VORBIS_MAGIC = "vorbis".toByteArray(Charsets.US_ASCII)  // 6 bytes

    // Ogg-FLAC mapping header.
    private const val OGG_FLAC_PACKET_TYPE: Byte = 0x7F
    private val OGG_FLAC_MAGIC = "FLAC".toByteArray(Charsets.US_ASCII)    // bytes 1..4
    private const val OGG_FLAC_MAJOR_VERSION: Byte = 0x01                  // byte 5
    private val FLAC_SIGNATURE = "fLaC".toByteArray(Charsets.US_ASCII)     // bytes 9..12
    private const val OGG_FLAC_SIGNATURE_OFFSET = 9
    private const val OGG_FLAC_STREAMINFO_OFFSET = 13
    private const val FLAC_BLOCK_HEADER_BYTES = 4
    private const val FLAC_STREAMINFO_BODY_BYTES = 34
    private const val FLAC_BLOCK_STREAMINFO = 0
    private const val FLAC_BLOCK_VORBIS_COMMENT = 4
    private const val FLAC_LAST_BLOCK_FLAG = 0x80

    /**
     * Extract Ogg (Vorbis or Ogg-FLAC) metadata from a [File] (SOURCE_FILESYSTEM / legacy file-path).
     *
     * Never returns null.
     */
    fun extract(file: File, mimeType: String, ctx: ExtractorContext): TrackMetadata {
        return try {
            val meta = file.inputStream().use { stream -> buildFromStream(stream, file.nameWithoutExtension, mimeType, ctx.id3WalkMode) }
            meta ?: fileFallback(file, mimeType)
        } catch (e: Exception) {
            Log.w(TAG, "ogg-extract-file-failed: ${file.name}", e)
            fileFallback(file, mimeType)
        }
    }

    /**
     * Extract Ogg (Vorbis or Ogg-FLAC) metadata from a [Uri] (SAF-primary path).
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
            // Witness-bypasses-Probe fidelity-completeness corollary — OggExtractor hasn't
            // earned full bypass until last-page granule seek lands (future gate); probe
            // carries duration only (a positive probe duration wins over Ogg-FLAC's STREAMINFO).
            val durationMs = ctx.sourceFidelityProbe?.probe(uri, mimeType)?.durationMs ?: 0L
            if (durationMs > 0L) base.copy(durationMs = durationMs) else base
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "ogg-extract-oom: $displayName", e)
            uriFallback(displayName, mimeType)
        } catch (e: Throwable) {
            Log.w(TAG, "ogg-extract-failed: $displayName", e)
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
     * Decode the two header packets: Ogg-FLAC when packet 0 is the mapping header
     * ([buildOggFlac]), else Vorbis identification (packet 0) + comment (packet 1).
     *
     * Returns null if the packet count is insufficient or neither header is recognised, or
     * the headers are malformed.
     */
    private fun buildFromPackets(packets: List<ByteArray>, stem: String, mimeType: String, id3: Id3v2Tags?): TrackMetadata? {
        if (packets.size < 2) return null

        val idPacket = packets[0]
        val commentPacket = packets[1]

        if (isOggFlacHeader(idPacket)) return buildOggFlac(idPacket, commentPacket, stem, mimeType, id3)

        if (idPacket.size < 30) return null
        if (idPacket[0] != VORBIS_ID_PACKET_TYPE) return null
        if (!idPacket.sliceArray(1..6).contentEquals(VORBIS_MAGIC)) return null

        // Extract sampleRate from identification header at byte offset 12 (LE uint32)
        val sampleRateHz = leUInt32(idPacket, 12).toInt().takeIf { it > 0 }

        // Comment header: [0x03 | "vorbis" | <vorbis-comment-vector>]
        if (commentPacket.size < 7) return null
        if (commentPacket[0] != VORBIS_COMMENT_PACKET_TYPE) return null
        if (!commentPacket.sliceArray(1..6).contentEquals(VORBIS_MAGIC)) return null

        // Vorbis comment vector starts at offset 7
        val vc = VorbisCommentDecoder.decode(commentPacket, offset = 7)

        // Vorbis Comment wins; leading ID3v2 fills nulls.
        // Vorbis FIRST so the merger's per-field
        // first-non-null-wins makes the ID3v2 overlay fill ONLY the fields
        // Vorbis left null — a present Vorbis value is never overridden.
        return WitnessOverlayMerger.merge(
            WitnessOverlayMerger.Inputs(
                stem = stem,
                mimeType = mimeType,
                fidelity = FidelityWitness(
                    sampleRate = sampleRateHz,
                    bitDepth = null,   // Vorbis is lossy; no meaningful bit depth
                    durationMs = 0L,   // OGG duration requires last-page granule seek — deferred
                ),
                textOverlays = listOfNotNull(vc?.toTextWitness(), id3?.toTextWitnessId3v2()),
                pictureWitness = null,
                compressionType = null,   // I5: OGG rows carry no DSD discriminator
                cueSheetRaw = vc?.cueSheetRaw,
                // Leading-ID3 candidates, then Vorbis
                // LYRICS / UNSYNCEDLYRICS from `raw`. A verbatim passthrough.
                lyricCandidates = id3?.lyricCandidates.orEmpty() + vc.lyricCandidates(),
            )
        // The identification header just checked is Vorbis's,
        // so the codec is known. Post-merge `.copy()` only; WitnessOverlayMerger is untouched.
        ).copy(codec = "vorbis")
    }

    /**
     * True when [idPacket] is the Ogg-FLAC mapping header, major version 1: `0x7F`, `FLAC`,
     * major 1, then (after the minor version and the 2-byte header-packet count) the native
     * `fLaC` signature at offset 9, and a STREAMINFO block at offset 13 whose header declares
     * the 34-byte body the packet holds.
     */
    private fun isOggFlacHeader(idPacket: ByteArray): Boolean {
        val streamInfoEnd = OGG_FLAC_STREAMINFO_OFFSET + FLAC_BLOCK_HEADER_BYTES + FLAC_STREAMINFO_BODY_BYTES
        if (idPacket.size < streamInfoEnd) return false
        if (idPacket[0] != OGG_FLAC_PACKET_TYPE) return false
        if (!idPacket.sliceArray(1..4).contentEquals(OGG_FLAC_MAGIC)) return false
        if (idPacket[5] != OGG_FLAC_MAJOR_VERSION) return false
        val sig = idPacket.sliceArray(OGG_FLAC_SIGNATURE_OFFSET until OGG_FLAC_SIGNATURE_OFFSET + FLAC_SIGNATURE.size)
        if (!sig.contentEquals(FLAC_SIGNATURE)) return false
        if ((idPacket[OGG_FLAC_STREAMINFO_OFFSET].toInt() and 0x7F) != FLAC_BLOCK_STREAMINFO) return false
        return be24(idPacket, OGG_FLAC_STREAMINFO_OFFSET + 1) == FLAC_STREAMINFO_BODY_BYTES
    }

    /**
     * Builds an Ogg-FLAC row. The mapping's header packets
     * are rebuilt in memory into the native chain [FlacMetadataBlockWalker.walk] reads:
     * `fLaC` + STREAMINFO (last flag cleared) + VORBIS_COMMENT (last flag set) when
     * [commentPacket] is a type-4 block of exactly `4 + its declared body length` bytes;
     * otherwise `fLaC` + STREAMINFO with its last flag SET (the walker stops only on a last
     * block), a STREAMINFO-only row. Built through [FlacExtractor.buildMetadata], then every
     * picture output is forced off (back-cover presence too, even when a leading ID3v2 saw a
     * back APIC), so cover art keeps the Ogg posture, and the codec is set to `flac`.
     * Returns null when the walk fails.
     */
    private fun buildOggFlac(
        idPacket: ByteArray,
        commentPacket: ByteArray,
        stem: String,
        mimeType: String,
        id3: Id3v2Tags?,
    ): TrackMetadata? {
        val streamInfoBlock = idPacket.copyOfRange(
            OGG_FLAC_STREAMINFO_OFFSET,
            OGG_FLAC_STREAMINFO_OFFSET + FLAC_BLOCK_HEADER_BYTES + FLAC_STREAMINFO_BODY_BYTES,
        )
        val hasCommentBlock = commentPacket.size >= FLAC_BLOCK_HEADER_BYTES &&
            (commentPacket[0].toInt() and 0x7F) == FLAC_BLOCK_VORBIS_COMMENT &&
            commentPacket.size == FLAC_BLOCK_HEADER_BYTES + be24(commentPacket, 1)
        val streamInfoFlags = (streamInfoBlock[0].toInt() and 0x7F) or (if (hasCommentBlock) 0 else FLAC_LAST_BLOCK_FLAG)
        streamInfoBlock[0] = streamInfoFlags.toByte()
        val chain = if (hasCommentBlock) {
            val commentBlock = commentPacket.copyOf()
            commentBlock[0] = ((commentBlock[0].toInt() and 0x7F) or FLAC_LAST_BLOCK_FLAG).toByte()
            FLAC_SIGNATURE + streamInfoBlock + commentBlock
        } else {
            FLAC_SIGNATURE + streamInfoBlock
        }
        val walk = FlacMetadataBlockWalker.walk(ByteArrayInputStream(chain)) ?: return null
        return FlacExtractor.buildMetadata(stem, mimeType, walk, id3).copy(
            apicOffset = null,
            apicSize = null,
            apicBackPresent = false,
            apicOffsetBack = null,
            apicSizeBack = null,
            // The mapping header just checked is FLAC's, so the codec is known (post-build `.copy()`; the native `.flac` reader sets none).
            codec = "flac",
        )
    }

    private fun be24(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 16) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8) or
            (buf[offset + 2].toInt() and 0xFF)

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

    private fun leUInt32(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF)
            or ((buf[offset + 1].toLong() and 0xFF) shl 8)
            or ((buf[offset + 2].toLong() and 0xFF) shl 16)
            or ((buf[offset + 3].toLong() and 0xFF) shl 24))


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
