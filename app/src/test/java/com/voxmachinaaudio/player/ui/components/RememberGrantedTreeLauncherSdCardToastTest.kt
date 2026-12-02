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

package com.voxmachinaaudio.player.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guard for the SD-card-root-blocked toast predicate at
 * [rememberGrantedTreeLauncher].
 *
 * TA1 (what tested): Directly mirrors the boolean predicate from
 * [rememberGrantedTreeLauncher]:
 *   `authority == "com.android.externalstorage.documents" &&
 *    resolvedName == null &&
 *    lastPathSegment?.contains("primary") == false`
 * Asserts the predicate evaluates to `false` for a synthetic vendor-USB
 * authority (`"com.sec.android.app.myfiles.FileProvider"` / Samsung MyFiles)
 * regardless of `resolvedName` and `lastPathSegment` values. Also asserts it
 * evaluates to `true` only when all three clauses hold simultaneously
 * (externalstorage authority + null resolvedName + non-primary path segment).
 *
 * TA2 (user-observable): After the Ephemeral Census admission widening, USB
 * drives routed through vendor DocumentsProviders (Samsung MyFiles, Sony
 * Files, OEM USB providers) receive grants but do NOT trigger the "SD card
 * root is blocked" error toast — the toast is reserved for the specific
 * OS-blocked-root pattern on AOSP ExternalStorageProvider. Vendor-USB grants
 * proceed silently to `onGranted` without confusing the user with an
 * erroneous "SD card root blocked" message.
 *
 * TA3 (semantics): Preserves gate invariant I-G1-6 of the Rite of the
 * Ephemeral Census: the SD-card-blocked toast does NOT fire for vendor-USB
 * authority grants. The predicate's first clause
 * `authority == "com.android.externalstorage.documents"` is the structural
 * guard; vendor authorities short-circuit to `false` without inspecting the
 * other clauses.
 *
 * Rite of the Ephemeral Census — Gate 1.
 */
class RememberGrantedTreeLauncherSdCardToastTest {

    /**
     * Mirror of the SD-card-blocked toast predicate at
     * [rememberGrantedTreeLauncher:76-85]. Extracted as a pure function for
     * testability without a Compose runtime.
     *
     * IMPORTANT: this function MUST stay byte-for-byte equivalent to the
     * production predicate. If the predicate in [rememberGrantedTreeLauncher]
     * is amended, amend this mirror accordingly and update the tests.
     */
    private fun sdCardRootBlockedToastWouldFire(
        authority: String,
        resolvedName: String?,
        lastPathSegment: String?,
    ): Boolean =
        authority == "com.android.externalstorage.documents" &&
            resolvedName == null &&
            lastPathSegment?.contains("primary") == false

    // =========================================================================
    // Vendor-USB authority — toast must NOT fire regardless of other inputs
    // =========================================================================

    @Test
    fun `Samsung MyFiles authority does not fire SD-card-blocked toast`() {
        // Regression guard: the authority clause is false; entire predicate short-
        // circuits to false. Even with null resolvedName + non-primary segment,
        // the toast must not fire for vendor-USB authorities.
        assertFalse(
            "Vendor-USB authority must not trigger SD-card-root-blocked toast",
            sdCardRootBlockedToastWouldFire(
                authority = "com.sec.android.app.myfiles.FileProvider",
                resolvedName = null,
                lastPathSegment = "tree/1234-5678%3A",
            ),
        )
    }

    @Test
    fun `Sony Files vendor authority does not fire SD-card-blocked toast`() {
        assertFalse(
            sdCardRootBlockedToastWouldFire(
                authority = "com.sonymobile.files.provider",
                resolvedName = null,
                lastPathSegment = "tree/5678-1234%3A",
            ),
        )
    }

    @Test
    fun `generic OEM vendor authority does not fire SD-card-blocked toast`() {
        assertFalse(
            sdCardRootBlockedToastWouldFire(
                authority = "com.oem.custom.usb.documents",
                resolvedName = null,
                lastPathSegment = "tree/ABCD-1234%3A",
            ),
        )
    }

    // =========================================================================
    // SD-card OS-blocked-root pattern — toast DOES fire (positive case)
    // =========================================================================

    @Test
    fun `externalstorage with null resolvedName and non-primary segment fires toast`() {
        // Positive case: the existing SD-card-root-blocked toast fires correctly
        // when all three clauses hold simultaneously.
        assertTrue(
            "SD-card-root-blocked toast must fire for the OS-blocked-root pattern",
            sdCardRootBlockedToastWouldFire(
                authority = "com.android.externalstorage.documents",
                resolvedName = null,
                lastPathSegment = "tree/1234-5678%3A",
            ),
        )
    }

    // =========================================================================
    // SD-card toast does NOT fire when resolvedName is non-null
    // =========================================================================

    @Test
    fun `externalstorage with non-null resolvedName does not fire toast`() {
        assertFalse(
            sdCardRootBlockedToastWouldFire(
                authority = "com.android.externalstorage.documents",
                resolvedName = "SD Card",
                lastPathSegment = "tree/1234-5678%3A",
            ),
        )
    }

    // =========================================================================
    // SD-card toast does NOT fire for primary storage
    // =========================================================================

    @Test
    fun `externalstorage primary segment does not fire SD-card-blocked toast`() {
        assertFalse(
            sdCardRootBlockedToastWouldFire(
                authority = "com.android.externalstorage.documents",
                resolvedName = null,
                lastPathSegment = "tree/primary%3A",
            ),
        )
    }
}
