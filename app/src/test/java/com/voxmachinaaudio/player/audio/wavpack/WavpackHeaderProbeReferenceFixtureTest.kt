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

package com.voxmachinaaudio.player.audio.wavpack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Reference-encoder proof for [WavpackHeaderProbe] — Pre-Merge Fixup Fix 2 (R2 closure).
 *
 * **Why this file exists.** All 74 native `wvdsd_tests` and every other Kotlin test in
 * this package build their block bytes in-process, hand-assembled from the same
 * clean-room spec understanding as the decoder they exercise. Standing rule **R2** of the
 * Rite of the Named Ceiling exists precisely to prevent that self-confirming shape: a
 * fixture built from the same understanding as the code under test proves the two agree
 * with each other, not that either agrees with a real WavPack file. `make_fixtures.py`
 * (`app/src/test/resources/wavpack/make_fixtures.py`) produces genuine reference-encoder
 * output (WavPack 5.9.0 CLI, BSD-3-Clause) — but at the Scrutator-Primus pre-merge audit,
 * that verification had only ever been RUN in an untracked scratchpad harness, with no
 * consumer anywhere under `app/src`. This test closes that gap on the Kotlin side.
 *
 * **Skips, does not fail, when the fixture is absent.** `*.wv` is gitignored
 * (`.gitignore:44`) by deliberate policy — this repo tracks no committed audio fixtures.
 * `mc51_5p1.wv` must be regenerated locally via `make_fixtures.py` before this test can
 * exercise the real bytes; see `app/src/test/resources/wavpack/README.md`. Absent the
 * fixture this is a silent [org.junit.Assume] skip, not a red bar — the same discipline
 * [DffContainerParserTest]'s `parseFixtureOrSkip` already uses for `.dff`/`.dst`
 * reference fixtures under `app/src/test/resources/dsd/`.
 */
class WavpackHeaderProbeReferenceFixtureTest {

    @Test
    fun parseFromStream_mc51_5p1_referenceEncoderFixture_admitsSixChannelWvdsd() {
        val stream: InputStream? = javaClass.getResourceAsStream("/wavpack/mc51_5p1.wv")
        assumeTrue(
            "Fixture not present (gitignored binary) — run make_fixtures.py per " +
                "app/src/test/resources/wavpack/README.md before this test can run: " +
                "/wavpack/mc51_5p1.wv",
            stream != null,
        )
        val bytes = stream!!.use { it.readBytes() }

        val info = WavpackHeaderProbe.parseFromStream(ByteArrayInputStream(bytes), bytes.size.toLong())
        assertNotNull("reference-encoder 5.1 WavPack-DSD fixture must be admitted as DSD", info)
        info!!

        assertEquals(
            "mc51_5p1.wv is genuine 5.1 multichannel per README ground truth",
            6,
            info.channelCount,
        )
        assertEquals("compressionType pinned to WVDSD", "WVDSD", info.compressionType)
        assertTrue(
            "duration must be plausible (nonzero, well under an hour) for a 24-block-per-channel fixture",
            info.durationMs in 1L..3_600_000L,
        )
    }
}
