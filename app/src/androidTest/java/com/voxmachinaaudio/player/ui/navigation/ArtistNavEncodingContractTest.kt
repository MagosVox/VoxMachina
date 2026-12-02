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

package com.voxmachinaaudio.player.ui.navigation

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented contract test for the artist-name path-segment encode/decode round-trip used by
 * the `ArtistDetail` Nav-Compose route.
 *
 * Placed under `androidTest/` (not `test/`) because `android.net.Uri.encode` /
 * `android.net.Uri.decode` are the subject under test. Under the project's standing
 * `unitTests.isReturnDefaultValues = true` JVM stub configuration (documented at
 * `app/src/test/java/com/voxmachinaaudio/player/data/SourceFidelityProbeTest.kt:38-42`),
 * those Android API calls return `null`, which would cause the identity assertion to evaluate
 * `null == name` and fail systematically. The instrumented placement runs against the live
 * Android runtime where the encoder/decoder pair is canonical.
 *
 * Rite of the Faithful Plus 2026-06-01 — F-I1 (encode/decode pair is symmetric across the Nav
 * stage) and F-I3 (original Invariant 6 cohort preserved).
 *
 * TA1 (what tested): For each of 11 representative artist-name cases (Regent-observed
 *   "Love Live Life+One"; original Invariant 6 cohort AC/DC, Sunn O))), Godspeed You!
 *   Black Emperor; '+'-bearing cohort Florence + the Machine, Crosby, Stills, Nash + Young;
 *   '&'/'%' cohort Drum & Bass, 100%; non-ASCII Sigur Rós; punctuation-only !!!; empty
 *   string), asserts that `Uri.decode(Uri.encode(name))` returns the exact original name.
 *
 * TA2 (user-observable): When the listener taps an artist whose name contains any of the
 *   characters listed above (literal '+', '/', ')', '&', '%', non-ASCII, punctuation), the
 *   resulting ArtistDetail screen header renders the exact artist name as stored — no
 *   characters silently collapsed to spaces, no truncation at '/', no Unicode mangling. The
 *   most visible failure today is "Love Live Life+One" rendering as "Love Live Life One" in
 *   the header.
 *
 * TA3 (semantics): Preserves Rite of the Faithful Plus F-I1 (encode/decode pair is symmetric
 *   across the Nav stage) and F-I3 (original Invariant 6 cohort — AC/DC, Sunn O))),
 *   Godspeed You! Black Emperor — preserved by the new `Uri.encode` mechanism since both
 *   encoders percent-encode '/'). Refines the original Polymorphic Cantor Invariant 6 per
 *   the supersession note at `memory/completed/campaign_rite_of_the_polymorphic_cantor.md`.
 */
@RunWith(AndroidJUnit4::class)
class ArtistNavEncodingContractTest {

    private val cohort: List<String> = listOf(
        "Love Live Life+One",                  // Regent's library, observed 2026-06-01
        "AC/DC",                               // Original Invariant 6 cohort
        "Sunn O)))",                           // Original Invariant 6 cohort
        "Florence + the Machine",              // '+'-bearing cohort
        "Crosby, Stills, Nash + Young",        // '+'-bearing cohort
        "Godspeed You! Black Emperor",         // Original Invariant 6 cohort
        "Drum & Bass",                         // '&'-bearing
        "100%",                                // '%'-bearing
        "Sigur Rós",                           // non-ASCII (UTF-8 byte sequence)
        "!!!",                                 // punctuation-only (chk chk chk)
        "",                                    // empty string
    )

    @Test
    fun uriEncodeDecodeRoundTripsExactlyAcrossCohort() {
        cohort.forEach { name ->
            val encoded = Uri.encode(name)
            val decoded = Uri.decode(encoded)
            assertEquals(
                "Uri.encode/Uri.decode round-trip MUST be exact for artist name [$name]; " +
                    "encoded=[$encoded] decoded=[$decoded]",
                name,
                decoded,
            )
        }
    }
}
