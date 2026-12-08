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

/**
 * Single source for user-facing copy for SAF tree-grant flows and adjacent SAF lifecycle
 * failure surfaces (re-grant toasts, etc.). Two surfaces share the same onboarding body;
 * deduplicated here so revisions land in one place. Cross-flow hosting follows the
 * [SNACKBAR_PERMISSION_FAILED] precedent — SAF-lifecycle copy belongs here regardless of
 * which flow introduced it.
 */
internal object GrantedTreeStrings {

    /** Body copy shown on the grant dialog and the Settings list empty state. */
    const val ONBOARDING_BODY: String =
        "The Engine witnesses only what you set before it. Direct it to the " +
            "folders where your music is held, and it will read every track " +
            "— bit for bit — and raise your Reliquary in full."

    /** AlertDialog title — grant prompt shown over the Library when no grants exist. */
    const val DIALOG_TITLE: String = "Open the Reliquary"

    /** Subscreen header — Settings → Library Roots. */
    const val LIBRARY_ROOTS_TITLE: String = "LIBRARY ROOTS"

    /** Dismiss button on the grant dialog. */
    const val CTA_DISMISS: String = "Not yet"

    /** Primary CTA shown on every grant surface. */
    const val CTA_GRANT: String = "Direct the Engine"

    /** Action on a review row whose folder grant allows reading only; opens the same folder picker. */
    const val CTA_ALLOW_WRITING: String = "Allow writing"

    /** Icon contentDescription on each granted-folder row. */
    const val A11Y_WITHDRAW_GRANT: String = "Withdraw grant"

    /** Settings entry — title. */
    const val SETTINGS_ENTRY_TITLE: String = "Library Roots"

    /** Settings entry — subtext under the title. */
    const val SETTINGS_ENTRY_SUBTEXT: String =
        "Direct the Engine to your music folders; withdraw a grant at any time."

    /** Snackbar — takePersistableUriPermission threw SecurityException. */
    const val SNACKBAR_PERMISSION_FAILED: String =
        "The covenant did not take. Direct the Engine again."

    /** Snackbar — Android 11+ SD-card volume-root rejection heuristic. */
    const val SNACKBAR_SDCARD_ROOT_BLOCKED: String =
        "This volume's root is sealed by the OS. Direct the Engine to a " +
            "folder inside the SD card instead."

    /** DocumentFile.fromTreeUri name unresolved AND uri.lastPathSegment null. */
    const val DEFAULT_GRANT_DISPLAY_NAME: String = "Granted folder"

    /**
     * Toast — sync-time re-grant: the persisted grant is unusable, whether because the
     * permission probe failed (Samsung MyFiles stale-cache documented scenario) or because
     * the persisted tree-URI itself was unparseable (malformed-URI corruption cohort).
     * Use [String.format] with the volume display name.
     *
     * Vocabulary: "covenant no longer holds" signals a grant that has silently lapsed or
     * become unusable. "Direct the Engine" is the canonical CTA morpheme matching
     * [CTA_GRANT].
     *
     * **Purity-sealed text.** Amendment requires
     * re-ratification on the four register axes cited in the seal.
     */
    const val TOAST_REGRANT_PERMISSION_DENIED: String =
        "The covenant over \"%s\" no longer holds. Direct the Engine again to restore the Reliquary."
}
