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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.content.ContentResolver
import android.net.Uri
import android.util.Log

/**
 * Demux-payload-checksum audio witness.
 *
 * Confirms a tag write touched ONLY metadata: the pre-write ORIGINAL's
 * demuxed audio-packet-payload checksum must equal the post-write TEMP's,
 * using the fielded FFmpeg/FLAC demuxer — NOT taglib. Taglib is the
 * untrusted-parse surface isolated into `:tagworker`;
 * re-using it here for the witness would reintroduce, in-process, on every
 * single write, exactly the hazard process isolation exists to contain.
 *
 * A byte-compare of the whole file is INVALID — containers legitimately
 * reflow on a tag rewrite (Ogg page-CRC recompute, MP4 `stco`/`co64` offset
 * shift when the moov atom grows/shrinks). Only the audio PAYLOAD (the
 * demuxed packet bytes, pre-decode) is invariant across a metadata-only
 * write; the checksum must be computed over that, never the container bytes.
 *
 * **Both checksums are computed at step 5.** [TagWriteBackOrchestrator]
 * computes BOTH the original's and the
 * temp's checksums at step 5, after the temp write lands, rather than
 * capturing the original's before the write and holding it. These are
 * functionally equivalent: the ORIGINAL is provably untouched between step 2
 * (capture) and step 6 (swap) — [SafDocumentWritePort.createAndCopy] only
 * ever READS the original (to seed the temp's copy), [SafDocumentWritePort.swap]
 * only ever DELETES it wholesale, never opens it for write — so its
 * checksum is the same value whenever computed in that window. Computing
 * both sides at step 5 avoids holding a checksum value across steps 3/4 for
 * no benefit.
 *
 * **[Real] wiring.** [Real]
 * is backed by [FfmpegPayloadWitnessBridge]'s
 * `nativeChecksumFromFd` — a standalone, decode-free "checksum this
 * document's audio payload" JNI entry point on the SAME `voxmachina_ffmpeg`
 * .so [com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge]
 * already loads (see `ffmpeg_payload_witness.cpp`'s own header for the
 * demux-loop design and the fd-open idiom it mirrors). [checksumOf] opens
 * [documentUri] read-only via the injected [ContentResolver], detaches the
 * fd (jni.fd1-4), and hands it to the bridge; a `null` bridge result
 * (unopenable fd, undemuxable container, no audio stream, native lib
 * unavailable) propagates as `null` here, which [verify] maps to
 * [Verdict.Unavailable] — never a fabricated [Verdict.Equal].
 * [TagWriteBackOrchestrator]'s own tests still exercise the
 * [Verdict.Equal]/[Verdict.Unequal]/[Verdict.Unavailable] branches via a
 * test fake (no JVM-side FFmpeg .so to load under Robolectric/JUnit); the
 * on-device gtest at `app/src/main/cpp/test/ffmpeg_witness_tests.cpp`
 * proves the native core directly (stable-across-tag-rewrite / differs-on-
 * corruption / fails-on-undemuxable).
 *
 * **[Verdict.Unavailable] vs [Verdict.Unequal].**
 * Deliberately distinct outcomes — see [WriteBackOutcome.WitnessUnavailable]
 * vs [WriteBackOutcome.AbortedWitnessFailed]. Reporting [Verdict.Unavailable]
 * as an ordinary [WriteBackOutcome.AbortedWitnessFailed] would drown out the
 * one signal that actually matters: a GENUINE post-write corruption
 * catch, where the witness ran and the checksums differed. Both outcomes
 * are fail-closed identically (neither lets the write count), but they are
 * distinguishable for observability.
 */
interface AudioPayloadWitness {

    sealed class Verdict {
        /** Both sides produced a checksum and they matched — the write
         *  touched metadata only. */
        data object Equal : Verdict()

        /** Both sides produced a checksum and they DIFFERED — a genuine
         *  post-write corruption catch. MUST be treated as a witness
         *  FAILURE ([WriteBackOutcome.AbortedWitnessFailed]). */
        data object Unequal : Verdict()

    /** A checksum could not be computed on one or both sides (parse
         *  failure, unopenable fd, no audio stream, native lib unavailable).
         *  MUST be treated as a witness failure too
         *  ([WriteBackOutcome.WitnessUnavailable]) — never as a pass — but
         *  is a DISTINCT outcome from [Unequal] (see the interface KDoc):
         *  "could not verify" is not "verified corrupt." */
        data object Unavailable : Verdict()
    }

    /**
     * Computes a demux-payload checksum for the audio at [documentUri], or
     * `null` if it could not be computed (unopenable fd, undemuxable
     * container, no audio stream, native lib unavailable — see [Real]'s
     * own KDoc for the full failure enumeration).
     */
    suspend fun checksumOf(documentUri: Uri): String?

    /**
     * Compares [originalUri]'s and [tempUri]'s demux-payload checksums —
     * see [Verdict] for the three-way outcome. A `null` checksum on either
     * side reports [Verdict.Unavailable], never [Verdict.Equal]
     * (absence of proof is not proof of absence-of-harm).
     */
    suspend fun verify(originalUri: Uri, tempUri: Uri): Verdict {
        val original = checksumOf(originalUri) ?: return Verdict.Unavailable
        val temp = checksumOf(tempUri) ?: return Verdict.Unavailable
        return if (original == temp) Verdict.Equal else Verdict.Unequal
    }

    /**
     * FFmpeg-backed production witness — see interface KDoc.
     * Opens [documentUri] read-only via [resolver], detaches the fd (jni.fd1-4),
     * and hands it to [FfmpegPayloadWitnessBridge.checksumFromFd]. Any
     * failure at any step (open failure, detach failure, native checksum
     * failure) reports `null` — never a fabricated value.
     *
     * The checksum is rendered as its unsigned hex string (16 hex digits,
     * zero-padded) purely as a stable, human-inspectable [String] form for
     * [Verdict]'s equality check and for logging; the underlying value is
     * the native 64-bit FNV-1a accumulator, not itself meaningful outside
     * this comparison.
     */
    class Real(private val resolver: ContentResolver) : AudioPayloadWitness {
        override suspend fun checksumOf(documentUri: Uri): String? {
            val pfd = runCatching {
                resolver.openFileDescriptor(documentUri, "r")
            }.getOrNull() ?: return null

            // Detach BEFORE the native call (jni.fd1): once detached, this
            // ParcelFileDescriptor wrapper no longer owns the underlying fd,
            // so its own close path cannot race the native owner.
            val fd = runCatching { pfd.detachFd() }.getOrNull()
            if (fd == null) {
                // Detach itself failed — the wrapper still owns the fd here;
                // closing it is the correct (non-native) cleanup, not a
                // jni.fd reclaim (native was never reached).
                runCatching { pfd.close() }
                Log.e(TAG, "checksumOf: detachFd failed for $documentUri")
                return null
            }

            val checksum = FfmpegPayloadWitnessBridge.checksumFromFd(fd) ?: run {
                Log.w(
                    TAG,
                    "checksumOf: native checksum unavailable for $documentUri " +
                        "(${FfmpegPayloadWitnessBridge.lastError()})",
                )
                return null
            }
            return checksum.toULong().toString(16).padStart(16, '0')
        }

        companion object {
            private const val TAG = "AudioPayloadWitness"
        }
    }
}
