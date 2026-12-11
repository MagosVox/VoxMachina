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

package com.voxmachinaaudio.player.ui.viewmodel

import android.app.Application
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import androidx.annotation.VisibleForTesting
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumRelicArtDao
import com.voxmachinaaudio.player.data.sanctum.BP_PURE_BIT
import com.voxmachinaaudio.player.data.sanctum.LAURELS_FLOOR_MS
import com.voxmachinaaudio.player.data.sanctum.LaurelCatalog
import com.voxmachinaaudio.player.data.sanctum.LadderAxis
import com.voxmachinaaudio.player.data.sanctum.USB_DEVICE_KEY_PATTERN
import com.voxmachinaaudio.player.data.sanctum.LaurelInputSnapshot
import com.voxmachinaaudio.player.data.sanctum.SanctumTime
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.data.sanctum.computeBestBpStreak
import com.voxmachinaaudio.player.data.sanctum.computeCurrentBpStreak
import com.voxmachinaaudio.player.data.sanctum.computeDayStreak
import com.voxmachinaaudio.player.data.sanctum.computeDisciplinedHandRatio
import com.voxmachinaaudio.player.data.sanctum.computeUnhastenedRatio
import com.voxmachinaaudio.player.data.sanctum.computeFidelityRowsWithUnionDenom
import com.voxmachinaaudio.player.data.sanctum.computeHistogramSharePercents
import com.voxmachinaaudio.player.data.sanctum.computeLongestVigil
import com.voxmachinaaudio.player.data.sanctum.evaluateLineageOneShots
import com.voxmachinaaudio.player.share.SanctumArchive
import com.voxmachinaaudio.player.share.SanctumArchiveIo
import com.voxmachinaaudio.player.share.SanctumShareSnapshot
import com.voxmachinaaudio.player.ui.util.formatLongVigilDuration
import com.voxmachinaaudio.player.ui.util.formatLongVigilDurationLong
import com.voxmachinaaudio.player.ui.util.formatThousands
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.concurrent.TimeUnit
import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME

/**
 * ViewModel for the Sanctum Anamnesium surface.
 *
 * Every chapter StateFlow is derived
 * from queries against the `sanctum_events` event-log spine via
 * [SanctumEventDao]; the change-ticker ([SanctumEventDao.observeChangeTicker])
 * is the universal invalidation signal. The writer
 * ([SanctumWriter]) populates the spine.
 *
 * Each flow uses the `conflate().map` idiom over `mapLatest` so a burst of
 * insert events collapses into a single reducer pass per settled batch (no
 * mid-query cancellation cascade under churn).
 *
 * Public state types (`LongVigilState`, `WitnessedAudibleState`,
 * `HardwareAnnalState`, `RefrainState`, `ListenerLaurelsState`) are
 * kept stable; downstream consumers
 * (`SanctumScreen`, `SanctumShareCard`, `FakeSanctumData`,
 * `SanctumChapterCopy`, `LaurelCatalog`) bind the
 * same shapes. The lineage one-shot evaluator
 * ([evaluateLineageOneShots]) is a pure function in
 * `SanctumLaurelReducers.kt` accepting [LaurelInputSnapshot] — testable from
 * a non-Android harness.
 */
class SanctumViewModel(application: Application) : AndroidViewModel(application) {

    private val db: AppDatabase =
        AppDatabase.getInstance(application.applicationContext)
    private val sanctumEventDao: SanctumEventDao = db.sanctumEventDao()
    private val songDao = db.songDao()
    /**
     * The song-axis Refrain resolver walks
     * `songFingerprint -> logical_song -> song_logical_membership -> current songId`;
     * this DAO owns the latter two tables.
     */
    private val logicalSongDao = db.logicalSongDao()
    private val packageManager = application.applicationContext.packageManager
    private val ownPackageName = application.applicationContext.packageName

    /**
     * Process-singleton writer for conferral
     * stamping. Fire-and-forget dispatch from the listener-laurel and DAC-
     * accolade reducers. See [SanctumWriter.stampNewLaurelConferrals].
     */
    private val sanctumWriter: SanctumWriter =
        SanctumWriter.getInstance(application.applicationContext)

    /**
     * Relic-art DAO for the cornerstone BLOB lookup.
     */
    private val relicArtDao: SanctumRelicArtDao = db.sanctumRelicArtDao()

    /**
     * Song-witness DAO — the durable, deletion-surviving title/artist store. Used by the Memoriae Sacrae cornerstone to recover a first's name when
     * its `songs` row is gone (live lookup fails).
     */
    private val songWitnessDao = db.sanctumSongWitnessDao()

    /**
     * §VII — The Memoriae Sacrae first-witnesses chamber state.
     *
     * Spine derivation per change-ticker tick:
     *  - origin = `dao.earliestEventTs()` (empty-gate)
     *  - cornerstone = first `axis='session' value='whole_track'` row + songId lookup
     *    + relic-art blob decode from `sanctum_relic_art` via [SanctumRelicArtDao]
     *  - firstBitPerfect = first `whole_track` row with `(intValue & 1) = 1`
     *  - codecLineages = `firstCrossingPerCodec()` mapped + sorted chronologically
     *  - firstDevice = `firstEverBoundDeviceKey()` + firstObservedTs + mostRecentName
     *  - firstDsd = `firstDsdRouteTs()`
     *  - firstSanctumOpening = `firstSanctumOpeningTs()`
     *  - firstCatalog = `firstCatalogScanRow()` (earliest row + its count)
     *
     * All display data is pre-formatted as strings in the reducer; the composable layer
     * reads pre-resolved fields only.
     */
    val memoriaeSacraeState: StateFlow<MemoriaeSacraeState> =
        sanctumEventDao.observeChangeTicker()
            .conflate()
            .map { computeMemoriaeSacraeState() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STATEFLOW_SUBSCRIPTION_TIMEOUT_MS),
                initialValue = MemoriaeSacraeState.Loading,
            )

    /**
     * §1 — The Long Vigil chapter state.
     *
     * Spine derivation per change-ticker tick:
     *  - `daysKindled` = `dao.distinctAudibleDayKeysDescUnion().size`
     *  - `audibleHours` = `dao.sumAllAudibleDurationMsUnion() / MS_PER_HOUR_DOUBLE`
     *  - `tracksHeardWhole` = `dao.countWholeTrackSessions()`
     *  - `tracksStarted` = `dao.countSessionStarts()`
     *  - calendar streak (current/best) = [computeDayStreak] over the dayKey list
     *  - `longestSessionMs` = [computeLongestVigil] over `sanctumEventDao.selectAllFidelityRows()`
     *  - `bpCompletions` = `dao.selectAllSessions().count { bp_bit set }`
     *  - `bpStreakCurrent` = [computeCurrentBpStreak] over `sanctumEventDao.selectRecentSessions(500)`
     *  - `bpStreakBest` = [computeBestBpStreak] over `sanctumEventDao.selectAllSessions()`
     *
     * BP-streak and longest-vigil values are computed directly here per
     * change-ticker tick via DAO + pure reducer — symmetric with the other
     * chapter derivations and consistent with the spine-as-single-source
     * doctrine. (`.value` on a WhileSubscribed writer flow does not subscribe,
     * so it would sample a silent zero.)
     */
    val longVigilState: StateFlow<LongVigilState> =
        sanctumEventDao.observeChangeTicker()
            .conflate()
            .map { computeLongVigilState() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STATEFLOW_SUBSCRIPTION_TIMEOUT_MS),
                initialValue = LongVigilState.Loading,
            )

    /**
     * §2 — The Witnessed Audible chapter state.
     *
     * Spine derivation: total audible ms via [SanctumEventDao.sumAllAudibleDurationMsUnion]
     * (union of covenant fidelity + Heretical listening + Penitent listening rows) gates
     * the empty/ready branch. Histograms are [SanctumEventDao.durationHistogramByAxis]
     * (`codec` for format, `fidelity` for the covenant portion of the fidelity table).
     * Two additional set-apart rows ("Heretical", "Penitent") are appended to the Fidelity
     * sub-table via [SanctumEventDao.sumDurationMsByAxis] — their sharePercent is computed
     * against the same union total, so the fidelity column sums to 100% across all roads.
     * Format rows render verbatim publisher vocabulary;
     * fidelity labels are lightly humanised (BIT_PERFECT → "Bit Perfect" etc.) for display only.
     */
    val witnessedAudibleState: StateFlow<WitnessedAudibleState> =
        sanctumEventDao.observeChangeTicker()
            .conflate()
            .map { computeWitnessedAudibleState() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STATEFLOW_SUBSCRIPTION_TIMEOUT_MS),
                initialValue = WitnessedAudibleState.Loading,
            )

    /**
     * §3 — The Hardware Annal chapter state.
     *
     * Spine derivation: enumerate distinct DACs via
     * [SanctumEventDao.distinctDeviceKeys]; for each, compose a [DacCard] from
     * per-DAC aggregates (most-recent name via
     * [SanctumEventDao.mostRecentDeviceNameFor], first/last bind timestamps,
     * audible/BP/fault sums, top codec). Top [HARDWARE_TOP_N] surface as
     * featured cards; the remainder fold into a compact tail.
     */
    val hardwareAnnalState: StateFlow<HardwareAnnalState> =
        sanctumEventDao.observeChangeTicker()
            .conflate()
            .map { computeHardwareAnnalState() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STATEFLOW_SUBSCRIPTION_TIMEOUT_MS),
                initialValue = HardwareAnnalState.Loading,
            )

    /**
     * §4 — The Refrain chapter state.
     *
     * Spine derivation: [SanctumEventDao.topAlbums] (superseded in production by
     * [allAlbumGroups][SanctumEventDao.allAlbumGroups] merge-before-limit) /
     * [SanctumEventDao.topArtists] return top-N rows keyed on the denormalized
     * `albumId` / `artistId` columns on `axis='session'` rows. Names are
     * reverse-looked-up via `SongDao.findFirstSongByAlbumId` (album) and
     * `SongDao.findFirstSongByNormalizedArtist` (artist). The song axis (track
     * work names) resolves via [computeSongRefrain] — the fingerprint-keyed
     * stable-anchor resolver, NOT
     * `topSongs`'s frozen-`songId` grouping. Reverse-lookup misses are dropped
     * via `mapNotNull`: a refrain
     * entry is silently absent when the underlying library row was pruned).
     *
     * **Recompute trigger unions two invalidation sources.** The
     * change-ticker alone misses a post-restore scenario: an archive restore
     * lands `sanctum_events` rows with stamped fingerprints, but until the NEXT
     * qualifying play fires no Sanctum write occurs, so
     * [SanctumEventDao.observeChangeTicker] never re-emits — the song Refrain
     * would sit resolved-empty until then even though the library has already
     * re-scanned and rebuilt `logical_song`/`song_logical_membership`. Unioning
     * with [LogicalSongDao.membershipCountFlow] (the existing reactive signal
     * the Manage Duplicates overflow toggle already depends on — no new
     * observer invented) fires the recompute the moment membership rebuild
     * completes, independent of any new Sanctum write.
     */
    val refrainState: StateFlow<RefrainState> =
        combine(
            sanctumEventDao.observeChangeTicker(),
            logicalSongDao.membershipCountFlow(),
        ) { _, _ -> Unit }
            .conflate()
            .map { computeRefrainState() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STATEFLOW_SUBSCRIPTION_TIMEOUT_MS),
                initialValue = RefrainState.Loading,
            )

    /**
     * §5 — The Listener Laurels chapter state.
     *
     * Spine derivation: build a [LaurelInputSnapshot] from per-axis
     * aggregates + the install timestamp from `PackageManager`. Below-floor
     * branch (inline at [computeListenerLaurelsState]) emits
     * `EmptyBelowFloor` when no one-shots are earned, else passes the
     * one-shot list through [stampAndEnrichListenerLaurels] so the
     * `conferredAt` date renders the same as the above-floor path. Above-floor branch evaluates every active ladder axis
     * against its spine-derived value, merges with the one-shots, runs the
     * same enrichment helper, and sorts by classSortKey then axisSortKey.
     */
    val listenerLaurelsState: StateFlow<ListenerLaurelsState> =
        sanctumEventDao.observeChangeTicker()
            .conflate()
            .map { computeListenerLaurelsState() }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(STATEFLOW_SUBSCRIPTION_TIMEOUT_MS),
                initialValue = ListenerLaurelsState.Loading,
            )


    private suspend fun computeLongVigilState(): LongVigilState = withContext(Dispatchers.IO) {
        // Union covenant + heretical listening
        val totalAudibleMs = sanctumEventDao.sumAllAudibleDurationMsUnion()
        if (totalAudibleMs <= 0L) return@withContext LongVigilState.Empty
        val tracksHeardWhole = sanctumEventDao.countWholeTrackSessions()
        val tracksStarted = sanctumEventDao.countSessionStarts().toLong()
        val waywardWholeTracks = sanctumEventDao.countWaywardWholeTracksAllTime()
        // Union: day-streak credit includes heretical listening days
        val dayKeysDesc = sanctumEventDao.distinctAudibleDayKeysDescUnion()
        val daysKindled = dayKeysDesc.size.toLong()
        val todayKey = SanctumTime.localDayKey(System.currentTimeMillis())
        val (streakCurrent, streakBest) = computeDayStreak(dayKeysDesc, todayKey)
        // Single `selectAllSessions()` read shared between the bpCompletions
        // count and the best-BP-streak reducer.
        // Both consumers walk the same row list.
        val allSessions = sanctumEventDao.selectAllSessions()
        val bpCompletions = allSessions.count {
            ((it.intValue ?: 0L) and BP_PURE_BIT) == BP_PURE_BIT
        }.toLong()
        // BP-streak and longest-vigil are computed directly per change-ticker
        // tick via DAO + pure reducer — symmetric with the other chapter
        // derivations and consistent with the spine-as-single-source doctrine.
        // (Writer-cached values sampled via `.value` on WhileSubscribed flows with no
        // subscriber never start the upstream, so the initial 0 would be returned forever.)
        val bpStreakCurrent =
            computeCurrentBpStreak(sanctumEventDao.selectRecentSessions(500)).toLong()
        val bpStreakBest = computeBestBpStreak(allSessions).toLong()
        val longestSessionMs =
            computeLongestVigil(sanctumEventDao.selectAllFidelityRows())
        LongVigilState.Ready(
            daysKindled = daysKindled,
            audibleHours = totalAudibleMs / SanctumTime.MS_PER_HOUR_DOUBLE,
            tracksHeardWhole = tracksHeardWhole,
            tracksStarted = tracksStarted,
            waywardWholeTracks = waywardWholeTracks,
            calendarStreakCurrent = streakCurrent.toLong(),
            calendarStreakBest = streakBest.toLong(),
            longestSessionMs = longestSessionMs,
            bpCompletions = bpCompletions,
            bpStreakCurrent = bpStreakCurrent,
            bpStreakBest = bpStreakBest,
        )
    }

    private suspend fun computeWitnessedAudibleState(): WitnessedAudibleState =
        withContext(Dispatchers.IO) {
            // Union covenant + heretical + Penitent. The union total is also the
            // sharePercent denominator for ALL fidelity rows.
            val totalAudibleMs = sanctumEventDao.sumAllAudibleDurationMsUnion()
            if (totalAudibleMs <= 0L) return@withContext WitnessedAudibleState.Empty

            // Format (codec) sub-table — per-axis-sum denominator. Wayward hours fold into
            // existing format buckets at the codec emit.
            val codecRows = sanctumEventDao.durationHistogramByAxis("codec")
            val codecBuckets = computeHistogramSharePercents(
                rows = codecRows,
                labelOf = { it.bucket },
                hoursOf = { it.totalMs / SanctumTime.MS_PER_HOUR_DOUBLE },
            )

            // Fidelity sub-table — all rows denominated against the union total so
            // the column sums to 100% of everything heard.
            // [computeFidelityRowsWithUnionDenom] builds covenant rows + the two
            // set-apart wayward rows in one pass.
            val covenantFidelityRows = sanctumEventDao.durationHistogramByAxis("fidelity")
            val hereticalMs = sanctumEventDao.sumDurationMsByAxis("heretical_listening")
            val penitentMs = sanctumEventDao.sumDurationMsByAxis("penitent_listening")
            val fidelityBuckets = computeFidelityRowsWithUnionDenom(
                covenantRows = covenantFidelityRows,
                hereticalMs = hereticalMs,
                penitentMs = penitentMs,
                unionTotalMs = totalAudibleMs,
                labelOf = { fidelityDisplayLabel(it.bucket) },
                hereticalLabel = fidelityDisplayLabel("heretical_listening"),
                penitentLabel = fidelityDisplayLabel("penitent_listening"),
            )

            WitnessedAudibleState.Ready(
                formatRows = codecBuckets,
                fidelityRows = fidelityBuckets,
                totalAudibleMs = totalAudibleMs,
            )
        }

    private suspend fun computeHardwareAnnalState(): HardwareAnnalState =
        withContext(Dispatchers.IO) {
            val deviceKeys = sanctumEventDao.distinctDeviceKeys()
            if (deviceKeys.isEmpty()) return@withContext HardwareAnnalState.Empty

            // ListenerContext — per-DAC laurel inputs that depend on listener-
            // level facts (first-ever-bound DAC, total DAC count). One read
            // each; reused across every per-DAC card on this tick.
            val listenerContext = ListenerContext(
                firstEverBoundVidPid = sanctumEventDao.firstEverBoundDeviceKey(),
                totalDacCount = deviceKeys.size,
            )

            val rawCards = deviceKeys.map { key -> buildDacCard(key, listenerContext) }

            // Stamper dispatch lives HERE at the caller,
            // NOT inside computeDacLaurels: keeps that function pure (the
            // `internal` testability annotation depends on it) AND batches
            // one dispatch per tick across all DACs rather than N-per-DAC.
            //
            // First Bond excluded from keyset; the date
            // is dac.firstSeenTs (genuine), not "today" (silent install-day
            // fabrication).
            //
            // Wayward parity: per-route wayward laurels are stamped to
            // their segregated conferral axes (heretical_route_/penitent_route_),
            // keyed by [DacLaurel.waywardFamily], so they never contaminate covenant
            // dac_laurel_conferred. Key shape "{deviceKey}/{title}" matches covenant;
            // per-route ladders are flat-dated (no cascade — full rank-history is a
            // listener-profile feature, mirroring covenant per-DAC behaviour).
            val covenantKeys: MutableSet<String> = mutableSetOf()
            val hereticalRouteKeys: MutableSet<String> = mutableSetOf()
            val penitentRouteKeys: MutableSet<String> = mutableSetOf()
            rawCards.forEach { card ->
                card.laurels.forEach { laurel ->
                    if (laurel.title == FIRST_BOND_TITLE) return@forEach
                    val key = "${card.vidPid}/${laurel.title}"
                    // `when` EXPRESSION (assigned to `bucket`) — Kotlin enforces
                    // exhaustiveness over `WaywardCredit?`, so a future enum member
                    // becomes a compile error rather than a silently-dropped conferral.
                    val bucket = when (laurel.waywardFamily) {
                        null -> covenantKeys
                        com.voxmachinaaudio.player.heretical.WaywardCredit.HERETICAL -> hereticalRouteKeys
                        com.voxmachinaaudio.player.heretical.WaywardCredit.PENITENT -> penitentRouteKeys
                    }
                    bucket += key
                }
            }

            // DX-S1/S2/S3 are evaluated once per hardwareAnnalState tick after the
            // per-DAC loop runs, not in a separate StateFlow (which would have no subscriber). Cross-road
            // accolades stay on dac_laurel_conferred (their axisIds carry that prefix):
            // they span both roads, so neither family axis owns them — fold them into
            // the covenant bucket so they ride the dac_laurel_conferred stamp + readback.
            val crossRoadKeys = evaluateCrossRoadAccolades()
            covenantKeys += crossRoadKeys

            // (axis → keys) pairs — SINGLE SOURCE OF TRUTH for the DAC conferral axes,
            // used by BOTH the stamp dispatch and the readback so the two can never
            // diverge. Keys are "{deviceKey}/{title}". Route-ladder titles carry
            // their axis name ("{rankLabel} of {axisName}"), so every route laurel —
            // even same-family ladders at the same tier — has a DISTINCT title, hence
            // a distinct key, row, and conferral date. Covenant DAC titles never
            // collide with wayward titles, so relocation loses nothing. Per-route
            // ladders remain flat-dated (no prior-rank cascade) in enrichDacLaurelWithStamps.
            val routeConferrals: List<Pair<String, Set<String>>> = listOf(
                "dac_laurel_conferred" to covenantKeys,
                "heretical_route_laurel_conferred" to hereticalRouteKeys,
                "penitent_route_laurel_conferred" to penitentRouteKeys,
            )
            routeConferrals.forEach { (axis, keys) -> sanctumWriter.stampNewLaurelConferrals(axis, keys) }

            val dacStamps: MutableMap<String, Long> = mutableMapOf()
            routeConferrals.forEach { (axis, _) ->
                sanctumEventDao.selectAllConferralsForAxis(axis).forEach { dacStamps[it.value] = it.startTs }
            }

            // Pop-in mitigation — same shape as the listener side. covenantKeys already
            // includes the cross-road keys (folded in above).
            val now = System.currentTimeMillis()
            (covenantKeys + hereticalRouteKeys + penitentRouteKeys).forEach { key ->
                if (key !in dacStamps) dacStamps[key] = now
            }

            // Enrich each card's laurels with conferral date + tiered priors.
            val enrichedCards = rawCards.map { card ->
                val dacFirstSeenTs = sanctumEventDao
                    .firstObservedTsForDeviceKey(card.vidPid) ?: 0L
                val enrichedLaurels = card.laurels.map { laurel ->
                    enrichDacLaurelWithStamps(
                        laurel = laurel,
                        deviceKey = card.vidPid,
                        dacFirstSeenTs = dacFirstSeenTs,
                        dacStamps = dacStamps,
                    )
                }
                card.copy(laurels = enrichedLaurels)
            }

            val cards = enrichedCards.sortedByDescending { it.audibleHours }

            val featured = cards.take(HARDWARE_TOP_N)
            val others = cards.drop(HARDWARE_TOP_N).map {
                DacCompactEntry(friendlyName = it.friendlyName, firstBoundDate = it.firstBoundDate)
            }
            HardwareAnnalState.Ready(featuredDacs = featured, otherDacs = others)
        }

    private suspend fun buildDacCard(deviceKey: String, listenerContext: ListenerContext): DacCard {
        val friendlyName = sanctumEventDao.mostRecentDeviceNameFor(deviceKey) ?: deviceKey
        val firstTs = sanctumEventDao.firstObservedTsForDeviceKey(deviceKey) ?: 0L
        val lastTs = sanctumEventDao.lastObservedTsForDeviceKey(deviceKey) ?: 0L
        val audibleMs = sanctumEventDao.sumFidelityDurationForDeviceKey(deviceKey)
        val bpMs = sanctumEventDao.sumBitPerfectDurationForDeviceKey(deviceKey)
        val faults = sanctumEventDao.countFaultsForDeviceKey(deviceKey)
        val codecHist = sanctumEventDao.codecHistogramForDeviceKey(deviceKey)
        val totalCodecMs = codecHist.sumOf { it.totalMs }
        val topFormatLine = codecHist.firstOrNull()?.let { top ->
            val pct = if (totalCodecMs > 0L) (top.totalMs * 100L / totalCodecMs).toInt() else 0
            "Most-heard format: ${top.bucket} ($pct%)"
        }
        val bpPercentLine = if (audibleMs > 0L) {
            val pct = (bpMs * 100L / audibleMs).toInt()
            "Bit Perfect: $pct% of hours"
        } else null
        val faultsLine = if (faults > 0L) "Faults survived: ${formatThousands(faults)}" else null
        val audibleHours = audibleMs / SanctumTime.MS_PER_HOUR_DOUBLE

        // Per-DAC laurel aggregates.
        // Each query is a single SUM/COUNT scoped to deviceKey; no row reads.
        val nativeDsdMs = sanctumEventDao.sumNativeDsdDurationForDeviceKey(deviceKey)
        val modulatedDsdMs = sanctumEventDao.sumModulatedDsdDurationForDeviceKey(deviceKey)
        val dsdMs = sanctumEventDao.sumDsdDurationForDeviceKey(deviceKey)
        val hiResMs = sanctumEventDao.sumHiResDurationForDeviceKey(deviceKey)
        val bindCount = sanctumEventDao.bindCountForDeviceKey(deviceKey)
        val perDacAggregates = PerDacAggregates(
            deviceKey = deviceKey,
            totalAudibleMs = audibleMs,
            bpAudibleMs = bpMs,
            nativeDsdAudibleMs = nativeDsdMs,
            modulatedDsdAudibleMs = modulatedDsdMs,
            dsdAudibleMs = dsdMs,
            hiResAudibleMs = hiResMs,
            recoverableFaultCount = faults,
            bindCount = bindCount,
            firstSeenTs = firstTs,
            lastSeenTs = lastTs,
        )

        // DH-L1/L2: Heretical hours + tracks on this route.
        // DP-L1/L2/L3/L4: Penitent hours + tracks + strict-grant + Prostrate on this route.
        // One-shots: DH-S1, DP-S1, DP-S2, DP-S3, DP-S4.
        val covenantLaurels = computeDacLaurels(perDacAggregates, listenerContext)
        val waywardLaurels = computeWaywardRouteLaurels(deviceKey)
        return DacCard(
            friendlyName = friendlyName,
            vidPid = deviceKey,
            firstBoundDate = formatDate(firstTs),
            lastBoundDate = formatDate(lastTs),
            audibleHours = audibleHours,
            audibleHoursFormatted = "%.1f hours".format(audibleHours),
            topFormatLine = topFormatLine,
            bpPercentLine = bpPercentLine,
            faultsSurvivedLine = faultsLine,
            laurels = covenantLaurels + waywardLaurels,
        )
    }

    /**
     * Evaluates all per-route wayward laurels (DH-L1/L2, DP-L1/L2/L3/L4, DH-S1,
     * DP-S1..S4) for a given [deviceKey].
     *
     * Returns an empty list for null-keyed (un-witnessed) routes — all wayward per-route
     * telemetry rows carry `deviceKey IS NOT NULL` filters, so un-witnessed devices
     * accumulate no per-route credit (WL-I1).
     */
    private suspend fun computeWaywardRouteLaurels(deviceKey: String): List<DacLaurel> {
        val earned = mutableListOf<DacLaurel>()

        fun DacLaurel(
            title: String,
            color: LaurelColor,
            citation: String,
            family: com.voxmachinaaudio.player.heretical.WaywardCredit,
        ): DacLaurel =
            com.voxmachinaaudio.player.ui.viewmodel.DacLaurel(
                title = title, color = color, citation = citation, waywardFamily = family,
            )

        fun addLadder(
            axis: com.voxmachinaaudio.player.data.sanctum.LadderAxis,
            value: Long,
            family: com.voxmachinaaudio.player.heretical.WaywardCredit,
        ) {
            val rank = axis.evaluate(value) ?: return
            earned += DacLaurel(
                title = "${rank.rankLabel} of ${axis.axisName}",
                color = rank.classSortKey.toLaurelColor(),
                citation = rank.citation,
                family = family,
            )
        }

        val heretical = com.voxmachinaaudio.player.heretical.WaywardCredit.HERETICAL
        val penitent = com.voxmachinaaudio.player.heretical.WaywardCredit.PENITENT

        // DH-L1 (Heretical hours per route)
        val dhHours = sanctumEventDao.sumHereticalListeningMsForDeviceKey(deviceKey)
        addLadder(LaurelCatalog.hereticalRouteHours, dhHours, heretical)

        // DH-L2 (Heretical tracks per route)
        val dhTracks = sanctumEventDao.countHereticalWholeTracksForDeviceKey(deviceKey)
        addLadder(LaurelCatalog.hereticalRouteTracks, dhTracks, heretical)

        // DP-L1 (Penitent hours per route — all grant-states)
        val dpHours = sanctumEventDao.sumPenitentListeningMsForDeviceKey(deviceKey)
        addLadder(LaurelCatalog.penitentRouteHours, dpHours, penitent)

        // DP-L2 (Penitent tracks per route — all grant-states)
        val dpTracks = sanctumEventDao.countPenitentWholeTracksForDeviceKey(deviceKey)
        addLadder(LaurelCatalog.penitentRouteTracks, dpTracks, penitent)

        // DP-L3 (Penitent strict-grant hours per route)
        val dpStrictHours = sanctumEventDao.sumPenitentListeningMsForDeviceKeyAndValue(deviceKey, "strict")
        addLadder(LaurelCatalog.penitentRouteStrictHours, dpStrictHours, penitent)

        // DP-L4 (Penitent Prostrate hours per route — denied)
        val dpDeniedHours = sanctumEventDao.sumPenitentListeningMsForDeviceKeyAndValue(deviceKey, "denied")
        addLadder(LaurelCatalog.penitentRouteProstrateHours, dpDeniedHours, penitent)

        // DH-S1 (First Heretical on this route)
        val dhFirstTs = sanctumEventDao.firstHereticalSessionStartTsForDeviceKey(deviceKey)
        if (dhFirstTs != null) {
            earned += DacLaurel(
                title = LaurelCatalog.dhS1FirstHeretical.rankPath,
                color = LaurelCatalog.dhS1FirstHeretical.color,
                citation = LaurelCatalog.dhS1FirstHeretical.citation,
                family = heretical,
            )
        }

        // DP-S1 (Route Petitioned — first Penitent session on this route)
        val dpFirstSessionTs = sanctumEventDao.firstPenitentSessionStartTsForDeviceKey(deviceKey)
        if (dpFirstSessionTs != null) {
            earned += DacLaurel(
                title = LaurelCatalog.dpS1RoutePetitioned.rankPath,
                color = LaurelCatalog.dpS1RoutePetitioned.color,
                citation = LaurelCatalog.dpS1RoutePetitioned.citation,
                family = penitent,
            )
        }

        // DP-S2 (Route Granted — first grant on this route)
        val dpFirstGrantTs = sanctumEventDao.firstPenitentGrantTsForDeviceKey(deviceKey)
        if (dpFirstGrantTs != null) {
            earned += DacLaurel(
                title = LaurelCatalog.dpS2RouteGranted.rankPath,
                color = LaurelCatalog.dpS2RouteGranted.color,
                citation = LaurelCatalog.dpS2RouteGranted.citation,
                family = penitent,
            )
        }

        // DP-S3 (Route Unbent — first strict-grant on this route)
        val dpFirstStrictTs = sanctumEventDao.firstPenitentStrictTsForDeviceKey(deviceKey)
        if (dpFirstStrictTs != null) {
            earned += DacLaurel(
                title = LaurelCatalog.dpS3RouteUnbent.rankPath,
                color = LaurelCatalog.dpS3RouteUnbent.color,
                citation = LaurelCatalog.dpS3RouteUnbent.citation,
                family = penitent,
            )
        }

        // DP-S4 (Constant Grant — ≥10 consecutive granted sessions on this route).
        // Pre-check total-granted count: if < 10, streak is certainly < 10.
        val dpGrantedCount = sanctumEventDao.countPenitentGrantedSessionsForDeviceKey(deviceKey)
        if (dpGrantedCount >= 10L) {
            // Full streak scan needed: verify actual consecutive run.
            val sessions = sanctumEventDao.penitentSessionsForDeviceKey(deviceKey)
            val maxStreak = computeMaxConsecutiveGrantedStreak(sessions)
            if (maxStreak >= 10) {
                earned += DacLaurel(
                    title = LaurelCatalog.dpS4ConstantGrant.rankPath,
                    color = LaurelCatalog.dpS4ConstantGrant.color,
                    citation = LaurelCatalog.dpS4ConstantGrant.citation,
                    family = penitent,
                )
            }
        }

        return earned
    }

    /**
     * Computes the maximum consecutive granted-session run from an ordered list of Penitent
     * session rows (ordered ascending by startTs).
     *
     * A granted session has `value IN {strict, repack, resample, dsp, native}`; denied breaks the streak.
     * Drives DP-S4 (Constant Grant — ≥10 consecutive).
     */
    private fun computeMaxConsecutiveGrantedStreak(
        sessions: List<com.voxmachinaaudio.player.data.db.sanctum.ValueTimestampRow>,
    ): Int {
        val grantedValues = setOf("strict", "repack", "resample", "dsp", "native")
        var maxStreak = 0
        var currentStreak = 0
        for (row in sessions) {
            if (row.value in grantedValues) {
                currentStreak++
                if (currentStreak > maxStreak) maxStreak = currentStreak
            } else {
                currentStreak = 0
            }
        }
        return maxStreak
    }

    /**
     * Evaluates cross-road accolades (DX-S1/S2/S3) for all USB-witnessed DACs.
     *
     * **DX-S1:** DH-L1 ∧ DP-L1 both reached Apostate-First (30h) on the same deviceKey.
     * **DX-S2:** Penitent service AND BP descriptor witness on the same deviceKey (USB only).
     * **DX-S3:** All three roads (covenant BP, heretical, Penitent) on the same deviceKey.
     *
     * Returns a set of conferral keys in `"{deviceKey}/{title}"` format, stamped to
     * `dac_laurel_conferred` by the caller (in computeHardwareAnnalState).
     */
    private suspend fun evaluateCrossRoadAccolades(): Set<String> {
        val keys = mutableSetOf<String>()
        val deviceKeys = sanctumEventDao.distinctDeviceKeys()
        val familiarThresholdMs = com.voxmachinaaudio.player.data.sanctum.SanctumThresholds.DX_WAYWARD_FAMILIAR_ROUTE_MS

        for (deviceKey in deviceKeys) {
            // DX-S1: DH-L1 ∧ DP-L1 both ≥ Apostate-First (30h) on same deviceKey.
            val dhMs = sanctumEventDao.sumHereticalListeningMsForDeviceKey(deviceKey)
            val dpMs = sanctumEventDao.sumPenitentListeningMsForDeviceKey(deviceKey)
            if (dhMs >= familiarThresholdMs && dpMs >= familiarThresholdMs) {
                keys += "$deviceKey/${LaurelCatalog.dxS1WaywardFamiliar.rankPath}"
            }

            // DX-S2: Penitent service AND a covenant witness on same deviceKey.
            // The covenant witness is that the Engine has ever recorded a device name for this
            // deviceKey (`mostRecentDeviceNameFor` non-null), i.e. the DAC has been bound.
            // WARNING: a `dac_laurel_conferred` row is NOT a bit-perfect witness and must never
            // be read as one - e.g. the Vessel of the Modulated Wire is earned on modulated,
            // non-bit-perfect hours. A real BP witness reads the BP duration (see DX-S3 below).
            val hasPenitentService = dpMs > 0L
            val hasCovenantWitness = sanctumEventDao.mostRecentDeviceNameFor(deviceKey) != null
            if (hasPenitentService && hasCovenantWitness) {
                keys += "$deviceKey/${LaurelCatalog.dxS2WitnessedPetition.rankPath}"
            }

            // DX-S3: All three roads on same deviceKey.
            val hasHereticalService = dhMs > 0L
            val hasCovenantBp = sanctumEventDao.sumBitPerfectDurationForDeviceKey(deviceKey) > 0L
            if (hasHereticalService && hasPenitentService && hasCovenantBp) {
                keys += "$deviceKey/${LaurelCatalog.dxS3ThreefoldWitness.rankPath}"
            }
        }
        return keys
    }

    private suspend fun computeRefrainState(): RefrainState = withContext(Dispatchers.IO) {
        val topArtistRows = sanctumEventDao.topArtists(RefrainState.REFRAIN_TOP_N)

        // Merge-before-limit album Refrain. See
        // [computeAlbumRefrain] for the remap+merge+floor+sort+take-N algorithm.
        val albumWorkNames = computeAlbumRefrain()
        val artistWorkNames = topArtistRows
            .filter { it.plays >= RefrainState.REFRAIN_FLOOR }
            .mapNotNull { row -> songDao.findFirstSongByNormalizedArtist(row.id)?.artist }
        // Fingerprint-keyed stable-anchor Refrain.
        // See [computeSongRefrain] for the drop-on-split / recency-pick algorithm.
        val trackWorkNames = computeSongRefrain()
        RefrainState.Ready(
            albumWorkNames = albumWorkNames,
            artistWorkNames = artistWorkNames,
            trackWorkNames = trackWorkNames,
        )
    }

    /**
     * Album Refrain resolution: historical recovery layered over the
     * forward-denormalized display pair.
     *
     * **Merge BEFORE limit (the load-bearing correction).** The old path called
     * `topAlbums(LIMIT)` — the SQL `LIMIT` cut groups by their FROZEN `albumId` before
     * Kotlin could reunify them. After the re-key a single album's history can span
     * two frozen ids: a POSITIVE pre-update OS id (frozen on old `sanctum_events` rows)
     * and a NEGATIVE post-update synthetic id (on forward rows). Each can fall below the
     * top-N cut individually yet rank IN once summed. So here we fetch ALL groups
     * un-limited ([allAlbumGroups]), remap+merge in Kotlin, THEN floor/sort/take-N.
     *
     * **Recovery vector.** Live MediaStore `songs` retain the OS album id inside
     * `albumArtUri` (`…/albumart/<osId>`, written at `LibrarySyncManager.kt:6013`) while
     * the `albumId` column now holds the negative synthetic id. We build
     * `osId -> currentSyntheticAlbumId` from those live rows and remap a frozen POSITIVE
     * group onto the album's current synthetic group. A NEGATIVE frozen id is already a
     * current synthetic id → kept as-is (SAF rows have no OS art id, so they are never
     * remapped — the accepted retagged-edition SAF loss, unchanged).
     *
     * **Split edge (documented, minority).** If a historical album split (one OS id →
     * several current synthetic ids), the osId map resolves to ONE edition; pre-split
     * history attributes there. A frozen row cannot disambiguate which edition; this is
     * deterministic — `albumArtUriToAlbumId()` returns its rows sorted by `albumId` so the highest
     * current albumId wins the `.toMap()` slot on every render — and accepted.
     *
     * **Display + never-misattribute.** For each merged group prefer any non-null
     * STORED display pair (forward rows carry the stamp); else live-join
     * `findFirstSongByAlbumId(effectiveId)` on the CURRENT id (a historical-only album
     * whose name is thereby RECOVERED). If neither resolves, the group is null-dropped —
     * never shown against the wrong album.
     */
    private suspend fun computeAlbumRefrain(): List<String> {
        // osId -> current (synthetic) albumId, deduped. Many songs map to one album; the
        // last row seen wins the .toMap() slot. albumArtUriToAlbumId() returns
        // its rows sorted by `albumId`, so on a split edge the HIGHEST
        // current albumId for an osId is last → wins deterministically, independent of
        // SQLite scan order. Which edition wins is not truth-bearing (see split-edge
        // note below) — the Kotlin sort by `albumId` inside albumArtUriToAlbumId() only makes it
        // STABLE across renders.
        val osIdToCurrentAlbumId: Map<Long, Long> =
            songDao.albumArtUriToAlbumId()
                .mapNotNull { row ->
                    val osId = parseOsAlbumArtId(row.albumArtUri) ?: return@mapNotNull null
                    osId to row.albumId
                }
                .toMap()

        // Pure remap+merge+floor+sort+take-N (unit-tested via mergeAlbumRefrainGroups).
        val merged = mergeAlbumRefrainGroups(
            groups = sanctumEventDao.allAlbumGroups(),
            osIdToCurrentAlbumId = osIdToCurrentAlbumId,
            floor = RefrainState.REFRAIN_FLOOR,
            topN = RefrainState.REFRAIN_TOP_N,
        )

        return merged.mapNotNull { m ->
            // Prefer the forward-denormalized STORED pair. Pure render —
            // [renderStoredAlbumRefrainName], unit-testable without the DAO.
            renderStoredAlbumRefrainName(m.displayName, m.displayArtist)
                ?: run {
                    // Historical-only (no forward stamp): live-join on the CURRENT id.
                    // Null-drop if it no longer resolves — never misattribute.
                    val song = songDao.findFirstSongByAlbumId(m.effectiveId)
                    if (song != null) "${song.album} — ${song.artist}" else null
                }
        }
    }

    /**
     * Test seam.
     *
     * Drives the SAME [computeAlbumRefrain] body the [refrainState] flow consumes, so a
     * Robolectric integration test can exercise the FULL wiring seam the pure unit tests
     * cannot reach: `songDao.albumArtUriToAlbumId()` osId-map build →
     * [mergeAlbumRefrainGroups] remap+merge → `songDao.findFirstSongByAlbumId(effectiveId)`
     * live-join RECOVERY of a historical-only album → the rendered name list. A revert of
     * `m.effectiveId` back to `m.id` (the original bug shape) compiles and passes every
     * PURE test, but breaks this end-to-end recovery — this accessor is what makes that
     * regression observable. No production caller; the real flow uses [computeAlbumRefrain]
     * directly.
     */
    @VisibleForTesting
    internal suspend fun computeAlbumRefrainForTest(): List<String> = computeAlbumRefrain()

    /**
     * Song Refrain resolution (song-axis
     * anchor). Mirrors [computeAlbumRefrain]'s merge-before-limit shape but resolves
     * a DIFFERENT chain and DIFFERENT ambiguity semantics — see [resolveSongRefrainGroups]
     * KDoc for the drop-on-split / recency-pick spec (the load-bearing spec).
     *
     * **Chain:** stored `songFingerprint` (stamped at write-time by
     * [SanctumWriter], the SAME text-fingerprint primitive that keys `logical_song`)
     * → `logical_song` (matched by fingerprint) → `song_logical_membership` (current
     * members) → current `songId`. Un-limited fetch
     * ([SanctumEventDao.allSongFingerprintGroups] +
     * [SanctumEventDao.songFingerprintRecencyCandidates], both batched SQL — no
     * per-fingerprint round trip) → side-effect-free resolve+floor+sort+take-N in Kotlin
     * ([resolveSongRefrainGroups], unit-tested without the DAO) → live-join render.
     *
     * **Display.** Unlike the album axis (which prefers a forward-stamped display
     * string, `SanctumEventEntity` carries no song-display stamp), every resolved
     * group renders via a live join on the CURRENT songId
     * (`songDao.findSongById(effectiveId)`) — this is sound because [effectiveId] IS
     * the current, live songId by construction (the resolver's whole purpose is
     * producing a current id, not a possibly-stale one). Null-drop if the live join
     * misses (song deleted since resolution — `song_logical_membership` CASCADE-
     * deletes with its songs row; never
     * misattribute).
     */
    private suspend fun computeSongRefrain(): List<String> {
        val groups = sanctumEventDao.allSongFingerprintGroups()
        val candidates = sanctumEventDao.songFingerprintRecencyCandidates()
        val resolved = resolveSongRefrainGroups(
            groups = groups,
            candidates = candidates,
            floor = RefrainState.REFRAIN_FLOOR,
            topN = RefrainState.REFRAIN_TOP_N,
        )
        return resolved.mapNotNull { r ->
            val song = songDao.findSongById(r.effectiveId)
            if (song != null) "${song.title} — ${song.artist}" else null
        }
    }

    /**
     * Test seam, mirroring
     * [computeAlbumRefrainForTest]'s wiring-gap-closure rationale. Drives the SAME
     * [computeSongRefrain] body [refrainState] consumes, so a Robolectric integration
     * test can exercise the full wiring seam
     * ([SanctumEventDao.allSongFingerprintGroups] +
     * [SanctumEventDao.songFingerprintRecencyCandidates] → [resolveSongRefrainGroups]
     * → `songDao.findSongById` live-join) against a real Room DB. No production
     * caller; the real flow uses [computeSongRefrain] directly.
     */
    @VisibleForTesting
    internal suspend fun computeSongRefrainForTest(): List<String> = computeSongRefrain()

    private suspend fun computeListenerLaurelsState(): ListenerLaurelsState =
        withContext(Dispatchers.IO) {
            val snapshot = buildLaurelInputSnapshot()
            // Evaluate one-shots once; pass to the below-floor projection so the
            // above-floor path can reuse the same list as its ladder accumulator
            // (single evaluation per tick).
            val earned = evaluateLineageOneShots(snapshot)

            // Below-floor branch handles "no audible time yet" — one-shots may
            // still display when stamped. Enrichment runs on this path too —
            // see [stampAndEnrichListenerLaurels].
            if (snapshot.totalAudibleMs < LAURELS_FLOOR_MS) {
                if (earned.isEmpty()) return@withContext ListenerLaurelsState.EmptyBelowFloor

                // Build below-floor keyset from `earned` directly. At this point `earned`
                // contains ONLY one-shots from evaluateLineageOneShots — their axisSortKey
                // is oneShot.axisId per buildOneShot, so the key shape is "${axisId}/oneshot"
                // matching what stampNewLaurelConferrals + enrichLaurelWithStamps expect.
                val belowFloorKeys = earned.map { "${it.axisSortKey}/oneshot" }.toSet()

                val enriched = stampAndEnrichListenerLaurels(earned, belowFloorKeys)
                enriched.sortWith(compareBy({ it.classSortKey }, { it.axisSortKey }))
                return@withContext ListenerLaurelsState.Ready(laurels = enriched)
            }

            // Per-axis spine reads.
            // NOTE — bpAudibleMs, wholeTrackCount, and lifetimeMaxLibrarySize are
            // consumed from snapshot (single-fetch discipline).
            // The snapshot populated these in buildLaurelInputSnapshot(); no second
            // DAO read is performed here.
            val temperedMs = sanctumEventDao.sumDurationTemperedHand()
            val nativeWireMs = sanctumEventDao.sumDurationNativeDsd()
            // The modulated-playback axis. Its own feeder,
            // its own ladder; never folded into nativeWireMs (SYNC DEPENDENCY: also in currentlyEarnedKeys).
            val modulatedWireMs = sanctumEventDao.sumDurationModulatedDsd()
            val pulseDensityMs = sanctumEventDao.sumDurationPulseDensity()
            val longestVigilMs = computeLongestVigil(sanctumEventDao.selectAllFidelityRows())
            val coldStartDays = sanctumEventDao.countDistinctAudibleDays().toLong()
            // Time-of-day accolades union heretical
            val dawnMs = sanctumEventDao.sumDurationDawnHoursUnion()
            val witchingMs = sanctumEventDao.sumDurationWitchingHoursUnion()
            val dacCount = sanctumEventDao.countDistinctDeviceKey().toLong()
            val hiResMs = sanctumEventDao.sumDurationHighResTruth()
            val integrityOpens = sanctumEventDao.countUiGesture("integrity_open").toLong()
            val codexViews = sanctumEventDao.countUiGesture("codex_view").toLong()
            val tailoredMs = sanctumEventDao.sumDurationTailored()
            val convolverTailCount = sanctumEventDao.countConvolverWholeTracks().toLong()
            val faultCount = sanctumEventDao.countFaults().toLong()

            // BP-Path live ratio gate (doctrinal deviation:
            // 80% BP / total floor; see LaurelCatalog.kt KDoc).
            val totalAudibleMs = snapshot.totalAudibleMs
            val bpRatioOk = totalAudibleMs > 0 && snapshot.bpAudibleMs * 10L >= totalAudibleMs * 8L
            if (bpRatioOk) {
                evaluateLadderHours(earned, LaurelCatalog.bitPerfectPath, snapshot.bpAudibleMs)
            }

            evaluateLadderHours(earned, LaurelCatalog.temperedHand, temperedMs)
            evaluateLadderHours(earned, LaurelCatalog.nativeWire, nativeWireMs)
            evaluateLadderHours(earned, LaurelCatalog.pulseDensity, pulseDensityMs)
            evaluateLadderHours(earned, LaurelCatalog.modulatedWire, modulatedWireMs)
            evaluateLadderCount(earned, LaurelCatalog.theTail, snapshot.wholeTrackCount)
            evaluateLadderVigil(earned, LaurelCatalog.longVigil, longestVigilMs)
            evaluateLadderCount(earned, LaurelCatalog.coldStart, coldStartDays)
            evaluateLadderHours(earned, LaurelCatalog.theDawn, dawnMs)
            evaluateLadderHours(earned, LaurelCatalog.witchingHour, witchingMs)
            evaluateLadderCount(earned, LaurelCatalog.theVessels, dacCount)
            evaluateLadderHours(earned, LaurelCatalog.highResTruth, hiResMs)
            evaluateLadderCount(earned, LaurelCatalog.verifiableChain, integrityOpens)
            evaluateLadderCount(earned, LaurelCatalog.codexMachina, codexViews)
            evaluateLadderHours(earned, LaurelCatalog.theTailored, tailoredMs)
            evaluateLadderCount(earned, LaurelCatalog.convolversTail, convolverTailCount)
            evaluateLadderCount(earned, LaurelCatalog.theStorm, faultCount)
            evaluateLadderCount(earned, LaurelCatalog.theCatalog, snapshot.lifetimeMaxLibrarySize)

            evaluateLadderHours(earned, LaurelCatalog.twilightWatch, snapshot.twilightAudibleMs)

            computeDisciplinedHandRatio(snapshot.bpAudibleMs, snapshot.totalAudibleMs)?.let { bp ->
                evaluateLadderPercent(earned, LaurelCatalog.disciplinedHand, bp)
            }

            computeUnhastenedRatio(snapshot.wholeTrackCount, snapshot.sessionStartCount)?.let { bp ->
                evaluateLadderPercent(earned, LaurelCatalog.unhastened, bp)
            }

            evaluateLadderHours(earned, LaurelCatalog.fullCycle, snapshot.peakDayAudibleMs)
            evaluateLadderCount(earned, LaurelCatalog.cantorsAnchor, snapshot.peakSingleSongPlays)

            // H-L1/H-L2: Heretical listener-scope hours + whole-tracks.
            // P-L1/P-L2: Penitent all-grant hours + whole-tracks.
            // P-L3: Penitent strict-grant hours only (value='strict').
            // P-L4: Penitent "Prostrate Hours" denied-grant hours (value='denied').
            val hereticalListeningMs = sanctumEventDao.sumHereticalListeningMsAll()
            val hereticalWholeTracks = sanctumEventDao.countHereticalWholeTracksAll()
            val penitentListeningMs = sanctumEventDao.sumPenitentListeningMsAll()
            val penitentWholeTracks = sanctumEventDao.countPenitentWholeTracksAll()
            val penitentStrictMs = sanctumEventDao.sumPenitentListeningMsByValue("strict")
            val penitentDeniedMs = sanctumEventDao.sumPenitentListeningMsByValue("denied")

            evaluateLadderHours(earned, LaurelCatalog.hereticalListenerHours, hereticalListeningMs, isWayward = true)
            evaluateLadderCount(earned, LaurelCatalog.hereticalListenerTracks, hereticalWholeTracks, isWayward = true)
            evaluateLadderHours(earned, LaurelCatalog.penitentListenerHours, penitentListeningMs, isWayward = true)
            evaluateLadderCount(earned, LaurelCatalog.penitentListenerTracks, penitentWholeTracks, isWayward = true)
            evaluateLadderHours(earned, LaurelCatalog.penitentStrictHours, penitentStrictMs, isWayward = true)
            evaluateLadderHours(earned, LaurelCatalog.penitentProstrateHours, penitentDeniedMs, isWayward = true)

            // H-S1..H-S6: Heretical one-shots.
            // P-S1..P-S12: Penitent one-shots.
            // Note: hereticalWholeTracks is already fetched above (reused as hCompletionCount).
            val hFirstSessionTs = sanctumEventDao.firstHereticalSessionStartTs()
            val hFirstCompletionTs = sanctumEventDao.firstHereticalCompletionTs()
            val pFirstSessionTs = sanctumEventDao.firstPenitentSessionStartTs()
            val pFirstGrantTs = sanctumEventDao.firstPenitentGrantTs()
            val pFirstStrictTs = sanctumEventDao.firstPenitentStrictTs()
            val pFirstDeniedTs = sanctumEventDao.firstPenitentDeniedTs()
            val pFirstRepackTs = sanctumEventDao.firstPenitentRepackTs()
            val pDistinctRoutes = sanctumEventDao.countDistinctPenitentDeviceKeys()
            val pDistinctStates = sanctumEventDao.distinctPenitentGrantStates().toSet()
            val pShiftExists = sanctumEventDao.existsPenitentShiftDeviceKey()
            val pDeniedWholeTracks = sanctumEventDao.countPenitentWholeTracksByValue("denied")
            // H-S3: sanctumUnlocked && xxviiRead — same predicate as shipped heretika gates.
            val sanctumUnlocked = snapshot.oneShotTenTapsAtTs != null
            val xxviiRead = sanctumEventDao.existsForAxisValue("one_shot", "codex_xxvii_read")

            fun addWaywardOneShot(oneShot: com.voxmachinaaudio.player.data.sanctum.OneShot) {
                earned += EarnedLaurel(
                    rankPath = oneShot.rankPath,
                    statLine = "",
                    citation = oneShot.citation,
                    color = oneShot.color,
                    classSortKey = 0,
                    axisSortKey = oneShot.axisId,
                    isWayward = true,
                )
            }

            if (hFirstSessionTs != null) addWaywardOneShot(LaurelCatalog.hS1FirstStep)
            if (hFirstCompletionTs != null) addWaywardOneShot(LaurelCatalog.hS2FirstWhole)
            if (sanctumUnlocked && xxviiRead) {
                // H-S3 — gate on the xxvii-read sentinel. Timestamp: earliest heretical start.
                if (hFirstSessionTs != null) addWaywardOneShot(LaurelCatalog.hS3EdgeOfTheEye)
            }
            // H-S4/S5/S6 gate on hereticalWholeTracks (already fetched as `hereticalWholeTracks`).
            if (hereticalWholeTracks >= 25L) addWaywardOneShot(LaurelCatalog.hS4EdgeCrossed)
            if (hereticalWholeTracks >= 200L) addWaywardOneShot(LaurelCatalog.hS5DepthsWitnessed)
            if (hereticalWholeTracks >= 800L) addWaywardOneShot(LaurelCatalog.hS6SealedHeresy)
            // Penitent one-shots
            if (pFirstSessionTs != null) addWaywardOneShot(LaurelCatalog.pS1FirstPetition)
            if (pFirstGrantTs != null) addWaywardOneShot(LaurelCatalog.pS2AnswerReceived)
            if (pFirstStrictTs != null) addWaywardOneShot(LaurelCatalog.pS3BitsUnbent)
            if (pFirstDeniedTs != null) addWaywardOneShot(LaurelCatalog.pS4GraceInRefusal)
            if (pDistinctStates.containsAll(setOf("strict", "repack", "resample", "dsp", "denied", "native"))) {
                addWaywardOneShot(LaurelCatalog.pS5WholeConfession)
            }
            if (pDistinctRoutes >= 5L) addWaywardOneShot(LaurelCatalog.pS6SteadfastSupplicant)
            if (pShiftExists) addWaywardOneShot(LaurelCatalog.pS7WitnessedShift)
            if (pDeniedWholeTracks >= com.voxmachinaaudio.player.data.sanctum.SanctumThresholds.PENITENT_DENIED_WHOLE_TRACKS_THRESHOLD) {
                addWaywardOneShot(LaurelCatalog.pS8UnbrokenPetition)
            }
            if (pFirstGrantTs != null) addWaywardOneShot(LaurelCatalog.pS9FirstAnswered)
            if (pFirstRepackTs != null) addWaywardOneShot(LaurelCatalog.pS10MeasuredRepack)
            if (pFirstStrictTs != null && pFirstDeniedTs != null) {
                addWaywardOneShot(LaurelCatalog.pS12FullReckoning)
            }

            //
            // SECOND-PASS re-evaluation against the same snapshot values. The
            // helper-call sequence above is FLAT (not a loop), so no `axis`
            // local is in scope at construction time; we mirror the call
            // sequence here, preserving the SAME conditional guards
            // (bpRatioOk, computeDisciplinedHandRatio?.let,
            // computeUnhastenedRatio?.let). Cost ≤ 27 cheap O(12) comparisons
            // per tick — at the noise floor vs the 16 DAO SUM queries above.
            //
            // **SYNC DEPENDENCY (load-bearing).** Adding a new axis to
            // [LaurelCatalog] requires entries in BOTH the helper-call
            // sequence (lines ~565-604) AND this keyset table. Drift will
            // silently fail to stamp the missing axis. Treat as a single
            // contract surface.
            val currentlyEarnedKeys: MutableSet<String> = mutableSetOf()
            fun addLadderIfEarned(axis: com.voxmachinaaudio.player.data.sanctum.LadderAxis, value: Long) {
                axis.evaluate(value)?.let { rank ->
                    currentlyEarnedKeys += "${axis.axisId}/${rank.rankLabel}"
                }
            }
            if (bpRatioOk) addLadderIfEarned(LaurelCatalog.bitPerfectPath, snapshot.bpAudibleMs)
            addLadderIfEarned(LaurelCatalog.temperedHand, temperedMs)
            addLadderIfEarned(LaurelCatalog.nativeWire, nativeWireMs)
            addLadderIfEarned(LaurelCatalog.pulseDensity, pulseDensityMs)
            addLadderIfEarned(LaurelCatalog.modulatedWire, modulatedWireMs)
            addLadderIfEarned(LaurelCatalog.theTail, snapshot.wholeTrackCount)
            addLadderIfEarned(LaurelCatalog.longVigil, longestVigilMs)
            addLadderIfEarned(LaurelCatalog.coldStart, coldStartDays)
            addLadderIfEarned(LaurelCatalog.theDawn, dawnMs)
            addLadderIfEarned(LaurelCatalog.witchingHour, witchingMs)
            addLadderIfEarned(LaurelCatalog.theVessels, dacCount)
            addLadderIfEarned(LaurelCatalog.highResTruth, hiResMs)
            addLadderIfEarned(LaurelCatalog.verifiableChain, integrityOpens)
            addLadderIfEarned(LaurelCatalog.codexMachina, codexViews)
            addLadderIfEarned(LaurelCatalog.theTailored, tailoredMs)
            addLadderIfEarned(LaurelCatalog.convolversTail, convolverTailCount)
            addLadderIfEarned(LaurelCatalog.theStorm, faultCount)
            addLadderIfEarned(LaurelCatalog.theCatalog, snapshot.lifetimeMaxLibrarySize)
            addLadderIfEarned(LaurelCatalog.twilightWatch, snapshot.twilightAudibleMs)
            computeDisciplinedHandRatio(snapshot.bpAudibleMs, snapshot.totalAudibleMs)?.let { bp ->
                addLadderIfEarned(LaurelCatalog.disciplinedHand, bp.toLong())
            }
            computeUnhastenedRatio(snapshot.wholeTrackCount, snapshot.sessionStartCount)?.let { bp ->
                addLadderIfEarned(LaurelCatalog.unhastened, bp.toLong())
            }
            addLadderIfEarned(LaurelCatalog.fullCycle, snapshot.peakDayAudibleMs)
            addLadderIfEarned(LaurelCatalog.cantorsAnchor, snapshot.peakSingleSongPlays)
            // ── Wayward ladder keys (SYNC DEPENDENCY — mirrors evaluation block above) ──
            addLadderIfEarned(LaurelCatalog.hereticalListenerHours, hereticalListeningMs)
            addLadderIfEarned(LaurelCatalog.hereticalListenerTracks, hereticalWholeTracks)
            addLadderIfEarned(LaurelCatalog.penitentListenerHours, penitentListeningMs)
            addLadderIfEarned(LaurelCatalog.penitentListenerTracks, penitentWholeTracks)
            addLadderIfEarned(LaurelCatalog.penitentStrictHours, penitentStrictMs)
            addLadderIfEarned(LaurelCatalog.penitentProstrateHours, penitentDeniedMs)
            // ── Wayward one-shot keys (axisId/oneshot — mirrors addWaywardOneShot block above) ──
            if (hFirstSessionTs != null) currentlyEarnedKeys += "${LaurelCatalog.hS1FirstStep.axisId}/oneshot"
            if (hFirstCompletionTs != null) currentlyEarnedKeys += "${LaurelCatalog.hS2FirstWhole.axisId}/oneshot"
            if (sanctumUnlocked && xxviiRead && hFirstSessionTs != null) currentlyEarnedKeys += "${LaurelCatalog.hS3EdgeOfTheEye.axisId}/oneshot"
            if (hereticalWholeTracks >= 25L) currentlyEarnedKeys += "${LaurelCatalog.hS4EdgeCrossed.axisId}/oneshot"
            if (hereticalWholeTracks >= 200L) currentlyEarnedKeys += "${LaurelCatalog.hS5DepthsWitnessed.axisId}/oneshot"
            if (hereticalWholeTracks >= 800L) currentlyEarnedKeys += "${LaurelCatalog.hS6SealedHeresy.axisId}/oneshot"
            if (pFirstSessionTs != null) currentlyEarnedKeys += "${LaurelCatalog.pS1FirstPetition.axisId}/oneshot"
            if (pFirstGrantTs != null) currentlyEarnedKeys += "${LaurelCatalog.pS2AnswerReceived.axisId}/oneshot"
            if (pFirstStrictTs != null) currentlyEarnedKeys += "${LaurelCatalog.pS3BitsUnbent.axisId}/oneshot"
            if (pFirstDeniedTs != null) currentlyEarnedKeys += "${LaurelCatalog.pS4GraceInRefusal.axisId}/oneshot"
            if (pDistinctStates.containsAll(setOf("strict", "repack", "resample", "dsp", "denied", "native"))) currentlyEarnedKeys += "${LaurelCatalog.pS5WholeConfession.axisId}/oneshot"
            if (pDistinctRoutes >= 5L) currentlyEarnedKeys += "${LaurelCatalog.pS6SteadfastSupplicant.axisId}/oneshot"
            if (pShiftExists) currentlyEarnedKeys += "${LaurelCatalog.pS7WitnessedShift.axisId}/oneshot"
            if (pDeniedWholeTracks >= com.voxmachinaaudio.player.data.sanctum.SanctumThresholds.PENITENT_DENIED_WHOLE_TRACKS_THRESHOLD) currentlyEarnedKeys += "${LaurelCatalog.pS8UnbrokenPetition.axisId}/oneshot"
            if (pFirstGrantTs != null) currentlyEarnedKeys += "${LaurelCatalog.pS9FirstAnswered.axisId}/oneshot"
            if (pFirstRepackTs != null) currentlyEarnedKeys += "${LaurelCatalog.pS10MeasuredRepack.axisId}/oneshot"
            if (pFirstStrictTs != null && pFirstDeniedTs != null) currentlyEarnedKeys += "${LaurelCatalog.pS12FullReckoning.axisId}/oneshot"

            // OneShots — mirror SanctumLaurelReducers.evaluateLineageOneShots
            // conditions. Key suffix is the literal "oneshot" (no rank label).
            if (snapshot.oneShotTenTapsAtTs != null) {
                currentlyEarnedKeys += "${LaurelCatalog.tenTaps.axisId}/oneshot"
            }
            if (snapshot.oneShotFirstWatchAtTs != null) {
                currentlyEarnedKeys += "${LaurelCatalog.firstWatch.axisId}/oneshot"
            }
            val losslessBp = snapshot.latestLosslessRatioX10000
            if (losslessBp >= com.voxmachinaaudio.player.data.sanctum.SanctumThresholds.LOSSLESS_CATALOG_RATIO_THRESHOLD &&
                snapshot.lifetimeMaxLibrarySize >= com.voxmachinaaudio.player.data.sanctum.SanctumThresholds.LOSSLESS_CATALOG_SIZE_FLOOR
            ) {
                currentlyEarnedKeys += "${LaurelCatalog.losslessCatalog.axisId}/oneshot"
            }
            val dsdBp = snapshot.latestDsdRatioX10000
            val approxDsdCount = (snapshot.lifetimeMaxLibrarySize * dsdBp) / 10_000L
            if (dsdBp >= com.voxmachinaaudio.player.data.sanctum.SanctumThresholds.DSD_RICH_CATALOG_RATIO_THRESHOLD &&
                approxDsdCount >= com.voxmachinaaudio.player.data.sanctum.SanctumThresholds.DSD_RICH_CATALOG_SONG_FLOOR
            ) {
                currentlyEarnedKeys += "${LaurelCatalog.dsdRichCatalog.axisId}/oneshot"
            }
            if (losslessBp <= com.voxmachinaaudio.player.data.sanctum.SanctumThresholds.STEWARD_LOSSLESS_CEILING_BP &&
                snapshot.lifetimeMaxLibrarySize >= com.voxmachinaaudio.player.data.sanctum.SanctumThresholds.STEWARD_CATALOG_SIZE_FLOOR
            ) {
                currentlyEarnedKeys += "${LaurelCatalog.stewardOfTheFadedScrolls.axisId}/oneshot"
            }

            val enriched = stampAndEnrichListenerLaurels(earned, currentlyEarnedKeys.toSet())
            enriched.sortWith(compareBy({ it.classSortKey }, { it.axisSortKey }))
            ListenerLaurelsState.Ready(laurels = enriched)
        }

    /**
     * Stamp the newly-earned listener-laurel keys to `sanctum_events`, read back
     * the authoritative DB stamps, seed `now` for any keys not yet persisted
     * (pop-in mitigation), and enrich every entry in
     * [earned] with its `conferredAt` + cross-class prior-rank cascade.
     *
     * Called from BOTH branches of [computeListenerLaurelsState] — above-floor
     * (ladders + one-shots) and below-floor (one-shots only).
     *
     * The function is suspend because it both dispatches via [sanctumWriter]
     * (fire-and-forget; non-blocking) and reads via [sanctumEventDao]
     * (blocking on IO).
     */
    @androidx.annotation.VisibleForTesting
    internal suspend fun stampAndEnrichListenerLaurels(
        earned: MutableList<EarnedLaurel>,
        currentlyEarnedKeys: Set<String>,
    ): MutableList<EarnedLaurel> {
        // Listener conferrals split across three axes so wayward
        // telemetry never contaminates the covenant `laurel_conferred` analytics axis.
        // Partition by key prefix: wayward keys carry a `heretical_`/`penitent_` axisId
        // prefix (ladder keys "{axisId}/{rankLabel}"; one-shot keys "{axisId}/oneshot",
        // where wayward one-shot axisIds are themselves "{family}_laurel_conferred/{id}").
        // Covenant axisIds (bp_path, the_tail, …) carry neither prefix.
        //
        // (axis → keys) pairs are the SINGLE SOURCE OF TRUTH for the listener conferral
        // axes: the stamp dispatch and the readback both iterate this list, so the
        // stamp-axis and fetch-axis can never diverge (a misspelled axis would land
        // and resolve under the same wrong string, or not at all — never half-wired).
        val listenerConferrals: List<Pair<String, Set<String>>> = listOf(
            "laurel_conferred" to currentlyEarnedKeys.filterTo(mutableSetOf()) {
                !it.startsWith("heretical_") && !it.startsWith("penitent_")
            },
            "heretical_laurel_conferred" to currentlyEarnedKeys.filterTo(mutableSetOf()) { it.startsWith("heretical_") },
            "penitent_laurel_conferred" to currentlyEarnedKeys.filterTo(mutableSetOf()) { it.startsWith("penitent_") },
        )
        // Dispatch the stampers (fire-and-forget — writer scope is process-lifetime
        // under SupervisorJob; failures are logged, not propagated).
        listenerConferrals.forEach { (axis, keys) -> sanctumWriter.stampNewLaurelConferrals(axis, keys) }

        // Fetch persisted stamps for the date-enrichment pass — union of all three
        // listener conferral axes (covenant + both wayward families). The `value`
        // column is unique per (axis, key); unioning into one map is safe because
        // wayward keys carry family-prefixed axisIds that never collide with covenant.
        val allStamps: MutableMap<String, Long> = mutableMapOf()
        listenerConferrals.forEach { (axis, _) ->
            sanctumEventDao.selectAllConferralsForAxis(axis).forEach { allStamps[it.value] = it.startTs }
        }

        // Seed local map with `now` for keys NOT yet
        // stamped so the first reducer pass that detects a crossing already
        // shows today's date. The writer's INSERT is purely persistence; the
        // next reducer tick reads the authoritative row.
        val now = System.currentTimeMillis()
        currentlyEarnedKeys.forEach { key ->
            if (key !in allStamps) allStamps[key] = now
        }

        // Enrich each earned laurel with conferral date + prior-rank cascade.
        return earned.map { laurel ->
            enrichLaurelWithStamps(laurel, allStamps)
        }.toMutableList()
    }

    private suspend fun buildLaurelInputSnapshot(): LaurelInputSnapshot {
        val maxLibrary = sanctumEventDao.maxLibraryScanTotal() ?: 0L
        val losslessRatio = (
            sanctumEventDao.latestLibraryScanIntValueForAxis("library_scan_lossless_ratio") ?: 0L
            ).toInt()
        val dsdRatio = (
            sanctumEventDao.latestLibraryScanIntValueForAxis("library_scan_dsd_ratio") ?: 0L
            ).toInt()
        val tenTapsTs = sanctumEventDao.firstTenTapsTs()
        val firstWatchTs = readFirstInstallTime()
        // Union covenant + heretical listening for
        // total audible, twilight, fullCycle, and cantorsAnchor. bp_path and bp-ratio
        // remain fidelity-only (heretical rendering is not bit-perfect by definition).
        val totalAudibleMs = sanctumEventDao.sumAllAudibleDurationMsUnion()
        // Single-fetch for the six snapshot fields.
        // bpAudibleMs + wholeTrackCount + lifetimeMaxLibrarySize are consumed from
        // this snapshot in the evaluator block; no second DAO read is performed there.
        val twilight = sanctumEventDao.sumDurationTwilightHoursUnion()
        val bpMs = sanctumEventDao.sumDurationWhereFidelityEq("BIT_PERFECT")
        val wholeTracks = sanctumEventDao.countWholeTrackSessions()
        // countSessionStarts() returns Int; cast to Long for snapshot field type.
        val sessionStarts = sanctumEventDao.countSessionStarts().toLong()
        val peakDay = sanctumEventDao.peakSingleDayAudibleMsUnion()
        val peakSong = sanctumEventDao.peakSingleSongPlaysUnion()
        return LaurelInputSnapshot(
            lifetimeMaxLibrarySize = maxLibrary,
            latestLosslessRatioX10000 = losslessRatio,
            latestDsdRatioX10000 = dsdRatio,
            oneShotTenTapsAtTs = tenTapsTs,
            oneShotFirstWatchAtTs = firstWatchTs,
            totalAudibleMs = totalAudibleMs,
            twilightAudibleMs = twilight,
            bpAudibleMs = bpMs,
            wholeTrackCount = wholeTracks,
            sessionStartCount = sessionStarts,
            peakDayAudibleMs = peakDay,
            peakSingleSongPlays = peakSong,
        )
    }

    /**
     * Reads `PackageInfo.firstInstallTime` for own-package. Null on
     * [PackageManager.NameNotFoundException] (vanishingly rare for own
     * package); the laurel evaluates as undetermined under null — silent
     * grant-to-all is the wrong fallback.
     */
    private fun readFirstInstallTime(): Long? = try {
        // firstInstallTime deprecated at API 35 (VANILLA_ICE_CREAM); swap to
        // packageManager.getPackageInfo(pkg, PackageInfoFlags.of(0L)) when targetSdk advances.
        @Suppress("DEPRECATION")
        packageManager.getPackageInfo(ownPackageName, 0).firstInstallTime
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    /**
     * Share-snapshot collector.
     *
     * Awaits the next non-Loading emission from each chapter StateFlow, then
     * freezes the projected values into an immutable [SanctumShareSnapshot].
     *
     * @param topN Cap applied to hardware (DACs), refrain axes (top albums /
     *   artists / tracks), and witnessed-audible histograms (format /
     *   fidelity). **NOT applied to listener-tier laurels** (default uncapped — full litany). See the KDoc above
     *   the `projectLaurelsForSnapshot` call site. The listener-laurel asymmetry is the load-bearing
     *   exception; do NOT extend `topN` to that axis.
     */
    suspend fun buildShareSnapshot(
        name: String,
        issuedEpochSec: Long,
        topN: Int = SANCTUM_SHARE_TOP_N,
    ): SanctumShareSnapshot {
        val reads = withTimeout(SHARE_SNAPSHOT_TIMEOUT_MS) {
            coroutineScope {
                val longVigilAsync = async {
                    // Cold-Sanctum: Empty coerces to all-zero Ready for share-card
                    // counts (a cold listener still gets a card; counts read as 0).
                    when (val s = longVigilState.first { it !is LongVigilState.Loading }) {
                        is LongVigilState.Ready -> s
                        is LongVigilState.Empty -> LongVigilState.Ready(
                            daysKindled = 0L,
                            audibleHours = 0.0,
                            tracksHeardWhole = 0L,
                            tracksStarted = 0L,
                            waywardWholeTracks = 0L,
                            calendarStreakCurrent = 0L,
                            calendarStreakBest = 0L,
                            longestSessionMs = 0L,
                            bpCompletions = 0L,
                            bpStreakCurrent = 0L,
                            bpStreakBest = 0L,
                        )
                        LongVigilState.Loading -> error("filtered above")
                    }
                }
                val witnessedAsync = async {
                    witnessedAudibleState.first { it !is WitnessedAudibleState.Loading }
                }
                val hardwareAsync = async {
                    hardwareAnnalState.first { it !is HardwareAnnalState.Loading }
                }
                val refrainAsync = async {
                    refrainState.first { it !is RefrainState.Loading }
                }
                val laurelsAsync = async {
                    listenerLaurelsState.first { it !is ListenerLaurelsState.Loading }
                }
                ShareSnapshotReads(
                    longVigil = longVigilAsync.await(),
                    witnessed = witnessedAsync.await(),
                    hardware = hardwareAsync.await(),
                    refrain = refrainAsync.await(),
                    laurels = laurelsAsync.await(),
                )
            }
        }
        return projectShareSnapshot(reads, name, issuedEpochSec, topN)
    }


    /**
     * Derives [MemoriaeSacraeState] from the spine on every change-ticker tick.
     *
     * Returns [MemoriaeSacraeState.Empty] when the event log has no rows at all.
     * Returns [MemoriaeSacraeState.Ready] with every optional field set from available
     * spine data; null fields are left null (not manufactured).
     *
     * **Null-title cornerstone:** if `firstWholeTrackRow()` returns a row but
     * `songDao.findSongById(songId)` returns null (song row pruned from library),
     * the cornerstone is set to null and suppressed from the surface entirely.
     * A code comment marks the open question.
     */
    private suspend fun computeMemoriaeSacraeState(): MemoriaeSacraeState =
        withContext(Dispatchers.IO) {
            // Empty-gate: if no events exist at all, nothing to witness.
            val originTs = sanctumEventDao.earliestEventTs()
                ?: return@withContext MemoriaeSacraeState.Empty

            val originDate = formatLongDate(originTs)

            // Cornerstone: the listener's TRUE first whole-track (earliest sanctum_events
            // row). All three facets resolve from EXISTING infrastructure — no bespoke
            // durable columns:
            //   - date  → the event row's startTs (the true crossing).
            //   - name  → live library first (resolves while the song exists); else the
            //             durable song-witness store (survives deletion — the writer
            //             reconciler backfills the true-first's name there), recovered by
            //             its lastWitnessedSongId.
            //   - art   → the relic BLOB, but ONLY when the relic is the SAME song as the
            //             true first (coherence guard). The relic infrastructure post-dates
            //             the event log, so a not-yet-reconciled relic can hold a LATER
            //             song; lending its art to the true first's date/name would be a lie.
            val cornerstone = run {
                val row = sanctumEventDao.firstWholeTrackRow()
                if (row == null || row.songId == null) {
                    null
                } else {
                    val trueFirstSongId = row.songId
                    val relic = relicArtDao.getByRelicKey("first_song_whole")
                    val relicIsTrueFirst = relic?.songId == trueFirstSongId
                    // Live first; the witness ONLY when live is gone — title and artist
                    // then come from a single consistent source (no split-read seam).
                    val liveSong = songDao.findSongById(trueFirstSongId)
                    val witness = if (liveSong == null) {
                        songWitnessDao.getByLastWitnessedSongId(trueFirstSongId)
                    } else null
                    val title = (liveSong?.title ?: witness?.title)?.takeIf { it.isNotBlank() }
                    if (title == null) {
                        // No truthful name from the live library OR the durable witness
                        // (song pruned and never witnessed / pre-witness era). Suppress
                        // entirely — a blank '' inscription would be a lie.
                        null
                    } else {
                        val artist = (liveSong?.artist ?: witness?.artist)?.takeIf { it.isNotBlank() }
                        val art = if (relicIsTrueFirst) {
                            relic?.thumbnailBlob?.let { blob ->
                                BitmapFactory.decodeByteArray(blob, 0, blob.size)?.asImageBitmap()
                            }
                        } else null
                        com.voxmachinaaudio.player.ui.viewmodel.CornerstoneRelic(
                            title = title,
                            artist = artist,
                            crossedDate = formatLongDate(row.startTs),
                            art = art,
                        )
                    }
                }
            }

            // First bit-perfect whole track. Name resolves like the cornerstone — live
            // library first, then the durable witness on deletion (for a BP first that
            // was naturally witnessed) — for a uniform chamber. The BP row is not a
            // relic, so there is no art and no reconcile backfill; artist is optional.
            val firstBitPerfect = run {
                val row = sanctumEventDao.firstBitPerfectWholeTrackRow()
                if (row == null || row.songId == null) {
                    null
                } else {
                    val liveSong = songDao.findSongById(row.songId)
                    val witness = if (liveSong == null) {
                        songWitnessDao.getByLastWitnessedSongId(row.songId)
                    } else null
                    val title = (liveSong?.title ?: witness?.title)?.takeIf { it.isNotBlank() }
                    if (title == null) null
                    else com.voxmachinaaudio.player.ui.viewmodel.FirstBitPerfect(
                        title = title,
                        artist = (liveSong?.artist ?: witness?.artist)?.takeIf { it.isNotBlank() },
                        date = formatLongDate(row.startTs),
                    )
                }
            }

            // Codec lineages: map known tokens, drop unknown, sort by firstTs asc.
            data class CodecEntry(val displayName: String, val date: String, val firstTs: Long)
            val codecLineages: List<Pair<String, String>> =
                sanctumEventDao.firstCrossingPerCodec()
                    .mapNotNull { row ->
                        val displayName = memoriaeCodecDisplayName(row.codec) ?: return@mapNotNull null
                        CodecEntry(displayName, formatLongDate(row.firstTs), row.firstTs)
                    }
                    .sortedBy { it.firstTs }
                    .map { it.displayName to it.date }

            // First device: first-ever-bound DAC key + first observed ts + most-recent name.
            val firstDeviceKey = sanctumEventDao.firstEverBoundDeviceKey()
            val (firstDeviceDate, firstDeviceName) = if (firstDeviceKey != null) {
                val ts = sanctumEventDao.firstObservedTsForDeviceKey(firstDeviceKey)
                val name = sanctumEventDao.mostRecentDeviceNameFor(firstDeviceKey)
                if (ts != null && name != null) {
                    formatLongDate(ts) to name
                } else {
                    null to null
                }
            } else {
                null to null
            }

            // First DSD route.
            val firstDsdDate = sanctumEventDao.firstDsdRouteTs()?.let { formatLongDate(it) }

            // First Sanctum opening.
            val firstSanctumOpeningDate =
                sanctumEventDao.firstSanctumOpeningTs()?.let { formatLongDate(it) }

            // First catalog scan. Both date and count are emitted together or not at
            // all (MemoriaeSacraeState contract): a library_scan_total row with a NULL
            // intValue (schema-legal) must NOT yield a date-without-count — that would
            // be a half-witness. Guard on intValue alongside the row.
            val catalogRow = sanctumEventDao.firstCatalogScanRow()
            val (firstCatalogDate, firstCatalogCount) =
                if (catalogRow != null && catalogRow.intValue != null) {
                    formatLongDate(catalogRow.startTs) to catalogRow.intValue
                } else {
                    null to null
                }

            // First Augury row: OMITTED — do NOT add it here.

            MemoriaeSacraeState.Ready(
                originDate = originDate,
                cornerstone = cornerstone,
                firstBitPerfect = firstBitPerfect,
                codecLineages = codecLineages,
                firstDeviceDate = firstDeviceDate,
                firstDeviceName = firstDeviceName,
                firstDsdDate = firstDsdDate,
                firstSanctumOpeningDate = firstSanctumOpeningDate,
                firstCatalogDate = firstCatalogDate,
                firstCatalogCount = firstCatalogCount,
            )
        }

    //
    // Plain-bytes API; SAF URI ↔ stream translation lives at the screen layer.
    // Restore is atomic over the four Sanctum-surface tables: sanctum_events,
    // sanctum_relic_art, sanctum_song_witness are wholesale-replaced; sanctum_loss_ledger
    // is UNION-MERGED, never replaced (append-only); library cache untouched.

    /** Collect the Sanctum event-log spine into a sealed `.vox-annal` byte array. */
    suspend fun exportArchive(listenerName: String): ByteArray =
        withContext(Dispatchers.IO) {
            SanctumArchiveIo.collectAndSeal(
                db = db,
                listenerName = listenerName,
                issuedSec = System.currentTimeMillis() / 1000L,
            )
        }

    /** Decode + verify [sealedBytes] WITHOUT mutating the Sanctum. */
    suspend fun previewArchive(sealedBytes: ByteArray): SanctumArchiveIo.ImportPreview =
        withContext(Dispatchers.IO) { SanctumArchiveIo.preview(sealedBytes) }

    /**
     * Atomically restore the Sanctum from [archive]: wholesale-overwrite sanctum_events /
     * sanctum_relic_art / sanctum_song_witness, and UNION-MERGE the append-only
     * sanctum_loss_ledger (archived losses added, on-device losses never erased).
     */
    suspend fun commitArchiveRestore(archive: SanctumArchive) {
        withContext(Dispatchers.IO) { SanctumArchiveIo.commitRestore(db, archive) }
    }

}


private const val STATEFLOW_SUBSCRIPTION_TIMEOUT_MS = 5_000L
private const val HARDWARE_TOP_N = 10
private val DISPLAY_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

private fun formatDate(epochMs: Long): String {
    if (epochMs <= 0L) return "—"
    return Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())
        .toLocalDate().format(DISPLAY_DATE_FORMAT)
}

/**
 * Long-form date formatter for the Memoriae Sacrae chamber.
 *
 * Produces a locale-sensitive long date (e.g. "March 14, 2025" in en-US) via
 * [FormatStyle.LONG] in the device's default time zone. Chosen over [DISPLAY_DATE_FORMAT]
 * so the prose witness sentences read as natural language, not ISO stamps.
 *
 * Guard: [epochMs] <= 0 returns "—" (matches the [formatDate] defensive posture).
 */
private val LONG_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)

private fun formatLongDate(epochMs: Long): String {
    if (epochMs <= 0L) return "—"
    return Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())
        .toLocalDate().format(LONG_DATE_FORMATTER)
}

/**
 * Maps a raw Fidelity or wayward-road axis bucket key to a humanised display label.
 *
 * Covenant fidelity keys are the verbatim enum names from `axis='fidelity'` rows
 * ([SanctumEventDao.durationHistogramByAxis]). Wayward keys are the axis names used
 * directly by the set-apart rows:
 * `"heretical_listening"` → `"Heretical"` and `"penitent_listening"` → `"Penitent"`.
 *
 * All callers of this function (covenant histogram reduce + set-apart row append) use
 * this single site, so any future register revision is a one-site fix.
 *
 * §VI register fence: the two wayward labels are **road names only** —
 * no penitential vocabulary, no nudge toward the sacred tier.
 *
 * `internal` (not `private`) so [SanctumFidelityLabelTest] can assert the production
 * mapping directly. A rename of any wayward key in this `when` must fail the label guard
 * test.
 */
internal fun fidelityDisplayLabel(rawBucket: String): String = when (rawBucket) {
    "BIT_PERFECT" -> "Bit Perfect"
    "DIGITALLY_ATTENUATED" -> "Digitally Attenuated"
    "LOSSLESS_PROCESSING" -> "Lossless Processing"
    "LOSSLESS_PROCESSING_ATT" -> "Lossless Processing (Attenuated)"
    "DSP_ACTIVE" -> "DSP Active"
    "DSP_ACTIVE_ATT" -> "DSP Active (Attenuated)"
    "DSD_MODULATED" -> MODULATED_DSD_DISPLAY_NAME
    "heretical_listening" -> "Heretical"
    "penitent_listening" -> "Penitent"
    else -> rawBucket
}


private val LAURELS_MS_PER_HOUR = SanctumTime.MS_PER_HOUR_LONG

/**
 * Evaluates a time-denominated ladder axis against [rawMs] and appends the earned
 * [EarnedLaurel] to [earned] if the threshold is met.
 *
 * **Visibility — `internal`** (sibling [evaluateLadderPercent] precedent):
 * the [WaywardLaurelsIsWaywardTaggingTest] requires same-module access to exercise
 * the [EarnedLaurel.isWayward] tagging contract directly.
 */
internal fun evaluateLadderHours(
    earned: MutableList<EarnedLaurel>,
    axis: com.voxmachinaaudio.player.data.sanctum.LadderAxis,
    rawMs: Long,
    isWayward: Boolean = false,
) {
    val rank = axis.evaluate(rawMs) ?: return
    val statLine = axis.statLineTemplate.format(rawMs / LAURELS_MS_PER_HOUR.toDouble())
    earned += EarnedLaurel(
        rankPath = "${rank.rankLabel} of ${axis.axisName}",
        statLine = statLine,
        citation = rank.citation,
        color = rank.classSortKey.toLaurelColor(),
        classSortKey = rank.classSortKey,
        axisSortKey = axis.axisName,
        isWayward = isWayward,
    )
}

private fun evaluateLadderCount(
    earned: MutableList<EarnedLaurel>,
    axis: com.voxmachinaaudio.player.data.sanctum.LadderAxis,
    count: Long,
    isWayward: Boolean = false,
) {
    val rank = axis.evaluate(count) ?: return
    val statLine = axis.statLineTemplate.format(count)
    earned += EarnedLaurel(
        rankPath = "${rank.rankLabel} of ${axis.axisName}",
        statLine = statLine,
        citation = rank.citation,
        color = rank.classSortKey.toLaurelColor(),
        classSortKey = rank.classSortKey,
        axisSortKey = axis.axisName,
        isWayward = isWayward,
    )
}

private fun evaluateLadderVigil(
    earned: MutableList<EarnedLaurel>,
    axis: com.voxmachinaaudio.player.data.sanctum.LadderAxis,
    longestSessionMs: Long,
) {
    val rank = axis.evaluate(longestSessionMs) ?: return
    val formatted = formatLongVigilDuration(longestSessionMs)
    val statLine = axis.statLineTemplate.format(formatted)
    earned += EarnedLaurel(
        rankPath = "${rank.rankLabel} of ${axis.axisName}",
        statLine = statLine,
        citation = rank.citation,
        color = rank.classSortKey.toLaurelColor(),
        classSortKey = rank.classSortKey,
        axisSortKey = axis.axisName,
    )
}

/**
 * Append a ratio-tier ladder rank to [earned] if the ratio meets the first
 * threshold. Stat-line template is expected to use `%.1f%%` (single float
 * specifier; the literal "%%" renders as one "%"). The ratio is supplied
 * as basis points (0..10000) and divided by 100.0 before format substitution,
 * yielding e.g. 85.0 for "85.0%" rendered output.
 *
 * Threshold comparison itself operates on the raw basis-point value against
 * [com.voxmachinaaudio.player.data.sanctum.LadderRank.threshold] (also
 * in basis points). This keeps the catalog's declared thresholds and the
 * evaluator's comparison in the same unit.
 *
 * **Visibility — `internal`, not `private`**:
 * sibling helpers are `private` file-level functions, making them unreachable
 * from unit tests. The [EvaluateLadderPercentTest] requires direct access
 * to assert color-mapping and stat-line shape. Declared `internal` to preserve
 * encapsulation against external Gradle modules while admitting same-module
 * unit-test access. Siblings are NOT promoted — only this new helper needs
 * direct test coverage.
 */
internal fun evaluateLadderPercent(
    earned: MutableList<EarnedLaurel>,
    axis: com.voxmachinaaudio.player.data.sanctum.LadderAxis,
    ratioBp: Int,
) {
    val rank = axis.evaluate(ratioBp.toLong()) ?: return
    val percent = ratioBp / 100.0
    earned += EarnedLaurel(
        rankPath = "${rank.rankLabel} of ${axis.axisName}",
        statLine = axis.statLineTemplate.format(percent),
        citation = rank.citation,
        color = rank.classSortKey.toLaurelColor(),
        classSortKey = rank.classSortKey,
        axisSortKey = axis.axisName,
    )
}

/**
 * Project a [ListenerLaurelsState] into the listener-laurel rank-path list
 * to be carried into the share snapshot. Listener-tier laurels are
 * INTENTIONALLY uncapped (full litany). See the KDoc comment
 * at the call site in [buildShareSnapshot].
 *
 * Pure function — no DAO reads, no StateFlow awaits. Testable directly
 * without a VM harness.
 *
 * Other axes (refrains, hardware, format histograms, fidelity histograms)
 * remain capped at topN. Only listener
 * laurels are uncapped here.
 *
 * Do NOT apply topN to this projection (a .take(topN) at the call site once
 * silently capped the listener laurels).
 */
internal fun projectLaurelsForSnapshot(state: ListenerLaurelsState): List<String> =
    (state as? ListenerLaurelsState.Ready)?.laurels?.map { it.rankPath } ?: emptyList()

/**
 * The pure projection of the Sanctum's chapter reads into
 * the share snapshot. [SanctumViewModel.buildShareSnapshot] keeps the reads and their
 * timeout and calls this; no DAO read, no StateFlow await, no VM harness needed to test it.
 *
 * Every per-laurel list (`laurels`, and the citations, colours, conferral
 * dates, wayward flags, stat lines and prior ranks) derives from the one `readyLaurels`
 * order, so they are index-aligned by construction.
 *
 * @param topN Cap on hardware, refrain axes and the witnessed-audible histograms; NOT
 *   applied to listener laurels (see the note at the call below).
 */
internal fun projectShareSnapshot(
    reads: ShareSnapshotReads,
    name: String,
    issued: Long,
    topN: Int,
): SanctumShareSnapshot {
    val longVigil = reads.longVigil
    val witnessed = reads.witnessed
    val hardware = reads.hardware
    val refrain = reads.refrain
    val laurels = reads.laurels

    // VOX_ANCHOR: share-card-top-n-cap
    // Stable grep anchor for the share-card top-N collector cap site.
    // Cap: top-5 per axis for hardware,
    // fidelity, format, refrain. Listener-tier laurels are exempt
    // (see the asymmetry comment at the projectLaurelsForSnapshot call below).
    // "Top N" means the N largest by hours, so the
    // rows are sorted descending by hours BEFORE the cap (the DAO query has no ORDER BY).
    val readyFormatRows = (witnessed as? WitnessedAudibleState.Ready)?.formatRows.orEmpty()
    val formatRows = readyFormatRows
        .sortedWith(compareByDescending<HistogramRow> { it.hours }.thenBy { it.label })
        .take(topN)
        .map { SanctumShareSnapshot.HistogramRow(it.label, it.hours, it.sharePercent) }
    // Partition fidelity rows
    // so set-apart wayward rows (Heretical / Penitent) always survive into the share
    // snapshot. Covenant rows are the top N by hours; wayward rows
    // (setApart==true, up to 2) are always appended unconditionally after the cap.
    // Format rows carry no setApart flag — this partition is Fidelity-only.
    val readyFidelityRows = (witnessed as? WitnessedAudibleState.Ready)?.fidelityRows.orEmpty()
    val covenantFidelityShareRows = readyFidelityRows
        .filter { !it.setApart }
        .sortedWith(compareByDescending<HistogramRow> { it.hours }.thenBy { it.label })
        .take(topN)
    val waywardFidelityShareRows = readyFidelityRows.filter { it.setApart }
    val fidelityRows = (covenantFidelityShareRows + waywardFidelityShareRows)
        .map { SanctumShareSnapshot.HistogramRow(it.label, it.hours, it.sharePercent) }
    val dacEntries = (hardware as? HardwareAnnalState.Ready)?.featuredDacs
        ?.take(topN)
        ?.map { dac ->
            SanctumShareSnapshot.DacEntry(
                name = dac.friendlyName,
                hours = dac.audibleHours,
                laurels = dac.laurels.map { it.title },
                laurelCitations = dac.laurels.map { it.citation },
                laurelColors = dac.laurels.map { it.color.name },
                laurelConferredAt = dac.laurels.map { it.conferredAt },
                metaLine = dac.metaLine,
                statLines = listOfNotNull(dac.topFormatLine, dac.bpPercentLine, dac.faultsSurvivedLine),
                laurelPriorRanks = dac.laurels.map { it.priorRanks.toShareRanks() },
            )
        }
        ?: emptyList()
    val topAlbums = (refrain as? RefrainState.Ready)?.albumWorkNames?.take(topN) ?: emptyList()
    val topArtists = (refrain as? RefrainState.Ready)?.artistWorkNames?.take(topN) ?: emptyList()
    val topTracks = (refrain as? RefrainState.Ready)?.trackWorkNames?.take(topN) ?: emptyList()
    // NOTE — listener-tier laurels INTENTIONALLY ignore topN.
    // Rule:
    //   "all earned laurels (collector decides any cap; default uncapped).
    //    Listeners with one laurel get a one-line ACCOLADES section;
    //    high-rank listeners get the full litany."
    // Hardware, fidelity, format, and refrain axes all cap at topN
    // (Q3 doctrine: top-5 per axis). Listener laurels do NOT — the full
    // litany is the attestation.
    // DO NOT apply topN to this projection.
    val laurelStrings = projectLaurelsForSnapshot(laurels)
    val readyLaurels = (laurels as? ListenerLaurelsState.Ready)?.laurels
    val laurelCitationStrings = readyLaurels?.map { it.citation } ?: emptyList()
    val laurelColorStrings = readyLaurels?.map { it.color.name } ?: emptyList()
    // Parallel to the citations / colours, derived from
    // readyLaurels directly (index-aligned with laurels). Full litany, NOT topN.
    val laurelConferredAtLongs = readyLaurels?.map { it.conferredAt } ?: emptyList()
    // The per-laurel decoration lists, same readyLaurels order.
    val laurelIsWayward = readyLaurels?.map { it.isWayward } ?: emptyList()
    val laurelStatLines = readyLaurels?.map { it.statLine } ?: emptyList()
    val laurelPriorRanks = readyLaurels?.map { it.priorRanks.toShareRanks() } ?: emptyList()

    return SanctumShareSnapshot(
        name = name,
        issued = issued,
        stats = SanctumShareSnapshot.Stats(
            audibleHours = longVigil.audibleHours,
            daysKindled = longVigil.daysKindled.toInt().coerceAtLeast(0),
            tracksHeardWhole = longVigil.tracksHeardWhole.toInt().coerceAtLeast(0),
            calendarStreakBest = longVigil.calendarStreakBest.toInt().coerceAtLeast(0),
            bpStreakCurrent = longVigil.bpStreakCurrent.toInt().coerceAtLeast(0),
            bpStreakBest = longVigil.bpStreakBest.toInt().coerceAtLeast(0),
            formatRows = formatRows,
            fidelityRows = fidelityRows,
            hardware = dacEntries,
            topAlbums = topAlbums,
            topArtists = topArtists,
            topTracks = topTracks,
            laurels = laurelStrings,
            laurelCitations = laurelCitationStrings,
            laurelColors = laurelColorStrings,
            laurelConferredAt = laurelConferredAtLongs,
            tracksStarted = longVigil.tracksStarted.toInt().coerceAtLeast(0),
            calendarStreakCurrent = longVigil.calendarStreakCurrent.toInt().coerceAtLeast(0),
            longestSessionMs = longVigil.longestSessionMs.coerceAtLeast(0L),
            bpCompletions = longVigil.bpCompletions.toInt().coerceAtLeast(0),
            waywardWholeTracks = longVigil.waywardWholeTracks.toInt().coerceAtLeast(0),
            principalTitle = principalTitleOf(readyLaurels.orEmpty()),
            laurelIsWayward = laurelIsWayward,
            laurelStatLines = laurelStatLines,
            laurelPriorRanks = laurelPriorRanks,
        ),
    )
}

private fun List<PriorRank>.toShareRanks(): List<SanctumShareSnapshot.PriorRank> =
    map { SanctumShareSnapshot.PriorRank(label = it.rankLabel, conferredAt = it.conferredAt) }

/**
 * The ladder axis a listener laurel's `axisSortKey` names (axis name over [LaurelCatalog.allAxes]
 * or the wayward listener axes), or `null` for a one-off. The one ladder-rank test, shared by
 * [enrichLaurelWithStamps] and the principal title.
 */
internal fun ladderAxisFor(axisSortKey: String): LadderAxis? =
    LaurelCatalog.allAxes.firstOrNull { it.axisName == axisSortKey }
        ?: LaurelCatalog.allWaywardListenerAxes.firstOrNull { it.axisName == axisSortKey }

/**
 * The card's principal title ("Ladder ranks first").
 *
 * A laurel is a ladder rank when its `axisSortKey` names an axis of
 * [LaurelCatalog.allAxes] or the wayward listener axes (the match
 * [enrichLaurelWithStamps] makes) — never by `classSortKey`, which covenant one-offs share.
 * Preference over the Sanctum's own order (covenant laurels, then wayward): the covenant
 * ladder rank of lowest `classSortKey`; else the first wayward ladder rank; else the first
 * one-off; else "LISTENER".
 */
private fun principalTitleOf(laurels: List<EarnedLaurel>): String {
    val sanctumOrder = laurels.filterNot { it.isWayward } + laurels.filter { it.isWayward }
    val pick = sanctumOrder
        .filter { !it.isWayward && ladderAxisFor(it.axisSortKey) != null }
        .minByOrNull { it.classSortKey }
        ?: sanctumOrder.firstOrNull { it.isWayward && ladderAxisFor(it.axisSortKey) != null }
        ?: sanctumOrder.firstOrNull()
    return pick?.rankPath?.uppercase() ?: "LISTENER"
}

/**
 * Enrich a single [EarnedLaurel] with its
 * conferral date + cross-class prior-rank cascade by looking up
 * `{axisId}/{rankLabel}` keys in [allStamps].
 *
 * Pure function — no DAO reads, no class capture. Internally derives the
 * axisId by name-matching the laurel's `axisSortKey` against
 * [LaurelCatalog.allAxes] (axisSortKey == axisName for ladder laurels) and
 * the rank label by parsing `rankPath` ("RankLabel of axisName"). For
 * OneShot laurels the lookup misses (axisSortKey == axisId, not axisName),
 * the cascade is empty by construction (no priors), and the conferral
 * timestamp is read by the literal `{axisId}/oneshot` key.
 *
 * **Visibility — `internal`** (sibling [evaluateLadderPercent] precedent):
 * the [DatedLaurelReducerTest] requires same-module access to exercise this
 * pure function directly.
 */
internal fun enrichLaurelWithStamps(
    laurel: EarnedLaurel,
    allStamps: Map<String, Long>,
): EarnedLaurel {
    // Try to resolve as a ladder laurel first (axisSortKey == axisName).
    // Wayward listener ladders
    // resolve against the segregated wayward registry so Heretical/Penitent laurels
    // receive the same conferredAt + cross-class prior cascade as covenant ladders.
    // Route ladders never reach this function — they flow through enrichDacLaurelWithStamps.
    val ladderAxis = ladderAxisFor(laurel.axisSortKey)
    if (ladderAxis != null) {
        // Ladder laurel: parse rankLabel out of rankPath = "rankLabel of axisName".
        val rankLabel = laurel.rankPath.substringBefore(" of ")
        val currentRank = ladderAxis.ranks.firstOrNull { it.rankLabel == rankLabel }
        val conferredAt = allStamps["${ladderAxis.axisId}/$rankLabel"]
        val priors = if (currentRank == null) {
            emptyList()
        } else {
            ladderAxis.ranks
                .filter { it.threshold < currentRank.threshold }
                .map { rank ->
                    PriorRank(
                        rankLabel = rank.rankLabel,
                        conferredAt = allStamps["${ladderAxis.axisId}/${rank.rankLabel}"],
                    )
                }
        }
        return laurel.copy(conferredAt = conferredAt, priorRanks = priors)
    }

    // OneShot laurel: axisSortKey == axisId (per SanctumLaurelReducers.buildOneShot).
    // Wayward listener one-shots resolve against the segregated registry (dated-laurel parity).
    val oneShot = LaurelCatalog.allOneShots.firstOrNull { it.axisId == laurel.axisSortKey }
        ?: LaurelCatalog.allWaywardListenerOneShots.firstOrNull { it.axisId == laurel.axisSortKey }
    if (oneShot != null) {
        val conferredAt = allStamps["${oneShot.axisId}/oneshot"]
        return laurel.copy(conferredAt = conferredAt, priorRanks = emptyList())
    }

    // Unknown laurel — return unchanged.
    return laurel
}

/**
 * DAC counterpart to [enrichLaurelWithStamps].
 *
 * Pure function over a single DAC laurel + the device's stamps + the per-DAC
 * `firstSeenTs` (used by the First Bond override). For
 * tiered-service titles (Forged/Tempered/Hallowed-Vessel), `priorRanks`
 * carries the lower tiers in `tieredServiceOrder`; non-tiered titles get
 * empty priors.
 */
internal fun enrichDacLaurelWithStamps(
    laurel: DacLaurel,
    deviceKey: String,
    dacFirstSeenTs: Long,
    dacStamps: Map<String, Long>,
): DacLaurel {
    // First Bond override: the genuine date is dac.firstSeenTs already on
    // PerDacAggregates; no stamp row is written for this laurel (the keyset-
    // building loop in computeHardwareAnnalState excludes it).
    if (laurel.title == FIRST_BOND_TITLE) {
        return laurel.copy(
            conferredAt = if (dacFirstSeenTs > 0L) dacFirstSeenTs else null,
            priorRanks = emptyList(),
        )
    }

    val conferredAt = dacStamps["$deviceKey/${laurel.title}"]
    val priors = if (laurel.title in tieredServiceOrder) {
        priorTierLaurels(laurel.title, deviceKey, dacStamps)
    } else {
        emptyList()
    }
    return laurel.copy(conferredAt = conferredAt, priorRanks = priors)
}

/**
 * Hardcoded tier order for DAC tiered-service
 * cascade. Source-of-truth thresholds live in the `when { audibleHours >= ... }`
 * block in [computeDacLaurels] at the top of this file's `// 1. Tiered
 * Service Axis` section. A future tier adding "Eternal-Vessel @ 10000h" or
 * similar MUST update both sites.
 */
internal val tieredServiceOrder: List<String> = listOf(
    "Forged-Vessel",     // ≥ 10h
    "Tempered-Vessel",   // ≥ 100h
    "Hallowed-Vessel",   // ≥ 1000h
)

/** First Bond laurel title — load-bearing constant for the [enrichDacLaurelWithStamps] override. */
internal const val FIRST_BOND_TITLE: String = "The First Bond"

/**
 * Build the priors list for a tiered-service laurel. Returns the lower
 * tiers in declared order with dates read from [dacStamps]; empty when
 * [currentTitle] is the lowest tier (Forged-Vessel) or not in the tier list.
 */
internal fun priorTierLaurels(
    currentTitle: String,
    deviceKey: String,
    dacStamps: Map<String, Long>,
): List<PriorRank> {
    val currentIdx = tieredServiceOrder.indexOf(currentTitle)
    if (currentIdx <= 0) return emptyList()
    return tieredServiceOrder.subList(0, currentIdx).map { priorTitle ->
        PriorRank(
            rankLabel = priorTitle,
            conferredAt = dacStamps["$deviceKey/$priorTitle"],
        )
    }
}

private fun Int.toLaurelColor(): LaurelColor = when (this) {
    1 -> LaurelColor.Gold
    2, 3 -> LaurelColor.WarmWhite
    // Heretical class keys 10–13 (non-overlapping with covenant 0–4).
    10 -> LaurelColor.HereticalAubergine      // Anchorite — dwelling tier (only Heretical class in aubergine)
    11 -> LaurelColor.Heretical               // Forsworn — rust-red (stays defiant; mirrors Apostate, NOT Anchorite)
    12 -> LaurelColor.Heretical               // Apostate mid tier — rust-red
    13 -> LaurelColor.HereticalSulfur         // Errant entry tier — sulfur-yellow
    // Penitent class keys 20–23 (granted ladders) and 30 (Prostrate).
    20, 21 -> LaurelColor.HereticalAubergine  // Votary / Oblate — aubergine
    22 -> LaurelColor.Heretical               // Petitioner — rust-red
    23 -> LaurelColor.HereticalSulfur         // Supplicant — sulfur-yellow
    30 -> LaurelColor.PenitentProstrate       // Prostrate Hours (P-L4 / DP-L4) — muted-aubergine
    else -> LaurelColor.Blue
}


internal data class ShareSnapshotReads(
    val longVigil: LongVigilState.Ready,
    val witnessed: WitnessedAudibleState,
    val hardware: HardwareAnnalState,
    val refrain: RefrainState,
    val laurels: ListenerLaurelsState,
)

/**
 * Top-N cap applied to hardware (DACs), refrain axes (top albums / artists /
 * tracks), and witnessed-audible histograms (format / fidelity) on the share
 * card.
 *
 * **NOT applied to listener-tier laurels** ("default uncapped ... full litany"). The
 * asymmetry is enforced at the projection seam — see the KDoc above the
 * `projectLaurelsForSnapshot` call site in [SanctumViewModel.buildShareSnapshot].
 */
internal const val SANCTUM_SHARE_TOP_N = 5

/** Bounded share-snapshot collector wait — cold-Sanctum cold-start safety. */
internal const val SHARE_SNAPSHOT_TIMEOUT_MS: Long = 5_000L


sealed interface LongVigilState {
    data object Loading : LongVigilState

    /**
     * Cold-Sanctum / pre-first-listening-row state. Returned by
     * `computeLongVigilState` when `sumAllAudibleDurationMsUnion` is `0L` —
     * the spine has emitted no `axis='fidelity'` or `axis='heretical_listening'` or
     * `axis='penitent_listening'` row yet, so every Long
     * Vigil count (tracksHeardWhole / daysKindled / streaks / longest /
     * BP completions) is structurally absent rather than "zero by
     * counting." Mirrors the empty-state shape of `WitnessedAudibleState.Empty`,
     * `HardwareAnnalState.Empty`, and `ListenerLaurelsState.EmptyBelowFloor`.
     */
    data object Empty : LongVigilState

    data class Ready(
        val daysKindled: Long,
        val audibleHours: Double,
        val tracksHeardWhole: Long,
        val tracksStarted: Long,
        val waywardWholeTracks: Long,
        val calendarStreakCurrent: Long,
        val calendarStreakBest: Long,
        val longestSessionMs: Long,
        val bpCompletions: Long,
        val bpStreakCurrent: Long,
        val bpStreakBest: Long,
    ) : LongVigilState {
        fun toDisplayLines(descriptions: List<String>): List<VigilLine> {
            require(descriptions.size == VIGIL_ROW_COUNT) {
                "expected $VIGIL_ROW_COUNT descriptions, got ${descriptions.size}"
            }
            return listOf(
                VigilLine(formatThousands(daysKindled), descriptions[0]),
                VigilLine("%.1f".format(audibleHours), descriptions[1]),
                VigilLine(
                    "${formatThousands(tracksHeardWhole)} of ${formatThousands(tracksStarted)}",
                    descriptions[2],
                ),
                VigilLine(formatThousands(waywardWholeTracks), descriptions[3]),
                VigilLine(formatThousands(calendarStreakCurrent), descriptions[4]),
                VigilLine(formatThousands(calendarStreakBest), descriptions[5]),
                VigilLine(formatLongVigilDurationLong(longestSessionMs), descriptions[6]),
                VigilLine(formatThousands(bpCompletions), descriptions[7]),
                VigilLine(formatThousands(bpStreakCurrent), descriptions[8]),
                VigilLine(formatThousands(bpStreakBest), descriptions[9]),
            )
        }
    }

    companion object {
        const val VIGIL_ROW_COUNT = 10
    }
}

data class VigilLine(
    val number: String,
    val description: String,
)

sealed interface WitnessedAudibleState {
    data object Loading : WitnessedAudibleState
    data object Empty : WitnessedAudibleState

    data class Ready(
        val formatRows: List<HistogramRow>,
        val fidelityRows: List<HistogramRow>,
        val totalAudibleMs: Long,
    ) : WitnessedAudibleState
}

/**
 * A single rendered histogram row for the Witnessed Audible §II sub-tables.
 *
 * Used by both the Format (codec) and Fidelity sub-tables. Covenant rows carry
 * `setApart = false` (default). The two wayward rows ("Heretical", "Penitent")
 * carry `setApart = true` — a render hint instructing [ChapterWitnessedAudible]
 * to separate and visually distinguish them from the covenant policy rows.
 *
 * `setApart` is NOT a policy value — it is a display-layer flag only.
 * [RenderFidelity] / [RenderTruth] are NOT extended by this field (NEGATIVE-GUARD).
 */
data class HistogramRow(
    val label: String,
    val hours: Double,
    val sharePercent: Double,
    /** True for the two set-apart wayward rows ("Heretical", "Penitent"). Default false. */
    val setApart: Boolean = false,
)

sealed interface HardwareAnnalState {
    data object Loading : HardwareAnnalState
    data object Empty : HardwareAnnalState

    data class Ready(
        val featuredDacs: List<DacCard>,
        val otherDacs: List<DacCompactEntry>,
    ) : HardwareAnnalState
}

data class DacCard(
    val friendlyName: String,
    val vidPid: String,
    val firstBoundDate: String,
    val lastBoundDate: String,
    val audibleHours: Double,
    val audibleHoursFormatted: String,
    val topFormatLine: String?,
    val bpPercentLine: String?,
    val faultsSurvivedLine: String?,
    val laurels: List<DacLaurel>,
) {
    /** The Sanctum's DAC meta line; read by the Sanctum screen and the share projection. */
    val metaLine: String
        get() = "$vidPid  ·  First bound $firstBoundDate  ·  Last Seen $lastBoundDate"
}

data class DacCompactEntry(
    val friendlyName: String,
    val firstBoundDate: String,
)

data class DacLaurel(
    val title: String,
    val color: LaurelColor,
    val citation: String,
    // Defaulted; populated by the reducer.
    /**
     * Epoch-ms timestamp at which this DAC accolade was first conferred.
     * For The First Bond this derives from `PerDacAggregates.firstSeenTs`
     * (install-day fabrication is forbidden); for
     * all other covenant DAC laurels it is read from `dac_laurel_conferred`
     * rows. Wayward per-route laurels (non-null [waywardFamily]) are read from
     * their segregated route axes — `heretical_route_laurel_conferred` /
     * `penitent_route_laurel_conferred` — unioned into the same `dacStamps` map.
     */
    val conferredAt: Long? = null,
    /**
     * Tiered-service prior ranks (Forged → Tempered → Hallowed). Empty for
     * non-tiered DAC laurels (First Bond, Sole Vessel, Bit-Perfect Bearer,
     * Returned, Native Wire, Modulated Wire, Pulse-Density, High-Resolution
     * Truth, Quiet Wire, Storm-Touched).
     *
     * Per-device wayward ladders are intentionally flat-dated (no cascade) —
     * full rank-history lives on the listener profile, mirroring how covenant
     * per-DAC laurels behave (only tiered-service cascades there).
     */
    val priorRanks: List<PriorRank> = emptyList(),
    /**
     * The wayward family this
     * laurel belongs to, or `null` for covenant. Drives segregated conferral-axis
     * routing in `computeHardwareAnnalState` so wayward per-route conferrals land on
     * `heretical_route_laurel_conferred` / `penitent_route_laurel_conferred` rather than contaminating covenant `dac_laurel_conferred`. Set at
     * construction in [computeWaywardRouteLaurels]; NOT derived from title (route ranks
     * carry no family prefix).
     */
    val waywardFamily: com.voxmachinaaudio.player.heretical.WaywardCredit? = null,
)

enum class LaurelColor {
    Gold,
    Auramite,
    WarmWhite,
    Blue,
    Cautionary,
    /** Heretical path one-shots + Apostate/Forsworn route laurels — rust-red; reuses [BadgeHeretical] token. */
    Heretical,
    /** H-L1 hours / H-L2 whole-tracks ladders (Errant entry tier) — sulfur-yellow. */
    HereticalSulfur,
    /** Penitent granted ladders (Oblate/Votary) + penitent capstone one-shots — ecclesiastical aubergine. */
    HereticalAubergine,
    /** P-L4 "the Prostrate Hours" ladder — muted-aubergine; reads quieter than granted ladders. */
    PenitentProstrate,
}

/** Listener-level context needed for relative DAC laurel computation. */
data class ListenerContext(
    val firstEverBoundVidPid: String?,
    val totalDacCount: Int,
)

/**
 * Render one album-Refrain work-name from the forward-denormalized STORED display pair
 * (`albumDisplayName` / `albumDisplayArtist` surfaced via `SanctumEventDao.topAlbums`
 * MAX(...)). Returns:
 *   - `"$name — $artist"` when both are present and non-blank,
 *   - `"$name"` when the name is present but the artist is null/blank,
 *   - `null` when the NAME is null/blank (the historical-only cohort — the caller then falls
 *     back to a live join, else null-drops; NEVER misattributes).
 *
 * **Coherence contract.** Both stored fields are stamped
 * by the writer from the SAME `(album, albumArtist ?? artist)` components that derive the
 * `albumId` hash, so within any `albumId` group both `MAX`es return the SAME constant.
 * This function therefore CANNOT emit a "title from row X — artist from row Y" pair — the
 * inputs it receives are a single coherent pair per group, and the render is a pure
 * function of that one pair. `SanctumViewModel_RenderAlbumRefrainTest` drives this at the
 * render boundary with a compilation-shaped input to lock that guarantee.
 */
internal fun renderStoredAlbumRefrainName(
    displayName: String?,
    displayArtist: String?,
): String? {
    val name = displayName?.takeIf { it.isNotBlank() } ?: return null
    val artist = displayArtist?.takeIf { it.isNotBlank() }
    return if (artist != null) "$name — $artist" else name
}

/**
 * Parse the trailing OS album id from a MediaStore album-art URI
 * (`content://media/external/audio/albumart/<osId>`), written at
 * `LibrarySyncManager.kt:6013`. Powers the osId map.
 *
 * Returns the POSITIVE OS id, or null when the URI is null, not an albumart URI, or the
 * trailing segment is not a parseable positive Long (SAF rows, phantom URIs, malformed).
 * Extracted top-level so the parse is unit-testable without the DAO. Pure/string-only —
 * no `android.net.Uri` dependency (keeps it JVM-testable).
 */
/**
 * A merged album Refrain group after remap+merge.
 * [effectiveId] is the CURRENT (synthetic) albumId the group resolves to; [plays] is the
 * summed count across all frozen groups that mapped to it; [displayName]/[displayArtist]
 * are the first non-null STORED pair encountered (null → historical-only, resolve via
 * live-join at the call site).
 */
internal data class MergedAlbumRefrainGroup(
    val effectiveId: Long,
    val plays: Int,
    val displayName: String?,
    val displayArtist: String?,
)

/**
 * Pure remap+merge+floor+sort+take-N over the un-limited album groups — the load-bearing
 * MERGE-BEFORE-LIMIT core of the album Refrain.
 * Extracted top-level so merge/recovery/never-misattribute are unit-testable without a DB.
 *
 * - Remap: a POSITIVE frozen id (pre-update OS album id) → its current synthetic id via
 *   [osIdToCurrentAlbumId]; falls back to itself if unmapped (orphan → later null-dropped
 *   by the live-join at the display step). A NEGATIVE frozen id is already current → kept.
 * - Merge: sum plays by effectiveId; keep the FIRST non-null stored display pair (forward
 *   rows carry the stamp; historical-only groups leave it null).
 * - Then floor, sort by merged plays desc, take top-N — AFTER the merge, so a split
 *   history/forward pair that individually fell below the cut ranks in once summed.
 *
 * Stable/deterministic: iteration follows the input group order (LinkedHashMap); the sort
 * is a stable `sortedByDescending`, so equal-play groups retain input order.
 */
internal fun mergeAlbumRefrainGroups(
    groups: List<com.voxmachinaaudio.player.data.db.sanctum.AlbumRefrainRow>,
    osIdToCurrentAlbumId: Map<Long, Long>,
    floor: Int,
    topN: Int,
): List<MergedAlbumRefrainGroup> {
    class Acc(var plays: Int, var displayName: String?, var displayArtist: String?)
    val merged = LinkedHashMap<Long, Acc>()
    for (g in groups) {
        val effectiveId = if (g.id > 0L) osIdToCurrentAlbumId[g.id] ?: g.id else g.id
        val acc = merged.getOrPut(effectiveId) { Acc(0, null, null) }
        acc.plays += g.plays
        if (acc.displayName == null && g.displayName != null) {
            acc.displayName = g.displayName
            acc.displayArtist = g.displayArtist
        }
    }
    return merged.entries
        .filter { it.value.plays >= floor }
        .sortedByDescending { it.value.plays }
        .map { (id, a) -> MergedAlbumRefrainGroup(id, a.plays, a.displayName, a.displayArtist) }
        .take(topN)
}

internal fun parseOsAlbumArtId(albumArtUri: String?): Long? {
    val uri = albumArtUri ?: return null
    val marker = "/albumart/"
    val idx = uri.lastIndexOf(marker)
    if (idx < 0) return null
    val tail = uri.substring(idx + marker.length)
    // Guard against trailing query/fragment or a further path segment.
    val seg = tail.substringBefore('/').substringBefore('?').substringBefore('#')
    val id = seg.toLongOrNull() ?: return null
    return id.takeIf { it > 0L }
}

/**
 * A resolved song-Refrain group after fingerprint resolution. [effectiveId] is the CURRENT `songId` the group resolves to
 * (via the fingerprint's matched `logical_song`'s membership, recency-picked when the
 * group has more than one current member); [plays] is the summed whole-track count
 * across every stamped fingerprint value that resolved to this same [effectiveId]
 * (a retag can change the stamped fingerprint text for the same physical song across
 * time — see [resolveSongRefrainGroups] KDoc).
 */
internal data class ResolvedSongRefrainGroup(
    val effectiveId: Long,
    val plays: Int,
)

/**
 * Side-effect-free resolve+merge+floor+sort+take-N over the un-limited song-fingerprint groups —
 * the load-bearing AMBIGUITY-SEMANTICS core of the song Refrain.
 * Extracted top-level so drop/recency-pick/merge are unit-testable without a DB.
 *
 * **Per-fingerprint resolution (applied to each DISTINCT [groups] entry independently):**
 * 1. **Drop on >1 matching `logical_song`.** [SongFingerprintCandidateRow.matchCount]
 *    is constant across every candidate row sharing a fingerprint — when it is `> 1`,
 *    the fingerprint is ambiguous (the listener has explicitly SPLIT two groups that
 *    happen to share a fingerprint,
 *    [com.voxmachinaaudio.player.data.db.LogicalSongEntity] KDoc). The resolver
 *    drops the WHOLE fingerprint group rather than guessing which split group the
 *    historical plays belong to — never re-merge what the listener sundered.
 * 2. **No candidates at all** (the fingerprint matches zero current `logical_song`
 *    rows — the physical song was deleted/never re-scanned, or the archive-restore
 *    scenario landed on a device whose library doesn't contain this song) also drops.
 *    Both drop cases are silent — no misattribution, matching the album axis's
 *    never-misattribute posture.
 * 3. **Recency pick, NOT string/numeric MAX, when exactly one `logical_song`
 *    matches.** A matched group can have MULTIPLE current members (duplicate
 *    physical files sharing a fingerprint) OR the SAME physical song's membership
 *    can appear alongside stale rows. `songId` is not a deterministic function of the
 *    fingerprint — unlike the album axis's `albumDisplayName`/`albumDisplayArtist`
 *    (provably constant within an `albumId` group,
 *    [SanctumEventDao.topAlbums][com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.topAlbums]
 *    KDoc), so that proof does NOT port here. The resolver picks the candidate with
 *    the highest [SongFingerprintCandidateRow.recencyTs] — the member most recently
 *    actually observed under this fingerprint — never `MAX(songId)` or any
 *    string/numeric tiebreak unrelated to observed truth (the Frankenstein-MAX
 *    misattribution class the album axis's group-constancy proof does not guard
 *    against here). Ties broken by ascending `songId` for determinism (stable,
 *    non-truth-bearing — mirrors the album axis's `albumId` sort tie policy).
 *
 * **Merge across fingerprints (mirrors [mergeAlbumRefrainGroups]'s merge-before-limit
 * shape).** When the SAME stored fingerprint resolves to two distinct current [songId]s
 * across candidate rows — which cannot happen given step 3's per-fingerprint pick, but
 * can happen when two different stored fingerprints (e.g. from different insert loci
 * with slightly divergent live tag state) each resolve to the same current [songId] —
 * their play counts are summed BEFORE the floor/sort/take-N cut, mirroring the album
 * axis's merge shape. NOTE: this is NOT retag recovery. A retag changes the stamped
 * fingerprint text AND triggers a `rebuildMemberships` that destroys the old
 * `logical_song` row; the old fingerprint's candidate list is empty and its rows drop
 * at step 2 (no misattribution). Retag is declared accepted loss per [Doctrine/architecture.md]'s Stable-Anchor Recovery section
 * ("anchors id churn, NOT retag"). The merge here handles the milder split-fingerprint
 * → same-current-songId case, not the retag case.
 *
 * Stable/deterministic: iteration follows [groups]' input order (LinkedHashMap); the
 * sort is a stable `sortedByDescending`, so equal-play groups retain input order.
 */
internal fun resolveSongRefrainGroups(
    groups: List<com.voxmachinaaudio.player.data.db.sanctum.SongFingerprintCountRow>,
    candidates: List<com.voxmachinaaudio.player.data.db.sanctum.SongFingerprintCandidateRow>,
    floor: Int,
    topN: Int,
): List<ResolvedSongRefrainGroup> {
    val candidatesByFingerprint = candidates.groupBy { it.fingerprint }

    val merged = LinkedHashMap<Long, Int>()
    for (g in groups) {
        val forFingerprint = candidatesByFingerprint[g.fingerprint] ?: continue
        // matchCount is constant across every row sharing a fingerprint (all rows come
        // from the same `logical_song` join predicate) — read it off the first row.
        val matchCount = forFingerprint.first().matchCount
        if (matchCount != 1) continue // AMBIGUOUS — never re-merge a listener split.

        // Exactly one matching logical_song: pick the current member with the highest
        // recencyTs (recency, NOT MAX(songId) — see KDoc). Ties broken by ascending
        // songId for determinism only (non-truth-bearing).
        val winner = forFingerprint
            .sortedWith(compareByDescending<com.voxmachinaaudio.player.data.db.sanctum.SongFingerprintCandidateRow> { it.recencyTs }
                .thenBy { it.songId })
            .first()

        merged[winner.songId] = (merged[winner.songId] ?: 0) + g.plays
    }

    return merged.entries
        .filter { it.value >= floor }
        .sortedByDescending { it.value }
        .map { (id, plays) -> ResolvedSongRefrainGroup(id, plays) }
        .take(topN)
}

sealed interface RefrainState {
    data object Loading : RefrainState

    data class Ready(
        val albumLeadIn: String = "The works you have returned to most:",
        val albumWorkNames: List<String>,
        val artistLeadIn: String = "The voices you have heard most often:",
        val artistWorkNames: List<String>,
        val trackLeadIn: String = "The single works most returned to:",
        val trackWorkNames: List<String>,
    ) : RefrainState

    companion object {
        const val REFRAIN_FLOOR = 3
        const val REFRAIN_TOP_N = 5
    }
}

sealed interface ListenerLaurelsState {
    data object Loading : ListenerLaurelsState
    data object EmptyBelowFloor : ListenerLaurelsState

    data class Ready(
        val laurels: List<EarnedLaurel>,
    ) : ListenerLaurelsState
}

data class EarnedLaurel(
    val rankPath: String,
    val statLine: String,
    val citation: String,
    val color: LaurelColor,
    val classSortKey: Int,
    val axisSortKey: String,
    // Defaulted; populated by the reducer.
    /** Epoch-ms timestamp at which the current rank was first observed; null pre-feature. */
    val conferredAt: Long? = null,
    /**
     * Cross-class prior ranks within the same ladder axis, in ascending
     * threshold order. Empty for OneShot laurels (no ladder) and for ladders
     * whose current rank is the first rank.
     */
    val priorRanks: List<PriorRank> = emptyList(),
    /**
     * True for Heretical/Penitent/cross-road
     * laurels, false for covenant. Set at construction (NOT derived from axisSortKey —
     * ladder laurels carry axisName there, which has no wayward prefix). Drives the
     * LuxBodyDivider partition in ChapterListenerLaurels.
     */
    val isWayward: Boolean = false,
)

/**
 * One prior-rank entry on a dated-laurel ladder cascade.
 *
 * @property rankLabel e.g. "Acolyte-Aspirant"
 * @property conferredAt epoch-ms when the listener crossed this rank; null
 *   for pre-feature crossings (rendered as a bare rank name in the UI).
 */
data class PriorRank(
    val rankLabel: String,
    val conferredAt: Long?,
)


/**
 * Per-DAC aggregate inputs to [computeDacLaurels]. Each field is a single
 * scoped DAO read against `sanctum_events` for a given `deviceKey`.
 *
 * The fields and their spine queries:
 *
 *  - [totalAudibleMs]      = `sumFidelityDurationForDeviceKey`
 *  - [bpAudibleMs]         = `sumBitPerfectDurationForDeviceKey`
 *  - [nativeDsdAudibleMs]  = `sumNativeDsdDurationForDeviceKey`
 *  - [modulatedDsdAudibleMs] = `sumModulatedDsdDurationForDeviceKey` (`DSD_MODULATED` alone: the
 *    Engine's declared PCM-to-DSD modulation, never folded into the native hours)
 *  - [dsdAudibleMs]        = `sumDsdDurationForDeviceKey` (DSD_NATIVE + DSD_DOP + DSD_MODULATED)
 *  - [hiResAudibleMs]      = `sumHiResDurationForDeviceKey` (bitdepth ≥ 24)
 *  - [recoverableFaultCount] = `countFaultsForDeviceKey`
 *  - [bindCount]           = `bindCountForDeviceKey` (axis='device' interval count)
 *  - [firstSeenTs]/[lastSeenTs] = `firstObservedTsForDeviceKey`/`lastObservedTsForDeviceKey`
 *    (axis='device' scoped — rename intervals do not contaminate)
 */
internal data class PerDacAggregates(
    val deviceKey: String,
    val totalAudibleMs: Long,
    val bpAudibleMs: Long,
    val nativeDsdAudibleMs: Long,
    val modulatedDsdAudibleMs: Long,
    val dsdAudibleMs: Long,
    val hiResAudibleMs: Long,
    val recoverableFaultCount: Long,
    val bindCount: Long,
    val firstSeenTs: Long,
    val lastSeenTs: Long,
)

private const val DAC_LAUREL_MS_PER_HOUR_DOUBLE: Double = 3_600_000.0

/**
 * Evaluates the per-DAC laurels for [dac] against [ctx]. Pure function over
 * pre-aggregated inputs. Inputs derive from the `sanctum_events` spine. Two laurels are not emitted (Faithful
 * Companion needs rolling-90d-per-DAC; Iron Furnace needs a resampled-ms axis).
 *
 * Display order: tiered service → lineage identity (Auramite) → fidelity
 * (warm white) → service warm-white → cautionary.
 */
internal fun computeDacLaurels(
    dac: PerDacAggregates,
    ctx: ListenerContext,
): List<DacLaurel> {
    val earned = mutableListOf<DacLaurel>()

    // 1. Tiered Service Axis (Forged / Tempered / Hallowed — highest only).
    val audibleHours = dac.totalAudibleMs / DAC_LAUREL_MS_PER_HOUR_DOUBLE
    when {
        audibleHours >= 1_000.0 -> earned += DacLaurel(
            title = "Hallowed-Vessel",
            color = LaurelColor.Gold,
            citation = "This wire has crossed a thousand hours under your care. The Forge accounts it hallowed.",
        )
        audibleHours >= 100.0 -> earned += DacLaurel(
            title = "Tempered-Vessel",
            color = LaurelColor.WarmWhite,
            citation = "This wire has been tested through hours of service. Tempered by your hand.",
        )
        audibleHours >= 10.0 -> earned += DacLaurel(
            title = "Forged-Vessel",
            color = LaurelColor.Blue,
            citation = "This wire has begun to bear your work. The first hours have been served.",
        )
    }

    // 2. The First Bond (Auramite) — DAC whose deviceKey matches the
    //    earliest-ever-bound deviceKey across the listener's lifetime.
    if (ctx.firstEverBoundVidPid != null && ctx.firstEverBoundVidPid == dac.deviceKey) {
        earned += DacLaurel(
            title = "The First Bond",
            color = LaurelColor.Auramite,
            citation = "The first vessel ever to bear your work. The Engine remembers the first wire.",
        )
    }

    // 3. The Sole Vessel (Auramite) — only one DAC ever bound AND ≥50h on it.
    if (ctx.totalDacCount == 1 && audibleHours >= 50.0) {
        earned += DacLaurel(
            title = "The Sole Vessel",
            color = LaurelColor.Auramite,
            citation = "Through one vessel only. The Engine has known no other wire through you.",
        )
    }

    // 4. The Returned (Auramite) — approximation: bindCount > 1
    //    AND total tenure (lastSeenTs - firstSeenTs) ≥ 90 calendar days.
    //    Bind-interval count comes from axis='device' interval rows.
    val tenureMs = (dac.lastSeenTs - dac.firstSeenTs).coerceAtLeast(0L)
    val tenureDays = TimeUnit.MILLISECONDS.toDays(tenureMs)
    if (dac.bindCount > 1L && tenureDays >= 90L) {
        earned += DacLaurel(
            title = "The Returned",
            color = LaurelColor.Auramite,
            citation = "Unbound, then bound again. The wire returned, and you with it.",
        )
    }

    // 5. The Bit-Perfect Bearer (warm white) — ≥90% BP AND ≥20h floor.
    if (audibleHours >= 20.0 &&
        dac.bpAudibleMs * 10L >= dac.totalAudibleMs * 9L
    ) {
        earned += DacLaurel(
            title = "The Bit-Perfect Bearer",
            color = LaurelColor.WarmWhite,
            citation = "Nine in ten hours through this wire have crossed unaltered. A faithful carrier.",
        )
    }

    // 6. Vessel of the Native Wire (warm white) — ≥10h Native-DSD through this DAC.
    val nativeDsdHours = dac.nativeDsdAudibleMs / DAC_LAUREL_MS_PER_HOUR_DOUBLE
    if (nativeDsdHours >= 10.0) {
        earned += DacLaurel(
            title = "Vessel of the Native Wire",
            color = LaurelColor.WarmWhite,
            citation = "This wire has carried DSD natively to you. The bitstream untranslated.",
        )
    }

    // 7. Vessel of the Modulated Wire (warm white) - >=10h of DSD_MODULATED through this DAC
    //    Mirrors #6 over the modulated route alone; its citation
    //    names the transformation and never says native, untranslated, original or bit-perfect.
    val modulatedDsdHours = dac.modulatedDsdAudibleMs / DAC_LAUREL_MS_PER_HOUR_DOUBLE
    if (modulatedDsdHours >= 10.0) {
        earned += DacLaurel(
            title = "Vessel of the Modulated Wire",
            color = LaurelColor.WarmWhite,
            citation = "This wire has carried PCM modulated into DSD by the Engine. The change was declared, every hour.",
        )
    }

    // 8. Vessel of the Pulse-Density (warm white) — ≥50% DSD AND ≥20h floor.
    if (audibleHours >= 20.0 &&
        dac.dsdAudibleMs * 2L >= dac.totalAudibleMs
    ) {
        earned += DacLaurel(
            title = "Vessel of the Pulse-Density",
            color = LaurelColor.WarmWhite,
            citation = "DSD is no small share of this wire's hours. The one-bit form runs through it often.",
        )
    }

    // 9. Vessel of the High-Resolution Truth (warm white) — ≥80% hi-res AND ≥20h floor.
    if (audibleHours >= 20.0 &&
        dac.hiResAudibleMs * 10L >= dac.totalAudibleMs * 8L
    ) {
        earned += DacLaurel(
            title = "Vessel of the High-Resolution Truth",
            color = LaurelColor.WarmWhite,
            citation = "This wire bears 24-bit depth and beyond, more often than not. The master's word reaches you whole.",
        )
    }

    // 10. The Faithful Companion — not emitted (needs a rolling-90d per-DAC axis + denominator).

    // 11. The Quiet Wire (warm white) — ≥50h audible AND zero faults.
    if (audibleHours >= 50.0 && dac.recoverableFaultCount == 0L) {
        earned += DacLaurel(
            title = "The Quiet Wire",
            color = LaurelColor.WarmWhite,
            citation = "Hours of service and not one fault. The wire has never failed you.",
        )
    }

    // 12. The Storm-Touched (Cautionary) — ≥10 faults through this DAC.
    if (dac.recoverableFaultCount >= 10L) {
        earned += DacLaurel(
            title = "The Storm-Touched",
            color = LaurelColor.Cautionary,
            citation = "This wire has weathered faults. It fought hard, and you stayed with it.",
        )
    }

    // 13. Vessel of the Iron Furnace — not emitted (needs a resampled-ms per-DAC axis).

    return earned
}
