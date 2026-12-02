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

package com.voxmachinaaudio.player.ui.verse

import com.voxmachinaaudio.player.BuildConfig

/**
 * Development-time gate for the verse preview harness ([VerseHarnessFrame]), the moving
 * venue for the verse band. It follows the house pattern
 * for debug-only UI, [com.voxmachinaaudio.player.ui.augury.AuguryDebugConfig]: there is no
 * `app/src/debug` source set in this project, so the gate is structural, `BuildConfig.DEBUG && flag`.
 *
 * **PRODUCTION SAFETY.** Release builds (where `BuildConfig.DEBUG == false`) structurally cannot
 * ship a `true` value whatever the right operand says: the AND short-circuits to `false` at
 * initialisation. The right operand defaults to `false` as well (belt and braces), so even a
 * forge-local flip left in a debug build cannot reach a release.
 *
 * Declared `val`, not `const val`, because `BuildConfig.DEBUG` is a Java `static final boolean`
 * the compiler treats as a runtime value.
 *
 * **To launch the harness locally:** change the right operand below from `false` to `true`,
 * build a debug APK, install it, open Now Playing. Flip it back before committing.
 *
 * When `false`, [VerseHarnessFrame] composes no harness from `MainActivity` and hands
 * `NowPlayingScreen` `verse = null`, on which the standalone screen builds its own PRODUCTION feed
 * (the verse is live off the harness; only the harness frame stands behind this gate);
 * [VerseFixtures] is then unreferenced dead code in release.
 */
internal object VerseDebugConfig {
    /** PRODUCTION: false. Flip the right operand locally to see the harness. */
    val HARNESS: Boolean = BuildConfig.DEBUG && false

    /**
     * The instrumented tests' side channel, debug builds only: the substrate stand-ins of
     * [VerseSubstrateLayer], which the host test drives through [VerseHarnessOptions] with no
     * harness. A release build folds it to `false` and ships none of them.
     */
    val DEBUG_HOOKS: Boolean = BuildConfig.DEBUG
}
