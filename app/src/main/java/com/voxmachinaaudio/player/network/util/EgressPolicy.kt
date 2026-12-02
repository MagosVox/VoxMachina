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

import androidx.annotation.VisibleForTesting
import java.net.InetAddress
import java.net.URL

/**
 * Charter §XI egress admission, realized as NAMED SUB-MECHANISMS (a1, a2, a3).
 *
 * **(a1) Private-space admission** — the existing IP-class connected-address
 * check ([isLanRoutableAddress]), UNCHANGED, for all discovery-derived
 * traffic. This sub-mechanism alone is the plain private-space check.
 *
 * **(a2) Enrolled admission** — URL-authority match against
 * [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.hostAuthority],
 * read DIRECTLY off the installed [isEnrolled] oracle on every call (never a
 * cached or derived copy — a2's identity-parity requirement), live-DNS-trusted (Option
 * A — no address-set pinning: only the URL authority STRING is matched, the
 * resolved [InetAddress] is consulted only for the plain-HTTP restriction
 * below), and NON-INTERACTIVE on every call — this object never prompts,
 * suspends for human input, or triggers a re-trust flow; any such flow is
 * future settings/enroll UI, entirely outside this object. Plain-HTTP
 * enrolled admission is RESTRICTED to a private-space connected address
 * (enrolled-remote implies HTTPS — TLS identity, the TOFU
 * mechanism, is the sole cryptographic anti-spoof for enrolled HTTPS hosts;
 * this object performs no certificate inspection itself).
 *
 * **(a3) Plex cloud-rendezvous admission.** A THIRD named sub-mechanism, structurally distinct from a2:
 * a2 matches a URL authority against [ServerEnrollmentEntity.hostAuthority]
 * LITERALLY (exact scheme+host+port string equality via [authorityOf]) and
 * cannot express a wildcard suffix. a3 admits exactly THREE host SHAPES —
 * `plex.tv` (exact), `clients.plex.tv` (exact — the device-assertion
 * rotation host), and any host ending in the dot-anchored suffix
 * `.plex.direct` — via [isPlexRendezvousHost], a distinct code path never
 * folded into a2's literal oracle. a3 is HTTPS-only by construction (Plex's
 * cloud rendezvous and `*.plex.direct` connection candidates are never
 * plain-HTTP); a plain-HTTP
 * request to either host shape falls through to a2/a1 exactly as it does
 * today (in practice both refuse it, since neither `plex.tv` nor a
 * `*.plex.direct` host is ever itself enrolled under [isEnrolled]'s a2
 * oracle). Admission requires the host shape match AND one of: (i)
 * [hasAnyPlexEnrollment] returns `true` (the LANE-EXISTENCE oracle — see its
 * own KDoc for why this is a distinct primitive from a2's per-authority
 * oracle), or (ii) the exact authority is inside its own
 * [withProvisionalEnrollmentAdmission] window (the SAME
 * enrollment-window mechanism a2 already uses — a Plex PIN/enroll flow
 * negotiating against `plex.tv` before any row exists is the identical
 * chicken-and-egg problem a2's provisional window was built to solve, so a3
 * reuses it rather than minting a second window mechanism). **Inert by default.**
 * Before [installPlexLaneOracle] is ever called (or
 * in a JVM unit test that never calls it), [hasAnyPlexEnrollment] is null and
 * [isPlexRendezvousAdmitted] returns `false` for every host — a3 is
 * unconditionally inert, and the whole egress wall behaves exactly as without a3.
 * This object performs no certificate inspection for a3
 * either (same posture as a2's HTTPS branch): a `*.plex.direct` host
 * resolves to the LAN PMS behind a valid PUBLIC-CA certificate by design,
 * so ordinary system-trust TLS
 * validation is the anti-spoof for this family, exactly as it is for a2.
 * **Deliberate asymmetry with a2.** The host-SHAPE
 * gate, [isPlexRendezvousHost], matches [URL.getHost] ONLY — no port
 * constraint at all — unlike a2's full-authority (scheme+host+port) match
 * via [authorityOf]. Safe because a2's port exactness exists to disambiguate
 * WHICH enrolled row a URL belongs to (an enrolled Subsonic server's own
 * `hostAuthority` carries its specific port); a3 has no such row to
 * disambiguate against — `plex.tv`/`*.plex.direct` hosts are never
 * themselves enrolled rows — and TLS still validates the HOSTNAME (not the
 * port) regardless of which port a request targets, so a port-varying
 * request to the same already-gated host carries the identical
 * cryptographic guarantee. Concretely: condition (i) (the lane-existence
 * oracle) is therefore FULLY port-independent once the host gate passes —
 * `https://plex.tv:9999/...` is admitted exactly like `https://plex.tv/...`
 * whenever [hasAnyPlexEnrollment] is `true`. Condition (ii) (the
 * provisional window) remains scoped to the EXACT [authorityOf] string
 * under negotiation, because it reuses a2's own authority-keyed
 * [pendingEnrollmentAuthorities] map unchanged — that narrower scoping is
 * inherited window precedent, not a contradiction of the host gate's own
 * port-blindness.
 *
 * **Shared window, cross-lane note.**
 * [isPlexRendezvousAdmitted]'s condition (ii) reads [pendingEnrollmentAuthorities]
 * — the SAME map a2 consults, keyed by canonical [authorityOf] strings
 * across EVERY lane, not a Plex-only map. This is not a cross-lane admission
 * risk in practice: the `plex.tv`/`*.plex.direct` host namespace does not
 * collide with another lane's authority under any CURRENTLY-POSSIBLE
 * enrollment flow, since no lane other than Plex ever negotiates against
 * `plex.tv`/`*.plex.direct` — nothing in this codebase constructs a window
 * over those hosts except the future Plex enroll/PIN flow. Nothing
 * STRUCTURALLY forbids a user manually typing `plex.tv` as, say, a
 * Subsonic server's host at enroll time, which would open a window whose
 * authority happens to collide with a3's own host gate — but even that
 * manually-aimed collision only widens admission to the genuine
 * TLS-validated `plex.tv` host itself, never to attacker-controlled
 * infrastructure (see the class KDoc's a3 paragraph — TLS system-trust
 * validation is the anti-spoof either way). The map only ever WIDENS
 * admission for the EXACT authority a caller is actively negotiating
 * against (see [pendingEnrollmentAuthorities]'s own KDoc, "Scope
 * discipline"). An ordinary Subsonic/Jellyfin enroll flow opening a window
 * for ITS OWN, genuinely-different host (say `https://nas.local:4040`)
 * never admits `plex.tv` through this shared map — a3 additionally requires
 * [isPlexRendezvousHost] to match before the window is even consulted, and
 * `nas.local` never matches that gate. The narrow, manually-aimed exception
 * (a user typing `plex.tv` itself as some OTHER lane's host) is named, not
 * hidden, above. Documented here so a future reader auditing map reuse does
 * not have to re-derive this from first principles.
 *
 * **Sync-vs-suspend read design (documented choice).** All SEVEN wired call
 * sites run on IO-classed threads that are NOT
 * suspend contexts at the point admission is checked: [okhttp3.Interceptor]
 * implementations run on OkHttp's dispatcher pool
 * ([com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor],
 * the Coil interceptor in [com.voxmachinaaudio.player.VoxMachinaApplication]);
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open]
 * and [com.voxmachinaaudio.player.audio.source.network.NetworkDownloadStream.open]
 * are blocking factory functions called from decoder/session threads; the
 * album-art fetch in [com.voxmachinaaudio.player.service.PlaybackService]
 * runs on a background executor. [com.voxmachinaaudio.player.network.discovery.DeviceDescriptionFetcher.fetch]
 * IS a suspend function (`withContext(ioDispatcher)`), but calling the same
 * blocking [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao.isEnrolledHostAuthorityBlocking]
 * query from inside it is no different from what Room's own suspend query
 * wrappers do internally — a synchronous SQLite step on an IO-dispatched
 * thread. Rather than maintain two parallel read paths (a suspend variant for
 * one call site, a blocking variant for six), this object uses ONE blocking
 * oracle call everywhere: simplest lawful shape, single code path to audit,
 * and the underlying query the oracle is bound over is cheap (`EXISTS`
 * against an indexed column) — an empty table short-circuits at the first
 * B-tree probe, satisfying "cheap short-circuit when the store is empty"
 * without a second, component-maintained cache that would violate the
 * "never a cached/derived copy" requirement.
 *
 * **Uninitialized-safe.** Before [install] is called (or in a JVM unit test
 * that never calls it), [isEnrolled] is null and every a2 lookup returns
 * `false` without throwing — admission degrades to pure a1 (private-space-
 * only).
 *
 * **Narrow port.** This
 * object's install seam is a plain `(authority: String) -> Boolean` function
 * — a query oracle, not a persistence type. `network/` code must never import
 * `data/db` directly (persistence-at-the-edge discipline); a
 * [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao] dependency
 * here would have been the one exception to that rule in the whole package.
 * The oracle is invoked with [authorityOf]'s canonical string on every a2
 * check, narrowed to the
 * one method this object actually calls. The binding of that oracle over a
 * real DAO (`{ authority -> AppDatabase.getInstance(ctx).serverEnrollmentDao()
 * .isEnrolledHostAuthorityBlocking(authority) }`) lives at the edge — see
 * [install]'s KDoc for the wiring home.
 */
internal object EgressPolicy {

    @Volatile
    private var isEnrolled: ((String) -> Boolean)? = null

    /**
     * The a3 LANE-EXISTENCE oracle — "does ANY Plex enrollment exist",
     * distinct in SHAPE from [isEnrolled] (a2 is per-authority,
     * `(String) -> Boolean`; this is per-lane, a zero-arg `() -> Boolean`,
     * because a3's condition (i) is never asked "is THIS host enrolled" — a
     * `plex.tv`/`*.plex.direct` request never carries the LAN PMS's own
     * enrolled `hostAuthority` in its URL at all, so no per-authority query
     * could ever answer it). See the class KDoc's "(a3) Plex cloud-
     * rendezvous admission" paragraph for the full admission rule. Installed
     * by [installPlexLaneOracle], mirroring [install]'s own narrow-port
     * discipline (a plain query function, never a `data.db` type).
     */
    @Volatile
    private var hasAnyPlexEnrollment: (() -> Boolean)? = null

    /**
     * The LAWFUL ENROLLMENT-WINDOW EXCEPTION —
     * the narrow answer to a2's chicken-and-egg problem: a host being enrolled
     * for the very first time is, by definition, not yet an [isEnrolled] hit,
     * so [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.enroll]/
     * `.editCredentials`'s own [com.voxmachinaaudio.player.network.subsonic.SubsonicAuthNegotiator]
     * ladder call would otherwise be refused by [SsrfGuardInterceptor][com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]
     * before it can even prove the host is reachable and the credential valid.
     *
     * A [java.util.concurrent.ConcurrentHashMap]-backed REFCOUNT (not a plain
     * set, not a single `@Volatile` slot):
     * concurrent enroll/editCredentials calls against the SAME authority (a
     * legitimate scenario — e.g. a stray double-tap racing a retry) must
     * nest correctly, so the FIRST call to finish its window never closes
     * admission out from under a still-in-flight SIBLING call against the
     * same host. Calls against DIFFERENT hosts remain fully independent, as
     * before. Entries are canonical [authorityOf] strings, the SAME shape
     * [isEnrolled] is queried with — [isEnrolledAdmitted] consults this map
     * (key present with count > 0) as a plain OR alongside the installed
     * oracle, never a substitute for it.
     *
     * **Scope discipline — this is NOT a bypass.** Every SSRF/rebind/redirect
     * guard in [isEnrolledAdmitted] still applies in full to a
     * provisionally-admitted authority (plain-HTTP-requires-private-space,
     * the TLS-handshake-precedes-network-interceptor reasoning for HTTPS) —
     * the window widens WHICH authorities may reach a2, never HOW a2's own
     * admission rules are applied to them. The window is registered for the
     * exact duration of the ladder call via [withProvisionalEnrollmentAdmission]
     * (try/finally, refcount decrement-and-remove-at-zero — removed even if
     * the ladder throws) and is a NARROWING, per-authority, per-call
     * admission — never a standing bypass.
     *
     * **Shared across ALL lanes, including a3.**
     * This map is keyed by canonical [authorityOf] string
     * with no lane tag — [isPlexRendezvousAdmitted]'s condition (ii) reads
     * the SAME map a2 consults, not a Plex-only window. This is not a
     * cross-lane admission risk in practice: a non-Plex enroll flow opening
     * a window for its own, genuinely-different authority (e.g.
     * `https://nas.local:4040`) never admits `plex.tv` through this map,
     * because a3 additionally requires [isPlexRendezvousHost] to match
     * BEFORE this map is even consulted, and that host does not match. The
     * `plex.tv`/`*.plex.direct` host namespace does not collide with
     * another lane's authority under any CURRENTLY-POSSIBLE enrollment flow
     * — no lane other than Plex ever negotiates against those hosts. Nothing
     * structurally forbids a user manually typing `plex.tv` as some OTHER
     * lane's host, which would collide with a3's own gate — but even that
     * manually-aimed collision only widens admission to the genuine
     * TLS-validated `plex.tv` host itself, never to attacker infrastructure.
     * See the class KDoc's "(a3)" paragraph, "Shared window, cross-lane
     * note", for the fuller reasoning.
     */
    private val pendingEnrollmentAuthorities =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()

    /**
     * Registers [authority] (an [authorityOf]-canonical string) as
     * provisionally admitted for a2 purposes for the duration of [block], then
     * unregisters it — even if [block] throws. See [pendingEnrollmentAuthorities]'s
     * own KDoc for the full rationale, including the refcount nesting
     * behaviour for concurrent calls against the SAME authority. Callers pass
     * the SAME canonical authority they are about to negotiate against (the
     * host being enrolled or edited), never a caller-chosen or derived
     * string.
     *
     * Self-normalizes [authority]
     * through [authorityOf] before registering the window, rather than
     * trusting the caller's own canonicalization unchecked. Belt-and-
     * suspenders, not a behavior change for any of the three current call
     * sites — each already pre-canonicalizes before calling this function, so
     * this is a no-op round-trip for them (verified: `authorityOf(URL(x)) ==
     * x` for every already-canonical `x`). Guards against a FUTURE caller
     * passing a non-canonical string (mixed case, an elided vs. explicit
     * default port) that would register a window keyed on a string
     * [isPlexRendezvousAdmitted]'s canonical-keyed read would never match —
     * silently defeating the admission window it exists to grant, in the
     * NARROWING direction (a caller-bug there loses provisional admission, it
     * never widens it). Malformed input that [java.net.URL] cannot parse
     * falls back to the original string unchanged — defensive-only; this
     * function must never throw over a canonicalization nicety.
     */
    internal suspend fun <T> withProvisionalEnrollmentAdmission(authority: String, block: suspend () -> T): T {
        val canonicalAuthority = runCatching { authorityOf(URL(authority)) }.getOrDefault(authority)
        pendingEnrollmentAuthorities.computeIfAbsent(canonicalAuthority) { java.util.concurrent.atomic.AtomicInteger(0) }
            .incrementAndGet()
        try {
            return block()
        } finally {
            pendingEnrollmentAuthorities.computeIfPresent(canonicalAuthority) { _, count ->
                if (count.decrementAndGet() <= 0) null else count
            }
        }
    }

    /**
     * Installs the ORACLE this object reads a2 admission from — a plain
     * `(canonicalAuthority: String) -> Boolean` query, narrow by design (see
     * class KDoc "Narrow port"). Called exactly once, from
     * [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule]'s
     * constructor (main process only — the module itself is only ever
     * constructed there, from [com.voxmachinaaudio.player.VoxMachinaApplication.onCreate]
     * under the same main-process guard as every other Application-scoped
     * network singleton), before any network call site can run. The oracle is
     * invoked per-call, never at install time, and its binding must not
     * eagerly construct [com.voxmachinaaudio.player.data.db.AppDatabase] —
     * see [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule]'s
     * wiring for why (the same Robolectric eager-singleton collision this
     * lazy shape was built to resolve).
     */
    fun install(isEnrolled: (String) -> Boolean) {
        this.isEnrolled = isEnrolled
    }

    /**
     * Installs the a3 LANE-EXISTENCE ORACLE — [hasAnyPlexEnrollment]'s own
     * KDoc. Mirrors [install]'s wiring seam exactly: [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule]'s
     * constructor calls this alongside [install], from the SAME `init` block
     * (the single documented wiring home for every [EgressPolicy] oracle),
     * before any network call site can run. Never installs a `data.db` type
     * — the bound query is resolved lazily, per-call, inside the lambda
     * body, same discipline [install]'s own KDoc documents.
     */
    fun installPlexLaneOracle(hasAnyPlexEnrollment: () -> Boolean) {
        this.hasAnyPlexEnrollment = hasAnyPlexEnrollment
    }

    /** Test-only teardown — mirrors [com.voxmachinaaudio.player.network.credential.NetworkCredentialKeystore.resetCacheForTest]'s idiom for a process-wide singleton. */
    @VisibleForTesting
    internal fun resetForTest() {
        isEnrolled = null
        hasAnyPlexEnrollment = null
        pendingEnrollmentAuthorities.clear()
    }

    /**
     * Full a1-or-a2 admission check for [urlString], resolving its host via a
     * fresh [InetAddress.getByName] (this call site owns its own DNS
     * resolution — inline call sites such as [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open]
     * have no already-connected peer address available). Fail-closed: any
     * malformed URL or DNS failure is refused, mirroring [isLanRoutable].
     */
    fun isAdmitted(urlString: String): Boolean {
        val address = try {
            InetAddress.getByName(URL(urlString).host)
        } catch (_: Exception) {
            return false
        }
        return isAdmitted(urlString, address)
    }

    /**
     * Full a1-or-a2 admission check for [urlString] against an ALREADY-
     * RESOLVED [connectedAddress] — the shape [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]
     * uses (DNS-TOCTOU discipline: prefer the address OkHttp actually
     * connected to over a second, independently-resolvable lookup).
     */
    fun isAdmitted(urlString: String, connectedAddress: InetAddress): Boolean {
        if (isLanRoutableAddress(connectedAddress)) return true
        if (isEnrolledAdmitted(urlString, connectedAddress)) return true
        // a3 — Plex cloud-rendezvous family (class KDoc). Checked last (a1/a2
        // are unconditionally cheaper — no URL re-parse — and cover the
        // overwhelming majority of requests); order has no admission-outcome
        // effect, the three sub-mechanisms are mutually exclusive in
        // practice (plex.tv/*.plex.direct are never themselves an enrolled
        // a2 hostAuthority).
        return isPlexRendezvousAdmitted(urlString)
    }

    /**
     * a2 alone, for callers that have already established a1 failed (or want
     * to distinguish the two sub-mechanisms — none do today, reserved for
     * diagnostics).
     */
    private fun isEnrolledAdmitted(urlString: String, connectedAddress: InetAddress): Boolean {
        val url = try {
            URL(urlString)
        } catch (_: Exception) {
            return false
        }
        if (url.protocol != "http" && url.protocol != "https") return false
        val authority = authorityOf(url)
        // The enrollment-window exception is a
        // plain OR alongside the installed oracle (never a substitute for it);
        // see pendingEnrollmentAuthorities' own KDoc. containsKey (via the
        // refcount map) is true exactly while at least one caller holds the
        // window open for this authority.
        val enrolled = (isEnrolled?.invoke(authority) == true) || pendingEnrollmentAuthorities.containsKey(authority)
        if (!enrolled) return false
        // Plain-HTTP enrolled-remote is refused unless the connected address
        // is ALSO private-space — enrolled-remote implies HTTPS (class KDoc).
        if (url.protocol == "http" && !isLanRoutableAddress(connectedAddress)) return false
        // This HTTPS branch
        // admits an enrolled host WITHOUT re-checking the connected address's
        // IP class at all — a DNS-rebound or otherwise address-spoofed
        // connection to this enrolled host is safe here ONLY because
        // [com.voxmachinaaudio.player.network.security.SsrfGuardInterceptor]
        // is registered via `addNetworkInterceptor`, and OkHttp fires network
        // interceptors strictly AFTER `ConnectInterceptor` has already
        // completed the TLS handshake AND hostname verification for this
        // connection. A rebind to an address the server's certificate doesn't
        // cover dies in TLS before the SsrfGuardInterceptor caller ever runs
        // this method — for THAT caller (the post-handshake network
        // interceptor) this method is never reached for the rebound connection.
        //
        // The "never reached" reasoning above is the SsrfGuardInterceptor
        // caller's ALONE. This two-arg overload has OTHER, PRE-connect callers
        // that reach this branch before any handshake: the inline
        // defense-in-depth admission checks in
        // [com.voxmachinaaudio.player.network.stream.NetworkInputStream.open]/
        // [com.voxmachinaaudio.player.audio.source.network.NetworkDownloadStream.open],
        // the enrollment probe in
        // [com.voxmachinaaudio.player.network.trust.TlsFirstContactInspector],
        // the discovery LOCATION/controlURL checks in
        // [com.voxmachinaaudio.player.network.discovery.DeviceDescriptionFetcher.fetch],
        // and the inline album-art fetch guard in
        // [com.voxmachinaaudio.player.service.PlaybackService.fetchArtBytesOverHttp]
        // (the last two reach this branch via the single-argument [isAdmitted]
        // overload's own resolve-then-delegate, not the two-arg entry directly).
        // For the OkHttp-backed pre-connect callers (NetworkInputStream,
        // NetworkDownloadStream, DeviceDescriptionFetcher, PlaybackService's
        // art fetch) this HTTPS branch STILL admits an enrolled host over a
        // REFUSAL-ONLY connected-address class (multicast / link-local /
        // any-local — the set [isLanRoutableAddress] "can only refuse, never
        // admit" at a1). That is a DELIBERATE, TEST-PINNED contract
        // (SsrfGuardInterceptorEgressAdmissionTest's link-local + multicast
        // admission pins), not an oversight — so the policy does NOT re-check
        // those classes here for THEM, and a1's never-admit claim is a1-SCOPED,
        // never a policy-level guarantee. It stays safe because those callers
        // route their real request through the guarded OkHttp client, whose
        // SsrfGuardInterceptor re-runs THIS guard on the connected address
        // POST-handshake (after TLS hostname verification), so a rebound
        // connection dies there.
        //
        // The ONE
        // caller that had NO such downstream re-check, the raw first-contact
        // java.net.Socket in
        // [com.voxmachinaaudio.player.network.trust.TlsFirstContactInspector],
        // performs a SCOPED refusal-only-class refusal on its OWN resolved
        // address (see its [resolveAdmittedAddressOrThrow], which calls
        // [isRefusalOnlyClass] after this gate) — so an enrolled host that DNS-
        // rebound to one of those classes is refused before that raw socket
        // dials, even though THIS method admitted it via enrollment. That
        // refusal lives at the raw-socket path, NOT here: this branch is
        // deliberately unchanged for the OkHttp-backed callers above, whose
        // post-handshake SsrfGuardInterceptor + TLS hostname verification cover
        // them and whose refusal-only admissions remain test-pinned. Moving the
        // re-check INTO this shared method would REVERSE that pinned
        // decision for those callers, not merely tidy a comment
        // — which is why the refusal is scoped to the raw-socket caller alone.
        //
        // The reasoning above holds with the custom TrustManager installed.
        // [com.voxmachinaaudio.player.network.trust.TlsTrustLadder] (wired into VoxNetworkModule.httpClient)
        // does not weaken what "TLS handshake already succeeded" is
        // allowed to mean for THIS admission check: the ladder's rung 1
        // (public-CA system trust) is byte-identical to the
        // unwrapped default, and its TOFU rungs 2/4 only ever ACCEPT a
        // connection whose leaf certificate's SPKI-SHA256 matches a pin
        // recorded from a PRIOR, already-trusted handshake with the same
        // host — an attacker performing a DNS rebind or address spoof
        // cannot produce a certificate with that same key pair without the
        // corresponding private key, so a TOFU-accepted handshake remains
        // proof of "this is the same cryptographic identity previously
        // witnessed", exactly as a public-CA-accepted handshake remains
        // proof of "this is the identity a public CA vouches for". "TLS
        // handshake already succeeded" continues to mean what this
        // admission check needs it to mean under EITHER trust basis — the
        // ladder widens WHICH bases a handshake can succeed under, never
        // HOW MUCH a caller may trust a handshake that did succeed.
        return true
    }

    /**
     * a3 alone — the Plex cloud-rendezvous family (class KDoc "(a3)"
     * paragraph). HTTPS-only by construction; a plain-HTTP URL is refused
     * here unconditionally (falls back to whatever a1/a2 already decided,
     * both of which have already run by the time [isAdmitted] reaches this
     * call — see that method's own ordering comment).
     */
    private fun isPlexRendezvousAdmitted(urlString: String): Boolean {
        val url = try {
            URL(urlString)
        } catch (_: Exception) {
            return false
        }
        if (url.protocol != "https") return false
        if (!isPlexRendezvousHost(url.host)) return false
        val authority = authorityOf(url)
        return (hasAnyPlexEnrollment?.invoke() == true) || pendingEnrollmentAuthorities.containsKey(authority)
    }

    /**
     * The a3 SUFFIX-FAMILY MATCHER — a distinct code path from a2's
     * [authorityOf] literal-string match (class KDoc "(a3)" paragraph),
     * because a2 cannot express a wildcard suffix at all. Admits exactly:
     * - `plex.tv` — exact match, case-insensitive.
     * - `clients.plex.tv` — EXACT match, case-insensitive.
     *   The
     *   `nonce`/`token` device-assertion-rotation endpoints
     *   ([com.voxmachinaaudio.player.network.plex.PlexAccountApiClient.fetchAuthNonce]/
     *   `.rotateToken`) speak to this THIRD, genuinely distinct plex.tv-family
     *   host — see [com.voxmachinaaudio.player.network.plex.PlexAccountApiClient]'s
     *   own `CLIENTS_PLEX_TV_AUTHORITY` KDoc for why it is not derived from
     *   [PlexAccountApiClient.PLEX_TV_AUTHORITY][com.voxmachinaaudio.player.network.plex.PlexAccountApiClient.PLEX_TV_AUTHORITY].
     *   **A single named literal, NOT a general `*.plex.tv` wildcard** — the
     *   charter's bounded-family discipline (class KDoc "(a3)" paragraph)
     *   admits exactly the host shapes this lane's OWN traffic actually
     *   targets, never a broader pattern that would ALSO admit an
     *   attacker-registered `evil.plex.tv` subdomain Plex itself does not
     *   control. `clients.plex.tv.evil.com` (this literal as a PREFIX, not a
     *   full-host match), `evilclients.plex.tv` (no leading-dot boundary
     *   before `clients.plex.tv`), and `foo.clients.plex.tv` (a subdomain OF
     *   this literal, not the literal itself) are all lookalikes this exact
     *   match REFUSES — pinned by
     *   [com.voxmachinaaudio.player.network.util.EgressPolicyPlexRendezvousTest]'s
     *   own lookalike matrix.
     * - any host ending in the DOT-ANCHORED suffix `.plex.direct` —
     *   `nas1234.plex.direct` matches; `evilplex.direct` does NOT (no
     *   leading dot before `plex.direct` in that string); `plex.direct.evil.com`
     *   does NOT (the suffix is anchored at the END of the host, not merely
     *   present as a substring). No general wildcard machinery — bounded to
     *   this one family, by name.
     *
     * `internal` + [VisibleForTesting] for direct unit testing of the
     * lookalike-rejection matrix without exercising a full [isAdmitted] call.
     */
    @VisibleForTesting
    internal fun isPlexRendezvousHost(host: String): Boolean {
        val lower = host.lowercase()
        return lower == "plex.tv" || lower == "clients.plex.tv" || lower.endsWith(".plex.direct")
    }

    /**
     * THE SINGLE OWNER of authority canonicalization.
     * Every writer of
     * [com.voxmachinaaudio.player.data.db.ServerEnrollmentEntity.hostAuthority]
     *
     * MUST store exactly this function's output, and every reader of
     * this class's a2 admission check consults it via [isEnrolledAdmitted].
     * Renders scheme+host+port matching [ServerEnrollmentEntity.hostAuthority]'s
     * documented shape (`https://music.example.com:4040`, no path/query), with
     * TWO normalization rules:
     * - **Case:** `scheme` and `host` are lower-cased. Ports are numeric and
     *   need no case normalization. A URL and an enrolled row that differ only
     *   by case (`Nas.Local` vs `nas.local`, `HTTPS` vs `https`) match.
     * - **Port (chosen rule — explicit-if-present, never elided):** `-1` port
     *   (none specified in the URL) is rendered as absent. Any EXPLICIT port —
     *   including one that happens to equal the scheme's registered default
     *   (`:443` for `https`, `:80` for `http`) — is always rendered, never
     *   elided. The alternative (eliding a default port) was rejected: it
     *   would require this function to special-case scheme→default-port
     *   pairs and would make `https://host` and `https://host:443` match
     *   canonically despite being different URL strings — an unwanted widening.
     *   An enrollment flow that wants default-port
     *   equivalence must normalize at capture time (omit the port from the
     *   enrolled URL); this function does not infer it.
     */
    @VisibleForTesting
    internal fun authorityOf(url: URL): String {
        val scheme = url.protocol.lowercase()
        val host = url.host.lowercase()
        val port = if (url.port == -1) "" else ":${url.port}"
        return "$scheme://$host$port"
    }

    /**
     * THE SINGLE OWNER of the scheme→registered-default-port rule.
     * Returns 443 for `https`, 80 for `http`, `-1` for any other
     * scheme — `-1` is a never-matches sentinel that keeps an unknown scheme's
     * explicit port rendered/unstripped rather than silently elided.
     * Case-insensitive on [scheme]. No other hand-rolled `80`/`443`
     * default-port spelling may live in `app/src/main/` —
     * `DefaultPortRuleSingleOwnerSourceGrepTest` pins that.
     *
     * Consumed by:
     * - [schemeDefaultPortElided] (the elide-if-equals-default rendering);
     * - `ServerEnrollmentFacade.canonicalAuthorityOrNull` (its default-port
     *   strip) — both callers only ever pass http/https;
     * - [com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry.hostAndPort],
     *   which supplies its OWN `?: 443` fallback for the `-1`/unknown-scheme
     *   case (that ladder is HTTPS-only by construction and must not fail pin
     *   resolution on a malformed scheme — see its own call-site comment).
     */
    internal fun defaultPortFor(scheme: String): Int = when (scheme.lowercase()) {
        "https" -> 443
        "http" -> 80
        else -> -1
    }

    /**
     * Renders the ADMISSION URL string its
     * callers hand to [isAdmitted] (and, for
     * [com.voxmachinaaudio.player.network.trust.TlsFirstContactInspector],
     * the same string whose host it dials), with a default port elided iff it
     * equals the scheme's registered default (`:443` for https, `:80` for
     * http). Any other explicit port is always rendered. The default-port rule
     * is shared with `ServerEnrollmentFacade.canonicalAuthorityOrNull` via
     * [defaultPortFor] — one predicate, so the two sites cannot drift.
     *
     * Distinct from [authorityOf], which by its own documented Port rule NEVER
     * elides: [authorityOf] canonicalizes a fully-parsed [URL] for the enrolled
     * a2 MATCH. Enrollment stores a default-port endpoint portless
     * (`ServerEnrollmentFacade.canonicalAuthorityOrNull` → `https://host`), so
     * an admission URL carrying an explicit `:443` would canonicalize to a
     * DIFFERENT authority than the enrolled/provisional-window key and miss the
     * match — this helper is how a bare `(host, port)` caller keeps the two
     * spellings identical, replacing that caller's own copy of the
     * `if (port == 443)` test.
     *
     * **Does NOT normalize casing.** Host is emitted exactly as supplied (the
     * caller may still be dialing this host). This output is therefore NOT
     * itself a canonical identity — a caller comparing it against an enrolled
     * key MUST route it through [isAdmitted] (whose own [authorityOf] call
     * lower-cases for the match), never string-compare this output directly
     *.
     */
    internal fun schemeDefaultPortElided(scheme: String, host: String, port: Int): String {
        val schemeDefault = defaultPortFor(scheme)
        return if (port == schemeDefault) "$scheme://$host" else "$scheme://$host:$port"
    }
}
