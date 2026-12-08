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

package com.voxmachinaaudio.player.common

import java.text.Normalizer
import java.util.Locale

/**
 * The canonical identity fold for album/artist AGGREGATION KEYS — the
 * single derivation point for orthographic-variant collapse.
 *
 * Folds, in order:
 *   1. `trim()` — strip leading/trailing Unicode whitespace.
 *   2. `lowercase(Locale.ROOT)` — locale-invariant case fold (so `"Istanbul"` folds
 *      identically on `tr-TR` and `en-US`; matches the sibling case-folds,
 *      [com.voxmachinaaudio.player.data.MusicRepository]'s `foldKey` and
 *      [com.voxmachinaaudio.player.data.FilesystemScanPolicy.syntheticAlbumId]).
 *   3. NFD-decompose + drop `CharCategory.NON_SPACING_MARK` — strip combining diacritics so
 *      `"Tiësto"` ≡ `"Tiesto"`, `"Beyoncé"` ≡ `"Beyonce"`. Same NFD-strip operation shipped
 *      display-only in `LibraryScreen.computeFolderLetterBucket`, here lifted to a full-string
 *      fold over the whole identity key.
 *
 * **Identity-only — NEVER a displayed or exported string.** The folded value keys
 * grouping/hashing ONLY. Display names are lifted, case- and accent-preserved, from the
 * cohort's most-frequent raw exemplar (see [com.voxmachinaaudio.player.data.MusicRepository]'s
 * `foldedExemplar`); external surfaces (MediaSession, scrobble, M3U export, Sanctum share/
 * signed JSON) consume `Song.artist`/`Song.album` raw. A folded string reaching any of those
 * surfaces is a defect.
 *
 * **ASCII byte-identity (load-bearing):** on an ASCII-only input NFD is a no-op and no
 * NON_SPACING_MARK exists to strip, so this reduces to `trim().lowercase(Locale.ROOT)` —
 * byte-identical to a plain case fold. The ASCII cohort (the bulk of any library) therefore
 * does NOT re-key; only diacritic-bearing names change their identity class. This is the
 * no-reshuffle guarantee for the persisted-`albumId` re-key.
 *
 * **Deliberately lossy + language-blind (plain NFD-strip):** also
 * folds distinct-letter diacritics (`å`→`a`, `ñ`→`n`) and leaves non-decomposing letters
 * (`ø þ ß ł æ`) untouched. The distinct-letter wrong-merge cohort (two genuinely different
 * entities differing only by such a mark, both in one library) is field-evidence-gated: add a
 * per-character denylist here IF and when an actual collision is reported, not preemptively.
 *
 * Its comparison-only sibling is [tagValuesAgree], which applies this same fold to two tag values.
 */
fun String.foldForIdentity(): String {
    val cased = trim().lowercase(Locale.ROOT)
    val decomposed = Normalizer.normalize(cased, Normalizer.Form.NFD)
    return buildString(decomposed.length) {
        for (ch in decomposed) {
            if (ch.category != CharCategory.NON_SPACING_MARK) append(ch)
        }
    }
}

/**
 * Whether two tag values name the same text under the comparison fold, which is the rule the
 * library uses for name identity ([foldForIdentity]): a difference only of letter case, edge
 * whitespace or diacritics is agreement.
 *
 * **Precondition: callers guard blank first.** Neither value is checked here; two values that
 * fold to empty would agree.
 *
 * **Compared only — never displayed, written or used as a key.** The folded form is discarded
 * after the comparison; accept paths keep writing the raw fetched value.
 *
 * This is the tag-value counterpart of `matchesArtist`.
 */
fun tagValuesAgree(a: String, b: String): Boolean =
    a.foldForIdentity() == b.foldForIdentity()
