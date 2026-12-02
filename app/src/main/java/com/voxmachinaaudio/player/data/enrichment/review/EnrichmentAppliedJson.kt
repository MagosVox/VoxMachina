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

import com.voxmachinaaudio.player.data.enrichment.EnrichmentProvenance
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import org.json.JSONObject

/**
 * Builds `appliedFieldsJson` — the forward-apply producer of this JSON shape.
 * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator]'s
 * class KDoc names the convention this MUST follow: "a flat JSON object
 * keyed by `EnrichmentField.name` lowercased... whatever builds the
 * forward-apply JSON MUST use this exact convention, or
 * `pruneJsonKeys` silently prunes nothing" — [pruneJsonKeys]
 * ([FieldRevertOrchestrator]) and history/revert readback both depend on
 * this key shape. **[fields] MUST already be `EnrichmentField.name.lowercase()`
 * — enforced by construction here, not by the caller.**
 */
fun buildAppliedFieldsJson(fields: Map<EnrichmentField, String>): String? {
    if (fields.isEmpty()) return null
    val obj = JSONObject()
    for ((field, value) in fields) obj.put(field.name.lowercase(), value)
    return obj.toString()
}

/** Same key convention as [buildAppliedFieldsJson] — every accepted field
 *  is stamped [provenance] (default [EnrichmentProvenance.FETCHED_MUSICBRAINZ] —
 *  the `fetched*` columns are ALL resolved from a MusicBrainz/
 *  Cover-Art-Archive response —
 *  [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.fetchedTitle]
 *  class KDoc). No AcoustID-pipeline accepted field is ever
 *  [EnrichmentProvenance.FETCHED_ACOUSTID] — AcoustID resolves the
 *  fingerprint match, not a display field.
 *
 *  **[provenance] is overridable.** Discogs' own accept dispatch
 *  ([com.voxmachinaaudio.player.ui.viewmodel.DiscogsReviewViewModel.accept])
 *  passes [EnrichmentProvenance.FETCHED_DISCOGS]; every
 *  AcoustID call site omits the parameter and gets the default. */
fun buildAppliedProvenanceJson(fields: Set<EnrichmentField>, provenance: EnrichmentProvenance = EnrichmentProvenance.FETCHED_MUSICBRAINZ): String? {
    if (fields.isEmpty()) return null
    val obj = JSONObject()
    for (field in fields) obj.put(field.name.lowercase(), provenance.name)
    return obj.toString()
}

/**
 * Merges [update] ONTO [existing] (union of keys; [update] wins on
 * collision).
 *
 * **Why a merge.** [TagWriteBackOrchestrator.writeBack]'s own
 * `rebind()` step does a WHOLESALE `REPLACE` of `appliedFieldsJson`/
 * `appliedProvenanceJson` with whatever [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest]
 * it is handed (by design — it does not interpret the JSON, class KDoc on
 * [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackRequest]).
 * Building the request's JSON from ONLY the current dispatch's accepted
 * fields would mean a SECOND accept on the same song (e.g. ALBUM_ARTIST today,
 * TITLE tomorrow) silently REPLACED the tracked JSON rather than adding to
 * it, dropping ALBUM_ARTIST's own key from `appliedFieldsJson` even though
 * the file's tag still carries the correctly-applied value. The on-disk
 * tag would never be wrong — only the tracked history/revert-reachability of
 * the EARLIER field would decay. This is the forward-apply mirror of
 * [com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertOrchestrator.pruneJsonKeys]
 * on the REVERT side.
 *
 * **Fail-safe on an unparseable [existing] value.** An unparseable existing
 * JSON is itself a pre-existing data-integrity anomaly this function does
 * not try to repair — it is dropped (treated as absent) rather than
 * propagated, so [update]'s own well-formed keys still land cleanly. Mirrors
 * [FieldRevertOrchestrator.pruneJsonKeys]'s own "fails safe... rather than
 * pretending pruning succeeded" posture.
 */
fun mergeAppliedJson(existing: String?, update: String?): String? {
    if (update.isNullOrBlank()) return existing
    val merged = if (existing.isNullOrBlank()) {
        JSONObject()
    } else {
        try {
            JSONObject(existing)
        } catch (e: org.json.JSONException) {
            JSONObject()
        }
    }
    val updateObj = JSONObject(update)
    val keys = updateObj.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        merged.put(key, updateObj.get(key))
    }
    return if (merged.length() == 0) null else merged.toString()
}
