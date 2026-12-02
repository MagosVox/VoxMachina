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

package com.voxmachinaaudio.player.engine.tempered.listen

import com.voxmachinaaudio.player.audio.assay.ButterworthDesign
import com.voxmachinaaudio.player.audio.tempered.TemperedConstants
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow

/** Where the excerpt starts and how long it is, frames. */
internal data class Excerpt(val start: Int, val length: Int)

/**
 * The excerpt picker: the [seconds]-long window with the most low-band energy by the scan's own low band (the
 * stage's `LP1`, [TemperedConstants.SHELF_CORNER_HZ], channel-summed, 0.1 s blocks), its start moved forward to the
 * first rising zero crossing of the low band (within half a second) so the excerpt opens where the bass is at rest.
 * A track no longer than the window is taken whole.
 */
internal object ExcerptPicker {
    fun pick(x: FloatArray, channels: Int, fs: Int, seconds: Double = 30.0): Excerpt {
        val frames = x.size / channels
        val windowFrames = (seconds * fs).toInt()
        if (frames <= windowFrames) return Excerpt(0, frames)
        val section = ButterworthDesign.lowPass(1, TemperedConstants.SHELF_CORNER_HZ, fs).single()
        val x1 = DoubleArray(channels)
        val y1 = DoubleArray(channels)
        val block = fs / 10
        val blocks = frames / block
        val energy = DoubleArray(blocks)
        for (f in 0 until blocks * block) {
            var e = 0.0
            for (c in 0 until channels) {
                val v = x[f * channels + c].toDouble()
                val lp = section.b0 * v + section.b1 * x1[c] - section.a1 * y1[c]
                x1[c] = v
                y1[c] = lp
                e += lp * lp
            }
            energy[f / block] += e
        }
        val windowBlocks = windowFrames / block
        var sum = 0.0
        for (b in 0 until windowBlocks) sum += energy[b]
        var best = sum
        var bestAt = 0
        for (b in 1..(blocks - windowBlocks)) {
            sum += energy[b + windowBlocks - 1] - energy[b - 1]
            if (sum > best) { best = sum; bestAt = b }
        }
        var start = minOf(bestAt * block, frames - windowFrames)
        // The rising zero crossing of the low band, from a second of warm-up before the start.
        x1.fill(0.0)
        y1.fill(0.0)
        var prev = 0.0
        val warm = maxOf(0, start - fs)
        val limit = minOf(frames, start + fs / 2)
        for (f in warm until limit) {
            var mean = 0.0
            for (c in 0 until channels) {
                val v = x[f * channels + c].toDouble()
                val lp = section.b0 * v + section.b1 * x1[c] - section.a1 * y1[c]
                x1[c] = v
                y1[c] = lp
                mean += lp
            }
            if (f >= start && prev < 0.0 && mean >= 0.0) { start = f; break }
            prev = mean
        }
        return Excerpt(minOf(start, frames - windowFrames), windowFrames)
    }
}

/** Loudness matching by the production meter: integrated K-weighted gated loudness and true peak. */
internal object LevelMatch {
    /** No matched render's true peak may pass this: 0 dBTP less a hair for float rounding. */
    const val CEILING_DBTP = -0.02

    class Reading(val lufs: Double?, val truePeakDbtp: Double)

    fun measure(x: FloatArray, channels: Int, fs: Int): Reading {
        val r = TemperedRender.scan(x, channels, fs, lowBand = false)
        return Reading(r.integratedLoudnessLufs, r.truePeakDbtp ?: Double.NEGATIVE_INFINITY)
    }

    class Matched(val gainA: Double, val gainB: Double, val commonReductionDb: Double)

    /** Gains (dB) that bring A and B to [targetLufs], both lowered together by what it takes to keep either under [CEILING_DBTP]. */
    fun match(a: Reading, b: Reading, targetLufs: Double?): Matched {
        fun gain(r: Reading) = if (targetLufs != null && r.lufs != null) targetLufs - r.lufs else 0.0
        val ga = gain(a)
        val gb = gain(b)
        val over = maxOf(a.truePeakDbtp + ga, b.truePeakDbtp + gb) - CEILING_DBTP
        val extra = maxOf(0.0, over)
        return Matched(ga - extra, gb - extra, extra)
    }

    fun apply(x: FloatArray, gainDb: Double): FloatArray {
        val g = 10.0.pow(gainDb / 20.0)
        return FloatArray(x.size) { (x[it] * g).toFloat() }
    }
}

/**
 * The listening package generator (G3c; execution doc 5.4 "The listening"): for each input WAV, a 30 s excerpt
 * rendered dry and through the production stage at [build]'s notch (T1; T1+T2; T1+T2+T3), made into level-matched blind
 * A/B pairs, shuffled and numbered, with instructions, a ratings sheet and a sealed key. Nothing in a file name, the
 * sheet or the instructions says what differs.
 */
internal object ListeningPackage {
    const val SEED = 20261112L
    const val FADE_S = 0.05

    enum class Variant(val tiers: Set<TemperedTier>) {
        DRY(emptySet()),
        T1(TemperedRender.LIFT),
        T12(TemperedRender.LIFT_SYNTH),
        T123(TemperedRender.ALL),
    }

    /** One comparison per track; the null pair plays one render on both sides. */
    enum class Comparison(val a: Variant, val b: Variant, val kind: String) {
        DRY_VS_T1(Variant.DRY, Variant.T1, "tier 1 against dry"),
        T1_VS_T12(Variant.T1, Variant.T12, "tier 2 added to tier 1"),
        T12_VS_T123(Variant.T12, Variant.T123, "tier 3 added to tiers 1 and 2"),
        NULL(Variant.T12, Variant.T12, "null: one render on both sides"),
    }

    private class Rendered(val samples: FloatArray, val reading: LevelMatch.Reading)

    private class PairItem(
        val track: String,
        val comparison: Comparison,
        val flip: Boolean,
        val rendered: Map<Variant, Rendered>,
        val dryLufs: Double?,
        val fs: Int,
        val channels: Int,
        val identityNote: String?,
    )

    fun build(
        inputs: List<File>,
        outDir: File,
        notch: Int = TemperedConstants.NOTCHES,
        comparisons: List<Comparison> = Comparison.entries,
        excerptSeconds: Double = 30.0,
        seed: Long = SEED,
        log: (String) -> Unit = {},
    ) {
        outDir.mkdirs()
        outDir.listFiles { f -> f.name.startsWith("pair_") && f.name.endsWith(".wav") }?.forEach { it.delete() }
        val rng = Random(seed)
        val items = ArrayList<PairItem>()
        val skipped = ArrayList<JsonElement>()
        val unmatchable = ArrayList<JsonElement>()
        for (file in inputs) {
            val wav = WavIo.read(file)
            val ch = wav.channels
            val fs = wav.sampleRateHz
            val x = wav.samples
            log("${file.name}: ${wav.frames} frames at $fs Hz, scanning")
            val scan = TemperedRender.scan(x, ch, fs)
            val row = TemperedRender.rowOf(scan, fs)
            val excerpt = ExcerptPicker.pick(x, ch, fs, excerptSeconds)
            log("${file.name}: excerpt from ${excerpt.start.toDouble() / fs} s, ${excerpt.length.toDouble() / fs} s long")
            val needed = comparisons.flatMap { listOf(it.a, it.b) }.toSet() + Variant.DRY
            val rendered = HashMap<Variant, Rendered>()
            var identityNote: String? = null
            for (v in needed) {
                val raw = if (v == Variant.DRY) {
                    x.copyOfRange(excerpt.start * ch, (excerpt.start + excerpt.length) * ch)
                } else {
                    val res = TemperedRender.resolve(row, notch, v.tiers)
                    if (res is TemperedResolution.Identity) identityNote = "identity: ${res.reason}"
                    TemperedRender.render(x, ch, fs, res, from = excerpt.start, length = excerpt.length)
                }
                fade(raw, ch, fs)
                rendered[v] = Rendered(raw, LevelMatch.measure(raw, ch, fs))
                log("${file.name}: rendered ${v.name}")
            }
            val dryLufs = rendered.getValue(Variant.DRY).reading.lufs
            for (c in comparisons) {
                // A comparison whose two sides render identically (a tier that resolves to nothing on this track) would be
                // an unannounced null pair: it is left out and recorded in the key, never played.
                if (c != Comparison.NULL &&
                    rendered.getValue(c.a).samples.contentEquals(rendered.getValue(c.b).samples)
                ) {
                    skipped += obj("track" to JsonPrimitive(file.name), "kind" to JsonPrimitive(c.kind))
                    log("${file.name}: ${c.name} skipped, both sides identical")
                    continue
                }
                // A side with no measurable loudness (a silent excerpt) cannot be level-matched: left out and recorded.
                if (rendered.getValue(c.a).reading.lufs == null || rendered.getValue(c.b).reading.lufs == null) {
                    unmatchable += obj("track" to JsonPrimitive(file.name), "kind" to JsonPrimitive(c.kind))
                    log("${file.name}: ${c.name} skipped, a side has no measurable loudness")
                    continue
                }
                items += PairItem(file.name, c, rng.nextBoolean(), rendered, dryLufs, fs, ch, identityNote)
            }
        }
        val order = items.shuffled(rng)
        val ratings = StringBuilder("pair,preference_A_B_or_same,confidence_1_to_5,notes\n")
        val keyPairs = ArrayList<JsonElement>()
        for ((i, item) in order.withIndex()) {
            val n = "%02d".format(i + 1)
            val a = if (item.flip) item.comparison.b else item.comparison.a
            val b = if (item.flip) item.comparison.a else item.comparison.b
            val ra = item.rendered.getValue(a)
            val rb = item.rendered.getValue(b)
            val m = LevelMatch.match(ra.reading, rb.reading, item.dryLufs)
            WavIo.write(File(outDir, "pair_${n}_A.wav"), WavIo.Wav(item.fs, item.channels, LevelMatch.apply(ra.samples, m.gainA)))
            WavIo.write(File(outDir, "pair_${n}_B.wav"), WavIo.Wav(item.fs, item.channels, LevelMatch.apply(rb.samples, m.gainB)))
            ratings.append("$n,,,\n")
            keyPairs += obj(
                "pair" to JsonPrimitive(n), "track" to JsonPrimitive(item.track), "kind" to JsonPrimitive(item.comparison.kind),
                "A" to JsonPrimitive(a.name), "B" to JsonPrimitive(b.name),
                "gainA_db" to JsonPrimitive(m.gainA), "gainB_db" to JsonPrimitive(m.gainB),
                "common_reduction_db" to JsonPrimitive(m.commonReductionDb),
                "dry_excerpt_lufs" to number(item.dryLufs),
                "A_unmatched_lufs" to number(ra.reading.lufs),
                "B_unmatched_lufs" to number(rb.reading.lufs),
                "A_unmatched_true_peak_dbtp" to number(ra.reading.truePeakDbtp),
                "B_unmatched_true_peak_dbtp" to number(rb.reading.truePeakDbtp),
                "note" to JsonPrimitive(item.identityNote ?: ""),
            )
        }
        File(outDir, "ratings.csv").writeText(ratings.toString())
        File(outDir, "instructions.md").writeText(instructions(order.size))
        val key = obj(
            "what" to JsonPrimitive("Key to the listening package. Do not open until the ratings sheet is in."),
            "shuffle_seed" to JsonPrimitive(seed), "notch" to JsonPrimitive(notch),
            "level_ceiling_dbtp" to JsonPrimitive(LevelMatch.CEILING_DBTP),
            "variants" to obj(
                "DRY" to JsonPrimitive("the excerpt untouched"), "T1" to JsonPrimitive("tier 1 (lift) only"),
                "T12" to JsonPrimitive("tiers 1 and 2"), "T123" to JsonPrimitive("tiers 1, 2 and 3"),
            ),
            "pairs" to JsonArray(keyPairs),
            "skipped_identical" to JsonArray(skipped),
            "skipped_unmeasurable" to JsonArray(unmatchable),
        )
        File(outDir, "key.json").writeText(Json { prettyPrint = true }.encodeToString(JsonElement.serializer(), key))
    }

    private fun obj(vararg e: Pair<String, JsonElement>) = JsonObject(mapOf(*e))

    private fun number(v: Double?): JsonElement = if (v == null || !v.isFinite()) JsonNull else JsonPrimitive(v)

    /** 50 ms raised-cosine fades in and out, in place. */
    fun fade(x: FloatArray, channels: Int, fs: Int) {
        val frames = x.size / channels
        val n = minOf((FADE_S * fs).toInt(), frames / 2)
        for (i in 0 until n) {
            val g = (0.5 - 0.5 * cos(PI * (i + 0.5) / n)).toFloat()
            for (c in 0 until channels) {
                x[i * channels + c] *= g
                x[(frames - 1 - i) * channels + c] *= g
            }
        }
    }

    private fun instructions(pairs: Int): String = listOf(
        "# Listening sheet",
        "",
        "There are $pairs pairs, numbered 01 to ${"%02d".format(pairs)}. Each pair is two excerpts of about thirty",
        "seconds, `pair_NN_A.wav` and `pair_NN_B.wav`. Play the pairs in numerical order.",
        "",
        "- Play A, then B, then whichever you wish again, as often as you like. Switch at the same point in the music.",
        "- The two excerpts of a pair have been matched in loudness. Do not change the volume within a pair.",
        "- Some pairs may be the same excerpt twice. Say \"same\" when you cannot tell them apart.",
        "- For each pair write in `ratings.csv`: `A`, `B` or `same` under the preference column (the one you would",
        "  rather listen to), a confidence from 1 (a guess) to 5 (certain), and in the notes anything you heard,",
        "  good or bad: a click, a smear, a hum, a rumble, a pump, a thinness, a fullness.",
        "- Do not open `key.json` until the sheet is finished and handed in.",
        "",
        "The files are 32-bit float WAV. Play them through the same chain every time, at the same volume.",
        "",
    ).joinToString("\n")
}
