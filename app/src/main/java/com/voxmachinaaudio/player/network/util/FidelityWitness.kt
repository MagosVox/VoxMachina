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

package com.voxmachinaaudio.player.network.util

import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict

/**
 * Witness oracle at the shared funnel.
 *
 * A [EgressPolicy]-family sibling oracle: a distinct, named object consulted
 * INLINE at the shared [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open]
 * funnel (mirrors [EgressPolicy.isAdmitted]'s
 * own installed-and-consulted shape), never inlined into that I/O class's own
 * body (layer boundary — the fidelity-adjudication logic lives
 * here, not folded into [com.voxmachinaaudio.player.network.stream.NetworkInputStream]).
 *
 * **No install seam, unlike [EgressPolicy].** [EgressPolicy] installs a
 * DAO-backed oracle because its admission question ("is this authority
 * enrolled") depends on persisted state no caller can supply directly. This
 * object's two questions are answered ENTIRELY from data the caller already
 * holds at the point of the call (the server's own catalog declaration, or
 * the just-received HTTP response header) — a plain pure function needs no
 * installed port. Both are `internal` and stateless; nothing here is
 * `@Volatile` or per-process singleton state.
 *
 * **INV-TRANSCODE-ALWAYS-REFUSED / NO POLICY INPUT.**
 * Neither function below takes a [com.voxmachinaaudio.player.common.FidelityPolicy]
 * parameter — a witnessed transcode is refused unconditionally, under each of the four
 * USB-engine values, `WIDE`/`SOURCE_MATCHING`/`BIT_PERFECT`/`MODULATED_DSD`, alike; the
 * wayward pair (`HERETICAL`/`PENITENT`) does not open its network tracks through these
 * functions: it opens them through the platform decoder, unwitnessed
 * (charter.md, Charter XI rider). Do not add a policy
 * read here.
 *
 * **Two altitudes, one funnel.** Both legs below are hosted at
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open]
 * because both are answerable with data available AT that layer (the
 * caller-supplied declaration, or the just-opened response's own headers).
 * The codec-identity / bit-depth / sample-rate decode-truth witness
 * (`AndroidPlaybackSourceResolver.kt` Steps 6-bis/6-ter) structurally cannot
 * live here — decoder truth is born one layer up, after a decoder has
 * opened the stream — and is a per-render-site concern, deliberately
 * NOT built by this object.
 */
internal object FidelityWitness {

    /**
     * A refused verdict from either leg below — the [advertised] claim and
     * the [observed] contradiction, in the exact shape
     * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected]
     * consumes. This object stays engine-layer-free (mirrors
     * [com.voxmachinaaudio.player.network.stream.StreamOpenOutcome]'s own
     * discipline of never importing `engine.workflow` types) — callers at
     * the engine edge translate a non-null [Refusal] into their own typed
     * reason.
     */
    internal data class Refusal(val advertised: String, val observed: String)

    /**
     * Leg 1 — pre-open declared-transcode refusal.
     *
     * Shared by every consulting call site — the funnel itself, AND
     * [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator.probe]
     * (the orchestrator's own pre-`openNetworkPipeline` short-circuit), which delegates here rather
     * than hand-rolling the same [Refusal] shape a second time, so each reads the
     * identical verdict. [serverDeclaredTranscode]
     * is the server's OWN catalog declaration that a player-profile transcode
     * is configured for this track; when true, this returns a refusal BEFORE
     * any HTTP request is issued by the caller — the caller MUST check this
     * before constructing an OkHttp `Call` for the zero-I/O property to hold
     * (this function performs no I/O itself; it cannot violate the property,
     * only a caller that ignores its non-null result before issuing a request
     * could).
     *
     * **Scope — the HONEST-declaration case only**
     * A server that declares no transcode here but
     * transcodes anyway leaves [serverDeclaredTranscode] false; [headerMimeRefusal]
     * and the resolver's own post-open byte-witness machinery remain the
     * arbiters of that case — this leg never substitutes for them.
     *
     * @param advertisedMimeType The requesting lane's advertised source MIME
     *   (`OneFilePlaybackRequest.mimeType` at every call site), or null.
     *   Rendered into the [Refusal.advertised] field as `"unknown"` when
     *   absent.
     */
    fun declaredTranscodeRefusal(serverDeclaredTranscode: Boolean, advertisedMimeType: String?): Refusal? {
        if (!serverDeclaredTranscode) return null
        return Refusal(
            advertised = advertisedMimeType ?: "unknown",
            observed = "a server-declared transcode profile",
        )
    }

    /**
     * Leg 2 — header-level MIME comparison, the "Step-3-class" half of the
     * existing byte-witness ladder
     * (`AndroidPlaybackSourceResolver.kt` Steps 3/3-bis/4/5) lifted to the
     * shared funnel so all seven `NetworkInputStream.open` sites gain the
     * check for free, not only the resolver's own call. Reuses
     * [TranscodingDetector.compare] (never a re-implementation) and applies
     * the IDENTICAL octet-stream carve the resolver's own Step 3-bis applies
     * ([DownloadFailureReason.isOctetStream]) — a server that ERASED the MIME
     * evidence (observed `application/octet-stream`) is Unverifiable, not
     * Transcoded, because the decode-truth witness
     * is the sole arbiter of that cohort, not this header-only leg. Without
     * this carve, moving the header check to the funnel would manufacture a
     * refusal for the exact cohort that the octet-stream carve leaves out of the header-only refusal —
     * this function preserves that carve exactly, at its wider vantage point.
     *
     * Does NOT decide DSD short-circuiting itself — [TranscodingDetector.compare]
     * already folds any DSD-MIME pair to [TranscodingVerdict.Clean]
     * internally, so this leg inherits that behavior unchanged.
     *
     * @param advertisedMimeType The requesting lane's advertised source MIME,
     *   or null (DLNA/local origins with no catalog MIME, or a lane that has
     *   not threaded one through).
     * @param observedContentType The `Content-Type` header value from the
     *   just-received HTTP response, or null if absent.
     */
    fun headerMimeRefusal(advertisedMimeType: String?, observedContentType: String?): Refusal? {
        val rawVerdict = TranscodingDetector.compare(advertisedMimeType, observedContentType)
        val verdict = if (
            rawVerdict is TranscodingVerdict.Transcoded &&
            DownloadFailureReason.isOctetStream(rawVerdict.observed)
        ) {
            TranscodingVerdict.Unverifiable
        } else {
            rawVerdict
        }
        val transcoded = verdict as? TranscodingVerdict.Transcoded ?: return null
        return Refusal(advertised = transcoded.advertised, observed = transcoded.observed)
    }
}
