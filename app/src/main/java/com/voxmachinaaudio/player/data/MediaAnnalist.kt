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

package com.voxmachinaaudio.player.data

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxmachinaaudio.player.audio.dsd.DffExtractor
import com.voxmachinaaudio.player.audio.dsd.DsfExtractor
import com.voxmachinaaudio.player.audio.flac.FlacExtractor
import com.voxmachinaaudio.player.audio.mp3.Mp3Extractor
import com.voxmachinaaudio.player.audio.ogg.OggExtractor
import com.voxmachinaaudio.player.audio.ogg.OpusExtractor
import com.voxmachinaaudio.player.audio.aiff.AiffExtractor
import com.voxmachinaaudio.player.audio.mp4.Mp4Extractor
import com.voxmachinaaudio.player.audio.wav.WavExtractor
import com.voxmachinaaudio.player.audio.wavpack.WavpackExtractor
import com.voxmachinaaudio.player.common.asValidYear
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import com.voxmachinaaudio.player.data.extractors.withPfdInput
import com.voxmachinaaudio.player.data.lyrics.LyricCandidate
import com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
import com.voxmachinaaudio.player.data.scan.SafLocator
import com.voxmachinaaudio.player.data.scan.ScanItem
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * Extracted metadata for a single audio file.
 *
 * Audio fidelity sourced from forge-owned witnesses per Charter A1:
 *  - DSF: DsfContainerParser + Id3v2FrameDecoder (DSF carries ID3v2 chunk)
 *  - DFF: DffContainerParser (DSDIFF DIIN/COMT) + Id3v2FrameDecoder (rare Sonore/Tascam variant)
 *  - FLAC: FlacMetadataBlockWalker (STREAMINFO + VORBIS_COMMENT + PICTURE + CUESHEET blocks)
 *  - OGG/Opus: OggPageWalker + VorbisCommentDecoder; sampleRate from ID header.
 *    durationMs falls back to SourceFidelityProbe until last-page granule seek lands.
 *  - WavPack-DSD: WavpackHeaderProbe
 *  - MP3: Mp3Extractor (Id3v2 → APEv2 → Id3v1 → blank-guard cascade);
 *    audio fidelity threaded via SourceFidelityProbe.
 *  - WAV: WavExtractor (RIFF chunk walker + LIST INFO + embedded ID3 chunks);
 *    sampleRate / bitDepth / durationMs from native `fmt `/`data` chunks.
 *  - All other formats: SourceFidelityProbe (FFmpeg-fallback-path probe)
 *
 * [bitDepth] remains null for lossy codecs (MP3/AAC/Opus/Vorbis) — honest
 * absence, not silent zero.
 *
 * [year] is populated wherever a year tag is available:
 * ID3v2 TYER (v2.3) / TDRC (v2.4) for DSF files, Vorbis Comment DATE for
 * OGG/FLAC, MP4 ©day for M4A/AAC, and via MediaMetadataRetriever for other
 * formats that MMR can parse. Null when unavailable or unparseable.
 */
data class TrackMetadata(
    /**
     * Title witness. **Nullable.**
     * Null when no real witnessed value exists for this field. Persisted [SongEntity] columns
     * remain non-null; the fallback chain fires at one downstream site:
     *  - FS-walker path: [MediaAnnalist.buildEntity] writes `meta.title ?: file.nameWithoutExtension`.
     *  - MS-seed path: [MediaAnnalist.arbitrateMsSeed] writes `meta.title ?: entity.title`
     *    (`String? ?: String → String`, Kotlin type-safe).
     *
     * Empty-string `""` from a witness is preserved verbatim (Charter A1: the forge
     * does not lie to make MediaStore look complete). The empty-string-vs-null distinction
     * survives end-to-end.
     */
    val title: String?,
    /** Artist witness. Same nullable contract as [title]; FS-walker fallback `"<unknown>"`. */
    val artist: String?,
    /** Album witness. Same nullable contract as [title]; FS-walker fallback `"<unknown>"`. */
    val album: String?,
    val durationMs: Long,
    val mimeType: String,
    val bitDepth: Int?,
    val sampleRate: Int?,
    /**
     * Absolute file byte offset of the first raw image byte for the cover-art
     * picture (APIC/PICTURE/embedded ID3 APIC). Null when no cover art is
     * present or when the source disqualifies offset arithmetic (e.g.,
     * tag-level / per-frame unsync taint).
     *
     * **Contract:** the value is an absolute file byte offset. The arithmetic
     * used to PRODUCE it varies by extractor format — the divergence is
     * structural (where the carrying chunk lives in the container), not a
     * defect. The three current witness shapes:
     *  - **MP3** ([com.voxmachinaaudio.player.audio.mp3.Mp3Extractor]):
     *    `pic.offsetWithinChunk.toLong()` — chunk-at-file-0 collapse; the
     *    ID3v2 tag is always at file offset 0 by MP3 spec, so no addition
     *    is needed.
     *  - **FLAC** ([com.voxmachinaaudio.player.audio.flac.FlacExtractor]):
     *    `result.pictureFileOffset` — the FLAC block walker precomputes the
     *    absolute offset during metadata-block traversal.
     *  - **WAV** ([com.voxmachinaaudio.player.audio.wav.WavExtractor]):
     *    `id3ChunkAbsOffset + pic.offsetWithinChunk.toLong()` — explicit
     *    addition because the embedded `ID3 ` RIFF chunk floats inside the
     *    RIFF tree at an arbitrary offset.
     *
     *  - **AIFF** ([com.voxmachinaaudio.player.audio.aiff.AiffExtractor]):
     *    `id3ChunkAbsOffset + pic.offsetWithinChunk.toLong()` — the embedded
     *    `ID3 ` chunk also floats inside the AIFF `FORM` tree.
     */
    val apicOffset: Long? = null,
    val apicSize: Int? = null,
    /**
     * True when the source file carries at least one typed BACK-cover picture
     * (ID3v2 APIC/PIC type 4, or FLAC PICTURE block type 4) — independent of
     * whether [apicOffset] captured a front. [apicOffset] NEVER points at a
     * type-4 picture (decoder-level exclusion);
     * this flag is the input to the rule: "a back is present and no valid front art
     * landed → nullify the type-blind OS pick, never fall to MMR".
     * Threaded per-extractor via post-merge copy — [com.voxmachinaaudio.player.data.extractors.WitnessOverlayMerger]
     * and [com.voxmachinaaudio.player.data.extractors.PictureWitness] are
     * deliberately untouched. Defaults false (untyped/typeless sources: MP4 covr,
     * OGG/Opus, WavPack-APE back keys — honest unknowns, named non-goals).
     */
    val apicBackPresent: Boolean = false,
    /**
     * Back-cover (type-4) picture absolute file byte offset — the back-slot twin of
     * [apicOffset]. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.apicOffsetBack]. Sourced from
     * FLAC PICTURE type-4 ([com.voxmachinaaudio.player.audio.flac.FlacExtractor]),
     * ID3v2 APIC type-4 (MP3/WAV/AIFF/DSF/DFF), MP4 `covr` entry[1] (positional),
     * and APEv2 `Cover Art (Back)` (WavPack). Null when no type-4 picture is
     * present or the carrying tag/frame is unsync-tainted. Threaded per-extractor via
     * post-merge copy, same discipline as [apicBackPresent] — never through
     * [com.voxmachinaaudio.player.data.extractors.WitnessOverlayMerger].
     *
     * Append-at-tail.
     */
    val apicOffsetBack: Long? = null,
    /**
     * Back-cover (type-4) picture byte size — the back-slot twin of [apicSize].
     * Persisted to [com.voxmachinaaudio.player.data.db.SongEntity.apicSizeBack].
     *
     * Append-at-tail.
     */
    val apicSizeBack: Int? = null,
    val year: Int? = null,
    /**
     * Compressed-DSD discriminator surfaced by Annalist extractors. Null for non-DSD
     * sources and for DSF rows (DSF is structurally uncompressed; `isDsd` derivation
     * uses the MIME set for raw DSD). For DFF the value is plumbed from the parser's
     * CMPR 4CC — `"DSD "` for uncompressed DFF, `"DST "` for DST-compressed DFF.
     * `"WVDSD"` for WavPack-DSD ingest.
     *
     * Migration(19, 20) added the persisted `songs.compressionType` column with NO
     * value backfill — legacy rows remain NULL until re-ingested through Annalist.
     *
     * Append-only at the tail.
     */
    val compressionType: String? = null,
    /**
     * Raw CUE-sheet text as passthrough from container-native sources.
     *
     * Populated by [FlacExtractor] from:
     *  (a) FLAC's separate `CUESHEET` metadata block (binary structure, ISO-8859-1 byte passthrough for lossless
     *      round-trip — NOT a text CUE format; downstream consumer receives raw binary bytes
     *      representing the FLAC CUESHEET structure; block form wins over tag form per FLAC spec),
     *  (b) FLAC's vorbis-comment `CUESHEET=` value (text directly),
     *  (c) Opus vorbis-comment `CUESHEET=` value (text directly).
     *
     * All other extractors leave this null. This field is a **passthrough only** —
     * no CUE-syntax parsing occurs here. Downstream consumer: the folder-CUE parser.
     *
     * **Not persisted to [com.voxmachinaaudio.player.data.db.SongEntity]** — schema
     * growth for cueSheetRaw is deferred to a future coordinated schema change.
     *
     * Append-only at the tail.
     */
    val cueSheetRaw: String? = null,
    /**
     * Track number within the album/disc; null when absent.
     *
     * Sourced from the APEv2 `Track` item (`"3"` / `"3/12"` → 3).
     *
     * Append-only at the tail.
     */
    val trackNumber: Int? = null,
    /**
     * Disc number within a multi-disc release; null when absent.
     *
     * Sourced from the APEv2 `Disc`/`Disk` item. ID3v1 has no disc field.
     *
     * Append-only at the tail.
     */
    val discNumber: Int? = null,
    /**
     * Genre text; null when absent. Persisted to [com.voxmachinaaudio.player.data.db.SongEntity.genre]
     * (schema 25). Consumed by Rediscovery Augury shelves.
     *
     * Sourced from the APEv2 `Genre` item, Id3v2 TCON / TCO, RIFF `IGNR`, MP4 `gnre`/`©gen` atom,
     * and Vorbis Comment `GENRE`.
     *
     * Append-only at the tail.
     */
    val genre: String? = null,
    /**
     * Album-artist text (release-level artist, distinct from track artist on compilations);
     * null when absent.
     *
     * Sourced from the APEv2 `Album Artist` / `AlbumArtist` / `Album artist`
     * casefold-and-space-fold to one canonical key, MP4 `aART` and ID3v2 `TPE2`/`TP2`, plus
     * the `----:...:ALBUMARTIST` (MP4) and `TXXX:ALBUMARTIST` (ID3v2) alias carriers.
     *
     * Append-only at the tail.
     */
    val albumArtist: String? = null,
    /**
     * On-disk container envelope name (e.g. `"flac"`, `"ogg"`, `"mov,mp4,m4a"`,
     * `"mp3"`, `"wv"`). Sanitized at the [SourceFidelityProbe] boundary — never the
     * C++ `"unknown"` sentinel, never blank.
     *
     * Populated only by the FFmpeg + native FLAC paths (`extractViaFfmpeg` /
     * `extractViaFfmpegUri`). DSD paths leave it null — DSD envelope rides
     * [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata.envelope]
     * via parser-stamped [com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo.dsdContainer]
     * at session time.
     *
     * Persisted to [com.voxmachinaaudio.player.data.db.SongEntity.containerFormat]
     * by [buildEntity]; consumed at the UI render seam (Pipeline Peek + Advanced
     * Diagnostics) via [com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle.envelopeFromContainerFormat].
     *
     * Append-only at the tail.
     */
    val containerFormat: String? = null,
    /**
     * Composer witness. Append-at-tail. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.composer]; consumed by
     * Rediscovery Augury's Composer's Shelf.
     */
    val composer: String? = null,
    /**
     * Compilation flag witness. Append-at-tail. Persisted
     * to [com.voxmachinaaudio.player.data.db.SongEntity.compilation]; consumed by
     * Rediscovery Augury's Compilation shelf.
     */
    val compilation: Boolean? = null,
    /**
     * BPM witness, domain 1..999. Append-at-tail.
     * Persisted to [com.voxmachinaaudio.player.data.db.SongEntity.bpm]; consumed by
     * Rediscovery Augury's Downtempo House / Same Tempo / Tempo Ladder shelves.
     *
     * **Carve-out:** for MP3 files where the primary witness leaves bpm null,
     * [extractTagsOnly] consults APEv2 via [com.voxmachinaaudio.player.audio.mp3.Mp3Extractor.peekApeV2ForBpmAndKey]
     * as a narrow per-field secondary-fill (walker-path only, bounded to the DJ-tagged
     * MP3 cohort).
     */
    val bpm: Int? = null,
    /**
     * Initial musical key witness. Append-at-tail. Persisted
     * to [com.voxmachinaaudio.player.data.db.SongEntity.initialKey]; consumed by
     * Rediscovery Augury's Harmonic Next / Same Key shelves. See [bpm] for the MP3 carve-out.
     */
    val initialKey: String? = null,
    /**
     * MusicBrainz release (album-level) id witness — rank 1 of the album
     * discriminator cascade. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.albumMbid].
     *
     * **Distinct from track-level [com.voxmachinaaudio.player.data.db.SongEntity.mbid]
     * — never conflate.** `albumMbid` is the MusicBrainz RELEASE id (album-level identity);
     * `mbid` is a track-level id reserved for future enrichment and is not currently
     * populated from any source.
     *
     * Append-at-tail (positional constructor).
     */
    val albumMbid: String? = null,
    /**
     * Release-media discriminator witness (e.g. `"CD"`, `"Vinyl"`, `"SACD"`) — rank 2 of
     * the album discriminator cascade. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.albumMedia].
     *
     * Append-at-tail.
     */
    val albumMedia: String? = null,
    /**
     * Release-version / subtitle discriminator witness (e.g. `"Deluxe Edition"`,
     * `"Remastered"`) — rank 3 of the album discriminator cascade.
     * Persisted to [com.voxmachinaaudio.player.data.db.SongEntity.albumVersion].
     *
     * Append-at-tail.
     */
    val albumVersion: String? = null,
    /**
     * Catalog-number discriminator witness — rank 4 (weakest rung) of the album
     * discriminator cascade. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.albumCatalogNumber].
     *
     * Append-at-tail.
     */
    val albumCatalogNumber: String? = null,
    /**
     * Release UPC/EAN barcode witness — rank 2 of the album
     * discriminator cascade (this field carries the raw
     * witness only). Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.albumBarcode].
     *
     * Append-at-tail (positional constructor).
     */
    val albumBarcode: String? = null,
    /**
     * Record label / publisher witness, display-only (never enters the identity path).
     * Persisted to [com.voxmachinaaudio.player.data.db.SongEntity.recordLabel].
     *
     * Append-at-tail.
     */
    val recordLabel: String? = null,
    /**
     * International Standard Recording Code (ISRC) witness — track-level identity.
     * Persisted to [com.voxmachinaaudio.player.data.db.SongEntity.isrc].
     *
     * Append-at-tail (positional constructor).
     */
    val isrc: String? = null,
    /**
     * Original-release date witness — DISTINCT from [year], which reads the recording
     * date family. Persisted to [com.voxmachinaaudio.player.data.db.SongEntity.releaseDate].
     *
     * Append-at-tail.
     */
    val releaseDate: String? = null,
    /**
     * Discogs-style musical style/subgenre tag witness. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.style].
     *
     * Append-at-tail.
     */
    val style: String? = null,
    /**
     * Release-country witness. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.country].
     *
     * Append-at-tail.
     */
    val country: String? = null,
    /**
     * Producer credit witness, display-only. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.producer].
     *
     * Append-at-tail.
     */
    val producer: String? = null,
    /**
     * Engineer credit witness, display-only. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.engineer].
     *
     * Append-at-tail.
     */
    val engineer: String? = null,
    /**
     * Mixer credit witness, display-only. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.mixer].
     *
     * Append-at-tail.
     */
    val mixer: String? = null,
    /**
     * Every lyric text the file's tag carriers hold, **verbatim and in carrier/frame order** —
     * a passthrough modelled on [cueSheetRaw], never merged, never normalised
     * (`normalizeTagText` strips the newlines a verse is made of). The decoders always
     * collect it; **nothing reads it at scan time** — [MediaAnnalist.buildEntity] ignores it
     * and no [com.voxmachinaaudio.player.data.db.SongEntity] column exists, so scan output
     * is unaffected by this field. The play-time reader
     * ([MediaAnnalist.extractLyricCandidates]) is its only consumer.
     *
     * Append-at-tail.
     */
    val lyricCandidates: List<com.voxmachinaaudio.player.data.lyrics.LyricCandidate> = emptyList(),
    /**
     * The codec the reader found, in FFmpeg's names, set only where the reader knows it:
     * [com.voxmachinaaudio.player.audio.mp4.Mp4Extractor] (`alac`, `aac` from `mp4a`,
     * `flac` from `fLaC`), [com.voxmachinaaudio.player.audio.ogg.OggExtractor] (`vorbis`,
     * and `flac` from the Ogg-FLAC mapping header),
     * [com.voxmachinaaudio.player.audio.wav.WavExtractor] and
     * [com.voxmachinaaudio.player.audio.aiff.AiffExtractor] (PCM by width and byte order,
     * and the listed compressed formats), and the FFmpeg probe's decoder name when the codec
     * table knows it ([extractViaFfmpegUri]). Null everywhere else, which
     * classifies by MIME. Persisted to
     * [com.voxmachinaaudio.player.data.db.SongEntity.codec].
     *
     * Append-at-tail.
     */
    val codec: String? = null,
)

/**
 * Opaque result from a [MediaMetadataRetriever] probe on a single file path.
 *
 * Decoupled from the Android framework so [MediaAnnalist] is unit-testable
 * without real files or a rooted device context.
 */
data class MmrResult(
    val title: String?,
    val artist: String?,
    val album: String?,
    val durationMs: Long?,
    /** Release year parsed from [MediaMetadataRetriever.METADATA_KEY_YEAR]. Null if absent. */
    val year: Int? = null,
) {
    /** True when at least one text tag is non-blank. Mirrors [Id3v2Tags.hasUsableTags]. */
    fun hasUsableTags(): Boolean =
        !title.isNullOrBlank() || !artist.isNullOrBlank() || !album.isNullOrBlank()
}

/**
 * Result carrier for the [MediaAnnalist.extractTagsOnly] text-only extraction path.
 *
 * Carries the fields the walker-path enrichment writes to the database: `albumArtist`,
 * the five tag fields (genre, composer, compilation, bpm, initialKey), the album
 * discriminators, and the codec.
 *
 * Five-axis atomic write: this carrier +
 * [TagEnrichmentUpdate] + [TagEnrichmentCandidate] projection + the SQL SELECT +
 * the SQL UPDATE all extend in lockstep.
 *
 * Append-at-tail (positional constructor).
 *
 * @param albumArtist The album-artist value as decoded by the format-native extractor
 *                    and filtered through [PlaceholderSentinels] + [WatermarkSentinels]
 *                    at the decoder boundary. Null when absent, placeholder-filtered,
 *                    or watermark-filtered.
 * @param genre       Genre witness from the format-native decoder, sentinel-defended via
 *                    [WatermarkSentinels.genreOrNull] + [PlaceholderSentinels].
 * @param composer    Composer witness from the format-native decoder.
 * @param compilation Compilation flag (nullable tri-state) from the format-native decoder.
 * @param bpm         BPM witness, domain 1..999. **MP3 carve-out** applies:
 *                    when null after primary extraction, walker consults APEv2 via
 *                    [com.voxmachinaaudio.player.audio.mp3.Mp3Extractor.peekApeV2ForBpmAndKey].
 * @param initialKey  Initial musical key witness. **MP3 carve-out** applies.
 * @param albumMbid   MusicBrainz release (album-level) id witness — rank 1 of the
 *                    album discriminator cascade.
 * @param albumMedia  Release-media discriminator witness — rank 2 of the cascade.
 * @param albumVersion Release-version / subtitle discriminator witness — rank 3 of the
 *                    cascade.
 * @param albumCatalogNumber Catalog-number discriminator witness — rank 4 (weakest rung)
 *                    of the cascade.
 * @param albumBarcode Release UPC/EAN barcode witness — rank 2 of the album
 *                    discriminator cascade.
 * @param recordLabel Record label / publisher witness, display-only (never enters the
 *                    identity path).
 */
data class TagWitnessResult(
    val albumArtist: String? = null,
    val genre: String? = null,
    val composer: String? = null,
    val compilation: Boolean? = null,
    val bpm: Int? = null,
    val initialKey: String? = null,
    // Append-at-tail (positional constructor).
    val albumMbid: String? = null,
    val albumMedia: String? = null,
    val albumVersion: String? = null,
    val albumCatalogNumber: String? = null,
    // Append-at-tail.
    val albumBarcode: String? = null,
    val recordLabel: String? = null,
    /**
     * International Standard Recording Code (ISRC) witness — track-level identity.
     * Persisted to [com.voxmachinaaudio.player.data.db.SongEntity.isrc].
     *
     * Append-at-tail.
     */
    val isrc: String? = null,
    // Six more fields appended (same shape as isrc above).
    val releaseDate: String? = null,
    val style: String? = null,
    val country: String? = null,
    val producer: String? = null,
    val engineer: String? = null,
    val mixer: String? = null,
    /**
     * The codec the reader found ([TrackMetadata.codec]), or for `.wma`/`.mka`/`.webm` the
     * FFmpeg decoder's name, or for a WAV or MP4 read the FFmpeg name [extractTagsOnly] keeps.
     * Written by the tag-enrichment pass as a cascade over the stored
     * codec, never wholesale. Append-at-tail.
     */
    val codec: String? = null,
    /**
     * False when no reader ran ([MediaAnnalist.extractTagsOnly]'s shared dispatch returned
     * null: the `.wma`/`.mka`/`.webm` FFmpeg codec read and every extension with no reader),
     * and for an Ogg-FLAC read, whose tags are not taken.
     * The tag-enrichment pass then writes only the codec, leaving every tag axis as stored; when
     * true, it writes the full result.
     */
    val tagsRead: Boolean = true,
)

/**
 * Picture-scoped sibling of [TagWitnessResult] / [MediaAnnalist.extractTagsOnly] —
 * carries ONLY the front-offset/size + back-presence witnesses produced by a typed
 * extractor walk, for [MediaAnnalist.extractPictureLocators].
 */
internal data class PictureLocators(
    val frontOffset: Long?,
    val frontSize: Int?,
    val backPresent: Boolean,
    /**
     * Back-cover (type-4) byte offset/size, projected from
     * [TrackMetadata.apicOffsetBack] / [TrackMetadata.apicSizeBack]. Null even when
     * [backPresent] is true whenever the typed decoder recorded presence but could
     * not (or does not, for untyped containers) resolve a usable offset — [backPresent]
     * is the nullify signal; [backOffset]/[backSize] are the bake inputs.
     */
    val backOffset: Long? = null,
    val backSize: Int? = null,
)

/**
 * Arbiter-class metadata extractor for every audio format the engine intakes.
 *
 * **Two entry points:**
 *  1. [buildEntity] — builds a [SongEntity] from a raw [File] (SOURCE_FILESYSTEM path,
 *     used by the filesystem walker phase).
 *  2. [buildFromMediaStoreSeed] — **incapable-row-only worker** for the MediaStore phase.
 *     Caller MUST gate on [MediaStoreCapability.isCapable] first; only incapable entities
 *     reach this helper. Calling it on a capable row is a programming error — unnecessary
 *     I/O results, and no re-validation occurs inside the helper.
 *
 * **Scope:** applies to every
 * format the engine intakes, not only niche-extension rows. The capability predicate gates
 * every MediaStore newId/changedId; capable rows skip the Annalist entirely.
 *
 * **Extraction priority for [buildEntity]:**
 *  1. DSF → [com.voxmachinaaudio.player.audio.dsd.DsfContainerParser] for container
 *     fields; ID3v2 chunk via metadataOffset for title/artist/album/APIC if present;
 *     MMR fallback only if ID3v2 chunk absent or yields nothing; container-only fallback
 *     if both fail.
 *  2. DFF → [com.voxmachinaaudio.player.audio.dsd.DffContainerParser] for container
 *     fields; [mmrExtract] for title/artist/album.
 *  3. Everything else → [extractViaFfmpeg] via [SourceFidelityProbe] (single native demux
 *     for fidelity + tags). The
 *     extractor helpers ([fallback], [uriFallback], [extractViaFfmpeg], [extractViaFfmpegUri])
 *     return null text fields when the source has nothing to say; no `<unknown>` synthesis
 *     here.
 *  4. Downstream blank-guard application: [buildEntity] applies the FS-walker blank-guard
 *     (stem / `<unknown>` × 2) at the single sanctioned site; [arbitrateMsSeed]
 *     applies the `?:` cascade on the MS-seed path, preserving MS-supplied truth where
 *     the extractor was silent. Logs `niche-fallback` at Log.w on any extractor exception.
 *
 * **[buildFromMediaStoreSeed] contract:** accepts an incapable [SongEntity] built from the
 * MediaStore cursor and returns an arbitrated [SongEntity] with Annalist-extracted metadata
 * replacing deficient fields, plus APIC locator persistence. APIC bytes remain owned by
 * [LibrarySyncManager.resolveArt], which consumes the persisted locators.
 *
 * Constructor parameters are injected for testability. Production code uses the
 * default arguments, which delegate to real parsers and MediaMetadataRetriever.
 */

/**
 * Pure-Kotlin FS-walker blank-guard helper.
 *
 * Single sanctioned site where the FS-walker path applies the `<unknown>` /
 * filename-stem fallback against null witness text fields. Extracted from
 * [MediaAnnalist.buildEntity] to make the scan-walker contract ("discovers file with no
 * MS-seed, file has empty witnesses → persisted entity has `title=stem`,
 * `artist='<unknown>'`, `album='<unknown>'`") executable on pure-JVM without an
 * Android [android.content.Context].
 *
 * Semantics: null `title` collapses
 * to `stem`; null `artist`/`album` collapse to `"<unknown>"`. Empty-string is
 * non-null and survives unchanged. This helper does NOT re-apply `isBlank`
 * guarding — that contract lives at the extractor witness boundary.
 */
internal fun applyBuildEntityBlankGuard(
    meta: TrackMetadata,
    stem: String,
): Triple<String, String, String> {
    val title = meta.title ?: stem
    val artist = meta.artist ?: "<unknown>"
    val album = meta.album ?: "<unknown>"
    return Triple(title, artist, album)
}

open class MediaAnnalist(
    private val mmrExtract: (filePath: String) -> MmrResult = { path ->
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(path)
            MmrResult(
                title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull(),
                year = try {
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                        ?.take(4)?.toIntOrNull().asValidYear()
                } catch (_: Exception) { null },
            )
        } finally {
            mmr.release()
        }
    },
    private val accessor: FileSystemAccessor = DefaultFileSystemAccessor(),
    /**
     * Optional source-fidelity probe injected by [LibrarySyncManager] for production wiring.
     * When non-null, the standard-format path ([extractViaFfmpeg]) calls this in place of
     * MMR — single demux pass for fidelity (sampleRate, bitDepth) and tags
     * (title/artist/album/year). When null (legacy / FS-walker / tests without ContentResolver),
     * the extractor emits null text fields and the downstream blank-guard at [buildEntity]
     * (FS-walker path) or [arbitrateMsSeed] (MS-seed path) supplies the stem / `<unknown>`
     * fallback. There is no MMR
     * fallback on the standard-format path (MMR yields a silent-null bitDepth/sampleRate).
     */
    private val sourceFidelityProbe: SourceFidelityProbe? = null,
    /**
     * Android [Context] for content-resolver-backed extraction. Required for the
     * SAF-era [buildEntity] (ScanItem) entry point;
     * legacy/test paths can leave this null. When null, [buildEntity] returns null
     * without attempting URI-backed extraction.
     */
    private val context: Context? = null,
    /**
     * Folder-CUE sidecar finder. Owned by [LibrarySyncManager], borrowed by
     * [MediaAnnalist]: LSM creates the finder once per LSM instance and threads it
     * through this ctor param; Annalist closure-captures it inside [extractorCtx] to
     * build the two `findFolderCueTrackUri` / `findCueSheetRawUri` closures.
     *
     * Null in test paths and on LSM constructions with null Context. When null, the
     * folder-CUE Priority-3.5 cascade arm in [DsfExtractor] / [DffExtractor]
     * is skipped cleanly (degrades to existing P1 → P2 → P3 → P4 cascade).
     */
    private val folderCueFinder: FolderCueFinder? = null,
) {
    /**
     * Tree-URI resolver for SAF coordinates. Given (treeAuthority, parentDocId),
     * returns the granted tree URI under which that document lives — or null when no
     * grant matches (revoked grant, MS-only row, opaque-authority disambiguation
     * failure). Invoked once per [buildEntity] call before [extractMetadata]; the
     * result is packed into a [SafLocator] and threaded into the URI extractor cascade.
     *
     * Suspend because [com.voxmachinaaudio.player.data.db.LibraryRootDao.all] is
     * suspend. Annalist never reads `library_root` directly; LSM's private
     * `resolveTreeUriFor` helper encapsulates the grant-match logic.
     *
     * Late-bound (`internal var`) rather than a ctor param because Kotlin primary-ctor
     * default expressions cannot reference unbound instance methods on the constructing
     * class; LSM assigns this in its `init` block after `mediaAnnalist` construction.
     * Null in test paths and on LSM constructions with null Context. When null,
     * [buildEntity] passes null [SafLocator] to [extractMetadata] and the
     * folder-CUE cascade arm is skipped.
     */
    internal var resolveTreeUri: (suspend (treeAuthority: String, parentDocId: String) -> Uri?)? = null

    companion object {
        private const val TAG = "MediaAnnalist"

        /**
         * The extensions with no in-house reader whose codec the tag-enrichment pass takes from one
         * FFmpeg open: `.wma`, `.mka`, `.webm` and the raw AC-3, E-AC-3, DTS, TrueHD, MLP and Musepack (`mpc`) streams
         * ([FilesystemScanPolicy.RAW_STREAM_EXTENSIONS]), so a raw-stream row Android's own scan
         * stored unprobed gains the codec the probe stores.
         * Read by [extractTagsOnly] and by [LibrarySyncManager.enrichTagsParallel]'s serial
         * library load.
         */
        private val FFMPEG_CODEC_WITNESS_EXTENSIONS =
            setOf("wma", "mka", "webm") + FilesystemScanPolicy.RAW_STREAM_EXTENSIONS

        /**
         * Whether [extractViaFfmpegUri] counts the stream's length:
         * only a TrueHD, MLP or DTS stream whose open stated no length (the native open
         * reports none for FFmpeg's bit-rate estimate, a raw .thd/.mlp; FFmpeg estimates none for a raw
         * DTS-HD Master Audio or High Resolution .dts, whose decoder states bit rate 0) and a stated
         * rate to divide by. A core-only DTS has a bit-rate estimate, and is not counted, unless its
         * bit-rate code is open, variable or lossless: its decoder then states bit rate 0 (n7.1
         * dca_core.c:2382-2385), it states no length, and it is counted.
         * `dts` and `dts_hd_ma` are the codec table's two DTS names (`ffmpegTableCodecName`).
         */
        internal fun countsStreamLength(result: FidelityProbeResult): Boolean =
            result.codecName in COUNTED_CODECS && result.sampleRateHz > 0 && result.durationMs <= 0L

        private val COUNTED_CODECS = setOf("truehd", "mlp", "dts", "dts_hd_ma")

        internal fun needsFfmpegCodecWitness(displayName: String): Boolean =
            displayName.substringAfterLast('.', "").lowercase() in FFMPEG_CODEC_WITNESS_EXTENSIONS

        /**
         * Whether the library asks FFmpeg what [displayName] holds, given the codec its reader
         * named ([readerCodec]): a `.wav` read as `pcm_s16le` or naming none (FFmpeg content-probes
         * such a WAV), an `.m4a`/`.mp4` naming none (the read is kept).
         * The one rule read by [resolveFfmpegCodec] (the ask), by [buildEntity] (such a row is
         * left unstamped, so the enrichment pass asks), by [buildFromMediaStoreSeed] (which asks
         * at scan) and, with a null [readerCodec] (true for exactly `.wav`, `.m4a`, `.mp4`), by
         * [LibrarySyncManager.enrichTagsParallel]'s serial library load. `.aac` is left out: a raw
         * ADTS stream never holds this family.
         */
        internal fun wouldAskFfmpeg(displayName: String, readerCodec: String?): Boolean =
            when (displayName.substringAfterLast('.', "").lowercase()) {
                "wav" -> readerCodec == null || readerCodec == WAV_PCM_16_CODEC
                "m4a", "mp4" -> readerCodec == null
                else -> false
            }

        private const val WAV_PCM_16_CODEC = "pcm_s16le"
    }

    /**
     * Immutable [ExtractorContext] bundling all Annalist-owned services for per-format
     * extractor objects. Constructed once per [MediaAnnalist] instance from the constructor
     * parameters; thread-safe; carries no per-file state.
     */
    private val extractorCtx: ExtractorContext by lazy { buildExtractorCtx(Id3WalkMode.IDENTITY) }

    /**
     * The play-time lyric reader's own context: the
     * production services, [Id3WalkMode.LYRIC_READ] so a picture frame's body is skipped
     * before it is copied, and **no probe of any kind**: the reader discards fidelity
     * AND identity text, so `sourceFidelityProbe`, `probeMmr` and `probeMmrUri` are all
     * `null`. `MediaMetadataRetriever` is the scanner's fallback witness for a DSD container
     * whose ID3 holds no title/artist/album — never the reader's; left in, every play-time
     * read of a DSF/DFF/WavPack-DSD file without usable text tags would spin one up per
     * track change. The lyric candidates
     * ride every extractor arm regardless (container-only included). A separate context
     * rather than a flag on the scan one: the scan context is untouched and still probes.
     */
    private val lyricCtx: ExtractorContext by lazy {
        buildExtractorCtx(Id3WalkMode.LYRIC_READ)
            .copy(sourceFidelityProbe = null, probeMmr = null, probeMmrUri = null)
    }

    private fun buildExtractorCtx(id3WalkMode: Id3WalkMode): ExtractorContext {
        return ExtractorContext(
            context = context,
            sourceFidelityProbe = sourceFidelityProbe,
            probeMmr = { file ->
                try { mmrExtract(file.absolutePath) } catch (_: Exception) { null }
            },
            probeMmrUri = { uri ->
                val ctx = context ?: return@ExtractorContext null
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(ctx, uri)
                    MmrResult(
                        title = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                        artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
                        album = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                        durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            ?.toLongOrNull(),
                        year = try {
                            mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR)
                                ?.take(4)?.toIntOrNull().asValidYear()
                        } catch (_: Exception) { null },
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "probeMmrUri-failed: $uri", e)
                    null
                } finally {
                    try { mmr.release() } catch (_: Throwable) {}
                }
            },
            readAndDecodeId3v2 = { file, metadataOffset ->
                try {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(metadataOffset)
                        val header = ByteArray(10)
                        if (raf.read(header) < 10) return@ExtractorContext null
                        val b0 = header[6].toInt() and 0x7F
                        val b1 = header[7].toInt() and 0x7F
                        val b2 = header[8].toInt() and 0x7F
                        val b3 = header[9].toInt() and 0x7F
                        val tagBodySize = (b0 shl 21) or (b1 shl 14) or (b2 shl 7) or b3
                        if (tagBodySize > 16_000_000) return@ExtractorContext null
                        val chunk = ByteArray(10 + tagBodySize)
                        header.copyInto(chunk)
                        val read = raf.read(chunk, 10, tagBodySize)
                        if (read < tagBodySize) return@ExtractorContext null
                        Id3v2FrameDecoder.decode(chunk, id3WalkMode)
                    }
                } catch (_: IOException) { null }
            },
            readAndDecodeId3v2Uri = { uri, metadataOffset ->
                val ctx = context ?: return@ExtractorContext null
                try {
                    ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        val fis = FileInputStream(pfd.fileDescriptor)
                        val ch = fis.channel
                        try {
                            ch.position(metadataOffset)
                        } catch (_: IOException) {
                            var remaining = metadataOffset
                            while (remaining > 0) {
                                val skipped = fis.skip(remaining)
                                if (skipped <= 0) return@use null
                                remaining -= skipped
                            }
                        }
                        val header = ByteArray(10)
                        if (fis.read(header) < 10) return@use null
                        val b0 = header[6].toInt() and 0x7F
                        val b1 = header[7].toInt() and 0x7F
                        val b2 = header[8].toInt() and 0x7F
                        val b3 = header[9].toInt() and 0x7F
                        val tagBodySize = (b0 shl 21) or (b1 shl 14) or (b2 shl 7) or b3
                        if (tagBodySize > 16_000_000) return@use null
                        val chunk = ByteArray(10 + tagBodySize)
                        header.copyInto(chunk)
                        var totalRead = 0
                        while (totalRead < tagBodySize) {
                            val n = fis.read(chunk, 10 + totalRead, tagBodySize - totalRead)
                            if (n <= 0) return@use null
                            totalRead += n
                        }
                        Id3v2FrameDecoder.decode(chunk, id3WalkMode)
                    }
                } catch (_: IOException) { null }
            },
            probeUriFor = { entity, file ->
                try {
                    if (entity != null && entity.uri.startsWith("content://")) Uri.parse(entity.uri)
                    else Uri.fromFile(file)
                } catch (_: Throwable) { null }
            },
            // Closure-collapse: two SAF closures
            // collapse to one returning a FolderCueLookup pair. Null finder => null closure
            // => Priority-3.5 cascade arm skipped cleanly.
            findFolderCueByUri = folderCueFinder?.let { f ->
                { treeUri, parentDocId, displayName ->
                    f.findCueLookupForFolder(treeUri, parentDocId, displayName)
                }
            },
            id3WalkMode = id3WalkMode,
        )
    }


    /**
     * Build a [SongEntity] from a niche-format [file] on the filesystem.
     *
     * Produces SOURCE_FILESYSTEM rows only. Does not throw for any normal parse or metadata
     * extraction failure — all [Exception] subtypes from parsing are caught and routed to
     * the universal fallback. Errors ([OutOfMemoryError] etc.) are not caught.
     * The caller receives a best-effort entity in all cases.
     *
     * [folderPath] is canonicalized at the leaf file level then the parent is taken —
     * `accessor.canonicalPath(file).let { File(it).parent ?: "" }` — to ensure symlinked
     * leaf files resolve consistently with the standard branch's canonicalization semantics.
     */
    /**
     * Build a [SongEntity] from a SAF-discovered audio document.
     *
     * The SAF walker emits [ScanItem]s carrying the document URI plus the
     * (treeAuthority, parentDocId) coordinate pair. The canonical location is synthesized
     * through [CanonicalLocationSynthesizer.fromSaf].
     *
     * **Scope.** Metadata extraction is routed through
     * [extractMetadata] with the document URI and an open file descriptor, so the niche-format
     * (DSF/DFF) extractors read URI-native. The extractor's tags, duration, sampleRate/bitDepth
     * and APIC offset/size locators populate the entity.
     *
     * Returns null when [context] is null (legacy/test paths) or when MMR fails to
     * open the document — the caller drops the row. Pre-FD-precheck on the documentUri
     * lets us fail fast on missing/revoked grants.
     */
    /**
     * Caller-supplied `existingDateAdded` overlay. The
     * Annalist owns the dateAdded field assignment: when a row already exists in
     * the DAO under the same PK, the caller passes its dateAdded to preserve
     * "sort by recently added" across rescans. Otherwise the row is freshly
     * stamped now. The Annalist owns the stamping policy outright.
     */
    open suspend fun buildEntity(
        scanItem: ScanItem,
        existingDateAdded: Long? = null,
    ): SongEntity? {
        // Zero or negative timestamps would sort as oldest-ever
        // and corrupt 'recently added' ordering. Annalist owns the dateAdded
        // stamping policy; refuse malformed overlays at the seam.
        require(existingDateAdded == null || existingDateAdded > 0) {
            "existingDateAdded must be null or positive epoch seconds"
        }
        val ctx = context ?: return null
        // FD precheck: missing/revoked grant surfaces immediately as null.
        // The PFD is held open through the full extractor call;
        // the `finally` at the bottom of this block is the single close site,
        // ensuring no FD leak on any exception path (including OOM,
        // CancellationException, or unexpected JVM error mid-extractor).
        // The precheck-opened PFD is threaded through
        // extractMetadata(uri, ..., pfd) into each per-format extractor, so each file
        // costs a single IPC.
        val pfd: ParcelFileDescriptor = try {
            ctx.contentResolver.openFileDescriptor(scanItem.documentUri, "r")
        } catch (e: Throwable) {
            Log.w(TAG, "buildEntity FD precheck failed: ${scanItem.displayName}", e)
            return null
        } ?: return null

        try {
            val ext = scanItem.displayName.substringAfterLast('.', "").lowercase()
            // Filter SAF unknown-MIME sentinel class
            // (blank / octet-stream / */*) so NICHE_EXTENSIONS can claim the row.
            // RAW_STREAM_EXTENSIONS take NICHE first, as the MS-seed path does for every key.
            val mimeTypeRaw = (if (ext in FilesystemScanPolicy.RAW_STREAM_EXTENSIONS) FilesystemScanPolicy.NICHE_EXTENSIONS[ext] else null)
                ?: scanItem.mimeType
                    ?.takeUnless { it.isBlank() || it == "application/octet-stream" || it == "*/*" }
                ?: FilesystemScanPolicy.NICHE_EXTENSIONS[ext]
                ?: "audio/*"
            // .dsf MIME canonicalization. A SAF provider may label a .dsf with a
            // non-DSD OEM MIME; isDsd in toSong() would then produce false while playback
            // routes DSD correctly. .dsf is unambiguous — override to canonical DSD MIME
            // when the raw MIME is not already a DSD_MIME_TYPES member. .dff excluded
            // (DFF uses DffContainerParser CMPR-derived compressionType as its witness).
            val mimeType = if (ext == "dsf" &&
                mimeTypeRaw.lowercase() !in SongEntity.DSD_MIME_TYPES) {
                FilesystemScanPolicy.NICHE_EXTENSIONS["dsf"] ?: mimeTypeRaw
            } else {
                mimeTypeRaw
            }

            // URI-native extraction: niche extractors (DSF/DFF)
            // work directly off the document URI via PFD.
            //
            // Resolve the SAF tree-URI once per
            // row via the injected resolver; pack (treeUri, parentDocId) into a SafLocator
            // and thread it through the URI extractor cascade. Null when no resolver is
            // injected (test paths) or no grant matches (revoked / opaque-disambig miss);
            // cascade arm degrades cleanly to existing behaviour.
            val safLocator: SafLocator? = resolveTreeUri?.invoke(
                scanItem.treeAuthority, scanItem.parentDocId,
            )?.let { treeUri -> SafLocator(treeUri, scanItem.parentDocId) }
            var readFailed = false
            val meta: TrackMetadata = try {
                extractMetadata(scanItem.documentUri, scanItem.displayName, mimeType, safLocator, pfd)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "annalist-oom-fallback: ${scanItem.displayName}", e)
                readFailed = true
                uriFallback(scanItem.displayName, mimeType)
            } catch (e: Throwable) {
                Log.w(TAG, "annalist-extract-failed-fallback: ${scanItem.displayName}", e)
                readFailed = true
                uriFallback(scanItem.displayName, mimeType)
            }

            val canonicalLocation = CanonicalLocationSynthesizer.fromSaf(
                scanItem.treeAuthority,
                scanItem.parentDocId,
            )
            val syntheticId = FilesystemScanPolicy.syntheticId(
                // Stable ID anchor: the document URI string. Survives across syncs because
                // SAF document IDs are stable for the lifetime of a granted tree.
                scanItem.documentUri.toString()
            )

            // The FS-walker path has no
            // MS-seed entity to fall back to. This is the ONE downstream blank-guard site
            // for the FS-walker. Sentinels appear here and nowhere in the extractor
            // surface. Filename-stem for title; "<unknown>" for artist/album.
            //
            // Pure-Kotlin
            // [applyBuildEntityBlankGuard] hosts the `?:` cascade so JVM unit tests reach the
            // contract without requiring an Android Context.
            val stem = scanItem.displayName.substringBeforeLast('.', scanItem.displayName)
            val (titleResolved, artistResolved, albumResolved) = applyBuildEntityBlankGuard(meta, stem)

            return SongEntity(
                id = syntheticId,
                title = titleResolved,
                artist = artistResolved,
                album = albumResolved,
                durationMs = meta.durationMs,
                mimeType = mimeType,
                bitDepth = meta.bitDepth,
                sampleRate = meta.sampleRate,
                sourceType = SongEntity.SOURCE_FILESYSTEM,
                uri = scanItem.documentUri.toString(),
                canonicalLocation = canonicalLocation,
                treeAuthority = scanItem.treeAuthority,
                parentDocId = scanItem.parentDocId,
                fileName = scanItem.displayName,
                // Preserve caller-supplied `existingDateAdded`
                // when present, else fresh-stamp. "Sort by recently added" survives
                // rescans intact.
                dateAdded = existingDateAdded ?: (System.currentTimeMillis() / 1000),
                dateModified = scanItem.lastModified,
                artResolved = false,
                // Album identity keys on (album, albumArtist) when an album-level artist is
                // witnessed; falls back to per-track artist otherwise. Per-track PERFORMER
                // variation (compilations, classical with soloists, CUE-enriched DSD with
                // per-track PERFORMER lines) would otherwise hash divergently and split the
                // album across the Cantor's albumId-equality grouping. The album-level field
                // is the doctrinal album-identity witness — what every tagging tool uses.
                //
                // Deliberately the 2-arg overload
                // (no discriminator) at THIS per-file ingest site. The discriminator cascade
                // (albumMbid → albumMedia → albumVersion → albumCatalogNumber → consistent-
                // year rung) requires cohort-wide visibility — whether every track in the
                // (album, identity-artist) group agrees, whether exactly one distinct
                // non-blank value exists for unique-value blank-fill — which a single-file
                // buildEntity call structurally cannot see. The cohort-aware discriminator-
                // based re-key runs ONLY in LibrarySyncManager.syncFilesystem's general
                // identity-recompute sweep, after this row (and its cohort siblings) reach
                // 100% enrichment. This call always lands the 2-field baseline
                // first; the sweep re-keys it later if/when the cohort qualifies.
                albumId = FilesystemScanPolicy.syntheticAlbumId(
                    albumResolved,
                    meta.albumArtist?.takeUnless { it.isBlank() } ?: artistResolved,
                ),
                albumArtUri = null,
                embeddedArtPath = null,
                trackNumber = meta.trackNumber,
                discNumber = meta.discNumber,
                // The five tag axes
                // are persisted inline from the already-populated TrackMetadata.
                // The tag-enrichment sibling pass enriches Tier 1 capable rows + schema-upgrade
                // backfill only. `lastEnrichedDateModified = scanItem.lastModified`
                // short-circuits the `tagEnrichmentCandidates` predicate
                // (SongDao.kt:1707) so the sibling pass skips these rows on the next sync.
                // The failure-arm (where `meta = uriFallback(...)` with null fields) STILL
                // sets `lastEnrichedDateModified = scanItem.lastModified`
                // (Tier 3 walker failures are structural; suppress sibling-pass retry).
                // A read that succeeded and for which the
                // library asks FFmpeg ([wouldAskFfmpeg]) is left unstamped, so the enrichment
                // pass asks once in the background and stamps it.
                albumArtist = meta.albumArtist,
                genre = meta.genre,
                composer = meta.composer,
                compilation = meta.compilation,
                bpm = meta.bpm,
                initialKey = meta.initialKey,
                // Four discriminator axes,
                // persisted inline same as the five tag axes above.
                albumMbid = meta.albumMbid,
                albumMedia = meta.albumMedia,
                albumVersion = meta.albumVersion,
                albumCatalogNumber = meta.albumCatalogNumber,
                // Two more discriminator/display
                // axes, persisted inline same as the four axes above.
                albumBarcode = meta.albumBarcode,
                recordLabel = meta.recordLabel,
                // Persisted
                // inline same as the two axes above.
                isrc = meta.isrc,
                // Six more
                // fields, persisted inline same as isrc above.
                releaseDate = meta.releaseDate,
                style = meta.style,
                country = meta.country,
                producer = meta.producer,
                engineer = meta.engineer,
                mixer = meta.mixer,
                lastEnrichedDateModified = scanItem.lastModified
                    .takeUnless { !readFailed && wouldAskFfmpeg(scanItem.displayName, meta.codec) },
                mbid = null,
                fileSize = scanItem.size.takeIf { it > 0 },
                apicOffset = meta.apicOffset,
                apicSize = meta.apicSize,
                // Persisted inline same as the front
                // triad above.
                apicOffsetBack = meta.apicOffsetBack,
                apicSizeBack = meta.apicSizeBack,
                releaseYear = meta.year,
                // Persist compressed-DSD discriminator. Non-DSD niche
                // ingest leaves this null. DSF/DFF rows carry no compressionType at this
                // seam — the DSF extractor does not set meta.compressionType (DSF carries no
                // compression-type header field; its DSD nature is conveyed by the file
                // extension / MIME, which `buildEntity` canonicalizes above for `.dsf`).
                // DFF rows set compressionType via DffContainerParser (CMPR chunk).
                compressionType = meta.compressionType,
                // Probe-witnessed container envelope
                // (FFmpeg `iformat->name` or lowercased FLAC). Null on DSD rows
                // (probe short-circuits on DSD MIMEs; DSD envelope rides
                // `SourceMetadata.envelope` via parser-stamped `DsdStreamInfo.dsdContainer`).
                containerFormat = meta.containerFormat,
                // The codec the reader found. The row's
                // sentinel is stamped above, so the tag-enrichment pass does not re-read it until
                // the sentinel is reset (a changed file, or a migration's reset).
                codec = meta.codec,
            )
        } finally {
            try { pfd.close() } catch (_: Throwable) { /* best-effort close */ }
        }
    }

    /**
     * Returns the `(canonicalLocation, fileName)` key pair that [buildEntity] would
     * assign to this [ScanItem] — the same shape as the `safByCanonical` map
     * in [com.voxmachinaaudio.player.data.LibrarySyncManager], which is
     * keyed by [com.voxmachinaaudio.player.data.db.SongDao.SafCanonicalProjection].
     *
     * Pure over [ScanItem] fields; no I/O, no suspension required. Used by
     * [LibrarySyncManager]'s docid-rotation fallback to resolve a stale DB row via its
     * canonical identity even when the document ID has changed after a revoke+re-grant.
     *
     * Returns null if [CanonicalLocationSynthesizer.fromSaf] produces an empty string
     * (opaque-authority failure) — callers should skip the fallback in that case.
     *
     * Synthesises the key without executing
     * the full build; callers look up `safByCanonical[key]?.id`
     * to find the stale PK.
     */
    fun canonicalKeyForScanItem(item: ScanItem): Pair<String, String>? {
        val canonicalLocation = CanonicalLocationSynthesizer.fromSaf(
            item.treeAuthority,
            item.parentDocId,
        )
        if (canonicalLocation.isEmpty()) return null
        return canonicalLocation to item.displayName
    }

    /**
     * Build an arbitrated [SongEntity] from an incapable MediaStore-seeded entity.
     *
     * **Contract — incapable-row-only worker.** Callers MUST gate on
     * [MediaStoreCapability.isCapable] first. Only incapable rows (those where MediaStore
     * supplied deficient metadata) reach this helper. Calling it on a capable row is a
     * programming error — the helper does NOT re-validate, and unnecessary I/O results.
     *
     * Accepts [mediaStoreSongEntity] (a [SongEntity] built from MediaStore cursor data)
     * and returns a new [SongEntity] with Annalist-extracted metadata replacing the
     * deficient fields (title, artist, album, durationMs, bitDepth, sampleRate, mimeType,
     * releaseYear, apicOffset, apicSize). Row identity fields (id, uri, folderPath,
     * fileName, dateAdded, dateModified, albumId, albumArtUri, sourceType, fileSize,
     * artResolved) are preserved from the MediaStore seed.
     *
     * APIC locator persistence: when the file carries an extractable APIC frame,
     * [apicOffset] and [apicSize] are set on the returned entity. [LibrarySyncManager.resolveArt]
     * consumes these locators to perform the RAF read. APIC bytes are NOT returned here.
     *
     * On extractor failure (`meta == null`), [buildFromMediaStoreSeed] preserves the
     * MS-seeded entity unchanged (with `apicOffset` / `apicSize` cleared). No sentinel
     * synthesis at this path: there is no filename-title / `<unknown>` fall-through here
     * — that surfaces only on the FS-walker path at [buildEntity]. Only [arbitrateMsSeed]
     * (invoked when `meta` is non-null) applies the `?:` cascade, preserving MS truth
     * where the extractor was silent. The row is never silently dropped; the caller always
     * receives a best-effort entity.
     *
     * Cites [Doctrine/charter.md §I.1]: build for truth, not convenience.
     */
    open suspend fun buildFromMediaStoreSeed(
        mediaStoreSongEntity: SongEntity,
    ): SongEntity {
        val entity = mediaStoreSongEntity
        // Tier 3 enrichment for content:// seeds. The URI-native extractor at
        // extractMetadata(uri, displayName, mimeType) is the authoritative path
        // — without it every MS-incapable row (and ALL
        // DSF/DFF MS rows, which `partitionCapableForTier2` routes here unconditionally)
        // would fall through to the preserve-seed-minus-APIC fallback below, silently
        // degrading fidelity + losing embedded art on every sync.
        //
        // The file:// branch below is not a live path: production rows are content://,
        // and its own note gives the proof. Should a legacy row ever reach it,
        // it logs a warning and reads the file.
        val ext = entity.fileName.substringAfterLast('.', "").lowercase()
        // MS-seed path: NICHE_EXTENSIONS first (MediaStore's MIME for niche extensions
        // is often a generic fallback). The SAF-walker [buildEntity] gives this order only to
        // FilesystemScanPolicy.RAW_STREAM_EXTENSIONS; for every other key it filters the SAF
        // sentinel class before falling through to NICHE.
        val mimeType = FilesystemScanPolicy.NICHE_EXTENSIONS[ext]
            ?: entity.mimeType
            ?: "audio/*"

        val meta: TrackMetadata? = when {
            entity.uri.startsWith("file://") -> {
                // This branch + the entire File-based
                // extractor surface (extractMetadata(file), extractDsf/Dff/ViaFfmpeg(file),
                // readAndDecodeId3v2(file), buildFromId3/Mmr/Diin/ContainerOnlyFallback File-
                // keyed forms, ~250 LOC total) is structurally dead:
                // MIGRATION_18_19 destructively recreates the songs table, after which no
                // production-write path produces file:// URIs (MS ingest uses
                // ContentUris.withAppendedId → content://; SAF ingest uses
                // DocumentsContract.buildDocumentUriUsingTree → content://). Surgical
                // deletion is deferred: ~14 `.disabled` test files reference the
                // File-keyed helpers.
                Log.w(TAG, "annalist-seed unexpected file:// uri: ${entity.fileName}")
                val file = File(entity.uri.removePrefix("file://"))
                try {
                    extractMetadata(file, mimeType, entity = entity)
                } catch (e: Exception) {
                    Log.w(TAG, "annalist-seed-failed: ${entity.fileName}", e)
                    null
                }
            }
            else -> {
                try {
                    // MS-seed path: safLocator is null
                    // (no SAF coords on MS-origin rows); P3.5 cascade arm skipped.
                    extractMetadata(
                        Uri.parse(entity.uri),
                        entity.fileName,
                        mimeType,
                        safLocator = null,
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "annalist-seed-uri-failed: ${entity.fileName}", e)
                    null
                }
            }
        }

        return if (meta != null) {
            // This row is stamped here, so the library asks
            // FFmpeg now ([wouldAskFfmpeg], [resolveFfmpegCodec]); only the codec changes.
            val witnessed = if (wouldAskFfmpeg(entity.fileName, meta.codec)) {
                meta.copy(codec = resolveFfmpegCodec(Uri.parse(entity.uri), entity.fileName, mimeType, meta.codec))
            } else {
                meta
            }
            arbitrateMsSeed(entity, witnessed)
        } else {
            // Fallback: preserve seed data, clear APIC locators (unknown state).
            Log.w(TAG, "annalist-seed-fallback: ${entity.fileName} (file path unresolvable or parse failed)")
            entity.copy(
                apicOffset = null,
                apicSize = null,
                // Unknown state clears the back
                // locator too — mirrors the front clear exactly.
                apicOffsetBack = null,
                apicSizeBack = null,
            )
        }
    }

    /**
     * Pure arbitration step for [buildFromMediaStoreSeed]: merge [meta] (extractor output)
     * onto [entity] (MS-seeded SongEntity). Extracted from the inline `.copy()` block
     * to enable unit-test coverage of the
     * arbitration cascade without requiring the Uri.parse-bearing call path.
     *
     * Arbitration discipline (?:-cascade for nullable fields, direct override for fields
     * the extractor is authoritative on):
     *  - Direct override: mimeType, apicOffset, apicSize
     *  - durationMs: preserve seed when extractor returns 0 (degenerate
     *    header preservation)
     *  - ?:-cascade: title, artist, album (witness yields null → MS-supplied seed value
     *    survives, Charter A1's identity-truth duty preserved), bitDepth, sampleRate,
     *    releaseYear, compressionType, trackNumber, discNumber, albumArtist (extractor
     *    value when non-null, else seed).
     *
     * **Empty-title pin:** when both `meta.title` is null AND `entity.title`
     * is empty-string `""` (MS's typical encoding of "absent"), the persisted value is
     * `""` verbatim. The forge does NOT replace empty with `"<unknown>"` at this boundary
     * (Charter A1: the forge does not lie to make MediaStore look complete).
     *
     * **Non-null column pin:** `SongEntity.title/artist/album` remain
     * non-null `String` columns. The `String? ?: String` cascade type-resolves to
     * `String` (Kotlin type-safe); no schema migration is required.
     */
    internal fun arbitrateMsSeed(entity: SongEntity, meta: TrackMetadata): SongEntity =
        entity.copy(
            // ?:-cascade. MS-seeded
            // entity.title/artist/album are non-null `String` per SongEntity column shape.
            title = meta.title ?: entity.title,
            artist = meta.artist ?: entity.artist,
            album = meta.album ?: entity.album,
            // Preserve seed durationMs when probe could not
            // establish it (degenerate header) — MS-supplied duration is
            // authoritative on standard formats. Only overwrite when probe
            // returned a positive value.
            durationMs = if (meta.durationMs > 0L) meta.durationMs else entity.durationMs,
            mimeType = meta.mimeType,
            bitDepth = meta.bitDepth ?: entity.bitDepth,
            sampleRate = meta.sampleRate ?: entity.sampleRate,
            releaseYear = meta.year ?: entity.releaseYear,
            apicOffset = meta.apicOffset,
            apicSize = meta.apicSize,
            // Direct override, same discipline as
            // the front triad immediately above (extractor is authoritative on APIC
            // locators; arbitrateMsSeed does NOT ?:-cascade these).
            apicOffsetBack = meta.apicOffsetBack,
            apicSizeBack = meta.apicSizeBack,
            // Arbitrated WavPack-DSD MS seeds carry the
            // discriminator. Standard-path arbitration leaves it null.
            compressionType = meta.compressionType ?: entity.compressionType,
            // ?:-cascade: extractor value when
            // non-null, else seed (an MS seed has null containerFormat).
            containerFormat = meta.containerFormat ?: entity.containerFormat,
            // APEv2-derived track/disc/
            // albumArtist must survive arbitration onto the MS-seed path. WavPack
            // rows ride this path exclusively (MediaStore can't decode WavPack),
            // so without these three lines APEv2 enrichment would be silently dropped.
            // ?:-cascade preserves any MS-supplied value when the extractor
            // returns null — same shape as compressionType above.
            //
            // Dual duty:
            // (1) WavPack/APEv2 rescue when MS is structurally silent.
            // (2) Format-native displacement on the album-artist axis: for MS-visible
            //     formats (FLAC, Ogg, Opus, MP3-ID3v2), the extractor carries a
            //     real TPE2/ALBUMARTIST value.
            //     When non-null, it displaces the MS-supplied entity.albumArtist — forge
            //     witness over OEM-translation per Charter A1.3.
            //     Sentinel-defended at the decoder boundary.
            trackNumber = meta.trackNumber ?: entity.trackNumber,
            discNumber = meta.discNumber ?: entity.discNumber,
            albumArtist = meta.albumArtist ?: entity.albumArtist,
            // Five-axis cascade per Charter A1.3
            // (Honor-or-fallthrough): when the extractor yields null at a tag-axis seam,
            // fall through to the MS-seeded value as the next witness in priority.
            // `lastEnrichedDateModified = entity.dateModified` short-circuits the tag-enrichment
            // predicate at `SongDao.kt:1707` so the sibling pass skips this row.
            genre = meta.genre ?: entity.genre,
            composer = meta.composer ?: entity.composer,
            compilation = meta.compilation ?: entity.compilation,
            bpm = meta.bpm ?: entity.bpm,
            initialKey = meta.initialKey ?: entity.initialKey,
            // Four discriminator axes, same
            // ?:-cascade shape as the five tag axes above.
            albumMbid = meta.albumMbid ?: entity.albumMbid,
            albumMedia = meta.albumMedia ?: entity.albumMedia,
            albumVersion = meta.albumVersion ?: entity.albumVersion,
            albumCatalogNumber = meta.albumCatalogNumber ?: entity.albumCatalogNumber,
            // Two more axes, same ?:-cascade
            // shape as the four discriminators above.
            albumBarcode = meta.albumBarcode ?: entity.albumBarcode,
            recordLabel = meta.recordLabel ?: entity.recordLabel,
            // Same
            // ?:-cascade shape as the two axes above.
            isrc = meta.isrc ?: entity.isrc,
            // Six more
            // axes, same ?:-cascade shape as isrc above.
            releaseDate = meta.releaseDate ?: entity.releaseDate,
            style = meta.style ?: entity.style,
            country = meta.country ?: entity.country,
            producer = meta.producer ?: entity.producer,
            engineer = meta.engineer ?: entity.engineer,
            mixer = meta.mixer ?: entity.mixer,
            // ?:-cascade, same shape as containerFormat: a
            // changed row carries its stored codec on the seed, so a silent read keeps it.
            codec = meta.codec ?: entity.codec,
            lastEnrichedDateModified = entity.dateModified,
        )


    /**
     * Extract metadata from [file], routing by extension.
     *
     * Internal — exposed as internal for test access if needed.
     * Any exception causes a silent fall-through to the universal fallback.
     *
     * [entity] threads the
     * MS-seeded [SongEntity] through so [extractViaFfmpeg] can pick a content://
     * URI when present (Tier 3 path) instead of `file://` (FS-walker path).
     * Defaults to null for the FS-walker call site in [buildEntity].
     */
    internal suspend fun extractMetadata(file: File, mimeType: String, entity: SongEntity? = null): TrackMetadata {
        val ext = file.extension.lowercase()
        return when (ext) {
            "dsf"          -> DsfExtractor.extract(file, mimeType, extractorCtx)
            "dff"          -> DffExtractor.extract(file, mimeType, extractorCtx)
            "wv"           -> WavpackExtractor.extract(file, mimeType, extractorCtx)
                ?: extractViaFfmpeg(file, mimeType, entity)
            "flac"         -> FlacExtractor.extract(file, mimeType, extractorCtx)
            "ogg", "oga"   -> OggExtractor.extract(file, mimeType, extractorCtx)
            "opus"         -> OpusExtractor.extract(file, mimeType, extractorCtx)
            "mp3"          -> Mp3Extractor.extract(file, mimeType, extractorCtx)
            "wav"          -> WavExtractor.extract(file, mimeType, extractorCtx)
            "aif", "aiff"  -> AiffExtractor.extract(file, mimeType, extractorCtx)
            "m4a", "mp4", "aac" -> Mp4Extractor.extract(file, mimeType, extractorCtx)
            else           -> extractViaFfmpeg(file, mimeType, entity)
        }
    }

    /**
     * URI-native extractMetadata for SAF-discovered documents. The optional [pfd]
     * parameter accepts a preopened
     * [ParcelFileDescriptor] from [buildEntity]'s precheck. When non-null, the
     * extractor cascade reuses [pfd] instead of opening its own — saving one
     * `ContentResolver.openFileDescriptor` IPC per file on the per-format path.
     *
     * Routes by extension on [displayName]; the per-format internal extractors read bytes
     * via [com.voxmachinaaudio.player.data.extractors.withPfdInput] (PFD →
     * FileInputStream + FileChannel) rather than [RandomAccessFile] so any
     * [android.content.ContentResolver]-issued FD works (content://, file://, both fine).
     *
     * ## Boundary — tag-enrichment pass
     *
     * **Only [buildEntity] may supply a non-null [pfd].** All other callers MUST
     * allow [pfd] to default to `null`. Specifically: [extractTagsOnly] (tag-enrichment
     * path), all test callers, and any future enrichment-
     * adjacent caller MUST pass `pfd = null` (or omit it). Supplying a PFD from
     * outside [buildEntity] would silently collapse the post-sync
     * separation of the deliberately-separated tag-enrichment pass.
     *
     * **`pfd` propagates from
     * [buildEntity] through `extractMetadata` → per-format extractor → (for MP3)
     * [com.voxmachinaaudio.player.audio.mp3.Mp3Extractor.peekApeV2ForBpmAndKey]
     * as a same-PFD borrow.** The originator constraint is unchanged; secondary
     * receivers under the buildEntity chain are structurally lawful.
     *
     * Enforcement is **annotation + prose**. This overload carries
     * `@RestrictTo(LIBRARY_GROUP)` for IDE-level discouragement signaling
     * (`RestrictedApiUsage` inspection, even in single-module mode), at parity with the
     * sibling [extractTagsOnly] at `MediaAnnalist.kt:1540+`. The prose KDoc above carries
     * the load-bearing prohibition; the annotation carries the IDE
     * signal.
     *
     * Tag-axis persistence is folded inline for Tier 2/Tier 3 rows
     * while the sibling pass stays alive for Tier 1 + schema-upgrade backfill.
     * The propagation chain is
     * `buildEntity` → `extractMetadata(pfd)` →
     * `Mp3Extractor.extract(pfd)` → `Mp3Extractor.peekApeV2ForBpmAndKey(borrowedPfd)`;
     * only [buildEntity] originates
     * non-null `pfd`.
     */
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    internal suspend fun extractMetadata(
        uri: Uri,
        displayName: String,
        mimeType: String,
        safLocator: SafLocator? = null,
        pfd: ParcelFileDescriptor? = null,
    ): TrackMetadata {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        // The native extractors, or null: WavPack's PCM arm and every unsupported extension
        // fall through to the FFmpeg probe.
        return dispatchByExtension(ext, uri, displayName, mimeType, extractorCtx, safLocator, pfd)
            ?: extractViaFfmpegUri(uri, displayName, mimeType)
    }

    /**
     * The ONE per-extension dispatch over the URI-native extractors ([extractMetadata],
     * [extractTagsOnly], [extractPictureLocators] and
     * [extractLyricCandidates] share it; a fifth copy of this `when` is the sprawl).
     *
     * Returns `null` for an extension with no native extractor and for WavPack's PCM arm
     * (which yields null by contract); each caller decides what null means. [forceTail] is
     * meaningful to MP3 only and is passed `true` by [extractLyricCandidates] alone.
     *
     * **Not a residual copy:** the `File` overload, [extractMetadata] (`File`,
     * ...), is a deliberate sibling, not a fifth copy of this `when`. It calls each
     * extractor's `File` entry point (the filesystem walker's path) and owns the FFmpeg
     * fallbacks — `else` and WavPack's PCM arm go to [extractViaFfmpeg] with the
     * [SongEntity] threading — which this URI/PFD dispatch deliberately does not have; it
     * was never one of the four copies this helper consolidated.
     */
    private suspend fun dispatchByExtension(
        ext: String,
        uri: Uri,
        displayName: String,
        mimeType: String,
        ctx: ExtractorContext,
        safLocator: SafLocator?,
        pfd: ParcelFileDescriptor?,
        forceTail: Boolean = false,
    ): TrackMetadata? = when (ext) {
        "dsf"          -> DsfExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)
        "dff"          -> DffExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)
        "wv"           -> WavpackExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)
        "flac"         -> FlacExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)
        "ogg", "oga"   -> OggExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)
        "opus"         -> OpusExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)
        "mp3"          -> Mp3Extractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd, forceTail)
        "wav"          -> WavExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)
        "aif", "aiff"  -> AiffExtractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)
        "m4a", "mp4", "aac" -> Mp4Extractor.extract(uri, displayName, mimeType, ctx, safLocator, pfd)
        else           -> null
    }


    /**
     * Text-only extraction for the tag-enrichment pass.
     *
     * Constructs a one-shot [ExtractorContext] with `sourceFidelityProbe = null` to
     * deliberately skip the FFmpeg fidelity probe (sampleRate / bitDepth / APIC reads).
     * **One FFmpeg open, codec only:** for
     * `.wma`, `.mka`, `.webm` and the raw streams ([FilesystemScanPolicy.RAW_STREAM_EXTENSIONS],
     * including `mpc`), which have no in-house reader, the production probe opens
     * the file once and only [FidelityProbeResult.codecName] is kept, as
     * [TagWitnessResult.codec], with `tagsRead = false` so the caller writes the codec alone.
     * **One FFmpeg open for the witnessed family:** the same
     * open runs for a `.wav` whose reader named no codec or `pcm_s16le`, and for an `.m4a`/`.mp4`
     * whose reader named none. A codec of the witnessed family
     * ([FilesystemScanPolicy.isWitnessedFamilyCodec]) is kept. Otherwise a `.wav` keeps the
     * reader's `pcm_s16le`, or with no reader codec FFmpeg's name as the scan's probe branch
     * stores it; an `.m4a`/`.mp4` gets null. The reader's tag axes are returned as always; every
     * other reader codec makes no FFmpeg call.
     * **Ogg-FLAC, codec only:** an `.ogg`/`.oga` read whose codec
     * is `flac` returns that codec with `tagsRead = false` and no tag.
     * Routes by extension on [displayName] the same
     * way [extractMetadata] does, and carries the resulting [TrackMetadata]'s tag axes and
     * codec into the [TagWitnessResult].
     *
     * **Consumer scope — LSM-internal ONLY:** this entry point is annotated
     * `@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)` for documentation intent and IDE/lint
     * signaling. In the current single-module Vox configuration the annotation does NOT
     * provide compile-time build-gate enforcement (`RestrictedApiUsage` lint only fires
     * on inter-module calls). The annotation discourages parallel-mechanism abuse from
     * non-LSM call sites (scrobble seam, share-card seam, display-time enrichment seam)
     * that would silently bypass the load-bearing fidelity probe paths. DO NOT call this
     * function from outside [LibrarySyncManager].
     *
     * **`sourceFidelityProbe = null` — graceful-degradation path (ExtractorContext.kt:62):**
     * constructing [ExtractorContext] with a null probe is a documented and supported
     * degradation posture (the context is safe with all-null fields). The per-format
     * extractors gracefully fall through on null probe, returning only the tag fields
     * they can extract natively without an FFmpeg demux pass.
     *
     * **No APIC read:** passing `sourceFidelityProbe = null` ensures the APIC byte-read
     * path in FFmpeg-standard-format extractors is never entered. Per-format native
     * extractors (FlacExtractor, OggExtractor, etc.) do read METADATA_BLOCK_PICTURE /
     * APIC atoms if present — this is acceptable overhead since the result is discarded
     * (all six tag axes — albumArtist + genre + composer + compilation + bpm + initialKey —
     * are extracted from [TrackMetadata]).
     *
     * **Tag axes (schema 25):** the dispatch block
     * captures the full [TrackMetadata] from each format extractor and pulls six fields
     * (albumArtist + genre + composer + compilation + bpm + initialKey) into
     * [TagWitnessResult]. Wholesale precedence governs the five fields other than albumArtist by default;
     * the **walker-path secondary-fill carve-out** invokes
     * [com.voxmachinaaudio.player.audio.mp3.Mp3Extractor.peekApeV2ForBpmAndKey] for
     * MP3 ONLY (bpm/initialKey only) when the primary witness left those two fields null.
     *
     * **Test-coverage chain:**
     *  - `Mp3ExtractorPeekApeV2Test` — locks the carve-out's structural bound (helper
     *    returns ONLY bpm + initialKey; never leaks genre/composer/compilation).
     *  - `SongDaoTagEnrichmentPredicateTest` — covers sub-cases (a)–(d) on the
     *    widened seven-arm tag-axis clause AND sibling-equality restoration
     *    (Samsung-echo sub-cases e/f/g + Turkish-İ limitation sub-case h).
     *  - `MediaAnnalistExtractTagsOnlyTest` — locks six-field carrier assembly per format
     *    branch of the dispatch `when` block (MP3 wholesale + carve-out, FLAC wholesale,
     *    WAV merger precedence, unsupported-extension empty-result fallthrough).
     *
     * @param uri         Content URI of the audio file (content:// or file://).
     * @param displayName File name with extension (used for format dispatch).
     * @param mimeType    MIME type from the persisted [com.voxmachinaaudio.player.data.db.SongEntity.mimeType].
     * @return [TagWitnessResult] containing the six tag axes (albumArtist + genre, composer,
     *         compilation, bpm, initialKey); each field is null when absent / filtered by
     *         [PlaceholderSentinels] / [WatermarkSentinels] at decoder boundary.
     */
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    internal suspend fun extractTagsOnly(
        uri: Uri,
        displayName: String,
        mimeType: String,
    ): TagWitnessResult {
        // Construct a text-only ExtractorContext: sourceFidelityProbe = null deliberately
        // skips the FFmpeg fidelity pass (sampleRate / bitDepth / APIC reads). All other
        // fields are inherited from the production extractorCtx so native tag parsers
        // (FlacExtractor, VorbisCommentDecoder, etc.) operate normally. Null probe is the
        // documented graceful-degradation posture per ExtractorContext.kt:62.
        val textOnlyCtx = extractorCtx.copy(sourceFidelityProbe = null)
        val ext = displayName.substringAfterLast('.', "").lowercase()
        // Per-format dispatch mirrors extractMetadata(Uri). Capture full [TrackMetadata]
        // so all the tag axes and the codec ride through; null on unsupported formats.
        // The dispatch `when` yields TrackMetadata? because WavpackExtractor.extract is
        // the only branch returning nullable; the trailing Elvis short-circuits both the
        // unsupported-extension `else` arm and the WavPack nullable arm via one path.
        // Unknown or unsupported extension (null from the shared dispatch): no native text
        // decoder available, so no tag is read; the carrier says so (`tagsRead = false`) and
        // the caller writes only the codec, leaving every tag axis as stored.
        // For the codec: `.wma`, `.mka`, `.webm` and the raw streams
        // (FilesystemScanPolicy.RAW_STREAM_EXTENSIONS, including `mpc`) have
        // no in-house reader, so the existing FFmpeg probe opens the file once and only its codec
        // name is kept; no tag, depth or rate from it is used. The open runs whether or not
        // the row holds a codec: a candidate is a changed file or a reset sentinel, exactly
        // when the stored name may be stale. A failed open yields a null codec, which the
        // caller's cascade turns into the stored one. Every dispatch arm passes pfd = null
        // (tag-enrichment boundary). A WAV or MP4 read may take the same open below.
        val metadata = dispatchByExtension(ext, uri, displayName, mimeType, textOnlyCtx, null, null)
            ?: return if (needsFfmpegCodecWitness(displayName)) {
                TagWitnessResult(codec = ffmpegCodecName(uri, mimeType), tagsRead = false)
            } else {
                TagWitnessResult(tagsRead = false)
            }

        // An Ogg-FLAC read yields its
        // codec and no tags here, so the caller writes the codec alone and every tag axis stays
        // as stored; the names arrive on a rescan, through buildEntity / the arbiter.
        if ((ext == "ogg" || ext == "oga") && metadata.codec == "flac") {
            return TagWitnessResult(codec = metadata.codec, tagsRead = false)
        }

        // FFmpeg content-probes
        // a WAV it reads as pcm_s16le (a DTS-CD, an S/PDIF-wrapped stream), so a 16-bit PCM read
        // or a WAV read that named no codec asks it; a family answer wins. An MP4 read that named
        // no codec (an entry it does not name) asks it too and keeps only a family answer.
        val codec = resolveFfmpegCodec(uri, displayName, mimeType, metadata.codec)

        // Wholesale precedence governs all five fields by default.
        var bpm = metadata.bpm
        var initialKey = metadata.initialKey

        // Walker-path secondary-fill carve-out for MP3 bpm/initialKey ONLY.
        // Cohort: DJ-tagged MP3 with ID3v2 winning + APEv2 carrying bpm/key.
        // No other field, no other extractor, no other path receives this treatment.
        // The helper uses `textOnlyCtx` (the local copy with sourceFidelityProbe = null)
        // for consistency with all other dispatches in this function.
        if (ext == "mp3" && (bpm == null || initialKey == null)) {
            // Tag-enrichment boundary (MediaAnnalist.kt:941): only buildEntity supplies
            // a non-null pfd. extractTagsOnly passes null — the borrow overload's
            // null-branch falls back to legacy open-and-own.
            val ape = Mp3Extractor.peekApeV2ForBpmAndKey(uri, textOnlyCtx, borrowedPfd = null)
            if (bpm == null) bpm = ape?.bpm
            if (initialKey == null) initialKey = ape?.initialKey
        }

        return TagWitnessResult(
            albumArtist = metadata.albumArtist,
            genre = metadata.genre,
            composer = metadata.composer,
            compilation = metadata.compilation,
            bpm = bpm,
            initialKey = initialKey,
            // Wholesale precedence (same as
            // albumArtist/genre above); no MP3 carve-out exists for these axes.
            albumMbid = metadata.albumMbid,
            albumMedia = metadata.albumMedia,
            albumVersion = metadata.albumVersion,
            albumCatalogNumber = metadata.albumCatalogNumber,
            // Wholesale precedence (same as
            // albumMbid/etc. above); no MP3 carve-out exists for these axes.
            albumBarcode = metadata.albumBarcode,
            recordLabel = metadata.recordLabel,
            // Wholesale
            // precedence (same as albumBarcode/etc. above); no MP3
            // carve-out exists for this axis.
            isrc = metadata.isrc,
            // Wholesale
            // precedence (same as isrc above); no MP3 carve-out exists
            // for these six axes.
            releaseDate = metadata.releaseDate,
            style = metadata.style,
            country = metadata.country,
            producer = metadata.producer,
            engineer = metadata.engineer,
            mixer = metadata.mixer,
            // The reader's codec; the caller cascades it.
            codec = codec,
        )
    }

    /**
     * The codec to store for [displayName] given its reader's [readerCodec]: [readerCodec] itself
     * unless [wouldAskFfmpeg] holds; then one FFmpeg open ([ffmpegCodecName]). A codec of the
     * witnessed family ([FilesystemScanPolicy.isWitnessedFamilyCodec]) is stored. Otherwise a
     * `.wav` keeps the reader's `pcm_s16le`, or with no reader codec FFmpeg's name as the scan's
     * probe branch stores it; an `.m4a`/`.mp4` gets null. Called by [extractTagsOnly] (the
     * tag-enrichment pass) and [buildFromMediaStoreSeed] (Tier 3).
     */
    internal suspend fun resolveFfmpegCodec(uri: Uri, displayName: String, mimeType: String, readerCodec: String?): String? {
        if (!wouldAskFfmpeg(displayName, readerCodec)) return readerCodec
        val asked = ffmpegCodecName(uri, mimeType)
        return when {
            FilesystemScanPolicy.isWitnessedFamilyCodec(asked) -> asked
            displayName.substringAfterLast('.', "").lowercase() == "wav" -> readerCodec ?: asked
            else -> null
        }
    }

    /**
     * The FFmpeg decoder's name for [uri], from one [SourceFidelityProbe.probe] (renamed to the
     * codec table's name for the decoders [SourceFidelityProbe.sanitizeFfmpegCodecName] maps),
     * or null when the probe is absent or fails or the codec table does not list the name. The tag-enrichment pass's codec-only read for the
     * extensions [needsFfmpegCodecWitness] names, and
     * for the WAV and MP4 reads [resolveFfmpegCodec] asks about.
     */
    private suspend fun ffmpegCodecName(uri: Uri, mimeType: String): String? = try {
        extractorCtx.sourceFidelityProbe?.probe(uri, mimeType)?.codecName
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * Picture-scoped sibling of [extractTagsOnly]. Same `@RestrictTo` + sole-lawful-caller discipline as [extractTagsOnly]:
     * the ONLY caller is [LibrarySyncManager.resolveArtForRow]'s typed complement for
     * the Tier-1 (capable MediaStore) cohort. DO NOT call this from any other site.
     *
     * **`sourceFidelityProbe = null` — same graceful-degradation posture as
     * [extractTagsOnly]** (verified against `extractorCtx`'s field shape at
     * MediaAnnalist.kt:740-842): the typed per-format extractors populate
     * [TrackMetadata.apicOffset] / [TrackMetadata.apicSize] / [TrackMetadata.apicBackPresent]
     * under a null probe — no FFmpeg fidelity pass is needed to locate a PICTURE/APIC
     * block, only to decode audio properties this caller discards.
     *
     * **Uri-only signature — no third PFD originator:**
     * every dispatch arm below passes `pfd = null`, mirroring [extractTagsOnly]
     * exactly. The FFmpeg-probe posture (null) is decided explicitly here, not
     * inherited silently.
     *
     * Unlike [extractTagsOnly] there is no APE bpm/key carve-out — that cascade
     * is bpm/initialKey-specific and out of scope for a picture-locator lookup.
     *
     * @return null when the extension is unsupported/typeless or the extractor
     *         yielded no [TrackMetadata] (WavPack's nullable arm) — caller falls
     *         back to the legacy MMR path on null.
     *
     * **No `mimeType` param:** the sole caller ([LibrarySyncManager.resolveArtForRow])
     * has no real MIME type to give, and the value only ever fed each extractor's
     * `TrackMetadata.mimeType` field, which [PictureLocators] never projects.
     */
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    internal suspend fun extractPictureLocators(
        uri: Uri,
        displayName: String,
    ): PictureLocators? {
        val textOnlyCtx = extractorCtx.copy(sourceFidelityProbe = null)
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val mimeType = ""
        // Unknown / unsupported extension (null from the shared dispatch): no native
        // picture-typed decoder. Caller falls back to MMR.
        val metadata = dispatchByExtension(ext, uri, displayName, mimeType, textOnlyCtx, null, null)
            ?: return null

        return PictureLocators(
            frontOffset = metadata.apicOffset,
            frontSize = metadata.apicSize,
            backPresent = metadata.apicBackPresent,
            backOffset = metadata.apicOffsetBack,
            backSize = metadata.apicSizeBack,
        )
    }


    /**
     * Lyric-scoped sibling of [extractTagsOnly] and [extractPictureLocators].
     * Reads every lyric text the file's tag carriers hold and
     * returns them as a [LyricCandidate] list in carrier/frame order (the reader ranks them;
     * this function never chooses).
     *
     * **Consumer scope — LSM-internal ONLY:** annotated
     * `@RestrictTo(RestrictTo.Scope.LIBRARY_GROUP)` for documentation intent and IDE/lint
     * signalling (the annotation does not build-gate a single-module app). The **sole lawful
     * caller** is [LibrarySyncManager.readLyricCandidatesForSong]; DO NOT call this from the
     * scan, the enrichment pass, the scrobble seam or any other site. It exists for the
     * displayed track at play time, never for a library sweep.
     *
     * **What differs from the scan walk, all structural:**
     *  - runs on [lyricCtx]: no fidelity probe, and [Id3WalkMode.LYRIC_READ], so a picture
     *    frame's body (`APIC`/`PIC`) is skipped **before** the walker copies it — an MP3 with
     *    a 10 MB cover is not copied again on every track change;
     *  - passes `forceTail = true` to [Mp3Extractor], the only call site that does, so APEv2
     *    `Lyrics` is reachable on an MP3 whose ID3v2 carries usable text (the lazy tail
     *    stays for every scan).
     *
     * Uri-only, every dispatch arm `pfd = null` — no third PFD originator.
     *
     * ## The APE-tail arm — this function ONLY
     *
     * **When [dispatchByExtension] returns `null`** — an extension with no native extractor
     * (`.ape` Monkey's Audio, and any unscanned-but-listed container, Musepack included) and
     * WavPack's PCM arm (null by contract: the scan falls through to FFmpeg) — the file
     * is opened once and its APEv2 footer walked directly with
     * [ApeV2FrameDecoder.decodeWalker]; the tag's `Lyrics` items are the candidates. The
     * trigger is the null extractor, NEVER "no candidates were produced": a lyricless FLAC or
     * MP3 pays no footer read. The walker is called directly — NOT
     * `Mp3Extractor.peekApeV2ForBpmAndKey`, which is bpm/key-bounded
     * (`Mp3ExtractorPeekApeV2Test`). [dispatchByExtension] itself, which the scan shares, is
     * untouched by this arm: a `.wv` PCM
     * still falls through to FFmpeg, a `.ape` still gets no native metadata.
     *
     * **This arm is a SECOND OPEN** (the reader passes `pfd = null`, so
     * [withPfdInput] takes its open-and-own branch): there is no precheck PFD to
     * borrow on the play-time path. The cost is one `openFileDescriptor` plus the walker's
     * ~672 B footer probe and its item window, for the displayed track only.
     *
     * **Walker caps, inherited:** the walker rejects a tag of more
     * than 64 items WHOLE (a 65-item tag yields no candidate, not 64), and bounds one text
     * item at 1 MiB. They are the walker's, shared with the scan; this arm does not change
     * them.
     *
     * ## Tag-enrichment boundary propagation (carried from `WavpackExtractor.readApeV2`)
     *
     * The preopened-PFD parameter originates at `buildEntity`'s precheck only (see the KDoc
     * on `extractMetadata(uri, ..., pfd)`).
     * This arm is `private`, is called only from [extractLyricCandidates] — whose contract
     * terminates the chain at the play-time reader, with `pfd = null` — and so originates no
     * PREOPENED-PFD PARAMETER of its own (the descriptor it opens inside `withPfdInput` is a
     * second, arm-local open-and-own handle, never threaded to another extractor); the
     * boundary is structurally preserved. If the arm is ever promoted to
     * non-private visibility or copied to another extractor's body, the boundary statement
     * must follow.
     *
     * @return the candidates; empty when the extension has no native extractor and the file
     *   holds no APEv2 `Lyrics` (no FFmpeg fallback exists here) or the file carries no lyric
     *   text.
     */
    @androidx.annotation.RestrictTo(androidx.annotation.RestrictTo.Scope.LIBRARY_GROUP)
    internal suspend fun extractLyricCandidates(
        uri: Uri,
        displayName: String,
    ): List<LyricCandidate> {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        val dispatched = dispatchByExtension(
            ext, uri, displayName, mimeType = "", ctx = lyricCtx,
            safLocator = null, pfd = null, forceTail = true,
        ) ?: return apeTailLyricCandidates(uri)
        return dispatched.lyricCandidates
    }

    /**
     * The null-extractor arm of [extractLyricCandidates]: open [uri] (open-and-own,
     * `pfd = null`) and walk its APEv2 footer. Total — a missing context, an unreadable or
     * unknown-size file, an absent or malformed footer, or any I/O error is an empty list.
     * See [extractLyricCandidates] for the trigger, the walker caps and the
     * boundary statement.
     */
    private fun apeTailLyricCandidates(uri: Uri): List<LyricCandidate> = try {
        lyricCtx.withPfdInput(uri, null) { _, channel, fileSize ->
            if (fileSize <= 0L) null else ApeV2FrameDecoder.decodeWalker(channel, fileSize)
        }?.lyricCandidates.orEmpty()
    } catch (_: Exception) {
        emptyList()
    }



    /**
     * Calls [SourceFidelityProbe.probe]
     * for a single demux pass that returns sampleRate, bitDepth, and tag fields
     * (title/artist/album/year). On null result (no probe injected, or probe failed)
     * we fall through to the universal [fallback] — there is no MMR fallback on
     * this path: MMR yields a silent-null bitDepth/sampleRate,
     * so we refuse to fabricate fidelity by returning to MMR here.
     *
     * Duration: surfaced via [FidelityProbeResult.durationMs]. FFmpeg supplies
     * `durationUs / 1000`; FLAC computes `total_samples * 1000 / sample_rate` from
     * STREAMINFO. When the probe cannot establish duration (degenerate header) the
     * field arrives as 0L and the Annalist falls back to the seed's durationMs in
     * [buildFromMediaStoreSeed] (the `?: entity.durationMs` overlay there preserves
     * any non-zero MS-supplied value).
     */
    private suspend fun extractViaFfmpeg(file: File, mimeType: String, entity: SongEntity?): TrackMetadata {
        val probe = sourceFidelityProbe ?: return fallback(file, mimeType)
        // probeUriFor returns null on JVM-stubbed Uri builders; SourceFidelityProbe
        // accepts a nullable URI and returns null on null. No broad catch wraps the
        // probe call here: it would swallow test-stub probes returning real fidelity
        // (LG G8 0:00 root cause class). SourceFidelityProbe carries its own typed catch ladder; unexpected
        // exceptions propagate and surface in logs rather than degrading silently.
        val result = probe.probe(extractorCtx.probeUriFor?.invoke(entity, file), mimeType)
            ?: return fallback(file, mimeType)
        // SEAM: FS-walker FLAC with degenerate STREAMINFO (totalSamples=0) lands with durationMs=0L. No MMR fallback.
        // Probe results pass through with blank-collapse;
        // downstream buildEntity / arbitrateMsSeed owns the sentinel-synthesis policy.
        return TrackMetadata(
            title = result.title.takeUnless { it.isBlank() },
            artist = result.artist.takeUnless { it.isBlank() },
            album = result.album.takeUnless { it.isBlank() },
            durationMs = result.durationMs,
            mimeType = mimeType,
            bitDepth = result.bitDepth,
            sampleRate = result.sampleRateHz,
            year = result.year,
            // Probe-witnessed container envelope.
            containerFormat = result.containerFormat,
            // The FFmpeg decoder's name.
            codec = result.codecName,
        )
    }

    /**
     * URI-native standard-format extractor. Drives the [SourceFidelityProbe] directly
     * against [uri]. No probeUriFor indirection: the SAF caller already has the
     * content URI in hand.
     */
    private suspend fun extractViaFfmpegUri(uri: Uri, displayName: String, mimeType: String): TrackMetadata {
        val probe = sourceFidelityProbe ?: return uriFallback(displayName, mimeType)
        val result = probe.probe(uri, mimeType) ?: return uriFallback(displayName, mimeType)
        // A TrueHD, MLP or DTS stream that states no length
        // (a raw .thd/.mlp: the native open reports none for FFmpeg's bit-rate estimate; a raw DTS-HD
        // .dts) is counted here and nowhere else: its samples over its rate. A failed count stores no
        // length.
        val durationMs = if (countsStreamLength(result)) {
            probe.countRawStreamSamples(uri)?.let { it * 1000L / result.sampleRateHz } ?: 0L
        } else {
            result.durationMs
        }
        // Probe results pass through with blank-collapse;
        // downstream buildEntity / arbitrateMsSeed owns the sentinel-synthesis policy.
        return TrackMetadata(
            title = result.title.takeUnless { it.isBlank() },
            artist = result.artist.takeUnless { it.isBlank() },
            album = result.album.takeUnless { it.isBlank() },
            durationMs = durationMs,
            mimeType = mimeType,
            bitDepth = result.bitDepth,
            sampleRate = result.sampleRateHz,
            year = result.year,
            // Probe-witnessed container envelope.
            containerFormat = result.containerFormat,
            // The FFmpeg decoder's name, for every row built
            // through this path: extensions with no in-house reader, and WavPack PCM, which
            // the WavPack reader hands to this path.
            codec = result.codecName,
        )
    }


    /**
     * URI-keyed universal fallback. Used by [extractViaFfmpegUri]. Yields null
     * title/artist/album — downstream buildEntity / arbitrateMsSeed
     * owns sentinel synthesis.
     */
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

    /**
     * Universal fallback: null title/artist/album, zero duration. No sentinels;
     * downstream buildEntity / arbitrateMsSeed owns synthesis.
     * Logs `niche-fallback` at Log.w for field-validation grep on AOSP-class ROMs.
     */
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
}
