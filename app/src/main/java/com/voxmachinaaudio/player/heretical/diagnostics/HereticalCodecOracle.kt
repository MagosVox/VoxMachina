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

package com.voxmachinaaudio.player.heretical.diagnostics

// MIRRORED-AT: audio/diagnostics/LosslessContainerOracle.kt (classifyCodec, classify) and
//   common/CodecClassification.kt (classifyMime's MIME table).
// Foundation copy — charter.H1 forbids importing audio.* (machine-enforced via
// HereticalSegregationTest). common.* is the allowlisted shared surface and is NOT forbidden,
// but this mirror declines it anyway as a stricter-than-required independence choice. Copied
// verbatim (normalize, classifyMime, classifyCodec, classify only — see the exclusion list in the mirror register).
// EXCLUDED (seal violation): envelopeFromContainerFormat, containerFormatFromExtension,
//   canRejectByMimeAlone — these pull audio.diagnostics.SourceEnvelope / scanner deps.
// Return type is HereticalCodecClass (heretical-internal mirror of CodecClass).
// Drift from the canonical tables is the cardinal sin. When LosslessContainerOracle.kt or
// common/CodecClassification.kt changes its tables, update here in lock-step.

/**
 * Single-source-of-truth MIME/codec/isDsd → [HereticalCodecClass] oracle.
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
 * - [classifyMime] — MIME-only entry (the verdict for a source with no witnessed codec).
 * - [classifyCodec] — codec-only entry; exposed for [HereticalSourceTruth] factory delegate.
 * - canRejectByMimeAlone — EXCLUDED from this copy (pulls scanner deps → seal violation).
 *
 * **Classification rules:**
 * - `audio/mp4` / `audio/mp4a-latm` → LOSSY (option C: MIME-only is modal AAC; ALAC-in-m4a
 *   recovers via codec-priority when codec=`alac`).
 * - `audio/x-ms-wma` → LOSSY (refuse to lie about modal WMA Pro/9/10; WMA Lossless
 *   recovers via codec-priority when codec=`wmalossless`).
 * - Codec table folded into oracle alongside MIME table (consolidation).
 *
 * **Normalization discipline (ASCII-only):**
 * [normalize] uses a custom trim predicate stripping only ASCII space/tab/newline/CR.
 * Kotlin's `String.trim()` strips Unicode whitespace including U+200B (ZWSP) via
 * `Char.isWhitespace()`. The covenant requires that pathological inputs like
 * `"​audio/flac"` fail exact-match (return UNKNOWN), not normalize to `"audio/flac"`
 * and admit. The custom trim preserves ZWSP — strings with ZWSP fail table lookup.
 *
 * **Combination rule precedence (isDsd > codec-definitive > UNCOMPRESSED-refusal > MIME):**
 * 1. `isDsd == true` → LOSSLESS (DSD provenance asserted by [SongEntity] at row construction).
 * 2. `classifyCodec(codecName)` → returns result if not UNKNOWN (codec wins when definitive).
 * 3. `classifyMime(mime)` → MIME-only fallback.
 * 4. If `codecName.normalize() != null` AND MIME == UNCOMPRESSED → UNKNOWN (
 *    a probed-but-unrecognized codec in an UNCOMPRESSED container refuses rather than trusting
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
 *    refusal. A corrupt FLAC with garbled codec metadata is admitted via MIME fallback
 *    (trusting the LOSSLESS assertion; the alternative would refuse legitimately-FLAC files).
 *
 * Governing laws: `charter.B1` (admission explicit), `charter.B2` (reasons named),
 * `charter.B3` (policy carries truth).
 */
object HereticalCodecOracle {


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
     * The DSD codec names [classifyCodec] admits as LOSSLESS - a literal twin of the production
     * `DsdCodecNames.ALL_DSD_CODECS`. This object may not import
     * `audio.*` (the heretical wall), so the set is restated here;
     * `HereticalSourceTruthParityTest` pins it equal to the production set (hence `internal`,
     * not `private`: the test compares the sets directly).
     */
    internal val HERETICAL_DSD_CODECS: Set<String> =
        setOf("dsd_lsbf", "dsd_msbf", "dsd_lsbf_planar", "dsd_msbf_planar", "dst")


    /**
     * Classify a MIME type (MIME-only verdict; no codec).
     *
     * Used as the fallback in [classify] when codec is null or UNKNOWN; a caller with no
     * codec gets the same verdict from either entry.
     *
     * @param mime Container MIME type from MediaStore / Annalist / sidecar.
     * @param isDsd DSD provenance flag. If true, returns LOSSLESS immediately (shortcut
     *   matching step 1 of the combination rule; kept here for callers that only have MIME).
     */
    fun classifyMime(mime: String?, isDsd: Boolean): HereticalCodecClass {
        if (isDsd) return HereticalCodecClass.LOSSLESS
        return when (mime.normalize()) {
            "audio/flac" -> HereticalCodecClass.LOSSLESS          // FLAC, native bridge
            "audio/x-flac" -> HereticalCodecClass.LOSSLESS        // FLAC variant (some OEMs)
            "audio/alac" -> HereticalCodecClass.LOSSLESS          // ALAC explicitly disambiguated from AAC
            "audio/x-alac" -> HereticalCodecClass.LOSSLESS        // ALAC variant MIME — closes Path-2 gap
            "audio/x-wavpack" -> HereticalCodecClass.LOSSLESS     // WavPack
            "audio/wavpack" -> HereticalCodecClass.LOSSLESS       // WavPack bare-MIME variant (LSM SELECTION admits it)
            "audio/x-ape" -> HereticalCodecClass.LOSSLESS         // Monkey's Audio
            "audio/ape" -> HereticalCodecClass.LOSSLESS           // APE bare-MIME variant (LSM SELECTION admits it)
            // The raw-stream MIMEs FilesystemScanPolicy stores.
            "audio/true-hd" -> HereticalCodecClass.LOSSLESS       // TrueHD
            "audio/x-mlp" -> HereticalCodecClass.LOSSLESS         // MLP
            // The MIMEs FilesystemScanPolicy stores, and their bare forms.
            "audio/x-tta" -> HereticalCodecClass.LOSSLESS         // TTA
            "audio/tta" -> HereticalCodecClass.LOSSLESS
            "audio/x-tak" -> HereticalCodecClass.LOSSLESS         // TAK
            "audio/tak" -> HereticalCodecClass.LOSSLESS           // TAK bare-MIME variant (the network library maps `.tak` to it)
            "audio/dsd" -> HereticalCodecClass.LOSSLESS           // DSD container MIME (in SongEntity.DSD_MIME_TYPES)
            "audio/x-dsd" -> HereticalCodecClass.LOSSLESS         // DSD variant MIME — admitted here for single DSD MIME ingress→playback (Charter B3)
            "audio/dsf" -> HereticalCodecClass.LOSSLESS
            "audio/x-dsf" -> HereticalCodecClass.LOSSLESS
            "audio/dff" -> HereticalCodecClass.LOSSLESS
            "audio/x-dff" -> HereticalCodecClass.LOSSLESS
            "application/dsf" -> HereticalCodecClass.LOSSLESS     // DSF as application/*
            "application/dff" -> HereticalCodecClass.LOSSLESS     // DFF as application/*
            // ── UNCOMPRESSED MIMEs ────────────────────────────────────────────
            // WAV/AIFF: codec-priority catches μ-law, ADPCM, MACE, etc. at the BP gate
            "audio/wav" -> HereticalCodecClass.UNCOMPRESSED
            "audio/x-wav" -> HereticalCodecClass.UNCOMPRESSED
            "audio/wave" -> HereticalCodecClass.UNCOMPRESSED
            "audio/vnd.wave" -> HereticalCodecClass.UNCOMPRESSED  // IANA-registered WAV MIME
            "audio/x-pn-wav" -> HereticalCodecClass.UNCOMPRESSED  // RealNetworks-era variant
            // Note: `audio/raw` is intentionally NOT in the MIME table. It is an extractor-internal label never written by MediaStore,
            // FilesystemScanPolicy, or MediaAnnalist as a Song.mimeType. Omitting it produces no
            // observable behavior change in production. If a future write-site emerges, add the row
            // and a Group A test case in the same change.
            "audio/aiff" -> HereticalCodecClass.UNCOMPRESSED
            "audio/x-aiff" -> HereticalCodecClass.UNCOMPRESSED
            "audio/aif" -> HereticalCodecClass.UNCOMPRESSED       // AIFF three-character bare-MIME
            "audio/aifc" -> HereticalCodecClass.UNCOMPRESSED      // AIFF-C; codec-priority catches compressed variants
            "audio/x-aifc" -> HereticalCodecClass.UNCOMPRESSED
            "audio/mpeg" -> HereticalCodecClass.LOSSY             // MP3
            "audio/mp3" -> HereticalCodecClass.LOSSY
            "audio/aac" -> HereticalCodecClass.LOSSY              // AAC raw stream
            // MP4 audio MIME-only is LOSSY (modal AAC).
            // ALAC-in-m4a recovers via codec-priority when codec=`alac`.
            "audio/mp4a-latm" -> HereticalCodecClass.LOSSY
            "audio/mp4" -> HereticalCodecClass.LOSSY
            "audio/m4a" -> HereticalCodecClass.LOSSY
            "audio/x-m4a" -> HereticalCodecClass.LOSSY
            "audio/vorbis" -> HereticalCodecClass.LOSSY           // Vorbis
            // OGG container MIME-only is LOSSY (modal Vorbis). FLAC-in-Ogg recovers via codec.
            "audio/ogg" -> HereticalCodecClass.LOSSY
            "audio/opus" -> HereticalCodecClass.LOSSY             // Opus
            // Refuse to lie about modal WMA Pro/9/10.
            // WMA Lossless recovers via codec-priority when codec=`wmalossless`.
            "audio/x-ms-wma" -> HereticalCodecClass.LOSSY
            // The raw-stream MIMEs FilesystemScanPolicy stores.
            "audio/ac3" -> HereticalCodecClass.LOSSY              // AC-3
            "audio/eac3" -> HereticalCodecClass.LOSSY             // E-AC-3
            "audio/vnd.dts" -> HereticalCodecClass.LOSSY          // DTS
            // The MIME FilesystemScanPolicy stores for `.mpc`, and its bare form.
            "audio/x-musepack" -> HereticalCodecClass.LOSSY       // Musepack
            "audio/musepack" -> HereticalCodecClass.LOSSY         // Musepack bare-MIME variant (the network library maps `.mpc` to it)
            // ── UNKNOWN MIMEs ─────────────────────────────────────────────────
            // Matroska and WebM are codec-agnostic; codec-priority resolves when codec present.
            "audio/x-matroska" -> HereticalCodecClass.UNKNOWN
            "audio/webm" -> HereticalCodecClass.UNKNOWN
            // Anything else (including null after normalization) → UNKNOWN.
            else -> HereticalCodecClass.UNKNOWN
        }
    }


    /**
     * Classify an FFmpeg codec name into [HereticalCodecClass].
     *
     * The FFmpeg codec name is the demuxer's verdict on what codec the container actually
     * carries — more truthful than the MIME label, which is set by the labelling source
     * without inspecting the bytes.
     *
     * Exposed as a thin delegate for [HereticalSourceTruth] factory (gating semantics).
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
     * - `dsd_u8` is **NOT** admitted — it is not a real FFmpeg codec name; admitting a fictional codec would violate
     *   Charter B3 (policy carries truth).
     *
     * **`dst` admission.** DST is
     * mathematically lossless compression of DSD samples; the native DST decoder
     * (clean-room, from ISO 14496-3 Subpart 10)
     * now consumes DST DFFs end-to-end, so the LOSSLESS classification is structurally
     * truthful. This admission also pins that, with `dst → LOSSLESS`, the
     * BIT_PERFECT pre-ranking gate in `RegimeClassifier.classify` (the lossless allowlist) admits DST and
     * `LOSSY_NOT_BIT_PERFECT` is unreachable for DST — which avoids the
     * Charter B2 violation where DST was rejected as "lossy" (a property it does
     * not have).
     *
     * **Decoded DSD.** The network decode-truth ladder now
     * refuses a decoded `dsd_*`/`dst` codec (the resolver's Step 6-bis-D) BEFORE this oracle
     * is consulted. On the local lane this oracle still classifies an FFmpeg-decoded DSD
     * codec LOSSLESS: that admission is the entrance-failure seatbelt (Charter B2), not
     * a licence for FFmpeg to play DSD as PCM. The local decoded-codec refusal fires earlier, at the decoder's open: on the
     * ordinary lane at `AndroidPlaybackSourceResolver.probeFormat` (the build arm is defence),
     * on the heretical lane at `HereticalDecodeResolver.openWith`, that lane's only such
     * refusal. Classification states what the bytes are; admission is decided before it.
     */
    fun classifyCodec(codecName: String?): HereticalCodecClass = when (codecName.normalize()) {
        "flac" -> HereticalCodecClass.LOSSLESS           // FLAC stream
        "alac" -> HereticalCodecClass.LOSSLESS           // ALAC; recovers ALAC-in-m4a from MIME ambiguity
        "wavpack" -> HereticalCodecClass.LOSSLESS        // WavPack (hybrid-mode residual accepted — in-stream flag)
        "ape" -> HereticalCodecClass.LOSSLESS            // Monkey's Audio
        "tta" -> HereticalCodecClass.LOSSLESS            // True Audio
        "tak" -> HereticalCodecClass.LOSSLESS            // TAK lossless
        "mlp" -> HereticalCodecClass.LOSSLESS            // Meridian Lossless Packing
        "truehd" -> HereticalCodecClass.LOSSLESS         // Dolby TrueHD (lossless)
        "dts_hd_ma" -> HereticalCodecClass.LOSSLESS      // DTS-HD Master Audio (ffmpegTableCodecName; classified Lossless, as TrueHD)
        "als" -> HereticalCodecClass.LOSSLESS            // MPEG-4 Audio Lossless
        "wmalossless" -> HereticalCodecClass.LOSSLESS    // WMA Lossless; recovers from audio/x-ms-wma MIME
        "ralf" -> HereticalCodecClass.LOSSLESS           // RealAudio Lossless
        "atrac3al" -> HereticalCodecClass.LOSSLESS       // ATRAC Advanced Lossless
        "atrac3pal" -> HereticalCodecClass.LOSSLESS      // ATRAC Advanced Lossless (PAL variant)
        // ── DSD codecs (defense-in-depth seatbelt) + DST ──
        // Real FFmpeg codec names per libavcodec/codec_desc.c: dsd_lsbf, dsd_msbf,
        // dsd_lsbf_planar, dsd_msbf_planar, plus `dst` (DST-compressed DSDIFF). One arm over a
        // LITERAL twin of the production name set:
        // this oracle may not import `audio.*` (HereticalSegregationTest Rule 2), so
        // HereticalSourceTruthParityTest pins the twin equal to the production set. The five
        // admissions are kept, collapsed, never deleted. Primary route remains the
        // in-house DSD parser (isDsd=true shortcut in classify); these admissions cover
        // the null-MIME + DSD-codec entrance-failure regression class only.
        // dsd_u8 NOT admitted — see KDoc above (fictional codec name).
        // DST: native DST decoder (clean-room) consumes DST DFFs end-to-end. The admission is
        // structurally truthful — DST is mathematically lossless DSD compression.
        // regression contract: future Oracle changes that re-refuse `dst` MUST NOT silently
        // regress to the `LOSSY_NOT_BIT_PERFECT` path; the codec class drives the BP gate in
        // RegimeClassifier.classify (the BIT_PERFECT pre-ranking lossless allowlist).
        in HERETICAL_DSD_CODECS -> HereticalCodecClass.LOSSLESS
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
        "wvdsd" -> HereticalCodecClass.LOSSLESS          // WavPack-bearing DSD
        "pcm_s16le" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_s24le" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_s32le" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_f32le" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_s16be" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_s24be" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_s32be" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_f32be" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_s64le" -> HereticalCodecClass.UNCOMPRESSED  // 64-bit PCM (rare but lossless-uncompressed)
        "pcm_s64be" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_f64le" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_f64be" -> HereticalCodecClass.UNCOMPRESSED
        "pcm_u8" -> HereticalCodecClass.UNCOMPRESSED     // 8-bit PCM (rare, lossless-uncompressed)
        "pcm_s8" -> HereticalCodecClass.UNCOMPRESSED
        "mp3" -> HereticalCodecClass.LOSSY
        "mp3float" -> HereticalCodecClass.LOSSY
        "mp3adu" -> HereticalCodecClass.LOSSY
        "mp3adufloat" -> HereticalCodecClass.LOSSY
        "mp2" -> HereticalCodecClass.LOSSY
        "mp2float" -> HereticalCodecClass.LOSSY
        "aac" -> HereticalCodecClass.LOSSY
        "aac_fixed" -> HereticalCodecClass.LOSSY
        "aac_latm" -> HereticalCodecClass.LOSSY
        "vorbis" -> HereticalCodecClass.LOSSY
        "opus" -> HereticalCodecClass.LOSSY
        "wmav1" -> HereticalCodecClass.LOSSY             // WMA lossy variants; distinguishes from wmalossless
        "wmav2" -> HereticalCodecClass.LOSSY
        "wmapro" -> HereticalCodecClass.LOSSY
        "wmavoice" -> HereticalCodecClass.LOSSY
        "pcm_mulaw" -> HereticalCodecClass.LOSSY         // μ-law (G.711); closes WAV/AIFF-C false-LOSSLESS class
        "pcm_alaw" -> HereticalCodecClass.LOSSY          // A-law (G.711)
        "adpcm_ima_wav" -> HereticalCodecClass.LOSSY     // ADPCM variants in WAV/AIFF-C/etc.
        "adpcm_ms" -> HereticalCodecClass.LOSSY
        "adpcm_ima_qt" -> HereticalCodecClass.LOSSY
        "adpcm_g726" -> HereticalCodecClass.LOSSY
        "adpcm_yamaha" -> HereticalCodecClass.LOSSY
        "g722" -> HereticalCodecClass.LOSSY              // ITU telephony codecs
        "g729" -> HereticalCodecClass.LOSSY
        "gsm" -> HereticalCodecClass.LOSSY              // GSM telephony
        "gsm_ms" -> HereticalCodecClass.LOSSY
        "amr_nb" -> HereticalCodecClass.LOSSY           // AMR
        "amr_wb" -> HereticalCodecClass.LOSSY
        "ac3" -> HereticalCodecClass.LOSSY              // Surround codecs (lossy)
        "eac3" -> HereticalCodecClass.LOSSY
        "dts" -> HereticalCodecClass.LOSSY              // DTS Core lossy; every DTS but Master Audio (that one is `dts_hd_ma`, above)
        // Sony ATRAC family (lossy); closes Sony-minidisc-rip-in-WAV false-LOSSLESS class
        "atrac1" -> HereticalCodecClass.LOSSY
        "atrac3" -> HereticalCodecClass.LOSSY
        "atrac3p" -> HereticalCodecClass.LOSSY
        "atrac9" -> HereticalCodecClass.LOSSY
        "mace3" -> HereticalCodecClass.LOSSY            // Apple MACE in legacy AIFF
        "mace6" -> HereticalCodecClass.LOSSY
        "qdm2" -> HereticalCodecClass.LOSSY             // Apple QDesign in old .mov/.aifc
        "qdmc" -> HereticalCodecClass.LOSSY
        "xma1" -> HereticalCodecClass.LOSSY             // Xbox Media Audio (sometimes in .wav game rips)
        "xma2" -> HereticalCodecClass.LOSSY
        "cook" -> HereticalCodecClass.LOSSY             // RealAudio family
        "sipr" -> HereticalCodecClass.LOSSY
        "real_144" -> HereticalCodecClass.LOSSY
        "real_288" -> HereticalCodecClass.LOSSY
        "musepack7" -> HereticalCodecClass.LOSSY        // Musepack .mpc
        "musepack8" -> HereticalCodecClass.LOSSY
        "speex" -> HereticalCodecClass.LOSSY            // Speex
        "nellymoser" -> HereticalCodecClass.LOSSY       // Flash audio codec
        // Anything else (including null after normalization) → UNKNOWN.
        else -> HereticalCodecClass.UNKNOWN
    }


    /**
     * Primary entry point: (mime, codecName, isDsd) → [HereticalCodecClass] with codec-priority.
     *
     * Combination rule (five-step pseudocode):
     * 1. If `isDsd == true` → LOSSLESS.
     * 2. `c = classifyCodec(codecName)`. If `c != UNKNOWN` → return c (codec wins).
     * 3. `m = classifyMime(mime, isDsd=false)`.
     * 4. If `codecName.normalize() != null` AND `m == UNCOMPRESSED` → UNKNOWN
     *    (probed-but-unrecognized codec in UNCOMPRESSED container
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
    fun classify(mime: String?, codecName: String?, isDsd: Boolean): HereticalCodecClass {
        // Step 1: DSD shortcut.
        if (isDsd) return HereticalCodecClass.LOSSLESS

        // Step 2: Codec-priority — codec wins when present and definitive.
        val c = classifyCodec(codecName)
        if (c != HereticalCodecClass.UNKNOWN) return c

        // Step 3: MIME-only fallback.
        val m = classifyMime(mime, isDsd = false)

        // Step 4: UNCOMPRESSED-MIME refusal on probed-but-unknown codec.
        // A non-null/non-blank codec name was probed but is not in the codec table,
        // AND the MIME maps to UNCOMPRESSED — refuse rather than trust the container label.
        if (codecName.normalize() != null && m == HereticalCodecClass.UNCOMPRESSED) {
            return HereticalCodecClass.UNKNOWN
        }

        // Step 5: Return MIME verdict.
        return m
    }
}
