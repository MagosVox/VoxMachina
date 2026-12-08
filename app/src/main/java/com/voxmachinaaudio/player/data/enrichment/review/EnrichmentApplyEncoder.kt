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

package com.voxmachinaaudio.player.data.enrichment.review

import android.util.Log
import com.voxmachinaaudio.player.audio.tagworker.TaglibNativeBridge
import com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes

/**
 * The forward-apply tag-encoding seam.
 *
 * The Accept action needs
 * to turn a handful of *fetched string values* ([EnrichmentField] -> the
 * value the pipeline resolved) into a complete, valid, container-format tag
 * blob it can hand to
 * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.writeBack]
 * as a [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest.fieldMergeSpec]
 * "donor" blob — the exact shape a field-level REVERT already dispatches
 * ([com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]:
 * `backupBlob` = the row's own immutable original, selected fields merged
 * from it onto a fresh capture of current). The SAME
 * `fieldMergeSpec` contract serves the opposite direction (donor = freshly
 * ENCODED fetched values, not the stored backup) with zero change to
 * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]
 * itself, which never cares whether `fieldMergeSpec.backupBlob` is a stored
 * backup or a freshly-built donor.
 *
 * **How the blob is built:** [TaglibNativeBridge.synthesizeDonorBlob] — a
 * native `:tagworker`-adjacent (but in-process, see its own KDoc for why)
 * JNI entry point that builds a MINIMAL, [TaglibNativeBridge.mergeTagBlobs]-
 * consumable blob straight from a `fieldCode -> UTF-8 value` map, via
 * TagLib's own public frame/item construction+render API. [Real.encode]
 * below is the ONE production caller.
 *
 * **ART is a REAL carry, routed by the accept-flow's OWN
 * per-file carrier decision — NOT decided here.** [EnrichmentField.ART] (an
 * embedded picture) is IMAGE BYTES, not a display string, so it cannot travel
 * through [values]' `EnrichmentField -> String` shape at all — [art] is a
 * SEPARATE, optional parameter carrying the real fetched bytes
 * (full-resolution, re-fetched at accept, or its 1200px archive derivative when
 * the original would put the pictures over the embedded budget — never the 512px display-cache
 * copy). [values] MAY still carry a placeholder string entry for
 * [EnrichmentField.ART] (the caller's own `fetchedByField` map already does,
 * building it uniformly with every other field — see
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]'s
 * "ONE-source builder" note) — that entry's STRING VALUE is never read by
 * this encoder; only its PRESENCE as a key decides whether [art] is required.
 * This mirrors [TaglibNativeBridge.synthesizeDonorBlob]'s own native contract
 * verbatim (`kFieldArt`'s corresponding `values` entry is "kept only to
 * preserve the size invariant… IGNORED").
 *
 * A caller deciding the target file has NO embedded picture (the
 * [com.voxmachinaaudio.player.data.enrichment.writeback.ArtCarrierDetector.ArtCarrier.Sidecar]
 * case) never includes [EnrichmentField.ART] in [values]/[art] at all — that
 * leg is [com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort]'s
 * own separate SAF write, entirely outside this encoder/the tag-write path.
 *
 * **Whole-picture-section replacement.**
 * For every non-ID3v2 [TaglibTagKind] (Xiph/MP4/APE),
 * [TaglibNativeBridge.synthesizeDonorBlob]'s donor carries EXACTLY ONE
 * picture (the fetched front cover); [TaglibNativeBridge.mergeTagBlobs]'s
 * own `selectArt` relay then REPLACES the
 * target's ENTIRE picture SECTION with that donor's — not merges into it.
 * **Consequence, stated plainly: accepting fetched cover art DROPS any
 * pre-existing back-cover/booklet/other embedded pictures the file carried**
 * (ID3v2 differs slightly — [TaglibNativeBridge.mergeTagBlobs]'s `MergeId3v2`
 * splices OUT every `APIC`-prefixed frame from current and splices IN every
 * `APIC` frame from the donor; since the donor carries exactly one, the
 * net effect is identical: every pre-existing picture, of any type, is
 * replaced by the one fetched front cover). **Accepted behavior:**
 * the fetched front cover is authoritative for what a
 * listener actually cares about (the ONE cover shown in the library/player),
 * and cover art is a leading feature; a multi-picture-preserving merge would be real, separate,
 * NON-TRIVIAL native work (a genuine picture-level merge by `pictureType`,
 * not built) that no field evidence has asked for. Stated here rather than
 * silently inherited — a listener whose file carries a back-cover or
 * booklet scan loses it on ANY accepted ART fill/conflict, embedded carrier.
 * The SIDECAR carrier never touches embedded pictures at all (by definition —
 * the file had none), so this loss is exclusively an EMBEDDED-carrier
 * concern.
 */
fun interface EnrichmentApplyEncoder {
    /**
     * Encodes [values] (already-resolved display strings, one per accepted
     * TEXT [EnrichmentField]; a `null` value is never passed — callers only
     * include fields they are actually applying) into a fresh, minimal,
     * container-format tag blob suitable as a
     * [com.voxmachinaaudio.player.data.enrichment.writeback.FieldMergeSpec.backupBlob]
     * donor for the TARGET file's own format. Returns `null` if encoding
     * could not be performed — the caller MUST treat `null` as a hard,
     * non-retryable failure and never dispatch a write with a
     * fabricated/empty blob.
     *
     * [mimeType] is the target file's own MIME (e.g. `song.mimeType`) —
     * resolves which container-format encoding to synthesize
     * ([TaglibTagKind.forMimeType]); an unrecognized MIME fails closed
     * (`null`), same as every other refusal this function can return.
     *
     * [art] — the real fetched picture bytes + MIME, required
     * (non-null, non-empty on both fields) IFF [EnrichmentField.ART] is a key
     * in [values] (interface KDoc). `null`/absent when ART was not selected
     * for this dispatch — the ordinary TEXT-only shape.
     */
    suspend fun encode(
        mimeType: String,
        values: Map<EnrichmentField, String>,
        art: ArtPayload?,
    ): ByteArray?

    /** The real, fetched (full-resolution, or its 1200px archive derivative when
     *  the original would put the pictures over the embedded budget) picture [bytes] +
     *  [mimeType] — [EnrichmentApplyEncoder.encode]'s ART carry. */
    data class ArtPayload(val bytes: ByteArray, val mimeType: String) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ArtPayload) return false
            return bytes.contentEquals(other.bytes) && mimeType == other.mimeType
        }
        override fun hashCode(): Int = 31 * bytes.contentHashCode() + mimeType.hashCode()
    }

    /**
     * N-picture sibling of [encode],
     * embedding a coherent front+back PAIR via the widened native
     * [TaglibNativeBridge.synthesizeDonorBlobWithPictures] primitive.
     * [pictures] is EVERY picture the donor should carry, in WRITE order —
     * `pictures[0]` MUST be the front cover
     * ([TaglibNativeBridge.ART_TYPE_FRONT_COVER], mirroring that function's
     * own front-first requirement).
     *
     * **Default implementation — front-only degrade, kept SO THIS INTERFACE
     * STAYS A `fun interface`.** A `fun interface` may declare additional
     * members only if every one but [encode] carries a default body — every
     * existing construction site (every SAM-lambda `EnrichmentApplyEncoder
     * { mime, values, art -> ... }` across the test suite) therefore keeps
     * compiling unchanged, implementing ONLY [encode]; this default routes
     * through it using [pictures]' own first entry (dropping any back cover,
     * i.e. behaving exactly like a front-only [encode] call) — never a
     * silent front+back write for a caller/fake that never opted in. [Real]
     * below overrides this with the genuine N-picture native call; a test
     * double that needs to observe/drive the back-cover leg must implement
     * this interface with an explicit class/object override (a bare SAM
     * lambda cannot — Kotlin only SAM-converts the ONE abstract member,
     * [encode]).
     */
    suspend fun encodeWithPictures(
        mimeType: String,
        values: Map<EnrichmentField, String>,
        pictures: List<TaglibNativeBridge.ArtPicture>,
    ): ByteArray? {
        val front = pictures.firstOrNull()
        return encode(mimeType, values, front?.let { ArtPayload(it.bytes, it.mimeType) })
    }

    /**
     * Production implementation — native `SynthesizeDonorBlob` primitive.
     * Fails closed (`null`) on: an empty [values] map (nothing to encode — a
     * caller-contract guard mirroring [TaglibNativeBridge.synthesizeDonorBlob]'s
     * own empty-input tolerance, but there is no reason a real caller ever
     * reaches this with zero fields — every dispatch site already checks
     * `fields.isEmpty()` before calling); [EnrichmentField.ART] present in
     * [values] with [art] `null` or carrying empty bytes/mimeType ("ART
     * selected but no bytes supplied" is a caller-contract violation, never
     * silently downgraded — mirrors the native primitive's own refusal); an
     * unrecognized [mimeType] ([TaglibTagKind.forMimeType] returning `null`);
     * or the native call itself failing (see
     * [TaglibNativeBridge.synthesizeDonorBlob]'s own failure enumeration).
     */
    object Real : EnrichmentApplyEncoder {
        private const val TAG = "EnrichmentApplyEncoder"

        override suspend fun encode(
            mimeType: String,
            values: Map<EnrichmentField, String>,
            art: ArtPayload?,
        ): ByteArray? {
            if (values.isEmpty()) return null
            val artRequested = EnrichmentField.ART in values.keys
            if (artRequested && (art == null || art.bytes.isEmpty() || art.mimeType.isEmpty())) {
                Log.w(TAG, "encode: ART requested but no (or empty) art payload supplied — " +
                    "refusing rather than writing a fabricated/empty picture")
                return null
            }
            val tagKind = TaglibTagKind.forMimeType(mimeType)
            if (tagKind == null) {
                Log.w(TAG, "encode: no TagKind mapping for mimeType \"$mimeType\" — refusing")
                return null
            }

            // ONE-source builder: fieldCodes
            // and values are built from the SAME `values.entries` iteration —
            // ART's placeholder entry (when present) rides through this exact
            // loop like every other field, never a second, separately-appended
            // array slot that could desync from the primary one.
            val entries = values.entries.toList()
            val fieldCodes = IntArray(entries.size) { FieldRevertCodes.codeOf(entries[it].key) }
            val valueBytes = Array(entries.size) { entries[it].value.toByteArray(Charsets.UTF_8) }

            return TaglibNativeBridge.synthesizeDonorBlob(
                tagKind = tagKind,
                fieldCodes = fieldCodes,
                values = valueBytes,
                artBytes = art?.bytes ?: ByteArray(0),
                artMime = art?.mimeType?.toByteArray(Charsets.UTF_8) ?: ByteArray(0),
            )
        }

        /**
         * The genuine N-picture production
         * override. Same refusal discipline as [encode] (empty [values],
         * unrecognized [mimeType]), plus [pictures]-specific guards: ART
         * requested with an empty [pictures] list refuses (mirrors [encode]'s
         * own "ART selected but no art payload" refusal); a non-empty
         * [pictures] whose first entry is not the front cover refuses rather
         * than let the native call's own `artEntries[0] != front` rejection
         * be the only backstop (fail fast, honest log line naming which side
         * refused).
         */
        override suspend fun encodeWithPictures(
            mimeType: String,
            values: Map<EnrichmentField, String>,
            pictures: List<TaglibNativeBridge.ArtPicture>,
        ): ByteArray? {
            if (values.isEmpty()) return null
            val artRequested = EnrichmentField.ART in values.keys
            if (artRequested && pictures.isEmpty()) {
                Log.w(TAG, "encodeWithPictures: ART requested but no pictures supplied — " +
                    "refusing rather than writing a fabricated/empty picture")
                return null
            }
            if (pictures.isNotEmpty() && pictures[0].typeCode != TaglibNativeBridge.ART_TYPE_FRONT_COVER) {
                Log.w(TAG, "encodeWithPictures: pictures[0] (typeCode=${pictures[0].typeCode}) is not " +
                    "the front cover — refusing rather than risk a mis-ordered MP4 positional write")
                return null
            }
            val tagKind = TaglibTagKind.forMimeType(mimeType)
            if (tagKind == null) {
                Log.w(TAG, "encodeWithPictures: no TagKind mapping for mimeType \"$mimeType\" — refusing")
                return null
            }

            val entries = values.entries.toList()
            val fieldCodes = IntArray(entries.size) { FieldRevertCodes.codeOf(entries[it].key) }
            val valueBytes = Array(entries.size) { entries[it].value.toByteArray(Charsets.UTF_8) }

            return TaglibNativeBridge.synthesizeDonorBlobWithPictures(
                tagKind = tagKind,
                fieldCodes = fieldCodes,
                values = valueBytes,
                pictures = pictures,
            )
        }
    }
}
