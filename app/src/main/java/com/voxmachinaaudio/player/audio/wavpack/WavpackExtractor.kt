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

package com.voxmachinaaudio.player.audio.wavpack

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.voxmachinaaudio.player.data.ApeV2FrameDecoder
import com.voxmachinaaudio.player.data.ApeV2Tags
import com.voxmachinaaudio.player.data.FolderCueLookup
import com.voxmachinaaudio.player.data.TrackMetadata
import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import com.voxmachinaaudio.player.data.extractors.FidelityWitness
import com.voxmachinaaudio.player.data.extractors.PictureWitness
import com.voxmachinaaudio.player.data.extractors.TextWitness
import com.voxmachinaaudio.player.data.extractors.WitnessOverlayMerger
import com.voxmachinaaudio.player.data.extractors.withPfdInput
import com.voxmachinaaudio.player.data.scan.SafLocator

/**
 * Born-quartered WavPack-DSD metadata extractor.
 *
 * **Honor-or-fallthrough invariant I3b:**
 *  - Returns **null** for PCM-WavPack (probe returns null → "not DSD, fall through to FFmpeg").
 *  - Returns **uriFallback** (non-null) for structural parse failures — niche-ingest
 *    contract is best-effort, never row-dropping.
 *  - Exception: [WavpackParseException.MagicMismatch] returns null (file is not WavPack).
 *
 * **Invariant I4:** [WavpackHeaderProbe] is authoritative for audio-fidelity fields
 * (sampleRateHz, durationMs). APEv2 supplies tags + cover-art enrichment only.
 *
 * **Invariant I5:** [TrackMetadata.compressionType] = "WVDSD" for DSD-WavPack rows;
 * PCM-WavPack returns null (caller falls through).
 *
 * Doctrine anchor: charter.A1.3
 */
object WavpackExtractor {

    private const val TAG = "WavpackExtractor"

    /**
     * Extract WavPack-DSD metadata from a [android.net.Uri] (SAF-primary path).
     * Returns null for PCM-WavPack (I3b).
     */
    suspend fun extract(
        uri: Uri,
        displayName: String,
        mimeType: String,
        ctx: ExtractorContext,
        safLocator: SafLocator? = null,
        pfd: ParcelFileDescriptor? = null,
    ): TrackMetadata? {
        val context = ctx.context ?: return null
        val stem = displayName.substringBeforeLast('.', displayName)
        return try {
            // The WVDSD-vs-PCM classification fires inside the borrow; null still means
            // PCM-WavPack → fall through to the FFmpeg PCM path. The probe is authoritative on
            // fidelity fields. The PFD is caller-borrowed via the threaded `pfd`.
            val streamInfo = ctx.withPfdInput(uri, pfd) { fis, _, fileSize ->
                WavpackHeaderProbe.parseFromStream(fis, fileSize)
            } ?: return null   // null = PCM-WavPack OR open failure → fall through to FFmpeg

            // Streaming walker over the APEv2 footer at file tail. Whole-tag walk regardless
            // of item ordering or embedded-cover-art size; payload bytes skip-advanced via channel
            // arithmetic. Audio-fidelity fields stay WavpackHeaderProbe-authoritative; APEv2
            // supplies tags + cover-art only. Parse failure → null tags → MMR/stem fallbacks apply.
            val ape: ApeV2Tags? = readApeV2(uri, ctx, pfd)
            // Short-circuit the MMR probe when APEv2 supplied a complete tag set.
            val mmr = if (ape?.hasUsableTags() == true) {
                null
            } else {
                ctx.probeMmrUri?.let { probe ->
                    try { probe(uri) } catch (_: Exception) { null }
                }
            }

            // WavpackExtractor is single-pass, not cascade-arm. Folder-CUE integrates as a third
            // overlay in `textOverlays` plus a cueSheetRaw fallback (APEv2 wins both text and
            // cueSheetRaw; folder-CUE fills gaps).
            val folderCueLookup: FolderCueLookup? = safLocator?.let {
                ctx.findFolderCueByUri?.invoke(it.treeUri, it.parentDocId, displayName)
            }

            buildMetadata(streamInfo, ape, mmr, stem, mimeType, folderCueLookup)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "annalist-wv-oom-fallback: $displayName", e)
            uriFallback(displayName, mimeType)
        } catch (e: WavpackParseException) {
            if (e is WavpackParseException.MagicMismatch) {
                Log.w(TAG, "annalist-wv-magic-mismatch (dropping niche claim, FFmpeg fallback): $displayName: ${e.message}")
                null
            } else {
                Log.w(TAG, "annalist-wv-parse-failed (niche-fallback): $displayName: ${e.message}")
                uriFallback(displayName, mimeType)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "annalist-wv-failed-fallback: $displayName", e)
            uriFallback(displayName, mimeType)
        }
    }

    /**
     * Extract WavPack-DSD metadata from a [java.io.File] (SOURCE_FILESYSTEM path).
     *
     * Routes to [extract(Uri)] via [android.net.Uri.fromFile]. Returns null for
     * PCM-WavPack or null-context; uriFallback on other failures.
     */
    suspend fun extract(file: java.io.File, mimeType: String, ctx: ExtractorContext): TrackMetadata? {
        val uri = try { android.net.Uri.fromFile(file) } catch (_: Throwable) { return null }
            ?: return null
        return extract(uri, file.name, mimeType, ctx)
    }

    /**
     * Build the [TrackMetadata] from probe + APEv2 + MMR sources.
     *
     * **Witness output discipline:**
     * APEv2 supplies the TextWitness for the three text fields (title/artist/album) plus
     * year/trackNumber/discNumber/albumArtist. MMR-derived year only fills
     * [TrackMetadata.year] when APEv2's year is absent; the three text fields are
     * APEv2-only on this path (no MMR text overlay).
     *
     * **Nullable contract:** the three text fields emit `null` when the source has nothing
     * to say. No sentinel synthesis here; downstream blank-guard at
     * `MediaAnnalist.buildEntity` (FS-walker path) supplies stem + `<unknown>`, or
     * `arbitrateMsSeed` preserves MS truth via the `?:` cascade on the MS-seed path.
     *
     * Audio-fidelity fields are WavpackHeaderProbe-authoritative.
     * [TrackMetadata.compressionType] is pinned to `"WVDSD"` for DSD-WavPack regardless
     * of overlay state.
     *
     * Pure function (no I/O) — unit-testable without Context. APIC offsets emitted by
     * [ApeV2FrameDecoder.decode] are absolute-file-position, so they thread through
     * unchanged onto [TrackMetadata.apicOffset].
     */
    internal fun buildMetadata(
        streamInfo: com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo,
        ape: ApeV2Tags?,
        mmr: com.voxmachinaaudio.player.data.MmrResult?,
        stem: String,
        mimeType: String,
        folderCueLookup: FolderCueLookup? = null,
    ): TrackMetadata {
        // C-I2 precedence: APEv2 → MMR → folder-CUE. APEv2 wins both text and cueSheetRaw
        // (embedded > adjacent per I17); folder-CUE fills only the fields APEv2 didn't
        // (within-cascade `firstNotNullOfOrNull` via the merger). cueSheetRaw cascade
        // mirrors: APEv2 first, folder-CUE second.
        val pictureWitness: PictureWitness? = ape?.picture?.let {
            PictureWitness(absoluteOffset = it.offsetWithinChunk, size = it.size)
        }
        val folderCueOverlay: TextWitness? = folderCueLookup?.enrichment?.let { e ->
            TextWitness(
                title = e.trackTitle?.takeUnless { it.isBlank() },
                artist = e.trackArtist?.takeUnless { it.isBlank() },
                album = e.albumTitle?.takeUnless { it.isBlank() },
                year = e.year,
                trackNumber = e.trackNumber,
                discNumber = null,        // I8: multi-disc CUE-flatten left to Concordat
                genre = e.genre?.takeUnless { it.isBlank() },
                albumArtist = e.albumArtist?.takeUnless { it.isBlank() },
                // CUE syntax has no composer, compilation, bpm or initialKey.
                composer = null,
                compilation = null,
                bpm = null,
                initialKey = null,
                // CUE syntax has no pressing-discriminator fields.
                albumMbid = null,
                albumMedia = null,
                albumVersion = null,
                albumCatalogNumber = null,
                // CUE syntax has no barcode or record-label field.
                albumBarcode = null,
                recordLabel = null,
                // CUE sheets DO have a per-track ISRC command, but CueSheetParser
                // parses-and-discards it (CueSheetParser.kt:251, "silently ignored"),
                // so isrc = null here is a known gap, not a structural absence.
                isrc = null,
                // CUE syntax has no command for the remaining credit/date fields.
                releaseDate = null,
                style = null,
                country = null,
                producer = null,
                engineer = null,
                mixer = null,
            )
        }
        val merged = WitnessOverlayMerger.merge(
            WitnessOverlayMerger.Inputs(
                stem = stem,
                mimeType = mimeType,
                fidelity = FidelityWitness(
                    sampleRate = streamInfo.sampleRateHz.toInt(),
                    bitDepth = null,
                    durationMs = streamInfo.durationMs,
                ),
                textOverlays = listOfNotNull(
                    ape?.toTextWitness(),
                    mmr?.toTextWitness(),
                    folderCueOverlay,
                ),
                pictureWitness = pictureWitness,
                compressionType = "WVDSD",                // I5: WavPack-DSD discriminator
                // I17: APEv2's embedded cueSheetRaw beats adjacent folder-CUE.
                cueSheetRaw = ape?.cueSheetRaw ?: folderCueLookup?.rawSidecar,
                // APEv2 `Lyrics`, verbatim passthrough.
                lyricCandidates = ape?.lyricCandidates.orEmpty(),
            )
        )
        // APEv2 `Cover Art (Back)` is the sole back-cover witness on this cascade
        // (typed key). Post-merge .copy() only — NEVER touches WitnessOverlayMerger.
        return merged.copy(
            apicBackPresent = ape?.pictureBack != null,
            apicOffsetBack = ape?.pictureBack?.offsetWithinChunk,
            apicSizeBack = ape?.pictureBack?.size,
        )
    }

    /**
     * Adapter — earlier WavPack used `ape?.title ?:` directly (NO blank-collapse).
     * Preserve byte identity: text fields are passed through verbatim; only year is
     * naturally nullable. trackNumber/discNumber/genre/albumArtist surfaced from APEv2.
     */
    private fun ApeV2Tags.toTextWitness(): TextWitness = TextWitness(
        title = title,
        artist = artist,
        album = album,
        year = year,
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
    )

    /** Adapter — earlier WavPack MMR overlay collapsed blanks (title/artist/album/year).
     * MMR fallback tier carries none of the wider tag axes. */
    private fun com.voxmachinaaudio.player.data.MmrResult.toTextWitness(): TextWitness = TextWitness(
        title = title?.takeUnless { it.isBlank() },
        artist = artist?.takeUnless { it.isBlank() },
        album = album?.takeUnless { it.isBlank() },
        year = year,
        trackNumber = null,
        discNumber = null,
        genre = null,
        // MMR fallback tier does not supply albumArtist.
        albumArtist = null,
        composer = null,
        compilation = null,
        bpm = null,
        initialKey = null,
        // MMR fallback tier carries no pressing-discriminator axes.
        albumMbid = null,
        albumMedia = null,
        albumVersion = null,
        albumCatalogNumber = null,
        // MMR fallback tier carries no barcode or record-label axes.
        albumBarcode = null,
        recordLabel = null,
        // MMR fallback tier carries no ISRC field either.
        isrc = null,
        // MMR fallback tier carries no credit/date axes.
        releaseDate = null,
        style = null,
        country = null,
        producer = null,
        engineer = null,
        mixer = null,
    )

    /**
     * Open [uri] and walk the APEv2 footer via [ApeV2FrameDecoder.decodeWalker].
     *
     * Returns null on absent footer, malformed footer, missing context, or I/O error —
     * APEv2 is enrichment-only, so absence never fails the extraction.
     *
     * Walker reads only the bytes it needs: ~672 B footer probe + ~4 KB items window +
     * 256 B per cover-art MIME-sniff. Cover-art payload bytes never enter process
     * memory — recorded as `(absoluteOffset, size)` on [ApeV2Picture] for lazy load
     * at NowPlaying. Handles arbitrary item ordering and large embedded values
     * (text up to 1 MiB; cover-art up to whatever `MAX_TAG_SIZE = 16 MiB` admits).
     *
     * The returned [ApeV2Tags.picture.offsetWithinChunk] is an absolute file offset.
     *
     * ## Boundary propagation
     *
     * The [pfd] parameter is propagated from [extract] → from `extractMetadata(uri,...,pfd)` →
     * from `buildEntity`'s precheck. Only `buildEntity` may originate a non-null `pfd`
     * (see KDoc on
     * `MediaAnnalist.extractMetadata(uri, ..., pfd)`). This helper is `private` and is
     * called only from [extract], whose own contract terminates the chain at
     * `buildEntity`; the boundary is structurally preserved. If this helper is ever
     * promoted to non-private visibility or copied to another extractor's body, the
     * boundary statement must follow.
     */
    private fun readApeV2(uri: Uri, ctx: ExtractorContext, pfd: ParcelFileDescriptor?): ApeV2Tags? {
        return try {
            ctx.withPfdInput(uri, pfd) { _, channel, fileSize ->
                if (fileSize <= 0L) return@withPfdInput null
                ApeV2FrameDecoder.decodeWalker(channel, fileSize)
            }
        } catch (_: Throwable) {
            null
        }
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
