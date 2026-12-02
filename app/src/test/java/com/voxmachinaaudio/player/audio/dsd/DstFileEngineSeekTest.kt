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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Ignore
import org.junit.Test

/**
 * Six Closures HC-4 — DST file-engine `SeekTo` mid-walk cancellation test.
 *
 * **Test residence note.** Same constraint as
 * [DstFileEngineOpenFdTest]: `DstFileEngine::SeekTo`'s lazy-index-build loop
 * is native and requires a real FD + DSDIFF stream + the new
 * `cancel_.load(...)` check at the top of the walk. The existing Googletest
 * suite at `cpp/audio/dsd/dst/test/dst_tests.cpp` does not have a
 * `DstFileEngine` fixture.
 *
 * TODO(Six Closures HC-4 follow-up): wire `DstFileEngine` Googletest fixture
 * with a multi-DSTF synthetic body large enough to span the cancel check at
 * least twice (≥1000 DSTF sub-chunks).
 */
class DstFileEngineSeekTest {

    /**
     * G2-T5 — large synthetic DST (≥1000 DSTF sub-chunks); set `cancel_` after
     * the seek-index walk starts; subsequent `SeekTo` returns `kCancelled`,
     * `frame_offsets_` is empty. Re-attempt without cancel succeeds.
     *
     * The cancel check is at the TOP of the loop body, before `ReadAt`, with
     * `std::memory_order_relaxed` (no synchronisation barrier needed —
     * eventual visibility is sufficient at frame-walk granularity).
     */
    @Ignore("native — deferred to DstFileEngine Googletest fixture (HC-4 follow-up)")
    @Test
    fun `G2-T5 lazyIndexBuild observesCancelMidWalk`() {
        TODO("Implement in cpp/audio/dsd/dst/test/dst_tests.cpp")
    }
}
