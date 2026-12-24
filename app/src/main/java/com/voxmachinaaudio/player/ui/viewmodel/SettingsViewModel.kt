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

package com.voxmachinaaudio.player.ui.viewmodel

import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.voxmachinaaudio.player.data.loudness.rekickBackfillForTempo
import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.engine.PlaybackEngine
import com.voxmachinaaudio.player.engine.gain.GainControllerSettingsFacade
import com.voxmachinaaudio.player.engine.gain.RgSink
import com.voxmachinaaudio.player.persistence.PlaybackStateStore
import com.voxmachinaaudio.player.persistence.TransitionPreferenceStore
import com.voxmachinaaudio.player.service.PlaybackService
import com.voxmachinaaudio.player.ui.screens.settings.ModulatedRateInputs
import com.voxmachinaaudio.player.ui.screens.settings.WideTargetInputs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Settings ViewModel — HVC-aware state container for the Settings screen.
 *
 * Observes [PlaybackEngine.hvcPresent], [PlaybackEngine.hvcVolumeDbFlow], and
 * [PlaybackEngine.rgSinkFlow] to expose current HVC state to the Settings UI.
 * Implements [GainControllerSettingsFacade] as the **sole write authority** for
 * [setRgSink] and [setHvcVolumeDb] per I-COMPILE-ENFORCED-WRITER-NARROWING.
 *
 * **I-RG-SIBLING-FLIP:** [setRgSink] is the single mutator for the ReplayGain selector.
 * Tapping the DVC-section RG toggle calls [setRgSink] with [RgSink.DIGITAL];
 * tapping the HVC-section RG toggle calls [setRgSink] with [RgSink.HARDWARE];
 * tapping either to disable calls [setRgSink] with [RgSink.DISABLED].
 * The sibling toggle visibly flips off because both read the same [rgSink] StateFlow —
 * no second write call is needed.
 *
 * **I-SLIDER-ALWAYS-INTERACTIVE:** [setHvcVolumeDb] is unconditionally exposed with no
 * DVC-state gating. The HVC slider in Settings is always interactive.
 *
 * **Binding:** [bindService] must be called before any UI observation begins.
 * The bind is one-shot protected — subsequent calls with the same service are no-ops.
 */
class SettingsViewModel : ViewModel(), GainControllerSettingsFacade {

    private companion object {
        const val TAG = "SettingsViewModel"
    }

    private var engine: PlaybackEngine? = null
    private var stateStore: PlaybackStateStore? = null
    private var service: PlaybackService? = null

    /**
     * Process-restart persistence for
     * [com.voxmachinaaudio.player.engine.gain.NormalizationSource].
     * Constructed in [bindService]; [setNormalizationSource] writes through
     * to it on every call so the persisted mirror can never observably lag
     * the in-memory selector within a live process. See
     * [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore]'s
     * class KDoc, fourth-key section, for the full cure.
     */
    private var loudnessAcquisitionPreferenceStore: com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore? = null


    /** Persists the two crossfade lengths; constructed in [bindService]. */
    private var transitionPreferenceStore: TransitionPreferenceStore? = null
    /** The application context, for the work a committed preference starts. */
    private var preferenceContext: android.content.Context? = null

    /**
     * The pure mirror of both lengths (see [PassageSliderMirror]): the surface's source of truth and the engine's
     * feed. It holds the engine feed until the persisted pair is seeded, so no commit can erase the sibling.
     */
    private val passageMirror = PassageSliderMirror { l, s ->
        engine?.setPassageSliders(l, s) ?: Log.w(TAG, "setPassageSliders before engine bound — no-op")
    }

    /** Transition length L in whole seconds (0 = Seamless). */
    val transitionSeconds: StateFlow<Int> = passageMirror.transition

    /** Skip length S in whole seconds (0 = Seamless). */
    val skipSeconds: StateFlow<Int> = passageMirror.skip


    private val _hvcPresent = MutableStateFlow(false)
    /**
     * True when the attached DAC exposes a usable Hardware Volume Control.
     * Drives the conditional render of the HVC section (I-HVC-SECTION-CONDITIONAL).
     * When false, the HVC section is NOT rendered at all (no collapsed shell).
     */
    val hvcPresent: StateFlow<Boolean> = _hvcPresent.asStateFlow()

    private val _hvcCapabilitySupportsBalance = MutableStateFlow(false)
    /**
     * True when the HVC Feature Unit supports per-channel volume (enables hardware balance sliders).
     * Derived from [HvcCapability.supportsHardwareBalance] on USB attach.
     */
    val hvcCapabilitySupportsBalance: StateFlow<Boolean> = _hvcCapabilitySupportsBalance.asStateFlow()


    private val _hvcVolumeRange = MutableStateFlow<HvcVolumeRange?>(null)
    /**
     * DAC-reported HVC volume range. Drives the HVC slider [valueRange] in [SettingsScreen].
     *
     * Null when no DAC is attached or HVC was not classified usable — UI falls back to the
     * conservative -60..0 dB range (I-NULL-RANGE-CONSERVATIVE).
     * Non-null when the scan completed with a usable HVC Feature Unit: the slider's
     * reachable bounds equal the rocker's clamp range (I-SLIDER-ROCKER-PARITY).
     *
     * Updated by collecting [PlaybackEngine.hvcVolumeRangeFlow].
     */
    val hvcVolumeRange: StateFlow<HvcVolumeRange?> = _hvcVolumeRange.asStateFlow()


    private val _hvcVolumeDb = MutableStateFlow(-20.0f)
    /**
     * Current HVC volume setpoint in dB. Drives the HVC slider display.
     * Updated by observing [PlaybackEngine.hvcVolumeDbFlow].
     */
    val hvcVolumeDb: StateFlow<Float> = _hvcVolumeDb.asStateFlow()


    private val _hvcStepN = MutableStateFlow(1)
    /**
     * Current per-DAC rocker/panel granularity multiple N (native steps per rocker press).
     * Drives the granularity slider in [HvcSection]. Mirrors [PlaybackService.hvcStepN];
     * resolved and persisted service-side. The slider's reachable range is derived in the UI
     * from [hvcVolumeRange] via [com.voxmachinaaudio.player.audio.hvc.HvcStepGranularity].
     */
    val hvcStepN: StateFlow<Int> = _hvcStepN.asStateFlow()


    private val _hvcBalanceLeftDb = MutableStateFlow(0f)
    /**
     * Current HVC left-channel balance offset in dB. Default 0 dB.
     *
     * Drives the left-channel balance slider in [HvcSection] when per-channel
     * topology is present. Updated by observing [PlaybackEngine.hvcBalanceLeftDbFlow].
     *
     * Only surfaced in the UI when [hvcCapabilitySupportsBalance] is true.
     */
    val hvcBalanceLeftDb: StateFlow<Float> = _hvcBalanceLeftDb.asStateFlow()

    private val _hvcBalanceRightDb = MutableStateFlow(0f)
    /**
     * Current HVC right-channel balance offset in dB. Default 0 dB.
     *
     * See [hvcBalanceLeftDb] for full contract.
     */
    val hvcBalanceRightDb: StateFlow<Float> = _hvcBalanceRightDb.asStateFlow()


    private val _rgSink = MutableStateFlow(RgSink.DIGITAL)
    /**
     * Current ReplayGain sink. Drives both the DVC-section and HVC-section RG toggles.
     * DVC-RG toggle displays as on iff rgSink == DIGITAL.
     * HVC-RG toggle displays as on iff rgSink == HARDWARE.
     * I-RG-SIBLING-FLIP falls out of both toggles reading this single StateFlow.
     */
    val rgSink: StateFlow<RgSink> = _rgSink.asStateFlow()


    private val _normalizationSource = MutableStateFlow(com.voxmachinaaudio.player.engine.gain.NormalizationSource.REPLAYGAIN)

    /**
     * Current [com.voxmachinaaudio.player.engine.gain.NormalizationSource]
     * selection. Drives the Loudness Normalization toggle's displayed state
     * (`== LOUDNESS`) and — per the mutual-exclusion law —
     * the ReplayGain section's displayed "active" state, which is
     * `rgSink != DISABLED && normalizationSource == REPLAYGAIN` rather than
     * `rgSink != DISABLED` alone (see [SettingsScreen]'s call site for the
     * exact composition). **I-RG-SIBLING-FLIP generalizes to a three-way
     * selector unchanged** — activating LOUDNESS never issues a second write
     * to clear RG; both features' toggles read this ONE StateFlow, exactly as
     * [rgSink]'s own two toggles already do for the DIGITAL/HARDWARE axis.
     */
    val normalizationSource: StateFlow<com.voxmachinaaudio.player.engine.gain.NormalizationSource> =
        _normalizationSource.asStateFlow()


    private val _modulatedRateInputs = MutableStateFlow(ModulatedRateInputs.Absent)
    private val _wideTargetInputs = MutableStateFlow(WideTargetInputs())
    internal val wideTargetInputs: StateFlow<WideTargetInputs> = _wideTargetInputs.asStateFlow()
    private data class WideSelectionFeedback(val vendorId: Int, val productId: Int, val message: String)
    private val wideSelectionMessage = MutableStateFlow<WideSelectionFeedback?>(null)
    private val wideSelectionPending = MutableStateFlow(false)

    fun selectWideOutputTarget(selection: com.voxmachinaaudio.player.common.WideOutputTargetState) {
        val svc = service ?: return
        persistWideOutputSelection(selection) {
            svc.selectWideOutputTarget(selection.vendorId, selection.productId, selection.target)
        }
    }

    /** The write boundary is injectable; the production caller above retains the service as sole committer. */
    internal fun persistWideOutputSelection(
        selection: com.voxmachinaaudio.player.common.WideOutputTargetState,
        write: suspend () -> com.voxmachinaaudio.player.common.WideSelectionOutcome,
    ) {
        if (!wideSelectionPending.compareAndSet(false, true)) return
        wideSelectionMessage.value = null
        _wideTargetInputs.value = _wideTargetInputs.value.copy(selectionInFlight = true, selectionMessage = null)
        // Enter try/finally immediately, including when the ViewModel scope has already been cancelled.
        viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                val outcome = write()
                if (outcome == com.voxmachinaaudio.player.common.WideSelectionOutcome.SAVED) {
                    val current = _wideTargetInputs.value
                    if (current.vendorId == selection.vendorId && current.productId == selection.productId) {
                        _wideTargetInputs.value = current.copy(stored = selection)
                    }
                } else {
                    // Three true causes, never conflated, and none asks the listener to inspect hardware.
                    val message = when (outcome) {
                        com.voxmachinaaudio.player.common.WideSelectionOutcome.SAVE_FAILED ->
                            "The Engine could not save this output choice, so it was not applied."
                        com.voxmachinaaudio.player.common.WideSelectionOutcome.LOCKED ->
                            "Output choices cannot change while the next track is being prepared; the choice was not applied."
                        else -> "This output choice is no longer available, so the Engine did not apply it."
                    }
                    wideSelectionMessage.value = WideSelectionFeedback(selection.vendorId, selection.productId, message)
                }
            } finally {
                wideSelectionPending.value = false
                _wideTargetInputs.value = _wideTargetInputs.value.copy(selectionInFlight = false)
            }
        }
    }

    /**
     * The creed picker's inputs as one published value: the listener's stored target rate (null =
     * unset), the Engine-held step-down cap and the witnessed DAC DSD profile - all three read from the
     * Engine's PUBLISHED diagnostics (`modulatedStoredRate`, `modulatedRateCap`,
     * `device.dacCapabilities.dsdProfile`), never from a copy. They are NOT in the session-static
     * diagnostics tier, hence this projection (the Settings picker collects it locally).
     */
    internal val modulatedRateInputs: StateFlow<ModulatedRateInputs> = _modulatedRateInputs.asStateFlow()

    /**
     * The picker's rate SELECTION door: the dropdown's selection event reaches
     * [PlaybackService.selectModulatedTargetDsdRate], which persists the choice, applies it and lifts the
     * Engine-held cap (even on the same value). Called before the service is bound it is a logged no-op.
     */
    fun selectModulatedTargetDsdRate(rate: com.voxmachinaaudio.player.audio.dsd.DsdRate) {
        val svc = service ?: run {
            Log.w(TAG, "selectModulatedTargetDsdRate called before service bound - no-op")
            return
        }
        viewModelScope.launch { svc.selectModulatedTargetDsdRate(rate) }
    }


    /**
     * True when an HVC-absent dialog should be shown for the current attach event.
     *
     * Derived externally by MainActivity from [PlaybackEngine.hvcPresent] and USB attach
     * event flow — not stored here (dialog fire is attach-event-driven, not persisted state).
     * This ViewModel provides the [hvcPresent] observation; MainActivity decides whether to
     * show the dialog on each USB attach based on !hvcPresent at that moment.
     */


    /**
     * Bind this ViewModel to the live [PlaybackService] and start observing engine state-flows.
     *
     * One-shot: subsequent calls with the same service are no-ops. Mirrors
     * [PlaybackViewModel.bindService] — same bind discipline.
     *
     * @param service The bound [PlaybackService].
     * @param store   The live [PlaybackStateStore] (for persisting HVC volume writes).
     */
    fun bindService(service: PlaybackService, store: PlaybackStateStore) {
        if (engine != null) return
        val eng = service.engine
        engine = eng
        stateStore = store
        this.service = service

        // The persisted NormalizationSource mirror
        // (see loudnessAcquisitionPreferenceStore KDoc). Shares the same
        // DataStore file PlaybackViewModel's own LoudnessAcquisitionPreferenceStore
        // instance reads/writes — DataStore's own Context-scoped singleton
        // delegate makes two independent instances observe/write the same
        // underlying file coherently (the identical pattern
        // PlaybackViewModel and SettingsViewModel already share for other
        // per-feature stores in this codebase).
        loudnessAcquisitionPreferenceStore = com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore(
            service.applicationContext,
            viewModelScope,
        )

        // The crossfade lengths. The mirrors are seeded from the store's one-shot
        // readers (not from the store's flows, which start at their default until DataStore answers). A commit
        // that lands before the seed arrives wins: the seed skips any value the listener has already set.
        preferenceContext = service.applicationContext
        transitionPreferenceStore = TransitionPreferenceStore(service.applicationContext, viewModelScope)
        viewModelScope.launch {
            // A failed read defaults each length to 0 (Seamless) and logs; it never crashes the bind.
            val storedL = try {
                TransitionPreferenceStore.readTransitionSecondsOnce(service.applicationContext)
            } catch (t: Throwable) {
                if (t is VirtualMachineError) throw t
                Log.w(TAG, "Passage transition-seconds unreadable — defaulting to 0", t)
                0
            }
            val storedS = try {
                TransitionPreferenceStore.readSkipSecondsOnce(service.applicationContext)
            } catch (t: Throwable) {
                if (t is VirtualMachineError) throw t
                Log.w(TAG, "Passage skip-seconds unreadable — defaulting to 0", t)
                0
            }
            passageMirror.seed(storedL, storedS)
        }

        // Project the creed picker's three inputs from the published
        // diagnostics. The profile compares by identity (a rescan publishes a fresh object; the structural
        // equality of its maps would be paid on every diagnostics tick for nothing).
        viewModelScope.launch {
            eng.playbackDiagnostics
                .map { d ->
                    ModulatedRateInputs(d.modulatedStoredRate, d.modulatedRateCap, d.device?.dacCapabilities?.dsdProfile)
                }
                .distinctUntilChanged { a, b ->
                    a.stored == b.stored && a.cap == b.cap && a.dsdProfile === b.dsdProfile
                }
                .collect { _modulatedRateInputs.value = it }
        }

        viewModelScope.launch {
            kotlinx.coroutines.flow.combine(
                service.wideOutputTargetState, eng.playbackDiagnostics, wideSelectionMessage, wideSelectionPending,
            ) { stored, diagnostics, feedback, pending ->
                val dac = diagnostics.device
                WideTargetInputs(
                    stored = stored,
                    vendorId = dac?.vendorId,
                    productId = dac?.productId,
                    profiles = dac?.dacCapabilities?.descriptorProfiles.orEmpty(),
                    quirkProfile = dac?.quirkProfile ?: com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
                    refusedRatesHz = eng.refusedProvisionalRatesHz,
                    selectionMessage = feedback?.takeIf { it.vendorId == dac?.vendorId && it.productId == dac?.productId }?.message,
                    selectionInFlight = pending,
                )
            }.distinctUntilChanged { a, b ->
                a.stored == b.stored && a.vendorId == b.vendorId && a.productId == b.productId &&
                    a.profiles === b.profiles && a.quirkProfile == b.quirkProfile &&
                    a.refusedRatesHz == b.refusedRatesHz &&
                    a.selectionMessage == b.selectionMessage && a.selectionInFlight == b.selectionInFlight
            }.collect {
                // Do not let a queued older combine emission reopen the controls or restore an older saved pair.
                _wideTargetInputs.value = it.copy(stored = service.wideOutputTargetState.value,
                    selectionInFlight = wideSelectionPending.value)
            }
        }

        // Mirror hvcPresent from engine (live computed property — poll via dedicated flow)
        viewModelScope.launch {
            eng.hvcVolumeDbFlow.collect { db ->
                _hvcVolumeDb.value = db
            }
        }

        // Collect the DAC-adaptive range flow so the Settings slider bounds track the
        // real DAC range reactively across attach/detach/reattach cycles.
        // Null on detach → UI falls back to -60..0 (I-NULL-RANGE-CONSERVATIVE).
        viewModelScope.launch {
            eng.hvcVolumeRangeFlow.collect { range ->
                _hvcVolumeRange.value = range
            }
        }

        viewModelScope.launch {
            eng.rgSinkFlow.collect { sink ->
                _rgSink.value = sink
            }
        }

        // Mirror the engine's
        // NormalizationSource selector (see normalizationSource KDoc).
        viewModelScope.launch {
            eng.normalizationSourceFlow.collect { source ->
                _normalizationSource.value = source
            }
        }

        // Mirror the service-resolved granularity N so the
        // Settings slider reflects the per-DAC preference across attach/detach and re-resolve.
        viewModelScope.launch {
            service.hvcStepN.collect { n ->
                _hvcStepN.value = n
            }
        }

        viewModelScope.launch {
            eng.hvcBalanceLeftDbFlow.collect { db ->
                _hvcBalanceLeftDb.value = db
            }
        }

        viewModelScope.launch {
            eng.hvcBalanceRightDbFlow.collect { db ->
                _hvcBalanceRightDb.value = db
            }
        }

        // hvcPresent is a computed val (not a StateFlow) on PlaybackEngine.
        // Derive it by observing hvcVolumeDbFlow changes (which update whenever HVC state
        // changes) and re-reading hvcPresent each time.
        //
        // The DAC-adaptive slider range uses a dedicated StateFlow
        // (hvcVolumeRangeFlow / _hvcVolumeRange) collected above; hvcPresent
        // retains the poll-on-hvcVolumeDb idiom until a dedicated flow is available.
        // The MainActivity's own USB-attach observation drives the dialog; this VM
        // mirrors hvcPresent for the Settings HVC section conditional render.
        viewModelScope.launch {
            _hvcPresent.value = eng.hvcPresent
            // Re-read on every hvcVolumeDb change (volume changes only happen when HVC is
            // active, so hvcPresent is guaranteed true when this fires — good for the
            // section-show case). The section-hide case (DAC detach) is covered by the
            // hvcVolumeDbFlow settling to the default -20.0f on next attach.
            eng.hvcVolumeDbFlow.collect {
                _hvcPresent.value = eng.hvcPresent
            }
        }

        Log.d(TAG, "SettingsViewModel bound to engine")
    }

    /**
     * Update hvcPresent and hvcCapabilitySupportsBalance — called from MainActivity on USB attach
     * events (dacReadyEvent) so the HVC section conditional render responds to device changes.
     *
     * @param present       True when the newly attached DAC is HVC-capable.
     * @param supportsBalance True when the HVC topology supports per-channel hardware balance.
     */
    fun setHvcPresent(present: Boolean, supportsBalance: Boolean = false) {
        _hvcPresent.value = present
        _hvcCapabilitySupportsBalance.value = supportsBalance
    }


    /**
     * Update the ReplayGain sink (I-RG-SIBLING-FLIP single mutator).
     *
     * Write authority: this ViewModel only. Delegates to [PlaybackEngine.setRgSink]
     * which delegates to [GainController.setRgSink] (internal).
     *
     * Both the DVC-section and HVC-section RG toggles call this method. The [rgSink]
     * StateFlow update causes both toggles to recompose simultaneously — sibling flip
     * by observation, not by a second write.
     *
     * **Note:** this raw mutator does
     * NOT itself touch [normalizationSource] — [setReplayGainToggle] below is
     * the UI-facing entry point that composes both writes for the
     * cross-feature mutual exclusion (I-RG-SIBLING-FLIP generalized to
     * I-LN-RG-SIBLING-FLIP). Kept raw/uncomposed here because
     * [GainControllerSettingsFacade] is a narrow interface implemented by
     * this class alone; widening its single-parameter contract to also write
     * a second selector would blur "sink write" and "source write" into one
     * call, losing the ability to reason about each independently in tests.
     *
     * **Process-restart persistence.** This method
     * also persists the sink via [loudnessAcquisitionPreferenceStore] — the same
     * "write together, never observably diverge within a live process" discipline
     * [setNormalizationSource] uses for its own selector. Without it, `rgSink`
     * resets to DIGITAL on every process start, orphaning a persisted LOUDNESS
     * source onto a sink the listener never chose (worst case: a DVC-off listener
     * loses Loudness Normalization entirely across restart). This is the single
     * writer for every production sink flip — both composed toggle entry points
     * ([setReplayGainToggle], [setLoudnessNormalizationToggle]) route their
     * `decision.rgSink` through here — so one persist call covers them all. The
     * Heretical toggle path discards `decision.rgSink` and never reaches this
     * method, so no placeholder sink is ever persisted.
     */
    override fun setRgSink(sink: RgSink) {
        engine?.setRgSink(sink)
            ?: Log.w(TAG, "setRgSink called before engine bound — no-op")
        viewModelScope.launch {
            loudnessAcquisitionPreferenceStore?.setRgSink(sink)
        }
    }

    /**
     * UI-facing ReplayGain toggle entry point — composes [setRgSink] with
     * the cross-feature mutual exclusion, decided by the
     * side-effect-free [com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideReplayGainToggle]
     * core (I-LN-RG-SIBLING-FLIP — see that object's KDoc for the full law).
     *
     * @param sink The new sink selection ([RgSink.DIGITAL] from the
     *   DVC-section toggle, [RgSink.HARDWARE] from the HVC-section toggle,
     *   or [RgSink.DISABLED] from either toggle turning off).
     */
    fun setReplayGainToggle(sink: RgSink) {
        val decision = com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideReplayGainToggle(
            requestedSink = sink,
            currentSource = _normalizationSource.value,
        )
        decision.rgSink?.let { setRgSink(it) }
        decision.normalizationSource?.let { setNormalizationSource(it) }
    }

    /**
     * UI-facing Loudness Normalization toggle entry point — the sink-aware
     * mirror image of [setReplayGainToggle], decided by
     * [com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideLoudnessToggle].
     *
     * **Does NOT itself run the consent flow** — the caller (the
     * Settings screen's LN toggle handler) gates the FIRST-ever flip on
     * [PlaybackViewModel.acceptLoudnessConsent] before ever calling this
     * method; see that function's KDoc.
     *
     * @param requestedSink The sink the toggle gesture requests
     *   ([RgSink.DIGITAL] from the DVC-section toggle, [RgSink.HARDWARE] from
     *   the HVC-section toggle, or [RgSink.DISABLED] from either toggle
     *   turning off).
     */
    fun setLoudnessNormalizationToggle(requestedSink: RgSink) {
        val decision = com.voxmachinaaudio.player.engine.gain.NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = requestedSink,
            currentSource = _normalizationSource.value,
        )
        decision.rgSink?.let { setRgSink(it) }
        decision.normalizationSource?.let { setNormalizationSource(it) }
    }

    /**
     * Update the active normalization source (the mutual-exclusion
     * writer). The Settings
     * ViewModel is the sole write authority, mirroring [setRgSink] exactly —
     * [com.voxmachinaaudio.player.engine.gain.GainController.setNormalizationSource]
     * is `internal`; this is the one public call path to it
     * ([GainControllerSettingsFacade]-analogous shape, though
     * `NormalizationSource` is not itself added to that interface — see the
     * class KDoc note on why: the facade's I-COMPILE-ENFORCED-WRITER-NARROWING
     * discipline is about narrowing to "Settings ViewModel only," which this
     * method already satisfies as a plain method on this same class).
     *
     * **First-ever flip runs the consent flow — NOT enforced here.**
     * This method is the mechanical write; the caller (the Settings screen's
     * LN toggle handler) is responsible for gating the FIRST flip on
     * [PlaybackViewModel.acceptLoudnessConsent] (the first flip of the LN toggle
     * presents one consent dialog; accepting enables acquisition and makes LN active immediately). Subsequent flips (post-consent) call
     * this directly with no dialog, matching RG's own toggle behavior.
     *
     * **Selector concurrency.** Memory visibility of the `StateFlow` write is
     * not the hazard — a plain reference publish is never at risk
     * of a torn read. **The real hazard, and its cure:**
     * [PlaybackService] now registers a collector on
     * [PlaybackEngine.normalizationSourceFlow] (mirroring its own
     * `rgSinkFlow`/`replayGainMode` collectors) that dispatches a corrective
     * HVC SET_CUR resync whenever a selector flip transitions while
     * `RgSink.HARDWARE` is the live sink — see that collector's own KDoc in
     * `PlaybackService.kt`. Without that collector, a flip during
     * HARDWARE would leave the Feature Unit holding the PRIOR source's dB
     * offset indefinitely while the readout already claims the new one
     * (the dispatch reads the HEARD source,
     * so a flip inside a pending window reaches the DAC at the boundary) — a stale-gain bug,
     * not a memory-visibility one. This method's write is what that
     * collector observes; the hazard is covered by the collector's
     * EXISTENCE, not by any property of the `StateFlow` write itself.
     *
     * **Process-restart persistence.** This method also
     * persists the selection via [loudnessAcquisitionPreferenceStore] —
     * see that field's KDoc and
     * [com.voxmachinaaudio.player.persistence.LoudnessAcquisitionPreferenceStore]'s
     * fourth-key section for the full cure (a process restart must not
     * silently revert application to REPLAYGAIN while the persisted
     * acquisition preference keeps the scanner running).
     *
     * @param source The new [com.voxmachinaaudio.player.engine.gain.NormalizationSource] selection.
     */
    fun setNormalizationSource(source: com.voxmachinaaudio.player.engine.gain.NormalizationSource) {
        engine?.setNormalizationSource(source)
            ?: Log.w(TAG, "setNormalizationSource called before engine bound — no-op")
        viewModelScope.launch {
            loudnessAcquisitionPreferenceStore?.setNormalizationSource(source)
        }
    }

    /**
     * Commit the transition length L (whole seconds, clamped to 0-12). Updates the VM mirror of BOTH lengths,
     * hands the engine both values FROM THE MIRROR (never from the sibling flow's `.value`, which can lag a
     * commit), then persists. Mirrors [setNormalizationSource]'s engine-then-store order.
     */
    fun setTransitionSeconds(seconds: Int) {
        val wasOff = crossfadeOff()
        val clamped = passageMirror.commitTransition(seconds)
        viewModelScope.launch {
            transitionPreferenceStore?.setTransitionSeconds(clamped)
            if (wasOff && clamped > 0) preferenceContext?.let { rekickBackfillForTempo(it) }
        }
    }

    /** Commit the skip length S (whole seconds, clamped to 0-3); the sibling of [setTransitionSeconds]. */
    fun setSkipSeconds(seconds: Int) {
        val wasOff = crossfadeOff()
        val clamped = passageMirror.commitSkip(seconds)
        viewModelScope.launch {
            transitionPreferenceStore?.setSkipSeconds(clamped)
            if (wasOff && clamped > 0) preferenceContext?.let { rekickBackfillForTempo(it) }
        }
    }

    private fun crossfadeOff(): Boolean = passageMirror.transition.value == 0 && passageMirror.skip.value == 0

    /**
     * Update the HVC volume setpoint from the Settings slider (I-SLIDER-ALWAYS-INTERACTIVE).
     *
     * Write authority: this ViewModel only. Delegates to
     * [PlaybackEngine.setHvcVolumeDbConverged] — which clamps to the live DAC range
     * via [com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp.clampAndSnap],
     * updates the engine's in-memory setpoint, and returns the wire-clamped value. The ViewModel hands the returned
     * wire-clamped value to PlaybackService for dispatch; persistence is owned by
     * the service-side `persistHvcVolume` helper, gated on [HvcGestureOutcome.survived]
     * per I-PERSIST-USER-INTENT. The ViewModel does NOT
     * persist directly, does NOT read `engine.hvcVolumeRange` on the dispatch path, does NOT
     * import HvcRangeClamp — a coalesced gesture must not advance persisted state, and the
     * §I.5 layer is preserved by keeping DAC-range knowledge engine-tier.
     * ([PlaybackEngine.hvcVolumeRangeFlow] is collected into [hvcVolumeRange] for the
     * slider bounds — observation only, not consulted here during dispatch.)
     *
     * The slider is always interactive regardless of DVC state. No "frozen" state,
     * no lock glyph — the HVC slider is the direct path to HVC adjustment.
     */
    override fun setHvcVolumeDb(db: Float) {
        val eng = engine ?: run {
            Log.w(TAG, "setHvcVolumeDb called before engine bound — no-op")
            return
        }
        val wireClamped = eng.setHvcVolumeDbConverged(db)
        service?.dispatchHvcSetCurFromSettings(wireClamped)
        Log.d(TAG, "setHvcVolumeDb: $db → wireClamped=$wireClamped")
    }

    /**
     * Set the per-DAC rocker/panel granularity multiple N from the Settings slider. Delegates to [PlaybackService.setHvcStepN], which
     * resolves/clamps against the live range, persists per-DAC, and re-installs the system
     * VolumeProvider. The [hvcStepN] flow reflects the resolved value back to the slider.
     */
    fun setHvcStepN(n: Int) {
        val svc = service ?: run {
            Log.w(TAG, "setHvcStepN called before service bound — no-op")
            return
        }
        svc.setHvcStepN(n)
    }

    /**
     * Update the HVC left-channel balance offset from the Settings slider.
     *
     * Write authority: this ViewModel only (I-COMPILE-ENFORCED-WRITER-NARROWING). Delegates to
     * [PlaybackEngine.setHvcBalanceLeftDb] which delegates to [GainController.setHvcBalanceLeftDb]
     * (internal). After updating the engine state, notifies [PlaybackService] to dispatch a
     * per-channel SET_CUR so the DAC's Feature Unit is updated immediately.
     *
     * Does NOT persist balance to [PlaybackStateStore]. HVC channel balance is session-runtime
     * by deliberate design (slider autonomy across DVC and HVC is
     * intentional; the asymmetry between persisted DVC balance and non-persisted HVC balance
     * is doctrinal, not accidental). Do not cite DVC as precedent; the asymmetry is the
     * policy. The slider resets to 0 dB default on next service bind.
     */
    override fun setHvcBalanceLeftDb(db: Float) {
        val eng = engine ?: run {
            Log.w(TAG, "setHvcBalanceLeftDb called before engine bound — no-op")
            return
        }
        val clamped = eng.setHvcBalanceLeftDb(db)
        // Dispatch per-channel SET_CUR via PlaybackService. The service reads hvcVolumeDb from
        // the engine as the base setpoint; balance offsets are consumed from the engine flows
        // inside dispatchHvcSetCurLocked (read as .value at dispatch time).
        service?.dispatchHvcSetCurFromSettings(eng.hvcVolumeDbValue)
        Log.d(TAG, "setHvcBalanceLeftDb: $db → clamped=$clamped")
    }

    /**
     * Update the HVC right-channel balance offset from the Settings slider.
     *
     * See [setHvcBalanceLeftDb] for full contract.
     */
    override fun setHvcBalanceRightDb(db: Float) {
        val eng = engine ?: run {
            Log.w(TAG, "setHvcBalanceRightDb called before engine bound — no-op")
            return
        }
        val clamped = eng.setHvcBalanceRightDb(db)
        service?.dispatchHvcSetCurFromSettings(eng.hvcVolumeDbValue)
        Log.d(TAG, "setHvcBalanceRightDb: $db → clamped=$clamped")
    }
}
