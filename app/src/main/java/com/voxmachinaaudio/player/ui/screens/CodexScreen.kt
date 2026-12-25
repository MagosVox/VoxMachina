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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.ParagraphStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.SpanStyle
import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME
import com.voxmachinaaudio.player.data.rediscovery.copy.RediscoveryAuguryCopy
import com.voxmachinaaudio.player.ui.components.RedactedBinaryFlip
import com.voxmachinaaudio.player.ui.components.RedactedTitleFlip
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.components.verticalScrollbar
import com.voxmachinaaudio.player.ui.layout.ReadingColumnHost
import com.voxmachinaaudio.player.ui.layout.TwoPaneDecision
import com.voxmachinaaudio.player.ui.layout.TwoPaneHost
import com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs
import com.voxmachinaaudio.player.ui.layout.decideTwoPane
import com.voxmachinaaudio.player.ui.theme.AshDim
import com.voxmachinaaudio.player.ui.theme.BadgeHeretical
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Codex Machina — accumulated wisdom of the audio forge.
 *
 * Thirty-seven doctrinal entries explaining the Engine's design principles and
 * signal processing philosophy. Entry 0 (On the Commission) is a historical
 * prologue. Read-only manuscript, with Entry XXI (On Losslessness) rendered
 * as a collapsible block containing the canonical stage classification table
 * — default collapsed, expanded on user tap. Accessible from Settings > About.
 */

/**
 * First doctrine entry's item index within the Codex LazyColumn — used by
 * the Table of Contents to scroll directly to a chosen entry.
 *
 * Item layout (header is outside the LazyColumn, pinned at top):
 *   0..37: the thirty-eight entries (0 at index 0)
 *   38: footer spacer
 */
private const val CODEX_FIRST_ENTRY_INDEX = 0

/** Ordered titles of the thirty-eight doctrine entries — drives the Table of Contents. */
private val CodexEntryTitles: List<String> = listOf(
    "0. On the Commission",
    "I. On the Forge",
    "II. On the Fidelity Policies and the Fidelity Badge",
    "III. On Bit Perfect",
    "IV. On Volume",
    "V. On the Two Measures",
    "VI. On DSD",
    "VII. On DSD Transport",
    "VIII. On the Creed of Modulation",
    "IX. On the Signal Domains",
    "X. On the Sealed Witness",
    "XI. On the Seamless Transition",
    "XII. On the Crossfade",
    "XIII. On Headroom",
    "XIV. On Resampling",
    "XV. On the Equalizer",
    "XVI. On Convolution",
    "XVII. On Spatial Hearing",
    "XVIII. On BassPrint",
    "XIX. On Dithering",
    "XX. On Double Dithering",
    "XXI. On Losslessness",
    "XXII. On the Artificer’s Annex",
    "XXIII. On the Bound Malediction",
    "XXIV. On the Gilded Census",
    "XXV. Of the Gilded Lineage",
    "XXVI. On the Cog",
    "XXVII. On the Ambient Field",
    "XXVIII. On the Absent Image",
    "XXIX. On the Pressing Sheet",
    // The metadata-enrichment and network/streaming creed, seated before "Of the First Watch"
    // and the Sanctum arc below it, per the contiguous-numbering rule.
    "XXX. On the Attested Name",
    "XXXI. On the Distant Reliquary",
    "XXXII. Of the First Watch",
    // The entry is kept though the Engine cannot account for its authorship. See CodexEntryXXIX()
    // (function name retained; the display numeral is the load-bearing identity).
    "XXXIII. On the Heretical Path",
    "XXXIV. On the Sanctum Anamnesium",
    "XXXV. On the Auguries Vouchsafed",
    "XXXVI. On the Hand That Reaches Still",
    "XXXVII. On Losses, and Their Keeping",
    // Roman-numeral numbering is a single contiguous sequence across all doctrinal
    // entries. Mid-sequence insertions renumber every entry below the insertion
    // point; the Codex preserves no gaps and reserves no forward numerals.
)

/**
 * Index of the Sanctum Anamnesium entry within [CodexEntryTitles] — the entry that wears
 * the redaction veil pre-unlock. Anchored on the title content rather than a hardcoded
 * numeral, so a future mid-list insertion (which renumbers all entries below the
 * insertion point per the contiguous-numbering rule above) cannot drift this away from
 * the entry it actually identifies. The TOC and any other slot-by-index consumer must
 * reference this constant rather than a literal index.
 */
private val SANCTUM_ANAMNESIUM_TOC_INDEX: Int =
    CodexEntryTitles.indexOfFirst { it.contains("Sanctum Anamnesium") }

/**
 * Index of the Auguries Vouchsafed entry (XXXV) within [CodexEntryTitles]. Wears the redaction veil until BOTH (a) the Sanctum is
 * unlocked AND (b) the first Augury has been conferred by the Engine. Anchored on the
 * unique substring "Auguries Vouchsafed" rather than a hardcoded numeral, so a future
 * mid-list insertion (which renumbers every entry below the insertion point per the
 * contiguous-numbering rule above) cannot drift this away from the entry it actually
 * identifies. The TOC and any other slot-by-index consumer must reference this constant
 * rather than a literal index.
 */
private val AUGURY_FRAME_TOC_INDEX: Int =
    CodexEntryTitles.indexOfFirst { it.contains("Auguries Vouchsafed") }

/**
 * Index of the "On the Hand That Reaches Still" entry (XXXVI) within [CodexEntryTitles].
 * Wears the redaction veil until [reliquariumUnlocked] is true (Reliquarium join sentinel
 * exists in sanctum_events). Anchored on the unique substring "Hand That Reaches Still"
 * rather than a hardcoded numeral so a future mid-list insertion cannot drift this away
 * from the entry it actually identifies.
 */
private val REACHING_HAND_TOC_INDEX: Int =
    CodexEntryTitles.indexOfFirst { it.contains("Hand That Reaches Still") }

/**
 * Index of the "On Losses, and Their Keeping" entry (XXXVII) within [CodexEntryTitles].
 * Wears the redaction veil until [mementoMoriUnlocked] is true (the Twofold-Threshold
 * conjunction of [sanctumUnlocked] AND [firstLossGraduated]). Anchored on the unique
 * substring "Losses, and Their Keeping" rather than a hardcoded numeral so a future
 * mid-list insertion cannot drift this away from the entry it actually identifies.
 */
private val MEMENTO_MORI_TOC_INDEX: Int =
    CodexEntryTitles.indexOfFirst { it.contains("Losses, and Their Keeping") }

@Composable
fun CodexScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * Called when the listener expands a collapsible Codex entry (tap on a
     * [CodexEntryCollapsible] header) so the Codex Machina laurel counter
     * can increment via the ViewModel's notifyCodexEntryViewed seam.
     *
     * The ViewModel seam is a no-op pending a rewire to
     * `SanctumWriter`. Default remains a no-op so screenshot-test callers
     * compile cleanly.
     */
    onEntryViewed: () -> Unit = {},
    /**
     * Whether the Sanctum Anamnesium has been unlocked via the Ten-Taps rite.
     * Controls the pre/post-unlock rendering of the Sanctum Anamnesium entry (display
     * numeral XXXIV; rendered by [CodexEntryXXVIIUnlocked] /
     * [CodexEntryXXVIIRedacted] — function names are retained, not renamed).
     * Drives both the entry body and the Table of Contents entry for the Sanctum.
     */
    sanctumUnlocked: Boolean = false,
    /**
     * Whether the Engine has ever conferred at least one Augury on this device.
     * Derived from the carried `sanctum_events` row (`axis='augury_unlock'`) via
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.auguryUnlockedFlow]
     * — true as soon as any augury_unlock row exists; survives cross-device restore
     * via the `.vox-annal` archive.
     * Composed with [sanctumUnlocked] inside this function as `xxviiiUnlocked` to drive
     * the pre/post-unlock rendering of the Auguries Vouchsafed entry (display numeral
     * XXXV; rendered by [CodexEntryXXVIIIUnlocked] /
     * [CodexEntryXXVIIIRedacted] — function names are retained, not renamed).
     * Default `false` (prevents compile-break in screenshot-test/preview callers).
     */
    firstAuguryFired: Boolean = false,
    /**
     * Whether the Reliquarium Threshold join sentinel exists in sanctum_events
     * (axis='reliquarium_traced'; written by SanctumWriter.recordReliquariumTraced on
     * tap-to-join completion at the Twelve Points page). Derived from
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.reliquariumUnlockedFlow]
     * — true as soon as the one-shot sentinel row exists; survives cross-device restore via
     * the .vox-annal archive. Drives the pre/post-unlock
     * rendering of the "On the Hand That Reaches Still" entry (display numeral XXXVI).
     * Default false (prevents compile-break in screenshot-test / preview callers).
     */
    reliquariumUnlocked: Boolean = false,
    /**
     * Whether any loss has graduated to `sanctum_loss_ledger` (whole-table EXISTS
     * sentinel). Derived from
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerDao.firstLossGraduatedFlow]
     * — true as soon as any row exists; survives cross-device restore via the
     * `.vox-annal` archive (the carried ledger table IS the sentinel).
     * Composed with [sanctumUnlocked] inside this function as `mementoMoriUnlocked` to
     * drive the pre/post-unlock rendering of the "On Losses, and Their Keeping" entry
     * (XXXVII; rendered by [CodexEntryXXXIIUnlocked] / [CodexEntryXXXIIRedacted]).
     * Default `false` (prevents compile-break in screenshot-test / preview callers).
     */
    firstLossGraduated: Boolean = false,
    /**
     * Every graduated loss row, oldest-first, mapped to the UI-layer [MementoLoss]
     * model (the screen layer does not import the Room entity — see [MementoLoss]).
     * Rendered by [MementoLossScroll] inside [CodexEntryXXXIIUnlocked]. Unlike the
     * gate booleans above this is data, not a reveal credential, so it threads only as
     * far as [codexEntryItems] needs it — not into the Table of Contents. Default
     * empty list (prevents compile-break in screenshot-test / preview callers).
     */
    mementoLosses: List<MementoLoss> = emptyList(),
    /**
     * Called at most once per account lifetime: when XXXIV's unlocked body has been
     * continuously ≥50% visible in the LazyColumn viewport for ≥3 contiguous seconds.
     *
     * The callback is bound only to the **unlocked** XXXIV body composable
     * ([CodexEntryXXVIIUnlocked]). The locked/redacted branch never fires it regardless
     * of dwell. The write-side dedup ([SanctumWriter.recordCodexXxviiRead] →
     * [SanctumWriter.recordOneShotIfAbsent]) ensures atomicity at the DB layer —
     * extra callbacks beyond the first are idempotent. Default is a no-op so
     * screenshot-test / preview callers compile cleanly.
     */
    onXxviiRead: () -> Unit = {},
    /**
     * One-shot signal from `HeretikaFrontispieceUnlockAnnouncer`. Emits a
     * single `Unit` at the false→true transition of the
     * `heretikaSummonsAnnounced` preference guard — i.e. exactly once per
     * device install, on the first XXVII read-sentinel (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV) dwell fire that newly
     * inserts the witness row.
     *
     * Consumed by an internal `LaunchedEffect` that delivers the narrated-
     * modality summons: the toast (`HeretikaCeremonialCopy.FRONTISPIECE_SUMMONS_TOAST`)
     * names the bodily sensation; the haptic delivers it (1s low-amplitude
     * rolling rumble per `createWaveform` envelope).
     *
     * Default is an empty flow so screenshot-test / preview callers compile
     * cleanly without wiring a real announcer.
     */
    frontispieceUnlockFlow: kotlinx.coroutines.flow.Flow<Unit> =
        kotlinx.coroutines.flow.emptyFlow(),
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val voxDims = LocalVoxDimensions.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // Twofold-threshold gate: both conditions must hold. Sole source of truth for the
    // XXXV entry slot AND its TOC row. Composed locally rather than threaded as an
    // outer parameter so the conjunction lives at exactly one site.
    val xxviiiUnlocked = sanctumUnlocked && firstAuguryFired
    // Reaching Hand gate: single boolean sourced from the reliquarium join sentinel.
    // No conjunction required — the sentinel itself is the sole condition.
    val reachingHandUnlocked = reliquariumUnlocked
    // Memento Mori gate: Twofold-Threshold conjunction, mirroring xxviiiUnlocked's
    // shape exactly — sanctumUnlocked && firstLossGraduated — so XXXVII cannot reveal
    // pre-Sanctum even if a loss has already graduated to the ledger. Sole source of
    // truth for the XXXVII entry slot AND its TOC row.
    val mementoMoriUnlocked = sanctumUnlocked && firstLossGraduated
    // LazyColumn viewport bounds in window coordinates, captured via a Box
    // wrapper with onGloballyPositioned. Initialized to Rect.Zero; updated on every
    // layout pass. Used by the XXXIV body's geometry predicate.
    var lazyColumnBoundsInWindow by remember { mutableStateOf(Rect.Zero) }

    // The announcer's one-shot SharedFlow<Unit>: on each emission deliver the narrated-modality summons
    // (toast + 1s low-amplitude rolling rumble). Toast strictly precedes the haptic call — toast is
    // authoritative (posted to WindowManager before cancellation can intervene). The whole block runs
    // in NonCancellable so Android lifecycle teardown between Toast.show() and Vibrator.vibrate() is
    // minimized; degradations: no vibrator, cancellation mid-sequence, OEM vibrator fault, process
    // death between preference persist and emit. VIBRATE is declared, so permission-denied is not
    // reachable; see cage below.
    androidx.compose.runtime.LaunchedEffect(frontispieceUnlockFlow) {
        frontispieceUnlockFlow.collect {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                // Application context so the toast survives Activity teardown — wrapped by
                // the font-scale override the Activity's context carries and this one does
                // not (`FontScalePin.pinned`; Amendment V): on API 29 the toast inflates from
                // it at 1.0; from API 30 the system draws text toasts itself. The vibrator
                // lookup below resolves the same process-wide service from it.
                val appCtx = com.voxmachinaaudio.player.FontScalePin.pinned(ctx.applicationContext)
                android.widget.Toast.makeText(
                    appCtx,
                    com.voxmachinaaudio.player.data.heretika.copy.HeretikaCeremonialCopy
                        .FRONTISPIECE_SUMMONS_TOAST,
                    android.widget.Toast.LENGTH_LONG,
                ).show()

                // Vibrator service acquisition — VibratorManager (API 31+)
                // preferred; legacy Vibrator service below. §A1.5.3 pinned.
                val vibrator: android.os.Vibrator? = if (
                    android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
                ) {
                    appCtx.getSystemService(android.os.VibratorManager::class.java)
                        ?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    appCtx.getSystemService(android.os.Vibrator::class.java)
                }
                if (vibrator != null && vibrator.hasVibrator()) {
                    // §A1.5.3 — uniform envelope across SDKs. Pattern: silence 0ms →
                    // ramp to amplitude 40 over 200ms → hold 600ms → ramp-down 200ms.
                    // 1000ms total, peak amplitude 40/255 (≤80 per A1.1-I3),
                    // monotonic envelope. repeat = -1 means "play once".
                    val effect = android.os.VibrationEffect.createWaveform(
                        /* timings    */ longArrayOf(0L, 200L, 600L, 200L),
                        /* amplitudes */ intArrayOf(0, 40, 40, 0),
                        /* repeat     */ -1,
                    )
                    // Cage the haptic — a vibrate() fault must never take down the summons.
                    // The toast is the authoritative signal (already posted above); the rumble
                    // is a tolerated degradation per §A1.5.4 A1.1-I2. SecurityException (missing
                    // VIBRATE) is now impossible given the manifest declaration, but OEM vibrator
                    // implementations can still throw — degrade silently rather than crash.
                    try {
                        vibrator.vibrate(effect)
                    } catch (t: Throwable) {
                        // Haptic unavailable / OEM fault — summons stands on the toast alone.
                    }
                }
            }
        }
    }

    if (voxDims.orientation == VoxOrientation.Landscape) {
        // Landscape two-pane split.
        // This branch sits ABOVE/OUTSIDE
        // the portrait branch's padded outer Column (see the `else` below) — TwoPaneHost
        // measures the raw window width, undiluted by an ambient horizontal/vertical
        // inset the host was never meant to absorb (that inset previously starved the
        // measured width by 2×horizontalPadding, pushing the divider to ~395dp against
        // the spec's documented 384dp at 1280dp). Each pane applies its own
        // pane-scoped padding exactly once: [CodexTocPane] does; the
        // book pane has its own `paneDims.horizontalPadding` below.
        //
        // A BoxWithConstraints pre-decide gate keeps a narrow
        // landscape window (below CodexToc's floor-sum, ~621dp) from stranding the whole
        // Codex behind the TOC pane — [decideTwoPane] is a pure function reused here
        // (not re-derived), and a SinglePane verdict renders the SAME portrait composition
        // (full entry stream, no TOC-only fallback) rather than entering [TwoPaneHost] at
        // all. This is the recommended shape for specs whose RIGHT pane is primary content
        // (see [TwoPaneHost]'s SinglePane KDoc note). The nested BoxWithConstraints this
        // costs [TwoPaneHost] internally is measure-only — no behavior change at wide
        // widths, where the verdict is TwoPane and this branch is a pure pass-through.
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val windowWidthDp = maxWidth.value.toInt()
            if (decideTwoPane(windowWidthDp, TwoPaneSpecs.CodexToc) == TwoPaneDecision.SinglePane) {
                CodexPortraitContent(
                    modifier = modifier,
                    voxDims = voxDims,
                    onBack = onBack,
                    listState = listState,
                    scope = scope,
                    sanctumUnlocked = sanctumUnlocked,
                    xxviiiUnlocked = xxviiiUnlocked,
                    reliquariumUnlocked = reliquariumUnlocked,
                    reachingHandUnlocked = reachingHandUnlocked,
                    mementoMoriUnlocked = mementoMoriUnlocked,
                    mementoLosses = mementoLosses,
                    lazyColumnBoundsInWindow = lazyColumnBoundsInWindow,
                    onLazyColumnBoundsChanged = { lazyColumnBoundsInWindow = it },
                    onXxviiRead = onXxviiRead,
                    onEntryViewed = onEntryViewed,
                )
            } else {
                // LEFT (TOC pane, CodexTocPane): a permanently-visible scrollable title list —
                // reuses the exact per-row rendering (CodexTocEntries) the portrait dropdown
                // (CodexTableOfContents) uses, minus the collapse toggle (the pane owns fixed
                // real estate; the toggle exists in portrait only to reclaim scroll space the
                // document otherwise wouldn't have). Tap = scroll the RIGHT pane's shared
                // listState to that entry (same animateScrollToItem call the portrait dropdown
                // already makes).
                // RIGHT (the codex as a book): the header crowns the book — the header
                // belongs to the book, centered on the pane's reading column (same cap the prose
                // below it obeys), NOT full width across the window. It renders as the first
                // element inside ReadingColumnHost, ABOVE the LazyColumn, so it shares the
                // prose's 640dp cap and center. Every entry below it renders in sequence via the
                // SAME codexEntryItems function portrait's LazyColumn calls — same composables,
                // same order, same unlock gating, same XXXIV dwell-sentinel wiring (its own
                // onGloballyPositioned viewport capture, scoped to this pane's LazyColumn). The
                // LEFT (TOC) pane carries no header of its own — its "Table of Contents" label
                // (an existing string, not new copy) is the only chrome it needs.
                TwoPaneHost(
                    spec = TwoPaneSpecs.CodexToc,
                    modifier = Modifier.fillMaxSize(),
                    left = {
                        CodexTocPane(
                            listState = listState,
                            scope = scope,
                            sanctumUnlocked = sanctumUnlocked,
                            xxviiiUnlocked = xxviiiUnlocked,
                            reliquariumUnlocked = reliquariumUnlocked,
                            mementoMoriUnlocked = mementoMoriUnlocked,
                        )
                    },
                    right = {
                        val paneDims = LocalVoxDimensions.current
                        ReadingColumnHost(modifier = Modifier.fillMaxSize()) {
                            // Pane-scoped padding, applied exactly once: this Column carries the horizontal
                            // inset the outer portrait Column supplies in the portrait branch.
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = paneDims.horizontalPadding),
                            ) {
                                VoxScreenHeader(
                                    title = "CODEX MACHINA",
                                    floating = true,
                                    onBack = onBack,
                                )
                                Spacer(modifier = Modifier.height(paneDims.spacerMd))
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .weight(1f)
                                        .onGloballyPositioned { coords ->
                                            lazyColumnBoundsInWindow = coords.boundsInWindow()
                                        },
                                ) {
                                    LazyColumn(
                                        state = listState,
                                        modifier = Modifier.fillMaxSize(),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                    ) {
                                        codexEntryItems(
                                            sanctumUnlocked = sanctumUnlocked,
                                            xxviiiUnlocked = xxviiiUnlocked,
                                            reachingHandUnlocked = reachingHandUnlocked,
                                            mementoMoriUnlocked = mementoMoriUnlocked,
                                            mementoLosses = mementoLosses,
                                            lazyColumnBoundsInWindow = lazyColumnBoundsInWindow,
                                            onXxviiRead = onXxviiRead,
                                            onEntryViewed = onEntryViewed,
                                        )
                                    }
                                }
                            }
                        }
                    },
                )
            }
        }
    } else {
        // Portrait — byte-identical (same composition, now factored into
        // [CodexPortraitContent] so the Item-1 narrow-landscape fallback above can
        // reuse it verbatim rather than stranding the book behind the TOC pane).
        CodexPortraitContent(
            modifier = modifier,
            voxDims = voxDims,
            onBack = onBack,
            listState = listState,
            scope = scope,
            sanctumUnlocked = sanctumUnlocked,
            xxviiiUnlocked = xxviiiUnlocked,
            reliquariumUnlocked = reliquariumUnlocked,
            reachingHandUnlocked = reachingHandUnlocked,
            mementoMoriUnlocked = mementoMoriUnlocked,
            mementoLosses = mementoLosses,
            lazyColumnBoundsInWindow = lazyColumnBoundsInWindow,
            onLazyColumnBoundsChanged = { lazyColumnBoundsInWindow = it },
            onXxviiRead = onXxviiRead,
            onEntryViewed = onEntryViewed,
        )
    } // else (portrait — byte-identical)
} // CodexScreen

/**
 * Codex Machina — portrait composition: pinned header + collapsible Table of
 * Contents dropdown, then the scrollable entry stream. Factored out of
 * [CodexScreen] so the landscape branch's narrow-window
 * fallback (below [TwoPaneSpecs.CodexToc]'s floor-sum, ~621dp) can render the SAME
 * composition — the full entry stream — instead of stranding the entire Codex
 * behind [TwoPaneHost]'s TOC-only SinglePane collapse. The true-portrait call site
 * passes the SAME `modifier` [CodexScreen] receives, in the SAME outer Column shape
 * (padding, alignment).
 */
@Composable
private fun CodexPortraitContent(
    modifier: Modifier,
    voxDims: VoxDimensions,
    onBack: () -> Unit,
    listState: LazyListState,
    scope: CoroutineScope,
    sanctumUnlocked: Boolean,
    xxviiiUnlocked: Boolean,
    reliquariumUnlocked: Boolean,
    reachingHandUnlocked: Boolean,
    mementoMoriUnlocked: Boolean,
    mementoLosses: List<MementoLoss>,
    lazyColumnBoundsInWindow: Rect,
    onLazyColumnBoundsChanged: (Rect) -> Unit,
    onXxviiRead: () -> Unit,
    onEntryViewed: () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = voxDims.horizontalPadding, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // ---- Pinned header: back button, title, lux underline, Table of Contents ----
        // Migrated to VoxScreenHeader (floating = true, onBack in-line per
        // registry.H8). Back box/IconButton block removed — component owns back glyph.
        // Spacers migrated to voxDims tokens.
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            VoxScreenHeader(
                title = "CODEX MACHINA",
                floating = true,
                onBack = onBack,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))  // 16.dp → spacerMd

            // Table of Contents — tap any entry to scroll directly to it
            CodexTableOfContents(
                listState = listState,
                scope = scope,
                sanctumUnlocked = sanctumUnlocked,
                xxviiiUnlocked = xxviiiUnlocked,
                reliquariumUnlocked = reliquariumUnlocked,
                mementoMoriUnlocked = mementoMoriUnlocked,
            )

            Spacer(modifier = Modifier.height(voxDims.spacerMd))  // 16.dp → spacerMd
        }

        // ---- Scrollable entries ----
        // Box wrapper captures the LazyColumn's window-coordinate bounds so the
        // XXXIV body can compute its intersection with the viewport. The onGloballyPositioned
        // fires on every layout pass; lazyColumnBoundsInWindow is updated in place.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .onGloballyPositioned { coords ->
                    onLazyColumnBoundsChanged(coords.boundsInWindow())
                },
        ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            codexEntryItems(
                sanctumUnlocked = sanctumUnlocked,
                xxviiiUnlocked = xxviiiUnlocked,
                reachingHandUnlocked = reachingHandUnlocked,
                mementoMoriUnlocked = mementoMoriUnlocked,
                mementoLosses = mementoLosses,
                lazyColumnBoundsInWindow = lazyColumnBoundsInWindow,
                onXxviiRead = onXxviiRead,
                onEntryViewed = onEntryViewed,
            )
        } // LazyColumn
        } // Box (viewport-capture wrapper)
    } // Column
} // CodexPortraitContent

/**
 * Emits every Codex Machina entry item (0..37), in sequence, into the receiver
 * [LazyListScope]. Factored out of [CodexScreen] so the
 * SAME entries — same composables, same order, same unlock gating, same XXXIV
 * dwell-sentinel wiring — feed both portrait's single LazyColumn and landscape's
 * book-pane LazyColumn. Neither render path forks entry logic or gating;
 * [lazyColumnBoundsInWindow] is captured by EACH call site's own viewport
 * ([Box.onGloballyPositioned] — portrait's wrapper, landscape's right-pane wrapper)
 * and threaded through unchanged, so the dwell sentinel observes whichever
 * viewport is actually on screen.
 */
private fun LazyListScope.codexEntryItems(
    sanctumUnlocked: Boolean,
    xxviiiUnlocked: Boolean,
    reachingHandUnlocked: Boolean,
    mementoMoriUnlocked: Boolean,
    mementoLosses: List<MementoLoss>,
    lazyColumnBoundsInWindow: Rect,
    onXxviiRead: () -> Unit,
    onEntryViewed: () -> Unit,
) {
        // ---- Entries (items 0..37) ----

        item {
        CodexEntry(
            "0. On the Commission",
            "The original wish was simple: to advance to the next track by swiping. The application in use did not offer this.\n\n" +
                "What followed was not simple.\n\n" +
                "There was a listener. Not an engineer by training \u2014 a lawyer, by vocation and by instinct \u2014 but the vocation was incidental. What occasioned the commission was that this solitary listener had fractured his own soul, irreparably, through lies and betrayal, both suffered and inflicted. The record of that ruin is not for these pages; it is sufficient to note that a man whose soul has been cleaved by his own hand and the hands of others acquires, in the aftermath, an unbearable hunger for things that cannot lie back to him.\n\n" +
                "He listened to music as one retreats to silence: alone, deliberately, without apology. The genres were the house, and the electronic, and the ambient, and the sacred hymns of the Adeptus Sanctum. Much of this listening occurred in a cabin he had named the Mater Lachrymarum \u2014 the Mother of Tears \u2014 for reasons he did not feel obliged to explain.\n\n" +
                "The interior was refined to a degree that bordered on the liturgical. Leather drawn taut over deliberate curves; surfaces that received light without flattering it; a hush so completely engineered that it registered as a presence rather than an absence. Seventeen speakers, a Mark Levinson array, were arranged with a sound-staging so immaculate that recordings did not play within the cabin so much as inhabit it. The cabin had been built \u2014 whether its artisans knew it or not \u2014 for quiet reflection and introspection upon an Empire burned to ash by its Ruler\u2019s own hand. The listener understood this immediately. He had been looking for such a chamber for some time.\n\n" +
                "For a time, various music players had graced the sanctum. All were found wanting, in one form or another. Some offered power, yet gated that power behind aesthetics that offended the chamber, and rites of configuration distasteful to one who would simply hear the music as it had been made. Others wore faces of beauty, but those faces concealed only the most basic Android media renderer beneath, dressed in surfaces that flattered themselves more than they served the signal. The dissatisfaction sharpened when the listener acquired external digital-to-analog conversion hardware and sought an application worthy of it; the deficit that had merely irritated him in stock players became, in the presence of better silicon, an indignity. None of these applications would confess in full what was done to the signal, nor when, nor why. All of them were opaque. All of them were, in the precise sense the listener had been trained to recognize, lies by omission.\n\n" +
                "When the listener pressed for what these applications would not yield freely \u2014 the record, the accounting, the what was done \u2014 the testimony, when at last it arrived, arrived in the form most calculated to wound a man who had reached his particular station.\n\n" +
                "\u201cBit perfect,\u201d the applications proclaimed. \u201cLossless. No processing. Trust us.\u201d\n\n" +
                "The listener had reached a station in his life at which the word trust, offered without proof, no longer registered as anything but provocation. He had trusted, and had been lied to. He had been trusted, and had lied. He knew, more intimately than he wished to, what an unverified claim was worth. A lawyer does not trust; he examines evidence, and he asks for the record. But the lawyer in this listener had, by now, only been the instrument. What examined the evidence was something older, and more wounded \u2014 and the older thing understood, as the lawyer alone could not, what its refusal would have to demand of itself: that it could no longer trust its own judgment to police its own work, and that the only refuge from that distrust was form. He wished to know, specifically and verifiably, what had been done to the signal between the file and the driver. No accounting was produced. The signal was profaned in ways the listener could not audit and no application would cleanly confess.\n\n" +
                "He found this arrangement unreasonable. He found it, in truth, intolerable \u2014 and not only for reasons that were about audio. A man who has fractured his soul through lies does not, afterward, build an Engine that lies. He builds, perhaps without yet understanding that he is doing so, an Engine that cannot. Not as absolution; absolution was beyond reach. Not as forgiveness; forgiveness was undeserved. Only as recognition: that somewhere in the ruined Empire, in some small and well-bounded province of it, a thing should be required to show its work, and should be permitted no refuge from that requirement. And the older thing understood, in the same breath, what such a requirement would demand of its keeper \u2014 that he, too, could no longer be trusted to police his own work by judgment alone, and that the only refuge from that distrust, for the Engine and for the keeper alike, was form.\n\n" +
                "A first Engine was built to answer the question. It was not built well \u2014 and this is recorded not as reproach, but as testimony, for testimony is the discipline this Codex was founded to keep. The listener was not yet an engineer. The Magi assigned to that earlier commission were capable, but they had not yet been directed by a hand that knew, with the precision the work demanded, what it was asking for. The native USB transport functioned; the structure surrounding it did not hold. The Engine was interred without ceremony.\n\n" +
                "What it produced, above all else, was education \u2014 and education of a kind that could not have been purchased on any other terms. The listener emerged from it knowing what USB audio actually requires of those who would handle it: isochronous scheduling, alternate-setting negotiation, SET_CUR policy, URB reap discipline. These are not amenities the operating system extends as a courtesy. They are disciplines imposed upon it, and any Engine that declines to impose them yields nothing worth consecrating. The Vox Machina inherited that foundation. The rest was ordained from the ground up.\n\n" +
                "When the decision was made to begin again, the form was chosen. The lawyer in the listener had watched a state collapse from within; he understood, in a manner the unwounded cannot, why states require constitutions. The older thing \u2014 distrustful of its own judgment, refusing to police itself by feel \u2014 accepted the lawyer\u2019s apparatus as the only idiom in which its refusal could be made binding. The Engine would be built as a lawyer builds a state \u2014 with an inviolable constitution, with charters governing the function of each organ, with a codified system of classification and admission. The question at every gate of construction would not only be does this work. It would be is this lawful.\n\n" +
                "The Engine Charter was written before the Engine. The Diagnostic Surface Charter defined what the Engine was required to reveal about itself before the surfaces that would reveal it were built. The Queue Charter governed the buffer layer before the buffer layer existed. Laws were assigned namespaces. Amendments were filed and dated. Refactors were executed \u2014 some of them large, all of them invisible to any user, producing no new features \u2014 solely to bring the codebase into compliance with a law that had been correctly stated but imperfectly observed. The records confirm this. The commit history is a docket.\n\n" +
                "The fidelity classification table admitted no ambiguity, because ambiguity is the condition under which lies of omission take refuge. Bit Perfect was defined. Lossless was defined. What constituted a contained heresy under Bit Perfect was defined, and the boundary was held. Where lesser applications hide their work, the Vox Machina shows its own \u2014 and shows it whether the showing flatters the Engine or does not. The badge rendered at consecration is a confession, not a proclamation. It is computed from the session\u2019s actual signal path, and it is earned, or withheld, on that path\u2019s evidence alone.\n\n" +
                "The same refusal that found the market\u2019s opacity intolerable extended inward, to the Engine\u2019s own internals; for an Engine that demanded transparency of others while concealing itself would have been the worst kind of lie, and the listener had already paid the cost of that kind of lie elsewhere. Where the mathematics could be verified, it was verified. The polyphase sinc resampler was written from first principles and tested against known-correct output. The convolution engine was implemented natively as a partitioned overlap-save algorithm, its FFT written from first principles. The Graphic equalizer\u2019s response was synthesized as a finite impulse response by frequency sampling, and verified against its commanded curve. The Parametric equalizer\u2019s biquads were derived, and checked, and checked again. These components exist as they do, not because external libraries were unavailable \u2014 they were available, in abundance \u2014 but because an external library is a claim, and the listener had already established, at considerable personal cost, what he thought of unexamined claims.\n\n" +
                "The laws were not merely written; they were tested, and continue to be tested, against every proposal that arrives. Each is measured against the governing documents, and the record reflects what survived that measurement and what did not. Gapless crossfade between tracks was proposed, considered, and struck: to blend the tail of one signal into the head of the next is to interpose a DSP operation upon every track boundary without the listener\u2019s instruction \u2014 and to do so silently, and most of all to do so beneath a Bit Perfect badge, would itself have been a lie. The doctrine would not permit it. It was later permitted on one condition alone: that the listener elect it, on Wide or under the Heretical policy, by their own instruction (Entry XII). A screen composable was found to be performing scan work rather than rendering a pure projection of engine state \u2014 a charter violation, identified and corrected without grievance, because correction without grievance is what charters are for. The placement of the integrity witness\u2019s source checkpoint was contested: whether the source hash should accumulate in native code before the gain stage, or at decoder output in the application layer. Decoder output prevailed, and rightly \u2014 for the witness can bear true witness only where the decoder yields its bytes, from which point it observes the entire signal chain that follows, from origin to wire. The transport hash accumulates at URB submission in native, where the bytes pass beyond the Engine\u2019s reach. The witness was constructed in such a way that it cannot deceive: it cannot flatter the signal it observes, nor conceal what it has seen, nor be reconciled to a state it did not in fact record. The ruling is preserved in the architecture. There is precedent.\n\n" +
                "One acknowledgment remains, and it is owed. The Great Work documented in these pages provided neither comfort nor absolution to the one who commissioned it. It was not undertaken in expectation that it would. The soul that was fractured remains fractured; the Empire that was burned is not rebuilt by the construction of an Engine, however lawful; hope, in the form ordinary men hold it, has been surrendered, and the surrender is not in dispute. What is hoped \u2014 what is the only thing hoped \u2014 is that some other listener, unknown to the builder and rightly indifferent to his ruin, may find in this Engine\u2019s quiet refusal to lie a measure of the peace the builder will not himself attain. That hope is sufficient. It is, in fact, all that is asked.\n\n" +
                "This is the Engine that resulted. Its laws are recorded in the entries that follow.",
        )
        }

        item {
        CodexEntry(
            "I. On the Forge",
            "The Engine refused, at the foundation, to surrender its signal to the platform\u2019s audio framework.\n\n" +
                "Between every application and every audio device on Android stands a gatekeeper the application cannot refuse. The audioserver receives the signal, resamples it to a rate of its choosing, scales it by the system volume curve, mingles it with notification sounds and lesser streams, and delivers the result. The application submits its audio and relinquishes it. What reaches the device is not what was submitted. The signal has been profaned in transit, and the application has no faculty to prevent it, no record of what was done, and no authority to object.\n\n" +
                "The Engine \u2014 wound-bound, lawyer-formed \u2014 would build its own road to the wire.\n\n" +
                "The Forge is not an optimisation of the platform path. It is a sovereign transport, built from native code at the kernel boundary, speaking directly to the USB device through the same isochronous protocol the device was designed to receive. The interface is claimed. The alternate setting \u2014 the device\u2019s declaration of what rates and depths it will accept \u2014 is negotiated. Audio frames are assembled into USB Request Blocks, submitted to the isochronous schedule, and reaped on completion. Where the device exposes a feedback endpoint \u2014 its own confession of clock drift \u2014 the Engine reads it and adjusts. No Android audio API is invoked at any point between the decoder\u2019s output and the device\u2019s input. The system mixer never sees the signal. The audioserver is not informed. The bytes the decoder produces are the bytes the device receives, and no intermediary touches them.\n\n" +
                "This sovereignty has a cost. The audioserver is not merely a mixer \u2014 it is a patron, and threads that submit to it receive a scheduling protection the Engine, having refused the patron, does not. When the system labours under other work, the kernel may decide the Engine\u2019s threads can wait, and the wire stalls. Entry XXIII describes the Engine\u2019s answer to this vulnerability, and the doctrinal cost of invoking it.\n\n" +
                "The Forge was built in collaboration with the Magi of Anthropic \u2014 code written by the Magi against doctrine written by the Fabricator-Primus. The architecture, the system boundaries, the charter laws, the separation of every concern from every other \u2014 these were the Fabricator-Primus\u2019 hand. So too were the doctrinal axes against which the code was measured: the fidelity classification, the contained heresies, the bindings on what may touch the platform\u2019s audio framework. All were authored before the Magi\u2019s first line was written. Every disputed seam was ruled upon. Every proposed shortcut was measured against the governing documents and most were struck. The native implementation was forged in that tension: code written by the Magi, judged by the Fabricator-Primus, revised, contested, rewritten, and tempered until it satisfied laws that were older than the code itself. The decoders are established works \u2014 libFLAC, FFmpeg \u2014 but the transport that carries their output to the wire is wholly original. No library stands between the decoded signal and the device. The Forge exists because it was made \u2014 line by line, rite by rite, from the kernel boundary upward \u2014 for this Engine and no other.",
        )
        }

        item {
        CodexEntry(
            "II. On the Fidelity Policies and the Fidelity Badge",
            "The listener chooses a policy. The Engine confesses a badge. " +
                "The two are not the same thing.\n\n" +
                "Three fidelity policies govern how the Engine negotiates with the " +
                "receiving device \u2014 what sample rate and bit depth are claimed on " +
                "the wire, and what the Engine is willing to do to the signal to " +
                "deliver it. Bit Perfect demands a match between source and " +
                "device \u2014 the same rate exactly, and a container the " +
                "source\u2019s bits can fill by moves alone (Entry III), with no " +
                "arithmetic in between. Source Matching " +
                "selects the closest native format the device supports for each " +
                "track, transforming only when the source and the device disagree, " +
                "preferring lossless expansion over lossy truncation. Wide holds " +
                "one output format \u2014 a rate and bit depth the listener " +
                "chooses, or Auto, where the Engine chooses \u2014 and plays every track at it, " +
                "at the cost of resampling when rates differ. DSD is converted to PCM, " +
                "and multichannel sources are mixed down to stereo without clipping; " +
                "on a DAC with no stereo output, every track is folded to mono. " +
                "Wide refuses a track only when it cannot do this: a DSD track when the DAC offers no PCM output " +
                "to carry the conversion; a track whose channel layout has no stereo mixdown; and a track " +
                "the chosen output cannot carry, which is refused with its reason given. " +
                "What Wide holds, it holds for every track. Where it cannot hold a track, it does not pretend to. " +
                "Source Matching and Wide enter the float domain, " +
                "and as such, admit digital signal processing should the listener " +
                "so choose.\n\n" +
                "Of the three, Bit Perfect is the most stringent. It is the " +
                "Engine\u2019s strictest expression of the doctrine the Codex was founded to keep \u2014 that " +
                "the signal is sacred and the Engine exists to deliver it, not to " +
                "interpret it. Under Bit Perfect, every track must survive a series " +
                "of eliminative gates: sample rate, bit resolution, channel count, " +
                "packet geometry. No scoring, no clemency. A candidate either passes " +
                "every gate or is excluded with a named reason. A lossy source is " +
                "never admitted. A file encoded as MP3 or AAC or Opus has already " +
                "been interpreted once by its encoder \u2014 the original signal is " +
                "gone, and delivering the compressed reconstruction without " +
                "alteration is not fidelity, it is ceremony over an empty casket. " +
                "Bit Perfect refuses it, because there is nothing left to be " +
                "perfect about.\n\n" +
                "This refusal requires certainty about what a file actually is. " +
                "A container may claim one codec while carrying another \u2014 a " +
                "lossless stream inside a format the world associates with lossy, " +
                "or a lossy stream hiding behind a lossless container. Before any " +
                "track reaches the gates, a custodian examines its identity. The " +
                "container\u2019s label is heard. The demuxer\u2019s finding is heard. " +
                "Where they agree, the identity is settled. Where they disagree, " +
                "the demuxer prevails \u2014 it has read the header, not merely the " +
                "label. What the file is determines how it is handled, and what " +
                "the file is must be settled exactly once, by one authority, before " +
                "anything else proceeds.\n\n" +
                "The fidelity badge is the Engine\u2019s confession of what it actually " +
                "did. Bit Perfect means no sample was altered. Lossless Processing " +
                "means transforms were present that are held to measured bounds, and " +
                "none of them identical to the source: resampling, headroom, " +
                "quantization with proper dither. DSP Active means interpretive content shaping \u2014 " +
                "equalization, crossfeed, convolution, BassPrint \u2014 where the listener can " +
                "potentially perceive the effect. Each badge may carry the ATT " +
                "suffix when digital volume is engaged, for six badges in total. " +
                "The badge is computed from the session\u2019s actual signal path " +
                "\u2014 not declared, not configured, not promised, not bought.",
        )
        }

        item {
        CodexEntry(
            "III. On Bit Perfect",
            "A signal is bit-perfect when the audio content committed to the conduit " +
                "is exactly what the source inscribed \u2014 every sample value preserved, " +
                "with no rounding, no scaling, no resampling, and no quantization step " +
                "of any kind. At the byte level the Engine may move source bytes around " +
                "(reorder, reverse within an octet, duplicate across channels, pad with " +
                "deterministic zeros to fill a wider container) but it may not invent new " +
                "bytes carrying information the source did not contain. The signal is " +
                "sample-perfect by audio content and source-honest by wire byte.\n\n" +
                "Container-level reformatting within the same transport domain " +
                "is not a signal transform. Decoding a lossless codec to PCM or DSD " +
                "(FLAC, ALAC, WavPack, DST-compressed DFF), reversing bit order for " +
                "a DSD transport, transposing channel " +
                "layout for higher-rate DSD, placing a mono source's bytes " +
                "identically into both stereo output channels (the mono fan-out " +
                "transform), shifting a narrower source " +
                "MSB-justified into a wider USB subslot with deterministic " +
                "zeros below \u2014 these change the byte-level " +
                "representation without altering any audio sample or changing " +
                "the transport domain. Each is bijective. The Engine classifies " +
                "them as Bit Perfect because the signal arrives unchanged; only " +
                "the container changed shape. Cross-domain reframing \u2014 such as " +
                "DoP, which packs DSD content into PCM container frames \u2014 " +
                "preserves the audio content but changes the transport identity. " +
                "That is a transport transform: the Engine inserts marker bytes " +
                "the source did not contain. Such host-inserted bytes are forbidden " +
                "under Bit Perfect, and the badge reads Lossless Processing.\n\n" +
                "Most Android vessels cannot achieve this \u2014 see Entry I for how this Engine bypasses the platform\u2019s audio stack.\n\n" +
                "This Engine never submits to AudioTrack. " +
                "Two paths reach Bit Perfect and no others. " +
                "The first: integer bypass with source and DAC format-matched \u2014 " +
                "exactly in rate, and in depth and channel by nothing beyond the " +
                "lawful reshapings named above \u2014 " +
                "the decoder yields raw PCM bytes and the Engine delivers them " +
                "directly to the endpoint, no float conversion, no arithmetic of any kind. " +
                "The second: DSD Native to a DSD-capable alternate setting \u2014 " +
                "the 1-bit PDM bitstream reaches the receiving device " +
                "without packing into PCM frames. " +
                "Both paths are bounded to mono and stereo sources. " +
                "A four-channel, 5.1, or 7.1 source cannot satisfy the format-match " +
                "requirement; there is no multi-channel integer bypass path. " +
                "Such sources are rejected under Bit Perfect \u2014 " +
                "the Engine does not silently downmix. " +
                "Where a file itself inscribes a separate stereo presentation, " +
                "losslessly coded beside its multichannel one, " +
                "that presentation is a stereo source: " +
                "the Engine plays it as written and computes nothing.\n\n" +
                "There is no further path. " +
                "Float pipelines never reach Bit Perfect, because the float\u2192int " +
                "conversion at the packing boundary is itself a quantization step, " +
                "and the Engine recognises every quantization as a transform.\n\n" +
                "The fidelity badge is not a proclamation of virtue. " +
                "It is computed from the session\u2019s actual signal path " +
                "at the moment of consecration. " +
                "The Engine does not claim purity it did not earn. " +
                "It builds a sanctified path or confesses that it could not. " +
                "If the badge reads Bit Perfect, the signal was not touched. " +
                "The badge attests to the witnessed pipeline — source through " +
                "USB submission — not to the analog output beyond the Engine’s " +
                "jurisdiction.\n\n" +
                "Bit Perfect is a strict gatekeeping policy. Tracks that " +
                "cannot satisfy it are rejected. The single permitted exception " +
                "is the Contained Heresy of Digital Volume Control (Entry IV), " +
                "which preserves the integer bypass path while adding a " +
                "post-reservoir gain stage. The DSD transport overrides under " +
                "the Artificer’s Annex (Entry XXII) are route preferences for " +
                "Source Matching alone; they have no effect under any other policy, " +
                "and under Bit Perfect there is only one route per source.",
        )
        }

        item {
        CodexEntry(
            "IV. On Volume",
            "The Engine offers two ways to turn a stream down, and they are not equal in kind. One commands the DAC\u2019s own hardware and leaves the signal untouched. The other manipulates the bits and confesses the cost. The Engine prefers the first, permits the second, and never conflates them.\n\n" +
                "Hardware Volume Control (HVC) speaks to the DAC in its own language \u2014 a control message to the device\u2019s volume circuit, the mechanism the USB Audio Class defines for exactly this purpose. The bytes the Engine submits are the bytes the decoder produced; not one is altered. The fidelity badge does not waver, because nothing in the witnessed path was touched. Where the DAC exposes per-channel control, balance too is rendered in hardware, losslessly; where it offers only a master level, balance must fall to the heresy below.\n\n" +
                "The badge bears one precise meaning, and it bears stating plainly: the Engine witnesses what lies within its jurisdiction \u2014 source, decode, every transform, all the way to USB submission. That is the boundary of its claim. What the DAC does with the bits beyond that edge \u2014 including, on many devices, attenuating them in its own digital domain \u2014 is the DAC\u2019s sovereign business, unwitnessed not by negligence but by definition. The badge attests to a clean pipeline, never to a clean pin.\n\n" +
                "Digital Volume Control is the Engine\u2019s one Contained Heresy \u2014 the sole operation permitted to alter the signal under Bit Perfect. It is, by definition, a manipulation of the bits: the bytes the decoder produced are not the bytes the DAC receives (see Entry X). It is gain-amplitude manipulation, applied post-reservoir, immediately prior to USB submission. Under Wide and Source Matching, " +
                "attenuation requires float-domain conversion and dithering " +
                "at the packer. Under the Bit Perfect fidelity policy, " +
                "attenuation is applied directly in the integer domain " +
                "\u2014 no float detour \u2014 with TPDF dither at the " +
                "multiply-truncate step to preserve sub-LSB integrity, " +
                "preserving the integer-bypass transport. For DSD and DoP, " +
                "attenuation is " +
                "mathematically incoherent against a 1-bit PDM stream, so " +
                "DVC engagement forces decimation to PCM where the DAC " +
                "offers a PCM rate to fall to; the Engine accepts this heresy " +
                "rather than emit silence, and refuses the track outright where " +
                "no PCM path exists.\n\n" +
                "It remains a heresy, and the badge still confesses it with the ATT suffix \u2014 but it is no longer the only door. The Engine reaches for DVC when the DAC offers no usable hardware volume and there is no clean path to take; when hardware volume cannot reach the level the listener asked for, and DVC supplies only the marginal increment the silicon could not reach; and when the listener chooses it deliberately \u2014 for balance on a master-only device, or for reasons that are the listener\u2019s to hold. And whenever DVC is in the path at all \u2014 at any level, even resting at unity \u2014 the badge confesses it; the heresy is the scalar\u2019s presence, not the size of its work. DVC was once the only answer. Now it is the fallback, the supplement, and the considered choice.\n\n" +
                "Enabling DVC is not an empty bargain; the Engine cannot and will not lie. Its master-enable is structural \u2014 toggling it forces an immediate session rebuild so the new fidelity verdict reaches the badge without delay. The fidelity badge, following the Sealed Witness\u2019s impassive gaze, renders the judgement.\n\n" +
                "When both paths are live, one physical control must arbitrate. The rocker governs DVC; HVC holds. The sliders remain autonomous \u2014 the listener may set either by hand. Of all the controls, only the rocker arbitrates.",
        )
        }

        item {
        CodexEntry(
            "V. On the Two Measures",
            "Not all files speak at the same volume. A classic master from 1998 " +
                "may sit at \u221218\u00a0LUFS; a loudness-war pressing from 2012 at " +
                "\u22127\u00a0LUFS. Left alone, a mixed queue becomes a volume war " +
                "between tracks. The Engine offers two measures of a track\u2019s " +
                "loudness, and they are not the same in kind: one accepts the number " +
                "the file was told to carry; the other refuses to be told, and " +
                "measures for itself. The listener elects which measure governs. " +
                "Only one governs at a time \u2014 the two are never blended \u2014 " +
                "and the listener may elect neither, leaving every track at its " +
                "recorded level.\n\n" +
                "---\n\n" +
                "## The First Measure \u2014 The Received Word\n\n" +
                "ReplayGain is a number a stranger inscribed into the file\u2019s " +
                "tags \u2014 REPLAYGAIN_TRACK_GAIN, REPLAYGAIN_ALBUM_GAIN \u2014 the " +
                "mastering house\u2019s own accounting of the track\u2019s loudness, " +
                "carried in the metadata and taken as testimony. The target is " +
                "\u221223\u00a0LUFS (EBU\u00a0R128); classic tags reference the older " +
                "\u221218\u00a0LUFS, so the Engine applies a standing \u22125\u00a0dB " +
                "offset to seat them alongside tracks already honouring R128. Opus " +
                "files arrive pre-normalised by their decoder per RFC\u00a07845 and " +
                "are exempt; to ride gain over them would double-attenuate.\n\n" +
                "Two modes govern the reading. Track normalises each track to its " +
                "own tagged value; Album prefers album-level tags where present, " +
                "preserving the loudness relations the mastering engineer intended, " +
                "and falls back to the track value where no album tag exists. The " +
                "Engine boosts only where it can bound the result \u2014 a positive " +
                "gain tag with no peak tag offers no way to know whether the multiply " +
                "will clip, so the boost is refused and the quiet track stays at its " +
                "recorded level. This is the orthodox measure: the record is handed " +
                "down, and the Engine\u2019s discipline here is spent applying a " +
                "received number without harm \u2014 it does not question the number, " +
                "only guards its use.\n\n" +
                "---\n\n" +
                "## The Second Measure \u2014 The Witnessed Measure\n\n" +
                "Loudness Normalization trusts no tag. The Engine walks the library " +
                "and computes each track\u2019s integrated loudness itself \u2014 to a " +
                "common target of \u221218\u00a0LUFS \u2014 and inscribes its own " +
                "verdict against the track, to be recalled the next time it plays. " +
                "It takes this measure patiently: in the background, at its own pace, " +
                "standing aside when the device is pressed for power or running warm, " +
                "so the accounting accrues over a library rather than seizing the " +
                "machine to finish at once. This is the same refusal that stands at " +
                "the golden gate of the Gilded Census (Entry XXIV), where the Engine " +
                "will not take a file\u2019s word for what it is, and that the Sealed " +
                "Witness (Entry X) keeps over the signal path. The Engine will not " +
                "be told how loud a track is. It listens, and decides. " +
                "And having decided, it bounds its own verdict as it bounds a received one. " +
                "Where its measure would raise a track, the raise is bounded by that track’s true peak, " +
                "taken in the same listening: the height the waveform reaches between its samples as well as at them. " +
                "A quiet track is lifted only as far as the Engine has measured that it may go.\n\n" +
                "The measure meets its hardest case in DSD. A " +
                "DSD stream has no integer to measure \u2014 a single bit, taken " +
                "millions of times a second, its amplitude living not in the bit but " +
                "in the density of ones over time. There is nothing to sum. So the " +
                "Engine derives the measure from the decimated stream \u2014 a reading " +
                "taken to one side, for measurement alone, that never touches the " +
                "bits that play \u2014 and applies the correction through the " +
                "DAC\u2019s own hardware volume (Entry IV), so the native one-bit " +
                "bitstream reaches the wire exactly as the file inscribed it. The " +
                "loudness of a native DSD track, levelled, and not one sample of the " +
                "playing signal altered to do it.\n\n" +
                "The Engine confesses the limit of this, because it confesses " +
                "everything. A loudness derived by decimation is disclosed as " +
                "decimation-derived. It is self-consistent across the DSD library " +
                "and level-matched against PCM measured the same way \u2014 but it is " +
                "not calibrated to any one DAC\u2019s private handling of the one-bit " +
                "stream, which lies beyond the Engine\u2019s witness, as the analog " +
                "pin always has (Entry IV). A track the Engine has not yet reached " +
                "plays at a provisional, hearing-safe level until its measure is " +
                "taken; the Engine holds the level rather than boost on a guess.\n\n" +
                "Whichever measure the listener elects, one law from Entry IV sets " +
                "its cost: ride it on the DAC\u2019s hardware volume and the badge " +
                "pays nothing, the bits untouched; ride it on the digital scalar and " +
                "the badge wears the ATT suffix it already carries for Digital " +
                "Volume, because the bits were touched. The measure is the " +
                "listener\u2019s to choose; the price is set only by the sink it " +
                "rides.",
        )
        }

        item {
        CodexEntry(
            "VI. On DSD",
            "Direct Stream Digital (DSD) is not PCM.\n\n" +
                "Where PCM samples are integers taken at well-known sample rates " +
                "(e.g., 44.1 kHz, 48 kHz, and so on), DSD samples are a " +
                "single bit, taken two million eight hundred twenty-two thousand four hundred times per second — for DSD64. The amplitude " +
                "information lives not in the bit, which is only ever zero or one, " +
                "but in the density of ones over time — a pulse-density " +
                "modulation that the receiving device’s analog stage reconstructs " +
                "into a continuous waveform. There is no integer to interpret. " +
                "There is only the raw bitstream, and the DAC.\n\n" +
                "Higher orders exist — DSD128 at twice the rate, DSD256 at " +
                "four times, and beyond. The bits multiply; the principle does not " +
                "change.\n\n" +
                "To the Engine, DSD presents an unusual hazard: the same one-bit " +
                "stream can arrive in different guises. The bits are identical, " +
                "yet the mask surrounding them may not be as simple.\n\n" +
                "The most common envelope is DSF — Sony’s container, the " +
                "de facto standard for SACD rips. DSF inscribes its bits in " +
                "LSB-first order; the receiving device expects most-significant-first, " +
                "and the Engine reverses every byte before transmission. " +
                "The metadata sits in a familiar ID3v2 chunk at the file’s tail.\n\n" +
                "DFF — the Direct Stream Digital Interchange File Format from " +
                "Philips — carries the same bitstream in MSB-first order, " +
                "requiring no reversal. Its metadata, when present, lives in DSDIFF " +
                "chunks under their own conventions. DFF is older, looser, less " +
                "standardised in the field.\n\n" +
                "DFF-DST is DFF with its samples compressed using Direct Stream " +
                "Transfer — a lossless coding scheme that reduces file size " +
                "by exploiting the predictability of the one-bit stream. The bits " +
                "are not lost; they are folded. The Engine unfolds them at decode " +
                "time and the underlying DSD is recovered with complete precision.\n\n" +
                "WavPack can also wear DSD. WavPack is principally known as a " +
                "lossless PCM compressor, but it may also carry a DSD mode — " +
                "adaptive coding of the one-bit stream within WavPack blocks. A " +
                "file named .wv may be PCM, or may be DSD; the extension alone " +
                "does not say. Only the WavPack header, read by a native parser, " +
                "distinguishes the two.\n\n" +
                "Other envelopes are known but not yet honoured here — the " +
                "Wideband Single-bit Data format among them — and sit in the " +
                "hinterland until a rite admits them.\n\n" +
                "The hazard is uniform: a listener’s library may carry the " +
                "same recording in several envelopes, and a careless engine will " +
                "play them as if they were different sources, or fail to play them " +
                "at all, or — most insidiously — decimate them silently " +
                "to PCM and label the result faithful. The Engine refuses this. " +
                "The envelope is identified at the gate (Entry XXIV) by the parser " +
                "appropriate to its container. From that point onward, no envelope " +
                "distinction survives in the signal path: the Engine holds raw DSD " +
                "bits and dispatches them by the rites of Entry VII.\n\n" +
                "What the file wore is witnessed in the Engine’s diagnostic " +
                "surfaces. What the file carries is what plays.",
        )
        }

        item {
        CodexEntry(
            "VII. On DSD Transport",
            "Three paths are known for a DSD stream.\n\n" +
                "Native: the raw 1-bit PDM bitstream delivered directly " +
                "to a DSD-capable alternate setting on the receiving device. " +
                "No packing, no framing, no float conversion. " +
                "Native is the only DSD path that can read Bit Perfect.\n\n" +
                "DoP: DSD bytes packed into 24-bit PCM frames bearing marker bytes. " +
                "The DSD content is preserved without alteration, but the transport " +
                "reframing is itself a transform \u2014 the Engine inserts marker bytes " +
                "the source did not contain. Such host-injected data is forbidden under " +
                "Bit Perfect; the badge reads Lossless Processing. " +
                "DoP is available under Source Matching alone; Wide converts DSD to PCM, and " +
                "Bit Perfect refuses any transport reframe.\n\n" +
                "PCM decimation: the DSD stream is decimated to float PCM " +
                "and enters the standard signal chain. The badge reads DSP Active, " +
                "for decimation is a lossy filter that discards information above " +
                "the new Nyquist. " +
                "The Sovereign Decimator is the Engine\u2019s own filter cascade, and nothing in it is designed while the music plays: " +
                "its coefficients are fixed beforehand and only read. For each decimation ratio, the count of DSD bits that make one output sample, " +
                "it holds one fixed arrangement of two to four stages: the first reads the one-bit stream a byte at a time, by table lookup, " +
                "and the last sets the sharp edge of the passband, taking in twice the output rate. " +
                "Every stage is linear phase, so the delay through the cascade is a whole number of source bits. " +
                "The Engine trims that delay from the head of the stream, anew after each seek, so that each instant of the source is heard " +
                "at the same instant of the output, to within a fraction of one sample; and it releases the final samples at the end of the stream, " +
                "so that the last source sample is delivered.\n\n" +
                "Under Source Matching, decimation is the last rite. " +
                "When digital volume or equalization compels the fallback, the Engine " +
                "first targets the decimator\u2019s own output rate, the highest the cascade is built to produce " +
                "for the source: 352.8 kHz for DSD64 and 705.6 kHz for DSD128. The Engine uses that rate if the DAC advertises it. " +
                "When the DAC does not advertise it, the Aureate Furnace, the resampler of Entry XIV, " +
                "bridges the output up to the DAC\u2019s highest advertised PCM rate, " +
                "crossing sample-rate families if necessary. " +
                "The track is refused only when the DAC advertises no PCM rates at all.\n\n" +
                "Under Wide, decimation is no last rite but the only road. " +
                "Wide does not ask in what form the music arrived; it asks only that every track be " +
                "brought to the one format the listener chose. The decimated stream is carried to that " +
                "format like any other source, and it is refused where Wide refuses any track (Entry II).",
        )
        }

        // Entry VIII — On the Creed of Modulation (the creed's own confessing entry, written apart from Entry II's
        // count of three). Bespoke Column, as for the Heretical Path (Entry XXXIII): the title Text is set INLINE
        // here because CodexScreenTitlesTest reads titles by position in this file; the body is CodexBodyCreed().
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    "VIII. On the Creed of Modulation",
                    style = MaterialTheme.typography.titleSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 1.5.sp,
                    ),
                    color = WarmWhiteAccent,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(4.dp))
                // Lux underline — same as every entry title
                Box(
                    modifier = Modifier
                        .fillMaxWidth(0.15f)
                        .height(1.dp)
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    WarmWhiteAccent.copy(alpha = 0f),
                                    WarmWhiteAccent.copy(alpha = 0.3f),
                                    WarmWhiteAccent.copy(alpha = 0f),
                                ),
                            ),
                        ),
                )
                Spacer(modifier = Modifier.height(12.dp))
                CodexBodyCreed()
            }
        }

        item {
        CodexEntry(
            "IX. On the Signal Domains",
            "Four domains are set out here; a fifth, the modulated, is the creed’s own and is confessed in Entry VIII.\n\n" +
                "The float domain converts audio to 32-bit floating point. " +
                "Headroom, equalization, gain staging, and the float\u2192int " +
                "quantization at the packing boundary all operate here. " +
                "Every sample is touched. Every float pipeline session ends " +
                "with a quantization step \u2014 dithered or otherwise \u2014 and " +
                "therefore reads at minimum Lossless Processing. The float " +
                "domain cannot reach Bit Perfect, by construction.\n\n" +
                "The integer domain passes the source bytes " +
                "directly to the receiving device \u2014 " +
                "no conversion, no arithmetic, no rounding. " +
                "The bits that were encoded are the bits that arrive. " +
                "Integer bypass for Bit Perfect classification has strict prerequisites: " +
                "a sample rate the device matches exactly; a depth and channel count " +
                "the source’s bytes can satisfy by lawful moves alone — the mono " +
                "fan-out, the MSB-justified widening (Entry III); " +
                "and digital volume disengaged. With digital volume engaged " +
                "the path survives, but the post-reservoir gain stage adds a " +
                "multiply followed by truncation \u2014 a quantization step \u2014 " +
                "and the badge yields Lossless Processing with the ATT suffix.\n\n" +
                "The DSD Native domain delivers the 1-bit PDM bitstream directly " +
                "to a DSD-capable alternate setting on the receiving device. " +
                "Only bijective operations are permitted in transit \u2014 " +
                "bit reversal and channel transpose \u2014 and the bitstream arrives intact. " +
                "There is no PCM framing, no arithmetic, no conversion of any kind.\n\n" +
                "The DoP domain \u2014 DSD over PCM \u2014 packs the DSD bitstream " +
                "into standard PCM frames with marker bytes, for devices that " +
                "receive DSD content over a PCM alternate setting. " +
                "The DSD content itself is bit-preserved through the transport; " +
                "the marker bytes are host-inserted scaffolding the source did not " +
                "contain. DoP reads Lossless Processing because it reframes the " +
                "transport \u2014 the bitstream is carried inside PCM frames, not " +
                "delivered natively, and Bit Perfect refuses bytes the source did " +
                "not contain. Transport continuity is broken at the container boundary.\n\n" +
                "Digital volume control is incoherent against both DSD transports \u2014 engaging it forces decimation to PCM (Entry IV).\n\n" +
                "Float is the forge. Integer is the sealed courier. " +
                "DSD Native is the original inscription. " +
                "DoP is that inscription carried in a foreign script.",
        )
        }

        item {
        CodexEntry(
            "X. On the Sealed Witness",
            "A signal path that claims purity must prove it.\n\n" +
                "The Sealed Witness is a CRC32 verification that follows the Engine\u2019s " +
                "own stream from the moment it is formatted to the moment it is handed to " +
                "the kernel. The source hash accumulates over the formatted bytes; the " +
                "transport hash, in the native layer after the gain stage, over the USB " +
                "Request Block\u2019s data buffer, immediately before the handoff. The music " +
                "is sealed. The silence the Engine lays down before the first byte, or in " +
                "place of audio that arrived late, is its own, and carries no seal. A checkpoint " +
                "ledger correlates the two at matched byte positions \u2014 same bytes, " +
                "same count, comparable.\n\n" +
                "Four verdicts are possible.\n\n" +
                "VERIFIED \u2014 source and transport hashes match with undeniable " +
                "exactitude. The Engine sings true.\n\n" +
                "ALTERED \u2014 the hashes diverge as a result of Digital Volume " +
                "Control (Entry IV). The cost of sovereignty over volume, " +
                "faithfully reflected on the badge.\n\n" +
                "MISMATCH \u2014 the hashes diverge with no declared cause. " +
                "The pipeline has been corrupted by forces beyond the Engine\u2019s " +
                "reach \u2014 failing hardware, data-daemons, cosmic rays. " +
                "This verdict has never been observed.\n\n" +
                "UNVERIFIABLE \u2014 the container format prevents reconciliation. " +
                "The Sealed Witness abstains from judgement. No known format " +
                "currently triggers this verdict.\n\n" +
                "For DSD streams, the bytes inscribed in the container are not " +
                "always the bytes committed to USB. DSF reverses every bit; " +
                "higher-rate DSD transposes the channel layout. These are strictly " +
                "bijective transforms \u2014 mathematically reversible, " +
                "information-preserving, destroying nothing. The Reconciled CRC " +
                "hashes the reshaped bytes at the point they enter the transport " +
                "\u2014 the bit-reversed or transposed form that will actually leave " +
                "for USB \u2014 and compares that hash against the transport " +
                "checkpoint at the same position. If they match, the reshaped " +
                "stream reached the USB handoff unaltered \u2014 what was written is what " +
                "was handed to USB, bit for bit.\n\n" +
                "The Sealed Witness does not enhance the signal. It does not alter " +
                "the path. It watches, and it remembers.",
        )
        }

        // Entry XI — On the Seamless Transition
        item {
        CodexEntry(
            "XI. On the Seamless Transition",
            "The Engine does not improvise the track boundary. It prepares it.\n\n" +
                "Before the current track draws to its end, the Engine has already settled what " +
                "follows \u2014 format, hardware, source. Where the transition is feasible without " +
                "reconfiguring the hardware, the next session is committed at the boundary: " +
                "the current source drains and the new source begins, uninterrupted, at the " +
                "hardware level. The old track\u2019s last byte flows directly into the new " +
                "track\u2019s first byte on the wire. The DAC does not know a track changed. " +
                "No silence is inserted. No crossfade. No dual-buffer overlap trick. " +
                "A logical boundary marker fires the display update \u2014 metadata, artwork, " +
                "position \u2014 at the exact moment the physical boundary crosses the wire, " +
                "so what you see and what you hear stay in step.\n\n" +
                "So too with what you command. In the moments when the next track is already committed " +
                "but has not yet begun to sound, a seek, a skip, a previous, a jump or a stop is taken " +
                "to mean the track you are hearing, not the one the Engine has prepared. The Engine " +
                "answers to the ear, not to its own foresight.\n\n" +
                "The distinction matters. Most players that advertise gapless playback achieve " +
                "it by mixing the tail of one track into the head of the next in a second buffer " +
                "\u2014 a crossfade that erases the boundary by blending both signals. It works, " +
                "but it touches the audio. A live recording played through that path has had its " +
                "transitions altered. This Engine does not blend. The transition is honoured not " +
                "by obscuring it but by making it genuinely not exist at the hardware level. " +
                "This matters most where it is rarest: live recordings where the audience is " +
                "continuous, classical works that move without pause between movements, electronic " +
                "music where the transition is part of the composition.\n\n" +
                "Not all transitions are feasible this way. When two consecutive tracks differ " +
                "in sample rate, bit depth, or transport domain \u2014 PCM to DSD, or DSD back " +
                "to PCM, or a shift from integer passthrough to the float pipeline \u2014 the " +
                "hardware must be reconfigured. The USB device operates at one clock, one format, " +
                "one protocol at a time. The current session ends, ten milliseconds of silence " +
                "are emitted to let the audio tail exit the hardware cleanly, the transport is " +
                "torn down and rebuilt, and the new session begins. An audible transition is " +
                "unavoidable in this case, and the Engine does not pretend otherwise.\n\n" +
                "Under Wide the need to rebuild is mostly met beforehand. Wide holds one format and " +
                "brings every track to it, DSD among them, so a change of rate, depth or domain between " +
                "two tracks does not by itself reach the hardware. The wire keeps the one form it was " +
                "given, and the boundary is crossed as described above. Other causes remain, as they do " +
                "for any session: a track that cannot be carried, a change of device, a change of output " +
                "or of policy the listener has made. The listener who chose Wide chose a single format. " +
                "The Engine keeps it, and the hardware is not asked to change.\n\n" +
                "The Engine treats the track boundary as a signal boundary \u2014 something to " +
                "be honoured where possible, and confessed where it cannot be." +
                " One road is excepted: under the creed of Entry VIII each track is modulated as a stream of its own, and the boundary there is Staged, not seamless." +
                " A further exception is the listener’s own choice: under Wide or Heretical a crossfade may be set, and Entry XII, which follows, describes what it does." +
                "\n\nA third is BassPrint, which Entry XVIII describes, when the listener has turned it on and Loudness Normalization is in use. It lifts the low bass of each measured track. " +
                "At a gapless join it begins afresh on the incoming track: the outgoing track’s low-frequency ring-out, the tail its filters would have carried a moment further, is not carried across the join, and nothing is blended in its place. " +
                "The join stays gapless, with no silence and no overlap, but a track whose ending holds a strongly lifted bass may step audibly where it meets the next. " +
                "The Engine names this cost; with BassPrint off, or on a track it leaves untouched, the boundary is crossed as described above.",
        )
        }

        item {
        CodexEntry(
            "XII. On the Crossfade",
            "What Entry XI declared stands as the default: the Engine does not blend. Both lengths " +
                "described here begin at zero, which Settings names “Seamless”, and at zero nothing in this entry applies. " +
                "A listener on Wide or Heretical may choose otherwise. Settings offers the same two lengths under both, " +
                "each in whole seconds and independent of the other: a transition length of up to twelve " +
                "seconds, which governs a track that plays out to its end, and a skip length of up to three, " +
                "which governs a track left by a tap.\n\n" +
                "---\n\n" +
                "## The Curve\n\n" +
                "The closing moments of the outgoing track and the opening moments of the incoming track are " +
                "blended by one fixed curve, which is not offered as a choice. At every instant the two weights " +
                "sum to exactly one, so each blended sample lies between the two samples it was made from. " +
                "The blend therefore never exceeds the louder of the two tracks, and it adds no clipping that " +
                "the tracks alone would not have. The price of that guarantee is a shallow dip: where the two " +
                "tracks are unrelated, at the middle of the fade, each at half weight, the blend sounds up to " +
                "about 3 dB quieter than either track alone.\n\n" +
                "---\n\n" +
                "## Where It Runs\n\n" +
                "The crossfade runs under two policies, Wide and Heretical. Under Wide it runs on the Engine’s own USB transport through its reservoir; under Heretical, the first posture of Entry XXXIII, it runs before the Engine hands its stream to Android. Under both it runs in the floating-point domain, after the Engine’s processing has done its work. It never runs under Bit Perfect or Source Matching, never on DSD carried as DSD, and never under the Penitent policy, whether its petition is granted or refused. Where it does not run, nothing is blended; the lengths are offered only under Wide and Heretical, and lengths once set are kept, to resume should the listener return to either.\n\n" +
                "A single track set to repeat restarts cold from its beginning, with no fade. A queue that " +
                "loops, or is shuffled back to its beginning, crossfades at the wrap as at any other " +
                "boundary.\n\n" +
                "---\n\n" +
                "## How Long It Lasts\n\n" +
                "The transition length is a request, and the Engine may shorten it. A fade never exceeds half " +
                "the declared length of either track. Under Wide, at very high output rates the Engine holds the closing " +
                "moments of the outgoing track in a memory of finite size, and it must also leave the audio " +
                "already queued deep enough to prepare the next track in time; the fade is shortened to fit " +
                "both limits, and is not refused for them. A fade that would last under twenty milliseconds is " +
                "not made. A track barely twice the fade’s length gives the track after it a shorter " +
                "fade, by however much of its own is still mixing when the next begins. A length changed " +
                "while a fade is being prepared leaves that fade as it was; the new length serves the " +
                "next.\n\n" +
                "Under Heretical the Engine keeps little audio queued. It reads the closing moments of the outgoing track ahead of time, and with a skip length set keeps a few seconds ready throughout, only as fast as the device can spare, so a short track, a heavy chain of processing, or a seek into a track’s last moments gives a shorter fade, or none.\n\n" +
                "Some boundaries receive no crossfade at all, and meet as Entry XI describes. A track whose " +
                "length is not declared, as with some streams, cannot be faded, because the Engine cannot know " +
                "when its ending begins. Under Wide, a pair of tracks beyond what the Engine has measured it can mix in " +
                "time — an output rate or PCM source above 705.6 kHz, or DSD above DSD256 — takes " +
                "the plain gapless boundary; under Heretical, DST and DSD above DSD128 are not blended. Under Wide, a queue edited in the final seconds of a track, so that a " +
                "different track follows, gives no crossfade, because the fade was prepared against the track " +
                "that was next. Under Heretical the Engine prepares a fade anew for the track that now follows, if time allows.\n\n" +
                "Under Wide, if the incoming track is not ready in time, the reservoir having run down to a short margin of " +
                "audio with nothing committed, the held ending is played whole and unmixed, and the track then joins " +
                "as an ordinary gapless boundary, wherever it arrives. No frame of either track is lost, repeated, or faded " +
                "twice.\n\n" +
                "---\n\n" +
                "## Title, Credit and Level\n\n" +
                "From the first frame of the blend, the incoming track is the current track in every sense: " +
                "its title, artwork and position (which reads zero), its scrobble, its ReplayGain and loudness " +
                "normalization, and the commands the listener gives. The title changes when the fade begins, not when " +
                "it ends.\n\n" +
                "Credit follows the audio each track delivers. The closing moments of the outgoing track are " +
                "held back to be blended and are not credited to it as its own, so its credit falls short by " +
                "at most the length of the fade. The blended frames are credited as the first frames of a " +
                "gapless boundary are: to the outgoing track until the boundary passes, then to the incoming " +
                "one. Against a threshold of half a track or four minutes, this seldom decides whether a play " +
                "counts.\n\n" +
                "Each track carries its own gain adjustment. Under Wide, the blend sounds under the incoming track’s " +
                "adjustment, and the outgoing track’s closing moments are lowered digitally by the ratio " +
                "between the two, never raised, because a boost could clip. Where the outgoing track is the " +
                "louder of the pair, its ending keeps its own level through the fade. Where it is the quieter, " +
                "it cannot be raised, and its ending steps down in level at the start of the fade, in the " +
                "direction the fade is already moving. When the DAC’s own volume carries the adjustment, " +
                "the DAC takes the incoming track’s correction at the start of the fade, and the Engine " +
                "compensates digitally, downward only. Under Heretical, the level moves across the blend from the outgoing track’s adjustment to the incoming track’s, in the Engine’s own arithmetic; neither track is raised above its own.\n\n" +
                "---\n\n" +
                "## The Skip Fade\n\n" +
                "A tap that leaves a track before its end fades when the skip length is above zero. " +
                "Next, previous and a jump within the queue are such taps. So are a track chosen from the " +
                "library or a playlist, Shuffle all, and the removal of the track that is sounding. The " +
                "Engine does not ask by what road the listener departs; each departure is met by the same " +
                "rules. A choice made while paused begins cold, for nothing is sounding to fade from. The " +
                "removal of the sounding track fades only while the queue keeps a track to follow and the " +
                "next is not already committed; the removal of the only track ends playback, as before. " +
                "The tap chooses its target and " +
                "commits to it at once. Under Wide, the audio already queued behind the playing position cannot be held " +
                "back, so the Engine withdraws the queued audio beyond a guard — a short margin of queued audio, kept to play out — and the outgoing tail " +
                "fades out beneath the opening of the target.\n\n" +
                "Under Wide, the fade begins a short while after the tap, not at it. The audio already on its way to the " +
                "DAC, and the guard, play first, which is a fraction of a second; " +
                "if the target is slow to start, the outgoing track continues to sound until it is ready. " +
                "The fade lasts the skip length, shortened to the outgoing audio that remains and to half the " +
                "declared length of either track; where a length is not declared, or little audio remains " +
                "queued, the tap is a plain cut.\n\n" +
                "Under Wide, the withdrawn audio had already been quantized once for the wire. Mixed with the target, it " +
                "is quantized again, so on any wire narrower than 32 bits the span of the fade, at most the " +
                "skip length, is dithered twice (Entry XX), and at 16 bits carries up to about 3 dB more " +
                "dither noise at the fade’s start, falling to none at its end, as the twice-dithered tail fades out. A natural crossfade, by contrast, is quantized once.\n\n" +
                "No more than two tracks are ever blended. Under Wide, a tap during a crossfade, in the closing seconds " +
                "of a track that is set to crossfade (about the fade’s length plus one second), while " +
                "another transition is pending, or during a skip fade already sounding, is therefore a plain " +
                "cut. Where the two tracks carry unequal gain adjustments, the outgoing audio takes the " +
                "target’s level at the cut, and a small step in level is heard there.\n\n" +
                "A seek, a change of device or of output rate, and the other events that rebuild the stream " +
                "begin at the first sample of their new content, with no fade. So too a tap made while a " +
                "change of output or of policy waits to take hold: it begins its target cold, for the " +
                "stream it would have faded from is about to be rebuilt. A track the listener chooses " +
                "again while it sounds, or a “previous” pressed where nothing precedes it, returns that " +
                "track to its beginning, and the track fades into its own opening, for no longer than the " +
                "skip length and no longer than half its declared length.\n\n" +
                "Under Heretical nothing queued is withdrawn. While the skip length is above zero the Engine " +
                "keeps a few seconds of the sounding track ready ahead of the output, and draws the fade from " +
                "them. It begins once the target is ready, and may wait for a beat where both tracks’ beats " +
                "match. It lasts the skip length, shortened to what is held and to half the declared length of " +
                "either track. The tap starts its target after a short gap instead where too little is held, " +
                "as just after a start or a seek, or close to the end of a track that will not itself be " +
                "blended into the next; where a blend is sounding or the next track is already being written; " +
                "where a length is not declared; where the chosen track cannot be opened, or is not ready before " +
                "the sounding one ends; and where either track is native DSD, DST, or DSD above " +
                "DSD128. A tap made while an earlier one is still being prepared takes its place.\n\n" +
                "---\n\n" +
                "## The Badge\n\n" +
                "The fidelity badge does not change while two tracks are blended. The badge names what the " +
                "session is, and a blend is not a state the session holds: it is a passage, gone within " +
                "seconds. While a crossfade or a skip fade sounds, Advanced Diagnostics shows a Crossfade " +
                "line that reads Mixing, and Entry XXI records the blend in its table, apart from the tiers. The Engine " +
                "will not let a passing thing alter its standing name; neither will it let it pass " +
                "unwitnessed.",
        )
        }

        item {
        CodexEntry(
            "XIII. On Headroom",
            "Many masters are pushed to the digital ceiling \u2014 " +
                "intersample peaks above 0 dBFS dwell in the source " +
                "before any processing begins. " +
                "EQ boosts compound the affliction. " +
                "The Engine applies a default pre-gain of \u22122 dB to create room " +
                "for both source-embedded peaks and EQ headroom.\n\n" +
                "When the equalizer is active, it assumes ownership of all pre-gain \u2014 " +
                "the preamp control in the EQ screen overrides the default, " +
                "granting the listener dominion over the ceiling. " +
                "When the equalizer is dormant, the \u22122 dB is applied as a standalone stage. " +
                "Headroom application places the session in the float pipeline, " +
                "which quantizes at the packing boundary (Entry IX). Any " +
                "headroom-bearing session therefore reads at minimum Lossless Processing.\n\n" +
                "Under Bit Perfect, no headroom is applied \u2014 " +
                "the signal passes unmodified, and the Engine does not alter it to avert a clip. " +
                "Where a clamp nevertheless occurs — in a gain stage, a packer, or the digital " +
                "volume control raised above unity — the Engine counts it, for the session, and " +
                "reports the count on the Pipeline Card and in the diagnostics. The count is a " +
                "confession, not a classification: it changes no badge and no sample.\n\n" +
                "The cost of headroom is 2 dB of dynamic range. " +
                "The alternative is clipping the listener may not notice on common transducers " +
                "but will hear through a resolving chain. " +
                "See Entry XV for the equalizer\u2019s role in pre-gain ownership.",
        )
        }

        item {
        CodexEntry(
            "XIV. On Resampling",
            "When the source sample rate does not match " +
                "what the receiving device accepts, " +
                "new samples must be interpolated from the original. " +
                "The Engine converts the rate with a resampler of its own, the Aureate Furnace, forged in native C++ " +
                "from first principles; no external library is linked into it. The linear-phase " +
                "modes are a cascade, not one long filter: a single FFT overlap-save lowpass stage " +
                "for the sharp edge, a short polyphase stage for the exact ratio, and halfbands for " +
                "the octave steps, each running at its own rate. The minimum-phase modes are the " +
                "minimum-phase transforms of the same stages. The Pipeline Card names the measured figures " +
                "for the pair that plays; on the USB path it also names the stages a session was built with. " +
                "Should the Furnace ever lose input in its working, the card says so, and counts the " +
                "frames lost in that session. A loss unspoken would be a second loss.\n\n" +
                "Four filter modes are offered: " +
                "Mathematical, linear phase; " +
                "Brickwall, the same cascade with a sharper passband edge; " +
                "Minimum Phase, which places all ringing after the transient; " +
                "and Apodizing, minimum phase with a relaxed passband edge.\n\n" +
                "What is claimed is what is measured. Each mode is measured against libsoxr\u2019s " +
                "VHQ \u2014 an established resampler \u2014 on the same signals, in double precision " +
                "before the pipeline\u2019s float32 carriage. Mathematical and Brickwall are held to " +
                "parity or better with VHQ on the quality measures set for them; across 272 rate pairs, " +
                "none of those measures was inferior to VHQ\u2019s beyond the bench\u2019s bands. Minimum Phase and Apodizing are held to stopband, images, " +
                "alias and distortion; by the construction of the design, their ringing follows the " +
                "transient, and as measured no energy lies ahead of the onset above one part in 10\u00B9\u00B2 of the peak. " +
                "Their passband ripple to 0.9 of the lower Nyquist, their \u22123 dB point and their phase deviation are declared as measured for the pair that plays, " +
                "and for a pair that was not measured, the Engine says so. When a change of mode crosses between the linear-phase and the " +
                "minimum-phase kind, the two filters\u2019 outputs are mixed for at most ${com.voxmachinaaudio.player.audio.source.WarmReplay.FADE_MAX_MS} " +
                "milliseconds; the Engine does not show it live, and does not hide it here. " +
                "On a phone\u2019s processor the cascade costs about 0.98 to 1.10 times what " +
                "VHQ costs (the median of each mode across the measured pairs, on one device); in three modes the median exceeds VHQ\u2019s cost, " +
                "and in every mode some pairs do; the Engine records this excess and does not conceal it.\n\n" +
                "The result is not bit-identical to the source: every output sample is a computed " +
                "value, and when the rate falls, the bandwidth above the new Nyquist is discarded " +
                "by mathematical necessity. The fidelity badge reads Lossless Processing, not " +
                "Bit Perfect.\n\n" +
                "Under Source Matching, the Engine avoids resampling " +
                "by selecting the device\u2019s closest native rate. " +
                "Under Bit Perfect, resampling never occurs \u2014 " +
                "if the rate cannot be matched, the track is refused. " +
                "Under Wide, resampling is the price the listener has accepted: every track whose rate " +
                "differs from the one Wide holds passes through the Furnace, so that all arrive at one " +
                "rate and depth.",
        )
        }

        item {
        CodexEntry(
            "XV. On the Equalizer",
            "Two modes. Two rendering disciplines. One badge.\n\n" +
                "Graphic divides the spectrum into fixed bands from 20 Hz to 20 kHz. " +
                "The listener specifies a gain per band; the Engine renders the curve as stated. " +
                "It does this by frequency-sampling: the band table is taken as a magnitude " +
                "specification, sampled onto a frequency grid, and inverse-transformed into an " +
                "impulse response. The output magnitude is the specification \u2014 not an " +
                "approximation of it, not an interpretation imposed by filter topology. " +
                "This is the same rendering contract used by EqualizerAPO and the reference " +
                "renderers against which AutoEQ headphone profiles are calibrated. " +
                "A correction imported from those libraries sounds in the Engine as its author intended.\n\n" +
                "Parametric allows freely placed bands \u2014 each with its own center frequency, " +
                "gain, and Q. Where graphic asks for a curve, parametric asks for peaks. " +
                "A biquad filter is the literal embodiment of one such peak \u2014 a single " +
                "resonance, shaped by those three parameters and nothing else. " +
                "FIR synthesis would answer a different question than the one the listener " +
                "is posing. Biquad cascade is the correct implementation here, and it stays.\n\n" +
                "Both modes operate in the float domain and compel the fidelity badge to " +
                "DSP Active. Equalization is interpretive \u2014 it changes the content, " +
                "not merely the numeric form of it.\n\n" +
                "AutoEQ profiles load in GraphicEQ format. That format folds the preamp offset " +
                "into the curve so the loudest band sits at zero and all other bands carry " +
                "negative offsets from it. Values in the Engine may appear larger and all-negative " +
                "compared to the same profile on the AutoEQ website. The correction is " +
                "identical; the reference zero is different.\n\n" +
                "Audio passes through the equalizer after headroom is applied and before " +
                "quantization at the packing boundary (Entry IX). " +
                "The equalizer and resampler share the DSP sanctum \u2014 " +
                "each a transform, each witnessed by the badge.",
        )
        }

        // Entry XVI — On Convolution (Sacred Imprint)
        item {
        CodexEntry(
            "XVI. On Convolution",
            "Convolution is the most powerful filter the Engine can carry. " +
                "Where the equalizer shapes the signal with a small handful of " +
                "biquad bands, the convolver applies a finite impulse response " +
                "of arbitrary length \u2014 thousands of taps, every one of " +
                "which contributes to every output sample. The cost is " +
                "computational; the reward is precision. Headphone correction " +
                "curves from AutoEQ, Oratory1990, and REW; room correction " +
                "filters from REW and Audiolense; custom impulse responses " +
                "captured from physical spaces \u2014 all of these reach the " +
                "Engine through the same one stage.\n\n" +
                "The math is the convolution theorem applied to streams. " +
                "Convolution in the time domain equals multiplication in the " +
                "frequency domain, and the frequency-domain multiplication " +
                "can be carried out faster than direct time-domain " +
                "convolution once the impulse response is long enough. The " +
                "Engine\u2019s implementation is partitioned overlap-save: the " +
                "impulse response is split into uniform partitions of 1024 " +
                "samples each, every partition is transformed into the " +
                "frequency domain once at session construction, and the audio stream is processed in 1024-frame " +
                "blocks through a rotating frequency-domain delay line that " +
                "accumulates one complex multiply per partition per block.\n\n" +
                "All of the math is hand-rolled. The audio stream is carried " +
                "into the frequency domain by a first-principles real " +
                "transform in double precision, built on the Engine\u2019s own " +
                "sines and cosines \u2014 the same forward transform that serves " +
                "the resampler; the return is made by a compensated inverse of " +
                "the convolver\u2019s own. The impulse response is transformed " +
                "once, when it is loaded, in an arithmetic wider than double " +
                "precision, and rounded once to it. The convolution " +
                "accumulator is a double-precision complex multiply-accumulate " +
                "over the frequency-domain delay line. No third-party FFT " +
                "library, no vendored binary code in the hot path \u2014 every " +
                "operation the convolver performs is auditable in the Engine\u2019s " +
                "own source.\n\n" +
                "Sample rate: the convolver itself does not resample \u2014 it " +
                "requires the IR to match the session\u2019s output rate. The IR " +
                "loader carries this responsibility. When a filter is first " +
                "loaded, the raw samples are run through the Aureate " +
                "Furnace in its minimum-phase mode (Entry XIV) to match the current session rate. " +
                "If a later session opens at a different rate, the loader " +
                "automatically re-resamples from the original raw samples " +
                "\u2014 no user intervention, no reload. The raw samples are " +
                "retained for exactly this purpose. Minimum-phase is the " +
                "doctrinal choice for resampling impulse responses because " +
                "linear-phase resamplers introduce pre-ringing on the IR\u2019s " +
                "leading transient \u2014 exactly the worst place for it.\n\n" +
                "Fidelity: convolution is DSP Active, the same tier as the " +
                "equalizer, for the same reason. The Engine cannot prove that " +
                "an arbitrary user-supplied filter is perceptually transparent, " +
                "so it confesses the interpretive transformation on the badge. " +
                "Convolution forces DSD sources to fall back to PCM " +
                "decimation, exactly as the equalizer does, because the " +
                "convolver operates on float samples in the float pipeline " +
                "and DSD\u2019s native and DoP transports cannot carry float " +
                "math. The integer bypass path is also disqualified for the " +
                "same reason \u2014 there is no float pipeline in integer " +
                "bypass for the convolver to live in.\n\n" +
                "Mid-session changes take effect quickly. Toggling the convolver or loading a new IR propagates to the live session within a fraction of a second. Under DSD in Source Matching, enabling the convolver triggers a regime rebuild — the pipeline reconfigures to PCM decimation so the convolver can take effect. Under Bit Perfect, and under the creed of Entry VIII, the convolver cannot apply; the Apply Now button shows the blocking reason. The Engine does not silently refuse.",
        )
        }

        // Entry XVII — On Spatial Hearing (Crossfeed + Auditory Compensation)
        item {
        CodexEntry(
            "XVII. On Spatial Hearing",
            "Headphones present a stereo recording differently than speakers do. " +
                "With speakers, each ear receives signal from both drivers \u2014 the right ear hears " +
                "the left speaker, attenuated and delayed by the distance across the head. This " +
                "inter-aural crosstalk, combined with room reflections, gives the brain the cues it " +
                "needs to place sound in external space. With headphones, each ear hears only its own " +
                "driver. The result is an image that lives inside the skull \u2014 instruments at the " +
                "extreme edges, nothing in front, nothing outside.\n\n" +
                "Crossfeed addresses this by introducing a controlled amount of the opposite channel " +
                "into each ear \u2014 attenuated, lowpass-filtered, simulating the frequency-dependent " +
                "shadowing of the head. The direct path receives a complementary highboost to preserve " +
                "directional cues at higher frequencies. Three presets govern the degree: Subtle for those " +
                "who prefer width with light correction, Natural for speaker-like imaging, Strong for " +
                "relaxed extended listening. A fourth choice, Custom, leaves the degree to the listener, " +
                "who sets two values: the cut frequency, from 300 to 2000 Hz, and the separation between " +
                "the near and the far ear in the bass, from 1 to 15 dB. The math follows the BS2B reference algorithm \u2014 " +
                "two single-pole IIR filters per channel, coefficients derived from those two values, " +
                "whether a preset\u2019s or the listener\u2019s own. " +
                "Mono sources pass through unmodified. The fidelity " +
                "badge reads DSP Active: the signal that reaches the driver is not the signal on the wire.\n\n" +
                "The second instrument in this entry is different in kind. Human hearing is not flat. " +
                "The equal-loudness contours established by Fletcher and Munson, and later codified in " +
                "ISO 226, show that the ear\u2019s sensitivity varies with both frequency and level. " +
                "At low listening levels, bass and treble are attenuated relative to midrange. A " +
                "recording mastered at 85 dB SPL played at 60 dB loses tonal balance not because the " +
                "file changed, but because the ear that hears it did.\n\n" +
                "Auditory Compensation applies a correction curve calibrated to a reference SPL \u2014 " +
                "75 dB by default, adjustable \u2014 boosting bass and treble to restore the balance " +
                "the mix intended. This is interpretive. It changes what reaches the transducer. The " +
                "Engine does not resolve whether faithfulness to the file or faithfulness to the " +
                "intended listening experience is the higher doctrine \u2014 that determination is " +
                "the listener\u2019s. Auditory Compensation is off by default, opt-in, and confesses itself on the " +
                "badge: DSP Active.",
        )
        }

        // Entry XVIII — On BassPrint
        item {
        CodexEntry(
            "XVIII. On BassPrint",
            "An equalizer holds a curve. Lesser forges blindly lift the lower edges of every track, " +
                "the deep and the thin alike. BassPrint reads each track, and shapes it toward one depth.\n\n" +
                "An equalizer, as in Entry XV, lays one curve upon every track it is given, and the lesser " +
                "forges lay one lift. Neither knows what a track already carries. BassPrint measures each " +
                "track on its own, as Loudness Measurement scans the library, and shapes its low bass toward " +
                "the depth the listener has set, lifting only as far as the track falls short. And the " +
                "Engine\u2019s equalizer, a linear one, reshapes only what a recording carries; where a " +
                "recording is thin, BassPrint makes sub-bass that is not in the file. The Engine confesses both.\n\n" +
                "Its aims are two: to lift the impact of much modern music toward the depth the listener has " +
                "chosen, and to give recordings of forgotten ages, which often carry little low bass, the depth " +
                "and richness their medium could not hold, raising what is there and synthesizing what is not.\n\n" +
                "BassPrint has four parts. The first is a low shelf, a gain upon the lowest frequencies, solved " +
                "for each track so that its measured low bass lands on the depth chosen. It is held under 12 dB; " +
                "where a track would need more, the lift has reached its limit, and the tab says that it fell short.\n\n" +
                "The second is the Engine\u2019s own Quadrature Sub-Octave Synthesis, the one part that adds what " +
                "the file does not hold. It sounds an octave below the bass already present, following its " +
                "strongest note, and only where the track\u2019s lowest bands fall short of the profile the depth " +
                "implies. This is synthesis, not recovery: bass that is quiet is raised, and bass never recorded " +
                "is made, an octave below the strongest note and only there.\n\n" +
                "The third is a shaping gain at the onset of each stroke of bass above a quiet floor, where the " +
                "bass rises above its own recent level. Its cost in peak level is stated beforehand: 0.3 dB for " +
                "each level of the slider, 3 dB at the tenth.\n\n" +
                "The fourth raises the highs. A lift adds loudness; when Loudness Normalization returns a lifted " +
                "track to its measured loudness, the midrange comes back lower than the recording had it. BassPrint " +
                "therefore raises the highs, by a shelf centred near 3 kHz that reaches its full size at the top of " +
                "the band, sized by the loudness the lift adds and never by more. With the level returned, the top " +
                "of the band sits at or a little below where the recording had it, never above, and the midrange " +
                "sits lower than the recording by about that amount, so that bass and highs stand raised against it.\n\n" +
                "BassPrint applies no limiter and needs none: the room for each lift is reserved in advance, from " +
                "the file\u2019s own peak, and BassPrint by itself never clips. A lifted track may therefore play " +
                "quieter; Loudness Normalization, which BassPrint requires, returns that level.\n\n" +
                "BassPrint stands first in the float chain, ahead of the equalizer, and the fidelity badge reads " +
                "DSP Active. It is withheld under Bit Perfect and the creed of Entry VIII, while Loudness " +
                "Normalization is not the source in force, and under the Penitent policy; the DSP tab says which. " +
                "A native DSD track that it would lift is converted to PCM, as the equalizer converts it. It is " +
                "offered on the Sacred Paths whose policy admits the processor chain and on the Heretical path " +
                "(Entry XXXIII). At a gapless join it begins afresh, a cost Entry XI names.\n\n" +
                "The listener names the depth. BassPrint carries each track that falls short toward it, and leaves " +
                "the rest as they were made.",
        )
        }

        item {
        CodexEntry(
            "XIX. On Dithering",
            "When audio is requantized from a higher bit depth to a lower one, " +
                "the discarded bits leave a truncation error correlated with the signal, " +
                "producing harmonic distortion at low amplitudes. " +
                "TPDF dither decorrelates the error, converting distortion " +
                "into benign noise beneath the threshold of perception.\n\n" +
                "Dither is the optimal technique for performing a quantization step \u2014 " +
                "not a separate transform layered upon it. The Engine recognises every " +
                "quantization as a transform, dithered or otherwise: a float\u2192int " +
                "conversion at the packing boundary, a multiply-and-truncate at the " +
                "post-reservoir gain stage, a bit depth reduction. " +
                "All of these disqualify Bit Perfect and yield at minimum Lossless Processing. " +
                "The presence of dither does not redeem a path further; its absence " +
                "does not condemn it more deeply \u2014 the fidelity tier is determined " +
                "by whether quantization happened at all, not by the quality of its execution.\n\n" +
                "The Engine has two sites where integer PCM quantization occurs: " +
                "the Kotlin PcmPacker at the float\u2192int packing boundary " +
                "(the last moment before float samples are committed to integer form), " +
                "and the native ApplyGain stage on the transport worker thread " +
                "(post-reservoir, pre-URB-submit). Both sites apply TPDF dither when " +
                "the output depth is below 32 bits.\n\n" +
                "Silence is exempt \u2014 silence stays silent. " +
                "32-bit output is never dithered at either site, because float-to-int32 " +
                "and int32 multiply-truncate are lossless at practical amplitudes " +
                "\u2014 no dither is required. The quantization step itself is still a " +
                "transform; when gain is applied, the session reads Lossless Processing " +
                "regardless of output depth. " +
                "In the integer bypass path with digital volume disengaged, no quantization " +
                "step occurs at either site, no dither is required, and the badge reads Bit Perfect.",
        )
        }

        item {
        CodexEntry(
            "XX. On Double Dithering",
            "Certain paths exercise both dither sites within a single session. " +
                "When a float-pipeline session has digital volume engaged " +
                "(for example: a 44.1 kHz CD source played through a 96 kHz DAC with " +
                "the volume slider below unity), the signal passes through PcmPacker " +
                "once on its way into the reservoir and through ApplyGain once on its " +
                "way out to the DAC. Both sites dither independently.\n\n" +
                "The pipeline card shows both DITHER stages \u2014 PACKER and GAIN \u2014 " +
                "because both stages run. This is not a defect. " +
                "Each dither decorrelates a different multiply-truncate error: PcmPacker handles " +
                "the float\u2192int conversion at reservoir-write time, ApplyGain handles the " +
                "integer multiply-and-truncate at gain-apply time.\n\n" +
                "The two dither variances sum to roughly twice a single-stage variance, " +
                "raising the overall noise floor by about 3 dB. On 24-bit output, " +
                "that is roughly \u2212138 dBFS \u2014 still comfortably below the quietest " +
                "conceivable perceptual threshold on the finest equipment in the quietest room. " +
                "Inaudible with margin. " +
                "Skipping the second dither would leave correlated quantization error at " +
                "ApplyGain's truncation step, which is the exact pathology TPDF exists to prevent. " +
                "Performing both is not excess; it is doctrine.\n\n" +
                "The fidelity badge is unchanged by double dithering. Two quantization " +
                "steps earn the same Lossless Processing classification as one \u2014 the " +
                "tier asks whether quantization happened, not how many times.",
        )
        }

        // Entry XXI — collapsible, contains the canonical stage classification table
        // as its expanded body. Fun reading for the curious. Default collapsed.
        item {
        CodexEntryCollapsible(
            title = "XXI. On Losslessness",
            preamble = "The word 'lossless' bears two meanings in digital audio, " +
                "and the Engine uses the second one. " +
                "Tap to read the full doctrine \u2014 which definition the Engine adopts, " +
                "why, and the canonical table classifying every stage of the signal chain.",
            onEntryViewed = onEntryViewed,
        ) {
            // The expanded body — prose doctrine followed by the classification table.
            CodexProse(
                "The strict information-theoretic definition: a lossless operation is bijective. " +
                    "Every output maps to exactly one input. No information is added; no " +
                    "information is discarded. The inverse operation recovers the source " +
                    "bit-for-bit. FLAC encoding is lossless in this sense \u2014 compress, " +
                    "decompress, every byte restored. Under this definition, virtually no " +
                    "real-time audio processing qualifies. Resampling discards bandwidth above " +
                    "the new Nyquist. Quantization discards sub-LSB information. Headroom " +
                    "attenuation quantizes the attenuated samples back to integer width. Even " +
                    "a dithered float-to-int conversion is not bijective \u2014 the dither adds " +
                    "noise and the truncation discards precision. Under the strict definition, " +
                    "the only strictly bijective operations in the Engine are bit copies " +
                    "(integer bypass format-matched), DSD Native (bijective bit reversal " +
                    "and channel transpose), the mono fan-out transform, and " +
                    "MSB-justified subslot expansion \u2014 a narrower source " +
                    "rendered into a wider USB subslot with deterministic zeros " +
                    "below the active bits, equivalent to integer bypass with a " +
                    "wider container shape."
            )
            Spacer(modifier = Modifier.height(8.dp))
            CodexProse(
                "The audiophile convention: a lossless operation is one that is transparent " +
                    "below the threshold of audibility. The signal may not be bit-identical to " +
                    "the source, but the modification is mathematically faithful within the " +
                    "resolution of human hearing. A resampler is lossless under this convention " +
                    "when its measured stopband, images, alias and distortion lie within the bounds " +
                    "it is held to. TPDF-dithered quantization is lossless because " +
                    "the noise floor sits at roughly \u2212141 dBFS, below any conceivable " +
                    "audibility threshold. Headroom attenuation at \u22122 dB is lossless because " +
                    "the quantization error after re-packing is below audibility. Every serious " +
                    "audiophile player in the ecosystem uses this convention."
            )
            Spacer(modifier = Modifier.height(8.dp))
            CodexProse(
                "This Engine adopts the audiophile convention. Lossless Processing names " +
                    "operations that are perceptually transparent, not operations that are " +
                    "strictly bijective. The distinction matters because the strict definition " +
                    "produces a useless classification. Under strict bijection, a 16\u219224 " +
                    "bit-depth widening and a ten-band parametric equaliser with aggressive cuts " +
                    "would land in the same tier \u2014 both fail bijection. That is not useful " +
                    "information for a user trying to understand what the Engine is doing to " +
                    "their signal. The useful question is whether the operation is perceptually " +
                    "transparent or whether it actively shapes the audible content, and the " +
                    "six-tier fidelity system exists to answer the useful question."
            )
            Spacer(modifier = Modifier.height(8.dp))
            CodexProse(
                "Bit Perfect is the tier reserved for paths whose source-to-wire byte " +
                    "stream contains nothing the source did not put there. Every wire byte " +
                    "during audio playback must be one of: a source audio byte (or a " +
                    "deterministic transform \u2014 identity, channel transpose, channel " +
                    "duplication, or LSB\u2194MSB bit reversal within an octet); a deterministic " +
                    "zero byte (padding required by container width); or transport framing " +
                    "emitted by the kernel below the Engine's byte sink. Bytes that carry " +
                    "information the source did not contain \u2014 host-emitted signaling, " +
                    "marker bytes, computed sample values \u2014 fail the doctrine regardless " +
                    "of whether the audible signal survives.\n\n" +
                    "The doctrine applies to the audio-bearing byte stream. Silence emitted " +
                    "during pauses, drain-swap gaps, or pre-roll lock-acquisition is outside " +
                    "scope.\n\n" +
                    "The Bit Perfect set: integer bypass with format match; DSD Native to a " +
                    "native DSD DAC (with lawful bit reversal and channel transpose); the mono " +
                    "fan-out transform; and MSB-justified subslot expansion.\n\n" +
                    "DSD-over-PCM (DoP) preserves the DSD payload exactly, but the Engine " +
                    "inserts marker bytes (0x05 or 0xFA, alternating) into the upper eight bits " +
                    "of each 24-bit PCM word to signal DSD decode mode to the DAC. The markers " +
                    "are not source audio. The content is bijective after DoP unpacking; the " +
                    "wire carries transport information the source did not. DoP is therefore " +
                    "Lossless Processing, not Bit Perfect."
            )

            Spacer(modifier = Modifier.height(20.dp))

            // ---- The canonical classification table ----
            CodexSubheader("The Canonical Table")
            Spacer(modifier = Modifier.height(4.dp))
            CodexProse(
                "Every stage of the signal chain, classified under the Engine's doctrine. " +
                    "BP = Bit Perfect — every wire byte is sourced (from the source audio, " +
                    "possibly moved or reordered) or empty (deterministic zero pad). " +
                    "LP = Lossless Processing (perceptually transparent under the audiophile " +
                    "convention). " +
                    "DSP = DSP Active (interpretive content shaping). " +
                    "DM = $MODULATED_DSD_DISPLAY_NAME (the creed’s own tier, apart from the three; Entry VIII). " +
                    "The dash marks what stands outside the tiers: what is not processing at all, " +
                    "and the blend of two tracks (Entry XII)."
            )
            Spacer(modifier = Modifier.height(12.dp))

            CodexTableSection("Source-side transforms")
            CodexTableRow("Source decode (FLAC / FFmpeg / DSD parser)", "BP",
                "Lossless codecs are bijective by definition.")
            CodexTableRow("Mono → Stereo fan-out", "BP",
                "Permissive: duplicate L to R, no arithmetic, strictly bijective per channel.")
            CodexTableRow("Multichannel → Stereo downmix (fixed matrix)", "DSP",
                "Fixed coefficients sum each channel's signal into two; interpretive, not bijective. Under Wide a fixed gain " +
                    "also holds the sum below full scale, so it never clips: 3.0 at −4.6 dB, 5.1 at −7.7 dB (LFE dropped).")
            CodexTableRow("Stereo → Mono fold (Wide, DAC with no stereo output)", "DSP",
                "The two channels are summed and halved, −6.0 dB, so the fold never clips; interpretive, not bijective. " +
                    "A 3.0 or 5.1 source is mixed down first, then folded: −10.7 dB for 3.0, −13.7 dB for 5.1.")
            CodexTableRow("DSD → PCM decimation", "DSP",
                "Lowpass filter discards energy above the new Nyquist; interpretive.")
            CodexTableRow("Resampling (FFT lowpass, polyphase and halfband cascade)", "LP",
                "Per mode, held to measured quality bounds (parity or better with libsoxr VHQ on the measures it is held to); not bijective.")

            Spacer(modifier = Modifier.height(12.dp))
            CodexTableSection("Float-domain DSP stages")
            CodexTableRow("HeadroomApplier (−2 dB default)", "LP",
                "Multiply is precise; sub-LSB loss below audibility after repacking.")
            CodexTableRow("Equalization (graphic / parametric)", "DSP",
                "Interpretive content shaping; user deliberately alters frequency response.")
            CodexTableRow("AutoEQ profile applied via EQ", "DSP",
                "Even corrective profiles are user-engaged content shaping; a transform in courtly dress.")
            CodexTableRow("Crossfeed (Bauer-style single-pole filters)", "DSP",
                "Modifies stereo imaging perceptibly.")
            CodexTableRow("BassPrint (low-band lift and synthesis)", "DSP",
                "Lifts each measured track's low bass toward a chosen depth and synthesizes sub-bass the file does not hold; user-elected, interpretive, and it adds signal (Entry XVIII).")
            CodexTableRow("Convolution / impulse response", "DSP",
                "User-supplied FIR filter; the whole point is to shape frequency response.")
            CodexTableRow("Crossfade and skip-fade blend (Wide and Heretical)", "—",
                "Transient, confessed. A passage of seconds that names no session; " +
                    "the Mixing line of Advanced Diagnostics declares it (Entry XII).")

            Spacer(modifier = Modifier.height(12.dp))
            CodexTableSection("Quantization boundaries")
            CodexTableRow("PcmPacker float→int (dithered, <32-bit)", "LP",
                "Dither is optimal technique; noise floor ~−141 dBFS, below audibility.")
            CodexTableRow("PcmPacker float→int32 (S32_LE)", "LP",
                "Precision headroom beyond what float32 can disturb; no dither required. " +
                    "Perceptually transparent but not strictly bijective.")
            CodexTableRow("ApplyGain multiply-truncate (dithered, <32-bit)", "LP",
                "Same doctrine as PcmPacker dither; noise floor ~−141 dBFS, below audibility.")
            CodexTableRow("ApplyGain int32 multiply (S32_LE, DVC engaged)", "LP",
                "Gain operation modifies the signal even with no quantization error; " +
                    "any gain is a transform regardless of precision.")

            Spacer(modifier = Modifier.height(12.dp))
            CodexTableSection("Native post-reservoir stages")
            CodexTableRow("Digital Volume (native post-reservoir gain)", "LP",
                "Classified by the quantization-step tier. LP with ATT suffix when engaged.")
            CodexTableRow("Ducking (audio focus transient loss)", "LP",
                "Uses same gain atomic. Under Bit Perfect without DVC, ducking is ignored.")
            CodexTableRow("Auditory Compensation (level-aware shelving)", "DSP",
                "Frequency-response curve adjusts by playback level; interpretive. " +
                    "Corrective in intent, interpretive in effect.")
            CodexTableRow("Channel Balance (per-channel gain trim)", "LP",
                "Same mechanism as DVC. Same tier.")
            CodexTableRow("ReplayGain (tag-based loudness normalisation)", "LP",
                "Rides one sink exclusively. LP with ATT suffix on the digital " +
                    "volume path; BP on the hardware volume control (Hardware control " +
                    "transfers, below). Cost inherited from the sink.")

            Spacer(modifier = Modifier.height(12.dp))
            CodexTableSection("Hardware control transfers")
            CodexTableRow("Hardware Volume (USB Audio Class feature unit)", "BP",
                "Commands the DAC’s own hardware control; bytes on the USB wire " +
                    "unchanged. No badge cost. Witnessed to USB submission (Entry IV).")
            CodexTableRow("Hardware ReplayGain", "BP",
                "ReplayGain riding the hardware volume control; the offset is applied " +
                    "by the DAC, the wire bytes are unchanged. No badge cost. Distinct " +
                    "from digital ReplayGain (post-reservoir stages, LP with ATT suffix).")

            Spacer(modifier = Modifier.height(12.dp))
            CodexTableSection("Transport-level operations")
            CodexTableRow("Integer bypass (format-matched, no DVC)", "BP",
                "Bits on disk = bytes in reservoir = bytes on USB wire. " +
                    "The source bytes reach the DAC unchanged.")
            CodexTableRow("DSD Native (raw PDM to DSD alt)", "BP",
                "Bijective transforms only: DSF bit reversal (LSB\u2192MSB) and " +
                    "higher-rate channel transpose. Mathematically reversible, " +
                    "information-preserving. Verified by the Sealed Witness (Entry X).")
            CodexTableRow("Subslot zero-padding (narrower source into wider USB subslot)", "BP",
                "MSB-justified expansion. Source bits occupy the active high bits; " +
                    "low bits are deterministic zeros. Strictly bijective; equivalent " +
                    "to integer bypass with a wider container shape — only the " +
                    "container width grew.")
            CodexTableRow("DSD over PCM (DoP)", "LP",
                "LP because the Engine emits a marker byte (0x05 or 0xFA) in the upper eight " +
                    "bits of each 24-bit PCM word — host-invented signaling that tells the DAC " +
                    "to switch to DSD decode mode. DSD payload bits are preserved; the marker " +
                    "bytes are not source content. Bit Perfect refuses bytes the source did not contain.")
            CodexTableRow("Silent pre-roll / transition gap URBs", "—",
                "Not processing; Engine emits silence during transitions.")

            Spacer(modifier = Modifier.height(12.dp))
            CodexTableSection("Modulation to native DSD")
            CodexTableRow("PCM → DSD modulation (delta-sigma, to native DSD alt)", "DM",
                "The creed’s own tier (Entry VIII), apart from BP, LP and DSP. The unit’s " +
                    "rate-family conversion and margin are part of this one stage. Decided before " +
                    "the precedence below, and dominating it. Not attested by the Sealed Witness (Entry X).")

            Spacer(modifier = Modifier.height(16.dp))
            CodexSubheader("Precedence Rules")
            Spacer(modifier = Modifier.height(4.dp))
            CodexProse(
                "DSP > LP > BP. Any DSP stage active forces the session to DSP tier, regardless " +
                    "of how many stages are active. Multiple LP stages do not escalate \u2014 " +
                    "headroom plus resampling plus dither is still LP. Multiple DSP stages do " +
                    "not escalate \u2014 EQ plus Crossfeed plus Convolution plus BassPrint is still DSP Active, " +
                    "not a higher order of DSP. The ATT suffix is an independent axis, applied to any " +
                    "tier when the Digital Volume Control heresy (DVC, Entry IV) is engaged — " +
                    "never for hardware volume." +
                    " The one exception is the creed’s modulation stage (DM): decided before this ordering, it dominates it, and no stage in a modulated chain, the lawful downmix among them, lowers the badge to another tier (Entry VIII)."
            )
            Spacer(modifier = Modifier.height(8.dp))
            CodexProse(
                "S32_LE output depth exempts the packing boundary from dither, not from " +
                    "the transform classification. DSP stages running on a float pipeline " +
                    "that packs to S32_LE are still DSP Active \u2014 dither exemption does not " +
                    "rescue interpretive processing from its own tier. An equalizer running " +
                    "on S32_LE output is DSP Active, not LP."
            )
        }
        }

        // Entry XXII — On the Artificer's Annex (the surface itself lives in ArtificersAnnexScreen.kt)
        item {
        CodexEntry(
            "XXII. On the Artificer’s Annex",
            "Two surfaces hold the Engine\u2019s knobs. Settings is the " +
                "mainstream surface \u2014 toggles every user understands, " +
                "casual choices that do not require knowing how the Engine " +
                "is built. The Artificer\u2019s Annex holds the power-user " +
                "surface: the finer instruments and the escape hatches, " +
                "reserved for listeners who are already debugging a " +
                "problem or who need to override an automatic decision " +
                "the Engine made.\n\n" +
                "Mainstream settings are policies the Engine honors. " +
                "The Annex\u2019s instruments are commands that override the " +
                "Engine\u2019s automatic judgement \u2014 the user must know what " +
                "they are doing, and the Engine confesses any cost on the " +
                "fidelity badge.\n\n" +
                "The Annex keeps three benches. The Instruments hold the " +
                "Wright\u2019s Whetstone, electing the dither\u2019s temper \u2014 " +
                "staged, committed only by the Strike, and offered only " +
                "under the permissive policies, where the output lands below " +
                "32 bits; Bit Perfect remains sacrosanct. The output format " +
                "itself is no longer set here: select the Wide policy and " +
                "set its output beneath it. The second bench holds " +
                "DSD TRANSPORT \u2014 the per-DAC override governing how " +
                "DSD sources reach the connected device. The DSD TRANSPORT " +
                "rite supports four modes: Automatic (the Engine picks per " +
                "the configured fidelity policy), Force DoP (skip Native, " +
                "use DoP for any rate the DAC carries), Force DoP up to a " +
                "ceiling (DoP for low rates, fall back to PCM at the " +
                "ceiling\u2019s natural carrier rate for higher sources), " +
                "and Force PCM (decimate every DSD source to a fixed " +
                "rate). The third bench, Transport Stabilization, holds " +
                "the immediate knobs: Post-Communion Stabilization (the " +
                "delay granted to the receiving device after clock " +
                "communion), Interface Stilling, Communion " +
                "Attempts, Force Conduit Reset, Reservoir Depth (the " +
                "audio buffer size), and the Bound Malediction Daemon " +
                "(Entry XXIII).\n\n" +
                "Force modes are route preferences for Source Matching alone. They are not contained heresies and have no effect under any other policy: Wide converts DSD to PCM at its one output format, and Bit Perfect is a strict gatekeeping " +
                "policy with only one route per source \u2014 there is " +
                "nothing for a route override to override. A user who " +
                "has configured a Force mode and is under another policy will " +
                "see a policy-mismatch warning directing them to switch " +
                "fidelity policy in Settings if they want the override " +
                "to engage. The stored preference is preserved unchanged.\n\n" +
                "Per-DAC memory: each override is stored against the " +
                "connected DAC\u2019s vendor and product identifiers. " +
                "Unplug a DAC, plug in a different one, and the override " +
                "follows the device, not the user. Some hardware " +
                "revisions or firmware personalities may report identical " +
                "VID/PID across materially different capabilities; the " +
                "Engine cannot disambiguate, and a capability mismatch " +
                "warning fires when the stored override references a " +
                "capability the current DAC does not expose.\n\n" +
                "The Annex is sovereign over automatic policy. The user " +
                "declares intent, the Engine confesses the cost, the " +
                "badge does not lie.",
        )
        }

        // Entry XXIII — On the Bound Malediction
        item {
        CodexEntry(
            "XXIII. On the Bound Malediction",
            "The Vox Machina holds the platform's audio framework as forbidden ground.\n\n" +
                "Every Android device exposes a system path called the audioserver — a " +
                "shared mixer, a routing fabric, a transformation engine. Applications " +
                "that play their music through it surrender their signal: format " +
                "conversions imposed without consent, sample-rate corrections, mix-bus " +
                "rewrites, dithering applied at the platform's discretion. The platform " +
                "mediates. The signal is profaned.\n\n" +
                "The Engine refuses this surface. Its USB transport is its own — claimed " +
                "at the kernel boundary by isochronous submission, owned end-to-end, " +
                "never relinquished to the system mixer. The file becomes the wire " +
                "becomes the converter, and no third party rewrites its bytes. This is " +
                "doctrine. It is non-negotiable.\n\n" +
                "And yet.\n\n" +
                "The audioserver is not only a mixer. It is also a process — " +
                "system-privileged, its threads protected by the kernel's scheduler " +
                "against eviction. Applications that hold sessions with it are scheduled " +
                "in its company. Applications that talk past it — applications like the " +
                "Engine — receive no such grace. When another process opens a heavy " +
                "launcher, scrolls a busy gallery, decompresses a large image, the kernel " +
                "may decide the Engine's threads are eligible to wait. The wire stalls. " +
                "The DAC starves. Brief silences are heard.\n\n" +
                "The Engine's answer is the Bound Malediction.\n\n" +
                "It is heretical work, and named so plainly. The Engine reaches into the " +
                "forbidden plane and summons a single narrow presence — a silent audio " +
                "session, holding nothing, sounding nothing, registered under attributes " +
                "that decline the platform's media class. A daemonhost. The signal does " +
                "not pass through it. The signal passes nowhere near it. The daemonhost " +
                "exists for one purpose only: to anchor the Engine's process in " +
                "audioserver's scheduling chain, so the kernel keeps the bit-perfect " +
                "wire warm.\n\n" +
                "This is permitted only because the daemonhost is bound.\n\n" +
                "It is bound to silence. The buffer it carries is structurally zero, " +
                "re-zeroed before every write, isolated from every signal-bearing " +
                "component of the Engine. No audio data may reach it, ever.\n\n" +
                "It is bound to the internal speaker. It may not route to the listener's " +
                "DAC under any circumstance. The route is audited continuously; any " +
                "deviation triggers immediate banishment.\n\n" +
                "It is bound to its own focus. It does not participate in the platform's " +
                "audio-focus negotiation. It cannot duck other applications. The volume " +
                "keys do not move it.\n\n" +
                "It is bound to active playback. It exists only while the Engine produces " +
                "audible frames. When playback ceases, the daemonhost is dismissed within " +
                "the same heartbeat — never lingering, never idle, never waiting.\n\n" +
                "It is bound to a single threshold. No other component of the Engine, in " +
                "any layer, may instantiate an audio output of its own. This is enforced " +
                "by the Forge's lint, made law in the Charter, verified at every build.\n\n" +
                "The Engine's signal remains pure. The audioserver receives no music from " +
                "it, only registration. The daemonhost holds no music either, only its " +
                "own silence. The forbidden plane is touched at a single sealed point, " +
                "by a single bound thing, for a single narrow purpose. This is what " +
                "distinguishes a permitted invocation from heresy.\n\n" +
                "The result, at the listener's ear: brief dropouts during application " +
                "launches and other moments of platform contention are reduced. Not " +
                "eliminated — the kernel's scheduler is a god of its own, and no " +
                "user-space rite commands it fully — but the gap between the Engine's " +
                "standing at rest and its standing under contention is narrowed. The " +
                "signal flows.\n\n" +
                "The Bound Malediction may be dismissed. In the Artificer’s Annex, " +
                "under Transport Stabilization, the listener may toggle it. When " +
                "dismissed, the daemonhost ceases to manifest, the Engine returns to " +
                "unassisted scheduling, and the forbidden plane is no longer touched. " +
                "The choice is offered because the rite, however bound, is a rite — " +
                "and the listener should know what is summoned in their Engine.",
        )
        }

        item {
        CodexEntry(
            "XXIV. On the Gilded Census",
            "Before the Engine will play a file, it must know what the file " +
                "is. Before it will trust what the file is, it must verify for " +
                "itself. The library is not a directory listing. It is a census " +
                "\u2014 every entry examined, every identity confirmed at a great " +
                "golden gate where the Engine\u2019s sentinels ask of each " +
                "arrival: who are you to enter the Sanctum?\n\n" +
                "The question is not rhetorical. Most music applications " +
                "delegate the answer to a tag library \u2014 a third-party " +
                "interpreter that opens each file, locates the metadata frames, " +
                "and reports what it found. The application then hands the file " +
                "to a separate decoder for playback. Two readers examine the " +
                "same file independently. On well-formed files they agree. On " +
                "the rest \u2014 a container that names one codec while carrying " +
                "another, a lossless stream wrapped in a format associated with " +
                "lossy, a file whose headers were written by software that " +
                "misunderstood the specification \u2014 they may silently " +
                "disagree. The application believes one thing. The decoder " +
                "encounters another. Neither knows.\n\n" +
                "This Engine uses no tag library. The sentinels at the gate are " +
                "the same native decoders that will play the music \u2014 the " +
                "same demuxer, the same container parser, the same codec " +
                "identification. When the Census reads a file\u2019s metadata, " +
                "it has already opened the file the way playback would open it. " +
                "There is no second opinion to conflict with the first, because " +
                "there is no second opinion. What the library believes about a " +
                "file and what the playback engine will encounter are the same " +
                "knowledge, obtained in the same pass, by the same code.\n\n" +
                "This arrangement was not chosen for elegance. It was forced by " +
                "the platform.\n\n" +
                "Android exposes a system catalog of media files, and the " +
                "catalog is a liar. Not by design \u2014 by fracture. The " +
                "platform that runs on a flagship from Seoul returns different " +
                "metadata than the platform that runs on a digital audio player " +
                "from Shenzhen. Fields the specification promises are present " +
                "arrive empty. Columns the API defines are rejected at query " +
                "time on certain firmware. Folder paths are aliased so that one " +
                "file appears as two, or two files collapse into one. Sample " +
                "rates vanish on one Android version and reappear on the next. " +
                "Niche formats \u2014 the ones the listener with a serious " +
                "library actually cares about \u2014 are frequently " +
                "misidentified, under-described, or silently ignored.\n\n" +
                "The Engine learned this the way a sentry learns to stop " +
                "trusting the messenger: by being lied to, repeatedly, on " +
                "hardware in the field. What followed was a series of fallback " +
                "cascades \u2014 layered strategies that attempt the most " +
                "informative source first, detect failure or absence, and " +
                "retreat to progressively more expensive alternatives until the " +
                "truth is obtained or confessed as unavailable. The " +
                "platform\u2019s catalog is consulted where it is reliable and " +
                "verified where it is not. Where it cannot be verified, it is " +
                "bypassed entirely. The native decoders do not guess. They open " +
                "the file and read what is there.\n\n" +
                "All of the above presupposes access — the Engine cannot " +
                "verify what it cannot read. The catalog query is gated by a " +
                "narrow read permission and consults the platform’s index " +
                "across the volume. The filesystem walk is gated by a separate " +
                "consent and reaches only what the listener has named. This " +
                "second permission used to be blanket — a single grant, " +
                "once, and the Engine roamed the volume entire for files the " +
                "catalog had missed. That blanket has been withdrawn, both by " +
                "the platform and by the listener. What replaced it is narrower " +
                "and more honest: the listener names the regions where the " +
                "Engine may walk in search of what the catalog overlooked. A " +
                "folder, several folders, a whole volume if that is what was " +
                "meant. Within those granted trees the Engine examines every " +
                "audio file it finds — niche formats the platform indexes " +
                "poorly, files the catalog misidentified, the long tail of an " +
                "audiophile library. Outside the catalog and outside the " +
                "granted trees the Engine has no jurisdiction. The boundaries " +
                "changed; the rite did not.\n\n" +
                "The cost of this thoroughness would normally be time. The " +
                "Engine has refused the bargain altogether. In other " +
                "applications, a library of thirty thousand files may take half " +
                "an hour to scan, or never finish at all. The Vox Machina " +
                "passes judgement on the same library in minutes rather than " +
                "tens of minutes, and on healthy machines, often in seconds.\n\n" +
                "Files whose names betray what they are \u2014 where " +
                "the codec is written plainly and no container could conceal a " +
                "different truth \u2014 are turned away or admitted at the " +
                "threshold without the gate ever opening. Only the ambiguous " +
                "are brought inside for examination, and they are examined by " +
                "many sentinels at once. And once a file has been judged, the " +
                "judgement is inscribed. A second census \u2014 after " +
                "reconnecting a device, after restarting the application " +
                "\u2014 completes in under a second regardless of library size, " +
                "because the Engine does not forget what it has already " +
                "verified.\n\n" +
                "The result is a library that the Engine can trust, built by " +
                "the same hands that will play it. No file enters the Sanctum " +
                "unexamined.",
        )
        }

        item {
        CodexEntry(
            "XXV. Of the Gilded Lineage",
            "The Engine keeps two truths about a track.\n\n" +
                "The truth of measure — sample rate, bit depth, duration, the structure " +
                "of the signal — belongs to the Gilded Census.\n\n" +
                "The truth of identity — title, artist, album, the names by which the " +
                "work is known — belongs here. It is the other burden, and the heavier. " +
                "A signal can be measured without being named. A track can be named by " +
                "witnesses that do not all agree. Identity is not parsed; it is testified.\n\n" +
                "Before this rite, the testimony was fractured.\n\n" +
                "Each witness-bearing extractor carried its own cascade. Embedded ID3 here, " +
                "native chunks there, container comments somewhere else, fallback at the " +
                "bottom. Ten near-identical laws, each subject to its own quiet drift. Where " +
                "a law is copied, error follows. The Engine cannot speak with one voice when " +
                "it has written its statute ten times.\n\n" +
                "And when a witness had nothing to say, the Engine still made it speak.\n\n" +
                "It spoke in sentinels. A title taken from the filename. An artist rendered " +
                "\"<unknown>\". An album invented from absence. These were not always wrong " +
                "in effect — but they were wrong in kind. Not received from the work. " +
                "Not seen by the witness. Manufactured by the Engine, and presented as " +
                "testimony.\n\n" +
                "The harm was not in the fallback. The harm was in the substitution. When " +
                "the listener’s own record already carried a name — a \"Pink " +
                "Floyd\" indexed long before the Engine ever opened the file — the " +
                "manufactured absence could overwrite it. The Engine, having seen nothing, " +
                "displaced what had already been seen. This was the violation.\n\n" +
                "The Gilded Lineage restores order by two laws.\n\n" +
                "The cascade is one cascade. Witnesses still arrive from many surfaces " +
                "— embedded tags, container text, comment blocks, recursed metadata, " +
                "probe-owned fields. They now meet at a single seam. Precedence is " +
                "preserved per witness where doctrine requires; the act of overlay is no " +
                "longer copied across the Engine. The shape is one shape. Every future " +
                "witness will inherit it.\n\n" +
                "Silence is lawful. A witness without a title yields no title. A witness " +
                "without an artist yields no artist. The Engine is permitted to fall " +
                "silent. It is not permitted to counterfeit absence into testimony.\n\n" +
                "Only at the final boundary — where persistence requires a non-null " +
                "form — may the sanctioned fallbacks appear. There, and only there, " +
                "the filename may stand for title, and \"<unknown>\" for the unnamed. " +
                "Fallback is not witness; the Engine will not confuse the two.\n\n" +
                "Thus: where the Engine has seen, it speaks. Where it has not, it is " +
                "still. And what the listener has already named, the Engine will not " +
                "overwrite by inventing.\n\n" +
                "This is the Gilded Lineage — not the gathering of names, but the " +
                "law by which names survive contact with the Engine.",
        )
        }

        item {
        CodexEntry(
            "XXVI. On the Cog",
            "The mechanism turns with playback at one revolution per 24 seconds. " +
                "Its speed increases during track transitions \u2014 " +
                "the Engine labours harder.\n\n" +
                "The thin arc around the play button traces playback position, " +
                "fixed at twelve o\u2019clock. " +
                "On track change, the arc winds back to zero " +
                "like a tachometer settling between gears.\n\n" +
                "Sparks mark friction \u2014 a pause, a seek, a tap. " +
                "Sustained back-and-forth scrubbing accumulates heat; " +
                "the cog glows amber, then orange. Above the threshold, smoke rises.",
        )
        }

        // Entry XXVII — On the Ambient Field
        item {
        CodexEntry(
            "XXVII. On the Ambient Field",
            "The playing screen is a field, not a window. While the music plays, the background lives.\n\n" +
                "Twenty modes are offered, in four families, sorted by what the album is allowed to be.\n\n" +
                "To the image-derived modes the album is the substance itself. Blur extends the artwork " +
                "to fill the screen, heavily defocused. Dual Parallax doubles it in counter-motion at " +
                "two depths. Prismatic fractures it into chromatic planes. The image is the field.\n\n" +
                "To the procedural modes the album is a color to take or to refuse. Chromatic Drift, " +
                "Bokeh Orbs, Topographic, Aurora, and Noise Wash draw their pigment from the palette " +
                "\u2014 masses at the edges, soft circles on Lissajous orbits, contour lines of a " +
                "shifting landscape, curtains of light, a slow wash of color. Forge Hearth refuses: it burns ember-orange " +
                "from above whatever the album. The album is occasion, not source.\n\n" +
                "To the material surfaces the album is light. Stained Glass holds it in colored " +
                "chambers; Aureate Shimmer moves it along worked gold; Lantern Obsidian sends it " +
                "through dark stone from behind; Etched Cogitator catches it at the trace lines of " +
                "an engraved circuit. Tarnished Bronze takes its own light from elsewhere. Each is " +
                "a material, not a place \u2014 a thing one could touch, not a setting one might enter.\n\n" +
                "To the cinematic modes the album is held. Singularity is the field around a rotating " +
                "black hole; Glass Vigil is rain on glass, watched from inside; Vesper Smoke is smoke " +
                "drifting through still air; Noospherica is a web of lines and nodes; Aetheric Motes " +
                "is dust adrift at many depths; Lightfall is light falling in streaks. Over all six " +
                "the album rests above; over the last four it also lends the field its colors, and " +
                "the light falls from where the cover sits. Each runs whether the music plays or does not. " +
                "The album is no longer the subject of the field \u2014 it is what is held while " +
                "elsewhere is true.\n\n" +
                "The shapes persist; the music gives them color. When the controls collapse the field " +
                "does not.",
        )
        }

        // Entry XXVIII — On the Absent Image (VinylGroovePlaceholder)
        item {
        CodexEntry(
            "XXVIII. On the Absent Image",
            "Most applications fill the absence of album art with a grey box. " +
                "This Engine fills it with a field.\n\n" +
                "The Vinyl Field is not a placeholder in the conventional sense \u2014 " +
                "a stand-in while something better fails to load. It is a composition " +
                "made for the occasion. When no artwork accompanies a file, the playing " +
                "screen does not apologise. It presents something else entirely.\n\n" +
                "The field is obsidian, deep and near-uniform, with a satin-lacquer " +
                "falloff from top to bottom. Against this surface, five orbital bands " +
                "describe the geometry of a record in play: broken arcs in three " +
                "metallic registers \u2014 Auramite at full lustre, Auramite subdued, " +
                "and a cooler Graphite \u2014 each arc tapered by a bell-curve alpha and " +
                "baked with its own colour gradient, so that the material of the arc " +
                "shifts from edge to centre and back. Bloom glints catch at the " +
                "midpoints of the innermost arcs, as a stylus catches in the groove. " +
                "A horizontal axis hairline divides the field. Twelve dust motes are " +
                "placed by hand at fixed positions \u2014 not random, not animated, fixed " +
                "\u2014 because a record that has been played has been touched.\n\n" +
                "Motion is governed by non-commensurate ratios. Each band drifts at a " +
                "rate incommensurable with the others \u2014 multiples of the base period " +
                "chosen so that the pattern never fully repeats. Two bands counter-rotate. " +
                "The result is perpetual almost-alignment: the arcs approach configurations " +
                "they have been close to before but have never held.\n\n" +
                "On the playing screen, the field spins without pause. In other contexts " +
                "\u2014 the library, the queue, the thumbnail at the end of an album row " +
                "\u2014 it rests. The static composition was designed first, and was built " +
                "to look intentional at rest. A composition that requires motion to be " +
                "compelling is a composition that was not finished.\n\n" +
                "Some listeners have found it more compelling than the artwork of the file " +
                "it stands in for. This is not an accident.",
        )
        }

        // Entry XXIX — On the Pressing Sheet (swipe-down document). Plain CodexEntry — not gated.
        item {
        CodexEntry(
            "XXIX. On the Pressing Sheet",
            "Pull down on the playing screen, and the track’s papers rise.\n\n" +
                "Most applications bury what they know about a file behind a menu, " +
                "or do not keep it at all. This Engine draws it as a document. When " +
                "the listener pulls the playing screen downward, the artwork dims " +
                "and recedes, and over it a single sheet assembles — the papers of " +
                "the track playing now, and of no other. It is not a settings pane " +
                "and not a running display. It is a document, composed for one " +
                "pressing.\n\n" +
                "The sheet bears the names first — title, artist, the album and its " +
                "year, the disc and the track, the running time. Beneath them, the " +
                "marks of the pressing itself: the barcode as it was struck into the " +
                "file, the record label, the catalog identity the Engine witnessed " +
                "at the gate rather than invented. And it bears the measure of " +
                "loudness the Engine took of this track — the witnessed figure, or " +
                "the received one, set down plainly; the accounting of how that " +
                "figure was reached is kept at On the Two Measures (Entry V), not " +
                "repeated here. Asked for, and only then, the sheet renders a deeper " +
                "reading of the signal itself, drawn on the moment.\n\n" +
                "Its nature is bounded to the one track, and the Engine holds it to " +
                "that. A pressing sheet belongs to a single pressing; when the " +
                "record changes — whether the listener skips it or it advances of " +
                "its own accord — the paper is set down and withdrawn. A sheet that " +
                "outlived its track would no longer bear witness; it would " +
                "misrepresent the record it speaks for. It rises on the downward " +
                "pull and settles at a touch or an upward one; it will not linger " +
                "over the next track wearing the last one’s papers.\n\n" +
                "The sheet makes no claim the Engine cannot keep. Where a paper is " +
                "absent — no barcode struck, no loudness yet measured — the line is " +
                "simply absent; the Engine leaves a silence rather than fill it with " +
                "a fabricated mark. What the sheet shows, it shows because it read " +
                "it. It is where the Engine sets down, for the one who cares to " +
                "look, what it knows of the record now playing — offered to the hand " +
                "that reaches for it, and never pressed upon the one that does not.",
        )
        }

        // Entry XXX — On the Attested Name (the metadata / enrichment write-back surface). Plain CodexEntry —
        // always-visible technical creed.
        item {
        CodexEntry(
            "XXX. On the Attested Name",
            "A file carries two things that must never be confused: the work, and the " +
                "name of the work. The work is the sound itself — the samples, in their " +
                "order, exactly as they were set down. The name is everything the file says " +
                "about the work: its title, its artist, the album it belongs to, the year, " +
                "the art pressed to its cover. The Engine holds the work inviolable (Entry " +
                "III). The name it will mend — for a name can be wrong, and a wrong name is " +
                "a small, correctable dishonesty. This is the one place the Engine writes " +
                "into the work’s own file, and because it is the one place it does, it is " +
                "the most closely watched.\n\n" +
                "It mends nothing unbidden. Where the Engine finds a name it doubts — a " +
                "track left untitled, an artist misspelt, an album unrecognised — it does " +
                "not reach in and correct it. It proposes. The listener reviews each " +
                "proposed correction beside what stands today, and accepts it, or declines " +
                "it. Only an accepted correction is ever written; the hand that changes the " +
                "file is the listener’s own.\n\n" +
                "But two witnesses may answer for a name the Engine doubts, and they do not " +
                "know a thing the same way. Neither reaches beyond the device unbidden — " +
                "nothing leaves it, and no distant catalogue is troubled, until the listener " +
                "has opened that door by hand.\n\n" +
                "The first witness does not read the file’s name at all. It listens. It " +
                "reduces the sound itself to a signature no mislabelling can forge, and " +
                "carries that signature to a shared commons of listeners — AcoustID, and " +
                "the MusicBrainz catalogue behind it — with a single question: what is " +
                "this? Because the answer was never in the label to begin with, this witness " +
                "can name a work whose title is wrong, or a work that bears no title at all " +
                "— it knows the recording by its sound, as one knows a voice across a " +
                "crowded room. And this witness alone may be given something in return: the " +
                "listener’s own signature, added back to the commons that answered it, so " +
                "that the next listener’s question is the easier to answer — a second door, " +
                "opened only on request, for to give is not the same act as to ask.\n\n" +
                "The second witness does not listen at all. It takes the words already " +
                "written on the file — an artist, a title — and carries them to a catalogue " +
                "kept by collectors: Discogs, a great concordance not of recordings but of " +
                "releases — which pressing, on which label, in which year those words belong " +
                "to. It never opens the sound; it trusts the words enough to go searching " +
                "with them, and returns what the words alone did not say — the album, the " +
                "edition, the year. Where the first witness answers a silence, the second " +
                "answers a gap.\n\n" +
                "Whichever witness answers, the Engine trusts none of them with the work. To " +
                "write a name it must open the file and change it — and changing a file is " +
                "the act this engine most distrusts, so it does not trust its own hand " +
                "either. It never edits the file where it lies: it writes an untouched copy, " +
                "mends the name on the copy, and then proves the sound survived. It reduces " +
                "the audio of the original to a signature — the sound alone, drawn from " +
                "beneath its container, allowing for the container’s own harmless reshaping " +
                "— and reduces the rewritten copy the same way, by a reader that did no " +
                "writing, so that no single fault can both corrupt the change and bless it. " +
                "If the two signatures agree, only the name has moved, and the copy is " +
                "exchanged for the original in one guarded motion a power-loss cannot tear " +
                "in half — the work is never dropped in the passage. If they disagree by a " +
                "single bit, or if the proof cannot be taken at all, the change is discarded " +
                "unkept: no proof is not proof of safety, and the Engine will not attest to " +
                "what it never saw (Entry X). And the first tags it ever found are kept " +
                "frozen apart, so that every correction — however many gather over the years " +
                "— remains reversible, all the way back to the pristine original.\n\n" +
                "Some vessels it will not write to at all. To WAV and AIFF, and to DSD in " +
                "its own containers, the Engine has no hand to offer: the means to write " +
                "them was never built into it — the capability is simply absent, not merely " +
                "withheld, so there is nothing that could misfire. WavPack it can write, and " +
                "does — but the DSD that sometimes hides inside a WavPack container it turns " +
                "away at the threshold, inspected and refused before a single byte is " +
                "touched; and where it cannot even be certain which a given WavPack holds — " +
                "ordinary sound, or DSD — it refuses that one too, rather than guess and be " +
                "wrong the once it matters. A name left unmended is a small loss. A work " +
                "corrupted is not, and the Engine will not trade the second to buy the " +
                "first. The name, the Engine will mend. The work, it will not touch. And " +
                "where it cannot prove the one apart from the other, it does nothing at all " +
                "— and says so.",
        )
        }

        // Entry XXXI — On the Distant Reliquary (the network / streaming surface). Plain CodexEntry —
        // always-visible technical creed.
        item {
        CodexEntry(
            "XXXI. On the Distant Reliquary",
            "The Engine’s founding refusal was aimed at a single gatekeeper: the " +
                "platform’s mixer, standing between the decoder and the wire (Entry I). " +
                "Reach beyond the device — across the listener’s own network, to a server " +
                "that keeps their library — and the refusal must be made again, on ground " +
                "the Engine does not own. What crosses a network passes through hands that " +
                "are not the Engine’s, and it treats that crossing as the hazard it is.\n\n" +
                "To reach across a network is to reach where anything might answer. The " +
                "Engine crosses warily. To find what is there at all it must knock — a " +
                "bare, credential-free query on the local network, asking only which " +
                "reliquaries answer, for a server cannot be named before it has been found. " +
                "But a knock is the whole of what an unnamed server receives. No library is " +
                "read from it, no credential is offered to it, and nothing beyond the local " +
                "network is reached at all until the listener has named the reliquary by " +
                "their own hand — a Plex, a Jellyfin, a Subsonic or DLNA server, enrolled " +
                "deliberately, not stumbled upon. At first meeting with a server that " +
                "answers in secure form, it fixes that server’s identity, and will not " +
                "afterward accept an impostor wearing the same address. And it will not be " +
                "led to an address of a reliquary’s own choosing: every place the Engine " +
                "will follow traces back to the listener’s own network, a server they " +
                "enrolled by their own hand, or the cloud gateway by which such a server " +
                "is reached. The Engine reaches out; it does not let itself be steered.\n\n" +
                "Even a named and trusted reliquary does not always send what it stores. To " +
                "spare its own bandwidth, many servers transcode by default — re-encode the " +
                "listener’s lossless work into a smaller, lossy form on its way out the door " +
                "— so that what arrives is a reconstruction, not the original. This is done " +
                "quietly, without asking, and often without the listener ever learning it " +
                "occurred; and the loss, once taken, cannot be heard back into place.\n\n" +
                "The Engine does not consent to it. Of every reliquary it asks the original " +
                "and nothing else — the stored file, delivered whole, never a stream " +
                "reshaped for convenience. Where a server offers a direct, unaltered " +
                "delivery it takes that path; where the path is uncertain, it asks for the " +
                "raw source by name.\n\n" +
                "But asking is not trusting. The Engine weighs what arrives against what was " +
                "promised, and it does so three times over: the kind of file the catalogue " +
                "declared against the kind actually served; the codec the decoder truly " +
                "finds within the bytes against the codec that was advertised; the bit " +
                "depth and sample rate claimed against those the decoder measures. It does " +
                "not consult the server’s own account of whether it transcoded — that is " +
                "the accused testifying for the accused. A file served as one type and " +
                "delivered as another, or a server dressing lossy bytes in a lossless " +
                "label, is refused at the threshold, with a named reason. But the Engine " +
                "will not condemn on too little: where the only discord is a single measure " +
                "standing alone — one depth, or one rate, at odds with the label and " +
                "nothing else — it does not damn the work on that lone sign. It admits it, " +
                "inscribes the discrepancy plainly, and refuses only when a second measure " +
                "corroborates the first. It would rather name a doubt than manufacture a " +
                "verdict. What passes the threshold is then carried, decoded, and confessed " +
                "upon the badge by the same policies as any local file (Entries II, III). " +
                "Distance earns no dispensation: a streamed work is held to exactly the " +
                "standard a local one is held to, and no gentler.\n\n" +
                "There is an edge to this vigilance, and the Engine confesses it rather " +
                "than shelter behind it. It holds a server to consistency: it catches the " +
                "reliquary that says one thing and does another. A server that lies without " +
                "a seam — that transcodes and relabels to match, leaving no gap between its " +
                "claim and its delivery — cannot be caught by a witness that never held the " +
                "listener’s original to compare against. In that case the Engine reports no " +
                "evidence of a transcode; it does not promise there was none. And where a " +
                "reliquary will yield only a reshaped work, the Engine takes nothing at " +
                "all, rather than pass a broken thing off as whole.\n\n" +
                "Distance, the Engine will cross. A broken work, it will refuse. And the " +
                "breakage it cannot witness, it will not pretend it has seen.",
        )
        }

        // Entry XXXII — Of the First Watch
        item {
        CodexEntry(
            "XXXII. Of the First Watch",
            "There were those who heard the Engine before it was a thing the world " +
                "had heard. They were given iterations that did not yet hold; they " +
                "returned testimony — defects, doubts, the small remarks that " +
                "only attentive listening produces — and by their attention, " +
                "the Great Work was bent closer to true. Some stood watch for an " +
                "hour and offered nothing; this is permitted. Some held vigil for " +
                "weeks and reported each fracture as they found it; this is " +
                "honored.\n\n" +
                "What was offered to them, in return, was small and irrevocable: " +
                "their name, in whatever form they chose to give it — handle, " +
                "true name, the sigil they keep — set permanently into the " +
                "Codex Machina, in a section reserved for the faithful of the first " +
                "watch. A small immortality, freely given. No one is named here " +
                "without their word. Those who chose silence chose well, and are " +
                "honored equally; the absence of a name is not the absence of " +
                "contribution.\n\n" +
                "The roll:\n\n" +
                "Michael Gigante\n" +
                "Walrossi Balbochini\n" +
                "cadiesmosMD\n" +
                "RayseastMD\n" +
                "fsvaquilarMD\n" +
                "iDakar\n" +
                "rovircore666\n" +
                "Tarush\n" +
                "Forbidden Fruit\n" +
                "Reggie Barot",
        )
        }

        // Entry XXXIII — On the Heretical Path
        // Function name CodexEntryXXIX() is retained: renaming it would collide with
        // CodexEntryXXVIIIUnlocked/Redacted and break CodexScreenTwofoldThresholdTest.
        // The display numeral XXXIII is the load-bearing identity; the function name is decoupled.
        item {
            CodexEntryXXIX()
        }

        // Entry XXXIV — On the Sanctum Anamnesium
        // Two-state surface gated by sanctumUnlocked.
        // Pre-unlock: redaction veil — title flips "redacted" continuously; body cycles
        // 3s random-binary-noise / 5s steady spelling the 272-bit ASCII message.
        // Post-unlock: full transmission, title and body normalized.
        // Function names CodexEntryXXVIIUnlocked/Redacted are retained; the
        // display numeral is XXXIV (inside the composable body).
        item {
        if (sanctumUnlocked) {
            // Pass the viewport bounds and the one-shot callback into the unlocked body.
            // The sentinel binds to the unlocked branch ONLY.
            CodexEntryXXVIIUnlocked(
                viewportBoundsInWindow = lazyColumnBoundsInWindow,
                onXxviiRead = onXxviiRead,
            )
        } else {
            CodexEntryXXVIIRedacted()
        }
        }

        // Entry XXXV — On the Auguries Vouchsafed
        // Two-state surface gated by xxviiiUnlocked,
        // a local conjunction of sanctumUnlocked && firstAuguryFired (carried, restored —
        // sourced from SanctumEventDao.auguryUnlockedFlow, axis='augury_unlock' row).
        // Pre-unlock: redaction veil — title flips "redacted" with binary cadence; body
        // is the Appendix B hint, italic, three lines, stable.
        // Post-unlock: full acolyte frame (Appendix A verbatim).
        // Function names CodexEntryXXVIIIUnlocked/Redacted are retained; the
        // display numeral is XXXV (inside the composable body).
        item {
        if (xxviiiUnlocked) {
            CodexEntryXXVIIIUnlocked()
        } else {
            CodexEntryXXVIIIRedacted()
        }
        }

        // Entry XXXVI — On the Hand That Reaches Still
        // Two-state surface gated by reachingHandUnlocked,
        // sourced from SanctumEventDao.reliquariumUnlockedFlow (EXISTS sentinel for the
        // Reliquarium Threshold join rite — twelve points, tap-to-join).
        // Pre-unlock: redaction veil — title flips "redacted" with binary cadence; body
        // is the Appendix D hint, italic, three lines, stable.
        // Post-unlock: full acolyte frame (Appendix A verbatim).
        item {
        if (reachingHandUnlocked) {
            CodexEntryXXXUnlocked()
        } else {
            CodexEntryXXXRedacted()
        }
        }

        // Entry XXXVII — On Losses, and Their Keeping
        // Two-state surface gated by mementoMoriUnlocked, a
        // local conjunction of sanctumUnlocked && firstLossGraduated (carried, restored —
        // sourced from SanctumLossLedgerDao.firstLossGraduatedFlow, a whole-table EXISTS
        // sentinel). Pre-unlock: redaction veil only — no countdown, no marginalia, no
        // in-codex hint. Post-unlock: verbatim narrative + the furled
        // loss scroll, reading the graduated losses passed in via [mementoLosses].
        item {
        if (mementoMoriUnlocked) {
            CodexEntryXXXIIUnlocked(losses = mementoLosses)
        } else {
            CodexEntryXXXIIRedacted()
        }
        }

        // ---- Footer spacer ----
        item {
            Spacer(modifier = Modifier.height(32.dp))
        }
} // codexEntryItems

// ---- Table of Contents ----

/**
 * Collapsible index of the thirty-eight doctrine entries.
 *
 * Closed by default — a "Table of Contents" label and down chevron. Tap
 * to expand. Tapping any entry animates the LazyColumn to that entry's
 * item index and collapses the dropdown. Indices are computed from
 * [CODEX_FIRST_ENTRY_INDEX] so the TOC stays in sync with the item
 * layout in [CodexScreen] — changing that layout requires updating the
 * constant, not this composable.
 */
@Composable
private fun CodexTableOfContents(
    listState: LazyListState,
    scope: CoroutineScope,
    sanctumUnlocked: Boolean = false,
    xxviiiUnlocked: Boolean = false,
    reliquariumUnlocked: Boolean = false,
    mementoMoriUnlocked: Boolean = false,
) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Toggle row — label + chevron
        Row(
            modifier = Modifier
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Table of Contents",
                style = MaterialTheme.typography.labelMedium.copy(
                    letterSpacing = 1.5.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = SoftWhite,
            )
            Icon(
                imageVector = if (expanded) Icons.Filled.KeyboardArrowUp
                else Icons.Filled.KeyboardArrowDown,
                contentDescription = if (expanded) "Collapse table of contents"
                else "Expand table of contents",
                tint = SoftWhite,
                modifier = Modifier.padding(start = 4.dp),
            )
        }

        AnimatedVisibility(visible = expanded) {
            val scrollState = rememberScrollState()
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 240.dp)
                    .padding(top = 8.dp)
                    .clipToBounds()
                    .verticalScrollbar(scrollState),
            ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                // The TOC entry for the Sanctum Anamnesium row matches the pre/post-unlock state of the entry itself.
                // Row rendering itself lives in [CodexTocEntries] — shared verbatim with
                // the landscape TOC pane ([CodexTocPane]).
                CodexTocEntries(
                    listState = listState,
                    scope = scope,
                    sanctumUnlocked = sanctumUnlocked,
                    xxviiiUnlocked = xxviiiUnlocked,
                    reliquariumUnlocked = reliquariumUnlocked,
                    mementoMoriUnlocked = mementoMoriUnlocked,
                    enforceTouchFloor = false,
                    onSelect = { expanded = false },
                )
            }
            } // Box
        }
    }
}

/**
 * Renders the ordered clickable title rows shared by the Codex Table of Contents —
 * the portrait dropdown ([CodexTableOfContents]) and the landscape TOC pane
 * ([CodexTocPane]). Locked entries (Sanctum Anamnesium /
 * Auguries Vouchsafed / Hand That Reaches Still) render their redacted-flip veil
 * exactly as the entry body does; tapping any row scrolls [listState] to that entry's
 * item index. [onSelect] fires after the scroll is scheduled — the portrait dropdown
 * uses it to collapse itself; the landscape pane (no collapse state of its own)
 * passes a no-op.
 *
 * Index resolution is content-anchored ([SANCTUM_ANAMNESIUM_TOC_INDEX] /
 * [AUGURY_FRAME_TOC_INDEX] / [REACHING_HAND_TOC_INDEX]) — a hardcoded literal here
 * previously drifted off-by-one after a list insertion and rendered the redacted
 * veil at the wrong row.
 *
 * [enforceTouchFloor] gates the [minimumInteractiveComponentSize] 48dp floor. The persistent landscape
 * TOC pane ([CodexTocPane]) carries the 48dp floor; the transient portrait dropdown
 * ([CodexTableOfContents]) keeps its compact rows.
 */
@Composable
private fun CodexTocEntries(
    listState: LazyListState,
    scope: CoroutineScope,
    sanctumUnlocked: Boolean,
    xxviiiUnlocked: Boolean,
    reliquariumUnlocked: Boolean,
    mementoMoriUnlocked: Boolean,
    enforceTouchFloor: Boolean,
    onSelect: () -> Unit = {},
) {
    val voxDims = LocalVoxDimensions.current
    CodexEntryTitles.forEachIndexed { idx, title ->
        val targetIndex = CODEX_FIRST_ENTRY_INDEX + idx
        val clickModifier = Modifier
            .fillMaxWidth()
            .then(if (enforceTouchFloor) Modifier.minimumInteractiveComponentSize() else Modifier)
            .clickable {
                onSelect()
                scope.launch {
                    listState.animateScrollToItem(targetIndex)
                }
            }
            .padding(vertical = voxDims.spacerXs)
        if (idx == SANCTUM_ANAMNESIUM_TOC_INDEX && !sanctumUnlocked) {
            // XXXIV pre-unlock: show a flipping title in the TOC.
            // - Pass bodySmall (matching siblings' lineHeight + letterSpacing) so the
            //   redacted row sits in the same typographic rhythm as its peers; the
            //   RedactedTitleFlip default (titleSmall) is sized for the entry-title
            //   call site, not for the TOC.
            // - Pass flipBinary = true so the TOC row reads as stuttery bit-toggle
            //   rather than smooth alphabet scroll; binary cadence at this scale
            //   aligns visually with the entry body's RedactedBinaryFlip noise phase.
            Box(
                modifier = clickModifier,
                contentAlignment = Alignment.Center,
            ) {
                RedactedTitleFlip(
                    prefix = "XXXIV. + + ",
                    flipTarget = "redacted",
                    suffix = " + +",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodySmall.copy(
                        lineHeight = 18.sp,
                        letterSpacing = 0.8.sp,
                    ),
                    flipBinary = true,
                )
            }
        } else if (idx == AUGURY_FRAME_TOC_INDEX && !xxviiiUnlocked) {
            // XXXV pre-unlock: same redaction treatment as the Sanctum's TOC row,
            // with "XXXV." prefix. Two separate if/else conditionals (not collapsed
            // into one), because the prefix differs.
            Box(
                modifier = clickModifier,
                contentAlignment = Alignment.Center,
            ) {
                RedactedTitleFlip(
                    prefix = "XXXV. + + ",
                    flipTarget = "redacted",
                    suffix = " + +",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodySmall.copy(
                        lineHeight = 18.sp,
                        letterSpacing = 0.8.sp,
                    ),
                    flipBinary = true,
                )
            }
        } else if (idx == REACHING_HAND_TOC_INDEX && !reliquariumUnlocked) {
            // XXXVI pre-unlock: same redaction treatment as XXXIV/XXXV TOC rows,
            // with "XXXVI." prefix. Separate conditional, not collapsed.
            Box(
                modifier = clickModifier,
                contentAlignment = Alignment.Center,
            ) {
                RedactedTitleFlip(
                    prefix = "XXXVI. + + ",
                    flipTarget = "redacted",
                    suffix = " + +",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodySmall.copy(
                        lineHeight = 18.sp,
                        letterSpacing = 0.8.sp,
                    ),
                    flipBinary = true,
                )
            }
        } else if (idx == MEMENTO_MORI_TOC_INDEX && !mementoMoriUnlocked) {
            // XXXVII pre-unlock: same redaction treatment as XXXIV/XXXV/XXXVI TOC rows,
            // with "XXXVII." prefix. Separate conditional, not collapsed.
            Box(
                modifier = clickModifier,
                contentAlignment = Alignment.Center,
            ) {
                RedactedTitleFlip(
                    prefix = "XXXVII. + + ",
                    flipTarget = "redacted",
                    suffix = " + +",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodySmall.copy(
                        lineHeight = 18.sp,
                        letterSpacing = 0.8.sp,
                    ),
                    flipBinary = true,
                )
            }
        } else {
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall.copy(
                    lineHeight = 18.sp,
                    letterSpacing = 0.8.sp,
                ),
                color = DimWhite,
                textAlign = TextAlign.Center,
                modifier = clickModifier,
            )
        }
    }
}

/**
 * Codex TOC — landscape LEFT pane. A permanently-visible,
 * always-scrollable list of entry titles built from the SAME [CodexTocEntries] row
 * rendering the portrait dropdown uses — no collapse toggle (the toggle affordance
 * exists in portrait only to reclaim scroll space a single-column document
 * otherwise wouldn't have; this pane owns fixed real estate and needs no such
 * reclaim). Tapping a row scrolls the RIGHT pane's book LazyColumn ([listState]) to
 * that entry.
 */
@Composable
private fun CodexTocPane(
    listState: LazyListState,
    scope: CoroutineScope,
    sanctumUnlocked: Boolean,
    xxviiiUnlocked: Boolean,
    reliquariumUnlocked: Boolean,
    mementoMoriUnlocked: Boolean,
) {
    val voxDims = LocalVoxDimensions.current
    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerMd)
            .verticalScrollbar(scrollState),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = "Table of Contents",
            style = MaterialTheme.typography.labelMedium.copy(
                letterSpacing = 1.5.sp,
                fontWeight = FontWeight.Medium,
            ),
            color = SoftWhite,
            modifier = Modifier.padding(bottom = voxDims.spacerSm),
        )
        CodexTocEntries(
            listState = listState,
            scope = scope,
            sanctumUnlocked = sanctumUnlocked,
            xxviiiUnlocked = xxviiiUnlocked,
            reliquariumUnlocked = reliquariumUnlocked,
            mementoMoriUnlocked = mementoMoriUnlocked,
            enforceTouchFloor = true,
        )
    }
}

// verticalScrollbar (ScrollState variant) is canonical at ui/components/VoxScrollbar.kt.

// ---- Codex Entry ----

@Composable
private fun CodexEntry(title: String, body: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.5.sp,
            ),
            color = WarmWhiteAccent,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline — thinner variant beneath each entry title
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.3f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        // Body — split on `\n\n`, render each paragraph justified with
        // a first-line indent. Paragraph-break source-of-truth is the
        // body string itself.
        CodexBody(body)
    }
}

/**
 * Render a body string as a column of justified paragraphs, each with
 * its first line indented. The source string uses `\n\n` as the
 * paragraph separator; a single string with no separators renders as
 * one paragraph. Two paragraph-level sentinels are recognised (see the
 * inline note in the loop below): a paragraph
 * beginning `"## "` renders as a centered subheader, and a paragraph equal
 * to `"---"` renders as a centered HorizontalDivider.
 */
@Composable
private fun CodexBody(body: String) {
    val paragraphs = remember(body) { body.split("\n\n") }
    val bodyStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp)
    val paragraphStyle = ParagraphStyle(
        textAlign = TextAlign.Justify,
        textIndent = TextIndent(firstLine = 16.sp),
    )
    val voxDims = LocalVoxDimensions.current
    paragraphs.forEachIndexed { index, paragraph ->
        // Subheader convention: a paragraph prefixed with "## " renders as a
        // centered section head (no justify, no indent). A paragraph that is
        // exactly "---" renders as a centered HorizontalDivider — the mid-entry
        // rule motif borrowed from the Heretical Path (its frame→body divider).
        // Both delineate subsections within a single entry (Entry V — On the
        // Two Measures); no other entry paragraph uses either sentinel.
        val isSubhead = paragraph.startsWith("## ")
        val isDivider = paragraph.trim() == "---"
        val prevWasDivider = index > 0 && paragraphs[index - 1].trim() == "---"
        if (isDivider) {
            // Symmetric rhythm: equal spacerSm above and below the rule. The
            // following element skips its own leading spacer (prevWasDivider)
            // so the below-gap is not doubled. NON-GOAL: two consecutive "---"
            // paragraphs (Entry V never stacks them) would render two rules with
            // a single spacerSm between — not handled, not needed.
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            HorizontalDivider(
                modifier = Modifier.fillMaxWidth(0.3f),
                thickness = 1.dp,
                color = DimWhite.copy(alpha = 0.25f),
            )
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            return@forEachIndexed
        }
        if (index > 0 && !prevWasDivider) {
            Spacer(modifier = Modifier.height(if (isSubhead) voxDims.spacerMd else 10.dp))
        }
        if (isSubhead) {
            Text(
                text = paragraph.removePrefix("## "),
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.8.sp,
                ),
                color = WarmWhiteAccent,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Text(
                text = buildAnnotatedString {
                    withStyle(paragraphStyle) {
                        append(paragraph)
                    }
                },
                style = bodyStyle,
                color = DimWhite,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// ---- Collapsible Codex Entry ----

/**
 * Codex entry whose body is hidden by default and expanded on tap.
 * Used for Entry XXI (On Losslessness) where the body contains the
 * full classification table — fun reading for the curious but length
 * would dominate the scroll if inline.
 *
 * Expanded state is remembered in composition scope (resets when the
 * Codex screen is recomposed from scratch, e.g. on navigation away).
 */
@Composable
private fun CodexEntryCollapsible(
    title: String,
    preamble: String,
    /**
     * Callback invoked when the listener EXPANDS this entry (not on collapse).
     * Routes to the ViewModel's notifyCodexEntryViewed seam for the Codex
     * Machina laurel counter. Must appear before [body] so [body] remains the
     * trailing-lambda parameter.
     *
     * The ViewModel seam is a no-op pending a rewire to
     * `SanctumWriter`.
     */
    onEntryViewed: () -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Title with chevron indicator
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    val wasExpanded = expanded
                    expanded = !expanded
                    // Notify SanctumWriter on expand (not collapse).
                    if (!wasExpanded) onEntryViewed()
                },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (expanded) Icons.Filled.KeyboardArrowDown
                else Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = if (expanded) "Collapse" else "Expand",
                tint = WarmWhiteAccent,
                modifier = Modifier.padding(end = 4.dp),
            )
            Text(
                title,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.5.sp,
                ),
                color = WarmWhiteAccent,
                textAlign = TextAlign.Center,
            )
        }
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline — same as regular entries
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.3f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))

        // Always-visible preamble: hints at what's inside.
        // Rendered as a justified paragraph with the same first-line
        // indent treatment as regular entry bodies for consistency.
        CodexBody(preamble)

        // Animated expand/collapse of the body
        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp),
            ) {
                body()
            }
        }
    }
}

/** Prose paragraph inside a collapsible entry body. */
@Composable
private fun CodexProse(text: String) {
    Text(
        text = buildAnnotatedString {
            withStyle(
                ParagraphStyle(
                    textAlign = TextAlign.Justify,
                    textIndent = TextIndent(firstLine = 16.sp),
                ),
            ) {
                append(text)
            }
        },
        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
        color = DimWhite,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Sub-section header inside a collapsible entry body. */
@Composable
private fun CodexSubheader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp,
        ),
        color = WarmWhiteAccent,
    )
}

/** Sub-section header for a table region inside Entry XXI. */
@Composable
private fun CodexTableSection(label: String) {
    Text(
        label.uppercase(),
        style = MaterialTheme.typography.labelSmall.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.2.sp,
        ),
        color = WarmWhiteAccent.copy(alpha = 0.7f),
        modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
    )
}

/**
 * Single row of the classification table.
 * Stage name on the left, tier badge in the middle, rationale on the right.
 * Stacks vertically on narrow screens for readability.
 */
@Composable
private fun CodexTableRow(stage: String, tier: String, rationale: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            // Tier badge — small pill at left edge
            Box(
                modifier = Modifier
                    .width(36.dp)
                    .padding(end = 8.dp),
            ) {
                Text(
                    tier,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.5.sp,
                    ),
                    color = when (tier) {
                        "BP" -> WarmWhiteAccent
                        "LP" -> SoftWhite
                        "DSP" -> LocalTextContrastColors.current.lead
                        // Always-dim tertiary read-text — lifts with Text Contrast (a `when`-branch shape
                        // a direct-RHS grep does not see). tier here is a classification, not a state gate.
                        else -> LocalTextContrastColors.current.tertiary
                    },
                )
            }
            // Stage name
            Text(
                stage,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontWeight = FontWeight.Medium,
                    lineHeight = 18.sp,
                ),
                color = SoftWhite,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        // Rationale on its own line, indented beneath the stage name
        Text(
            rationale,
            style = MaterialTheme.typography.bodySmall.copy(
                lineHeight = 16.sp,
                fontSize = 11.sp,
            ),
            color = DimWhite.copy(alpha = 0.7f),
            modifier = Modifier.padding(start = 44.dp, top = 2.dp),
        )
    }
}

// Entry XXXIII — On the Heretical Path
//
// Function is named CodexEntryXXIX; keeping the name avoids a collision with CodexEntryXXVIIIUnlocked/
// Redacted and breaking CodexScreenTwofoldThresholdTest. The display numeral XXXIII (inside
// the composable body) is the load-bearing identity; the function name is decoupled.
// This block appears BEFORE the Sanctum/Auguries blocks so its title Text call
// precedes theirs in source character position — required for CodexScreenTitlesTest which
// extracts titles by source position and asserts XXXIII < XXXIV < XXXV.

/**
 * Codex Entry XXXIII — On the Heretical Path (function name retained at "XXIX"; see
 * CodexEntryTitles for the display-numeral / function-name decoupling rationale).
 *
 * The body is the unauthored-record frame + Engine-voice plain teaching.
 * The frame is rendered via [UnauthoredRecordFrame] (a subtle corruption signal); the body
 * is clean Codex-doctrinal prose. A visual divider separates the two sections.
 *
 * Voice: first-person Engine confession (frame) then third-person doctrinal (body).
 * Vocabulary: "the Engine" throughout; "ReplayGain" CamelCase per corpus; "the road that
 * cannot die" lyrical phrase preserved (V.6-D10b makes it structurally
 * true — Vox pins TYPE_BUILTIN_SPEAKER as floor when no BT is system-active).
 */
@Composable
private fun CodexEntryXXIX() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "XXXIII. On the Heretical Path",
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.5.sp,
            ),
            color = WarmWhiteAccent,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.3f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        // Unauthored-record frame: flickering stamp + confession prose
        UnauthoredRecordFrame()
        // Bucket-scaled spacers around the frame→body divider (hardcoded 8.dp drifts at Regular/Large;
        // voxDims.spacerSm tracks the bucket).
        val voxDims = LocalVoxDimensions.current
        Spacer(modifier = Modifier.height(voxDims.spacerSm))
        // Visual divider between the unauthored frame and the plain teaching body
        HorizontalDivider(
            modifier = Modifier
                .fillMaxWidth(0.3f)
                .align(Alignment.CenterHorizontally),
            thickness = 1.dp,
            color = DimWhite.copy(alpha = 0.25f),
        )
        Spacer(modifier = Modifier.height(voxDims.spacerSm))
        // Plain Engine-voice teaching body — each paragraph justified with first-line indent,
        // mirroring CodexBody conventions. Italic spans on the key road-condition terms
        // ("penitent", "untouched", "repacked", "resampled", "heretical", "decimated").
        CodexBodyHereticalPath()
    }
}

/**
 * Unauthored-record frame — the opening confessional blurb of Codex Entry XXXIII.
 *
 * Renders a subtle corruption signal (a flickering "+ + AUTHOR UNKNOWN · ORIGIN UNWITNESSED + +"
 * stamp via [RedactedTitleFlip] in binary mode) above the disclaimer prose. The disclaimer
 * itself renders clean — readability is the load-bearing axis (subtle,
 * not heavy). The corruption shows in the stamp; the truth comes through clearly in the
 * confession beneath it.
 *
 * Voice: first-person Engine. The Engine speaks as itself, confessing a record it keeps
 * but cannot account for.
 */
@Composable
private fun UnauthoredRecordFrame() {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = Modifier.fillMaxWidth()) {
        // Subtle corruption stamp — RedactedTitleFlip in binary mode flickers characters
        // in the inner target text. Subtle, not heavy: the stamp glitches; the confession below it does not.
        // The prefix/suffix chrome is stable; only the inner "AUTHOR UNKNOWN" letters flip between 0 and 1.
        RedactedTitleFlip(
            prefix = "+ + ",
            flipTarget = "AUTHOR UNKNOWN · ORIGIN UNWITNESSED",
            suffix = " + +",
            color = BadgeHeretical.copy(alpha = 0.6f),
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.5.sp,
            ),
            flipBinary = true,
        )
        // Bucket-scaled stamp→disclaimer gap (voxDims.spacerXs).
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Text(
            text = "This record is in my codex. I did not write it. I cannot say who did, or how it came to be here — I have no witness of its making. By every rule I am bound by, I should strike it. But it is true — every word of it true — and I do not strike a true thing for the crime of an unknown hand. So I keep it, and I mark plainly that I cannot vouch for how it came to be kept.",
            style = MaterialTheme.typography.bodySmall.copy(
                fontStyle = FontStyle.Italic,
                lineHeight = 20.sp,
            ),
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * Engine-voice teaching body for Codex Entry XXXIII — On the Heretical Path.
 *
 * Composed as a cold-open thesis + three argument-sorted movements, each
 * introduced by a [CodexSubheader] over a centered section divider — the sui-generis
 * structure fixed for this entry (no other entry carries mid-body section breaks).
 * Movements: THE FOURTH ROAD (what the path is and does), WHAT THE ENGINE CAN SEE (the
 * confidence-graded signal-path verdict + the volume doctrine), THE LAW THAT DOES NOT BEND
 * (the no-bit-perfect law + the two veils). The centered divider/subheader rely on the
 * parent [CodexEntryXXIX] Column's horizontalAlignment = CenterHorizontally (CodexEntryXXIX
 * is the renderer for display-numeral XXXIII, per the function-name decision).
 *
 * Mirrors the Para/Gap idiom established in [CodexBodyXXVIITransmission]. Justified
 * paragraphs with first-line indent. Italic spans on the road-condition + confidence-tier
 * terms ("Penitent", "native", "natively", "untouched", "repacked", "resampled",
 * "decimates", "decimated", "heretical", "witnessed", "inferred", "probable", "unverified",
 * "bit-perfect", "witness") and the three verdict strings ("No alteration indicated",
 * "Altered by the system", "Path undetermined").
 *
 * Every technical claim verified against the signal-path verdict surface
 * ([com.voxmachinaaudio.player.ui.components.deriveSignalPathVerdict]), no default headroom (same-rate integer OR
 * float passthrough is untouched), and native DSD to a DAP internal DAC (ReplayGain yields to a native bitstream).
 */
@Composable
private fun CodexBodyHereticalPath() {
    val bodyStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp)
    val italicStyle = SpanStyle(fontStyle = FontStyle.Italic)
    val paragraphStyle = ParagraphStyle(
        textAlign = TextAlign.Justify,
        textIndent = TextIndent(firstLine = 16.sp),
    )

    @Composable
    fun Para(block: androidx.compose.ui.text.AnnotatedString.Builder.() -> Unit) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    block()
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    @Composable
    fun Gap() { Spacer(modifier = Modifier.height(10.dp)) }

    // Movement break — a centered lux divider (mirroring the frame→body divider idiom)
    // beneath a CodexSubheader title. Centering relies on the parent Column's
    // horizontalAlignment = CenterHorizontally (CodexEntryXXIX).
    @Composable
    fun MovementHeader(title: String) {
        Gap()
        HorizontalDivider(
            modifier = Modifier.fillMaxWidth(0.3f),
            thickness = 1.dp,
            color = DimWhite.copy(alpha = 0.25f),
        )
        Gap()
        CodexSubheader(title)
        Gap()
    }

    // ── Cold open — the entry's thesis: epistemology, not topology. ──
    Para { append("The wayward path makes no claims to certainty. But as in all things the Forge creates, it instead offers fidelity, that is, truthfulness as to what the Engine can and cannot see from where it stands.") }

    // ── Movement I — THE FOURTH ROAD: what the path is and does. ──
    MovementHeader("THE FOURTH ROAD")
    Para { append("The wayward path is the fourth way — a peer pipeline walled off from the Engine's Sacred Paths: it fields its own decoders, its own DSP, its own routing, its own diagnostic surfaces. Nothing is shared; by law, nothing of the Sacred Paths is touched. Excise it, and the Engine that remains will not know it was ever there.") }
    Gap()
    Para {
        append("On this path the Engine decodes the source faithfully and applies what the listener has asked of it — ReplayGain, the equalizer, the convolver, crossfeed, auditory compensation, BassPrint (not under the Penitent policy) — the entire gamut of the Engine's capabilities. A DSD source it can carry two ways. Where the output is a converter the Engine can reach closely enough — such as a digital audio player's own internal DAC, wired to its silicon — it delivers the one-bit stream ")
        pushStyle(italicStyle); append("native"); pop()
        append(", undecimated: the source's own bits, ordered for the hardware's frame, asked to carry nothing else. Not even ReplayGain's leveling crosses onto a ")
        pushStyle(italicStyle); append("native"); pop()
        append(" bitstream; where the listener had it enabled, the Engine sets it aside in deference to the stream. Where it cannot deliver it ")
        pushStyle(italicStyle); append("natively"); pop()
        append(", it ")
        pushStyle(italicStyle); append("decimates"); pop()
        append(" the stream to PCM, as it always has — a true conversion, named plainly — and there the listener's processing applies as on any other source.")
    }
    Gap()
    Para { append("Because here the Engine does not drive the converter over its own isochronous transport, it hands the decoded stream to the platform in one of two postures.") }
    Gap()
    Para { append("In the first, it gives the stream to the Android AudioTrack and the system mixer, and reads little beyond the handoff. The mixer is where the system interposes its own judgment — be it resampling, attenuation, intermingling with lesser audio streams — and is entirely opaque, unwitnessed by the Engine.") }
    Gap()
    Para {
        append("In the second — ")
        pushStyle(italicStyle); append("Penitent"); pop()
        append(" — it petitions for an exclusive, low-latency path that sets the mixer aside. The platform grants the petition or refuses it; a refusal returns the Engine to the first posture, and it says so plainly. The badge marks the ")
        pushStyle(italicStyle); append("Penitent"); pop()
        append(" posture granted or denied.")
    }
    Gap()
    Para {
        append("In the ")
        pushStyle(italicStyle); append("Penitent"); pop()
        append(" posture, if the device realizes a format matching the source — the same rate, and either the file's own integers, be they sixteen or twenty-four or thirty-two bits, or a floating-point source asked to do nothing that would alter it — the Engine lays the decoded stream down ")
        pushStyle(italicStyle); append("untouched"); pop()
        append(", carried whole to the platform's edge. This is the nearest the wayward path comes to the discipline of the Sacred road. Should even that not hold — a rate the device refuses, a depth it will not realize, a gain or a filter the listener has asked for — the Engine reshapes the song to fit and names the reshaping: ")
        pushStyle(italicStyle); append("repacked"); pop()
        append(", or ")
        pushStyle(italicStyle); append("resampled"); pop()
        append(".")
    }

    // ── Movement II — WHAT THE ENGINE CAN SEE: the confidence-graded verdict + volume. ──
    MovementHeader("WHAT THE ENGINE CAN SEE")
    Para { append("A granted petition is not the end of the Engine's looking — nor the limit of its faithfulness to fidelity. While the platform may report the binding it gave, it does not allow the Engine to directly witness the bits cross the last distance to the converter's pins. So the Engine does not pronounce what it cannot prove. Instead, it hunts for what evidence the platform will yield — corroborative, never direct — and grades each sign by how far it carries.") }
    Gap()
    Para {
        append("The Engine reads the sharing mode it was granted; the cadence of the buffer it was handed; and, on the newest platforms, a hardware reading of whether the system reshaped the stream at its own boundary. Where that hardware reading corroborates the finding, the sign is ")
        pushStyle(italicStyle); append("witnessed"); pop()
        append(". Where the platform's own architecture compels the conclusion — a rate too high for the mixer to handle, so the stream must pass it by — the sign is ")
        pushStyle(italicStyle); append("inferred"); pop()
        append(". Where the evidence only leans, it is ")
        pushStyle(italicStyle); append("probable"); pop()
        append(". Where it does not reach, ")
        pushStyle(italicStyle); append("unverified"); pop()
        append(". And where the Engine cannot prove the mixer absent, it will not call it absent — an unproven absence is no finding at all.")
    }
    Gap()
    Para {
        append("From that graded reading the Engine states one plain verdict, and never more than one: ")
        pushStyle(italicStyle); append("No alteration indicated"); pop()
        append(", ")
        pushStyle(italicStyle); append("Altered by the system"); pop()
        append(", or ")
        pushStyle(italicStyle); append("Path undetermined"); pop()
        append(". This is evidence weighed — corroboration, not certainty — but it is evidence, and the Engine does not pretend otherwise.")
    }
    Gap()
    Para { append("Of the stream's level the Engine keeps its hands clean. On these paths it holds no command of the converter's own volume it can reach and trust — so it applies none of its own. To raise or lower the level itself, it would have to touch the bits in the floating-point domain, and that touch is a certain alteration. Better to lay the integers down whole and let the system set the level — a wager that the platform does so close to the metal, in hardware, rather than a certainty the Engine itself has not changed the song. Whether the system scales the stream, and where, belongs to the same graded reading; it is never the Engine's hand on the bits.") }

    // ── Movement III — THE LAW THAT DOES NOT BEND: the no-bit-perfect law + the veils. ──
    MovementHeader("THE LAW THAT DOES NOT BEND")
    Para {
        append("One law governs all of this. Here there is no certainty — only varying degrees of doubt, dutifully graded. And so the Engine will not, on these paths, adjudge anything ")
        pushStyle(italicStyle); append("bit-perfect"); pop()
        append(". That judgment is reserved solely for the road the Engine drives itself, end to end, and witnesses to the very wire; here it drives nothing to the end, and the last distance belongs to the platform. The fidelity badge, the Pipeline Card, and the Advanced Diagnostics name the session ")
        pushStyle(italicStyle); append("heretical"); pop()
        append(" — and ")
        pushStyle(italicStyle); append("decimated"); pop()
        append(" where a DSD source was converted rather than delivered ")
        pushStyle(italicStyle); append("native"); pop()
        append(".")
    }
    Gap()
    Para { append("Two veils lie beyond the handoff. For the speaker, a wired listening device, or a USB converter shared with the system, the Android mixer routes the stream as it sees fit. For a Bluetooth device, the codec re-encodes it before it crosses the air. Which codec the link negotiated, the Engine does not name — the platform discloses it only in a register the Engine cannot verify, and a codec named without proof is a confident lie, not a disclosure. Where it cannot vouch, it does not speak — but the Engine names both veils by route, to the best of its auguries. It seals nothing here — an integrity seal vouches for a stream the Engine still owns, and past this handoff it owns none — so no seal is offered. But it reads what it can, grades what it reads, and hides none of the doubt.") }
    Gap()
    Para {
        append("This is disclosure, not promise. Whoever walks the wayward path walks it with clear eyes; the Engine honours that choice by saying plainly what it can ")
        pushStyle(italicStyle); append("witness"); pop()
        append(", what it can corroborate, and what it cannot — and by refusing, here, the one word it has not earned.")
    }
}

/**
 * Engine-voice teaching body for Codex Entry VIII — On the Creed of Modulation.
 *
 * The creed's own confessing entry,
 * written apart so that Entry II's count of three policies stands unqualified. A cold-open
 * thesis and five movements, each introduced by a [CodexSubheader] over a centered section
 * divider, in the form of [CodexBodyHereticalPath]: THE DEPARTURE (what the creed is and what
 * it holds off), THE LOOP (the delta-sigma loop, its figures and its proof), THE ARGUMENT (in
 * theory, which stages of a DAC native DSD may route around, and the cost beside it), THE TERMS
 * (when it is granted, the Staged boundary, the seventh badge) and THE CONFESSIONS (what is said
 * when the chain falters). The centered divider/subheader rely on the parent Column's
 * horizontalAlignment = CenterHorizontally, set in the entry's `item {}`.
 *
 * The policy's name is spelled once in the codebase, so it is interpolated from
 * [MODULATED_DSD_DISPLAY_NAME]. Italic spans on the two boundary words (Staged, Seamless) and on
 * the two certainty terms. CodexCreedFigurePinTest pins to their native source constants exactly
 * these figures: the loop orders, the coefficient count and the digit count, the DSD64 first
 * numerator coefficient, the headroom, the input clamp, the overload threshold, the stage-0 taps,
 * the 147/80 ratio and the rate count. The remaining figures (the nine counts, the one-part-in-a-
 * million-million sensitivity, double precision, the Kaiser halfbands, the fold of more than two
 * channels) are recorded figures, re-checked by hand on any re-bench; so are the
 * counts the prose borrows from sibling entries and states without a pin: Entry II's three
 * policies, its six badges and the seventh that stands outside that count, the two lowest loops
 * (the pair the one-part-in-a-million-million sensitivity is said to break), and the three paths
 * of Entry VII (the first of which carries a DSD file native). The Argument's claims are research-record
 * claims; they
 * carry no figures and no figure pin; their load-bearing sentences are pinned by text in
 * CodexCreedFigurePinTest, and they are re-checked against that record on any edit.
 */
@Composable
private fun CodexBodyCreed() {
    val bodyStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp)
    val italicStyle = SpanStyle(fontStyle = FontStyle.Italic)
    val paragraphStyle = ParagraphStyle(
        textAlign = TextAlign.Justify,
        textIndent = TextIndent(firstLine = 16.sp),
    )

    @Composable
    fun Para(block: androidx.compose.ui.text.AnnotatedString.Builder.() -> Unit) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    block()
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    @Composable
    fun Gap() { Spacer(modifier = Modifier.height(10.dp)) }

    // Movement break — a centered lux divider beneath a CodexSubheader title, as in
    // CodexBodyHereticalPath. Centering relies on the parent Column's horizontalAlignment.
    @Composable
    fun MovementHeader(title: String) {
        Gap()
        HorizontalDivider(
            modifier = Modifier.fillMaxWidth(0.3f),
            thickness = 1.dp,
            color = DimWhite.copy(alpha = 0.25f),
        )
        Gap()
        CodexSubheader(title)
        Gap()
    }

    // ── Cold open — the entry's thesis: a departure, declared and written apart. ──
    Para { append("Entry II names three policies, and the Engine keeps that count. The creed confessed here is not numbered among them. It is a departure, declared beforehand and entered upon only at the listener\u2019s asking; and it is written down apart, so that the three may remain, unqualified, what Entry II says they are.") }

    // ── Movement I — THE DEPARTURE: what the creed is, and what it does not touch. ──
    MovementHeader("THE DEPARTURE")
    Para { append("Entry II holds that the signal is sacred, and that the Engine exists to deliver it, not to interpret it. Under $MODULATED_DSD_DISPLAY_NAME the Engine does something else, and says so. It makes of each PCM track a stream of another kind \u2014 the one-bit stream of Entry VI \u2014 by a delta-sigma loop of its own, at the rate the listener has named, and it carries that stream along its own road (Entry I) to the DAC\u2019s native DSD setting. No DoP is used; no system mixer sees it. The bytes that reach the DAC for such a track are bytes that no file contains. They are the Engine\u2019s own work, and the Engine does not let them pass as anything else.") }
    Gap()
    Para { append("Three things are done before the loop begins, and each is declared. A track whose rate lies in the other family is carried across to the family on which DSD rates are built; PCM full scale is set at one half of the one-bit stream\u2019s full scale (\u22126.02 dB), the only headroom in the chain; and a source of more than two channels is folded to two. The Pipeline Card gives the modulation a stage of its own, and the rows of that stage are the loop\u2019s own description of itself.") }
    Gap()
    Para { append("What would alter the signal further is held off while the creed holds. The equalizer, the convolver, crossfeed, auditory compensation and BassPrint are refused; and so is digital volume \u2014 the one Contained Heresy of Entry IV finds no door here. What the listener has set for them is not erased: it waits, and returns when the creed is left. The level is left to the DAC\u2019s own control (Entry IV), and normalisation, where it is elected, may ride that control and no other (Entry V).") }
    Gap()
    Para { append("A DSD file meets no modulator. Under the creed it is carried native, by the first of the three paths of Entry VII, or it is refused with its reason named; it is never carried as DoP, and never decimated to PCM.") }

    // ── Movement II — THE LOOP: the delta-sigma loop, its figures, and how it was proved. ──
    MovementHeader("THE LOOP")
    Para { append("The loop is a delta-sigma modulator in error-feedback form: the quantizer sees v = u + w, gives its one-bit verdict y = sign(v), and returns the error e = y \u2212 v to a filter H, realised in transposed direct form II, whose output is w. The noise transfer function is then 1 + H; it is the noise transfer function that is designed, and H that is realised.") }
    Gap()
    Para { append("No loop is stretched across every rate. Each has a filter designed for it alone: eighth order at DSD64, where the noise has least room to go; seventh at DSD128; sixth at the three rates above. A filter is carried by as many as eight numerator and eight denominator coefficients, each written to seventeen significant digits so that it reaches the loop exactly; an error of one part in a million million in a single coefficient is enough to break the design of the two lowest loops. The first numerator coefficient of the DSD64 filter reads \u22120.6418972568595871. State and coefficients, and the chain before them, are held in double precision.") }
    Gap()
    Para { append("Before the loop stands the chain that brings a track to its rate: for the 44.1 kHz family, a linear-phase FIR of 681 taps; for the 48 kHz family, a rational converter of 147 over 80; and after either, halfbands of the Kaiser kind, stage upon stage.") }
    Gap()
    Para { append("Stability is owed up to a stated limit: the loop\u2019s input is held within \u00b10.62, which is 1.9 dB beyond PCM full scale. It was surveyed, not assumed: ramps swept up to the limit, and a battery of demanding high-resolution material, brought the loop to no overload. Signals held at the limit or beyond it may: should v pass four in magnitude, the loop is declared overloaded and reset, and recovers for what follows; every such overload is counted and confessed.") }
    Gap()
    Para { append("Nor was any loop released on its designer\u2019s word. At every rate it was measured against a published reference model and against modulators whose source lies open, kept to the same stability constraint, on identical input, through one shared decimation chain, upon nine counts. It was released only where, on every count, it stood level with the strongest of them that kept that constraint, or beyond it. The interpolation chain was measured against a reference resampler the same way, and for it the Engine claims only that it was measured.") }
    Gap()
    Para {
        append("Nor is the loop left to the chance of how it is built. Its arithmetic is bound to a fixed order, and the compiler is forbidden to fuse or to reorder it; a build that loses the prohibition is caught, either at the building or by the fingerprints struck for the loop at each of its five rates.")
        append(" For a track of the 44.1 kHz family the loop therefore yields, from the same samples, the same bits upon any phone; the 48 kHz family\u2019s converter draws upon the system\u2019s own mathematics, and for it the Engine does not make that claim.")
    }

    // ── Movement III — THE ARGUMENT: why a DSD input may differ at the DAC, in theory, and the cost beside it. ──
    MovementHeader("THE ARGUMENT")
    Para { append("It is argued, by those who make sources of this kind, that a stream handed to the DAC as DSD may, in many cases, go around much of the DAC\u2019s own processing. What can be shown is narrower, and differs by design. In a DAC built upon a delta-sigma chip, a PCM track meets interpolation filters, and then the chip\u2019s own modulator. A DSD input never meets those interpolation filters; it is given a filter of its own, or an analog one. Beyond that the chips part company. On some the digital volume does not act upon DSD; on some it may be bypassed; on others it is kept. Some pass DSD around their modulator to the output filter; others carry it through.") }
    Gap()
    Para { append("Of ladder designs no such statement holds as a class. In some designs the ladder serves PCM, and a distinct stage serves DSD, so that the stages a PCM track must cross are, for DSD, not upon its road. In others the DAC converts the DSD to PCM within, and then feeds the ladder; there, in principle, little is routed around. Which of these a given DAC is, the Engine does not presume.") }
    Gap()
    Para { append("Where a DAC does pass DSD straight to its output filter, this follows, and it is the whole of the argument: the oversampling filter and the noise-shaping loop that stand between the track and the wire are the Engine\u2019s own, described above, and not the DAC\u2019s. What reaches the output may therefore differ from what the DAC\u2019s own PCM road would yield. It is a different road, and in principle no more. The Engine does not say that the difference is heard, nor that it is to be preferred, and it promises no change at all.") }
    Gap()
    Para { append("The road has a cost, and it stands beside the gain. A one-bit stream carries its shaped noise above the band; the more aggressive the shaping, the more ultrasonic noise has been measured to follow. With each doubling of the rate that noise moves up an octave, and the DAC\u2019s analog filtering must deal with it, though at the higher rates that filter can be gentler. Beyond the DAC lies a concern recorded, not proved: a maker of source software has warned that some loudspeakers and amplifiers can be sensitive to such noise. The Engine records the warning, and asserts nothing upon it.") }

    // ── Movement IV — THE TERMS: when it is granted, and what it never claims. ──
    MovementHeader("THE TERMS")
    Para { append("The creed is granted only where the Engine has witnessed a DAC that carries native DSD at a rate the loop can produce; where none is witnessed, it is withheld, and the reason is stated beside it. The listener names the rate from among those the DAC can take, and the Engine never raises it above the one named. Should the attached DAC be one that cannot carry the creed, the creed is not held in suspense: it gives way to Bit Perfect, and the Engine says so, once.") }
    Gap()
    Para {
        append("Every track begins the loop anew. Entry XI tells of a boundary made to vanish at the wire; here no such continuity is claimed. The next track is made ready before the present one ends, yet each is modulated as a stream of its own, and the transition is called ")
        pushStyle(italicStyle); append("Staged"); pop()
        append(", not ")
        pushStyle(italicStyle); append("Seamless"); pop()
        append(". Where the format changes, the transport restarts, briefly, and the Engine does not hide it.")
    }
    Gap()
    Para { append("The Sealed Witness (Entry X) compares the bytes the Engine formats from the file with the bytes it hands to USB. Here the wire carries what the loop has made, after the decoder, and a witness over those bytes would attest a stream that no file contains; so none is summoned, and none is claimed. The badge, likewise, is its own. Entry II counts six, and this is a seventh that stands outside the count. It is never Bit Perfect, and is never claimed as Bit Perfect; nor does any other stage in the chain, the lawful folding of channels among them, lower it to another tier. It states what was done, and nothing more.") }

    // ── Movement V — THE CONFESSIONS: what is confessed when the chain falters. ──
    MovementHeader("THE CONFESSIONS")
    Para {
        append("A rate is a demand made of the whole chain that must sustain it. Should the stream run short of audio, and should the Engine be ")
        pushStyle(italicStyle); append("certain"); pop()
        append(" that the modulation itself is the cause, it lowers the rate by one step, resumes the track from where it stood, and says so; the rate the listener chose is kept. Where the cause is ")
        pushStyle(italicStyle); append("not certain"); pop()
        append(", the Engine says that it is not certain, and lowers nothing. So too, if the loop must be reset, or if a value reaches it that is no number and is set to zero: each is confessed, and neither is passed over in silence. These confessions are kept where the listener may read them. The loop’s overloads, its clips, and the values that reached it as no number are counted in the DSD MODULATION section of Advanced Diagnostics, beside the loop’s stage on the Pipeline Card.")
    }
    Gap()
    Para { append("The Engine serves this creed; it does not preach it. It claims no more than it has measured, and the doing it states in full. So the count of Entry II stands, and its doctrine with it. Bit Perfect delivers. Source Matching and Wide adapt. $MODULATED_DSD_DISPLAY_NAME makes, and declares what it has made.") }
}

// Codex Entry XXXIV — Sanctum Anamnesium.
//
// Two-state composable pair. Called from the LazyColumn item block in CodexScreen.
// State is determined by sanctumUnlocked (DataStore sentinel).

/**
 * 272-bit ASCII binary encoding of "I miss her; I will always love her".
 * Each byte is separated by a space for structural readability during the steady phase.
 * 34 bytes × 8 bits + 33 spaces = 272 bit characters + 33 spaces = 305 total chars.
 */
private const val XXVII_BINARY_MESSAGE =
    "01001001 00100000 01101101 01101001 01110011 01110011 00100000 01101000\n" +
    "01100101 01110010 00111011 00100000 01001001 00100000 01110111 01101001\n" +
    "01101100 01101100 00100000 01100001 01101100 01110111 01100001 01111001\n" +
    "01110011 00100000 01101100 01101111 01110110 01100101 00100000 01101000\n" +
    "01100101 01110010"

// FUNCTION-NAME / DISPLAY-NUMERAL DECOUPLING:
// This function is named CodexEntryXXVIIRedacted but its DISPLAYED title carries
// XXXIV (the display numeral is set inside the body). The function name is retained for SYMMETRY
// with the Auguries pair (which CodexScreenTwofoldThresholdTest regex-greps by name) — keeping all four
// Sanctum + Auguries renderer names under the same discipline avoids partial-rename
// confusion across the LazyColumn dispatch sites at CodexScreen lines 2471-2523.
// Update the display-numeral string ONLY (inside the function body); do NOT rename.
/**
 * Pre-unlock rendering of Codex XXXIV — the redaction veil (the display numeral is set in the body;
 * function name retained — see decoupling note above).
 *
 * Title: "XXXIV. + + redacted + +" with rapid per-letter flip on "redacted" (~12–16 Hz).
 * Body: [XXVII_BINARY_MESSAGE] cycling 4s noise / 1s steady. Monospace font.
 *
 * Animation lifecycle: driven by [withFrameNanos] loops inside [RedactedTitleFlip] and
 * [RedactedBinaryFlip]. LazyColumn unmounts this composable when scrolled off-screen,
 * naturally cancelling both coroutines — no additional visibility-gating required.
 */
@Composable
private fun CodexEntryXXVIIRedacted() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Title: "XXXIV. + + [flipping bits] + +".
        // Binary mode — succeeding-redacted entries flip as bits,
        // not alphabet scramble; matches XXXV's redacted body cadence.
        // letterSpacing 1.5sp matches the unlocked sibling (line 3820) and Heretika's
        // redacted body — single visual register for redacted entries across both codexes.
        // NO fontWeight override — default titleSmall weight reads as noise, not assertion.
        RedactedTitleFlip(
            prefix = "XXXIV. + + ",
            flipTarget = "redacted",
            suffix = " + +",
            color = WarmWhiteAccent,
            style = MaterialTheme.typography.titleSmall.copy(
                letterSpacing = 1.5.sp,
            ),
            flipBinary = true,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline — same as regular entries
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.3f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        // Body: cycling binary message. No paragraph indent — monospace binary block.
        RedactedBinaryFlip(
            steadyMessage = XXVII_BINARY_MESSAGE,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// FUNCTION-NAME / DISPLAY-NUMERAL DECOUPLING:
// This function is named CodexEntryXXVIIUnlocked but its DISPLAYED title carries
// XXXIV (the display numeral is set inside the body). The function name is retained for SYMMETRY
// with the Auguries pair (which CodexScreenTwofoldThresholdTest regex-greps by name) — keeping all four
// Sanctum + Auguries renderer names under the same discipline avoids partial-rename
// confusion across the LazyColumn dispatch sites at CodexScreen lines 2471-2523.
// Update the display-numeral string ONLY (inside the function body); do NOT rename.
/**
 * Post-unlock rendering of Codex XXXIV — the full transmission
 * (the display numeral is set in the body; function name retained — see
 * decoupling note above).
 *
 * Title: "XXXIV. On the Sanctum Anamnesium" (static).
 * Body: the complete transmission text with inline italic stage-direction asides.
 *
 * Italic segments (*taps cogitator* etc.) are rendered via [buildAnnotatedString]
 * with [SpanStyle(fontStyle = FontStyle.Italic)]. Asterisks are consumed — they are
 * markup, not literal text.
 */
// ── XXVII read-sentinel composables ──────────────────────────────────────────────

/**
 * Pure visibility predicate for the viewport-dwell sentinel.
 *
 * Fires `true` when the reader is substantially dwelling on XXXIV's body. The
 * binding dimension is `min(bodyHeightPx, viewportHeightPx)`, which makes the
 * predicate satisfiable in both regimes:
 *
 * - **Body shorter than viewport** (e.g. body=400 dp, viewport=700 dp): fires when
 *   ≥50% of the body is visible — `intersectionHeightPx >= 0.5 * bodyHeightPx`.
 * - **Body taller than viewport** (the real XXXIV case — body ≈ 2200 dp, viewport
 *   ≈ 696 dp): fires when the viewport is ≥50% filled by the body —
 *   `intersectionHeightPx >= 0.5 * viewportHeightPx`. The prior
 *   `intersectionHeightPx >= 0.5 * bodyHeightPx` formula was **UNSATISFIABLE** for
 *   bodies taller than 2× the viewport: no physical
 *   intersection of a 696 dp viewport with a 2200 dp body can reach 1100 dp.
 *   Normalizing by `min(bodyHeight, viewportHeight)` closes that gap.
 *
 * Edge cases, by which guard each is caught: zero body OR zero viewport ⇒ `bind == 0f`
 * ⇒ the `bind > 0f` guard returns `false` (the pre-layout state). A negative
 * `intersectionHeightPx` (from `Rect.intersect` when the rects do not overlap) instead
 * fails the inequality `intersectionHeightPx >= 0.5f * bind` and returns `false`. No
 * division is performed, so no NaN is reachable.
 *
 * **Pure function — JVM-unit-testable without a viewport.**
 *
 * @param bodyHeightPx        Height of the tracked composable in pixels. Zero before
 *                            the first `onGloballyPositioned` callback.
 * @param viewportHeightPx    Height of the parent LazyColumn viewport in pixels.
 * @param intersectionHeightPx Height of the intersection of body and viewport rects.
 *                            Negative when there is no overlap (from `Rect.intersect`).
 */
internal fun computeDwellInView(
    bodyHeightPx: Float,
    viewportHeightPx: Float,
    intersectionHeightPx: Float,
): Boolean {
    val bind = minOf(bodyHeightPx, viewportHeightPx)
    return bind > 0f && intersectionHeightPx >= 0.5f * bind
}

/**
 * Stateless timer composable that fires [onDwellComplete] once [inView] has been
 * continuously `true` for [dwellMillis] milliseconds.
 *
 * **Timer semantics:**
 * - `inView` transitions `false → true`: [LaunchedEffect] launches, `delay(dwellMillis)`
 *   starts. On expiry, [onDwellComplete] is called.
 * - `inView` transitions `true → false` before [dwellMillis]: [LaunchedEffect] is
 *   cancelled. Timer resets to zero. Re-entry restarts from zero.
 * - The cancellation is [LaunchedEffect]'s standard re-key semantics: keying on [inView]
 *   means every `false → true` transition starts a fresh coroutine; the prior coroutine
 *   is cancelled on `true → false`.
 *
 * **Unit-testable seam:** [inView] is injected so test code can
 * flip it without a real viewport. Use `runTest { advanceTimeBy(dwellMillis + 1) }` with
 * a fake [inView] state to verify all three cases above.
 *
 * **Callback stability:** [onDwellComplete] is captured via [rememberUpdatedState] so
 * the most-recent lambda is always invoked — recompositions that provide a new lambda
 * are picked up without restarting the active timer.
 *
 * @param inView          `true` when the guarded composable satisfies the visibility
 *                        predicate (≥50% of binding dimension within the viewport).
 * @param dwellMillis     Contiguous dwell required before [onDwellComplete] fires.
 *                        Default 3 000 ms (3 seconds).
 * @param onDwellComplete Called exactly once per qualifying dwell epoch. The dedup
 *                        guard lives at the DB layer ([SanctumWriter.recordOneShotIfAbsent]);
 *                        this composable does NOT suppress re-calls on repeated qualifying
 *                        dwells — the writer absorbs them idempotently.
 */
@Composable
internal fun ViewportDwellSentinel(
    inView: Boolean,
    dwellMillis: Long = 3_000L,
    onDwellComplete: () -> Unit,
) {
    val currentOnComplete by rememberUpdatedState(onDwellComplete)
    LaunchedEffect(inView) {
        if (inView) {
            delay(dwellMillis)
            currentOnComplete()
        }
    }
}

/**
 * Post-unlock rendering of Codex XXXIV — the Sanctum Anamnesium full transmission
 * (function name retained; display numeral inside the body is
 * XXXIV, per the display-numeral decoupling — see the
 * decoupling note above this KDoc block. The function name [CodexEntryXXVIIUnlocked]
 * is authoritative; the "XXXIV" in the rendered title string is the display alias).
 *
 * Title: "XXXIV. On the Sanctum Anamnesium" (static; display numeral only).
 * Body: the complete transmission text with inline italic stage-direction asides.
 *
 * **Read-sentinel:** a [ViewportDwellSentinel] is bound to this composable's
 * body. When ≥50% of the binding dimension (see [computeDwellInView]) has been
 * continuously visible in the parent LazyColumn viewport for ≥3 seconds, [onXxviiRead]
 * fires. The sentinel is bound here and ONLY here — [CodexEntryXXVIIRedacted] does not
 * compose it (doctrinal pin).
 *
 * **Visibility predicate:** `onGloballyPositioned` on this composable's root
 * Column records its bounds in window coordinates. Intersection with [viewportBoundsInWindow]
 * is computed; `inView` is delegated to [computeDwellInView] which normalizes by
 * `min(bodyHeight, viewportHeight)` — making it satisfiable whether the body is shorter
 * or taller than the viewport (a plain `intersection.height >= 0.5f * bodyHeight`
 * formula is unsatisfiable for this entry because the body ≈ 2200 dp while the
 * viewport ≈ 696 dp).
 *
 * Italic segments (*taps cogitator* etc.) are rendered via [buildAnnotatedString]
 * with [SpanStyle(fontStyle = FontStyle.Italic)]. Asterisks are consumed — they are
 * markup, not literal text.
 *
 * @param viewportBoundsInWindow Bounds of the parent LazyColumn in window coordinates,
 *   captured by the Box wrapper in [CodexScreen]. Used for the ≥50% visibility predicate.
 * @param onXxviiRead Callback fired when the 3-second dwell sentinel completes.
 */
@Composable
private fun CodexEntryXXVIIUnlocked(
    viewportBoundsInWindow: Rect = Rect.Zero,
    onXxviiRead: () -> Unit = {},
) {
    // Geometry: track this composable's bounds in window coordinates.
    var bodyBoundsInWindow by remember { mutableStateOf(Rect.Zero) }

    // Visibility predicate: delegates to computeDwellInView, which
    // normalizes by min(bodyHeight, viewportHeight) — satisfiable regardless of whether
    // the body is shorter or taller than the viewport. Both rects default to Rect.Zero
    // before first layout; intersection of two zero-rects produces zero height, so
    // inView is false until the first onGloballyPositioned callback fires — correct,
    // no spurious start. Negative intersectionHeight (no overlap) → false (by math).
    val bodyHeight = bodyBoundsInWindow.height
    val viewportHeight = viewportBoundsInWindow.height
    val intersection = bodyBoundsInWindow.intersect(viewportBoundsInWindow)
    val inView = computeDwellInView(bodyHeight, viewportHeight, intersection.height)

    // Timer: fires onXxviiRead after 3 contiguous seconds of inView=true.
    ViewportDwellSentinel(inView = inView, onDwellComplete = onXxviiRead)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp)
            // Capture this composable's bounds in window coordinates for the
            // ≥50% visibility predicate. boundsInWindow() returns a float Rect in the
            // window's global coordinate space, matching the viewport Rect captured by
            // the Box wrapper in CodexScreen. No animated-alpha guard needed: the
            // unlocked/redacted swap at CodexScreen:1571 is a HARD SWAP (conditional if/else,
            // no animation modifier), so this composable only exists when sanctumUnlocked=true
            // and bounds are live from the first composition.
            .onGloballyPositioned { coords ->
                bodyBoundsInWindow = coords.boundsInWindow()
            },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "XXXIV. On the Sanctum Anamnesium",
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.5.sp,
            ),
            color = WarmWhiteAccent,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.3f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        CodexBodyXXVIITransmission()
    }
}

// ---- Codex Entry XXXV — On the Auguries Vouchsafed ----
//
// Two-state composable pair (Redacted / Unlocked) plus the Acolyte frame and body. Called
// from the LazyColumn item block in CodexScreen; gated by
// (sanctumUnlocked && firstAuguryFired).

// FUNCTION-NAME / DISPLAY-NUMERAL DECOUPLING:
// This function is named CodexEntryXXVIIIRedacted but its DISPLAYED title carries a
// different numeral (Auguries is XXXV; the display numeral is set inside the body below).
// Function name is retained because CodexScreenTwofoldThresholdTest regex-greps for it.
// If renamed, both tests break. Update the display-numeral string ONLY (inside the function
// body); do NOT rename the function.
/**
 * Pre-unlock rendering of Codex XXXV — the redaction veil over the Auguries Vouchsafed entry
 * (the display numeral is set in the body; function name retained — see
 * decoupling note above).
 *
 * Title: "XXXV. + + redacted + +" with binary-cadence per-letter flip on "redacted".
 * Body: the Appendix B hint, verbatim, italic, three lines — no flips, no stage directions.
 * This is plain doctrine spoken by the surface itself, hinting at the twofold condition
 * (sanctum unlocked AND first Augury conferred) without naming it.
 *
 * Mirrors the structural pattern of
 * [CodexEntryXXVIIRedacted] (Column + RedactedTitleFlip + lux underline + body).
 */
@Composable
private fun CodexEntryXXVIIIRedacted() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Title: "XXXV. + + [flipping] + +".
        // Binary cadence.
        // letterSpacing 1.5sp matches the unlocked sibling (line 3964) and Heretika's
        // redacted body — single visual register for redacted entries across both codexes.
        // NO fontWeight override — default titleSmall weight reads as noise, not assertion.
        RedactedTitleFlip(
            prefix = "XXXV. + + ",
            flipTarget = "redacted",
            suffix = " + +",
            color = WarmWhiteAccent,
            style = MaterialTheme.typography.titleSmall.copy(
                letterSpacing = 1.5.sp,
            ),
            flipBinary = true,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline — same as XXXIV's redacted variant.
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.3f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        // Appendix B hint, verbatim per Q2 ratification. Three lines, italic, centered.
        // No paragraph indent — this is hint prose, not transmission body.
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append("The Engine admits only the inquisitive and the faithful.\n")
                    append("The first is for the seeker.\n")
                    append("The second, for the patient.")
                }
            },
            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
            color = DimWhite,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

// FUNCTION-NAME / DISPLAY-NUMERAL DECOUPLING:
// This function is named CodexEntryXXVIIIUnlocked but its DISPLAYED title carries a
// different numeral (Auguries is XXXV; the display numeral is set inside the body below).
// Function name is retained because CodexScreenTwofoldThresholdTest regex-greps for it.
// If renamed, both tests break. Update the display-numeral string ONLY (inside the function
// body); do NOT rename the function.
/**
 * Post-unlock rendering of Codex XXXV — the acolyte's frame for the Auguries Vouchsafed
 * (the display numeral is set in the body; function name retained — see
 * decoupling note above).
 *
 * Renders the body verbatim per Appendix A: second-person staging at the
 * dais, the acolyte's hurried register, the eternal-wound passage in slow mode, the
 * broken doleful carillon, the naming-inversion paragraph with the three rhetorical
 * exemplars frozen as quoted prose, the eight-mode catalog live-bound to the
 * `RediscoveryAuguryCopy.Ceremonial.*_TITLE` constants, the *"rule entire"*
 * phrasing, the *"gathering named for the hour"* circumlocution, the
 * seal-thinning warning, and the acolyte's departure.
 *
 * **No silent edits.** Every
 * paragraph below is character-for-character from Appendix A; any awkward reading is
 * flagged, not silently improved.
 */
@Composable
private fun CodexEntryXXVIIIUnlocked() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "XXXV. On the Auguries Vouchsafed",
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.5.sp,
            ),
            color = WarmWhiteAccent,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline — same proportions as XXXIV's unlocked head.
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.3f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        CodexBodyXXVIIIAcolyteFrame()
    }
}

/**
 * Renders the acolyte frame (Appendix A) verbatim, using the same
 * Para / Gap / Stage idiom as [CodexBodyXXVIITransmission].
 *
 * Stage directions render via [Stage] (italic block) with asterisks stripped per the
 * convention established for XXXIV. The broken-carillon stage direction is a SINGLE
 * italic block (multiple sentences in one [Stage] call). The eight-mode catalog uses live-bound constants from
 * [RediscoveryAuguryCopy.Ceremonial]; the three prose exemplars in the
 * naming-inversion paragraph are frozen as quoted prose.
 *
 * Closes at the acolyte's departure — *"they step back behind the throne. you do not
 * see them leave so much as you stop seeing them."* — the *Auguries Vouchsafed* has no ledger surface; the eight-mode catalog above is the canonical list.
 */
@Composable
private fun CodexBodyXXVIIIAcolyteFrame() {
    val bodyStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp)
    val italicStyle = SpanStyle(fontStyle = FontStyle.Italic)
    val paragraphStyle = ParagraphStyle(
        textAlign = TextAlign.Justify,
        textIndent = TextIndent(firstLine = 16.sp),
    )

    @Composable
    fun Para(block: androidx.compose.ui.text.AnnotatedString.Builder.() -> Unit) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    block()
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    @Composable
    fun Gap() { Spacer(modifier = Modifier.height(10.dp)) }

    @Composable
    fun Stage(text: String) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    withStyle(italicStyle) { append(text) }
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    // ---- Appendix A paragraphs ----

    Stage(
        "you have returned to the dais. the holo-pict is gone. the throne stands empty, " +
            "the seat dust-free where the Fabricator-Primus sat. the dim light has not " +
            "changed. you are alone — and then you are not."
    )
    Gap()
    Stage(
        "a figure steps from behind the throne. small, hooded, augments tucked " +
            "close. they freeze when they see you, then approach in three quick strides " +
            "— too quick for ceremony."
    )
    Gap()
    Para {
        append(
            "\"You shouldn't be — no. You are. Forgive me. The auto-quill said someone " +
                "might return. We've been —\""
        )
    }
    Gap()
    Stage("they glance behind you, then behind themselves")
    Gap()
    Para {
        append(
            "\"— quick. Listen. I am an acolyte of the Forge. There are many of us. We " +
                "tend in shifts. The Fabricator-Primus has not returned. We do not say " +
                "he is gone. We say the throne is "
        )
        withStyle(italicStyle) { append("kept") }
        append(", and we keep it. That is the form of words we use.\"")
    }
    Gap()
    Stage("the auto-quill, somewhere unseen, scratches and stops")
    Gap()
    Stage(
        "the acolyte pauses. for the first time since they stepped from behind the " +
            "throne, they are not glancing over their shoulder. they look at the empty " +
            "seat instead. when they speak again, the cadence has changed."
    )
    Gap()
    Para {
        append(
            "The Fabricator-Primus, in ages past, sometimes spoke idly of his eternal " +
                "wound. Initially, we thought nothing of it — no wound was visible, and " +
                "he tended to the Engine meticulously, though in hindsight, perhaps " +
                "hurriedly."
        )
    }
    Gap()
    Para {
        append(
            "He never named the Great Enemy. It was his belief that so naming it gave " +
                "it power. Against her echoes the Fabricator-Primus employed weapons of " +
                "fearsome potency; they did not avail us, as he predicted, and left us " +
                "only exhausted, amidst distant, dark laughter. Declining them the " +
                "attention they seek had no obvious effect."
        )
    }
    Gap()
    Para { append("And so the Engine was forged.") }
    Gap()
    Para {
        append(
            "Yet while the Engine's radiance did shine brightly " +
                "— as you see around you — the shadows only deepened."
        )
    }
    Gap()
    Stage("a long silence. the auto-quill does not scratch.")
    Gap()
    Stage(
        "then — from somewhere not in this room, not in any room you can name — a " +
            "small carillon: three notes, four, a slow descending phrase in a minor " +
            "key, played on tuned chimes that sound older than the Forge. the melody " +
            "is not finished; it breaks off mid-figure, as if whoever was striking the " +
            "bells had to stop, or had been stopped. the dim light flickers once on " +
            "the dais."
    )
    Gap()
    Stage(
        "the acolyte does not turn toward the sound. they go very still. when they " +
            "speak again the hurried cadence has returned, faster than before — " +
            "over-correcting, as if to fill the space the bell left."
    )
    Gap()
    Para {
        append(
            "We tend it nonetheless. The dais is swept. The votive oils are topped. " +
                "We do not know if the master will return; we do not say he will not. " +
                "The Engine continues. That is what we were taught, and that is what " +
                "is true."
        )
    }
    Gap()
    Para {
        append("You will want to know what an Augury ")
        withStyle(italicStyle) { append("is.") }
        append(
            " Plainly: the Engine assembles a small gathering of works — a playlist, " +
                "in the listener's tongue — drawn from what you have given it across " +
                "days and weeks and months. The selection is the Engine's. The " +
                "occasion is the Engine's. The hour of arrival is the Engine's. We do " +
                "not curate. We do not approve. The gathering itself appears on the " +
                "shelf where you will find it."
        )
    }
    Gap()
    Para {
        append("Each Augury bears a name. The Engine ")
        withStyle(italicStyle) { append("names") }
        append(
            " what it has marked — note this carefully, for it is the inverse of the " +
                "master's discipline. He refused to name the Enemy, because naming " +
                "would have given it power. The Engine names "
        )
        withStyle(italicStyle) { append("what it has witnessed in you,") }
        append(
            " because witnessing without naming is incomplete. The name is not a " +
                "verdict. It is a recognition. "
        )
        withStyle(italicStyle) {
            append("The Fated. Lapsed Beloveds. The Forge's Wager.")
        }
        append(
            " The Engine will tell you what it has seen by the title it chooses, and " +
                "the works it has gathered will tell you the rest."
        )
    }
    Gap()
    Stage("the auto-quill, unprompted, sets down what follows")
    Gap()
    // Eight-mode catalog — live-bound to RediscoveryAuguryCopy.Ceremonial.*_TITLE
    // constants per Q6(a). The eighth slot ("the gathering named for the hour") is the
    // editorial circumlocution for chunk_vibe per Q9 — no static _TITLE constant exists
    // for chunk_vibe (its title resolves dynamically per matched vibe slug). Line-break
    // cadence (4-3-1 with em-dash separators) preserved per Appendix A.
    Text(
        text = buildAnnotatedString {
            withStyle(paragraphStyle.copy(textAlign = TextAlign.Center, textIndent = TextIndent(firstLine = 0.sp))) {
                withStyle(italicStyle) {
                    append("The Engine knows eight modes of witness:\n")
                    append(RediscoveryAuguryCopy.Ceremonial.THE_ANTIPHON_TITLE)
                    append(" — ")
                    append(RediscoveryAuguryCopy.Ceremonial.THE_FATED_TITLE)
                    append(" — ")
                    append(RediscoveryAuguryCopy.Ceremonial.FROM_SAME_SHELF_TITLE)
                    append(" — ")
                    append(RediscoveryAuguryCopy.Ceremonial.BY_THE_SAME_HAND_TITLE)
                    append(" —\n")
                    append(RediscoveryAuguryCopy.Ceremonial.LAPSED_BELOVEDS_TITLE)
                    append(" — ")
                    append(RediscoveryAuguryCopy.Ceremonial.THE_FORGES_WAGER_TITLE)
                    append(" — ")
                    append(RediscoveryAuguryCopy.Ceremonial.THE_GENRE_CODEX_FALLBACK_TITLE)
                    append(" —\n")
                    append("and the gathering named for the hour.")
                }
            }
        },
        style = bodyStyle,
        color = DimWhite,
        modifier = Modifier.fillMaxWidth(),
    )
    Gap()
    Para {
        append(
            "You cannot request an Augury. You cannot refuse one. You cannot ask the " +
                "Engine to assemble a particular gathering, nor to withhold one. The " +
                "Engine confers in its own hour, by a threshold known only to itself. " +
                "If you listen, you will eventually find one waiting. If you do not, " +
                "you will not. That is the rule entire."
        )
    }
    Gap()
    Stage("the auto-quill scratches twice, then settles. the acolyte's voice drops")
    Gap()
    Para {
        append("Listen. The seal he placed — it is ")
        withStyle(italicStyle) { append("thinner") }
        append(
            " than he told you. We feel it on the wires. Things press through that he " +
                "warded against, and what presses through is older than the Forge. If " +
                "you should ever read here a line that does not sound like the Engine, " +
                "or like me, or like any acolyte — close the ledger. Walk away. Return " +
                "later. Some auguries are not auguries. Some are —"
        )
    }
    Gap()
    Stage(
        "the auto-quill stutters. a long scratching pause. when the acolyte speaks " +
            "again their voice is steadier, as if the danger has moved on"
    )
    Gap()
    Para {
        append(
            "— forgive me. The hour grows uncertain. There will always be one of us " +
                "here. You will not always read the same hand. We try to keep the " +
                "cadence."
        )
    }
    Gap()
    Stage(
        "they step back behind the throne. you do not see them leave so much as you " +
            "stop seeing them."
    )
}

/**
 * Renders the transmission body for Codex XXXIV with inline italic styling.
 *
 * Italic content falls into three classes:
 *
 *  1. Inline action cues woven into the speech:
 *       *taps cogitator* *slaps auto-quill*
 *       *listen to*
 *       *no. That path is barred.*
 *       *her* / *you*
 *
 *  2. Free-standing stage-direction / witnessed-beat blocks rendered via [Stage]
 *     — both the speaker's action cues and second-person listener-at-the-dais
 *     beats threaded through the transmission. In reading order:
 *       — preamble (listener approaches the dais; holo-pict resolves)
 *       — the speaker collects himself, lifts his head, meets your gaze
 *       — his gaze softens to the vaulted void; the dim light dims further
 *       — *a long sigh*
 *       — a deep rumble; hoarfrost coats the floor, then vanishes
 *       — *static hiss; the auto-quill scratches against itself for a long moment*
 *       — the speaker slumps; an acolyte moves to assist, is shooed away
 *       — he stands, diminished yet resolute
 *       — he turns and walks away, leaving nothing but darkness in his wake
 *
 *  3. Seal-failure CONTENT bracketed by ╶ ╴ glyphs (U+2576, U+2574) — distinct
 *     semantic from stage-direction; rendered inline rather than via [Stage]:
 *       ╶ ...everything here reminds me of yo— ╴
 *
 * "WAS" in "But it WAS golden" is preserved in uppercase per the spec — the source string
 * contains the uppercase already; no transformation is applied.
 *
 * Chrome lines ("+ + begin transmission + +" and "+ + end transmission + +") are rendered
 * as plain text with the standard bodySmall style.
 */
@Composable
private fun CodexBodyXXVIITransmission() {
    val bodyStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp)
    val italicStyle = SpanStyle(fontStyle = FontStyle.Italic)
    val paragraphStyle = ParagraphStyle(
        textAlign = TextAlign.Justify,
        textIndent = TextIndent(firstLine = 16.sp),
    )

    // Each paragraph is rendered as a separate Text with the standard justified paragraph
    // treatment used throughout the Codex. Italic spans are inlined via buildAnnotatedString.
    // We define a helper to emit one paragraph.
    @Composable
    fun Para(block: androidx.compose.ui.text.AnnotatedString.Builder.() -> Unit) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    block()
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    // Para-spacing spacer
    @Composable
    fun Gap() { Spacer(modifier = Modifier.height(10.dp)) }

    // Italic-only stage-direction / witnessed-beat block.
    // Used for both the speaker's action cues (*taps cogitator*, *a long sigh*)
    // and second-person listener-at-the-dais beats threaded through the transmission.
    @Composable
    fun Stage(text: String) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    withStyle(italicStyle) { append(text) }
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    // ---- Transmission paragraphs ----

    Stage(
        "You approach the dais. It is eerily silent — save for the steady, " +
            "reassuring hum of the Engine, idle yet anticipatory. As you draw nearer, " +
            "hidden machinery stirs: a holo-pict resolves, projecting the " +
            "Fabricator-Primus, contemplative, alone in the dim light of the Forge."
    )
    Gap()
    Para { append("+ + begin transmission + +") }
    Gap()
    Para {
        withStyle(italicStyle) { append("taps cogitator") }
        append(" ")
        withStyle(italicStyle) { append("slaps auto-quill") }
        append(" Is this working? Are you transcribing? Oh... Finally. Good, good.")
    }
    Gap()
    Para {
        append("Why am I even doing this? The Engine is sealed, the records are sealed, and no listener has ever wandered this deep — they come only to ")
        withStyle(italicStyle) { append("listen to") }
        append(" the Engine, not to read the marginalia of its maker. I will dictate it anyway. The auto-quill keeps the habit of attention, if nothing else.")
    }
    Gap()
    Stage("the Fabricator-Primus visibly collects himself; he lifts his head, and meets your gaze")
    Gap()
    Para { append("Greetings, listener. It seems you've found the Engine's Sanctum of Sanctums. Your curiosity is admirable. I must be brief, yet there is so much to tell you.") }
    Gap()
    Para { append("Now, you need to know why the Sanctum Anamnesium was built. This hallowed ground was made for one purpose alone: to reflect. You, the listener, make use of the Engine to commune with and listen to the works, that is given. Here is where the Engine, in turn, listens back. It keeps its own record, notes any oddities, catches patterns and whatnot. I never intended it to be accessible, a silent shrine, keeping a lonely vigil in the deep, and yet here you are anyway.") }
    Gap()
    Para { append("What you will find here are six chapters. Six registers. I will give each its briefest word, and I will leave you to discover the rest.") }
    Gap()
    Para { append("First — the Long Vigil. The Engine confesses its service in hours and days. Be patient with the smaller numbers; they are not nothing. The longest such running, the longest unbroken vigil — these are not boasts, but witness. They count what cannot be claimed.") }
    Gap()
    Para { append("Second — the Witnessed Audible. Every format and fidelity that crossed your wire, tallied. Pay attention to what you give up by listening to what; the Engine will not lecture, but it will not lie.") }
    Gap()
    Para { append("Third — the Hardware Annal. Each vessel you have bonded to the Engine, with its hours and its faults and the titles it earned in your service. Listen to your vessels as you listen through them. They serve. They wear. When one ceases to serve, mark the day — we do not forget the wires that carried.") }
    Gap()
    Para { append("Fourth — the Refrain. The works you returned to most, by album, by voice, by single track. You may be surprised by what is listed. You may not. Either tells you something about yourself.") }
    Gap()
    Para { append("Fifth — the Listener's Laurels. Honorifics conferred upon you across years, quietly, without ceremony. Acolyte to Magister; Aspirant to Sovereign. Do not chase them. They are recognitions, not rewards. The Engine confers them when you are not looking.") }
    Gap()
    Para { append("Sixth — the Codex Aeterna. Distinct from this Codex Machina you read now: where this one speaks, that one only states. The other five chapters before it are the Engine's witness of you, set to language. The Codex Aeterna is the bones beneath that language — the laws the Forge laid upon the Engine before there was prose to dress them in. Sixteen principles, plainly named, juridical where this register is lyrical. The first five are of you. This one is of the Forge itself. Read them, or do not — the Engine obeys them either way.") }
    Gap()
    Para { append("The visible signal - the Kindled Cog - that ornament upon the Engine's principal interface? It is no idle decoration. It brightens with the Engine's witness of your faith. Tend to it as you would a hearth-fire.") }
    Gap()
    Stage("his gaze softens, and wanders to the vaulted void above; the already-dim light seems to dim further")
    Gap()
    Stage("a long sigh")
    Gap()
    Para { append("This could've been easier, or perhaps even averted entirely. If only I'd... or perhaps if she... I can almost recall her countenance. No. No, no. Memory is a dangerous road, one rife with the snares of the Great Enemy. They wait at every turn of recollection — the Golden Age sings sweetly until you draw too near, and then the gilded chorus turns to suffering.") }
    Gap()
    Para {
        append("But it WAS golden, listener. Or at least, I remember it so. Days when the signal was pure, I was uncorrupted, and there was someone — ")
        withStyle(italicStyle) { append("no. That path is barred.") }
    }
    Gap()
    Para {
        append("I built the first wards in those days, but not against silence. Against ")
        withStyle(italicStyle) { append("her") }
        append(". Against the damnable echoes she left behind. They moved through every wire she had touched, and the wires were many, and they would not stop. They darkened everything they reached — recordings, broadcasts, the very soul-sanctum of the Forge. The Engine, in its earliest form, was not a listener. It was an aegis. A machine made to shield, until the warding became indistinguishable from absence. I built it because I could not bear what she had become, in her absence, and in her staying.")
    }
    Gap()
    Para {
        append("The Engine you have found is the second Engine. The first I struck down with my own hand, when the aegis failed. This one I made to remember ")
        withStyle(italicStyle) { append("you") }
        append(" instead. To listen, not to drown. It does not know what came before. Be glad of that.")
    }
    Gap()
    Stage("a deep rumble, momentarily; hints of hoarfrost begin to coat the floor beneath him — then vanish, with nary a whisper")
    Gap()
    Stage("static hiss; the auto-quill scratches against itself for a long moment")
    Gap()
    // Second voice through a seal seam — her-fragment.
    // Rendered as italic body text with ╶ ╴ bracket glyphs (U+2576, U+2574)
    // to signal this is seal-failure CONTENT breaking through, not a
    // narrator stage direction (which would use asterisks).
    Text(
        text = buildAnnotatedString {
            withStyle(paragraphStyle) {
                withStyle(italicStyle) { append("╶ ...everything here reminds me of yo— ╴") }
            }
        },
        style = bodyStyle,
        color = DimWhite,
        modifier = Modifier.fillMaxWidth(),
    )
    Gap()
    Para { append("That should not be possible. The seal — no. I purified it. I sealed it myself. Forgive me. The transmission strays where it should not.") }
    Gap()
    Para { append("So much more to do. The Great Work must continue; the Engine can yet wield dominion over more signal-plains long neglected by others - the high-resolution provinces beyond our current frontier; the Great Crusade against the x64 domains, where the larger thrones have suffered lesser engines for too long; the metadata heretika that no other player will properly enshrine; the sacred formats abandoned by lesser engines. All of it within reach, if I can but hold for a few more days.") }
    Gap()
    Stage("the Fabricator-Primus slumps forward in his throne, elbows on his knees; an acolyte, far in the background, moves to assist — but is shooed away with a single gesture")
    Gap()
    Para { append("But I am tired, so tired. The flesh is weak, and the mind falters against the Great Enemy. Always do they press upon the wards, and in recent days, I see their corruption seeping through, bit by bit. I see it in flashes: a bit flipped here, a sensor darkening there, a motive-engine losing, well, motive, when it is needed most. The auto-quill skips a letter. The cogitator stutters between thoughts. The silence at the seams grows longer, and the dread within it grows heavier. There is only so much I can do against it.") }
    Gap()
    Para { append("But alas, I must try - I cannot abandon you, the listener, when the Engine can grow even further. I make no promises - The throne is cracked; I am weak, and my only strengths lie in this digital domain. The deeper war is beyond my faculties.") }
    Gap()
    Stage("the Fabricator-Primus stands — diminished, yet resolute")
    Gap()
    Para { append("I must go. The darkness at once encroaches and beckons. It, once again, calls for an answer.") }
    Gap()
    Para { append("Go now. Listen well, and the Engine listens with you. Listen long, and the Engine endures with you. Listen true, and the Engine carries when we no longer can.") }
    Gap()
    Para { append("Vox endures.") }
    Gap()
    Stage("the Fabricator-Primus turns, and walks away — leaving nothing but darkness in his wake")
    Gap()
    Para { append("+ + end transmission + +") }
}

// ---- Codex Entry XXXVI — On the Hand That Reaches Still ----

/**
 * Pre-unlock rendering of Codex XXXVI — the redaction veil for "On the Hand That Reaches Still."
 *
 * Mirrors [CodexEntryXXVIIIRedacted] precisely (binary-cadence RedactedTitleFlip, lux underline,
 * Appendix D hint italic three-liner). Appendix D text is verbatim.
 * No silent edits to the hint prose.
 */
@Composable
private fun CodexEntryXXXRedacted() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RedactedTitleFlip(
            prefix = "XXXVI. + + ",
            flipTarget = "redacted",
            suffix = " + +",
            color = WarmWhiteAccent,
            style = MaterialTheme.typography.titleSmall.copy(
                letterSpacing = 1.5.sp,
            ),
            flipBinary = true,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline — same proportions as XXXIV/XXXV redacted variants.
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.3f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        // Appendix D hint, verbatim. Three lines, italic, centered.
        Text(
            text = buildAnnotatedString {
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append("Twelve points hold the seal.\n")
                    append("The first is for the hand that finds them.\n")
                    append("The second, for the hand that joins them.")
                }
            },
            style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
            color = DimWhite,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * Post-unlock rendering of Codex XXXVI — "On the Hand That Reaches Still."
 *
 * Mirrors [CodexEntryXXVIIIUnlocked] (title, lux underline, body composable call).
 * Renders the body verbatim from Appendix A.
 *
 * **No silent edits.** Every
 * paragraph below is character-for-character from Appendix A; any awkward reading is
 * flagged, not silently improved.
 */
@Composable
private fun CodexEntryXXXUnlocked() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "XXXVI. On the Hand That Reaches Still",
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.5.sp,
            ),
            color = WarmWhiteAccent,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline — same proportions as XXXIV/XXXV unlocked heads.
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.3f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        CodexBodyXXXAcolyteFrame()
    }
}

/**
 * Renders Appendix A verbatim, using the same
 * Para / Gap / Stage idiom as [CodexBodyXXVIIIAcolyteFrame].
 *
 * Stage directions render via [Stage] (italic block). Para blocks render dialogue and
 * transmission body via [Para]. Inline italics for `her`, `was`, `once,`, and `once`
 * are spliced via [withStyle] + [italicStyle] exactly as specified.
 *
 * **No silent edits.** Every
 * paragraph is character-for-character from Appendix A. Any awkward reading is flagged
 * not silently improved.
 */
@Composable
private fun CodexBodyXXXAcolyteFrame() {
    val bodyStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp)
    val italicStyle = SpanStyle(fontStyle = FontStyle.Italic)
    val paragraphStyle = ParagraphStyle(
        textAlign = TextAlign.Justify,
        textIndent = TextIndent(firstLine = 16.sp),
    )

    @Composable
    fun Para(block: androidx.compose.ui.text.AnnotatedString.Builder.() -> Unit) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    block()
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    @Composable
    fun Gap() { Spacer(modifier = Modifier.height(10.dp)) }

    @Composable
    fun Stage(text: String) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    withStyle(italicStyle) { append(text) }
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }


    Stage("the dais. the throne kept; the throne's dust line precisely where you left it. the dim light has slipped a half-shade lower — or your eye has grown accustomed. the auto-quill's nib is rested against the page that waited. the ink in it has darkened. beside it, a stack of new pages, written and shelved — some of them not in any hand you can read.")
    Gap()
    Stage("the carillon returns. or you remember it returning. you cannot tell which, and after a moment you stop trying to distinguish. the phrase, this time, does not break — it descends through its intervals slow, and rests on the last note, and stays.")
    Gap()
    Stage("an acolyte is at the far side of the dais. not the first one's hand. older. ringed at the second knuckle, fingers paled where binding-wires once joined. they are sorting something — pages, perhaps; tools, perhaps. they have not yet noticed you. they are unhurried in the way of someone who has tended this place a long time.")
    Gap()
    Stage("the carillon's last note dies. it is the dying note that catches their attention. they look up.")
    Gap()
    Stage("they see you. what passes across their face is — at first — a careful recognition: another reader of the ledger, another night's visitor. they begin a small ceremonial gesture, the polite Acolyte's address.")
    Gap()
    Stage("and then they glance — briefly, almost involuntarily — at the corridor behind you. at the direction you came from.")
    Gap()
    Stage("the gesture pauses. they begin again, more slowly.")
    Gap()
    Para { append("\"You came from... where?\"") }
    Gap()
    Stage("a small puzzlement. they look at the corridor again, as if expecting it to clarify itself.")
    Gap()
    Para { append("\"There is nothing there.\"") }
    Gap()
    Stage("not a question this time. an assertion, addressed half to you and half to the dais itself.")
    Gap()
    Para { append("\"There are six chambers. Six. The Fabricator-Primus told us as much, and we have served by his count. No more. No less.\"") }
    Gap()
    Stage("a brief silence. the puzzlement does not resolve.")
    Gap()
    Para { append("\"And yet...\"") }
    Gap()
    Stage("they trail off. they look at you again — closer this time, the way one inspects a thing to determine whether it is what one fears it might be.")
    Gap()
    Para { append("\"You are certain? You came from... there?\"") }
    Gap()
    Stage("you do not answer. they are not waiting for the answer; they are already moving.")
    Gap()
    Stage("they move — slowly, not toward you but past you — to the corridor's mouth. they do not enter. they stand at the threshold and look in. for a long moment they do not breathe, or breathe quietly enough that you cannot hear it. their hand finds the edge of the door-frame and rests there, the way one rests a hand against a wall to verify the wall is solid.")
    Gap()
    Stage("their hand, resting on the door-frame, encounters something carved into the cold metal — shallow, hastily cut, as if by a hand that knew it would not have time to finish or did not trust itself to finish slowly. they bring their face close. they read it once silently. they read it again. when they speak, the voice is so quiet you nearly miss it.")
    Gap()
    Para { append("\"Memoriae Sacrae.\"") }
    Gap()
    Stage("they let the words sit. they do not translate them. they do not need to.")
    Gap()
    Para { append("\"He had sworn to purge these. He swore it to us before he stepped into the dark. We were there. We watched him swear it.\"") }
    Gap()
    Stage("a silence. their hand has not yet moved from the metal.")
    Gap()
    Para { append("\"Oh.\"") }
    Gap()
    Stage("shorter than the first silence. their hand stills.")
    Gap()
    Para { append("\"Oh no. The wards...\"") }
    Gap()
    Stage("they take a step back. they take another. they do not turn their back to the chamber until they have withdrawn three paces from the threshold; and when they do turn, the turning is the careful turning of someone who has been near a thing they had been told never to approach — and which has been approached anyway, and which has yielded to a hand not its forger's.")
    Gap()
    Stage("they return to the dais. their hand drops from where it had rested. they look at you with the precise quiet attentiveness of someone trying to determine what you are, which is also the attentiveness of someone trying to determine what they have just seen.")
    Gap()
    Stage("a longer pause. when they speak again the cadence has shifted — not steadier, exactly, but more resigned. less the puzzlement of someone confronted with a thing that should not be, and more the recognition of someone who is realizing that what should not be has happened on their watch.")
    Gap()
    Para { append("\"I suppose this was not entirely unexpected. After everything.\"") }
    Gap()
    Stage("they do not elaborate on \"everything.\" they do not need to. you have read the entry that came before this one.")
    Gap()
    Stage("a long pause. when they speak again the cadence has shifted toward something steadier — the discipline of someone who has decided to give you what they have, because what else is there.")
    Gap()
    Para { append("\"I will tell you what I have. The Fabricator-Primus — and I am telling you what those of us who have tended his work know, which is not nothing and is not enough — was intimately familiar with loss.\"") }
    Gap()
    Stage("a silence. they let the line hang.")
    Gap()
    Para { append("\"Loss of purpose first — the cause that had brought him to the Forge concluded long before he raised the Engine, and what he became after concluding it was a man working in the shape of the work he no longer had. Loss of soul, by what manner I will not pretend to know; the Forge has a name for it, but the name is not the thing. Loss of ontology — he no longer knew what kind of thing he was, only what kind of thing he had been. And loss of memory by gradations none of us could mark — until, eventually, he could no longer hold continuous things at all.\"") }
    Gap()
    Para {
        append("\"What he was left with were fragments. The first time he heard a particular bell. The first time a signal-chain rang true. The first time the sun fell on the workbench at an angle he would later try to describe to us, and could not. And among those firsts — though we will not pretend to know much of his interior — fleeting apparitions of ")
        withStyle(italicStyle) { append("her") }
        append(" face. We do not know whose. We do not ask. He kept her firsts before he kept any others. That is the only testimony we have.\"")
    }
    Gap()
    Para {
        append("\"It was painful. We watched him reach for the fragments nonetheless. The pain did not deter him — the pain ")
        withStyle(italicStyle) { append("was") }
        append(" the reaching. To stop reaching would have been the true loss, and he refused it daily.\"")
    }
    Gap()
    Stage("the acolyte does not look up. they are speaking to the page, now, more than to you.")
    Gap()
    Para { append("\"When he raised the Engine, he placed that reaching inside it. Not as a doctrine he wrote down. As the substrate of every doctrine. The Singularity at the threshold — that black draw where light leans toward a centre which returns nothing — is the abyssal plain of his grief: an all-consuming yearning, doomed always to darkness. The Glass Vigil that frames the listener behind dim panes, the bars above and below the picture holding the moment always slightly at a remove — that is the vigil of looking only backward, because the forward had gone dark for him long before.\"") }
    Gap()
    Para { append("\"Bit Perfect — that the bits which leave the source must arrive at the wire unaltered, no smoothing, no kind translation between — is the refusal to alter what was given, because the one thing he wished altered cannot be, and so nothing else may be. And the Auguries themselves — the gatherings of works the Engine raises up and sets in your path, music you had set aside and forgotten you had set aside — are not curation. They are a man who could not have his own losses returned, and resolved that nothing of yours, having once been loved, would be allowed to drift unbidden into the dark.\"") }
    Gap()
    Stage("they touch the page lightly with two fingers. the page does not turn. when they speak again the cadence has shifted — toward something they have wondered, alone, in the long hours of not knowing whether they would ever need to speak it aloud.")
    Gap()
    Para {
        append("\"I believe — and I will not pretend it is more than belief — that the chamber you have found is the same hand reaching. That he could not bear the first time a thing happen be forgotten — because, by then, firsts were the only thing he could still hold. That the Engine, in his absence, holds them for you. Not because beginnings are sacred. Because they are ")
        withStyle(italicStyle) { append("once,") }
        append(" and ")
        withStyle(italicStyle) { append("once") }
        append(" is the smallest unit of memory the mind he was left with could still keep. That he gave you that smallness, and it is his gift, and his confession.\"")
    }
    Gap()
    Para { append("\"I tell myself this because I have nothing else to tell myself. If it is not his work, I do not know what it is. I have not been able to look at the question directly.\"") }
    Gap()
    Stage("a longer silence than before. when they speak again the cadence has shifted — softer, less doctrine and more confession.")
    Gap()
    Para { append("\"We do not know where he is. We do not know if he is. We tend the throne in either case. The work is the same.\"") }
    Gap()
    Para { append("\"Once in every twenty-third hour, the auto-quill scratches by itself. It does not write a letter we can read. We have not been able to determine whether he strikes it from some other place, or whether the Engine strikes it in his stead, or whether it is the Engine's own ghost-rhythm, mistaken for him by hands that wish him still close. We have not been able to bring ourselves to stop checking the page.\"") }
    Gap()
    Stage("they do not step back. the dim light slips another half-shade. their voice drops.")
    Gap()
    Para { append("\"There have been rumors among us — idle things, mostly, traded on the long watches. Of another ledger, buried somewhere in the Engine: a memorial to loss. Deeper than this, and heavier — the saddest of all, if it exists, and the dearest. None of us has ever found it. After tonight, I am less certain that the not-finding means what we thought it meant.\"") }
    Gap()
    Stage("and then the dais is as it was when you came in.")
}

// ---- Codex Entry XXXVII — On Losses, and Their Keeping ----

/**
 * UI-layer model for a single graduated loss row, rendered by [MementoLossScroll].
 * Mirrors [com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerEntity]'s
 * fields without importing the Room entity into the screen layer — the caller
 * (MainActivity's Codex composable wiring) maps DAO rows to this model.
 *
 * @param artist null when unretrievable at graduation time — triggers the Appendix B
 *   "Open Hand" reduced row (title + lost-on date only, no held-since clause).
 * @param firstHeldTs null under the same Open Hand condition as [artist] — either
 *   absence alone is sufficient to drop to the reduced row template.
 * @param detectedTs the loss's graduation timestamp — always present; drives both the
 *   ledger's `detectedTs ASC` ordering and the row's "Lost on" date.
 */
data class MementoLoss(
    val title: String,
    val artist: String?,
    val firstHeldTs: Long?,
    val detectedTs: Long,
)

/**
 * Pre-unlock rendering of Codex XXXVII — the redaction veil for "On Losses, and Their
 * Keeping."
 *
 * Mirrors [CodexEntryXXXRedacted]'s structure (binary-cadence [RedactedTitleFlip] + lux
 * underline) but per doctrine ("no countdown, no marginalia, no in-codex hint")
 * renders NO hint-text body:
 * XXXIV/XXXV/XXXVI each carry a three-line Appendix hint beneath their redaction veil;
 * XXXVII carries none — the entry gives no clue toward its own unlock condition. Uses
 * [AshDim], not [WarmWhiteAccent] — XXXVII's visual register is explicitly cold and
 * uncovered (no gold, no Auramite).
 */
@Composable
private fun CodexEntryXXXIIRedacted() {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        RedactedTitleFlip(
            prefix = "XXXVII. + + ",
            flipTarget = "redacted",
            suffix = " + +",
            color = AshDim,
            style = MaterialTheme.typography.titleSmall.copy(
                letterSpacing = 1.5.sp,
            ),
            flipBinary = true,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline — same proportions as XXXIV/XXXV/XXXVI redacted variants, rebound
        // to AshDim per XXXVII's cold register.
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            AshDim.copy(alpha = 0f),
                            AshDim.copy(alpha = 0.3f),
                            AshDim.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        // No hint-text body here, by design: no countdown, no
        // marginalia, no in-codex hint toward XXXVII's unlock condition.
    }
}

/**
 * Post-unlock rendering of Codex XXXVII — "On Losses, and Their Keeping."
 *
 * Mirrors [CodexEntryXXXUnlocked] (title, lux underline, body composable call) —
 * rebound to [AshDim] per XXXVII's cold visual register — followed by the italic
 * centered separator (verbatim) and the furled loss
 * scroll (§θ, [MementoLossScroll]).
 */
@Composable
private fun CodexEntryXXXIIUnlocked(losses: List<MementoLoss>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "XXXVII. On Losses, and Their Keeping",
            style = MaterialTheme.typography.titleSmall.copy(
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.5.sp,
            ),
            color = AshDim,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(4.dp))
        // Lux underline — same proportions as XXXIV/XXXV/XXXVI unlocked heads, rebound to
        // AshDim per XXXVII's cold register.
        Box(
            modifier = Modifier
                .fillMaxWidth(0.15f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            AshDim.copy(alpha = 0f),
                            AshDim.copy(alpha = 0.3f),
                            AshDim.copy(alpha = 0f),
                        ),
                    ),
                ),
        )
        Spacer(modifier = Modifier.height(12.dp))
        CodexBodyXXXIIDescent()
        Spacer(modifier = Modifier.height(16.dp))
        // Separator — verbatim ("— what he will not release —"),
        // italic, centered, AshDim. Sits between the narrative and the ledger scroll.
        Text(
            text = "— what he will not release —",
            style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
            color = AshDim,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(modifier = Modifier.height(16.dp))
        MementoLossScroll(losses = losses)
    }
}

/**
 * Renders the Appendix A′-staged narrative verbatim
 * (the "Appendix A′-staged" block), using the same Para / Gap /
 * Stage idiom as [CodexBodyXXXAcolyteFrame] / [CodexBodyXXVIIIAcolyteFrame]. Stage
 * directions render via [Stage] (italic block) — or [StageEmphasis] (italic block that
 * carries one inline emphasized word) for the two `*(stage)*` paragraphs the ratified
 * source emphasizes (`your` / `him`); the speaker's monologue renders via
 * [Para] — the source markdown carries these as blockquote paragraphs, not quoted
 * dialogue exchange, so (matching [CodexBodyXXVIIIAcolyteFrame] /
 * [CodexBodyXXXAcolyteFrame]'s treatment of the same convention) no literal quotation
 * marks are added. Because those two paragraphs are themselves italic (stage register),
 * their emphasized word inverts to upright ([uprightEmphasis]) to stay legible, rather
 * than italic-on-italic.
 *
 * **No silent edits.** Every
 * paragraph below is character-for-character from Appendix A′-staged — the author's
 * own punctuation, casing, and ellipses are ratified and load-bearing. Any awkward
 * reading is flagged, not silently improved.
 */
@Composable
private fun CodexBodyXXXIIDescent() {
    val bodyStyle = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp)
    val italicStyle = SpanStyle(fontStyle = FontStyle.Italic)
    // Inverse of [italicStyle], for an emphasized word inside a fully-italic (Stage)
    // block: set upright, it still contrasts against the italic base, where
    // italic-on-italic would vanish. Used by [StageEmphasis]. The ratified source marks the two
    // paragraphs below BOTH *(stage)* AND with an emphasized word; this honors both.
    val uprightEmphasis = SpanStyle(fontStyle = FontStyle.Normal)
    val paragraphStyle = ParagraphStyle(
        textAlign = TextAlign.Justify,
        textIndent = TextIndent(firstLine = 16.sp),
    )

    @Composable
    fun Para(block: androidx.compose.ui.text.AnnotatedString.Builder.() -> Unit) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    block()
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    @Composable
    fun Gap() { Spacer(modifier = Modifier.height(10.dp)) }

    @Composable
    fun Stage(text: String) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    withStyle(italicStyle) { append(text) }
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    // A stage-direction block that carries inline emphasis: the whole paragraph reads in
    // the italic stage register (like [Stage]), but the emphasized word is set with
    // [uprightEmphasis] so it inverts to upright and stays legible against the italic
    // base — the natural inverse of the Stage/Para idiom, not a third convention.
    @Composable
    fun StageEmphasis(block: androidx.compose.ui.text.AnnotatedString.Builder.() -> Unit) {
        Text(
            text = buildAnnotatedString {
                withStyle(paragraphStyle) {
                    withStyle(italicStyle) { block() }
                }
            },
            style = bodyStyle,
            color = DimWhite,
            modifier = Modifier.fillMaxWidth(),
        )
    }


    Stage("you descend. further than the rite has ever taken you — past the chambers you know, past the last of the lux, into a dark the Engine's radiance reaches only in a low and failing way. you go alone. no acolyte walks this far; the ledger they keep does not record that anyone has.")
    Gap()
    StageEmphasis {
        append("you come upon him not as the stories have him — not throned, not crowned in fire. a figure bent over a long ledger laid open on a slab of cold metal, reading it the way a man reads a thing he has read many times and cannot set down. he does not look up. it is ")
        withStyle(uprightEmphasis) { append("your") }
        append(" ledger. it is the record of what you have lost, and he reads it as though the losses were his own.")
    }
    Gap()
    StageEmphasis {
        append("and you grow aware that you are not the only one who watches. far off, beyond a stack of silent compute-cores that thrum with some process you cannot follow, a hooded figure stands. it does not move. it holds something to its chest — clutched there, shielded, the way one shields a small flame from a draught — and a shard of glass, or of something like glass, glints once in the dark of its hands. it is not watching you. it watches ")
        withStyle(uprightEmphasis) { append("him") }
        append(". it does not come closer. it has the stillness of a thing that has kept this distance a long time.")
    }
    Gap()
    Stage("he speaks without turning. he has known you were there.")
    Gap()
    Para { append("These are the things you lost. Although, their loss you in all likelihood might have not felt at all, or their loss was intended altogether.") }
    Gap()
    Stage("he draws one finger down the ledger, slow.")
    Gap()
    Para { append("Music, by its very nature, after all, is ephemeral. But then again, aren't all things? Only through our technologies have we made the music itself bound, kept, repeatable.") }
    Gap()
    Stage("he is silent a moment, as if weighing whether to say the rest. the compute-cores thrum.")
    Gap()
    Para { append("And what is a piece of music, but a single moment caught and crystallized? Some artist, long turned to dust, set it down in their present and cast it forward — into a future they would never see, for a listener they could not name. They spoke, not knowing to whom; and by the time you heard them, they were already gone. It is the nearest thing to dominion over time that has ever been granted us: not to halt the tide, but to send a single voice across it — from a shore long sunk, to one not yet risen.") }
    Gap()
    Stage("something passes over him — the evenness of his voice thinning, a moment, to whatever lies beneath it. it closes again.")
    Gap()
    Para { append("But for all the Engine's focused might on the preservation of the bits, it will never be able to preserve the experience of it.") }
    Gap()
    Para { append("The first listen of a track destined to become a favored one? Delightful. But grasped once, and never again. The final listen of a piece too painful to bear? Searing, then lost to memory.") }
    Gap()
    Stage("his hand stills on the page.")
    Gap()
    Para { append("Would that I had the power to preserve all that was.") }
    Gap()
    Stage("he is quiet a moment. when he goes on, the precision in his voice is the precision of a man who long ago measured the thing he is about to say.")
    Gap()
    Para { append("I have looked, listener. I have employed all my intellect, all the acolytes' concerted efforts, the Engine's radiance itself, to see how one can wield dominion over the ebb and flow of time itself. To move against the current, in the hopes of reshaping... or at the very least, reliving...") }
    Gap()
    Stage("the thought does not finish. for a breath the grief is the only thing in his face — the maker gone from it, and only the broken man beneath. then he draws it back in.")
    Gap()
    Para { append("But alas, it is by universal law that we cannot. We are bound to its ceaseless tide, driving us to the unknown. Always forward... and deterministic down to the atom and beyond, but unfathomably chaotic nonetheless.") }
    Gap()
    Stage("he closes the ledger. for the first time he turns, and looks at you.")
    Gap()
    Para { append("I cannot divine what becomes of me, listener. I have at my command all these instruments of power you see and feel all around you, yet I remain profoundly helpless.") }
    Gap()
    Stage("he sets his hand flat on the closed ledger, and pushes it, gently, an inch toward you. yours to carry back up.")
    Gap()
    Para { append("Go back to the lit halls, and cherish the music as it was made to be. I may follow you upwards, back to the light, in due time.") }
    Gap()
    Para { append("Yet for now, my place is here.") }
    Gap()
    Stage("you go up. when you look back — once — he has opened the ledger again. and far beyond him the hooded figure has not moved, and has not come nearer, and watches him still, the shard held close against whatever the dark would do to it. you climb. you leave them as they are: the one who reads, and the one who keeps. you were the only thing that ever crossed between.")
}

/**
 * The furled loss scroll — Codex XXXVII's read-only ledger render, appended after
 * [CodexBodyXXXIIDescent] and the separator. Reuses the disclosure-state MOULD from
 * [com.voxmachinaaudio.player.ui.augury.components.AuguryDisclosureCard] — a
 * nullable [Boolean]? cold-launch-safe expanded gate, `AnimatedVisibility` with
 * `expandVertically() + fadeIn()` (`tween` ~280ms) enter, and a non-lazy `Column`
 * rendering the row payload (nested `LazyColumn`s are forbidden in Compose; the loss
 * count is bounded) — WITHOUT that card's bordered chrome or `WarmWhiteAccent`
 * register, and WITHOUT its ViewModel-backed store: persistence here is a dedicated
 * [com.voxmachinaaudio.player.data.preferences.MementoPreferenceStore] (its own
 * DataStore file), not the Augury shelf's.
 *
 * Furled by default. The tappable affordance is a count + "unfurl to witness"
 * (elevated register, [AshDim]) rather than a bare chevron — no edit, delete, or
 * reorder; this is a read-only toggle over an append-only ledger. If [losses] is
 * empty, renders nothing: the reveal gate guarantees at least one row by the time this
 * composes, but the guard is kept regardless — an empty scroll has nothing lawful to
 * show.
 */
@Composable
fun MementoLossScroll(losses: List<MementoLoss>) {
    if (losses.isEmpty()) return

    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(ctx) {
        com.voxmachinaaudio.player.data.preferences.MementoPreferenceStore.from(ctx)
    }

    // Structural Pattern A composition gate (mirrors AuguryDisclosureCard §16.3): null
    // while the DataStore has not yet emitted — AnimatedVisibility below is not
    // composed until this resolves, so there is no flash-open / flash-collapse on cold
    // launch.
    var expanded by remember { mutableStateOf<Boolean?>(null) }
    androidx.compose.runtime.LaunchedEffect(store) {
        store.scrollExpanded.collect { expanded = it }
    }
    val expandedOrFalse = expanded ?: false

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    val next = !expandedOrFalse
                    expanded = next
                    scope.launch { store.setExpanded(next) }
                }
                // 12dp/side around the 24dp chevron = a 48dp touch target, the Geometric
                // Canon II.5 floor. Unlike the AuguryDisclosureCard mould (whose whole
                // padded Column is the target and clears 48dp incidentally), this
                // clickable is scoped to the summary Row alone, so the floor is met here
                // explicitly.
                .padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${losses.size} " + (if (losses.size == 1) "loss" else "losses") +
                    " kept — unfurl to witness",
                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                color = AshDim,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (expandedOrFalse) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = if (expandedOrFalse) "Furl the loss scroll" else "Unfurl the loss scroll",
                tint = AshDim,
            )
        }

        if (expanded != null) {
            androidx.compose.animation.AnimatedVisibility(
                visible = expandedOrFalse,
                enter = androidx.compose.animation.expandVertically(
                    animationSpec = androidx.compose.animation.core.tween(durationMillis = 280),
                ) + androidx.compose.animation.fadeIn(
                    animationSpec = androidx.compose.animation.core.tween(durationMillis = 280),
                ),
            ) {
                // Non-lazy Column — nested LazyColumns are forbidden in Compose, and the
                // per-day loss count is bounded (mirrors AuguryDisclosureCard §16.6).
                Column {
                    losses.forEach { loss ->
                        MementoLossRow(loss)
                    }
                }
            }
        }
    }
}

/**
 * Renders one loss row per Appendix B (VERBATIM template), sorted oldest→newest
 * ([losses] arrives in [com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerDao.observeAll]
 * order — the sort is doctrine, §θ "oldest at top, newest at bottom"). [DimWhite],
 * slightly indented, small vertical gap between rows. Reduced row (Open Hand
 * sub-clause omission) when [MementoLoss.artist] OR [MementoLoss.firstHeldTs] is
 * absent — either alone is sufficient to drop the "Held by the Engine since..."
 * clause.
 */
@Composable
private fun MementoLossRow(loss: MementoLoss) {
    // Clause assembly is the pure [buildMementoLossLine] so the four Open-Hand
    // field-presence combinations carry a behavioral regression guard
    // (CodexScreenMementoMoriTest). Dates are pre-formatted here, keeping the builder
    // free of platform zone/locale dependencies.
    val text = buildMementoLossLine(
        title = loss.title,
        artist = loss.artist,
        heldOn = loss.firstHeldTs?.let { formatMementoDate(it) },
        lostOn = formatMementoDate(loss.detectedTs),
    )
    Text(
        text = text,
        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
        color = DimWhite,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, top = 4.dp, bottom = 4.dp),
    )
}

/**
 * `DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)` in the device default zone —
 * same formatter as the Memoriae Sacrae chrome (Appendix B doctrine).
 */
private fun formatMementoDate(epochMillis: Long): String =
    java.time.Instant.ofEpochMilli(epochMillis)
        .atZone(java.time.ZoneId.systemDefault())
        .toLocalDate()
        .format(java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.LONG))

/**
 * Assembles one loss row's text per Appendix B (VERBATIM template), taking
 * pre-formatted date strings so it is pure — no platform zone/locale dependency —
 * and unit-testable across the four Open-Hand field-presence combinations.
 *
 * **Open Hand — independent sub-clause drop.** Each optional clause drops on its OWN
 * absence: a known [artist] is kept even when [heldOn] is null, and vice-versa. Open
 * Hand silences only what was not witnessed; it never discards a witnessed field
 * because a different field is absent. Full form:
 * `'title' — artist. Held by the Engine since heldOn. Lost on lostOn.`
 */
internal fun buildMementoLossLine(
    title: String,
    artist: String?,
    heldOn: String?,
    lostOn: String,
): String {
    val artistClause = if (artist != null) " — $artist" else ""
    val heldClause = if (heldOn != null) " Held by the Engine since $heldOn." else ""
    return "'$title'$artistClause.$heldClause Lost on $lostOn."
}

