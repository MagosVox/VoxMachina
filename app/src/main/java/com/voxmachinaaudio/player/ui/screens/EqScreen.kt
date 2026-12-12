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

import android.provider.OpenableColumns
import android.widget.Toast
import java.io.IOException
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.components.rememberAlterationForbiddenText
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.voxmachinaaudio.player.engine.dsp.AutoEqParser
import com.voxmachinaaudio.player.engine.dsp.GraphicEqParser
import com.voxmachinaaudio.player.engine.dsp.BiquadBand
import com.voxmachinaaudio.player.engine.dsp.EqConfiguration
import com.voxmachinaaudio.player.engine.dsp.EqMode
import com.voxmachinaaudio.player.persistence.EqPresetStore
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.layout.TwoPaneHost
import com.voxmachinaaudio.player.ui.layout.TwoPaneSpecs
import com.voxmachinaaudio.player.ui.screens.eq.EqControlHeader
import com.voxmachinaaudio.player.ui.screens.eq.EqCurveSection
import com.voxmachinaaudio.player.ui.screens.eq.EqPreampStatusSection
import com.voxmachinaaudio.player.ui.screens.eq.eqBandListContent
import com.voxmachinaaudio.player.ui.screens.eq.GainStagingSection
import com.voxmachinaaudio.player.ui.screens.eq.deriveExportFilename
import com.voxmachinaaudio.player.ui.screens.eq.detectEqFormat
import com.voxmachinaaudio.player.ui.screens.eq.EqFileFormat
import com.voxmachinaaudio.player.ui.screens.eq.generateBands
import com.voxmachinaaudio.player.ui.screens.eq.removeParametricBandAt
import com.voxmachinaaudio.player.ui.screens.eq.appendNeutralParametricBand
import com.voxmachinaaudio.player.ui.screens.eq.isDirty
import com.voxmachinaaudio.player.ui.screens.eq.PendingImport
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation
import com.voxmachinaaudio.player.engine.autoeq.AutoEqIndex
import com.voxmachinaaudio.player.ui.screens.eq.AutoEqSearchDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.runtime.rememberCoroutineScope

/**
 * EQ screen — Graphic and Parametric equalizer.
 *
 * Sticky frequency response curve at top, scrollable band list below.
 * Two modes share a single biquad engine.
 * Under BIT_PERFECT the Hz text field, gain/Q sliders, filter type, and enable toggle are all locked.
 */
@Composable
fun EqScreen(
    config: EqConfiguration,
    isBitPerfect: Boolean,
    presets: List<EqPresetStore.EqPreset>,
    /**
     * Push a new EQ configuration to the engine.
     *
     * @param immediate slider-release / explicit-commit
     *  hint. When true, the engine flushes any pending debounce batch and commits
     *  synchronously. When false (default), the configure is coalesced into a 50 ms
     *  trailing-edge debounce window.
     */
    onConfigChanged: (EqConfiguration, Boolean) -> Unit,
    onSavePreset: (String) -> Unit,
    onDeletePreset: (String, EqMode) -> Unit,
    onRenamePreset: (String, String, EqMode) -> Unit,
    showBitPerfectPopup: Boolean = false,
    onBitPerfectPopupDismissed: () -> Unit = {},
    sampleRateHz: Int,
    /** EQ config changed since last apply. */
    eqDirty: Boolean = false,
    /** Transport is RESERVOIR strategy (apply only useful on RESERVOIR). */
    isReservoirStrategy: Boolean = false,
    /** Session is active (render truth exists). */
    isSessionActive: Boolean = false,
    /** Visibility timeout fired (auto-dismiss after 30s of inactivity). Owned by
     *  [DspApplyOrchestrator]. */
    eqVisibilityTimedOut: Boolean = false,
    /** Trigger 100ms backward seek to flush reservoir with new EQ. */
    onApplyEq: () -> Unit = {},
    /** Auditory Compensation UI state. */
    auditoryCompEnabled: Boolean = false,
    auditoryCompReferenceLevelDb: Float = 75f,
    onAuditoryCompEnabledChanged: (Boolean) -> Unit = {},
    onAuditoryCompReferenceLevelChanged: (Float) -> Unit = {},
    /** Auditory Comp dirty flag — mirrors [eqDirty] for the AUDITORY_COMP stage. */
    auditoryCompDirty: Boolean = false,
    /** Flush reservoir with new auditory comp coefficients. */
    onApplyAuditoryComp: () -> Unit = {},
    /**
     * False during session adoption — gates EQ/AuditoryComp Apply button and all
     * DSP mutation controls. Separate from [isBitPerfect] (which uses its own
     * custom-alpha lockout path). Two distinct disable sources, two distinct expressions.
     * I-ADOPTION-GATED — `arch.DSP.1` / `diag.T1(b)`.
     */
    dspMutationEnabled: Boolean = true,
    /**
     * Tap-to-enter from the inline curve strip. Fires on a tap
     * anywhere on the strip that is NOT the Apply overlay button — see
     * anywhere on the strip that is NOT the Apply overlay button — see
     * [com.voxmachinaaudio.player.ui.screens.eq.EqCurveSection] for the tap
     * arbitration. Defaults to a no-op so every other call site (tests, previews) is
     * unaffected.
     */
    onOpenTuningStudio: () -> Unit = {},
    /**
     * Seed for the AutoEQ-locked state, and the hoisted mirror target's CURRENT value — sourced from
     * `PlaybackViewModel.autoEqProfile` at the production call site
     * ([com.voxmachinaaudio.player.EqContent]) so
     * [com.voxmachinaaudio.player.ui.screens.studio.TuningStudioShell] (a
     * sibling overlay outside this composable's subtree) can read the SAME lock
     * via [onAutoEqProfileChanged]. This composable remains the SOLE writer of
     * AutoEQ-locked state; the ViewModel field is a one-way mirror, not a second
     * source of truth. Only READ once, at first composition (seeds the local
     * `remember` below). Test/preview call sites pass a value here with no
     * [onAutoEqProfileChanged] wired. Defaults
     * to `null`.
     */
    sharedAutoEqProfile: AutoEqIndex.Entry? = null,
    /**
     * Pushes every local AutoEQ-locked mutation out to the ViewModel-level
     * mirror (see [sharedAutoEqProfile]). Defaults to a no-op — every
     * non-production call site (tests, previews) is unaffected.
     */
    onAutoEqProfileChanged: (AutoEqIndex.Entry?) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val voxDims = LocalVoxDimensions.current
    // isBitPerfect is session-static — passed from the call site, derived from
    // device.regimeSelection.policy at session-open time.

    // BIT_PERFECT popup — shown on navigate and on toggle attempt
    var showTogglePopup by remember { mutableStateOf(false) }
    val showPopup = showBitPerfectPopup || showTogglePopup

    if (showPopup) {
        AlertDialog(
            onDismissRequest = {
                showTogglePopup = false
                onBitPerfectPopupDismissed()
            },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Alteration Forbidden") },
            text = {
                // Flavor pool per BitPerfectLockoutFlavor.kt; remember{} so the
                // chosen line stays stable for the dialog's lifetime and rolls
                // fresh only on the next open.
                val flavorText = rememberAlterationForbiddenText()
                Text(
                    flavorText,
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showTogglePopup = false
                    onBitPerfectPopupDismissed()
                }) { Text("OK", color = WarmWhiteAccent) }
            },
        )
    }

    // Local mutable band state for real-time slider interaction
    var bands by remember(config.bands, config.mode) { mutableStateOf(config.bands) }
    var enabled by remember(config.enabled) { mutableStateOf(config.enabled) }
    var mode by remember(config.mode) { mutableStateOf(config.mode) }
    var preampDb by remember(config.preampDb) { mutableFloatStateOf(config.preampDb) }
    var userHeadroomDb by remember(config.userHeadroomDb) { mutableFloatStateOf(config.userHeadroomDb) }

    // Active preset tracking — null means no preset loaded (or manual tweaking)
    var activePresetName by remember { mutableStateOf<String?>(null) }

    // Pending count change — set when isDirty() returns true; cleared by dialog confirm/dismiss
    var pendingBandCount by remember { mutableStateOf<Int?>(null) }

    // Pending import — set when isDirty() returns true; cleared by dialog confirm/dismiss
    var pendingImport by remember { mutableStateOf<PendingImport?>(null) }

    // AutoEQ profile locked state — non-null while an AutoEQ bundle profile is active.
    // Cleared when user loads a saved preset or resets to flat. Seeded once from
    // sharedAutoEqProfile (see that param's KDoc) — this composable owns every
    // subsequent mutation and mirrors each one out via setAutoEqProfile below.
    var autoEqProfile by remember { mutableStateOf(sharedAutoEqProfile) }

    // All band controls are locked when an AutoEQ profile is active (Option B lock).
    val isAutoEqLocked = autoEqProfile != null

    /**
     * The single write path for [autoEqProfile].
     * Every assignment site below routes
     * through this so the ViewModel-level mirror ([onAutoEqProfileChanged]) never
     * drifts out of sync with the local, composition-authoritative value.
     */
    fun setAutoEqProfile(entry: AutoEqIndex.Entry?) {
        autoEqProfile = entry
        onAutoEqProfileChanged(entry)
    }

    // AutoEQ search dialog visibility
    var showAutoEqSearch by remember { mutableStateOf(false) }

    // AutoEQ info dialog visibility (shown when user taps (i) on locked profile row)
    var showAutoEqInfo by remember { mutableStateOf(false) }

    // Companion to pendingImport — set when a dirty-confirm AutoEQ load is pending.
    var pendingAutoEqEntry by remember { mutableStateOf<AutoEqIndex.Entry?>(null) }

    val scope = rememberCoroutineScope()

    // Per-mode band preservation for A/B comparison.
    // Switching modes saves current bands, restores the other mode's saved bands.
    var savedGraphicBands by remember { mutableStateOf<List<BiquadBand>?>(null) }
    var savedParametricBands by remember { mutableStateOf<List<BiquadBand>?>(null) }

    // Band counts
    val graphicCounts = listOf(5, 7, 10, 15, 31)
    val activeCounts = if (mode == EqMode.GRAPHIC) graphicCounts else (1..31).toList()
    val defaultCount = if (mode == EqMode.GRAPHIC) 10 else 5
    var bandCount by remember(bands.size) {
        mutableStateOf(if (bands.isEmpty()) defaultCount else bands.size)
    }

    /**
     * Live count of in-flight drag
     * gestures across every slider in the band list (Graphic gain bars,
     * Parametric gain/Q sliders). Multi-touch means more than one drag can be
     * active simultaneously, so this is a COUNT, not a Boolean — landscape's
     * desk-foot Add/Remove-Band affordance disables while `activeDragCount >
     * 0`, making the drag/structural-mutation interleaving unreachable rather
     * than merely guarded after the fact
     * (the existing `structuralKey` + bounds guards remain as
     * defense-in-depth). Desk-foot Add/Remove is this counter's sole gating consumer.
     */
    var activeDragCount by remember { mutableIntStateOf(0) }

    // Generate bands if empty or count changed
    if (bands.isEmpty() || bands.size != bandCount) {
        bands = generateBands(bandCount, mode)
    }

    fun emitConfig() {
        onConfigChanged(EqConfiguration(mode, bands, enabled, preampDb, userHeadroomDb), false)
    }

    /**
     * Slider-release / explicit-commit emit. The
     * engine flushes any pending debounce batch and commits synchronously. Used
     * by drag-end paths in [GraphicBandRow] / [PreampSliderRow] / parametric
     * gain & Q sliders so the user's hand off the slider commits without
     * waiting the 50 ms quiescence window.
     */
    fun emitConfigImmediate() {
        onConfigChanged(EqConfiguration(mode, bands, enabled, preampDb, userHeadroomDb), true)
    }

    /**
     * The SINGLE band-count mutation path, shared by [EqControlHeader]'s
     * `onBandCountSelected` and the landscape control-desk's desk-foot Add/Delete-band
     * affordance (GRAPHIC mode), so the isDirty-confirm / generateBands / emitConfig
     * chain is not duplicated.
     */
    fun changeBandCount(newCount: Int) {
        if (newCount != bandCount) {
            if (isDirty(mode, bands, bandCount, presets)) {
                pendingBandCount = newCount
            } else {
                bandCount = newCount
                bands = generateBands(newCount, mode)
                emitConfig()
            }
        }
    }

    /**
     * The desk-foot Add/Remove-Band affordance does not use [changeBandCount], which
     * regenerates ALL bands to flat behind an isDirty "Replace?" confirm.
     * That's correct for the count-picker chips (an explicit "regenerate to
     * N bands" gesture) but wrong for an incremental Add/Remove pair — that
     * reads as a targeted single-band edit and must behave like one.
     *
     * [removeParametricBand] / [appendParametricBand] below are the targeted
     * counterparts: pure list surgery ([removeParametricBandAt] /
     * [appendNeutralParametricBand]) with NO confirm dialog and NO touch to
     * `activePresetName` / `autoEqProfile` — mirroring exactly what
     * [onParametricBandChangedShared] (the existing per-band VALUE-edit path)
     * does and does not do. A band removal/append is the same class of edit
     * as a band value change, not a mode-level replace.
     *
     * `bandCount` is the `remember(bands.size)`-keyed `bandCount` declaration
     * above, and the regeneration guard directly below it fires
     * `bands = generateBands(bandCount, mode)` whenever `bands.size !=
     * bandCount`. Because these helpers change `bands.size`,
     * `bandCount` is set explicitly to `bands.size` in the SAME function call
     * — before `emitConfig()` — so by the time this composable's body next
     * runs, `bands.size == bandCount` already holds and the guard never
     * fires. (Belt-and-braces: the `remember(bands.size)` key would also
     * re-derive `bandCount = bands.size` on its own once the key changes,
     * but setting it explicitly removes any dependency on recomposition
     * ordering — the same defensive-explicit pattern [changeBandCount]
     * itself already uses.)
     */
    fun removeParametricBand(index: Int) {
        if (bands.size <= 1) return
        bands = removeParametricBandAt(bands, index)
        bandCount = bands.size
        emitConfig()
    }

    fun appendParametricBand() {
        bands = appendNeutralParametricBand(bands)
        bandCount = bands.size
        emitConfig()
    }

    var importError by remember { mutableStateOf<String?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current

    fun applyImport(pending: PendingImport) {
        // Preserve the other mode's bands for A/B comparison (mirrors manual mode-switch logic)
        if (pending.targetMode == EqMode.GRAPHIC && mode == EqMode.PARAMETRIC) {
            savedParametricBands = bands
        } else if (pending.targetMode == EqMode.PARAMETRIC && mode == EqMode.GRAPHIC) {
            savedGraphicBands = bands
        }
        mode = pending.targetMode
        bands = pending.bands
        bandCount = pending.targetBandCount
        preampDb = pending.preampDb
        activePresetName = null
        setAutoEqProfile(null)
        emitConfig()
        if (pending.warnings.isNotEmpty()) {
            importError = pending.warnings.joinToString("\n")
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val displayName = context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
            )?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

            val text = context.contentResolver.openInputStream(uri)?.use {
                it.bufferedReader().readText()
            } ?: return@rememberLauncherForActivityResult

            when (detectEqFormat(displayName, text)) {
                EqFileFormat.PARAMETRIC -> {
                    val result = AutoEqParser.parse(text)
                    if (result == null || result.bands.isEmpty()) {
                        importError = "This file yields no usable bands." +
                            if (result?.warnings.isNullOrEmpty()) "" else "\n" + result!!.warnings.joinToString("\n")
                        return@rememberLauncherForActivityResult
                    }
                    val pending = PendingImport(
                        bands = result.bands,
                        preampDb = result.preampDb,
                        warnings = result.warnings,
                        targetMode = EqMode.PARAMETRIC,
                        targetBandCount = result.bands.size,
                    )
                    if (isDirty(mode, bands, bandCount, presets)) pendingImport = pending
                    else applyImport(pending)
                }
                EqFileFormat.GRAPHIC -> {
                    val result = GraphicEqParser.parse(text)
                    if (result == null) {
                        importError = "This file yields no usable bands."
                        return@rememberLauncherForActivityResult
                    }
                    // Graphic EQ requires a supported band count so the count picker
                    // always lands on a valid chip. Standard AutoEQ GEQ files are 31 bands.
                    if (result.bands.size !in graphicCounts) {
                        importError = "This file carries ${result.bands.size} bands. " +
                            "The Engine accepts " +
                            graphicCounts.dropLast(1).joinToString(", ") + " or " + graphicCounts.last() + "."
                        return@rememberLauncherForActivityResult
                    }
                    val pending = PendingImport(
                        bands = result.bands,
                        preampDb = 0f,
                        warnings = result.warnings,
                        targetMode = EqMode.GRAPHIC,
                        targetBandCount = result.bands.size,
                    )
                    if (isDirty(mode, bands, bandCount, presets)) pendingImport = pending
                    else applyImport(pending)
                }
                EqFileFormat.UNKNOWN -> {
                    importError = "This file is neither a ParametricEQ nor a GraphicEQ export."
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("EqScreen", "EQ import failed", e)
            importError = "This file could not be read."
        }
    }

    // Export launcher.
    // Mirrors importLauncher's shape; CreateDocument("text/plain") returns a
    // user-chosen Uri (null on cancel). The ?: throw IOException(...) is
    // load-bearing — without it, a null openOutputStream would silently no-op
    // while the success toast fires over a zero-byte write. Pattern inverts
    // the import launcher's `?: return@` discipline because the failure semantics
    // differ (import-null = silent cancel; export-null = explicit failure).
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val text = when (mode) {
                EqMode.PARAMETRIC -> AutoEqParser.serialize(bands, preampDb)
                EqMode.GRAPHIC -> GraphicEqParser.serialize(bands, preampDb)
            }
            val out = context.contentResolver.openOutputStream(uri)
                ?: throw IOException("openOutputStream returned null for $uri")
            out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            // Read the actual landed filename — captures SAF collision suffixes
            // ("ParametricEQ (1).txt") and any in-picker rename. Pattern mirrors
            // the import launcher's name lookup.
            // The write has landed; a failure of the name lookup alone must not
            // paint the write as failed (Charter §I.1). Fall back to "file".
            val landedName = runCatching {
                context.contentResolver.query(
                    uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
                )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull() ?: "file"
            Toast.makeText(
                context,
                "Current settings exported as $landedName.",
                Toast.LENGTH_SHORT,
            ).show()
        } catch (e: Exception) {
            android.util.Log.w("EqScreen", "EQ export failed", e)
            Toast.makeText(
                context,
                "The curve could not be written. Check that the destination has space and allows writing, then try again.",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    // ---- AutoEQ profile load ----
    // Fires when user selects an entry from AutoEqSearchDialog.
    // Runs IO work on Dispatchers.IO; builds a PendingImport from the profile;
    // respects the existing isDirty → pendingImport confirmation chain.
    fun loadAutoEqProfile(entry: AutoEqIndex.Entry) {
        scope.launch(Dispatchers.IO) {
            try {
                val text = AutoEqIndex.loadProfile(context, entry)
                val result = GraphicEqParser.parse(text)
                withContext(Dispatchers.Main) {
                    if (result == null || result.bands.isEmpty()) {
                        importError = "This AutoEQ profile yields no usable bands."
                        return@withContext
                    }
                    val pending = PendingImport(
                        bands = result.bands,
                        preampDb = 0f,
                        warnings = emptyList(), // AutoEQ profiles are always non-ISO; suppress frequency warnings
                        targetMode = EqMode.GRAPHIC,
                        targetBandCount = result.bands.size,
                    )
                    if (isDirty(mode, bands, bandCount, presets)) {
                        pendingAutoEqEntry = entry
                        pendingImport = pending
                    } else {
                        applyImport(pending)
                        setAutoEqProfile(entry)
                    }
                }
            } catch (e: Exception) {
                // A cancelled search/load is not a failure; rethrow so structured concurrency sees it.
                if (e is kotlinx.coroutines.CancellationException) throw e
                android.util.Log.w("EqScreen", "AutoEQ profile load failed", e)
                withContext(Dispatchers.Main) {
                    importError = "This AutoEQ profile could not be read."
                }
            }
        }
    }

    if (importError != null) {
        AlertDialog(
            onDismissRequest = { importError = null },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Import") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(importError!!, color = DimWhite, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                TextButton(onClick = { importError = null }) { Text("OK", color = WarmWhiteAccent) }
            },
        )
    }

    if (pendingBandCount != null) {
        AlertDialog(
            onDismissRequest = { pendingBandCount = null },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Replace EQ?") },
            text = {
                Text(
                    "Replace current EQ with ${pendingBandCount} generated bands? Unsaved changes will be lost.",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val newCount = pendingBandCount!!
                    bandCount = newCount
                    bands = generateBands(newCount, mode)
                    activePresetName = null
                    setAutoEqProfile(null)
                    emitConfig()
                    pendingBandCount = null
                }) { Text("Replace", color = WarmWhiteAccent) }
            },
            dismissButton = {
                TextButton(onClick = { pendingBandCount = null }) {
                    Text("Cancel", color = DimWhite)
                }
            },
        )
    }

    if (pendingImport != null) {
        AlertDialog(
            onDismissRequest = {
                if (pendingAutoEqEntry != null) setAutoEqProfile(null)
                pendingAutoEqEntry = null
                pendingImport = null
            },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("Import?") },
            text = {
                Text(
                    "Import will replace the current EQ. Unsaved changes will be lost.",
                    color = DimWhite,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val pending = pendingImport!!
                    val aeEntry = pendingAutoEqEntry
                    pendingImport = null
                    pendingAutoEqEntry = null
                    applyImport(pending)
                    setAutoEqProfile(aeEntry)  // set after applyImport (which clears it)
                }) { Text("Import", color = WarmWhiteAccent) }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (pendingAutoEqEntry != null) setAutoEqProfile(null)
                    pendingAutoEqEntry = null
                    pendingImport = null
                }) {
                    Text("Cancel", color = DimWhite)
                }
            },
        )
    }

    if (showAutoEqInfo) {
        val voxDimsInfo = LocalVoxDimensions.current
        AlertDialog(
            onDismissRequest = { showAutoEqInfo = false },
            containerColor = MatteBlack,
            modifier = Modifier.auramiteBorder(),
            title = { VoxDialogTitle("AutoEQ Profile") },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "AutoEQ profiles are not modifiable in-app. To change your EQ settings, select a different preset or reset to flat.",
                        color = DimWhite,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(modifier = Modifier.height(voxDimsInfo.spacerMd))
                    Text(
                        "Vox imports the GraphicEQ format. AutoEQ publishes the same correction in three forms — Parametric, FixedBand, and GraphicEQ. The first two list positive boosts and a separate preamp value; GraphicEQ folds the preamp into the curve so every band sits at or below 0 dB. Numbers will look different across formats; the correction applied is the same.",
                        color = DimWhite,
                        style = MaterialTheme.typography.bodySmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showAutoEqInfo = false }) { Text("OK", color = WarmWhiteAccent) }
            },
        )
    }

    if (showAutoEqSearch) {
        AutoEqSearchDialog(
            onProfileSelected = { entry ->
                showAutoEqSearch = false
                loadAutoEqProfile(entry)
            },
            onDismiss = { showAutoEqSearch = false },
        )
    }

    // Shared composable/lambda slices.
    // Both the portrait body and the landscape two-pane split below call
    // these exact same closures — extracting them to named values here
    // (rather than duplicating the call in each branch) is the guarantee
    // that portrait and landscape can never semantically diverge.
    val controlHeaderContent: @Composable () -> Unit = {
        EqControlHeader(
            presets = presets,
            mode = mode,
            dspMutationEnabled = dspMutationEnabled,
            activePresetName = activePresetName,
            onLoad = { preset ->
                bands = preset.bands
                bandCount = preset.bands.size
                mode = preset.mode
                activePresetName = preset.name
                setAutoEqProfile(null)
                emitConfig()
            },
            onSaveNew = onSavePreset,
            onSaveToCurrent = { name -> onSavePreset(name) },
            onDelete = { name ->
                onDeletePreset(name, mode)
                if (activePresetName == name) activePresetName = null
            },
            onRename = { oldName, newName ->
                onRenamePreset(oldName, newName, mode)
                if (activePresetName == oldName) activePresetName = newName
            },
            onResetFlat = {
                bands = generateBands(bandCount, mode)
                activePresetName = null
                setAutoEqProfile(null)
                emitConfig()
            },
            onImportFile = {
                importLauncher.launch(arrayOf("text/*", "*/*"))
            },
            onSearchAutoEq = {
                showAutoEqSearch = true
            },
            onExportFile = {
                if (bands.isEmpty()) {
                    Toast.makeText(
                        context,
                        "There is no curve to export.",
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    exportLauncher.launch(
                        deriveExportFilename(activePresetName, autoEqProfile, mode)
                    )
                }
            },
            onModeGraphicClick = {
                if (!isAutoEqLocked && mode != EqMode.GRAPHIC) {
                    savedParametricBands = bands
                    mode = EqMode.GRAPHIC
                    val saved = savedGraphicBands
                    if (saved != null) {
                        bands = saved
                        bandCount = saved.size
                    } else {
                        bandCount = 10
                        bands = generateBands(bandCount, mode)
                    }
                    emitConfig()
                }
            },
            onModeParametricClick = {
                if (!isAutoEqLocked && mode != EqMode.PARAMETRIC) {
                    savedGraphicBands = bands
                    mode = EqMode.PARAMETRIC
                    val saved = savedParametricBands
                    if (saved != null) {
                        bands = saved
                        bandCount = saved.size
                    } else {
                        bandCount = 5
                        bands = generateBands(bandCount, mode)
                    }
                    emitConfig()
                }
            },
            enabled = enabled,
            isBitPerfect = isBitPerfect,
            onEnabledCheckedChange = {
                if (isBitPerfect) {
                    showTogglePopup = true
                } else {
                    enabled = it; emitConfig()
                }
            },
            autoEqProfile = autoEqProfile,
            onAutoEqInfoTap = { showAutoEqInfo = true },
            activeCounts = activeCounts,
            bandCount = bandCount,
            onBandCountSelected = ::changeBandCount,
        )
    }

    // Frequency response curve (STICKY — does not scroll in portrait).
    // "Apply EQ" overlays the bottom half of the curve, fading in.
    // Visibility timeout is owned by DspApplyOrchestrator — eqVisibilityTimedOut comes in as a parameter
    // from the ViewModel. The orchestrator's per-stage 30s timer fires via viewModelScope and
    // survives Compose recomposition / navigation.
    // charter.D5 symmetry: no `enabled` guard, so
    // that turning EQ OFF also surfaces Apply Now. The reservoir holds filtered
    // audio after disable, exactly as it holds unfiltered audio after enable —
    // both transitions warrant a flush. BIT_PERFECT is the only hard exclusion
    // (EQ is UI-locked under BP; the reservoir never holds EQ'd audio under BP).
    // EQ and Auditory Comp share a single Apply Now overlay. Each stage
    // has independent dirty + timeout state. EQ timeout must not suppress
    // the overlay when auditory comp is the dirty stage (and vice versa).
    // auditoryCompDirty is derived from buttonState != HIDDEN, which
    // already incorporates auditory comp's own 30s visibility timeout.
    val curveSectionContent: @Composable () -> Unit = {
        val eqShowable = eqDirty && !eqVisibilityTimedOut
        val showApply = !isBitPerfect && isSessionActive && isReservoirStrategy
            && (eqShowable || auditoryCompDirty)
        EqCurveSection(
            bands = bands,
            sampleRateHz = sampleRateHz,
            mode = mode,
            showApply = showApply,
            dspMutationEnabled = dspMutationEnabled,
            onApplyClick = {
                onApplyEq()
                onApplyAuditoryComp()
            },
            onOpenStudio = onOpenTuningStudio,
        )
    }

    val preampStatusContent: @Composable () -> Unit = {
        EqPreampStatusSection(
            preampDb = preampDb,
            onPreampChanged = { newPreamp ->
                preampDb = newPreamp
                emitConfig()
            },
            onPreampCommit = { emitConfigImmediate() },
            // I-ADOPTION-GATED: both BP and adoption are plain interactivity gates on this
            // custom slider; AND them together (no custom-alpha BP path to protect here).
            preampEnabled = !isBitPerfect && dspMutationEnabled,
            enabled = enabled,
            userHeadroomDb = userHeadroomDb,
            isBitPerfect = isBitPerfect,
        )
    }

    val gainStagingContent: @Composable () -> Unit = {
        GainStagingSection(
            preampDb = preampDb,
            userHeadroomDb = userHeadroomDb,
            enabled = enabled,
            isBitPerfect = isBitPerfect,
            bands = bands,
            onHeadroomChanged = { newHeadroom ->
                userHeadroomDb = newHeadroom
                emitConfig()
            },
            auditoryCompEnabled = auditoryCompEnabled,
            auditoryCompReferenceLevelDb = auditoryCompReferenceLevelDb,
            onAuditoryCompEnabledChanged = onAuditoryCompEnabledChanged,
            onAuditoryCompReferenceLevelChanged = onAuditoryCompReferenceLevelChanged,
            dspMutationEnabled = dspMutationEnabled,
        )
    }

    val onGraphicGainChangedShared: (Int, Float) -> Unit = { index, newGain ->
        // Guards against a
        // stale drag-gesture closure firing after a structural mutation
        // (band add/remove) shifted or shrank `bands` out from under it.
        if (index < bands.size) {
            bands = bands.toMutableList().also {
                it[index] = bands[index].copy(gainDb = newGain)
            }
            emitConfig()
        }
    }
    val onParametricBandChangedShared: (Int, BiquadBand) -> Unit = { index, newBand ->
        // Guards against a
        // stale drag-gesture closure firing after a structural mutation
        // (band add/remove) shifted or shrank `bands` out from under it.
        if (index < bands.size) {
            bands = bands.toMutableList().also {
                it[index] = newBand
            }
            emitConfig()
        }
    }

    if (voxDims.orientation == VoxOrientation.Landscape) {
        // Landscape two-pane split.
        // LEFT (control desk): a single scrolling column of the band rows
        // (GainStagingSection + eqBandListContent, reusing the exact same
        // mutation callbacks the portrait LazyColumn wires), plus the
        // desk-foot Add/Delete-band affordance — the SOLE band-count
        // mutation surface in this pane (portrait has no per-card delete either).
        // RIGHT (visualizer): mode toggle + band-count selector + Presets
        // strip (EqControlHeader), then the capped-height curve
        // (EqCurveSection sizes off voxDims.eqCurveHeight, already a
        // per-bucket cap), then preamp + status badges.
        TwoPaneHost(
            spec = TwoPaneSpecs.Dsp,
            modifier = modifier,
            left = {
                val paneDims = LocalVoxDimensions.current
                val deskBandListState = rememberLazyListState()
                Column(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        state = deskBandListState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = paneDims.horizontalPadding)
                            .imePadding(),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        item(key = "gain_staging") { gainStagingContent() }
                        eqBandListContent(
                            bands = bands,
                            mode = mode,
                            isAutoEqLocked = isAutoEqLocked,
                            isBitPerfect = isBitPerfect,
                            dspMutationEnabled = dspMutationEnabled,
                            bandListState = deskBandListState,
                            onGraphicGainChanged = onGraphicGainChangedShared,
                            onGraphicCommit = { emitConfigImmediate() },
                            onParametricBandChanged = onParametricBandChangedShared,
                            onParametricCommit = { emitConfigImmediate() },
                            // No per-card Parametric delete affordance: portrait has none, and landscape must match.
                            // Desk-foot Remove/Add Band (below) is the sole structural-mutation
                            // surface for the band list in both orientations.
                            //
                            // Maintains the in-flight-drag count the
                            // maintains the in-flight-drag count the
                            // desk-foot Add/Remove affordance gates on below.
                            onDragActiveChanged = { active ->
                                activeDragCount = (activeDragCount + if (active) 1 else -1)
                                    .coerceAtLeast(0)
                            },
                        )
                        item { Spacer(modifier = Modifier.height(paneDims.spacerSm)) }
                    }
                    EqDeskFootBandControls(
                        activeCounts = activeCounts,
                        bandCount = bandCount,
                        // ANDs in the in-flight-drag guard
                        // alongside the BP/AutoEQ-lock
                        // gates, so Add/Remove-Band cannot fire mid-drag.
                        dspMutationEnabled = dspMutationEnabled && !isAutoEqLocked && activeDragCount == 0,
                        // GRAPHIC desk-foot keeps the
                        // regenerate-to-N-ISO-bands semantics via
                        // changeBandCount (inherent to ISO
                        // layouts). PARAMETRIC desk-foot does targeted
                        // incremental surgery (remove-last / append-neutral)
                        // instead of regenerating every band to flat; the
                        // Int argument threaded through onRemoveBand/onAddBand
                        // is the activeCounts-derived prev/next COUNT used
                        // only for GRAPHIC's changeBandCount call — the
                        // PARAMETRIC branch ignores it (its enablement floor/
                        // ceiling still comes from the same prevCount/
                        // nextCount != null check below, since activeCounts
                        // for PARAMETRIC is the contiguous 1..31 range).
                        //
                        // `removeParametricBand` takes an INDEX, not a count.
                        // `bandCount - 1` is coincidentally equal to
                        // `bands.lastIndex` (contiguous 1..N sizing), but
                        // spelling it as `bands.lastIndex` says what it is —
                        // the index of the last band — rather than relying on
                        // a count/index numerical coincidence.
                        onRemoveBand = if (mode == EqMode.PARAMETRIC) {
                            { _: Int -> removeParametricBand(bands.lastIndex) }
                        } else {
                            ::changeBandCount
                        },
                        onAddBand = if (mode == EqMode.PARAMETRIC) {
                            { _: Int -> appendParametricBand() }
                        } else {
                            ::changeBandCount
                        },
                    )
                }
            },
            right = {
                val paneDims = LocalVoxDimensions.current
                // Horizontal insets are owned by the content functions, applied
                // exactly once — portrait parity: the portrait
                // Column below (no `right =` branch) wraps these same three
                // functions with no horizontal padding of its own, because
                // controlHeaderContent (EqControlHeader), curveSectionContent
                // (EqCurveSection), and preampStatusContent
                // (EqPreampStatusSection) all pad themselves internally with
                // voxDims.horizontalPadding. This Column must NOT add a second
                // paneDims.horizontalPadding on top — that double-pay (28dp pane
                // + 28dp internal at Large-bucket panes) is what starved the
                // condensed header row.
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                ) {
                    controlHeaderContent()
                    Spacer(modifier = Modifier.height(paneDims.spacerSm))
                    curveSectionContent()
                    preampStatusContent()
                    Spacer(modifier = Modifier.height(32.dp))
                }
            },
        )
    } else {
        Column(
            modifier = modifier.fillMaxSize(),
        ) {
            controlHeaderContent()
            curveSectionContent()
            preampStatusContent()

            Spacer(modifier = Modifier.height(4.dp))

            // Scrollable content: Gain Staging + Band list.
            // bandListState hoisted here so the inline-freq popover in ParametricBandCard
            // can observe isScrollInProgress and dismiss without committing on scroll.
            val bandListState = rememberLazyListState()
            LazyColumn(
                state = bandListState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = voxDims.horizontalPadding)
                    .imePadding(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                item(key = "gain_staging") { gainStagingContent() }

                eqBandListContent(
                    bands = bands,
                    mode = mode,
                    isAutoEqLocked = isAutoEqLocked,
                    isBitPerfect = isBitPerfect,
                    dspMutationEnabled = dspMutationEnabled,
                    bandListState = bandListState,
                    onGraphicGainChanged = onGraphicGainChangedShared,
                    onGraphicCommit = { emitConfigImmediate() },
                    onParametricBandChanged = onParametricBandChangedShared,
                    onParametricCommit = { emitConfigImmediate() },
                )
                item { Spacer(modifier = Modifier.height(32.dp)) }
            }
        }
    }
}

/**
 * Landscape-only desk-foot Add/Delete-band
 * affordance for the EQ control desk (left pane).
 *
 * Enablement floor/ceiling: [bandCount]'s position
 * in [activeCounts] (Graphic chips 5/7/10/15/31, Parametric 1..31 — the same
 * lists [EqControlHeader]'s count chips already iterate) determines whether
 * "Remove Band" / "Add Band" are enabled, exactly as the pill-stepping did.
 *
 * What the buttons DO on click is caller-supplied
 * via [onRemoveBand] / [onAddBand] rather than hardcoded to
 * `changeBandCount`. The `Int` argument passed to each is the
 * activeCounts-derived prev/next count — meaningful for GRAPHIC (wired
 * to `changeBandCount`, regenerate-to-N-ISO-bands) but ignored by
 * the PARAMETRIC wiring at the call site, which does targeted
 * remove-last-band / append-neutral-band surgery instead of a flat
 * regenerate. Never composed in portrait.
 */
@Composable
private fun EqDeskFootBandControls(
    activeCounts: List<Int>,
    bandCount: Int,
    dspMutationEnabled: Boolean,
    onRemoveBand: (Int) -> Unit,
    onAddBand: (Int) -> Unit,
) {
    val voxDims = LocalVoxDimensions.current
    val currentIndex = activeCounts.indexOf(bandCount)
    val prevCount = if (currentIndex > 0) activeCounts[currentIndex - 1] else null
    val nextCount = if (currentIndex in 0 until activeCounts.lastIndex) activeCounts[currentIndex + 1] else null
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = voxDims.horizontalPadding, vertical = voxDims.spacerSm),
        horizontalArrangement = Arrangement.spacedBy(voxDims.spacerSm),
    ) {
        TextButton(
            onClick = { prevCount?.let(onRemoveBand) },
            enabled = dspMutationEnabled && prevCount != null,
            modifier = Modifier.weight(1f),
        ) {
            Icon(Icons.Outlined.Remove, contentDescription = null)
            Spacer(modifier = Modifier.width(4.dp))
            // registry.L1 — wrap-mismatch demonstrated at 360dp pane floor +
            // fontScale 1.5; clamp to one line inside the TextButton.
            Text("Remove Band", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        TextButton(
            onClick = { nextCount?.let(onAddBand) },
            enabled = dspMutationEnabled && nextCount != null,
            modifier = Modifier.weight(1f),
        ) {
            Icon(Icons.Outlined.Add, contentDescription = null)
            Spacer(modifier = Modifier.width(4.dp))
            Text("Add Band", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
