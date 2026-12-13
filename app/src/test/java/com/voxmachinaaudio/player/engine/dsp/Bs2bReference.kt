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

package com.voxmachinaaudio.player.engine.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Independent restatement of the libbs2b 3.1.0 coefficient derivation (`bs2b.c`, `init()`), written
 * over two plain numbers: the cut frequency in Hz and the feed level in dB. It shares no code with
 * the production processors and reads no production constant, so a test that holds a processor to
 * it holds the processor to the reference and not to itself.
 *
 *   GB_lo = -5F/6 - 3,  GB_hi = F/6 - 3
 *   G_lo  = 10^(GB_lo/20),  G_hi = 1 - 10^(GB_hi/20)
 *   Fc_hi = Fc * 2^((GB_lo - 20 log10(G_hi)) / 12)
 *   lowpass   : x = exp(-2 pi Fc / rate),    b1 = x,  a0 = G_lo (1 - x)
 *   highboost : x = exp(-2 pi Fc_hi / rate), b1 = x,  a0 = 1 - G_hi (1 - x),  a1 = -x
 *   output gain = 1 / (1 - G_hi + G_lo)
 *
 * The signal flow is the reference's: each output is the direct channel's highboost plus the opposite
 * channel's lowpass, times the output gain.
 */
object Bs2bReference {

    class Coefficients(
        val a0Lo: Double,
        val b1Lo: Double,
        val a0Hi: Double,
        val a1Hi: Double,
        val b1Hi: Double,
        val gain: Double,
    )

    /** Linear gain (not dB) of the far-ear and near-ear paths at one frequency, and of the centre sum. */
    class Magnitudes(val near: Double, val far: Double, val centre: Double)

    fun coefficients(cutHz: Double, feedDb: Double, rate: Int): Coefficients {
        val gbLo = -5.0 * feedDb / 6.0 - 3.0
        val gbHi = feedDb / 6.0 - 3.0
        val gLo = 10.0.pow(gbLo / 20.0)
        val gHi = 1.0 - 10.0.pow(gbHi / 20.0)
        val cutHi = cutHz * 2.0.pow((gbLo - 20.0 * log10(gHi)) / 12.0)
        val xLo = exp(-2.0 * PI * cutHz / rate)
        val xHi = exp(-2.0 * PI * cutHi / rate)
        return Coefficients(
            a0Lo = gLo * (1.0 - xLo),
            b1Lo = xLo,
            a0Hi = 1.0 - gHi * (1.0 - xHi),
            a1Hi = -xHi,
            b1Hi = xHi,
            gain = 1.0 / (1.0 - gHi + gLo),
        )
    }

    /** The reference recursion, stateful, one stereo frame at a time. */
    class Filter(cutHz: Double, feedDb: Double, rate: Int) {
        private val c = coefficients(cutHz, feedDb, rate)
        private var loL = 0.0
        private var loR = 0.0
        private var hiL = 0.0
        private var hiR = 0.0
        private var prevL = 0.0
        private var prevR = 0.0

        /** Returns (left out, right out). */
        fun step(inL: Double, inR: Double): Pair<Double, Double> {
            loL = c.a0Lo * inL + c.b1Lo * loL
            loR = c.a0Lo * inR + c.b1Lo * loR
            hiL = c.a0Hi * inL + c.a1Hi * prevL + c.b1Hi * hiL
            hiR = c.a0Hi * inR + c.a1Hi * prevR + c.b1Hi * hiR
            prevL = inL
            prevR = inR
            return Pair(c.gain * (hiL + loR), c.gain * (hiR + loL))
        }

        /** Runs an interleaved stereo buffer; returns interleaved doubles. */
        fun run(interleaved: FloatArray): DoubleArray {
            val out = DoubleArray(interleaved.size)
            var i = 0
            while (i + 1 < interleaved.size) {
                val (l, r) = step(interleaved[i].toDouble(), interleaved[i + 1].toDouble())
                out[i] = l
                out[i + 1] = r
                i += 2
            }
            return out
        }
    }

    /** Closed-form steady-state magnitudes at [freqHz] (from the transfer functions, no simulation). */
    fun magnitudes(cutHz: Double, feedDb: Double, rate: Int, freqHz: Double): Magnitudes {
        val c = coefficients(cutHz, feedDb, rate)
        val w = 2.0 * PI * freqHz / rate
        val zr = cos(w)
        val zi = -sin(w) // z^-1 = e^{-jw}
        // lowpass H = a0 / (1 - b1 z^-1)
        val loDenR = 1.0 - c.b1Lo * zr
        val loDenI = -c.b1Lo * zi
        val loD = loDenR * loDenR + loDenI * loDenI
        val loR = c.a0Lo * loDenR / loD
        val loI = -c.a0Lo * loDenI / loD
        // highboost H = (a0 + a1 z^-1) / (1 - b1 z^-1)
        val hiNumR = c.a0Hi + c.a1Hi * zr
        val hiNumI = c.a1Hi * zi
        val hiDenR = 1.0 - c.b1Hi * zr
        val hiDenI = -c.b1Hi * zi
        val hiD = hiDenR * hiDenR + hiDenI * hiDenI
        val hiR = (hiNumR * hiDenR + hiNumI * hiDenI) / hiD
        val hiI = (hiNumI * hiDenR - hiNumR * hiDenI) / hiD
        val near = c.gain * sqrt(hiR * hiR + hiI * hiI)
        val far = c.gain * sqrt(loR * loR + loI * loI)
        val centre = c.gain * sqrt((hiR + loR) * (hiR + loR) + (hiI + loI) * (hiI + loI))
        return Magnitudes(near, far, centre)
    }

    fun db(linear: Double): Double = 20.0 * log10(linear)
}
