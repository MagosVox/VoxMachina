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

package com.voxmachinaaudio.player.integrity

import android.content.Context
import com.voxmachinaaudio.player.BuildConfig
// The Standard API classes live under
// `com.google.android.play.core.integrity.*`, and the factory entry point is
// `IntegrityManagerFactory.createStandard(Context)` — NOT the
// `com.google.android.play.integrity.standard.StandardIntegrityManagerFactory`
// path.
import com.google.android.play.core.integrity.IntegrityManagerFactory
import com.google.android.play.core.integrity.StandardIntegrityManager.PrepareIntegrityTokenRequest
import com.google.android.play.core.integrity.StandardIntegrityManager.StandardIntegrityTokenRequest

/**
 * Consults Google Play Integrity at app launch for the three verdicts
 * (App licensing, Application integrity, Device integrity). Read-and-discard
 * by design; the Engine takes no programmatic
 * action upon any verdict.
 *
 * Failure-tolerant: any error path silently swallows.
 *
 * Caller passes the application context (not Activity context) to avoid
 * holding an Activity reference inside the Play Services Task chain.
 *
 * **Documented exception:** `petition/SilentPetition.kt`
 * lets the Activity reach exactly ONE Play call, `ReviewManager.launchReviewFlow`, as its
 * required argument, and holds it nowhere past that call; the `ReviewManager` itself is built
 * from the application context. The REQUEST Task is awaited (cancellably); the LAUNCH Task is
 * neither awaited nor retained. Every other Play call keeps this convention.
 */
object ThresholdVerdict {
    fun consult(context: Context) {
        runCatching {
            val appContext = context.applicationContext
            val manager = IntegrityManagerFactory.createStandard(appContext)
            val prepareRequest = PrepareIntegrityTokenRequest.builder()
                .setCloudProjectNumber(BuildConfig.CLOUD_PROJECT_NUMBER)
                .build()
            manager.prepareIntegrityToken(prepareRequest)
                .addOnSuccessListener { provider ->
                    runCatching {
                        // requestHash intentionally omitted: the token is read-and-discarded
                        // before any verification step, so binding the token to a specific
                        // request payload is immaterial. If a server-side verifier is ever added,
                        // it MUST re-examine requestHash before this becomes
                        // load-bearing.
                        val tokenRequest = StandardIntegrityTokenRequest.builder()
                            .build()
                        provider.request(tokenRequest)
                            .addOnSuccessListener { /* discard */ }
                            .addOnFailureListener { /* discard */ }
                    }
                }
                .addOnFailureListener { /* discard */ }
        }
    }
}
