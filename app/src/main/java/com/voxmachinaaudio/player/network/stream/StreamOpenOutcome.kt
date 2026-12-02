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

package com.voxmachinaaudio.player.network.stream

/**
 * Outcome of a [NetworkInputStream.open] call.
 *
 * Mirrors the [com.voxmachinaaudio.player.network.content.BrowseOutcome]
 * precedent: every code path is a named sealed variant; silent failure is structurally
 * impossible (`charter.§I.1`).
 *
 * **Variant semantics:**
 * - [Success] — HTTP 2xx; the response body is wrapped in a [NetworkInputStream]
 *   ready for blocking reads.
 * - [AuthRequired] — HTTP 401; the server requires credentials. [realm] is extracted
 *   from the `WWW-Authenticate` header's `realm` parameter, or null if the header
 *   is absent or unparseable.
 * - [Failed] — HTTP 4xx (non-401) or 5xx; [httpCode] and [reason] are populated
 *   from the response.
 * - [NetworkError] — `IOException` or other transport-level failure before any HTTP
 *   response was received. [cause] carries the original exception.
 * - [AuthRejected] — a credential was presented and refused after one
 *   [com.voxmachinaaudio.player.network.credential.CredentialProvider.onAuthRejected]
 *   refresh-and-retry cycle.
 *   It is a DISTINCT sealed variant from [NetworkError] — an auth FACT (a credential
 *   was presented and refused) is not a transport failure, and folding it into
 *   [NetworkError] lets consumers silently misreport it as "connection lost."
 *   Kotlin's sealed-class exhaustiveness forces an ELSE-LESS `when` over this type to
 *   handle this variant explicitly — a stronger guard than a runtime cause-type check,
 *   which silently passes on an unhandled case. Stated plainly:
 *   this is NOT an absolute compile-time guarantee
 *   for every consumer — a `when` that carries its own `else` branch (e.g. the Subsonic
 *   download-witness sink) still compiles and can absorb this variant silently into the
 *   `else` arm without the compiler forcing anything. The guard is real only where the
 *   consumer's own `when` is written exhaustively (no `else`); it is a discipline the
 *   sealed type ENABLES, not one it can enforce on every call site.
 * - [TranscodingRefused] — the shared [com.voxmachinaaudio.player.network.util.FidelityWitness]
 *   oracle witnessed a server-side transform (declared pre-open, or a header-level MIME
 *   contradiction post-open) and refused it.
 */
internal sealed class StreamOpenOutcome {

    /** HTTP 2xx — stream is open and ready for reading. */
    data class Success(val stream: NetworkInputStream) : StreamOpenOutcome()

    /**
     * HTTP 401 — server requires authentication.
     *
     * @param realm Value of the `realm` parameter from `WWW-Authenticate`, or null.
     */
    data class AuthRequired(val realm: String?) : StreamOpenOutcome()

    /**
     * HTTP 4xx (non-401) or 5xx — server returned an error status.
     *
     * @param httpCode The HTTP response code.
     * @param reason The response message (e.g. "Not Found") or body excerpt.
     */
    data class Failed(val httpCode: Int, val reason: String) : StreamOpenOutcome()

    /**
     * Transport-level failure — no HTTP response was received.
     *
     * @param cause The originating [java.io.IOException] or other throwable.
     */
    data class NetworkError(val cause: Throwable) : StreamOpenOutcome()

    /**
     * A credential was presented and STILL rejected after one refresh-and-retry
     * cycle — [NetworkInputStream.StreamAuthRejectedException] carries the
     * detail. See this class's own KDoc
     * "Variant semantics" entry for why this must never fold into [NetworkError].
     *
     * @param httpCode The rejecting HTTP status from the retry response — 401
     *   or 403 (the only two codes the auth-retry gate rejects on).
     *   Threaded so [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkAuthRejected]
     *   can differentiate 401 (re-enter credentials) from 403 (permission,
     *   not credentials) copy.
     * @param cause The originating [NetworkInputStream.StreamAuthRejectedException].
     */
    data class AuthRejected(
        val httpCode: Int,
        val cause: NetworkInputStream.StreamAuthRejectedException,
    ) : StreamOpenOutcome()

    /**
     * A witnessed server-side transform was refused — either
     * [com.voxmachinaaudio.player.network.util.FidelityWitness] Leg 1
     * (pre-open, the server's own catalog declared a transcode profile, zero
     * HTTP I/O) or Leg 2 (post-open, the observed `Content-Type` header
     * contradicts the advertised source MIME).
     * Never carries a [com.voxmachinaaudio.player.common.FidelityPolicy]
     * input — the refusal is unconditional.
     *
     * Callers translate this into their own typed reason — mirrors every
     * other variant here, none of which import an `engine.workflow` type
     * either (e.g. [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected]
     * at the resolver call site).
     *
     * @param advertised The advertised/declared source format description.
     * @param observed The contradicting evidence — see
     *   [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.TranscodingRejected]'s
     *   own KDoc for the full value-class enumeration.
     */
    data class TranscodingRefused(val advertised: String, val observed: String) : StreamOpenOutcome()
}
