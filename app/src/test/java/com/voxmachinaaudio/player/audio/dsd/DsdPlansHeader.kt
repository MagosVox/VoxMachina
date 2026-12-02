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

import java.io.File

/**
 * Host-only reader of the generated native plans (`app/src/main/cpp/dsd_decimator_plans.generated.h`), shared by the
 * plan-design test and the rate-ladder parity test. It reads the header as TEXT from the source tree (the plans are
 * frozen data rendered by `tools/dsd_filter_design.py`; nothing here designs a filter, and no peer or reference code
 * is used: L7).
 *
 * Not a test. `load()` answers null when the tree is not on disk, and every caller then prints "SKIPPED LOUDLY".
 */
internal object DsdPlansHeader {

    /** One `DecimatorPlan` row of `kPlans`, plus the coefficient arrays its pointers name. */
    class Plan(
        val ratio: Int,
        val stageCount: Int,
        val stageRatio: List<Int>,
        val stageTaps: List<Int>,
        val equivalentTaps: Int,
        val delayBits: Int,
        val delayFrames: Double,
        val leadingTrimFrames: Int,
        val alignResidualFrames: Double,
        val tableBytes: Int,
        val stateBytesPerChannel: Int,
        val scratchBytes: Int,
        val tableBuildTransientBytes: Int,
        /** Stage 1, Q58, oldest tap first. */
        val stage1Q: LongArray,
        /** Stages 2.., double, oldest tap first (index 0 of this list is stage 2). */
        val laterStages: List<DoubleArray>,
    )

    /** One `RateRow` of `kRates`. */
    class Rate(val name: String, val dsdHz: Int, val outHz: Int, val ratio: Int, val delaySeconds: Double)

    class Parsed(
        val stage1FracBits: Int,
        val memoryCeilingBytes: Int,
        val planCount: Int,
        val rateCount: Int,
        val plans: List<Plan>,
        val rates: List<Rate>,
    )

    /** The header text, or null when the source tree is not reachable from the test's working directory. */
    fun text(): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            for (rel in listOf("app/src/main/cpp/dsd_decimator_plans.generated.h", "src/main/cpp/dsd_decimator_plans.generated.h")) {
                val f = File(dir, rel)
                if (f.isFile) return f.readText()
            }
            dir = dir?.parentFile
        }
        return null
    }

    fun load(): Parsed? = text()?.let { parse(it) }

    private fun intConst(src: String, name: String): Int {
        val m = Regex("""constexpr int $name = (\d+);""").find(src) ?: error("header has no `constexpr int $name`")
        return m.groupValues[1].toInt()
    }

    private fun intList(s: String): List<Int> = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map { it.toInt() }

    fun parse(src: String): Parsed {
        val q = HashMap<String, LongArray>()
        val h = HashMap<String, DoubleArray>()
        for (m in Regex("""constexpr (int64_t|double) (kStage\w+)\[(\d+)\] = \{(.*?)\};""", RegexOption.DOT_MATCHES_ALL).findAll(src)) {
            val (type, name, n, body) = m.destructured
            val items = body.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            check(items.size == n.toInt()) { "$name: ${items.size} values, declared $n" }
            if (type == "int64_t") q[name] = LongArray(items.size) { items[it].removeSuffix("LL").toLong() }
            else h[name] = DoubleArray(items.size) { java.lang.Double.parseDouble(items[it]) }   // hex-float literals ("0x1.8p-3") parse natively
        }
        val num = """([-\d.eE+]+)"""
        val planRe = Regex(
            """\{(\d+), (\d+), \{([^}]*)\}, \{([^}]*)\}, (kStage1Q_R\d+), \{[^}]*\},\s*""" +
                """(\d+), (\d+), (\d+), (\d+), (\d+), $num, (\d+), $num, $num, $num, (\d+), (\d+), (\d+), (\d+)\}""",
        )
        val plans = planRe.findAll(src).map { m ->
            val g = m.groupValues
            val ratio = g[1].toInt()
            val stageCount = g[2].toInt()
            Plan(
                ratio = ratio,
                stageCount = stageCount,
                stageRatio = intList(g[3]),
                stageTaps = intList(g[4]),
                equivalentTaps = g[9].toInt(),
                delayBits = g[10].toInt(),
                delayFrames = g[11].toDouble(),
                leadingTrimFrames = g[12].toInt(),
                alignResidualFrames = g[13].toDouble(),
                tableBytes = g[16].toInt(),
                stateBytesPerChannel = g[17].toInt(),
                scratchBytes = g[18].toInt(),
                tableBuildTransientBytes = g[19].toInt(),
                stage1Q = q[g[5]] ?: error("no array ${g[5]}"),
                laterStages = (2..stageCount).map { s -> h["kStageH_R${ratio}_S$s"] ?: error("no array kStageH_R${ratio}_S$s") },
            )
        }.toList()
        val rates = Regex("""\{"(DSD\d+)", (\d+), (\d+), (\d+), $num\}""").findAll(src).map { m ->
            val g = m.groupValues
            Rate(g[1], g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toDouble())
        }.toList()
        return Parsed(
            stage1FracBits = intConst(src, "kStage1FracBits"),
            memoryCeilingBytes = intConst(src, "kMemoryCeilingBytes"),
            planCount = intConst(src, "kPlanCount"),
            rateCount = intConst(src, "kRateCount"),
            plans = plans,
            rates = rates,
        )
    }
}
