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

package com.voxmachinaaudio.player.ui.screens.studio

import android.content.ContentResolver
import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * The textured/detent haptic
 * engine's acquisition + hardware-tiering + fault-caged dispatch layer.
 *
 * Vibrator acquisition is reused from
 * `CodexScreen.kt:356-387` (`VibratorManager` API 31+
 * → legacy `Vibrator`, `hasVibrator()` guard, try/catch degrade-silently) —
 * extracted into this reusable helper rather than copy-pasted inline.
 * The tier ladder / continuous-detent dispatch shape is new here.
 *
 * See [StudioHapticCrossings.kt][StudioPaintHapticsDriver] for the
 * Compose-free crossing-detection layer this class dispatches ON — that file
 * has NO `android.*` import at all and is the JVM-testable half; this file
 * is the Android/Vibrator-dispatch half, carried on-device (no JVM harness
 * for the actual `VibrationEffect` call).
 */

/** Hardware tier this instance dispatches through — resolved once at [StudioHaptics.acquire] and cached. */
internal enum class StudioHapticTier {
    /** API 31+ with all three composition primitives this engine uses supported. */
    COMPOSITION_PRIMITIVES,

    /** API 26+ with [Vibrator.hasAmplitudeControl]. */
    AMPLITUDE_CONTROL,

    /** No amplitude control (or API < 26) but a vibrator motor exists — [View.performHapticFeedback] fallback. */
    BASIC,

    /** No vibrator hardware at all (or acquisition failed) — every [StudioHaptics.fire] call is a no-op. */
    NONE,
}

/** Which detent class fired — drives primitive/amplitude/duration selection per tier. */
internal enum class StudioDetentClass {
    /** Per-dB step crossing — the frequent, light tick. */
    LIGHT,

    /** Center (0 dB) or rail (±[STUDIO_PAINT_AXIS_MAX_DB] dB) crossing — heavier, distinct. */
    HEAVY,

    /** Band-center frequency crossing (swept-comb) — dormant, see [STUDIO_HAPTIC_COMB_ENABLED]. */
    COMB,
}


/** [VibrationEffect.Composition] primitive scale (0f-1f) for a [StudioDetentClass.LIGHT] tick. */
internal const val STUDIO_HAPTIC_LIGHT_PRIMITIVE_SCALE = 0.25f

/** [VibrationEffect.Composition] primitive scale (0f-1f) for a [StudioDetentClass.HEAVY] tick. */
internal const val STUDIO_HAPTIC_HEAVY_PRIMITIVE_SCALE = 0.9f

/** [VibrationEffect.Composition] primitive scale (0f-1f) for a [StudioDetentClass.COMB] tick. */
internal const val STUDIO_HAPTIC_COMB_PRIMITIVE_SCALE = 0.2f

/** `createOneShot` amplitude (1-255) for a [StudioDetentClass.LIGHT] tick on the AMPLITUDE_CONTROL tier. */
internal const val STUDIO_HAPTIC_LIGHT_AMPLITUDE = 40

/** `createOneShot` duration (ms) for a [StudioDetentClass.LIGHT] tick on the AMPLITUDE_CONTROL tier. */
internal const val STUDIO_HAPTIC_LIGHT_DURATION_MS = 8L

/** `createOneShot` amplitude (1-255) for a [StudioDetentClass.HEAVY] tick on the AMPLITUDE_CONTROL tier. */
internal const val STUDIO_HAPTIC_HEAVY_AMPLITUDE = 130

/** `createOneShot` duration (ms) for a [StudioDetentClass.HEAVY] tick on the AMPLITUDE_CONTROL tier. */
internal const val STUDIO_HAPTIC_HEAVY_DURATION_MS = 18L

/** `createOneShot` amplitude (1-255) for a [StudioDetentClass.COMB] tick on the AMPLITUDE_CONTROL tier. */
internal const val STUDIO_HAPTIC_COMB_AMPLITUDE = 22

/** `createOneShot` duration (ms) for a [StudioDetentClass.COMB] tick on the AMPLITUDE_CONTROL tier. */
internal const val STUDIO_HAPTIC_COMB_DURATION_MS = 6L

/**
 * Minimum
 * interval between ACCEPTED [StudioHaptics.fire] dispatches, in
 * milliseconds. Backtracking/dwelling across many painted detents in a
 * single gesture would otherwise fire one blocking `Vibrator`/Settings binder call
 * PER crossing, storming the main thread; this throttle caps the dispatch
 * rate to ~18 Hz (distinct, readable clicks rather than a buzz — a faster
 * ~40Hz throttle lets consecutive detents
 * supersede each other, `CANCELLED_SUPERSEDED` every ~30ms on-device, and
 * they are felt as one continuous buzz rather than separate ticks) regardless of
 * how many detents are crossed per frame. A tunable feel constant — not a correctness bound, a perceptual one.
 */
internal const val STUDIO_HAPTIC_MIN_INTERVAL_MS = 55L

/**
 * Pure throttle predicate — [StudioHaptics.fire] consults this on the UI
 * thread (cheap: two `Long` reads, no IPC) before enqueueing background
 * dispatch work, so a fast slide across many detents can't queue dozens of
 * vibrations. `nowNanos`/`lastFireNanos` are [System.nanoTime] values;
 * `lastFireNanos == Long.MIN_VALUE` is the "never fired yet" sentinel (kept
 * as an explicit branch rather than subtracting from it, to avoid signed
 * overflow). Directly JVM-testable in isolation, mirroring this file's
 * existing pure/impure split.
 */
internal fun shouldFireGivenThrottle(nowNanos: Long, lastFireNanos: Long, minIntervalMs: Long): Boolean {
    if (lastFireNanos == Long.MIN_VALUE) return true
    val elapsedMs = (nowNanos - lastFireNanos) / 1_000_000L
    return elapsedMs >= minIntervalMs
}

/**
 * Pure tier-selection predicate — given the runtime signals [StudioHaptics.acquire]
 * gathers, which [StudioHapticTier] to cache. No Android runtime calls of its
 * own (only `Build.VERSION_CODES` int constants, safe under the JVM unit-test
 * android.jar stub) — directly JVM-testable ([StudioHapticsTierTest]).
 *
 * Tiering is BINDING: API 31+ with primitives → API 26+
 * with amplitude control → basic fallback → NONE when there is no vibrator
 * hardware at all. Degrades gracefully DOWN this chain — a device that fails
 * the top check is simply evaluated against the next.
 */
internal fun selectStudioHapticTier(
    apiLevel: Int,
    hasVibrator: Boolean,
    primitivesSupported: Boolean,
    hasAmplitudeControl: Boolean,
): StudioHapticTier {
    if (!hasVibrator) return StudioHapticTier.NONE
    return when {
        apiLevel >= Build.VERSION_CODES.S && primitivesSupported -> StudioHapticTier.COMPOSITION_PRIMITIVES
        apiLevel >= Build.VERSION_CODES.O && hasAmplitudeControl -> StudioHapticTier.AMPLITUDE_CONTROL
        else -> StudioHapticTier.BASIC
    }
}

/**
 * Pure gate predicate — the "haptics OFF silences everything" contract
 * (BINDING). [StudioHaptics.fire] consults this FIRST, before
 * touching any Vibrator API, so a disabled toggle (or a [StudioHapticTier.NONE]
 * device) never dispatches regardless of what [StudioDetentClass] is asked
 * for. Directly JVM-testable in isolation from the Vibrator-dispatch half.
 */
internal fun shouldDispatchStudioHaptic(enabled: Boolean, tier: StudioHapticTier): Boolean =
    enabled && tier != StudioHapticTier.NONE

/**
 * Reads the OS-level "Touch feedback"
 * master toggle (`Settings.System.HAPTIC_FEEDBACK_ENABLED`), the same setting
 * `View.performHapticFeedback` honors natively but raw `Vibrator.vibrate()`
 * (the [StudioHaptics.fireComposition]/[StudioHaptics.fireAmplitude] tiers)
 * does NOT consult on its own. [StudioHaptics.fire] folds this in alongside
 * [shouldDispatchStudioHaptic] so the engine goes silent when the user has
 * globally disabled touch feedback, matching the app's established
 * "settings-respect" idiom rather than only respecting its own per-user
 * toggle. Fault-caged exactly like the rest of this file's Vibrator-adjacent
 * reads (`StudioHaptics.acquire`'s own try/catch-false idiom): an absent
 * setting, a `SecurityException`, or any other read fault defaults to
 * enabled (`true`) rather than silently (and unrecoverably) muting the
 * engine over a transient/OEM read quirk.
 */
internal fun systemTouchFeedbackEnabled(resolver: ContentResolver): Boolean = try {
    Settings.System.getInt(resolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
} catch (t: Throwable) {
    true
}

/**
 * The acquired, tiered, fault-caged haptic dispatcher for ONE Tuning Studio
 * session — construct once via [acquire] (mirrors [CodexScreen]'s
 * one-shot-per-summons acquisition, but cached for the session rather than
 * re-acquired per call), `remember`ed at the call site
 * ([TuningStudioShell]'s `rememberStudioHaptics`).
 *
 * [enabled] is a live `var`, not baked into the acquired tier — flipping the
 * per-user "studio haptics" preference mid-session silences (or re-arms) the
 * engine WITHOUT re-acquiring the Vibrator service or re-probing hardware
 * capability (those are one-time, session-lifetime facts; consent is not).
 */
internal class StudioHaptics private constructor(
    private val appContext: Context,
    private val vibrator: Vibrator?,
    private val view: View?,
    private val tier: StudioHapticTier,
    private val audioAttributes: AudioAttributes,
    private val vibrationAttributes: VibrationAttributes?,
) {
    /** Per-user consent — [TuningStudioShell] mirrors the persisted preference into this field on every recomposition. */
    var enabled: Boolean = true

    /**
     * The
     * `nanoTime` of the last ACCEPTED [fire] dispatch, consulted by
     * [shouldFireGivenThrottle]. Plain field, single-writer from the UI
     * thread (every [fire] call originates from the paint gesture's
     * composition-thread drag callback), so no synchronization is needed.
     */
    private var lastFireNanos: Long = Long.MIN_VALUE

    /**
     * Single
     * background thread all IPC-bearing haptic work is posted to.
     * `v.vibrate()` is a synchronous Binder call to VibratorManagerService,
     * and [systemTouchFeedbackEnabled] is a ContentResolver query; both used
     * to run inline on [fire]'s caller — the paint gesture's own
     * composition/main-dispatcher callback — so crossing many detents in one
     * stroke (backtracking/dwelling across painted bands) stormed the UI
     * thread with blocking calls and stalled frames. A single thread
     * preserves dispatch ORDERING while moving every
     * blocking call off the UI thread. Daemon so it can never itself keep
     * the process alive; explicitly torn down via [dispose] regardless.
     */
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "StudioHaptics-dispatch").apply { isDaemon = true }
    }

    /**
     * Fire one detent's worth of haptic feedback. This is a **cheap,
     * non-blocking enqueue**: only field reads ([shouldDispatchStudioHaptic])
     * and the [shouldFireGivenThrottle] throttle check happen on the calling
     * (UI/composition) thread; every IPC-bearing part — the
     * [systemTouchFeedbackEnabled] Settings query, `VibrationEffect`
     * construction, and the `Vibrator.vibrate()`/`View.performHapticFeedback`
     * dispatch itself — is posted to [executor] and runs off the UI thread.
     * Ordering is preserved (single background thread). Fault-caged at both
     * layers: [executor] rejecting a post-teardown submission is swallowed
     * here, and the background task itself is caged in
     * [dispatchOffThread] by a try/catch —
     * mirroring `CodexScreen.kt:377-386`'s rationale, a haptic fault must
     * never crash anything.
     *
     * The throttle caps ACCEPTED dispatches to
     * [STUDIO_HAPTIC_MIN_INTERVAL_MS] apart — a fast slide across many
     * detents cannot queue dozens of vibrations; ticks the listener
     * cannot individually feel anyway are coalesced away, and the
     * background queue is bounded by construction rather than growing
     * unbounded under a crossing storm.
     *
     * [systemTouchFeedbackEnabled]
     * is consulted alongside [shouldDispatchStudioHaptic]: the OS-level
     * "Touch feedback" master toggle silences dispatch exactly like the
     * per-user in-app toggle does, matching the app's established
     * settings-respect idiom (`View.performHapticFeedback` honors this
     * setting natively; raw `Vibrator.vibrate()` does not, so this class
     * must check it explicitly). Together with [VibrationAttributes]'
     * `USAGE_TOUCH` (API 33+, see [dispatch]), this class honors (a) the
     * per-user "studio haptics" consent toggle, (b) the OS-level touch-
     * feedback master toggle, and (c) the OS-level per-category vibration
     * intensity — all still applied, just off the UI thread.
     */
    fun fire(detentClass: StudioDetentClass) {
        if (!shouldDispatchStudioHaptic(enabled, tier)) return
        val now = System.nanoTime()
        if (!shouldFireGivenThrottle(now, lastFireNanos, STUDIO_HAPTIC_MIN_INTERVAL_MS)) return
        lastFireNanos = now
        try {
            executor.execute { dispatchOffThread(detentClass) }
        } catch (t: RejectedExecutionException) {
            // executor already shut down (Studio left composition mid-flight)
            // — drop silently, fault-cage.
        }
    }

    /**
     * Background-thread half of [fire] — everything IPC-bearing (the
     * Settings query and the tiered `Vibrator`/`View` dispatch) runs here,
     * off the UI thread. Caged by a try/catch: a
     * `Vibrator`/OEM fault degrades silently rather than crashing or
     * stalling the (already-returned) paint stroke.
     */
    private fun dispatchOffThread(detentClass: StudioDetentClass) {
        try {
            if (!systemTouchFeedbackEnabled(appContext.contentResolver)) return
            when (tier) {
                StudioHapticTier.COMPOSITION_PRIMITIVES -> fireComposition(detentClass)
                StudioHapticTier.AMPLITUDE_CONTROL -> fireAmplitude(detentClass)
                StudioHapticTier.BASIC -> fireBasic()
                StudioHapticTier.NONE -> Unit // unreachable — shouldDispatchStudioHaptic already gated this
            }
        } catch (t: Throwable) {
            // Fault-cage — a haptic fault (OEM Vibrator implementation quirk,
            // transient service disconnect, etc.) must never take down the
            // paint stroke. Mirrors CodexScreen.kt:377-386's rationale.
        }
    }

    /**
     * Tears down [executor] when the Tuning Studio
     * leaves composition ([rememberStudioHaptics]'s `DisposableEffect`). No
     * leaked background thread; a [fire] racing this call is caught by the
     * [RejectedExecutionException] cage above.
     */
    fun dispose() {
        executor.shutdownNow()
    }

    private fun fireComposition(detentClass: StudioDetentClass) {
        val v = vibrator ?: return
        val primitiveId = when (detentClass) {
            StudioDetentClass.LIGHT -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
            StudioDetentClass.HEAVY -> VibrationEffect.Composition.PRIMITIVE_THUD
            StudioDetentClass.COMB -> VibrationEffect.Composition.PRIMITIVE_TICK
        }
        val scale = when (detentClass) {
            StudioDetentClass.LIGHT -> STUDIO_HAPTIC_LIGHT_PRIMITIVE_SCALE
            StudioDetentClass.HEAVY -> STUDIO_HAPTIC_HEAVY_PRIMITIVE_SCALE
            StudioDetentClass.COMB -> STUDIO_HAPTIC_COMB_PRIMITIVE_SCALE
        }
        val effect = VibrationEffect.startComposition()
            .addPrimitive(primitiveId, scale)
            .compose()
        dispatch(effect)
    }

    private fun fireAmplitude(detentClass: StudioDetentClass) {
        val (amplitude, durationMs) = when (detentClass) {
            StudioDetentClass.LIGHT -> STUDIO_HAPTIC_LIGHT_AMPLITUDE to STUDIO_HAPTIC_LIGHT_DURATION_MS
            StudioDetentClass.HEAVY -> STUDIO_HAPTIC_HEAVY_AMPLITUDE to STUDIO_HAPTIC_HEAVY_DURATION_MS
            StudioDetentClass.COMB -> STUDIO_HAPTIC_COMB_AMPLITUDE to STUDIO_HAPTIC_COMB_DURATION_MS
        }
        dispatch(VibrationEffect.createOneShot(durationMs, amplitude))
    }

    private fun fireBasic() {
        // No amplitude control / API < 26 — the coarsest tier. Mirrors
        // BandControls.kt / SettingsPlaybackSection's own
        // `View.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)`
        // idiom (the shipped fallback constant for a discrete tick). Detent
        // WEIGHT (light vs heavy vs comb) is not distinguishable at this
        // tier — Android's basic HapticFeedbackConstants API offers no
        // amplitude/duration control — so every class collapses to the same
        // single tick here; still a real, felt detent, just undifferentiated.
        view?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    /**
     * Single dispatch point for both `AMPLITUDE_CONTROL` and
     * `COMPOSITION_PRIMITIVES` effects — routes through [vibrationAttributes]
     * on API 33+ (`VibrationAttributes.USAGE_TOUCH`) or [audioAttributes]
     * below it (`AudioAttributes.USAGE_ASSISTANCE_SONIFICATION` +
     * `CONTENT_TYPE_SONIFICATION` — the historical touch-feedback attribute
     * pair), so the OS's system touch-feedback / vibration-intensity setting
     * is honored either way (BINDING).
     */
    private fun dispatch(effect: VibrationEffect) {
        val v = vibrator ?: return
        val attrs = vibrationAttributes
        if (attrs != null) {
            v.vibrate(effect, attrs)
        } else {
            // vibrate(VibrationEffect, AudioAttributes) is deprecated in favor
            // of the VibrationAttributes overload above — but that overload is
            // API 33+ only, so this branch (API 26-32, the AMPLITUDE_CONTROL/
            // COMPOSITION_PRIMITIVES tier's floor) has no non-deprecated path.
            @Suppress("DEPRECATION")
            v.vibrate(effect, audioAttributes)
        }
    }

    companion object {
        /**
         * Acquisition — mirrors `CodexScreen.kt:356-366` (VibratorManager
         * API 31+ preferred, legacy Vibrator service below) plus tier
         * probing. [view] is optional (null degrades the BASIC
         * tier to a true no-op, since [View.performHapticFeedback] needs one)
         * — callers pass `LocalView.current`.
         */
        fun acquire(context: Context, view: View?): StudioHaptics {
            val appCtx = context.applicationContext
            val vibrator: Vibrator? = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    appCtx.getSystemService(VibratorManager::class.java)?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    appCtx.getSystemService(Vibrator::class.java)
                }
            } catch (t: Throwable) {
                null
            }

            val hasVibrator = try {
                vibrator?.hasVibrator() == true
            } catch (t: Throwable) {
                false
            }

            val primitivesSupported = try {
                hasVibrator && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    vibrator?.areAllPrimitivesSupported(
                        VibrationEffect.Composition.PRIMITIVE_TICK,
                        VibrationEffect.Composition.PRIMITIVE_LOW_TICK,
                        VibrationEffect.Composition.PRIMITIVE_THUD,
                    ) == true
            } catch (t: Throwable) {
                false
            }

            val hasAmplitudeControl = try {
                hasVibrator && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    vibrator?.hasAmplitudeControl() == true
            } catch (t: Throwable) {
                false
            }

            val tier = selectStudioHapticTier(
                apiLevel = Build.VERSION.SDK_INT,
                hasVibrator = hasVibrator,
                primitivesSupported = primitivesSupported,
                hasAmplitudeControl = hasAmplitudeControl,
            )

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val vibrationAttributes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                try {
                    VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH)
                } catch (t: Throwable) {
                    null
                }
            } else {
                null
            }

            return StudioHaptics(appCtx, vibrator, view, tier, audioAttributes, vibrationAttributes)
        }
    }
}

/**
 * `remember`ed, session-lifetime [StudioHaptics] acquisition for the Tuning
 * Studio composable tree. Acquires the Vibrator service and probes hardware
 * tiering EXACTLY ONCE per composition (`remember` against `Unit` — hardware
 * capability doesn't change mid-session).
 *
 * Haptics is always acquired-enabled;
 * [StudioHaptics.enabled] is left at its `true` default and never mirrors a
 * preference. The OS-level `HAPTIC_FEEDBACK_ENABLED` master toggle
 * ([systemTouchFeedbackEnabled], consulted inside [StudioHaptics.fire]) and
 * reduce-motion gating elsewhere in this package still apply.
 *
 * [StudioHaptics] owns a background dispatch thread ([StudioHaptics.dispose]); this
 * `DisposableEffect` tears it down when the Tuning Studio leaves composition,
 * so no thread is leaked across sessions.
 */
@Composable
internal fun rememberStudioHaptics(): StudioHaptics {
    val context = LocalContext.current
    val view = LocalView.current
    val haptics = remember { StudioHaptics.acquire(context, view) }
    DisposableEffect(haptics) {
        onDispose { haptics.dispose() }
    }
    return haptics
}
