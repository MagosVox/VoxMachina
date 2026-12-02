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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.isHeretical
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Native Petition — Gate C: source-structural + pure proofs for the campaign's negative
 * invariants (I-BP unreachability, DSD/DoP exclusion, realized-rate=0 → CODEC_FALLBACK, registry-free,
 * rate-equality decline). Source-structural by necessity (Law XIV): the runtime seams are
 * device-gated (no DAP / no native AAudio open in CI), so the proofs trace the assembled source the
 * way [ReleasedTrackTeardownSourceGrepTest] does — with comments and string literals stripped so
 * prose cannot fool a structural assertion. Where a pure assertion is available (the `isHeretical`
 * fork, the sentinel default), it is preferred over a grep.
 *
 * TA1 (what tested): (5) asserts BIT_PERFECT is not in the `isHeretical` fork AND that the only
 *   constructors of HereticalAAudioSink live in `heretical/session/` AND that PlaybackService gates
 *   heretical-pipeline acquisition on `policy.isHeretical()`. (6) asserts SinkSelector carries no
 *   DSD/DoP request logic and the petition's integer Case 1 is reached only for `!isFloat` sources
 *   (DSD-decimated is `isFloat=true` → float arm). (7) asserts the discovered-rate sentinel defaults
 *   to 0 and the factory floor is `penitentDiscoveredRateHz ?: CODEC_FALLBACK_SAMPLE_RATE_HZ`.
 *   (8) asserts no Build.MANUFACTURER / Build.MODEL in the petition decision path or the route cache.
 *   (9) asserts HereticalAAudioSink.open() declines on `realizedRate != requestedSampleRateHz`.
 *   (10) asserts HereticalReconnectWorker calls HereticalAAudioSink.resetRouteCache() on reconnect
 *   (clears the native per-route outcome cache so a swapped device behind the same id cannot mis-route).
 *   (11) asserts the native open() runs the deviceId flush guard `guardDeviceIdRouteCache(deviceId_)`
 *   BEFORE the route-cache lookup `lookupRouteMode(routeKey)` (call-site ordering proof).
 * TA2 (user-observable behavior protected) — per concern:
 *   - I-BP: a listener on BIT_PERFECT must never have their bits silently routed through the lossy
 *     heretical petition. [(5)]
 *   - DSD: a DSD file must not be fed through a PCM native petition that cannot preserve its markers. [(6)]
 *   - fallback rate: a hard-fail petition must not open the fallback AudioTrack at 0 Hz (silence / crash). [(7)]
 *   - registry-free: device identity must never gate the decision (no whitelist). [(8)]
 *   - rate-equality: an output that realizes a different rate must be declined, not silently ridden as
 *     "native." [(9)]
 *   - route-cache freshness: a reconnect / changed-or-reused deviceId must not ride a stale per-route
 *     cache entry → mis-route to the wrong physical device. [(10), (11)]
 * TA3 (semantics preserved): charter I-BP (Bit-Perfect untouched / structurally unreachable from the
 *   petition); campaign §VI (DSD/DoP excluded); §II heretical-fallback rate (null → CODEC_FALLBACK,
 *   never 0 Hz); §I.5 registry-free (the runtime rate-witness is the sole qualifier); §I.4 / §II the
 *   rate-equality gate as the conversion-disable equivalent; Native Petition Gate A/B route-cache
 *   coherence (deviceId flush guard FIRST; reconnect clears the cache before the fresh rate gate).
 */
class NativePetitionStructuralTest {

    // ── (5) I-BP NEGATIVE — BIT_PERFECT cannot reach the heretical petition ────────────────────

    @Test
    fun bitPerfect_isNotInTheHereticalFork() {
        // Pure proof: the fork discriminator excludes the sacred three. A BIT_PERFECT session never
        // takes the wayward (heretical/penitent) branch, so it never reaches the pipeline that owns
        // HereticalAAudioSink.
        assertFalse("BIT_PERFECT must NOT be heretical", FidelityPolicy.BIT_PERFECT.isHeretical())
        assertFalse("WIDE must NOT be heretical", FidelityPolicy.WIDE.isHeretical())
        assertFalse("SOURCE_MATCHING must NOT be heretical", FidelityPolicy.SOURCE_MATCHING.isHeretical())
        assertTrue("HERETICAL must be heretical", FidelityPolicy.HERETICAL.isHeretical())
        assertTrue("PENITENT must be heretical (the native-petition policy)", FidelityPolicy.PENITENT.isHeretical())
    }

    @Test
    fun playbackService_gatesHereticalAcquireOnIsHeretical() {
        // The service forks acquire on policy.isHeretical(): a !isHeretical policy (BIT_PERFECT etc.)
        // routes to acquireUsb, never acquireHeretical (which constructs the heretical pipeline that
        // owns HereticalAAudioSink). Structural witness of the fork.
        val svc = strip(readSource("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt"))
        assertTrue(
            "PlaybackService must fork heretical acquisition on policy.isHeretical() so BIT_PERFECT " +
                "routes to USB, never the heretical petition.",
            Regex("""policy\.isHeretical\(\)\s*&&\s*outputOwner\s*==\s*OutputOwner\.None""").containsMatchIn(svc),
        )
        assertTrue(
            "The !isHeretical branch must route to acquireUsb (the sacred USB/bit-perfect path).",
            Regex("""!policy\.isHeretical\(\)\s*&&\s*outputOwner\s*==\s*OutputOwner\.None""").containsMatchIn(svc),
        )
    }

    @Test
    fun hereticalAAudioSink_constructedOnlyWithinHereticalPackage() {
        // No BIT_PERFECT / USB-engine edge constructs HereticalAAudioSink. Every constructor call-site
        // lives under heretical/session/ (the wayward pipeline), reachable only via isHeretical().
        val engineHits = constructorHitsUnder("src/main/java/com/voxmachinaaudio/player/engine")
        val serviceHits = constructorHitsUnder("src/main/java/com/voxmachinaaudio/player/service")
        assertEquals(
            "No engine/* file may construct HereticalAAudioSink (would be a BIT_PERFECT→petition edge).",
            0, engineHits,
        )
        assertEquals(
            "No service/* file may construct HereticalAAudioSink directly.",
            0, serviceHits,
        )
        val hereticalHits = constructorHitsUnder("src/main/java/com/voxmachinaaudio/player/heretical")
        assertTrue(
            "HereticalAAudioSink must be constructed within the heretical package (sanity: the proof " +
                "is not vacuous because the constructor moved).",
            hereticalHits >= 1,
        )
    }

    // ── (6) DSD/DoP NEGATIVE — DSD/DoP never enters the native petition ─────────────────────────

    @Test
    fun sinkSelector_carriesNoDsdOrDopRequestLogic() {
        // The petition is PCM-only. DSD/DoP native playback routes through the USB-iso bit-perfect
        // engine (createDopSessionFromContext), structurally before the heretical pipeline. SinkSelector
        // must contain no DSD/DoP branching — a DoP marker cannot survive a SHARED PCM stage, so the
        // carrier-rate gate must never be asked to carry one.
        val sel = strip(readSource("src/main/java/com/voxmachinaaudio/player/heretical/session/SinkSelector.kt"))
        // No request-format branch keyed on a DSD/DoP marker (comments stripped, so the KDoc mention of
        // "DSD-decimated" in the isFloat doc does not count).
        assertFalse(
            "SinkSelector.decide must not branch on a DoP marker (no DoP carriage through the petition).",
            sel.contains("isDop") || sel.contains("DoP") || sel.contains("dopMarker"),
        )
        assertFalse(
            "SinkSelector.decide must not branch on a raw-DSD flag.",
            Regex("""\bisDsd\b""").containsMatchIn(sel),
        )
    }

    @Test
    fun integerPetition_reachedOnlyForNonFloatSource() {
        // Case 1 (the integer native petition) is gated on `!isFloatSource`. A DSD-decimated source is
        // isFloat=true (PCM float after decimation), so it lands on the float arm (Case 3/4), never the
        // integer petition. Structural witness of the !isFloat gate on the integer-passthrough Case 1.
        val sel = strip(readSource("src/main/java/com/voxmachinaaudio/player/heretical/session/SinkSelector.kt"))
        assertTrue(
            "SinkSelector must compute isFloatSource from format.isFloat.",
            sel.contains("val isFloatSource = format.isFloat"),
        )
        assertTrue(
            "The integer-passthrough Case 1 must be guarded by `!isFloatSource` (float/DSD-decimated " +
                "sources cannot enter the integer petition).",
            Regex("""if\s*\(!isFloatSource\s*&&\s*!dspActive\)""").containsMatchIn(sel),
        )
    }

    // ── (7) realized-rate = 0 → CODEC_FALLBACK (never 0 Hz) ────────────────────────────────────

    @Test
    fun discoveredRate_sentinelDefaultsToZero() {
        val sink = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioSink.kt"))
        assertTrue(
            "discoveredRealizedRateHz must default to 0 (the CODEC_FALLBACK sentinel) and be cleared to " +
                "0 at each open() entry, so a hard-fail / cached-Neither decline carries no usable rate.",
            sink.contains("private var discoveredRealizedRateHz: Int = 0"),
        )
        assertTrue(
            "open() must reset discoveredRealizedRateHz = 0 at entry.",
            sink.contains("discoveredRealizedRateHz = 0"),
        )
    }

    @Test
    fun fallbackFloor_isDiscoveredRateOrCodecFallback_never0() {
        val factory = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))
        assertTrue(
            "The AudioTrack fallback floor rate must be `penitentDiscoveredRateHz ?: " +
                "CODEC_FALLBACK_SAMPLE_RATE_HZ` — a null/absent discovered rate falls back to the codec " +
                "floor, never 0 Hz.",
            factory.contains("penitentDiscoveredRateHz ?: CODEC_FALLBACK_SAMPLE_RATE_HZ"),
        )
        assertTrue(
            "CODEC_FALLBACK_SAMPLE_RATE_HZ must be a real audio rate (the no-discovered-rate floor), not 0.",
            factory.contains("CODEC_FALLBACK_SAMPLE_RATE_HZ = 48_000"),
        )
    }

    // ── (8) Registry-free — no Build.MANUFACTURER / Build.MODEL in the decision path ───────────

    @Test
    fun petitionDecisionPath_hasNoDeviceModelRegistry() {
        val files = listOf(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/SinkSelector.kt",
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioSink.kt",
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt",
            "src/main/cpp/aaudio_sink.cpp",
        )
        for (rel in files) {
            val body = strip(readSource(rel))
            assertFalse(
                "$rel must not reference Build.MANUFACTURER (registry-free: the runtime rate-witness is " +
                    "the sole qualifier; no whitelist).",
                body.contains("Build.MANUFACTURER") || Regex("""\bMANUFACTURER\b""").containsMatchIn(body),
            )
            assertFalse(
                "$rel must not reference Build.MODEL (registry-free; no device whitelist).",
                body.contains("Build.MODEL"),
            )
        }
    }

    // ── (9) Rate-equality gate — a rate-divergent open is DECLINED, not accepted as native ─────

    @Test
    fun open_declinesOnRateDivergence() {
        val sink = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioSink.kt"))
        assertTrue(
            "open() must guard on `realizedRate != requestedSampleRateHz` — a rate-divergent open is the " +
                "resampling the petition refuses to ride silently.",
            Regex("""if\s*\(realizedRate\s*!=\s*requestedSampleRateHz\)""").containsMatchIn(sink),
        )
        assertTrue(
            "On rate divergence, open() must capture the discovered rate before close and set " +
                "RATE_NOT_HONORED.",
            sink.contains("discoveredRealizedRateHz = realizedRate") &&
                sink.contains("AAudioRefusalReason.RATE_NOT_HONORED"),
        )
        // The decline returns Result.failure (not success) — the divergent open is NOT accepted.
        val rawSink = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioSink.kt")
        val guardIdx = rawSink.indexOf("if (realizedRate != requestedSampleRateHz)")
        assertTrue("rate-divergence guard must exist", guardIdx >= 0)
        val tail = rawSink.substring(guardIdx, minOf(guardIdx + 900, rawSink.length))
        assertTrue(
            "The rate-divergence branch must return Result.failure (decline), never Result.success.",
            tail.contains("return Result.failure"),
        )
    }

    // ── (10) Reconnect route-cache clear — a reconnect flushes the native per-route outcome cache ──

    @Test
    fun hereticalReconnectWorker_clearsRouteCacheOnReconnect() {
        // A reconnect IS a (potential) route change: the worker must clear the native route-outcome
        // cache (HereticalAAudioSink.resetRouteCache()) so a stale per-route entry for the PRIOR
        // physical device cannot mis-route the fresh petition (the swapped-device-behind-same-id seam
        // the native deviceId guard cannot catch). If this call-site were deleted, the reconnect would
        // ride a stale cache → silent mis-route; this structural witness fails on that deletion.
        val worker = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalReconnectWorker.kt"))
        val resetHits = Regex("""HereticalAAudioSink\.resetRouteCache\(\)""").findAll(worker).count()
        assertTrue(
            "HereticalReconnectWorker must call HereticalAAudioSink.resetRouteCache() on reconnect " +
                "(clears the native per-route outcome cache before the fresh open re-runs the rate gate).",
            resetHits >= 1,
        )
    }

    // ── (11) deviceId route-cache flush guard precedes the cache lookup in open() ─────────────────

    @Test
    fun aaudioOpen_deviceIdGuard_precedesRouteCacheLookup() {
        // The native open() must run the deviceId-change flush guard (guardDeviceIdRouteCache) BEFORE
        // the route-cache lookup (lookupRouteMode) — otherwise a reused/changed deviceId could return a
        // stale-device cache hit and mis-route. Source-structural (comments stripped) ordering proof:
        // the guard call-site must precede the lookup call-site within AAudioSink::open().
        //
        // A stronger native host-build GTest (aaudio_host_build/) that exercises the cache at runtime is
        // an optional future deepening; here the call-site ordering is the device-independent witness.
        val cpp = strip(readSource("src/main/cpp/aaudio_sink.cpp"))

        // Scope to the open() body so a guard/lookup pairing elsewhere cannot satisfy the ordering.
        val openIdx = Regex("""aaudio_result_t\s+AAudioSink::open\s*\(\s*\)""").find(cpp)?.range?.first ?: -1
        assertTrue("AAudioSink::open() definition must exist (sanity: not vacuous)", openIdx >= 0)
        val openBody = cpp.substring(openIdx)

        val guardIdx  = openBody.indexOf("guardDeviceIdRouteCache(deviceId_)")
        val lookupIdx = openBody.indexOf("lookupRouteMode(routeKey)")
        assertTrue(
            "open() must invoke the deviceId flush guard guardDeviceIdRouteCache(deviceId_).",
            guardIdx >= 0,
        )
        assertTrue(
            "open() must invoke the route-cache lookup lookupRouteMode(routeKey).",
            lookupIdx >= 0,
        )
        assertTrue(
            "guardDeviceIdRouteCache(deviceId_) must precede lookupRouteMode(routeKey) in open() — the " +
                "deviceId flush guard runs FIRST so a reused/changed id cannot return a stale-device hit.",
            guardIdx < lookupIdx,
        )
    }

    // ── Gate G (12) — Native per-mode rate gate: loop continues on rate-miss, does not break ────

    @Test
    fun aaudioOpen_perModeRateGate_closesAndContinuesOnRateMiss() {
        // The native loop must close the stream AND issue `continue` (try next mode) when
        // realizedSampleRate_ != requestedSampleRate_, NOT break (which would commit a rate-
        // mismatched winner and poison the route cache to that mode).  The fix lives AFTER the
        // format gate and BEFORE the `wonMode = ...; break` acceptance.
        val cpp = strip(readSource("src/main/cpp/aaudio_sink.cpp"))

        // Scope to open() body to exclude noise from elsewhere.
        val openIdx = Regex("""aaudio_result_t\s+AAudioSink::open\s*\(\s*\)""").find(cpp)?.range?.first ?: -1
        assertTrue("AAudioSink::open() must exist", openIdx >= 0)
        val openBody = cpp.substring(openIdx)

        // The rate-equality check gate must be present.
        assertTrue(
            "open() must gate on realizedSampleRate_ != requestedSampleRate_ per mode (Gate G).",
            openBody.contains("realizedSampleRate_ != requestedSampleRate_"),
        )
        // After the rate-miss, close the stream and continue (not break).
        val rateMissIdx = openBody.indexOf("realizedSampleRate_ != requestedSampleRate_")
        val after = openBody.substring(rateMissIdx, minOf(rateMissIdx + 500, openBody.length))
        assertTrue(
            "Gate G rate-miss path must call AAudioStream_close (stream open-never-started).",
            after.contains("AAudioStream_close"),
        )
        assertTrue(
            "Gate G rate-miss path must issue `continue` (try next mode), not `break`.",
            Regex("""continue\s*;""").containsMatchIn(after),
        )
    }

    @Test
    fun aaudioOpen_handleSuccess_impliesRealizedRateEqualsRequestedRate() {
        // Invariant: handle returned => realizedRate == requestedRate (Gate G native guarantee).
        // After Gate G, the only way to exit the loop with a non-null stream is via the
        // `wonMode = ...; break` path, which is reached ONLY after BOTH format AND rate are matched.
        // Source-structural witness: the `wonMode` assignment + break must come AFTER the rate gate
        // (both checks gate the same stream before accepting it).
        val cpp = strip(readSource("src/main/cpp/aaudio_sink.cpp"))
        val openIdx = Regex("""aaudio_result_t\s+AAudioSink::open\s*\(\s*\)""").find(cpp)?.range?.first ?: -1
        assertTrue("AAudioSink::open() must exist", openIdx >= 0)
        val openBody = cpp.substring(openIdx)

        val rateMissIdx = openBody.indexOf("realizedSampleRate_ != requestedSampleRate_")
        val wonModeIdx  = openBody.indexOf("wonMode = (realizedSharingMode_")
        assertTrue("Gate G rate miss check must exist in open()", rateMissIdx >= 0)
        assertTrue("wonMode assignment (loop acceptance) must exist in open()", wonModeIdx >= 0)
        assertTrue(
            "wonMode assignment (acceptance) must come AFTER the rate-equality gate — a mode " +
                "can only win if it passed BOTH format AND rate checks.",
            wonModeIdx > rateMissIdx,
        )
    }

    @Test
    fun aaudioOpen_tlsDeclinedRateReset_atOpenEntry() {
        // tls_lastDeclinedRealizedRate must be reset to 0 at open() entry so a fresh open()
        // cannot inherit a stale rate from a previous call on the same thread.
        val cpp = strip(readSource("src/main/cpp/aaudio_sink.cpp"))
        val openIdx = Regex("""aaudio_result_t\s+AAudioSink::open\s*\(\s*\)""").find(cpp)?.range?.first ?: -1
        assertTrue("AAudioSink::open() must exist", openIdx >= 0)
        val openBody = cpp.substring(openIdx)
        assertTrue(
            "open() must reset tls_lastDeclinedRealizedRate = 0 at entry (stale-rate prevention).",
            openBody.contains("tls_lastDeclinedRealizedRate = 0"),
        )
    }

    @Test
    fun hereticalAAudioSink_handleLeZero_readsDeclinedRateBeforeErrorCode() {
        // Kotlin's handle<=0 path (Gate G): must call nativeGetLastDeclinedRealizedRate() FIRST,
        // and if non-zero: set discoveredRealizedRateHz + RATE_NOT_HONORED (not Other/INTERNAL).
        val sink = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioSink.kt")
        val stripped = strip(sink)

        // The getter must be called in the handle<=0 branch.
        assertTrue(
            "handle<=0 path must call nativeGetLastDeclinedRealizedRate() (Gate G TLS getter).",
            stripped.contains("nativeGetLastDeclinedRealizedRate()"),
        )
        // When non-zero: set RATE_NOT_HONORED (not Other/INTERNAL for this case).
        assertTrue(
            "handle<=0 path must assign AAudioRefusalReason.RATE_NOT_HONORED on non-zero declined rate.",
            stripped.contains("AAudioRefusalReason.RATE_NOT_HONORED"),
        )
        // When non-zero: set discoveredRealizedRateHz to the declined rate.
        assertTrue(
            "handle<=0 path must assign discoveredRealizedRateHz = declinedRate.",
            stripped.contains("discoveredRealizedRateHz = declinedRate"),
        )
        // Ordering: nativeGetLastDeclinedRealizedRate must appear before nativeGetSynchronousOpenError
        // in the handle<=0 block (rate-miss path checked first).
        val declinedRateIdx = stripped.indexOf("nativeGetLastDeclinedRealizedRate()")
        val errorCodeIdx    = stripped.indexOf("nativeGetSynchronousOpenError()")
        assertTrue("nativeGetLastDeclinedRealizedRate() must exist in handle<=0 block", declinedRateIdx >= 0)
        assertTrue("nativeGetSynchronousOpenError() must still exist for hard-fail case", errorCodeIdx >= 0)
        assertTrue(
            "nativeGetLastDeclinedRealizedRate() must be called BEFORE nativeGetSynchronousOpenError() " +
                "in the handle<=0 block (rate-miss is checked first).",
            declinedRateIdx < errorCodeIdx,
        )
    }

    @Test
    fun hereticalAAudioSink_hasExternalDeclaration_forLastDeclinedRealizedRate() {
        // The external fun declaration must exist so the Kotlin compiler generates the JNI binding.
        val sink = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioSink.kt"))
        assertTrue(
            "HereticalAAudioSink must declare `external fun nativeGetLastDeclinedRealizedRate(): Int`.",
            Regex("""external\s+fun\s+nativeGetLastDeclinedRealizedRate\s*\(\s*\)\s*:\s*Int""")
                .containsMatchIn(sink),
        )
    }

    @Test
    fun aaudioOpen_kotlinRateGate_isDefensiveAssert_notPrimary() {
        // Gate G: the Kotlin rate gate must be KEPT as a defensive assert (native contract
        // violation detector) but must NOT be the PRIMARY gate.  Structural witness: the block
        // still guards on realizedRate != requestedSampleRateHz, but its log line must contain a
        // native-contract-violation signal (not just the old "declining native petition" copy).
        val sink = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAAudioSink.kt")
        assertTrue(
            "Kotlin defensive assert must still guard realizedRate != requestedSampleRateHz (kept as " +
                "native-contract-violation detector per Gate G).",
            sink.contains("if (realizedRate != requestedSampleRateHz)"),
        )
        assertTrue(
            "Kotlin defensive assert must log a native contract violation message (not the old primary " +
                "decline copy) so the distinction is auditable.",
            sink.contains("NATIVE CONTRACT VIOLATION"),
        )
    }

    // ── Gate H (13) — ring starvation fix: computeRingCapacityFrames clamp removed ─────────────

    @Test
    fun aaudioSinkH_computeRingCapacity_noCap2048InStandardBranch() {
        // Gate H: the 2048 cap is removed from the ≥128 branch.  Source-structural witness:
        // the standard branch must NOT contain `2048` as a cap value — the function returns
        // `framesPerBurst * 4` unconditionally for burst ≥ 128.
        //
        // Fed Ring Gate 1: the function now takes 3 args (framesPerBurst, realizedSampleRateHz,
        // floorMs) and returns max(burstDerived, timeFloor) — the time-floor lives INSIDE the
        // pure function (one truth site) so estimatedRingLatencyMs stays honest.
        // Structural witness: the new 3-arg signature must be present and the ≥128 burst-derived
        // path must still be `framesPerBurst * 4` (no cap reintroduced).
        val cpp = strip(readSource("src/main/cpp/aaudio_sink.h"))
        // Find the computeRingCapacityFrames function (3-arg signature — Fed Ring Gate 1).
        val fnIdx = cpp.indexOf("inline int32_t computeRingCapacityFrames")
        assertTrue("computeRingCapacityFrames must exist in aaudio_sink.h", fnIdx >= 0)
        // Take a generous window past the function declaration to capture its body.
        val fnBody = cpp.substring(fnIdx, minOf(fnIdx + 1200, cpp.length))
        // Fed Ring Gate 1: the function must accept 3 parameters.
        assertTrue(
            "Fed Ring Gate 1: computeRingCapacityFrames must take 3 args " +
                "(framesPerBurst, realizedSampleRateHz, floorMs) — one truth site for the ring floor.",
            fnBody.contains("realizedSampleRateHz") && fnBody.contains("floorMs"),
        )
        assertFalse(
            "Gate H: the ≥128 branch must NOT cap at 2048 — `return candidate > 2048 ? 2048 : candidate` " +
                "or any equivalent `min(…,2048)` must be gone.",
            fnBody.contains("> 2048") || fnBody.contains(">2048"),
        )
        // The burst-derived ≥128 path must still be `framesPerBurst * 4` (no cap reintroduced).
        assertTrue(
            "Gate H: the ≥128 branch must produce `framesPerBurst * 4` (no cap); " +
                "stored as burstDerived = framesPerBurst * 4.",
            fnBody.contains("framesPerBurst * 4"),
        )
        // The time-floor must use int64 multiply to avoid overflow at high rates.
        assertTrue(
            "Fed Ring Gate 1: the time-floor multiply must use int64_t cast to avoid overflow " +
                "at high rates (e.g. 352800 × 150 would overflow int32).",
            fnBody.contains("int64_t"),
        )
    }

    @Test
    fun aaudioSinkH_framesPerBurstCeilingClamp_presentInOpenCpp() {
        // Gate H [P1]: the ceiling clamp `if (framesPerBurst_ > 16384) framesPerBurst_ = 16384`
        // must exist in open() so a pathological HAL cannot cause a tens-of-MB ring allocation.
        val cpp = strip(readSource("src/main/cpp/aaudio_sink.cpp"))
        val openIdx = Regex("""aaudio_result_t\s+AAudioSink::open\s*\(\s*\)""").find(cpp)?.range?.first ?: -1
        assertTrue("AAudioSink::open() must exist", openIdx >= 0)
        val openBody = cpp.substring(openIdx)
        assertTrue(
            "Gate H: open() must ceiling-clamp framesPerBurst_ to 16384 to bound ring alloc.",
            openBody.contains("framesPerBurst_ > 16384"),
        )
        assertTrue(
            "Gate H: the ceiling clamp must assign framesPerBurst_ = 16384 when exceeded.",
            openBody.contains("framesPerBurst_ = 16384"),
        )
    }

    @Test
    fun aaudioSinkJni_nativeStart_hasTryCatchAtJniBoundary() {
        // Gate H JNI crash firewall: nativeStart must wrap sink->start() in try/catch(std::exception)
        // so a std::system_error from the watchdog thread ctor (pthread_create EAGAIN) cannot cross
        // the extern "C" boundary → std::terminate → SIGABRT.
        val jni = strip(readSource("src/main/cpp/aaudio_sink_jni.cpp"))
        // Scope to nativeStart function body.
        val fnIdx = jni.indexOf("Java_com_voxmachinaaudio_player_heretical_session_HereticalAAudioSink_nativeStart")
        assertTrue("nativeStart JNI entry point must exist", fnIdx >= 0)
        val fnBody = jni.substring(fnIdx, minOf(fnIdx + 1200, jni.length))
        assertTrue(
            "nativeStart must wrap sink->start() in a try block (JNI crash firewall).",
            fnBody.contains("try {"),
        )
        assertTrue(
            "nativeStart must catch std::exception (covers std::system_error from watchdog thread ctor).",
            fnBody.contains("catch (const std::exception&"),
        )
        // Must return a non-zero error code from the catch block, not rethrow.
        assertTrue(
            "nativeStart catch block must return an error code (not rethrow across extern \"C\").",
            fnBody.contains("return -1"),
        )
        // Must NOT contain teardown in the catch (double-teardown prevention).
        assertFalse(
            "nativeStart catch block must NOT call AAudioStream_close/stop (factory close() does it — " +
                "adding it here would double-tear-down per Gate H campaign doc).",
            fnBody.contains("AAudioStream_close") || fnBody.contains("sink->close()"),
        )
    }

    // ── Helpers (precedent: ReleasedTrackTeardownSourceGrepTest) ───────────────────────────────

    /** Count HereticalAAudioSink( constructor call-sites under [relDir], with comments + strings
     *  stripped so a doc/log mention cannot inflate the count. Excludes the declaring file itself. */
    private fun constructorHitsUnder(relDir: String): Int {
        val root = repoFile(relDir) ?: return 0
        if (!root.exists()) return 0
        var hits = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            // The declaring file (HereticalAAudioSink.kt) defines the class; `class HereticalAAudioSink(`
            // is a declaration, not a construction — exclude it.
            if (f.name == "HereticalAAudioSink.kt") return@forEach
            val code = stripStrings(strip(f.readText()))
            hits += Regex("""HereticalAAudioSink\(""").findAll(code).count()
        }
        return hits
    }

    /** Blanks line comments and block comments (KDoc included) in ONE left-to-right pass that consumes strings (raw triple-quoted included)
     *  and char literals whole, so a comment opener inside one opens nothing, and a line comment is never read for a block opener. */
    private fun strip(src: String): String =
        Regex("""\x22{3}[\s\S]*?\x22{3}|\x22[^\x22\\\n]*+(?:\\.[^\x22\\\n]*+)*+\x22|'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'|//[^\n]*|/\*[\s\S]*?\*/""")
            .replace(src) { if (it.value.startsWith("//")) "" else if (it.value.startsWith("/*")) " " else it.value }

    /** [strip] with double-quoted string literals blanked (for call-site counting only).
     * Unrolled-possessive form: the naive `"(\\.|[^"\\])*"` recurses once per character
     * in java.util.regex and overflows the stack on files with multi-thousand-character
     * spans between quotes (first hit: post-SNC-harvest engine/service files, 2026-08-25). */
    private fun stripStrings(src: String): String =
        src.replace(Regex(""""[^"\\]*+(?:\\.[^"\\]*+)*+""""), "\"\"")

    private fun repoFile(rel: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f
            dir = dir.parentFile
        }
        return null
    }

    private fun readSource(rel: String): String =
        repoFile(rel)?.readText() ?: throw IllegalStateException("source not found: $rel")
}
