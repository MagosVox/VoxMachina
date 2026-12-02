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

/**
 * Pipeline integrity status — enum per diag.D3.
 *
 * Four classified states for the Sealed Witness verification system.
 */
enum class IntegrityStatus {
    /** Source (or reconciled) CRC matches transport CRC. Pipeline is bit-perfect. */
    VERIFIED,
    /** CRC mismatch detected — pipeline corruption. */
    MISMATCH,
    /** DVC intentionally modified the data — expected divergence, not corruption.
     *  Source CRC (pre-gain) differs from transport CRC (post-gain) because
     *  Digital Volume applied gain + TPDF dither after the reservoir. */
    ALTERED,
    /** Verification not possible for this pipeline configuration. Structurally
     *  unreachable for currently-ingested DSD — every DSD transform is reconcilable,
     *  so isUnverifiableDsf is always false
     *  ([com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler]:74-76).
     *  Retained as a forward guard for any future format whose transform cannot be
     *  modeled at the assembler-output boundary. */
    UNVERIFIABLE,
}

/**
 * Pipeline integrity digest — the Sealed Witness.
 *
 * Ledger architecture: source CRC from Kotlin assembler (the payload assembler's formatted output),
 * transport CRC from native checkpoint (post-gain, over the URB buffer just before it is handed to the kernel) at matched byte
 * positions via IntegrityLedger. Both domains use Kotlin source CRC:
 * - INTEGER_PASSTHROUGH: formatted output (post-formatInto, = reservoir content).
 *   For mono-dupe sessions, the
 *   source CRC hashes a **modeled padded per-channel reference** — the upstream mono
 *   bytes (pre-[com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource]
 *   wrap) run through the pipeline's own formatter with a 1-channel spec — rather than
 *   the raw un-padded mono bytes or the post-wrap stereo chunk, and is compared against
 *   the native **post-gain** L/R stride — see [IntegrityLedger.Entry] kdoc.
 * - DSD_NATIVE: container output; reconciled CRC whenever the session reshapes
 *   (DSF bit-reversal or dsdBytesPerSample > 1 channel transpose)
 *
 * Accumulated per content chunk during integrity-eligible sessions only
 * (INTEGER_PASSTHROUGH, DSD_NATIVE, FLOAT32 when bitPerfect=true AND sourceIsDsd=true).
 * Null for non-eligible sessions. The `sourceIsDsd` clause narrows the FLOAT32 admission
 * to the BP+DSD+DVC composition exclusively; mono-on-stereo-DAC lands in
 * INTEGER_PASSTHROUGH via [com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource]
 *
 * [channelDupeMatch] is derived from native L/R CRCs vs Kotlin source CRC at matched
 * checkpoints. INTEGER_PASSTHROUGH + mono-dupe sessions only;
 * null for all other domains including FLOAT32 + MonoToStereoPcmSource (the float
 * peer does not carry a per-channel attestation axis — not a parity gap, out of scope
 * by design).
 * Silence (pre-roll, pause, starvation) is excluded by construction.
 * CRCs reset on seek (coordinated native FlushReservoir + Kotlin assembler reset).
 *
 * **Mono-dupe status derivation:**
 * For INTEGER_PASSTHROUGH sessions with [com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource]
 * in the chain, [status] is derived from [channelDupeMatch] rather than the
 * source/transport CRC comparison. The two CRCs operate in different byte domains —
 * source CRC hashes the modeled padded per-channel reference (pre-wrapper, padded to
 * the wire's container width); transport CRC hashes the full post-gain stereo bytes —
 * and can never be equal by construction on a healthy session. The channel-dupe
 * derivation (`native_L_crc == entry.crc && native_R_crc == entry.crc`, both taps
 * post-gain) is the authoritative correctness signal for these sessions. This is a
 * **flat tri-state**, conforming to the general BP pattern's shape but stricter: it
 * gates `dvcEnabled` before VERIFIED, so a coincidental match under DVC can never read
 * VERIFIED — `channelDupeMatch==true → dvcEnabled ? ALTERED : VERIFIED`;
 * `channelDupeMatch==false → dvcEnabled ? ALTERED : MISMATCH`. Under DVC, the padded
 * reference diverges from the post-gain edge by TPDF dither regardless of
 * `channelDupeMatch`'s boolean value — this is not a regression, it is the same
 * honest ALTERED attribution every declared-gain BP session already carries.
 * Consumers MUST gate rendering on [status], never
 * on the raw [channelDupeMatch] boolean, or a healthy DVC session will misrender as
 * structural corruption.
 * For all other session classes, status derivation from the CRC pair is unchanged.
 *
 * Named consumers (diag.E1): Pipeline card INTEGRITY row,
 * AdvancedDiagnosticsScreen INTEGRITY section, text diagnostic export.
 *
 * Tier placement (diag.D5): SessionDiagnostics.integrity is the session-terminal
 * snapshot. PacingDiagnostics.integrity is the live periodic surface (diag.T2).
 */
data class IntegrityDigest(
    /** Transport CRC32 at checkpoint boundary (post-gain, over the URB buffer just before it is handed to the kernel). */
    val transportCrc32: Long,
    /** Byte position of the checkpoint (cumulative content bytes at snapshot). */
    val transportBytesHashed: Long,
    /** Total content chunks hashed by native worker. */
    val chunksHashed: Long,
    /** Source CRC32 from Kotlin assembler. For VERIFIED/ALTERED/MISMATCH: ledger
     *  entry at the matched checkpoint byte position. For UNVERIFIABLE: running
     *  accumulator (no ledger correlation). Present for integrity-eligible sessions. */
    val sourceCrc32: Long,
    /** CRC32 of the post-transform assembler OUTPUT (packedBuf) — the wire-format
     *  bytes after DSF bit-reversal and/or channel transpose. Populated whenever the
     *  DSD session reshapes: `reverseBits || dsdBytesPerSample > 1`
     *  ([com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler] alloc :92,
     *  update :216/:317 — on BOTH the interleaved and per-channel paths). Null when no
     *  reshaping occurs (DFF at dsdBytesPerSample == 1) and for all non-DSD domains.
     *  It is the start-of-span anchor for reshaped DSD: compared against the native
     *  transport checkpoint, a match witnesses that the reshaped bytes reached the
     *  wire intact (delivery — NOT proof the reshaping recipe was computed correctly;
     *  the transform is upstream of the certified span, unwitnessed by design). */
    val reconciledCrc32: Long? = null,
    /** Verification status per IntegrityStatus enum. */
    val status: IntegrityStatus,
    /**
     * Native-side dual-witness L=R structural attestation.
     *
     * Derived at each ledger checkpoint from:
     * `native_L_crc == entry.crc && native_R_crc == entry.crc`
     * where `entry.crc` is the Kotlin assembler's hash of the **modeled padded
     * per-channel reference** — the upstream mono bytes
     * (pre-[com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource] wrap)
     * run through the pipeline's own formatter with a 1-channel spec — and
     * `native_L_crc` / `native_R_crc` are CRCs stride-picked from the interleaved
     * stereo at the native transport-checkpoint tap, **post-gain** (relocated from the
     * former pre-gain tap so the full assembler-output-to-URB byte range is witnessed, including the
     * gain stage). The two observation paths share no transformer — the wrapper is one
     * of the things being witnessed, not a witness itself.
     *
     * Non-null only for INTEGER_PASSTHROUGH sessions with
     * [com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource] in the chain
     * (BP mono-on-stereo-DAC). Explicitly absent for FLOAT32 + MonoToStereoPcmSource — the
     * float peer does not carry a per-channel attestation axis (out of scope).
     *
     * `true`  = both native L and R post-gain CRCs equal the modeled padded reference —
     *           mirror holds (unity gain: whole chain witnessed; under DVC: see [status]
     *           — a coincidental `true` under DVC still reads ALTERED, not VERIFIED).
     * `false` = at least one channel deviates from the modeled padded reference —
     *           preservation or duplication broken, OR (under DVC) the expected TPDF
     *           dither divergence of a healthy declared-gain session. **`false` alone
     *           does NOT mean corruption** — consult [status] (ALTERED = healthy
     *           declared gain; MISMATCH = genuine corruption).
     * `null`  = N/A (no mono-dupe session) or JNI read failure.
     *
     * **Consumers must gate rendering on [status], not on this raw boolean** — see the
     * class-level "Mono-dupe status derivation" note above.
     *
     * Distinct from [reconciledCrc32] (post-transform DSD output — bit-reversal and/or
     * transpose, aggregate, not per-channel).
     */
    val channelDupeMatch: Boolean? = null,
)

/**
 * The Sealed Witness status derivation, as a pure function.
 *
 * Extracted from `PacedStreamingSession.buildIntegrity` so the production derivation
 * is directly unit-testable — previously the tests asserted a hand-duplicated mirror
 * (`statusForMonoDupe`) that could silently diverge from the real logic.
 * `buildIntegrity` calls this; the tests call this. No second copy of the rule.
 *
 * **Mono-dupe** (`isMonoDupeSession == true`): a flat tri-state on [channelDupeMatch],
 * with [dvcEnabled] gating the `true` AND `false` arms before VERIFIED/MISMATCH.
 * This is intentionally stricter than the general path — the DVC-toggle (not the
 * actual gain value) is treated as sufficient to withhold VERIFIED, a deliberate
 * masking tradeoff: under DVC the modeled padded reference cannot
 * distinguish a coincidental unity match from a declared-gain divergence, so both
 * read ALTERED. `channelDupeMatch == null` → UNVERIFIABLE.
 *
 * **General** (`isMonoDupeSession == false`): the unchanged CRC-pair derivation —
 * `sourceCrc == checkpointCrc` → VERIFIED; else [dvcEnabled] → ALTERED; else MISMATCH.
 * [channelDupeMatch] is ignored on this path.
 */
/**
 * Named view over the 10-long array returned by `nativeGetIntegrityCrcs()`
 *
 * The array-index → field mapping is a JNI-boundary transcription-risk surface: a
 * swapped `buf[7]`/`buf[8]` on the native side, or an index drift on the Kotlin side,
 * would ship a wrong witness silently — `buildIntegrity` is only reachable via a live
 * JNI session, so nothing else can catch it. Naming the mapping here makes it
 * unit-testable with a fabricated array (see `g4t2`/`g4t3`, `g6t1`). The native `buf[]`
 * order in `usb_iso_transport.cpp nativeGetIntegrityCrcs` MUST match these indices —
 * the native side is pinned by inspection + on-device gtest; this side by JVM test.
 *
 * **Two DISTINCT generations, never crossed (HAZARD E):**
 * index 6 ([liveGeneration]) and index 9 ([generationForLedgerLookup]) legitimately
 * DIVERGE during a reset transient — this is BY DESIGN, the exact mechanism that
 * closes the false-MISMATCH-on-seek bug. [generationForLedgerLookup] is the ONLY
 * generation any `ledger.lookup(...)` call may pass; [liveGeneration] is the ONLY
 * generation the Kotlin T14 gen-sync sites may read. A future consumer that crosses
 * these two purposes silently reintroduces the bug this gate closes.
 */
@JvmInline
value class NativeIntegritySnapshot(val raw: LongArray) {
    val sourceCrc: Long get() = raw[IDX_SOURCE_CRC]
    val transportCrc: Long get() = raw[IDX_TRANSPORT_CRC]
    val bytesHashed: Long get() = raw[IDX_BYTES_HASHED]
    val chunksHashed: Long get() = raw[IDX_CHUNKS_HASHED]
    val checkpointCrc: Long get() = raw[IDX_CHECKPOINT_CRC]
    val checkpointBytes: Long get() = raw[IDX_CHECKPOINT_BYTES]
    /** The LIVE generation (buf index 6) — the pacing thread's "what generation is
     *  live NOW" signal. Feeds ONLY the Kotlin T14 gen-sync sites. NEVER pass this
     *  to `ledger.lookup` — use [generationForLedgerLookup] instead. */
    val liveGeneration: Int get() = raw[IDX_LIVE_GENERATION].toInt()
    val checkpointLChannelCrc: Long get() = raw[IDX_CHECKPOINT_L_CRC]
    val checkpointRChannelCrc: Long get() = raw[IDX_CHECKPOINT_R_CRC]
    /** The checkpoint SNAPSHOT's own generation (buf index 9),
     *  seqlock-coherent with [checkpointCrc]/[checkpointBytes]/[checkpointLChannelCrc]/
     *  [checkpointRChannelCrc] — all five travel together from ONE checkpoint instant.
     *  This is the ONLY generation any `ledger.lookup(...)` call may pass — using
     *  [liveGeneration] instead reopens the false-MISMATCH-on-seek bug this gate closes. */
    val generationForLedgerLookup: Int get() = raw[IDX_GENERATION_FOR_LEDGER_LOOKUP].toInt()

    companion object {
        const val IDX_SOURCE_CRC = 0
        const val IDX_TRANSPORT_CRC = 1
        const val IDX_BYTES_HASHED = 2
        const val IDX_CHUNKS_HASHED = 3
        const val IDX_CHECKPOINT_CRC = 4
        const val IDX_CHECKPOINT_BYTES = 5
        const val IDX_LIVE_GENERATION = 6
        const val IDX_CHECKPOINT_L_CRC = 7
        const val IDX_CHECKPOINT_R_CRC = 8
        const val IDX_GENERATION_FOR_LEDGER_LOOKUP = 9
        const val ARRAY_LEN = 10
    }
}

/**
 * The mono-dupe structural witness: `channelDupeMatch` derived
 * from the per-channel checkpoint CRCs vs the Kotlin ledger's source CRC. Extracted as
 * a pure function so the index-7/8 → derivation path is unit-testable without a live
 * JNI session. `true` iff both post-gain channel CRCs equal the modeled
 * padded reference; `null` for non-mono-dupe sessions.
 */
fun deriveChannelDupeMatch(
    snapshot: NativeIntegritySnapshot,
    isMonoDupeSession: Boolean,
    entryCrc: Long,
): Boolean? =
    if (isMonoDupeSession) {
        snapshot.checkpointLChannelCrc == entryCrc && snapshot.checkpointRChannelCrc == entryCrc
    } else {
        null
    }

fun deriveIntegrityStatus(
    isMonoDupeSession: Boolean,
    channelDupeMatch: Boolean?,
    dvcEnabled: Boolean,
    sourceCrc: Long,
    checkpointCrc: Long,
): IntegrityStatus =
    if (isMonoDupeSession) {
        when (channelDupeMatch) {
            true -> if (dvcEnabled) IntegrityStatus.ALTERED else IntegrityStatus.VERIFIED
            false -> if (dvcEnabled) IntegrityStatus.ALTERED else IntegrityStatus.MISMATCH
            null -> IntegrityStatus.UNVERIFIABLE
        }
    } else {
        when {
            sourceCrc == checkpointCrc -> IntegrityStatus.VERIFIED
            dvcEnabled -> IntegrityStatus.ALTERED
            else -> IntegrityStatus.MISMATCH
        }
    }
