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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.common.NETWORK_CONNECTION_LOST_COPY
import com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor
import com.voxmachinaaudio.player.network.stream.NetworkInputStream

/**
 * Typed reason for a [ProbeOutcome.Failed] result.
 *
 * Category-distinct failure representation per charter.§I.1 ("silent failure is
 * structurally impossible"). Matches the [com.voxmachinaaudio.player.network.content.BrowseOutcome]
 * precedent for typed failure sealed hierarchies.
 *
 * Call [displayMessage] for diagnostic logging and for raw error-channel strings
 * (e.g. `CoordinatorEvent.SessionTerminated` error payloads, which
 * [com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator] then
 * humanizes into a summary/detail pair). Copy destined for the user's eye is
 * [userVisibleCopy] — the doors that surface a refusal directly (QueueEventBridge's
 * typed-error emissions, SessionCreationDispatcher's DSD cold-start transcoding
 * doors) dispatch it, not [displayMessage].
 */
sealed class ProbeFailureReason {

    /**
     * Local codec failure: format probe, decoder open, or channel-count rejection
     * on the traditional local-file path.
     *
     * @param message Human-readable description from the underlying exception or check.
     */
    data class LocalCodecError(val message: String) : ProbeFailureReason()

    /**
     * HTTP-level failure: server returned a non-2xx, non-401 response.
     *
     * @param httpCode The HTTP response code (e.g. 500, 404).
     * @param message The response reason phrase or a descriptive string.
     */
    data class NetworkOpenFailed(val httpCode: Int, val message: String) : ProbeFailureReason()

    /**
     * HTTP 401 — server requires authentication.
     *
     * @param realm The `realm` parameter from `WWW-Authenticate`, or null if absent.
     */
    data class NetworkAuthRequired(val realm: String?) : ProbeFailureReason()

    /**
     * Transport-level failure — no HTTP response was received (IOException, timeout, DNS failure).
     *
     * @param cause The originating throwable.
     */
    data class NetworkError(val cause: Throwable) : ProbeFailureReason()

    /**
     * A credential resolved via [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry]
     * was rejected by the server even after one refresh-and-retry cycle —
     * [com.voxmachinaaudio.player.network.stream.NetworkInputStream.StreamAuthRejectedException].
     *
     * Distinct from three neighbors that all sound similar but are not:
     * - [NetworkAuthRequired] — no credential was ever resolved to present (a
     *   first-contact 401 with no registered [com.voxmachinaaudio.player.network.credential.CredentialProvider]).
     * - [NetworkOpenFailed] with `httpCode == 401` — a credential-less
     *   enrolled-server 401 the resolver did not thread a [serverId] through
     *   for (registry-miss posture).
     * - [NetworkError] — no HTTP response was ever received at all (a
     *   genuine transport failure); folding an auth rejection into this
     *   variant is exactly the breach this variant exists to prevent — an auth
     *   FACT (a credential was presented and refused) is not a transport
     *   failure, and must never be misreported to the listener as
     *   "connection lost."
     *
     * @param cause The originating [com.voxmachinaaudio.player.network.stream.NetworkInputStream.StreamAuthRejectedException].
     * @param httpCode The rejecting HTTP status (401 vs 403 differentiated copy) — 401 or 403, the only two
     *   codes the auth-retry gate rejects on. Per RFC 7231, 401 means "no valid
     *   credentials presented" while 403 means "credentials accepted, but this
     *   account lacks permission" (real cases: Jellyfin per-item policy, Plex
     *   shared-library scope, a reverse proxy's own WAF rule) — folding both into
     *   one fixed "re-enter credentials" copy tells a 403 listener something false.
     *   [userVisibleCopy] switches on this field; [displayMessage] does not (the
     *   diagnostic string already names the HTTP code via [cause]'s own message).
     *   Defaulted to `401` so no existing construction site is forced to change.
     */
    data class NetworkAuthRejected(val cause: Throwable, val httpCode: Int = 401) : ProbeFailureReason()

    /**
     * Transcoding detected — the server is converting the stream, so the bytes reaching
     * the engine are not the bytes in the file. The stream is refused ABSOLUTELY: no
     * opt-in, no per-server trust store (the same refusal as the download path). Recovery is server-side: disable the media server's
     * conversion/transcoding option so the original file is served untouched.
     *
     * @param advertised Raw MIME from DIDL-Lite `protocolInfo` (DLNA lane) or the
     *   Advertised.SourceFile source-file MIME (native-catalog lanes).
     * @param observed The contradicting evidence, by refusal site — three value
     *   classes, all of which must read as a noun phrase in [userVisibleCopy]'s
     *   "...but is sending $observed." clause (a full sentence here renders awkwardly nested
     *   inside that template; the quotes around the interpolated values are omitted per the
     *   teaching-register rule — no code vocabulary on glass):
     *   1. The raw HTTP `Content-Type` header (header-level MIME contradiction). Witnessed at
     *      [AndroidPlaybackSourceResolver.openNetworkPipeline]'s own Step 5 and ALSO at the shared [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open]
     *      funnel ([com.voxmachinaaudio.player.network.util.FidelityWitness.headerMimeRefusal]),
     *      covering every one of the seven `open` call sites that thread an advertised
     *      MIME through, e.g. `"audio/mpeg"`.
     *   2. The decoded FFmpeg codec name (Step 6-bis post-decode codec-identity
     *      check — the header was absent/erased, or
     *      the advertised MIME was DSD-family and the header was
     *      spoofed to match, so the bytes themselves are the witness), e.g. `"flac"`.
     *      Decode-truth witnesses are per-render-site by structural necessity — the
     *      funnel sees no decoder. The witness covers all five render sites: the two integer-
     *      bypass sites ([com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSession],
     *      [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.tryBuildIntegerPipelineForPrewarm])
     *      via parametric reuse of [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]'s
     *      comparators against decode truth already available locally post-open, and
     *      the three DSD render sites via [com.voxmachinaaudio.player.audio.dsd.HttpDsdByteSource.openAndPosition]'s
     *      read-from-zero container-magic self-witness (a DSD-family `observed` value
     *      there is the parse-failure detail, not a codec name — same field).
     *
     *      **Coverage gradient:**
     *      this is a WIRING claim ("all five doors carry this witness"), not a uniform
     *      TESTEDNESS claim — the proof depth differs by render kind. The three DSD
     *      sites' self-witness needs no native library and IS executably proven
     *      (`HttpDsdByteSourceTest`'s compare-and-refuse suite, including
     *      the structural-contradiction tests). The two integer-bypass
     *      sites' Leg-1/Leg-2 FUNNEL legs (item 1 above, pre-decode) are likewise
     *      executably proven
     *      ([com.voxmachinaaudio.player.engine.queue.QueueEventBridgeGateAIntegerPrewarmFidelityWitnessTest],
     *      [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcherGateAIntegerSessionFidelityWitnessTest]).
     *      But THIS item's codec-identity comparison at those same two sites —
     *      `TranscodingDetector.decodedCodecContradictsAdvertised(advertisedMime,
     *      httpIntegerSource.codecName)` — is genuinely **native-blocked**:
     *      [com.voxmachinaaudio.player.audio.source.network.HttpIntegerStreamSource.open]
     *      gates on `FfmpegNativeBridge.isAvailable()` (a hardwired `object`, no
     *      injection seam) BEFORE `codecName` is ever populated (private setter,
     *      empty string until a real native open succeeds), and `isAvailable()` is
     *      always `false` under a plain-JVM unit test (no `.so` on the classpath).
     *      This leg's correctness rests on wiring inspection
     *      and the exit bench, NOT an executable JVM tripwire — the same declared,
     *      in-the-open carry shape as
     *      [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]'s
     *      DSD-cold-arm carry, tracked
     *      alongside it pending exit-bench proof.
     *   3. For the PRE-OPEN refusal ([OneFilePlaybackOrchestrator.probe]'s
     *      [OneFilePlaybackRequest.serverDeclaredTranscode] check — consolidated onto
     *      [com.voxmachinaaudio.player.network.util.FidelityWitness.declaredTranscodeRefusal]
     *      the SAME oracle the funnel consults
     *      for the other six sites), a short noun-phrase description — no bytes have
     *      been observed yet at that site, only the server's own catalog declaration
     *      that a transcode is configured — e.g. `"a server-declared transcode
     *      profile"`.
     * @param catalogMismatch Copy discriminator (symmetric witness): `true` ONLY at
     *   the NUMERIC contradiction leg ([AndroidPlaybackSourceResolver]'s Step 6-ter
     *   bit-depth/sample-rate comparison), where an inequality proves a catalog/
     *   delivery MISMATCH but cannot prove the server converted — a stale catalog
     *   entry produces the identical evidence. The refusal is unchanged (the witness
     *   stays symmetric: ANY advertised-vs-decoded inequality refuses); only the
     *   copy differs — [displayMessage]/[userVisibleCopy] state the mismatch without
     *   asserting conversion. Codec/MIME-witnessed refusals (header leg, decode-truth
     *   leg, DSD self-witness, declared-transcode) keep the default `false` and the
     *   conversion framing — a codec change cannot be a stale catalog.
     */
    data class TranscodingRejected(
        val advertised: String,
        val observed: String,
        val catalogMismatch: Boolean = false,
    ) : ProbeFailureReason()

    /**
     * The HTTP stream was opened successfully, but the FFmpeg decoder failed to open or
     * parse the stream content.
     *
     * Distinct from [NetworkError] (which means the server was unreachable) — here the
     * server responded and delivered bytes, but the bytes were not decodable audio.
     * Honest classification per charter.§I.1.
     *
     * @param message Human-readable description from the underlying decoder exception.
     */
    data class NetworkCodecError(val message: String) : ProbeFailureReason()

    /**
     * The Engine refuses to play a DSD source as such, or to let it fall through to a
     * decoder, for one of four causes: a structural refusal (the in-house parser refused the
     * container's structure after recognising its magic); an
     * unmodelled rate (the file's DSD rate is outside the table the Engine models); compressed
     * DSD over a network stream (DST-compressed DFF, or WavPack-DSD); or a
     * decoder-reported DSD (network or local - usually a source the in-house probe did
     * not recognise as DSD, which the decoder then reported as a DSD codec). In every case the
     * alternative is a silent fall-through to FFmpeg's DSD-to-PCM decimator, which the Engine
     * never takes (Charter §XI.1).
     *
     * Distinct from [LocalCodecError] (general format/decode failures). Honest classification
     * per [diag.P4] / [charter.B2]: a variant-specific refusal must not be misclassified as a
     * generic codec error.
     *
     * @param message Listener copy. [userVisibleCopy] returns it verbatim, so it MUST be plain
     *   reviewed copy - never a parser diagnostic. Most constructions pass a
     *   named constant; the three older inline compressed-DSD literals are
     *   reviewed plain copy written in place.
     */
    data class UnsupportedContainerVariant(val message: String) : ProbeFailureReason()

    /**
     * Produce a human-readable one-liner suitable for logging and UI display.
     *
     * Quality matches what the former [ProbeOutcome.Failed.error] field carried.
     */
    fun displayMessage(): String = when (this) {
        is LocalCodecError -> message
        is NetworkOpenFailed -> "Network open failed: HTTP $httpCode — $message"
        is NetworkAuthRequired -> if (realm != null) {
            "Authentication required (realm: $realm)"
        } else {
            "Authentication required"
        }
        is NetworkError -> "Network error: ${cause.message ?: cause::class.simpleName}"
        is NetworkAuthRejected -> "Authentication rejected: ${cause.message ?: cause::class.simpleName}"
        // Teaching register:
        // the SERVER is named as the transformer, the refusal is stated as fidelity
        // truth, and what WOULD play is named. Evidence stays in the message — the
        // advertised claim and the contradicting observation, in plain words, never
        // key='value' pairs. Self-name is "The Engine", and the numeric leg ([catalogMismatch]) states a catalog/
        // delivery mismatch without asserting the server converted — see the field KDoc.
        is TranscodingRejected -> if (catalogMismatch) {
            "The stream delivered does not match what the server's catalog declares for it: " +
                "the catalog declares $advertised but the delivered stream is $observed. " +
                "A rescan of the server's library, a source serving the original bytes, " +
                "or a local copy of the file would play."
        } else {
            // "will not play", a commitment
            // about witnessed cases — never "never plays", a totality claim the
            // consistency-witness cannot honestly make (a consistent-spoof
            // server is admitted; the named residuals record the class).
            "This server converted the stream: it advertised $advertised but delivered " +
                "$observed. The Engine will not play a converted stream — a source serving " +
                "the original bytes, or a local copy of the file, would play."
        }
        is NetworkCodecError -> "Network stream opened but decoder failed: $message"
        is UnsupportedContainerVariant -> "Unsupported container variant: $message"
    }
}

/**
 * The reverse-proxy recourse clause shared by every auth-declined teaching
 * copy below: softened to a conditional, self-disclaiming framing — the
 * clause fires on every 401/403, including a listener's own directly-reached
 * home server that sits behind no proxy at all, so it must not read as
 * assuming infrastructure the listener lacks.
 */
internal const val REVERSE_PROXY_RECOURSE_CLAUSE: String =
    "If this server sits behind a reverse proxy, confirm the proxy forwards the " +
        "Authorization header — not needed for a server reached directly."

/**
 * Teaching copy for a server's auth-declined verdict when no realm-specific
 * detail is available: the single source for what would otherwise be three byte-identical string
 * literals (the `userVisibleCopy` branches for
 * [ProbeFailureReason.NetworkOpenFailed] with `httpCode == 401`,
 * [ProbeFailureReason.NetworkAuthRequired] with `realm == null`, and
 * [ProbeFailureReason.NetworkAuthRejected] with `httpCode != 403`) — three
 * hand-rolled copies of the same sentence that could silently drift the
 * moment one was edited without the others.
 *
 * `internal` (not `private`): [com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator.humanizeRawError]'s
 * raw-string prefix-match rule keys off this same leading sentence (via
 * [collapsedLeadingSentence]) to route the raw-string channel's auth-declined
 * copy to [com.voxmachinaaudio.player.engine.ErrorCode.NETWORK_PROBE_FAILED]
 * — a fourth copy-coupled site, now pointed at this constant so it cannot
 * drift from the three `userVisibleCopy` branches either.
 */
internal const val ENROLLED_SERVER_AUTH_DECLINED_COPY: String =
    "The server declined this stream's authentication. If this server is enrolled, " +
        "re-enter its credentials from Settings. $REVERSE_PROXY_RECOURSE_CLAUSE"

/**
 * The invariant leading fragment of [ProbeFailureReason.NetworkAuthRequired]'s
 * realm-bearing teaching copy — the text before the interpolated `'$realm'`.
 * Extracted as a shared constant for the SAME reason
 * [ENROLLED_SERVER_AUTH_DECLINED_COPY] was — so `userVisibleCopy`'s realm
 * branch and [com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator.humanizeRawError]'s
 * raw-string prefix-match rule cannot drift from each other. Unlike the
 * no-realm cohort, the realm sentence carries an interpolated, server-
 * controlled value, so only the fragment BEFORE the interpolation is shared
 * — the prefix match keys on this fragment alone, never on the realm itself.
 *
 * `internal` (not `private`): consulted by `PlaybackCoordinator.humanizeRawError`.
 */
internal const val NETWORK_AUTH_REALM_DECLINED_LEAD: String =
    "Authentication was declined by"

/**
 * The terse terminal (fourth) recital of the rejection-ladder auth halt. Emitted by
 * [com.voxmachinaaudio.player.engine.queue.rejectionLadderHaltMessage] when
 * the ladder trips on an all-auth run, instead of a fourth recitation of the
 * full teaching paragraph (recitals 1-3 already taught it via
 * [ProbeFailureReason.userVisibleCopy]).
 *
 * `internal` (not `private`) for the SAME drift-proofing reason as
 * [ENROLLED_SERVER_AUTH_DECLINED_COPY] and [NETWORK_AUTH_REALM_DECLINED_LEAD]:
 * [com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator.humanizeRawError]'s
 * raw-string prefix-match rule keys off this constant's leading sentence (via
 * `collapsedLeadingSentence`) to route the terse recap to
 * [com.voxmachinaaudio.player.engine.ErrorCode.NETWORK_PROBE_FAILED] — the
 * auth-fact classification. WITHOUT that arm the terse recap matched no rule and
 * fell through to the generic "Playback error [E07]" bubble, demoting the auth
 * fact to tap-to-expand detail. Emitter and classifier both point HERE so
 * they cannot drift.
 */
internal const val TERMINAL_AUTH_HALT_RECAP: String =
    "Authentication continues to be declined. Playback halted."

/**
 * Returns a user-visible copy string for this failure reason.
 *
 * Exhaustive over all 8 [ProbeFailureReason] variants. Callers MUST NOT call this
 * on success paths — it is defined only for failure states.
 *
 * SSRF detection uses [SsrfGuardInterceptor.REFUSAL_MESSAGE] substring match so that
 * the check remains in sync with the interceptor's refusal message without bare-literal
 * coupling.
 */
fun ProbeFailureReason.userVisibleCopy(): String = when (this) {
    is ProbeFailureReason.LocalCodecError ->
        "Couldn't decode this track."
    is ProbeFailureReason.NetworkOpenFailed -> when {
        // A single sentence that fits both legs this classifier
        // catches — a redirect-hop refusal (SsrfGuardInterceptor, discovered
        // mid-request) AND the pre-flight originating-URL refusal
        // (EgressPolicy.isAdmitted, discovered before any request is sent,
        // now routed to this same REFUSAL_MESSAGE-keyed branch — see
        // NetworkInputStream.kt's isAdmitted refusal site). Deliberately
        // redirect-agnostic — it never asserts a redirect occurred, so it
        // reads true for the pre-flight leg too. Self-name is "The Engine",
        // never "Vox" (naming law).
        message.contains(SsrfGuardInterceptor.REFUSAL_MESSAGE) ->
            "This address is outside the local network. The Engine only streams from local-network sources."
        // A stream-time 401 from an
        // enrolled server is NOT reliably a wrong-password verdict — a
        // reverse proxy that strips the Authorization header lets enrollment
        // succeed and then refuses every authenticated stream. The copy must
        // teach both recourses, never flatly misattribute to the listener's
        // credentials (and "not yet supported" is stale — enrollment exists).
        httpCode == 401 -> ENROLLED_SERVER_AUTH_DECLINED_COPY
        else ->
            "Server returned an error (HTTP $httpCode)."
    }
    // Same teaching as the 401 branch above; see that comment.
    //
    // Known limitation: [realm] is
    // server-controlled. If it contains the literal ". " (sentence-boundary
    // marker), [collapsedLeadingSentence]'s split can cut the COLLAPSED
    // bubble line short mid-realm — cosmetic display truncation only, never
    // a routing risk: the prefix match in `PlaybackCoordinator.humanizeRawError`
    // keys on [NETWORK_AUTH_REALM_DECLINED_LEAD], which always precedes the
    // realm, so routing correctness never depends on realm content. Left
    // undefensed — a general fix needs realm sanitization or a
    // quote-aware split, both broader than this branch.
    is ProbeFailureReason.NetworkAuthRequired -> if (realm != null)
        "$NETWORK_AUTH_REALM_DECLINED_LEAD '$realm'. If this server is enrolled, " +
            "re-enter its credentials from Settings. $REVERSE_PROXY_RECOURSE_CLAUSE"
    else
        ENROLLED_SERVER_AUTH_DECLINED_COPY
    is ProbeFailureReason.NetworkError ->
        NETWORK_CONNECTION_LOST_COPY
    // The SAME teaching copy
    // as the NetworkOpenFailed/NetworkAuthRequired 401 branches above (a
    // credential was presented and refused after one refresh-and-retry
    // cycle is the identical auth fact those branches teach for): re-enter
    // credentials from Settings, or check the reverse-proxy Authorization
    // header — never "connection lost."
    //
    // 401 and 403 are not folded into one fixed string. Per RFC 7231, 403 means the
    // credentials WERE accepted but this account lacks permission for the
    // content (Jellyfin per-item policy, Plex shared-library scope, a
    // reverse-proxy WAF rule) — telling that listener to "re-enter
    // credentials" is false guidance. The 401 branch uses the shared copy
    // (see [ENROLLED_SERVER_AUTH_DECLINED_COPY]).
    is ProbeFailureReason.NetworkAuthRejected -> if (httpCode == 403) {
        // The shared REVERSE_PROXY_RECOURSE_CLAUSE ("confirm the proxy forwards
        // the Authorization header") belongs on the 401 branches ONLY — a 403
        // means the header DID reach the server (a stripped header produces a
        // 401, never a 403), so directing this listener to check header
        // forwarding contradicts this SAME sentence's own "credentials were
        // accepted" fact. This branch's real proxy-side cause is a WAF or
        // access-control rule sitting in front of an otherwise-permitted
        // request, never header-stripping — the recourse below names that,
        // not the 401 cohort's cause.
        //
        // Known limitation: this
        // branch addresses the listener directly ("Your credentials were
        // accepted...") while the 401 branches
        // (ENROLLED_SERVER_AUTH_DECLINED_COPY / the realm-bearing
        // NetworkAuthRequired copy) stay in the imperative ("re-enter its
        // credentials from Settings"). A register asymmetry across the auth-
        // fact cohort, left for a future editorial pass — not cured here.
        "The server refused access to this stream. Your credentials were accepted, " +
            "but this account may lack permission for this content — check the " +
            "server's sharing or permission settings, or any reverse-proxy access " +
            "rule that may also be blocking this request."
    } else {
        ENROLLED_SERVER_AUTH_DECLINED_COPY
    }
    is ProbeFailureReason.NetworkCodecError ->
        "Stream opened but couldn't be decoded."
    // Teaching copy: name the refusal, name the reason, name what WOULD play. The refusal is
    // absolute. Leading sentence stands alone for the
    // collapsed bubble line; no third-party product names on glass;
    // server-side guidance phrased as recourse, not a universal
    // promise (not every server exposes the toggle to this user). Teaching register:
    // the SERVER is the transformer — never the DAC, never the Engine; the
    // evidence (advertised claim vs contradicting observation) is stated in plain
    // words, never quoted key='value' pairs; and what WOULD play is named — a source
    // serving the original bytes, or a local copy of the file. Self-name is "The Engine", never "Vox"; and the numeric
    // contradiction leg (catalogMismatch — see the field KDoc) states a catalog/
    // delivery MISMATCH without asserting the server converted, because a stale
    // catalog entry produces the identical numeric evidence. Both copies keep the
    // standalone leading sentence for the collapsed bubble line.
    is ProbeFailureReason.TranscodingRejected -> if (catalogMismatch) {
        "The stream delivered does not match what the server's catalog declares for it. " +
            "The catalog declares $advertised; the delivered stream is $observed. " +
            "The Engine will not play a stream whose delivery contradicts its " +
            "declaration. A rescan of the server's library, a source serving the " +
            "original bytes, or a local copy of the file would play."
    } else {
        "This server is converting the stream. It advertised $advertised but is " +
            "sending $observed. The Engine will not play a converted stream — the " +
            "bits arriving would no longer be the bits in the file. The track would " +
            "play from a source serving the original bytes — many servers can " +
            "disable their conversion option, often named transcoding — or from a " +
            "local copy of the file."
    }
    is ProbeFailureReason.UnsupportedContainerVariant ->
        message
}

/**
 * The standalone leading sentence of [userVisibleCopy], for the collapsed
 * error-bubble line ("leading sentence stands alone for the collapsed bubble line").
 * Consumers place this in `EngineError.summary` and the full
 * [userVisibleCopy] in `EngineError.detail`, so the expand continues the
 * sentence the listener started reading. A single-sentence copy passes
 * through whole.
 *
 * Delegates to [collapsedLeadingSentence] — the single sentence-split
 * implementation (two hand-rolled copies of the boundary rule drift the moment
 * one is touched).
 */
fun ProbeFailureReason.collapsedSummaryLine(): String =
    collapsedLeadingSentence(userVisibleCopy())

/**
 * The standalone leading sentence of an already-humanized copy string:
 * everything before the first sentence boundary (`". "`), period normalized.
 * A single-sentence input passes through whole.
 *
 * The ONE implementation of the collapsed-bubble split. Callers:
 * [collapsedSummaryLine] (typed-reason doors) and
 * `PlaybackCoordinator.humanizeRawError`'s refusal arm (raw-string channel,
 * where no [ProbeFailureReason] instance survives to receive the extension).
 */
fun collapsedLeadingSentence(copy: String): String =
    copy.substringBefore(". ").removeSuffix(".") + "."

/**
 * Classifies a [com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError]'s
 * `cause` into the correct [ProbeFailureReason]. A [NetworkInputStream.StreamAuthRejectedException]
 * is an auth FACT (a credential was presented and refused after one
 * refresh-and-retry cycle), not a transport failure, and must surface as
 * [ProbeFailureReason.NetworkAuthRejected] — never folded into the generic
 * [ProbeFailureReason.NetworkError] that reads as "connection lost" to the
 * listener. Every other cause is unaffected (a cause that is not this exception type maps as it always has).
 *
 * The single conversion site for [AndroidPlaybackSourceResolver.openNetworkPipeline]'s
 * two [com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.NetworkError]
 * arms (initial open and the libFLAC-failure ffmpeg-fallback reopen) — kept
 * here, not duplicated at each call site, so the two mapping expressions
 * cannot drift.
 */
internal fun probeFailureReasonForNetworkError(cause: Throwable): ProbeFailureReason =
    if (cause is NetworkInputStream.StreamAuthRejectedException) {
        ProbeFailureReason.NetworkAuthRejected(cause, httpCode = cause.httpCode)
    } else {
        ProbeFailureReason.NetworkError(cause)
    }

/**
 * Classifies a [com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected]
 * into [ProbeFailureReason.NetworkAuthRejected].
 *
 * The single conversion site for every consumer of the typed
 * [com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected]
 * variant, mirroring [probeFailureReasonForNetworkError]'s "kept here, not
 * duplicated at each call site" discipline. Threads [StreamOpenOutcome.AuthRejected.httpCode]
 * through so [ProbeFailureReason.NetworkAuthRejected.userVisibleCopy] can
 * differentiate 401 from 403 — the outcome's own [httpCode] and its
 * `cause`'s [NetworkInputStream.StreamAuthRejectedException.httpCode] are
 * always the same value (both captured from the identical retry response;
 * see [NetworkInputStream.StreamAuthRejectedException]'s own KDoc), so
 * reading it from the outcome rather than re-deriving from the cause is a
 * documentation choice, not a divergence risk.
 */
internal fun probeFailureReasonForAuthRejected(
    outcome: com.voxmachinaaudio.player.network.stream.StreamOpenOutcome.AuthRejected,
): ProbeFailureReason.NetworkAuthRejected =
    ProbeFailureReason.NetworkAuthRejected(cause = outcome.cause, httpCode = outcome.httpCode)

/**
 * `true` when [this] is an auth-rejection-bearing reason — a genuine
 * credential/permission FACT the listener already read teaching copy for,
 * never a transport or format failure.
 * Consulted by [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]'s
 * rejection-ladder halt-message construction so a run of auth-only
 * rejections yields an auth-aware halt instead of the generic "No compatible
 * tracks found" claim.
 *
 * Covers three variants, all of which [userVisibleCopy] teaches with
 * "re-enter credentials" / "check permission" language rather than a format
 * or transport complaint:
 * - [ProbeFailureReason.NetworkAuthRejected] — the auth-rejection FACT.
 * - [ProbeFailureReason.NetworkAuthRequired] — first-contact 401, no credential resolved.
 * - [ProbeFailureReason.NetworkOpenFailed] with `httpCode == 401` — the
 *   credential-less enrolled-server 401 cohort (registry-miss posture).
 */
internal fun ProbeFailureReason.isAuthRejectionFact(): Boolean = when (this) {
    is ProbeFailureReason.NetworkAuthRejected -> true
    is ProbeFailureReason.NetworkAuthRequired -> true
    is ProbeFailureReason.NetworkOpenFailed -> httpCode == 401
    else -> false
}

/**
 * Exception thrown by [AndroidPlaybackSourceResolver.openNetworkPipeline] when a
 * typed [ProbeFailureReason] is the root cause.
 *
 * [OneFilePlaybackOrchestrator.probe] catches this to produce a typed
 * [ProbeOutcome.Failed] without losing the reason category.
 */
internal class NetworkPipelineOpenException(val reason: ProbeFailureReason) :
    Exception(reason.displayMessage())

/**
 * Thrown when a decoder reports a DSD codec (`dsd_*` or `dst`) for a source the in-house
 * probe did not recognise as DSD - a `.dff` behind a leading ID3v2 tag (a tagged `.dsf` fails
 * loud in FFmpeg's own demuxer), a transient open failure, or any unrecognised DSD container
 * FFmpeg can open - and also for a recognised DSD on the cold-start fallback probe, where the
 * queue door tolerates it. The local twin of the network decode-truth ladder's decoded-DSD
 * refusal (Step 6-bis-D in [AndroidPlaybackSourceResolver.openNetworkPipeline]): the Engine
 * never plays a DSD decode converted to PCM.
 *
 * Site B in OneFilePlaybackOrchestrator.buildPipeline throws it too, but the build's generic
 * catch flattens it to an ordinary decode-failure outcome (declared limit).
 *
 * Carries the typed [reason] so [OneFilePlaybackOrchestrator.probe] can return
 * [ProbeOutcome.Failed] with the reason intact, and the probe-failed door keys the
 * DSD-container refusal code rather than a generic codec error.
 *
 * Mirrors the marker idiom
 * of [com.voxmachinaaudio.player.audio.dsd.DsdStructuralRejectException].
 */
internal class DecodedDsdRefusedException(
    val reason: ProbeFailureReason.UnsupportedContainerVariant,
) : Exception(reason.message)
