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

package com.voxmachinaaudio.player.network.trust

import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.data.db.TlsPinDao
import com.voxmachinaaudio.player.network.util.EgressPolicy
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide in-memory mirror of "which TLS endpoints are enrolled-and-
 * therefore-TOFU-eligible, and what pin (if any) each one carries".
 *
 * **Why a mirror, not a direct Room read.** [TlsTrustLadder] consults this
 * registry from inside a live TLS handshake callback
 * ([javax.net.ssl.X509ExtendedTrustManager.checkServerTrusted]) — a hot path
 * a blocking Room re-entry per connection would tax on every reconnect, and
 * (more importantly) [okhttp3.OkHttpClient]'s TLS handshake runs on
 * OkHttp's own dispatcher/connection-setup threads, not a coroutine context
 * this object could suspend from. Same rationale as
 * [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry]'s
 * own "process-wide registry, not a per-call DAO read" shape — this is that
 * idiom's TLS-trust sibling.
 *
 * **Keyed by `(bareHost, port)`.** [javax.net.ssl.SSLEngine.getPeerPort]/
 * [java.net.Socket.getPort] carry the connected port on every live
 * handshake, and [TlsTrustLadder] extracts it alongside the host. A
 * bare-host-only key silently collapsed two DISTINCT enrolled endpoints on
 * the same physical box at different ports (the field-representative case:
 * a NAS running Subsonic on `:4533` and Jellyfin on `:8096`, each with its
 * own self-signed certificate) into ONE mirror entry — the second
 * enrollment's handshake was judged against the FIRST enrollment's pin
 * (wrong-`serverId` [TlsTrustLadder.PinMismatchException]), and
 * [recordOrConfirmPin] would unconditionally evict whichever entry was
 * confirmed earlier. Keying by `(bareHost, port)` makes one key correspond
 * to exactly one physical TLS endpoint, closing both failure modes at the
 * root — two different ports are two different keys with independent
 * lifecycles, never colliding at all.
 *
 * **Port resolution mirrors [com.voxmachinaaudio.player.network.util.EgressPolicy.authorityOf]'s
 * own discipline.** A [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.hostAuthority]
 * string MAY omit an explicit port (an enrollment URL with no `:port`
 * suffix, e.g. `https://music.example.com` for the scheme's default 443) —
 * [hostAndPort] resolves that case to the scheme's registered default port
 * (443 for `https`; this ladder is HTTPS-only by construction, TOFU/system-CA
 * distinction being meaningless for plain HTTP) so a caller's URL with no
 * explicit port and a caller's URL with an explicit `:443` land on the SAME
 * key — a live TLS peer port is always a concrete number (443, absent any
 * explicit override), so this resolution is exact, not a guess, unlike
 * `authorityOf`'s own deliberately-never-elided STORAGE contract (that
 * function's job is canonicalizing a STRING for the egress admission
 * string-match; this function's job is deriving the numeric port a real
 * socket will actually carry).
 *
 * **Dual-mouth servers.** Two `serverId` rows
 * CAN share one `hostAuthority` — but that only collapses to ONE mirror
 * entry now when the host AND port are BOTH identical (a single physical
 * TLS endpoint genuinely shared by two lanes, e.g. a reverse proxy fronting
 * both a Subsonic and a Jellyfin API on the SAME port). [registerEnrollment]
 * remains FIRST-REGISTRATION-WINS for entry OWNERSHIP in that genuine-
 * collision case (a duplicate call for the same `(host, port)` under a
 * DIFFERENT `serverId` does not reassign the entry's `serverId` — same
 * physical endpoint, same certificate, so the recorded PIN is correct
 * regardless of which enrolled `serverId` is credited with owning the
 * mirror slot; ownership attribution is bookkeeping, not a trust decision).
 * A dual-mouth server at TWO DIFFERENT ports (the common real-world shape —
 * distinct services almost always bind distinct ports) does not collide
 * at this registry AT ALL; each port is its own independent key with its
 * own independent pin lifecycle. The ownership rule here is independently justified above, not
 * inherited from [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao.byHostAuthorityAndLaneBlocking]'s
 * "oldest enrollment under lane wins" tie-break, which is scoped to same-`hostAuthority`-same-`lane`.
 *
 * **Lifecycle:** enroll/unenroll/pin-write-driven — the enrollment facade calls
 * [registerEnrollment]/[unregisterEnrollment]
 * and [recordOrConfirmPin]. A lookup that misses behaves identically to "this endpoint is not in TOFU
 * scope, fall through to system trust unchanged".
 *
 * **Thread safety:** [ConcurrentHashMap] provides thread-safe reads and
 * writes; no external synchronisation is required for any operation here.
 */
internal object TlsTrustLadderRegistry {

    /** @param serverId the enrolled server row that OWNS this endpoint's
     *  mirror slot — see class KDoc "Dual-mouth servers" for what "owns"
     *  means when two `serverId`s genuinely share one `(host, port)`.
     *  @param pinSpkiSha256 the recorded TOFU pin (rung 2/4 comparand), or
     *  `null` if this endpoint is enrollment-scoped but has never completed
     *  a TOFU accept (rung 3 — typed "no pin" refusal). */
    internal data class Entry(val serverId: String, val pinSpkiSha256: String?)

    /** One physical TLS endpoint — see class KDoc "Keyed by (bareHost,
     *  port)". `host` is always lower-cased on construction. */
    internal data class Endpoint(val host: String, val port: Int)

    private val byEndpoint = ConcurrentHashMap<Endpoint, Entry>()

    /**
     * Marks [hostAuthority]'s `(bareHost, port)` endpoint as enrollment-
     * scoped for [serverId] — the trust ladder will now consult TOFU logic
     * (rungs 2–4) for this endpoint on a system-trust failure, rather than
     * falling through unchanged. Does NOT touch any existing pin for a
     * DIFFERENT `serverId` already registered under the same endpoint (see
     * class KDoc "Dual-mouth servers"); a duplicate call for the SAME
     * `serverId` is idempotent.
     *
     * `hostAuthority` is the full canonical authority string (e.g.
     * `https://music.example.com:4040`, matching
     * [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.hostAuthority]'s
     * own contract) — this method extracts `(bareHost, port)` itself (class
     * KDoc "Keyed by (bareHost, port)"); callers must NOT pre-strip it.
     */
    fun registerEnrollment(hostAuthority: String, serverId: String) {
        val endpoint = hostAndPort(hostAuthority) ?: return
        byEndpoint.putIfAbsent(endpoint, Entry(serverId = serverId, pinSpkiSha256 = null))
    }

    /** Removes [hostAuthority]'s `(bareHost, port)` entry entirely (unenroll
     *  parity — the counterpart
     *  to [registerEnrollment]). No-op if never registered. */
    fun unregisterEnrollment(hostAuthority: String) {
        val endpoint = hostAndPort(hostAuthority) ?: return
        byEndpoint.remove(endpoint)
    }

    /**
     * Looks up the enrollment-scope entry for the live handshake's peer
     * `(host, port)` — [host] a bare, handshake-supplied hostname and
     * [port] the handshake-supplied peer port ([TlsTrustLadder] is the sole
     * caller and already extracts both from the live socket/engine before
     * calling this). Host lookup is case-insensitive (lower-cased on both
     * write and read). `null` means "not enrollment-scoped" — the ladder's
     * caller falls through to system trust unchanged.
     */
    fun lookup(host: String, port: Int): Entry? = byEndpoint[Endpoint(host.lowercase(), port)]

    /**
     * **The refresh contract.** THE single
     * lawful way to persist a TOFU pin decision — writes
     * [TlsPinDao.recordOrConfirmPin] (the durable half, keyed by [serverId])
     * and this registry's in-memory mirror (the hot-path-consulted half,
     * keyed by `(host, port)`) from ONE call, so no caller can update one
     * without the other going stale. A caller that writes [dao] directly
     * and skips this method leaves the live trust ladder enforcing whatever
     * pin was in memory before — silently stale until the next process
     * restart re-seeds it via [rehydrate].
     *
     * **Ownership is NEVER reassigned by a pin write.**
     * If the `(host, port)` endpoint already has an owning `serverId` (from
     * an earlier [registerEnrollment]/[recordOrConfirmPin] call) and THIS
     * call names a DIFFERENT `serverId` — the genuine dual-mouth-at-the-
     * SAME-port case — the mirror's [Entry.pinSpkiSha256] is updated but
     * [Entry.serverId] stays with whichever `serverId` first claimed the
     * slot (class KDoc "Dual-mouth servers"; the pin VALUE is correct either
     * way since both lanes share the identical physical certificate). The
     * durable [dao] row is unaffected by this distinction — it is always
     * written under the CALLER's own [serverId], one row per server exactly
     * as [TlsPinDao] documents.
     *
     * `hostAuthority`/`serverId` follow [registerEnrollment]'s own contract
     * (`(bareHost, port)` derived internally); [registerEnrollment] is
     * called implicitly (via [ConcurrentHashMap.compute]'s insert-if-absent
     * branch) so a caller invoking this for a BRAND NEW enrollment (rung 3's
     * first-contact accept) does not also need a separate
     * [registerEnrollment] call — this method is a superset.
     */
    suspend fun recordOrConfirmPin(
        dao: TlsPinDao,
        hostAuthority: String,
        serverId: String,
        spkiSha256: String,
        atMs: Long,
    ) {
        dao.recordOrConfirmPin(serverId, spkiSha256, atMs)
        val endpoint = hostAndPort(hostAuthority) ?: return
        byEndpoint.compute(endpoint) { _, existing ->
            if (existing == null) {
                Entry(serverId = serverId, pinSpkiSha256 = spkiSha256)
            } else {
                // Ownership stays with existing.serverId even if the caller's
                // serverId differs -- see this method's own KDoc.
                existing.copy(pinSpkiSha256 = spkiSha256)
            }
        }
    }

    /**
     * **Cold-start rehydration contract** — this class's counterpart to
     * [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry]'s
     * own re-registration on process restart. Seeds this in-memory mirror
     * from durable storage for every `(hostAuthority, serverId)` enrollment
     * row supplied in [enrollments], reading each row's pin (if any) from
     * [dao]. Idempotent and additive — safe to call multiple times (mirrors
     * [registerEnrollment]'s own idempotency, including its first-
     * registration-wins ownership rule for a genuine same-endpoint
     * collision); does NOT clear entries for endpoints absent from
     * [enrollments] (a caller wanting a full resync passes the complete
     * current enrollment set, same discipline
     * [com.voxmachinaaudio.player.network.library.NetworkSourceCoordinator]'s
     * own DAO-driven aggregation already exercises).
     *
     * **Wired.**
     * The live caller is
     * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.runStartupOrphanSweep],
     * invoked once at session/process start before any guarded-client TLS
     * handshake against an enrolled endpoint is expected. That caller passes
     * a Plex-filtered row set — Plex is never registered with this registry
     * (see that method's own KDoc and [TlsTrustLadder.PinRequiredException]'s
     * own rung-3 note for why), so [enrollments] there
     * always excludes every PLEX-lane row.
     */
    suspend fun rehydrate(dao: TlsPinDao, enrollments: List<Pair<String, String>>) {
        for ((hostAuthority, serverId) in enrollments) {
            val endpoint = hostAndPort(hostAuthority) ?: continue
            val pin = dao.byServerId(serverId)
            byEndpoint.putIfAbsent(endpoint, Entry(serverId = serverId, pinSpkiSha256 = pin?.spkiSha256))
        }
    }

    /**
     * Test-only synchronous pin seeding — sets the `(host, port)` mirror
     * entry's pin directly, without a [TlsPinDao] round-trip.
     * [TlsTrustLadderTest] uses this to exercise [TlsTrustLadder]'s rung 2/4
     * decision logic against a plain fixture without standing up a real Room
     * database; production code MUST use [recordOrConfirmPin] instead (the
     * refresh-contract composition — see that method's own KDoc), never
     * this. `(host, port)` must already be registered via [registerEnrollment]
     * (a no-op otherwise — mirrors [recordOrConfirmPin]'s own "entry absent"
     * insert-on-first-write behaviour, minus the insert).
     */
    @VisibleForTesting
    fun recordPinForTest(host: String, port: Int, spkiSha256: String) {
        val key = Endpoint(host.lowercase(), port)
        val existing = byEndpoint[key] ?: return
        byEndpoint[key] = existing.copy(pinSpkiSha256 = spkiSha256)
    }

    /** Current number of registered endpoints. Intended for tests only. */
    @VisibleForTesting
    fun size(): Int = byEndpoint.size

    /** Test-only reset — mirrors [com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry.resetForTest]'s
     *  idiom for a process-wide singleton. */
    @VisibleForTesting
    fun resetForTest() {
        byEndpoint.clear()
    }

    /** [TlsFirstContactInspector]
     *  callers (the enrollment facade's [EnrollOutcome.TlsFirstContact][com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.EnrollOutcome.TlsFirstContact]
     *  translation and `reConfirmPin`) need the SAME `(bareHost, port)`
     *  derivation this registry already uses internally, rather than a second,
     *  independently-maintained parse of [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.hostAuthority] —
     *  reuse, per this class's own "one canonicalization contract" discipline. */
    internal fun hostAndPort(hostAuthority: String): Endpoint? {
        val uri = try {
            URI(hostAuthority)
        } catch (_: Exception) {
            return null
        }
        val host = uri.host?.lowercase() ?: return null
        // The
        // scheme→default-port rule is the single-owner [EgressPolicy.defaultPortFor]
        // predicate, not a third hand-rolled copy. This ladder is HTTPS-only by
        // construction (class KDoc) — `https`'s registered default (443) is the
        // only case expected in practice; any other/absent scheme falls back to
        // 443 rather than failing the lookup outright, since a malformed or
        // unexpected scheme should not crash pin resolution. [EgressPolicy.defaultPortFor]
        // returns `-1` for a null/unknown scheme (its never-matches sentinel), so
        // the local `?: 443` restores THIS ladder's own fail-safe on that sentinel
        // — equivalent to `if (scheme == "http") 80 else 443` for
        // every input (http→80, https→443, null/anything-else→443).
        val port = if (uri.port != -1) {
            uri.port
        } else {
            EgressPolicy.defaultPortFor(uri.scheme ?: "").takeIf { it != -1 } ?: 443
        }
        return Endpoint(host, port)
    }
}
