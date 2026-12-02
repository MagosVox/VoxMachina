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

package com.voxmachinaaudio.player.audio.scrobble

import android.content.Context
import android.util.Log
import com.voxmachinaaudio.player.audio.scrobble.db.PendingScrobbleEntity
import com.voxmachinaaudio.player.audio.scrobble.db.ScrobbleDao
import com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiClient
import com.voxmachinaaudio.player.audio.scrobble.lastfm.LastFmApiException
import com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzApiClient
import com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzAuthException
import com.voxmachinaaudio.player.audio.scrobble.listenbrainz.ListenBrainzRateLimitException
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.NetworkTrackWitnessDao
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessResolver
import com.voxmachinaaudio.player.data.identity.NetworkTrackWitnessSweep
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiClient
import com.voxmachinaaudio.player.network.subsonic.SubsonicApiException
import com.voxmachinaaudio.player.network.subsonic.SubsonicCredentialProvider
import com.voxmachinaaudio.player.network.subsonic.SubsonicErrorCode
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient

/**
 * The testable core of [ScrobbleSubmissionWorker.doWork].
 *
 * Mirrors
 * [com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker]'s
 * own split with
 * [com.voxmachinaaudio.player.data.enrichment.submission.ContributionPass]:
 * `doWork` is a one-line delegator that assembles dependencies from
 * `applicationContext` (a real [android.content.Context], a Room DAO, a
 * Keystore read) and hands them to [run] as plain parameters/lambdas — no
 * [androidx.work.WorkerParameters] or [androidx.work.CoroutineWorker]
 * construction is needed to exercise the dispatch logic directly. This
 * codebase deliberately carries no `androidx.work:work-testing` dependency
 * (see
 * [com.voxmachinaaudio.player.data.enrichment.submission.ContributionWorker.rearmPeriodicIfConsented]'s
 * own KDoc); this split is the established answer to "how do you unit-test a
 * `CoroutineWorker`'s real logic here."
 *
 * [run] IS the entrypoint-to-boundary path: a synthetic
 * `subsonic:<serverId>` row inserted via [dao] by a test, driven through
 * [ScrobbleDispatchRegistry.resolve] → [submitSubsonic] → either a real
 * network round-trip (submit + delete) or a dead-letter mark, exercising the
 * SAME code [ScrobbleSubmissionWorker.doWork] calls in production — not a
 * hand-simulated branch copy.
 */
internal object ScrobbleSubmissionPass {

    private const val TAG = "ScrobbleSubmissionPass"

    /** Outcome [ScrobbleSubmissionWorker.doWork] maps onto [androidx.work.ListenableWorker.Result] —
     *  kept as this project's own type (not `androidx.work.ListenableWorker.Result`
     *  itself) so [run] has zero WorkManager type surface and is callable from
     *  a plain JVM/Robolectric test with no worker construction at all. */
    sealed class Outcome {
        /** Every service batch that ran either succeeded or was lawfully
         *  dead-lettered/skipped — nothing to retry. */
        object Success : Outcome()

        /** At least one service batch failed transiently (network error,
         *  rate limit) — retry the whole pass on WorkManager's own backoff. */
        object Retry : Outcome()

        /** A service's credential was positively rejected (Last.fm error 9,
         *  ListenBrainz 401, Subsonic code 40) — halt retries until the user
         *  re-authenticates. Mirrors the pre-existing `Result.failure()`
         *  short-circuit, now named. */
        object AuthFailure : Outcome()
    }

    /**
     * Runs one drain pass: dequeues [dao]'s eligible rows (excludes
     * dead-lettered — [ScrobbleDao.getAll]'s own contract), groups by
     * `serviceId`, and dispatches each group via [ScrobbleDispatchRegistry.resolve].
     *
     * @param context needed to
     *   reach [ServerEnrollmentFacade.ensureWired] (registry warm-up)
     *   and [AppDatabase] (the
     *   DAO-authority check in [submitSubsonic]); production:
     *   `applicationContext` from [ScrobbleSubmissionWorker.doWork].
     * @param dao the offline scrobble queue DAO — production: `ScrobbleDatabase.getInstance(applicationContext).scrobbleDao()`.
     * @param stateStore already-constructed persisted-flag reader — production: `PlaybackStateStore(applicationContext)`.
     * @param loadLastFmSessionKey production: `{ LastFmKeystore.loadSessionKey(applicationContext) }`.
     * @param loadListenBrainzToken production: `{ ListenBrainzKeystore.loadToken(applicationContext) }`.
     * @param subsonicHttpClient injectable for tests (MockWebServer-pointed
     *   [OkHttpClient]); production default is [VoxNetworkModule.httpClient] —
     *   the process-wide, [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]-
     *   guarded client (a bare `OkHttpClient()` default here would
     *   bypass the egress wall for every background scrobble-submission wake).
     * @param credentialStore threaded straight through to [ServerEnrollmentFacade.ensureWired] —
     *   test seam only (mirrors [ServerEnrollmentFacade.CredentialStorePort]'s
     *   own KDoc on why the REAL keystore is unreachable under plain-JVM
     *   Robolectric); production never overrides the default
     *   [ServerEnrollmentFacade.RealCredentialStore].
     * @param plexKeyStore [credentialStore]'s own Plex-lane twin, same test-
     *   seam-only contract: [ServerEnrollmentFacade.runStartupOrphanSweep] does an
     *   unconditional [ServerEnrollmentFacade.PlexKeyStorePort.storedServerIds]
     *   read that this call's own [ServerEnrollmentFacade.ensureWired] reaches, so
     *   at its production default any Robolectric test reaching
     *   this function hits the REAL
     *   `AndroidKeyStore`-backed [com.voxmachinaaudio.player.network.credential.PlexDeviceKeyStore]
     *   and throws; this parameter is the same fix [credentialStore] already
     *   models. Production never overrides the default
     *   [ServerEnrollmentFacade.RealPlexKeyStore].
     */
    suspend fun run(
        context: Context,
        dao: ScrobbleDao,
        stateStore: PlaybackStateStore,
        loadLastFmSessionKey: () -> String?,
        loadListenBrainzToken: () -> String?,
        subsonicHttpClient: OkHttpClient = VoxNetworkModule.httpClient,
        credentialStore: ServerEnrollmentFacade.CredentialStorePort = ServerEnrollmentFacade.RealCredentialStore,
        plexKeyStore: ServerEnrollmentFacade.PlexKeyStorePort = ServerEnrollmentFacade.RealPlexKeyStore,
    ): Outcome {
        // Site 3 of ensureWired's call-site list: a background
        // WorkManager wake can be the FIRST code to run in a fresh process
        // after a reboot (a periodic scrobble drain with no browse session
        // ever opened) — no orchestrator needed here, registry-only.
        ServerEnrollmentFacade.ensureWired(context, credentialStore = credentialStore, plexKeyStore = plexKeyStore)

        val pending = dao.getAll()
        if (pending.isEmpty()) return Outcome.Success

        val byService = pending.groupBy { it.serviceId }
        var allSucceeded = true

        for ((serviceId, entries) in byService) {
            try {
                // Registry-lookup dispatch. Both dead-letter arms (unrecognized
                // serviceId, recognized-prefix with no full route) take the SAME typed
                // path — see ScrobbleDispatchRegistry KDoc.
                when (val resolution = ScrobbleDispatchRegistry.resolve(serviceId)) {
                    is ScrobbleDispatchRegistry.Resolution.Handled -> when {
                        serviceId == "lastfm" -> submitLastFm(entries, dao, stateStore, loadLastFmSessionKey)
                        serviceId == "listenbrainz" -> submitListenBrainz(entries, dao, stateStore, loadListenBrainzToken)
                        serviceId.startsWith(ScrobbleDispatchRegistry.SUBSONIC_PREFIX) ->
                            submitSubsonic(
                                serviceId,
                                entries,
                                dao,
                                subsonicHttpClient,
                                AppDatabase.getInstance(context).networkTrackWitnessDao(),
                            )
                        else -> error("Unreachable: Handled resolution for unrouted serviceId $serviceId")
                    }
                    is ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler -> {
                        // The DISPATCH layer is where a subsonic:<serverId>
                        // registry miss is actually observed (ScrobbleDispatchRegistry.resolve
                        // itself performs the CredentialProviderRegistry lookup; a
                        // miss here NEVER reaches submitSubsonic at all — that
                        // method's own registry-miss branch is defensive-only, for
                        // any future caller that bypasses this dispatch). The DAO
                        // is the authority for "still enrolled?", not registry-
                        // absence alone — see resolveScrobbleRegistryMiss's own KDoc.
                        resolveScrobbleRegistryMiss(context, resolution, entries, dao)
                    }
                    is ScrobbleDispatchRegistry.Resolution.Unrecognized -> {
                        Log.w(TAG, "Dead-lettering ${entries.size} entries for unknown serviceId: $serviceId")
                        deadLetter(dao, entries)
                    }
                }
            } catch (e: LastFmApiException) {
                if (e.code == 9) {
                    Log.e(TAG, "Last.fm auth expired (error 9). Halting retries.")
                    return Outcome.AuthFailure
                }
                Log.w(TAG, "Last.fm batch failed: ${e.message}")
                allSucceeded = false
            } catch (e: ListenBrainzAuthException) {
                // Typed catch: an auth failure halts retries — an expired token will not
                // self-heal via WorkManager backoff.
                Log.e(TAG, "ListenBrainz auth expired (401). Halting retries.")
                return Outcome.AuthFailure
            } catch (e: ListenBrainzRateLimitException) {
                // 429 is transient — retry via WorkManager EXPONENTIAL backoff declared
                // at enqueue. No caller-supplied delay is possible: WorkManager
                // Result.retry() accepts none, and there is no native API to honor a
                // server-supplied Retry-After value.
                Log.w(TAG, "ListenBrainz rate limited (429). Backing off via WorkManager.")
                allSucceeded = false
            } catch (e: SubsonicApiException) {
                // Mirrors the LastFm/ListenBrainz typed-auth-halts-retries posture. Code
                // 40 (WRONG_CREDENTIALS) is the one Subsonic error code
                // SubsonicAuthNegotiator itself already treats as a positive credential
                // verdict — every other code (rate/quota/data-not-found/generic) is
                // transient from this worker's perspective and falls to the ordinary
                // retry path.
                if (e.code == SubsonicErrorCode.WRONG_CREDENTIALS) {
                    Log.e(TAG, "Subsonic auth rejected (code 40) for $serviceId. Halting retries.")
                    // R-NT-3 trigger wire. This IS the attested positive-
                    // rejection call site (SubsonicErrorCode.WRONG_CREDENTIALS
                    // only — the doctrine boundary; every other code above falls
                    // to the ordinary transient-retry path and never reaches
                    // here). runCatching: a failure here must never mask the
                    // AuthFailure outcome this catch block is already returning.
                    runCatching {
                        ServerEnrollmentFacade.handlePositiveCredentialRejection(
                            context = context,
                            serverId = serviceId.removePrefix(ScrobbleDispatchRegistry.SUBSONIC_PREFIX),
                            credentialStore = credentialStore,
                        )
                    }
                    return Outcome.AuthFailure
                }
                Log.w(TAG, "Subsonic batch failed for $serviceId: ${e.message}")
                allSucceeded = false
            } catch (e: Exception) {
                Log.w(TAG, "Scrobble batch failed for $serviceId: ${e.message}")
                allSucceeded = false
            }
        }

        return if (allSucceeded) Outcome.Success else Outcome.Retry
    }

    private suspend fun submitLastFm(
        entries: List<PendingScrobbleEntity>,
        dao: ScrobbleDao,
        stateStore: PlaybackStateStore,
        loadSessionKey: () -> String?,
    ) {
        // Defense-in-depth enabled check. Reads the authoritative persisted
        // DataStore value — independent of the @Volatile cache in PlaybackService.
        // When disabled, return without deleting entries (rows survive for
        // re-enable).
        val enabled = stateStore.lastFmEnabled.first()
        if (!enabled) {
            Log.d(TAG, "Last.fm disabled — skipping ${entries.size} entries, preserving rows")
            return
        }

        // Null-session-key posture (declared, not incidental): if the user has signed out,
        // skip submission without deleting rows. Pending attestations survive until the user
        // re-authenticates, then drain on the next worker run. See worker posture table.
        val sessionKey = loadSessionKey() ?: run {
            Log.w(TAG, "No Last.fm session key — skipping ${entries.size} entries")
            return
        }
        val client = LastFmApiClient(
            apiKey = LastFmApiClient.BUILD_API_KEY,
            apiSecret = LastFmApiClient.BUILD_API_SECRET,
        )

        // Filter stale entries before submitting. Last.fm silently discards listens
        // older than ~14 days server-side. We apply a 13-day threshold (1-day safety
        // margin) to avoid silent attestation loss.
        val cutoffMs = System.currentTimeMillis() - 13L * 24L * 60L * 60L * 1000L
        val (fresh, stale) = entries.partition { it.timestampMs >= cutoffMs }
        if (stale.isNotEmpty()) {
            // Dead-letter, never hard-delete. ScrobbleDao's own class KDoc pledges
            // "never a silent DELETE of user data"; every OTHER delete in this
            // file is a legitimate queue drain (the row's data already reached its
            // destination). A dead-lettered row still never resubmits
            // ([ScrobbleDao.getAll]'s own WHERE clause excludes it) but remains
            // visible via [ScrobbleDao.getDeadLettered] rather than vanishing
            // outright.
            Log.w(TAG, "Dead-lettering ${stale.size} scrobble entries older than 13 days (Last.fm would silently discard)")
            val deadLetteredAtMs = System.currentTimeMillis()
            for (entry in stale) { dao.markDeadLettered(entry.id, deadLetteredAtMs) }
        }
        if (fresh.isEmpty()) return

        // Submit in batches of 50 (Last.fm API limit)
        for (batch in fresh.chunked(50)) {
            client.scrobbleBatch(batch, sessionKey)
            for (entry in batch) { dao.deleteById(entry.id) }
        }
    }

    private suspend fun submitListenBrainz(
        entries: List<PendingScrobbleEntity>,
        dao: ScrobbleDao,
        stateStore: PlaybackStateStore,
        loadToken: () -> String?,
    ) {
        // Defense-in-depth enabled check (mirrors submitLastFm). When disabled,
        // return without deleting entries.
        val enabled = stateStore.listenBrainzEnabled.first()
        if (!enabled) {
            Log.d(TAG, "ListenBrainz disabled — skipping ${entries.size} entries, preserving rows")
            return
        }

        // Null-token posture (declared): skip without deleting rows. See worker posture table.
        val token = loadToken() ?: run {
            Log.w(TAG, "No ListenBrainz token — skipping ${entries.size} entries")
            return
        }
        val client = ListenBrainzApiClient()
        client.submitBatch(entries, token)
        for (entry in entries) { dao.deleteById(entry.id) }
    }

    /**
     * `subsonic:<serverId>` batch submission. Resolves the server's
     * [SubsonicCredentialProvider] (a single [CredentialProviderRegistry]
     * lookup; its own [SubsonicCredentialProvider.hostAuthority] field carries
     * the host authority) independently of whatever
     * [SubsonicScrobbleTarget][com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTarget]
     * may or may not currently be registered on [ScrobbleOrchestrator] — a batch
     * row outlives its target's registration lifetime by design (a server can be
     * unenrolled between the threshold firing and this worker running; the row
     * must still resolve honestly).
     *
     * **Unresolvable-server posture.** This method is only ever REACHED via
     * [run]'s `Handled` dispatch arm, which itself requires
     * [ScrobbleDispatchRegistry.resolve] to have already found a live
     * [SubsonicCredentialProvider] for `serverId` — a registry miss is observed
     * at the DISPATCH layer instead
     * ([ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler], resolved by
     * [resolveScrobbleRegistryMiss], the standing consumer for EVERY lane's
     * registry miss) and never reaches this method at all. The `credential ==
     * null` branch below is therefore defensive-only, for any future caller that
     * bypasses [ScrobbleDispatchRegistry] — it takes the SAME whole-batch
     * dead-letter path [resolveScrobbleRegistryMiss] takes for a
     * genuinely-unenrolled server, since this method has no DAO access to
     * distinguish "unenrolled" from "enrolled but unresolvable" the way that
     * function does.
     *
     * **Null-`nativeSongId` posture.** `scrobble.view` REQUIRES the catalog song
     * id.
     * [SubsonicScrobbleTarget][com.voxmachinaaudio.player.audio.scrobble.subsonic.SubsonicScrobbleTarget]'s
     * `isInterested` gate should prevent such a row from ever being enqueued in
     * the first place — this is the batch-side defensive twin of that same rule,
     * for any row that reaches this DAO by a path other than that target's
     * `isInterested` gate (a future producer, a manually-inserted diagnostic
     * row, a schema-migration artifact). Dead-lettered individually, distinct
     * from the whole-batch unresolvable-server case above: this row specifically
     * can NEVER submit regardless of server reachability, so it is separated
     * from any sibling rows in the same batch that DO carry a usable id.
     *
     * **Identity healing.** [PendingScrobbleEntity.nativeSongId] is a persisted,
     * cross-process-restart reference to a server-native id. It is tried FIRST
     * as a cache key. Only when the SERVER ITSELF reports the id unknown
     * ([SubsonicErrorCode.DATA_NOT_FOUND] — a genuine churn signal, never a
     * network/auth failure, which this catch is deliberately narrow to) does
     * [healAndRetry] consult [NetworkTrackWitnessResolver] against this row's
     * OWN shadow tuple
     * (`artist`/`album`/`trackTitle`/`trackNumber`/`durationMs`/`mbid` — already
     * fully carried on [PendingScrobbleEntity], no second store read needed to
     * reconstruct the evidence). This method runs only from a
     * [androidx.work.WorkManager] background drain (a periodic/one-shot worker),
     * never from the prewarm/gapless drain-swap window a live playback session
     * occupies — there is no shared call path between this class and
     * [com.voxmachinaaudio.player.engine.workflow.PlaybackSourceResolver]/[com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver]
     * at all.
     */
    private suspend fun submitSubsonic(
        serviceId: String,
        entries: List<PendingScrobbleEntity>,
        dao: ScrobbleDao,
        httpClient: OkHttpClient,
        witnessDao: NetworkTrackWitnessDao,
    ) {
        val serverId = serviceId.removePrefix(ScrobbleDispatchRegistry.SUBSONIC_PREFIX)
        val credential = CredentialProviderRegistry.lookup(serverId) as? SubsonicCredentialProvider
        if (credential == null) {
            // Defensive-only — see this method's own KDoc; ScrobbleDispatchRegistry
            // already filters a registry miss to the RecognizedNoHandler arm.
            Log.w(
                TAG,
                "Dead-lettering ${entries.size} subsonic entries for serverId=$serverId — unresolvable " +
                    "(no SubsonicCredentialProvider registered)",
            )
            deadLetter(dao, entries)
            return
        }

        val (submittable, unsubmittable) = entries.partition { it.nativeSongId != null }
        if (unsubmittable.isNotEmpty()) {
            Log.w(
                TAG,
                "Dead-lettering ${unsubmittable.size} subsonic entries with null nativeSongId — " +
                    "scrobble.view cannot submit without a catalog song id",
            )
            deadLetter(dao, unsubmittable)
        }
        if (submittable.isEmpty()) return

        val client = SubsonicApiClient(credential.hostAuthority, httpClient)
        val sweep = NetworkTrackWitnessSweep(witnessDao)
        for (entry in submittable) {
            try {
                client.scrobble(
                    credential = credential,
                    id = requireNotNull(entry.nativeSongId),
                    timeMs = entry.timestampMs,
                    submission = true,
                )
                dao.deleteById(entry.id)
            } catch (e: SubsonicApiException) {
                if (e.code != SubsonicErrorCode.DATA_NOT_FOUND) throw e
                // Behaviour preserved on a Dropped/no-candidate outcome (every other
                // code is transient and falls to the ordinary retry path):
                // healAndRetry only SWALLOWS this exception when it actually healed
                // and resubmitted; otherwise it rethrows [e] unchanged so the outer
                // catch's Outcome.Retry/row-survives contract holds.
                val healed = healAndRetry(entry, serverId, credential, client, dao, witnessDao, sweep)
                if (!healed) throw e
            }
        }
    }

    /**
     * Identity-healing body — see [submitSubsonic]'s own KDoc. [entry]'s
     * `nativeSongId` was just proven stale by a live `error.code=70`. Resolves
     * against [witnessDao]'s candidate rows via
     * [NetworkTrackWitnessResolver.resolve] (MBID candidates when
     * [PendingScrobbleEntity.mbid] is non-null, always shadow-tuple candidates —
     * this entry carries no locator evidence, so tier 3 is structurally
     * unreachable from this call site). A
     * [NetworkTrackWitnessResolver.MatchResult.Matched] resolves to the MATCHED
     * row's OWN current `nativeId` ([NetworkTrackWitnessDao.byRowId]) and
     * retries submission ONCE with the healed id — success deletes the row
     * exactly as the direct-hit path does and returns `true`.
     * [NetworkTrackWitnessResolver.MatchResult.Dropped] (zero, ambiguous, or
     * uncorroborated candidates — guessing is forbidden) marks the stale id
     * observed-absent ([NetworkTrackWitnessSweep.markObservedAbsent]) and
     * returns `false` — the caller rethrows the original exception, leaving the
     * row eligible for the NEXT drain pass, un-dead-lettered (a later browse may
     * yet populate the witness evidence this pass lacked).
     *
     * **Guarded resubmit.** The retry [SubsonicApiClient.scrobble] call in the
     * [Matched] branch is itself wrapped: if the HEALED id ALSO comes back
     * [SubsonicErrorCode.DATA_NOT_FOUND] (a double-churn residual — the witness
     * store's own candidate row was itself stale by the time this retry reached
     * the server, e.g. a second rescan landed between
     * [NetworkTrackWitnessResolver.resolve] and this call), the healed row is
     * marked observed-absent too ([NetworkTrackWitnessSweep.markObservedAbsent]
     * for the HEALED id) and this function returns `false`, taking the EXACT
     * SAME "unhealed" path as a [Dropped] resolution: [submitSubsonic] rethrows
     * the ORIGINAL exception unchanged, preserving the
     * `Outcome.Retry`/row-survives contract. The guard is required because an
     * exception thrown INSIDE [submitSubsonic]'s catch block is not re-caught by
     * Kotlin: it would propagate to [run]'s per-service loop and silently
     * abandon every OTHER entry still queued for this service on this pass, so a
     * single double-churned row could starve unrelated, healthy rows. Any OTHER
     * [SubsonicApiException] from the resubmit (a genuine ops failure/auth code,
     * not a second churn signal) is rethrown as-is — only [DATA_NOT_FOUND]
     * carries a defined "try healing again" meaning at this call site.
     *
     * @return `true` iff the row was healed, resubmitted, and deleted.
     */
    private suspend fun healAndRetry(
        entry: PendingScrobbleEntity,
        serverId: String,
        credential: SubsonicCredentialProvider,
        client: SubsonicApiClient,
        dao: ScrobbleDao,
        witnessDao: NetworkTrackWitnessDao,
        sweep: NetworkTrackWitnessSweep,
    ): Boolean {
        val staleNativeId = requireNotNull(entry.nativeSongId)
        val shadow = NetworkTrackWitnessResolver.ShadowTuple(
            artist = entry.artist,
            album = entry.album,
            title = entry.trackTitle,
            trackNumber = entry.trackNumber,
            durationSec = (entry.durationMs / 1000L).toInt(),
        )
        val candidates = buildList {
            entry.mbid?.let { addAll(witnessDao.candidatesByMbid(serverId, it)) }
            addAll(
                witnessDao.candidatesByShadowTuple(
                    serverId = serverId,
                    artist = shadow.artist,
                    album = shadow.album,
                    title = shadow.title,
                    trackNumber = shadow.trackNumber,
                    durationSec = shadow.durationSec,
                ),
            )
        }.distinctBy { it.rowId }.map {
            NetworkTrackWitnessResolver.Candidate(
                rowId = it.rowId,
                mbid = it.mbid,
                shadow = NetworkTrackWitnessResolver.ShadowTuple(it.artist, it.album, it.title, it.trackNumber, it.durationSec),
                locatorBasename = it.locatorBasename,
            )
        }
        val live = NetworkTrackWitnessResolver.LiveEvidence(mbid = entry.mbid, shadow = shadow, locatorBasename = null)

        return when (val resolution = NetworkTrackWitnessResolver.resolve(live, candidates)) {
            is NetworkTrackWitnessResolver.MatchResult.Matched -> {
                val healedId = witnessDao.byRowId(resolution.rowId)?.nativeId
                if (healedId == null) {
                    Log.w(TAG, "Leg 2 heal: matched rowId=${resolution.rowId} vanished before re-read — skipping this pass")
                    return false
                }
                Log.i(TAG, "Leg 2 heal: serverId=$serverId nativeSongId $staleNativeId -> $healedId (tier=${resolution.tier})")
                try {
                    client.scrobble(credential = credential, id = healedId, timeMs = entry.timestampMs, submission = true)
                    dao.deleteById(entry.id)
                    true
                } catch (e2: SubsonicApiException) {
                    // W-C7 guarded resubmit — see this method's own KDoc.
                    if (e2.code != SubsonicErrorCode.DATA_NOT_FOUND) throw e2
                    Log.w(TAG, "Leg 2 heal: healed id=$healedId ALSO code=70 (double-churn) — treating as unhealed")
                    sweep.markObservedAbsent(serverId, healedId)
                    false
                }
            }
            NetworkTrackWitnessResolver.MatchResult.Dropped -> {
                Log.w(TAG, "Leg 2 heal: serverId=$serverId nativeSongId=$staleNativeId dropped (AN-2) — preserving row for a future pass")
                sweep.markObservedAbsent(serverId, staleNativeId)
                false
            }
        }
    }

    /**
     * Marks every entry in [entries] dead-lettered — excludes them
     * from future [ScrobbleDao.getAll] sweeps without deleting them. A
     * `dao.markDeadLettered` failure here propagates to the outer
     * `catch (e: Exception)` in [run], which sets the batch's success flag to
     * false and retries the whole batch on the next worker run — the row
     * stays visible and eligible for dead-lettering again; it is never
     * silently dropped.
     */
    private suspend fun deadLetter(dao: ScrobbleDao, entries: List<PendingScrobbleEntity>) {
        val deadLetteredAtMs = System.currentTimeMillis()
        for (entry in entries) { dao.markDeadLettered(entry.id, deadLetteredAtMs) }
    }

    /**
     * The DAO is the authority for "still enrolled?", not registry-absence
     * alone. [ScrobbleDispatchRegistry.resolve] already performed the
     * [CredentialProviderRegistry] lookup that produced [resolution] — ANY
     * lane-prefixed row (`subsonic:<serverId>` or `plex:<serverId>`) resolves
     * here EXACTLY when that lookup missed; this function is the standing
     * [ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler] consumer for
     * every registered lane, [ScrobbleDispatchRegistry.PLEX_PREFIX]'s rows
     * included. [run] already ran [ServerEnrollmentFacade.ensureWired] before
     * dispatch could reach this branch, so the miss means one of two genuinely
     * different things — and only [AppDatabase]'s
     * [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao] can
     * distinguish them:
     *
     * - **No [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity]
     *   row at all** — the server was genuinely unenrolled since the row was
     *   queued. The WHOLE batch is dead-lettered, never retried indefinitely:
     *   an unenrolled server will never become resolvable again on its own,
     *   so infinite retry would accumulate forever.
     * - **A row EXISTS but the registry still misses** — enrolled but
     *   unresolvable (e.g. the keystore credential was lost/cleared outside
     *   the facade's own unenroll path). This is the SAME "needs-credentials"
     *   shape [ServerEnrollmentFacade.runStartupOrphanSweep] itself flags
     *   rather than unenrolling — the row survives, the batch is
     *   preserved for a future re-auth drain, and it is NEVER dead-lettered
     *   (a genuinely-recoverable state must never be treated as terminal).
     */
    private suspend fun resolveScrobbleRegistryMiss(
        context: Context,
        resolution: ScrobbleDispatchRegistry.Resolution.RecognizedNoHandler,
        entries: List<PendingScrobbleEntity>,
        dao: ScrobbleDao,
    ) {
        val enrolledRow = AppDatabase.getInstance(context).serverEnrollmentDao().byServerId(resolution.serverId)
        if (enrolledRow == null) {
            Log.w(
                TAG,
                "Dead-lettering ${entries.size} entries for serviceId=${resolution.serviceId} — " +
                    "unenrolled (no ServerEnrollmentEntity row; credentialFound=${resolution.credentialFound})",
            )
            deadLetter(dao, entries)
        } else {
            Log.w(
                TAG,
                "Skipping ${entries.size} entries for serviceId=${resolution.serviceId} — enrolled " +
                    "but credential unresolvable (needs-credentials); preserving rows for a future re-auth drain",
            )
        }
    }
}
