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

package com.voxmachinaaudio.player.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Raised Word — G1 + G2 + the G2 reconciliation coda (campaign doc
 * `campaign_rite_of_the_raised_word.md` §5 G1-FIXUP, §6, and the G2
 * reconciliation coda §9-9). Source-scanning guards, mirroring the project's
 * established `*SourceGrepTest` idiom (see
 * [com.voxmachinaaudio.player.engine.session.StickyFollowerSourceGrepTest],
 * [com.voxmachinaaudio.player.engine.session.MeasuredIdleSourceGrepTest]):
 * production source is parsed as text and structural invariants are asserted
 * by literal signature, never by line number (WL-PIN-1) — line numbers on the
 * touched files drift release to release (the campaign doc's own
 * `MainActivity.kt:7404` citation had already drifted to `:7510` by the time
 * this fixup ran).
 *
 * ## Pin inventory
 *
 * (a) **INV-1(ii) carry-site guard** — the G2 reconciliation coda (campaign
 *     §9-9/§9, Regent-ruled 2026-09-25) folded P1-1 into `secondary` and
 *     P1-1b into `tertiary`, converting seven of the eight α=0.65 sites and
 *     the one α=0.45 `SubThresholdFooter.kt` site. The ONE remaining
 *     α=0.65 literal is `EqBandListContent.kt`'s gain-sign ternary — a
 *     genuinely role-gated site (the dim half encodes negative/cut gain,
 *     INV-3(ii)) that was never a candidate for conversion and stays
 *     static permanently. The ONE remaining α=0.45 literal is
 *     `TheMovement.kt`'s unrelated `satFill` constant (never a read-text
 *     site at all). This pin greps the CURRENT literal counts across the
 *     whole of `app/src/main` and asserts they hold — a further drop means
 *     the sole role-gated survivor was wrongly converted, corrupting the
 *     gain-sign color distinction. Pinned by literal-signature count, never
 *     by file:line position.
 * (b) **INV-2/INV-3(ii) role-guard** — no source line that reads
 *     `LocalTextContrastColors.current` may also, on that same line,
 *     contain a decorative/structural/role-conditional marker
 *     (`if (` / `.border(` / `Divider` / `TrackColor` / `ThumbColor` /
 *     `tint =` / `disabled`). This is the automated backstop for the G1
 *     Veritas P0 (Juris): a role-conditional (interaction-state) or
 *     decorative/structural `DimWhite` read must never be converted to the
 *     dynamic local, since lifting it would either brighten a disabled
 *     control toward "looks active" (false affordance) or paint a
 *     boundary/track/tint element with read-text tier logic it was never
 *     meant to carry. A line whose every read is the `lead` title tier is
 *     exempt from `if (` only (Ruling 3/4: the inactive arm of a title's
 *     state ternary lifts); all other tokens still guard `lead`.
 * (c) **G2 reconciliation-coda guards** — four additional source-scanning
 *     pins added alongside the fold: the `PlaybackStateStore` writer clamps
 *     its ordinal (`coerceIn(0, 4)`); the Display row's "Text Contrast"
 *     subtitle sits in the accent tier, not `DimWhite` (D1/§6 row-tier
 *     pin); `TextContrastScreen.kt` carries no structural hardcoded `.dp`
 *     literal (INV-9); and the slider's TalkBack `stateDescription` names
 *     both endpoint anchors ("Standard"/"Maximum").
 */
class TextContrastColorsSourceGrepTest {

    /** Resolves the `app/src/main` root by module-root-vs-app-root fallback,
     *  mirroring [com.voxmachinaaudio.player.engine.session.StickyFollowerSourceGrepTest.mainRoot]. */
    private fun mainRoot(): File {
        val candidates = listOf(File("app/src/main"), File("src/main"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("app/src/main not found — check working directory is project/module root.")
    }

    /** Every Kotlin source file under `app/src/main`, recursively — both
     *  pins below concern Kotlin `Color`/composable literals only, so the
     *  sweep is `.kt`-scoped (unlike the native-touching
     *  [com.voxmachinaaudio.player.engine.session.StickyFollowerSourceGrepTest],
     *  which also walks `.cpp`/`.h`). */
    private val allMainKotlinFiles: List<File> by lazy {
        mainRoot().walkTopDown()
            .filter { it.isFile }
            .filter { it.extension == "kt" }
            .toList()
    }

    /** Blanks lines whose trimmed text begins with `*` or `//` (KDoc body
     *  lines and line comments). Mirrors
     *  [com.voxmachinaaudio.player.engine.session.StickyFollowerSourceGrepTest.stripCommentLines]
     *  — needed here because [VoxAphorism.kt] cites the exact converted
     *  literal (`LocalTextContrastColors.current.tertiary`) inside its own
     *  KDoc, which must not be mistaken for a live call site. */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }

    private fun readAllStripped(file: File): String =
        stripCommentLines(file.readText().replace("\r\n", "\n"))

    // ─── (a) INV-1(ii) carry-site guard ─────────────────────────────────────

    /**
     * TA1 (what tested): the literal `DimWhite.copy(alpha = 0.65f)` occurs
     *   exactly 1 time across `app/src/main` — `EqBandListContent.kt`'s
     *   gain-sign ternary (`color = if (band.gainDb >= 0f) SoftWhite.copy(…)
     *   else DimWhite.copy(alpha = 0.65f)`), the sole ROLE-GATED survivor
     *   of the G2 reconciliation-coda fold (Regent-ruled, §9-9: P1-1 folded
     *   into `secondary`), correctly EXCLUDED — converting it would collapse
     *   the gain-sign color distinction (INV-3(ii)).
     *
     * TA2 (user-observable): a lower count (0) means this last role-gated
     *   site was wrongly converted, silently recoloring a negative-gain EQ
     *   readout as it lifted with the setting — a functional regression, not
     *   just a visual one. A higher count would mean a new, unreviewed
     *   α=0.65 site appeared without going through the fold decision.
     *
     * TA3 (semantics): campaign §2/§5 G1 P1-1 (fold ruling, §9-9), §3
     *   INV-3(ii) (role-gated exclusion), §6 INV-1(ii).
     */
    @Test
    fun `the sole role-gated α=0point65 survivor remains an unconverted literal`() {
        var count = 0
        for (file in allMainKotlinFiles) {
            count += readAllStripped(file).split("DimWhite.copy(alpha = 0.65f)").size - 1
        }
        assertEquals(
            "DimWhite.copy(alpha = 0.65f) must occur exactly 1 time across app/src/main " +
                "(EqBandListContent.kt's role-gated gain-sign ternary, permanently excluded per " +
                "INV-3(ii)); any other count means a site was wrongly converted or a new " +
                "unreviewed site appeared — found $count",
            1, count,
        )
    }

    /**
     * TA1 (what tested): the literal `DimWhite.copy(alpha = 0.45f)` occurs
     *   exactly 1 time across `app/src/main` — `TheMovement.kt`'s unrelated
     *   `satFill` constant (a non-read-text visualization fill sharing the
     *   same α coincidentally). The former P1-1b carry site,
     *   `SubThresholdFooter.kt:61`, was folded into `tertiary` by the G2
     *   reconciliation coda (Regent-ruled, §9-9) and no longer matches this
     *   literal.
     *
     * TA2 (user-observable): a lower count (0) means `TheMovement.kt`'s
     *   fill was itself converted — an undeclared scope expansion beyond the
     *   campaign's `DimWhite`-only, inline-`@Composable`-`color=`-only
     *   boundary (§2). A higher count means `SubThresholdFooter.kt` (or a
     *   new site) reverted to/introduced an unconverted α=0.45 literal.
     *
     * TA3 (semantics): campaign §2 ("1 site @ α=0.45... NOT sec/quat"), §5
     *   G1 P1-1b + §9-9 (fold ruling), §6 INV-1(ii).
     */
    @Test
    fun `the lone unrelated α=0point45 site remains an unconverted literal`() {
        var count = 0
        for (file in allMainKotlinFiles) {
            count += readAllStripped(file).split("DimWhite.copy(alpha = 0.45f)").size - 1
        }
        assertEquals(
            "DimWhite.copy(alpha = 0.45f) must occur exactly 1 time across app/src/main " +
                "(TheMovement.kt's unrelated satFill, only); the former SubThresholdFooter.kt " +
                "P1-1b carry site was folded into tertiary at G2 — found $count",
            1, count,
        )
    }

    // ─── (b) INV-2/INV-3(ii) role-guard ─────────────────────────────────────

    /** The exact-as-written role-guard token set (campaign §6 INV-2/INV-3,
     *  case-sensitive as written). A line converted to read the dynamic
     *  local must never ALSO carry one of these decorative/structural/
     *  role-conditional markers. */
    private val roleGuardTokens = listOf(
        "if (",
        ".border(",
        "Divider",
        "TrackColor",
        "ThumbColor",
        "BorderColor", // standalone …BorderColor (unchecked/unfocused/disabled*) — distinct from .border( (Logis P1, 2026-09-25)
        "tint =",
        "disabled",
    )

    /** The single token a `lead`-only line is exempt from: the paired-title
     *  rewire (Ruling 4 "All 27") lifts the INACTIVE arm of state ternaries
     *  (`if (active) … else lead`), so `if (` is ruled on `lead` lines. Every
     *  other token still guards `lead`. */
    private val leadExemptToken = "if ("

    private val tierFieldRegex = Regex("""LocalTextContrastColors\.current(?:\.(\w+))?""")
    private val objectAliasRegex = Regex("""\bva[lr]\s+(\w+)\s*=\s*LocalTextContrastColors\.current\s*$""")

    /**
     * Role-guard scan of one (comment-stripped) source text. A line is scanned
     * when it reads the local directly (`LocalTextContrastColors.current…`) or
     * through an object alias — `val contrast = LocalTextContrastColors.current`
     * in `TextContrastScreen.kt`, then `contrast.secondary` — whose use lines
     * never spell out `LocalTextContrastColors`. A line whose every read is
     * `lead` is exempt from [leadExemptToken] only; any other read (or a bare
     * read) keeps the full [roleGuardTokens] set.
     */
    private fun roleGuardViolations(text: String, label: String): List<String> {
        val lines = text.lines()
        val objectAliases = lines.mapNotNull { objectAliasRegex.find(it)?.groupValues?.get(1) }.toSet()
        val offenders = mutableListOf<String>()
        lines.forEachIndexed { index, line ->
            val reads = mutableListOf<String>()
            tierFieldRegex.findAll(line).forEach { reads += it.groupValues[1] } // "" = bare read
            for (alias in objectAliases) {
                Regex("""(?<![\w.])${Regex.escape(alias)}\.(\w+)""").findAll(line).forEach { reads += it.groupValues[1] }
            }
            if (reads.isEmpty()) return@forEachIndexed
            val leadOnly = reads.all { it == "lead" }
            for (token in roleGuardTokens) {
                if (leadOnly && token == leadExemptToken) continue
                if (line.contains(token)) {
                    offenders += "$label:${index + 1} — '$token' co-located with a Text Contrast read " +
                        "(${reads.joinToString { it.ifEmpty { "<bare>" } }}): ${line.trim()}"
                }
            }
        }
        return offenders
    }

    /**
     * TA1 (what tested): across every `.kt` file under `app/src/main`
     *   (KDoc/comment lines stripped, so [VoxAphorism.kt]'s own citation of
     *   the literal is not mistaken for a call site), no line that reads the
     *   Text Contrast local — directly or via an object alias (e.g.
     *   `TextContrastScreen.kt`'s `contrast`) — also carries a role-guard token. Lines reading
     *   `secondary`/`tertiary`/`quaternary` (or a bare/unknown read) are held
     *   to the full token set: `if (`, `.border(`, `Divider`, `TrackColor`,
     *   `ThumbColor`, `BorderColor`, `tint =`, `disabled`. A line whose every
     *   read is `lead` is exempt from `if (` ONLY; the other seven tokens still
     *   guard it.
     *
     * TA2 (user-observable): the dim read-text tiers must never be lifted on a
     *   role-conditional/decorative line — a lifted disabled control reads as
     *   "looks active", a lifted border/track/tint paints structure with text
     *   logic. Titles (`lead`) are ruled to lift in the INACTIVE arm of a state
     *   ternary, so `if (` is permitted there — but a `lead` read still may
     *   not ride a `disabled…` color, a border, a divider, a switch
     *   track/thumb, or an icon tint.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (Text Contrast carrier; Ruling 3 "Lift the paired titles", Ruling 4
     *   "All 27": inactive arm lifts, gated/disabled arms never lift); campaign
     *   §3 INV-2/INV-3, §6 "Absence-greps".
     */
    @Test
    fun `no LocalTextContrastColors current read is co-located with a role-guard token`() {
        val offenders = mutableListOf<String>()
        for (file in allMainKotlinFiles) {
            offenders += roleGuardViolations(readAllStripped(file), file.path)
        }
        assertTrue(
            "role-guard violation(s) — a converted read shares its line with a decorative/" +
                "structural/role-conditional marker (INV-2/INV-3(ii)):\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    /**
     * TA1 (what tested): the role-guard scanner itself, on hand-written
     *   synthetic lines (not production): an `if (` ternary on a `lead`-only
     *   line passes; the same on a `secondary` line, on a mixed
     *   `lead`+`secondary` line, and on an object-alias `secondary` line is
     *   flagged; `lead` with `tint =`, `.border(`, `disabled` or
     *   `…BorderColor` is flagged, directly or via an object alias.
     *
     * TA2 (user-observable): proves the `lead` exemption is exactly as narrow
     *   as ruled — a scanner that silently exempted everything would let a
     *   lifted disabled control or lifted dim-tier state text through.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (Ruling 3/4: `if (` permitted for lead state sites only).
     */
    @Test
    fun `the role-guard lead exemption covers if-ternaries only and nothing wider`() {
        fun flagged(src: String) = roleGuardViolations(src, "synthetic").isNotEmpty()
        val L = "LocalTextContrastColors.current"
        // permitted
        assertTrue(!flagged("color = if (active) $L.lead else DimWhite.copy(alpha = 0.35f),"))
        assertTrue(!flagged("color = $L.lead,"))
        assertTrue(!flagged("val c = $L\ncolor = if (on) WarmWhiteAccent else c.lead,"))
        // ruled
        assertTrue(flagged("color = if (active) $L.secondary else DimWhite,"))
        assertTrue(flagged("color = if (a) $L.lead else $L.secondary,"))
        assertTrue(flagged("tint = $L.lead,"))
        assertTrue(flagged("modifier = Modifier.border(1.dp, $L.lead),"))
        assertTrue(flagged("disabledContentColor = $L.lead,"))
        assertTrue(flagged("uncheckedBorderColor = $L.lead,"))
        assertTrue(flagged("val c = $L\ncolor = if (x) c.secondary else DimWhite,"))
        assertTrue(flagged("val c = $L\ntint = c.lead,"))
    }

    /**
     * TA1 (what tested): in `BenedictionSubSection.kt` (comment-stripped,
     *   located by path suffix, never line number): (i) the title colour
     *   expression `(if (on) WarmWhiteAccent else if (gated) DimWhite else
     *   LocalTextContrastColors.current.lead)` and (ii) the tagline colour
     *   expression `(if (gated) DimWhite else LocalTextContrastColors.current.lead)`
     *   each exist and are each followed by the multiply form
     *   `.let { it.copy(alpha = it.alpha * greyAlpha) }`; (iii)
     *   `GATED_SECTION_ALPHA = 0.35f` and (iv)
     *   `greyAlpha = if (gated) GATED_SECTION_ALPHA else 1f` still hold.
     *
     * TA2 (user-observable): a gated Benediction section renders exactly as
     *   at HEAD (opaque DimWhite × 0.35) whatever the Text Contrast level, so
     *   an inert section never looks live; and the section's own alpha
     *   multiplies onto the lifted title colour rather than replacing it, so
     *   the ladder's alpha is never discarded.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (Ruling 4 "All 27": inactive arm lifts, gated/disabled arms never
     *   lift; a site's own alpha multiplies onto `lead`, never replaces).
     */
    @Test
    fun `Benediction gated arm renders as at HEAD and its alpha multiplies onto lead`() {
        val stripped = readAllStripped(sourceFile("ui/screens/dsp/BenedictionSubSection.kt"))
        val multiply = ".let { it.copy(alpha = it.alpha * greyAlpha) }"
        val title = "(if (on) WarmWhiteAccent else if (gated) DimWhite else LocalTextContrastColors.current.lead)"
        val tagline = "(if (gated) DimWhite else LocalTextContrastColors.current.lead)"
        assertTrue(
            "Benediction title must keep the gated arm 'if (gated) DimWhite else' and multiply greyAlpha " +
                "onto its colour — '$title$multiply' not found",
            stripped.contains(title + multiply),
        )
        // "(if (gated)" with its opening paren is not a substring of the title ("else if (gated)").
        assertTrue(
            "Benediction tagline must keep the gated arm 'if (gated) DimWhite else' and multiply greyAlpha " +
                "onto its colour — '$tagline$multiply' not found",
            stripped.contains(tagline + multiply),
        )
        assertEquals(
            "both the title and the tagline must use the multiply form (exactly 2 occurrences)",
            2, stripped.split(multiply).size - 1,
        )
        assertTrue(
            "GATED_SECTION_ALPHA must remain 0.35f (the HEAD gated dimming)",
            stripped.contains("GATED_SECTION_ALPHA = 0.35f"),
        )
        assertTrue(
            "greyAlpha must remain 'if (gated) GATED_SECTION_ALPHA else 1f'",
            stripped.contains("greyAlpha = if (gated) GATED_SECTION_ALPHA else 1f"),
        )
    }

    /**
     * TA1 (what tested): `MarkerPill.kt` (comment-stripped, located by path
     *   suffix) contains `color.copy(alpha = color.alpha * 0.18f)` and does
     *   NOT contain `color.copy(alpha = 0.18f)`.
     *
     * TA2 (user-observable): a pill given a tier colour (e.g. `lead`, which is
     *   semi-transparent at stops 3–4) keeps that tier's alpha on its tinted
     *   background instead of discarding it; for opaque callers the tint is
     *   byte-identical to before.
     *
     * TA3 (semantics): `Doctrine/ui_canonical_registry.md registry.C8`
     *   (a site's own alpha multiplies onto the tier colour, never replaces it).
     */
    @Test
    fun `MarkerPill background multiplies its tint alpha onto the given colour`() {
        val stripped = readAllStripped(sourceFile("ui/components/MarkerPill.kt"))
        assertTrue(
            "MarkerPill.kt must tint its background with 'color.copy(alpha = color.alpha * 0.18f)' (multiply)",
            stripped.contains("color.copy(alpha = color.alpha * 0.18f)"),
        )
        assertTrue(
            "MarkerPill.kt must not replace the caller's alpha with 'color.copy(alpha = 0.18f)'",
            !stripped.contains("color.copy(alpha = 0.18f)"),
        )
    }

    /**
     * TA1 (what tested): [allMainKotlinFiles] actually finds source (a
     *   non-vacuous sweep) AND at least one genuine
     *   `LocalTextContrastColors.current` call site exists in the tree — a
     *   sanity control so the role-guard test above cannot pass vacuously
     *   (e.g. via a working-directory misconfiguration that yields zero
     *   files, or a regression that silently reverted every G1 conversion).
     *
     * TA2 (user-observable): a vacuously-passing role-guard test is a false
     *   green — it would never again catch the exact regression it exists
     *   for.
     *
     *   Also asserts at least one live `LocalTextContrastColors.current.lead`
     *   read exists, so the role-guard's `lead` exemption path is exercised
     *   against real production lines, not only synthetic ones.
     *
     * TA3 (semantics): standing discipline (sanity control mirrored from
     *   [com.voxmachinaaudio.player.engine.session.StickyFollowerSourceGrepTest]'s
     *   own non-empty-sweep assertion); `Doctrine/ui_canonical_registry.md
     *   registry.C8` (the `lead` tier's live call sites).
     */
    @Test
    fun `the sweep is non-vacuous — files are found and converted call sites exist`() {
        val files = allMainKotlinFiles
        assertTrue("expected to find .kt source files under app/src/main; found none", files.isNotEmpty())

        var callSiteCount = 0
        var leadSiteCount = 0
        for (file in files) {
            val stripped = readAllStripped(file)
            callSiteCount += stripped.split("LocalTextContrastColors.current").size - 1
            leadSiteCount += stripped.split("LocalTextContrastColors.current.lead").size - 1
        }
        assertTrue(
            "expected at least one live 'LocalTextContrastColors.current' call site under " +
                "app/src/main (found $callSiteCount) — a zero count would make the role-guard " +
                "test above pass vacuously",
            callSiteCount > 0,
        )
        assertTrue(
            "expected at least one live 'LocalTextContrastColors.current.lead' read under " +
                "app/src/main (found $leadSiteCount) — a zero count would leave the role-guard's " +
                "lead exemption unexercised on production source",
            leadSiteCount > 0,
        )
    }

    // ─── (c) G2 reconciliation-coda guards ──────────────────────────────────

    /** Locates a single production file by its `app/src/main`-relative,
     *  forward-slash-normalized path suffix — the per-file counterpart to
     *  [allMainKotlinFiles]'s whole-tree sweep, still located by signature
     *  (the path suffix) rather than an assumed absolute position. */
    private fun sourceFile(pathSuffix: String): File =
        allMainKotlinFiles.firstOrNull { it.path.replace('\\', '/').endsWith(pathSuffix) }
            ?: error("$pathSuffix not found under app/src/main")

    /**
     * TA1 (what tested): [com.voxmachinaaudio.player.persistence.PlaybackStateStore.setTextContrastLevel]'s
     *   source contains the literal `level.coerceIn(0, 4)`.
     *
     * TA2 (user-observable): the authored ladder has exactly five stops
     *   (index 0..4, §1 D7); an unclamped or mis-bounded ordinal could
     *   persist an out-of-range value that a future ladder reshape resolves
     *   inconsistently (INV-6's fail-quiet posture depends on this clamp).
     *
     * TA3 (semantics): campaign §5 G1-FIXUP INV-6 (`coerceIn` clamp
     *   behavior), `PlaybackStateStore.kt` KDoc on `setTextContrastLevel`.
     */
    @Test
    fun `PlaybackStateStore setTextContrastLevel clamps to the five authored stops`() {
        val stripped = readAllStripped(sourceFile("persistence/PlaybackStateStore.kt"))
        assertTrue(
            "PlaybackStateStore.setTextContrastLevel must clamp with 'level.coerceIn(0, 4)' " +
                "(the five authored ladder stops, INV-6) — literal not found",
            stripped.contains("level.coerceIn(0, 4)"),
        )
    }

    /**
     * TA1 (what tested): within `SettingsDisplaySection.kt` (stripped of comments), the
     *   slice from the `"Text Contrast",` title literal through the subtitle's
     *   `color = WarmWhiteAccent,` exists, contains no `DimWhite`, and the title Text
     *   carries `color = WarmWhiteAccent`; the subtitle Text renders
     *   `color = WarmWhiteAccent`. A missing anchor fails loudly (never a vacuous pass).
     *
     * TA2 (user-observable): D1 (Regent-ruled, campaign §1 D1/§6 row-tier
     *   pin) puts BOTH the row's title AND subtitle in the accent tier so
     *   this control's own label never itself reads as a dimmed tier that
     *   would shift with the very setting it opens — a P0 finding if
     *   regressed (this was the reconciliation coda's own [P0] fix).
     *
     * TA3 (semantics): campaign §1 D1, §6 "Row-tier" pin.
     *
     * Literal retrued 2026-09-30 (Rite of the Trued Baseline): the naming coda `2fae225db`
     * ("app" → "the Engine", user-visible) moved the subtitle and never retrued this pin —
     * WL-PIN-1 pins follow doctrine-true source, never the reverse.
     *
     * Retrued 2026-11-09: narrowed to the row after the Rightful Places closing divider
     * (`bda7d3393`, `HorizontalDivider(color = DimWhite...)`), by the Regent's ruling.
     */
    @Test
    fun `the Display row Text Contrast subtitle renders in the accent tier, not DimWhite`() {
        val stripped = readAllStripped(sourceFile("ui/screens/settings/SettingsDisplaySection.kt"))
        val startAnchor = "\"Text Contrast\","
        val endAnchor = "\"Lift the Engine's fainter text toward greater legibility.\",\n" +
            "                style = MaterialTheme.typography.bodySmall,\n" +
            "                color = WarmWhiteAccent,"
        val start = stripped.indexOf(startAnchor)
        assertTrue("Text Contrast title literal anchor not found — pin would be vacuous", start >= 0)
        val endAt = stripped.indexOf(endAnchor, start)
        assertTrue("Text Contrast subtitle block anchor not found after the title", endAt >= 0)
        val row = stripped.substring(start, endAt + endAnchor.length)
        assertTrue(
            "The Text Contrast row (title + subtitle) must not use DimWhite — D1 puts both in " +
                "the accent tier (WarmWhiteAccent)",
            !row.contains("DimWhite"),
        )
        assertTrue(
            "The Text Contrast row title must render color = WarmWhiteAccent (D1/§6 row-tier pin)",
            row.contains(
                "\"Text Contrast\",\n" +
                    "                style = MaterialTheme.typography.bodyLarge,\n" +
                    "                color = WarmWhiteAccent,",
            ),
        )
        assertTrue(
            "SettingsDisplaySection.kt's Text Contrast row subtitle must render " +
                "color = WarmWhiteAccent (D1/§6 row-tier pin) — literal block not found",
            stripped.contains(
                "\"Lift the Engine's fainter text toward greater legibility.\",\n" +
                    "                style = MaterialTheme.typography.bodySmall,\n" +
                    "                color = WarmWhiteAccent,",
            ),
        )
    }

    /**
     * TA1 (what tested): `TextContrastScreen.kt` contains no `.dp` literal
     *   anywhere in its source.
     *
     * TA2 (user-observable): INV-9 requires the G2 surface's spacing to
     *   bucket via `LocalVoxDimensions` (`voxDims.*`) so it scales correctly
     *   across `VoxScreenClass` and font-scale — a hardcoded `.dp` would
     *   silently defeat that scaling on the very screen the campaign added.
     *
     * TA3 (semantics): campaign §3 INV-9 ("no structural `dp`"), §6
     *   "Absence-greps: … INV-9".
     */
    @Test
    fun `TextContrastScreen has no structural hardcoded dp literal`() {
        val stripped = readAllStripped(sourceFile("ui/screens/TextContrastScreen.kt"))
        assertTrue(
            "TextContrastScreen.kt must not contain a hardcoded '.dp' literal (INV-9 — " +
                "spacing must bucket via voxDims.*)",
            !stripped.contains(".dp"),
        )
    }

    /**
     * TA1 (what tested): the slider's TalkBack `stateDescription` source in
     *   `TextContrastScreen.kt` contains both the literal `"Standard"` and
     *   the literal `"Maximum"`.
     *
     * TA2 (user-observable): a screen-reader user stepping to either
     *   endpoint must hear which end is which, not just "level 1 of 5" —
     *   the reconciliation coda's TalkBack-anchor fix (§ item 2). Losing
     *   either literal silently regresses that announcement back to the
     *   bare ordinal form.
     *
     * TA3 (semantics): campaign §6 "Accessibility: Slider stateDescription".
     */
    @Test
    fun `the slider stateDescription names both endpoint anchors`() {
        val stripped = readAllStripped(sourceFile("ui/screens/TextContrastScreen.kt"))
        assertTrue(
            "TextContrastScreen.kt's slider stateDescription must name the Standard endpoint anchor",
            stripped.contains("\"Text contrast, level 1 of 5, Standard\""),
        )
        assertTrue(
            "TextContrastScreen.kt's slider stateDescription must name the Maximum endpoint anchor",
            stripped.contains("\"Text contrast, level 5 of 5, Maximum\""),
        )
    }
}
