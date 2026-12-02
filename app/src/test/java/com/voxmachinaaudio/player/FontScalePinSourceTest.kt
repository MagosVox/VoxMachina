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

package com.voxmachinaaudio.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source pin for the font-scale pin's reach over every context the Engine hands to a text
 * toast — Rite of the Raised Throne, Gate 1 reopen, campaign §14 (Regent ruling 2026-09-29);
 * Geometric Canon Amendment V; `registry.L8`.
 *
 * ## TA1 (what is tested)
 * Every `Toast.makeText(` call site under `app/src/main` (a known count — the vacuity guard)
 * passes either a context bound in the composition (`LocalContext.current`, the Activity's,
 * pinned by `MainActivity.attachBaseContext`) or an application context wrapped by
 * `FontScalePin.pinned(...)`. No site passes a bare `.applicationContext`. `MainActivity`
 * applies `FontScalePin.overrideConfiguration()` — the one definition of the override. The
 * test is a source scan (the JVM has no Compose or Toast harness); it names each offending
 * site by file and line. Each site's context is resolved to the NEAREST PRECEDING `val` of that
 * name in the file (a file may rebind `context` per composable); a site with NO preceding
 * binding must name the Activity itself (`this@…`) — a bare parameter, whose origin the scan
 * cannot see, is an offender until bound as a local `val`; and every `Toast.makeText(`
 * occurrence must be captured by the identifier scan — a site that passed an expression instead
 * of a bound name would fail the count, never slip beneath it. The limit, stated: the lookup is
 * by NAME within the file, not by scope — a parameter that shares its name with an earlier `val`
 * in the same file resolves to that `val` — and the scan reads a binding's TEXT for two literal
 * tokens and nothing else: `FontScalePin.pinned(` (the wrap — counted, whatever it wraps) and
 * `applicationContext` (unwrapped — an offender). A binding that carries neither is invisible to
 * it and passes as the composition's context would, whatever it names: an alias (`val ctx =
 * appCtx`), a self-shadow (`val context = context`), a helper that returns the application
 * context, among others. This is a source pin, not data-flow analysis. A new site keeps the
 * convention the three application-context sites keep today: bind the name you pass DIRECTLY from
 * its origin, wrapped — `val appCtx = FontScalePin.pinned(x.applicationContext)` — so that the
 * one binding the scan reads carries the wrap.
 *
 * ## TA2 (user-observable behaviour protected)
 * On API 29, where a text toast inflates in-process, every toast the Engine shows holds the
 * design size whatever the OS "Font size" setting. (From API 30 the system draws text toasts
 * itself — the pin's stated boundary, Amendment V.)
 *
 * ## TA3 (semantics preserved)
 * - Geometric Canon Amendment V — the pin's reach is stated to the site, never inferred.
 * - `registry.L8` — one definition of the override (`FontScalePin`), consumed by the Activity
 *   and by the application-context sites.
 * - `test_attestation_charter.md` TA1/TA2/TA3 declared per test.
 */
class FontScalePinSourceTest {

    private val mainSrc: File = listOf("src/main/java", "app/src/main/java").map(::File).first { it.isDirectory }

    /**
     * Every `Toast.makeText(` under `app/src/main` — the count guards the scan against vacuity. Its ledger: set at 42 by
     * `60125c08b`; Shaped Bit G3 `434fa428a` +1; Borne Scroll G2 `3e90768ec` -3; Rooted Scroll G2 `0c034b476` +3; Arrayed
     * Shelf G3 `1f5039501` +1 (the reorder-failure toast). A new or removed site moves this number in the same commit.
     *
     * Rite of the Shared Witness G1 (lock section 3 G1.7: "Both toasts are new `Toast.makeText` sites: they pass
     * `FontScalePin.pinned(appContext)`"; Juris P1-5): +1 site (the one toast site for the crafting, saved and failure
     * toasts; `PlaybackViewModel.shareToast` at G1, moved whole by Amendment B to `ShareWitnessCraft.toast` in `share/`, count
     * unchanged), bound to `FontScalePin.pinned(...)`, so 45 sites and 3 wrapped. The counts were set from a grep of the source,
     * never guessed; a site that does not pass the pinned application context is a DEVIATION from the lock to report, not to absorb
     * here. Binding convention the scan requires: a local `val` bound DIRECTLY from the origin, wrapped, ABOVE the call, e.g.
     * `val appCtx = FontScalePin.pinned(x.applicationContext)` then `Toast.makeText(appCtx, ...)`.
     */
    private val expectedToastSites = 45

    /** The sites whose binding carries `FontScalePin.pinned(`: the two application-context sites that predate the Shared Witness (CodexScreen and a PlaybackViewModel toast), and the share craft's toast (`ShareWitnessCraft.toast` since Amendment B). */
    private val expectedWrappedSites = 3

    private val toastCall = Regex("""Toast\.makeText\(\s*([A-Za-z_][A-Za-z0-9_@]*)\s*,""")

    /** Every `Toast.makeText(` whatever its first argument — the exhaustiveness guard on [toastCall]. */
    private val anyToastCall = Regex("""Toast\.makeText\(""")

    private fun kotlinSources(): List<File> = mainSrc.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun everyToastSiteIsCounted_andNoneIsFedABareApplicationContext() {
        var sites = 0
        var rawSites = 0
        var wrapped = 0
        val offenders = mutableListOf<String>()
        kotlinSources().forEach { file ->
            val src = file.readText()
            rawSites += anyToastCall.findAll(src).count()
            toastCall.findAll(src).forEach { m ->
                sites++
                val ctxName = m.groupValues[1]
                val line = src.substring(0, m.range.first).count { it == '\n' } + 1
                // The context argument's binding: the nearest `val <name> = ...` ABOVE the call (a file
                // may rebind the same name per composable); none means `this@Activity` / a parameter.
                val binding = Regex("""val\s+${Regex.escape(ctxName)}\s*=\s*([^\n]+)""").findAll(src)
                    .lastOrNull { it.range.first < m.range.first }?.groupValues?.get(1)?.trim()
                // The binding's text is read for two tokens: the wrap (counted, whatever it wraps) and a
                // bare `applicationContext` (an offender). Any other binding is invisible — the KDoc's limit.
                when {
                    binding == null && !ctxName.startsWith("this@") ->
                        offenders += "${file.name}:$line ($ctxName has no preceding `val` binding — bind it locally so the scan can see its origin)"
                    binding != null && binding.contains("FontScalePin.pinned(") -> wrapped++
                    binding != null && binding.contains("applicationContext") ->
                        offenders += "${file.name}:$line ($ctxName = $binding)"
                }
            }
        }
        assertEquals("every Toast.makeText( must pass a bound identifier the scan can resolve", rawSites, sites)
        assertEquals("Toast.makeText sites under app/src/main (vacuity guard — update on adding/removing a toast)", expectedToastSites, sites)
        assertTrue("every toast context must be the Activity (`this@`) or a local `val`; application contexts wrapped by FontScalePin.pinned(...): $offenders", offenders.isEmpty())
        assertEquals("toast sites whose binding carries FontScalePin.pinned(", expectedWrappedSites, wrapped)
    }

    @Test
    fun mainActivityAppliesTheOneOverrideDefinition() {
        val src = File(mainSrc, "com/voxmachinaaudio/player/MainActivity.kt").readText()
        // Anchored to the body, after super: applied anywhere else (onCreate, or before
        // super.attachBaseContext) the platform throws at runtime and only the instrumented pin would see it.
        // The anchor fails CLOSED on every structural deviation from that shape (whitespace alone
        // passes) — a comment between the two statements or a renamed `newBase` parameter fails it too;
        // retrue the pattern with the body.
        assertTrue("MainActivity.attachBaseContext must apply FontScalePin.overrideConfiguration() in its body, after super.attachBaseContext",
            Regex("""override fun attachBaseContext\(newBase: Context\) \{\s*super\.attachBaseContext\(newBase\)\s*applyOverrideConfiguration\(FontScalePin\.overrideConfiguration\(\)\)\s*\}""")
                .containsMatchIn(src))
        assertEquals("exactly one attachBaseContext override", 1, Regex("""override fun attachBaseContext\(""").findAll(src).count())
    }

    @Test
    fun theOverrideSetsOnlyFontScale() {
        val src = File(mainSrc, "com/voxmachinaaudio/player/FontScalePin.kt").readText()
        assertTrue(src.contains("Configuration().apply { fontScale = PINNED_FONT_SCALE }"))
        assertEquals("no other Configuration field is set by the override", 1, Regex("""Configuration\(\)\.apply""").findAll(src).count())
        assertTrue(src.contains("const val PINNED_FONT_SCALE = 1f"))
    }
}
