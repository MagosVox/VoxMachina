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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.engine.dsp.DspApplyOrchestrator
import com.voxmachinaaudio.player.engine.dsp.DspApplyStage
import org.junit.Assert.assertEquals

/**
 * Basshead's Benediction G5, the reservoir-edge re-mark of `PlaybackViewModel.bindService`'s diagnostics collector, as a test
 * copy. `bindService` binds a concrete Android service and no JVM test drives it, so the tests that need the re-mark run this
 * copy. [assertG5CopyMatchesProduction] ties it to production: every test that runs the copy calls it first, so a production
 * compare that drifts from the copy fails those tests by name (and `BenedictionProducerSeamsTest` pins the block's order).
 */
internal object G5ReMarkCopy {

    /** The production lines of the re-mark, comments stripped, in order. The copy below is exactly these. */
    val productionLines = listOf(
        "val stamped = diag.pacing?.temperedDisplay?.notch",
        "val decided = eng.sessionTemperedRegimeNotch",
        "val live = eng.temperedSlider",
        "if ((decided != null && decided != live) || (stamped != null && stamped != live)) {",
        "dspApplyOrchestrator.markDirty(DspApplyStage.TEMPERED)",
    )

    /** The copy: [decided] is the engine's session regime notch, [stamped] the shown resolution's notch, [live] the slider. */
    fun reMark(orchestrator: DspApplyOrchestrator, decided: Int?, stamped: Int?, live: Int) {
        if ((decided != null && decided != live) || (stamped != null && stamped != live)) {
            orchestrator.markDirty(DspApplyStage.TEMPERED)
        }
    }

    /** Fails unless the reservoir-edge block of `PlaybackViewModel.kt` holds [productionLines], consecutive, after `markAllClean()`. */
    fun assertG5CopyMatchesProduction() {
        val src = productionCode("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")
        val edge = src.indexOf("if (!wasReservoir && _isReservoirStrategy.value) {")
        val clean = src.indexOf("dspApplyOrchestrator.markAllClean()", edge)
        val block = src.substring(clean).lines().drop(1).map { it.trim() }.filter { it.isNotEmpty() }.take(productionLines.size)
        assertEquals("the G5 re-mark in production is the copy the test runs", productionLines, block)
    }

    private fun productionCode(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) if (f.exists()) {
                return f.readText().replace("\r\n", "\n").lineSequence()
                    .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }
                    .joinToString("\n")
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }
}
