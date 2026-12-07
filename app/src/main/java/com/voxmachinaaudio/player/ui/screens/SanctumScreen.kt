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

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import com.voxmachinaaudio.player.ui.components.LuxBodyDivider
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.voxmachinaaudio.player.ui.components.BpPlaylistBullet
import com.voxmachinaaudio.player.ui.components.VoxScreenHeader
import com.voxmachinaaudio.player.ui.screens.sanctum.ChapterCodexAeterna
import com.voxmachinaaudio.player.ui.theme.Auramite
import com.voxmachinaaudio.player.ui.theme.AuramiteDim
import com.voxmachinaaudio.player.ui.theme.BadgeHeretical
import com.voxmachinaaudio.player.ui.theme.KindledApex
import com.voxmachinaaudio.player.ui.theme.LaurelBlue
import com.voxmachinaaudio.player.ui.theme.LaurelCautionary
import com.voxmachinaaudio.player.ui.theme.LaurelHeretical
import com.voxmachinaaudio.player.ui.theme.LaurelHereticalAubergine
import com.voxmachinaaudio.player.ui.theme.LaurelHereticalSulfur
import com.voxmachinaaudio.player.ui.theme.LaurelPenitentProstrate
import com.voxmachinaaudio.player.ui.theme.LaurelWarmWhite
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.LocalTextContrastColors
import com.voxmachinaaudio.player.ui.theme.OutfitFontFamily
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxScreenClass
import com.voxmachinaaudio.player.ui.viewmodel.DacCard
import com.voxmachinaaudio.player.ui.viewmodel.DacCompactEntry
import com.voxmachinaaudio.player.ui.viewmodel.DacLaurel
import com.voxmachinaaudio.player.ui.viewmodel.EarnedLaurel
import com.voxmachinaaudio.player.ui.viewmodel.HardwareAnnalState
import com.voxmachinaaudio.player.ui.viewmodel.HistogramRow
import com.voxmachinaaudio.player.ui.viewmodel.LaurelColor
import com.voxmachinaaudio.player.ui.viewmodel.ListenerLaurelsState
import com.voxmachinaaudio.player.ui.viewmodel.LongVigilState
import com.voxmachinaaudio.player.ui.viewmodel.RefrainState
import com.voxmachinaaudio.player.ui.viewmodel.SanctumViewModel
import com.voxmachinaaudio.player.ui.viewmodel.VigilLine
import com.voxmachinaaudio.player.ui.viewmodel.WitnessedAudibleState
import kotlinx.coroutines.launch
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.voxmachinaaudio.player.share.SanctumArchive
import com.voxmachinaaudio.player.share.SanctumArchiveIo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * One value per running process: a top-level property initialises once per class load, and a
 * process death loads the class afresh. Rotation and other configuration changes keep the
 * process, so they keep the value.
 */
internal val sanctumProcessToken: String = UUID.randomUUID().toString()

/**
 * The Sanctum's chapter pager state, bound to the running process.
 *
 * [rememberPagerState] files its page under a `rememberSaveable` key derived from the
 * composition position. Wrapping it in `key(processToken)` folds the token's value hash into
 * that position, so a page saved by a dead process is looked up under a key the new process
 * never writes, and the pager opens on Chapter I. Within one process the token is constant, so rotation keeps the chapter.
 *
 * The key is a String on purpose: Compose folds a non-enum key by `hashCode()`, and a String
 * hashes by its characters, so within a process the folded value is the same on every
 * composition. Only the pager is keyed; the welcome dialog's `hasFired` sentinel and every
 * other saveable in the screen keep their ordinary restoration.
 *
 * [processToken] is a parameter only so a test can stand in for "a different process".
 */
@Composable
internal fun rememberSanctumPagerState(
    processToken: String = sanctumProcessToken,
    pageCount: () -> Int,
): PagerState = key(processToken) { rememberPagerState(initialPage = 0, pageCount = pageCount) }

/**
 * Sanctum Anamnesium — the hidden interior surface.
 *
 * Six chapters (I–VI) in base posture rendered via [HorizontalPager]; a seventh
 * chapter (VII — The Threshold Page) is appended when [isReachingHandPagePresent]
 * is `true` (`sanctumUnlocked && firstAuguryFired`, in every build variant; no debug bypass).
 * Chapter VI — The Codex Aeterna — is a static listener-facing translation
 * of internal `Doctrine/`; sibling to (and distinct from) the Codex Machina
 * narrative surface. The Machina narrates; the Aeterna states. See
 * [com.voxmachinaaudio.player.ui.screens.sanctum.ChapterCodexAeterna].
 * Tab strip: [Row] of Material3 [FilterChip] pills per numeral, each at
 * [Modifier.weight]`(1f)` + [Modifier.minimumInteractiveComponentSize] for
 * the 48dp touch floor (Geometric Canon II.5).
 *
 * Tab state is session-ephemeral: process kill resets to Chapter I.
 * Rotation/config-change is preserved via
 * [rememberPagerState]'s built-in [rememberSaveable] behavior; the process binding that
 * makes a kill reset the chapter is [rememberSanctumPagerState].
 *
 * **[showWelcomeDialog]** — when `true` (unlock-path entry only), the welcome
 * AlertDialog fades in ~400ms after this composable composes. Set `false` on
 * all subsequent silent re-entries. Gated by `sanctum_unlocked` false→true
 * transition; fires exactly once per install lifetime.
 *
 * Navigation entry: [com.voxmachinaaudio.player.ui.navigation.Screen.Sanctum].
 * Route argument `showWelcome=true` triggers the welcome dialog.
 */
@Composable
fun SanctumScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * `true` on the unlock-path entry (Phase 3b welcome dialog). `false` on
     * all subsequent silent entries. Passed from the NavHost via the
     * `showWelcome` optional route argument.
     */
    showWelcomeDialog: Boolean = false,
    /**
     * `true` while the Veil-Welding overlay is still animating on top of the
     * Sanctum. The welcome dialog is suppressed until this flips to `false`,
     * so the AlertDialog (which renders in its own platform Window above the
     * activity Window) does not appear over the splitting facade halves.
     */
    weldActive: Boolean = false,
    /**
     * Ad-hoc debug flag: when `true`, every chapter renders against canned data from
     * [com.voxmachinaaudio.player.ui.screens.sanctum.FakeSanctumData] instead
     * of the live ViewModel StateFlows. Lets the visual layout be reviewed
     * without months of accumulated audible-hours.
     *
     * **Live call sites:** none. `MainActivity` does not wire the
     * `BuildConfig.DEBUG`-gated default because it
     * created a "what-you-see-is-not-what-you-sign" mismatch (debug
     * listeners saw FakeSanctumData on screen, but Unfurl/Preserve
     * read the real, often-empty DAO state). The parameter
     * and `FakeSanctumData` itself are retained in source as cold
     * scaffolding — flip to `true` in a one-off branch if you need to
     * re-do visual review against a dense Sanctum.
     */
    previewMode: Boolean = false,
    viewModel: SanctumViewModel = viewModel(),
    /**
     * `true` when the Sanctum unlock rite has been performed (10-tap Veil-welding).
     * Sourced from [com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore.sanctumUnlocked].
     */
    sanctumUnlocked: Boolean = false,
    /**
     * `true` when at least one Augury has ever been conferred on this device / archive.
     * Sourced from [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.auguryUnlockedFlow].
     */
    firstAuguryFired: Boolean = false,
    /**
     * 12-bit dot-discovery bitmap from [com.voxmachinaaudio.player.data.reliquarium.ReliquariumPreferenceStore].
     * Bit i set ⟺ dot i (clock-face position i) has been found. Default 0 (no dots found).
     */
    reliquariumDotsFoundBitmap: Int = 0,
    /**
     * Callback to persist a newly-found dot via
     * [com.voxmachinaaudio.player.data.reliquarium.ReliquariumPreferenceStore.setDotFound].
     * Only called for fresh bits (0→1 transitions); the composable guards on freshness
     * before invoking this.
     */
    onDotFound: suspend (bitIndex: Int) -> Unit = {},
    /**
     * `true` when the reliquarium trace-completion sentinel exists in `sanctum_events`
     * (EXISTS `axis='one_shot' value='reliquarium_traced'`). Sourced from
     * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao.reliquariumUnlockedFlow].
     *
     * When `true`: the tap-join gate is gone; the page shows the Memoriae Sacrae surface.
     * Re-joining is inert post-unlock
     * per "nothing re-locks".
     *
     * §SF1 carry: the sentinel travels in `.vox-annal` — the unlock survives a restore.
     */
    reliquariumUnlocked: Boolean = false,
    /**
     * Callback invoked on tap-join-gate success — all 12 dots joined in an unbroken
     * adjacent sequence. Caller writes the §SF1-carried sentinel
     * ([com.voxmachinaaudio.player.data.sanctum.SanctumWriter.recordReliquariumTraced]).
     * Invoked exactly once per successful join; idempotent on the writer side.
     *
     * The DB-layer sentinel retains the name `reliquarium_traced` for schema stability
     * ("traced" reads as the unlock rite completed).
     */
    onSealJoined: suspend () -> Unit = {},
    /**
     * **DEBUG-ONLY** callback forwarded to [com.voxmachinaaudio.player.ui.screens.sanctum.ChapterThresholdPage]
     * to re-arm the join puzzle after the chamber has been unlocked. In release builds
     * (`BuildConfig.DEBUG == false`) the long-press gesture that invokes this is never
     * composed, so this lambda is never called regardless of how it is wired. The default
     * `{}` keeps any call site that does not need re-arm support safe without change.
     */
    onDebugRearm: suspend () -> Unit = {},
) {
    val voxDims = LocalVoxDimensions.current
    val scope = rememberCoroutineScope()

    // rememberPagerState uses rememberSaveable internally — tab index survives
    // rotation/config-change. Process kill resets to initialPage = 0 (Chapter I)
    // so the Sanctum begins at the beginning. Since process-death restoration works
    // app-wide, the reset is made by
    // [rememberSanctumPagerState], which keys the pager on a per-process token.
    //
    // The page count, tab
    // numeral list, and when(page) content switch are THREE COUPLED SITES that must
    // change in lockstep. All three are gated on [reachingHandPagePresent] so a
    // 7-page pager never has a 6-chip strip or a missing branch (which would crash).
    //
    // [isReachingHandPagePresent]: page VII present iff xxviiiUnlocked, in every
    // build variant. No debug bypass: the genuine unlock requisites are the sole gate.
    val xxviiiUnlocked = sanctumUnlocked && firstAuguryFired
    val reachingHandPagePresent =
        com.voxmachinaaudio.player.ui.screens.sanctum.isReachingHandPagePresent(xxviiiUnlocked)

    val pagerState = rememberSanctumPagerState { if (reachingHandPagePresent) 7 else 6 }

    // Tab numeral labels — Roman I through VI (VII conditionally appended).
    // Page VII gets the "VII" tab chip and may overflow the strip; users swipe to reach it.
    val numerals = if (reachingHandPagePresent) {
        listOf("I", "II", "III", "IV", "V", "VI", "VII")
    } else {
        listOf("I", "II", "III", "IV", "V", "VI")
    }

    // ── Per-entry copy rotation ──────────────────────────────────────────────
    // Each Sanctum visit rolls a fresh set of chapter intros (one of three
    // variants per chapter) and a Long Vigil description set (one of two
    // variants for the §I row prose). Same logic as the doctrinal aphorism
    // at AdvancedDiagnosticsScreen.kt:876 — a top-level `private val` pool
    // of strings, `remember { POOL.random() }` once per composition entry.
    //
    // Hoisted to this screen-root scope (not per-chapter) because each pager
    // page composes/disposes as it scrolls into / out of beyondViewportPageCount;
    // a per-chapter `remember` would re-roll on every swipe-away-swipe-back.
    // Hoisting holds the choice stable for the duration of a single Sanctum
    // visit, then naturally resets on screen leave/re-enter when SanctumScreen
    // itself recomposes from scratch.
    val sanctumCopy = remember { rollSanctumCopy() }

    // Welcome dialog state: fires only on the unlock-path entry (showWelcomeDialog == true), and
    // exactly ONCE per app session even under weldActive bouncing or Activity recreation.
    // `weldActive` is a plain function parameter (not a `State<Boolean>`), so a lambda inside
    // snapshotFlow would capture its value at LaunchedEffect creation time and never observe later
    // values: snapshotFlow cannot track reads of captured Kotlin closure variables, only Compose
    // state reads. So the effect is keyed on weldActive instead.
    //
    // Mechanics:
    //   - `hasFired` (rememberSaveable Boolean) is a one-shot sentinel. Once the dialog has been
    //     shown, hasFired locks at true and survives both Compose recomposition AND
    //     Activity-recreation savedInstanceState (Bundle round-trip via the built-in mutableStateOf
    //     autoSaver). The dialog cannot re-fire after first fire under any state perturbation.
    //   - `LaunchedEffect(weldActive)` is keyed on weldActive — the lambda is RE-CREATED on each
    //     weldActive change, capturing the current value fresh each time. When weldActive
    //     transitions true → false, the previous coroutine is cancelled and a new one launches with
    //     a fresh lambda.
    //   - The early-return guards (`hasFired || !showWelcomeDialog || weldActive`) make the body
    //     idempotent across bounces. weldActive true → return immediately. weldActive false +
    //     hasFired=true → return immediately. Only the first true→false transition with
    //     hasFired=false proceeds to delay + fire.
    //
    // Rotation behavior: dialogVisible is `remember` (not saveable). On rotation mid-dialog, the
    // dialog vanishes; hasFired=true keeps the LaunchedEffect from re-firing, so the dialog stays
    // gone. Sanctum is already unlocked (sanctum_unlocked=true in DataStore by tap-10 grant); re-entry
    // is silent, accepting process-death-mid-dialog as "the one-time ceremonial gesture, gone."
    // Rotation-loss is a sibling to process-death-loss.
    //
    // Z-order preservation: the `weldActive` guard inside the body ensures the 400ms compose-settle
    // delay does NOT start until weldActive=false. The AlertDialog (which renders in its own platform
    // Window above the activity Window) cannot appear over the splitting Veil-Welding facade halves.
    var dialogVisible by remember { mutableStateOf(false) }
    // Animatable held as remembered state — LaunchedEffect drives it; the Compose
    // snapshot system reads .value in every frame, triggering recomposition as it
    // animates. Pattern mirrors VeilWelding.kt and other Animatable usages in Vox.
    val dialogAlpha = remember { androidx.compose.animation.core.Animatable(0f) }
    // One-shot sentinel — see KDoc above. rememberSaveable for Activity recreation.
    var hasFired by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(weldActive) {
        if (hasFired || !showWelcomeDialog || weldActive) return@LaunchedEffect
        // ~400ms compose-settle delay after weld clear, then fade-in over 400ms.
        kotlinx.coroutines.delay(400L)
        hasFired = true
        dialogVisible = true
        dialogAlpha.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = 400),
        )
    }

    // Welcome AlertDialog — Forge acknowledges inquisitiveness.
    // Fires exactly once: unlock-path entry only (showWelcomeDialog == true).
    // auramiteBorder + VoxDialogTitle per Geometric Canon.
    if (dialogVisible) {
        AlertDialog(
            onDismissRequest = { dialogVisible = false },
            containerColor = MatteBlack,
            modifier = Modifier
                .auramiteBorder()
                .alpha(dialogAlpha.value),
            title = { VoxDialogTitle("Welcome...") },
            text = {
                // Locked welcome copy.
                // "Sanctum Anamnesium" rendered bold inline.
                Text(
                    text = buildAnnotatedString {
                        append("The Forge notes your inquisitiveness with approval. Your reward — entrance into the ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("Sanctum Anamnesium")
                        }
                        append(", the Sanctum of Holy Recall, where your faith and your deeds are recorded in full.")
                    },
                    color = SoftWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                TextButton(onClick = { dialogVisible = false }) {
                    Text(
                        text = "Approach the Annal",
                        color = WarmWhiteAccent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }

    // ── Fly-the-Standard state + dialog (share-half)
    // Listener-consent gesture: submitting the name IS the
    // consent to commit the current Sanctum state to a card.
    //
    // Pipeline:
    //   name (normalised) → viewModel.buildShareSnapshot (LIVE Sanctum)
    //   → SanctumShareRenderer.renderToPdf
    //   → SanctumShareWriter.writePdfToMediaStore (MediaStore.Downloads,
    //     RELATIVE_PATH "Download/")
    //   → SanctumShareWriter.buildShareIntent (application/pdf)
    //   → startActivity(createChooser)
    var showFlyDialog by remember { mutableStateOf(false) }
    var flyNameInput by remember { mutableStateOf("") }
    var flyInFlight by remember { mutableStateOf(false) }
    val flyDialogContext = LocalContext.current
    if (showFlyDialog) {
        AlertDialog(
            onDismissRequest = {
                if (!flyInFlight) {
                    showFlyDialog = false
                    flyNameInput = ""
                }
            },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Unfurl the Banners") },
            text = {
                // Canonical dialog-height + scroll pattern (CleanupDuplicatesDialog.kt:62).
                Column(
                    modifier = Modifier
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = buildAnnotatedString {
                            append("To unfurl your banners is to ")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("commit the Anamnesium's present state to an immutable record")
                            }
                            append(" — your name, your hours, your accolades, sealed in a document and stamped with the Forge's hallmark.\n\nDeclare the name under which the record shall be borne:")
                        },
                        color = SoftWhite,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(modifier = Modifier.height(voxDims.spacerMd))
                    OutlinedTextField(
                        value = flyNameInput,
                        onValueChange = { flyNameInput = it },
                        singleLine = true,
                        enabled = !flyInFlight,
                        placeholder = {
                            Text(
                                text = "Listener's name",
                                color = DimWhite,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = SoftWhite),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                            focusedTextColor = SoftWhite,
                            unfocusedTextColor = SoftWhite,
                            focusedIndicatorColor = WarmWhiteAccent,
                            unfocusedIndicatorColor = DimWhite,
                            cursorColor = WarmWhiteAccent,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !flyInFlight && flyNameInput.isNotBlank(),
                    onClick = {
                        val normalized = com.voxmachinaaudio.player.share.SanctumShareWriter
                            .normalizeName(flyNameInput)
                        if (normalized == null) {
                            android.widget.Toast.makeText(
                                flyDialogContext,
                                "The name yields no glyphs the Forge can stamp.",
                                android.widget.Toast.LENGTH_SHORT,
                            ).show()
                            return@TextButton
                        }
                        flyInFlight = true
                        scope.launch {
                            try {
                                val snapshot = viewModel.buildShareSnapshot(
                                    name = normalized,
                                    issuedEpochSec = System.currentTimeMillis() / 1000L,
                                )
                                // Bound the renderer's wall-clock so mid-render-background never leaves the dialog hung. The
                                // happy path completes in a few seconds; 15s ceiling is generous slack
                                // for rich Sanctums on cold-cache devices.
                                val pdfBytes = kotlinx.coroutines.withTimeout(15_000L) {
                                    com.voxmachinaaudio.player.share.SanctumShareRenderer
                                        .renderToPdf(
                                            context = flyDialogContext,
                                            snapshot = snapshot,
                                        )
                                }
                                val uri = com.voxmachinaaudio.player.share.SanctumShareWriter
                                    .writePdfToMediaStore(flyDialogContext, pdfBytes)
                                val intent = com.voxmachinaaudio.player.share.SanctumShareWriter
                                    .buildShareIntent(uri)
                                flyDialogContext.startActivity(
                                    android.content.Intent.createChooser(intent, "Unfurl the Banners"),
                                )
                                showFlyDialog = false
                                flyNameInput = ""
                            } catch (t: Throwable) {
                                // Rethrow CancellationException so structured-concurrency parent-cancellation propagates.
                                // Toast on a destroyed activity is also avoided — when the parent cancels, the coroutine exits
                                // before reaching the Toast.
                                if (t is kotlinx.coroutines.CancellationException) throw t
                                android.util.Log.e("SanctumShare", "Strike-the-Seal failed", t)
                                android.widget.Toast.makeText(
                                    flyDialogContext,
                                    "The seal could not be struck: ${t.message ?: "unknown error"}",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                            } finally {
                                flyInFlight = false
                            }
                        }
                    },
                ) {
                    Text(
                        text = if (flyInFlight) "Striking..." else "Strike the Seal",
                        color = WarmWhiteAccent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !flyInFlight,
                    onClick = {
                        showFlyDialog = false
                        flyNameInput = ""
                    },
                ) {
                    Text(
                        text = "Not yet",
                        color = DimWhite,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }

    // ── Archive Export/Import state ─────
    //
    // Two SAF launchers wired here:
    //   - preserveLauncher: ActivityResultContracts.CreateDocument, returns a
    //     content:// uri the listener-chosen save location resolves to. The
    //     pending sealed bytes are then written via openOutputStream.
    //   - restoreLauncher: ActivityResultContracts.OpenDocument, returns a
    //     content:// uri the listener-chosen .vox-annal resolves to. Bytes
    //     are previewed (decrypt + parse, no DB mutation) then routed into
    //     the destructive-overwrite consent dialog.
    //
    // Filename pattern: `vox-sanctum-YYYY-MM-DD.vox-annal`. The .vox-annal
    // extension is advisory — SAF doesn't enforce MIME on .vox-annal files,
    // and the archive's magic bytes (VANL) are the real seal-check anchor.
    var preserveInFlight by remember { mutableStateOf(false) }
    var restoreInFlight by remember { mutableStateOf(false) }
    var pendingArchiveBytes by remember { mutableStateOf<ByteArray?>(null) }
    var pendingRestoreArchive by remember { mutableStateOf<SanctumArchive?>(null) }
    val archiveContext = LocalContext.current

    val preserveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri ->
        val bytes = pendingArchiveBytes
        pendingArchiveBytes = null
        if (uri == null || bytes == null) {
            preserveInFlight = false
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                archiveContext.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    ?: throw java.io.IOException("could not open output stream")
                android.widget.Toast.makeText(
                    archiveContext,
                    "Annals sealed.",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                android.util.Log.e("SanctumArchive", "Preserve failed", t)
                android.widget.Toast.makeText(
                    archiveContext,
                    "Sealing failed: ${t.message ?: "unknown error"}",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            } finally {
                preserveInFlight = false
            }
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) {
            restoreInFlight = false
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                val bytes = archiveContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw java.io.IOException("could not open input stream")
                when (val preview = viewModel.previewArchive(bytes)) {
                    is SanctumArchiveIo.ImportPreview.Ok ->
                        pendingRestoreArchive = preview.archive
                    is SanctumArchiveIo.ImportPreview.SealFailed ->
                        android.widget.Toast.makeText(
                            archiveContext,
                            "The archive's stamp does not match this Engine's seal.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    is SanctumArchiveIo.ImportPreview.Malformed ->
                        android.widget.Toast.makeText(
                            archiveContext,
                            "The Forge does not recognize this artifact as one of its Annals.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    is SanctumArchiveIo.ImportPreview.SchemaTooNew ->
                        android.widget.Toast.makeText(
                            archiveContext,
                            "This archive was struck by a newer Engine (v${preview.archiveVersion}). Update Vox and try again.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                    is SanctumArchiveIo.ImportPreview.SchemaTooOld ->
                        android.widget.Toast.makeText(
                            archiveContext,
                            "This archive was struck under an older Sanctum spine (v${preview.archiveVersion}); the current Engine speaks v${preview.appVersion}. Pre-rite archives are not restorable.",
                            android.widget.Toast.LENGTH_LONG,
                        ).show()
                }
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                android.util.Log.e("SanctumArchive", "Restore preview failed", t)
                android.widget.Toast.makeText(
                    archiveContext,
                    "Could not read archive: ${t.message ?: "unknown error"}",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            } finally {
                restoreInFlight = false
            }
        }
    }

    // ── Preserve the Annals — listener-mediated SAF export of the full
    // Sanctum substrate, sealed under the Engine's hallmark.
    var showPreserveDialog by remember { mutableStateOf(false) }
    if (showPreserveDialog) {
        AlertDialog(
            onDismissRequest = { showPreserveDialog = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Preserve the Annals") },
            text = {
                // Wrapped in a height-capped scrolling Column — the explanatory
                // body runs ~7 lines at typical font scale and would otherwise
                // overflow the AlertDialog's natural height (CleanupDuplicatesDialog.kt:62).
                androidx.compose.foundation.layout.Column(
                    modifier = Modifier
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                Text(
                    text = buildAnnotatedString {
                        append("As covenanted, ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("the Engine makes no outward call")
                        }
                        append(". Nothing of your audible record leaves this device — not to cloud, not to backup, not to any server bearing the Forge's name. The Annals you have built live solely on this machine.\n\nTherefore: should you uninstall the Engine, should your device be lost, should the data be cleared by any hand — your Sanctum is consigned to the ashes of unwritten history. The Forge keeps no copy.\n\nThe Fabricator-Primus recommends, should you care for the record, the periodic sealing of your Annals to an encrypted archive — a ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(".vox-annal")
                        }
                        append(" file you yourself preserve, on cloud or removable storage of your own choosing. The archive is sealed under the Forge's own hallmark, that no false record may be smuggled back into the Sanctum. It may be re-consecrated to any future Engine to restore your record in full.")
                    },
                    color = SoftWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !preserveInFlight,
                    onClick = {
                        preserveInFlight = true
                        scope.launch {
                            try {
                                // listenerName="" is intentional — the archive carries
                                // no listener-facing display name. The field exists in
                                // the wire format for forward-compat (future
                                // multi-listener-on-one-device scenarios), but the
                                // current restore-consent dialog identifies archives by
                                // issued-date + row counts, not by stamped name.
                                val bytes = viewModel.exportArchive(listenerName = "")
                                pendingArchiveBytes = bytes
                                showPreserveDialog = false
                                val stamp = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
                                preserveLauncher.launch("vox-sanctum-$stamp.vox-annal")
                            } catch (t: Throwable) {
                                if (t is kotlinx.coroutines.CancellationException) throw t
                                android.util.Log.e("SanctumArchive", "Collect+seal failed", t)
                                android.widget.Toast.makeText(
                                    archiveContext,
                                    "Sealing failed: ${t.message ?: "unknown error"}",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                                preserveInFlight = false
                            }
                        }
                    },
                ) {
                    Text(
                        text = if (preserveInFlight) "Sealing..." else "Seal the Annals",
                        color = WarmWhiteAccent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !preserveInFlight,
                    onClick = { showPreserveDialog = false },
                ) {
                    Text(
                        text = "Not yet",
                        color = DimWhite,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }

    // ── Restore the Archives — listener-mediated SAF import. File pick →
    // decrypt/parse preview → destructive-overwrite consent dialog → commit.
    var showRestoreDialog by remember { mutableStateOf(false) }
    if (showRestoreDialog) {
        AlertDialog(
            onDismissRequest = { showRestoreDialog = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Restore the Archives") },
            text = {
                androidx.compose.foundation.layout.Column(
                    modifier = Modifier
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                Text(
                    text = buildAnnotatedString {
                        append("The Forge accepts a previously-sealed archive — a ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(".vox-annal")
                        }
                        append(" file you yourself preserved — and re-consecrates its contents to this Engine. The Sanctum on this machine ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("will be overwritten")
                        }
                        append(" by the archive's record; the listener decides which past stands as canon.\n\nRestoration is hand-mediated: the listener selects the file, and witnesses the consent prompt before any local state is replaced. The Forge verifies its own seal upon the archive — ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                            append("any archive whose stamp does not match this Engine's hallmark is refused")
                        }
                        append(", that no falsified record may pass back into the Sanctum.")
                    },
                    color = SoftWhite,
                    style = MaterialTheme.typography.bodyMedium,
                )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !restoreInFlight,
                    onClick = {
                        restoreInFlight = true
                        showRestoreDialog = false
                        restoreLauncher.launch(arrayOf("*/*"))
                    },
                ) {
                    Text(
                        text = if (restoreInFlight) "Opening..." else "Choose Archive",
                        color = WarmWhiteAccent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !restoreInFlight,
                    onClick = { showRestoreDialog = false },
                ) {
                    Text(
                        text = "Not yet",
                        color = DimWhite,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }

    // ── Restore-consent dialog — appears AFTER preview decryption succeeds.
    // Shows the archive's issued date + row counts so the listener can verify
    // they're overwriting with the intended record before destructive commit.
    val pendingArchive = pendingRestoreArchive
    if (pendingArchive != null) {
        val issuedStamp = remember(pendingArchive.issuedSec) {
            SimpleDateFormat("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.format(Date(pendingArchive.issuedSec * 1000L))
        }
        var commitInFlight by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = {
                if (!commitInFlight) pendingRestoreArchive = null
            },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Replace the Annals?") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 480.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        text = buildAnnotatedString {
                            append("The archive's seal is verified. Upon your confirmation, the Sanctum on this device will be ")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("overwritten in full")
                            }
                            append(" — there is no undo.\n\nThis archive carries:\n  •  Struck: $issuedStamp\n  •  ${pendingArchive.events.size} Sanctum events\n  •  schema v${pendingArchive.schemaVersion} (${pendingArchive.kid})\n\nA word of caution: ")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("still the Engine before sealing the restoration")
                            }
                            append(" — pause any active playback, decline to open the Codex or Integrity panel, and refrain from triggering a library scan. The Engine's record-keepers continue to write across each of these gestures and their writes may resume against the new Annals out of step with their state if they are not first stilled.\n\nA second word: the Refrain — your most-returned albums, artists, and tracks — is bound to your library cache, which the restoration does ")
                            withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                                append("not")
                            }
                            append(" touch. If this archive was sealed on the same install, the Refrain returns intact once the library is re-scanned. If the archive came from another install whose library does not overlap this one, the underlying play counts survive but their names will not surface until the libraries align.")
                        },
                        color = SoftWhite,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !commitInFlight,
                    onClick = {
                        commitInFlight = true
                        scope.launch {
                            try {
                                viewModel.commitArchiveRestore(pendingArchive)
                                pendingRestoreArchive = null
                                android.widget.Toast.makeText(
                                    archiveContext,
                                    "The Annals are restored.",
                                    android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            } catch (t: Throwable) {
                                if (t is kotlinx.coroutines.CancellationException) throw t
                                android.util.Log.e("SanctumArchive", "Restore commit failed", t)
                                android.widget.Toast.makeText(
                                    archiveContext,
                                    "Restoration failed: ${t.message ?: "unknown error"}",
                                    android.widget.Toast.LENGTH_LONG,
                                ).show()
                                // Clear pending archive so the consent dialog doesn't
                                // linger with stale "seal verified" body text after
                                // a commit failure.
                                pendingRestoreArchive = null
                            } finally {
                                commitInFlight = false
                            }
                        }
                    },
                ) {
                    Text(
                        text = if (commitInFlight) "Restoring..." else "Overwrite",
                        color = WarmWhiteAccent,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !commitInFlight,
                    onClick = { pendingRestoreArchive = null },
                ) {
                    Text(
                        text = "Not yet",
                        color = DimWhite,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            },
        )
    }

    Column(modifier = modifier.fillMaxSize()) {
        // ── Screen header — VoxScreenHeader per registry.H1 ─────────────────────
        // Trailing share icon mirrors AdvancedDiagnosticsScreen.kt:178 export
        // pattern (registry.H13 trailing-slot). Material default 48dp touch
        // target per registry.B2; no .size() override.
        //
        // Trailing share icon anchors a DropdownMenu with three options:
        //   - "Preserve the Annals" — SAF export of the sealed Sanctum archive
        //   - "Restore the Archives" — SAF import + destructive-overwrite
        //   - "Unfurl the Banners" — PDF Listener's Card share
        //
        // Personal-archive rites (Preserve / Restore) are separated from the
        // public-share rite (Unfurl) by a HorizontalDivider per the menu body.
        // Inline trailing-slot icons would crowd
        // Compact phone width; collapsing into a dropdown anchored to a
        // single icon is the right pattern across screen classes.
        var sanctumMenuExpanded by remember { mutableStateOf(false) }
        VoxScreenHeader(
            title = "SANCTUM ANAMNESIUM",
            onBack = onBack,
            floating = false,
            trailingContent = {
                Box {
                    IconButton(onClick = { sanctumMenuExpanded = true }) {
                        Icon(
                            Icons.Filled.Share,
                            contentDescription = "Sanctum actions",
                            tint = WarmWhiteAccent,
                        )
                    }
                    DropdownMenu(
                        expanded = sanctumMenuExpanded,
                        onDismissRequest = { sanctumMenuExpanded = false },
                        containerColor = MatteBlack,
                        modifier = Modifier.auramiteBorder(),
                    ) {
                        // ── Personal-archive rites (paired) ──
                        // Re-entry guard: both items are disabled while any
                        // Preserve / Restore flow is mid-flight, so the
                        // listener cannot stack a second SAF intent or
                        // overwrite `pendingArchiveBytes` mid-encode.
                        val archiveBusy = preserveInFlight || restoreInFlight ||
                            pendingArchiveBytes != null || pendingRestoreArchive != null
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Preserve the Annals",
                                    color = SoftWhite,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            },
                            enabled = !archiveBusy,
                            onClick = {
                                sanctumMenuExpanded = false
                                showPreserveDialog = true
                            },
                            colors = MenuDefaults.itemColors(textColor = SoftWhite),
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Restore the Archives",
                                    color = SoftWhite,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            },
                            enabled = !archiveBusy,
                            onClick = {
                                sanctumMenuExpanded = false
                                showRestoreDialog = true
                            },
                            colors = MenuDefaults.itemColors(textColor = SoftWhite),
                        )
                        // ── Divider: separates personal-archive rites from
                        // the public-share gesture below.
                        HorizontalDivider(
                            color = WarmWhiteAccent.copy(alpha = 0.22f),
                            thickness = 1.dp,
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Unfurl the Banners",
                                    color = SoftWhite,
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                            },
                            onClick = {
                                sanctumMenuExpanded = false
                                showFlyDialog = true
                            },
                            colors = MenuDefaults.itemColors(textColor = SoftWhite),
                        )
                    }
                }
            },
        )

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // ── Roman numeral tab pills (DspScreen pattern) ─────────────────────────
        // The bespoke "Roman numeral + Auramite dot"
        // indicator has no precedent elsewhere in Vox — adopt the canonical
        // FilterChip pill row used by DspScreen.kt:160–208 instead. Five equal-
        // width chips with single-letter labels (I…V) carry the same selection
        // semantics. spacerXs horizontal row padding matches DSP.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = voxDims.spacerXs),
            horizontalArrangement = Arrangement.spacedBy(voxDims.spacerXs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            numerals.forEachIndexed { index, numeral ->
                val isActive = pagerState.currentPage == index
                FilterChip(
                    selected = isActive,
                    onClick = {
                        scope.launch { pagerState.animateScrollToPage(index) }
                    },
                    label = {
                        Text(
                            text = numeral,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        // Material3 FilterChip default height is 32dp; without this modifier the vertical touch target falls below
                        // Canon II.5's 48dp floor on the primary Sanctum navigation control. minimumInteractiveComponentSize
                        // pads the touchable bounds without altering the visible chip rendering.
                        .minimumInteractiveComponentSize(),
                )
            }
        }

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // ── HorizontalPager — six chapters (I–VI) + optional seventh (VII) ─────
        // beyondViewportPageCount = 1: compose one neighbor for swipe smoothness.
        // Each chapter subscribes its own StateFlow; WhileSubscribed(5000) in the
        // ViewModel tears down data 5s after the pager moves past the chapter.
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize(),
            beyondViewportPageCount = 1,
        ) { page ->
            when (page) {
                0 -> {
                    val state = if (previewMode) {
                        com.voxmachinaaudio.player.ui.screens.sanctum.FakeSanctumData.longVigil
                    } else {
                        viewModel.longVigilState.collectAsStateWithLifecycle().value
                    }
                    ChapterLongVigil(
                        state = state,
                        intro = sanctumCopy.longVigilIntro,
                        vigilDescriptions = sanctumCopy.vigilDescriptions,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                1 -> {
                    val state = if (previewMode) {
                        com.voxmachinaaudio.player.ui.screens.sanctum.FakeSanctumData.witnessedAudible
                    } else {
                        viewModel.witnessedAudibleState.collectAsStateWithLifecycle().value
                    }
                    ChapterWitnessedAudible(
                        state = state,
                        intro = sanctumCopy.witnessedAudibleIntro,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                2 -> {
                    val state = if (previewMode) {
                        com.voxmachinaaudio.player.ui.screens.sanctum.FakeSanctumData.hardwareAnnal
                    } else {
                        viewModel.hardwareAnnalState.collectAsStateWithLifecycle().value
                    }
                    ChapterHardwareAnnal(
                        state = state,
                        intro = sanctumCopy.hardwareAnnalIntro,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                3 -> {
                    val state = if (previewMode) {
                        com.voxmachinaaudio.player.ui.screens.sanctum.FakeSanctumData.refrain
                    } else {
                        viewModel.refrainState.collectAsStateWithLifecycle().value
                    }
                    ChapterRefrain(
                        state = state,
                        intro = sanctumCopy.refrainIntro,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                4 -> {
                    val state = if (previewMode) {
                        com.voxmachinaaudio.player.ui.screens.sanctum.FakeSanctumData.listenerLaurels
                    } else {
                        viewModel.listenerLaurelsState.collectAsStateWithLifecycle().value
                    }
                    ChapterListenerLaurels(
                        state = state,
                        intro = sanctumCopy.listenerLaurelsIntro,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                5 -> {
                    // §VI — The Codex Aeterna. Static content, no ViewModel subscription.
                    ChapterCodexAeterna(modifier = Modifier.fillMaxSize())
                }
                6 -> {
                    // §VII — The Threshold Page. Hidden dot-discovery puzzle substrate.
                    // Only reachable when [reachingHandPagePresent] is true — the pager
                    // count is 7 iff this page is present; the branch cannot execute
                    // on a 6-page pager (page indices 0..5).
                    //
                    // Tap-join gate routes each zone tap to discovery or join
                    // depending on armed state. When reliquariumUnlocked is true, shows
                    // the Memoriae Sacrae surface via the Option-C dissolve.
                    val memoriaeSacrae =
                        viewModel.memoriaeSacraeState.collectAsStateWithLifecycle().value
                    com.voxmachinaaudio.player.ui.screens.sanctum.ChapterThresholdPage(
                        dotsFoundBitmap = reliquariumDotsFoundBitmap,
                        reliquariumUnlocked = reliquariumUnlocked,
                        onDotFound = onDotFound,
                        onSealJoined = onSealJoined,
                        onDebugRearm = onDebugRearm,
                        memoriaeSacrae = memoriaeSacrae,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

// ── Private chapter Composables ──────────────────────────────────────────────
//
// Each chapter:
//   - LazyColumn with horizontal + vertical padding via voxDims tokens
//   - Chapter header text (small caps style, bodyMedium, DimWhite, Medium weight)
//   - Lux underline reproducing VoxScreenHeader.kt:554-567 exactly:
//       fillMaxWidth(0.3f), height(1.dp), horizontalGradient of WarmWhiteAccent
//       with alpha 0f → 0.5f → 0f, plus 2.dp sentinel spacer above.
//     registry.H5-Sanctum: the Sanctum surface is explicitly exempt from the
//     "lux underline is screen-header only" canon. Each of the six Sanctum
//     chapter heads reproduces this lux pattern (§VI reproduces it locally
//     in sanctum/CodexAeternaContent.kt).
//   - Placeholder text for Phase 2b/2c/2d data wiring

/**
 * §1 — The Long Vigil chapter.
 *
 * Renders ten Engine-service stat blocks from [LongVigilState.Ready] via
 * [LongVigilState.Ready.toDisplayLines]. Each block stacks a prominent
 * `headlineMedium` numeric value over a `bodyMedium` descriptive phrase,
 * centered. The state class carries the raw counts; formatting (thousands
 * separators, `H hours M minutes` long form) is applied at projection time.
 *
 * registry.H5-Sanctum: lux underline on chapter head per Sanctum exemption.
 */
@Composable
private fun ChapterLongVigil(
    state: LongVigilState,
    intro: String,
    vigilDescriptions: List<String>,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            horizontal = voxDims.horizontalPadding,
            vertical = voxDims.spacerMd,
        ),
    ) {
        item { ChapterHeader(title = "THE LONG VIGIL") }
        item { Spacer(modifier = Modifier.height(voxDims.spacerSm)) }
        item {
            ChapterIntro(text = intro)
        }
        item { Spacer(modifier = Modifier.height(voxDims.spacerLg)) }
        when (state) {
            is LongVigilState.Loading -> item { ChapterLoadingText() }
            is LongVigilState.Empty -> item {
                // §1 empty state — manuscript register, mirrors §2 / §3 / §5.
                Text(
                    text = "The vigil has not yet been kept.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalTextContrastColors.current.secondary,
                    fontStyle = FontStyle.Italic,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = voxDims.spacerLg),
                )
            }
            is LongVigilState.Ready -> {
                // Project the named-field domain state to display rows at the
                // UI layer. The state class
                // carries raw counts; toDisplayLines formats them and pairs
                // each with a description from the session-rolled variant set
                // (length-10 == VIGIL_ROW_COUNT, parallel-indexed; see SanctumCopy / rollSanctumCopy).
                val displayLines = state.toDisplayLines(vigilDescriptions)
                items(displayLines.size) { index ->
                    VigilStatBlock(line = displayLines[index])
                    if (index < displayLines.size - 1) {
                        Spacer(modifier = Modifier.height(voxDims.spacerMd))
                    }
                }
            }
        }
    }
}

/**
 * A single §1 Long Vigil stat block.
 *
 * Two-line stacked layout:
 *   [number — titleLarge, SoftWhite, prominent]
 *   [description — bodyMedium, DimWhite]
 *
 * Both lines are centered horizontally. The number prints large so the value
 * reads first; the description follows as the explanatory phrase. No literal
 * dash separator (the line break carries the same semantic).
 */
@Composable
private fun VigilStatBlock(
    line: VigilLine,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = line.number,
            style = MaterialTheme.typography.headlineMedium,
            color = SoftWhite,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = line.description,
            style = MaterialTheme.typography.bodyMedium,
            color = DimWhite,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * §2 — The Witnessed Audible chapter.
 *
 * Renders two pipeline-peek-style sub-tables: Format and Fidelity.
 * Table style reproduces [com.voxmachinaaudio.player.ui.components.RenderPipelineCard]
 * exactly — DimWhite 8sp Outfit column headers, 0.5dp Auramite-gradient hairline,
 * Monospace 9sp tabular numerals as in the sibling table rows of that card.
 *
 * Empty state (zero total audible-hours): *"The wire has not yet borne sound."*
 *
 * registry.H5-Sanctum: lux underline on chapter head per Sanctum exemption.
 */
@Composable
internal fun ChapterWitnessedAudible(
    state: WitnessedAudibleState,
    intro: String,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            horizontal = voxDims.horizontalPadding,
            vertical = voxDims.spacerMd,
        ),
    ) {
        item { ChapterHeader(title = "THE WITNESSED AUDIBLE") }
        item { Spacer(modifier = Modifier.height(voxDims.spacerSm)) }
        item {
            ChapterIntro(text = intro)
        }
        item { Spacer(modifier = Modifier.height(voxDims.spacerLg)) }
        when (state) {
            is WitnessedAudibleState.Loading -> item { ChapterLoadingText() }
            is WitnessedAudibleState.Empty -> item {
                // §2 empty state — manuscript register.
                Text(
                    text = "The wire has not yet borne sound.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalTextContrastColors.current.secondary,
                    fontStyle = FontStyle.Italic,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = voxDims.spacerLg),
                )
            }
            is WitnessedAudibleState.Ready -> {
                item {
                    AudibleSubTable(
                        label = "Format",
                        rows = state.formatRows,
                    )
                }
                item {
                    Spacer(modifier = Modifier.height(voxDims.spacerMd))
                }
                // Fidelity sub-table — covenant policy rows first, then the two
                // set-apart wayward rows ("Heretical", "Penitent") after a
                // registry.M1.1 lux-underline divider (C3).
                // Caller-side split chosen over a setApartAfterIndex
                // param on AudibleSubTable — cleaner: the two groups have distinct
                // visual treatments (rowTint differs) and the divider lives here.
                //
                // Visibility rules (all-wayward path):
                //   covenant table : only when covenantFidelityRows.isNotEmpty()
                //   divider        : only when BOTH groups are non-empty (something above + below)
                //   wayward table  : only when waywardFidelityRows.isNotEmpty()
                val covenantFidelityRows = state.fidelityRows.filter { !it.setApart }
                val waywardFidelityRows = state.fidelityRows.filter { it.setApart }
                if (covenantFidelityRows.isNotEmpty()) {
                    item {
                        AudibleSubTable(
                            label = "Fidelity",
                            rows = covenantFidelityRows,
                        )
                    }
                }
                if (covenantFidelityRows.isNotEmpty() && waywardFidelityRows.isNotEmpty()) {
                    // registry.S2 spacer above divider — voxDims.spacerXs (no hardcoded dp).
                    item { Spacer(modifier = Modifier.height(voxDims.spacerXs)) }
                    // registry.M1.1 canonical lux divider (WarmWhiteAccent, 1.dp),
                    // the shared LuxBodyDivider. An Auramite/0.5dp variant exists but is not in use.
                    item { LuxBodyDivider() } // registry.M1.1
                    // registry.S2 spacer below divider — voxDims.spacerSm.
                    item { Spacer(modifier = Modifier.height(voxDims.spacerSm)) }
                }
                if (waywardFidelityRows.isNotEmpty()) {
                    item {
                        // Set-apart rows rendered with BadgeHeretical tint (registry.C1;
                        // semantically correct on a fidelity-adjacent surface).
                        // No sub-table header AND no column header (showColumnHeader=false) —
                        // the divider + tint declare the separation; the Hours/Share header
                        // renders once under the covenant group.
                        AudibleSubTable(
                            label = "",
                            rows = waywardFidelityRows,
                            rowTint = BadgeHeretical,
                            showColumnHeader = false,
                        )
                    }
                }
            }
        }
    }
}

/**
 * A single §2 Witnessed Audible sub-table (Format or Fidelity).
 *
 * Layout matches [com.voxmachinaaudio.player.ui.components.RenderPipelineCard] exactly:
 * - Sub-table label: OutfitFontFamily, 8.sp, DimWhite, NO italic
 * - Column headers row (Hours | Share): same 8.sp Outfit DimWhite style
 * - 0.5dp Auramite-gradient hairline beneath headers (RenderPipelineCard:779-794)
 * - Data rows: label left ([rowTint] or SoftWhite bodyMedium), hours right
 *   (Monospace 9sp Medium same color), share right of hours (Monospace 9sp Medium DimWhite)
 *
 * [rowTint] — optional label color override. Null → `SoftWhite` (default for all
 * covenant rows). Pass [BadgeHeretical] for the set-apart wayward row groups.
 * Does NOT affect the Share column, which is always [DimWhite] (registry.C1).
 *
 * [showColumnHeader] — when false, the "Hours | Share" column-header row and its
 * Auramite hairline are suppressed; the data rows render directly. The set-apart
 * wayward group passes false so the column header appears only once (under the
 * covenant group). The covenant/Format tables pass true.
 *
 * Zero-hour rows are filtered at the ViewModel layer before reaching here.
 * [rowTint] + [showColumnHeader] serve set-apart rendering (C3);
 * the caller-side split in [ChapterWitnessedAudible] separates
 * covenant from wayward rows with an M1.1 lux-underline divider.
 */
@Composable
private fun AudibleSubTable(
    label: String,
    rows: List<HistogramRow>,
    modifier: Modifier = Modifier,
    rowTint: Color? = null,
    showColumnHeader: Boolean = true,
) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = modifier.fillMaxWidth()) {
        // Sub-table label as a centered subheader with lux underline (matches
        // §3 device subheaders for consistency).
        // When label is empty (set-apart wayward group — declared by the caller's
        // divider block), the subheader is suppressed entirely so no ghost space
        // appears above the data rows.
        if (label.isNotEmpty()) {
            ChapterSubHeader(
                title = label,
                style = MaterialTheme.typography.titleSmall,
                color = WarmWhiteAccent,
            )
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
        }

        // Column widths are fixed dp so the Hours/Share columns stay vertically
        // aligned across all screen classes. Label gets the residual weight(1f).
        // Right-edge alignment within each numeric column (TextAlign.End) means
        // the digits stack column-rule-clean even when row values span 1–4
        // characters ("3.1" vs "187.4"). Header row uses the SAME widths.
        // Columns must align; font size may scale.
        // Bucket-derived widths: Compact 64/56, Regular 76/64, Large 88/72.
        //
        // registry.S1 single-use exemption: these `when (voxDims.screenClass)`
        // blocks are inline rather than promoted to VoxDimensions tokens because
        // they govern a single diagnostic surface (Sanctum §II) with no second
        // caller. If a sibling table ever consumes the same column geometry,
        // promote both fields to voxDims.
        // XLarge/XXLarge fall through to the Large
        // width — Sanctum isn't given tablet-pane treatment until a later
        // gate.
        val hoursColWidth = when (voxDims.screenClass) {
            VoxScreenClass.Compact -> 64.dp
            VoxScreenClass.Regular -> 76.dp
            VoxScreenClass.Large, VoxScreenClass.XLarge, VoxScreenClass.XXLarge -> 88.dp
        }
        val shareColWidth = when (voxDims.screenClass) {
            VoxScreenClass.Compact -> 56.dp
            VoxScreenClass.Regular -> 64.dp
            VoxScreenClass.Large, VoxScreenClass.XLarge, VoxScreenClass.XXLarge -> 72.dp
        }

        // Font scale is pinned to 1.0 app-wide at `MainActivity.attachBaseContext`, so the numeric
        // columns are sized for the 1.0 design digits.
        // Header font size also tracks screen class so the header reads in
        // proportion to the data rows on every bucket.
        val headerStyle = when (voxDims.screenClass) {
            VoxScreenClass.Compact -> MaterialTheme.typography.bodySmall
            else -> MaterialTheme.typography.bodyMedium
        }
        val rowStyle = when (voxDims.screenClass) {
            VoxScreenClass.Compact -> MaterialTheme.typography.bodyMedium
            else -> MaterialTheme.typography.bodyLarge
        }

        // Column headers — "Hours" and "Share" sit above their data columns.
        // Suppressed for the set-apart wayward group ([showColumnHeader] = false)
        // so the header renders only once, under the covenant group.
        // The caller's M1.1 lux divider already separates the groups.
        if (showColumnHeader) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Empty label-column header — reserves the weight(1f) slot so the
                // numeric columns sit at the same x-position as the data rows below.
                Text(
                    text = "",
                    style = headerStyle,
                    color = DimWhite,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "Hours",
                    style = headerStyle,
                    color = DimWhite,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.width(hoursColWidth),
                )
                Spacer(modifier = Modifier.width(voxDims.spacerSm))
                Text(
                    text = "Share",
                    style = headerStyle,
                    color = DimWhite,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.width(shareColWidth),
                )
            }

            // 4.dp — sub-bucket sentinel: data-table row rhythm spacer between
            // header row and the Auramite hairline; too granular for a voxDims
            // field (would be < spacerXs). registry.S2 inline sentinel exemption.
            Spacer(modifier = Modifier.height(4.dp))

            // 0.5dp Auramite-gradient hairline — RenderPipelineCard pattern, kept.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(0.5.dp)
                    .background(
                        Brush.horizontalGradient(
                            0.00f to Color.Transparent,
                            0.15f to AuramiteDim.copy(alpha = 0.25f),
                            0.50f to Auramite.copy(alpha = 0.40f),
                            0.85f to AuramiteDim.copy(alpha = 0.25f),
                            1.00f to Color.Transparent,
                        )
                    ),
            )

            Spacer(modifier = Modifier.height(voxDims.spacerXs))
        }

        // Data rows — column widths and end-alignment match the header row
        // exactly so numeric columns stay vertically aligned across every row.
        // [rowTint] overrides the default SoftWhite label color for set-apart rows
        // (registry.C1 — BadgeHeretical for wayward Fidelity groups).
        val labelColor = rowTint ?: SoftWhite
        rows.forEach { row ->
            val labelFontStyle = FontStyle.Normal
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    // 4.dp — sub-bucket sentinel: data-table row rhythm,
                    // too granular for a voxDims field. registry.S2.
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = row.label,
                    style = rowStyle,
                    color = labelColor,
                    fontStyle = labelFontStyle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "%.1f".format(row.hours),
                    style = rowStyle,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    color = labelColor,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.width(hoursColWidth),
                )
                Spacer(modifier = Modifier.width(voxDims.spacerSm))
                Text(
                    text = "${"%.1f".format(row.sharePercent)}%",
                    style = rowStyle,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium,
                    color = DimWhite,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.width(shareColWidth),
                )
            }
        }
    }
}

/**
 * §3 — The Hardware Annal chapter.
 *
 * Renders per-DAC cards sorted by total audible-hours DESC. Top-10 receive full
 * cards ([DacCard] → [DacCardItem]); remaining DACs fold into an expandable
 * "Other vessels bonded (N)" row that expands to compact name+date entries.
 *
 * Long-tail expand state is local to this Composable (`remember`). Process kill
 * collapses the tail — the manuscript begins at the top.
 *
 * registry.H5-Sanctum: lux underline on chapter head per Sanctum exemption.
 */
@Composable
private fun ChapterHardwareAnnal(
    state: HardwareAnnalState,
    intro: String,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    // Long-tail expansion state — local, not ViewModel-owned.
    // Collapses on process kill per manuscript reading posture.
    var otherExpanded by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            horizontal = voxDims.horizontalPadding,
            vertical = voxDims.spacerMd,
        ),
    ) {
        item { ChapterHeader(title = "THE HARDWARE ANNAL") }
        item { Spacer(modifier = Modifier.height(voxDims.spacerSm)) }
        item {
            ChapterIntro(text = intro)
        }
        item { Spacer(modifier = Modifier.height(voxDims.spacerLg)) }

        when (state) {
            is HardwareAnnalState.Loading -> item { ChapterLoadingText() }

            is HardwareAnnalState.Empty -> item {
                // §3 empty state — manuscript register.
                Text(
                    text = "No vessel has yet borne your work.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalTextContrastColors.current.secondary,
                    fontStyle = FontStyle.Italic,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = voxDims.spacerLg),
                )
            }

            is HardwareAnnalState.Ready -> {
                // Featured DACs — each ends with a full-width lux separator so
                // one device's record reads as visually distinct from the next.
                items(state.featuredDacs) { card ->
                    DacCardItem(card = card)
                    Spacer(modifier = Modifier.height(voxDims.spacerMd))
                    LuxBodyDivider() // registry.M1.1 (the Hardware Annal's device-block separator)
                    Spacer(modifier = Modifier.height(voxDims.spacerLg))
                }

                // Long-tail row — shown only when there are DACs beyond the top-10.
                if (state.otherDacs.isNotEmpty()) {
                    item {
                        // Touch target: Box with minimumInteractiveComponentSize ensures 48dp
                        // floor per Geometric Canon II.5. The clickable + fillMaxWidth are on
                        // the Box so the entire row hit-tests correctly.
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clickable { otherExpanded = !otherExpanded },
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = if (otherExpanded)
                                    "Other vessels bonded (${state.otherDacs.size}) ▾"
                                else
                                    "Other vessels bonded (${state.otherDacs.size}) ▸",
                                style = MaterialTheme.typography.bodyMedium,
                                color = DimWhite.copy(alpha = 0.7f),
                                fontStyle = FontStyle.Italic,
                            )
                        }
                    }

                    if (otherExpanded) {
                        items(state.otherDacs) { compact ->
                            DacCompactEntryItem(entry = compact)
                        }
                        item { Spacer(modifier = Modifier.height(voxDims.spacerSm)) }
                    }
                }
            }
        }
    }
}

/**
 * Full DAC card layout for a featured (top-10) DAC entry.
 *
 * Layout (centered/flanked):
 * ```
 *                    + TOPPING E50 +                  (ChapterSubHeader,
 *                  ╶───────────────╴                   titleMedium SoftWhite
 *                                                       + lux underline)
 *                       187.4 hours                   (bodyLarge WarmWhiteAccent
 *                                                       centered)
 *           152A:8750 · First bound 2024-11-04        (bodySmall DimWhite 0.65
 *                  · Last Seen 2026-05-21              centered, single meta line)
 *
 *               Most-heard format: FLAC (73%)         (if present, centered)
 *           Bit Perfect: 88% of 187.4 hours           (if present, includes
 *                                                       absolute hour count)
 *                    4 faults survived                (if present, centered)
 *
 *                       Accolades earned:             (italic centered label)
 *                  ◈ Hallowed-Vessel                  (class-colored bullet
 *                  ◈ The First Bond                    + bold rank line)
 *                  ...
 *                  ╶───────────────╴                  (LuxBodyDivider,
 *                                                       between devices)
 * ```
 *
 * No card chrome (no borders, no rounded surfaces). Each device closes with a
 * full-width [LuxBodyDivider] applied by the parent [LazyColumn].
 */
@Composable
private fun DacCardItem(
    card: DacCard,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Column(modifier = modifier.fillMaxWidth()) {

        // ── Device name — centered subheader with lux underline ───────────────
        // Each device's name is a subheader, centered, with its own lux underline.
        // The total hours sit on their own row beneath, so the name keeps the first
        // line to itself.
        ChapterSubHeader(
            title = card.friendlyName,
            style = MaterialTheme.typography.titleMedium,
            color = SoftWhite,
        )

        Spacer(modifier = Modifier.height(voxDims.spacerSm))

        // ── Audible-hours total — centered row beneath the name ───────────────
        Text(
            text = card.audibleHoursFormatted,
            style = MaterialTheme.typography.bodyLarge,
            color = WarmWhiteAccent,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )

        Spacer(modifier = Modifier.height(voxDims.spacerXs))

        // ── VID:PID + bind dates as a single centered meta line ──────────────
        // The meta line carries
        // ~55–65 characters at bodySmall; at fontScale ≥1.3 on Regular and ≥1.0
        // on Compact, the string overflows available width and (without a wrap
        // guard) soft-wraps to two or three lines, breaking the "single compact
        // meta line" design intent and pushing the stat block downward. Two-line
        // ellipsis preserves the intent at most font scales while still allowing
        // a graceful second-line break before truncation on extreme scales.
        Text(
            text = card.metaLine,
            style = MaterialTheme.typography.bodySmall,
            color = LocalTextContrastColors.current.secondary,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )

        // ── Stat lines (only if non-null) ────────────────────────────────────
        val hasStats = card.topFormatLine != null ||
            card.bpPercentLine != null ||
            card.faultsSurvivedLine != null
        if (hasStats) {
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            card.topFormatLine?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = DimWhite.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            card.bpPercentLine?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = DimWhite.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            card.faultsSurvivedLine?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = DimWhite.copy(alpha = 0.85f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // ── Laurels — prefaced by "Accolades earned:" label ──────────────────
        if (card.laurels.isNotEmpty()) {
            Spacer(modifier = Modifier.height(voxDims.spacerMd))
            Text(
                text = "Accolades earned:",
                style = MaterialTheme.typography.bodyMedium,
                color = LocalTextContrastColors.current.lead,
                fontStyle = FontStyle.Italic,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            card.laurels.forEach { laurel ->
                DacLaurelLine(laurel = laurel)
            }
        }
    }
}

/**
 * A single DAC laurel line: `◈ [title]` over a centered italic citation.
 *
 * Layout:
 * ```
 *          ◈ [Title — bold, color-coded]
 *          {spacerXxs — tight-bind to title row}
 *          [Conferred {date} — italic bodySmall, TextContrast secondary]  ← conditional on stamp; α 0.6 at Standard, lifts with Text Contrast
 *          [Citation — italic bodySmall, static DimWhite alpha 0.7]     ← not a tier; stays literal
 *          {spacerSm — section break}                                  ← only when section present
 *          [Previous ranks attained: — italic bodySmall, TextContrast secondary]  ← conditional, tiered only; α 0.6 at Standard
 *          {spacerXxs — per-prior break}                               ← per prior
 *          [PriorTier - date OR bare TierLabel, bodySmall, TextContrast secondary]  ← per-prior; α 0.6 at Standard
 *          [...]
 * ```
 *
 * The bullet glyph [BpPlaylistBullet] (◈, U+25C8) and [title] share the same
 * [LaurelColor]-derived [Color]. Title renders [FontWeight.Bold].
 * Citation renders centered below, italic `bodySmall`, dim.
 *
 * Conferral suffix sits tight-bound below the
 * title row and an always-shown "Previous ranks attained:" section for
 * tiered-service laurels (Forged → Tempered → Hallowed). Non-tiered DAC
 * laurels (First Bond, Sole Vessel, Bit-Perfect Bearer, etc.) skip the
 * priors section entirely (empty list → conditional gate hides it).
 */
@Composable
private fun DacLaurelLine(
    laurel: DacLaurel,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val color = laurel.color.toComposeColor()
    val dateFormatter = remember {
        java.text.DateFormat.getDateInstance(
            java.text.DateFormat.SHORT,
            java.util.Locale.getDefault(),
        )
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BpPlaylistBullet(color = color)
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
            Text(
                text = laurel.title,
                style = MaterialTheme.typography.bodyMedium,
                color = color,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Conferral suffix tight-bound to title row.
        if (laurel.conferredAt != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerXxs))
            Text(
                text = "Conferred ${dateFormatter.format(java.util.Date(laurel.conferredAt))}",
                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                color = LocalTextContrastColors.current.secondary,
                textAlign = TextAlign.Center,
            )
        }

        Text(
            text = laurel.citation,
            style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
            color = DimWhite.copy(alpha = 0.7f),
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 1.dp),
        )

        // Previous ranks attained (tiered only).
        if (laurel.priorRanks.isNotEmpty()) {
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            Text(
                text = "Previous ranks attained:",
                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                color = LocalTextContrastColors.current.secondary,
                textAlign = TextAlign.Center,
            )
            laurel.priorRanks.forEach { prior ->
                Spacer(modifier = Modifier.height(voxDims.spacerXxs))
                Text(
                    text = if (prior.conferredAt != null) {
                        "${prior.rankLabel} - ${dateFormatter.format(java.util.Date(prior.conferredAt))}"
                    } else {
                        prior.rankLabel
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * Compact DAC entry for the long-tail expansion row.
 *
 * Format: `{name} · first bound {date}` — no stats, no laurels.
 */
@Composable
private fun DacCompactEntryItem(
    entry: DacCompactEntry,
    modifier: Modifier = Modifier,
) {
    Text(
        text = "${entry.friendlyName} · first bound ${entry.firstBoundDate}",
        style = MaterialTheme.typography.bodySmall,
        color = LocalTextContrastColors.current.secondary,
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp),
    )
}

/**
 * Resolves a [LaurelColor] to its Compose [Color] theme token.
 *
 * Resolution table:
 * - [LaurelColor.Gold] → [KindledApex] (0xFFE8A000) — Hallowed-Vessel and Magister-rank apex gold
 *   (achievement-gold token; distinct from [BadgeBitPerfect] fidelity-state per registry.C1)
 * - [LaurelColor.Auramite] → [Auramite] (0xFFD4A544) — lineage identity gold
 * - [LaurelColor.WarmWhite] → [LaurelWarmWhite] — fidelity + service laurels
 * - [LaurelColor.Blue] → [LaurelBlue] — Forged/Tempered-Vessel tiers
 * - [LaurelColor.Cautionary] → [LaurelCautionary] — Storm-Touched
 *
 * The Laurel* tokens are used rather than
 * the fidelity-state Badge* token family ([BadgeLosslessProcessing],
 * [BadgeDspActive], [BadgeCautionary]), which carry pipeline-state semantics
 * everywhere else in Vox. Laurel* tokens are declared in Color.kt
 * (achievement/ranking semantic space, hex-identical to preserve the listener's
 * learned recognition of these tones) so a Sanctum laurel does not subconsciously
 * read as "DSP active" / "lossless processing" / "fault occurred." registry.C1.
 */
private fun LaurelColor.toComposeColor(): Color = when (this) {
    LaurelColor.Gold -> KindledApex
    LaurelColor.Auramite -> Auramite
    LaurelColor.WarmWhite -> LaurelWarmWhite
    LaurelColor.Blue -> LaurelBlue
    LaurelColor.Cautionary -> LaurelCautionary
    // ── Wayward Laurels ──────────────────
    LaurelColor.Heretical -> LaurelHeretical
    LaurelColor.HereticalSulfur -> LaurelHereticalSulfur
    LaurelColor.HereticalAubergine -> LaurelHereticalAubergine
    LaurelColor.PenitentProstrate -> LaurelPenitentProstrate
}

/**
 * §4 — The Refrain chapter.
 *
 * Renders three second-person axes (most-returned albums, most-heard artists,
 * most-returned tracks). Each axis prints a descriptive lead-in once and then
 * a numbered top-[com.voxmachinaaudio.player.ui.viewmodel.RefrainState.REFRAIN_TOP_N]
 * (5) list — Auramite indices ("1." "2." …) over italic SoftWhite work names,
 * marqueed on long titles. See [RefrainAxis] for the per-axis layout.
 *
 * ≥[com.voxmachinaaudio.player.ui.viewmodel.RefrainState.REFRAIN_FLOOR]-returns
 * floor and `mapNotNull` reverse-lookup mean each axis list is 0..5 entries.
 * When all three axes are empty, the unified empty state renders.
 *
 * Empty state: *"Nothing yet has called you back."* — italic dim, centered.
 *
 * registry.H5-Sanctum: lux underline on chapter head per Sanctum exemption.
 */
@Composable
private fun ChapterRefrain(
    state: RefrainState,
    intro: String,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            horizontal = voxDims.horizontalPadding,
            vertical = voxDims.spacerMd,
        ),
    ) {
        item { ChapterHeader(title = "THE REFRAIN") }
        item { Spacer(modifier = Modifier.height(voxDims.spacerSm)) }
        item {
            ChapterIntro(text = intro)
        }
        item { Spacer(modifier = Modifier.height(voxDims.spacerLg)) }

        when (state) {
            is RefrainState.Loading -> item { ChapterLoadingText() }

            is RefrainState.Ready -> {
                val allEmpty = state.albumWorkNames.isEmpty() &&
                    state.artistWorkNames.isEmpty() &&
                    state.trackWorkNames.isEmpty()
                if (allEmpty) {
                    item {
                        Text(
                            text = "Nothing yet has called you back.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = LocalTextContrastColors.current.secondary,
                            fontStyle = FontStyle.Italic,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = voxDims.spacerLg),
                        )
                    }
                } else {
                    if (state.albumWorkNames.isNotEmpty()) {
                        item {
                            RefrainAxis(
                                leadIn = state.albumLeadIn,
                                workNames = state.albumWorkNames,
                            )
                            Spacer(modifier = Modifier.height(voxDims.spacerLg))
                        }
                    }
                    if (state.artistWorkNames.isNotEmpty()) {
                        item {
                            RefrainAxis(
                                leadIn = state.artistLeadIn,
                                workNames = state.artistWorkNames,
                            )
                            Spacer(modifier = Modifier.height(voxDims.spacerLg))
                        }
                    }
                    if (state.trackWorkNames.isNotEmpty()) {
                        item {
                            RefrainAxis(
                                leadIn = state.trackLeadIn,
                                workNames = state.trackWorkNames,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * A §4 Refrain axis — descriptive lead-in followed by a numbered top-N list.
 *
 * Lead-in renders as `bodyMedium DimWhite`, centered. Each entry is a numbered
 * row (`1.` `2.` …) with the index in Auramite for visual punctuation and the
 * work name in italic `bodyLarge SoftWhite`, marqueed to handle long titles on
 * Compact screens. Numbers are left-aligned in a fixed-width column so titles
 * stack column-clean.
 */
@Composable
private fun RefrainAxis(
    leadIn: String,
    workNames: List<String>,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = leadIn,
            style = MaterialTheme.typography.bodyMedium,
            color = DimWhite,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(voxDims.spacerSm))
        // The ordinal column is 24dp, sized for the two-character worst case at the 1.0 design size
        // (font scale is pinned to 1.0 app-wide at `MainActivity.attachBaseContext`).
        workNames.forEachIndexed { index, workName ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${index + 1}.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = Auramite,
                    fontWeight = FontWeight.Medium,
                    // 24.dp — sub-bucket sentinel: ordinal-column width for a
                    // top-5 numbered list. Two-character max ("5." with the
                    // period) at bodyLarge fits in 24dp at the pinned 1.0 font
                    // scale. registry.S2 single-use exemption —
                    // promoting to voxDims would be premature (single call
                    // site, single use case).
                    modifier = Modifier.width(24.dp),
                )
                Text(
                    text = workName,
                    style = MaterialTheme.typography.bodyLarge,
                    color = SoftWhite,
                    fontStyle = FontStyle.Italic,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                    modifier = Modifier
                        .weight(1f)
                        .basicMarquee(),
                )
            }
        }
    }
}

/**
 * §5 — The Listener Laurels chapter.
 *
 * Renders all earned laurels sorted by class descending (Auramite one-shots → Magister gold →
 * Custos+Adept warm-white → Acolyte/Bondsman blue), alphabetical within class.
 *
 * Each laurel block: [BpPlaylistBullet] + bold class-colored rank+path / indented stat-line /
 * indented italic citation.
 *
 * Empty state (< 5h floor): *"The Forge has not yet weighed your hours."*
 *
 * registry.H5-Sanctum: lux underline on chapter head per Sanctum exemption.
 */
@Composable
private fun ChapterListenerLaurels(
    state: ListenerLaurelsState,
    intro: String,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            horizontal = voxDims.horizontalPadding,
            vertical = voxDims.spacerMd,
        ),
    ) {
        item { ChapterHeader(title = "THE LISTENER'S LAURELS") }
        item { Spacer(modifier = Modifier.height(voxDims.spacerSm)) }
        item {
            ChapterIntro(text = intro)
        }
        item { Spacer(modifier = Modifier.height(voxDims.spacerLg)) }

        when (state) {
            is ListenerLaurelsState.Loading -> item { ChapterLoadingText() }

            is ListenerLaurelsState.EmptyBelowFloor -> item {
                // §5 empty state — below the 5h universal floor.
                Text(
                    text = "The Forge has not yet weighed your hours.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = LocalTextContrastColors.current.secondary,
                    fontStyle = FontStyle.Italic,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = voxDims.spacerLg),
                )
            }

            is ListenerLaurelsState.Ready -> {
                if (state.laurels.isEmpty()) {
                    item {
                        Text(
                            text = "The Forge has not yet weighed your hours.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = LocalTextContrastColors.current.secondary,
                            fontStyle = FontStyle.Italic,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = voxDims.spacerLg),
                        )
                    }
                } else {
                    // WL-Geo-I4 — partition laurels into covenant vs wayward
                    // sets via the EarnedLaurel.isWayward tag, set at construction
                    // in the ViewModel (ladder laurels carry axisName on axisSortKey,
                    // which has no wayward prefix — so a prefix test would never
                    // match them; the tag is the reliable discriminator).  A
                    // LuxBodyDivider is inserted between the two sections
                    // only when BOTH are non-empty; listeners who have no
                    // wayward history see the covenant list unchanged.
                    val covenantLaurels = state.laurels.filterNot { it.isWayward }
                    val waywardLaurels = state.laurels.filter { it.isWayward }
                    items(covenantLaurels) { laurel ->
                        ListenerLaurelItem(laurel = laurel)
                        Spacer(modifier = Modifier.height(voxDims.spacerMd))
                    }
                    if (covenantLaurels.isNotEmpty() && waywardLaurels.isNotEmpty()) {
                        item {
                            Spacer(modifier = Modifier.height(voxDims.spacerSm))
                            LuxBodyDivider() // registry.M1.1 (chapter partition)
                            Spacer(modifier = Modifier.height(voxDims.spacerSm))
                        }
                    }
                    items(waywardLaurels) { laurel ->
                        ListenerLaurelItem(laurel = laurel)
                        Spacer(modifier = Modifier.height(voxDims.spacerMd))
                    }
                }
            }
        }
    }
}

/**
 * A single §5 Listener Laurel block, centered.
 *
 * Layout (all rows centered horizontally):
 * ```
 *          ◈ [Rank+Path — bold, class-colored]
 *          [Conferred {date} — italic bodySmall, TextContrast secondary]  ← conditional on stamp; α 0.6 at Standard, lifts at the higher text-contrast stops; tight to rank
 *          [Stat-line — plain body, SoftWhite alpha 0.85]
 *          [Citation — italic bodySmall, static DimWhite alpha 0.7]     ← not a tier; stays literal
 *          [Previous ranks attained: — italic bodySmall, TextContrast secondary]  ← conditional section header; α 0.6 at Standard
 *          [PriorRank - date OR bare RankLabel, bodySmall, TextContrast secondary]  ← one per row; α 0.6 at Standard
 *          [...]
 * ```
 *
 * The bullet [BpPlaylistBullet] (◈, U+25C8) and rank+path share the same
 * [LaurelColor]-resolved color. One-shots with an empty stat-line (Ten Taps,
 * First Watch) omit the stat-line row.
 *
 * A conferral suffix sits tight-bound below
 * the rank-path line and an always-shown "Previous ranks attained:" section
 * below the citation when priors exist. No expandable toggle, no animation.
 * Pre-feature ranks render bare
 * (rank-name only); the listener reads dated vs undated as visual contrast.
 */
@Composable
private fun ListenerLaurelItem(
    laurel: EarnedLaurel,
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    val color = laurel.color.toComposeColor()
    // Date formatter — DateFormat.SHORT (xx-xx-xx form). `remember` avoids per-
    // recomposition formatter creation.
    val dateFormatter = remember {
        java.text.DateFormat.getDateInstance(
            java.text.DateFormat.SHORT,
            java.util.Locale.getDefault(),
        )
    }
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Bullet (◈) + rank+path — centered row.
        Row(verticalAlignment = Alignment.CenterVertically) {
            BpPlaylistBullet(color = color)
            Spacer(modifier = Modifier.width(voxDims.spacerXs))
            Text(
                text = laurel.rankPath,
                style = MaterialTheme.typography.bodyMedium,
                color = color,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
            )
        }

        // Conferral suffix tight-bound to rank line.
        if (laurel.conferredAt != null) {
            Spacer(modifier = Modifier.height(voxDims.spacerXxs))
            Text(
                text = "Conferred ${dateFormatter.format(java.util.Date(laurel.conferredAt))}",
                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                color = LocalTextContrastColors.current.secondary,
                textAlign = TextAlign.Center,
            )
        }

        // Stat-line beneath, centered.
        if (laurel.statLine.isNotEmpty()) {
            Spacer(modifier = Modifier.height(voxDims.spacerXs))
            Text(
                text = laurel.statLine,
                style = MaterialTheme.typography.bodyMedium,
                color = SoftWhite.copy(alpha = 0.85f),
                textAlign = TextAlign.Center,
            )
        }

        // Citation — italic dim, centered.
        Spacer(modifier = Modifier.height(voxDims.spacerXs))
        Text(
            text = laurel.citation,
            style = MaterialTheme.typography.bodySmall,
            color = DimWhite.copy(alpha = 0.7f),
            fontStyle = FontStyle.Italic,
            textAlign = TextAlign.Center,
        )

        // Previous ranks attained section.
        if (laurel.priorRanks.isNotEmpty()) {
            Spacer(modifier = Modifier.height(voxDims.spacerSm))
            Text(
                text = "Previous ranks attained:",
                style = MaterialTheme.typography.bodySmall.copy(fontStyle = FontStyle.Italic),
                color = LocalTextContrastColors.current.secondary,
                textAlign = TextAlign.Center,
            )
            laurel.priorRanks.forEach { prior ->
                Spacer(modifier = Modifier.height(voxDims.spacerXxs))
                Text(
                    text = if (prior.conferredAt != null) {
                        "${prior.rankLabel} - ${dateFormatter.format(java.util.Date(prior.conferredAt))}"
                    } else {
                        prior.rankLabel
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalTextContrastColors.current.secondary,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

// ── Shared chapter sub-components ────────────────────────────────────────────

/**
 * Chapter title header with lux underline.
 *
 * Renders [title] in small-caps style (bodyMedium, DimWhite, FontWeight.Medium),
 * followed by a lux underline reproducing the VoxScreenHeader.kt:554-567 pattern
 * exactly (WarmWhiteAccent horizontal gradient, 1.dp height, 0.3f width fraction,
 * 2.dp sentinel spacer above).
 *
 * registry.H5-Sanctum: the Sanctum surface is explicitly exempt from the
 * "lux underline is screen-header only" canon. Each of the six Sanctum chapter
 * heads reproduces this lux pattern inline.
 * Color token: WarmWhiteAccent (NOT Auramite — Auramite is reserved for the
 * tab dot, Veil-welding line, and lineage one-shots).
 */
@Composable
private fun ChapterHeader(
    title: String,
    modifier: Modifier = Modifier,
) {
    // Centered chapter header with canonical `+ TITLE +` flank-plus framing
    // (uniform sizing across chapter + sub-headers).
    // Delegates to the shared FlankedSubHeader composable so chapter and
    // sub-headers share one definition; chapters pass color = SoftWhite to
    // sit a touch brighter than the sub-headers (which use SoftWhite too —
    // the lux underline distinguishes the level visually, not the brightness).
    FlankedSubHeader(title = title, modifier = modifier)
}

/**
 * Explanatory paragraph that sits below each chapter header — collates what the
 * page shows. Centered bodyMedium DimWhite italic.
 */
@Composable
private fun ChapterIntro(
    text: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = LocalTextContrastColors.current.lead,
        fontStyle = FontStyle.Italic,
        textAlign = TextAlign.Center,
        modifier = modifier.fillMaxWidth(),
    )
}

/**
 * Centered subheader with a lux underline — used by §3 Hardware Annal for
 * per-device names, and §2 Witnessed Audible for "Format" / "Fidelity"
 * sub-tables. Same pattern as [ChapterHeader] but with overridable text style.
 */
@Composable
private fun ChapterSubHeader(
    title: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleMedium,
    color: Color = SoftWhite,
) {
    // Sub-headers (§2 sub-tables "Format" / "Fidelity", §3 per-device names)
    // share the chapter-header pattern at the same typographic step + the same
    // flank-plus framing: subheaders have
    // uniformly larger text than the others and are bounded by the canonical
    // + + framing. `style` and `color` parameters retained for callers that
    // need to dim or recolor (currently both call sites use the defaults).
    FlankedSubHeader(title = title, modifier = modifier, style = style, color = color)
}

/**
 * Shared `+ TITLE +` flank-plus sub-header used by both `ChapterHeader` and
 * `ChapterSubHeader`. Matches the marketing-page `.sh` pattern from
 * `voxmachinapublic/index.html` (`+` glyphs in `--gray-2` flanking centered
 * all-caps text with a 0.22em letter-spaced label and a centered lux
 * underline beneath).
 *
 * Sizing is uniform across chapter + sub-header levels:
 * both render at `titleMedium` weight 500 with the `+` glyphs
 * at the same size. The lux underline is the visual cue that distinguishes
 * a chapter from a sub-header — chapter underlines sit against more
 * vertical breathing room.
 *
 * The `+` glyphs use `DimWhite` (the Vox token closest to the marketing
 * `--gray-2: #585850`) rather than introducing a new gray token.
 */
@Composable
private fun FlankedSubHeader(
    title: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleMedium,
    color: Color = SoftWhite,
) {
    val voxDimsForFlanked = LocalVoxDimensions.current
    Column(
        modifier = modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "+",
                style = style,
                color = DimWhite,
                fontWeight = FontWeight.Light,
            )
            Spacer(modifier = Modifier.width(voxDimsForFlanked.spacerXs))
            Text(
                text = title,
                style = style,
                color = color,
                fontWeight = FontWeight.Medium,
                letterSpacing = 2.sp,
                textAlign = TextAlign.Center,
                // Longest chapter title "THE LISTENER'S LAURELS" soft-wraps to two
                // lines on Compact (320dp) at fontScale ≥1.5 without these
                // guards, dropping the lux underline and breaking chapter-
                // head height uniformity. Single-line + ellipsis preserves
                // header rhythm; truncation is acceptable on extreme scales.
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.width(voxDimsForFlanked.spacerXs))
            Text(
                text = "+",
                style = style,
                color = DimWhite,
                fontWeight = FontWeight.Light,
            )
        }
        // spacerXs governs the breathing between the flanked title row and the lux underline on every
        // chapter and sub-chapter header across the entire Sanctum surface; this
        // is structural rhythm, not a sub-bucket sentinel, so it reads from
        // voxDims (Compact 6dp → Regular 8dp → Large 10dp).
        Spacer(modifier = Modifier.height(voxDimsForFlanked.spacerXs))
        Box(
            modifier = Modifier
                .fillMaxWidth(0.3f)
                .height(1.dp)
                .background(
                    Brush.horizontalGradient(
                        listOf(
                            WarmWhiteAccent.copy(alpha = 0f),
                            WarmWhiteAccent.copy(alpha = 0.5f),
                            WarmWhiteAccent.copy(alpha = 0f),
                        )
                    )
                ),
        )
    }
}

@Composable
private fun ChapterLoadingText() {
    Text(
        text = "Consulting the annals…",
        style = MaterialTheme.typography.bodySmall,
        color = LocalTextContrastColors.current.tertiary,
    )
}

@Composable
private fun ChapterEmptyText() {
    Text(
        text = "Nothing yet has been recorded.",
        style = MaterialTheme.typography.bodySmall,
        color = LocalTextContrastColors.current.tertiary,
        fontWeight = FontWeight.Normal,
    )
}

@Composable
private fun ChapterPlaceholderText(message: String) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        color = LocalTextContrastColors.current.tertiary,
    )
}

// ── Per-entry copy rotation pools ────────────────────────────────────────────
//
// Each chapter intro carries 2–3 voice variants; the §I Long Vigil row prose
// carries 2 full-set variants. One is rolled per Sanctum entry and held stable
// for the duration of the visit (see `sanctumCopy = remember { rollSanctumCopy() }`
// in `SanctumScreen`). Mirrors the doctrinal aphorism pool at
// `AdvancedDiagnosticsScreen.kt:888` (`private val DOCTRINAL_APHORISMS`).
//
// Adding a variant: append to the relevant list. Order within the list is not
// load-bearing — `.random()` picks uniformly. No variant carries semantic
// meaning beyond its prose register.

/**
 * The set of copy choices in force for a single Sanctum visit. Computed once
 * at `SanctumScreen` composition time by [rollSanctumCopy], held in a
 * `remember { }` slot, and threaded into each chapter composable.
 *
 * Variant pools live in [com.voxmachinaaudio.player.data.sanctum.SanctumChapterCopy]
 * (shared with the offscreen share card; edits propagate to both surfaces).
 */
private data class SanctumCopy(
    val longVigilIntro: String,
    val witnessedAudibleIntro: String,
    val hardwareAnnalIntro: String,
    val refrainIntro: String,
    val listenerLaurelsIntro: String,
    val vigilDescriptions: List<String>,
)

private fun rollSanctumCopy(): SanctumCopy = SanctumCopy(
    longVigilIntro = com.voxmachinaaudio.player.data.sanctum.SanctumChapterCopy.longVigilIntro.random(),
    witnessedAudibleIntro = com.voxmachinaaudio.player.data.sanctum.SanctumChapterCopy.witnessedAudibleIntro.random(),
    hardwareAnnalIntro = com.voxmachinaaudio.player.data.sanctum.SanctumChapterCopy.hardwareAnnalIntro.random(),
    refrainIntro = com.voxmachinaaudio.player.data.sanctum.SanctumChapterCopy.refrainIntro.random(),
    listenerLaurelsIntro = com.voxmachinaaudio.player.data.sanctum.SanctumChapterCopy.listenerLaurelsIntro.random(),
    vigilDescriptions = com.voxmachinaaudio.player.data.sanctum.SanctumChapterCopy.vigilDescriptions.random(),
)
