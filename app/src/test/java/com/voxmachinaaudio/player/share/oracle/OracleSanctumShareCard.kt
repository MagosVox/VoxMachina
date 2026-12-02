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

package com.voxmachinaaudio.player.share.oracle

import com.voxmachinaaudio.player.share.*

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import android.content.Context
import android.graphics.Typeface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.res.ResourcesCompat
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.ui.util.formatLongVigilDurationLong
import com.voxmachinaaudio.player.ui.util.formatThousands
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.KindledApex
import com.voxmachinaaudio.player.ui.theme.LaurelBlue
import com.voxmachinaaudio.player.ui.theme.LaurelCautionary
import com.voxmachinaaudio.player.ui.theme.LaurelHeretical
import com.voxmachinaaudio.player.ui.theme.LaurelHereticalAubergine
import com.voxmachinaaudio.player.ui.theme.LaurelHereticalSulfur
import com.voxmachinaaudio.player.ui.theme.LaurelPenitentProstrate
import com.voxmachinaaudio.player.ui.theme.LaurelWarmWhite
import com.voxmachinaaudio.player.ui.theme.OutfitFontFamily
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.util.shareLifted
import androidx.compose.material3.Text
import java.text.DateFormat
import java.util.Locale

// ─── Card-local color tokens (NOT in ui/theme/Color.kt) ────────────────────

// Brightened card-local palette (Regent ruling 2026-05-21 — second pass):
// the original marketing-page values were calibrated against a lighter
// background; on MatteBlack they read too dim and the gold borders ghost
// out. These card-local bumps preserve the marketing palette intent
// (gray-2 still cooler than warm whites, gray-3 still dimmer than gray-2)
// while making the card legible at a glance.
//
// Rite of the Kindred Seal G2.4: the card's own greys (MarketingGray2 as text, BodyDim, AuramiteTint)
// gave way to the Shared Witness card's lifted tokens: [Gray2], the lifted soft and dim whites below,
// and the Auramite 0.22 hairline. MarketingGray2 stays only for the shared marks (FiligreeCorners, the
// section header's "+" and "·"), which the Shared Witness also draws in it.
private val MarketingGray2 = Color(0xFF9A9A92) // was 0xFF585850
private val MarketingGray3 = Color(0xFF303028) // was 0xFF1C1C18 (hairlines / bar substrate)

/** The Share card's lifted soft and dim whites (`ShareWitnessCard.kt`: the same `shareLifted()` of the same theme tokens). */
private val ShareSoftWhite = SoftWhite.shareLifted()
private val ShareDimWhite = DimWhite.shareLifted()

/** The Conferred suffix's dim: the theme's DimWhite at 0.6, lifted by the share step. */
private val ConferredDim = DimWhite.copy(alpha = 0.6f).shareLifted()

/** The Share card's hairline and panel edge: Auramite at 0.22. */
private val AuramiteEdge = Auramite.copy(alpha = 0.22f)

/** Every text weight on the card is raised one step, as the Share card's ([shareLifted]). */
private val WeightNormal = FontWeight.Normal.shareLifted()
private val WeightMedium = FontWeight.Medium.shareLifted()

/**
 * Resolve a `LaurelColor.name` string to its Compose theme token. Mirrors
 * `LaurelColor.toComposeColor()` at `SanctumScreen.kt:1967`; lives card-local
 * so the share package does not take a dependency on the in-app viewmodel.
 *
 * Unknown values (or empty strings, used when a snapshot has no parallel
 * `laurelColors` data) fall back to the existing card-default Auramite —
 * matches pre-color-carryover render behaviour.
 */
private fun resolveLaurelColor(name: String?): Color = when (name) {
    "Gold" -> KindledApex
    "Auramite" -> Auramite
    "WarmWhite" -> LaurelWarmWhite
    "Blue" -> LaurelBlue
    "Cautionary" -> LaurelCautionary
    // ── Wayward Laurels (Rite of the Wayward Laurels — G2) ──────────────────
    "Heretical" -> LaurelHeretical
    "HereticalSulfur" -> LaurelHereticalSulfur
    "HereticalAubergine" -> LaurelHereticalAubergine
    "PenitentProstrate" -> LaurelPenitentProstrate
    else -> {
        // Surface enum drift in debug builds — release silently falls back to
        // Auramite (the safe default, matches pre-color-carryover render).
        if (com.voxmachinaaudio.player.BuildConfig.DEBUG && !name.isNullOrEmpty()) {
            android.util.Log.w(
                "SanctumShareCard",
                "resolveLaurelColor: unknown LaurelColor name '$name' — falling back to Auramite. " +
                    "Add a case to resolveLaurelColor when introducing new LaurelColor variants.",
            )
        }
        Auramite
    }
}

// ─── Canvas dimensions ────────────────────────────────────────────────────

/**
 * Card geometry — separated from pixel resolution.
 *
 * The card is *designed* against a 1080-dp logical canvas; everything in the
 * composition uses dp/sp semantics. The renderer multiplies through by
 * [CARD_DENSITY] (XXHDPI) so the captured bitmap is `1080 dp × 3 = 3240 px`
 * wide. Text declared at, say, 11.sp resolves to 33 actual pixels — crisp
 * when the recipient zooms in. Density(1f, …) — the prior choice — pinned
 * 1 dp = 1 px and produced grainy small text (Regent ruling 2026-05-21).
 */
internal const val CARD_DENSITY: Float = 3f
internal val CARD_WIDTH_DP: Dp = 1080.dp
internal const val CARD_WIDTH_PX: Int = (1080 * 3) // 3240 — keep arithmetic explicit for searchability

/**
 * Body-text scale factor applied via `Density(…, fontScale = CARD_FONT_SCALE)`
 * in the renderer override. The card's body text was originally declared at
 * tightly-set sp values that proved too small for the hallmark aesthetic
 * (Regent ruling 2026-05-21 — second pass after the XXHDPI bump). Bumping
 * fontScale uniformly scales every `.sp` value (fontSize + letterSpacing)
 * in proportion — no per-site edits needed.
 *
 * [HeroName] compensates by dividing its auto-scale ladder by this factor,
 * preserving the hero's visual size (Regent: "Except for the name, that's
 * fine"). Every other text site scales up automatically.
 *
 * `fontScale` here is a **render parameter**, not the system's user-
 * accessibility scale — we override `LocalDensity` so the activity's
 * Configuration value cannot leak in (campaign doc R8 / Geometricus
 * confirmation). The chosen 2.0× scale is a deterministic design value
 * (Regent ruling 2026-05-21 second pass — readability bump for the
 * hallmark aesthetic). Future retunes: update HeroName ladder pre-divisor
 * to match (see [HeroName] inline comment).
 */
internal const val CARD_FONT_SCALE: Float = 2.0f

private val OUTER_HORIZONTAL = 64.dp

// G2.5: the page chrome now carries the frame and the gutters (SanctumShareRenderer), so the
// composition's own top and bottom padding is the hero's and the tail's breathing room only.
private val OUTER_TOP = 40.dp
private val OUTER_BOTTOM = 40.dp

// G2.4: spacing in the Share card's proportions to the text it holds. The Sanctum card is 1080 dp at
// density 3 and font scale 2.0 (6 px per sp); the Share card 540 dp at density 2 and font scale 1.15
// (2.3 px per sp, 3x narrower page: 6.9 px per sp at this width). A Share dp beside a Share text of t sp
// is, beside a Sanctum text of T sp, (2.0 / 1.15) * (T / t) dp here.
//
// Section header (Share: 12 sp title, 9 dp above, 6 dp below; here 30 sp): k = 1.739 * 30 / 12 = 4.348.
private const val HEADER_K: Float = (CARD_FONT_SCALE / SHARE_CARD_FONT_SCALE) * (30f / 12f)
private val SECTION_GAP = (9 * HEADER_K).dp            // 39.1 dp (was 56)
private val SECTION_HEADER_TO_BODY = (6 * HEADER_K).dp // 26.1 dp (was 36)
private val SUB_SECTION_GAP = 28.dp

// Panels (Share: the Source Details block, 10.5 sp body, 10 dp / 5 dp padding, 6 dp radius; here the
// card's 18 sp body): k = 1.739 * 18 / 10.5 = 2.981.
private const val PANEL_K: Float = (CARD_FONT_SCALE / SHARE_CARD_FONT_SCALE) * (18f / 10.5f)
private val PANEL_H_PAD = (10 * PANEL_K).dp   // 29.8 dp
private val PANEL_V_PAD = (5 * PANEL_K).dp    // 14.9 dp
private val PANEL_RADIUS = (6 * PANEL_K).dp   // 17.9 dp
private val PANEL_GAP = (6 * PANEL_K).dp      // 17.9 dp between stacked panels (was 18 / 20)

/** The panel's edge: the page frame's own hairline weight, 6 px (the Share card's 2 px at 1080, tripled). */
private val PANEL_BORDER = 2.dp

/** The Share card's translucent black panel fill (`ShareWitnessCard.kt` SourceDetails). */
private val PANEL_FILL = Color(0xB8000000)

/**
 * Rite of the Dated Standard — tight-bind spacer between the laurel
 * title-row and the "Conferred {date}" suffix line inside [LaurelLine].
 *
 * **SUB-BUCKET SENTINEL — explicitly NOT a `LocalVoxDimensions.current.spacerXxs`
 * lookup.** The card is a fixed-canvas surface ([SanctumShareRenderer.kt] does
 * NOT install a `LocalVoxDimensions` provider — only `LocalDensity` is
 * overridden). The 3.dp value is the Dated Laurel G4 calibrated tight-bind
 * distance and matches `VoxDimensions.Default.spacerXxs` by intent (the
 * on-screen sibling at `SanctumScreen.kt:1885` consumes `voxDims.spacerXxs`
 * for the same suffix-to-title gap).
 *
 * See: `memory/proposed/campaign_rite_of_the_dated_standard.md` (G-Inv 2).
 */
private val LAUREL_SUFFIX_GAP = 3.dp

/**
 * Rite of the Dated Standard — file-scope date formatter for the
 * "Conferred {date}" suffix in [LaurelLine]. Byte-faithful with the on-screen
 * `dateFormatter` at `SanctumScreen.kt:1858-1863` — `DateFormat.SHORT` +
 * `Locale.getDefault()` (locale-aware, device-timezone).
 *
 * File-scope (vs `remember`-inside-composable on the screen side) because the
 * card is composed many times during render-measure passes; allocating a
 * single instance at file load is cheaper. `DateFormat` is NOT thread-safe in
 * the general case, but the card is composed exclusively on the renderer's
 * single composition thread (see [SanctumShareRenderer.kt] — `setContent`
 * inside an off-screen `ComposeView`), so single-instance reuse is safe here.
 */
private val dateFormatter: DateFormat =
    DateFormat.getDateInstance(DateFormat.SHORT, Locale.getDefault())

// ──────────────────────────────────────────────────────────────────────────

/**
 * Rite of the Flown Standard — the Listener's Card.
 *
 * **Variable-height specimen sheet** at fixed 1080 dp width (3240 px at density 3). Rich stats
 * produce taller cards; sparse stats produce shorter cards. The renderer measures with
 * `View.MeasureSpec.UNSPECIFIED` on the height axis, then draws the composition into the PDF's
 * pages, one content slice per page.
 *
 * The root is transparent and the panels translucent: the renderer lays matte black and the gear
 * train under the card, and draws each page's hairline frame, filigree marks and footer numeral
 * over it (see [SanctumShareRenderer]).
 *
 * Card structure (top → bottom; a section whose data is empty is skipped):
 *  ┌──────────────────────────────────────┐
 *  │  + LISTENER'S CARD +                 │
 *  │  gold-fade vertical divider          │
 *  │  M A R T I  (hero name)              │
 *  │  gold-fade underline                 │
 *  │  AUDIOPHILE (principal title)        │
 *  │  STRUCK · XXI · MAII · MMXXVI        │
 *  │  attesting paragraph                 │
 *  │  ◈──────                              │
 *  │  I · THE LONG VIGIL                  │
 *  │    [stat bar: 2 rows of 3 cells]     │
 *  │    vigil lines                       │
 *  │  ◈──────                              │
 *  │  II · THE WITNESSED AUDIBLE          │
 *  │    BY FORMAT / BY FIDELITY           │
 *  │  ◈──────                              │
 *  │  III · THE HARDWARE ANNAL            │
 *  │    [boxed DAC entry] × N             │
 *  │         ◈ per-DAC laurel × M         │
 *  │  ◈──────                              │
 *  │  IV · THE REFRAIN                    │
 *  │    TOP ALBUMS / ARTISTS / TRACKS     │
 *  │  ◈──────                              │
 *  │  V · ACCOLADES                       │
 *  │     ◈ laurel × N (covenant, then     │
 *  │    wayward), each with its priors    │
 *  │  ◈──────                              │
 *  │  [gold Play QR + GOOGLE PLAY]        │
 *  └──────────────────────────────────────┘
 *
 * Section-header pattern is implemented by [SanctumShareSectionHeader], a
 * card-local sibling composable.
 */
/**
 * Optional reporter callback the renderer passes in to collect Y positions
 * of the legal page-break candidates (each `BetweenSections()` site). The
 * first parameter is a stable index per call site; the second is the Y
 * position in the composition's root coordinate space.
 *
 * Layout-aware pagination uses these to pick page breaks that land on
 * section boundaries rather than mid-text. The renderer passes a closure
 * that writes into a `Map<Int, Int>` (latest value per index wins, so
 * repeated layout passes overwrite cleanly).
 *
 * `null` when called from screenshot-test previews (no pagination).
 */
internal typealias BreakPointReporter = (breakIndex: Int, yPx: Int) -> Unit

@Composable
internal fun SanctumShareCard(
    snapshot: SanctumShareSnapshot,
    breakPointReporter: BreakPointReporter? = null,
) {
    val stats = snapshot.stats

    Box(
        modifier = Modifier
            // G2.4: no ground of its own; the renderer lays matte black and the Wheel under it.
            .width(CARD_WIDTH_DP),
    ) {
        Column(
            // Height is unambiguously wrap-content: with the outer
            // `composeView.measure(... UNSPECIFIED ...)` in the production
            // renderer, the Box has no height ceiling. `fillMaxSize` would
            // try to fill Infinity (Compose claims a wrap-content fallback,
            // but that fallback has been fragile across versions);
            // `fillMaxWidth` is unambiguous.
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = OUTER_HORIZONTAL,
                    end = OUTER_HORIZONTAL,
                    top = OUTER_TOP,
                    bottom = OUTER_BOTTOM,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // ─── Hero ───
            SanctumShareSectionHeader("LISTENER'S CARD", numeral = null, weightLifted = true)
            Spacer(Modifier.height(36.dp))
            GoldFadeVertical(heightDp = 80.dp)
            Spacer(Modifier.height(32.dp))
            HeroName(snapshot.name)
            Spacer(Modifier.height(20.dp))
            HeroUnderline()
            Spacer(Modifier.height(22.dp))
            PrincipalTitleSubtitle(stats.principalTitle)
            Spacer(Modifier.height(28.dp))
            StruckStamp(CardStamp.struckLine(snapshot.issued))
            Spacer(Modifier.height(36.dp))
            AttestingParagraph(snapshot.name, snapshot.issued)

            // ─── I · The Long Vigil ───
            BetweenSections(breakIndex = 0, reporter = breakPointReporter)
            SanctumShareSectionHeader("THE LONG VIGIL", numeral = "I", weightLifted = true)
            Spacer(Modifier.height(18.dp))
            ChapterIntro(SanctumShareCopy.longVigilIntro, sectionKey = 1, snapshot.issued)
            Spacer(Modifier.height(SECTION_HEADER_TO_BODY))
            // One panel: the stat bar and the Vigil's lines are one unbreakable unit (no hint inside).
            // No side padding: the bar's own cells carry theirs.
            SharePanel(horizontalPad = 0.dp) {
                StatBar(
                    rows = listOf(
                        listOf(
                            StatCell(value = formatDouble1(stats.audibleHours), label = "HRS"),
                            StatCell(value = formatThousands(stats.daysKindled.toLong()), label = "DAYS"),
                            StatCell(value = formatThousands(stats.tracksHeardWhole.toLong()), label = "WHOLE"),
                        ),
                        listOf(
                            StatCell(value = formatThousands(stats.bpStreakBest.toLong()), label = "BP BEST"),
                            StatCell(value = formatThousands(stats.bpStreakCurrent.toLong()), label = "BP NOW"),
                            StatCell(value = formatThousands(stats.calendarStreakBest.toLong()), label = "DAY BEST"),
                        ),
                    ),
                )
                VigilLines(stats = stats, issuedEpochSec = snapshot.issued)
            }

            // ─── II · The Witnessed Audible ───
            if (stats.formatRowsCopy.isNotEmpty() || stats.fidelityRowsCopy.isNotEmpty()) {
                BetweenSections(breakIndex = 1, reporter = breakPointReporter)
                SanctumShareSectionHeader("THE WITNESSED AUDIBLE", numeral = "II", weightLifted = true)
                Spacer(Modifier.height(18.dp))
                ChapterIntro(SanctumShareCopy.witnessedAudibleIntro, sectionKey = 2, snapshot.issued)
                Spacer(Modifier.height(SECTION_HEADER_TO_BODY))
                if (stats.formatRowsCopy.isNotEmpty()) {
                    HistogramSubsection(label = "BY FORMAT", rows = stats.formatRowsCopy)
                }
                if (stats.formatRowsCopy.isNotEmpty() && stats.fidelityRowsCopy.isNotEmpty()) {
                    Spacer(Modifier.height(PANEL_GAP))
                }
                if (stats.fidelityRowsCopy.isNotEmpty()) {
                    HistogramSubsection(label = "BY FIDELITY", rows = stats.fidelityRowsCopy)
                }
            }

            // ─── III · The Hardware Annal ───
            if (stats.hardwareCopy.isNotEmpty()) {
                BetweenSections(breakIndex = 2, reporter = breakPointReporter)
                SanctumShareSectionHeader("THE HARDWARE ANNAL", numeral = "III", weightLifted = true)
                Spacer(Modifier.height(18.dp))
                ChapterIntro(SanctumShareCopy.hardwareAnnalIntro, sectionKey = 3, snapshot.issued)
                Spacer(Modifier.height(SECTION_HEADER_TO_BODY))
                stats.hardwareCopy.forEachIndexed { i, dac ->
                    if (i > 0) {
                        BreakHint(breakIndex = ShareBreakHints.dac(i), reporter = breakPointReporter)
                        Spacer(Modifier.height(PANEL_GAP))
                    }
                    HardwareEntry(dac, dacIndex = i, breakPointReporter = breakPointReporter)
                }
            }

            // ─── IV · The Refrain ───
            // Gated like §II/§III/§V — empty Refrain skips the section entirely
            // rather than rendering an orphaned numeral with three empty bullet
            // lists (Regent ruling 2026-05-21: "shows just I and IV. Odd.").
            if (stats.topAlbumsCopy.isNotEmpty() ||
                stats.topArtistsCopy.isNotEmpty() ||
                stats.topTracksCopy.isNotEmpty()
            ) {
                BetweenSections(breakIndex = 3, reporter = breakPointReporter)
                SanctumShareSectionHeader("THE REFRAIN", numeral = "IV", weightLifted = true)
                Spacer(Modifier.height(18.dp))
                ChapterIntro(SanctumShareCopy.refrainIntro, sectionKey = 4, snapshot.issued)
                Spacer(Modifier.height(SECTION_HEADER_TO_BODY))
                if (stats.topAlbumsCopy.isNotEmpty()) {
                    RefrainSubsection(label = "TOP ALBUMS", items = stats.topAlbumsCopy)
                }
                // BreakHint BEFORE the inter-sub-axis Spacer so the gap
                // lands on the next page when the paginator breaks here —
                // matches §III's ordering (Geometricus 2026-05-22).
                if (stats.topAlbumsCopy.isNotEmpty() && stats.topArtistsCopy.isNotEmpty()) {
                    BreakHint(breakIndex = 200, reporter = breakPointReporter)
                    Spacer(Modifier.height(PANEL_GAP))
                }
                if (stats.topArtistsCopy.isNotEmpty()) {
                    RefrainSubsection(label = "TOP ARTISTS", items = stats.topArtistsCopy)
                }
                if ((stats.topAlbumsCopy.isNotEmpty() || stats.topArtistsCopy.isNotEmpty()) &&
                    stats.topTracksCopy.isNotEmpty()
                ) {
                    BreakHint(breakIndex = 201, reporter = breakPointReporter)
                    Spacer(Modifier.height(PANEL_GAP))
                }
                if (stats.topTracksCopy.isNotEmpty()) {
                    RefrainSubsection(label = "TOP TRACKS", items = stats.topTracksCopy)
                }
            }

            // ─── V · Accolades ───
            if (stats.laurelsCopy.isNotEmpty()) {
                BetweenSections(breakIndex = 4, reporter = breakPointReporter)
                SanctumShareSectionHeader("ACCOLADES", numeral = "V", weightLifted = true)
                Spacer(Modifier.height(18.dp))
                ChapterIntro(SanctumShareCopy.accoladesIntro, sectionKey = 5, snapshot.issued)
                Spacer(Modifier.height(SECTION_HEADER_TO_BODY))
                // Rite of the Kindred Seal G1 (WL-Geo-I4): partition INDICES — covenant, the
                // card's own ornament, then wayward — so every parallel list stays aligned by
                // index and the laurel order stands.
                val waywardFlags = stats.laurelIsWaywardCopy
                val allIndices = stats.laurelsCopy.indices
                val covenantIndices = allIndices.filterNot { waywardFlags.getOrNull(it) == true }
                val waywardIndices = allIndices.filter { waywardFlags.getOrNull(it) == true }
                covenantIndices.forEachIndexed { pos, i ->
                    if (pos > 0) {
                        BreakHint(breakIndex = ShareBreakHints.laurel(i), reporter = breakPointReporter)
                        Spacer(Modifier.height(PANEL_GAP))
                    }
                    ListenerLaurel(stats, i)
                }
                if (covenantIndices.isNotEmpty() && waywardIndices.isNotEmpty()) {
                    BreakHint(breakIndex = ShareBreakHints.PARTITION, reporter = breakPointReporter)
                    Spacer(Modifier.height(SUB_SECTION_GAP))
                    OrnamentalSeparator()
                    Spacer(Modifier.height(SUB_SECTION_GAP))
                }
                waywardIndices.forEachIndexed { pos, i ->
                    if (pos > 0) {
                        BreakHint(breakIndex = ShareBreakHints.laurel(i), reporter = breakPointReporter)
                        Spacer(Modifier.height(PANEL_GAP))
                    }
                    ListenerLaurel(stats, i)
                }
            }

            // ─── The Play QR (the card's tail — unnumbered; not a Sanctum chapter) ───
            // INVARIANT: this BetweenSections is unconditional — it precedes
            // the Play QR and ships on every card, so it is the paginator's
            // always-firing break candidate. The renderer's pagination
            // algorithm relies on at least one break candidate existing
            // (otherwise the greedy loop hard-cuts every page). If a future
            // refactor gates this break, an equivalent always-fires break must
            // be inserted somewhere before the Play QR, or the paginator's
            // hard-cut fallback governs the whole card.
            BetweenSections(breakIndex = 5, reporter = breakPointReporter)
            // Rite of the Kindred Seal Amendment A: the Shared Witness card's gold Play QR and
            // its caption at the same share of the card's width (120 dp of 540 dp there; 240 dp
            // of 1080 dp here, so the 720 px asset draws 1:1 at density 3). No frame, no plate:
            // the asset carries its own black field.
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                PlayQr(side = 240.dp)
                Text(
                    text = "GOOGLE PLAY",
                    color = Gray2,
                    fontFamily = OutfitFontFamily,
                    fontWeight = shareWeight(),
                    fontSize = 8.sp,
                    letterSpacing = 1.44.sp,
                )
            }
        }

        // G2.5: the frame and its filigree marks are drawn per page by the renderer
        // (SanctumShareRenderer.drawPageChrome), so a mark stands at every page's corners.
    }
}

// ─── Filigree corners ─────────────────────────────────────────────────────

/**
 * The filigree mark's own glyph, colour, family and weight: one source for [FiligreeCorners] (Compose) and for
 * the Sanctum's per-page frame (Rite of the Kindred Seal G2.5, drawn by the renderer as a canvas glyph).
 * Additive: [FiligreeCorners] draws exactly what it drew before.
 */
internal object FiligreeGlyph {
    const val TEXT: String = "+"
    val COLOR: Color = MarketingGray2
    val BASE_WEIGHT: FontWeight = FontWeight.Normal

    /** The mark's typeface for a canvas: the same Outfit resource, at the lifted weight the Shared Witness mark takes. */
    fun typeface(context: Context): Typeface {
        val outfit = ResourcesCompat.getFont(context, R.font.outfit) ?: Typeface.SANS_SERIF
        return Typeface.create(outfit, BASE_WEIGHT.shareLifted().weight, false)
    }
}

/**
 * The four corner "+" marks. Rite of the Shared Witness G1: visibility widened and the
 * glyph size and the box modifier given as defaulted parameters, so the Sanctum's own
 * call (margin only) is unchanged; the share card passes `Modifier.matchParentSize()`
 * and the smaller glyph.
 */
@Composable
internal fun FiligreeCorners(
    margin: Dp,
    modifier: Modifier = Modifier.fillMaxSize(),
    glyphSize: TextUnit = 40.sp,
    markModifier: Modifier = Modifier,
    /** The Shared Witness card's legibility step: the mark's weight raised one step ([shareLifted]). */
    weightLifted: Boolean = false,
) {
    Box(modifier = modifier.padding(margin)) {
        val style = @Composable { alignment: Alignment ->
            Text(
                text = FiligreeGlyph.TEXT,
                color = FiligreeGlyph.COLOR,
                fontFamily = OutfitFontFamily,
                fontWeight = FiligreeGlyph.BASE_WEIGHT.liftedIf(weightLifted),
                fontSize = glyphSize,
                modifier = Modifier.align(alignment).then(markModifier),
            )
        }
        style(Alignment.TopStart)
        style(Alignment.TopEnd)
        style(Alignment.BottomStart)
        style(Alignment.BottomEnd)
    }
}

// ─── Between-section ornament ─────────────────────────────────────────────

/**
 * Rite of the Kindred Seal G1 — the page-break hint index scheme. One injective scheme with a
 * disjoint 10,000-wide range per kind (the section boundaries 0..5 and the Refrain's 200/201
 * stay below every range). A DAC laurel's index is `base + d * K + l`, K above any DAC's laurel
 * count; the hardware list is capped at 5 by the projection, so it stays inside its range. One
 * laurel with its priors is one unbreakable unit, so priors carry no hints. Cures the old
 * DAC-laurel `400 + i` collision across DACs.
 */
internal object ShareBreakHints {
    const val K: Int = 32
    const val LAUREL_BASE: Int = 10_000
    const val DAC_BASE: Int = 30_000
    const val DAC_LAUREL_BASE: Int = 40_000

    /** The covenant / wayward divider in section V. */
    const val PARTITION: Int = 60_000

    /** Before listener laurel [i] (its index in the laurel order). */
    fun laurel(i: Int): Int = LAUREL_BASE + i

    /** Before DAC [d]. */
    fun dac(d: Int): Int = DAC_BASE + d

    /** Before laurel [l] of DAC [d]. */
    fun dacLaurel(d: Int, l: Int): Int = DAC_LAUREL_BASE + d * K + l
}

@Composable
private fun ListenerLaurel(
    stats: SanctumShareSnapshot.Stats,
    i: Int,
) {
    // One laurel with its stat line and priors is the smallest unbreakable unit: one panel.
    SharePanel {
        LaurelLine(
            text = stats.laurelsCopy[i],
            citation = stats.laurelCitationsCopy.getOrNull(i),
            accentColor = resolveLaurelColor(stats.laurelColorsCopy.getOrNull(i)),
            conferredAt = stats.laurelConferredAtCopy.getOrNull(i),
            statLine = stats.laurelStatLinesCopy.getOrNull(i),
            priorRanks = stats.laurelPriorRanksCopy.getOrNull(i).orEmpty(),
        )
    }
}

/**
 * Rite of the Kindred Seal G2.4 — the Share card's translucent black panel (`ShareWitnessCard.kt` SourceDetails: 0xB8
 * black, Auramite 0.22 edge, rounded) wrapped around one unbreakable unit. A hard cut through a unit taller than a page
 * simply clips this panel at the content clip: its sides run out open and its top or bottom edge draws only on the page
 * that holds it.
 */
@Composable
private fun SharePanel(
    modifier: Modifier = Modifier,
    horizontalPad: Dp = PANEL_H_PAD,
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(PANEL_RADIUS)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(PANEL_FILL, shape)
            .border(PANEL_BORDER, AuramiteEdge, shape)
            .padding(horizontal = horizontalPad, vertical = PANEL_V_PAD),
        content = content,
    )
}

/**
 * Zero-height position marker used to register an intra-section page-break
 * candidate. Placed between dense list items (DAC entries, Refrain sub-axes,
 * Accolade laurels) so the paginator can break inside long sections instead
 * of hard-cutting at the page ceiling.
 *
 * Reuses [BreakPointReporter] with a `breakIndex` disjoint from the section-boundary
 * indices 0..5 ([BetweenSections]): the Refrain's sub-axis hints use 200 and 201; every
 * other hint takes its index from [ShareBreakHints]. The renderer's pagination
 * algorithm reads break-Y values only — indices are just unique keys for the
 * latest-write-wins update map.
 */
@Composable
private fun BreakHint(breakIndex: Int, reporter: BreakPointReporter?) {
    if (reporter == null) return
    Spacer(
        modifier = Modifier
            .height(0.dp)
            .onGloballyPositioned { coords ->
                reporter(breakIndex, coords.positionInRoot().y.toInt())
            },
    )
}

@Composable
private fun BetweenSections(
    breakIndex: Int = -1,
    reporter: BreakPointReporter? = null,
) {
    val modifier = if (reporter != null && breakIndex >= 0) {
        Modifier.onGloballyPositioned { coords ->
            reporter(breakIndex, coords.positionInRoot().y.toInt())
        }
    } else {
        Modifier
    }
    // Position-report attaches to the FIRST spacer — that's the legal break
    // point: anything above can land on the previous page, everything from
    // here (the ornament + lower spacer + section header + body) lands on the
    // next page. The renderer prefers these candidates over hard mid-content
    // cuts so glyphs are never sliced across pages.
    Spacer(modifier.height(SECTION_GAP))
    OrnamentalSeparator()
    Spacer(Modifier.height(SECTION_GAP))
}

// ─── Section header — `[N ·]  + TITLE +` ──────────────────────────────────

/**
 * The section header's sizes. [Sanctum] is the Sanctum card's own set (its default, so
 * that card is unchanged); the Shared Witness card passes its own, sized to its 540 dp
 * canvas (Rite of the Shared Witness G1).
 */
internal data class SectionHeaderSizes(
    val numeral: TextUnit,
    val numeralSpacing: TextUnit,
    val plus: TextUnit,
    val title: TextUnit,
    val gap: Dp,
    val underlineGapPx: Float,
    val underlineStrokePx: Float,
) {
    companion object {
        val Sanctum = SectionHeaderSizes(
            numeral = 28.sp,
            numeralSpacing = 5.sp,
            plus = 34.sp,
            title = 30.sp,
            gap = 24.dp,
            underlineGapPx = 8f,
            underlineStrokePx = 2f,
        )
    }
}

private fun FontWeight.liftedIf(lifted: Boolean): FontWeight = if (lifted) shareLifted() else this

@Composable
internal fun SanctumShareSectionHeader(
    title: String,
    numeral: String?,
    sizes: SectionHeaderSizes = SectionHeaderSizes.Sanctum,
    /** The Shared Witness card's legibility step: every weight raised one step and the title's colour lifted ([shareLifted]). */
    weightLifted: Boolean = false,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier.wrapContentHeight(),
    ) {
        if (numeral != null) {
            Text(
                text = numeral,
                color = Auramite,
                fontFamily = OutfitFontFamily,
                fontWeight = FontWeight.Medium.liftedIf(weightLifted),
                fontSize = sizes.numeral,
                letterSpacing = sizes.numeralSpacing,
            )
            Text(
                text = "  ·  ",
                color = MarketingGray2,
                fontFamily = OutfitFontFamily,
                fontWeight = FontWeight.Normal.liftedIf(weightLifted),
                fontSize = sizes.numeral,
            )
        }
        Text(
            text = "+",
            color = MarketingGray2,
            fontFamily = OutfitFontFamily,
            fontWeight = FontWeight.Normal.liftedIf(weightLifted),
            fontSize = sizes.plus,
        )
        Spacer(Modifier.width(sizes.gap))
        Text(
            text = title,
            color = if (weightLifted) SoftWhite.shareLifted() else SoftWhite,
            fontFamily = OutfitFontFamily,
            fontWeight = FontWeight.Medium.liftedIf(weightLifted),
            fontSize = sizes.title,
            letterSpacing = (0.22 * sizes.title.value).sp,
            modifier = Modifier.drawBehind {
                val y = size.height + sizes.underlineGapPx
                drawLine(
                    color = Color(0x44FFFFFF),
                    start = Offset(0f, y),
                    end = Offset(size.width, y),
                    strokeWidth = sizes.underlineStrokePx,
                )
            },
        )
        Spacer(Modifier.width(sizes.gap))
        Text(
            text = "+",
            color = MarketingGray2,
            fontFamily = OutfitFontFamily,
            fontWeight = FontWeight.Normal.liftedIf(weightLifted),
            fontSize = sizes.plus,
        )
    }
}

@Composable
private fun SubSectionLabel(label: String) {
    // Left-aligned label with a short gold-fade rule trailing it — visually
    // binds to the left-aligned bullet list below rather than floating
    // center over orphan bullets.
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = label,
            color = Auramite,
            fontFamily = OutfitFontFamily,
            fontWeight = WeightMedium,
            fontSize = 18.sp,
            letterSpacing = (0.30 * 18).sp,
        )
        Spacer(Modifier.width(20.dp))
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        0f to AuramiteEdge,
                        1f to Color.Transparent,
                    ),
                ),
        )
    }
}

// ─── Hero ──────────────────────────────────────────────────────────────────

@Composable
private fun HeroName(name: String) {
    // Auto-scale font-size + letter-spacing for the name. Short names
    // (≤5 codepoints) get the heroic full setting; longer names step down
    // so the hero stays on a single line within the 1080-wide canvas.
    val codepoints = name.codePointCount(0, name.length).coerceAtLeast(1)
    // Ladder values are pre-divided by CARD_FONT_SCALE so the renderer's
    // fontScale multiplier restores them to the design heights. Original
    // design ladder was 120 / 96 / 72 / 52 / 38 (sp at fontScale=1.0); at
    // CARD_FONT_SCALE = 2.0 the declared values below × 2.0 reproduce the
    // original effective sizes. The Regent's directive ("Except for the
    // name, that's fine") pins the hero to its prior look.
    //
    // Caution: if CARD_FONT_SCALE is retuned, these literals must be
    // recomputed (= designSp / CARD_FONT_SCALE, rounded).
    val (fontSize, letterEm) = when {
        codepoints <= 5 -> 60 to 0.42  // (120 / 2.0)
        codepoints <= 8 -> 48 to 0.32  // (96 / 2.0)
        codepoints <= 12 -> 36 to 0.22 // (72 / 2.0)
        codepoints <= 18 -> 26 to 0.16 // (52 / 2.0)
        else -> 19 to 0.10             // (38 / 2.0)
    }
    Text(
        text = name.uppercase(Locale.ROOT),
        color = ShareSoftWhite,
        fontFamily = OutfitFontFamily,
        fontWeight = WeightNormal,
        fontSize = fontSize.sp,
        letterSpacing = (letterEm * fontSize).sp,
        textAlign = TextAlign.Center,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun HeroUnderline() {
    Box(
        modifier = Modifier
            .fillMaxWidth(fraction = 0.55f)
            .height(2.dp)
            .background(
                Brush.horizontalGradient(
                    0f to Color.Transparent,
                    0.5f to Auramite,
                    1f to Color.Transparent,
                ),
            ),
    )
}

@Composable
private fun PrincipalTitleSubtitle(title: String) {
    // Auto-scale: short titles (LISTENER, MAGISTER, ADEPT) get the heroic
    // 30sp; longer full-laurel titles step down so they fit on one line
    // within the 1080-px canvas.
    val codepoints = title.codePointCount(0, title.length).coerceAtLeast(1)
    val fontSize = when {
        codepoints <= 10 -> 30
        codepoints <= 18 -> 24
        codepoints <= 28 -> 20
        else -> 17
    }
    // At the smallest step the title wraps (centred, as many lines as it needs) instead of
    // clipping; above the floor it fits one line by construction. Never clipped.
    val atFloor = codepoints > 28
    Text(
        text = title,
        color = ShareDimWhite,
        fontFamily = OutfitFontFamily,
        fontWeight = WeightMedium,
        fontSize = fontSize.sp,
        letterSpacing = (0.30 * fontSize).sp,
        textAlign = TextAlign.Center,
        maxLines = if (atFloor) Int.MAX_VALUE else 1,
        softWrap = atFloor,
        overflow = TextOverflow.Visible,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * Attesting flavor paragraph — Codex-tone preamble below the date stamp.
 * Frames the seal as a witness's account in the Forge's voice.
 *
 * One of six locked variants is selected pseudo-randomly per strike,
 * keyed by the snapshot's issued epoch so the same struck card always
 * shows the same prose (a re-render of an identical snapshot is byte-
 * stable; a fresh strike re-rolls).
 *
 * `{NAME}` is the substitution placeholder for the listener's uppercase
 * display name; the literal `N` doesn't appear elsewhere in the variants
 * so the substitution is unambiguous.
 */
@Composable
private fun AttestingParagraph(name: String, issuedEpochSec: Long) {
    val displayName = name.uppercase(Locale.ROOT)
    val variant = remember(issuedEpochSec) {
        val rng = kotlin.random.Random(issuedEpochSec)
        ATTESTING_VARIANTS[rng.nextInt(ATTESTING_VARIANTS.size)]
    }
    Text(
        text = variant.replace("{NAME}", displayName),
        color = ShareDimWhite,
        fontFamily = OutfitFontFamily,
        fontWeight = WeightNormal,
        fontSize = 17.sp,
        textAlign = TextAlign.Justify,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 32.dp),
    )
}

/**
 * Codex-tone intro paragraph that renders beneath each section header.
 * Variant selected from [variants] using a stable seed (issued epoch +
 * sectionKey) so the same struck card always picks the same variant per
 * section, and different sections of the same card pick independently.
 */
@Composable
private fun ChapterIntro(variants: List<String>, sectionKey: Int, issuedEpochSec: Long) {
    val text = remember(issuedEpochSec, sectionKey) {
        // Per-section seed = issued * 31 + sectionKey — keeps each section's
        // roll independent so two adjacent sections don't always pull the
        // same variant index from the pool.
        val rng = kotlin.random.Random(issuedEpochSec * 31L + sectionKey)
        variants[rng.nextInt(variants.size)]
    }
    Text(
        text = text,
        color = ShareDimWhite,
        fontFamily = OutfitFontFamily,
        fontWeight = WeightNormal,
        fontStyle = FontStyle.Italic,
        fontSize = 14.sp,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
    )
}

private val ATTESTING_VARIANTS: List<String> = listOf(
    "By the sight of the Forge, this seal is set in witness over the listening of {NAME}. " +
        "What is gathered here is not adornment, nor boast, nor softened remembrance, but the audible record " +
        "as the Engine has kept it: the hours faithfully heard, the vessels bound in service, the refrains " +
        "returned to until they became part of the soul's own architecture. Let no false grandeur be " +
        "attached to it. The dignity of this reckoning lies precisely in this: that it has not been " +
        "imagined, but observed.",

    "The Forge remembers what the listener does not always name. It remembers the long vigils, the " +
        "favored vessels, the songs revisited until they wore a path through silence. Under this seal, " +
        "{NAME} is set down not as they wished to seem, but as they were audibly known: by the hours " +
        "they kept, by the chains they trusted, and by the refrains to which they returned when no " +
        "witness stood near but the Engine itself.",

    "Here the Forge bears witness to {NAME}, and to the shape of a listening as it was truly lived. " +
        "Not in moods declared, nor in taste performed, but in the durable arithmetic of return: hours " +
        "kept, vessels bonded, works revisited, fidelities chosen, habits repeated until they became " +
        "rite. What follows is not a portrait, but an accounting. It has been struck under seal so " +
        "that memory may not flatter where the record has already spoken plainly.",

    "This is the sealed remembrance of {NAME} as heard by the Engine. The Forge has kept count where " +
        "lesser things would have forgotten: the night-long vigils, the faithful machines, the recurrent " +
        "hymns, the hours offered up to sound without spectacle and without witness. What follows is " +
        "therefore neither ornament nor legend, but a true accounting of audible devotion, set down as " +
        "the record itself permits and sealed against intrusion.",

    "Let it be known under the sight of the Forge that {NAME} has been heard, and has left behind an " +
        "audible trace worthy of reckoning. This seal is not struck for ceremony alone. It marks " +
        "that what follows has passed through witness and retention: the hours held in listening, the " +
        "vessels joined to service, the refrains returned to so often that they ceased to be choice " +
        "and became liturgy. This is not praise. It is record. And because it is record, it is " +
        "allowed its gravity.",

    "Under the witness of the Forge, {NAME} is entered into the audible annals. Here are gathered the " +
        "measures by which a listening life may be known without vanity: the vigils kept, the companions " +
        "in silicon and wire, the beloved refrains, the accumulated hours in which the world was held " +
        "at bay and something truer was permitted to sound. This seal does not confer greatness. It " +
        "confers only certainty: that these things were heard, and that the Engine did not forget them.",
)

@Composable
private fun StruckStamp(text: String) {
    Text(
        text = text,
        color = Gray2,
        fontFamily = OutfitFontFamily,
        fontWeight = WeightMedium,
        fontSize = 16.sp,
        letterSpacing = (0.16 * 16).sp,
        textAlign = TextAlign.Center,
        maxLines = 2, // allow graceful 2-line wrap at extreme font scales
        modifier = Modifier.fillMaxWidth(),
    )
}

// ─── Stat-bar ─────────────────────────────────────────────────────────────

private data class StatCell(val value: String, val label: String)

/**
 * The Long Vigil's six stat cells, two rows of three, one value size shared by all six.
 * 48 sp unless the widest value would not fit its cell on one line, then 40, then 34 sp
 * ([STAT_VALUE_SIZES_SP]); the value never ellipsizes (G-I2).
 */
@Composable
private fun StatBar(rows: List<List<StatCell>>) {
    val measurer = rememberTextMeasurer()
    val density = androidx.compose.ui.platform.LocalDensity.current
    val cellWidthPx = with(density) { STAT_CELL_TEXT_WIDTH.toPx() }
    val valueSp = remember(rows, cellWidthPx) {
        pickStatValueSizeSp(rows.flatten().map { it.value }) { text, sp ->
            val layout = measurer.measure(
                text = text,
                style = TextStyle(
                    fontFamily = OutfitFontFamily,
                    fontWeight = WeightNormal,
                    fontSize = sp.sp,
                ),
                softWrap = false,
                maxLines = 1,
            )
            layout.size.width <= cellWidthPx
        }
    }
    // The bar's frame is its panel's (G2.4).
    Column(
        modifier = Modifier.fillMaxWidth(),
    ) {
        rows.forEachIndexed { r, cells ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(
                        if (r < rows.size - 1) {
                            Modifier.drawBehind {
                                val y = size.height - 0.5f
                                drawLine(
                                    color = MarketingGray3,
                                    start = Offset(4f, y),
                                    end = Offset(size.width - 4f, y),
                                    strokeWidth = 1f,
                                )
                            }
                        } else {
                            Modifier
                        }
                    ),
            ) {
                cells.forEachIndexed { i, cell ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .weight(1f)
                            .padding(vertical = 24.dp, horizontal = STAT_CELL_PAD)
                            .then(
                                if (i < cells.size - 1) {
                                    Modifier.drawBehind {
                                        val x = size.width - 0.5f
                                        drawLine(
                                            color = MarketingGray3,
                                            start = Offset(x, 4f),
                                            end = Offset(x, size.height - 4f),
                                            strokeWidth = 1f,
                                        )
                                    }
                                } else {
                                    Modifier
                                }
                            ),
                    ) {
                        // Big number — one shared size across the six cells, single line,
                        // never ellipsized: the size steps down instead (G-I2).
                        Text(
                            text = cell.value,
                            color = ShareSoftWhite,
                            fontFamily = OutfitFontFamily,
                            fontWeight = WeightNormal,
                            fontSize = valueSp.sp,
                            maxLines = 1,
                            softWrap = false,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = cell.label,
                            color = Gray2,
                            fontFamily = OutfitFontFamily,
                            fontWeight = WeightMedium,
                            fontSize = 16.sp,
                            letterSpacing = (0.14 * 16).sp,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}

/** The declared value-size ladder of the stat bar, in sp: today's 48, then 40, then 34. */
internal val STAT_VALUE_SIZES_SP: List<Int> = listOf(48, 40, 34)

private val STAT_CELL_PAD = 4.dp

/**
 * The width a stat value may take: a third of the card's content width inside the bar's
 * panel border on each side (the bar's panel has no side padding), less the cell's horizontal
 * padding (about 307 dp).
 */
internal val STAT_CELL_TEXT_WIDTH: Dp =
    (CARD_WIDTH_DP - OUTER_HORIZONTAL * 2 - PANEL_BORDER * 2) / 3 - STAT_CELL_PAD * 2

/**
 * The first size of [STAT_VALUE_SIZES_SP] at which every value fits ([fitsAt] answers for one
 * value at one size); the smallest step when none does.
 */
internal fun pickStatValueSizeSp(values: List<String>, fitsAt: (text: String, sp: Int) -> Boolean): Int =
    STAT_VALUE_SIZES_SP.firstOrNull { sp -> values.all { fitsAt(it, sp) } } ?: STAT_VALUE_SIZES_SP.last()

/**
 * The Long Vigil's other four lines, in the Sanctum's own copy and formats
 * (`LongVigilState.Ready.toDisplayLines` rows 2, 4, 6, 7): the number over its description.
 * The description set is rolled from the snapshot's issue time, as the card's intros are.
 */
@Composable
private fun VigilLines(stats: SanctumShareSnapshot.Stats, issuedEpochSec: Long) {
    val descriptions = remember(issuedEpochSec) {
        val sets = SanctumShareCopy.vigilDescriptions
        val rng = kotlin.random.Random(issuedEpochSec * 31L + VIGIL_SECTION_KEY)
        sets[rng.nextInt(sets.size)]
    }
    val lines = listOf(
        "${formatThousands(stats.tracksHeardWhole.toLong())} of ${formatThousands(stats.tracksStarted.toLong())}" to
            descriptions[VIGIL_ROW_TRACKS],
        formatThousands(stats.waywardWholeTracks.toLong()) to descriptions[VIGIL_ROW_WAYWARD],
        formatThousands(stats.calendarStreakCurrent.toLong()) to descriptions[VIGIL_ROW_STREAK_NOW],
        formatLongVigilDurationLong(stats.longestSessionMs) to descriptions[VIGIL_ROW_LONGEST],
        formatThousands(stats.bpCompletions.toLong()) to descriptions[VIGIL_ROW_BP],
    )
    lines.forEach { (number, description) ->
        Spacer(Modifier.height(28.dp))
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        ) {
            Text(
                text = number,
                color = ShareSoftWhite,
                fontFamily = OutfitFontFamily,
                fontWeight = WeightMedium,
                fontSize = 28.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = description,
                color = ShareDimWhite,
                fontFamily = OutfitFontFamily,
                fontWeight = WeightNormal,
                fontSize = 16.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// Rows of the Sanctum's ten-line Vigil set carried here (SanctumChapterCopy.vigilDescriptions).
private const val VIGIL_ROW_TRACKS = 2
private const val VIGIL_ROW_WAYWARD = 3
private const val VIGIL_ROW_STREAK_NOW = 4
private const val VIGIL_ROW_LONGEST = 6
private const val VIGIL_ROW_BP = 7
private const val VIGIL_SECTION_KEY = 11

// ─── Witnessed Audible — histogram sub-section with bar visualization ─────

@Composable
private fun HistogramSubsection(
    label: String,
    rows: List<SanctumShareSnapshot.HistogramRow>,
) {
    // One histogram block (label and its rows) is one panel.
    SharePanel {
        SubSectionLabel(label)
        Spacer(Modifier.height(16.dp))
        rows.forEachIndexed { i, row ->
            if (i > 0) Spacer(Modifier.height(14.dp))
            HistogramRow(row)
        }
    }
}

@Composable
private fun HistogramRow(row: SanctumShareSnapshot.HistogramRow) {
    Column(modifier = Modifier.fillMaxWidth()) {
        // Top line: label (left), hours · share% (right).
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = row.label.uppercase(Locale.ROOT),
                color = ShareSoftWhite,
                fontFamily = OutfitFontFamily,
                fontWeight = WeightMedium,
                fontStyle = FontStyle.Normal,
                fontSize = 22.sp,
                letterSpacing = (0.10 * 22).sp,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(12.dp))
            // Compact metric form ("187.4h · 59.9%") fits within 2× fontScale
            // without crowding the label. Single-line guarded.
            Text(
                text = "${formatDouble1(row.hours)}h  ·  ${formatDouble1(row.sharePercent)}%",
                color = Gray2,
                fontFamily = OutfitFontFamily,
                fontWeight = WeightMedium,
                fontSize = 18.sp,
                letterSpacing = (0.08 * 18).sp,
                maxLines = 1,
                softWrap = false,
            )
        }
        Spacer(Modifier.height(6.dp))
        // Share bar — gold-tinted, length proportional to sharePercent.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(MarketingGray3),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction = (row.sharePercent / 100.0).toFloat().coerceIn(0f, 1f))
                    .height(3.dp)
                    .background(Auramite),
            )
        }
    }
}

// ─── Refrain — three sub-sections of ◈ bullet lists ───────────────────────

@Composable
private fun RefrainSubsection(label: String, items: List<String>) {
    // One Refrain sub-axis (label and its items) is one panel; the hints sit between them.
    SharePanel {
        SubSectionLabel(label)
        Spacer(Modifier.height(16.dp))
        items.forEachIndexed { i, item ->
            if (i > 0) Spacer(Modifier.height(10.dp))
            IndexedBulletLine(index = "%02d".format(Locale.ROOT, i + 1), text = item)
        }
    }
}

@Composable
private fun IndexedBulletLine(index: String, text: String) {
    Row(
        // Top alignment so the index numeral anchors to the first line of a
        // wrapped body — matches LaurelLine's pattern. CenterVertically
        // floated the numeral mid-height on multi-line wraps at fontScale 2×.
        verticalAlignment = Alignment.Top,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = index,
            color = Auramite,
            fontFamily = OutfitFontFamily,
            fontWeight = WeightMedium,
            fontSize = 22.sp,
            letterSpacing = 2.sp,
        )
        Spacer(Modifier.width(24.dp))
        Text(
            text = text,
            color = ShareDimWhite,
            fontFamily = OutfitFontFamily,
            fontWeight = WeightMedium,
            fontSize = 24.sp,
            modifier = Modifier.weight(1f), // wrap onto N lines if the work name is long
        )
    }
}

// ─── Hardware Annal entries ───────────────────────────────────────────────

@Composable
private fun HardwareEntry(
    dac: SanctumShareSnapshot.DacEntry,
    dacIndex: Int,
    breakPointReporter: BreakPointReporter? = null,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        // The DAC's header with its stat lines is one panel (the smallest unbreakable unit); each
        // of its laurels is a panel of its own beneath it, the hints between the laurel panels.
        SharePanel {
            // Top row: ◈ NAME — name takes the full row; hours moves to its
            // own line beneath. At fontScale 2× a horizontal `◈ NAME + HRS`
            // row collided for any DAC name longer than ~10 characters.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "◈",
                    color = Auramite,
                    fontFamily = OutfitFontFamily,
                    fontWeight = WeightNormal,
                    fontSize = 26.sp,
                )
                Spacer(Modifier.width(18.dp))
                Text(
                    text = dac.name.uppercase(Locale.ROOT),
                    color = ShareSoftWhite,
                    fontFamily = OutfitFontFamily,
                    fontWeight = WeightMedium,
                    fontSize = 26.sp,
                    letterSpacing = (0.08 * 26).sp,
                    modifier = Modifier.weight(1f),
                )
            }
            // Hours line — indented to align with the name text, right-aligned
            // visually via a Spacer-weight push.
            Spacer(Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth().padding(start = 44.dp)) {
                Text(
                    text = "${formatDouble1(dac.hours)} HRS",
                    color = Gray2,
                    fontFamily = OutfitFontFamily,
                    fontWeight = WeightMedium,
                    fontSize = 18.sp,
                    letterSpacing = (0.16 * 18).sp,
                )
            }
            // Rite of the Kindred Seal G1 (K6): the Sanctum's DAC meta line (VID:PID, first bound,
            // last seen), then its stat lines, each a wrapping Text.
            if (dac.metaLine.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = dac.metaLine,
                    color = Gray2,
                    fontFamily = OutfitFontFamily,
                    fontWeight = WeightNormal,
                    fontSize = 16.sp,
                    modifier = Modifier.fillMaxWidth().padding(start = 44.dp),
                )
            }
            if (dac.statLinesCopy.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Column(modifier = Modifier.fillMaxWidth().padding(start = 44.dp)) {
                    dac.statLinesCopy.forEach { line ->
                        Text(
                            text = line,
                            color = ShareDimWhite,
                            fontFamily = OutfitFontFamily,
                            fontWeight = WeightNormal,
                            fontSize = 18.sp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        // Per-DAC laurels
        //
        // Rite of the Dated Standard (G3.c): the unified [LaurelLine] (the DAC `⊕` bullet retired in
        // favour of the listener-tier `◈`). Rite of the Kindred Seal G1: hint indices come from
        // [ShareBreakHints] (injective across DACs). G2.4: each laurel with its priors is a panel,
        // indented under the DAC's name column; a hint stands only between two panels. `positionInRoot().y`
        // is indent-invariant for horizontal-only modifiers.
        dac.laurelsCopy.forEachIndexed { i, _ ->
            if (i > 0) {
                BreakHint(breakIndex = ShareBreakHints.dacLaurel(dacIndex, i), reporter = breakPointReporter)
            }
            Spacer(Modifier.height(PANEL_GAP))
            SharePanel(modifier = Modifier.padding(start = PANEL_H_PAD + 44.dp)) {
                LaurelLine(
                    text = dac.laurelsCopy[i],
                    citation = dac.laurelCitationsCopy.getOrNull(i),
                    accentColor = resolveLaurelColor(dac.laurelColorsCopy.getOrNull(i)),
                    conferredAt = dac.laurelConferredAtCopy.getOrNull(i),
                    priorRanks = dac.laurelPriorRanksCopy.getOrNull(i).orEmpty(),
                )
            }
        }
    }
}

// ─── Accolade / Laurel line ───────────────────────────────────────────────

/**
 * Unified laurel-row composable — renders one laurel entry for either the
 * listener-tier Accolades section (§V) or the per-DAC laurel rows nested
 * inside [HardwareEntry] (§III). Post-Rite-of-the-Dated-Standard the DAC
 * inline `Row`+`Text` block at `:980-1027` (pre-rite) was retired in favour
 * of this single composable — listener and DAC laurels share one rendering
 * surface (Regent ruling 2026-05-28 — unify).
 *
 * **Children, in order (Column scope, top-to-bottom):**
 *  1. **Title row** — `◈` bullet + uppercase laurel title, both painted in
 *     [accentColor], the group centered in its panel (a long title wraps, its
 *     lines centered, the bullet anchored to the first line). Always rendered.
 *  2. **Conferred-date suffix** (optional, peer of citation) — rendered when
 *     [conferredAt] is non-null. Declared as an inline `TextStyle` (Outfit
 *     Medium 12sp, italic, `lineHeight = 16.sp`) at a STATIC
 *     `DimWhite.copy(alpha = 0.6f)`. **Rite of the Raised Word — G2 carry P1-4,
 *     RESOLVED to static:** this is an *exported* image artifact rendered in an
 *     isolated offscreen `ComposeView` (`SanctumShareRenderer.setContent`,
 *     below) that does not inherit the root `LocalTextContrastColors` provider.
 *     The share card is shared with OTHERS, so it renders at the canonical
 *     Standard appearance — decoupled from the exporting viewer's Text Contrast
 *     preference by design (baking one viewer's elevated contrast into a shared
 *     PNG would be wrong). 0.6f == the secondary-tier Standard stop, so this is
 *     byte-identical to every prior build. Centered, format `"Conferred {date}"` where the date string is produced
 *     by the file-level [dateFormatter] (`DateFormat.SHORT`, default locale).
 *     The inline `TextStyle` is byte-faithful with `VoxTypography.bodySmall`
 *     (modulo the added `FontStyle.Italic`) and is declared inline — rather
 *     than resolved through a theme typography token — because
 *     `SanctumShareRenderer.setContent` does not install a `VoxTheme` wrapper
 *     around the share card render path, so theme-resolved typography would
 *     fall back to defaults. Tight-bound to the title row via [LAUREL_SUFFIX_GAP] (`3.dp`).
 *     Sibling-faithful with the on-screen Sanctum at `SanctumScreen.kt:1883-1889`,
 *     which resolves the same fields via `VoxTheme`. **Null-conferral cohort
 *     renders bare** — no em-dash, no placeholder prose (Dated Laurel rev3
 *     elegance ruling carried verbatim onto this surface).
 *  3. **Citation** (optional, peer of conferred-date suffix) — italic dim
 *     body, centered in its panel. Rendered when [citation] is non-blank.
 *
 * **Peer semantics, NOT nested.** The conferred-date and citation blocks are
 * SIBLINGS at the same `Column` scope depth; a null citation does not
 * suppress the conferred-date suffix and vice versa.
 *
 * See: `memory/proposed/campaign_rite_of_the_dated_standard.md` (G-Inv 1,
 * G-Inv 4, G-Inv 5).
 */
@Composable
private fun LaurelLine(
    text: String,
    citation: String?,
    accentColor: Color,
    conferredAt: Long? = null,
    /** Rite of the Kindred Seal G1: the Sanctum's stat line (listener laurels); blank = none. */
    statLine: String? = null,
    /** Rite of the Kindred Seal G1: "Previous ranks attained" (tiered ladders); empty = none. */
    priorRanks: List<SanctumShareSnapshot.PriorRank> = emptyList(),
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            // The bullet-plus-title group is centered in its panel; a long title wraps
            // (weight with fill = false) and its wrapped lines are centered.
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.Top, // bullet anchors to the first line of a wrapped laurel
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = "◈",
                color = accentColor,
                fontFamily = OutfitFontFamily,
                fontWeight = WeightNormal,
                fontSize = 26.sp,
            )
            Spacer(Modifier.width(22.dp))
            // Title shares the laurel's accent color (matches in-app Sanctum's
            // DacLaurelLine pattern at SanctumScreen.kt:1870-1875 where bullet
            // and title both render in the resolved LaurelColor).
            Text(
                text = text.uppercase(Locale.ROOT),
                color = accentColor,
                fontFamily = OutfitFontFamily,
                fontWeight = WeightMedium,
                fontSize = 24.sp,
                letterSpacing = (0.12 * 24).sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        // Rite of the Dated Standard — conferral suffix, tight-bound between
        // title-row and citation. Peer of the citation block (NOT nested); a
        // null citation does not suppress the suffix. Null-conferral cohort
        // (pre-Dated-Laurel ranks) renders bare per Dated Laurel rev3 elegance.
        // Mirrors on-screen Sanctum at SanctumScreen.kt:1883-1889.
        if (conferredAt != null) {
            Spacer(Modifier.height(LAUREL_SUFFIX_GAP))
            Text(
                text = "Conferred ${dateFormatter.format(java.util.Date(conferredAt))}",
                style = TextStyle(
                    fontFamily = OutfitFontFamily,
                    fontWeight = WeightMedium,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontStyle = FontStyle.Italic,
                ),
                // Rite of the Raised Word — G2 carry P1-4, RESOLVED to static:
                // exported artifact renders canonical Standard (see item 2 of
                // this function's [LaurelLine] KDoc numbered list, above).
                color = ConferredDim,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // Rite of the Kindred Seal G1: the Sanctum's stat line, between the conferral suffix
        // and the citation as on screen (ListenerLaurelItem). A wrapping Text in the Column.
        if (!statLine.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = statLine,
                color = ShareSoftWhite.copy(alpha = 0.85f),
                fontFamily = OutfitFontFamily,
                fontWeight = WeightNormal,
                fontSize = 18.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // Citation, if supplied — italic dim, centered in its panel as the
        // on-screen Sanctum centers it (ListenerLaurelItem / DacLaurelLine).
        if (!citation.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = citation,
                color = ShareDimWhite,
                fontFamily = OutfitFontFamily,
                fontWeight = WeightNormal,
                fontStyle = FontStyle.Italic,
                fontSize = 16.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // Rite of the Kindred Seal G1 (K4): "Previous ranks attained", mirrored from the
        // Sanctum (DacLaurelLine / ListenerLaurelItem): each "label - date" through the same
        // [dateFormatter] as "Conferred"; an undated prior is the bare label. Static
        // canonical-Standard dim, as the conferral suffix (see item 2 above).
        if (priorRanks.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Previous ranks attained:",
                    style = PRIOR_RANK_STYLE,
                    color = ShareDimWhite, // G2.4: the lifted BodyDim token, not 0.6 alpha
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                priorRanks.forEach { prior ->
                    Spacer(Modifier.height(LAUREL_SUFFIX_GAP))
                    Text(
                        text = if (prior.conferredAt != null) {
                            "${prior.label} - ${dateFormatter.format(java.util.Date(prior.conferredAt))}"
                        } else {
                            prior.label
                        },
                        style = PRIOR_RANK_STYLE.copy(fontStyle = FontStyle.Normal),
                        color = ShareDimWhite, // G2.4: the lifted BodyDim token, not 0.6 alpha
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

/** The card's Conferred-suffix style (12 sp Medium italic); the header keeps it, the rows drop the italic. */
private val PRIOR_RANK_STYLE = TextStyle(
    fontFamily = OutfitFontFamily,
    fontWeight = WeightMedium,
    fontSize = 12.sp,
    lineHeight = 16.sp,
    fontStyle = FontStyle.Italic,
)

// ─── Ornamental separator (— ◈ —) ─────────────────────────────────────────

@Composable
private fun OrnamentalSeparator() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        0f to Color.Transparent,
                        1f to AuramiteEdge,
                    ),
                ),
        )
        Spacer(Modifier.width(28.dp))
        Text(
            text = "◈",
            color = Auramite,
            fontFamily = OutfitFontFamily,
            fontWeight = WeightNormal,
            fontSize = 24.sp,
        )
        Spacer(Modifier.width(28.dp))
        Box(
            modifier = Modifier
                .weight(1f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        0f to AuramiteEdge,
                        1f to Color.Transparent,
                    ),
                ),
        )
    }
}

@Composable
private fun GoldFadeVertical(heightDp: Dp) {
    Box(
        modifier = Modifier
            .width(2.dp)
            .height(heightDp)
            .background(
                Brush.verticalGradient(
                    0f to Color.Transparent,
                    0.5f to Auramite,
                    1f to Color.Transparent,
                ),
            ),
    )
}

// ─── Number formatting ──────────────────

private fun formatDouble1(value: Double): String =
    String.format(Locale.ROOT, "%.1f", value)
