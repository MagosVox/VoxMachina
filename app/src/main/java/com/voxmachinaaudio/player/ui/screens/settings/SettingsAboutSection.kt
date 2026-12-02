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

package com.voxmachinaaudio.player.ui.screens.settings

import android.content.pm.PackageManager
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import com.voxmachinaaudio.player.R
import com.voxmachinaaudio.player.ui.theme.DimWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import kotlinx.coroutines.launch

/**
 * ABOUT section body: Codex Machina /
 * Codex Heretika / Legal / Connect with the Forge rows, the Sanctum
 * Anamnesium 10-tap emblem rite, and the Engine-version footer.
 *
 * All tap-counter / toast / haptic / facade-capture state (`tapCount`,
 * `lastTapTs`, `activeToast`) is local `remember` state scoped to
 * this block (not hoisted).
 */
@Composable
internal fun SettingsAboutSection(
    onCodexTap: () -> Unit,
    onHeretikaTap: () -> Unit,
    onLegalTap: () -> Unit,
    onForgeConnectTap: () -> Unit,
    sanctumUnlocked: Boolean,
    onSanctumNavigate: (() -> Unit)?,
    onSanctumNavigateWelcome: ((capturedFacade: androidx.compose.ui.graphics.ImageBitmap?) -> Unit)?,
    onSanctumFirstUnlock: ((installTimeMs: Long) -> Unit)?,
) {
    val voxDims = LocalVoxDimensions.current

    SectionHeader("ABOUT")

    Text(
        "Codex Machina",
        style = MaterialTheme.typography.bodyLarge,
        color = WarmWhiteAccent,
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(onClick = onCodexTap)
            .padding(vertical = voxDims.spacerXs),
    )

    // Codex Heretika — the second earned codex. Always visible; content gated inside
    // HeretikaScreen by HeretikaGates.
    Spacer(modifier = Modifier.height(voxDims.spacerXxs))
    Text(
        "Codex Heretika",
        style = MaterialTheme.typography.bodyLarge,
        color = WarmWhiteAccent,
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(onClick = onHeretikaTap)
            .padding(vertical = voxDims.spacerXs),
    )

    Spacer(modifier = Modifier.height(voxDims.spacerXxs))
    Text(
        "Legal",
        style = MaterialTheme.typography.bodyLarge,
        color = WarmWhiteAccent,
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(onClick = onLegalTap)
            .padding(vertical = voxDims.spacerXs),
    )

    Spacer(modifier = Modifier.height(voxDims.spacerXxs))
    Text(
        "Connect with the Forge",
        style = MaterialTheme.typography.bodyLarge,
        color = WarmWhiteAccent,
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(onClick = onForgeConnectTap)
            .padding(vertical = voxDims.spacerXs),
    )

    Spacer(modifier = Modifier.height(voxDims.spacerMd))

    // ── Vox Machina emblem — Sanctum Anamnesium unlock rite ──────────────
    //
    // UNLOCKED path (sanctumUnlocked == true):
    //   Single tap → navigate silently to Sanctum. No fade-pills, no haptic
    //   ceremony. The initiated listener walks in.
    //
    // LOCKED path (sanctumUnlocked == false):
    //   Tap-counter with 5-second ephemeral window; Settings nav-away resets
    //   (state is `remember`, not `rememberSaveable`, so composable unmount
    //   evaporates the counter). Threshold copy fades above the logo at taps
    //   1/4/6/9 using Daily-Catechism-style cadence (~400ms in, hold ~3s,
    //   ~400ms out). Tap 10 → one-shot grants + DataStore write + navigate.
    //
    // Haptic implementation:
    //   Taps 1-9: View.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
    //     (~medium duration, confirmed feedback signal — closest available
    //     Compose-accessible constant to the ~80-100ms medium pulse spec).
    //   Tap 10: View.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    //     (~longer/heavier duration — closest available to ~200-300ms spec).
    //   Android's haptic system respects system DND / accessibility settings
    //   automatically; no explicit guard needed.
    run {
        val view = LocalView.current
        val context = LocalContext.current
        val coroutineScope = rememberCoroutineScope()

        // Ephemeral tap-counter — evaporates on nav-away (not rememberSaveable).
        var tapCount by remember { mutableIntStateOf(0) }
        var lastTapTs by remember { mutableLongStateOf(0L) }

        // Threshold copy for the 10-tap rite. Rendered
        // as a Toast at taps 1/4/6/9 so the copy floats above the layout rather
        // than reflowing the Settings scroll content upward.
        val thresholdCopy: Map<Int, String> = remember {
            mapOf(
                1 to "The walls shift slightly; motes of dust mark the disturbance.",
                4 to "The walls rumble and shift, resisting your intrusion.",
                6 to "A fissure appears; radiant, golden light beckons.",
                9 to "What lies beyond is not for mortal eyes.",
            )
        }

        // Keep the active toast handle so consecutive taps cancel-then-show
        // (avoids queuing multiple toasts if the listener taps rapidly).
        var activeToast: Toast? by remember { mutableStateOf(null) }

        val onLogoTap: () -> Unit = {
            if (sanctumUnlocked) {
                // Initiated listener — silent single-tap entry.
                onSanctumNavigate?.invoke()
            } else {
                val now = System.currentTimeMillis()
                // 5-second ephemeral window: reset if too long between taps.
                if (lastTapTs > 0L && (now - lastTapTs) > 5_000L) {
                    tapCount = 0
                }
                lastTapTs = now
                tapCount++

                // Threshold copy as Toast — floats above the layout; cancel any
                // prior toast first so rapid taps don't queue.
                thresholdCopy[tapCount]?.let { copy ->
                    activeToast?.cancel()
                    activeToast = Toast.makeText(context, copy, Toast.LENGTH_LONG).also {
                        it.show()
                    }
                }

                if (tapCount < 10) {
                    // Taps 1-9: medium haptic confirmation.
                    view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                } else {
                    // Tap 10: longer haptic + facade capture + one-shot grants +
                    // Veil-welding transition. The Settings page must remain
                    // visually frozen throughout the weld, so we snapshot the
                    // current host view to an ImageBitmap and hand it up to the
                    // parent (MainActivity) which owns the VeilWelding overlay.
                    view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    tapCount = 0
                    // Cancel any lingering threshold toast — the weld supersedes it.
                    activeToast?.cancel()
                    activeToast = null

                    // Snapshot the host view BEFORE navigation: View.draw renders
                    // the current visual state into a software-backed bitmap. We
                    // tolerate any failure (returns null facade → MatteBlack
                    // fallback inside VeilWelding) rather than block the rite.
                    val capturedFacade: androidx.compose.ui.graphics.ImageBitmap? = try {
                        if (view.width > 0 && view.height > 0) {
                            val bmp = android.graphics.Bitmap.createBitmap(
                                view.width,
                                view.height,
                                android.graphics.Bitmap.Config.ARGB_8888,
                            )
                            view.draw(android.graphics.Canvas(bmp))
                            bmp.asImageBitmap()
                        } else {
                            null
                        }
                    } catch (_: Throwable) {
                        null
                    }

                    val installTimeMs = try {
                        @Suppress("DEPRECATION")
                        context.packageManager
                            .getPackageInfo(context.packageName, 0)
                            .firstInstallTime
                    } catch (_: PackageManager.NameNotFoundException) {
                        0L
                    }
                    coroutineScope.launch {
                        onSanctumFirstUnlock?.invoke(installTimeMs)
                    }
                    // Parent starts the weld overlay with the captured facade
                    // AND navigates to Sanctum — the facade masks the screen
                    // through phases 1–2, then splits in phase 3 to reveal the
                    // freshly-composed Sanctum behind.
                    onSanctumNavigateWelcome?.invoke(capturedFacade)
                }
            }
        }

        // Logo — clickable for the rite. No combined-clickable; single tap only.
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Image(
                painter = painterResource(R.drawable.splash_logo_black),
                contentDescription = "Vox Machina",
                modifier = Modifier
                    .size(voxDims.settingsLogoSize)
                    .clickable(onClick = onLogoTap),
                contentScale = ContentScale.Fit,
                alpha = 0.6f,
            )
        }

    }
    Spacer(modifier = Modifier.height(voxDims.spacerSm))
    Text("Engine version: ${com.voxmachinaaudio.player.BuildConfig.VERSION_NAME}",
        style = MaterialTheme.typography.bodySmall, color = DimWhite)

    Spacer(modifier = Modifier.height(voxDims.spacerLg))
}
