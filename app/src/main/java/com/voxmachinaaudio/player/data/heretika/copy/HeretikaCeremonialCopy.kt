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

package com.voxmachinaaudio.player.data.heretika.copy

/**
 * Heretika-family ceremonial copy — register fence for lore-voiced strings
 * that announce or mark Heretika-surface events.
 *
 * Sibling of `RediscoveryAuguryCopy.Ceremonial` (the Augury announce-toast
 * home). Held under `data/heretika/copy/` rather than `data/rediscovery/`
 * because Heretika-family copy lives at its own register fence.
 */
public object HeretikaCeremonialCopy {

    /**
     * Toast copy fired by `HeretikaFrontispieceUnlockAnnouncer` at the
     * XXVII read-sentinel (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV) false→true transition. Lore-voiced — names the
     * bodily sensation (the floor rumbling) that the paired haptic
     * delivers. Under the narrated-modality frame, this copy is **load-bearing**: without the haptic it would
     * be a false claim about a sensation the listener did not have, and
     * the toast+haptic combination would collapse to the
     * Augury-stripped gamification pattern.
     *
     * **Forbidden UI nouns:** no "Codex Heretika", no "Settings", no
     * "Frontispiece". The copy points at no destination — it names what
     * the listener felt and lets them descend on their own watch.
     */
    public const val FRONTISPIECE_SUMMONS_TOAST: String =
        "The floor rumbles; a passage below beckons."
}
