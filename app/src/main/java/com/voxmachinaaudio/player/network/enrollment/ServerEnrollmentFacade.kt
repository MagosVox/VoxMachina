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

package com.voxmachinaaudio.player.network.enrollment

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import com.voxmachinaaudio.player.BuildConfig
import com.voxmachinaaudio.player.audio.report.PlaySessionReporterRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleDispatchRegistry
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleOrchestrator
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDatabase
import com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTargetFactory
import com.voxmachinaaudio.player.data.db.AbandonedServerIdentityEntity
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.AttestationSource
import com.voxmachinaaudio.player.data.db.ServerEndpointDossierDao
import com.voxmachinaaudio.player.data.db.ServerEnrollmentDao
import com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.data.preferences.DeviceIdStore
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.credential.CredentialProvider
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.credential.NetworkCredential
import com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore
import com.voxmachinaaudio.player.network.jellyfin.JellyfinApiClient
import com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator
import com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider
import com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialShape
import com.voxmachinaaudio.player.network.jellyfin.JellyfinDeviceIdentity
import com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporter
import com.voxmachinaaudio.player.network.library.ServerReattachmentSignal
import com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore
import com.voxmachinaaudio.player.network.credential.PlexDeviceKeyRecord
import com.voxmachinaaudio.player.network.plex.PlexAccountApiClient
import com.voxmachinaaudio.player.network.plex.PlexApiClient
import com.voxmachinaaudio.player.network.plex.PlexApiException
import com.voxmachinaaudio.player.network.plex.PlexClientIdentity
import com.voxmachinaaudio.player.network.plex.PlexCredentialProvider
import com.voxmachinaaudio.player.network.plex.PlexCredentialShape
import com.voxmachinaaudio.player.network.plex.PlexEd25519
import com.voxmachinaaudio.player.network.plex.PlexEd25519KeyPair
import com.voxmachinaaudio.player.network.plex.PlexHostnameClass
import com.voxmachinaaudio.player.network.plex.PlexHostnameClassifier
import com.voxmachinaaudio.player.network.plex.PlexIdentity
import com.voxmachinaaudio.player.network.plex.PlexIdentityHeaders
import com.voxmachinaaudio.player.network.plex.PlexTimelineReporter
import com.voxmachinaaudio.player.network.plex.PlexTokenShape
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator
import com.voxmachinaaudio.player.network.subsonic.SubsonicAuthScheme
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource
import com.voxmachinaaudio.player.network.trust.TlsFirstContactInspector
import com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry
import com.voxmachinaaudio.player.network.trust.TrustChangedRegistry
import com.voxmachinaaudio.player.network.util.EgressPolicy
import com.voxmachinaaudio.player.network.util.isLanRoutableAddress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.net.URL
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * SOLE owner of enroll / edit-credentials / unenroll for Subsonic servers —
 * Backend only, no UI; the enroll/settings screens build on
 * this facade's public surface.
 *
 * **Static-call idiom** (an `object`, Android [Context] taken per-call),
 * mirroring [NetworkCredentialKeystore]/[com.voxmachinaaudio.player.network.util.EgressPolicy] —
 * the same "edge" layer posture (charter §I.6) every sibling process-wide
 * network singleton in this package uses.
 *
 * **What every enroll/edit wires — ALL THREE sites, in
 * this order:**
 * 1. [NetworkCredentialKeystore] — the credential itself, ALWAYS the
 *    [NetworkCredential.UsernamePassword] shape for Subsonic (credentials are user-entered only;
 *    user+password flavor — even the [SubsonicAuthScheme.ApiKey] rung reuses the password
 *    field as the API key value; [SubsonicCredentialProvider.authQueryParams]'s
 *    own KDoc names this "one param-minting core"). The scheme itself is
 *    NOT recoverable from [NetworkCredential]'s `kind` alone ([SubsonicAuthScheme.TokenSalt]
 *    and [SubsonicAuthScheme.LegacyPassword] are both `UsernamePassword`-shaped) —
 *    see [ServerEndpointDossierDao]'s own `negotiatedScheme` KDoc for where
 *    the scheme itself is persisted instead.
 * 2. [CredentialProviderRegistry.register] — keyed by `serverId`.
 * 3. [SubsonicScrobbleTargetFactory.create] + [ScrobbleOrchestrator.registerTarget] —
 *     [ScrobbleOrchestrator.registerTarget] APPENDS (no
 *    replace-on-re-register). [editCredentials] therefore
 *    unregister-then-registers via [SubsonicScrobbleTargetFactory.destroy]
 *    BEFORE [SubsonicScrobbleTargetFactory.create] — never the reverse,
 *    never omitted.
 *
 * The fourth site — the [com.voxmachinaaudio.player.network.NetworkArtAuthInterceptor]
 * resolver  — is NOT registered per-enrollment the way
 * the other three are (it has no per-server registration call to make); it
 * is instead a STANDING bridge function, [resolveArtProvider], that
 * `VoxMachinaApplication` wires ONCE at `artClient` construction time and which reads
 * the live enrollment store on every Coil request. See that function's own
 * KDoc.
 *
 * **Ladder-failure persists NOTHING.** [enroll] runs
 * [SubsonicAuthNegotiator.negotiate] BEFORE writing a single byte to
 * [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao], the
 * keystore, or either registry — only [SubsonicAuthNegotiator.Result.Success]
 * reaches [persistAndWire]. [SubsonicAuthNegotiator.Result.CredentialRejected]/
 * [SubsonicAuthNegotiator.Result.Exhausted]/[SubsonicAuthNegotiator.Result.VersionIncompatible]
 * all surface as a typed [EnrollOutcome] with zero side effects on this
 * facade's stores (the ladder's OWN dossier write inside `onNegotiated` never
 * fires for a non-[SubsonicAuthNegotiator.Result.Success] verdict either —
 * [SubsonicAuthNegotiator.negotiate]'s own contract).
 */
object ServerEnrollmentFacade {

    private const val TAG = "ServerEnrollmentFacade"

    /**
     * Narrow test seam over [NetworkCredentialKeystore] — production default
     * ([RealCredentialStore]) delegates straight to the real object. Every
     * OTHER keystore in this codebase ([com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmKeystore],
     * [com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzKeystore],
     * [NetworkCredentialKeystore] itself) hard-codes its
     * `EncryptedSharedPreferences`/`MasterKey` call with NO seam, by
     * deliberate house idiom — [NetworkCredentialKeystoreTest][com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystoreTest]'s
     * own class KDoc documents that the real `AndroidKeyStore`-backed path
     * is untestable off-device (`NoSuchAlgorithmException` under Robolectric
     * — no "AndroidKeyStore" JCE provider registered on a plain JVM) and
     * tests only the cache-check seam instead. This facade is unusually
     * test-load-bearing (enroll/edit/unenroll/
     * sweep/rejection round-trips are tested), so it alone carries this
     * narrow, default-argument-injected port — not a general DI framework,
     * and every production call site still resolves to [RealCredentialStore]
     * unless a caller (a test) explicitly overrides it.
     */
    interface CredentialStorePort {
        fun store(context: Context, serverId: String, credential: NetworkCredential)
        fun load(context: Context, serverId: String): NetworkCredential?
        fun delete(context: Context, serverId: String)
        fun storedServerIds(context: Context): Set<String>
    }

    /** Production default — delegates to the real [NetworkCredentialKeystore]. */
    object RealCredentialStore : CredentialStorePort {
        override fun store(context: Context, serverId: String, credential: NetworkCredential) =
            NetworkCredentialKeystore.store(context, serverId, credential)
        override fun load(context: Context, serverId: String): NetworkCredential? =
            NetworkCredentialKeystore.load(context, serverId)
        override fun delete(context: Context, serverId: String) =
            NetworkCredentialKeystore.delete(context, serverId)
        override fun storedServerIds(context: Context): Set<String> =
            NetworkCredentialKeystore.storedServerIds(context)
    }

    /**
     * [CredentialStorePort]'s own Plex-lane twin — [PlexDeviceKeyStore]'s
     * real `AndroidKeyStore`-backed calls are equally untestable off-device
     * under Robolectric (same `NoSuchAlgorithmException` [CredentialStorePort]'s
     * own KDoc documents), so this facade's Plex overloads take an
     * injectable port here too, mirroring [CredentialStorePort]'s exact
     * idiom rather than inventing a second pattern. Every production call
     * site resolves to [RealPlexKeyStore] unless a caller (a test) overrides
     * it.
     */
    interface PlexKeyStorePort {
        fun store(context: Context, serverId: String, record: PlexDeviceKeyRecord)
        fun load(context: Context, serverId: String): PlexDeviceKeyRecord?
        fun delete(context: Context, serverId: String)
        /**  orphan-sweep enumeration, mirrors
         *  [CredentialStorePort.storedServerIds]'s exact contract. */
        fun storedServerIds(context: Context): Set<String>
    }

    /** Production default — delegates to the real [PlexDeviceKeyStore]. */
    object RealPlexKeyStore : PlexKeyStorePort {
        override fun store(context: Context, serverId: String, record: PlexDeviceKeyRecord) =
            PlexDeviceKeyStore.store(context, serverId, record)
        override fun load(context: Context, serverId: String): PlexDeviceKeyRecord? =
            PlexDeviceKeyStore.load(context, serverId)
        override fun delete(context: Context, serverId: String) =
            PlexDeviceKeyStore.delete(context, serverId)
        override fun storedServerIds(context: Context): Set<String> =
            PlexDeviceKeyStore.storedServerIds(context)
    }

    /** `endpointClass` vocabulary constant for the search3
     *  empty-query capability probe's dossier row — reuses
     *  [com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity.rangeSupported]'s
     *  generic Boolean-or-unknown verdict slot as "capable"/"not capable"
     *  (the dossier's own KDoc names `endpointClass` an "open String, not a
     *  closed enum" precisely so a non-Range-support verdict can reuse the
     *  same shape without a schema change). */
    const val ENDPOINT_CLASS_SEARCH3_EMPTY_QUERY: String = "subsonic-search3-empty-query"

    /** Typed enroll/edit outcome — the caller-facing verdict, never a bare
     *  [SubsonicAuthNegotiator.Result] (this facade's own persistence
     *  side-effects, or lack thereof, are load-bearing information a raw
     *  ladder verdict does not carry). */
    sealed interface EnrollOutcome {
        /** The server is enrolled (or, for [ServerEnrollmentFacade.editCredentials],
         *  re-wired) and all sites are live. */
        data class Success(val serverId: String) : EnrollOutcome

        /** [SubsonicAuthNegotiator.Result.CredentialRejected] passthrough —
         *  an attested `error.code=40`. Nothing persisted/wired. */
        data object CredentialRejected : EnrollOutcome

        /** [SubsonicAuthNegotiator.Result.Exhausted] passthrough — no rung
         *  succeeded and no terminal verdict was reached. Nothing
         *  persisted/wired. */
        data object Exhausted : EnrollOutcome

        /** [SubsonicAuthNegotiator.Result.VersionIncompatible] passthrough —
         *  the server is outside this client's supported protocol-version
         *  range. Nothing persisted/wired. */
        data object VersionIncompatible : EnrollOutcome

        /** [SubsonicAuthNegotiator.Result.ApiKeyNotOffered] passthrough — the
         *  operator explicitly chose the API-key sign-in method, but the server
         *  never attested the `apiKeyAuthentication` extension. Distinct from
         *  [Exhausted] so the copy can name the true remedy ("choose Token or
         *  Legacy password") rather than misdirect to "check the address".
         *  Subsonic-only. Nothing
         *  persisted/wired. */
        data object ApiKeyNotOffered : EnrollOutcome

        /** [baseUrl] is not a parseable `http`/`https` URL — the ladder never
         *  runs. */
        data object InvalidBaseUrl : EnrollOutcome

        /** [editCredentials] only: `serverId` is not an enrolled row. */
        data object NotEnrolled : EnrollOutcome

        /**
         * TOFU first-contact (rung 3). The
         * ladder's own negotiate call returned its generic "no verdict"
         * outcome ([com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.Result.Exhausted]/
         * [com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator.Result.Unreachable]) —
         * the SAME outcome a genuinely unreachable host produces, because
         * every layer between [TlsTrustLadder][com.voxmachinaaudio.player.network.trust.TlsTrustLadder]'s
         * handshake callback and this facade's own `runCatching`
         * unconditionally swallows the thrown [com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinRequiredException]
         * into that generic verdict (see [enroll]'s own KDoc "TLS-trust
         * disambiguation" for the traced shape). [host]/[port]/[spkiSha256]
         * come from an INDEPENDENT [TlsFirstContactInspector.inspect] probe
         * run only when this ambiguity is live — this outcome is returned
         * ONLY when that probe positively classified the endpoint
         * self-signed, never merely because negotiation failed for some
         * other reason. Nothing is persisted; re-invoke [enroll]
         * with `confirmedSpkiSha256 = spkiSha256` after the operator
         * explicitly accepts to proceed.
         */
        data class TlsFirstContact(val host: String, val port: Int, val spkiSha256: String) : EnrollOutcome

        /**
         * The Plex
         * plex.direct fallback ladder's own terminal refusal (plex.direct HTTPS, then
         * raw-IP HTTP, private-space only, then a truthful refusal surface). Returned
         * ONLY when ALL of: (a) the submitted authority classified
         * [com.voxmachinaaudio.player.network.plex.PlexHostnameClass.PLEX_DIRECT_RENDEZVOUS],
         * (b) the direct HTTPS `/identity` confirm failed on CONNECTIVITY
         * (an [okhttp3] `IOException` surfaced as
         * [com.voxmachinaaudio.player.network.plex.PlexApiException.OpsFailure]
         * with `httpCode == 0` — the DNS-rebind-protection modal case, never
         * a genuine HTTP error response, which would mean the address WAS
         * reachable and this outcome is never reached), and (c) no
         * private-space raw-IP candidate in the caller-supplied fallback list
         * ALSO confirmed. Distinct from [Exhausted] — a NAMED network-
         * topology cause, not a bare "nothing worked" verdict; see
         * `EnrollOutcomeUserVisibleCopy`'s own Plex branch for the truthful,
         * network-blaming (never listener-blaming) line.
         * Nothing persisted.
         */
        data object PlexRebindLadderExhausted : EnrollOutcome
    }

    /**
     * Manual-add enrollment sequence, Subsonic lane. [baseUrl] is
     * canonicalized via [EgressPolicy.authorityOf] and stored VERBATIM as
     * [ServerEnrollmentEntity.hostAuthority] — the literal-prefix binding
     * obligation every Subsonic request URL this lane builds relies on
     * ([SubsonicApiClient]'s own KDoc). The [SubsonicAuthNegotiator] ladder
     *  runs BEFORE anything is persisted; only ladder success reaches
     * [persistAndWire]. The search3 capability probe runs immediately
     * after ladder success, using the negotiated scheme, and its verdict is
     * recorded in the dossier alongside enrollment — a probe failure
     * (thrown exception) records `capable = false` rather than aborting
     * enrollment (the ladder already proved the credential and host are
     * live; a search3 probe hiccup is not a credential/host verdict).
     *
     * **Overload, not a sealed-lane dispatch.** [enroll] shares its name with
     * the Jellyfin-shaped overload below; Kotlin's compile-time overload
     * resolution IS the dispatch — a call site's own argument names/types
     * pick the lane, so cross-lane parameter mixing is unrepresentable
     * (unlike the sealed carrier, there is no shared type a caller could
     * half-fill). Where the lane is instead RUNTIME data read off an already-
     * enrolled row ([unenroll], [handlePositiveCredentialRejection]) the
     * `when (row.lane)` idiom those methods already used stays untouched —
     * this overload split only replaces the CALLER-CHOSEN-lane shape.
     *
     * **No D4 reattachment on this lane.** The Subsonic REST API mints no server-issued,
     * address-independent identifier — nothing analogous to Jellyfin's
     * `/System/Info/Public` `Id` or Plex's `machineIdentifier`. Synthesizing one
     * (`"$hostAuthority|$apiVersion"`, where
     * `apiVersion` is a two-valued CLIENT negotiation constant) and offering
     * it to [attemptReattachment] as corroborating identity lets a DIFFERENT
     * Subsonic server answering at a vacated address corroborate as the
     * SAME identity and inherit the abandoned server's witness rows —
     * provenance misattribution with no prompt and no second gate. Charter
     * §I: no layer may pretend to know more than it knows. This overload
     * therefore persists `serverFingerprint = null` and never calls
     * [attemptReattachment]; every Subsonic enrollment is a fresh identity,
     * and a prior identity's
     * [com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity] rows
     * stay under the old `serverId` (no destructive prune), exactly
     * as any non-corroborated case already does. Reattachment remains live
     * on the lanes whose servers mint their own identity — the Jellyfin and
     * Plex overloads.
     */
    suspend fun enroll(
        context: Context,
        baseUrl: String,
        username: String,
        password: String,
        authSchemeOverride: SubsonicAuthScheme?,
        friendlyName: String,
        orchestrator: ScrobbleOrchestrator,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
        serverIdFactory: () -> String = { UUID.randomUUID().toString() },
        nowMs: () -> Long = System::currentTimeMillis,
        credentialStore: CredentialStorePort = RealCredentialStore,
        /** TOFU first-contact accept (rung 3) — the
         *  SPKI-SHA256 fingerprint the enroll-dialog UI showed the operator
         *  and the operator explicitly confirmed, or `null` when the host's
         *  TLS chain validated against the system trust store (the common
         *  case — no TOFU pin is ever recorded for a publicly-trusted
         *  certificate). See [persistAndWire]'s own KDoc. */
        confirmedSpkiSha256: String? = null,
    ): EnrollOutcome {
        val (hostAuthority, serverId) = mintEnrollmentKeys(baseUrl, serverIdFactory) ?: return EnrollOutcome.InvalidBaseUrl
        val client = SubsonicApiClient(hostAuthority, httpClient)
        val db = AppDatabase.getInstance(context)
        val dossierDao = db.serverEndpointDossierDao()

        // Retry-with-confirmed-fingerprint
        // pre-write. A caller re-invoking enroll() with confirmedSpkiSha256
        // (the operator's explicit accept of a PRIOR EnrollOutcome.TlsFirstContact
        // this same serverId's earlier attempt never persisted) must have the
        // pin recorded BEFORE this call's own negotiate ladder runs — the
        // handshake would otherwise hit the identical rung-3 PinRequiredException
        // a second time (persistAndWire's own "ladder-failure persists
        // nothing" applies to the LADDER's persistence, not to this
        // caller-CONFIRMED, never-silent pre-write). Rolled back below on any
        // non-Success verdict — see [rollbackConfirmedPinIfNeeded]'s own KDoc.
        preWriteConfirmedPinIfNeeded(db, hostAuthority, serverId, confirmedSpkiSha256, nowMs)

        // The lawful enrollment-window exception (EgressPolicy's own
        // KDoc): a host being enrolled for the first time is by definition
        // not yet an EgressPolicy.isEnrolled hit, so both the ladder call AND
        // the search3 capability probe below would otherwise be refused by
        // SsrfGuardInterceptor before either can prove the host reachable.
        // The window is scoped to exactly this ladder+probe sequence
        // (try/finally inside withProvisionalEnrollmentAdmission) — nothing
        // is persisted until AFTER the window closes.
        val result = EgressPolicy.withProvisionalEnrollmentAdmission(hostAuthority) {
            val negotiated = SubsonicAuthNegotiator.negotiate(
                client = client,
                hostAuthority = hostAuthority,
                username = username,
                secret = password,
                override = authSchemeOverride,
            ) { negotiatedAuth ->
                dossierDao.recordWitness(
                    serverId = serverId,
                    lane = ServerLane.SUBSONIC,
                    endpointClass = SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH,
                    serverVersionOrBuild = negotiatedAuth.apiVersion,
                    rangeSupported = null,
                    attestationSource = AttestationSource.LIVE_PROBE,
                    attestedAtMs = nowMs(),
                    negotiatedScheme = negotiatedAuth.scheme.name,
                )
            }
            if (negotiated is SubsonicAuthNegotiator.Result.Success) {
                probeSearch3Capability(dossierDao, client, serverId, username, password, negotiated.scheme, hostAuthority, nowMs)
            }
            negotiated
        }

        rollbackConfirmedPinIfNeeded(db, hostAuthority, serverId, confirmedSpkiSha256, succeeded = result is SubsonicAuthNegotiator.Result.Success)

        return when (result) {
            is SubsonicAuthNegotiator.Result.Success -> {
                persistAndWire(
                    context = context,
                    serverId = serverId,
                    hostAuthority = hostAuthority,
                    friendlyName = friendlyName,
                    username = username,
                    password = password,
                    scheme = result.scheme,
                    orchestrator = orchestrator,
                    httpClient = httpClient,
                    nowMs = nowMs,
                    credentialStore = credentialStore,
                    confirmedSpkiSha256 = confirmedSpkiSha256,
                )
                // No attemptReattachment on this lane — it mints no identity
                // (KDoc "No D4 reattachment").
                EnrollOutcome.Success(serverId)
            }
            SubsonicAuthNegotiator.Result.CredentialRejected -> EnrollOutcome.CredentialRejected
            // See maybeTlsFirstContact's own
            // KDoc for why Exhausted is re-probed here rather than pattern-
            // matched: nothing distinguishing survives to this point.
            SubsonicAuthNegotiator.Result.Exhausted ->
                maybeTlsFirstContact(hostAuthority, confirmedSpkiSha256) ?: EnrollOutcome.Exhausted
            SubsonicAuthNegotiator.Result.VersionIncompatible -> EnrollOutcome.VersionIncompatible
            SubsonicAuthNegotiator.Result.ApiKeyNotOffered -> EnrollOutcome.ApiKeyNotOffered
        }
    }

    /**
     * Credential re-entry for an already-enrolled `serverId`, Subsonic lane —
     * re-runs the ladder (a manual scheme-override change or a fresh
     * credential are both legitimate reasons an operator opens this flow)
     * and, on success, unwinds then re-wires
     * all three live sites. Clears
     * [ServerEnrollmentEntity.needsCredentials] and
     * [ServerEnrollmentEntity.credentialRejected] on success
     * Shares its name
     * with the Jellyfin-shaped overload below  — see [enroll]'s
     * own KDoc for why this is a plain overload, not a sealed-lane dispatch.
     */
    suspend fun editCredentials(
        context: Context,
        serverId: String,
        username: String,
        password: String,
        authSchemeOverride: SubsonicAuthScheme?,
        orchestrator: ScrobbleOrchestrator,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
        nowMs: () -> Long = System::currentTimeMillis,
        credentialStore: CredentialStorePort = RealCredentialStore,
        /** TOFU pin-change re-confirm (rung 4) — see [enroll]'s own
         *  `confirmedSpkiSha256` KDoc; `null` when no re-confirm was
         *  presented/needed this call. */
        confirmedSpkiSha256: String? = null,
    ): EnrollOutcome {
        val db = AppDatabase.getInstance(context)
        val enrollmentDao = db.serverEnrollmentDao()
        val dossierDao = db.serverEndpointDossierDao()
        val row = enrollmentDao.byServerId(serverId) ?: return EnrollOutcome.NotEnrolled

        val client = SubsonicApiClient(row.hostAuthority, httpClient)
        // Same lawful enrollment-window exception as enroll() (row's
        // hostAuthority is already an admitted a2 row in the ordinary case;
        // wrapped defensively/symmetrically so a
        // manual scheme-override re-run never depends on oracle-read timing).
        val result = EgressPolicy.withProvisionalEnrollmentAdmission(row.hostAuthority) {
            SubsonicAuthNegotiator.negotiate(
                client = client,
                hostAuthority = row.hostAuthority,
                username = username,
                secret = password,
                override = authSchemeOverride,
            ) { negotiated ->
                dossierDao.recordWitness(
                    serverId = serverId,
                    lane = ServerLane.SUBSONIC,
                    endpointClass = SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH,
                    serverVersionOrBuild = negotiated.apiVersion,
                    rangeSupported = null,
                    attestationSource = AttestationSource.LIVE_PROBE,
                    attestedAtMs = nowMs(),
                    negotiatedScheme = negotiated.scheme.name,
                )
            }
        }

        return when (result) {
            is SubsonicAuthNegotiator.Result.Success -> {
                credentialStore.store(context, serverId, NetworkCredential.UsernamePassword(username, password))
                if (confirmedSpkiSha256 != null) {
                    TlsTrustLadderRegistry.recordOrConfirmPin(db.tlsPinDao(), row.hostAuthority, serverId, confirmedSpkiSha256, nowMs())
                }
                // Unregister BEFORE re-register; ScrobbleOrchestrator.registerTarget appends.
                unwireLiveSites(serverId, orchestrator)
                wireLiveSites(serverId, row.hostAuthority, username, password, result.scheme, orchestrator, httpClient)
                enrollmentDao.setNeedsCredentials(serverId, false)
                enrollmentDao.setCredentialRejected(serverId, false)
                // Clear the (serverId, "subsonic-download") verdict ONLY on
                // a successful negotiate (a failed edit changed nothing; re-paying
                // the doomed probe for it is a pointless regression). The
                // Subsonic protocol's `downloadRole` is PER-USER on the
                // Airsonic/Airsonic-Advanced family (Navidrome's
                // `EnableDownloads` is server-global), so a credential edit to
                // a different user on the same server can lawfully change
                // the download verdict, and the stale row would be WRONG for that
                // cohort, not merely stale. This dependency holds ONLY
                // because one enrollment row carries exactly one identity
                // today; admitting multiple identities per `serverId` must
                // re-key this row. Verdict re-learns on the next browse
                // (invisibly, with the eager probe).
                dossierDao.deleteForEndpoint(serverId, SubsonicLibrarySource.ENDPOINT_CLASS_DOWNLOAD)
                EnrollOutcome.Success(serverId)
            }
            SubsonicAuthNegotiator.Result.CredentialRejected -> EnrollOutcome.CredentialRejected
            // Not wired to maybeTlsFirstContact -- unlike a
            // fresh enroll(), this row's (host, port) endpoint may ALREADY
            // own a registerEnrollment/pin from its original enrollment; the
            // pre-write-before-negotiate + rollback-on-failure discipline
            // maybeTlsFirstContact's retry path requires
            // (registerEnrollment + recordOrConfirmPin BEFORE the
            // negotiate... on FAILURE the pin is rolled back") would clobber
            // that pre-existing, still-valid registration on a failed retry.
            // First-contact TOFU
            // via THIS entry point is out of scope; rung-4
            // re-confirm for an already-enrolled row is reConfirmPin's own,
            // narrower, non-negotiating round trip.
            SubsonicAuthNegotiator.Result.Exhausted -> EnrollOutcome.Exhausted
            SubsonicAuthNegotiator.Result.VersionIncompatible -> EnrollOutcome.VersionIncompatible
            SubsonicAuthNegotiator.Result.ApiKeyNotOffered -> EnrollOutcome.ApiKeyNotOffered
        }
    }

    /**
     * Explicit, user-initiated removal — unwinds all three live sites, then
     * deletes the enrollment row ([com.voxmachinaaudio.player.data.db.ServerEnrollmentDao.unenroll]),
     * the endpoint dossier rows, and the keystore entry, in that order (live
     * sites first so no in-flight request can observe a half-torn-down
     * state).
     *
     * **[orchestrator] is nullable  — mirrors [runStartupOrphanSweep]'s
     * own construction-order seam.** [MainActivity][com.voxmachinaaudio.player.MainActivity]'s
     * "Remove" action must succeed even in the brief pre-Service-bind window
     * where no live [ScrobbleOrchestrator] is reachable — the user's explicit
     * removal is honored either way. When `orchestrator` is `null`, sites 1
     * ([CredentialProviderRegistry]) and the enrollment row/dossier/keystore
     * are still fully unwound; ONLY the [ScrobbleOrchestrator.unregisterTarget]
     * half of site 3 is skipped (there is no live orchestrator instance to
     * unregister from). A future re-bind's [ensureWired]/[wireScrobbleTargetsForEnrolled]
     * call is a no-op for this `serverId` afterward — the row is already gone,
     * so [CredentialProviderRegistry.lookup] never resolves a provider for it —
     * but if a DIFFERENT already-live [ScrobbleOrchestrator] instance exists
     * elsewhere in the process at unenroll time (not reachable from this call
     * site), its stale target registration would persist until that
     * orchestrator itself is torn down (process/Service restart) — an
     * accepted, documented residual for the null-orchestrator path, not a
     * silent gap.
     *
     * **Lane-dispatched  — a single entry point for BOTH lanes.**
     * The row's own [ServerEnrollmentEntity.lane] decides which live sites
     * unwind: [ServerLane.JELLYFIN] unwinds [CredentialProviderRegistry] +
     * [PlaySessionReporterRegistry] (site 3 has no [orchestrator] concept for
     * this lane); every other case (Subsonic, or `serverId` was never
     * enrolled — `row` is `null`) falls through to the ORIGINAL
     * [unwireLiveSites] behaviour unchanged, preserving this function's
     * pre-existing "safe to call on an unknown serverId" contract.
     *
     * **TOFU pin handling.**
     * [com.voxmachinaaudio.player.data.db.TlsPinDao.deleteForServer] runs
     * on EVERY unenroll (a harmless no-op for any serverId with no pin row);
     * [TlsTrustLadderRegistry.unregisterEnrollment] is reached through the
     * ownership-gated [unregisterMirrorSlotIfOwning] on every unenroll but
     * only fires for a lane that actually registered — the TOFU-capable lanes
     * (Subsonic, Jellyfin). Within those the clear is lane-agnostic :
     * a Subsonic unenroll clears its TOFU pin
     * exactly as a Jellyfin one does. Plex never entered the ladder, so its
     * unregister is a structural no-op (see the rehydrate Plex-exclusion
     * comment below for why Plex is out). **Pool-eviction residual (the achievable public-API boundary):**
     *  [TlsTrustLadderRegistry]'s in-memory mirror flips
     * IMMEDIATELY (proven by [ServerEnrollmentFacadeJellyfinTest]'s own pin
     * test) — every NEW TLS handshake against this endpoint is judged fresh
     * from the instant this call returns. [okhttp3.ConnectionPool] exposes no
     * per-host eviction primitive, only whole-pool `evictAll()` — FORBIDDEN
     * here  (a whole-pool evict on one server's unenroll
     * would sever every OTHER lane's live connection).
     * A pooled connection that was already OPEN under the superseded pin is
     * therefore NOT forcibly closed by this call; it survives until
     * [com.voxmachinaaudio.player.network.VoxNetworkModule.httpClient]'s
     * own 5-minute idle-eviction timeout (`ConnectionPool(5, 5, MINUTES)`)
     * naturally reaps it, or until some other event closes it first. This is
     * the documented, accepted residual.
     *
     * **[NetworkTrackWitnessEntity][com.voxmachinaaudio.player.data.db.NetworkTrackWitnessEntity]
     * rows SURVIVE this call .**
     * This function's own
     * delete list ([ServerEnrollmentDao.unenroll], [ServerEndpointDossierDao.deleteForServer],
     * [TlsPinDao.deleteForServer], the keystore) never names `network_track_witness` —
     * the three-witness store is a DELIBERATE non-participant in this sweep,
     * so a server's identity history outlives its enrollment row exactly as
     * the no-destructive-prune rule requires.
     *
     * **D4 dead-letter write.** BEFORE the row is deleted, this function
     * writes an [com.voxmachinaaudio.player.data.db.AbandonedServerIdentityEntity]
     * dead-letter row capturing `serverId`/`hostAuthority`/`serverFingerprint`/
     * `lane`. A FUTURE [enroll]'s [attemptReattachment] matches candidate
     * dead-letter rows on `(lane, serverFingerprint)` ALONE (via
     * [com.voxmachinaaudio.player.data.db.AbandonedServerIdentityDao.byFingerprintAndLane]) —
     * `hostAuthority` is captured here for diagnostics/audit only, never as
     * matching evidence (see [attemptReattachment]'s own "Scope truth"
     * KDoc). This is why a server that re-enrolls at a DIFFERENT
     * `hostAuthority` than the one it was unenrolled under — the DHCP-move
     * case — still reattaches on the address-stable
     * GUID lanes; the pointer is deliberately NOT "the same host." Written
     * even when [ServerEnrollmentEntity.serverFingerprint] is `null` — every
     * [ServerLane.SUBSONIC] row by construction (that lane mints no identity),
     * and any legacy row without a fingerprint on the
     * GUID lanes — a null-fingerprint dead-letter row simply corroborates
     * nothing later (drop-not-misattribute, fresh identity results; never a
     * wildcard match).
     *
     * **Atomicity .** The
     * dead-letter insert and the `enrolled_server`/dossier/TOFU-pin delete
     * cascade all commit inside ONE [androidx.room.withTransaction] block —
     * symmetric with [attemptReattachment]'s own atomicity. Without the transaction,
     * a process death in the window between the dead-letter write and the
     * enrollment-row delete could leave a dead-letter row on file for a
     * server that was NEVER actually unenrolled (the delete never committed).
     * A later genuine re-enroll of the same host would then find that
     * dead-letter row, corroborate against it, and re-key a STILL-LIVE
     * server's own witness rows away — a real misattribution, not merely a
     * residual dead-letter row. In-memory unwiring ([unwireLiveSites]/
     * [unwireLiveSitesJellyfin], [TlsTrustLadderRegistry.unregisterEnrollment])
     * stays OUTSIDE the transaction (Room transactions guard Room writes
     * only; these touch no database) and runs first, matching the established
     * ordering. [CredentialStorePort.delete] (the keystore, also non-Room)
     * stays last, unchanged.
     */
    suspend fun unenroll(
        context: Context,
        serverId: String,
        orchestrator: ScrobbleOrchestrator? = null,
        credentialStore: CredentialStorePort = RealCredentialStore,
        plexKeyStore: PlexKeyStorePort = RealPlexKeyStore,
        nowMs: () -> Long = System::currentTimeMillis,
    ) {
        val db = AppDatabase.getInstance(context)
        val row = db.serverEnrollmentDao().byServerId(serverId)
        when (row?.lane) {
            ServerLane.JELLYFIN -> unwireLiveSitesJellyfin(serverId)
            ServerLane.PLEX -> unwireLiveSitesPlex(serverId)
            else -> unwireLiveSites(serverId, orchestrator)
        }
        if (row != null) {
            // Ownership-gated through the shared [unregisterMirrorSlotIfOwning]
            // helper below (see its own KDoc for the dual-mouth rationale).
            unregisterMirrorSlotIfOwning(row.hostAuthority, serverId)
        }
        // This row's TRUST_CHANGED flag (if any) is a purely transient, per-
        // serverId signal (TrustChangedRegistry's own KDoc); it must not
        // outlive the row itself. Deliberately UNGATED on `row != null` --
        // clear is idempotent on an absent flag, so clearing for a serverId
        // with no row is a harmless no-op, and nesting it under the row
        // guard would buy nothing.
        TrustChangedRegistry.clear(serverId)
        db.withTransaction {
            if (row != null) {
                db.abandonedServerIdentityDao().insert(
                    AbandonedServerIdentityEntity(
                        serverId = row.serverId,
                        hostAuthority = row.hostAuthority,
                        serverFingerprint = row.serverFingerprint,
                        lane = row.lane,
                        unenrolledAtMs = nowMs(),
                    ),
                )
            }
            db.serverEnrollmentDao().unenroll(serverId)
            db.serverEndpointDossierDao().deleteForServer(serverId)
            db.tlsPinDao().deleteForServer(serverId)
        }
        credentialStore.delete(context, serverId)
        // Plex-lane sibling of the keystore delete above — see
        // wireLiveSitesPlex/PlexDeviceKeyStore's own KDoc for why the device
        // keypair is a SEPARATE store, not a NetworkCredential variant. A
        // no-op for every other lane's serverId (delete-if-present).
        if (row?.lane == ServerLane.PLEX) {
            plexKeyStore.delete(context, serverId)
        }
    }

    /**
     * Startup orphan sweep — call once from
     * [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule]'s
     * construction (main process only, same guard every sibling
     * Application-scoped network singleton uses).
     *
     * (a) **Re-wires all three sites** for every enrolled Subsonic row whose
     *     keystore credential is present, using the dossier's persisted
     *     [com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity.negotiatedScheme]
     *     (falling back to [SubsonicAuthScheme.TokenSalt] — the universal
     *     default — if no dossier row exists yet, e.g. a row enrolled by a
     *     build that predates this column). No ladder re-run: cold-start
     *     re-wiring trusts the previously-negotiated scheme (never
     *     on cold start — scheme discovery and 401-refresh are distinct
     *     machines).
     * (b) **Removes keystore entries with no enrollment row** — orphan
     *     detection is against EVERY enrolled row (any lane), not just
     *     Subsonic; a Subsonic-only facade must not mistake a future
     *     Jellyfin/Plex row's still-valid keystore entry for an orphan.
     * (c) **Enrollment rows whose keystore credential is missing** flip to
     *     [ServerEnrollmentEntity.needsCredentials] — NEVER unenrolled
     *     — and are otherwise left inert (no registry/scrobble
     *     wiring without a credential to wire).
     *
     * **Both lanes.** (a)/(c) above are the Subsonic-lane account;
     * this sweep ALSO rehydrates every enrolled JELLYFIN row's
     * [CredentialProviderRegistry] entry (cold-start-safe: [JellyfinCredentialProvider]'s
     * own "cheap construction" contract, class KDoc) and, when [reporterScope]
     * is supplied, its [PlaySessionReporterRegistry] entry — see the
     * dedicated Jellyfin block inside this function's body for the shape
     * detail (stored [NetworkCredential.UsernamePassword] rehydrates a
     * [JellyfinCredentialShape.Password] provider with a DELIBERATELY BLANK
     * `initialToken` — the provider's own silent-renewal machine
     * self-heals on the first authenticated call's 401, mirroring how
     * Subsonic's stateless per-request salt needs no cached token at all;
     * [NetworkCredential.TokenWithUsername] rehydrates a
     * [JellyfinCredentialShape.TokenOnly] provider with the PERSISTED token
     * itself — there is no re-auth to self-heal with for this shape).
     *
     * **TOFU rehydration .**
     * [TlsTrustLadderRegistry.rehydrate] runs once against every enrolled row
     * EXCEPT Plex (see the dedicated comment at this function's Plex-exclusion
     * call site below for why Plex is out). The register/unregister calls that
     * feed the trust ladder over the object's lifetime apply no lane filter of
     * their own  — but only the TOFU-capable lanes that enroll
     * into that machinery (Subsonic, Jellyfin) ever reach them; Plex never
     * enters it at all. Rehydrate therefore follows the certificate model,
     * not a blanket lane-agnostic sweep.
     *
     * **`orchestrator`/`reporterScope` are both nullable — a genuine,
     * documented construction-order seam (
     * not swept under a false "all sites" claim).** [ScrobbleOrchestrator] is
     * Service-scoped (`PlaybackService.onCreate`, `service/PlaybackService.kt:1780`),
     * NOT Application-scoped like [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule] —
     * it does not exist yet at the module-construction call site this
     * function's own KDoc names as the intended caller, and the same is true
     * of whatever `CoroutineScope` a live [JellyfinPlaySessionReporter] needs
     * to launch its report coroutines on. When either is `null`, this sweep
     * still performs (a)'s and the Jellyfin block's [CredentialProviderRegistry]
     * wiring, (b), and (c) in full — ONLY the scrobble-target/reporter
     * registration half of site 3 is deferred, per-lane independently. A
     * caller in [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule]'s
     * position MUST pair this call with [wireScrobbleTargetsForEnrolled]/
     * [wireReportersForEnrolled] once the respective live instance exists —
     * see those functions' own KDoc. A caller that already holds a live
     * instance at sweep time may pass it here directly and skip the second
     * call for that lane (all its sites wired in one pass).
     */
    internal suspend fun runStartupOrphanSweep(
        context: Context,
        orchestrator: ScrobbleOrchestrator? = null,
        reporterScope: CoroutineScope? = null,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
        credentialStore: CredentialStorePort = RealCredentialStore,
        plexKeyStore: PlexKeyStorePort = RealPlexKeyStore,
    ) {
        val db = AppDatabase.getInstance(context)
        val enrollmentDao = db.serverEnrollmentDao()
        val dossierDao = db.serverEndpointDossierDao()

        val allRows = enrollmentDao.all()
        val allEnrolledIds = allRows.map { it.serverId }.toSet()

        // (b) orphaned keystore entries — no enrollment row under ANY lane.
        val orphanedKeystoreIds = credentialStore.storedServerIds(context) - allEnrolledIds
        for (orphanId in orphanedKeystoreIds) {
            credentialStore.delete(context, orphanId)
        }

        // (b), Plex-lane sibling — a stranded device
        // keypair with no enrollment row under ANY lane (not merely no PLEX
        // row: a keypair can only ever have been minted for a PLEX serverId,
        // so scoping the subtraction to allEnrolledIds broadly, exactly as
        // the credentialStore pass above does, is correct and simpler than a
        // lane-filtered variant).
        val orphanedPlexKeyIds = plexKeyStore.storedServerIds(context) - allEnrolledIds
        for (orphanId in orphanedPlexKeyIds) {
            plexKeyStore.delete(context, orphanId)
        }

        // (b), tls_pin-lane sibling — a TOFU pin written by preWriteConfirmedPinIfNeeded for a
        // serverId whose enrollment never committed (process death in the
        // confirm-accept -> persist window) has no ServerEnrollmentDao row
        // to ever reach a deleteForServer call via unenroll(). Deleted
        // against the SAME allEnrolledIds set the two passes above use.
        db.tlsPinDao().deleteOrphans(allEnrolledIds.toList())

        // TOFU cold-start rehydration: PLEX excluded. Plex has NO TOFU
        // capability for ANY address shape, not merely a CA-anchored default
        // on plex.direct: plex.direct wildcard certs validate at rung-1
        // system trust; a raw-IP fallback dials plaintext HTTP (no TLS
        // handshake to pin at all); a manual self-signed hostname dial fails
        // rung-1 and refuses enrollment outright rather than falling through
        // to a TOFU accept (see wireLiveSitesPlex/enroll's own Plex section)
        // — there is no successful Plex enrollment path that ever needed TOFU
        // in the first place. Registering a Plex row here would manufacture a
        // null-pin mirror entry that can only misfire as a rung-3
        // PinRequiredException should system trust ever fail for that
        // endpoint — a refusal this lane has no enroll-time pin-accept UI to
        // recover from. Subsonic/Jellyfin remain lane-agnostic.
        TlsTrustLadderRegistry.rehydrate(
            db.tlsPinDao(),
            allRows.filter { it.lane != ServerLane.PLEX }.map { it.hostAuthority to it.serverId },
        )

        // (a) + (c) — Subsonic-lane rows.
        for (row in allRows.filter { it.lane == ServerLane.SUBSONIC }) {
            val credential = credentialStore.load(context, row.serverId)
            if (credential !is NetworkCredential.UsernamePassword) {
                // (c) missing (or wrongly-shaped — defensive; Subsonic never
                // stores Token) credential — flag, never unenroll.
                if (!row.needsCredentials) enrollmentDao.setNeedsCredentials(row.serverId, true)
                continue
            }
            val scheme = negotiatedSchemeFor(dossierDao, row.serverId)
            val provider = SubsonicCredentialProvider(credential.username, credential.password, scheme, row.hostAuthority)
            CredentialProviderRegistry.register(row.serverId, provider)
            if (orchestrator != null) {
                SubsonicScrobbleTargetFactory.create(row.serverId, provider, orchestrator, httpClient = httpClient)
            }
            if (row.needsCredentials) enrollmentDao.setNeedsCredentials(row.serverId, false)
        }

        // Jellyfin-lane rows — see this function's own KDoc "Both lanes".
        val jellyfinRows = allRows.filter { it.lane == ServerLane.JELLYFIN }
        if (jellyfinRows.isNotEmpty()) {
            val identity = jellyfinDeviceIdentity(context)
            for (row in jellyfinRows) {
                val credential = credentialStore.load(context, row.serverId)
                val (shape, initialToken) = when (credential) {
                    is NetworkCredential.UsernamePassword ->
                        JellyfinCredentialShape.Password(credential.username, credential.password) to ""
                    is NetworkCredential.TokenWithUsername -> JellyfinCredentialShape.TokenOnly to credential.token
                    else -> {
                        if (!row.needsCredentials) enrollmentDao.setNeedsCredentials(row.serverId, true)
                        continue
                    }
                }
                val client = JellyfinApiClient(row.hostAuthority, httpClient)
                val provider = JellyfinCredentialProvider(client, identity, shape, initialToken)
                CredentialProviderRegistry.register(row.serverId, provider)
                if (reporterScope != null) {
                    PlaySessionReporterRegistry.register(
                        JellyfinPlaySessionReporter(
                            client,
                            row.serverId,
                            reporterScope,
                            onPositiveCredentialRejection = { id -> handlePositiveCredentialRejection(context, id, httpClient) },
                        ),
                    )
                }
                if (row.needsCredentials) enrollmentDao.setNeedsCredentials(row.serverId, false)
            }
        }

        // Plex-lane rows — cold-start rehydration
        // mirroring the Jellyfin block above exactly. PlexCredentialProvider's
        // keyPairProvider/tokenPersister ports get their REAL bindings here
        // — see wireLiveSitesPlex's own KDoc for the
        // shared body both this sweep and enroll()/editCredentials() call
        // through.
        val plexRows = allRows.filter { it.lane == ServerLane.PLEX }
        if (plexRows.isNotEmpty()) {
            val identity = plexClientIdentity(context)
            for (row in plexRows) {
                val credential = credentialStore.load(context, row.serverId)
                if (credential !is NetworkCredential.Token) {
                    if (!row.needsCredentials) enrollmentDao.setNeedsCredentials(row.serverId, true)
                    continue
                }
                wireLiveSitesPlex(context, row.serverId, row.hostAuthority, identity, PlexTokenShape.of(credential.token), reporterScope, httpClient, credentialStore, plexKeyStore)
                if (row.needsCredentials) enrollmentDao.setNeedsCredentials(row.serverId, false)
            }
        }
    }

    /**
     * Second-phase site-3 wiring for a caller (`PlaybackService.onCreate`)
     * whose [ScrobbleOrchestrator] only comes into existence AFTER
     * [runStartupOrphanSweep] already ran with `orchestrator = null` —
     * registers a [com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTarget]
     * for every enrolled Subsonic row [runStartupOrphanSweep] already
     * [CredentialProviderRegistry]-registered. Rows [runStartupOrphanSweep]
     * skipped for a missing credential are, correctly, skipped here too —
     * [CredentialProviderRegistry.lookup] returns `null` for them.
     *
     * **Call exactly once**, after [runStartupOrphanSweep] and before any
     * playback session can reach a scrobble-threshold event — a second call
     * would double-register  (this function performs no
     * unregister-first step of its own; that discipline belongs to
     * [editCredentials]/[unenroll], which own a live orchestrator reference
     * for their whole call and can safely unwind-then-rewire).
     */
    internal suspend fun wireScrobbleTargetsForEnrolled(context: Context, orchestrator: ScrobbleOrchestrator) {
        val enrolledSubsonic = AppDatabase.getInstance(context).serverEnrollmentDao().all()
            .filter { it.lane == ServerLane.SUBSONIC }
        for (row in enrolledSubsonic) {
            val provider = CredentialProviderRegistry.lookup(row.serverId) as? SubsonicCredentialProvider ?: continue
            SubsonicScrobbleTargetFactory.create(row.serverId, provider, orchestrator)
        }
    }

    /**
     * Second-phase site-3 wiring for the Jellyfin lane — [wireScrobbleTargetsForEnrolled]'s
     * own twin, for a caller whose reporter-hosting `CoroutineScope` only
     * comes into existence AFTER [runStartupOrphanSweep] already ran with
     * `reporterScope = null`. Registers a [JellyfinPlaySessionReporter] for
     * every enrolled Jellyfin row [runStartupOrphanSweep] already
     * [CredentialProviderRegistry]-registered — a row the sweep skipped for a
     * missing credential is, correctly, skipped here too
     * ([CredentialProviderRegistry.lookup] returns `null` for it).
     *
     * **Call exactly once**, after [runStartupOrphanSweep], for the same
     * "no unregister-first step of its own" reason [wireScrobbleTargetsForEnrolled]
     * documents.
     */
    internal suspend fun wireReportersForEnrolled(
        context: Context,
        reporterScope: CoroutineScope,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
    ) {
        val enrolledJellyfin = AppDatabase.getInstance(context).serverEnrollmentDao().all()
            .filter { it.lane == ServerLane.JELLYFIN }
        for (row in enrolledJellyfin) {
            if (CredentialProviderRegistry.lookup(row.serverId) !is JellyfinCredentialProvider) continue
            val client = JellyfinApiClient(row.hostAuthority, httpClient)
            PlaySessionReporterRegistry.register(
                JellyfinPlaySessionReporter(
                    client,
                    row.serverId,
                    reporterScope,
                    onPositiveCredentialRejection = { id -> handlePositiveCredentialRejection(context, id, httpClient) },
                ),
            )
        }

        // Plex-lane twin (PlexTimelineReporter is
        // the live wire). Same "sweep already registered the credential
        // provider, this call only completes site-3" discipline.
        val enrolledPlex = AppDatabase.getInstance(context).serverEnrollmentDao().all()
            .filter { it.lane == ServerLane.PLEX }
        for (row in enrolledPlex) {
            if (CredentialProviderRegistry.lookup(row.serverId) !is PlexCredentialProvider) continue
            PlaySessionReporterRegistry.register(
                PlexTimelineReporter(
                    PlexApiClient(row.hostAuthority, httpClient),
                    row.serverId,
                    reporterScope,
                    onPositiveCredentialRejection = { id -> handlePositiveCredentialRejection(context, id, httpClient) },
                ),
            )
        }
    }

    /** Guards [ensureWired] against re-running [runStartupOrphanSweep] more
     *  than once per process. */
    @Volatile
    private var sweepCompleted: Boolean = false

    /** Guards [ensureWired] against re-running the site-3 scrobble-target
     *  wiring more than once per process ( [ScrobbleOrchestrator.registerTarget]
     *  appends, never replaces). */
    @Volatile
    private var scrobbleWired: Boolean = false

    /** [scrobbleWired]'s Jellyfin-lane twin — guards [ensureWired] against
     *  re-running [wireReportersForEnrolled] more than once per process. */
    @Volatile
    private var reportersWired: Boolean = false

    /** Serializes concurrent [ensureWired] callers so two racing callers
     *  (browse-session start vs. `PlaybackService.onCreate` vs. a
     *  background scrobble-worker wake) never both run [runStartupOrphanSweep]
     *  or both run [wireScrobbleTargetsForEnrolled]/[wireReportersForEnrolled]. */
    private val ensureWiredMutex = Mutex()

    /**
     * THE SINGLE idempotent cold-start rehydration entrypoint. Safe
     * to call repeatedly and concurrently from every site that might be the
     * FIRST to need the [CredentialProviderRegistry]/scrobble-target wiring
     * warm — no caller needs to know whether it is racing another:
     * 1. [com.voxmachinaaudio.player.network.lifecycle.NetworkBrowseSession]'s
     *    `onSessionStart` (no orchestrator — Service may not exist yet),
     *    ordered BEFORE `NetworkSourceCoordinator.start()`/`probeLiveness()`
     *    so the first liveness probe finds providers already registered.
     * 2. `PlaybackService.onCreate` (live orchestrator — completes site 3
     *    the instant a [ScrobbleOrchestrator] exists, whichever of this call
     *    or (1) runs first).
     * 3. [com.voxmachinaaudio.player.audio.scrobble.ScrobbleSubmissionPass.run]'s
     *    entry (no orchestrator — a background WorkManager wake may be the
     *    FIRST code to run in a fresh process after a reboot, e.g. a
     *    periodic scrobble drain with no browse session ever opened).
     * 4. [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]
     *    (no orchestrator — a widget/notification `ACTION_PLAY` queue-resume
     *    can reach a network stream open before any browse session or
     *    Service-scoped scrobble wiring has ever run in this process).
     *
     * **Cheap fast path.** Once [sweepCompleted] is true AND (either no
     * `orchestrator` was supplied, or [scrobbleWired] is already true), this
     * function returns immediately without acquiring [ensureWiredMutex] or
     * touching Room — a single `@Volatile` boolean read (twice), safe to call
     * on every network stream open. The slow path (mutex + DAO reads) runs at
     * most twice per process lifetime: once for the sweep, once for the
     * deferred site-3 completion if the first caller had no orchestrator.
     *
     * **Merge, not reinvention.** Internally this is exactly
     * [runStartupOrphanSweep] (first call) plus [wireScrobbleTargetsForEnrolled]/
     * [wireReportersForEnrolled] (first call with a non-null `orchestrator`/
     * `reporterScope` respectively, for whichever lane the sweep itself did
     * not already receive one) — all pre-existing functions, called through
     * unchanged. A caller that already holds a live [ScrobbleOrchestrator]/
     * reporter `CoroutineScope` at first-call time gets every lane wired in
     * one pass, identically to [runStartupOrphanSweep]'s own "all sites wired
     * in one pass" contract.
     *
     * **`reporterScope`  — [orchestrator]'s Jellyfin-lane twin.**
     * Same nullable, deferred-second-call discipline as `orchestrator`; see
     * [wireReportersForEnrolled]'s own KDoc for what it completes.
     */
    suspend fun ensureWired(
        context: Context,
        orchestrator: ScrobbleOrchestrator? = null,
        reporterScope: CoroutineScope? = null,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
        credentialStore: CredentialStorePort = RealCredentialStore,
        plexKeyStore: PlexKeyStorePort = RealPlexKeyStore,
    ) {
        if (sweepCompleted && (orchestrator == null || scrobbleWired) && (reporterScope == null || reportersWired)) return
        ensureWiredMutex.withLock {
            if (!sweepCompleted) {
                runStartupOrphanSweep(context, orchestrator, reporterScope, httpClient, credentialStore, plexKeyStore)
                sweepCompleted = true
                if (orchestrator != null) scrobbleWired = true
                if (reporterScope != null) reportersWired = true
            } else {
                if (orchestrator != null && !scrobbleWired) {
                    wireScrobbleTargetsForEnrolled(context, orchestrator)
                    scrobbleWired = true
                }
                if (reporterScope != null && !reportersWired) {
                    wireReportersForEnrolled(context, reporterScope, httpClient)
                    reportersWired = true
                }
            }
        }
    }

    /** Test-only teardown — mirrors [com.voxmachinaaudio.player.network.util.EgressPolicy.resetForTest]'s
     *  idiom for a process-wide singleton's cold-start guard flags. Does NOT
     *  touch [CredentialProviderRegistry]/[AppDatabase]/[TlsTrustLadderRegistry]/
     *  [PlaySessionReporterRegistry] state — callers reset those separately
     *  (same idiom every sibling test suite already uses). */
    @androidx.annotation.VisibleForTesting
    internal fun resetForTest() {
        sweepCompleted = false
        scrobbleWired = false
        reportersWired = false
        inFlightRejections.clear()
    }

    /**
     * The [com.voxmachinaaudio.player.network.NetworkArtAuthInterceptor]
     * resolver — `VoxMachinaApplication` wires this ONCE.
     * Bridges the art side's AUTHORITY key to the
     * stream side's SERVERID key : every call runs a
     * FRESH [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao.byHostAuthorityAndLaneBlocking]
     * read — never a cached authority→serverId map (the
     * fresh-per-call pin covers this bridge lookup; the
     * [CredentialProvider] instance the lookup ultimately returns IS the
     * shared, process-wide [CredentialProviderRegistry]-registered instance —
     * the same one [com.voxmachinaaudio.player.network.stream.NetworkInputStream]
     * resolves via `serverId` — whose own [CredentialProvider.decorateUrl]
     * mints a fresh salt on every invocation; this function does not add a
     * SECOND layer of provider caching on top of the registry's own single
     * source of truth).
     *
     * **Dual-mouth tie-break, BOTH lanes this facade owns.**
     * [authority] alone is never unique (Subsonic + Jellyfin
     * sharing one box's authority AT THE SAME PORT — the uncommon but schema-
     * legal case; the far more common dual-mouth shape, distinct ports per
     * service, already produces distinct `authority` strings and never
     * reaches this tie-break at all). This bridge queries EVERY lane this
     * facade owns (SUBSONIC, JELLYFIN, and PLEX)
     * and, across the UNION of all three lanes' rows, deterministically
     * resolves to the OLDEST enrollment (`createdAt` ascending, first row
     * wins), the same rule whether one lane or several are enrolled.
     */
    fun resolveArtProvider(context: Context, authority: String): CredentialProvider? {
        val dao = AppDatabase.getInstance(context).serverEnrollmentDao()
        val rows = (
            dao.byHostAuthorityAndLaneBlocking(authority, ServerLane.SUBSONIC) +
                dao.byHostAuthorityAndLaneBlocking(authority, ServerLane.JELLYFIN) +
                dao.byHostAuthorityAndLaneBlocking(authority, ServerLane.PLEX)
            ).sortedBy { it.createdAt }
        val serverId = rows.firstOrNull()?.serverId ?: return null
        return CredentialProviderRegistry.lookup(serverId)
    }

    /**
     * The POSITIVE-REJECTION machine. Per-request salted tokens make
     * silent renewal inherent to [SubsonicCredentialProvider] itself (a fresh
     * `s=`/`t=` pair every call, [SubsonicCredentialProvider.onAuthRejected]
     * returning [com.voxmachinaaudio.player.network.credential.RefreshOutcome.NotRefreshable]) —
     * this function is the OTHER half: called by a Subsonic-lane consumer
     * (a library browse call, a scrobble submission) that has already
     * observed an ATTESTED `error.code=40` (a live
     * [com.voxmachinaaudio.player.network.subsonic.SubsonicApiException]
     * with [com.voxmachinaaudio.player.network.subsonic.SubsonicErrorCode.WRONG_CREDENTIALS]
     * on an OpenSubsonic-attested server — the SAME attestation discipline
     * [SubsonicAuthNegotiator] itself enforces). This function re-runs the
     * ladder EXACTLY ONCE (one renegotiation attempt) using the
     * SAME stored credential (nothing new to try — a genuine credential
     * problem re-negotiates to the identical verdict); only if THAT
     * renegotiation ALSO returns [SubsonicAuthNegotiator.Result.CredentialRejected]
     * does [ServerEnrollmentEntity.credentialRejected] flip to `true`. Any
     * OTHER outcome ([SubsonicAuthNegotiator.Result.Success] — a transient
     * blip that cleared on retry — or [SubsonicAuthNegotiator.Result.Exhausted]/
     * [SubsonicAuthNegotiator.Result.VersionIncompatible]/
     * [SubsonicAuthNegotiator.Result.ApiKeyNotOffered], which are NEVER
     * credential verdicts) leaves [ServerEnrollmentEntity.credentialRejected]
     * untouched. Callers own the "ops failure never reaches this method"
     * discipline : a timeout/5xx/unreachable-host
     * failure must never be classified as an attested code-40 in the first
     * place, so it never calls this function at all.
     *
     * Returns the renegotiation's own [SubsonicAuthNegotiator.Result] so a
     * caller can distinguish "renegotiation actually recovered" from "still
     * rejected" without a second store read.
     *
     * **Re-entrant storm guard .** [inFlightRejections] tracks
     * `serverId`s currently mid-renegotiation. A second caller arriving for
     * the SAME `serverId` while one is already in flight (e.g. a browse call
     * and a scrobble submission both observing the same code-40 within the
     * same short window) is a NO-OP — it returns
     * [SubsonicAuthNegotiator.Result.Exhausted] WITHOUT running a second
     * ladder or touching the store a second time. This reuses `Exhausted`'s
     * existing "no verdict reached, nothing to flip" meaning — every caller
     * already treats every non-[SubsonicAuthNegotiator.Result.CredentialRejected]
     * outcome identically (leave [ServerEnrollmentEntity.credentialRejected]
     * untouched), so a skipped-duplicate call is indistinguishable from a
     * genuinely-inconclusive one from every caller's perspective. The FIRST
     * caller's own renegotiation still runs to completion and still flips the
     * verdict normally.
     */
    private val inFlightRejections = ConcurrentHashMap.newKeySet<String>()

    suspend fun handlePositiveCredentialRejection(
        context: Context,
        serverId: String,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
        nowMs: () -> Long = System::currentTimeMillis,
        credentialStore: CredentialStorePort = RealCredentialStore,
    ): SubsonicAuthNegotiator.Result {
        if (!inFlightRejections.add(serverId)) return SubsonicAuthNegotiator.Result.Exhausted
        try {
            val db = AppDatabase.getInstance(context)
            val enrollmentDao = db.serverEnrollmentDao()
            val row = enrollmentDao.byServerId(serverId) ?: return SubsonicAuthNegotiator.Result.Exhausted

            // Lane dispatch: this entry
            // point is the SHARED landing site
            // NetworkApplicationModule.sourceCoordinator's onPositiveCredentialRejection
            // callback wires to BOTH lanes' buildEnrolledLibrarySource branches, and
            // JellyfinPlaySessionReporter's own wire —
            // a Jellyfin serverId falling through into the Subsonic body below
            // would build a SubsonicApiClient and negotiate the WRONG protocol
            // against a Jellyfin host entirely.
            if (row.lane == ServerLane.JELLYFIN) {
                return handlePositiveCredentialRejectionJellyfin(enrollmentDao, serverId)
            }
            if (row.lane == ServerLane.PLEX) {
                return handlePositiveCredentialRejectionPlex(enrollmentDao, serverId)
            }

            val dossierDao = db.serverEndpointDossierDao()
            val credential = credentialStore.load(context, serverId)
            if (credential !is NetworkCredential.UsernamePassword) return SubsonicAuthNegotiator.Result.Exhausted

            val override = negotiatedSchemeFor(dossierDao, serverId)
            val client = SubsonicApiClient(row.hostAuthority, httpClient)
            val result = SubsonicAuthNegotiator.negotiate(
                client = client,
                hostAuthority = row.hostAuthority,
                username = credential.username,
                secret = credential.password,
                override = override,
            ) { negotiated ->
                dossierDao.recordWitness(
                    serverId = serverId,
                    lane = ServerLane.SUBSONIC,
                    endpointClass = SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH,
                    serverVersionOrBuild = negotiated.apiVersion,
                    rangeSupported = null,
                    attestationSource = AttestationSource.LIVE_PROBE,
                    attestedAtMs = nowMs(),
                    negotiatedScheme = negotiated.scheme.name,
                )
            }

            if (result == SubsonicAuthNegotiator.Result.CredentialRejected) {
                enrollmentDao.setCredentialRejected(serverId, true)
            }
            return result
        } finally {
            inFlightRejections.remove(serverId)
        }
    }

    /**
     * Jellyfin-lane twin of the Subsonic body above.
     * Unlike Subsonic's per-request-salted [SubsonicCredentialProvider], the
     * Jellyfin lane has NO ladder to RE-RUN here: [JellyfinCredentialProvider]'s
     * own [JellyfinCredentialProvider.onAuthRejected] state machine already
     * performed every renewal attempt this credential is ever going to get
     * (see that class's own KDoc "Two-shape onAuthRejected branch") BEFORE
     * either live consumer — [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]'s
     * browse-401 branch, or
     * [com.voxmachinaaudio.player.network.jellyfin.JellyfinPlaySessionReporter]'s
     * report-401 branch — ever calls the shared `onPositiveCredentialRejection`
     * wire that lands here; both call sites gate their own call on
     * [JellyfinCredentialProvider.hasPositivelyRejected] already reading
     * `true`. This function's job is therefore only to READ that
     * already-latched verdict and persist it — a registry miss, or (in
     * principle, defensively) a provider that has not actually latched, is
     * [SubsonicAuthNegotiator.Result.Exhausted] ("no verdict reached, nothing
     * to flip"), never a crash. Shares the caller's [inFlightRejections] storm
     * guard with the Subsonic body — both lanes key it by `serverId`, and a
     * given `serverId` belongs to exactly one lane by construction, so the
     * two bodies never contend over the SAME key.
     */
    private suspend fun handlePositiveCredentialRejectionJellyfin(
        enrollmentDao: ServerEnrollmentDao,
        serverId: String,
    ): SubsonicAuthNegotiator.Result {
        val provider = CredentialProviderRegistry.lookup(serverId) as? JellyfinCredentialProvider
            ?: return SubsonicAuthNegotiator.Result.Exhausted
        if (!provider.hasPositivelyRejected()) return SubsonicAuthNegotiator.Result.Exhausted
        enrollmentDao.setCredentialRejected(serverId, true)
        return SubsonicAuthNegotiator.Result.CredentialRejected
    }

    /**
     * Plex-lane twin of [handlePositiveCredentialRejectionJellyfin].
     * [PlexCredentialProvider.onAuthRejected]'s
     * own five-case state machine (class KDoc) already performs every
     * renewal attempt this credential will ever get, including the real
     * nonce→assertion→token rotation, BEFORE
     * [com.voxmachinaaudio.player.network.plex.PlexLibrarySource]'s
     * browse-401 branch or [PlexTimelineReporter]'s report-401 branch ever
     * calls the shared `onPositiveCredentialRejection` wire that lands here
     * — both call sites gate their own call on
     * [PlexCredentialProvider.hasPositivelyRejected] already reading `true`.
     * This function's job is therefore only to READ that already-latched
     * verdict and persist it, identically to the Jellyfin twin.
     */
    private suspend fun handlePositiveCredentialRejectionPlex(
        enrollmentDao: ServerEnrollmentDao,
        serverId: String,
    ): SubsonicAuthNegotiator.Result {
        val provider = CredentialProviderRegistry.lookup(serverId) as? PlexCredentialProvider
            ?: return SubsonicAuthNegotiator.Result.Exhausted
        if (!provider.hasPositivelyRejected()) return SubsonicAuthNegotiator.Result.Exhausted
        enrollmentDao.setCredentialRejected(serverId, true)
        return SubsonicAuthNegotiator.Result.CredentialRejected
    }

    /**
     * Minimal read path for the Edit-credentials dialog's initial state.
     * Starting every edit at `authScheme = null` ("Auto") would discard the dossier's
     * persisted [com.voxmachinaaudio.player.data.db.ServerEndpointDossierEntity.negotiatedScheme] —
     * a server enrolled via the Advanced "Legacy password" override would become
     * permanently un-editable, because Auto's own ladder NEVER
     * reaches [SubsonicAuthScheme.LegacyPassword] (manual-override-only by
     * construction) — re-entry with a corrected password would still fail,
     * misdirecting the listener toward the re-prompt path instead of
     * the Advanced picker that would actually work.
     *
     * Returns `(username, initialAuthScheme)`:
     * - `username` — the stored [NetworkCredential.UsernamePassword.username],
     *   or `""` if no credential is on file yet (e.g. a
     *   [ServerEnrollmentEntity.needsCredentials] row). The PASSWORD never
     *   round-trips to this accessor's return value at all — [CredentialStorePort.load]
     *   is consulted here only for its username half; UI state built from
     *   this pair can never carry a live secret (password
     *   never round-trips to glass).
     * - `initialAuthScheme` — `null` ("Auto") EXCEPT for two schemes Edit must
     *   re-seed:
     *   1. [SubsonicAuthScheme.LegacyPassword] — Auto-UNREACHABLE by
     *      construction (manual-override-only), so an Edit that dropped
     *      to Auto would never re-reach it.
     *   2. [SubsonicAuthScheme.ApiKey] —
     *      The credential FORM is now scheme-VARIANT: an
     *      ApiKey row must reopen in its no-username "API key" shape, not Auto's
     *      username+password shape. Restoring it never NARROWS the reachable
     *      rungs: WHERE THE RUNG LOOP IS REACHED, forcing an ApiKey override
     *      yields the identical candidate list as Auto in every attestation
     *      state — `[ApiKey, TokenSalt]` attested, `[TokenSalt]` not
     *      ([SubsonicAuthNegotiator.rungsFor]) — unlike forcing TokenSalt (which
     *      WOULD drop the ApiKey rung). One deliberate divergence from Auto
     *      exists ABOVE the rung loop, not from any narrowing: on a WITNESSED
     *      non-offer (a received extension list lacking apiKeyAuthentication),
     *      [SubsonicAuthNegotiator.negotiate]'s short-circuit returns
     *      [SubsonicAuthNegotiator.Result.ApiKeyNotOffered] for override=ApiKey
     *      where Auto would instead attempt TokenSalt — the intended, truthful
     *      outcome ("choose Token or Legacy in Advanced", with Advanced already
     *      force-expanded), not a regression. An UNWITNESSED fingerprint no
     *      longer diverges at all : both fall through to
     *      `[TokenSalt]`.
     *   [SubsonicAuthScheme.TokenSalt] is deliberately NOT restored: its form
     *   is identical to Auto's (username+password), so there is no shape to
     *   correct, and forcing it would narrow re-negotiation. "Re-entry defaults
     *   to the shape that actually worked."
     */
    suspend fun editDefaultsFor(
        context: Context,
        serverId: String,
        credentialStore: CredentialStorePort = RealCredentialStore,
    ): Pair<String, SubsonicAuthScheme?> {
        val username = (credentialStore.load(context, serverId) as? NetworkCredential.UsernamePassword)
            ?.username
            .orEmpty()
        val dossierDao = AppDatabase.getInstance(context).serverEndpointDossierDao()
        val persisted = dossierDao.byKey(serverId, SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH)
            ?.negotiatedScheme
            ?.let { runCatching { SubsonicAuthScheme.valueOf(it) }.getOrNull() }
        val initialAuthScheme = persisted.takeIf {
            it == SubsonicAuthScheme.LegacyPassword || it == SubsonicAuthScheme.ApiKey
        }
        return username to initialAuthScheme
    }

    // Jellyfin lane. The negotiation shape is structurally distinct from Subsonic's (two independent
    // rungs, not a priority ladder; see JellyfinAuthNegotiator's class KDoc), so
    // [enroll]/[editCredentials] below are OVERLOADS sharing their Subsonic-shaped
    // siblings' names, not a second facade object; Kotlin overload resolution is
    // the dispatch. The internal machinery (persistence, TOFU carries, cold-start
    // rehydration, unenroll, resolveArtProvider) is unified across both lanes at the
    // sites named in this file's own class KDoc.

    /**
     * The two ways an operator supplies Jellyfin credentials at enroll/edit
     * time  — mirrors [JellyfinCredentialShape]'s own two-shape split,
     * one layer up (this is the CALLER-SUPPLIED input; [JellyfinCredentialShape]
     * is the PROVIDER-HELD state the Jellyfin-shaped [enroll]/[editCredentials]
     * overloads derive from it after a successful negotiation).
     */
    sealed interface JellyfinEnrollCredentials {
        /** `AuthenticateByName` rung — this facade runs the negotiation
         *  itself (mirrors [enroll]'s own single-call shape).
         *
         *  **[toString] override.** Mirrors
         *  [JellyfinCredentialShape.Password]'s own redaction discipline;
         *  never rely on the default `data class` [toString], which would
         *  otherwise print [password] verbatim into any log/exception
         *  message/crash report this value transits on its way from the
         *  enroll dialog to the negotiator. */
        data class Password(val username: String, val password: String) : JellyfinEnrollCredentials {
            override fun toString(): String = "Password(username=$username, password=<redacted>)"
        }

        /**
         * The Quick Connect completion rung. **By design (the UI
         * layer owns the poll loop; do NOT build an unbounded internal
         * loop), this facade does NOT drive `/QuickConnect/Initiate` or the
         * poll sequence** — the caller/UI layer calls
         * [JellyfinAuthNegotiator.initiateQuickConnect]/[JellyfinAuthNegotiator.pollQuickConnectOnce]
         * directly (both are read-only pre-enroll probes; `network.*` is
         * `internal`, module-visible, so the UI layer may wrap them in
         * [EgressPolicy.withProvisionalEnrollmentAdmission] itself for the
         * same lawful enrollment-window reason [enroll]'s own note
         * documents) until [JellyfinAuthNegotiator.QuickConnectPollOutcome.Approved]
         * lands, then hands [secret] here. This function performs ONLY the
         * final `AuthenticateWithQuickConnect` token exchange
         * ([JellyfinAuthNegotiator.completeQuickConnect]) — the ONE call in
         * the whole Quick Connect sequence whose success this facade must
         * observe directly, because it is the sole source of the
         * [JellyfinAuthNegotiator.NegotiatedAuth] this facade's own
         * `onNegotiated` dossier-write binding needs (mirroring how
         * [enroll] receives its own negotiated dossier tuple from
         * [SubsonicAuthNegotiator.negotiate]'s identical callback shape).
         *
         *  **[toString] override.** [secret] is the Quick Connect
         *  one-time exchange code — shorter-lived than a password, but a
         *  live credential mid-exchange all the same; redacted for the
         *  identical reason [Password] is.
         */
        data class QuickConnectSecret(val secret: String) : JellyfinEnrollCredentials {
            override fun toString(): String = "QuickConnectSecret(secret=<redacted>)"
        }
    }

    /**
     * Manual-add enrollment sequence for the Jellyfin lane — [enroll]'s
     * Jellyfin-shaped overload (shares the [enroll] name
     * with the Subsonic-shaped overload above; see that overload's own KDoc
     * for why this is compile-time overload resolution, not a sealed-lane
     * dispatch). [baseUrl] is canonicalized identically
     * ([canonicalAuthorityOrNull]) and stored VERBATIM as
     * [ServerEnrollmentEntity.hostAuthority]. The negotiation itself runs
     * inside [EgressPolicy.withProvisionalEnrollmentAdmission] exactly as
     * Subsonic's (the lawful enrollment-window exception, unchanged);
     * only [JellyfinAuthNegotiator.Result.Success] reaches [persistAndWire] —
     * a [JellyfinAuthNegotiator.Result.CredentialRejected]/[JellyfinAuthNegotiator.Result.Unreachable]
     * verdict persists nothing (ladder-failure-persists-nothing, [enroll]'s
     * own discipline carried verbatim). [JellyfinAuthNegotiator.Result.Unreachable]
     * maps onto [EnrollOutcome.Exhausted] — Jellyfin has no multi-rung
     * "exhausted every rung" concept of its own (a single password/QC
     * exchange either succeeds, is rejected, or fails for ops reasons), but
     * [EnrollOutcome.Exhausted]'s existing caller-facing meaning ("no
     * verdict reached, nothing persisted, not a credential verdict") already
     * covers it exactly; [EnrollOutcome.VersionIncompatible] never occurs on
     * this lane.
     *
     * **Confirm-before-credentials .** An UNAUTHENTICATED
     * `GET /System/Info/Public` confirm runs BEFORE any credential-bearing
     * request. The address being enrolled may be nothing more than a
     * discovery hint (a UDP broadcast reply's self-reported guess — never an
     * authority, [com.voxmachinaaudio.player.network.jellyfin.JellyfinDiscoveryHint]'s
     * own KDoc), and a listener's password must never be POSTed at an
     * address whose liveness and Jellyfin-ness were never witnessed. Confirm
     * failure returns the existing typed ops-failure path
     * ([EnrollOutcome.Exhausted], via [maybeTlsFirstContact]'s TLS
     * disambiguation) — never a credential-shaped outcome. Bounded by the
     * client's own timeout configuration (10s per phase); the confirmed
     * fingerprint is handed to the negotiator as `prefetchedFingerprint`, so
     * the wire still carries exactly one fingerprint GET per enrollment.
     *
     * **Reverse-proxy Authorization stripping — ONE failure mode spanning
     * confirm AND stream .** A reverse
     * proxy that strips or fails to forward the `Authorization` header
     * passes this unauthenticated confirm untouched, and Jellyfin's
     * `AuthenticateByName` POST itself may also succeed (the credential
     * rides the request BODY plus the `X-Emby-Authorization`-style header
     * this lane sends — proxies rarely strip a custom header) — so
     * ENROLLMENT CAN SUCCEED while every LATER authenticated browse/stream
     * request 401s at the proxy. That later 401 is NOT a wrong-password
     * verdict: [JellyfinCredentialProvider]'s silent-renewal machine will
     * re-authenticate successfully and still be refused, and recourse copy
     * on the stream-time surface must teach the proxy cause rather than
     * misattribute to the listener's credentials (see
     * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason]'s
     * `userVisibleCopy` and [JellyfinCredentialProvider]'s own class KDoc).
     */
    suspend fun enroll(
        context: Context,
        baseUrl: String,
        friendlyName: String,
        credentials: JellyfinEnrollCredentials,
        reporterScope: CoroutineScope,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
        serverIdFactory: () -> String = { UUID.randomUUID().toString() },
        nowMs: () -> Long = System::currentTimeMillis,
        credentialStore: CredentialStorePort = RealCredentialStore,
        /** Test/UI-injectable — production callers omit this and let
         *  [jellyfinDeviceIdentity] resolve the real install identity. */
        deviceIdentity: JellyfinDeviceIdentity? = null,
        /** TOFU first-contact accept — see [enroll]'s own KDoc for this
         *  parameter's exact meaning; identical contract, Jellyfin-lane. */
        confirmedSpkiSha256: String? = null,
    ): EnrollOutcome {
        val (hostAuthority, serverId) = mintEnrollmentKeys(baseUrl, serverIdFactory) ?: return EnrollOutcome.InvalidBaseUrl
        val identity = deviceIdentity ?: jellyfinDeviceIdentity(context)
        val client = JellyfinApiClient(hostAuthority, httpClient)
        val db = AppDatabase.getInstance(context)
        val dossierDao = db.serverEndpointDossierDao()

        // Retry-with-confirmed-fingerprint pre-write: see the Subsonic overload's own
        // identical KDoc note.
        preWriteConfirmedPinIfNeeded(db, hostAuthority, serverId, confirmedSpkiSha256, nowMs)

        var negotiatedAuth: JellyfinAuthNegotiator.NegotiatedAuth? = null
        // D4 schema support  — the confirm probe's own
        // JellyfinSystemInfoPublic.serverId (machineIdentifier), captured
        // outside the withProvisionalEnrollmentAdmission lambda so
        // persistAndWire can read it below (mirrors negotiatedAuth's own
        // capture idiom, one line up).
        var jellyfinServerFingerprint: String? = null
        val onNegotiated: suspend (JellyfinAuthNegotiator.NegotiatedAuth) -> Unit = { negotiated ->
            negotiatedAuth = negotiated
            dossierDao.recordWitness(
                serverId = serverId,
                lane = ServerLane.JELLYFIN,
                endpointClass = JellyfinAuthNegotiator.ENDPOINT_CLASS_AUTH,
                serverVersionOrBuild = negotiated.serverVersionOrBuild,
                rangeSupported = null,
                attestationSource = AttestationSource.LIVE_PROBE,
                attestedAtMs = nowMs(),
                negotiatedScheme = negotiated.credentialShape.name,
            )
        }

        // Identical lawful enrollment-window exception as the
        // Subsonic overload.
        val result = EgressPolicy.withProvisionalEnrollmentAdmission(hostAuthority) {
            // Confirm-before-credentials gate: see this
            // function's own KDoc. Unauthenticated liveness/identity confirm
            // FIRST; only a positive confirm admits the credential-bearing
            // exchange below. The confirmed fingerprint is passed through as
            // prefetchedFingerprint so no second GET is issued.
            val confirmed = JellyfinAuthNegotiator.fingerprint(client, identity)
            jellyfinServerFingerprint = confirmed?.serverId
            if (confirmed == null) {
                JellyfinAuthNegotiator.Result.Unreachable
            } else when (credentials) {
                is JellyfinEnrollCredentials.Password ->
                    JellyfinAuthNegotiator.negotiatePassword(
                        client, identity, credentials.username, credentials.password,
                        prefetchedFingerprint = confirmed,
                        onNegotiated = onNegotiated,
                    )
                is JellyfinEnrollCredentials.QuickConnectSecret ->
                    JellyfinAuthNegotiator.completeQuickConnect(
                        client, identity, credentials.secret,
                        prefetchedFingerprint = confirmed,
                        onNegotiated = onNegotiated,
                    )
            }
        }

        rollbackConfirmedPinIfNeeded(db, hostAuthority, serverId, confirmedSpkiSha256, succeeded = result is JellyfinAuthNegotiator.Result.Success)

        return when (result) {
            is JellyfinAuthNegotiator.Result.Success -> {
                // Result.Success's own contract: onNegotiated has already run.
                val negotiated = negotiatedAuth!!
                persistAndWire(
                    context = context,
                    serverId = serverId,
                    hostAuthority = hostAuthority,
                    friendlyName = friendlyName,
                    shape = shapeFor(credentials),
                    initialToken = negotiated.accessToken,
                    credentialToStore = credentialToStoreFor(credentials, negotiated),
                    reporterScope = reporterScope,
                    identity = identity,
                    httpClient = httpClient,
                    nowMs = nowMs,
                    credentialStore = credentialStore,
                    confirmedSpkiSha256 = confirmedSpkiSha256,
                    serverFingerprint = jellyfinServerFingerprint,
                )
                attemptReattachment(context, db, serverId, jellyfinServerFingerprint, ServerLane.JELLYFIN)
                EnrollOutcome.Success(serverId)
            }
            JellyfinAuthNegotiator.Result.CredentialRejected -> EnrollOutcome.CredentialRejected
            JellyfinAuthNegotiator.Result.Unreachable ->
                maybeTlsFirstContact(hostAuthority, confirmedSpkiSha256) ?: EnrollOutcome.Exhausted
        }
    }

    /**
     * Credential re-entry for an already-enrolled Jellyfin `serverId` —
     * [editCredentials]'s Jellyfin-shaped overload (shares its
     * name with the Subsonic-shaped overload above). Re-runs whichever rung
     * [credentials] names and, on success, unwinds then re-wires
     * [CredentialProviderRegistry] + [PlaySessionReporterRegistry]
     * with the same unregister-before-register discipline. Clears
     * [ServerEnrollmentEntity.needsCredentials]/[ServerEnrollmentEntity.credentialRejected]
     * on success. `serverId` must resolve to a [ServerLane.JELLYFIN] row —
     * any other lane (including "not enrolled at all") returns
     * [EnrollOutcome.NotEnrolled], mirroring the Subsonic overload's own
     * unenrolled-serverId contract.
     *
     * **Exempt from the confirm-before-credentials gate.**
     * The Jellyfin [enroll] overload's gate exists
     * because a fresh enroll may target a bare discovery hint — an address
     * whose liveness and Jellyfin-ness were never witnessed. This function
     * operates on `row.hostAuthority`, a value durably confirmed at original
     * enrollment (that enroll's own confirm + successful negotiation) —
     * never a discovery hint — so the gate's precondition (unwitnessed
     * address) does not hold here.
     */
    suspend fun editCredentials(
        context: Context,
        serverId: String,
        credentials: JellyfinEnrollCredentials,
        reporterScope: CoroutineScope,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
        nowMs: () -> Long = System::currentTimeMillis,
        credentialStore: CredentialStorePort = RealCredentialStore,
        deviceIdentity: JellyfinDeviceIdentity? = null,
        confirmedSpkiSha256: String? = null,
    ): EnrollOutcome {
        val db = AppDatabase.getInstance(context)
        val row = db.serverEnrollmentDao().byServerId(serverId)?.takeIf { it.lane == ServerLane.JELLYFIN }
            ?: return EnrollOutcome.NotEnrolled
        val identity = deviceIdentity ?: jellyfinDeviceIdentity(context)
        val client = JellyfinApiClient(row.hostAuthority, httpClient)
        val dossierDao = db.serverEndpointDossierDao()

        var negotiatedAuth: JellyfinAuthNegotiator.NegotiatedAuth? = null
        val onNegotiated: suspend (JellyfinAuthNegotiator.NegotiatedAuth) -> Unit = { negotiated ->
            negotiatedAuth = negotiated
            dossierDao.recordWitness(
                serverId = serverId,
                lane = ServerLane.JELLYFIN,
                endpointClass = JellyfinAuthNegotiator.ENDPOINT_CLASS_AUTH,
                serverVersionOrBuild = negotiated.serverVersionOrBuild,
                rangeSupported = null,
                attestationSource = AttestationSource.LIVE_PROBE,
                attestedAtMs = nowMs(),
                negotiatedScheme = negotiated.credentialShape.name,
            )
        }

        val result = EgressPolicy.withProvisionalEnrollmentAdmission(row.hostAuthority) {
            when (credentials) {
                is JellyfinEnrollCredentials.Password ->
                    JellyfinAuthNegotiator.negotiatePassword(client, identity, credentials.username, credentials.password, onNegotiated = onNegotiated)
                is JellyfinEnrollCredentials.QuickConnectSecret ->
                    JellyfinAuthNegotiator.completeQuickConnect(client, identity, credentials.secret, onNegotiated = onNegotiated)
            }
        }

        return when (result) {
            is JellyfinAuthNegotiator.Result.Success -> {
                val negotiated = negotiatedAuth!!
                credentialStore.store(context, serverId, credentialToStoreFor(credentials, negotiated))
                if (confirmedSpkiSha256 != null) {
                    TlsTrustLadderRegistry.recordOrConfirmPin(db.tlsPinDao(), row.hostAuthority, serverId, confirmedSpkiSha256, nowMs())
                }
                unwireLiveSitesJellyfin(serverId)
                wireLiveSites(context, serverId, row.hostAuthority, shapeFor(credentials), negotiated.accessToken, reporterScope, identity, httpClient)
                db.serverEnrollmentDao().setNeedsCredentials(serverId, false)
                db.serverEnrollmentDao().setCredentialRejected(serverId, false)
                EnrollOutcome.Success(serverId)
            }
            JellyfinAuthNegotiator.Result.CredentialRejected -> EnrollOutcome.CredentialRejected
            // NOT wired to maybeTlsFirstContact; see
            // editCredentials' own identical KDoc note (Subsonic sibling)
            // for why this row's edit path is scoped OUT of the pre-write-
            // before-negotiate retry mechanism.
            JellyfinAuthNegotiator.Result.Unreachable -> EnrollOutcome.Exhausted
        }
    }

    /**
     * The disambiguation step every `Exhausted`/`Unreachable`
     * branch above routes through. **Traced shape :**
     * neither [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator.negotiate]
     * nor [com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator]'s
     * `negotiatePassword`/`completeQuickConnect` ever hand this facade the
     * exception a failed call raised — every one of their own internal calls
     * is wrapped in `runCatching { ... }.getOrNull()`, so a
     * [com.voxmachinaaudio.player.network.trust.TlsTrustLadder.PinRequiredException]
     * (or the [javax.net.ssl.SSLHandshakeException] JSSE wraps it in) is
     * discarded at THAT layer, long before it could ever reach a `catch`
     * block here — there is no "match on the real shape" available at this
     * facade, because no shape survives. The lawful fix is therefore not a
     * pattern match but an INDEPENDENT re-probe: when negotiation returns its
     * generic "no verdict reached" outcome AND the caller has not already
     * supplied a first-contact accept this call (an accept-then-still-fails
     * retry must not loop back into [EnrollOutcome.TlsFirstContact] a second
     * time — that path's own retry is the caller re-invoking with the SAME
     * `confirmedSpkiSha256`, which lands in [persistAndWire]
     * on a genuine [SubsonicAuthNegotiator.Result.Success]/[JellyfinAuthNegotiator.Result.Success],
     * never back through here), [TlsFirstContactInspector.inspect] answers
     * the question the negotiator's own swallowed exception can no longer
     * answer: is this endpoint's chain self-signed (surface the fingerprint)
     * or genuinely unreachable (leave the outcome as `Exhausted`)?
     *
     * Returns `null` (never [EnrollOutcome.TlsFirstContact]) for every
     * outcome OTHER than [TlsFirstContactInspector.Result.SelfSigned] — a
     * system-trusted or ops-failure probe result means the caller's own
     * `Exhausted`/`Unreachable` outcome was already correct and this
     * function contributes nothing.
     */
    private suspend fun maybeTlsFirstContact(
        hostAuthority: String,
        confirmedSpkiSha256: String?,
    ): EnrollOutcome.TlsFirstContact? {
        if (confirmedSpkiSha256 != null) return null
        val endpoint = TlsTrustLadderRegistry.hostAndPort(hostAuthority) ?: return null
        // The inspector's raw first-contact socket is
        // gated on EgressPolicy admission. This probe runs AFTER the negotiate
        // call's own provisional window has already closed, and the host is by
        // definition not yet enrolled (an Exhausted verdict is precisely why we
        // are here) — so a naive gate would refuse this legitimate self-signed
        // remote and mislabel it Exhausted/unreachable. Reopen a fresh
        // per-authority admission window (refcounted, self-closing try/finally)
        // for exactly the duration of the probe, keyed by the SAME hostAuthority
        // under negotiation, so isAdmitted's a2 path admits it. reConfirmPin
        // needs no such window — it probes an already-enrolled row, admitted via
        // the enrolled a2 path directly.
        val inspected = EgressPolicy.withProvisionalEnrollmentAdmission(hostAuthority) {
            TlsFirstContactInspector.inspect(endpoint.host, endpoint.port)
        }
        return when (inspected) {
            is TlsFirstContactInspector.Result.SelfSigned ->
                EnrollOutcome.TlsFirstContact(endpoint.host, endpoint.port, inspected.spkiSha256)
            TlsFirstContactInspector.Result.SystemTrusted, TlsFirstContactInspector.Result.OpsFailure -> null
        }
    }

    /** [reConfirmPin]'s typed verdict for the settings-only
     *  rung-4 re-confirm round trip. */
    sealed interface ReConfirmOutcome {
        /** A fresh fingerprint is ready for the operator's explicit accept —
         *  the UI shows [spkiSha256] and, on accept, calls
         *  [confirmReConfirmedPin]. */
        data class NeedsAccept(val host: String, val port: Int, val spkiSha256: String) : ReConfirmOutcome

        /** The endpoint's chain now validates against system trust (a
         *  public-CA rotation, or the operator restored the ORIGINAL
         *  certificate) — no TOFU pin is needed any more; the
         *  [com.voxmachinaaudio.player.network.trust.TrustChangedRegistry]
         *  flag is cleared directly, no accept step required. */
        data object NowSystemTrusted : ReConfirmOutcome
        data object OpsFailure : ReConfirmOutcome
        data object NotEnrolled : ReConfirmOutcome
    }

    /**
     * Settings/enroll-only rung-4 re-confirm.
     * Reachable ONLY from the server card's re-confirm
     * affordance, on explicit user action — NEVER a prompt on a hot path
     * (re-confirm lives in settings/enroll UI only). Runs its OWN
     * [TlsFirstContactInspector] capture (never reuses a stale fingerprint —
     * the whole point of a re-confirm is witnessing the CURRENT state of the
     * endpoint).
     */
    suspend fun reConfirmPin(context: Context, serverId: String): ReConfirmOutcome {
        val db = AppDatabase.getInstance(context)
        val row = db.serverEnrollmentDao().byServerId(serverId) ?: return ReConfirmOutcome.NotEnrolled
        val endpoint = TlsTrustLadderRegistry.hostAndPort(row.hostAuthority) ?: return ReConfirmOutcome.OpsFailure
        return when (val inspected = TlsFirstContactInspector.inspect(endpoint.host, endpoint.port)) {
            is TlsFirstContactInspector.Result.SelfSigned ->
                ReConfirmOutcome.NeedsAccept(endpoint.host, endpoint.port, inspected.spkiSha256)
            TlsFirstContactInspector.Result.SystemTrusted -> {
                TrustChangedRegistry.clear(serverId)
                ReConfirmOutcome.NowSystemTrusted
            }
            TlsFirstContactInspector.Result.OpsFailure -> ReConfirmOutcome.OpsFailure
        }
    }

    /**
     * [reConfirmPin]'s completion half — the UI's explicit-accept step,
     * called with the [ReConfirmOutcome.NeedsAccept] fingerprint the
     * operator confirmed. Writes the new pin via [TlsTrustLadderRegistry.recordOrConfirmPin]
     * (ownership-preserving, that method's own KDoc) and clears
     * [TrustChangedRegistry]'s transient flag for this row. A missing
     * enrollment row (removed between [reConfirmPin] and this call) is a
     * silent no-op — nothing to confirm against any more.
     */
    suspend fun confirmReConfirmedPin(
        context: Context,
        serverId: String,
        spkiSha256: String,
        nowMs: () -> Long = System::currentTimeMillis,
    ) {
        val db = AppDatabase.getInstance(context)
        val row = db.serverEnrollmentDao().byServerId(serverId) ?: return
        TlsTrustLadderRegistry.recordOrConfirmPin(db.tlsPinDao(), row.hostAuthority, serverId, spkiSha256, nowMs())
        TrustChangedRegistry.clear(serverId)
    }

    /**
     * Shared `hostAuthority`/`serverId` minting preamble for [enroll]'s two
     * overloads (a plain private helper returning a
     * positional pair, NOT a lane abstraction: it never dispatches on lane,
     * carries no per-lane data, and both overloads call it identically).
     * Returns `null` when [baseUrl] fails [canonicalAuthorityOrNull] —
     * callers map that directly to [EnrollOutcome.InvalidBaseUrl].
     */
    private fun mintEnrollmentKeys(baseUrl: String, serverIdFactory: () -> String): Pair<String, String>? {
        val hostAuthority = canonicalAuthorityOrNull(baseUrl) ?: return null
        return hostAuthority to serverIdFactory()
    }

    /**
     * The retry-with-confirmed-fingerprint PRE-write half, shared by both
     * [enroll] overloads
     * A caller re-invoking
     * `enroll()` with `confirmedSpkiSha256` (the operator's explicit accept
     * of a PRIOR [EnrollOutcome.TlsFirstContact] this same `serverId`'s
     * earlier attempt never persisted) must have the pin recorded BEFORE
     * this call's own negotiate ladder runs — the handshake would otherwise
     * hit the identical rung-3 `PinRequiredException` a second time
     * ([persistAndWire]'s own "ladder-failure persists nothing" applies to
     * the LADDER's persistence, not to this caller-CONFIRMED, never-silent
     * pre-write). Rolled back by [rollbackConfirmedPinIfNeeded] on any
     * non-success verdict.
     */
    private suspend fun preWriteConfirmedPinIfNeeded(
        db: AppDatabase,
        hostAuthority: String,
        serverId: String,
        confirmedSpkiSha256: String?,
        nowMs: () -> Long,
    ) {
        if (confirmedSpkiSha256 != null) {
            TlsTrustLadderRegistry.registerEnrollment(hostAuthority, serverId)
            TlsTrustLadderRegistry.recordOrConfirmPin(db.tlsPinDao(), hostAuthority, serverId, confirmedSpkiSha256, nowMs())
        }
    }

    /**
     * [preWriteConfirmedPinIfNeeded]'s rollback half, shared by both [enroll]
     * overloads — "no orphan pins". The DAO delete is keyed on
     * THIS attempt's OWN `serverId`, so it is ALWAYS safe and runs UNGATED:
     * a concurrent registration for the same (host, port) endpoint owns a
     * DIFFERENT `serverId` and its rows are untouched. (Gating
     * this delete on mirror-slot ownership would fail under a double-first-
     * contact race — two racing enroll attempts against the same endpoint,
     * the loser's `recordOrConfirmPin` having written its dao row but NOT
     * won the mirror slot per "ownership is never reassigned by a pin
     * write" — orphaning the loser's pin row forever.) The
     * in-memory mirror-slot unregister STAYS ownership-gated — the slot is
     * (host, port)-keyed, not `serverId`-keyed, and may legitimately be
     * owned by a different, still-live registration for the same endpoint
     * (dual-mouth precedent). [succeeded] is the caller's own ladder verdict
     * (`result is ...Result.Success`) — this helper is verdict-type-agnostic
     * on purpose, since Subsonic and Jellyfin negotiate distinct `Result`
     * sealed types.
     */
    private suspend fun rollbackConfirmedPinIfNeeded(
        db: AppDatabase,
        hostAuthority: String,
        serverId: String,
        confirmedSpkiSha256: String?,
        succeeded: Boolean,
    ) {
        if (confirmedSpkiSha256 != null && !succeeded) {
            db.tlsPinDao().deleteForServer(serverId)
            // Ownership-gated through the shared [unregisterMirrorSlotIfOwning]
            // helper below; see the helper's own KDoc for the rationale.
            unregisterMirrorSlotIfOwning(hostAuthority, serverId)
        }
    }

    /**
     * Unregister the (host, port) mirror slot for [hostAuthority] ONLY if
     * [serverId] still owns it — dual-mouth safe. Two enrollment
     * rows CAN share one (host, port) mirror slot ([TlsTrustLadderRegistry]'s
     * own KDoc); an UNGATED [TlsTrustLadderRegistry.unregisterEnrollment]
     * here would strip a SURVIVOR row's TOFU pin whenever the calling row is
     * not the slot's current owner. Shared by [unenroll]'s own row-ownership gate and
     * [rollbackConfirmedPinIfNeeded]'s identical gate.
     */
    private fun unregisterMirrorSlotIfOwning(hostAuthority: String, serverId: String) {
        val endpoint = TlsTrustLadderRegistry.hostAndPort(hostAuthority) ?: return
        if (TlsTrustLadderRegistry.lookup(endpoint.host, endpoint.port)?.serverId == serverId) {
            TlsTrustLadderRegistry.unregisterEnrollment(hostAuthority)
        }
    }

    /**
     * D4 corroborated reattachment: candidates match on `(lane, serverFingerprint)`
     * alone (a same-hostAuthority requirement would defeat the DHCP-move case
     * this exists to serve). Called by
     * the Jellyfin and Plex [enroll] overloads immediately after
     * [persistAndWire] commits the freshly-minted `newServerId`'s enrollment
     * row — never before, so a reattachment can only ever re-key witness rows
     * onto a `serverId` that is already a real, live enrollment. The Subsonic
     * overload does NOT call this function (see "Scope truth" below).
     *
     * **Evaluation order (lane
     * filters BEFORE cardinality).** Three gates, in this exact order:
     * 1. **Fingerprint precondition.** [newFingerprint] must be non-null — a
     *    fresh enrollment that itself failed to negotiate a fingerprint
     *    corroborates nothing, so this is a no-op before any DAO read at all.
     * 2. **Identity + lane sourcing.** Candidates are
     *    [com.voxmachinaaudio.player.data.db.AbandonedServerIdentityEntity]
     *    dead-letter rows whose own `lane` equals [lane] (the enrolling
     *    call's own lane, a compile-time discriminant known before any DAO
     *    read — a Subsonic dead-letter row is structurally invisible to a
     *    Jellyfin re-enroll's own reattachment attempt, and vice versa) AND
     *    whose `serverFingerprint` matches [newFingerprint] EXACTLY
     *    ([com.voxmachinaaudio.player.data.db.AbandonedServerIdentityDao.byFingerprintAndLane]).
     *    **Sourced by identity, not by `hostAuthority`.** A
     *    candidate read keyed on `byHostAuthority(hostAuthority)` — the
     *    ENROLLING call's NEW address — so a server that moved address
     *    (DHCP) would carry its dead-letter row under its OLD `hostAuthority`
     *    and be excluded before fingerprint corroboration ever ran.
     *    Sourcing by fingerprint routes around the changed address:
     *    the stable identity is what should survive a move, not the
     *    ephemeral one.
     * 3. **Cardinality .** Exactly ONE
     *    candidate must survive step 2, or this is a no-op — `>1` is an
     *    unresolvable identity ambiguity (which abandoned identity is this
     *    fresh enrollment actually reviving? Drop, not guess — no
     *    `hostAuthority` tiebreaker), `0` is the ordinary fresh-identity case
     *    (including a legacy dead-letter row: its
     *    `serverFingerprint` is null, which the fingerprint-keyed query never
     *    matches against a non-null [newFingerprint] — fail-safe fresh
     *    identity, per [unenroll]'s own KDoc, preserved by construction
     *    rather than by an explicit null-check now).
     *
     * Any other shape at any step leaves the dead-letter row(s) in place
     * untouched and mints a fresh identity — this function is a no-op.
     *
     * **Scope truth — reattachment is gated on SERVER-MINTED identity.**
     * Jellyfin's `machineIdentifier`
     * ([jellyfinServerFingerprint], captured from `/System/Info/Public`'s own
     * `Id`) and Plex's `machineIdentifier` are server-minted GUIDs independent
     * of the address the server currently answers at — the DHCP-move case closes for
     * those two lanes. The Subsonic REST API mints no such identifier, so the
     * Subsonic lane does not participate at all: its overload persists a null
     * `serverFingerprint` and never calls this function. An address-derived proxy
     * (`"$hostAuthority|$apiVersion"`, with
     * `apiVersion` a two-valued client constant — ~hostAuthority-only
     * entropy) offered as identity would let a DIFFERENT server at a vacated address
     * corroborate as the SAME one and inherit its witness rows. A
     * heuristic is not a witness ("no identity heuristics until 100%
     * witnessed"); the lane says it does not know, rather than guessing.
     *
     * **Why lane filters FIRST, not last.** Running the
     * lane check AFTER the cardinality check (`candidates.size != 1`)
     * against the UNFILTERED set would let a mixed-lane pair of dead-letter rows at
     * the SAME `hostAuthority` — the ORDINARY dual-mouth-unenrolled shape
     * (a box that was enrolled as BOTH Subsonic and Jellyfin, then
     * had both unenrolled) — trip that unfiltered `size != 1` check for
     * EITHER lane's own re-enroll, a silent false-negative: neither lane
     * could ever reattach, even with a perfectly corroborating fingerprint,
     * because the OTHER lane's own unrelated dead-letter row inflated the
     * count. Filtering by [lane] first (a value known before any DAO read,
     * costing nothing) restores reattachment for the true single-candidate
     * case while leaving SAME-lane ambiguity detection exactly as strict as
     * before — two abandoned rows on one GUID lane sharing `(lane,
     * serverFingerprint)` still drop (see `ServerEnrollmentFacadeJellyfinTest`'s
     * "two dead-letter rows sharing (lane, machineIdentifier)" test).
     *
     * **Why the lane guard exists.** Without it, safety would rest only on the incidental
     * disjointness of the lanes' own fingerprint namespaces (a Jellyfin server-minted
     * `/System/Info/Public` GUID vs. any address-derived string a client could
     * fabricate) — a real but UNPRINCIPLED defense, defeatable in theory by DHCP
     * address reuse (a Subsonic box vacates an address, a Jellyfin box is later
     * assigned the SAME address, and some future fingerprint-format change
     * narrows the namespace gap).
     * The lane guard
     * makes the safety property explicit and structural rather than
     * incidental, regardless of where in the evaluation order it runs.
     *
     * **Dual-mouth note.** A single physical box legitimately runs BOTH a
     * Subsonic AND a Jellyfin lane against the SAME `hostAuthority`;
     * the lane guard does not treat that as an error — each lane's own
     * re-enroll independently corroborates against its OWN same-lane
     * dead-letter row, never the other lane's.
     *
     * ** `serverFingerprint` is corroborating evidence only, never a
     * credential.** It never gates admission, never substitutes for
     * [com.voxmachinaaudio.player.network.credential.CredentialProvider],
     * and this function never reads or writes anything in that surface.
     *
     * **Atomicity.** The witness re-key and the dead-letter delete commit in
     * ONE [androidx.room.withTransaction] block — a crash between them can
     * never leave witness rows pointing at a `serverId` with no enrollment
     * (re-keyed but dead-letter not cleared) or a dead-letter row surviving a
     * completed reattachment (cleared but witness rows unmoved).
     *
     * **Defensive self-clash cleanup.** A dead-letter row can never
     * legitimately carry [newServerId] itself — `serverId` is a fresh
     * [java.util.UUID] minted by THIS enrollment, so a prior dead-letter row
     * with the same value is a structural impossibility, not a real case.
     * Deleted unconditionally regardless of the corroboration outcome purely
     * for idempotency (a caller that somehow re-ran this function for the
     * same enrollment would not resurrect a stale self-referential row).
     *
     * **Leg 5 signal.** On a successful reattach,
     * [ServerReattachmentSignal.markReattached] fires so
     * [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator]
     * can immediately re-evaluate the revived identity's orphan clocks
     * (see that object's own KDoc) rather than waiting for the next
     * liveness-probe reconnect edge.
     *
     * **Pending Plex scrobbles ARE re-keyed here.**
     * Subsonic mints no per-server identity and never reaches this function
     * (see "Scope truth"), so [ScrobbleDao.reKeyService] has exactly one caller:
     * this one, lane-gated to [ServerLane.PLEX] only: pending
     * scrobble rows are ALSO keyed by `serverId`
     * (`${ScrobbleDispatchRegistry.PLEX_PREFIX}<serverId>`), and a Plex
     * reattach under a fresh `serverId` re-keys them below, isolated in its
     * own `runCatching` (see "Cross-database isolation" beneath the
     * transaction block). Jellyfin has no per-server scrobble queue at all;
     * Last.fm/ListenBrainz serviceIds are account-global and this call never
     * touches them.
     *
     * **Cross-database isolation.** [ScrobbleDatabase] is a database SEPARATE
     * from [db] (see that class's own KDoc "Separate from AppDatabase") —
     * Room offers no cross-database transaction primitive, so the Plex
     * scrobble re-key below runs ADJACENT to, never joined with, the
     * [db.withTransaction] block above.
     * A crash
     * between the two can leave the witness re-key committed while a pending
     * Plex scrobble row still carries the OLD `plex:<serverId>` serviceId —
     * that row never misattributes to a wrong server (the old serverId
     * resolves nowhere), it simply DEAD-LETTERS on the next drain (
     * [resolveScrobbleRegistryMiss] has a two-branch posture, but the
     * skip-and-preserve `else` is unreachable for THIS case — the old serverId's
     * enrollment row was deleted at `unenroll()` and reattachment mints a fresh
     * `UUID.randomUUID()` serverId, so `byServerId(oldServerId)` is always null
     * and only the dead-letter arm can fire), same as any other
     * unenrolled-serviceId row. Wrapped in `runCatching` so
     * a scrobble-DB fault (migration/disk-full/locked) leaves a logged trace
     * but never propagates out of `enroll()` to spuriously fail a committed
     * enrollment or suppress [ServerReattachmentSignal.markReattached] below.
     * A coroutine [CancellationException] is NOT among the faults isolated
     * here — the `.onFailure` guard rethrows it ahead of the log, per
     * structured concurrency ,
     * so only genuine scrobble-DB faults land as a logged trace.
     */
    private suspend fun attemptReattachment(
        context: Context,
        db: AppDatabase,
        newServerId: String,
        newFingerprint: String?,
        lane: ServerLane,
    ) {
        val abandonedDao = db.abandonedServerIdentityDao()
        abandonedDao.deleteByServerId(newServerId)

        // A fresh enrollment that failed to negotiate a
        // fingerprint corroborates nothing; no candidate read is even worth
        // issuing. Never treat a missing fingerprint as a wildcard.
        if (newFingerprint == null) return

        // Sourced by
        // IDENTITY (lane + exact fingerprint match), not by hostAuthority.
        // A server that moved address (DHCP) carries its OLD hostAuthority
        // on the dead-letter row written at unenroll time; a lookup keyed to
        // THIS call's NEW hostAuthority would exclude it before corroboration
        // ever ran. The lane discriminant preserves the lane-first filter (a
        // mixed-lane pair of dead-letter rows sharing one identity's
        // fingerprint namespace must never trip the ambiguity guard for
        // EITHER lane's own re-enroll — the ordinary dual-mouth-unenrolled
        // shape) without needing hostAuthority at all.
        val candidates = abandonedDao.byFingerprintAndLane(newFingerprint, lane)
        if (candidates.size != 1) return
        val candidate = candidates.single()

        db.withTransaction {
            val rowsReKeyed = db.networkTrackWitnessDao().reKeyServer(candidate.serverId, newServerId)
            if (rowsReKeyed == 0) {
                // Not necessarily an error (see reKeyServer's own
                // KDoc "@return" paragraph): the abandoned identity may
                // genuinely have owned zero witness rows, or this call lost a
                // double-enroll race to a winner that already re-keyed them.
                Log.d(
                    TAG,
                    "attemptReattachment: reKeyServer matched zero rows for old=${candidate.serverId} " +
                        "new=$newServerId — abandoned identity had no witness rows, or a double-enroll race loser",
                )
            }
            abandonedDao.deleteByServerId(candidate.serverId)
        }
        if (lane == ServerLane.PLEX) {
            // See this function's own KDoc "Cross-database isolation" paragraph for the
            // full rationale.
            runCatching {
                ScrobbleDatabase.getInstance(context).scrobbleDao().reKeyService(
                    ScrobbleDispatchRegistry.PLEX_PREFIX + candidate.serverId,
                    ScrobbleDispatchRegistry.PLEX_PREFIX + newServerId,
                )
            }.onSuccess { rowsReKeyed ->
                if (rowsReKeyed > 0) {
                    Log.d(TAG, "attemptReattachment: re-keyed $rowsReKeyed pending Plex scrobble(s) old=${candidate.serverId} new=$newServerId")
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                Log.w(TAG, "attemptReattachment: pending Plex scrobble re-key failed old=${candidate.serverId} new=$newServerId — server reattachment stands; rows remain under the old plex:${candidate.serverId} key, terminally stranded (the abandoned-identity anchor for that serverId was already deleted this same transaction, before this re-key ran)", e)
            }
        }
        ServerReattachmentSignal.markReattached(newServerId)
    }

    private suspend fun persistAndWire(
        context: Context,
        serverId: String,
        hostAuthority: String,
        friendlyName: String,
        username: String,
        password: String,
        scheme: SubsonicAuthScheme,
        orchestrator: ScrobbleOrchestrator,
        httpClient: OkHttpClient,
        nowMs: () -> Long,
        credentialStore: CredentialStorePort,
        confirmedSpkiSha256: String? = null,
    ) {
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(
                serverId = serverId,
                lane = ServerLane.SUBSONIC,
                hostAuthority = hostAuthority,
                friendlyName = friendlyName,
                createdAt = nowMs(),
                needsCredentials = false,
                credentialRejected = false,
                // serverFingerprint stays at its null default — this lane mints
                // no server identity (see the
                // Subsonic [enroll] overload's "No D4 reattachment" KDoc).
            ),
        )
        credentialStore.store(context, serverId, NetworkCredential.UsernamePassword(username, password))
        // TOFU carries :  registerEnrollment is
        // idempotent/dormant-until-a-pin-exists (a public-CA host's handshake
        // never consults the ladder past rung 1, so this call is byte-inert
        // for the overwhelming common case ); recordOrConfirmPin only
        // fires when the caller actually confirmed a self-signed fingerprint.
        TlsTrustLadderRegistry.registerEnrollment(hostAuthority, serverId)
        if (confirmedSpkiSha256 != null) {
            TlsTrustLadderRegistry.recordOrConfirmPin(db.tlsPinDao(), hostAuthority, serverId, confirmedSpkiSha256, nowMs())
        }
        wireLiveSites(serverId, hostAuthority, username, password, scheme, orchestrator, httpClient)
    }

    /** Wires sites 2+3  — the keystore write (site 1) happens at
     *  each call site above, since it differs by caller (fresh enroll vs.
     *  cold-start re-wire already having a loaded credential). */
    private fun wireLiveSites(
        serverId: String,
        hostAuthority: String,
        username: String,
        secret: String,
        scheme: SubsonicAuthScheme,
        orchestrator: ScrobbleOrchestrator,
        httpClient: OkHttpClient,
    ) {
        val provider = SubsonicCredentialProvider(username, secret, scheme, hostAuthority)
        CredentialProviderRegistry.register(serverId, provider)
        SubsonicScrobbleTargetFactory.create(
            serverId = serverId,
            credentialProvider = provider,
            orchestrator = orchestrator,
            httpClient = httpClient,
        )
    }

    /** [orchestrator] nullable  — see [unenroll]'s own KDoc for what
     *  is skipped when `null`. [editCredentials] always passes a non-null
     *  orchestrator (its own required param), so its behaviour is unchanged. */
    private fun unwireLiveSites(serverId: String, orchestrator: ScrobbleOrchestrator?) {
        CredentialProviderRegistry.unregister(serverId)
        if (orchestrator != null) {
            SubsonicScrobbleTargetFactory.destroy(serverId, orchestrator)
        }
    }

    private suspend fun probeSearch3Capability(
        dossierDao: ServerEndpointDossierDao,
        client: SubsonicApiClient,
        serverId: String,
        username: String,
        secret: String,
        scheme: SubsonicAuthScheme,
        hostAuthority: String,
        nowMs: () -> Long,
    ) {
        val provider = SubsonicCredentialProvider(username, secret, scheme, hostAuthority)
        val capable = runCatching { client.probeEmptyQuerySearchCapability(provider) }.getOrDefault(false)
        dossierDao.recordWitness(
            serverId = serverId,
            lane = ServerLane.SUBSONIC,
            endpointClass = ENDPOINT_CLASS_SEARCH3_EMPTY_QUERY,
            serverVersionOrBuild = null,
            rangeSupported = capable,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = nowMs(),
        )
    }

    private suspend fun negotiatedSchemeFor(dossierDao: ServerEndpointDossierDao, serverId: String): SubsonicAuthScheme {
        val row = dossierDao.byKey(serverId, SubsonicAuthNegotiator.ENDPOINT_CLASS_AUTH)
        val scheme = row?.negotiatedScheme?.let { runCatching { SubsonicAuthScheme.valueOf(it) }.getOrNull() }
        return scheme ?: SubsonicAuthScheme.TokenSalt
    }

    private suspend fun persistAndWire(
        context: Context,
        serverId: String,
        hostAuthority: String,
        friendlyName: String,
        credentialToStore: NetworkCredential,
        shape: JellyfinCredentialShape,
        initialToken: String,
        reporterScope: CoroutineScope?,
        identity: JellyfinDeviceIdentity,
        httpClient: OkHttpClient,
        nowMs: () -> Long,
        credentialStore: CredentialStorePort,
        confirmedSpkiSha256: String? = null,
        /** D4 schema support  — the confirmed [JellyfinSystemInfoPublic.serverId]
         *  (`machineIdentifier`) from [enroll]'s own confirm-before-
         *  credentials probe, ALREADY fetched for a different purpose (TLS/
         *  liveness confirm) — no second wire round-trip added. */
        serverFingerprint: String? = null,
    ) {
        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(
                serverId = serverId,
                lane = ServerLane.JELLYFIN,
                hostAuthority = hostAuthority,
                friendlyName = friendlyName,
                createdAt = nowMs(),
                needsCredentials = false,
                credentialRejected = false,
                serverFingerprint = serverFingerprint,
            ),
        )
        credentialStore.store(context, serverId, credentialToStore)
        // TOFU carries :  registerEnrollment is
        // idempotent/dormant-until-a-pin-exists (a public-CA host's handshake
        // never consults the ladder past rung 1, so this call is byte-inert
        // for the overwhelming common case ); recordOrConfirmPin only
        // fires when the caller actually confirmed a self-signed fingerprint.
        TlsTrustLadderRegistry.registerEnrollment(hostAuthority, serverId)
        if (confirmedSpkiSha256 != null) {
            TlsTrustLadderRegistry.recordOrConfirmPin(db.tlsPinDao(), hostAuthority, serverId, confirmedSpkiSha256, nowMs())
        }
        wireLiveSites(context, serverId, hostAuthority, shape, initialToken, reporterScope, identity, httpClient)
    }

    /** Wires sites 2+3  for the Jellyfin lane — [context] threads
     *  the reporter's [JellyfinPlaySessionReporter.onPositiveCredentialRejection]
     *  wire.
     *  [reporterScope] nullable mirrors the Subsonic
     *  overload's own [ScrobbleOrchestrator] NOT being nullable there —
     *  Jellyfin's cold-start-deferred-reporter construction-order seam
     *  ([runStartupOrphanSweep]'s own KDoc) is real; Subsonic's equivalent
     *  deferral is expressed instead by [unwireLiveSites]'s separately-
     *  nullable `orchestrator`, never by this function's own signature. */
    private fun wireLiveSites(
        context: Context,
        serverId: String,
        hostAuthority: String,
        shape: JellyfinCredentialShape,
        initialToken: String,
        reporterScope: CoroutineScope?,
        identity: JellyfinDeviceIdentity,
        httpClient: OkHttpClient,
    ) {
        val client = JellyfinApiClient(hostAuthority, httpClient)
        val provider = JellyfinCredentialProvider(client, identity, shape, initialToken)
        CredentialProviderRegistry.register(serverId, provider)
        if (reporterScope != null) {
            PlaySessionReporterRegistry.register(
                JellyfinPlaySessionReporter(
                    client,
                    serverId,
                    reporterScope,
                    onPositiveCredentialRejection = { id -> handlePositiveCredentialRejection(context, id, httpClient) },
                ),
            )
        }
    }

    /** [wireLiveSites]'s (Jellyfin-branch) inverse — [unwireLiveSites]'s
     *  Jellyfin twin. */
    private fun unwireLiveSitesJellyfin(serverId: String) {
        CredentialProviderRegistry.unregister(serverId)
        PlaySessionReporterRegistry.unregister(serverId)
    }

    /** Derives the [NetworkCredential] shape to persist from the caller's
     *  [JellyfinEnrollCredentials] and the negotiation's own
     *  [JellyfinAuthNegotiator.NegotiatedAuth] — the Password shape stores
     *  the caller-entered credential verbatim (silent-reauth-eligible);
     *  the Quick-Connect shape stores the negotiated token + the best
     *  available display identifier ([JellyfinAuthNegotiator.NegotiatedAuth.userName],
     *  falling back to the opaque [JellyfinAuthNegotiator.NegotiatedAuth.userId]
     *  GUID when the server's auth response carried no `User.Name` — never a
     *  thrown exception for a lenient field's absence, per this lane's own
     *  "Lenient JSON parsing" discipline). */
    private fun credentialToStoreFor(
        credentials: JellyfinEnrollCredentials,
        negotiated: JellyfinAuthNegotiator.NegotiatedAuth,
    ): NetworkCredential = when (credentials) {
        is JellyfinEnrollCredentials.Password -> NetworkCredential.UsernamePassword(credentials.username, credentials.password)
        is JellyfinEnrollCredentials.QuickConnectSecret -> NetworkCredential.TokenWithUsername(
            token = negotiated.accessToken,
            username = negotiated.userName ?: negotiated.userId,
        )
    }

    /** Derives the [JellyfinCredentialProvider]'s [JellyfinCredentialShape]
     *  from the caller's [JellyfinEnrollCredentials] — the provider-held
     *  state half of [credentialToStoreFor]'s stored-credential half. */
    private fun shapeFor(credentials: JellyfinEnrollCredentials): JellyfinCredentialShape = when (credentials) {
        is JellyfinEnrollCredentials.Password -> JellyfinCredentialShape.Password(credentials.username, credentials.password)
        is JellyfinEnrollCredentials.QuickConnectSecret -> JellyfinCredentialShape.TokenOnly
    }

    /**
     * **:443/:80 canonicalization guard .**
     * [EgressPolicy.authorityOf] deliberately never elides an EXPLICIT port
     * (see [ServerEnrollmentEntity.hostAuthority]'s own KDoc) — that
     * discipline is correct for a NON-default explicit port, but it means
     * `https://host:443` and `https://host` (both scheme-default, one
     * spelled out) would otherwise canonicalize to two DIFFERENT authority
     * strings for the SAME physical TLS endpoint: two admitted
     * [EgressPolicy] authorities, one enrollable server row each, but ONE
     * trust [com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry.Endpoint]
     * (that registry keys by the LIVE peer port, always a concrete number —
     * a handshake against either URL lands on port 443 regardless of how the
     * user spelled it). This function strips an explicit port that equals
     * the URL's own scheme default BEFORE handing off to [EgressPolicy.authorityOf],
     * so both spellings enroll under the identical `hostAuthority` — the
     * dual-row pathology becomes unconstructible at the point of entry,
     * rather than merely documented. Non-default explicit ports (`:8096`,
     * `:4533`, ...) are untouched — [EgressPolicy.authorityOf]'s own
     * never-elide contract still governs those.
     */
    private fun canonicalAuthorityOrNull(baseUrl: String): String? = try {
        val url = URL(baseUrl)
        if (url.protocol != "http" && url.protocol != "https") {
            null
        } else {
            // The scheme→default-port
            // lookup is the shared [EgressPolicy.defaultPortFor] predicate, not
            // a second hand-rolled `if (protocol == "https") 443 else 80` that
            // could drift from [EgressPolicy.schemeDefaultPortElided]'s own copy.
            // Byte-identical for http/https, the only schemes reaching here.
            val defaultPort = EgressPolicy.defaultPortFor(url.protocol)
            val normalized = if (url.port == defaultPort) URL(url.protocol, url.host, -1, url.file) else url
            EgressPolicy.authorityOf(normalized)
        }
    } catch (_: Exception) {
        null
    }

    /**
     * Resolves this install's stable [JellyfinDeviceIdentity]  —
     * `Build.MODEL` + [DeviceIdStore.deviceId] (mint-once) +
     * [BuildConfig.VERSION_NAME]. The Jellyfin-shaped [enroll]/[editCredentials]
     * overloads each carry their own `deviceIdentity` parameter — a caller
     * (test or production) supplying a non-null value there is used directly
     * and this resolver is never invoked; production call sites leave it
     * `null` and fall back to this function, which is itself invoked lazily
     * so no Android platform call happens on a JVM unit test that always
     * supplies an override.
     */
    private suspend fun jellyfinDeviceIdentity(context: Context): JellyfinDeviceIdentity = JellyfinDeviceIdentity(
        deviceModel = android.os.Build.MODEL ?: "unknown",
        deviceId = DeviceIdStore(context).deviceId(),
        versionName = BuildConfig.VERSION_NAME,
    )

    /**
     * The plex.direct fallback ladder's own outcome: plex.direct
     * HTTPS, then raw-IP HTTP (private-space restricted), then a truthful refusal
     * surface. [Confirmed] carries the RUNG that actually answered (never
     * assumed — [PlexApiClient.PLEX_LADDER_RUNG_PLEX_DIRECT_HTTPS]/
     * [PlexApiClient.PLEX_LADDER_RUNG_RAW_IP_HTTP]/[PlexApiClient.PLEX_LADDER_RUNG_DIRECT])
     * plus the [hostAuthority] that rung actually used — which the caller
     * persists as the enrolled row's `hostAuthority` (never the originally
     * submitted plex.direct address once a fallback rung is the one that
     * actually works, or cold-start rehydration would hit the same
     * rebind-block again next launch).
     */
    private sealed interface PlexLadderOutcome {
        data class Confirmed(val hostAuthority: String, val identity: PlexIdentity, val rung: String) : PlexLadderOutcome
        /** Every lawful rung was tried and none answered — [EnrollOutcome.PlexRebindLadderExhausted]. */
        data object LadderExhausted : PlexLadderOutcome
        /** [submittedHostAuthority] was never a `*.plex.direct` address (or the direct rung
         *  connected but errored some OTHER way — not the rebind-block signature) — the
         *  ladder never had cause to engage a second rung; ordinary [EnrollOutcome.Exhausted]. */
        data object NotEngaged : PlexLadderOutcome
    }

    /**
     * Runs the ladder against [submittedHostAuthority]: if it classifies
     * as [PlexHostnameClass.PLEX_DIRECT_RENDEZVOUS] (the rendezvous-TLS
     * shape), tries it first (`PLEX_DIRECT_HTTPS` rung); a CONNECTIVITY
     * failure there specifically (a caught [java.io.IOException] surfacing
     * as [PlexApiException.OpsFailure] with `httpCode == 0` — the DNS-
     * rebind-protection-modal signature per [PlexHttpChokePoint]'s own
     * KDoc, NOT a genuinely-reachable-but-erroring response) engages the
     * second rung: [fallbackAddresses] filtered to
     * [PlexHostnameClass.RAW_IP_LITERAL] shape AND
     * [com.voxmachinaaudio.player.network.util.isLanRoutableAddress]
     * private-space (plain HTTP allowed there  — a
     * public-IP literal is refused, never dialed). A non-plex.direct
     * [submittedHostAuthority] (or a plex.direct address that connects but
     * errors some other way) never engages the ladder at all —
     * [PlexLadderOutcome.NotEngaged], falling through to the pre-existing
     * bare [EnrollOutcome.Exhausted] shape untouched.
     */
    private suspend fun confirmPlexIdentityWithLadder(
        submittedHostAuthority: String,
        identity: PlexClientIdentity,
        httpClient: OkHttpClient,
        fallbackAddresses: List<String>,
    ): PlexLadderOutcome {
        val headers = PlexIdentityHeaders.build(identity)
        val submittedHost = runCatching { java.net.URI(submittedHostAuthority).host }.getOrNull()
        val submittedClass = submittedHost?.let { PlexHostnameClassifier.classify(it) } ?: PlexHostnameClass.ORDINARY_HOSTNAME

        // This dial's own
        // authority (the candidate PMS itself, e.g. a `*.plex.direct`
        // rendezvous address) is admitted through its OWN provisional window,
        // scoped to exactly this call. [withPlexProvisionalAdmission] covers
        // only the plex.tv-FAMILY authorities (PLEX_TV_AUTHORITY/
        // CLIENTS_PLEX_TV_AUTHORITY) a PIN flow touches — it never widens
        // admission for the PMS candidate this ladder is about to dial. At
        // FIRST enroll (zero prior Plex enrollments) [EgressPolicy]'s a3
        // condition (i) `hasAnyPlexEnrollment` is closed, so without this
        // window a genuine first-time `*.plex.direct` candidate is refused by
        // our own SSRF/egress wall before it is ever dialed — "could not be
        // reached" for a server that was never actually tried. A non-plex.direct
        // [submittedHostAuthority] registering here is harmless: a3's own
        // [com.voxmachinaaudio.player.network.util.EgressPolicy.isPlexRendezvousHost]
        // gate rejects it before this map is ever consulted.
        val directResult = runCatching {
            EgressPolicy.withProvisionalEnrollmentAdmission(submittedHostAuthority) {
                PlexApiClient(submittedHostAuthority, httpClient).getIdentity(headers)
            }
        }
        directResult.getOrNull()?.let { identityResult ->
            // The FIRST rung's own success rung label depends on WHETHER the
            // submitted authority was ever plex.direct-shaped at all -- an
            // ordinary hostname/raw-IP address that simply connects on the
            // first try never engaged the ladder (PLEX_LADDER_RUNG_DIRECT,
            // "recorded for symmetry" per that constant's own KDoc); only a
            // genuinely plex.direct-classified submission that connects on
            // its own first try is the PLEX_DIRECT_HTTPS rung.
            val rung = if (submittedClass == PlexHostnameClass.PLEX_DIRECT_RENDEZVOUS) {
                PlexApiClient.PLEX_LADDER_RUNG_PLEX_DIRECT_HTTPS
            } else {
                PlexApiClient.PLEX_LADDER_RUNG_DIRECT
            }
            return PlexLadderOutcome.Confirmed(submittedHostAuthority, identityResult, rung)
        }

        if (submittedClass != PlexHostnameClass.PLEX_DIRECT_RENDEZVOUS) return PlexLadderOutcome.NotEngaged
        val connectivityFailure = (directResult.exceptionOrNull() as? PlexApiException.OpsFailure)?.httpCode == 0
        if (!connectivityFailure) return PlexLadderOutcome.NotEngaged

        val rawIpCandidates = fallbackAddresses.filter { candidate ->
            val candidateHost = runCatching { java.net.URI(candidate).host ?: candidate }.getOrNull() ?: candidate
            if (PlexHostnameClassifier.classify(candidateHost) != PlexHostnameClass.RAW_IP_LITERAL) return@filter false
            val resolved = runCatching { java.net.InetAddress.getByName(candidateHost) }.getOrNull() ?: return@filter false
            isLanRoutableAddress(resolved)
        }
        for (candidate in rawIpCandidates) {
            val rawCandidateAuthority = if (candidate.contains("://")) candidate else "http://$candidate"
            // Route the raw-IP
            // rung through the SAME [canonicalAuthorityOrNull] discipline
            // every other rung observes (lowercase, default-port strip)
            // before it is ever dialed or persisted; a malformed candidate
            // that fails canonicalization is skipped, never dialed raw.
            val rawIpAuthority = canonicalAuthorityOrNull(rawCandidateAuthority) ?: continue
            // Sibling window: same per-candidate admission as the
            // direct rung above, this time for the raw-IP fallback rung's
            // own authority (a rung a first-enroll flow reaches only when
            // the `*.plex.direct` direct rung above hit the DNS-rebind-
            // protection signature).
            val rungResult = runCatching {
                EgressPolicy.withProvisionalEnrollmentAdmission(rawIpAuthority) {
                    PlexApiClient(rawIpAuthority, httpClient).getIdentity(headers)
                }
            }
            rungResult.getOrNull()?.let { identityResult ->
                return PlexLadderOutcome.Confirmed(rawIpAuthority, identityResult, PlexApiClient.PLEX_LADDER_RUNG_RAW_IP_HTTP)
            }
        }
        return PlexLadderOutcome.LadderExhausted
    }

    /** Bundle a confirmed [confirmPlexIdentityWithLadder] rung plus  the
     *  ONE cheap authenticated confirm call's own verdict — shared by
     *  [enroll] and [editCredentials]'s Plex overloads so the ladder rung
     *  that connects is the SAME rung the authenticated confirm runs on
     *  (never re-resolved a second time). */
    private sealed interface PlexConfirmResult {
        data class Confirmed(val hostAuthority: String, val identity: PlexIdentity, val ladderRung: String) : PlexConfirmResult
        data class Refused(val outcome: EnrollOutcome) : PlexConfirmResult
    }

    /**
     * Ladder + confirm-before-persist, composed. Runs
     * [confirmPlexIdentityWithLadder] first; on a confirmed rung, issues ONE
     * cheap AUTHENTICATED `getSections` call against that SAME rung's
     * `hostAuthority` using [token] — a PMS 401 there is a typed
     * [EnrollOutcome.CredentialRejected] refusal at the door (mirrors the
     * Subsonic/Jellyfin confirm-before-persist discipline: never a deferred
     * success the caller only discovers later), never persisted.
     */
    private suspend fun confirmPlexEnrollment(
        submittedHostAuthority: String,
        identity: PlexClientIdentity,
        token: String,
        httpClient: OkHttpClient,
        fallbackAddresses: List<String>,
    ): PlexConfirmResult {
        val ladder = confirmPlexIdentityWithLadder(submittedHostAuthority, identity, httpClient, fallbackAddresses)
        val (confirmedHostAuthority, confirmedIdentity, rung) = when (ladder) {
            is PlexLadderOutcome.Confirmed -> Triple(ladder.hostAuthority, ladder.identity, ladder.rung)
            PlexLadderOutcome.LadderExhausted -> return PlexConfirmResult.Refused(EnrollOutcome.PlexRebindLadderExhausted)
            PlexLadderOutcome.NotEngaged -> return PlexConfirmResult.Refused(EnrollOutcome.Exhausted)
        }
        val authHeaders = PlexIdentityHeaders.build(identity) + mapOf("X-Plex-Token" to token)
        // Sibling window (completes the ladder's own admission, see above):
        // the identity-ladder's per-rung window already closed
        // (try/finally decrement) by the time this AUTHENTICATED confirm
        // dials the SAME [confirmedHostAuthority] — without re-opening one
        // here, a genuine first-enroll `*.plex.direct` candidate would clear
        // the unauthenticated /identity leg only to be refused by our own
        // egress wall on THIS call, which is the identical "could not be
        // reached" symptom one HTTP call later.
        val authResult = runCatching {
            EgressPolicy.withProvisionalEnrollmentAdmission(confirmedHostAuthority) {
                PlexApiClient(confirmedHostAuthority, httpClient).getSections(authHeaders)
            }
        }
        // Three-way branch, not a two-way "AuthRejected or else Confirmed":
        // letting ANY non-AuthRejected failure (OpsFailure --
        // 5xx/429/timeout/httpCode=0 -- or an unmapped parse exception) fall
        // through to Confirmed would PERSIST an enrollment whose token was
        // NEVER actually proven live -- the whole point of confirm-before-
        // persist. Nothing persists unless the authenticated confirm
        // genuinely succeeded 2xx.
        return when {
            authResult.isSuccess -> PlexConfirmResult.Confirmed(confirmedHostAuthority, confirmedIdentity, rung)
            authResult.exceptionOrNull() is PlexApiException.AuthRejected -> PlexConfirmResult.Refused(EnrollOutcome.CredentialRejected)
            else -> PlexConfirmResult.Refused(EnrollOutcome.Exhausted)
        }
    }

    /**
     * Enroll-time credential vessel for the Plex lane (BOTH
     * vessels, PIN primary). Unlike Subsonic/Jellyfin's single-call
     * negotiate ladders, the Plex PIN flow is inherently UI-driven and
     * multi-second-to-multi-minute (the
     * caller owns the bounded poll loop) — this facade never runs the poll
     * itself; it receives the flow's ALREADY-COMPLETED result.
     */
    sealed interface PlexEnrollCredentials {
        /** The UI already ran [PlexAccountApiClient.createPin] then its own
         *  bounded poll loop ([PlexAccountApiClient.pollPinOnce]) to
         *  completion and holds a genuine [authToken] plus the [keyPair]
         *  whose public JWK was registered with that PIN. */
        data class PinCompleted(val authToken: String, val keyPair: PlexEd25519KeyPair) : PlexEnrollCredentials {
            override fun toString(): String = "PinCompleted(authToken=<redacted>, keyPair=<redacted>)"
        }

        /** Token-paste fallback vessel (the universal fallback for
         *  air-gapped/advanced setups). No keypair is generated for this
         *  vessel — the resulting [PlexCredentialProvider] shape has no
         *  rotation capability regardless of whether the pasted string
         *  itself happens to be `eyJ`-shaped, mirroring
         *  [PlexCredentialShape.Opaque]'s own "nothing to rotate WITH"
         *  posture; [PlexTokenShape.of] still discriminates the stored
         *  shape for display/dossier purposes. */
        data class TokenPaste(val token: String) : PlexEnrollCredentials {
            override fun toString(): String = "TokenPaste(token=<redacted>)"
        }
    }

    /**
     * Opens the (a3) provisional-admission window for BOTH plex.tv-family
     * authorities a Plex enroll flow touches  —
     * [PlexAccountApiClient.PLEX_TV_AUTHORITY] (`/resources`) AND
     * [PlexAccountApiClient.CLIENTS_PLEX_TV_AUTHORITY] (the PIN + nonce +
     * token legs). At FIRST enroll there are zero Plex enrollments, so
     * [EgressPolicy]'s condition (i) (`hasAnyPlexEnrollment`) is closed —
     * every call the UI/ViewModel makes across the WHOLE PIN-flow lifetime
     * (createPin → poll loop → `/resources` → this facade's own [enroll])
     * MUST run inside this window, not merely the final [enroll] call
     * itself. Nested per-authority windows (never a single flat authority
     * string), since [EgressPolicy.withProvisionalEnrollmentAdmission] is
     * itself scoped to exactly one canonical authority per call.
     */
    suspend fun <T> withPlexProvisionalAdmission(block: suspend () -> T): T =
        EgressPolicy.withProvisionalEnrollmentAdmission(PlexAccountApiClient.PLEX_TV_AUTHORITY) {
            EgressPolicy.withProvisionalEnrollmentAdmission(PlexAccountApiClient.CLIENTS_PLEX_TV_AUTHORITY, block)
        }

    /**
     * Manual-add enrollment sequence for the Plex lane — [enroll]'s
     * Plex-shaped overload (compile-time overload resolution —
     * shares its name with the Subsonic/Jellyfin-shaped overloads above).
     * [hostAuthority] is the UI's own already-chosen PMS address candidate
     * (from the tri-source list — GDM / `/resources` / manual entry);
     * this facade neither discovers nor resolves address
     * candidates itself — that is the enroll UI's job.
     *
     * **Confirm-before-persist (mirrors Jellyfin's discipline).** An
     * UNAUTHENTICATED `GET /identity` ([PlexApiClient.getIdentity]) runs
     * FIRST — the chosen candidate address may be nothing more than an
     * unwitnessed discovery hint or a mistyped manual entry; nothing is
     * persisted until this confirms a real PMS answers. The confirmed
     * `machineIdentifier` becomes the D4 fingerprint
     * ([ServerEnrollmentEntity.serverFingerprint] — dead-letter/reattach
     * parity with the witness store via [attemptReattachment]).
     *
     * **Egress — caller-opened, not this function's own job.** Unlike the
     * Subsonic/Jellyfin overloads (each opens its OWN
     * [EgressPolicy.withProvisionalEnrollmentAdmission] window internally,
     * because their whole negotiation is one bounded call), the Plex PIN
     * flow's admission window must span calls this facade never sees
     * (createPin/poll/`/resources`, all UI-owned) — see
     * [withPlexProvisionalAdmission]'s own KDoc. This function's `/identity`
     * confirm call assumes the caller is ALREADY inside that window (the UI
     * wraps its whole flow, including this final [enroll] call, in one
     * [withPlexProvisionalAdmission] block); this function opens no window
     * of its own.
     */
    suspend fun enroll(
        context: Context,
        hostAuthority: String,
        friendlyName: String,
        credentials: PlexEnrollCredentials,
        reporterScope: CoroutineScope? = null,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
        serverIdFactory: () -> String = { UUID.randomUUID().toString() },
        nowMs: () -> Long = System::currentTimeMillis,
        credentialStore: CredentialStorePort = RealCredentialStore,
        plexKeyStore: PlexKeyStorePort = RealPlexKeyStore,
        deviceIdentity: PlexClientIdentity? = null,
        // The UI's own tri-source discovery candidate
        // list, threaded through so the plex.direct
        // ladder's raw-IP rung has real candidates to fall back to when the
        // submitted [hostAuthority] is a plex.direct address a DNS-rebind-
        // protection modal blocks. Never trusted "local" on the caller's own
        // say-so -- filtered to RAW_IP_LITERAL shape + private-space here.
        fallbackAddresses: List<String> = emptyList(),
    ): EnrollOutcome {
        val (canonicalHostAuthority, serverId) = mintEnrollmentKeys(hostAuthority, serverIdFactory) ?: return EnrollOutcome.InvalidBaseUrl
        val identity = deviceIdentity ?: plexClientIdentity(context)

        val token = when (credentials) {
            is PlexEnrollCredentials.PinCompleted -> credentials.authToken
            is PlexEnrollCredentials.TokenPaste -> credentials.token
        }

        val confirmResult = confirmPlexEnrollment(canonicalHostAuthority, identity, token, httpClient, fallbackAddresses)
        val confirmed = when (confirmResult) {
            is PlexConfirmResult.Refused -> return confirmResult.outcome
            is PlexConfirmResult.Confirmed -> confirmResult
        }
        val shape = PlexTokenShape.of(token)

        val db = AppDatabase.getInstance(context)
        db.serverEnrollmentDao().enroll(
            ServerEnrollmentEntity(
                serverId = serverId,
                lane = ServerLane.PLEX,
                // The RUNG that actually confirmed, never the
                // originally-submitted address once a fallback rung wins (or
                // cold-start rehydration would hit the same block again).
                hostAuthority = confirmed.hostAuthority,
                friendlyName = friendlyName,
                createdAt = nowMs(),
                needsCredentials = false,
                credentialRejected = false,
                serverFingerprint = confirmed.identity.machineIdentifier,
            ),
        )
        credentialStore.store(context, serverId, NetworkCredential.Token(token))
        if (credentials is PlexEnrollCredentials.PinCompleted) {
            plexKeyStore.store(context, serverId, credentials.keyPair.toRecord())
        }
        // D4 breadcrumb: the negotiated token shape recorded
        // in the dossier, like negotiatedScheme: a silent
        // Plex-side legacy-token fallback
        // surfaces here as a data point, not an unexplained enroll loss.
        db.serverEndpointDossierDao().recordWitness(
            serverId = serverId,
            lane = ServerLane.PLEX,
            endpointClass = PlexApiClient.ENDPOINT_CLASS_IDENTITY,
            serverVersionOrBuild = confirmed.identity.version,
            rangeSupported = null,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = nowMs(),
            negotiatedScheme = shape::class.simpleName,
        )
        // The ladder-outcome witness (own endpointClass row, no schema).
        db.serverEndpointDossierDao().recordWitness(
            serverId = serverId,
            lane = ServerLane.PLEX,
            endpointClass = PlexApiClient.ENDPOINT_CLASS_ADDRESS_LADDER,
            serverVersionOrBuild = null,
            rangeSupported = null,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = nowMs(),
            negotiatedScheme = confirmed.ladderRung,
        )
        wireLiveSitesPlex(context, serverId, confirmed.hostAuthority, identity, shape, reporterScope, httpClient, credentialStore, plexKeyStore)
        attemptReattachment(context, db, serverId, confirmed.identity.machineIdentifier, ServerLane.PLEX)
        return EnrollOutcome.Success(serverId)
    }

    /**
     * Credential re-entry for an already-enrolled Plex `serverId` —
     * [editCredentials]'s Plex-shaped overload. Re-uses the EXISTING
     * enrolled `hostAuthority` (never re-runs discovery/candidate
     * resolution — an in-place credential swap, mirroring the
     * Subsonic/Jellyfin overloads' own contract). Accepts EITHER vessel: a
     * fresh [PlexEnrollCredentials.PinCompleted] (a caller-driven PIN
     * re-link against the SAME server, threading its fresh keypair through
     * [PlexDeviceKeyStore.store] exactly as [enroll] does) or
     * [PlexEnrollCredentials.TokenPaste].
     */
    suspend fun editCredentials(
        context: Context,
        serverId: String,
        credentials: PlexEnrollCredentials,
        reporterScope: CoroutineScope? = null,
        httpClient: OkHttpClient = VoxNetworkModule.httpClient,
        credentialStore: CredentialStorePort = RealCredentialStore,
        plexKeyStore: PlexKeyStorePort = RealPlexKeyStore,
        deviceIdentity: PlexClientIdentity? = null,
        // See [enroll]'s own KDoc; a credential-refresh
        // pass can hit the SAME rebind-block a first enroll can, if the LAN
        // topology shifted since original enroll.
        fallbackAddresses: List<String> = emptyList(),
    ): EnrollOutcome {
        val db = AppDatabase.getInstance(context)
        val row = db.serverEnrollmentDao().byServerId(serverId)?.takeIf { it.lane == ServerLane.PLEX }
            ?: return EnrollOutcome.NotEnrolled
        val identity = deviceIdentity ?: plexClientIdentity(context)

        val token = when (credentials) {
            is PlexEnrollCredentials.PinCompleted -> credentials.authToken
            is PlexEnrollCredentials.TokenPaste -> credentials.token
        }

        val confirmResult = confirmPlexEnrollment(row.hostAuthority, identity, token, httpClient, fallbackAddresses)
        val confirmed = when (confirmResult) {
            is PlexConfirmResult.Refused -> return confirmResult.outcome
            is PlexConfirmResult.Confirmed -> confirmResult
        }
        val shape = PlexTokenShape.of(token)

        credentialStore.store(context, serverId, NetworkCredential.Token(token))
        if (credentials is PlexEnrollCredentials.PinCompleted) {
            plexKeyStore.store(context, serverId, credentials.keyPair.toRecord())
        }
        if (confirmed.hostAuthority != row.hostAuthority) {
            // The ladder found a DIFFERENT rung than the one on
            // record (e.g. the original plex.direct address now rebind-
            // blocked, raw-IP now confirms) -- persist the rung that
            // actually works, or cold-start rehydration repeats the failure.
            db.serverEnrollmentDao().updateHostAuthority(serverId, confirmed.hostAuthority)
        }
        unwireLiveSitesPlex(serverId)
        wireLiveSitesPlex(context, serverId, confirmed.hostAuthority, identity, shape, reporterScope, httpClient, credentialStore, plexKeyStore)
        db.serverEndpointDossierDao().recordWitness(
            serverId = serverId,
            lane = ServerLane.PLEX,
            endpointClass = PlexApiClient.ENDPOINT_CLASS_ADDRESS_LADDER,
            serverVersionOrBuild = null,
            rangeSupported = null,
            attestationSource = AttestationSource.LIVE_PROBE,
            attestedAtMs = System.currentTimeMillis(),
            negotiatedScheme = confirmed.ladderRung,
        )
        db.serverEnrollmentDao().setNeedsCredentials(serverId, false)
        db.serverEnrollmentDao().setCredentialRejected(serverId, false)
        return EnrollOutcome.Success(serverId)
    }

    /** Wires sites 2+3  for the Plex lane, mirroring [wireLiveSites]'s
     *  (Jellyfin) own shape exactly. [tokenPersister] is bound to
     *  [credentialStore] (the REAL binding,
     *  replacing [PlexCredentialProvider]'s dormant no-op default) so a
     *  silent in-provider JWT rotation ([PlexCredentialProvider.onAuthRejected])
     *  is durably persisted, not merely held in memory until process death.
     *  [PlexCredentialProvider]'s `keyPairProvider` port is bound to
     *  [PlexDeviceKeyStore.load] — the REAL binding replacing that port's
     *  dormant `{ null }` default. */
    private fun wireLiveSitesPlex(
        context: Context,
        serverId: String,
        hostAuthority: String,
        identity: PlexClientIdentity,
        shape: PlexCredentialShape,
        reporterScope: CoroutineScope?,
        httpClient: OkHttpClient,
        credentialStore: CredentialStorePort,
        plexKeyStore: PlexKeyStorePort,
    ) {
        val apiClient = PlexApiClient(hostAuthority, httpClient)
        val accountClient = PlexAccountApiClient(httpClient)
        val provider = PlexCredentialProvider(
            accountClient = accountClient,
            identity = identity,
            initialShape = shape,
            keyPairProvider = { plexKeyStore.load(context, serverId)?.toKeyPair() },
            tokenPersister = { newToken -> credentialStore.store(context, serverId, NetworkCredential.Token(newToken)) },
        )
        CredentialProviderRegistry.register(serverId, provider)
        if (reporterScope != null) {
            PlaySessionReporterRegistry.register(
                PlexTimelineReporter(
                    apiClient,
                    serverId,
                    reporterScope,
                    onPositiveCredentialRejection = { id -> handlePositiveCredentialRejection(context, id, httpClient) },
                ),
            )
        }
    }

    /** [wireLiveSitesPlex]'s inverse — [unwireLiveSites]'s Plex twin. */
    private fun unwireLiveSitesPlex(serverId: String) {
        CredentialProviderRegistry.unregister(serverId)
        PlaySessionReporterRegistry.unregister(serverId)
    }

    /** Round-trip converters between [PlexEd25519KeyPair] (the live signing
     *  object) and [PlexDeviceKeyRecord] (the persisted base64 wire shape) —
     *  [PlexDeviceKeyStore]'s own KDoc names this facade's enroll flow as the
     *  first live caller of both directions. */
    private fun PlexEd25519KeyPair.toRecord(): PlexDeviceKeyRecord = PlexDeviceKeyRecord(
        privateKeySeedBase64 = PlexEd25519.base64Url(privateKeySeed),
        publicKeyBase64 = PlexEd25519.base64Url(publicKeyBytes),
        kid = kid,
    )

    private fun PlexDeviceKeyRecord.toKeyPair(): PlexEd25519KeyPair = PlexEd25519.fromRawBytes(
        privateKeySeed = PlexEd25519.base64UrlDecode(privateKeySeedBase64),
        publicKeyBytes = PlexEd25519.base64UrlDecode(publicKeyBase64),
    )

    /**
     * Resolves this install's stable [PlexClientIdentity] (mirrors
     * [jellyfinDeviceIdentity]'s own shape — `Build.MODEL` +
     * [DeviceIdStore.deviceId] (mint-once) +
     * [BuildConfig.VERSION_NAME]). [PlexClientIdentity.clientIdentifier] is
     * the SAME per-install [DeviceIdStore.deviceId] value
     * [JellyfinDeviceIdentity.deviceId] also uses — one stable install
     * identity shared across lanes, never a lane-specific mint.
     */
    private suspend fun plexClientIdentity(context: Context): PlexClientIdentity = PlexClientIdentity(
        clientIdentifier = DeviceIdStore(context).deviceId(),
        deviceName = android.os.Build.MODEL ?: "unknown",
        platformVersion = android.os.Build.VERSION.RELEASE ?: "unknown",
        versionName = BuildConfig.VERSION_NAME,
    )
}
