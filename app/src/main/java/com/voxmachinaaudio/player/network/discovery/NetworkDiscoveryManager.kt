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

package com.voxmachinaaudio.player.network.discovery

import android.net.wifi.WifiManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.xml.DomXmlParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/**
 * Lifecycle-aware orchestrator for UPnP/DLNA MediaServer discovery.
 *
 * **BOOTID / CONFIGID / UpdateID — not consumed:**
 * UPnP DA 1.1 §1.2.4 defines `BOOTID.UPNP.ORG` (device reboot counter) and
 * `CONFIGID.UPNP.ORG` (description document version counter) as change-detection
 * signals. ContentDirectory:1 Browse responses include an `<UpdateID>` element that
 * changes when the container's contents change. Vox does not consume these fields.
 * Cache invalidation is handled via the re-discovery cycle: the SSDP expiry timer
 * (max-age) causes stale devices to be re-fetched, and manual [rescan] triggers a
 * fresh M-SEARCH. BOOTID/CONFIGID/UpdateID-driven incremental refresh is not implemented.
 *
 * **LAN-topology assumptions.** Discovery requires:
 * - Vox client and UPnP server on the same Layer-2 broadcast domain (no router
 *   traversal — multicast TTL=4 is non-default but flat LAN is the supported
 *   topology; segmented LANs / VLANs are out of scope).
 * - WiFi without client isolation (some hotel/guest WiFi blocks intra-client
 *   communication).
 * - IPv4 (SSDP `239.255.255.250` is IPv4-only; IPv6 `FF02::C` SSDP is not
 *   implemented).
 * - UPnP server NOT colocated with the Android client (see `SsdpClient.kt`
 *   self-multicast note).
 *
 * **Scope binding + session lifecycle:**
 * Accepts a [CoroutineScope] at construction time (production: the
 * application-scoped `NetworkApplicationModule.appScope`). [start] launches a
 * coroutine in [scope]; [stopAndJoin] cancels it gracefully and suspends until
 * the non-cancellable `finally` teardown has completed (multicast lock released,
 * socket closed). Discovery is SESSION-scoped, not app-scoped: the sole
 * production driver is `NetworkBrowseSession`, which calls [start] when the
 * first UI consumer acquires a browse session and [stopAndJoin] when the last
 * consumer releases it. The SSDP receive loop and WiFi multicast lock are held
 * only while a session is active. Cancelling [scope] itself also tears the loop
 * down via the same `finally` contract.
 *
 * **Teardown invariant (try/finally contract):**
 * [SsdpClient.close] and [MulticastLockProvider.release] are called inside a
 * `withContext(NonCancellable)` block in the `finally` clause of the collection
 * loop. This guarantees that OS resources (the multicast socket and WiFi
 * multicast lock) are released even if the collecting coroutine is cancelled.
 * Cancellation of the parent scope does NOT skip the `finally`. **This
 * guarantee holds for the WHOLE lock-held span of a [start] attempt**:
 * the interface rebuild and the cross-session
 * deadline prune (`devicesMutex.withLock`, a genuine cancellation point on
 * its contended slow path) run INSIDE this try, ahead of the receive
 * loop's own `collect`, not ahead of the try itself. Otherwise a
 * cancellation observed at the prune's contended-mutex suspension would escape
 * the launched body before the try was ever entered: no `finally`, the
 * multicast lock left held until the next session's own teardown, no
 * terminal [ScanStatus] written. See [start]'s own KDoc for the totality
 * contract this closes.
 *
 * **Emission model:**
 * [discoveredDevices] emits [DiscoveredDevice] instances only after a
 * successful description fetch + ContentDirectory (any version ≥ 1) validation. No provisional
 * or partial devices are ever emitted.
 *
 * **Deduplication:**
 * [DiscoveredDevice.uuid] (canonical UDN) is the deduplication key. A second
 * SSDP response for an existing UUID refreshes the entry and updates
 * [DiscoveredDevice.location] if changed; it never appends a duplicate.
 *
 * **Device removal:**
 * Devices are removed from [discoveredDevices] in three ways:
 * 1. ssdp:byebye NOTIFY — received via [SsdpEvent.Departed]; triggers immediate
 *    removal and cancellation of the pending expiry timer.
 * 2. cache-control max-age expiry (in-session) — a device that explicitly
 *    advertises max-age schedules a coroutine that fires at `max-age` seconds.
 *    Re-announcements cancel the old timer and schedule a fresh one. Devices
 *    that omit CACHE-CONTROL schedule no in-session timer (they are removed by
 *    byebye or by mechanism 3).
 * 3. wall-clock deadline prune (cross-session ghost-server bound) — every
 *    merged device is stamped with [DiscoveredDevice.expiresAtEpochMs]
 *    (`merge time + max-age`, or [DEADLINE_DEFAULT_MAX_AGE_S] when the header
 *    is absent). Because the retained device list survives between browse
 *    sessions (deliberate — no empty flash on the Streaming sub-tab), stale
 *    entries could otherwise outlive the protocol's own promise indefinitely.
 *    Past-deadline devices are pruned on session [start] and at each
 *    scan-window close. The live expiry timers (mechanism 2) remain the
 *    in-session truth; the deadlines are the cross-session truth.
 *
 * **Auth-required surface:**
 * HTTP 401 during description fetch is surfaced on [authRequiredServers] as a
 * typed [UnauthorizedServer] entry, not silently discarded. UI rendering of
 * auth-required servers is not built here; storage + flow are.
 *
 * **Scan status:**
 * [scanStatus] tracks the lifecycle of the SSDP scan — [ScanStatus.Idle] at cold-start,
 * [ScanStatus.Scanning] from multicast-lock acquisition through the reply window
 * (widened from
 * "M-SEARCH in flight" so a repeat lock failure with an identical reason is a
 * genuine `Scanning → Failed` transition, not a StateFlow-conflated no-op),
 * [ScanStatus.Failed] on error.
 *
 * **Consult, never latch:** [isRunning]
 * is the read-only truth [NetworkBrowseSession]'s worker consults on every wake
 * instead of trusting its own latched memory of the discovery tier's state. A
 * multicast-lock failure nulls [discoveryJob] from INSIDE [start]'s own launched
 * coroutine, asynchronously and without throwing — a worker that only remembers
 * "I called onDiscoveryStart and it didn't throw" never learns the attempt died,
 * and a Scan tap after that death finds nothing to retry. [isRunning] closes that
 * gap by naming the manager the single source of truth for whether its own loop
 * is alive.
 *
 * **Manual rescan (rate-limited):**
 * [rescan] triggers a new M-SEARCH. Calls within 5000 ms of the last admitted rescan
 * are silently dropped. Monotonic [SystemClock.elapsedRealtime] (via [now] seam)
 * is used for rate-limiting — not wall-clock time.
 *
 * Use [NetworkDiscoveryManager.create] for production construction.
 * The primary constructor is internal for unit testing only.
 *
 * **Wi-Fi interface re-resolution:** the multicast
 * interface is not resolved only once at [create]. At each discovery
 * [start] the manager re-resolves via [wifiInterfaceResolver] and, when the
 * resolved interface differs (by name) from the one [ssdpClient] is currently
 * bound to, REBUILDS [ssdpClient] via [ssdpClientFactory] with the fresh
 * interface before the receive loop joins the group. NDM is a process
 * singleton, so a stop/start alone would otherwise re-bind the STALE interface
 * after a Wi-Fi change. No live joined socket is mutated in place — the old
 * client was already closed by the prior teardown's NonCancellable `finally`,
 * and the [NetworkBrowseSession] worker guarantees [start] never overlaps a
 * still-tearing-down loop. IPv4-only selection stays inside
 * [DefaultWifiInterfaceResolver] (site-local IPv4 filter), so the re-resolve
 * cannot silently bind an IPv6 link-local interface.
 *
 * @param scope CoroutineScope that owns the discovery loop (production:
 *   `NetworkApplicationModule.appScope` — `SupervisorJob() + Dispatchers.IO`,
 *   not `viewModelScope`).
 * @param lockProvider Multicast lock lifecycle — acquire on start, release in finally.
 * @param ssdpClient Initial SSDP client instance. Injectable for testing. After
 *   construction it is a reassignable field (interface re-resolution).
 * @param fetcher Device description fetcher. Injectable for testing.
 * @param authRequiredFlow Backing flow for [authRequiredServers]. Injected at
 *   construction time by [create] so the fetcher's auth-observer callback can write
 *   into it. Defaults to a fresh flow for the test-factory path (tests that exercise
 *   auth behaviour create their own fetcher + flow pair).
 * @param now Monotonic clock supplier for rescan rate-limiting. Defaults to
 *   [SystemClock.elapsedRealtime]. Injectable for testing.
 * @param timeSource Monotonic [TimeSource] gating scan-window closure on REAL
 *   elapsed time (Doze-aware window). Defaults to
 *   [TimeSource.Monotonic]. Injectable for testing (virtual-time schedulers,
 *   Doze simulation via a frozen manual clock).
 * @param wallNow Wall-clock supplier (epoch ms) for the cross-session device
 *   deadlines ([DiscoveredDevice.expiresAtEpochMs] stamping + pruning ).
 *   Wall-clock (epoch) deliberately: the deadline expresses the
 *   protocol's absolute advertisement lifetime, stays comparable if the record
 *   is ever persisted, and is self-describing in diagnostics. Injectable for
 *   testing.
 */
public class NetworkDiscoveryManager internal constructor(
    private val scope: CoroutineScope,
    private val lockProvider: MulticastLockProvider,
    ssdpClient: SsdpClient,
    private val fetcher: DeviceDescriptionFetcher,
    private val authRequiredFlow: MutableStateFlow<List<UnauthorizedServer>> =
        MutableStateFlow(emptyList()),
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val wallNow: () -> Long = System::currentTimeMillis,
    /**
     * Wi-Fi interface resolver for the per-start re-resolution. `null`
     * disables re-resolution — the injected [ssdpClient] is used as-is for the
     * manager's lifetime (the test-factory posture; existing tests that inject
     * a fake client keep their exact behaviour). Production wires
     * [DefaultWifiInterfaceResolver] via [createWithResolver].
     */
    private val wifiInterfaceResolver: WifiInterfaceResolver? = null,
    /**
     * Factory that builds a fresh [SsdpClient] bound to the given interface,
     * invoked only on a genuine interface change. `null` (with a null
     * [wifiInterfaceResolver]) disables rebuilds. Production passes
     * `{ SsdpClient(wifiInterface = it) }`; tests inject a counting/fake factory.
     */
    private val ssdpClientFactory: ((NetworkInterface?) -> SsdpClient)? = null,
    /** Interface the injected [ssdpClient] is initially bound to. */
    initialWifiInterface: NetworkInterface? = null,
) {

    /**
     * Active SSDP client. Reassigned by [maybeRebuildSsdpClientForInterface] on
     * a start whose freshly-resolved Wi-Fi interface differs from
     * [boundWifiInterface]. `@Volatile` because [rescan]'s
     * `sendMSearchNow` and the receive-loop finally's `close` read it from the
     * discovery coroutine while the next [start] may reassign it (serialised by
     * the [NetworkBrowseSession] worker, so never concurrently with an active
     * loop — the volatile guarantees visibility across the stop→start handoff).
     */
    @Volatile private var ssdpClient: SsdpClient = ssdpClient

    /**
     * The Wi-Fi interface [ssdpClient] is currently bound to. Compared
     * by name AND ifIndex against each start's
     * freshly-resolved interface to decide whether a rebuild is needed —
     * unconditionally kept in sync with the latest resolved interface on every
     * [maybeRebuildSsdpClientForInterface] call, rebuild or not, so a later
     * genuine change always diffs against the truly-latest resolved object.
     */
    @Volatile private var boundWifiInterface: NetworkInterface? = initialWifiInterface

    /**
     * Guards start() idempotency. A non-null active Job means the SSDP loop is
     * already running; a second [start] call is a no-op. Set to null after the
     * Job completes or is cancelled.
     */
    @Volatile private var discoveryJob: Job? = null

    /** Rate-limit state — monotonic elapsed-ms of last admitted rescan. -1 = none. */
    @Volatile private var lastRescanElapsedMs: Long = -1L

    /**
     * Active scan-window sibling job for the current [start] or [rescan] scan window.
     * Cancelled and replaced whenever a new scan is admitted (rapid-rescan
     * cancellation). Tracked so that two concurrent sibling coroutines do not both
     * transition Scanning → Idle for the same logical scan — see [scanEpoch] for
     * the discipline that now decides which sibling's write is allowed to land.
     *
     * `cancel()` alone (no join) is sufficient on the replace path: an admitted
     * sibling's write is gated on [scanEpoch], not on happens-before ordering with
     * its predecessor, so a predecessor that runs to its own close-out despite
     * being cancelled cannot clobber a fresher `Scanning`. [stopAndJoin] and
     * the loop-failure teardown still `cancelAndJoin` the sibling (see their own
     * comments) — that join is for SOCKET-CLOSE ORDERING alone,
     * not for this write race.
     *
     * Do not add a second concurrent [rescan] call site without re-auditing this
     * chain — the only production caller is the Streaming tab's Scan button,
     * serialised on Main and rate-limited by [RESCAN_RATE_LIMIT_MS].
     */
    @Volatile private var scanWindowJob: Job? = null

    /**
     * Monotonic generation counter for [_scanStatus] writes.
     * Bumped, before its own status write, at every point a NEW
     * scan attempt supersedes whatever came before: [start] (before its `Scanning`
     * write), [rescan] (after its two drop checks, before its `Scanning` write),
     * and both teardown terminals in the receive loop's `NonCancellable` `finally`
     * ([ScanStatus.Failed] and the graceful [ScanStatus.Idle]) — the teardown
     * terminals write `_scanStatus.value` through [bumpAndWrite] like every other
     * admission, owning the newest epoch because they BUMP — not because
     * `scanWindowJob?.cancelAndJoin()` has retired every live sibling:
     * that join retires only a sibling ALREADY assigned to [scanWindowJob]
     * at the moment it reads the field, not one admitted afterward. See the
     * teardown terminal's own comment for the reentrant shape (a rescan tap
     * from inside [SsdpClient.close]) this distinction exists to refuse.
     *
     * Every OTHER writer — a [start] or [rescan] scan-window sibling — is handed
     * `mine`, the value [bumpAndWrite] returned to the admitting thread, CAPTURED
     * on that thread from the bump that admitted it, BEFORE the sibling is
     * launched — a sibling dispatched after a later bump can never adopt that
     * later epoch, because its identity was fixed before the bump happened, not
     * read fresh at its own dispatch. It writes [_scanStatus] only through
     * [writeIfCurrent] or, for a window's own close, [closeWindowIfCurrent]: a
     * write lands only while [scanEpoch] still equals the value the sibling
     * captured. A predecessor superseded by a fresh [start] or [rescan] —
     * however far it has run by the time it reaches its own write — is
     * refused structurally, without needing to join it first. A happens-before join is not what
     * makes a stale write safe to discard — the epoch comparison is.
     *
     * **Bump-and-write, compare-and-write, close-and-stamp: ONE step each,
     * under [statusLock] (closes a genuine write-vs-write ABA under
     * real `Dispatchers.IO` concurrency, and the write-vs-stamp interleave).**
     * Every site that supersedes a prior attempt calls [bumpAndWrite]:
     * the epoch bump and the new status write happen inside the same
     * `synchronized` block, so no reader can ever observe a bumped epoch
     * paired with the STALE status, or vice versa. Every write that must defer
     * to whichever epoch is current calls [writeIfCurrent]: the epoch compare
     * and the eventual write happen inside that SAME lock, as one step — not a
     * `MutableStateFlow.update` CAS retry, which re-invokes its transform
     * lambda on contention and cannot itself keep a caller-side side effect (a
     * local flag set inside the losing invocation) in step with whether the
     * write actually landed. Because [ScanStatus.Scanning] is a `data object`
     * singleton, a losing `update` attempt's stale-value `compareAndSet` can
     * spuriously succeed against a FRESHER `Scanning` a successor already
     * wrote — the singleton-`Scanning` ABA — since `compareAndSet` cannot
     * distinguish "the same instance I read" from "a structurally-identical
     * instance someone else just wrote". A monitor around the whole
     * compare-then-write sequence admits no such window: only one caller is
     * ever inside it, so there is no retry to observe a stale intermediate
     * value through. A window's own close ([closeWindowIfCurrent]) folds a
     * THIRD concern into the same monitor: the `Scanning → Idle` write and the
     * [lastCompletedScanAtMs] completion stamp land as one step, so no reader
     * can ever observe the epoch-current status paired with a stamp two
     * siblings would otherwise have raced in on the IO pool AFTER the lock
     * that gated their status write had already released. Three disciplines,
     * one lock, one shared guarantee: no superseded write — status OR stamp —
     * lands, on any path.
     *
     * The [start] lock-acquisition-failure `Failed` write goes through
     * [bumpAndWrite] like every other terminal: a sibling admitted reentrant on a teardown is never joined.
     * No sibling exists for THIS attempt yet, so against this attempt alone the
     * bump is belt rather than load-bearing — but it costs nothing, and folding
     * it into the same discipline means this write needs no discipline of its
     * own to audit. Against a PRIOR attempt's stray sibling (still live across
     * a session boundary), the bump is load-bearing: it refuses that sibling
     * exactly as any other superseded writer is refused, by epoch, regardless
     * of which session admitted it (the cross-session
     * corollary).
     *
     * That refusal governs every STATUS write — it says nothing about a
     * sibling's SEND. A [rescan]-originated sibling's `sendMSearchNow()`
     * attempt is gated only by [rescanWindowOpen]'s liveness re-read — a
     * check that is session- and epoch-blind by construction, unlike this
     * bump — so a sufficiently delayed dispatch can still fire a live burst
     * onto a LATER session's socket even after this bump has already refused
     * that same sibling's STATUS write. Bounded, not closed: UDA 1.1 §1.3.2
     * tolerates a redundant M-SEARCH burst as ordinary protocol noise, and a
     * burst landing on a socket that has since closed is absorbed as an
     * ordinary `SocketException` on the closed-socket catch arm.
     *
     * **A terminal is never refused.** Every
     * teardown terminal's [bumpAndWrite] call lands unconditionally — the
     * epoch discipline refuses SIBLINGS, never terminals — so a terminal from
     * a session that has already died would land even over a genuinely LIVE
     * successor session admitted in the gap between [discoveryJob] being
     * nulled and this write. That gap is exactly why the null is written
     * AFTER the teardown's terminal, not before: see the teardown's own
     * comment for the ordering that closes it structurally, without gating
     * the terminal write itself (which stays, correctly, un-gated).
     */
    private val scanEpoch = AtomicLong()

    /**
     * Guards every [scanEpoch] bump-then-write ([bumpAndWrite]), every
     * epoch-gated compare-then-write ([writeIfCurrent]), and every window's
     * close-and-stamp ([closeWindowIfCurrent]) as one atomic step.
     * See [scanEpoch]'s KDoc for the full discipline. A
     * plain [Any] monitor, not a suspending [Mutex]: every caller on both sides
     * of this lock is non-suspending, plain `StateFlow` assignment work, so a
     * blocking `synchronized` block never parks a dispatcher thread.
     */
    private val statusLock = Any()

    /**
     * Per-device expiry jobs keyed by canonical UUID. Each job fires at `max-age`
     * seconds after discovery and removes the device from [_discoveredDevices].
     * Cancelled and re-scheduled on re-announcement; cancelled on ssdp:byebye removal.
     */
    private val expiryJobs = ConcurrentHashMap<String, Job>()

    /**
     * Concurrency gate for description fetches. Without it a discovery
     * burst launches one fetch per datagram; with the receive loop not
     * blocking per fetch, the cap keeps a large LAN from opening dozens of
     * simultaneous HTTP fetches.
     */
    private val fetchGate = Semaphore(DESCRIPTION_FETCH_CONCURRENCY)

    /**
     * LOCATIONs with a description fetch currently in flight (dedup). An
     * ssdp:alive burst repeats the same LOCATION many times per announce cycle;
     * only the first datagram launches a fetch — the rest add nothing the
     * running fetch will not merge.
     *
     * Claim-release discipline: a normally-running fetch releases its claim in
     * its own `finally` — but a child cancelled by teardown BEFORE its body
     * dispatches never enters that `finally` (kotlinx before-dispatch
     * cancellation), so the loop's NonCancellable teardown finally clears this
     * set (and [fetchStamps]) wholesale — no claim survives a session.
     */
    private val inFlightFetchLocations: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Completion stamps of recent description fetches keyed by LOCATION.
     * Short-TTL cache. Within [DESCRIPTION_FETCH_CACHE_TTL_MS]:
     * - a FAILED stamp skips the refetch entirely — an alive burst against a
     *   dead LOCATION costs one timeout, not one per datagram;
     * - a SUCCEEDED stamp with the device still retained refreshes its
     *   advertisement deadline WITHOUT a refetch (protocol semantics whole);
     * - a SUCCEEDED stamp whose device has since departed (byebye) falls
     *   through to a fresh fetch — a restarted server must not be invisible
     *   for the TTL tail.
     * Disclosed residual: a server that
     * changes its description CONTENT (e.g. controlURL) while keeping the SAME
     * LOCATION string is masked by a retained SUCCEEDED stamp for up to the TTL
     * (≤30s), delaying the coordinator's controlUrl-divergence rebuild by that
     * bound; heals at TTL expiry on the next re-announce. The UPnP-native signal
     * for this case (CONFIGID.UPNP.ORG) is deliberately not consumed — see the
     * class KDoc's BOOTID/CONFIGID note.
     * Stamps are in the [fetchClockMark] elapsed-ms domain (the manager's
     * monotonic [timeSource] idiom, Doze-honest like the scan window).
     */
    private val fetchStamps = ConcurrentHashMap<String, FetchStamp>()

    /** Monotonic origin for [fetchStamps] (same [timeSource] as the scan window). */
    private val fetchClockMark = timeSource.markNow()

    private data class FetchStamp(val atMs: Long, val succeeded: Boolean)

    private fun fetchElapsedMs(): Long = fetchClockMark.elapsedNow().inWholeMilliseconds

    /**
     * Monotonic timestamp ([now]-domain) of the most recent scan window that ran
     * to COMPLETION, or null if none has. Written only inside
     * [closeWindowIfCurrent], under [statusLock] — hence in epoch order:
     * the stamp and the epoch-gated status write it accompanies
     * are the SAME monitor step, not a caller-side flag derived from a return
     * value after the lock was already released (see
     * [closeWindowIfCurrent]'s KDoc). Read by the
     * graceful-teardown path so that a teardown mid-window rests at
     * `Idle(lastScanAt = <last completed scan>)` — never stamping a completion
     * time for a window that did not complete.
     */
    @Volatile private var lastCompletedScanAtMs: Long? = null

    /**
     * Backing store for [discoveredDevices].
     *
     * **Single-writer contract:** every read-modify-write
     * of this flow goes through [devicesMutex] — the three mutators are
     * [mergeDevice], [removeDevice], and [pruneExpiredDeadlines]. Without the
     * mutex, the receive-loop collector (merge/remove) and the scan-window
     * sibling (prune) run concurrently on Dispatchers.IO, and landing-order
     * roulette lets a prune's write clobber a just-refreshed live merge (live
     * device dropped) or lets a merge computed against the pre-prune snapshot
     * resurrect pruned ghosts. Plain reads of `.value` for display remain
     * unguarded — only read-modify-write cycles require the lock.
     */
    private val _discoveredDevices = MutableStateFlow<List<DiscoveredDevice>>(emptyList())

    /**
     * Serialises all read-modify-write cycles on [_discoveredDevices] (see the
     * field's single-writer contract). House precedent:
     * `DownloadCoordinator.queueMutex`. All three mutators are suspend and run
     * inside coroutines, so a suspending [Mutex] (never a blocking lock) is the
     * lawful shape.
     */
    private val devicesMutex = Mutex()

    /**
     * Test seam: read-only exposure
     * of [devicesMutex] so a test can HOLD it across [start]'s own
     * [pruneExpiredDeadlines] contention and deterministically observe the
     * cancellation start() routes into the `NonCancellable` `finally`
     * instead of letting it escape ahead of the `try`. No production mutator
     * changes — the three lock-takers ([mergeDevice], [removeDevice],
     * [pruneExpiredDeadlines]) are untouched; this adds a getter only, never a
     * second acquisition path.
     */
    @VisibleForTesting
    internal val devicesMutexForTest: Mutex get() = devicesMutex

    /** Live list of fully-validated discovered UPnP MediaServers. */
    public val discoveredDevices: StateFlow<List<DiscoveredDevice>> =
        _discoveredDevices.asStateFlow()

    private val _scanStatus = MutableStateFlow<ScanStatus>(ScanStatus.Idle(lastScanAt = null))

    /**
     * Live scan status. Transitions (total):
     * - [ScanStatus.Idle] (null) — cold-start.
     * - [ScanStatus.Scanning] — M-SEARCH in flight.
     * - [ScanStatus.Idle] (non-null timestamp) — scan window closed successfully.
     * - [ScanStatus.Idle] carrying the last COMPLETED scan's timestamp (null if none
     *   completed) — graceful teardown of the receive loop (session stop / scope
     *   cancellation); a teardown mid-window never stamps a completion time.
     *   These are the ONLY Idle entry paths.
     * - [ScanStatus.Failed] — lock-acquisition failure, M-SEARCH send failure, or
     *   receive-loop exception. Every failure path terminates here; none reaches Idle.
     */
    public val scanStatus: StateFlow<ScanStatus> = _scanStatus.asStateFlow()

    /**
     * Live list of servers that returned HTTP 401 during description fetch.
     * Keyed by LOCATION — re-encounters of the same server are deduped by location.
     *
     * UI surfacing of auth-required servers is not built here. This flow exists
     * to honour `charter.§I.1` (no silent failure) and `diag.E1` (named consumer
     * for every flow — the named consumer here is the future credential prompt).
     */
    public val authRequiredServers: StateFlow<List<UnauthorizedServer>> =
        authRequiredFlow.asStateFlow()

    /**
     * True while the discovery loop is running — read-only, consult-not-throw-
     * through surface. Backed
     * directly by [discoveryJob]: [start]'s lock-acquisition-failure catch arm
     * writes `discoveryJob = null` on the launched coroutine's own thread
     * (not necessarily "before
     * returning" from [start] itself). [start]'s own `discoveryJob =
     * scope.launch { … }` assignment lands when `launch` returns on the
     * CALLER's thread — ordinary on the IO pool, and DETERMINISTIC under the
     * `UnconfinedTestDispatcher` the tests use, where the
     * launched body runs inline to its first suspension before `launch`
     * returns. A fast failure completing before that return therefore leaves
     * [discoveryJob] holding a COMPLETED `Job`, not `null`, for a window this
     * property does not need to care about: `Job.isActive` reads `false` on a
     * completed job exactly as it does on a `null` receiver
     * (`discoveryJob?.isActive == true`), so this still reads `false`
     * immediately after that failure class, and a subsequent [stopAndJoin]
     * cancels-and-joins the completed job harmlessly. The tests
     * are evidence of that robustness, not of the field holding
     * `null`. For a receive-loop exception, [discoveryJob] is now
     * nulled AFTER the teardown's terminal write
     * — so this keeps reading `true` for the WHOLE span the dying
     * session's `NonCancellable` `finally` is still running, and only flips
     * `false` once that session's terminal [ScanStatus] has actually landed.
     * That ordering is load-bearing: a caller that saw `false` too early could
     * admit a SECOND [start] into the gap, whose live `Scanning` the dying
     * session's own terminal write would then bump over — see the teardown
     * terminal's own comment for the full walk. [NetworkBrowseSession]'s
     * worker consults this on every wake (in place of a locally latched flag)
     * so a lock failure that died silently inside [start]'s own coroutine is
     * discoverable without [start] having to throw through a caller that
     * cannot catch across a `launch` boundary.
     */
    public val isRunning: Boolean get() = discoveryJob?.isActive == true

    /**
     * Acquires the WiFi multicast lock and starts the SSDP discovery loop.
     * Idempotent — calling [start] while a loop is already running is a no-op.
     * The guard is backed by [discoveryJob]: if the job is non-null and still
     * active, the call returns immediately without launching a second coroutine.
     *
     * **ScanStatus totality:** every [start] lifecycle
     * ends in exactly one terminal [ScanStatus]:
     * - Multicast-lock acquisition failure → [ScanStatus.Failed] ("Multicast unavailable")
     *   — no receive loop is launched, no lock is held.
     * - Exception thrown inside the receive loop → [ScanStatus.Failed] ("Network error")
     *   after the NonCancellable teardown (lock released, expiry timers cancelled).
     * - Graceful cancellation (scope teardown) → [ScanStatus.Idle] carrying the last
     *   COMPLETED scan's timestamp (null if none completed )
     *   — the ONLY failure-free path to Idle besides successful scan-window
     *   closure.
     * A failure never masquerades as [ScanStatus.Idle].
     *
     * **"Exactly one terminal" covers the WHOLE lock-held span.**
     * Otherwise
     * [pruneExpiredDeadlines]'s `devicesMutex.withLock` — the SOLE
     * suspension/cancellation point ahead of the receive loop's own
     * `try`/`finally` — could observe a cancellation that escapes the launched
     * coroutine before that `finally` was ever entered: no terminal would land at
     * all, and [_scanStatus] would be left resting at this attempt's own synchronous
     * `Scanning`, a hole in "exactly one terminal".
     * ([maybeRebuildSsdpClientForInterface] runs in the same span but is a
     * non-`suspend` body — it observes no cancellation of its own; it sits inside
     * the `try` only for throw-coverage, since a rebuild can throw.) Both calls
     * run inside the same `try` the receive loop's `collect` sits in (see
     * this class's own "Teardown invariant" KDoc, which already words the same
     * guarantee as holding for the whole lock-held span), so a cancellation
     * observed at the prune's `withLock` reaches the same `NonCancellable`
     * `finally` as a cancellation observed inside `collect` — the totality
     * contract above spans the full [start] lifecycle, not merely
     * the receive loop's own body.
     *
     * **Scanning-first :**
     * [_scanStatus] is bumped to
     * [ScanStatus.Scanning] SYNCHRONOUSLY, in this same guarded block, BEFORE
     * the coroutine below is even launched — not left to the coroutine's own
     * first write. A scan attempt is therefore in flight, and the Streaming
     * tab's Scan button disabled, from the moment [start] is called through
     * the whole reply window, including the multicast-lock wait itself. Two
     * silences this closes together: (a) a REPEAT lock failure with an
     * identical reason string is a real `Scanning → Failed` transition —
     * without the intervening `Scanning`, two equal [ScanStatus.Failed] values
     * back to back are the same `data class` instance as far as
     * `MutableStateFlow` is concerned, and the second tap's retry produces no
     * emission the collector ever sees; (b) with the button disabled for the
     * WHOLE lock wait (not just from the loop's own opening burst), no second
     * tap can land on [rescan]'s stricter live-socket guard while the socket
     * is not yet open — the button's own `enabled` predicate covers the
     * gap a second tap could otherwise slip through.
     *
     * Production caller: `NetworkBrowseSession` on first-consumer session
     * acquisition. Paired with [stopAndJoin] on
     * last-consumer release. Restartable: a completed or stopped loop may be
     * started again — [SsdpClient.responses] is a cold flow and re-arms on
     * re-collection.
     */
    public fun start() {
        if (discoveryJob?.isActive == true) return
        // Synchronous Scanning admission, in the SAME guarded block
        // that assigns discoveryJob below — see this function's own KDoc,
        // "Scanning-first". Bumped through [bumpAndWrite] like every other
        // admission: this mints the epoch the sibling
        // launched below is handed as `mine`, so the sibling's own capture
        // (kept, next statement) is parity with [rescan]'s, not this
        // attempt's FIRST mint — see [scanEpoch]'s KDoc for why a bump here
        // is belt against this attempt alone and load-bearing against a
        // stray PRIOR attempt's sibling.
        bumpAndWrite { ScanStatus.Scanning }
        discoveryJob = scope.launch {
            // Acquisition failure is a start-failure — surface Failed, hold nothing.
            try {
                lockProvider.acquire()
            } catch (e: Exception) {
                Log.w(TAG, "NetworkDiscoveryManager: multicast lock acquisition failed — ${e.message}")
                // This write bumps its own epoch too — belt,
                // not load-bearing on its own AGAINST THIS ATTEMPT (no sibling has
                // been launched for this attempt yet), but a bump costs nothing,
                // and it keeps this write inside the SAME discipline as every
                // other terminal — see [scanEpoch]'s KDoc: a terminal owns the
                // newest epoch because it BUMPS, not because of any join, and for
                // the cross-session corollary this bump also closes (scoped there
                // to the STATUS-write leg).
                bumpAndWrite { ScanStatus.Failed("Multicast unavailable: ${e.message}") }
                discoveryJob = null
                return@launch
            }
            // Description fetches run as supervised children of this receive
            // loop — a fetch failure never kills the loop, and loop teardown
            // (cancellation or completion) cancels every in-flight fetch via the
            // fetchScope.cancel() in the finally below. Declared ahead of the try
            // (not inside it) because the finally needs it regardless of which
            // arm of the try this attempt falls through.
            val fetchScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext.job))
            // A receive-loop exception is recorded and re-raised as Failed AFTER the
            // NonCancellable teardown; graceful cancellation (loopFailure == null) keeps
            // the Idle(teardown) transition. Idle is never reached through a failure.
            var loopFailure: Throwable? = null
            try {
                // The interface rebuild and the deadline prune run INSIDE this try, ahead of the receive loop's own
                // collect, in this order: rebuild, prune, second Scanning bump, scan-window sibling launch.
                // [pruneExpiredDeadlines] is `devicesMutex.withLock { … }`, a genuine cancellation point on its
                // CONTENDED slow path (a `mergeDevice` / `removeDevice` / `refreshRetainedDeadline` body from a
                // prior session's dying fetch child or expiry job holding the mutex). Ahead of this try/finally,
                // a [stopAndJoin] cancel observed there would escape the launched body: no finally, the multicast
                // lock left HELD (bounded only by [AndroidMulticastLockProvider]'s `setReferenceCounted(false)`
                // idempotency to the next session's teardown), no terminal written, [_scanStatus] resting at this
                // attempt's own synchronous `Scanning` with the Scan button disabled until the NEXT [start].
                // Inside it, the same cancellation is caught by the `CancellationException` arm below, which
                // rethrows into the NonCancellable finally: the lock is released and the graceful `Idle` terminal
                // lands. The rebuild re-resolves the Wi-Fi interface and rebuilds the SsdpClient if it changed,
                // BEFORE the receive loop joins the multicast group; it is a no-op when no resolver/factory is
                // wired (test-factory posture).
                maybeRebuildSsdpClientForInterface()
                // Ghost-server bound: drop retained devices
                // whose wall-clock advertisement deadline elapsed while no
                // session was running. Runs before Scanning so the session
                // opens on a list already bounded by the protocol's own
                // promise (devices still within deadline are retained — no
                // empty flash).
                pruneExpiredDeadlines(trigger = "session start")
                // Bump-and-write as one step — see [scanEpoch]. The minted epoch is captured HERE, on the
                // admitting thread, before the sibling below is launched — not re-read inside the sibling's own
                // body one dispatch later. This sibling is refused by [closeWindowIfCurrent]'s epoch compare on
                // EVERY path, cancelled or not, suspended or not; the cancellation checkpoint inside
                // [advanceScanWindow] retires nothing on its own — a [rescan] replace that cancels it after its
                // LAST poll (inside [pruneExpiredDeadlines]'s uncontended, non-suspending mutex fast path) is
                // caught by no suspension at all, and it still reaches [closeWindowIfCurrent] refused, because
                // [rescan] BUMPS before it cancels. The capture on THIS path is parity, not load-bearing: the
                // sibling's body first runs before any LATER bump can interpose, because [discoveryJob] is nulled
                // only AFTER a terminal write (see the teardown's own comment), so this [start] call cannot even
                // be ADMITTED while a prior session's terminal is still pending.
                // This write is a NO-OP re-write — [start]'s own guarded block above already bumped [_scanStatus]
                // to Scanning synchronously, before this coroutine was launched. It stays, unconditionally,
                // because the epoch shape still needs a `mine` captured HERE, at THIS sibling's own launch
                // site, handed into it as a closed-over local — see [scanEpoch]'s KDoc, "capturing on the
                // admitting thread". Dropping this call would leave the scan-window sibling below with no epoch
                // of its own to compare against in [closeWindowIfCurrent].
                val mine = bumpAndWrite { ScanStatus.Scanning }
                // Cancel any prior scan-window sibling before launching a new one.
                // No join — a predecessor's write, however far it gets, is
                // refused by [closeWindowIfCurrent] once this attempt's epoch is
                // current.
                scanWindowJob?.cancel()
                scanWindowJob = launch {
                    advanceScanWindow()
                    pruneExpiredDeadlines(trigger = "scan-window close")
                    closeWindowIfCurrent(mine, closedAt = now())
                }
                ssdpClient.responses.collect { event ->
                    processEvent(event, fetchScope)
                }
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                throw e // graceful teardown — finally still runs (Idle path).
            } catch (e: Exception) {
                loopFailure = e
            } finally {
                withContext(NonCancellable) {
                    // In-flight description fetches die with the loop; without
                    // this the SupervisorJob would also keep the loop job from ever
                    // completing on the natural-completion path.
                    fetchScope.cancel()
                    // A fetch coroutine
                    // cancelled by the cascade above BEFORE its body ever dispatched
                    // never runs its own finally, so its LOCATION claim would leak
                    // in the dedup set FOREVER — that server silently undiscoverable
                    // for the process lifetime (charter.§I.1 violation). This finally
                    // is NonCancellable and therefore immune to the same race: clear
                    // both the dedup set and the TTL stamps wholesale — the next
                    // session's re-announce simply re-admits every device.
                    inFlightFetchLocations.clear()
                    fetchStamps.clear()
                    expiryJobs.values.forEach { it.cancel() }
                    expiryJobs.clear()
                    // Cancel AND JOIN the pending window sibling before the socket
                    // closes — SOCKET-CLOSE ORDERING ALONE,
                    // not the status-write race, which
                    // scanEpoch settles: a sibling mid-burst would
                    // otherwise have the socket closed under it and race its own
                    // "Socket closed" Failed against the loop's true cause. The
                    // sibling never blocks on this join: its burst delays and its
                    // window delay are cancellation points, and a joined sibling
                    // finishes in milliseconds.
                    //
                    // A
                    // cancellation observed while this attempt was still inside
                    // [maybeRebuildSsdpClientForInterface] or the [pruneExpiredDeadlines]
                    // call ahead of [scanWindowJob]'s own assignment above reaches
                    // this finally with [scanWindowJob] still holding whatever it
                    // held BEFORE this [start] call — `null` on a fresh manager, or
                    // a completed job left over from a prior session (no session
                    // ever nulls this field; it is only cancelled-and-replaced).
                    // `?.cancelAndJoin()` on a `null` receiver is a no-op; on an
                    // already-completed `Job` it returns without suspending. Either
                    // way this join tolerates the escape correctly — no NPE, no
                    // indefinite suspension.
                    scanWindowJob?.cancelAndJoin()
                    // The same
                    // early cancellation reaches here before [ssdpClient.responses]
                    // was ever collected — [SsdpClient]'s backing `socket` field is
                    // still `null` (it is assigned only inside the flow's own
                    // collection body). [SsdpClient.close] sets its `closed` flag
                    // and then `runCatching { socket?.close() }` — a null-tolerant,
                    // exception-swallowing close — so closing a client whose socket
                    // never opened is a correctly-absorbed no-op, not a crash.
                    ssdpClient.close()
                    runCatching { lockProvider.release() }
                    // The join just above retires only a sibling that
                    // was ALREADY assigned to [scanWindowJob] at the moment it read
                    // the field — not one admitted afterward (a rescan tap
                    // reentrant on this very teardown, e.g. from inside
                    // [SsdpClient.close]). That later sibling captures its OWN
                    // epoch at ADMISSION rather than re-reading [scanEpoch] on its
                    // own later IO dispatch, so it can never adopt an epoch this
                    // terminal has not bumped to yet. Bump-and-write as one
                    // step — this terminal owns the newest epoch because it BUMPS,
                    // not because the join has retired every possible sibling (see
                    // [scanEpoch]'s KDoc).
                    //
                    // [discoveryJob] is nulled AFTER
                    // this terminal writes, not before.
                    // A null written EARLY lets [start]'s own
                    // `discoveryJob?.isActive == true` guard, [stopAndJoin]'s field
                    // read, and [isRunning] all read "not running" while this dying
                    // session's terminal is still pending. Read that way, a worker
                    // restart in the gap (already-in-flight release/acquire churn,
                    // or a Scan-tap `wake()`) can admit a SECOND session whose
                    // live `Scanning` this terminal's unconditional bump then writes
                    // over with a `Failed` that names a cause already gone stale —
                    // and refuses session 2's own window close, since the epoch this
                    // terminal bumps to is now the newest. Nulling AFTER the write
                    // closes the gap for the LOOP-FAILURE class:
                    // [start]'s guard, [stopAndJoin]'s
                    // read, and [isRunning] all see "running" until this session has
                    // spoken its last word, so a second [start] cannot be admitted
                    // into the window where a stray terminal could bump over it —
                    // this holds because [loopFailure] propagated as an ordinary
                    // exception, which never touches [discoveryJob]'s `Job.isActive`
                    // state, so the reorder alone is what keeps the guard reading
                    // "running". On the GRACEFUL class (a [stopAndJoin] or scope
                    // cancellation) the ordering above is not what does the
                    // refusing: `job.cancel()` moves [discoveryJob] to Cancelling
                    // the instant it is called, so `Job.isActive` reads `false` —
                    // and therefore so does [isRunning] and `discoveryJob?.isActive
                    // == true` — for the WHOLE span of this `finally`, reorder or
                    // not. What refuses a second [start] there is worker
                    // serialisation: [stopAndJoin]'s only production caller
                    // (`NetworkBrowseSession`'s worker) is itself the coroutine
                    // parked in `job.join()` until this `finally` completes, so no
                    // second [start] call is even ATTEMPTED from that caller until
                    // teardown has already finished.
                    // [rescanWindowOpen] is indifferent to this reorder: for the
                    // whole span of this `finally`, [discoveryJob] reads active and
                    // [SsdpClient.hasLiveSocket] already reads false (closed two
                    // statements above) — the same fact [rescanWindowOpen] read
                    // before this reorder, from the other arm of its `||`.
                    if (loopFailure != null) {
                        bumpAndWrite { ScanStatus.Failed("Network error: ${loopFailure.message}") }
                        Log.w(TAG, "NetworkDiscoveryManager: SSDP loop failed — ${loopFailure.message}; lock released.")
                    } else {
                        // Teardown stamp: a graceful stop is
                        // NOT a completed scan. Rest at the last COMPLETED window's
                        // timestamp (null if none) rather than stamping now(), which
                        // would make a torn-down mid-flight window masquerade as a
                        // finished scan on the next session's "No servers found" copy.
                        // The lambda below is evaluated INSIDE statusLock, so
                        // this read of lastCompletedScanAtMs cannot race a concurrent
                        // sibling's closeWindowIfCurrent write to the same field.
                        //
                        // A
                        // cancellation observed ahead of [scanWindowJob]'s assignment
                        // (inside the rebuild or the prune) reaches this arm with no
                        // scan window ever having opened THIS session.
                        // [lastCompletedScanAtMs] is untouched by this attempt — it
                        // still holds whatever the last PRIOR session's window
                        // stamped (or `null` if none ever completed) — so this write
                        // correctly rests at that unchanged stamp rather than
                        // fabricating a completion for a window this attempt never
                        // opened; identical in shape to the pre-existing
                        // "graceful cancellation before any completed window" case.
                        bumpAndWrite { ScanStatus.Idle(lastScanAt = lastCompletedScanAtMs) }
                        Log.d(TAG, "NetworkDiscoveryManager: SSDP loop torn down, multicast lock released.")
                    }
                    // Nulled here, after BOTH
                    // terminal arms above have written — see the comment ahead of
                    // the `if` for why the ordering itself is the cure.
                    discoveryJob = null
                }
            }
        }
    }

    /**
     * Triggers a new SSDP M-SEARCH pass. Rate-limited — calls within 5000 ms of the
     * last admitted rescan are silently dropped (defence-in-depth on top of
     * UI Scan-button disable while [ScanStatus.Scanning]).
     *
     * **Race safety:** rescan responses are fed through the same [SsdpClient.responses]
     * Flow that the passive collection loop uses; every mutation of
     * [_discoveredDevices] ([mergeDevice] / [removeDevice] /
     * [pruneExpiredDeadlines]) is serialised under [devicesMutex].
     *
     * **Rapid-rescan cancellation, settled by [scanEpoch]:** if a
     * previous scan-window sibling is still running, it is cancelled (no join) and
     * a fresh one is launched under a freshly-bumped epoch. Whatever the cancelled
     * predecessor still manages to write, it writes through [closeWindowIfCurrent]
     * under its OWN (now-stale) epoch and is refused — the Idle timestamp only
     * ever reflects the newest admitted window's close time. [rescan] itself stays
     * non-suspending throughout — its synchronous `Scanning` write is a contract.
     *
     * **A search that never left the device is a failed scan:**
     * [SsdpClient.sendMSearchNow] throws when no socket is live or when every
     * copy of the burst failed to send, so the `Failed` arm below is reachable —
     * otherwise a swallowed failure would let a rescan whose
     * datagram never left the device run its window and stamp a completion.
     *
     * **A tap outside a live loop is not a failed scan:** see [rescanWindowOpen] for
     * the three windows a tap can land in and why only two of them are visible to
     * this synchronous check — the third is caught by the sibling's own
     * re-read of the SAME predicate, not here. The audible failure
     * is the send that FAILED on a live socket, not a tap that arrived
     * between sessions.
     */
    public fun rescan() {
        val currentTime = now()
        if (lastRescanElapsedMs >= 0 && (currentTime - lastRescanElapsedMs) < RESCAN_RATE_LIMIT_MS) {
            Log.d(TAG, "NetworkDiscoveryManager: rescan rate-limited (${currentTime - lastRescanElapsedMs}ms since last)")
            return
        }
        if (!rescanWindowOpen()) {
            Log.d(TAG, "NetworkDiscoveryManager: rescan dropped — discovery loop stopping or its socket not open (session starting, stopping, or not running)")
            return
        }
        lastRescanElapsedMs = currentTime
        // Bump-and-write as one step, after both drop checks above — see
        // [scanEpoch]. The minted epoch is captured HERE, on the
        // admitting thread, before the sibling below is even launched — not
        // re-read inside the sibling's own body one dispatch later.
        val mine = bumpAndWrite { ScanStatus.Scanning }
        // Cancel the prior scan-window sibling before launching a new one — no
        // join: whatever it still writes, it writes stale.
        scanWindowJob?.cancel()
        scanWindowJob = scope.launch {
            // Re-read [rescanWindowOpen] — the SAME predicate
            // rescan() just read synchronously — as this sibling's first act. It
            // can have gone stale by the time THIS coroutine is actually
            // dispatched — an IO-thread-pool DISPATCH DELAY (this sibling and
            // the teardown it may be racing both run on the manager's scope,
            // `Dispatchers.IO`, never Main) spanning the whole teardown (cancel,
            // receive unwind, sibling join, close, terminal write), which needs
            // only seconds (the receive timeout alone is 2 s), admits this
            // sibling on a fact the teardown has since overtaken. A graceful
            // stop is caught by the teardown's join or by the job arm of this
            // SAME predicate instead (`discoveryJob?.isActive` flips
            // synchronously on `cancel()`) — the gap above belongs to a
            // LOOP-FAILURE teardown alone, where the exception is swallowed
            // inside the receive loop's own body and `isActive`/`hasLiveSocket`
            // both stay true until `close()` runs. With the
            // epoch now captured at ADMISSION (`mine`, bound above before this
            // sibling was even launched) rather than re-read here, this
            // re-read carries TWO roles, not one. It is a TRANSIENT-CLEANLINESS
            // measure on the status write — it undoes the stale `Scanning` this
            // rescan() just wrote so the glass never shows `Scanning` with
            // nothing left to search for — but it is NOT what protects a
            // loop-failure terminal from being un-written: the epoch does that,
            // refusing this sibling's write in [writeIfCurrent] the moment any
            // later bump has landed, whether or not this re-read ever runs. It
            // is ALSO the sole SEND GATE: a
            // sibling holding a perfectly current, unsuperseded epoch can still
            // find the discovery job inactive or the socket already closed
            // underneath it — neither fact is gated by [scanEpoch] — and this
            // re-read is the only check standing between that sibling and an
            // unconditional [sendMSearchNow] attempt onto a torn-down
            // transport. No `Failed` is minted for a search never attempted.
            if (!rescanWindowOpen()) {
                // Note:
                // this stand-down un-writes a stale Scanning, but the tap
                // that admitted it already stamped [lastRescanElapsedMs] above,
                // BEFORE this sibling's own re-read could discover there was
                // nowhere to send to. A tap that accomplished nothing must not
                // leave a live rate-limit window behind it — the very retry tap
                // would otherwise be refused for up to
                // [RESCAN_RATE_LIMIT_MS] after a stand-down, a dead zone that
                // the rule "the tap always does something the listener
                // can see" does not carve out. Cleared through the SAME
                // epoch-gated step as the status un-write — see
                // [writeIfCurrent]'s `clearRateLimit` parameter — so a
                // stand-down superseded by a fresher, already-admitted rescan
                // never clobbers THAT rescan's own valid rate-limit stamp.
                writeIfCurrent(mine, clearRateLimit = true) { ScanStatus.Idle(lastScanAt = lastCompletedScanAtMs) }
                return@launch
            }
            try {
                ssdpClient.sendMSearchNow()
                Log.d(TAG, "NetworkDiscoveryManager: M-SEARCH sent, waiting ${SCAN_WINDOW_MS}ms for responses.")
            } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                // The burst spaces its copies with delay(): a sibling cancelled there
                // (replaced, or cancel-and-joined by a teardown) is not a failed
                // search. Rethrow so the catch below never writes a Failed for it —
                // this is idiom, not the guard against a STALE writer: scanEpoch
                // not the rethrow, is what keeps a replaced sibling
                // from writing Failed once it is no longer current.
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "NetworkDiscoveryManager: rescan failed — ${e.message}")
                writeIfCurrent(mine) { ScanStatus.Failed("Network error: ${e.message}") }
                return@launch
            }
            advanceScanWindow()
            pruneExpiredDeadlines(trigger = "rescan-window close")
            closeWindowIfCurrent(mine, closedAt = now())
            Log.d(TAG, "NetworkDiscoveryManager: rescan window closed.")
        }
    }

    /**
     * True while a manual rescan has somewhere to send to.
     * Read TWICE for the SAME question through
     * the SAME predicate: synchronously by [rescan] (before it admits a new
     * attempt) and again as the scan-window sibling's first act (the sibling's
     * own re-read may find the fact this function reads has gone stale in the
     * gap — see [rescan]'s epoch-guarded sibling body).
     *
     * A tap can land in three windows the Scan button's session does not
     * distinguish: session start ([start] assigns [discoveryJob] at once, but
     * the socket opens only inside the receive loop after the lock, the
     * re-resolve and the prune — the loop's own opening burst is that search);
     * session stop ([stopAndJoin] has cancelled the loop, but the blocking
     * receive keeps the socket open for up to its timeout — a burst sent then is
     * collected by nobody); and no loop at all (torn down, or its start failed —
     * that start already showed its own `Failed`). [SsdpClient.hasLiveSocket]
     * alone settles all three for the production client: the receive loop's
     * `finally` is the SAME teardown that both nulls [discoveryJob] and closes
     * the socket (`SsdpClient` mirrors the `GdmClient` C3 shape — the socket
     * field is cleared in that `finally`), so a null/inactive [discoveryJob]
     * and a closed socket are the same fact on the real client, never two facts
     * to reconcile. No second, stricter conjunct is read:
     * `discoveryJob?.isActive == true` would refuse a null [discoveryJob]
     * outright — load-bearing against nothing in
     * production and a false refusal against a test double whose socket reads
     * live without ever going through [start].
     * The predicate is exactly [rescan]'s original synchronous check
     * (`loop != null && !loop.isActive`, `||`'d against `!hasLiveSocket`), read
     * twice through one name instead of twice through two different shapes.
     *
     * **By design, synchronous from this predicate to the send:**
     * [rescan]'s sibling reads this SAME predicate
     * and, finding it open, falls straight through to [SsdpClient.sendMSearchNow]
     * with no intervening suspension — unlike [start]'s own sibling, which
     * never sends at all (its send is the receive loop's own opening burst,
     * gated by the lock acquisition and interface re-resolve ahead of it, not
     * by this predicate).
     */
    private fun rescanWindowOpen(): Boolean {
        val loop = discoveryJob
        return !(loop != null && !loop.isActive) && ssdpClient.hasLiveSocket
    }

    /**
     * Gracefully stops the SSDP discovery loop and suspends until teardown has
     * completed.
     *
     * Cancels the receive-loop job (and any pending scan-window sibling) and
     * joins it: on return, the NonCancellable `finally` has run — expiry timers
     * cancelled, [SsdpClient.close] called, multicast lock released, and
     * [scanStatus] resting at [ScanStatus.Idle] carrying the timestamp of the
     * last COMPLETED scan window (null if none completed — a teardown that
     * interrupts an open window does not stamp a completion time).
     * This is the graceful-cancellation path of the
     * totality contract; a stop is never a failure. Idempotent — a no-op when
     * no loop is running.
     *
     * Called by `NetworkBrowseSession` when the last UI consumer releases its
     * session. The session controller serialises [start]/[stopAndJoin] on a
     * single worker coroutine, so a subsequent [start] never overlaps a
     * still-tearing-down loop.
     */
    public suspend fun stopAndJoin() {
        val job = discoveryJob ?: return
        // Cancel a rescan-window sibling too: it is launched on [scope] (not as a
        // child of the receive-loop job), so job.cancel() alone would strand it.
        // JOIN it as well (house idiom — LesserWitnessController.cancelFlicker) —
        // SOCKET-CLOSE ORDERING ALONE: the status write itself is settled
        // by [scanEpoch] regardless, but this join keeps the sibling from sending
        // (or still being mid-burst) against a socket [job]'s own teardown is about
        // to close underneath it.
        scanWindowJob?.cancelAndJoin()
        job.cancel()
        job.join()
    }

    /**
     * Bumps [scanEpoch] and writes [status]'s result to [_scanStatus] as ONE
     * step under [statusLock] (see [scanEpoch]'s KDoc for the
     * discipline this closes). [status] is a lambda, evaluated INSIDE the
     * monitor: the teardown terminal that constructs
     * `ScanStatus.Idle(lastScanAt = lastCompletedScanAtMs)` therefore reads
     * that field under the SAME lock a concurrent [closeWindowIfCurrent] write
     * to it is made under, rather than evaluating the argument before
     * acquiring the lock and risking a sibling's window closing in the gap.
     * Every site that admits a NEW attempt superseding whatever came before —
     * [start]'s and [rescan]'s `Scanning` admissions, and both receive-loop
     * teardown terminals — calls this instead of bumping and writing as two
     * separate statements. Nothing evaluated inside [status] may suspend,
     * block, or take another lock — every call site is a pure `ScanStatus`
     * construction with no I/O or coroutine call.
     *
     * **Returns the epoch it minted.** [start] and [rescan] both
     * capture this return value on the ADMITTING thread — BEFORE their own
     * scan-window sibling is launched — and pass it into that sibling as a
     * closed-over local, rather than letting the sibling re-read [scanEpoch]
     * on its own, later IO dispatch. A sibling that re-reads instead of
     * capturing can be assigned after a LATER call to this function has
     * already bumped past it (a rescan tap reentrant on a loop-failure
     * teardown, landing between the teardown's own `scanWindowJob?.
     * cancelAndJoin()` read and its own terminal bump — see the teardown
     * terminal's comment) and would then adopt that later bump's epoch,
     * defeating [writeIfCurrent]'s refusal entirely. Capturing the return
     * value closes that gap: the sibling's identity is fixed at admission,
     * not at dispatch.
     */
    private inline fun bumpAndWrite(status: () -> ScanStatus): Long {
        synchronized(statusLock) {
            val minted = scanEpoch.incrementAndGet()
            _scanStatus.value = status()
            return minted
        }
    }

    /**
     * Writes [transform]'s result to [_scanStatus] only while [scanEpoch] still
     * equals [mine] — the generation the calling sibling captured at its own
     * launch (see [scanEpoch]'s KDoc for the
     * discipline). The compare and the write happen as ONE step under
     * [statusLock] — not a `MutableStateFlow.update` CAS retry — so a sibling
     * superseded by a fresher [start] or [rescan] is refused structurally,
     * however far its own close-out has run. No caller of this function reads
     * a return value or sets a side effect from [transform]'s outcome;
     * a window's own close, which DOES have a side effect
     * ([lastCompletedScanAtMs]), calls [closeWindowIfCurrent] instead, which
     * folds that side effect inside the SAME monitor rather than deriving it
     * from a return value after the lock has released.
     */
    /**
     * @param clearRateLimit
     *   When `true`, clears
     *   [lastRescanElapsedMs] to "no admitted rescan" inside the SAME
     *   [statusLock] step as the epoch compare.
     *   [rescan] stamps the rate limiter at admission, BEFORE its own
     *   scan-window sibling can discover (on ITS first act,
     *   [rescanWindowOpen]'s re-read) that there was nowhere to send to — a
     *   stand-down. Left uncleared, that stamp leaves a dead zone: a
     *   tap that accomplished nothing still refuses the NEXT tap for up to
     *   [RESCAN_RATE_LIMIT_MS]. Because the clear happens inside the SAME
     *   epoch-gated step as the status write — not unconditionally — a
     *   stand-down superseded by a fresher, already-admitted rescan (which
     *   owns its own valid, later rate-limit stamp) can never clobber that
     *   fresher stamp: the reset lands only while [mine] is still current.
     *   Passed `true` ONLY at the stand-down site inside [rescan]'s
     *   sibling — every other caller has no rate limiter to clear and leaves
     *   this at its default.
     */
    private inline fun writeIfCurrent(
        mine: Long,
        clearRateLimit: Boolean = false,
        transform: (ScanStatus) -> ScanStatus,
    ) {
        synchronized(statusLock) {
            if (scanEpoch.get() != mine) return
            if (clearRateLimit) lastRescanElapsedMs = -1L
            val current = _scanStatus.value
            val next = transform(current)
            if (next === current) return
            _scanStatus.value = next
        }
    }

    /**
     * Closes this sibling's window if it is still current: `Scanning → Idle`
     * and the [lastCompletedScanAtMs] completion stamp, one step (setting the stamp from a
     * caller-side `Boolean` return of [writeIfCurrent],
     * AFTER [statusLock] had already been
     * released, so two siblings with different epochs could each be current
     * at their own acquire and then stamp in either real-time order on the IO
     * pool, regressing the timestamp). By construction: the stamp and the
     * status write are one step under [statusLock]; no JVM pin exists for the
     * interleave it closes — the regression needs a preemption between lock
     * release and the stamp that is not reachable on the single-threaded test
     * dispatcher, and no seam is added here to manufacture one.
     *
     * Called by both window-close siblings — [start]'s receive-loop
     * scan-window sibling and [rescan]'s.
     */
    private fun closeWindowIfCurrent(mine: Long, closedAt: Long) = synchronized(statusLock) {
        if (scanEpoch.get() != mine) return@synchronized
        if (_scanStatus.value is ScanStatus.Scanning) {
            _scanStatus.value = ScanStatus.Idle(lastScanAt = closedAt)
            lastCompletedScanAtMs = closedAt
        }
    }

    /**
     * Re-resolves the Wi-Fi interface and, if it differs (by name) from the one
     * [ssdpClient] is currently bound to, rebuilds [ssdpClient] via
     * [ssdpClientFactory] with the fresh interface. Called at the top of
     * each discovery [start], BEFORE the receive loop joins the multicast group.
     *
     * No-op when [wifiInterfaceResolver] or [ssdpClientFactory] is null (the
     * test-factory posture — the injected client is used as-is). No live socket
     * is mutated in place: the prior loop's NonCancellable teardown already
     * closed the old client, and the [NetworkBrowseSession] worker serialises
     * this [start] strictly after that teardown completes, so this only
     * reassigns a field and the fresh client opens its own socket on first
     * collection. Comparison is by interface NAME AND ifIndex:
     * name alone is correct for "same adapter, new subnet" (multicast
     * membership is interface-scoped, and a fresh MulticastSocket opens every
     * start() anyway), but misses a same-name/different-ifIndex re-enumeration
     * (radio reset on a fast BSSID roam), which would otherwise leave a stale
     * [NetworkInterface] baked into the live [SsdpClient]. A false-positive
     * rebuild is harmless (it only constructs an unopened [SsdpClient]), so the
     * comparison is biased toward rebuilding. [boundWifiInterface] is updated
     * unconditionally — even on the no-rebuild path — so a later genuine
     * rebuild always diffs against the truly-latest resolved object, never a
     * stale cached one. IPv4-only selection is owned by
     * [DefaultWifiInterfaceResolver]'s site-local IPv4 filter, so a re-resolve
     * never binds an IPv6 link-local interface.
     */
    private fun maybeRebuildSsdpClientForInterface() {
        val resolver = wifiInterfaceResolver ?: return
        val factory = ssdpClientFactory ?: return
        val fresh = resolver.resolveWifiInterface()
        val bound = boundWifiInterface
        if (interfaceIdentityChanged(fresh.toIdentity(), bound.toIdentity())) {
            Log.i(
                TAG,
                "NetworkDiscoveryManager: Wi-Fi interface changed " +
                    "(${bound?.let { "${it.name}#${it.index}" } ?: "none"} -> " +
                    "${fresh?.let { "${it.name}#${it.index}" } ?: "none"}); rebuilding SsdpClient.",
            )
            ssdpClient = factory(fresh)
        }
        boundWifiInterface = fresh
    }

    /**
     * Advances the scan window: suspends until REAL elapsed time exceeds
     * [SCAN_WINDOW_MS].
     *
     * **Doze-aware deadline :**
     * a bare `delay(SCAN_WINDOW_MS)` is subject to Android Doze
     * suspension, which could hold [ScanStatus.Scanning] far beyond the real-time
     * SSDP MX window on devices that doze mid-scan. The window is therefore gated
     * on a [TimeSource]-monotonic deadline ([TimeSource.Monotonic] in production):
     * the loop polls in [SCAN_WINDOW_POLL_MS] steps and closes only when
     * `elapsedNow()` — REAL elapsed time — exceeds [SCAN_WINDOW_MS]. If Doze
     * suspends a poll `delay`, real time keeps advancing; the first poll after
     * Doze exit observes the expired deadline and closes the window immediately.
     * If the coroutine clock is suspended relative to real time (the inverse,
     * seen under virtual-time tests with a frozen manual [timeSource]), the loop
     * simply continues until real elapsed passes.
     *
     * Cancellation: the poll
     * `delay` is a cancellation point, so scope teardown and sibling
     * cancellation propagate.
     */
    private suspend fun advanceScanWindow() {
        val windowStart = timeSource.markNow()
        while (windowStart.elapsedNow() < SCAN_WINDOW_MS.milliseconds) {
            delay(SCAN_WINDOW_POLL_MS)
        }
    }

    private suspend fun processEvent(event: SsdpEvent, fetchScope: CoroutineScope) {
        when (event) {
            is SsdpEvent.Discovered -> processDiscovered(event.response, fetchScope)
            is SsdpEvent.Departed -> removeDevice(event.usn)
        }
    }

    /**
     * Non-blocking discovery admission. The description fetch is launched
     * as a supervised [fetchScope] child under [fetchGate], so the receive-loop
     * collector NEVER parks on a fetch — an ssdp:alive burst against a dead
     * LOCATION would head-of-line-block byebye processing for up to one
     * fetch timeout per datagram. Per-LOCATION dedup and the short-TTL
     * [fetchStamps] cache collapse the burst; see the field KDocs.
     */
    private fun processDiscovered(response: SsdpResponse, fetchScope: CoroutineScope) {
        val location = response.location
        if (!inFlightFetchLocations.add(location)) return
        fetchScope.launch {
            try {
                val stamp = fetchStamps[location]
                if (stamp != null && fetchElapsedMs() - stamp.atMs < DESCRIPTION_FETCH_CACHE_TTL_MS) {
                    // Failure-cached: skip.
                    if (!stamp.succeeded) return@launch
                    // Success-cached and still retained: the re-announce refreshes
                    // the advertisement deadline without a refetch.
                    if (refreshRetainedDeadline(response)) return@launch
                    // Success-cached but departed since (byebye) — refetch below.
                }
                val succeeded = fetchGate.withPermit { fetchAndMerge(response) }
                fetchStamps[location] = FetchStamp(atMs = fetchElapsedMs(), succeeded = succeeded)
            } finally {
                // A cancelled fetch writes no stamp (the attempt proved nothing)
                // but always clears its in-flight claim.
                inFlightFetchLocations.remove(location)
            }
        }
    }

    /**
     * Fetches and merges one device description. Returns `true` when a device
     * was validated and merged, `false` on the discard path (fetch returned null).
     */
    private suspend fun fetchAndMerge(response: SsdpResponse): Boolean {
        val device = fetcher.fetch(usn = response.usn, location = response.location) ?: return false

        // Cross-session deadline stamp (removal mechanism 3):
        // every merged record carries a wall-clock expiry deadline. When the server
        // omits CACHE-CONTROL, the documented [DEADLINE_DEFAULT_MAX_AGE_S] applies —
        // the deadline is the ghost-server bound and must always exist, unlike the
        // in-session timer below which only honours an EXPLICIT advertisement.
        val maxAge = response.maxAgeSeconds
        val deadlineAgeS = (maxAge ?: DEADLINE_DEFAULT_MAX_AGE_S).toLong()
        mergeDevice(device.copy(expiresAtEpochMs = wallNow() + deadlineAgeS * 1000L))

        // Schedule / refresh the per-device IN-SESSION expiry timer.
        // Only schedule when max-age is explicitly advertised. Servers that omit
        // CACHE-CONTROL are not aged out in-session — they are removed via
        // ssdp:byebye, or across sessions by the deadline prune above. This matches
        // the UPnP 1.1 §1.2 spirit: max-age is the server's declared lifetime;
        // absence means the server has not declared one.
        if (maxAge != null) scheduleExpiry(device.uuid, maxAge)
        return true
    }

    /**
     * Refreshes the retained record for a fetch-cache-hit re-announce:
     * new advertisement deadline, and a rescheduled in-session expiry timer when
     * max-age is explicit — exactly what a full refetch-and-merge would have
     * done, minus the HTTP round-trip for a description that cannot have
     * meaningfully changed inside the TTL. Matches by canonical UUID derived
     * from the USN (same derivation as [removeDevice]) or by LOCATION.
     *
     * @return `true` when a retained device was refreshed; `false` when no
     *   retained device matches (caller falls back to a fresh fetch).
     */
    private suspend fun refreshRetainedDeadline(response: SsdpResponse): Boolean {
        val maxAge = response.maxAgeSeconds
        val deadlineAgeS = (maxAge ?: DEADLINE_DEFAULT_MAX_AGE_S).toLong()
        val uuidKey = response.usn.removePrefix("uuid:").substringBefore("::")
        var refreshedUdn: String? = null
        devicesMutex.withLock {
            val current = _discoveredDevices.value
            val idx = current.indexOfFirst { it.uuid == uuidKey || it.location == response.location }
            if (idx < 0) return false
            val refreshed = current[idx].copy(expiresAtEpochMs = wallNow() + deadlineAgeS * 1000L)
            _discoveredDevices.value = current.toMutableList().also { it[idx] = refreshed }
            refreshedUdn = refreshed.uuid
        }
        val udn = refreshedUdn ?: return false
        if (maxAge != null) scheduleExpiry(udn, maxAge)
        return true
    }

    /**
     * (Re)schedules the per-device in-session expiry timer;
     * extracted so [fetchAndMerge] and [refreshRetainedDeadline] share one shape.
     */
    private fun scheduleExpiry(udn: String, maxAge: Int) {
        val ageMs = maxAge.toLong() * 1000L
        expiryJobs[udn]?.cancel()
        expiryJobs[udn] = scope.launch {
            delay(ageMs)
            Log.d(TAG, "NetworkDiscoveryManager: device $udn expired after ${ageMs}ms (max-age).")
            removeDevice(udn)
        }
    }

    /**
     * Removes every retained device whose wall-clock advertisement deadline
     * ([DiscoveredDevice.expiresAtEpochMs]) has passed, cancelling any pending
     * in-session expiry timer for the pruned records
     * (removal mechanism 3). Devices with a null deadline (never merged through
     * [processDiscovered] — not expected in production) are retained.
     *
     * Called on session [start] and at each scan-window close ([start]/[rescan]
     * siblings). Bounds cross-session staleness to the protocol's own promise
     * while preserving the retained-list UX between sessions.
     *
     * Serialised under [devicesMutex] with [mergeDevice]/[removeDevice]: the
     * scan-window sibling runs concurrently with the receive-loop collector,
     * and an unguarded prune could clobber a merge that refreshed a live
     * device's deadline between this function's read and its write.
     */
    private suspend fun pruneExpiredDeadlines(trigger: String) {
        devicesMutex.withLock {
            val nowEpochMs = wallNow()
            val current = _discoveredDevices.value
            val expired = current.filter { device ->
                val deadline = device.expiresAtEpochMs
                deadline != null && deadline <= nowEpochMs
            }
            if (expired.isEmpty()) return
            _discoveredDevices.value = current - expired.toSet()
            expired.forEach { device ->
                expiryJobs.remove(device.uuid)?.cancel()
                Log.d(
                    TAG,
                    "NetworkDiscoveryManager: pruned ${device.friendlyName} [${device.uuid}] — " +
                        "advertisement deadline elapsed ($trigger).",
                )
            }
        }
    }

    /**
     * Removes the device matching [usnOrUdn] from [_discoveredDevices].
     * The match is attempted first on the canonical UUID, then on the raw USN
     * (covers byebye where only the USN is available, not the normalized UUID).
     * Cancels and clears any pending expiry timer for the device.
     *
     * Serialised under [devicesMutex] (single-writer contract on
     * [_discoveredDevices]) — called from the receive-loop collector (byebye)
     * AND from per-device expiry-timer coroutines, which race the collector
     * and the scan-window prune without the lock.
     */
    private suspend fun removeDevice(usnOrUdn: String) {
        devicesMutex.withLock {
            val uuidKey = usnOrUdn.removePrefix("uuid:").substringBefore("::")
            val current = _discoveredDevices.value.toMutableList()
            val removedDirect = current.removeIf { it.uuid == usnOrUdn }
            if (!removedDirect) {
                current.removeIf { it.uuid == uuidKey }
            }
            _discoveredDevices.value = current
            // Cancel expiry job — key stored under canonical UUID.
            expiryJobs.remove(usnOrUdn)?.cancel()
            expiryJobs.remove(uuidKey)?.cancel()
            Log.d(TAG, "NetworkDiscoveryManager: device departed — $usnOrUdn")
        }
    }

    /**
     * Merges [device] into [_discoveredDevices] using UUID as the dedup key.
     * - If no entry with [DiscoveredDevice.uuid] exists: appends.
     * - If an entry already exists (re-announce): replaces it.
     *
     * Serialised under [devicesMutex] (single-writer contract on
     * [_discoveredDevices]): a merge computed against a pre-prune snapshot
     * must not land after the prune's write and resurrect pruned ghosts.
     */
    private suspend fun mergeDevice(device: DiscoveredDevice) {
        devicesMutex.withLock {
            val current = _discoveredDevices.value.toMutableList()
            val existing = current.indexOfFirst { it.uuid == device.uuid }
            if (existing >= 0) {
                current[existing] = device
            } else {
                current.add(device)
                Log.d(TAG, "NetworkDiscoveryManager: discovered ${device.friendlyName} [${device.uuid}]")
            }
            _discoveredDevices.value = current
        }
    }

    public companion object {
        private const val TAG = "NetworkDiscoveryManager"
        private const val RESCAN_RATE_LIMIT_MS = 5000L

        /**
         * Duration (ms) for which [ScanStatus.Scanning] is held after [start] or [rescan].
         * Equals MX=3s + 5s grace for late responses from slow devices such as BubbleUPnP
         * on Android (observed tail to 8s).
         */
        internal const val SCAN_WINDOW_MS = 8000L

        /**
         * Poll step (ms) for the Doze-aware scan-window deadline loop in
         * [advanceScanWindow]. Coarse enough to be
         * negligible work; fine enough that window closure lags real expiry by
         * at most half a second in the worst case.
         */
        internal const val SCAN_WINDOW_POLL_MS = 500L

        /**
         * Default advertisement lifetime (seconds) for the cross-session
         * wall-clock deadline when a server omits CACHE-CONTROL.
         * 1800 s is the UPnP 1.1 §1.2.2 conventional recommended
         * max-age; the in-session timers deliberately do NOT apply this
         * default (an undeclared lifetime schedules no timer) — the deadline
         * always does, because the cross-session ghost-server bound must be
         * total.
         */
        internal const val DEADLINE_DEFAULT_MAX_AGE_S = 1800

        /**
         * Cap on simultaneous description fetches. Small enough to be
         * gentle to the LAN; large enough that a multi-server home network
         * validates in one wave.
         */
        internal const val DESCRIPTION_FETCH_CONCURRENCY = 4

        /**
         * TTL for the per-LOCATION fetch-outcome cache. Sized to one
         * ssdp:alive announce cycle: long enough to absorb an 18-datagram burst
         * (and its repeats) against a dead LOCATION, short enough that a server
         * restarted on the same LOCATION is re-validated promptly.
         */
        internal const val DESCRIPTION_FETCH_CACHE_TTL_MS = 30_000L

        /**
         * Production factory — constructs a [NetworkDiscoveryManager] backed by
         * the Android WiFi multicast lock.
         *
         * Resolves the best WiFi-class [NetworkInterface] via
         * [DefaultWifiInterfaceResolver] and passes it to [SsdpClient] for
         * explicit multicast binding. Resolution is not one-shot:
         * each discovery start() re-resolves the interface and rebuilds the
         * [SsdpClient] whenever its identity (name or ifIndex) has changed
         * since the last bind. The chosen interface (or
         * "kernel-default" when none is found) is logged at INFO.
         *
         * @param scope CoroutineScope (production: `NetworkApplicationModule.appScope`).
         * @param wifiManager Android [WifiManager] for multicast lock creation.
         */
        public fun create(
            scope: CoroutineScope,
            wifiManager: WifiManager,
        ): NetworkDiscoveryManager = createWithResolver(
            scope = scope,
            wifiManager = wifiManager,
            wifiInterfaceResolver = DefaultWifiInterfaceResolver(),
        )

        /**
         * Internal variant of [create] that accepts an injectable [WifiInterfaceResolver]
         * for testing the interface-selection path. The resolver is internal and must not
         * be exposed on the public [create] API surface.
         */
        internal fun createWithResolver(
            scope: CoroutineScope,
            wifiManager: WifiManager,
            wifiInterfaceResolver: WifiInterfaceResolver,
        ): NetworkDiscoveryManager {
            val iface = wifiInterfaceResolver.resolveWifiInterface()
            Log.i(TAG, "NetworkDiscoveryManager: multicast interface = ${iface?.name ?: "kernel-default"}")

            // Wire auth-required callback from fetcher → manager's authRequiredFlow.
            val authFlow = MutableStateFlow<List<UnauthorizedServer>>(emptyList())
            val fetcher = DeviceDescriptionFetcher(
                httpClient = VoxNetworkModule.descriptionClient,
                domParser = DomXmlParser(),
                authObserver = { server ->
                    val current = authFlow.value.toMutableList()
                    val existing = current.indexOfFirst { it.location == server.location }
                    if (existing >= 0) current[existing] = server else current.add(server)
                    authFlow.value = current
                    Log.d(TAG, "NetworkDiscoveryManager: auth-required at ${server.location} realm=${server.realm}")
                },
            )
            return NetworkDiscoveryManager(
                scope = scope,
                lockProvider = AndroidMulticastLockProvider(wifiManager),
                ssdpClient = SsdpClient(wifiInterface = iface),
                fetcher = fetcher,
                authRequiredFlow = authFlow,
                // Retain the resolver + a client factory so each start
                // can re-resolve and rebuild on a Wi-Fi interface change. The
                // initial client above is bound to `iface`, recorded here.
                wifiInterfaceResolver = wifiInterfaceResolver,
                ssdpClientFactory = { ifc -> SsdpClient(wifiInterface = ifc) },
                initialWifiInterface = iface,
            )
        }

        /**
         * Test factory — allows injection of all collaborators without requiring
         * an Android [WifiManager]. Use in integration tests together with
         * [okhttp3.mockwebserver.MockWebServer].
         *
         * @param scope CoroutineScope for the discovery loop.
         * @param ssdpClient SSDP client (real or fake).
         * @param fetcher Device description fetcher (real or fake).
         * @param lockProvider Multicast lock provider (defaults to [NoOpMulticastLockProvider]).
         * @param now Monotonic clock for rate-limiting (defaults to [SystemClock.elapsedRealtime]).
         * @param timeSource Monotonic time source for the Doze-aware scan-window
         *   deadline. Tests that advance virtual time through a scan window MUST
         *   inject a scheduler-backed source (see `SchedulerTimeSource` in test
         *   sources) — the production default measures REAL time, which does not
         *   advance with `advanceTimeBy`.
         * @param wallNow Wall-clock (epoch ms) supplier for cross-session device
         *   deadlines. Injectable so deadline-prune tests can
         *   move the wall clock independently of the coroutine scheduler.
         */
        internal fun createForTest(
            scope: CoroutineScope,
            ssdpClient: SsdpClient,
            fetcher: DeviceDescriptionFetcher,
            lockProvider: MulticastLockProvider = NoOpMulticastLockProvider(),
            now: () -> Long = SystemClock::elapsedRealtime,
            timeSource: TimeSource = TimeSource.Monotonic,
            wallNow: () -> Long = System::currentTimeMillis,
            // Optional interface re-resolution seam for rebuild tests.
            // Both null (the default) keeps the injected client for the manager's
            // lifetime — no rebuild — preserving every existing test's behaviour.
            wifiInterfaceResolver: WifiInterfaceResolver? = null,
            ssdpClientFactory: ((NetworkInterface?) -> SsdpClient)? = null,
            initialWifiInterface: NetworkInterface? = null,
        ): NetworkDiscoveryManager = NetworkDiscoveryManager(
            scope = scope,
            lockProvider = lockProvider,
            ssdpClient = ssdpClient,
            fetcher = fetcher,
            now = now,
            timeSource = timeSource,
            wallNow = wallNow,
            wifiInterfaceResolver = wifiInterfaceResolver,
            ssdpClientFactory = ssdpClientFactory,
            initialWifiInterface = initialWifiInterface,
        )
    }
}

/**
 * Minimal identity key for a [NetworkInterface]: name +
 * ifIndex. [NetworkInterface] is `final` and cannot vary its index in a JVM
 * test env (only loopback is guaranteed present, with a fixed OS-assigned
 * index), so the same-name/different-index rebuild case is tested against
 * this descriptor directly rather than against constructed [NetworkInterface]
 * instances.
 */
internal data class WifiInterfaceIdentity(val name: String?, val index: Int?)

/** [WifiInterfaceIdentity] for `null` (kernel-default) or a resolved interface. */
internal fun NetworkInterface?.toIdentity(): WifiInterfaceIdentity =
    WifiInterfaceIdentity(name = this?.name, index = this?.index)

/**
 * True when [fresh] and [bound] denote different interfaces — by name OR
 * ifIndex, so a same-name/different-ifIndex re-enumeration (radio reset on a
 * fast BSSID roam) is treated as a change, not missed. A false-positive
 * rebuild is harmless (it only constructs an unopened [SsdpClient]), so the
 * comparison is biased toward reporting a change.
 */
internal fun interfaceIdentityChanged(
    fresh: WifiInterfaceIdentity,
    bound: WifiInterfaceIdentity,
): Boolean = fresh.name != bound.name || fresh.index != bound.index

/**
 * A UPnP MediaServer that returned HTTP 401 during description fetch.
 * Surfaced on [NetworkDiscoveryManager.authRequiredServers].
 *
 * @property location SSDP-advertised LOCATION URL of the server.
 * @property realm `realm` token extracted from the `WWW-Authenticate` header,
 *   or `null` if the header was absent or did not carry a realm.
 */
public data class UnauthorizedServer(
    val location: String,
    val realm: String?,
)
