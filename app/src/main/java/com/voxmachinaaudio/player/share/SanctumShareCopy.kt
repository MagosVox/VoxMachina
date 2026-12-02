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

package com.voxmachinaaudio.player.share

import com.voxmachinaaudio.player.data.sanctum.SanctumChapterCopy

/**
 * Thin re-export of [SanctumChapterCopy] under the share package's import
 * namespace, kept for source-locality of the card's intro pools.
 *
 * Pools are canonically owned by [SanctumChapterCopy] (shared with the
 * in-app Sanctum). Edit there; both surfaces pick up the change.
 */
internal object SanctumShareCopy {
    val longVigilIntro: List<String> get() = SanctumChapterCopy.longVigilIntro
    val witnessedAudibleIntro: List<String> get() = SanctumChapterCopy.witnessedAudibleIntro
    val hardwareAnnalIntro: List<String> get() = SanctumChapterCopy.hardwareAnnalIntro
    val refrainIntro: List<String> get() = SanctumChapterCopy.refrainIntro
    val accoladesIntro: List<String> get() = SanctumChapterCopy.listenerLaurelsIntro
    val vigilDescriptions: List<List<String>> get() = SanctumChapterCopy.vigilDescriptions
}
