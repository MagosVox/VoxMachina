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

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.Popup
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented pin for the Engine's font-scale pin — Rite of the Raised Throne, Gate 1
 * reopen, campaign §14 (Regent ruling 2026-09-29); Geometric Canon Amendment V; `registry.L8`.
 *
 * ## TA1 (what is tested)
 * `MainActivity.attachBaseContext` overrides the Activity's `Configuration` with
 * `fontScale = 1f`. The test RAISES the device's OS "Font size" to its largest (2.0) through
 * `UiAutomation`, waits until the process has received it (the vacuity guard: the application
 * context reports 2.0), launches the real `MainActivity`, and asserts (a) the Activity's own
 * configuration reports 1.0, (b) `Density(activity)` — the value every `AndroidComposeView`
 * of the Activity derives — reports 1.0, and (c) inside a composition hung off the Activity,
 * `LocalDensity` and `LocalConfiguration` report 1.0 in the root window AND inside a Compose
 * `Dialog` AND inside a Compose `Popup` (the primitive beneath every `DropdownMenu`) — each of
 * the latter two is its own window on its own `AndroidComposeView`; and (d) the application
 * context re-based by `FontScalePin.pinned` — what the two toast sites that outlive the Activity
 * pass — reports 1.0, with `scaledDensity == density` (the multiplier an inflated `sp` resolves
 * by), while the application context itself still reports 2.0. The OS setting is restored to 1.0
 * afterwards by `@After` alone — a process death between the two leaves the device at 2.0
 * (bench rule: run this class filtered, then read `settings get system font_scale`; campaign
 * §14.13 recorded one such wedge). (What a toast then DRAWS from that context on API 29 is traced
 * against the platform source, not witnessed — this forge's SDK holds no API 29 image; Amendment V.)
 *
 * ## TA2 (user-observable behaviour protected)
 * A listener who raises the OS "Font size" sees the Engine unchanged: every label, readout,
 * table column and every digit of the EQ numpad's Dialog at its design-time size. Font size
 * stays the way it is.
 *
 * ## TA3 (semantics preserved)
 * - Geometric Canon Amendment V — font scale pinned to 1.0 app-wide, by name, never respected;
 *   the pin sits at the Activity context because a theme-root provider stops at a Dialog's
 *   window boundary (campaign §14.8).
 * - `registry.L8` — the bucket-table aesthetic is calibrated at fontScale 1.0 and the runtime
 *   holds it there in every window.
 * - `test_attestation_charter.md` TA1/TA2/TA3 declared per test.
 */
@RunWith(AndroidJUnit4::class)
class EngineFontScalePinComposeTest {

    private companion object {
        const val OS_FONT_SCALE_LARGEST = 2.0f
        const val OS_FONT_SCALE_DEFAULT = 1.0f
        const val SETTLE_TIMEOUT_MS = 15_000L
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    /** The application context — NOT overridden; it reports the OS truth (the vacuity guard). */
    private val appContext get() = instrumentation.targetContext

    @Before
    fun raiseOsFontScaleToLargest() = setOsFontScale(OS_FONT_SCALE_LARGEST)

    @After
    fun restoreOsFontScale() = setOsFontScale(OS_FONT_SCALE_DEFAULT)

    @Test
    fun activity_configuration_and_density_report_one_while_the_os_holds_two() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals("vacuity guard: the OS setting must really be at 2.0", OS_FONT_SCALE_LARGEST, appContext.resources.configuration.fontScale, 0f)
                assertEquals("the Activity's configuration must report fontScale 1.0", 1.0f, activity.resources.configuration.fontScale, 0f)
                assertEquals("Density(activity) — every window's LocalDensity source — must report 1.0", 1.0f, Density(activity).fontScale, 0f)
                assertEquals("the pixel density must pass through untouched", appContext.resources.displayMetrics.density, Density(activity).density, 0f)
            }
        }
    }

    @Test
    fun pinned_application_context_reports_one_while_the_application_context_holds_two() {
        // Launched like its siblings: the process receives an OS configuration change only while
        // it holds an Activity (without one, the restore in @After never reaches the process).
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val pinned = FontScalePin.pinned(activity.applicationContext)
                assertEquals("vacuity guard: the OS setting must really be at 2.0", OS_FONT_SCALE_LARGEST, appContext.resources.configuration.fontScale, 0f)
                assertEquals("the re-based application context must report fontScale 1.0", 1.0f, pinned.resources.configuration.fontScale, 0f)
                assertEquals("the pixel density must pass through untouched", appContext.resources.displayMetrics.density, pinned.resources.displayMetrics.density, 0f)
                assertEquals("the re-based context's scaled density must be the design size", pinned.resources.displayMetrics.density, pinned.resources.displayMetrics.scaledDensity, 0f)
            }
        }
    }

    @Test
    fun root_dialog_and_popup_windows_all_compose_at_fontScale_one() {
        val probe = Probe()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val decor = activity.window.decorView as ViewGroup
                val host = ComposeView(activity).apply {
                    visibility = View.INVISIBLE
                    setContent {
                        VoxMachinaSecundusTheme {
                            val rootDensity = LocalDensity.current.fontScale
                            val rootConfig = LocalConfiguration.current.fontScale
                            SideEffect { probe.rootDensity = rootDensity; probe.rootConfig = rootConfig }
                            Popup {
                                val popupDensity = LocalDensity.current.fontScale
                                val popupConfig = LocalConfiguration.current.fontScale
                                SideEffect { probe.popupDensity = popupDensity; probe.popupConfig = popupConfig }
                                Text(text = "Aq")
                            }
                            Dialog(onDismissRequest = {}) {
                                val dialogDensity = LocalDensity.current.fontScale
                                val dialogConfig = LocalConfiguration.current.fontScale
                                SideEffect { probe.dialogDensity = dialogDensity; probe.dialogConfig = dialogConfig }
                                Text(text = "Aq")
                            }
                        }
                    }
                }
                decor.addView(host, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            waitUntil("the Dialog and Popup windows compose") { probe.dialogDensity != null && probe.popupDensity != null }
            assertEquals("vacuity guard: the OS setting must really be at 2.0", OS_FONT_SCALE_LARGEST, appContext.resources.configuration.fontScale, 0f)
            assertEquals("root window LocalDensity.fontScale", 1.0f, probe.rootDensity!!, 0f)
            assertEquals("root window LocalConfiguration.fontScale", 1.0f, probe.rootConfig!!, 0f)
            assertEquals("Dialog window LocalDensity.fontScale", 1.0f, probe.dialogDensity!!, 0f)
            assertEquals("Dialog window LocalConfiguration.fontScale", 1.0f, probe.dialogConfig!!, 0f)
            assertEquals("Popup window LocalDensity.fontScale", 1.0f, probe.popupDensity!!, 0f)
            assertEquals("Popup window LocalConfiguration.fontScale", 1.0f, probe.popupConfig!!, 0f)
        }
    }

    private class Probe {
        @Volatile var rootDensity: Float? = null
        @Volatile var rootConfig: Float? = null
        @Volatile var dialogDensity: Float? = null
        @Volatile var dialogConfig: Float? = null
        @Volatile var popupDensity: Float? = null
        @Volatile var popupConfig: Float? = null
    }

    private fun setOsFontScale(scale: Float) {
        shell("settings put system font_scale $scale")
        waitUntil("Settings.System.FONT_SCALE reads $scale") {
            Settings.System.getFloat(appContext.contentResolver, Settings.System.FONT_SCALE, Float.NaN) == scale
        }
        waitUntil("the process receives OS font scale $scale") {
            appContext.resources.configuration.fontScale == scale
        }
    }

    private fun shell(command: String) {
        val pfd = instrumentation.uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + SETTLE_TIMEOUT_MS
        while (!condition()) {
            if (SystemClock.uptimeMillis() > deadline) throw AssertionError("timed out waiting until $what")
            SystemClock.sleep(50)
        }
    }
}
