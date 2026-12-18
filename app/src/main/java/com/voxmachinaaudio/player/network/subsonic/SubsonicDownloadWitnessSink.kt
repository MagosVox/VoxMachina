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

package com.voxmachinaaudio.player.network.subsonic

import android.content.Context
import android.util.Log
import com.voxmachinaaudio.player.VoxMachinaApplication
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The reactive witness sink for the raw-fetch fallback: a Navidrome (or similarly
 * configured) server with
 * `EnableDownloads=false` refuses `download.view`, and this sink persists
 * that verdict so [SubsonicLibrarySource] can fall back to
 * `stream.view?format=raw` for every subsequent track on that server without
 * re-paying the doomed probe.
 *
 * **Mirrors [com.voxmachinaaudio.player.network.stream.dossierRangeWitnessSink]** — same shape: a
 * `fun interface` sink, a synchronous call whose actual [ServerEndpointDossierDao.recordWitness]
 * Room write is handed to the caller's own [CoroutineScope] via [kotlinx.coroutines.launch],
 * so [SubsonicDownloadWitnessSink.onDownloadCapabilityWitness] itself never
 * blocks or performs I/O on its caller's thread. Unlike the Range-witness
 * sibling, the OBSERVATION POINT this sink is fired from lives OUTSIDE
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStream] entirely
 * (the fork does NOT live in `NetworkInputStream`)
 * — see [isDownloadsDisabledFailure]'s own KDoc for the adjudication this
 * file performs at each `NetworkInputStream.open(...)` call site instead.
 */
internal fun interface SubsonicDownloadWitnessSink {
    /**
     * Called synchronously with a witnessed verdict. `downloadsEnabled` is
     * ALWAYS `false` in production — there is no positive-confirmation path
     * (see [com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity]'s
     * own KDoc: "verdict starts
     * unknown, primary unchanged" is satisfied by row ABSENCE, not by an
     * explicit `true` witness). The parameter still carries the boolean
     * shape (rather than being a bare no-arg "witnessed disabled" callback)
     * to mirror [com.voxmachinaaudio.player.network.stream.NetworkInputStream.RangeWitnessSink]'s
     * own two-argument shape exactly, and to leave the door open for a
     * future change to wire a genuine positive witness without reshaping this
     * interface. MUST NOT block or perform I/O on the calling thread.
     */
    fun onDownloadCapabilityWitness(downloadsEnabled: Boolean, attestationSource: AttestationSource)
}

/**
 * Production factory for [SubsonicDownloadWitnessSink] — mirrors
 * [com.voxmachinaaudio.player.network.stream.dossierRangeWitnessSink]'s
 * own factory shape (constructor-injected [dao]/[scope], an injectable
 * [clock] for tests, production default the real wall clock).
 *
 * `serverVersionOrBuild` is deliberately NOT threaded here (unlike the Range
 * sink) — the `(serverId, "subsonic-download")` row carries no version
 * signal this mechanism needs; a future change that wants one can
 * add it the same way [com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity.negotiatedScheme]
 * was added to the SAME shared row shape, without reshaping this factory.
 */
internal fun subsonicDownloadWitnessSink(
    dao: ServerEndpointDossierDao,
    scope: CoroutineScope,
    serverId: String,
    clock: () -> Long = System::currentTimeMillis,
): SubsonicDownloadWitnessSink =
    SubsonicDownloadWitnessSink { downloadsEnabled, attestationSource ->
        scope.launch {
            dao.recordWitness(
                serverId = serverId,
                lane = ServerLane.SUBSONIC,
                endpointClass = SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD,
                serverVersionOrBuild = null,
                rangeSupported = downloadsEnabled,
                attestationSource = attestationSource,
                attestedAtMs = clock(),
            )
        }
    }

/**
 * Pure adjudicator — the typed-failure table: does
 * [outcome], observed for a request against [url], constitute a witnessed
 * "this server's `download.view` does not deliver media" verdict?
 *
 * **Field-evidenced adjudication (source-verified against
 * `navidrome/navidrome@master`
 * `server/subsonic/stream.go` + `server/subsonic/responses/errors.go` +
 * `server/subsonic/api.go`).** A Navidrome server with
 * `EnableDownloads=false` does NOT answer `download.view` with a plain HTTP
 * 4xx. It answers **HTTP 200** carrying a Subsonic protocol envelope
 * (`error.code=50`, `ErrorAuthorizationFail` — this app's
 * [SubsonicErrorCode.NOT_AUTHORIZED]) serialized as `Content-Type:
 * application/xml` by default (this class's own `buildDownloadUrl` never
 * sends `f=json`, so Navidrome's `sendResponseWithStatus` default-format
 * branch fires). [com.voxmachinaaudio.player.network.stream.NetworkInputStream]
 * never parses response bodies, so it cannot see `error.code=50` directly —
 * but it DOES compare the response's `Content-Type` header against the
 * caller's advertised MIME ([com.voxmachinaaudio.player.network.util.FidelityWitness]
 * Leg 2, "Fidelity witness" — every `NetworkInputStream.open` call site
 * threads `advertisedMimeType`), and `application/xml` against an advertised
 * audio-family MIME (e.g. `audio/flac`) is an unambiguous mismatch — [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.compare]
 * classifies it [com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict.Transcoded]
 * (no DSD short-circuit, no octet-stream carve — `application/xml` is
 * neither), so `NetworkInputStream.open` returns
 * [StreamOpenOutcome.TranscodingRefused], NOT [StreamOpenOutcome.Failed]/[StreamOpenOutcome.NetworkError].
 *
 * **Adjudicated outcome set.** The set below follows the VERIFIED wire behavior (an
 * HTTP 200 protocol envelope), not only a typed `StreamOpenOutcome.Failed`/`NetworkError`
 * observation; transport-level `NetworkError` is never adjudicated.
 *
 * **Typed set (all three require [url] to be a `download.view` build —
 * [SubsonicApiClient.isDownloadUrl]):**
 * 1. [StreamOpenOutcome.Failed] with `httpCode == 403` — the conservative
 *    "some OTHER server/proxy answers a plain HTTP refusal" case;
 *    no Navidrome-class server does this today, but the
 *    detection costs nothing to include and this endpoint class's spec
 *    prose never rules it out for every implementation.
 * 2. [StreamOpenOutcome.TranscodingRefused] whose `observed` Content-Type is
 *    envelope-shaped (`application/xml`, `text/xml`, or `application/json` —
 *    case-insensitively, parameter-stripped) rather than any audio family —
 *    the VERIFIED Navidrome shape. `download.view` never legitimately
 *    answers a protocol envelope on success; ANY such response is
 *    conclusive proof this endpoint is not delivering media for this
 *    server, regardless of the underlying Subsonic error code.
 * 3. [StreamOpenOutcome.Success] whose [NetworkInputStream.observedContentType]
 *    is envelope-shaped (the DSD cohort).
 *    [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.compare]'s
 *    own DSD-family short-circuit returns
 *    [com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict.Clean]
 *    for ANY DSD-advertised comparison regardless of the observed side, so a
 *    downloads-disabled server's envelope answer on a DSD-advertised track
 *    NEVER reaches arm 2 above — [NetworkInputStream.open] returns `Success`
 *    for that cohort, carrying the envelope Content-Type on the stream it
 *    wraps rather than refusing it. `download.view` never legitimately
 *    answers ANY protocol envelope on a 2xx open either — arm 3 applies the
 *    identical envelope-shape test arm 2 already uses, just against the
 *    Content-Type [NetworkInputStream] already captured at open time (no new
 *    I/O, no additive field: [StreamOpenOutcome.Success] already exposes it
 *    via its wrapped `stream`). Bounded the same way arm 2 is bounded:
 *    both `isDownloadUrl(url)` AND an envelope-shaped Content-Type
 *    are required, the same false-positive class as arm 2, no new ambiguity.
 *
 * **Never [StreamOpenOutcome.NetworkError]**
 * — a transport failure (DNS hiccup, connection reset) is
 * network weather, not an endpoint-rejection class, and must never be
 * conflated with a genuine downloads-disabled verdict. **Nor
 * [StreamOpenOutcome.AuthRequired]** — a 401 is an authentication signal (the
 * server is asking for credentials, not refusing a downloads-disabled
 * endpoint), and conflating the two would misclassify a lawful re-auth
 * prompt as a permanent server-wide downloads verdict. **Nor
 * [StreamOpenOutcome.AuthRejected]** — a
 * credential was presented and refused after one refresh-and-retry cycle,
 * an auth FACT distinct from a downloads-disabled policy refusal; folding it
 * into this verdict would misreport a credential problem as a server-wide
 * downloads-disabled state. All three (`NetworkError`, `AuthRequired`,
 * `AuthRejected`) — the sealed type's non-enumerated remainder — fall to
 * this function's `when`'s `else -> false`, the same conservative verdict.
 *
 * **Named residual for the bench.** [NetworkInputStream.open]
 * never parses the envelope body, so this adjudicator cannot distinguish
 * Navidrome's `error.code=50` ("downloads disabled") from any OTHER Subsonic
 * API error that also answers as a protocol envelope on `download.view`
 * (e.g. a stale/invalid track id → `error.code=70`, `DATA_NOT_FOUND`). A
 * single bad-id track on an otherwise downloads-enabled server would
 * therefore wrongly persist a server-wide "assume downloads disabled"
 * verdict. This is an ACCEPTED, bounded residual, not a fidelity defect:
 * the fallback it triggers (`stream.view?format=raw`) is itself a lawful,
 * fully byte-witnessed fetch — the worst case is an unnecessarily
 * pessimistic URL choice for subsequent tracks on that server, never a
 * corrupted or unwitnessed byte. Distinguishing the two would require an
 * additional parsed-envelope round-trip the zero-extra-I/O
 * constraint ("the failure is only observable
 * at open time") does not admit — named here for a future bench to
 * weigh, not silently absorbed.
 *
 * **Second named residual.**
 * A server lacking `download.view` entirely — the cohort
 * [SubsonicApiClient.buildStreamUrl]'s own KDoc names as this fallback URL's
 * motivating case — answers a router-level HTTP 404, not an envelope. This
 * adjudicator deliberately EXCLUDES bare 404 from its typed set (a 404 may
 * be transient proxy weather; this verdict is permanent once persisted, and
 * auto-flipping on a single ambiguous status code is too risky). That
 * cohort's servers today still refuse at play rather than self-heal to
 * [SubsonicApiClient.buildStreamUrl] — a bench item, re-open on field
 * evidence, not silently absorbed into this function's typed set.
 */
internal fun isDownloadsDisabledFailure(url: String, outcome: StreamOpenOutcome): Boolean {
    if (!SubsonicApiClient.isDownloadUrl(url)) return false
    return when (outcome) {
        is StreamOpenOutcome.Failed -> outcome.httpCode == 403
        is StreamOpenOutcome.TranscodingRefused -> isEnvelopeShapedContentType(outcome.observed)
        is StreamOpenOutcome.Success -> {
            val observed = outcome.stream.observedContentType ?: return false
            isEnvelopeShapedContentType(observed)
        }
        else -> false
    }
}

/**
 * `true` for a Content-Type that names a Subsonic protocol-envelope
 * serialization (XML default, or JSON if a future call site ever threads
 * `f=json`) rather than any audio family — see [isDownloadsDisabledFailure]'s
 * own KDoc for why this is the best available proxy for "this response is an
 * API error, not media" without an additional body-parsing round-trip.
 * Parameter-stripped (`"application/xml; charset=utf-8"` → `"application/xml"`)
 * and lowercased, mirroring [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector.normalizeMime]'s
 * own normalization contract (not reused directly — that function also
 * applies MIME-alias canonicalization this check has no use for).
 */
private fun isEnvelopeShapedContentType(observed: String): Boolean {
    val normalized = observed.substringBefore(';').trim().lowercase()
    return normalized == "application/xml" ||
        normalized == "text/xml" ||
        normalized == "application/json"
}

/**
 * Context-resolving convenience wrapper — the ONE call every
 * `NetworkInputStream.open(...)` production call site makes.
 * This mechanism is wired at every live playback-open door, not a
 * single funnel site; see `SubsonicDownloadWitnessSourceGrepTest`'s own
 * whole-tree census. Mirrors [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]'s
 * own Context-accepting-at-the-edge idiom (`network.enrollment` already
 * imports [android.content.Context]; this is not a new boundary crossing for
 * the `network.*` package tree).
 *
 * No-ops (does nothing, no DB touch, no scope resolution) unless ALL of:
 * - [serverId] is non-null,
 * - [context]'s [VoxMachinaApplication.networkModule] resolves (misconfigured
 *   Application degrades silently, mirroring [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.buildJellyfinRangeWitnessSink]'s
 *   own posture),
 * - [CredentialProviderRegistry.lookup] for [serverId] resolves to a
 *   [SubsonicCredentialProvider] (this is a Subsonic-lane-only mechanism —
 *   a DLNA/Jellyfin/Plex `serverId` byte-identically no-ops),
 * - [isDownloadsDisabledFailure] adjudicates [outcome] against [uriString]
 *   as a witnessed downloads-disabled verdict.
 *
 * Called AFTER [outcome] is already computed, at every call site — adds no
 * new blocking read to the open path itself (mirrors [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.buildJellyfinRangeWitnessSink]'s
 * own "adds NO new blocking read" claim: [CredentialProviderRegistry.lookup]
 * here is a second call, but the SAME cheap in-memory registry read
 * [NetworkInputStream.open] itself already performed a moment earlier).
 *
 * **Exception isolation (mirrors
 * [com.voxmachinaaudio.player.network.library.NetworkTrackWitnessStamp.stampNetworkTracks]'s
 * own documented "Exception isolation" idiom).** This function is
 * called synchronously, inline, at every playback-open door — a fault in ANY
 * step here (a misbehaving [CredentialProviderRegistry] lookup, an
 * [AppDatabase.getInstance] resolution failure) must never reclassify the
 * door's own [outcome] or propagate into the caller's own control flow;
 * witnessing a downloads-disabled server is a best-effort side observation,
 * never part of the playback-open contract itself. [kotlinx.coroutines.CancellationException]
 * is rethrown unconditionally (structured concurrency — a cancelled
 * coroutine must stay cancelled), mirroring the sibling idiom exactly.
 *
 * [context] is nullable specifically so a null value (possible only in
 * harness/detached-door contexts, e.g. reflective test invocation of
 * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.buildDsdStreamPayload]
 * with no `Context` supplied) resolves to silent dormancy — a no-op — rather
 * than throwing. Kotlin's intrinsic non-null parameter check fires at method
 * entry, before the try/catch shield below, so a non-null `Context` parameter
 * would let a null context crash past the exception-isolation guarantee this
 * function otherwise upholds (mirrors the null-[serverId] guard
 * as the same "witness fault never reclassifies the door outcome" idiom).
 */
internal fun witnessSubsonicDownloadCapability(
    context: Context?,
    serverId: String?,
    uriString: String,
    outcome: StreamOpenOutcome,
) {
    try {
        if (context == null) return
        if (serverId == null) return
        val networkModule = (context.applicationContext as? VoxMachinaApplication)?.networkModule ?: return
        if (CredentialProviderRegistry.lookup(serverId) !is SubsonicCredentialProvider) return
        if (!isDownloadsDisabledFailure(uriString, outcome)) return
        val dao = AppDatabase.getInstance(context).serverEndpointDossierDao()
        subsonicDownloadWitnessSink(dao = dao, scope = networkModule.appScope, serverId = serverId)
            .onDownloadCapabilityWitness(downloadsEnabled = false, attestationSource = AttestationSource.LIVE_PROBE)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "witnessSubsonicDownloadCapability: witness fault for server=$serverId, playback-open outcome unaffected", e)
    }
}

private const val TAG = "SubsonicDownloadWitnessSink"
