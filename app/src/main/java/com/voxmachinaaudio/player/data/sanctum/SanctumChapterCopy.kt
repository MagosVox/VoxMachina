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

package com.voxmachinaaudio.player.data.sanctum

/**
 * Codex-tone chapter-intro variant pools for the Sanctum surface.
 *
 * **Single source of truth for both the in-app Sanctum (SanctumScreen)
 * and the offscreen share card (SanctumShareCard).** Both consumers select
 * one variant per render — the in-app surface rolls fresh on every Sanctum
 * visit (`remember { rollSanctumCopy() }`); the share card seeds its roll
 * from `snapshot.issued` so a given struck card always reads the same way.
 *
 * **Why this lives here:** a copy of the pools in each consumer would leave one
 * stale whenever the other is edited; with a single source, future Codex-prose
 * edits flow to both surfaces automatically.
 *
 * **Adding a variant:** append to the relevant list. Order within the
 * list is not load-bearing — selection is uniform random / seeded random.
 * No variant carries semantic meaning beyond its prose register.
 */
object SanctumChapterCopy {

    val longVigilIntro: List<String> = listOf(
        "The Engine watches impassively — as you listen, it listens. Below stands the record of the Engine's service to you.",
        "You have given the wire your hours; the Engine has kept the count. Read below as you would a calendar of listening.",
        "There is no clock in the Engine — only the listening. What follows is what listening, faithfully kept, accumulates.",
    )

    val witnessedAudibleIntro: List<String> = listOf(
        "Every sound the Engine has rendered passes through the wire only once. Below, that passage is tallied — by encoded format, and by the fidelity at which it crossed.",
        "Each format is a different way of pretending sound is a number. Below: the tally of those pretenses, and the cleanliness of each crossing.",
        "Sound is not weighed in volume but in passage. Below is every passage that has crossed your wire — sorted by what it was, and how purely it arrived.",
    )

    val hardwareAnnalIntro: List<String> = listOf(
        "Each conduit consecrated to the Engine is remembered here. Their hours, their faults, and the accolades each has earned are recorded faithfully.",
        "The wire is silent without a vessel. Below stand those that have carried your sound, and what each has borne in your service.",
        "Every vessel ever bound to the Engine is remembered here — by hours given, by faults survived, by titles earned in passage.",
    )

    val refrainIntro: List<String> = listOf(
        "Some works do not let you go. The Engine notes those you have returned to most — by album, by voice, and by single work.",
        "The first time you hear a thing is a beginning. The Refrain is what came after — the works you could not leave alone.",
        "To return to a work is to declare it. Below are the works you have declared most — by album, by voice, by single track.",
    )

    val listenerLaurelsIntro: List<String> = listOf(
        "Your faith and your service are weighed by the Forge. Below stand the titles you have earned in passage.",
        "Faith is hours kept. Service is hours repeated. The Forge weighs both. Below stand the titles it has conferred.",
        "Not every listener is a witness. Below are the titles the Forge has set against your name.",
    )

    /**
     * §I Long Vigil row prose — two full-set variants. Each list is
     * exactly `LongVigilState.VIGIL_ROW_COUNT` (10) entries in render order:
     *   0: days kindled
     *   1: audible hours
     *   2: tracks heard whole / started (orthodox path)
     *   3: tracks heard whole — wayward roads (heretical + penitent, combined)
     *   4: calendar-streak current
     *   5: calendar-streak best
     *   6: longest unbroken session (orthodox path)
     *   7: BP completions
     *   8: BP-streak current
     *   9: BP-streak best
     * Variants are rolled as a set so the chapter reads with a single
     * internal voice within any one visit.
     */
    val vigilDescriptions: List<List<String>> = listOf(
        // Variant A — declarative.
        listOf(
            "The number of days where the Engine was awakened into service at least once.",
            "The number of hours where the Engine sang.",
            "The number of tracks played in full upon the orthodox path, as against the tracks there begun.",
            "The number of tracks heard in full upon the wayward roads — the heretical and the penitent — counted apart from the orthodox.",
            "Your current streak of consecutive days kindled.",
            "Your longest such streak.",
            "Your longest unbroken vigil upon the orthodox path, where the Engine sustained its output dutifully.",
            "The number of tracks that the Engine delivered to the wire, pure, pristine, and uncorrupted.",
            "Your current streak of consecutive tracks played under the Bit Perfect fidelity policy.",
            "Your longest such streak.",
        ),
        // Variant B — lyrical.
        listOf(
            "Days the Engine was kindled at least once into the listening.",
            "Hours the wire bore sound for you.",
            "Tracks heard to their last note upon the orthodox path, against tracks there set in motion.",
            "Tracks borne to their last note on the wayward roads — set apart from the orthodox.",
            "Days you have come, unbroken, one upon another.",
            "Your longest such running.",
            "Your longest unbroken vigil under the orthodoxy — the Engine sustained, the listener stayed.",
            "Tracks the Engine bore to the wire pristine: nothing added, nothing taken away.",
            "Tracks held in Bit Perfect, one after another, unbroken now.",
            "Your longest such holding.",
        ),
    )
}
