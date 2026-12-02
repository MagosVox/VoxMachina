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

package com.voxmachinaaudio.player.data.enrichment.revert

import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField

/**
 * [EnrichmentField] <-> native field-code mapping for field-level revert.
 *
 * **Single source of truth for the stable int codes
 * `taglib_native_bridge.cpp`'s `MergeTagBlobs`/`KeyTableForField` expect.**
 * Hand-kept in exact lockstep with that native table — there is no codegen
 * bridging the two, so a drift here silently mismaps a revert-selected
 * field onto the WRONG native key (e.g. selecting ALBUM_ARTIST but the
 * native side merging TITLE instead). The values are a private JNI-call
 * contract only, never persisted to Room (no schema/migration stake) — safe
 * to renumber PROVIDED both sides change together in the same commit, which
 * is exactly why they are pinned EXPLICITLY below rather than derived from
 * [EnrichmentField]'s own Kotlin declaration order (an enum reorder must
 * never silently reshuffle the wire contract).
 */
object FieldRevertCodes {

    /** MUST match `taglib_native_bridge.cpp`'s `kFieldTitle`..`kFieldGenre`
     *  constants (and `KeyTableForField`'s array order) verbatim. Code 11
     *  (`kFieldStyle`) is RETIRED on both sides and stays unassigned. */
    fun codeOf(field: EnrichmentField): Int = when (field) {
        EnrichmentField.TITLE -> 0
        EnrichmentField.ARTIST -> 1
        EnrichmentField.ALBUM -> 2
        EnrichmentField.ALBUM_ARTIST -> 3
        EnrichmentField.YEAR -> 4
        EnrichmentField.DISC -> 5
        EnrichmentField.TRACK -> 6
        EnrichmentField.ART -> 7
        // MUST match taglib_native_bridge.cpp's kFieldLabel/kFieldCatalogNumber/
        // kFieldGenre exactly (that file's own class KDoc on FieldKeyTable
        // documents each field's per-container tag-key mapping). Code 11
        // (kFieldStyle) is retired — deliberately NOT reused for any
        // future field; a retired wire-contract code stays retired.
        EnrichmentField.LABEL -> 8
        EnrichmentField.CATALOG_NUMBER -> 9
        EnrichmentField.GENRE -> 10
        // MUST match taglib_native_bridge.cpp's kFieldIsrc=12/
        // kFieldComposer=13 verbatim. Code 11 (kFieldStyle) stays retired.
        EnrichmentField.ISRC -> 12
        EnrichmentField.COMPOSER -> 13
        // MUST match taglib_native_bridge.cpp's
        // kFieldReleaseDate..kFieldMixer (14-21) exactly. 12=ISRC/13=COMPOSER
        // are already claimed, 11 stays retired. Disc/track totals ("N/T") do NOT
        // get a new code — they extend DISC=5/TRACK=6's own value contract.
        EnrichmentField.RELEASE_DATE -> 14
        EnrichmentField.STYLE -> 15
        EnrichmentField.COUNTRY -> 16
        EnrichmentField.BARCODE -> 17
        EnrichmentField.MEDIA -> 18
        EnrichmentField.PRODUCER -> 19
        EnrichmentField.ENGINEER -> 20
        EnrichmentField.MIXER -> 21
    }

    /** Convenience for [FieldRevertOrchestrator] dispatching a whole
     *  selection set to `TaglibNativeBridge.mergeTagBlobs`'s `IntArray`
     *  parameter in one call. Order is not significant to the native side
     *  (it builds an unordered selection set internally); [Set] iteration
     *  order is preserved here only for deterministic test assertions. */
    fun codesOf(fields: Set<EnrichmentField>): IntArray = fields.map(::codeOf).toIntArray()
}
