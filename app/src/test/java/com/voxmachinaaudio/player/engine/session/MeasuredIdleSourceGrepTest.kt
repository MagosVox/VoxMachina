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
 * Rite of the Measured Idle — Gate 1 pins (campaign doc §6, WL-PIN-1) plus
 * Gate 2's pin (e) (campaign doc §13, the Symmetric Settle).
 *
 * ## What this closes
 *
 * A1 widened the alt-0 settle (`kAltIdleSettleMs`, `usb_iso_transport.cpp`) from
 * 8ms to 50ms, naming the Linux `QUIRK_FLAG_IFACE_DELAY` precedent. A2 widened
 * the post-SET_INTERFACE dwell (`PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS`)
 * from 50ms to 100ms and retrued every echo (Annex default-value line + accent
 * check, KDoc, native use-site comment, persistence test). A3 dropped the false
 * `"UAC1: "` prefix from three Annex labels that in fact apply to every session
 * (Interface Stilling, Communion Attempts, Force Conduit Reset) and cascaded the
 * correction into the Codex doctrine copy and the screen's file KDoc. Gate 2's
 * B1 (`PacedStreamingSession.kt`) collapsed the pre-open settle's `subslotSize`
 * conditional (60ms for ≥3-byte subslots, 25ms otherwise) into one symmetric
 * `PRE_OPEN_SETTLE_MS = 60L` constant, per the Regent's ruling following the
 * Magos Errant probe of the G1 seal.
 *
 * ## Testing strategy (source inspection)
 *
 * Consistent with the project's established `*SourceGrepTest` idiom (see
 * [SingleLifecycleSourceGrepTest]), production source is parsed as text and
 * structural invariants are asserted by literal signature, never by line
 * number (WL-PIN-1). `usb_iso_transport.cpp` is native and unreachable from a
 * JVM unit test any other way; `ArtificersAnnexScreen.kt` and `CodexScreen.kt`
 * are Compose screens with no test-friendly constructor for this campaign's
 * narrow copy/constant concern.
 *
 * ## Pin (c) windowing — a documented departure from the brace-balanced idiom
 *
 * [ContentDirectoryBrowseSortGateSourceGrepTest]'s `braceBalancedLambdaWindow`
 * isolates a `trailingIcon = { ... }` site — a bare lambda-literal property
 * assignment with its own `{`/`}` scope. The Annex's "Interface Stilling"
 * knob has no such scope: its comment, label `Text`, subtitle `Text`, `Slider`,
 * and default-value/accent-check `Text` are five sibling statements at the
 * same brace depth inside the shared `CollapsibleSection` body, delimited only
 * by the `// ---- <name> ----` markers between knobs. Pin (c) below therefore
 * windows literally, from this knob's own section marker to the next section
 * marker in file order — the narrowest slice source structure actually
 * affords, and (like the brace-balanced window) anchored on the SPECIFIC
 * marker occurrence rather than the first occurrence in the file.
 *
 * ## Declared gap — the runtime slider leg (Coda G2, Logis P1 docket)
 *
 * The float-thumb to committed-Int leg (`Slider` thumb Float, `roundToInt()`,
 * `onPostSetInterfaceDelayChanged`) has NO runtime pin here, by declaration.
 * Robolectric IS available to the JVM suite (`testImplementation`; many test
 * files use it), but a Compose interaction harness is not: `compose-ui-test`
 * is `androidTestImplementation` only, so the JVM suite cannot drive a `Slider`.
 * Instrumented Compose tests exist under `androidTest`, but by standing order
 * agents never run `connectedAndroidTest`, and an unrun test is no proof. The
 * runtime thumb-to-`roundToInt` leg is therefore proven by the Regent's device
 * leg under the pure-UI tuning law; the source pins below ((c) and (f)) cover
 * the conversion sites (commit, readout and accent comparison) by literal
 * signature. No harness or test-only helper is invented to close it.
 *
 * ## Pin inventory
 *
 * (a) `usb_iso_transport.cpp`: `kAltIdleSettleMs = 50` declared exactly once;
 *     exactly two `usleep(kAltIdleSettleMs * 1000)` sites; no `usleep(8 * 1000)`
 *     / `usleep(8000)` anywhere in the file.
 * (b) `PlaybackStateStore.kt`: `DEFAULT_POST_SET_INTERFACE_DELAY_MS = 150`
 *     declared exactly once; read as `?: DEFAULT_POST_SET_INTERFACE_DELAY_MS`.
 * (c) `ArtificersAnnexScreen.kt`: no `"UAC1: "` label prefix anywhere in the
 *     file; the Interface Stilling knob's own windowed block carries no
 *     standalone literal `50`, `100` OR `150` (the D3 sibling block, Post-Communion
 *     Stabilization, is untouched by this rite and may still carry its own
 *     literal `50` — this pin asserts nothing about it); the constant
 *     `DEFAULT_POST_SET_INTERFACE_DELAY_MS` is referenced at least twice inside
 *     the block (default-value Text interpolation AND accent-colour
 *     comparison — a mutant hollowing out only one echo site must not pass);
 *     and the default-value Text's own `"(default: "` signature is followed,
 *     past string-concatenation glue, by the constant interpolation itself,
 *     never a bare digit.
 * (d) `CodexScreen.kt`: no `UAC1 Interface Stilling` / `UAC1 Communion
 *     Attempts` / `UAC1 Force Conduit Reset`.
 * (e) `PacedStreamingSession.kt` (Gate 2, campaign doc §13): windowed by
 *     signature from the single `claimAudioInterfaces()` call to the
 *     `sink.open(fd` call (INV-6's own boundary — the literal is unique in
 *     the file) — no `subslotSize` comparison feeding the sleep, no
 *     `60L else 25L` / no `else 25L`, exactly one `Thread.sleep(` call
 *     total, which must be `Thread.sleep(PRE_OPEN_SETTLE_MS)`. File-wide:
 *     `const val PRE_OPEN_SETTLE_MS` declared exactly once at `60L`; no
 *     `Thread.sleep(25L)` / `Thread.sleep(60L)` / `Thread.sleep(settleMs)`
 *     anywhere in the file.
 * (f) `ArtificersAnnexScreen.kt` (Coda G1, coda campaign doc §2 G1): the
 *     Interface Stilling slider carries `steps = 19` over `valueRange =
 *     0f..500f` (25ms grid); the four Transport Stabilization / Reservoir
 *     slider blocks (Post-Communion Stabilization, Interface Stilling,
 *     Communion Attempts, Reservoir Depth) convert their slider value with
 *     `roundToInt()` and carry no `.toInt()` in non-comment code. Windowed
 *     per knob exactly as pin (c).
 * (g) `SessionCreationDispatcher.kt` / `SessionFactory.kt` /
 *     `PacedStreamingSession.kt` (Coda G2, coda campaign doc §8 G2 item 2): every
 *     `SessionFactory.createIntegerSession(` call in the dispatcher (three: the
 *     HTTP arm and the two local-file arms) carries all three deliveries,
 *     `postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs()`,
 *     `setInterfaceRetryCountOverride = setInterfaceRetryCountOverride()` and
 *     `forceIfaceResetOverride = forceIfaceResetOverride()`; the factory's `createIntegerSession` declares
 *     and forwards all three parameters (dwell, retry count, force reset); the session's one
 *     resolver (`resolvePostSetInterfaceDelayMs`) is `override ?: DEFAULT` and the session's native
 *     open calls it.
 * (h) `TransportConfig.kt` / `SessionFactory.kt` / `PacedStreamingSession.kt` / the exporter (Coda
 *     G2, Logis P2, the per-session dwell): `TransportConfig` declares `postSetInterfaceDelayMs: Int?`;
 *     each of the four `TransportConfig(` assembly sites in the factory stamps it with the session's
 *     own resolver; the session logs the dwell at its native open; the exporter prints the field in
 *     `[TRANSPORT CONFIG]` and no `postSetInterfaceDelayEffectiveMs` survives in the exporter.
 */
class MeasuredIdleSourceGrepTest {

    // ─── Source readers ───────────────────────────────────────────────────

    /** Reads a production source file by two-path fallback (module root vs.
     *  `app/` root, whichever the working directory is), CRLF-normalised.
     *  Shared by all five [by lazy] readers below — intra-file only; the
     *  established one-file-per-rite convention (no shared base class ACROSS
     *  rite pin files) is untouched. */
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
    private val storeSource: String by lazy { readSource("java/com/voxmachinaaudio/player/persistence/PlaybackStateStore.kt", "PlaybackStateStore.kt") }
    private val annexSource: String by lazy { readSource("java/com/voxmachinaaudio/player/ui/screens/ArtificersAnnexScreen.kt", "ArtificersAnnexScreen.kt") }
    private val codexSource: String by lazy { readSource("java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt", "CodexScreen.kt") }
    private val pacedSource: String by lazy { readSource("java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt", "PacedStreamingSession.kt") }
    private val dispatcherSource: String by lazy { readSource("java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt", "SessionCreationDispatcher.kt") }
    private val factorySource: String by lazy { readSource("java/com/voxmachinaaudio/player/engine/session/SessionFactory.kt", "SessionFactory.kt") }

    // ─── (a) usb_iso_transport.cpp: kAltIdleSettleMs = 50, two usleep sites ─

    /**
     * TA1 (what tested): `kAltIdleSettleMs = 50` is declared exactly once;
     *   `usleep(kAltIdleSettleMs * 1000)` occurs exactly twice (the close-side
     *   landing and the open-side landing); no literal `usleep(8 * 1000)` or
     *   `usleep(8000)` survives anywhere in the file.
     *
     * TA2 (user-observable): A reverted constant, or a split into two
     *   differently-valued landings, silently narrows A1's field cure (the
     *   DC04 Ultra buzz) back to its pre-rite state without any build failing
     *   loudly.
     *
     * TA3 (semantics): Campaign doc A1; INV-3 (one constant, no per-landing
     *   split, no per-device value); WL-PIN-1 §6 first bullet.
     */
    @Test
    fun `kAltIdleSettleMs is 50 declared once and used at exactly two usleep sites`() {
        val stripped = stripCommentLines(cppSource)
        val declToken = "kAltIdleSettleMs = 50"
        assertEquals(
            "usb_iso_transport.cpp must declare 'kAltIdleSettleMs = 50' exactly once",
            1, stripped.split(declToken).size - 1,
        )
        val declIdx = cppSource.indexOf(declToken)
        assertTrue("kAltIdleSettleMs = 50 not found", declIdx >= 0)
        assertTrue(
            "the declaration must be a constexpr int",
            cppSource.substring(maxOf(0, declIdx - 40), declIdx).contains("static constexpr int"),
        )

        val useToken = "usleep(kAltIdleSettleMs * 1000);"
        val useSites = allNonCommentOccurrences(cppSource, useToken)
        assertEquals(
            "usb_iso_transport.cpp must call usleep(kAltIdleSettleMs * 1000) at exactly " +
                "two sites (close-side alt-0 settle, open-side alt-0 settle): found at $useSites",
            2, useSites.size,
        )

        for (staleToken in listOf("usleep(8 * 1000)", "usleep(8000)")) {
            assertEquals(
                "usb_iso_transport.cpp must contain no stale literal '$staleToken'",
                0, stripped.split(staleToken).size - 1,
            )
        }
    }

    // ─── (b) PlaybackStateStore.kt: DEFAULT_POST_SET_INTERFACE_DELAY_MS = 150 ─

    /**
     * TA1 (what tested): `DEFAULT_POST_SET_INTERFACE_DELAY_MS = 150` is
     *   declared exactly once in `PlaybackStateStore.kt`, and the store reads
     *   it as `?: DEFAULT_POST_SET_INTERFACE_DELAY_MS` (the read-when-unset
     *   semantics that keep a user-set Annex value alive across the widening —
     *   INV-4).
     *
     * TA2 (user-observable): A reverted constant silently returns the default
     *   dwell to 100ms, the one value at which the TC44Grip plays native DSD and
     *   DSD Modulated in silence (it plays at 50ms and at 150ms or more). A
     *   default lowered below 150ms would also erode the margin of A2's DC04
     *   Ultra cure, which needed the longer dwell. A read that no longer falls
     *   back to the constant (e.g. a hardcoded literal) would desync the Annex
     *   default line from the actual applied dwell.
     *
     * TA3 (semantics): Campaign doc A2; INV-4; WL-PIN-1 §6 second bullet;
     *   Coda campaign doc `memory/completed/campaign_rite_of_the_measured_idle_coda.md`
     *   §8 (G2: the Regent's ruling raising the default from 100 to 150).
     */
    @Test
    fun `DEFAULT_POST_SET_INTERFACE_DELAY_MS is 150 declared once and read with the unset fallback`() {
        val stripped = stripCommentLines(storeSource)
        val declToken = "DEFAULT_POST_SET_INTERFACE_DELAY_MS = 150"
        assertEquals(
            "PlaybackStateStore.kt must declare 'DEFAULT_POST_SET_INTERFACE_DELAY_MS = 150' exactly once",
            1, stripped.split(declToken).size - 1,
        )
        val declIdx = storeSource.indexOf(declToken)
        assertTrue("DEFAULT_POST_SET_INTERFACE_DELAY_MS = 150 not found", declIdx >= 0)
        assertTrue(
            "the declaration must be a const val",
            storeSource.substring(maxOf(0, declIdx - 15), declIdx).contains("const val "),
        )

        val readToken = "?: DEFAULT_POST_SET_INTERFACE_DELAY_MS"
        assertTrue(
            "PlaybackStateStore.kt must read the key with the unset fallback '$readToken'",
            stripped.contains(readToken),
        )
    }

    // ─── (c) ArtificersAnnexScreen.kt: no "UAC1: " prefix, no stray 50 ──────

    /**
     * TA1 (what tested): No `"UAC1: "` label prefix survives anywhere in
     *   `ArtificersAnnexScreen.kt`. Within the Interface Stilling knob's own
     *   literally-windowed block (from its section marker to the NEXT
     *   section marker in file order — see the class KDoc's "Pin (c)
     *   windowing" note): no standalone literal `50`, `100` or `150` token anywhere;
     *   the constant `DEFAULT_POST_SET_INTERFACE_DELAY_MS` referenced at
     *   least twice (default-value Text interpolation AND accent-colour
     *   comparison); and the default-value Text's `"(default: "` signature
     *   followed — past concatenation glue — by the constant interpolation
     *   itself, never a bare digit.
     *
     * TA2 (user-observable): A reverted label misdirects a DC04U-owning
     *   listener away from the one load-bearing knob (Linguistica's
     *   counterexample); a reverted default-value line/accent check
     *   desyncs the visible default from the true 150ms applied dwell. A
     *   mutant that hollows out ONLY the default-value Text's interpolation
     *   (leaving the accent-colour comparison's reference to the constant
     *   untouched) is exactly as user-visible a desync as reverting both, and
     *   the prior form of this pin — a bare `block.contains(constantName)`
     *   check — could not see it (Scrutator M5: the default-value Text's own
     *   `PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS` interpolation
     *   swapped for a bare `150`, default-value line only; the untouched
     *   accent-colour line's own reference to the constant kept the old
     *   `contains` check green).
     *
     * TA3 (semantics): Campaign doc A3; A2 (Annex echo sites); WL-PIN-1 §6
     *   third bullet. The D3 sibling block (Post-Communion Stabilization) is
     *   explicitly out of scope for this rite and is asserted on by neither
     *   this pin nor the D3 literal-window search below.
     */
    @Test
    fun `ArtificersAnnexScreen carries no UAC1 prefix and its Interface Stilling default echo is fully constant-sourced`() {
        val stripped = stripCommentLines(annexSource)
        assertEquals(
            "ArtificersAnnexScreen.kt must contain no 'UAC1: ' label prefix",
            0, stripped.split("UAC1: ").size - 1,
        )
        assertEquals(
            "ArtificersAnnexScreen.kt must contain no 'UAC1 ' token at all (KDoc cascade)",
            0, stripped.split("UAC1").size - 1,
        )

        val block = annexKnobBlock("Interface Stilling")
        val constantName = "PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS"

        // (i) No bare 50/100/150 literal anywhere in the block. The word-boundary
        // regex naturally excludes the block's two LEGITIMATE numerics: the
        // slider's `valueRange = 0f..500f` (the "50" inside "500f" has no
        // right-hand word boundary — the very next char is another digit)
        // and `steps = 19` (doesn't match 50|100|150 at all). Both are named here
        // rather than silently relied upon.
        val strayNumeral = Regex("""\b(50|100|150)\b""").findAll(block).toList()
        assertTrue(
            "ArtificersAnnexScreen.kt's Interface Stilling block (regex \\b(50|100|150)\\b) " +
                "must carry no standalone literal 50, 100 or 150, excluding the slider's " +
                "`0f..500f` valueRange and `steps = 19` (neither of which this regex " +
                "matches) — found ${strayNumeral.size} occurrence(s): " +
                strayNumeral.joinToString { m ->
                    block.substring(maxOf(0, m.range.first - 20), minOf(block.length, m.range.last + 20))
                        .replace("\n", "\\n")
                },
            strayNumeral.isEmpty(),
        )

        // (ii) No "...ms)" string may be closed by a bare digit run. The ONLY
        // lawful way this block closes a "ms)" run is the constant
        // interpolation's own "...}ms)" (a '}', not a digit, precedes "ms)").
        val bareMsClose = Regex("""\d+ms\)""").findAll(block).toList()
        assertTrue(
            "ArtificersAnnexScreen.kt's Interface Stilling block (regex \\d+ms\\)) must " +
                "never close a 'ms)' string with a bare digit run — found " +
                "${bareMsClose.size}: " +
                bareMsClose.joinToString { m ->
                    block.substring(maxOf(0, m.range.first - 20), minOf(block.length, m.range.last + 20))
                        .replace("\n", "\\n")
                },
            bareMsClose.isEmpty(),
        )

        // (iii) The constant must be referenced at least twice: once in the
        // default-value Text's interpolation, once in the accent-colour
        // comparison. A bare `contains` check (the pin's prior form) cannot
        // distinguish "referenced twice" from "referenced once" and is blind
        // to a mutant that hollows out exactly one echo site.
        val constantOccurrences = block.split(constantName).size - 1
        assertTrue(
            "ArtificersAnnexScreen.kt's Interface Stilling block must reference " +
                "'$constantName' at least twice (default-value Text interpolation AND " +
                "accent-colour comparison); found $constantOccurrences occurrence(s)",
            constantOccurrences >= 2,
        )

        // (iv) By exact signature: the default-value Text's own "(default: "
        // marker must be followed — modulo string-concatenation glue (a
        // closing quote, ` + `, a line break, indentation, an opening quote)
        // — directly by the constant interpolation, never a bare digit.
        val defaultMarker = "(default: "
        val defaultMarkerIdx = block.indexOf(defaultMarker)
        assertTrue(
            "ArtificersAnnexScreen.kt's Interface Stilling block must contain the " +
                "default-value Text's '$defaultMarker' signature",
            defaultMarkerIdx >= 0,
        )
        val afterMarker = block.substring(defaultMarkerIdx + defaultMarker.length)
        val afterGlue = afterMarker.trimStart('"', ' ', '\n', '\t', '+')
        val expectedInterpolation = "\${$constantName}ms"
        assertTrue(
            "ArtificersAnnexScreen.kt's Interface Stilling block: the text following " +
                "the default-value Text's '$defaultMarker' signature (past string-" +
                "concatenation glue) must be the constant interpolation " +
                "'$expectedInterpolation', not a bare digit; found: " +
                "'${afterGlue.take(40).replace("\n", "\\n")}'",
            afterGlue.startsWith(expectedInterpolation),
        )
    }

    // ─── (f) ArtificersAnnexScreen.kt: 25ms grid + true rounding (Coda G1) ──

    /**
     * TA1 (what tested): Within the Interface Stilling knob's own windowed
     *   block (marker to next `// ---- ` marker, comment lines stripped): the
     *   Slider declares `steps = 19` and `valueRange = 0f..500f`. Within each of
     *   the four windowed blocks (Post-Communion Stabilization, Interface
     *   Stilling, Communion Attempts, Reservoir Depth): no `.toInt()` survives
     *   in non-comment code, and `roundToInt()` is present.
     *
     * TA2 (user-observable): The listener can set the post-SET_INTERFACE dwell
     *   in 25ms increments (0, 25, 50, 75, 100, ...) and so can map the TC44
     *   silent window between 50 and 150ms; and a thumb resting a hair under a
     *   grid value (99.999) persists, and is shown as, 100 rather than a
     *   truncated 99. A reverted `steps` silently coarsens the knob back to
     *   50ms; a reverted `roundToInt()` re-admits off-by-one persisted
     *   overrides (the Regent's own export carried `postSetCurDelayOverrideMs 99`).
     *
     * TA3 (semantics): Coda campaign doc
     *   `memory/completed/campaign_rite_of_the_measured_idle_coda.md` §2 G1
     *   items 1 and 2 (finer grid; sibling-parity rounding across all four
     *   sliders); WL-PIN-1 (literal signature, never line number).
     */
    @Test
    fun `pin (f) - Interface Stilling steps is 19 over 0 to 500 and the four Annex sliders round, never truncate`() {
        val stilling = stripCommentLines(annexKnobBlock("Interface Stilling"))
        assertTrue(
            "Interface Stilling block must declare 'steps = 19' (25ms grid on 0..500)",
            Regex("""\bsteps = 19\b""").containsMatchIn(stilling),
        )
        assertTrue(
            "Interface Stilling block must keep 'valueRange = 0f..500f'",
            stilling.contains("valueRange = 0f..500f"),
        )

        for (name in listOf(
            "Post-Communion Stabilization",
            "Interface Stilling",
            "Communion Attempts",
            "Reservoir Depth",
        )) {
            val block = stripCommentLines(annexKnobBlock(name))
            assertFalse(
                "ArtificersAnnexScreen.kt's '$name' block must carry no '.toInt()' " +
                    "(truncates a resting Float thumb: 99.999 persists 99) — use roundToInt()",
                block.contains(".toInt()"),
            )
            assertTrue(
                "ArtificersAnnexScreen.kt's '$name' block must convert its slider value with roundToInt()",
                block.contains("roundToInt()"),
            )
        }
    }

    /** One Annex knob's literal window: from its own label `text = "[name]` to
     *  the label of the NEXT knob in file order (pin (c)'s idiom, generalised
     *  over the knob name). */
    private fun annexKnobBlock(name: String): String {
        val knobs = listOf(
            "Post-Communion Stabilization", "Interface Stilling", "Communion Attempts",
            "Force Conduit Reset", "Reservoir Depth", "Bound Malediction Daemon",
        )
        val marker = "text = \"$name"
        val startIdx = annexSource.indexOf(marker)
        assertTrue("'$name' label not found", startIdx >= 0)
        val nextMarker = "text = \"${knobs[knobs.indexOf(name) + 1]}"
        val nextMarkerIdx = annexSource.indexOf(nextMarker, startIdx + marker.length)
        assertTrue("no following knob label found after '$name'", nextMarkerIdx > startIdx)
        return annexSource.substring(startIdx, nextMarkerIdx)
    }

    // ─── (g) integer-path delivery of the Interface Stilling override (Coda G2) ─

    /**
     * TA1 (what tested): SOURCE PIN (a literal-signature text assertion, not a runtime
     *   test). In `SessionCreationDispatcher.kt` (comment lines stripped) there are
     *   exactly three `SessionFactory.createIntegerSession(` calls, and each
     *   paren-balanced call window contains all three deliveries:
     *   `postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs()`,
     *   `setInterfaceRetryCountOverride = setInterfaceRetryCountOverride()` and
     *   `forceIfaceResetOverride = forceIfaceResetOverride()`. In `SessionFactory.kt`, the
     *   `createIntegerSession` body (to the next factory function) declares all three
     *   parameters (`postSetInterfaceDelayOverrideMs: Int?`, `setInterfaceRetryCountOverride: Int?`,
     *   `forceIfaceResetOverride: Boolean?`) and forwards each to the session
     *   (`postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs,`,
     *   `setInterfaceRetryCountOverride = setInterfaceRetryCountOverride,`,
     *   `forceIfaceResetOverride = forceIfaceResetOverride,`). In `PacedStreamingSession.kt` the
     *   native open sets `postSetInterfaceDelayMs = resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs)`
     *   and the resolver is `overrideMs ?: ...DEFAULT_POST_SET_INTERFACE_DELAY_MS`.
     *
     * TA2 (user-observable): A listener who sets Interface Stilling, Communion
     *   Attempts or Force Conduit Reset and plays a network (HTTP) lossless PCM track
     *   under Bit Perfect gets the settings they chose, as they do on every other path;
     *   a dropped delivery, or a factory body that no longer declares or forwards one of
     *   the three, leaves that session on the defaults regardless of the Annex (for a
     *   TC44Grip owner, the dwell is the difference between a track that plays and one
     *   that is silent at 100ms).
     *
     * TA3 (semantics): Coda campaign doc
     *   `memory/completed/campaign_rite_of_the_measured_idle_coda.md` §8 G2 item 2
     *   (the integer-path override gap, Scrutator P2; extended by the Senioris ruling to
     *   the sibling retry-count and force-reset overrides): one override plumbing for every
     *   session-creation path (PlaybackService collector to dispatcher to factory to
     *   session); WL-PIN-1 (literal signature). The JVM suite cannot build an integer
     *   HTTP session end to end (it needs a live native decoder and a USB connection),
     *   so the delivery is pinned at the call sites, as the sibling arms' wiring is.
     */
    @Test
    fun `pin (g) - every createIntegerSession call delivers the three Transport Stabilization overrides`() {
        val stripped = stripCommentLines(dispatcherSource)
        val callToken = "SessionFactory.createIntegerSession("
        val opens = Regex(Regex.escape(callToken)).findAll(stripped).map { it.range.last }.toList()
        assertEquals(
            "SessionCreationDispatcher.kt must hold exactly three SessionFactory.createIntegerSession( " +
                "calls (HTTP arm and two local-file arms); a new call site needs this pin extended",
            3, opens.size,
        )
        val deliveryTokens = listOf(
            "postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs(),",
            "setInterfaceRetryCountOverride = setInterfaceRetryCountOverride(),",
            "forceIfaceResetOverride = forceIfaceResetOverride(),",
        )
        for (open in opens) {
            val window = parenBalancedWindow(stripped, open)
            for (deliveryToken in deliveryTokens) {
                assertTrue(
                    "every createIntegerSession call in SessionCreationDispatcher.kt must carry " +
                        "'$deliveryToken' — missing in the call opening at: " +
                        stripped.substring(maxOf(0, open - 40), open + 1).trim(),
                    window.contains(deliveryToken),
                )
            }
        }

        val factory = stripCommentLines(factorySource)
        val bodyStart = factory.indexOf("fun createIntegerSession(")
        assertTrue("SessionFactory.createIntegerSession not found", bodyStart >= 0)
        val bodyEnd = factory.indexOf("fun createDopSession(", bodyStart)
        assertTrue("createDopSession (end boundary of createIntegerSession) not found", bodyEnd > bodyStart)
        val body = factory.substring(bodyStart, bodyEnd)
        for ((declaration, forward) in listOf(
            "postSetInterfaceDelayOverrideMs: Int?" to "postSetInterfaceDelayOverrideMs = postSetInterfaceDelayOverrideMs,",
            "setInterfaceRetryCountOverride: Int?" to "setInterfaceRetryCountOverride = setInterfaceRetryCountOverride,",
            "forceIfaceResetOverride: Boolean?" to "forceIfaceResetOverride = forceIfaceResetOverride,",
        )) {
            assertTrue(
                "SessionFactory.createIntegerSession must declare '$declaration'",
                body.contains(declaration),
            )
            assertTrue(
                "SessionFactory.createIntegerSession must forward the override to the session: '$forward'",
                body.contains(forward),
            )
        }

        val paced = stripCommentLines(pacedSource)
        assertTrue(
            "PacedStreamingSession.kt's native open must set 'postSetInterfaceDelayMs = " +
                "resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs)'",
            paced.contains("postSetInterfaceDelayMs = resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs)"),
        )
        assertTrue(
            "PacedStreamingSession.resolvePostSetInterfaceDelayMs must resolve 'overrideMs ?: ...DEFAULT_POST_SET_INTERFACE_DELAY_MS'",
            Regex("""fun resolvePostSetInterfaceDelayMs\(overrideMs: Int\?\): Int =\s*overrideMs\s*\?:\s*[\w.]*DEFAULT_POST_SET_INTERFACE_DELAY_MS""")
                .containsMatchIn(paced),
        )
    }

    // ─── (h) the dwell a session used is a per-session fact (Coda G2, Logis P2) ──

    /**
     * TA1 (what tested): SOURCE PIN (literal-signature text assertions; the positive case needs a
     *   native sink, which the JVM suite cannot open). `TransportConfig.kt` declares
     *   `val postSetInterfaceDelayMs: Int? = null`. In `SessionFactory.kt` (comments stripped)
     *   exactly four `TransportConfig(` constructions exist and each paren-balanced window carries
     *   `postSetInterfaceDelayMs = PacedStreamingSession.resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs)`.
     *   In `PacedStreamingSession.kt` the `(sink as? NativeUsbByteSink)?.apply` block sets the sink's
     *   dwell through the same resolver and carries one `Log.i(` naming the dwell
     *   (`post-SET_INTERFACE dwell`) before `sink.open(fd`. In `DiagnosticsTextExporter.kt` no
     *   `postSetInterfaceDelayEffectiveMs` survives (the live-engine value is not exported as though
     *   it were the session's dwell) and `postSetInterfaceDelayMs` is printed from the transport
     *   config. The exporter's printed output is proven behaviourally by `DiagnosticsTextExporterTest`.
     *
     * TA2 (user-observable): A diagnostics export names the post-SET_INTERFACE dwell the playing
     *   session actually handed the DAC open, whatever the Interface Stilling slider says afterwards,
     *   and the log shows it at the open. A factory site that dropped the stamp would export an
     *   absent dwell for that session family (a TC44Grip silent-DAC report could not be read against
     *   the dwell in force); a session that resolved its dwell by a different expression than the
     *   factory stamped would export a dwell it did not use.
     *
     * TA3 (semantics): Coda campaign doc
     *   `memory/completed/campaign_rite_of_the_measured_idle_coda.md` §8 G2 item 2 (the dwell export)
     *   with the Logis P2 that it be a per-session fact; `diag.Dev1` (every exported field traces to
     *   what was used); Law T4 (static configuration is assembled once at session assembly, in
     *   `TransportConfig`); WL-PIN-1 (literal signature).
     */
    @Test
    fun `pin (h) - every TransportConfig assembly stamps the session's own resolved dwell and the open logs it`() {
        val config = stripCommentLines(readSource("java/com/voxmachinaaudio/player/audio/TransportConfig.kt", "TransportConfig.kt"))
        assertTrue(
            "TransportConfig must declare 'val postSetInterfaceDelayMs: Int? = null'",
            config.contains("val postSetInterfaceDelayMs: Int? = null"),
        )

        val factory = stripCommentLines(factorySource)
        val opens = Regex("""\bTransportConfig\(""").findAll(factory)
            .filter { !factory.substring(maxOf(0, it.range.first - 12), it.range.first).contains("class ") }
            .map { it.range.last }
            .toList()
        assertEquals(
            "SessionFactory.kt must hold exactly four TransportConfig( assembly sites; a new site needs this pin extended",
            4, opens.size,
        )
        val stamp = "postSetInterfaceDelayMs = PacedStreamingSession.resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs)"
        for (open in opens) {
            assertTrue(
                "every TransportConfig( assembly in SessionFactory.kt must carry '$stamp' - missing in the call opening at: " +
                    factory.substring(maxOf(0, open - 40), open + 1).trim(),
                parenBalancedWindow(factory, open).contains(stamp),
            )
        }

        val paced = stripCommentLines(pacedSource)
        val applyIdx = paced.indexOf("(sink as? NativeUsbByteSink)?.apply {")
        assertTrue("the session's NativeUsbByteSink apply block not found", applyIdx >= 0)
        val openIdx = paced.indexOf("sink.open(fd", applyIdx)
        assertTrue("sink.open(fd not found after the apply block", openIdx > applyIdx)
        val applyToOpen = paced.substring(applyIdx, openIdx)
        assertTrue(
            "the native open's apply block must set the dwell through the session's resolver",
            applyToOpen.contains("postSetInterfaceDelayMs = resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs)"),
        )
        assertEquals(
            "the native open's apply block must log the dwell used exactly once ('post-SET_INTERFACE dwell')",
            1, applyToOpen.split("post-SET_INTERFACE dwell").size - 1,
        )
        assertTrue(
            "the dwell log must be a Log.i call",
            Regex("""Log\.i\(\s*TAG,\s*"open: post-SET_INTERFACE dwell""").containsMatchIn(applyToOpen),
        )

        val exporter = stripCommentLines(
            readSource("java/com/voxmachinaaudio/player/audio/diagnostics/DiagnosticsTextExporter.kt", "DiagnosticsTextExporter.kt"),
        )
        assertFalse(
            "DiagnosticsTextExporter must not export 'postSetInterfaceDelayEffectiveMs' (a live-engine value is not the session's dwell)",
            exporter.contains("postSetInterfaceDelayEffectiveMs"),
        )
        assertTrue(
            "DiagnosticsTextExporter must print the session's dwell from the transport config",
            exporter.contains("appendNullable(\"postSetInterfaceDelayMs\", tc.postSetInterfaceDelayMs)"),
        )
    }

    /** The text of the call whose opening paren sits at [openIdx] in [src], through its
     *  matching close paren (comment-stripped source; the call arguments carry no
     *  string-literal parens). */
    private fun parenBalancedWindow(src: String, openIdx: Int): String {
        assertEquals("expected an opening paren at the window start", '(', src[openIdx])
        var depth = 0
        for (i in openIdx until src.length) {
            when (src[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return src.substring(openIdx, i + 1)
                }
            }
        }
        error("unbalanced parentheses from offset $openIdx")
    }

    // ─── (d) CodexScreen.kt: no false UAC1-prefixed doctrine copy ──────────

    /**
     * TA1 (what tested): `CodexScreen.kt` contains none of the three false
     *   `UAC1 Interface Stilling` / `UAC1 Communion Attempts` /
     *   `UAC1 Force Conduit Reset` doctrine phrases.
     *
     * TA2 (user-observable): A reverted Codex entry repeats the mislabel in
     *   the user-facing doctrine surface Linguistica identified as the
     *   cascade site (preflight ledger, Magos Linguistica).
     *
     * TA3 (semantics): Campaign doc A3 cascade; WL-PIN-1 §6 fourth bullet.
     */
    @Test
    fun `CodexScreen carries none of the three false UAC1-prefixed doctrine phrases`() {
        val stripped = stripCommentLines(codexSource)
        for (phrase in listOf(
            "UAC1 Interface Stilling",
            "UAC1 Communion Attempts",
            "UAC1 Force Conduit Reset",
        )) {
            assertEquals(
                "CodexScreen.kt must contain no '$phrase'",
                0, stripped.split(phrase).size - 1,
            )
        }
    }

    // ─── (e) PacedStreamingSession.kt: symmetric PRE_OPEN_SETTLE_MS ────────

    /**
     * TA1 (what tested): windowed by signature from the single
     *   `claimAudioInterfaces()` CALL to the `sink.open(fd` call — INV-6's
     *   own boundary ("before ... and sink.open"), the literal is unique in
     *   the file (Logis G2 preflight: the `claimAudioInterfaces()` call
     *   occurs exactly once ahead of the `private fun` declaration further
     *   down the file, so the FIRST occurrence is unambiguously the call).
     *   Inside the window: no `subslotSize` comparison feeding the sleep, no
     *   `60L else 25L` / no `else 25L`, exactly one `Thread.sleep(` call
     *   total, which must be `Thread.sleep(PRE_OPEN_SETTLE_MS)`. File-wide:
     *   `const val PRE_OPEN_SETTLE_MS` declared exactly once at `60L`; no
     *   `Thread.sleep(25L)` / `Thread.sleep(60L)` / `Thread.sleep(settleMs)`
     *   survives anywhere in the file.
     *
     * TA2 (user-observable): A reverted conditional, or a re-split into two
     *   differently-valued landings, silently re-narrows the settle back to
     *   25ms on the incoming direction the field ledger names as the failing
     *   one (DC04 Ultra 24-bit to 16-bit) — exactly the state the Regent's
     *   ruling retired.
     *
     * TA3 (semantics): Campaign doc §13 B1; INV-6/INV-7/INV-8; WL-PIN-1
     *   (loosely invoked, per the same idiom as pins (a)-(d) — a single call
     *   site, not a multi-door render mechanism).
     */
    @Test
    fun `pin (e) - pre-open settle is one symmetric constant, no subslot conditional survives`() {
        val window = preOpenSettleWindow()

        val subslotComparison = Regex("""subslotSize\s*[<>=!]""").find(window)
        assertTrue(
            "PacedStreamingSession.kt's pre-open settle window must carry no " +
                "subslotSize comparison feeding the sleep — found: " +
                "${subslotComparison?.value}",
            subslotComparison == null,
        )

        assertEquals(
            "PacedStreamingSession.kt's pre-open settle window must contain no '60L else 25L'",
            0, window.split("60L else 25L").size - 1,
        )
        assertEquals(
            "PacedStreamingSession.kt's pre-open settle window must contain no 'else 25L'",
            0, window.split("else 25L").size - 1,
        )

        val genericSleepCount = window.split("Thread.sleep(").size - 1
        assertEquals(
            "PacedStreamingSession.kt's pre-open settle window must contain exactly one " +
                "'Thread.sleep(' call total — a second, freshly-named subslot-conditional " +
                "sleep spliced in ahead of 'sink.open(fd' would survive the specific-token " +
                "check below unless caught here — found $genericSleepCount",
            1, genericSleepCount,
        )

        val sleepToken = "Thread.sleep(PRE_OPEN_SETTLE_MS)"
        val sleepCount = window.split(sleepToken).size - 1
        assertEquals(
            "PacedStreamingSession.kt's pre-open settle window must call '$sleepToken' " +
                "exactly once — found $sleepCount",
            1, sleepCount,
        )

        val stripped = stripCommentLines(pacedSource)
        val declToken = "const val PRE_OPEN_SETTLE_MS"
        assertEquals(
            "PacedStreamingSession.kt must declare 'const val PRE_OPEN_SETTLE_MS' exactly once",
            1, stripped.split(declToken).size - 1,
        )
        val declIdx = pacedSource.indexOf(declToken)
        assertTrue("PRE_OPEN_SETTLE_MS declaration not found", declIdx >= 0)
        assertTrue(
            "PRE_OPEN_SETTLE_MS must be declared with value 60L",
            pacedSource
                .substring(declIdx, minOf(pacedSource.length, declIdx + declToken.length + 12))
                .contains("= 60L"),
        )

        for (staleToken in listOf("Thread.sleep(25L)", "Thread.sleep(60L)", "Thread.sleep(settleMs)")) {
            assertEquals(
                "PacedStreamingSession.kt must contain no stale sleep literal '$staleToken'",
                0, stripped.split(staleToken).size - 1,
            )
        }
    }

    /** Pin (e)'s window: from the single [claimAudioInterfaces] CALL (the
     *  FIRST occurrence of the literal token in file order — the `private
     *  fun` declaration sits further down the file and is guarded against
     *  below) to the `sink.open(fd` call — INV-6's own boundary ("before
     *  ... and sink.open"); the literal is unique in the file, asserted
     *  found by name below. Widened from the prior first-`// `-marker
     *  boundary (Logis G2 close [P1]): a hollowing that leaves
     *  `Thread.sleep(PRE_OPEN_SETTLE_MS)` untouched but splices a freshly-
     *  named subslot-conditional sleep between the old end marker and
     *  `sink.open` must still fall inside the asserted window. The window
     *  holds the walk's sink setup, which now includes the answering capture
     *  alt and cause the session hands the sink; the capture claim itself sits inside
     *  `claimAudioInterfaces()` and its capture alt select sits in native,
     *  before native's own post-SET_INTERFACE dwell, so neither adds a sleep
     *  here. Anchored by content, never by line number (WL-PIN-1). */
    private fun preOpenSettleWindow(): String {
        val callToken = "claimAudioInterfaces()"
        val callIdx = pacedSource.indexOf(callToken)
        assertTrue("claimAudioInterfaces() call not found", callIdx >= 0)
        assertFalse(
            "expected the CALL site (first occurrence in file order), not the " +
                "'private fun' declaration further down the file",
            pacedSource.substring(maxOf(0, callIdx - 20), callIdx).contains("fun "),
        )

        val logAnchor = "Pre-open settle delay:"
        val logIdx = pacedSource.indexOf(logAnchor, callIdx)
        assertTrue(
            "'Pre-open settle delay:' log text not found after the claimAudioInterfaces() call",
            logIdx > callIdx,
        )

        val endToken = "sink.open(fd"
        val endIdx = pacedSource.indexOf(endToken, logIdx)
        assertTrue(
            "'$endToken' call not found after the Pre-open settle delay log line — " +
                "pin (e)'s end boundary (INV-6's own boundary) is missing",
            endIdx > logIdx,
        )

        return pacedSource.substring(callIdx, endIdx)
    }

    // ─── Helpers (mirrors SingleLifecycleSourceGrepTest's idiom) ──────────

    /** Every non-comment occurrence of [marker] in [src], as offsets into the
     *  UNSTRIPPED source ([stripCommentLines] preserves line count and leaves
     *  every non-comment line byte-identical). */
    private fun allNonCommentOccurrences(src: String, marker: String): List<Int> {
        val strippedLines = stripCommentLines(src).split("\n")
        val originalLines = src.split("\n")
        assertEquals("stripCommentLines must preserve line count", originalLines.size, strippedLines.size)
        val indices = mutableListOf<Int>()
        var lineStartOffset = 0
        for (i in originalLines.indices) {
            var col = strippedLines[i].indexOf(marker)
            while (col >= 0) {
                indices += lineStartOffset + col
                col = strippedLines[i].indexOf(marker, col + 1)
            }
            lineStartOffset += originalLines[i].length + 1
        }
        return indices
    }

    /** Blanks lines whose trimmed text begins with `*` or `//` (KDoc body
     *  lines and line comments; also covers C++ `//` line comments). Mirrors
     *  [SingleLifecycleSourceGrepTest]. */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }
}
