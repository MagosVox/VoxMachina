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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Discerned Cadence — Gate 1 pins (campaign doc §6b, WL-PIN-1).
 *
 * `usb_iso_transport.cpp` is native and unreachable from a JVM unit test any
 * other way; production source is parsed as text and structural invariants
 * are asserted by literal signature, never by line number — the established
 * `*SourceGrepTest` idiom (see [MeasuredIdleSourceGrepTest],
 * [SingleLifecycleSourceGrepTest]).
 *
 * ## Fabricator note on two pins adapted from the campaign document's literal
 * wording (both documented in the Gate 1 report; both preserve the INVARIANT
 * the campaign document names, not merely the wording)
 *
 * (1) **DecodeFeedbackSample / DiscoverFeedbackShift call site.** §2 B2 says
 *     "Call both pure functions DIRECT from `ProcessReapedFeedbackUrb` and
 *     from the harness". §6a's own accessor description — "the extracted
 *     body that `ProcessReapedFeedbackUrb` calls after it has read
 *     status/actual/buffer" — requires `TestHarness_FeedFeedbackSample(buf,
 *     len)` to drive a body separate from the URB-loop mechanics (status/
 *     actual/buffer are read OFF an URB, which the harness has none of).
 *     The two documents are only reconcilable by one extraction:
 *     `ProcessFeedbackSampleLocked(status, actual, buf)` holds the decode/
 *     discovery/band/convergence body; `ProcessReapedFeedbackUrb` calls it
 *     DIRECT (no replicated logic in the reap loop); the harness calls the
 *     SAME function DIRECT. `DecodeFeedbackSample`/`DiscoverFeedbackShift`
 *     are therefore called from `ProcessFeedbackSampleLocked`, not literally
 *     inline in `ProcessReapedFeedbackUrb`'s own text — the DIRECT chain
 *     Scrutator SF-6 cares about (no replicated logic anywhere) is intact.
 * (2) **STRUCK (Rite of the Prompt Follower, STICKY-BAND).** Formerly
 *     documented the raw `g_feedback_trusted = false` site pair (Scrutator
 *     SF-5) across `ResetFeedbackTrustStateLocked` and the now-struck
 *     `LoseFeedbackTrustLocked`. Trust is now a one-way latch — there is no
 *     loss helper left, so `g_feedback_trusted = false` has exactly ONE raw
 *     assignment site file-wide, inside `ResetFeedbackTrustStateLocked`'s own
 *     body (the per-open reset). The former pin (d) this note supported is
 *     struck below; the struck-symbol census now lives in
 *     `StickyFollowerSourceGrepTest`.
 *
 * ## Pin inventory
 *
 * (a) No `actual < g_feedback_packet_size_actual` comparison survives
 *     anywhere in the file (B1 — the width gate is now `actual == 0`).
 * (b) `kFeedbackBandPercent = 0.02` still declared exactly once (INV-2 —
 *     the band is unchanged by this rite).
 * (c) **STRUCK (Rite of the Prompt Follower, STICKY-BAND).** Formerly pinned
 *     `kMaxDiscoveryRearms = 2` and `kStableTrustSamples = 4096`, both struck
 *     along with the re-arm/stable-lock counters they bounded — trust never
 *     falls back, so there is no re-arm budget or stable-lock forgiveness
 *     left to pin. See `StickyFollowerSourceGrepTest`'s struck-symbol census.
 * (d) **STRUCK (Rite of the Prompt Follower, STICKY-BAND).** Formerly pinned
 *     `LoseFeedbackTrustLocked(` as the sole loss routine (called from
 *     exactly two sites) and the two-site raw `g_feedback_trusted = false`
 *     count. The function is struck outright; `ResetFeedbackTrustStateLocked`
 *     is now the SOLE owner of the reset (see note (2) above and pin (p)
 *     below, which no longer counts a `LoseFeedbackTrustLocked` site either).
 *     See `StickyFollowerSourceGrepTest`'s struck-symbol census.
 * (e) `kDiagArrayLength` (native) and `DIAG_ARRAY_LENGTH` (Kotlin) literals
 *     are equal (INV-7); the three new `DIAG_*` names each appear at least
 *     once in `NativeUsbByteSink.kt`.
 * (f) `feedbackWidthRequested` is present in `TransportConfig.kt` and
 *     ABSENT from `TransportDiagnostics.kt` (Law T4 — static, not periodic);
 *     computed via `UsbIsoMath.feedbackWidthRequested(` at exactly four
 *     `SessionFactory.kt` call sites (the four session-assembly functions).
 * (g) `UsbIsoMath.feedbackWidthRequested`'s clamp literal equals native
 *     `kFeedbackBufferSize`; its fallback table equals
 *     `NativeUsbByteSink.kt`'s `feedbackPacketSize` speed-class `when`
 *     (Scrutator SF-4 drift guard).
 * (h) `feedbackDiscoveryPermitted` is the LAST named parameter of both the
 *     Kotlin `external fun nativeOpenIsoOutput` and the native JNIEXPORT
 *     signature (Scrutator SF-1 / fresh Logis Q8 — a positional slip here is
 *     silent argument misalignment, not a link error).
 * (i) `DecodeFeedbackSample(` and `DiscoverFeedbackShift(` are each DEFINED
 *     exactly once and each CALLED exactly once, from
 *     `ProcessFeedbackSampleLocked` (see note (1) above); `ProcessReapedFeedbackUrb`
 *     calls `ProcessFeedbackSampleLocked(` exactly once — no decode/discovery
 *     logic inline in the reap loop (Scrutator SF-6, DIRECT not REPLICATED).
 *
 * ## rev4 fold-wave pins (j)-(n)
 *
 * (j) The native F1-gate assignment reads `feedback_discovery_permitted == 1`
 *     (fail-CLOSED at the ABI); the literal `feedback_discovery_permitted != 0`
 *     (fail-open) appears nowhere in the file (F-7).
 * (k) `FeedbackDiscoveryState.fromNative(` is called in `NativeUsbByteSink.kt`
 *     — the discovery-state int is decoded to the typed enum ONCE, at the
 *     sink boundary, not re-mapped at every consumer (F-8).
 * (l) `AdvancedDiagnosticsScreen.kt` contains no integer-literal-to-label
 *     `when` arm of the form `-> "LOCKED"` or `-> "EXHAUSTED"` — the screen
 *     renders the typed enum's own `.name`, not a hand-copied mapping (F-8).
 * (m) `UsbIsoMath.feedbackWidthRequested(` is called with `speedClass = profile.usbSpeedClass`
 *     (never `spec.usbSpeedClass`) at all four `SessionFactory.kt` call
 *     sites — the same source `NativeUsbByteSink.kt` reads for its own
 *     `feedbackPacketSize` fallback, the rule this replicates (F-11).
 * (n) `SyncType.toNativeSyncType()` — the mapping to native's raw ABI
 *     encoding — is called exactly once across ALL production `app/src/main`
 *     Kotlin outside its own definition, and that sole call site is
 *     `NativeUsbByteSink.kt`; `UsbIsoMath.kt` contains neither the
 *     re-hardcoded literal `syncTypeAsyncFb` nor a `== 1`/`!= 1` sync-type
 *     comparison — its gate compares the typed `SyncType.ASYNCHRONOUS`
 *     directly, with no second hand-copied ABI mapping (F-12, architect
 *     re-verify P1-ARCH-RV-1).
 *
 * ## Gate 2 pins (o)-(p) — campaign doc §14.3/§14.6, WL-PIN-1
 *
 * (o) Inside the band-rejection branch, the pre-trust convergence reset is
 *     guarded by `!g_feedback_trusted && g_feedback_anomaly_streak >= kTrustLossThreshold`
 *     — B8 (Gate 2): a pre-trust anomaly streak below `kTrustLossThreshold`
 *     (16) must leave `g_convergence_count` untouched. No bare
 *     `if (!g_feedback_trusted) { g_convergence_count = 0; }` (the sealed
 *     Gate 1 B7 reset this fold strikes) survives anywhere in the file.
 *     `kTrustLossThreshold = 16` is declared exactly once — the constant B8
 *     reuses is the SAME constant that already gated trust loss (Antecessor
 *     skip, campaign doc §14.2 — "reuses B3's already-cited threshold").
 * (p) `g_convergence_shift` (F-13) is declared exactly once. At the
 *     lock-establishing site inside `ProcessFeedbackSampleLocked`'s
 *     discovery branch, the clause `shift != g_convergence_shift` gates the
 *     credit purge and precedes the unconditional `g_convergence_shift = shift`
 *     assignment — a re-lock on a DIFFERENT shift than the one the current
 *     convergence credit accrued under purges it (and the EMA seed); a
 *     re-lock on the SAME shift is a no-op on both. **Narrowed (Rite of the
 *     Prompt Follower, STICKY-BAND):** the reset `g_convergence_shift = 0`
 *     now has exactly ONE raw owning site file-wide —
 *     `ResetFeedbackTrustStateLocked`'s own signature-located body (the
 *     per-open reset `InitFeedbackDrainLocked` calls at the top of every
 *     open) — `LoseFeedbackTrustLocked`'s former sibling reset site is
 *     struck along with the function itself (no trust-loss event survives to
 *     reset anything). `TestHarness_ResetFeedbackTrustState` makes the SAME
 *     `ResetFeedbackTrustStateLocked()` call — this is the file's own
 *     established DIRECT-not-REPLICATED shape for this exact reset (note (2)
 *     above): the harness function does not hand-copy the reset, it calls
 *     the one function that owns it.
 */
class DiscernedCadenceSourceGrepTest {

    // ─── Source readers (MeasuredIdleSourceGrepTest idiom) ─────────────────

    private fun readSource(relPath: String, notFoundName: String): String {
        val paths = listOf(
            "app/src/main/$relPath",
            "src/main/$relPath",
        )
        return paths.asSequence()
            .map { java.io.File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?.replace("\r\n", "\n")
            ?: error("$notFoundName not found — check working directory is project/module root.")
    }

    private val cppSource: String by lazy { readSource("cpp/usb_iso_transport.cpp", "usb_iso_transport.cpp") }
    private val bridgeSource: String by lazy { readSource("java/com/voxmachinaaudio/player/audio/UsbIsoJniBridge.kt", "UsbIsoJniBridge.kt") }
    private val sinkSource: String by lazy { readSource("java/com/voxmachinaaudio/player/audio/NativeUsbByteSink.kt", "NativeUsbByteSink.kt") }
    private val transportConfigSource: String by lazy { readSource("java/com/voxmachinaaudio/player/audio/TransportConfig.kt", "TransportConfig.kt") }
    private val transportDiagnosticsSource: String by lazy { readSource("java/com/voxmachinaaudio/player/audio/TransportDiagnostics.kt", "TransportDiagnostics.kt") }
    private val usbIsoMathSource: String by lazy { readSource("java/com/voxmachinaaudio/player/audio/UsbIsoMath.kt", "UsbIsoMath.kt") }
    private val sessionFactorySource: String by lazy { readSource("java/com/voxmachinaaudio/player/engine/session/SessionFactory.kt", "SessionFactory.kt") }
    private val screenSource: String by lazy { readSource("java/com/voxmachinaaudio/player/ui/screens/AdvancedDiagnosticsScreen.kt", "AdvancedDiagnosticsScreen.kt") }

    /** Every `.kt` file under the production `app/src/main/java` tree (or `src/main/java`
     *  when run from the module root), keyed by its forward-slash-normalized path, each
     *  value already comment-stripped — used only by pin (n), which is a whole-tree census
     *  (`toNativeSyncType()` may be called from anywhere, not one signature-located file). */
    private val allMainKotlinSources: Map<String, String> by lazy {
        val roots = listOf(
            java.io.File("app/src/main/java"),
            java.io.File("src/main/java"),
        )
        val root = roots.firstOrNull { it.exists() }
            ?: error("app/src/main/java not found — check working directory is project/module root.")
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .associate { file ->
                file.path.replace('\\', '/') to stripCommentLines(file.readText().replace("\r\n", "\n"))
            }
    }

    // ─── (a) width gate: no actual < g_feedback_packet_size_actual survives ─

    /**
     * TA1 (what tested): `usb_iso_transport.cpp`, stripped of comment lines,
     *   contains zero occurrences of the literal `actual < g_feedback_packet_size_actual`.
     *
     * TA2 (user-observable): A width-lying device (declared width != arrived
     *   width) no longer has every feedback reap silently discarded as an
     *   "empty" completion — its feedback rate is decoded and can converge,
     *   instead of the DAC's buffer slipping against the phone's clock and
     *   producing a periodic click over a long track.
     *
     * TA3 (semantics): Campaign doc §2 B1 (decode by arrival); WL-PIN-1 §6b
     *   pin (a).
     */
    @Test
    fun `pin a - width gate no longer compares actual against the declared packet size`() {
        val stripped = stripCommentLines(cppSource)
        assertEquals(
            "usb_iso_transport.cpp must contain no 'actual < g_feedback_packet_size_actual' " +
                "comparison — B1 makes the width gate arrival-only (actual == 0)",
            0, stripped.split("actual < g_feedback_packet_size_actual").size - 1,
        )
    }

    // ─── (b) kFeedbackBandPercent unchanged (INV-2) ─────────────────────────

    /**
     * TA1 (what tested): `usb_iso_transport.cpp`, stripped of comments,
     *   declares the literal `kFeedbackBandPercent = 0.02` exactly once.
     *
     * TA2 (user-observable): The ±2% acceptance band that decides whether a
     *   feedback reading is trusted is unchanged by this rite — a device
     *   that trusted feedback at a given tolerance before this rite trusts
     *   it at the identical tolerance after.
     *
     * TA3 (semantics): Campaign doc §3 INV-2 (band unchanged); WL-PIN-1 §6b
     *   pin (b).
     */
    @Test
    fun `pin b - kFeedbackBandPercent stays 0_02, declared once`() {
        val stripped = stripCommentLines(cppSource)
        assertEquals(
            "usb_iso_transport.cpp must declare 'kFeedbackBandPercent = 0.02' exactly once",
            1, stripped.split("kFeedbackBandPercent = 0.02").size - 1,
        )
    }

    // ─── (c) kMaxDiscoveryRearms = 2, kStableTrustSamples = 4096 ────────────

    // Pin (c) — STRUCK (Rite of the Prompt Follower, STICKY-BAND). Formerly
    // pinned `kMaxDiscoveryRearms = 2` and `kStableTrustSamples = 4096`, both
    // struck along with the re-arm/stable-lock counters they bounded — trust
    // is a one-way latch now, so there is no re-arm budget or stable-lock
    // forgiveness left to pin. See `StickyFollowerSourceGrepTest`'s
    // struck-symbol census for the corresponding negative assertion.

    // ─── (d) single loss helper, SF-5's actual invariant — STRUCK below ─────

    // Pin (d) — STRUCK (Rite of the Prompt Follower, STICKY-BAND). Formerly
    // pinned `LoseFeedbackTrustLocked(` as the sole loss routine (defined
    // once, called from exactly two sites) and the two-site raw
    // `g_feedback_trusted = false` count. The function is struck outright —
    // trust is a one-way latch, there is no loss routine left to be "sole".
    // `ResetFeedbackTrustStateLocked` is now the ONLY owner of the raw reset
    // (see note (2) in the class KDoc above); the struck-symbol census for
    // `LoseFeedbackTrustLocked` itself lives in
    // `StickyFollowerSourceGrepTest`.

    // ─── (e) diag array length parity + the three new DIAG_ names read ──────

    /**
     * TA1 (what tested): `usb_iso_transport.cpp` declares
     *   `kDiagArrayLength              = 38`; `UsbIsoJniBridge.kt` declares
     *   `DIAG_ARRAY_LENGTH             = 38`; `NativeUsbByteSink.kt` reads
     *   `DIAG_FEEDBACK_WIDTH_ARRIVED`, `DIAG_FEEDBACK_SHIFT`, and
     *   `DIAG_FEEDBACK_DISCOVERY_STATE` each at least once.
     *
     * TA2 (user-observable): The diagnostics array length native allocates
     *   and the length Kotlin expects never silently drift apart — a drift
     *   would either truncate real diagnostic fields or read garbage into
     *   the "FB Format" line and the text export, undetected until a user
     *   or the Regent noticed a wrong number.
     *
     * TA3 (semantics): Campaign doc §3 INV-7 (diagnostics mirror); WL-PIN-1
     *   §6b pin (e).
     */
    @Test
    fun `pin e - kDiagArrayLength equals DIAG_ARRAY_LENGTH and the three new fields are read`() {
        assertTrue(
            "usb_iso_transport.cpp must declare 'kDiagArrayLength              = 38'",
            stripCommentLines(cppSource).contains("kDiagArrayLength              = 38"),
        )
        assertTrue(
            "UsbIsoJniBridge.kt must declare 'DIAG_ARRAY_LENGTH             = 38'",
            stripCommentLines(bridgeSource).contains("DIAG_ARRAY_LENGTH             = 38"),
        )

        val strippedSink = stripCommentLines(sinkSource)
        for (name in listOf(
            "DIAG_FEEDBACK_WIDTH_ARRIVED",
            "DIAG_FEEDBACK_SHIFT",
            "DIAG_FEEDBACK_DISCOVERY_STATE",
        )) {
            assertTrue(
                "NativeUsbByteSink.kt must read UsbIsoJniBridge.$name at least once",
                strippedSink.contains(name),
            )
        }
    }

    // ─── (f) feedbackWidthRequested: TransportConfig-only, 4 assembly sites ─

    /**
     * TA1 (what tested): `TransportConfig.kt` declares
     *   `val feedbackWidthRequested`; `TransportDiagnostics.kt` contains
     *   zero occurrences of `feedbackWidthRequested`; `SessionFactory.kt`
     *   calls `UsbIsoMath.feedbackWidthRequested(` at exactly four sites.
     *
     * TA2 (user-observable): The requested feedback width is a fact about
     *   what will be asked for over the wire, settled once when a session
     *   is assembled — the [TRANSPORT CONFIG] section of a diagnostics
     *   export never shows two different requested widths for the same
     *   still-open session (which would happen if this were periodic
     *   state that could be recomputed mid-stream).
     *
     * TA3 (semantics): Sub-charter Law T4 (static configuration is not a
     *   periodic diagnostic); campaign doc §2 B5; WL-PIN-1 §6b pin (f).
     */
    @Test
    fun `pin f - feedbackWidthRequested is a TransportConfig-only static field computed at four SessionFactory sites`() {
        assertTrue(
            "TransportConfig.kt must declare 'val feedbackWidthRequested'",
            stripCommentLines(transportConfigSource).contains("val feedbackWidthRequested"),
        )
        assertEquals(
            "TransportDiagnostics.kt must NOT declare feedbackWidthRequested — it is a " +
                "static field (Law T4), not a periodic one",
            0, stripCommentLines(transportDiagnosticsSource).split("feedbackWidthRequested").size - 1,
        )

        val callToken = "UsbIsoMath.feedbackWidthRequested("
        val stripped = stripCommentLines(sessionFactorySource)
        assertEquals(
            "SessionFactory.kt must call '$callToken' at exactly four sites (the four " +
                "session-assembly functions — Law T4)",
            4, stripped.split(callToken).size - 1,
        )
    }

    // ─── (g) drift guard: clamp literal + fallback table census pins ────────

    /**
     * TA1 (what tested): Native declares `kFeedbackBufferSize = 4`;
     *   `UsbIsoMath.feedbackWidthRequested` clamps with `minOf(raw, 4)`,
     *   prefers the descriptor over the fallback, and its speed-class
     *   fallback `when (FULL/HIGH/SUPER -> n)` triplet is IDENTICAL to
     *   `NativeUsbByteSink.kt`'s `feedbackPacketSize` table.
     *
     * TA2 (user-observable): The requested-width number a user (or the
     *   Regent, bench-comparing an export) sees in diagnostics is
     *   guaranteed to match the width the transport will actually request
     *   over the wire on the same device — the Kotlin replica of native's
     *   rule cannot silently drift from what native itself does.
     *
     * TA3 (semantics): Scrutator SF-4 drift guard, cited in campaign doc §2
     *   B5; WL-PIN-1 §6b pin (g).
     */
    @Test
    fun `pin g - UsbIsoMath clamp literal equals native kFeedbackBufferSize and fallback table equals NativeUsbByteSink`() {
        val nativeClampToken = "static constexpr int kFeedbackBufferSize = 4;"
        assertTrue(
            "usb_iso_transport.cpp must declare '$nativeClampToken' (census pin anchor)",
            stripCommentLines(cppSource).contains(nativeClampToken),
        )
        assertTrue(
            "UsbIsoMath.kt's feedbackWidthRequested must clamp with 'minOf(raw, 4)' — " +
                "census-pinned equal to native kFeedbackBufferSize (4)",
            stripCommentLines(usbIsoMathSource).contains("minOf(raw, 4)"),
        )

        // Fallback table census: the two 'when (speedClass)' bodies (this
        // function's, and NativeUsbByteSink's feedbackPacketSize table) must
        // assign the SAME three (case -> literal) pairs.
        assertTrue(
            "UsbIsoMath.feedbackWidthRequested must prefer the descriptor value over the " +
                "speed-class fallback (descriptor is authoritative, per InitFeedbackDrainLocked)",
            stripCommentLines(usbIsoMathSource).contains("val raw = if (descriptorMaxPacketSize > 0) {"),
        )
        // Anchored at the `when` itself, not the enclosing `if`, because the
        // `if` branch's own closing brace (the `} else {` between the
        // descriptor branch and the fallback table) precedes the table and
        // would truncate a same-first-`}` scan before it ever reaches
        // FULL/HIGH/SUPER.
        // Scoped to `fun feedbackWidthRequested(` first — `UsbIsoMath.kt` also
        // has an EARLIER, unrelated `when (speedClass) {` inside packetRateHz
        // (its arms map to bInterval expressions, not FULL/HIGH/SUPER literal
        // digits) that an unscoped search would find first.
        val mathFallback = extractFallbackTriplet(
            usbIsoMathSource,
            scopeToken = "fun feedbackWidthRequested(",
            startToken = "when (speedClass) {",
        )
        val sinkFallback = extractFallbackTriplet(
            sinkSource,
            scopeToken = "feedbackPacketSize = when (endpointProfile.usbSpeedClass) {",
            startToken = "feedbackPacketSize = when (endpointProfile.usbSpeedClass) {",
        )
        assertEquals(
            "UsbIsoMath.feedbackWidthRequested's speed-class fallback table must equal " +
                "NativeUsbByteSink.kt's feedbackPacketSize table (Scrutator SF-4 drift guard)",
            sinkFallback, mathFallback,
        )
    }

    /** Extracts the FULL -> n, HIGH -> n, SUPER -> n triplet from a `when` block.
     *  [scopeToken] is located FIRST (its first occurrence) to establish a lower
     *  search bound, then [startToken] is located at or after that point — this
     *  avoids matching an earlier, unrelated `when` block sharing the same open
     *  token elsewhere in the file (signature-located, never positional). */
    private fun extractFallbackTriplet(source: String, scopeToken: String, startToken: String): List<Pair<String, String>> {
        val stripped = stripCommentLines(source)
        val scopeIdx = stripped.indexOf(scopeToken)
        assertTrue("fallback table scope anchor not found: $scopeToken", scopeIdx >= 0)
        val startIdx = stripped.indexOf(startToken, scopeIdx)
        assertTrue("fallback table anchor not found at/after scope: $startToken", startIdx >= 0)
        val closeIdx = stripped.indexOf("}", startIdx)
        assertTrue("fallback table close brace not found after anchor", closeIdx > startIdx)
        val block = stripped.substring(startIdx, closeIdx)
        val pattern = Regex("""UsbSpeedClass\.(FULL|HIGH|SUPER)\s*->\s*(\d+)""")
        val pairs = pattern.findAll(block).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals("expected exactly 3 fallback table entries (FULL/HIGH/SUPER)", 3, pairs.size)
        return pairs
    }

    // ─── (h) feedbackDiscoveryPermitted is the LAST parameter on both sides ─

    /**
     * TA1 (what tested): `UsbIsoJniBridge.kt`'s `external fun nativeOpenIsoOutput`
     *   signature has `feedbackDiscoveryPermitted` directly before the six
     *   capture-stream parameters (the arming bit `answeringPermitted` last);
     *   `usb_iso_transport.cpp`'s matching JNIEXPORT signature carries the same
     *   seven in the same order and ends with `jint answering_permitted) {`.
     *
     * TA2 (user-observable): A future edit to this 28-parameter JNI call (27 until the Rite of the True Reservoir inserted
     *   reservoirCapacityOverrideBytes after maxInflightMs; this pin is unchanged, the whole order is pinned in
     *   ReservoirTrueSourceGrepTest)
     *   that adds, removes, or reorders a parameter on only one side of the
     *   boundary fails LOUDLY (a broken test) rather than silently — a
     *   positional slip here does not reliably throw `UnsatisfiedLinkError`;
     *   it silently misaligns every argument after the slip, which could
     *   feed a wrong value into the F1 gate and permit octave-shift
     *   discovery on a session that should never attempt it.
     *
     * TA3 (semantics): Scrutator SF-1 / fresh Logis Q8 (positional JNI
     *   parity); campaign doc §1.4; WL-PIN-1 §6b pin (h).
     */
    @Test
    fun `pin h - feedbackDiscoveryPermitted stands directly before the capture-stream parameters on both sides`() {
        val kotlinWindow = signatureWindow(
            stripCommentLines(bridgeSource),
            startToken = "external fun nativeOpenIsoOutput(",
            endToken = "): Boolean",
            fileLabel = "UsbIsoJniBridge.kt",
        )
        // Doc comments sit between the parameters; only a `name: Int|Boolean` pair is a parameter.
        val kotlinParams = Regex("""\b(\w+):\s*(?:Int|Boolean)\b""").findAll(kotlinWindow).map { it.groupValues[1] }.toList()
        val discoveryAt = kotlinParams.indexOf("feedbackDiscoveryPermitted")
        assertTrue("feedbackDiscoveryPermitted is a parameter of the Kotlin external fun", discoveryAt >= 0)
        assertEquals(
            "directly after feedbackDiscoveryPermitted come the six capture-stream parameters, the arming bit last",
            listOf(
                "captureInterfaceNumber", "captureAlternateSetting", "captureEndpointAddress",
                "captureMaxPacketSize", "captureBytesPerFrame", "answeringPermitted",
            ),
            kotlinParams.drop(discoveryAt + 1),
        )

        val nativeWindow = signatureWindow(
            stripCommentLines(cppSource),
            startToken = "Java_com_voxmachinaaudio_player_audio_UsbIsoJniBridge_nativeOpenIsoOutput(",
            endToken = "std::lock_guard<std::mutex> lock(g_transport_mutex);",
            fileLabel = "usb_iso_transport.cpp",
        )
        assertTrue(
            "usb_iso_transport.cpp's nativeOpenIsoOutput JNIEXPORT signature must carry " +
                "'jint feedback_discovery_permitted, ' directly before the capture-stream parameters and end with " +
                "'jint answering_permitted) {' (a positional slip is silent, not a link error)",
            Regex("""jint feedback_discovery_permitted,\s*jint capture_interface_number,\s*jint capture_alternate_setting,\s*jint capture_endpoint_address,\s*jint capture_max_packet_size,\s*jint capture_bytes_per_frame,\s*jint answering_permitted\) \{""")
                .containsMatchIn(nativeWindow),
        )
    }

    /** Extracts the last `name: Type,`/`name: Type` token before [endToken] inside a
     *  Kotlin parameter list window — used only to name the LAST declared parameter. */
    private fun lastParameterName(window: String): String {
        val paramLine = window.trimEnd().trimEnd(',').substringAfterLast('\n').trim()
        return paramLine.substringBefore(':').trim()
    }

    // ─── (i) DIRECT chain: no replicated decode/discovery logic ─────────────

    /**
     * TA1 (what tested): `DecodeFeedbackSample(` and `DiscoverFeedbackShift(`
     *   are each DEFINED exactly once and referenced exactly twice total
     *   (definition + one call site) file-wide; `ProcessFeedbackSampleLocked`'s
     *   own body calls both; `ProcessReapedFeedbackUrb`'s own body calls
     *   `ProcessFeedbackSampleLocked(` exactly once and never calls
     *   `DecodeFeedbackSample(` inline.
     *
     * TA2 (user-observable): The exact same decode/discovery logic that a
     *   real USB feedback reap exercises is the logic the on-device test
     *   harness exercises — a bug fixed (or introduced) in one is
     *   guaranteed visible in the other; there is no second, hand-copied
     *   implementation in the real reap loop that could silently diverge
     *   from what the harness proves correct.
     *
     * TA3 (semantics): Scrutator SF-6 (DIRECT not REPLICATED); campaign doc
     *   §2 B1/B2; WL-PIN-1 §6b pin (i).
     */
    @Test
    fun `pin i - DecodeFeedbackSample and DiscoverFeedbackShift are each defined once, called once, from ProcessFeedbackSampleLocked`() {
        val stripped = stripCommentLines(cppSource)

        for (defToken in listOf(
            "static double DecodeFeedbackSample(const uint8_t* buf, int len) {",
            "static int DiscoverFeedbackShift(double rateHz, double nominalHz) {",
        )) {
            assertEquals(
                "usb_iso_transport.cpp must define '$defToken' exactly once",
                1, stripped.split(defToken).size - 1,
            )
        }

        for (callToken in listOf("DecodeFeedbackSample(", "DiscoverFeedbackShift(")) {
            // Occurrences minus the one definition site (definitions use the
            // full 'static <type> Name(' signature, matched above; the bare
            // call token also matches the definition line itself, so total
            // occurrences of the bare token must be exactly 2: one definition
            // line, one call site).
            val total = stripped.split(callToken).size - 1
            assertEquals(
                "usb_iso_transport.cpp must reference '$callToken' exactly twice " +
                    "(its own definition line + exactly one call site) — found $total",
                2, total,
            )
        }

        val sampleFnWindow = signatureWindow(
            stripped,
            startToken = "static void ProcessFeedbackSampleLocked(int status, int actual, const uint8_t* buf) {",
            endToken = "static void ProcessReapedFeedbackUrb(",
            fileLabel = "usb_iso_transport.cpp",
        )
        assertTrue(
            "ProcessFeedbackSampleLocked's own body must call DecodeFeedbackSample(",
            sampleFnWindow.contains("DecodeFeedbackSample("),
        )
        assertTrue(
            "ProcessFeedbackSampleLocked's own body must call DiscoverFeedbackShift(",
            sampleFnWindow.contains("DiscoverFeedbackShift("),
        )

        // endToken is the NEXT function's own signature line, not its
        // preceding KDoc — a multi-line KDoc continuation (" * ...") is
        // itself blanked by stripCommentLines, so anchoring on comment text
        // would never be found in the already-stripped source.
        val reapFnWindow = signatureWindow(
            stripped,
            startToken = "static void ProcessReapedFeedbackUrb(usbdevfs_urb* reaped, int fd) {",
            endToken = "static void ReapAllCompletedUrbsLocked(int fd) {",
            fileLabel = "usb_iso_transport.cpp",
        )
        assertEquals(
            "ProcessReapedFeedbackUrb must call ProcessFeedbackSampleLocked( exactly once " +
                "(DIRECT, no replicated decode/discovery logic in the reap loop)",
            1, reapFnWindow.split("ProcessFeedbackSampleLocked(").size - 1,
        )
        assertFalse(
            "ProcessReapedFeedbackUrb must NOT call DecodeFeedbackSample( inline — the " +
                "decode/discovery body lives in ProcessFeedbackSampleLocked",
            reapFnWindow.contains("DecodeFeedbackSample("),
        )
    }

    // ─── (j) rev4 F-7: fail-closed gate polarity ────────────────────────────

    /**
     * TA1 (what tested): `usb_iso_transport.cpp`, stripped of comments,
     *   contains the literal `feedback_discovery_permitted == 1` and
     *   contains ZERO occurrences of `feedback_discovery_permitted != 0`.
     *
     * TA2 (user-observable): A garbled or misaligned JNI slot (the
     *   overwhelmingly likely value of an uninitialised or corrupted one)
     *   can never accidentally permit octave-shift discovery on a session
     *   that should never attempt it — the gate fails toward the SAFER,
     *   more conservative behaviour (declared interpretation only),
     *   matching the Kotlin-side default of `false`.
     *
     * TA3 (semantics): Campaign doc §2 B4 rev4 (F-7, architect P2-ARCH-7);
     *   the fail-safe direction every other new default on this path
     *   already takes (NOT_PERMITTED, an inactive drain, an undecodable
     *   sample never locking).
     */
    @Test
    fun `pin j - the F1 gate reads exactly equals 1, fail-closed, never not-equals 0`() {
        val stripped = stripCommentLines(cppSource)
        assertTrue(
            "usb_iso_transport.cpp must contain the fail-closed literal " +
                "'feedback_discovery_permitted == 1'",
            stripped.contains("feedback_discovery_permitted == 1"),
        )
        assertEquals(
            "usb_iso_transport.cpp must contain NO fail-open " +
                "'feedback_discovery_permitted != 0' comparison",
            0, stripped.split("feedback_discovery_permitted != 0").size - 1,
        )
    }

    // ─── (k) rev4 F-8: typed enum decoded at the sink boundary ──────────────

    /**
     * TA1 (what tested): `NativeUsbByteSink.kt`, stripped of comments,
     *   calls `FeedbackDiscoveryState.fromNative(` at least once.
     *
     * TA2 (user-observable): The raw native discovery-state int is decoded
     *   into a self-describing value in exactly one place — a future
     *   consumer (a new screen, a new export line) reads a typed value that
     *   already knows its own name, rather than having to invent a fourth
     *   hand-copied int-to-label mapping that could drift from the other
     *   three.
     *
     * TA3 (semantics): Campaign doc §2 B5 rev4 (F-8, Linguistica/architect);
     *   `Doctrine/diagnostic_surface_charter.md` D3 (enum types for
     *   classified states, not raw ints); the `transportStrategy`
     *   sink-boundary-decode precedent this rite follows.
     */
    @Test
    fun `pin k - FeedbackDiscoveryState is decoded at the sink boundary`() {
        assertTrue(
            "NativeUsbByteSink.kt must call FeedbackDiscoveryState.fromNative(",
            stripCommentLines(sinkSource).contains("FeedbackDiscoveryState.fromNative("),
        )
    }

    // ─── (l) rev4 F-8: no integer-literal label mapping on the screen ───────

    /**
     * TA1 (what tested): `AdvancedDiagnosticsScreen.kt`, stripped of
     *   comments, contains neither `-> "LOCKED"` nor `-> "EXHAUSTED"` (the
     *   integer-to-label `when` arms the typed enum replaces).
     *
     * TA2 (user-observable): The word a user sees on the "FB Format"
     *   diagnostics line for the discovery state always matches the typed
     *   enum's own name — there is no second, screen-local mapping that
     *   could silently drift out of sync with the native state machine's
     *   four actual states.
     *
     * TA3 (semantics): Campaign doc §2 B5 rev4 (F-8); `Doctrine/diagnostic_surface_charter.md`
     *   D3.
     */
    @Test
    fun `pin l - AdvancedDiagnosticsScreen renders the typed enum name, no integer-literal label mapping`() {
        val stripped = stripCommentLines(screenSource)
        assertFalse(
            "AdvancedDiagnosticsScreen.kt must not map a discovery-state " +
                "integer literal to the label \"LOCKED\"",
            stripped.contains("-> \"LOCKED\""),
        )
        assertFalse(
            "AdvancedDiagnosticsScreen.kt must not map a discovery-state " +
                "integer literal to the label \"EXHAUSTED\"",
            stripped.contains("-> \"EXHAUSTED\""),
        )
    }

    // ─── (m) rev4 F-11: profile.usbSpeedClass at all four call sites ────────

    /**
     * TA1 (what tested): Every one of the four `UsbIsoMath.feedbackWidthRequested(`
     *   call windows in `SessionFactory.kt` contains `speedClass = profile.usbSpeedClass`
     *   and none contains `speedClass = spec.usbSpeedClass`.
     *
     * TA2 (user-observable): The requested-width diagnostic is computed from
     *   the SAME speed-class source the actual wire request
     *   (`NativeUsbByteSink`'s own fallback table) reads — a future
     *   `StreamSpec` construction site that leaves `usbSpeedClass` at its
     *   default can never make the diagnostic disagree with what the
     *   transport actually requests on a full-speed device.
     *
     * TA3 (semantics): Campaign doc §2 B5 rev4 (F-11, architect P2-ARCH-8);
     *   Scrutator SF-4 drift guard ("same inputs, same rule").
     */
    @Test
    fun `pin m - feedbackWidthRequested reads profile_usbSpeedClass at all four SessionFactory sites`() {
        val stripped = stripCommentLines(sessionFactorySource)
        val callToken = "UsbIsoMath.feedbackWidthRequested("
        var searchFrom = 0
        var found = 0
        while (true) {
            val callIdx = stripped.indexOf(callToken, searchFrom)
            if (callIdx < 0) break
            val closeIdx = stripped.indexOf(")", callIdx)
            assertTrue("feedbackWidthRequested( call site has no closing paren", closeIdx > callIdx)
            val callWindow = stripped.substring(callIdx, closeIdx)
            assertTrue(
                "feedbackWidthRequested( call site at offset $callIdx must read " +
                    "'speedClass = profile.usbSpeedClass'",
                callWindow.contains("speedClass = profile.usbSpeedClass"),
            )
            assertFalse(
                "feedbackWidthRequested( call site at offset $callIdx must NOT read " +
                    "'speedClass = spec.usbSpeedClass'",
                callWindow.contains("speedClass = spec.usbSpeedClass"),
            )
            found++
            searchFrom = closeIdx + 1
        }
        assertEquals("expected exactly four feedbackWidthRequested( call sites", 4, found)
    }

    // ─── (n) rev4 F-12: toNativeSyncType() has exactly one production caller ─

    /**
     * TA1 (what tested): Across every `.kt` file under production
     *   `app/src/main/java` (whole-tree census, not one signature-located
     *   file), `fun SyncType.toNativeSyncType(` is DEFINED exactly once
     *   (in `SyncType.kt`), and the bare call token `toNativeSyncType(` is
     *   referenced exactly once OUTSIDE that one definition line — and that
     *   sole call site is `NativeUsbByteSink.kt`. Separately, `UsbIsoMath.kt`
     *   contains neither the re-hardcoded literal `syncTypeAsyncFb` nor a
     *   `== 1` / `!= 1` sync-type comparison.
     *
     * TA2 (user-observable): The mapping from a sync type to native's raw
     *   ABI encoding is named and hand-copied in exactly one place, at the
     *   one boundary where the raw encoding is real (the JNI open call) —
     *   a future change to that encoding (a new sync type, a renumbering)
     *   cannot silently drift between two independently-maintained copies,
     *   one of which would otherwise sit inside a pure diagnostics helper
     *   with no JNI contact at all.
     *
     * TA3 (semantics): Campaign doc §2 B5 (F-12, architect re-verify
     *   P1-ARCH-RV-1) — "the named mapping has exactly one caller, at the
     *   sole JNI site"; WL-PIN-1 §6b pin (n).
     */
    @Test
    fun `pin n - toNativeSyncType is defined once and called exactly once in production, at the sole JNI-boundary site`() {
        val defToken = "fun SyncType.toNativeSyncType("
        val callToken = "toNativeSyncType("

        var definitionSites = 0
        val callSiteFiles = mutableListOf<String>()
        for ((path, content) in allMainKotlinSources) {
            val defCount = content.split(defToken).size - 1
            definitionSites += defCount
            val totalCount = content.split(callToken).size - 1
            val callsInThisFile = totalCount - defCount
            repeat(callsInThisFile) { callSiteFiles.add(path) }
        }

        assertEquals(
            "SyncType.toNativeSyncType( must be DEFINED exactly once across all of " +
                "production app/src/main Kotlin — found $definitionSites",
            1, definitionSites,
        )
        assertEquals(
            "toNativeSyncType( must be CALLED exactly once in production app/src/main " +
                "Kotlin outside its own definition — found ${callSiteFiles.size} call " +
                "site(s): $callSiteFiles",
            1, callSiteFiles.size,
        )
        assertTrue(
            "toNativeSyncType('s sole production call site must be NativeUsbByteSink.kt " +
                "(the one JNI boundary the raw encoding is real at) — found: ${callSiteFiles.single()}",
            callSiteFiles.single().endsWith("NativeUsbByteSink.kt"),
        )

        val strippedMath = stripCommentLines(usbIsoMathSource)
        assertEquals(
            "UsbIsoMath.kt must NOT contain the re-hardcoded literal 'syncTypeAsyncFb' — " +
                "F-12 deletes it, the gate compares SyncType.ASYNCHRONOUS directly",
            0, strippedMath.split("syncTypeAsyncFb").size - 1,
        )
        assertEquals(
            "UsbIsoMath.kt must NOT contain a sync-type '== 1' comparison",
            0, strippedMath.split("== 1").size - 1,
        )
        assertEquals(
            "UsbIsoMath.kt must NOT contain a sync-type '!= 1' comparison",
            0, strippedMath.split("!= 1").size - 1,
        )
    }

    // ─── (o) Gate 2 B8: pre-trust convergence reset gated on a 16-streak ────

    /**
     * TA1 (what tested): the band-rejection branch (signature-window
     *   anchored, never by line number) contains the guard
     *   `!g_feedback_trusted && g_feedback_anomaly_streak >= kTrustLossThreshold`;
     *   no bare `if (!g_feedback_trusted) { g_convergence_count = 0; ... }`
     *   RESET (the sealed Gate 1 B7 reset this fold strikes) survives
     *   anywhere in the file; `kTrustLossThreshold = 16` is declared exactly
     *   once.
     *
     * **Narrowed (Rite of the Prompt Follower, STICKY-BAND):** the negative
     *   check below used to ban ANY bare `if (!g_feedback_trusted) { ... }`
     *   guard, on the premise that no legitimate reason for one could exist
     *   outside the struck B7 reset. STICKY-BAND's own S1 fold introduces a
     *   legitimate one, in the ACCEPTED-sample branch (not the rejection
     *   branch this pin is about): `if (!g_feedback_trusted) { ... }` now
     *   gates the pre-trust convergence INCREMENT (the one-way latch has no
     *   stable-count/re-arm bookkeeping left to guard alongside it) — a
     *   guard shape that happens to collide with the old ban by SHAPE alone,
     *   though its BODY does the opposite of a reset. The negative is
     *   therefore re-anchored on the actual forbidden shape — a bare guard
     *   whose body immediately zeroes `g_convergence_count` — rather than on
     *   the guard clause's mere existence.
     *
     * TA2 (user-observable): A DAC whose feedback carries a persistent
     *   sparse anomaly — one out-of-band sample per fewer than 64, steadily
     *   (a firmware quirk, not a genuine clock fault) — reaches adaptive
     *   feedback pacing instead of running open-loop for the whole album, as
     *   it did under the sealed Gate 1 rule (Errant §13's field-shaped
     *   regression) and as it did before this rite existed at all (HEAD's
     *   cumulative counting).
     *
     * TA3 (semantics): Campaign doc §14.2 B8/INV-13 (Gate 2, R2'=(M));
     *   WL-PIN-1 §14.3 pin (o).
     */
    @Test
    fun `pin o - B8 pre-trust convergence reset is gated on a 16-anomaly streak, no bare reset survives`() {
        val stripped = stripCommentLines(cppSource)

        val bandRejectionWindow = signatureWindow(
            stripped,
            startToken = "if (nominal <= 0 || interpreted < nominal * (1.0 - kFeedbackBandPercent)",
            endToken = "g_diag_feedback_anomalies++;",
            fileLabel = "usb_iso_transport.cpp",
        )
        assertTrue(
            "the band-rejection branch must guard the pre-trust convergence reset with " +
                "'!g_feedback_trusted && g_feedback_anomaly_streak >= kTrustLossThreshold' (B8, Gate 2)",
            bandRejectionWindow.contains("!g_feedback_trusted && g_feedback_anomaly_streak >= kTrustLossThreshold"),
        )

        // No bare 'if (!g_feedback_trusted) { g_convergence_count = 0; ... }'
        // RESET (the sealed Gate 1 B7 reset this fold strikes) survives
        // anywhere in the file — a regex, not a literal, because the
        // negative must trip on any whitespace/brace variant of the exact
        // forbidden shape. Narrowed (STICKY-BAND) to the RESET body
        // specifically — a bare '!g_feedback_trusted' guard clause by
        // itself is no longer sufficient grounds to fail this pin, because
        // S1's own accepted-sample branch legitimately guards a convergence
        // INCREMENT (not a reset) the same way; see the note above.
        val bareResetRegex = Regex("""if\s*\(\s*!g_feedback_trusted\s*\)\s*\{\s*g_convergence_count\s*=\s*0;""")
        assertEquals(
            "usb_iso_transport.cpp must contain no bare " +
                "'if (!g_feedback_trusted) { g_convergence_count = 0; ... }' RESET anywhere " +
                "— B8 (Gate 2) requires the anomaly-streak clause on every pre-trust " +
                "convergence RESET (a bare guard around something OTHER than a reset, e.g. " +
                "STICKY-BAND's own convergence-increment guard, is not what this pin forbids)",
            0, bareResetRegex.findAll(stripped).count(),
        )

        assertEquals(
            "usb_iso_transport.cpp must declare 'kTrustLossThreshold = 16' exactly once — " +
                "B8 reuses the SAME already-cited threshold that already gates trust loss " +
                "(Antecessor skip, campaign doc §14.2)",
            1, stripped.split("kTrustLossThreshold = 16").size - 1,
        )
    }

    // ─── (p) Gate 2 F-13: convergence credit scoped to its accrued shift ────

    /**
     * TA1 (what tested): `g_convergence_shift` is declared exactly once. At
     *   the lock-establishing site inside `ProcessFeedbackSampleLocked`'s
     *   discovery branch, the comparison `shift != g_convergence_shift`
     *   (the purge gate) textually PRECEDES the unconditional
     *   `g_convergence_shift = shift;` assignment (window-scoped, never by
     *   line number — an assignment landing first would always compare a
     *   shift against itself and the purge would never fire). **Narrowed
     *   (Rite of the Prompt Follower, STICKY-BAND):** the reset
     *   `g_convergence_shift = 0;` now appears at exactly ONE raw site file-
     *   wide — inside `ResetFeedbackTrustStateLocked`'s own signature-located
     *   body (the per-open reset `InitFeedbackDrainLocked` calls at the top
     *   of every open); `LoseFeedbackTrustLocked`'s former sibling reset
     *   site is struck along with the function itself (no trust-loss event
     *   survives to reset anything). `TestHarness_ResetFeedbackTrustState`'s
     *   own body calls `ResetFeedbackTrustStateLocked()` DIRECT and contains
     *   no second, hand-copied `g_convergence_shift = 0;` of its own — the
     *   file's own established DIRECT-not-REPLICATED shape for this exact
     *   reset (note (2) above). The purge itself is gated SOLELY on
     *   `shift != g_convergence_shift` — no longer conjoined with
     *   `g_convergence_count > 0` — because B8 can independently zero the
     *   credit counter to 0 while `g_feedback_smoothed` still holds a stale
     *   EMA seed from the disproved lock; a credit-gated purge would
     *   silently skip the EMA purge in exactly that case (architect
     *   P1-ARCH-1). The once-per-lock `LOGI` call's purge NOTE is gated on a
     *   separate, later predicate, `didPurge && (priorCredit > 0 ||
     *   priorSeed >= 1.0)` — `didPurge` being the SAME `shift !=
     *   g_convergence_shift` comparison captured by name, never the
     *   pre-purge `priorCredit` reading alone (architect P1-ARCH-RV-1): a
     *   same-shift re-lock (case (xxii)) must never note, even with credit
     *   standing, because nothing was purged; a purge that discards only a
     *   B8-orphaned EMA seed (credit already 0, seed still stale) must still
     *   note, because that purge is real even though the credit had nothing
     *   left to lose. Architect rv2 [P2-ARCH-RV2-1/2]: the purge block itself
     *   (the `g_convergence_count = 0;` / `g_feedback_smoothed = 0.0;` pair)
     *   is gated SOLELY on `if (didPurge) {` — never re-narrowed to a
     *   conjunction with `priorCredit` or `priorSeed`, which are read-only
     *   captures for the separate, later log-note predicate and must never
     *   leak into the purge gate itself.
     *
     * TA2 (user-observable): A DAC that briefly reports its previous sample
     *   rate during a power-of-two rate change or PLL settling (the
     *   previous-rate cohort, case (xvii)/F-2/INV-14) false-locks a wrong
     *   octave interpretation for one sample; without this fold, the
     *   convergence progress that wrong interpretation earned before it was
     *   disproved would silently carry into the CORRECT re-lock, letting
     *   trust — and adaptive feedback pacing — land one sample earlier than
     *   64 genuinely correct-shift samples justify (the Juris counterexample,
     *   case (xxiv)). A device whose lock is already correct and merely
     *   blips once (the Errant §13 cohort at a non-zero shift, case (xxii))
     *   is unaffected — its re-lock is on the SAME shift, a declared no-op.
     *   A device whose pre-trust credit was already zeroed by B8 (a
     *   ≥16-sample anomaly run under the wrong lock) before the correct
     *   re-lock arrives is covered too: without this unconditional purge,
     *   its stale EMA seed would silently blend into the new lock's
     *   smoothed rate, understating the correction by the seed's own error
     *   for the early samples of trust. The lock-site log line witnessing
     *   this is held to the same standard: it must note a purge that
     *   actually discarded something reachable on a Regent bench read, and
     *   must stay silent on a same-shift blip that discarded nothing. A
     *   purge gate re-narrowed to `didPurge && priorCredit > 0` would
     *   silently skip the EMA-seed purge whenever B8 had already zeroed the
     *   credit — the exact P1-ARCH-1 regression this pin now guards directly
     *   at the purge gate, not only at the log note.
     *
     * TA3 (semantics): Campaign doc §14.6 F-13 (INV-14 kept whole); WL-PIN-1
     *   §14.3 pin (p). Architect re-verify [P1-ARCH-RV-1] (G2-F2-bis);
     *   architect rv2 [P2-ARCH-RV2-1/2] (G2-F14, purge-gate isolation).
     */
    @Test
    fun `pin p - g_convergence_shift purges credit on a shift change at the lock site, reset at its one owning site`() {
        val stripped = stripCommentLines(cppSource)

        assertEquals(
            "usb_iso_transport.cpp must declare 'static int    g_convergence_shift = 0;' exactly once",
            1, stripped.split("static int    g_convergence_shift = 0;").size - 1,
        )

        // Narrowed (Rite of the Prompt Follower, STICKY-BAND): exactly ONE
        // raw, INDENTED 'g_convergence_shift = 0;' ASSIGNMENT STATEMENT
        // file-wide -- inside ResetFeedbackTrustStateLocked's own body.
        // LoseFeedbackTrustLocked (the former sibling reset site) is struck
        // along with the function itself -- no trust-loss event survives to
        // reset anything. The token requires a leading newline + 4-space
        // indent so the file-scope DECLARATION ('static int
        // g_convergence_shift = 0;', which textually contains the same
        // 'g_convergence_shift = 0;' substring but is never preceded by a
        // bare newline + 4-space indent) is not miscounted as a second site.
        // TestHarness_ResetFeedbackTrustState is deliberately NOT a raw
        // second site -- it calls ResetFeedbackTrustStateLocked() DIRECT,
        // pinned separately below.
        val convergenceShiftResetToken = "\n    g_convergence_shift = 0;"
        val rawConvergenceShiftResetCount =
            ("\n" + stripped).split(convergenceShiftResetToken).size - 1
        assertEquals(
            "usb_iso_transport.cpp must contain exactly one raw, indented " +
                "'g_convergence_shift = 0;' assignment statement " +
                "(ResetFeedbackTrustStateLocked's own body) — found " +
                "$rawConvergenceShiftResetCount",
            1, rawConvergenceShiftResetCount,
        )

        // endToken widened past the single LOGI("Feedback interpretation
        // locked:...") call itself (architect re-verify P1-ARCH-RV-1 /
        // G2-F2-bis collapsed the prior branch-selected pair of calls into
        // one) to pin (o)'s own bandRejectionWindow startToken, above — a
        // code line, never a comment (stripCommentLines blanks whole-line
        // comments, so a bare "// ..." endToken would never resolve).
        val lockSiteWindow = signatureWindow(
            stripped,
            startToken = "int shift = DiscoverFeedbackShift(rateHz, nominal);",
            endToken = "ApplyFeedbackRateLocked(interpreted, nominal);",
            fileLabel = "usb_iso_transport.cpp",
        )
        val purgeIdx = lockSiteWindow.indexOf("shift != g_convergence_shift")
        val assignIdx = lockSiteWindow.indexOf("g_convergence_shift = shift;")
        assertTrue(
            "the lock site must compare 'shift != g_convergence_shift' (F-13's purge gate)",
            purgeIdx >= 0,
        )
        assertTrue(
            "the lock site must assign 'g_convergence_shift = shift;' (F-13)",
            assignIdx >= 0,
        )
        assertTrue(
            "F-13's purge gate ('shift != g_convergence_shift') must be evaluated BEFORE " +
                "the unconditional 'g_convergence_shift = shift;' assignment — otherwise the " +
                "purge would always compare a shift against itself and never fire",
            purgeIdx < assignIdx,
        )
        assertFalse(
            "the lock site must NOT gate the purge on 'g_convergence_count > 0' — Gate 2's " +
                "own P1-ARCH-1 fold deleted that conjunct: the EMA seed of a disproved " +
                "interpretation must purge even when B8 has already zeroed the credit to 0 " +
                "on its own (a ≥16-sample run of no-candidate/out-of-band decodes under the " +
                "very lock now being corrected)",
            lockSiteWindow.contains("g_convergence_count > 0 && shift != g_convergence_shift"),
        )
        assertTrue(
            "the purge block (now guarded solely by 'shift != g_convergence_shift') must " +
                "zero 'g_convergence_count'",
            lockSiteWindow.contains("g_convergence_count = 0;"),
        )
        assertTrue(
            "the purge block (now guarded solely by 'shift != g_convergence_shift') must " +
                "also zero 'g_feedback_smoothed' — the EMA seed, not only the credit counter",
            lockSiteWindow.contains("g_feedback_smoothed = 0.0;"),
        )

        // Architect rv2 [P2-ARCH-RV2-1/2] (G2-F14): the purge block's OWN
        // gate — 'if (didPurge) {' — must stand alone, never re-narrowed to
        // a conjunction with 'priorCredit' or 'priorSeed' (those two are
        // read-only captures reserved for the later log-note predicate).
        val didPurgeGateIdx = lockSiteWindow.indexOf("if (didPurge) {")
        val convergenceCountZeroIdx = lockSiteWindow.indexOf("g_convergence_count = 0;")
        assertTrue(
            "the purge block must be gated on 'if (didPurge) {' alone — re-gating it on " +
                "anything narrower than 'didPurge' (e.g. 'didPurge && priorCredit > 0') " +
                "reopens P1-ARCH-1 (the B8-orphaned EMA seed survives) and no harness case " +
                "reaches that path",
            lockSiteWindow.contains("if (didPurge) {"),
        )
        assertTrue(
            "'if (didPurge) {' must be evaluated BEFORE 'g_convergence_count = 0;' within " +
                "the lock site — the purge block's gate must precede the zeroing it guards",
            didPurgeGateIdx < convergenceCountZeroIdx,
        )

        // Architect re-verify P1-ARCH-RV-1 (G2-F2-bis): the once-per-lock
        // LOGI's purge note must be gated on the SAME purge predicate
        // (renamed 'didPurge'), not on the pre-purge credit reading alone —
        // the earlier shape keyed the note on 'purged > 0' (captured BEFORE
        // the purge gate ran), which notes a purge on every same-shift
        // re-lock with credit standing (case (xxii), reachable, common) and
        // stays silent on a B8-preceded purge (the exact path G2-F1 exists
        // to cure).
        assertTrue(
            "'didPurge' must be declared as the purge gate itself, " +
                "'shift != g_convergence_shift', so the log note and the purge can never " +
                "disagree about whether a purge occurred",
            lockSiteWindow.contains("const bool   didPurge    = (shift != g_convergence_shift);"),
        )
        assertTrue(
            "the lock-site log note must be gated on 'didPurge && (priorCredit > 0 || " +
                "priorSeed >= 1.0)' — the SAME predicate the purge itself uses ('didPurge'), " +
                "widened only to also note a purge that discarded solely a B8-orphaned EMA " +
                "seed ('priorSeed >= 1.0', the same cold-start threshold the EMA branch " +
                "elsewhere in this function already uses)",
            lockSiteWindow.contains("if (didPurge && (priorCredit > 0 || priorSeed >= 1.0))"),
        )
        assertFalse(
            "the lock-site log note must NOT be gated on the stale pre-purge predicate " +
                "'if (purged > 0)' — that keys the note on standing credit captured BEFORE " +
                "the purge gate runs, which is wrong in both directions (architect " +
                "P1-ARCH-RV-1)",
            lockSiteWindow.contains("if (purged > 0)"),
        )
        assertEquals(
            "usb_iso_transport.cpp must contain exactly one 'Feedback interpretation " +
                "locked:' LOGI call — Gate 2 F-13's purge note is a single branch-selected " +
                "snprintf into one shared call, not a second, duplicated format string",
            1, stripped.split("\"Feedback interpretation locked:").size - 1,
        )

        // Census by signature (2 owning sites, narrowed from the former 3 —
        // LoseFeedbackTrustLocked's own sibling reset is struck along with
        // the function; see the class KDoc's pin (p) note above).
        val resetFnWindow = signatureWindow(
            stripped,
            startToken = "static void ResetFeedbackTrustStateLocked() {",
            endToken = "static void InitFeedbackDrainLocked() {",
            fileLabel = "usb_iso_transport.cpp",
        )
        assertTrue(
            "ResetFeedbackTrustStateLocked's own body must reset 'g_convergence_shift = 0;' " +
                "— the per-open reset InitFeedbackDrainLocked calls at the top of every open",
            resetFnWindow.contains("g_convergence_shift = 0;"),
        )

        // TestHarness_ResetFeedbackTrustState is the second owning site by
        // CALL CHAIN, not by hand-copy: it must call
        // ResetFeedbackTrustStateLocked() DIRECT (the same reset
        // InitFeedbackDrainLocked calls) and must NOT duplicate the raw
        // reset itself — duplicating it would be a second, divergable copy
        // of a reset this file's own extraction (note (2) above) exists
        // precisely to avoid.
        val harnessResetWindow = signatureWindow(
            stripped,
            startToken = "void TestHarness_ResetFeedbackTrustState() {",
            endToken = "void TestHarness_FeedFeedbackSample(",
            fileLabel = "usb_iso_transport.cpp",
        )
        assertTrue(
            "TestHarness_ResetFeedbackTrustState must call ResetFeedbackTrustStateLocked() " +
                "DIRECT — the SAME reset InitFeedbackDrainLocked calls, so g_convergence_shift " +
                "is reset via the one owning function, not a second hand-copy",
            harnessResetWindow.contains("ResetFeedbackTrustStateLocked();"),
        )
        assertFalse(
            "TestHarness_ResetFeedbackTrustState must NOT contain its own raw " +
                "'g_convergence_shift = 0;' — that would be a second, divergable copy of " +
                "the reset ResetFeedbackTrustStateLocked already owns",
            harnessResetWindow.contains("g_convergence_shift = 0;"),
        )
    }

    // ─── Helpers ─────────────────────────────────────────────────────────

    /** Signature-located window: from [startToken] (its FIRST occurrence) to the
     *  next occurrence of [endToken] after it — never by line number (WL-PIN-1). */
    private fun signatureWindow(source: String, startToken: String, endToken: String, fileLabel: String): String {
        val startIdx = source.indexOf(startToken)
        assertTrue("$fileLabel: start token not found: $startToken", startIdx >= 0)
        val endIdx = source.indexOf(endToken, startIdx + startToken.length)
        assertTrue("$fileLabel: end token not found after start: $endToken", endIdx > startIdx)
        return source.substring(startIdx, endIdx)
    }

    /** Blanks lines whose trimmed text begins with `*` or `//` (KDoc body lines
     *  and line comments; also covers C++ `//` line comments). Mirrors
     *  [MeasuredIdleSourceGrepTest] / [SingleLifecycleSourceGrepTest]. */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }
}
