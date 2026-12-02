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

package com.voxmachinaaudio.player.common

/**
 * Classification of audio codec compression type.
 *
 * Law diag.D3: enum type for classified state.
 *
 * Homed in `common` — the neutral layer both `data/` and `audio/` depend on — because
 * [com.voxmachinaaudio.player.data.AlbumFidelityClassifier] needs [classifyMime] without acquiring a
 * dependency on `audio/`. MIRRORED-AT pointer for the heretical foundation copy:
 * [com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecClass].
 */
enum class CodecClass {
    /** Lossless compression. FLAC, ALAC, WAV, AIFF. */
    LOSSLESS,
    /** Lossy compression. MP3, AAC, OGG, Opus. */
    LOSSY,
    /** Uncompressed PCM. WAV with PCM encoding. */
    UNCOMPRESSED,
    /** Cannot be determined for this source. */
    UNKNOWN,
}

/**
 * Single-source-of-truth MIME → [CodecClass] oracle (MIME-only; no codec, no combination rule).
 *
 * This is the *side-effect-free
 * classification core* only — `envelopeFromContainerFormat`
 * (returns `audio.diagnostics.SourceEnvelope`), `containerFormatFromExtension`,
 * `classifyCodec`, `classify`, and `canRejectByMimeAlone` stay in
 * [com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle], which delegates
 * to this function for its `classifyMime` entry so the MIME table itself has exactly one
 * derivation point. See that object's KDoc for full doctrinal framing, the four accepted
 * residuals, and the combination-rule precedence ladder.
 *
 * MIRRORED-AT pointer for the heretical foundation copy:
 * [com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecOracle.classifyMime]
 * (the heretical segregation test machine-enforces only `audio.*`/`engine.*` segregation —
 * `common.*` is the allowlisted shared surface, NOT forbidden. The heretical mirror declines
 * to import this file anyway as a stricter-than-required independence choice, remaining a
 * verbatim copy against
 * [HereticalCodecClass][com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecClass]
 * rather than a caller of this function).
 *
 * @param mime Container MIME type from MediaStore / MediaAnnalist / sidecar.
 * @param isDsd DSD provenance flag. If true, returns LOSSLESS immediately (shortcut
 *   matching step 1 of the combination rule; kept here for callers that only have MIME).
 */
fun classifyMime(mime: String?, isDsd: Boolean): CodecClass {
    if (isDsd) return CodecClass.LOSSLESS
    return when (normalizeMime(mime)) {
        "audio/flac" -> CodecClass.LOSSLESS          // FLAC, native bridge
        "audio/x-flac" -> CodecClass.LOSSLESS        // FLAC variant (some OEMs)
        "audio/alac" -> CodecClass.LOSSLESS          // ALAC explicitly disambiguated from AAC
        "audio/x-alac" -> CodecClass.LOSSLESS        // ALAC variant MIME — closes Path-2 gap
        "audio/x-wavpack" -> CodecClass.LOSSLESS     // WavPack
        "audio/wavpack" -> CodecClass.LOSSLESS       // WavPack bare-MIME variant (LSM SELECTION admits it)
        "audio/x-ape" -> CodecClass.LOSSLESS         // Monkey's Audio
        "audio/ape" -> CodecClass.LOSSLESS           // APE bare-MIME variant (LSM SELECTION admits it)
        // The raw-stream MIMEs FilesystemScanPolicy stores.
        "audio/true-hd" -> CodecClass.LOSSLESS       // TrueHD
        "audio/x-mlp" -> CodecClass.LOSSLESS         // MLP
        // The MIMEs FilesystemScanPolicy stores, and their bare forms.
        "audio/x-tta" -> CodecClass.LOSSLESS         // TTA
        "audio/tta" -> CodecClass.LOSSLESS           // TTA bare-MIME variant
        "audio/x-tak" -> CodecClass.LOSSLESS         // TAK
        "audio/tak" -> CodecClass.LOSSLESS           // TAK bare-MIME variant (the network library maps `.tak` to it)
        "audio/dsd" -> CodecClass.LOSSLESS           // DSD container MIME (in SongEntity.DSD_MIME_TYPES)
        "audio/x-dsd" -> CodecClass.LOSSLESS         // DSD variant MIME — admitted here for single DSD MIME doctrine ingress→playback (Charter B3)
        "audio/dsf" -> CodecClass.LOSSLESS           // DSF MIME
        "audio/x-dsf" -> CodecClass.LOSSLESS         // DSF variant MIME
        "audio/dff" -> CodecClass.LOSSLESS           // DFF MIME
        "audio/x-dff" -> CodecClass.LOSSLESS         // DFF variant MIME
        "application/dsf" -> CodecClass.LOSSLESS     // DSF as application/*
        "application/dff" -> CodecClass.LOSSLESS     // DFF as application/*
        // ── UNCOMPRESSED MIMEs ────────────────────────────────────────────
        // WAV/AIFF: codec-priority catches μ-law, ADPCM, MACE, etc. at the BP gate
        "audio/wav" -> CodecClass.UNCOMPRESSED
        "audio/x-wav" -> CodecClass.UNCOMPRESSED
        "audio/wave" -> CodecClass.UNCOMPRESSED
        "audio/vnd.wave" -> CodecClass.UNCOMPRESSED  // IANA-registered WAV MIME
        "audio/x-pn-wav" -> CodecClass.UNCOMPRESSED  // RealNetworks-era variant
        // Note: `audio/raw` is intentionally NOT in the MIME table: it is an extractor-internal label never written by MediaStore,
        // FilesystemScanPolicy, or MediaAnnalist as a Song.mimeType. If a future write-site emerges, add the row
        // and a Group A test case in the same change.
        "audio/aiff" -> CodecClass.UNCOMPRESSED
        "audio/x-aiff" -> CodecClass.UNCOMPRESSED
        "audio/aif" -> CodecClass.UNCOMPRESSED       // AIFF three-character bare-MIME
        "audio/aifc" -> CodecClass.UNCOMPRESSED      // AIFF-C; codec-priority catches compressed variants
        "audio/x-aifc" -> CodecClass.UNCOMPRESSED    // AIFF-C variant
        "audio/mpeg" -> CodecClass.LOSSY             // MP3
        "audio/mp3" -> CodecClass.LOSSY              // MP3 variant MIME
        "audio/aac" -> CodecClass.LOSSY              // AAC raw stream
        // MP4 audio MIME-only is LOSSY (modal AAC).
        // ALAC-in-m4a recovers via codec-priority when codec=`alac`.
        "audio/mp4a-latm" -> CodecClass.LOSSY
        "audio/mp4" -> CodecClass.LOSSY
        "audio/m4a" -> CodecClass.LOSSY              // M4A bare MIME
        "audio/x-m4a" -> CodecClass.LOSSY            // M4A variant MIME
        "audio/vorbis" -> CodecClass.LOSSY           // Vorbis
        // OGG container MIME-only is LOSSY (modal Vorbis). FLAC-in-Ogg recovers via codec.
        "audio/ogg" -> CodecClass.LOSSY
        "audio/opus" -> CodecClass.LOSSY             // Opus
        // Refuse to lie about modal WMA Pro/9/10.
        // WMA Lossless recovers via codec-priority when codec=`wmalossless`.
        "audio/x-ms-wma" -> CodecClass.LOSSY
        // The raw-stream MIMEs FilesystemScanPolicy stores.
        "audio/ac3" -> CodecClass.LOSSY              // AC-3
        "audio/eac3" -> CodecClass.LOSSY             // E-AC-3
        "audio/vnd.dts" -> CodecClass.LOSSY          // DTS
        // The MIME FilesystemScanPolicy stores for `.mpc`, and its bare form.
        "audio/x-musepack" -> CodecClass.LOSSY       // Musepack
        "audio/musepack" -> CodecClass.LOSSY         // Musepack bare-MIME variant (the network library maps `.mpc` to it)
        // ── UNKNOWN MIMEs ─────────────────────────────────────────────────
        // Matroska and WebM are codec-agnostic; codec-priority resolves when codec present.
        "audio/x-matroska" -> CodecClass.UNKNOWN
        "audio/webm" -> CodecClass.UNKNOWN
        // Anything else (including null after normalization) → UNKNOWN.
        else -> CodecClass.UNKNOWN
    }
}

/**
 * ASCII-only lowercase + trim. Returns null if the result is blank.
 *
 * Custom trim predicate strips only ASCII space (0x20), tab (0x09), newline (0x0A),
 * and carriage-return (0x0D). Does NOT strip Unicode whitespace (U+200B ZWSP etc.)
 * — strings with ZWSP intentionally fail table lookup (conservative gate behavior).
 *
 * Private to this file. [classifyMime] reaches this via [normalizeMime], the exposed entry point,
 * so the table lookup and the fidelity-key/label
 * consumers ([com.voxmachinaaudio.player.data.FidelityValue.Lossy] construction,
 * `UiFormatters.formatLabel`) walk the identical derivation path. NOT unified:
 * `FacetQueryHelper.normalizeMimeForFacet` (the library Format filter's fallback key, read
 * through `SongEntity.formatKeyOf`) is a separate, deliberately different normalizer
 * (lowercase + DSD-family fold, no trim) — do not assume it routes through here.
 */
private fun String?.normalizeMimeForClassification(): String? =
    this?.lowercase()?.trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
        ?.takeIf { it.isNotEmpty() }

/**
 * Public MIME-canonicalization entry point — the single derivation point for MIME
 * casing/whitespace normalization, exposed alongside [classifyMime].
 * [classifyMime]'s own table lookup routes
 * through this function; callers that need to key equality-bearing state on a MIME string
 * (e.g. [com.voxmachinaaudio.player.data.FidelityValue.Lossy]) or render a MIME-derived
 * label (e.g. `UiFormatters.formatLabel`) should normalize through here first, so ingest
 * casing noise (`"Audio/MPEG"` vs `"audio/mpeg"`) never splits what is semantically one
 * value. Returns `null` for a null or blank [mime] — see [normalizeMimeForClassification]
 * for the exact lowercase/trim contract.
 *
 * This is a NEW public entry point onto the existing private normalization core, not a
 * second derivation of the rule — the MIME table itself still has exactly one canonicalizer.
 * Does **not** apply to the heretical foundation mirror
 * ([com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecOracle]), which
 * remains a verbatim, independent copy per its own MIRRORED-AT contract on [classifyMime].
 */
fun normalizeMime(mime: String?): String? = mime.normalizeMimeForClassification()

/**
 * FFmpeg's profiles for DTS-HD Master Audio and its two X forms (`AV_PROFILE_DTS_HD_MA` 60,
 * `AV_PROFILE_DTS_HD_MA_X` 61, `AV_PROFILE_DTS_HD_MA_X_IMAX` 62; vendored `libavcodec/defs.h`).
 */
private val DTS_HD_MA_PROFILES: Set<Int> = setOf(60, 61, 62)

/**
 * The codec table's name for an FFmpeg decoder name and its stream profile.
 * FFmpeg's DTS decoder `dca` is `dts_hd_ma` with profile 60, 61 or 62 and `dts` with any
 * other profile; FFmpeg's Musepack decoders `mpc7` and `mpc8` are `musepack7` and `musepack8`;
 * every other name is returned unchanged. The one home of that rule: the library
 * probe, the readout labels, the bit-perfect scanner and the heretical oracle and readout name a
 * decoded stream through it at the point where they classify or label it. A source's own
 * `codecName` is never rewritten (the DSD check and the encoding witness read the decoder's name).
 */
fun ffmpegTableCodecName(codecName: String, profile: Int): String = when (codecName) {
    "dca" -> if (profile in DTS_HD_MA_PROFILES) "dts_hd_ma" else "dts"
    "mpc7" -> "musepack7"
    "mpc8" -> "musepack8"
    else -> codecName
}

/**
 * The witnessed family: each codec the library's codec table stores
 * for it, mapped to the Format key that names it whatever its container. The ONE list of the family,
 * read by [com.voxmachinaaudio.player.data.db.formatKeyOf], by [com.voxmachinaaudio.player.data.FilesystemScanPolicy.isWitnessedFamilyCodec]
 * (the MP4 reader's and the Patient Witness's filter) and by
 * [com.voxmachinaaudio.player.data.AlbumFidelityClassifier.CODEC_NAMED_LOSSY_KEYS] (the keys of
 * its LOSSY codecs). `dts_hd_ma` is DTS-HD Master Audio, named by
 * [ffmpegTableCodecName].
 */
val WITNESSED_FAMILY_FORMAT_KEYS: Map<String, String> = mapOf(
    "truehd" to "audio/true-hd",
    "mlp" to "audio/x-mlp",
    "ac3" to "audio/ac3",
    "eac3" to "audio/eac3",
    "dts" to "audio/vnd.dts",
    "dts_hd_ma" to "audio/x-dts-hd-ma",
)
