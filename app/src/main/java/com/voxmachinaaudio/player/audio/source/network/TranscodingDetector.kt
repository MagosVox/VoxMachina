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

package com.voxmachinaaudio.player.audio.source.network

import com.voxmachinaaudio.player.audio.dsd.DsdCodecNames
import com.voxmachinaaudio.player.audio.dsd.DsdMimeTypes

/**
 * Pure function for comparing an advertised MIME type against an observed one.
 *
 * The comparator is where both sides are available:
 * - **Advertised**: `DIDLResource.protocolInfo` parsed MIME from the DLNA Content Directory.
 * - **Observed**: `NetworkInputStream.observedContentType` captured at HTTP GET time.
 *
 * **Normalization contract:**
 * Both sides are normalized identically before comparison:
 * 1. Strip at first `;` (parameter removal, e.g. `"audio/flac; charset=utf-8"` → `"audio/flac"`).
 * 2. Lowercase.
 * 3. Trim whitespace.
 * 4. Canonicalize legacy `x-` MIME aliases (e.g. `audio/x-flac` → `audio/flac`,
 *    `audio/x-wav` → `audio/wav`, `audio/x-aiff` → `audio/aiff`). The IANA-registered
 *    form is preferred, but real DLNA/UPnP servers (BubbleUPnP, MinimServer, MediaTomb,
 *    older minidlna) routinely emit the legacy `x-` form on the wire while advertising
 *    the registered form in DIDL-Lite — and vice versa. Treating these as inequivalent
 *    produces a false-positive `Transcoded` verdict on a byte-identical lossless stream.
 *
 * **Null vs empty-string semantics:**
 * Absent evidence is not evidence of cleanliness (Sovereign Decode Doctrine §XI.0).
 * Any null input → [TranscodingVerdict.Unverifiable].
 * Empty-string is treated as a genuine MIME value that normalizes to empty, which compares
 * as a mismatch against any non-empty MIME and produces [TranscodingVerdict.Transcoded].
 * An empty-string `Content-Type` from a server is pathological and correctly surfaces as a
 * mismatch: null ≠ empty (null = evidence absent; empty = evidence present but blank).
 *
 * **DIDL `allResourcesTranscoded` field does NOT influence this comparator.**
 * That field is a structural hint from the library model; this function operates
 * on string evidence from the HTTP exchange only.
 */
object TranscodingDetector {

    /**
     * Compare [advertised] against [observed] and produce a [TranscodingVerdict].
     *
     * @param advertised Raw MIME string from DIDL-Lite `protocolInfo`, or null if absent.
     * @param observed Raw MIME string from HTTP `Content-Type` header, or null if absent.
     * @return [TranscodingVerdict.Clean] if both present and equal after normalization;
     *   [TranscodingVerdict.Transcoded] if both present but unequal after normalization
     *   (original raw strings preserved in the variant for diagnostic display);
     *   [TranscodingVerdict.Unverifiable] if either side is null.
     */
    fun compare(advertised: String?, observed: String?): TranscodingVerdict {
        if (advertised == null || observed == null) return TranscodingVerdict.Unverifiable

        // DSD MIME family short-circuit. DSD has no DLNA profile (DLNA Guidelines
        // 2014 Vol 1 §7.4.1.3.17 — CI/FLAGS are defined for DLNA-registered profiles only).
        // Transcoding comparison presupposes DLNA classification semantics that DSD does not
        // occupy. Any stream where either side is a known DSD MIME type is always Clean —
        // comparing e.g. DIDL `audio/x-dsf` against HTTP `Content-Type: application/octet-stream`
        // (BubbleUPnP, MediaTomb) must not produce a false-positive Transcoded verdict.
        // Normalization (lowercase, parameter-strip) is applied before the set check so that
        // mixed-case or parameterized DSD MIMEs are correctly identified.
        //
        // This short-circuit interacts with com.voxmachinaaudio.player.network.subsonic's
        // isDownloadsDisabledFailure adjudicator. A DSD-advertised track against a
        // downloads-disabled Navidrome-class server never reaches this class's own
        // Transcoded/envelope-shaped path: the DSD-family membership check above
        // fires unconditionally and returns Clean even when the observed Content-Type is
        // a Subsonic protocol envelope (`application/xml` etc), so `NetworkInputStream.open`
        // returns Success, never TranscodingRefused, for that cohort. The adjudicator's own
        // third arm (Success + envelope-shaped observed Content-Type on a download.view URL)
        // exists specifically to catch the cohort this short-circuit structurally hides from
        // the TranscodingRefused-keyed arm. See that function's own KDoc.
        val normalizedAdvertised = normalize(advertised)
        val normalizedObserved = normalize(observed)

        if (normalizedAdvertised in DsdMimeTypes.ALL_DSD_MIMES ||
            normalizedObserved in DsdMimeTypes.ALL_DSD_MIMES
        ) {
            return TranscodingVerdict.Clean
        }

        return if (normalizedAdvertised == normalizedObserved) {
            TranscodingVerdict.Clean
        } else {
            TranscodingVerdict.Transcoded(
                advertised = advertised,
                observed = observed,
            )
        }
    }

    /**
     * The single normalization path for MIME comparison: parameter-strip at the
     * first `;`, lowercase, trim, alias-canonicalize. Internal-visible so
     * [DownloadFailureReason.isOctetStream] shares this exact path rather than
     * maintaining a parallel implementation (two hand-rolled
     * normalizations drift silently the moment the alias table grows).
     */
    internal fun normalizeMime(mime: String): String {
        val stripped = mime.substringBefore(';').lowercase().trim()
        return MIME_ALIAS_CANONICAL[stripped] ?: stripped
    }

    private fun normalize(mime: String): String = normalizeMime(mime)

    /**
     * True if [mime] (after the same normalization [compare] uses) names a DSD-family
     * MIME per [DsdMimeTypes.ALL_DSD_MIMES].
     *
     * [compare] short-circuits ANY
     * DSD-MIME pair straight to [TranscodingVerdict.Clean] — including the spoofed-
     * header case where a lying server echoes the advertised `audio/dsf` back as its
     * observed `Content-Type` while serving different bytes underneath. That short-
     * circuit means [decodedCodecContradictsAdvertised] is never reached from
     * [AndroidPlaybackSourceResolver.openNetworkPipeline]'s Step 6-bis gate, which
     * historically fired only on [TranscodingVerdict.Unverifiable] — a header-match
     * spoof never produces Unverifiable. This predicate is the resolver's second
     * gating condition: advertising a DSD-family MIME always earns a decode-contradiction
     * check, independent of the header verdict. Exposed `internal` (not `private`) so
     * [AndroidPlaybackSourceResolver] can consult it directly.
     */
    internal fun isDsdFamily(mime: String): Boolean = normalizeMime(mime) in DsdMimeTypes.ALL_DSD_MIMES

    /**
     * Post-decode codec-identity check. When header evidence was absent or erased (an Unverifiable verdict
     * with a known advertised MIME), the decoder's own probe becomes the final
     * witness: FFmpeg reports what the bytes actually ARE, with no reference to
     * any header.
     *
     * Returns true only on a CONFIDENT contradiction — the advertised MIME maps
     * to a known codec family in [EXPECTED_CODECS_BY_MIME] AND the decoded codec
     * name falls outside it. Unknown advertised families (e.g. `audio/matroska`,
     * a container that lawfully carries many codecs) and blank codec names return
     * false: absence of expectation is not evidence of conversion, and this check
     * must never manufacture a false refusal on a lawful stream.
     *
     * **DSD rows:** [EXPECTED_CODECS_BY_MIME] carries
     * `audio/dsf`/`audio/dff` rows. [compare] still short-circuits DSD-vs-DSD (and
     * DSD-vs-any) pairs to [TranscodingVerdict.Clean] whenever BOTH sides are
     * present — this function is not reached in that case. The rows exist for the
     * narrower path where [compare]'s own null-guard fires first (`observed` is
     * null/absent, e.g. no `Content-Type` header at all) and this function is
     * invoked directly as the fallback witness: a directory that advertised
     * `audio/dsf` but decoded to `flac` is exactly the field-confirmed Navidrome
     * landmine (server metadata alone cannot witness DSD) surfacing
     * through the decode-contradiction path rather than the header-compare path.
     *
     * @param advertised Raw MIME from DIDL-Lite `protocolInfo` (normalized here).
     * @param decodedCodecName FFmpeg codec name reported after the probe
     *   (e.g. "flac", "mp3", "pcm_s16le").
     */
    fun decodedCodecContradictsAdvertised(advertised: String, decodedCodecName: String): Boolean {
        val expected = EXPECTED_CODECS_BY_MIME[normalizeMime(advertised)] ?: return false
        val codec = decodedCodecName.trim().lowercase()
        if (codec.isEmpty()) return false
        return expected.none { exp ->
            if (exp.endsWith("*")) codec.startsWith(exp.dropLast(1)) else codec == exp
        }
    }

    /**
     * Advertised bit-depth/sample-rate contradiction check.
     * A SECOND, independent contradiction trigger
     * alongside [decodedCodecContradictsAdvertised] — it compares two
     * NUMERIC catalog claims (a catalog-directory lane's own attested
     * `bitDepth`/`samplingRate`, e.g. OpenSubsonic's `Child` extension
     * fields) against decoder truth, rather than a MIME family. Doctrine:
     * a mismatch here is evidence of server-side transformation the MIME/
     * codec witness alone would not catch (e.g. a server that resamples or
     * requantizes while preserving the container/codec family) and MUST
     * feed the same typed-refusal machinery — never a silent downgrade, and
     * never treated as an independent claim of purity: AGREEMENT here does
     * NOT grant BIT_PERFECT on its own (the byte/header witness
     * above remains the sole arbiter of that claim). Relative to the MIME/
     * codec legs above, this function WIDENS the refusal surface — it adds a
     * numeric trigger those legs lack. Within the numeric leg itself,
     * refusal is CORROBORATION-GATED (see below): a lone single-dimension contradiction
     * admits rather than refuses, and is inscribed via
     * [advertisedFormatLoneMismatch].
     *
     * **Confidence gate — only compares when BOTH sides are known.** A null
     * advertised value (legacy non-OpenSubsonic server, a DLNA `<res>` element
     * without `@bitsPerSample`/`@sampleFrequency` attributes, or a local
     * origin — the producers are
     * [com.voxmachinaaudio.player.network.library.Advertised.SourceFile.bitDepth]/
     * `samplingRate` and
     * [com.voxmachinaaudio.player.network.library.Advertised.Didl.bitDepth]/
     * `sampleRateHz`) never triggers — absence of
     * evidence is not evidence of transformation, matching
     * [decodedCodecContradictsAdvertised]'s own unknown-family skip. `0` on
     * the decoded side means "the decoder did not report this dimension"
     * ([com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource.sourceBitDepth]/
     * [com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource.sampleRateHz]'s
     * own zero-sentinel contract) and is treated identically to an absent
     * advertised side — no confident comparison, no manufactured refusal.
     *
     * **Corroboration gate (corroboration-weighted witness).** A numeric contradiction
     * refuses only when CORROBORATED: both dimensions confidently mismatch.
     * A LONE mismatch on one dimension — with the other agreeing or
     * unattested — admits, and the caller inscribes the contradiction in the
     * diagnostic log via [advertisedFormatLoneMismatch]. Rationale: catalog
     * numeric attestation (DIDL `@bitsPerSample` foremost) is the least
     * reliable evidence class in the field; a server that systematically
     * misreports ONE dimension would otherwise refuse a listener's whole
     * library with no override and no compel lever, while a real transform
     * (resample/requantize) moves both dimensions or the codec. The
     * second corroboration arm — "a second leg (MIME/codec) also disagrees" —
     * is satisfied UPSTREAM by construction: a MIME or codec contradiction
     * has already refused at its own leg (first-refusal-wins, strictly
     * sequential) before this comparator runs, so the live test here is the
     * two-dimension conjunction. This narrowing is evidence-quality
     * reasoning about attestations, never a server-identity heuristic.
     *
     * @param advertisedBitDepth Catalog-claimed source bit depth, or null.
     * @param advertisedSamplingRate Catalog-claimed source sample rate (Hz), or null.
     * @param decodedBitDepth Decoder-reported bit depth (0 = unreported).
     * @param decodedSampleRateHz Decoder-reported sample rate in Hz (0 = unreported).
     * @return true iff BOTH dimensions are confidently known on both sides
     *   and BOTH disagree (corroborated contradiction).
     */
    fun advertisedFormatContradictsDecoded(
        advertisedBitDepth: Int?,
        advertisedSamplingRate: Int?,
        decodedBitDepth: Int,
        decodedSampleRateHz: Int,
    ): Boolean {
        val witness = numericMismatchWitness(
            advertisedBitDepth,
            advertisedSamplingRate,
            decodedBitDepth,
            decodedSampleRateHz,
        )
        return witness.bitDepthMismatch && witness.sampleRateMismatch
    }

    /**
     * The LONE-mismatch companion to [advertisedFormatContradictsDecoded]:
     * when exactly
     * one numeric dimension confidently contradicts and the other agrees or
     * is unattested, the stream is ADMITTED — but the contradiction is not
     * swallowed. Callers log the returned description at their door so a
     * field report ("my server's depths are all wrong but tracks play") maps
     * to inscribed evidence, and so the admitted-with-contradiction cohort
     * stays measurable. Returns null when there is no lone mismatch — either
     * no confident mismatch at all, or a corroborated double mismatch (which
     * [advertisedFormatContradictsDecoded] refuses instead).
     */
    fun advertisedFormatLoneMismatch(
        advertisedBitDepth: Int?,
        advertisedSamplingRate: Int?,
        decodedBitDepth: Int,
        decodedSampleRateHz: Int,
    ): String? {
        val witness = numericMismatchWitness(
            advertisedBitDepth,
            advertisedSamplingRate,
            decodedBitDepth,
            decodedSampleRateHz,
        )
        return when {
            witness.bitDepthMismatch && !witness.sampleRateMismatch ->
                "catalog bit depth $advertisedBitDepth vs decoded $decodedBitDepth " +
                    "(sample rate agrees or unattested) — admitted uncorroborated"
            witness.sampleRateMismatch && !witness.bitDepthMismatch ->
                "catalog sample rate ${advertisedSamplingRate}Hz vs decoded ${decodedSampleRateHz}Hz " +
                    "(bit depth agrees or unattested) — admitted uncorroborated"
            else -> null
        }
    }

    /**
     * Single source of truth for the per-dimension confidence-and-mismatch
     * predicate shared by [advertisedFormatContradictsDecoded] and
     * [advertisedFormatLoneMismatch], so the two callers cannot drift on what
     * "confidently mismatched" means (the same single-path discipline
     * [normalizeMime] establishes in this file).
     */
    private fun numericMismatchWitness(
        advertisedBitDepth: Int?,
        advertisedSamplingRate: Int?,
        decodedBitDepth: Int,
        decodedSampleRateHz: Int,
    ): NumericMismatchWitness {
        val bitDepthMismatch = advertisedBitDepth != null && advertisedBitDepth > 0 &&
            decodedBitDepth > 0 && advertisedBitDepth != decodedBitDepth
        val sampleRateMismatch = advertisedSamplingRate != null && advertisedSamplingRate > 0 &&
            decodedSampleRateHz > 0 && advertisedSamplingRate != decodedSampleRateHz
        return NumericMismatchWitness(bitDepthMismatch, sampleRateMismatch)
    }

    /** Per-dimension confident-mismatch result, see [numericMismatchWitness]. */
    private data class NumericMismatchWitness(
        val bitDepthMismatch: Boolean,
        val sampleRateMismatch: Boolean,
    )

    /**
     * Advertised-MIME → compatible FFmpeg codec names, for
     * [decodedCodecContradictsAdvertised]. Entries with a trailing `*` are prefix
     * matches (the PCM family enumerates per layout: `pcm_s16le`, `pcm_s24be`, …).
     * Deliberately absent: `audio/matroska` (container, carries anything).
     * A MIME absent from this table simply skips the check — conservative by
     * construction.
     *
     * **`audio/dsf`/`audio/dff`:** unlike the
     * rest of this table, these rows are NOT reached via [compare]'s normal
     * Transcoded-refusal path — [compare] short-circuits any DSD-MIME pair to
     * Clean before a carve can fire. They exist for [decodedCodecContradictsAdvertised]'s
     * own fallback invocation (advertised present, observed header absent —
     * see that function's KDoc), which is the mechanism the Navidrome DSF
     * landmine (DSF served as PCM-wrapped-FLAC while claimed raw) surfaces
     * through. FFmpeg's DSD decoder family per libavcodec's `AVCodecID` naming, read from
     * [DsdCodecNames] (the one home of the name set);
     * `audio/dff` additionally lists `dst`, the codec a DST-compressed DSDIFF decodes under.
     *
     * **`audio/x-m4a`/`audio/m4a`:** deliberately absent — both keys
     * would be unreachable dead rows. [normalizeMime] runs [MIME_ALIAS_CANONICAL]
     * before this map is ever consulted, and that table already canonicalizes
     * both spellings to `audio/mp4` (see its own KDoc) — so a lookup keyed on
     * either legacy form always resolves through the `audio/mp4` row above, not
     * these. The [MIME_ALIAS_CANONICAL] rows remain load-bearing; the
     * shadowed duplicates here would be dead.
     */
    private val EXPECTED_CODECS_BY_MIME: Map<String, Set<String>> = mapOf(
        "audio/flac" to setOf("flac"),
        "audio/wav" to setOf("pcm_*", "adpcm_*"),
        "audio/aiff" to setOf("pcm_*"),
        "audio/mpeg" to setOf("mp3", "mp3float"),
        "audio/aac" to setOf("aac"),
        // Ogg is a container: Vorbis, Opus, and FLAC all lawfully ride in it.
        "audio/ogg" to setOf("vorbis", "opus", "flac"),
        "audio/vorbis" to setOf("vorbis"),
        "audio/opus" to setOf("opus"),
        "audio/wavpack" to setOf("wavpack"),
        "audio/ape" to setOf("ape"),
        "audio/wma" to setOf("wmav1", "wmav2", "wmapro", "wmalossless"),
        // MP4/M4A family: AAC (lossy) and ALAC (lossless) both lawful.
        "audio/mp4" to setOf("aac", "alac"),
        // DSD family — see KDoc above for why this table entry's reach differs from the rest.
        "audio/dsf" to DsdCodecNames.FFMPEG_DSD_CODECS,
        // DST-compressed DSDIFF decodes under codec `dst`; DST lives only in DSDIFF, so
        // `audio/dsf` does not gain it.
        "audio/dff" to (DsdCodecNames.FFMPEG_DSD_CODECS + DsdCodecNames.FFMPEG_DST_CODEC),
    )

    /**
     * Canonicalization of legacy `x-` MIME aliases to their IANA-registered forms.
     *
     * Audio codecs that have a registered MIME but whose `x-` legacy form remains
     * widespread on real DLNA/UPnP servers. Each entry maps an observed-on-wire form
     * to the canonical form; both sides of a comparison normalize through this table
     * so `audio/flac` ≡ `audio/x-flac`, etc.
     *
     * Coverage scope: lossless and lossy codecs we can actually decode (FLAC, WAV,
     * AIFF, MP3, AAC, Ogg/Opus/Vorbis, WMA, APE, WavPack, Matroska, DSD, MP4/M4A).
     * Anything outside this table compares unchanged — a server emitting
     * `audio/x-novel-codec` against an advertised `audio/novel-codec` will still
     * produce `Transcoded`, which is correct (we have no evidence the two are
     * equivalent).
     *
     * **DSD entries:** `audio/x-dsf`/`audio/x-dff`
     * are canonicalized here for [decodedCodecContradictsAdvertised]'s lookup
     * uniformity against [EXPECTED_CODECS_BY_MIME]. This does NOT change
     * [compare]'s DSD short-circuit behaviour — [DsdMimeTypes.ALL_DSD_MIMES]
     * already carries both the canonical and `x-` forms directly, so the Clean
     * short-circuit fires on either spelling independent of this table.
     */
    private val MIME_ALIAS_CANONICAL: Map<String, String> = mapOf(
        // FLAC: BubbleUPnP, MinimServer, MediaTomb routinely emit x-flac on the wire
        "audio/x-flac" to "audio/flac",
        "audio/x-wav" to "audio/wav",
        "audio/wave" to "audio/wav",
        "audio/vnd.wave" to "audio/wav",
        "audio/x-aiff" to "audio/aiff",
        // MP3: audio/mpeg is the IANA form; audio/mp3 and audio/x-mp3 are common variants
        "audio/mp3" to "audio/mpeg",
        "audio/x-mp3" to "audio/mpeg",
        "audio/x-mpeg" to "audio/mpeg",
        "audio/x-aac" to "audio/aac",
        "audio/x-ogg" to "audio/ogg",
        "audio/x-vorbis" to "audio/vorbis",
        "audio/x-vorbis+ogg" to "audio/ogg",
        "audio/x-ms-wma" to "audio/wma",
        "audio/x-ape" to "audio/ape",
        "audio/x-monkeys-audio" to "audio/ape",
        "audio/x-wavpack" to "audio/wavpack",
        "audio/x-matroska" to "audio/matroska",
        // MP4/M4A — Subsonic/Jellyfin/Plex suffix inconsistency between the registered and legacy forms.
        "audio/x-m4a" to "audio/mp4",
        "audio/m4a" to "audio/mp4",
        // DSD — canonicalized for decodedCodecContradictsAdvertised lookup uniformity; see KDoc above.
        "audio/x-dsf" to "audio/dsf",
        "audio/x-dff" to "audio/dff",
        // Musepack / TAK / Shorten — no IANA-registered form exists;
        // these canonicalize the observed x-/legacy spellings to the de-facto forms the
        // native-lane suffix table (NetworkExtensions.SOURCE_FILE_SUFFIX_TO_MIME) advertises,
        // so a server serving the SAME format under an x-spelling normalizes equal (compare()
        // → Clean) rather than tripping a false Transcoded refusal. De-facto, not attested —
        // the open-path octet-stream carve remains the safety net.
        "audio/x-musepack" to "audio/musepack",
        "audio/x-mpc" to "audio/musepack",
        "audio/x-tak" to "audio/tak",
        "audio/x-shorten" to "audio/shorten",
        // Shorten: Navidrome's own resources/mime_types.yaml serves `.shn` as `audio/x-shn` (the short
        // form), NOT `audio/x-shorten`. Without this, an advertised `audio/shorten` (from the
        // suffix table) vs observed `audio/x-shn` mismatches → false Transcoded → a legitimate
        // lossless Shorten stream from the flagship field server would be refused. Verified against
        // navidrome/navidrome master.
        "audio/x-shn" to "audio/shorten",
        // WMA / ASF: Jellyfin's
        // ASF/WMA static-stream path emits the CONTAINER MIME `video/x-ms-asf` for audio-only
        // WMA content (jellyfin-vue#2605), not an audio MIME. With the `wma` suffix advertised,
        // an advertised `audio/wma` vs observed `video/x-ms-asf` would false-refuse without this carve.
        // ASF is the container that carries WMA; on this audio-only Engine, treating the container MIME as WMA-equivalent lets a
        // correctly-advertised WMA stream read `Clean` (no transcode EVIDENCE) instead of
        // false-refusing. WITNESS-LIMIT (charter §XI Reaffirmation rider; the copy says
        // "no transcode evidence", not "not transcoded"): a `Clean` verdict on this non-DSD
        // pair is TRUSTED, not decode-arbitered — Step 6-bis (`decodedCodecContradictsAdvertised`,
        // `AndroidPlaybackSourceResolver.kt:769`) backstops only the `Unverifiable`/DSD arms.
        // So a server that transcodes yet still emits an ASF Content-Type against an `audio/wma`
        // advertisement reads `Clean`, exactly as any consistently-mislabelled transcode does on
        // any format — the limit of a witness that does not hold the original file, not
        // a gap this alias introduces. `audio/x-ms-asf` is the defensive audio-prefix sibling.
        // Citation-backed (jellyfin-vue#2605).
        // If the citation is ever empirically wrong (no real server pairs an ASF Content-Type
        // with an `audio/wma` advertisement), the rows are simply inert and refuse-as-before holds.
        "video/x-ms-asf" to "audio/wma",
        "audio/x-ms-asf" to "audio/wma",
    )
}
