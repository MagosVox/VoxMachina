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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.dsd.DsdCodecNames
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.classifyMime as classifyMimeCore

/**
 * Single-source-of-truth MIME/codec/isDsd → [CodecClass] oracle.
 *
 * **Doctrinal Frame:**
 * The Warden judges by two witnesses: the seal upon the container (MIME), and the demuxer's
 * reading of what lies just beneath the seal (FFmpeg codec name). The Warden does not break
 * the seal nor descend into the stream itself. When the witnesses agree, judgment is rendered.
 * When they disagree, the demuxer's word prevails — for the demuxer has read what the seal
 * can only label.
 *
 * Four entry points:
 * - [classify] — primary codec-priority entry for BIT_PERFECT-gate paths.
 * - [classifyMime] — MIME-only entry (the verdict for a source with no witnessed codec). Thin delegate
 *   to [com.voxmachinaaudio.player.common.classifyMime]:
 *   the side-effect-free MIME table lives in the neutral `common` layer so
 *   [com.voxmachinaaudio.player.data.AlbumFidelityClassifier] can consult it without
 *   acquiring an `audio/` dependency; this object retains the envelope-coupled and
 *   codec-table entries).
 * - [classifyCodec] — codec-only entry; exposed for [SourceMetadataFactory.ffmpegCodecClass]
 *   source-compatibility (Path 2C delegate).
 * - [canRejectByMimeAlone] — derived sieve predicate:
 *   returns true only for raw-codec LOSSY MIMEs where no codec could overrule. Used by
 *   [com.voxmachinaaudio.player.data.BitPerfectScanner] to short-circuit native probe
 *   on the known-definitive-LOSSY subset. Returns false for all container MIMEs, UNKNOWN
 *   MIMEs, LOSSLESS/UNCOMPRESSED/DSD MIMEs, and whenever isDsd=true.
 *
 * **Classification rules:**
 * - `audio/mp4` / `audio/mp4a-latm` → LOSSY (option C: MIME-only is modal AAC; ALAC-in-m4a
 *   recovers via codec-priority when codec=`alac`).
 * - `audio/x-ms-wma` → LOSSY (refuse to lie about modal WMA Pro/9/10; WMA Lossless
 *   recovers via codec-priority when codec=`wmalossless`).
 * - codec table folded into oracle alongside MIME table (consolidation).
 *
 * **Normalization discipline (ASCII-only):**
 * [normalize] uses a custom trim predicate stripping only ASCII space/tab/newline/CR.
 * Kotlin's `String.trim()` strips Unicode whitespace including U+200B (ZWSP) via
 * `Char.isWhitespace()`. This oracle requires that pathological inputs like
 * `"​audio/flac"` fail exact-match (return UNKNOWN), not normalize to `"audio/flac"`
 * and admit. The custom trim preserves ZWSP — strings with ZWSP fail table lookup.
 *
 * **Combination rule precedence (isDsd > codec-definitive > UNCOMPRESSED-refusal > MIME):**
 * 1. `isDsd == true` → LOSSLESS (DSD provenance asserted by [SongEntity] at row construction).
 * 2. `classifyCodec(codecName)` → returns result if not UNKNOWN (codec wins when definitive).
 * 3. `classifyMime(mime)` → MIME-only fallback.
 * 4. If `codecName.normalize() != null` AND MIME == UNCOMPRESSED → UNKNOWN (extension:
 *    probed-but-unrecognized codec in an UNCOMPRESSED container refuses rather than trusting
 *    the container label — closes the structural false-LOSSLESS hole on the WAV/AIFF side).
 * 5. Otherwise return MIME verdict.
 *
 * **Four accepted doctrinal residuals** (DTS-HD Master Audio, once the fourth, is classified by
 * its profile: `ffmpegTableCodecName` names it
 * `dts_hd_ma`, LOSSLESS):
 * 1. MQA-FLAC — in-stream watermark; not surfaced by demuxer codec name.
 * 2. Transcoded-from-MP3 FLAC — provenance in-stream (LAME header, spectral cutoff).
 * 3. WavPack hybrid mode — `WV_HYBRID_FLAG` is in-stream, not a demuxer surface artefact.
 * 4. LOSSLESS-MIME with unrecognized codec — symmetric residual to the UNCOMPRESSED-MIME
 *    refusal (I14). A corrupt FLAC with garbled codec metadata is admitted via MIME fallback
 *    (trusting the LOSSLESS assertion; the alternative would refuse legitimately-FLAC files).
 *
 * Governing laws: `charter.B1` (admission explicit), `charter.B2` (reasons named),
 * `charter.B3` (policy carries truth).
 *
 */
object LosslessContainerOracle {


    /**
     * ASCII-only lowercase + trim. Returns null if the result is blank.
     *
     * Custom trim predicate strips only ASCII space (0x20), tab (0x09), newline (0x0A),
     * and carriage-return (0x0D). Does NOT strip Unicode whitespace (U+200B ZWSP etc.)
     * — strings with ZWSP intentionally fail table lookup (conservative gate behavior).
     */
    private fun String?.normalize(): String? =
        this?.lowercase()?.trim { it == ' ' || it == '\t' || it == '\n' || it == '\r' }
            ?.takeIf { it.isNotEmpty() }


    /**
     * Classify a MIME type (MIME-only verdict; no codec).
     *
     * Used as the fallback in [classify] when codec is null or UNKNOWN; a caller with no
     * codec gets the same verdict from either entry.
     *
     * **Relocated:** thin delegate to
     * [com.voxmachinaaudio.player.common.classifyMime], the single derivation point for
     * the MIME table. Kept here as the stable entry point for this object's existing callers
     * ([SourceMetadataFactory], [classify]'s step 3 fallback) — no caller-visible signature
     * change. (The library facet reads [classify] through the codec stored on each row,
     * via `data.db.codecClassOf`.)
     *
     * @param mime Container MIME type from MediaStore / Annalist / sidecar.
     * @param isDsd DSD provenance flag. If true, returns LOSSLESS immediately (shortcut
     *   matching step 1 of the combination rule; kept here for callers that only have MIME).
     */
    fun classifyMime(mime: String?, isDsd: Boolean): CodecClass = classifyMimeCore(mime, isDsd)


    /**
     * Classify an FFmpeg codec name into [CodecClass].
     *
     * The FFmpeg codec name is the demuxer's verdict on what codec the container actually
     * carries — more truthful than the MIME label, which is set by the labelling source
     * without inspecting the bytes.
     *
     * Exposed as a thin delegate for [SourceMetadataFactory.ffmpegCodecClass] backward
     * source-compatibility (Path 2C). Live caller: [AndroidPlaybackSourceResolver] Path 2D.
     *
     * **DSD codec admission:**
     * The four real FFmpeg DSD codec names (`dsd_lsbf`, `dsd_msbf`, `dsd_lsbf_planar`,
     * `dsd_msbf_planar` per `libavcodec/codec_desc.c`) are admitted as LOSSLESS — defense-
     * in-depth, not the primary route. DSD files normally enter via the in-house
     * `DSD_DSF_PARSER`/`DSD_DFF_PARSER` paths, and the `isDsd=true` shortcut at step 1 of
     * [classify] precedes any codec lookup; that shortcut remains the primary route.
     *
     * The codec-table admission is the seatbelt that closes the regression class should
     * any future DSD-entrance check fail — specifically, it covers the `(mime=null,
     * codec="dsd_*_planar"|...)` entrance-failure scenario where MediaStore nullified the
     * MIME and the in-house DSD recognition pathway also failed to fire (a real OEM
     * pathology — HiBy/AK ROMs nullify MIME for unusual formats).
     *
     * One doctrinal exclusion, deliberate:
     * - `dsd_u8` is **NOT** admitted — it is not a real FFmpeg codec name
     *   admitting a fictional codec would violate
     *   Charter B3 (policy carries truth).
     *
     * **`dst` admission lineage.** DST is
     * mathematically lossless compression of DSD samples; the native DST decoder
     * (clean-room, from ISO 14496-3 Subpart 10)
     * now consumes DST DFFs end-to-end, so the LOSSLESS classification is structurally
     * truthful. This admission also means that with `dst → LOSSLESS`, the
     * BIT_PERFECT pre-ranking gate in `RegimeClassifier.classify` (the lossless allowlist) admits DST and
     * `LOSSY_NOT_BIT_PERFECT` is unreachable for DST — closing the earlier
     * Charter B2 violation where DST was rejected as "lossy" (a property it does
     * not have).
     *
     * **Decoded DSD codecs.** The network decode-truth ladder now
     * refuses a decoded `dsd_*`/`dst` codec (the resolver's Step 6-bis-D) BEFORE this oracle
     * is consulted. On the local lane this oracle still classifies an FFmpeg-decoded DSD
     * codec LOSSLESS: that admission is the entrance-failure seatbelt (Charter B2 I19), not
     * a licence for FFmpeg to play DSD as PCM. The local decoded-codec refusal
     * fires earlier, at the decoder's open: on the
     * ordinary lane at `AndroidPlaybackSourceResolver.probeFormat` (the build arm is defence),
     * on the heretical lane at `HereticalDecodeResolver.openWith`, that lane's only such
     * refusal. Classification states what the bytes are; admission is decided before it.
     * The bit-perfect scanner applies the same refusal earlier still: a decoder-reported DSD
     * codec its header probe did not recognise is excluded before this oracle is consulted.
     */
    fun classifyCodec(codecName: String?): CodecClass = when (codecName.normalize()) {
        "flac" -> CodecClass.LOSSLESS           // FLAC stream
        "alac" -> CodecClass.LOSSLESS           // ALAC; recovers ALAC-in-m4a from MIME ambiguity
        "wavpack" -> CodecClass.LOSSLESS        // WavPack (hybrid-mode residual accepted — in-stream flag)
        "ape" -> CodecClass.LOSSLESS            // Monkey's Audio
        "tta" -> CodecClass.LOSSLESS            // True Audio
        "tak" -> CodecClass.LOSSLESS            // TAK lossless
        "mlp" -> CodecClass.LOSSLESS            // Meridian Lossless Packing
        "truehd" -> CodecClass.LOSSLESS         // Dolby TrueHD (lossless)
        "dts_hd_ma" -> CodecClass.LOSSLESS      // DTS-HD Master Audio (ffmpegTableCodecName; classified Lossless, as TrueHD)
        "als" -> CodecClass.LOSSLESS            // MPEG-4 Audio Lossless
        "wmalossless" -> CodecClass.LOSSLESS    // WMA Lossless; recovers from audio/x-ms-wma MIME
        "ralf" -> CodecClass.LOSSLESS           // RealAudio Lossless
        "atrac3al" -> CodecClass.LOSSLESS       // ATRAC Advanced Lossless
        "atrac3pal" -> CodecClass.LOSSLESS      // ATRAC Advanced Lossless (PAL variant)
        // ── DSD codecs (defense-in-depth seatbelt) + DST ──
        // Real FFmpeg codec names per libavcodec/codec_desc.c: dsd_lsbf, dsd_msbf,
        // dsd_lsbf_planar, dsd_msbf_planar, plus `dst` (DST-compressed DSDIFF). One arm over
        // the one home of the name set ([DsdCodecNames]);
        // the five admissions are kept, collapsed, never deleted. Primary route remains the
        // in-house DSD parser (isDsd=true shortcut in classify); these admissions cover
        // the null-MIME + DSD-codec entrance-failure regression class only. (The network
        // decode-truth ladder separately refuses a decoded DSD codec outright, before any
        // fidelity claim - see [DsdCodecNames].)
        // dsd_u8 NOT admitted — see KDoc above (fictional codec name).
        // DST: native DST decoder (clean-room)
        // consumes DST DFFs end-to-end. The admission is
        // structurally truthful — DST is mathematically lossless DSD compression.
        // Regression contract: future Oracle changes that re-refuse `dst` MUST NOT silently
        // regress to the `LOSSY_NOT_BIT_PERFECT` path; the codec class drives the BP gate in
        // RegimeClassifier.classify (the BIT_PERFECT pre-ranking lossless allowlist).
        in DsdCodecNames.ALL_DSD_CODECS -> CodecClass.LOSSLESS
        // ── WavPack-DSD seatbelt ──────────────────────────
        // Defense-in-depth admission for the forge-internal `compressionType="WVDSD"`
        // discriminator surfaced as a codec string by any hypothetical future caller
        // synthesizing the codec name from DsdStreamInfo.compressionType. FFmpeg
        // NEVER emits `wvdsd` as a codec name — the primary classification path for
        // WavPack-DSD remains DsdHeaderProbe.parseDsdHeader (magic-byte dispatch via
        // WavpackHeaderProbe), not the codec-name route. This entry exists solely so
        // a synthesized "wvdsd" string lands at LOSSLESS and not at UNKNOWN. The
        // existing `wavpack -> LOSSLESS` admission upstream of this block remains
        // for PCM-WavPack files (which never carry the WVDSD discriminator).
        "wvdsd" -> CodecClass.LOSSLESS          // WavPack-bearing DSD
        "pcm_s16le" -> CodecClass.UNCOMPRESSED
        "pcm_s24le" -> CodecClass.UNCOMPRESSED
        "pcm_s32le" -> CodecClass.UNCOMPRESSED
        "pcm_f32le" -> CodecClass.UNCOMPRESSED
        "pcm_s16be" -> CodecClass.UNCOMPRESSED
        "pcm_s24be" -> CodecClass.UNCOMPRESSED
        "pcm_s32be" -> CodecClass.UNCOMPRESSED
        "pcm_f32be" -> CodecClass.UNCOMPRESSED
        "pcm_s64le" -> CodecClass.UNCOMPRESSED  // 64-bit PCM (rare but lossless-uncompressed)
        "pcm_s64be" -> CodecClass.UNCOMPRESSED
        "pcm_f64le" -> CodecClass.UNCOMPRESSED
        "pcm_f64be" -> CodecClass.UNCOMPRESSED
        "pcm_u8" -> CodecClass.UNCOMPRESSED     // 8-bit PCM (rare, lossless-uncompressed)
        "pcm_s8" -> CodecClass.UNCOMPRESSED
        "mp3" -> CodecClass.LOSSY
        "mp3float" -> CodecClass.LOSSY
        "mp3adu" -> CodecClass.LOSSY
        "mp3adufloat" -> CodecClass.LOSSY
        "mp2" -> CodecClass.LOSSY
        "mp2float" -> CodecClass.LOSSY
        "aac" -> CodecClass.LOSSY
        "aac_fixed" -> CodecClass.LOSSY
        "aac_latm" -> CodecClass.LOSSY
        "vorbis" -> CodecClass.LOSSY
        "opus" -> CodecClass.LOSSY
        "wmav1" -> CodecClass.LOSSY             // WMA lossy variants; distinguishes from wmalossless
        "wmav2" -> CodecClass.LOSSY
        "wmapro" -> CodecClass.LOSSY
        "wmavoice" -> CodecClass.LOSSY
        "pcm_mulaw" -> CodecClass.LOSSY         // μ-law (G.711); closes WAV/AIFF-C false-LOSSLESS class
        "pcm_alaw" -> CodecClass.LOSSY          // A-law (G.711)
        "adpcm_ima_wav" -> CodecClass.LOSSY     // ADPCM variants in WAV/AIFF-C/etc.
        "adpcm_ms" -> CodecClass.LOSSY
        "adpcm_ima_qt" -> CodecClass.LOSSY
        "adpcm_g726" -> CodecClass.LOSSY
        "adpcm_yamaha" -> CodecClass.LOSSY
        "g722" -> CodecClass.LOSSY              // ITU telephony codecs
        "g729" -> CodecClass.LOSSY
        "gsm" -> CodecClass.LOSSY              // GSM telephony
        "gsm_ms" -> CodecClass.LOSSY
        "amr_nb" -> CodecClass.LOSSY           // AMR
        "amr_wb" -> CodecClass.LOSSY
        "ac3" -> CodecClass.LOSSY              // Surround codecs (lossy)
        "eac3" -> CodecClass.LOSSY
        "dts" -> CodecClass.LOSSY              // DTS Core lossy; every DTS but Master Audio (that one is `dts_hd_ma`, above)
        // Sony ATRAC family (lossy); closes Sony-minidisc-rip-in-WAV false-LOSSLESS class
        "atrac1" -> CodecClass.LOSSY
        "atrac3" -> CodecClass.LOSSY
        "atrac3p" -> CodecClass.LOSSY
        "atrac9" -> CodecClass.LOSSY
        "mace3" -> CodecClass.LOSSY            // Apple MACE in legacy AIFF
        "mace6" -> CodecClass.LOSSY
        "qdm2" -> CodecClass.LOSSY             // Apple QDesign in old .mov/.aifc
        "qdmc" -> CodecClass.LOSSY
        "xma1" -> CodecClass.LOSSY             // Xbox Media Audio (sometimes in .wav game rips)
        "xma2" -> CodecClass.LOSSY
        "cook" -> CodecClass.LOSSY             // RealAudio family
        "sipr" -> CodecClass.LOSSY
        "real_144" -> CodecClass.LOSSY
        "real_288" -> CodecClass.LOSSY
        "musepack7" -> CodecClass.LOSSY        // Musepack .mpc
        "musepack8" -> CodecClass.LOSSY
        "speex" -> CodecClass.LOSSY            // Speex
        "nellymoser" -> CodecClass.LOSSY       // Flash audio codec
        // Anything else (including null after normalization) → UNKNOWN.
        else -> CodecClass.UNKNOWN
    }


    /**
     * Primary entry point: (mime, codecName, isDsd) → [CodecClass] with codec-priority.
     *
     * Combination rule (five-step pseudocode):
     * 1. If `isDsd == true` → LOSSLESS.
     * 2. `c = classifyCodec(codecName)`. If `c != UNKNOWN` → return c (codec wins).
     * 3. `m = classifyMime(mime, isDsd=false)`.
     * 4. If `codecName.normalize() != null` AND `m == UNCOMPRESSED` → UNKNOWN
     *    (doctrinal extension: probed-but-unrecognized codec in UNCOMPRESSED container
     *    refuses rather than trusting the container label — closes structural false-LOSSLESS hole).
     * 5. Return m.
     *
     * Precedence ladder: isDsd > codec (when definitive) > UNCOMPRESSED-refusal > MIME.
     *
     * What codec-priority recovers (vs. MIME-only):
     * - ALAC-in-m4a: mime=audio/mp4a-latm (LOSSY) + codec=alac (LOSSLESS) → LOSSLESS.
     * - WMA Lossless: mime=audio/x-ms-wma (LOSSY) + codec=wmalossless (LOSSLESS) → LOSSLESS.
     * - FLAC-in-Ogg: mime=audio/ogg (LOSSY) + codec=flac (LOSSLESS) → LOSSLESS.
     * - FLAC-in-Matroska: mime=audio/x-matroska (UNKNOWN) + codec=flac (LOSSLESS) → LOSSLESS.
     *
     * What step 4 closes (false-LOSSLESS class):
     * - WAV-with-μ-law: mime=audio/wav (UNCOMPRESSED) + codec=pcm_mulaw (LOSSY) → LOSSY via step 2.
     * - WAV-with-unknown-codec: mime=audio/wav (UNCOMPRESSED) + codec=unknown → UNKNOWN via step 4.
     */
    fun classify(mime: String?, codecName: String?, isDsd: Boolean): CodecClass {
        // Step 1: DSD shortcut.
        if (isDsd) return CodecClass.LOSSLESS

        // Step 2: Codec-priority — codec wins when present and definitive.
        val c = classifyCodec(codecName)
        if (c != CodecClass.UNKNOWN) return c

        // Step 3: MIME-only fallback.
        val m = classifyMime(mime, isDsd = false)

        // Step 4: UNCOMPRESSED-MIME refusal on probed-but-unknown codec.
        // A non-null/non-blank codec name was probed but is not in the codec table,
        // AND the MIME maps to UNCOMPRESSED — refuse rather than trust the container label.
        if (codecName.normalize() != null && m == CodecClass.UNCOMPRESSED) {
            return CodecClass.UNKNOWN
        }

        // Step 5: Return MIME verdict.
        return m
    }


    /**
     * Returns true iff the MIME alone is sufficient evidence to reject a track from
     * BIT_PERFECT with no possibility of codec-override at probe time.
     *
     * The true-set is the five raw-codec LOSSY MIMEs — containers where the MIME *is*
     * the codec and no production-realistic FFmpeg demuxer would emit a LOSSLESS codec
     * name for them:
     * - `audio/mpeg` / `audio/mp3` (MP3)
     * - `audio/aac` (raw AAC stream)
     * - `audio/vorbis` (raw Vorbis stream)
     * - `audio/opus` (Opus)
     *
     * Returns false for:
     * - `isDsd == true` — DSD provenance always routes to LOSSLESS via [classifyMime];
     *   the sieve must never reject a DSD-flagged track regardless of MIME label.
     * - All container MIMEs (`audio/mp4`, `audio/mp4a-latm`, `audio/ogg`, `audio/x-ms-wma`) —
     *   codec-priority at probe time recovers ALAC-in-m4a, FLAC-in-Ogg, WMA Lossless.
     * - All LOSSLESS / UNCOMPRESSED / DSD MIME entries.
     * - All UNKNOWN MIMEs (`audio/x-matroska`, `audio/webm`, null, unrecognized) — codec
     *   at probe time may admit (e.g. FLAC-in-Matroska, null-MIME WavPack on HiBy ROMs).
     *
     * This is a **derived predicate** over the existing oracle tables, not an independent
     * classifier. Its true-set is the intersection of:
     * (a) MIMEs for which [classifyMime] returns LOSSY, AND
     * (b) MIMEs for which no production-realistic codec name in [classifyCodec] would
     *     return LOSSLESS.
     * The closure-property test in `LosslessContainerOracleTest` is the machine-checkable
     * proof of this derivation. If a future change to the oracle tables would make this
     * predicate's true-set unsafe, the test fails before a regression ships.
     *
     * Doctrinal alignment: `charter.B1` / `§I.1` — the sieve short-circuits verdicts the
     * engine would render identically. Any track this predicate rejects would also be
     * rejected by `classify(mime, anyProductionCodec, isDsd) + isBitPerfectCapable(...)`.
     *
     *
     * @param mime Container MIME type from the [com.voxmachinaaudio.player.data.Song].
     * @param isDsd DSD provenance flag. If true, always returns false (DSD is always LOSSLESS).
     */
    fun canRejectByMimeAlone(mime: String?, isDsd: Boolean): Boolean {
        if (isDsd) return false
        return when (mime.normalize()) {
            "audio/mpeg",
            "audio/mp3",
            "audio/aac",
            "audio/vorbis",
            "audio/opus" -> true
            else -> false
        }
    }

    // ── Envelope Axis ───────────────────

    /**
     * Map a non-DSD persisted `Song.containerFormat` string to a [SourceEnvelope] value.
     *
     * **Pure enum-mapper, not a classifier.**
     * Inputs are the demuxer-witnessed strings already sanitized at the
     * [com.voxmachinaaudio.player.data.SourceFidelityProbe] boundary (FFmpeg
     * `iformat->name` for the FFmpeg path; lowercased `"flac"` for the native FLAC
     * path); the `"unknown"` C++ sentinel + blank artifacts are sanitized to null
     * upstream, so this entry never sees them.
     *
     * **Mixed-provenance contract:** this is the
     * **non-DSD** envelope chain only. DSD rows do not call this entry — DSD
     * envelope is parser-stamped on
     * [com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo.dsdContainer] at
     * session-time and rides
     * [SourceMetadata.envelope] (DSD-only population). The `compressionType`
     * parameter is accepted for symmetry but is informational only on this entry
     * — non-DSD rows always have `compressionType == null`.
     *
     * Returns null for unrecognized `containerFormat` values; surface elides
     * cleanly. Rows without a probe-emitted containerFormat trivially
     * land here as null.
     *
     * @param containerFormat sanitized FFmpeg `iformat->name` or lowercased
     *   `"flac"`; null on rows without a probe-emitted container / probe failures / sentinel-sanitized inputs.
     * @param compressionType DSD compression discriminator; null on non-DSD rows
     *   (the dominant case for this entry). Reserved for future symmetric
     *   normalization; not consulted today.
     */
    fun envelopeFromContainerFormat(
        containerFormat: String?,
        @Suppress("UNUSED_PARAMETER") compressionType: String?,
    ): SourceEnvelope? = when (containerFormat?.normalize()) {
        "flac" -> SourceEnvelope.FLAC
        "ogg" -> SourceEnvelope.OGG
        // FFmpeg MP4 demuxer canonical name is "mov,mp4,m4a"; also accept variants.
        "mov,mp4,m4a", "mov", "mp4", "m4a" -> SourceEnvelope.MP4
        "mp3" -> SourceEnvelope.MP3
        "aac" -> SourceEnvelope.AAC
        "wav" -> SourceEnvelope.WAV
        "aiff" -> SourceEnvelope.AIFF
        // WavPack (non-DSD) — DSD-WavPack lands here as null because DSD short-circuits
        // probe at SourceFidelityProbe.kt:81, but a non-DSD .wv (PCM-WavPack) is
        // probed via FFmpeg and `iformat->name` is "wv".
        "wv", "wavpack" -> SourceEnvelope.WAVPACK
        // Anything else → null. Surface elides at the UI render seam.
        null, "" -> null
        else -> null
    }

    /**
     * Tier 1 backfill.
     *
     * Derives an Oracle-shaped containerFormat string from a filename's extension
     * for rows that take the MediaStore-capable fast path and are never probed.
     * Output strings are deliberately drawn from the [envelopeFromContainerFormat]
     * key set so a downstream `Oracle.envelopeFromContainerFormat(_, _)` call
     * resolves the same envelope a probe would have produced for the common
     * extension/container pairings.
     *
     * **Doctrinal grounding:** extension is a forge witness for identity
     * classification. MIME is
     * intentionally not consulted — OEM-translated MIME is unreliable on the
     * dominant Android cohort.
     *
     * **Provenance discipline:** the FFmpeg/FLAC probe is authoritative when it
     * runs; Tier 2 [probeOnlyIngest] overwrites the extension-derived value when
     * a real witness arrives. This entry exists solely to give the UI render
     * seam something to surface on MediaStore-trusted rows that bypass the probe.
     *
     * Returns null for unknown extensions, blank input, or null input —
     * envelope elides cleanly at the render seam.
     */
    fun containerFormatFromExtension(fileName: String?): String? {
        if (fileName.isNullOrBlank()) return null
        val dot = fileName.lastIndexOf('.')
        if (dot < 0 || dot == fileName.length - 1) return null
        return when (fileName.substring(dot + 1).lowercase()) {
            "flac" -> "flac"
            "ogg", "oga", "opus" -> "ogg"
            "mp4", "m4a", "m4b" -> "mov,mp4,m4a"
            "mp3" -> "mp3"
            "aac" -> "aac"
            "wav" -> "wav"
            "aif", "aiff" -> "aiff"
            "wv" -> "wv"
            else -> null
        }
    }
}
