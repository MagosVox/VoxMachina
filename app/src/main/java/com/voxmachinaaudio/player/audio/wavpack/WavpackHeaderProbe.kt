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

import android.content.Context
import android.net.Uri
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Probe the leading WavPack block header of a `.wv` document to determine whether the
 * payload is DSD-mode (samples losslessly packed via WavPack's adaptive coder) or PCM.
 *
 * **Doctrine.** Peer to [com.voxmachinaaudio.player.audio.dsd.DsfContainerParser] and
 * [com.voxmachinaaudio.player.audio.dsd.DffContainerParser]; consumed by the
 * `wvpk`-arm of [com.voxmachinaaudio.player.audio.dsd.parseDsdHeader] and by both
 * overloads of `MediaAnnalist.extractMetadata`. The probe walks only what it needs to
 * find the file's format-authoritative block and confirm DSD-mode / harvest the rate.
 * Full block-walking (group assembly, N-channel emission) lives in the native decoder.
 *
 * **URI-native by construction.** The SAF walker delivers `Uri`, not
 * `File`. The probe opens the document via `ContentResolver.openFileDescriptor(uri, "r")`
 * mirroring [com.voxmachinaaudio.player.data.MediaAnnalist.withPfdInput] —
 * `content://`, `file://`, both flow through identically.
 *
 * **Spec source.** WavPack 5 File Format Specification §1–§4 (block header, 40-bit
 * `total_samples`/`block_index`, and the 6-bit sub-block function-id space) and §6 (mode
 * flags). Bit definitions cross-referenced against libwavpack `wavpack.h` (BSD-3-Clause,
 * read-only cross-reference — not vendored, not copied):
 *  - `DSD_FLAG = 0x80000000` (bit 31)
 *  - `HYBRID_FLAG = 0x00000008` (bit 3)
 *  - `BYTES_STORED = 0x3` (mask, bits 0–1; value+1 = bytes/sample)
 *  - `MONO_FLAG = 0x4` (bit 2)
 *  - `SRATE_MASK = 0xf << 23` (4-bit sample rate index)
 *  - `ID_DSD_BLOCK = 0xe`, `ID_CHANNEL_INFO = 0xd`, `ID_SAMPLE_RATE = 0x27` (a distinct
 *    6-bit function id — NOT `0x07` plus an independent "optional" modifier; see
 *    [ID_MASK] below)
 *
 * **Return contract.**
 *  - WavPack-DSD `.wv` → non-null [DsdStreamInfo] with `compressionType="WVDSD"`,
 *    real DSD bit-rate, real channel count, total DSD samples per channel.
 *  - WavPack-PCM `.wv` → `null` (caller falls through to the FFmpeg PCM path unchanged).
 *  - Malformed / not-a-WavPack-file → throws [WavpackParseException] with a
 *    truth-bearing message. Magic-byte mismatch is the most common surface — guards
 *    against third-party SAF providers handing a non-zero-offset stream.
 *
 * **DSD rate derivation.** The flags' 4-bit `SRATE` field indexes a 15-entry rate
 * table (Hz). For DSD payloads the index encodes the **decimated PCM rate** — one PCM
 * sample equals one byte of DSD per channel (8 packed DSD bits). The DSD bitstream
 * rate is therefore `pcmRateHz × 8`. **SRATE=15 (non-standard rate sentinel)** triggers
 * a minimal metadata sub-block walk that resolves the rate from the `ID_SAMPLE_RATE`
 * sub-block — this branch is mandatory because SACD-rip WavPack convention encodes
 * DSD64 (PCM-equivalent 352800 Hz) and DSD128 (705600 Hz) via the sentinel rather than
 * the table; without this
 * branch the actual corpus admits zero rows. Walk is bounded by [SUBBLOCK_SCAN_MAX_BYTES].
 *
 * **Out of scope.** `FALSE_STEREO` payload-shape handling, group assembly, mask
 * parsing, and any actual sample decode — those are native-side concerns. The
 * probe answers only "is this DSD, at what rate, with how many channels (admission truth,
 * capped at the ceiling), for how many DSD bytes." The admission ceiling is
 * [WavpackDsdNativeBridge.MAX_CHANNELS] — see the multichannel-ceiling
 * note below; the probe's channel count remains admission-policy input only, never the
 * truth a byte source sizes buffers from (native `nativeChannels()` is sovereign there).
 *
 * **Format-authoritative block resolution.**
 * The probe does not assume the leading physical block is format-authoritative.
 * A block carrying no audio payload (`block_samples == 0` — e.g. a leading metadata-only
 * block holding embedded cover art or a RIFF wrapper header) is skipped: its body is
 * consumed unread and the walk advances to the next physical block, exactly mirroring
 * `WavpackFileEngine::OpenFd`'s loop. The walk is bounded at [MAX_LEADING_METADATA_BLOCKS]
 * leading metadata-only blocks (matching native `kMaxLeadingMetadataBlocks`); exceeding it
 * throws rather than spinning forever on a hostile stream. Every DSD-flagged block header
 * traversed this way — metadata-only or authoritative — is still subject to the
 * version-range and hybrid+DSD refusals below; those are
 * per-block-header properties, not properties only checked on the authoritative block.
 * They are gated on `DSD_FLAG`, though: a non-DSD block, metadata
 * or authoritative, is never refused by either check — see [readRawBlockHeader] KDoc.
 *
 * A leading metadata-only block never causes a genuine DSD file to be classified as PCM.
 *
 * **Rate-source truth.** The probe **always** harvests
 * `ID_SAMPLE_RATE` when present, regardless of SRATE index. When both the SRATE-table
 * entry and `ID_SAMPLE_RATE` are present, they MUST agree — divergence throws
 * `SubBlockMalformed`. This pins the probe and the native engine to the same truth
 * source (the engine prefers `id_srate_hz` when present; absent the probe-side check,
 * an overspecified file could admit at one rate and decode at another, drifting pitch
 * and duration silently).
 *
 * **Multichannel ceiling.**
 * `ID_CHANNEL_INFO` byte 0 declares the total channel count for
 * multichannel WavPack. The probe rejects any value exceeding
 * [WavpackDsdNativeBridge.MAX_CHANNELS] with `SubBlockMalformed` — matching
 * `ChannelLayout`'s admitted set {1,2,3,6} and native `kMaxChannels`. This is a coarse
 * admission-time ceiling only; the probe reads a single physical block and cannot see a
 * group's true summed channel count when `ID_CHANNEL_INFO` is absent from that block.
 * `DsdStreamUtils.chooseDsdByteSource` closes that gap with a probe-vs-native
 * divergence refusal after native open.
 */
object WavpackHeaderProbe {

    private const val BLOCK_HEADER_SIZE = 32

    /** `wvpk` little-endian magic. */
    private const val MAGIC = "wvpk"

    // Metadata sub-block id-byte flags (per WavPack 5 spec §4 + libwavpack `metadata.h`).
    //
    // The function id is a flat 6-bit space (mask 0x3F) — bit 5 (0x20) is NOT an independent
    // "this sub-block is optional" modifier layered on top of a 5-bit code; it is the high
    // bit of the id itself, and specific bit patterns are assigned distinct meanings that
    // differ only in that bit (e.g. 0x27 = ID_SAMPLE_RATE vs 0x07 = ID_SHAPING_WEIGHTS —
    // two unrelated functions). A 5-bit mask would collapse the two.
    // Mirrors native `wv_block.h`'s `kIdMask`/`kFnSampleRate` exactly.
    private const val ID_MASK: Int = 0x3F             // bits 0–5: function id (6-bit, spec §4)
    private const val ID_OPTIONAL_DATA: Int = 0x20    // bit 5 — folded into ID_MASK; retained as a name
    private const val ID_ODD_SIZE: Int = 0x40         // bit 6 — size×2 includes one pad byte
    private const val ID_LARGE_BLOCK: Int = 0x80      // bit 7 — 3-byte size encoding

    /** ID_SAMPLE_RATE's true 6-bit function id. 0x07 alone is ID_SHAPING_WEIGHTS. */
    private const val ID_SAMPLE_RATE_FUNC: Int = 0x27
    private const val ID_DSD_BLOCK_FUNC: Int = 0xE
    private const val ID_CHANNEL_INFO_FUNC: Int = 0xD

    /**
     * Safety cap on bytes consumed while scanning sub-blocks at probe time.
     *
     * Matches native [kMaxBlockBodyBytes] in `wv_file_engine.cpp` (256MB). The walker
     * traverses the FULL block body — skipping past the multi-MB ID_DSD_BLOCK via
     * `InputStream.skip` — so that wrapper sub-blocks (ID_SAMPLE_RATE, ID_CHANNEL_INFO)
     * lawfully appearing AFTER ID_DSD_BLOCK are still harvested. A small cap would make the
     * rate-divergence check and the multichannel reject order-dependent — both could be
     * bypassed by encoder convention violations, with the native engine then seeing
     * different metadata than the probe admitted on.
     */
    private const val SUBBLOCK_SCAN_MAX_BYTES: Int = 256 * 1024 * 1024

    /**
     * Bound on leading metadata-only blocks (`block_samples == 0`) skipped while
     * searching for the format-authoritative block. Matches
     * native `WavpackFileEngine::OpenFd`'s `kMaxLeadingMetadataBlocks` exactly — a
     * hostile stream of endless zero-sample blocks must not spin the probe forever.
     */
    private const val MAX_LEADING_METADATA_BLOCKS: Int = 256

    // Flag bits — verbatim from WavPack 5 spec + libwavpack `wavpack.h` cross-reference.
    private const val DSD_FLAG: Int = -0x80000000  // 0x80000000 — bit 31
    private const val HYBRID_FLAG: Int = 0x8       // 0x00000008 — bit 3 (defect 7)
    private const val BYTES_STORED_MASK: Int = 0x3 // bits 0–1
    private const val MONO_FLAG: Int = 0x4         // bit 2
    private const val SRATE_LSB: Int = 23
    private const val SRATE_MASK: Int = 0xF shl SRATE_LSB  // bits 23–26

    /**
     * Lawful block-version range per spec §2.0, INCLUSIVE at both ends. Matches native
     * `kMinVersion`/`kMaxVersion` in `wv_block.h` exactly.
     * The floor is the spec's stated minimum for the 40-bit
     * `block_index`/`total_samples` extension this parser depends on; the ceiling
     * (0x0410, the reference encoder's own stamped version) is a format revision this
     * parser has not been proven against — both ends are refused, not merely logged.
     */
    private const val VERSION_MIN: Int = 0x0402
    private const val VERSION_MAX: Int = 0x0410

    /**
     * WavPack 4-bit sample-rate index → Hz. 15 entries indexed 0..14; index 15 is the
     * non-standard sentinel (rate stored in `ID_SAMPLE_RATE` sub-block; handled via
     * [walkSubBlocksHarvest] — see SACD-rip DSD64 admission test).
     *
     * Verbatim from libwavpack `common_utils.c` `const uint32_t sample_rates[]`
     * (BSD-3-Clause cross-reference). Read-only; not derived from any vendored code.
     */
    private val SAMPLE_RATES: IntArray = intArrayOf(
        6000, 8000, 9600, 11025, 12000, 16000, 22050,
        24000, 32000, 44100, 48000, 64000, 88200, 96000, 192000,
    )

    /**
     * Parse the leading WavPack block header and decide DSD vs PCM.
     *
     * @return [DsdStreamInfo] when the file is WavPack-DSD; null when it is WavPack-PCM.
     * @throws WavpackParseException on malformed input, magic mismatch, unsupported
     *   non-standard SRATE, zero/invalid channel-count, unlawful block version, an
     *   unsupported hybrid+DSD flag combination, or exhaustion of the leading
     *   metadata-only-block search bound.
     */
    fun parse(context: Context, uri: Uri): DsdStreamInfo? {
        val pfd = try {
            context.contentResolver.openFileDescriptor(uri, "r")
        } catch (e: java.io.FileNotFoundException) {
            throw WavpackParseException.Generic("WavPack probe: document not found ($uri)")
        } catch (e: SecurityException) {
            throw WavpackParseException.Generic("WavPack probe: SAF grant denied ($uri)")
        } ?: throw WavpackParseException.Generic("WavPack probe: null PFD ($uri)")

        return pfd.use { p ->
            val fis = FileInputStream(p.fileDescriptor)
            val fileSize = try { p.statSize } catch (_: Throwable) { -1L }
            parseFromStream(fis, fileSize)
        }
    }

    /**
     * One physically-parsed 32-byte WavPack block header, widened per spec §1: `version`
     * (LE16), the 40-bit `totalSamples` (`(byte[11] << 32) | LE32(bytes 12..15)`) and its
     * low 32 bits kept separately for the sentinel test, the 40-bit `blockIndex`
     * (`(byte[10] << 32) | LE32(bytes 16..19)`), `blockSamples` (LE32, bytes 20..23), and
     * `flags` (LE32, bytes 24..27). Mirrors native `BlockHeader` in `wv_block.h` exactly.
     */
    private data class RawBlockHeader(
        val ckSize: Int,
        val version: Int,
        val totalSamples: Long,
        val totalSamplesLo32: Long,
        val blockIndex: Long,
        val blockSamples: Int,
        val flags: Int,
    )

    /**
     * Read and validate one physical 32-byte WavPack block header from [stream].
     *
     * Block header layout (32 bytes total) — WavPack 5 spec §1:
     * ```
     *   0..3   "wvpk"
     *   4..7   ck_size (block size minus 8)
     *   8..9   version (LE16) — lawful range [VERSION_MIN, VERSION_MAX] inclusive
     *   10     block_index's bits 32-39 (high byte)
     *   11     total_samples's bits 32-39 (high byte)
     *   12..15 total_samples bits 0-31 (LE32)
     *   16..19 block_index bits 0-31 (LE32)
     *   20..23 block_samples (LE32)
     *   24..27 flags (LE32)
     *   28..31 crc (LE32)
     * ```
     * Bytes 10-11 are the high bytes of the 40-bit `block_index`/`total_samples` fields —
     * NOT a `track_no`/`index_no` annotation pair, and NOT independent 32-bit fields.
     * Confirmed against a WavPack 5.9.0 reference-encoder header dump genuinely past 2³².
     *
     * **Sentinel.** §2.0 reserves "total_samples low 32 bits all set" (0xFFFFFFFF) as the
     * unknown-length/streaming marker. That test is on the LOW 32 bits ONLY and must
     * never become a 40-bit comparison — confirmed empirically: a true unknown-length
     * encode stamps the high byte 0x00 while the low word wraps to all-ones. [RawBlockHeader]
     * exposes [RawBlockHeader.totalSamplesLo32] separately so callers apply that test
     * without reconstructing it from the combined 40-bit value.
     *
     * **Version and hybrid+DSD refusals are DSD-gated.**
     * These refusals fire only for a block whose `flags` carry `DSD_FLAG` —
     * checked here, on EVERY DSD-flagged physical block this function is asked to parse,
     * including leading DSD-flagged metadata-only blocks skipped by [parseFromStream]
     * before the format-authoritative block is found. A block WITHOUT `DSD_FLAG` never
     * reaches these checks, regardless of its `version`/`flags` contents — mirroring the
     * probe's original, pre-Named-Ceiling contract: a non-DSD WavPack file (including one
     * stamped with a `version` this parser has not proven itself against) is not this
     * probe's business; it returns null and FFmpeg has it.
     *
     * Hazard: a legitimate old PCM `.wv` file (version
     * 0x0400/0x0401, plays fine via FFmpeg) must return null, not throw [WavpackParseException.VersionUnsupported]
     * since `WavpackExtractor` would route it to `uriFallback`,
     * permanently mis-typing the row. Mirrors native `ParseBlockHeader`, which likewise
     * only enforces these refusals on the DSD path.
     */
    private fun readRawBlockHeader(stream: InputStream): RawBlockHeader {
        val header = ByteArray(BLOCK_HEADER_SIZE)
        val read = readExact(stream, header)
        if (read < BLOCK_HEADER_SIZE) {
            throw WavpackParseException.TruncatedHeader(
                "WavPack probe: truncated header ($read bytes; expected $BLOCK_HEADER_SIZE)"
            )
        }

        val magic = String(header, 0, 4, Charsets.US_ASCII)
        if (magic != MAGIC) {
            val hex = header.copyOfRange(0, 4).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            throw WavpackParseException.MagicMismatch("WavPack probe: magic-byte mismatch (expected '$MAGIC', got 0x$hex)")
        }

        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)

        val ckSize = buf.getInt(4)
        val version = buf.getShort(8).toInt() and 0xFFFF

        val blockIndexHi = header[10].toLong() and 0xFFL
        val totalSamplesHi = header[11].toLong() and 0xFFL
        val totalSamplesLo32 = buf.getInt(12).toLong() and 0xFFFFFFFFL
        val blockIndexLo32 = buf.getInt(16).toLong() and 0xFFFFFFFFL
        val blockSamples = buf.getInt(20)
        val flags = buf.getInt(24)

        // Discrimination gate for the refusals below — DSD_FLAG must be inspected BEFORE
        // the version-range and hybrid+DSD checks fire (Fix 1). A non-DSD block (PCM
        // WavPack, or a metadata-only block carrying no DSD content) is never refused by
        // either check here; [parseFromStream] alone decides its fate (return null once
        // the format-authoritative block is found and it lacks DSD_FLAG).
        val isDsdFlagged = (flags and DSD_FLAG) != 0

        if (isDsdFlagged) {
            if (version < VERSION_MIN || version > VERSION_MAX) {
                // Version outside the spec §2.0 range is refused outright, not merely logged —
                // mirrors native ParseResult::kVersionUnsupported. DSD-gated: only a DSD-flagged
                // block's version is scrutinized — this parser has never proven itself against non-DSD
                // WavPack revisions, and it has no business refusing files it was never asked to decode.
                throw WavpackParseException.VersionUnsupported(
                    "WavPack probe: block version 0x${version.toString(16)} outside lawful " +
                        "[0x${VERSION_MIN.toString(16)},0x${VERSION_MAX.toString(16)}] range"
                )
            }

            // The format permits a block declaring both DSD_FLAG and HYBRID_FLAG; no known
            // encoder emits it, but a hostile or future-encoder file carrying it must be refused
            // rather than silently handed to a decoder that assumes lossless-only DSD blocks.
            // Mirrors native ParseResult::kUnsupportedFlags.
            if ((flags and HYBRID_FLAG) != 0) {
                throw WavpackParseException.UnsupportedFlags(
                    "WavPack probe: block flags carry an unsupported combination (hybrid+DSD)"
                )
            }
        }

        val totalSamples = (totalSamplesHi shl 32) or totalSamplesLo32
        val blockIndex = (blockIndexHi shl 32) or blockIndexLo32

        return RawBlockHeader(
            ckSize = ckSize,
            version = version,
            totalSamples = totalSamples,
            totalSamplesLo32 = totalSamplesLo32,
            blockIndex = blockIndex,
            blockSamples = blockSamples,
            flags = flags,
        )
    }

    /**
     * Test-friendly variant that operates on an already-open stream. The stream is
     * consumed but not closed — caller owns lifecycle (mirrors [DsfContainerParser.parse]
     * and [DffContainerParser.parse]).
     *
     * @param fileSize Total file size in bytes when known, or -1 if unknown. Used to
     *   populate [DsdStreamInfo.dataSize] for the native bridge. Probe behavior is
     *   unaffected when -1; only the dataSize hint is suppressed.
     */
    internal fun parseFromStream(stream: InputStream, fileSize: Long): DsdStreamInfo? {
        // Resolve the format-authoritative block. The first block with block_samples > 0
        // is authoritative; leading metadata-only blocks (block_samples == 0 — e.g. embedded
        // cover art or a RIFF wrapper header) are skipped whole, their bodies unread, exactly
        // mirroring native `WavpackFileEngine::OpenFd`. Bounded by [MAX_LEADING_METADATA_BLOCKS].
        var raw = readRawBlockHeader(stream)
        var leadingMetadataBlocks = 0
        while (raw.blockSamples == 0) {
            val skipBodyLen = (raw.ckSize - 24).coerceAtLeast(0)
            leadingMetadataBlocks++
            if (leadingMetadataBlocks >= MAX_LEADING_METADATA_BLOCKS) {
                throw WavpackParseException.Generic(
                    "WavPack probe: exceeded $MAX_LEADING_METADATA_BLOCKS leading metadata-only " +
                        "blocks (block_samples == 0) without finding an audio-bearing block"
                )
            }
            if (skipBodyLen > 0) {
                val skipped = robustSkipInputStream(stream, skipBodyLen.toLong())
                if (skipped < skipBodyLen) {
                    throw WavpackParseException.TruncatedHeader(
                        "WavPack probe: truncated body while skipping metadata-only leading " +
                            "block ($skipped/$skipBodyLen bytes)"
                    )
                }
            }
            raw = readRawBlockHeader(stream)
        }

        // `raw` now holds the format-authoritative block header.
        val ckSize = raw.ckSize
        val flags = raw.flags

        // **Streaming/unknown-duration sentinel.** total_samples'
        // LOW 32 bits all set is the WavPack-5 streaming/unknown-duration sentinel — the
        // native `wv_file_engine.cpp` treats this as `audio_extent_unknown` and reads to
        // EOF; the probe MUST mirror that semantics. Tested on the low 32 bits ONLY —
        // never widened to a 40-bit comparison (a true unknown-length encode's high byte
        // reads 0x00; empirically confirmed against a real streamed encode).
        val totalSamplesIsUnknownSentinel = raw.totalSamplesLo32 == 0xFFFFFFFFL

        // total_samples is adopted only under the spec's own precondition — this must be the
        // block_index == 0 block. A cut or pipe-created file's first surviving block may carry a
        // nonzero block_index and a stale/meaningless total_samples that must NOT be adopted as
        // the file's duration. Mirrors native `total_samples_per_channel_` capture guard in
        // `ProcessBlock_WithHeader`. When not adopted, treated identically to the sentinel
        // case below — native's bound variable ends up 0 (unbounded) either way, and the
        // probe has no reliable byte-extent to hand the native bridge as a hint.
        val totalSamplesAdopted = raw.blockIndex == 0L && !totalSamplesIsUnknownSentinel

        // Discrimination is loud: DSD bit set or not. If clear → PCM WavPack → null
        // (caller falls through to the existing FFmpeg PCM path unchanged).
        if ((flags and DSD_FLAG) == 0) {
            return null
        }

        // DSD-mode confirmed. Harvest rate, channels, sample count.
        val srateIdx = (flags and SRATE_MASK) ushr SRATE_LSB
        // Block body follows the 32-byte header; ck_size declares (block size − 8), so
        // body size = ck_size + 8 − 32 = ck_size − 24. Walk metadata sub-blocks to harvest:
        //   - ID_SAMPLE_RATE (the rate source for the SRATE=15 non-standard sentinel),
        //   - ID_DSD_BLOCK byte 0 = dsd_rate_shift (ALWAYS — DSD bit rate cannot be
        //     determined from SRATE alone; the shift scales the PCM-equivalent rate
        //     to the true DSD bit rate). SACD-rip DSD64 commonly arrives as SRATE=12
        //     (88200) with shift=2 → 88200 × 8 × 4 = 2_822_400 Hz; SRATE=15 +
        //     ID_SAMPLE_RATE=352800 + shift=0 yields the same number. The formula
        //     dsdBitRateHz = pcmRateHz × 8 × (1 shl shift) is encoder-convention-agnostic.
        val rawBodyLen = (ckSize - 24).coerceAtLeast(0)
        val scanBudget = rawBodyLen.coerceAtMost(SUBBLOCK_SCAN_MAX_BYTES)
        // Always harvest ID_SAMPLE_RATE (not only on SRATE=15). The native
        // engine prefers id_srate_hz over the SRATE-table value when both are present;
        // the probe must mirror that choice and refuse divergence to keep admission and decode
        // on the same truth source.
        val harvest = walkSubBlocksHarvest(stream, scanBudget)

        // Channel ceiling from ID_CHANNEL_INFO. MONO_FLAG gates 1 vs 2
        // channels when ID_CHANNEL_INFO is absent; ID_CHANNEL_INFO can declare up to
        // the Engine's multichannel ceiling (matching [ChannelLayout]'s admitted set
        // {1,2,3,6} and native `kMaxChannels`). A file declaring MORE than the
        // ceiling is refused at admission — the native engine could never decode it.
        //
        // This is admission-policy input ONLY — it is NOT the truth the byte source sizes
        // buffers from. A file admitted here at channelCount=2 whose group has no
        // ID_CHANNEL_INFO (mask-absent) may still resolve to a HIGHER count once the native
        // engine sums group members; `chooseDsdByteSource`'s divergence check (probe vs.
        // `nativeChannels()`) is what catches that case — a ceiling check alone cannot,
        // since 2 ≤ 6.
        harvest.channelInfo?.let { ch ->
            if (ch > WavpackDsdNativeBridge.MAX_CHANNELS) {
                throw WavpackParseException.SubBlockMalformed(
                    "WavPack-DSD probe: ID_CHANNEL_INFO declares $ch channels, exceeding the " +
                        "Engine's ${WavpackDsdNativeBridge.MAX_CHANNELS}-channel ceiling"
                )
            }
        }

        val pcmRateHz: Int = if (srateIdx == 0xF) {
            harvest.sampleRate
                ?: throw WavpackParseException.NonStandardSrate(
                    "WavPack-DSD probe: SRATE=15 (non-standard) and ID_SAMPLE_RATE sub-block not found within ${scanBudget}-byte budget (raw body=$rawBodyLen, cap ${SUBBLOCK_SCAN_MAX_BYTES})"
                )
        } else {
            val srateTableRate = SAMPLE_RATES[srateIdx]
            // When both the SRATE-table entry and ID_SAMPLE_RATE are present, they MUST
            // agree. Divergence is a silent-corruption vector — the native engine would honor
            // id_srate_hz while admission used srateTableRate, and pitch/duration would drift
            // downstream.
            harvest.sampleRate?.let { subBlockRate ->
                if (subBlockRate != srateTableRate) {
                    throw WavpackParseException.SubBlockMalformed(
                        "WavPack-DSD probe: SRATE-table rate ($srateTableRate Hz, idx=$srateIdx) " +
                            "diverges from ID_SAMPLE_RATE sub-block ($subBlockRate Hz); native engine would " +
                            "prefer the sub-block, causing silent rate divergence between admission and decode"
                    )
                }
            }
            srateTableRate
        }
        val dsdRateShift = harvest.dsdRateShift
            ?: throw WavpackParseException.SubBlockMalformed(
                "WavPack-DSD probe: ID_DSD_BLOCK sub-block not found within ${scanBudget}-byte budget; cannot determine DSD rate multiplier"
            )
        if (dsdRateShift !in 0..31) {
            // Lawful range per libwavpack unpack_dsd.c (shift > 31 → kInvalidMode).
            // Rate-agnostic admission: every shift in [0,31] is structurally legal here;
            // DsdRate.fromBitRateHz below is the authority on whether the resulting bit
            // rate is one we support (DSD64..DSD2048). Shift=7 is reachable for DSD2048
            // with pcmRate=88200 base — must NOT pre-reject it.
            throw WavpackParseException.SubBlockMalformed(
                "WavPack-DSD probe: dsd_rate_shift=$dsdRateShift out of decoder-lawful range [0,31]"
            )
        }
        val dsdBitRateHz = pcmRateHz.toLong() * 8L * (1L shl dsdRateShift)

        // Channel count: ID_CHANNEL_INFO sub-block (when present, 1..ceiling) takes
        // precedence over MONO_FLAG derivation — native engine's ProcessBlock_WithHeader
        // sub-block walker (wv_file_engine.cpp) captures ID_CHANNEL_INFO byte 0 and
        // applies it as an override when it diverges from the flag-derived count. The probe
        // MUST mirror the same precedence to keep admission and decode on the same truth
        // source (Charter A1). MONO_FLAG alone would let Kotlin allocate buffers for one
        // channel count while native emitted another channel-count layout → corrupted
        // playback / wrong-channel data interleaving.
        //
        // Values above the ceiling were already rejected above at the
        // `if (ch > WavpackDsdNativeBridge.MAX_CHANNELS)` guard, so by this point
        // harvest.channelInfo is null or in [1, MAX_CHANNELS]. This is still only
        // admission-policy truth — see the divergence-refusal note above:
        // `chooseDsdByteSource` is what makes the native engine sovereign over the byte source's
        // actual buffer sizing and public channelCount.
        val channelCount = harvest.channelInfo
            ?: if ((flags and MONO_FLAG) != 0) 1 else 2

        if (channelCount < 1) {
            throw WavpackParseException.Generic("WavPack-DSD probe: degenerate channel count ($channelCount)")
        }

        // total_samples in the WavPack header counts DSD bytes per channel (one "sample" =
        // one byte of packed DSD = 8 DSD bits). The byte rate of the stream is therefore
        //   byteRate = pcmRateHz × (1 shl dsdRateShift)
        // and equals dsdBitRateHz / 8. Duration = totalSamples / byteRate (seconds).
        // DSD bit count per channel = totalSamples × 8.
        val byteRatePerChannel = pcmRateHz.toLong() * (1L shl dsdRateShift)
        // On the unknown-length sentinel OR when
        // total_samples was not adopted (block_index != 0), emit unknown (0L)
        // for sampleCount + durationMs; the dataSize emission below also collapses to 0L
        // in the same condition. Must run before the byte-rate duration arithmetic so the
        // adopted path is unchanged.
        val sampleCountPerChannel: Long
        val durationMs: Long
        if (!totalSamplesAdopted) {
            sampleCountPerChannel = 0L
            durationMs = 0L
        } else {
            val totalSamples = raw.totalSamples
            sampleCountPerChannel = totalSamples * 8L
            // Overflow-safe form: (n / r) * 1000 + (n % r) * 1000 / r.
            durationMs = if (byteRatePerChannel > 0L && totalSamples > 0L) {
                (totalSamples / byteRatePerChannel) * 1000L +
                    (totalSamples % byteRatePerChannel) * 1000L / byteRatePerChannel
            } else {
                0L
            }
        }

        val dsdRate = DsdRate.fromBitRateHz(dsdBitRateHz)
            ?: throw WavpackParseException.SubBlockMalformed(
                "WavPack-DSD probe: computed DSD bit-rate $dsdBitRateHz Hz is not a recognized rate " +
                    "(SRATE idx=$srateIdx → PCM=$pcmRateHz Hz × 8 × (1 shl $dsdRateShift)); refusing rather than admitting with null dsdRate (would NPE downstream cold-start)."
            )

        // dataOffset is owned by the native bridge — the WavPack block walker MUST start
        // at byte 0 of the file (the leading block we just probed). dataSize follows the
        // file size when known; absent that, 0 (the bridge reads to EOF either way).
        val dataOffset: Long = 0L
        // Whenever total_samples was not adopted (sentinel
        // OR block_index != 0), also surface dataSize=0 — the native engine falls back to
        // reading to EOF and owns the true extent either way; the probe MUST NOT fabricate
        // a byte-count from a total_samples value it did not itself adopt.
        val dataSize: Long = if (!totalSamplesAdopted) 0L else fileSize.coerceAtLeast(0L)

        // Block-size handoff: native decoder emits 4096-byte BLOCK_PER_CHANNEL chunks
        // to match the DSF de-interleave contract.
        val blockSizePerChannel = 4096

        return DsdStreamInfo(
            sampleRateHz = dsdBitRateHz,
            channelCount = channelCount,
            sampleCountPerChannel = sampleCountPerChannel,
            dsdRate = dsdRate,
            durationMs = durationMs,
            blockSizePerChannel = blockSizePerChannel,
            dataOffset = dataOffset,
            dataSize = dataSize,
            interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
            // WavPack-DSD decoder output is MSB-first by spec (decoder emits raw DSD
            // bytes in MSB-first packing — verified against libwavpack unpack_dsd.c
            // cross-reference; the spec leaves the host responsible for ordering and
            // we pin MSB-first uniformly across DSF arbitration and DoP transport).
            bitOrder = DsdBitOrder.MSB_FIRST,
            compressionType = "WVDSD",
            // WavPack probe owns WAVPACK identity.
            dsdContainer = com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope.WAVPACK,
            // WVDSD is OUT OF SCOPE for the DSDIFF CHNL resolver: WavPack-DSD is
            // stereo-only (MAX_CHANNELS, native-open refuses multichannel before this probe's
            // admission truth is even consulted — see MultichannelWvdsdCause), and channel-order
            // witnessing for WavPack is a SEPARATE, native-ABI-sourced mechanism, not this
            // resolver's concern. Safe-default null — named-arg supply keeps the exclusion explicit.
            declaredChannelOrder = null,
        )
    }

    /** Harvest from one sub-block walk pass. Any field may be null when absent. */
    private data class SubBlockHarvest(
        val sampleRate: Int?,
        val dsdRateShift: Int?,
        val channelInfo: Int?,
    )

    /**
     * Single-pass sub-block walker. Harvests [SubBlockHarvest.sampleRate],
     * [SubBlockHarvest.dsdRateShift] (byte 0 of ID_DSD_BLOCK encodes the DSD rate
     * multiplier as `1 shl shift`), and [SubBlockHarvest.channelInfo] (byte 0 of
     * ID_CHANNEL_INFO). Sample-rate harvest is unconditional
     * — the probe needs to detect SRATE-table / ID_SAMPLE_RATE divergence
     * on every file, not only on the SRATE=15 sentinel path.
     *
     * Sub-block id-byte layout (spec §4 + libwavpack `metadata.h`):
     *  - bits 0–5 (`ID_MASK`, 6-bit): function id
     *  - bit 6 (`ID_ODD_SIZE`): size×2 carries one trailing pad byte
     *  - bit 7 (`ID_LARGE_BLOCK`): size encoded in 3 bytes, not 1
     *
     * Sub-block size: when ID_LARGE_BLOCK is set, size-in-words is a 24-bit LE integer
     * spanning the next 3 bytes; otherwise it's a single byte. Data length in bytes is
     * `size × 2 − (ID_ODD_SIZE ? 1 : 0)`.
     *
     * **ID_DSD_BLOCK traversal.** ID_DSD_BLOCK
     * typically dwarfs other sub-blocks (megabytes per block) and is conventionally
     * the last sub-block in a DSD WavPack block, but the spec does NOT forbid wrapper
     * sub-blocks (ID_SAMPLE_RATE, ID_CHANNEL_INFO) from appearing after it. We
     * therefore harvest byte 0 (the shift), skip the rest of the body via
     * [robustSkipInputStream] (which uses `InputStream.skip` — O(seek) on PFD-backed
     * FileInputStream, the only stream class this probe sees in production), and
     * continue walking. This guarantees the rate-divergence check and the
     * multichannel reject regardless of writer sub-block order. The walk is
     * bounded by [SUBBLOCK_SCAN_MAX_BYTES] (256 MB — matches native
     * `kMaxBlockBodyBytes`).
     *
     * Returns whatever was harvested within the body — caller validates required fields.
     */
    private fun walkSubBlocksHarvest(
        stream: InputStream,
        bodyLen: Int,
    ): SubBlockHarvest {
        var sampleRate: Int? = null
        var dsdRateShift: Int? = null
        var channelInfo: Int? = null
        var consumed = 0
        while (consumed < bodyLen) {
            // Sub-block header: 1 id byte + (1 or 3) size bytes.
            val idByte = stream.read()
            if (idByte < 0) break
            consumed++
            val isLarge = (idByte and ID_LARGE_BLOCK) != 0
            val sizeWords: Int = if (isLarge) {
                val b0 = stream.read()
                val b1 = stream.read()
                val b2 = stream.read()
                if (b0 < 0 || b1 < 0 || b2 < 0) break
                consumed += 3
                (b0 and 0xFF) or ((b1 and 0xFF) shl 8) or ((b2 and 0xFF) shl 16)
            } else {
                val b0 = stream.read()
                if (b0 < 0) break
                consumed++
                b0 and 0xFF
            }
            val rawBytes = sizeWords * 2
            val padBytes = if ((idByte and ID_ODD_SIZE) != 0) 1 else 0
            val dataLen = rawBytes - padBytes
            if (dataLen < 0) break

            val funcId = idByte and ID_MASK

            // ID_DSD_BLOCK: harvest byte 0 (shift), skip the body, continue walking. Do not
            // break out of the walk after reading the shift byte: that would make the
            // ID_SAMPLE_RATE divergence check and the ID_CHANNEL_INFO ceiling reject
            // order-dependent — wrapper sub-blocks lawfully appearing AFTER ID_DSD_BLOCK would be
            // missed by the probe while the native engine (which walks the full in-memory body)
            // saw them, producing rate / channel-count divergence between admission and decode.
            //
            // Skip the rest of the body via robustSkipInputStream (uses InputStream.skip, O(seek)
            // on PFD-backed FileInputStream — the only stream class this probe sees in
            // production). The cost is bounded by the per-block size cap [SUBBLOCK_SCAN_MAX_BYTES].
            if (funcId == ID_DSD_BLOCK_FUNC && dataLen >= 1) {
                val first = stream.read()
                if (first < 0) break
                dsdRateShift = first and 0xFF
                // Skip remaining (rawBytes - 1) bytes of this sub-block (data tail + pad).
                val remaining = (rawBytes - 1).toLong()
                if (remaining > 0L) {
                    if (consumed + rawBytes > bodyLen) break
                    val skipped = robustSkipInputStream(stream, remaining)
                    if (skipped < remaining) break
                }
                consumed += rawBytes  // 1 byte read + (rawBytes - 1) skipped
                continue
            }

            // ID_CHANNEL_INFO: harvest byte 0 = total channel count.
            // Accepted-length guard mirrors wv_file_engine.cpp:428 (`data_len == 0 ||
            // data_len > 7` -> malformed): dataLen outside [1,7] leaves channelInfo
            // unpopulated, same as if the sub-block were absent (no distinct refusal
            // path is built here). Within range, short form (dataLen 1-5) stores the
            // count raw in byte 0; long form (dataLen 6-7) stores count-1, per
            // wv_file_engine.cpp:435-437.
            //
            // Measured against the WavPack 5.9.0 reference encoder: long form was observed only
            // at >=16 channels, never below — above [WavpackDsdNativeBridge.MAX_CHANNELS]. That is an
            // encoder-observed fact about one encoder/version, not a structural guarantee
            // (Charter A1); the ceiling check below is what actually refuses any out-of-range count.
            if (funcId == ID_CHANNEL_INFO_FUNC && channelInfo == null && dataLen in 1..7) {
                if (consumed + rawBytes > bodyLen) break
                val infoBytes = ByteArray(dataLen)
                if (readExact(stream, infoBytes) < dataLen) break
                consumed += dataLen
                if (padBytes > 0) {
                    if (readExact(stream, ByteArray(padBytes)) < padBytes) break
                    consumed += padBytes
                }
                val rawCount = infoBytes[0].toInt() and 0xFF
                channelInfo = if (dataLen >= 6) rawCount + 1 else rawCount
                continue
            }

            // ID_SAMPLE_RATE: harvest 1..4-byte LE rate (always, for the divergence check)
            if (funcId == ID_SAMPLE_RATE_FUNC && sampleRate == null && dataLen in 1..4) {
                if (consumed + rawBytes > bodyLen) break
                val rateBytes = ByteArray(dataLen)
                if (readExact(stream, rateBytes) < dataLen) break
                consumed += dataLen
                if (padBytes > 0) {
                    if (readExact(stream, ByteArray(padBytes)) < padBytes) break
                    consumed += padBytes
                }
                var rate = 0
                for (i in 0 until dataLen) {
                    rate = rate or ((rateBytes[i].toInt() and 0xFF) shl (8 * i))
                }
                if (rate > 0) sampleRate = rate
                continue
            }

            // ── Uninteresting sub-block — skip data + pad, refuse if exceeds budget ──
            if (consumed + rawBytes > bodyLen) break
            val skipped = robustSkipInputStream(stream, rawBytes.toLong())
            if (skipped < rawBytes) break
            consumed += rawBytes
        }
        return SubBlockHarvest(sampleRate, dsdRateShift, channelInfo)
    }

    /** InputStream.skip can short-skip; loop until target or true EOF. */
    private fun robustSkipInputStream(stream: InputStream, count: Long): Long {
        var remaining = count
        while (remaining > 0) {
            val s = stream.skip(remaining)
            if (s > 0) {
                remaining -= s
                continue
            }
            val r = stream.read()
            if (r < 0) break
            remaining--
        }
        return count - remaining
    }

    /**
     * Read exactly [out].size bytes from [stream] into [out]; returns the count
     * actually read (may be less than requested on premature EOF).
     */
    private fun readExact(stream: InputStream, out: ByteArray): Int {
        var total = 0
        while (total < out.size) {
            val n = try {
                stream.read(out, total, out.size - total)
            } catch (e: IOException) {
                throw WavpackParseException.Generic("WavPack probe: IO error after $total bytes: ${e.message}")
            }
            if (n <= 0) break
            total += n
        }
        return total
    }
}

/**
 * Typed exception hierarchy for malformed or unsupported WavPack input at probe time.
 *
 * Use the typed subclasses for structured catch logic — discriminate via `is` checks
 * (e.g. `is WavpackParseException.MagicMismatch`) rather than message-string inspection.
 * [MediaAnnalist] uses this to distinguish provably-not-WavPack streams from
 * degraded-but-parseable streams for the niche-ingest fallback policy.
 */
sealed class WavpackParseException(message: String) : Exception(message) {

    /**
     * Leading four bytes do not match the `wvpk` magic. The input is provably not
     * a WavPack file — most commonly a third-party SAF provider returning a
     * non-zero-offset stream, a corrupt file, or a lying extension.
     */
    class MagicMismatch(message: String) : WavpackParseException(message)

    /**
     * The input is truncated before a 32-byte block header, or a metadata-only leading
     * block's body, is fully readable.
     */
    class TruncatedHeader(message: String) : WavpackParseException(message)

    /**
     * SRATE=15 (non-standard rate sentinel) was found in a DSD block but the
     * required `ID_SAMPLE_RATE` metadata sub-block was absent within the scan budget.
     */
    class NonStandardSrate(message: String) : WavpackParseException(message)

    /**
     * A metadata sub-block within the body carries inconsistent or malformed sizing.
     */
    class SubBlockMalformed(message: String) : WavpackParseException(message)

    /**
     * A block header's `version` field falls outside the spec §2.0 lawful range.
     */
    class VersionUnsupported(message: String) : WavpackParseException(message)

    /**
     * A block header's flags carry an unsupported combination — currently only
     * hybrid+DSD, which the format permits but no known encoder emits.
     */
    class UnsupportedFlags(message: String) : WavpackParseException(message)

    /**
     * Catch-all for conditions that do not fit the typed subclasses above.
     */
    class Generic(message: String) : WavpackParseException(message)
}
