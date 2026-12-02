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

import com.voxmachinaaudio.player.ui.viewmodel.LaurelColor

/**
 * Compile-time catalog of all Listener Laurel axes: 23 active ladders (Folder CUE shelved)
 * + 5 lineage one-shots.
 *
 * Each [LadderAxis] holds 12 [LadderRank] entries in ascending order. The evaluation
 * function [LadderAxis.evaluate] returns the highest rank whose threshold the given value
 * meets, or null if the value is below the first rank's threshold.
 *
 * One-shots ([OneShot]) carry no threshold — they are either earned (non-null timestamp)
 * or not.
 *
 * **Deviation:** BP-Path ratio gate is applied live at every read
 * rather than being recorded once at first crossing. TODO: persist
 * the first-crossing timestamp to the `sanctum_events` spine (a dedicated axis row)
 * and switch to a sticky gate.
 *
 * Folder CUE laurel is SHELVED. It is not enumerated
 * here; its substrate writes remain no-ops.
 */
object LaurelCatalog {

    // Used as classSortKey: 0 = Auramite, 1 = Magister, 2 = Custos, 3 = Adept, 4 = Acolyte/Bondsman
    private const val CLASS_MAGISTER = 1
    private const val CLASS_CUSTOS = 2
    private const val CLASS_ADEPT = 3
    private const val CLASS_ACOLYTE = 4

    // Delegated to [SanctumTime.MS_PER_HOUR_LONG] — single authoritative definition.

    fun hoursToMs(h: Double): Long = (h * SanctumTime.MS_PER_HOUR_LONG).toLong()

    val bitPerfectPath: LadderAxis = LadderAxis(
        axisId = "bp_path",
        axisName = "the Bit-Perfect Path",
        statLineTemplate = "%.1f hours of listening to the source, unaltered",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(5.0), CLASS_ACOLYTE,
                "You have begun to tread the Golden Path of communing with the bitstream, pure and untarnished."),
            LadderRank("Acolyte-Primus", hoursToMs(15.0), CLASS_ACOLYTE,
                "You have begun to tread the Golden Path of communing with the bitstream, pure and untarnished."),
            LadderRank("Acolyte-Sovereign", hoursToMs(40.0), CLASS_ACOLYTE,
                "You have begun to tread the Golden Path of communing with the bitstream, pure and untarnished."),
            LadderRank("Adept-Aspirant", hoursToMs(100.0), CLASS_ADEPT,
                "The Golden Path opens before you. The bitstream answers your devotion in full measure."),
            LadderRank("Adept-Primus", hoursToMs(250.0), CLASS_ADEPT,
                "The Golden Path opens before you. The bitstream answers your devotion in full measure."),
            LadderRank("Adept-Sovereign", hoursToMs(550.0), CLASS_ADEPT,
                "The Golden Path opens before you. The bitstream answers your devotion in full measure."),
            LadderRank("Custos-Aspirant", hoursToMs(1_100.0), CLASS_CUSTOS,
                "You walk the Golden Path with practiced step. The chain bears no fingerprint of your hand."),
            LadderRank("Custos-Primus", hoursToMs(2_000.0), CLASS_CUSTOS,
                "You walk the Golden Path with practiced step. The chain bears no fingerprint of your hand."),
            LadderRank("Custos-Sovereign", hoursToMs(3_500.0), CLASS_CUSTOS,
                "You walk the Golden Path with practiced step. The chain bears no fingerprint of your hand."),
            LadderRank("Magister-Aspirant", hoursToMs(5_500.0), CLASS_MAGISTER,
                "The Golden Path is yours, end to end. You and the bitstream have become one rite."),
            LadderRank("Magister-Primus", hoursToMs(7_500.0), CLASS_MAGISTER,
                "The Golden Path is yours, end to end. You and the bitstream have become one rite."),
            LadderRank("Magister-Sovereign", hoursToMs(10_000.0), CLASS_MAGISTER,
                "The Golden Path is yours, end to end. You and the bitstream have become one rite."),
        ),
    )

    val temperedHand: LadderAxis = LadderAxis(
        axisId = "tempered_hand",
        axisName = "the Tempered Hand",
        statLineTemplate = "%.1f hours of touch without loss",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(5.0), CLASS_ACOLYTE,
                "Your first hours of touch-without-loss. The chain bears your hand and yields nothing."),
            LadderRank("Acolyte-Primus", hoursToMs(15.0), CLASS_ACOLYTE,
                "Your first hours of touch-without-loss. The chain bears your hand and yields nothing."),
            LadderRank("Acolyte-Sovereign", hoursToMs(40.0), CLASS_ACOLYTE,
                "Your first hours of touch-without-loss. The chain bears your hand and yields nothing."),
            LadderRank("Adept-Aspirant", hoursToMs(100.0), CLASS_ADEPT,
                "You shape the signal and lose nothing. The mathematician's faith grows in you."),
            LadderRank("Adept-Primus", hoursToMs(250.0), CLASS_ADEPT,
                "You shape the signal and lose nothing. The mathematician's faith grows in you."),
            LadderRank("Adept-Sovereign", hoursToMs(550.0), CLASS_ADEPT,
                "You shape the signal and lose nothing. The mathematician's faith grows in you."),
            LadderRank("Custos-Aspirant", hoursToMs(1_100.0), CLASS_CUSTOS,
                "Hours of careful intervention. Every change you make could be undone in theory."),
            LadderRank("Custos-Primus", hoursToMs(2_000.0), CLASS_CUSTOS,
                "Hours of careful intervention. Every change you make could be undone in theory."),
            LadderRank("Custos-Sovereign", hoursToMs(3_500.0), CLASS_CUSTOS,
                "Hours of careful intervention. Every change you make could be undone in theory."),
            LadderRank("Magister-Aspirant", hoursToMs(5_500.0), CLASS_MAGISTER,
                "The Forge has counted your touch. Every hour, faithful; every bit, preserved."),
            LadderRank("Magister-Primus", hoursToMs(7_500.0), CLASS_MAGISTER,
                "The Forge has counted your touch. Every hour, faithful; every bit, preserved."),
            LadderRank("Magister-Sovereign", hoursToMs(10_000.0), CLASS_MAGISTER,
                "The Forge has counted your touch. Every hour, faithful; every bit, preserved."),
        ),
    )

    val nativeWire: LadderAxis = LadderAxis(
        axisId = "native_wire",
        axisName = "the Native Wire",
        statLineTemplate = "%.1f hours of DSD borne native to the wire",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(0.5), CLASS_ACOLYTE,
                "Your first hours where DSD reaches you in its original form, untranslated."),
            LadderRank("Acolyte-Primus", hoursToMs(1.5), CLASS_ACOLYTE,
                "Your first hours where DSD reaches you in its original form, untranslated."),
            LadderRank("Acolyte-Sovereign", hoursToMs(4.0), CLASS_ACOLYTE,
                "Your first hours where DSD reaches you in its original form, untranslated."),
            LadderRank("Adept-Aspirant", hoursToMs(10.0), CLASS_ADEPT,
                "The DAC speaks DSD natively to you. No PCM intermediate troubles your hours."),
            LadderRank("Adept-Primus", hoursToMs(25.0), CLASS_ADEPT,
                "The DAC speaks DSD natively to you. No PCM intermediate troubles your hours."),
            LadderRank("Adept-Sovereign", hoursToMs(55.0), CLASS_ADEPT,
                "The DAC speaks DSD natively to you. No PCM intermediate troubles your hours."),
            LadderRank("Custos-Aspirant", hoursToMs(120.0), CLASS_CUSTOS,
                "Hundreds of hours of native DSD. The wire bears the recording's first form."),
            LadderRank("Custos-Primus", hoursToMs(220.0), CLASS_CUSTOS,
                "Hundreds of hours of native DSD. The wire bears the recording's first form."),
            LadderRank("Custos-Sovereign", hoursToMs(380.0), CLASS_CUSTOS,
                "Hundreds of hours of native DSD. The wire bears the recording's first form."),
            LadderRank("Magister-Aspirant", hoursToMs(600.0), CLASS_MAGISTER,
                "Native DSD is your sanctuary. The recording reaches you as the engineer set it down."),
            LadderRank("Magister-Primus", hoursToMs(850.0), CLASS_MAGISTER,
                "Native DSD is your sanctuary. The recording reaches you as the engineer set it down."),
            LadderRank("Magister-Sovereign", hoursToMs(1_200.0), CLASS_MAGISTER,
                "Native DSD is your sanctuary. The recording reaches you as the engineer set it down."),
        ),
    )

    val pulseDensity: LadderAxis = LadderAxis(
        axisId = "pulse_density",
        axisName = "the Pulse-Density",
        statLineTemplate = "%.1f hours of DSD playback",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(1.0), CLASS_ACOLYTE,
                "You have begun to seek DSD. Hours among one-bit recordings."),
            LadderRank("Acolyte-Primus", hoursToMs(3.0), CLASS_ACOLYTE,
                "You have begun to seek DSD. Hours among one-bit recordings."),
            LadderRank("Acolyte-Sovereign", hoursToMs(8.0), CLASS_ACOLYTE,
                "You have begun to seek DSD. Hours among one-bit recordings."),
            LadderRank("Adept-Aspirant", hoursToMs(20.0), CLASS_ADEPT,
                "DSD is your chosen format. The catalog answers your devotion."),
            LadderRank("Adept-Primus", hoursToMs(50.0), CLASS_ADEPT,
                "DSD is your chosen format. The catalog answers your devotion."),
            LadderRank("Adept-Sovereign", hoursToMs(120.0), CLASS_ADEPT,
                "DSD is your chosen format. The catalog answers your devotion."),
            LadderRank("Custos-Aspirant", hoursToMs(250.0), CLASS_CUSTOS,
                "Hundreds of hours of DSD. Few listeners go this far into the format."),
            LadderRank("Custos-Primus", hoursToMs(500.0), CLASS_CUSTOS,
                "Hundreds of hours of DSD. Few listeners go this far into the format."),
            LadderRank("Custos-Sovereign", hoursToMs(900.0), CLASS_CUSTOS,
                "Hundreds of hours of DSD. Few listeners go this far into the format."),
            LadderRank("Magister-Aspirant", hoursToMs(1_500.0), CLASS_MAGISTER,
                "The Forge knows the listener who chose DSD and stayed. Apex of one-bit communion."),
            LadderRank("Magister-Primus", hoursToMs(2_200.0), CLASS_MAGISTER,
                "The Forge knows the listener who chose DSD and stayed. Apex of one-bit communion."),
            LadderRank("Magister-Sovereign", hoursToMs(3_500.0), CLASS_MAGISTER,
                "The Forge knows the listener who chose DSD and stayed. Apex of one-bit communion."),
        ),
    )

    /**
     * Audible time on the `DSD_MODULATED` render route (`SanctumEventDao.sumDurationModulatedDsd`, the
     * route written by `SanctumWriter.ROUTE_DSD_MODULATED`). Its own axis, never a rung of the Native
     * Wire: the modulated wire is a declared TRANSFORMATION, so no line here says "native", "original",
     * "untranslated" or "bit-perfect". The thresholds MIRROR [nativeWire] rung for rung (0.5 / 1.5 / 4 /
     * 10 / 25 / 55 / 120 / 220 / 380 / 600 / 850 / 1,200 hours; hand-figured against that table, not
     * derived from it at run time, so a later retune of one ladder cannot silently move the other).
     * "Shaped" is reserved for DSP, so this wire is the Modulated Wire.
     */
    val modulatedWire: LadderAxis = LadderAxis(
        axisId = "modulated_wire",
        axisName = "the Modulated Wire",
        statLineTemplate = "%.1f hours of PCM modulated into DSD by the Engine",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(0.5), CLASS_ACOLYTE,
                "Your first hours of PCM modulated into DSD, the transformation declared."),
            LadderRank("Acolyte-Primus", hoursToMs(1.5), CLASS_ACOLYTE,
                "Your first hours of PCM modulated into DSD, the transformation declared."),
            LadderRank("Acolyte-Sovereign", hoursToMs(4.0), CLASS_ACOLYTE,
                "Your first hours of PCM modulated into DSD, the transformation declared."),
            LadderRank("Adept-Aspirant", hoursToMs(10.0), CLASS_ADEPT,
                "The modulator keeps to its one office, and the wire carries its work declared as the Engine's own."),
            LadderRank("Adept-Primus", hoursToMs(25.0), CLASS_ADEPT,
                "The modulator keeps to its one office, and the wire carries its work declared as the Engine's own."),
            LadderRank("Adept-Sovereign", hoursToMs(55.0), CLASS_ADEPT,
                "The modulator keeps to its one office, and the wire carries its work declared as the Engine's own."),
            LadderRank("Custos-Aspirant", hoursToMs(120.0), CLASS_CUSTOS,
                "More than a hundred hours through the modulator. The Engine names the change, and you have trusted the naming."),
            LadderRank("Custos-Primus", hoursToMs(220.0), CLASS_CUSTOS,
                "More than a hundred hours through the modulator. The Engine names the change, and you have trusted the naming."),
            LadderRank("Custos-Sovereign", hoursToMs(380.0), CLASS_CUSTOS,
                "More than a hundred hours through the modulator. The Engine names the change, and you have trusted the naming."),
            LadderRank("Magister-Aspirant", hoursToMs(600.0), CLASS_MAGISTER,
                "The modulated wire is a settled habit of yours. Every hour was declared as the transformation it was."),
            LadderRank("Magister-Primus", hoursToMs(850.0), CLASS_MAGISTER,
                "The modulated wire is a settled habit of yours. Every hour was declared as the transformation it was."),
            LadderRank("Magister-Sovereign", hoursToMs(1_200.0), CLASS_MAGISTER,
                "The modulated wire is a settled habit of yours. Every hour was declared as the transformation it was."),
        ),
    )

    val theTail: LadderAxis = LadderAxis(
        axisId = "the_tail",
        axisName = "the Tail",
        statLineTemplate = "%d tracks heard whole, the silences honored",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 10L, CLASS_ACOLYTE,
                "You let the music end on its own terms. Patience finds its first reward."),
            LadderRank("Acolyte-Primus", 30L, CLASS_ACOLYTE,
                "You let the music end on its own terms. Patience finds its first reward."),
            LadderRank("Acolyte-Sovereign", 80L, CLASS_ACOLYTE,
                "You let the music end on its own terms. Patience finds its first reward."),
            LadderRank("Adept-Aspirant", 200L, CLASS_ADEPT,
                "Hundreds of natural silences are yours. The full work, the full silence."),
            LadderRank("Adept-Primus", 500L, CLASS_ADEPT,
                "Hundreds of natural silences are yours. The full work, the full silence."),
            LadderRank("Adept-Sovereign", 1_100L, CLASS_ADEPT,
                "Hundreds of natural silences are yours. The full work, the full silence."),
            LadderRank("Custos-Aspirant", 2_200L, CLASS_CUSTOS,
                "Few listeners hear the endings. You have heard thousands, and chosen to."),
            LadderRank("Custos-Primus", 4_000L, CLASS_CUSTOS,
                "Few listeners hear the endings. You have heard thousands, and chosen to."),
            LadderRank("Custos-Sovereign", 7_000L, CLASS_CUSTOS,
                "Few listeners hear the endings. You have heard thousands, and chosen to."),
            LadderRank("Magister-Aspirant", 11_000L, CLASS_MAGISTER,
                "The whole work, every time. The Forge sees a listener who never hastens."),
            LadderRank("Magister-Primus", 16_000L, CLASS_MAGISTER,
                "The whole work, every time. The Forge sees a listener who never hastens."),
            LadderRank("Magister-Sovereign", 25_000L, CLASS_MAGISTER,
                "The whole work, every time. The Forge sees a listener who never hastens."),
        ),
    )

    val longVigil: LadderAxis = LadderAxis(
        axisId = "long_vigil",
        axisName = "the Long Vigil",
        statLineTemplate = "%s of unbroken listening in one session",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(1.0), CLASS_ACOLYTE,
                "Your first long vigil. An hour passed unbroken; the music kept its time, you kept yours."),
            LadderRank("Acolyte-Primus", hoursToMs(1.5), CLASS_ACOLYTE,
                "Your first long vigil. An hour passed unbroken; the music kept its time, you kept yours."),
            LadderRank("Acolyte-Sovereign", hoursToMs(2.0), CLASS_ACOLYTE,
                "Your first long vigil. An hour passed unbroken; the music kept its time, you kept yours."),
            LadderRank("Adept-Aspirant", hoursToMs(3.0), CLASS_ADEPT,
                "Hours pass without your rising. The vigil takes its shape."),
            LadderRank("Adept-Primus", hoursToMs(4.0), CLASS_ADEPT,
                "Hours pass without your rising. The vigil takes its shape."),
            LadderRank("Adept-Sovereign", hoursToMs(5.0), CLASS_ADEPT,
                "Hours pass without your rising. The vigil takes its shape."),
            LadderRank("Custos-Aspirant", hoursToMs(6.0), CLASS_CUSTOS,
                "You have sat the long vigil. Many listeners cannot stay this long."),
            LadderRank("Custos-Primus", hoursToMs(7.0), CLASS_CUSTOS,
                "You have sat the long vigil. Many listeners cannot stay this long."),
            LadderRank("Custos-Sovereign", hoursToMs(9.0), CLASS_CUSTOS,
                "You have sat the long vigil. Many listeners cannot stay this long."),
            LadderRank("Magister-Aspirant", hoursToMs(11.0), CLASS_MAGISTER,
                "A half-day's audible-time, unbroken. The Forge sees a listener who keeps watch with the music itself."),
            LadderRank("Magister-Primus", hoursToMs(13.0), CLASS_MAGISTER,
                "A half-day's audible-time, unbroken. The Forge sees a listener who keeps watch with the music itself."),
            LadderRank("Magister-Sovereign", hoursToMs(15.0), CLASS_MAGISTER,
                "A half-day's audible-time, unbroken. The Forge sees a listener who keeps watch with the music itself."),
        ),
    )

    val coldStart: LadderAxis = LadderAxis(
        axisId = "cold_start",
        axisName = "the Cold Start",
        statLineTemplate = "%d days the Engine has kindled for you",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 7L, CLASS_ACOLYTE,
                "Seven days of return. The Engine begins to remember your hand."),
            LadderRank("Acolyte-Primus", 21L, CLASS_ACOLYTE,
                "Seven days of return. The Engine begins to remember your hand."),
            LadderRank("Acolyte-Sovereign", 50L, CLASS_ACOLYTE,
                "Seven days of return. The Engine begins to remember your hand."),
            LadderRank("Adept-Aspirant", 100L, CLASS_ADEPT,
                "Months of return. The Engine kindles for you, and you come back."),
            LadderRank("Adept-Primus", 200L, CLASS_ADEPT,
                "Months of return. The Engine kindles for you, and you come back."),
            LadderRank("Adept-Sovereign", 365L, CLASS_ADEPT,
                "Months of return. The Engine kindles for you, and you come back."),
            LadderRank("Custos-Aspirant", 600L, CLASS_CUSTOS,
                "Years of cold starts. The chain rises for you, day upon day."),
            LadderRank("Custos-Primus", 900L, CLASS_CUSTOS,
                "Years of cold starts. The chain rises for you, day upon day."),
            LadderRank("Custos-Sovereign", 1_300L, CLASS_CUSTOS,
                "Years of cold starts. The chain rises for you, day upon day."),
            LadderRank("Magister-Aspirant", 1_800L, CLASS_MAGISTER,
                "A decade of return. The Forge sees a listener whose devotion is measured in years."),
            LadderRank("Magister-Primus", 2_500L, CLASS_MAGISTER,
                "A decade of return. The Forge sees a listener whose devotion is measured in years."),
            LadderRank("Magister-Sovereign", 3_650L, CLASS_MAGISTER,
                "A decade of return. The Forge sees a listener whose devotion is measured in years."),
        ),
    )

    val theDawn: LadderAxis = LadderAxis(
        axisId = "the_dawn",
        axisName = "the Dawn",
        statLineTemplate = "%.1f hours in the morning watch, between 04:00 and 08:00",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(2.0), CLASS_ACOLYTE,
                "You have begun to listen in the morning quiet, before the world wakes."),
            LadderRank("Acolyte-Primus", hoursToMs(8.0), CLASS_ACOLYTE,
                "You have begun to listen in the morning quiet, before the world wakes."),
            LadderRank("Acolyte-Sovereign", hoursToMs(20.0), CLASS_ACOLYTE,
                "You have begun to listen in the morning quiet, before the world wakes."),
            LadderRank("Adept-Aspirant", hoursToMs(50.0), CLASS_ADEPT,
                "The morning rite is yours. The wire kindles with the day."),
            LadderRank("Adept-Primus", hoursToMs(120.0), CLASS_ADEPT,
                "The morning rite is yours. The wire kindles with the day."),
            LadderRank("Adept-Sovereign", hoursToMs(250.0), CLASS_ADEPT,
                "The morning rite is yours. The wire kindles with the day."),
            LadderRank("Custos-Aspirant", hoursToMs(500.0), CLASS_CUSTOS,
                "Hours of dawn listening accumulate. You meet the day with the source."),
            LadderRank("Custos-Primus", hoursToMs(900.0), CLASS_CUSTOS,
                "Hours of dawn listening accumulate. You meet the day with the source."),
            LadderRank("Custos-Sovereign", hoursToMs(1_500.0), CLASS_CUSTOS,
                "Hours of dawn listening accumulate. You meet the day with the source."),
            LadderRank("Magister-Aspirant", hoursToMs(2_400.0), CLASS_MAGISTER,
                "The Forge knows the listener who rises early and listens. Yours is the morning's first witness."),
            LadderRank("Magister-Primus", hoursToMs(3_500.0), CLASS_MAGISTER,
                "The Forge knows the listener who rises early and listens. Yours is the morning's first witness."),
            LadderRank("Magister-Sovereign", hoursToMs(5_000.0), CLASS_MAGISTER,
                "The Forge knows the listener who rises early and listens. Yours is the morning's first witness."),
        ),
    )

    val witchingHour: LadderAxis = LadderAxis(
        axisId = "witching_hour",
        axisName = "the Witching Hour",
        statLineTemplate = "%.1f hours in the small hours, after midnight",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(2.0), CLASS_ACOLYTE,
                "You have begun to listen in the small hours. The world sleeps; you do not."),
            LadderRank("Acolyte-Primus", hoursToMs(8.0), CLASS_ACOLYTE,
                "You have begun to listen in the small hours. The world sleeps; you do not."),
            LadderRank("Acolyte-Sovereign", hoursToMs(20.0), CLASS_ACOLYTE,
                "You have begun to listen in the small hours. The world sleeps; you do not."),
            LadderRank("Adept-Aspirant", hoursToMs(50.0), CLASS_ADEPT,
                "The witching hour is yours. The listening is solitary, and chosen."),
            LadderRank("Adept-Primus", hoursToMs(120.0), CLASS_ADEPT,
                "The witching hour is yours. The listening is solitary, and chosen."),
            LadderRank("Adept-Sovereign", hoursToMs(250.0), CLASS_ADEPT,
                "The witching hour is yours. The listening is solitary, and chosen."),
            LadderRank("Custos-Aspirant", hoursToMs(500.0), CLASS_CUSTOS,
                "Hours of midnight communion. The dark gives back the music undisturbed."),
            LadderRank("Custos-Primus", hoursToMs(900.0), CLASS_CUSTOS,
                "Hours of midnight communion. The dark gives back the music undisturbed."),
            LadderRank("Custos-Sovereign", hoursToMs(1_500.0), CLASS_CUSTOS,
                "Hours of midnight communion. The dark gives back the music undisturbed."),
            LadderRank("Magister-Aspirant", hoursToMs(2_400.0), CLASS_MAGISTER,
                "The Forge knows the listener who keeps the small hours. The world's silence is your hall."),
            LadderRank("Magister-Primus", hoursToMs(3_500.0), CLASS_MAGISTER,
                "The Forge knows the listener who keeps the small hours. The world's silence is your hall."),
            LadderRank("Magister-Sovereign", hoursToMs(5_000.0), CLASS_MAGISTER,
                "The Forge knows the listener who keeps the small hours. The world's silence is your hall."),
        ),
    )

    // The Vessels (alternate class names: Bondsman/Keeper/Custodian/Lord)

    val theVessels: LadderAxis = LadderAxis(
        axisId = "the_vessels",
        axisName = "the Vessels",
        statLineTemplate = "%d distinct vessels bonded to the Engine",
        ranks = listOf(
            LadderRank("Bondsman-Aspirant", 1L, CLASS_ACOLYTE,
                "Your first vessels are bonded. The DAC fellowship has begun."),
            LadderRank("Bondsman-Primus", 2L, CLASS_ACOLYTE,
                "Your first vessels are bonded. The DAC fellowship has begun."),
            LadderRank("Bondsman-Sovereign", 4L, CLASS_ACOLYTE,
                "Your first vessels are bonded. The DAC fellowship has begun."),
            LadderRank("Keeper-Aspirant", 5L, CLASS_ADEPT,
                "Several vessels answer your call. Each carries the work in its own register."),
            LadderRank("Keeper-Primus", 7L, CLASS_ADEPT,
                "Several vessels answer your call. Each carries the work in its own register."),
            LadderRank("Keeper-Sovereign", 10L, CLASS_ADEPT,
                "Several vessels answer your call. Each carries the work in its own register."),
            LadderRank("Custodian-Aspirant", 15L, CLASS_CUSTOS,
                "A wide fellowship of vessels under your hand. The Engine knows many wires through you."),
            LadderRank("Custodian-Primus", 22L, CLASS_CUSTOS,
                "A wide fellowship of vessels under your hand. The Engine knows many wires through you."),
            LadderRank("Custodian-Sovereign", 32L, CLASS_CUSTOS,
                "A wide fellowship of vessels under your hand. The Engine knows many wires through you."),
            LadderRank("Lord-Aspirant", 50L, CLASS_MAGISTER,
                "The Forge sees a listener whose collection rivals a chapel's relics. Apex of the wire fellowship."),
            LadderRank("Lord-Primus", 75L, CLASS_MAGISTER,
                "The Forge sees a listener whose collection rivals a chapel's relics. Apex of the wire fellowship."),
            LadderRank("Lord-Sovereign", 100L, CLASS_MAGISTER,
                "The Forge sees a listener whose collection rivals a chapel's relics. Apex of the wire fellowship."),
        ),
    )

    val highResTruth: LadderAxis = LadderAxis(
        axisId = "high_res_truth",
        axisName = "the High-Resolution Truth",
        statLineTemplate = "%.1f hours at 24-bit depth or above",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(2.0), CLASS_ACOLYTE,
                "Your first hours at the master's depth. The recording's full word-length reaches you."),
            LadderRank("Acolyte-Primus", hoursToMs(8.0), CLASS_ACOLYTE,
                "Your first hours at the master's depth. The recording's full word-length reaches you."),
            LadderRank("Acolyte-Sovereign", hoursToMs(20.0), CLASS_ACOLYTE,
                "Your first hours at the master's depth. The recording's full word-length reaches you."),
            LadderRank("Adept-Aspirant", hoursToMs(50.0), CLASS_ADEPT,
                "High-resolution playback is your habit. The studio's full word reaches your ear."),
            LadderRank("Adept-Primus", hoursToMs(120.0), CLASS_ADEPT,
                "High-resolution playback is your habit. The studio's full word reaches your ear."),
            LadderRank("Adept-Sovereign", hoursToMs(250.0), CLASS_ADEPT,
                "High-resolution playback is your habit. The studio's full word reaches your ear."),
            LadderRank("Custos-Aspirant", hoursToMs(500.0), CLASS_CUSTOS,
                "Hundreds of hours at 24-bit and beyond. You hear what the engineers heard."),
            LadderRank("Custos-Primus", hoursToMs(900.0), CLASS_CUSTOS,
                "Hundreds of hours at 24-bit and beyond. You hear what the engineers heard."),
            LadderRank("Custos-Sovereign", hoursToMs(1_500.0), CLASS_CUSTOS,
                "Hundreds of hours at 24-bit and beyond. You hear what the engineers heard."),
            LadderRank("Magister-Aspirant", hoursToMs(2_400.0), CLASS_MAGISTER,
                "The Forge sees a listener who refuses the shallow encoding. Yours is the studio truth."),
            LadderRank("Magister-Primus", hoursToMs(3_500.0), CLASS_MAGISTER,
                "The Forge sees a listener who refuses the shallow encoding. Yours is the studio truth."),
            LadderRank("Magister-Sovereign", hoursToMs(5_000.0), CLASS_MAGISTER,
                "The Forge sees a listener who refuses the shallow encoding. Yours is the studio truth."),
        ),
    )

    val verifiableChain: LadderAxis = LadderAxis(
        axisId = "verifiable_chain",
        axisName = "the Verifiable Chain",
        statLineTemplate = "%d visits to the chain of witness",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 3L, CLASS_ACOLYTE,
                "You have begun to ask the chain to show its work. The Engine answers, line by line."),
            LadderRank("Acolyte-Primus", 10L, CLASS_ACOLYTE,
                "You have begun to ask the chain to show its work. The Engine answers, line by line."),
            LadderRank("Acolyte-Sovereign", 25L, CLASS_ACOLYTE,
                "You have begun to ask the chain to show its work. The Engine answers, line by line."),
            LadderRank("Adept-Aspirant", 60L, CLASS_ADEPT,
                "You consult the chain of witness regularly. Trust is built on proof."),
            LadderRank("Adept-Primus", 140L, CLASS_ADEPT,
                "You consult the chain of witness regularly. Trust is built on proof."),
            LadderRank("Adept-Sovereign", 300L, CLASS_ADEPT,
                "You consult the chain of witness regularly. Trust is built on proof."),
            LadderRank("Custos-Aspirant", 600L, CLASS_CUSTOS,
                "Hundreds of verifications. The Engine has no secrets from you."),
            LadderRank("Custos-Primus", 1_100L, CLASS_CUSTOS,
                "Hundreds of verifications. The Engine has no secrets from you."),
            LadderRank("Custos-Sovereign", 1_800L, CLASS_CUSTOS,
                "Hundreds of verifications. The Engine has no secrets from you."),
            LadderRank("Magister-Aspirant", 3_000L, CLASS_MAGISTER,
                "The Forge sees a listener who never takes the chain on faith. Apex of the audit rite."),
            LadderRank("Magister-Primus", 4_500L, CLASS_MAGISTER,
                "The Forge sees a listener who never takes the chain on faith. Apex of the audit rite."),
            LadderRank("Magister-Sovereign", 7_000L, CLASS_MAGISTER,
                "The Forge sees a listener who never takes the chain on faith. Apex of the audit rite."),
        ),
    )

    val codexMachina: LadderAxis = LadderAxis(
        axisId = "codex_machina",
        axisName = "the Codex Machina",
        statLineTemplate = "%d readings from the Codex Machina",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 5L, CLASS_ACOLYTE,
                "You have begun to read the Codex. The doctrine reveals itself entry by entry."),
            LadderRank("Acolyte-Primus", 15L, CLASS_ACOLYTE,
                "You have begun to read the Codex. The doctrine reveals itself entry by entry."),
            LadderRank("Acolyte-Sovereign", 40L, CLASS_ACOLYTE,
                "You have begun to read the Codex. The doctrine reveals itself entry by entry."),
            LadderRank("Adept-Aspirant", 100L, CLASS_ADEPT,
                "The Codex is your companion. You return to its entries."),
            LadderRank("Adept-Primus", 250L, CLASS_ADEPT,
                "The Codex is your companion. You return to its entries."),
            LadderRank("Adept-Sovereign", 550L, CLASS_ADEPT,
                "The Codex is your companion. You return to its entries."),
            LadderRank("Custos-Aspirant", 1_200L, CLASS_CUSTOS,
                "Hundreds of readings. The doctrine has shaped your understanding."),
            LadderRank("Custos-Primus", 2_200L, CLASS_CUSTOS,
                "Hundreds of readings. The doctrine has shaped your understanding."),
            LadderRank("Custos-Sovereign", 4_000L, CLASS_CUSTOS,
                "Hundreds of readings. The doctrine has shaped your understanding."),
            LadderRank("Magister-Aspirant", 6_500L, CLASS_MAGISTER,
                "The Forge sees a listener who has read more than most listeners ever discover. Apex of the lore rite."),
            LadderRank("Magister-Primus", 10_000L, CLASS_MAGISTER,
                "The Forge sees a listener who has read more than most listeners ever discover. Apex of the lore rite."),
            LadderRank("Magister-Sovereign", 15_000L, CLASS_MAGISTER,
                "The Forge sees a listener who has read more than most listeners ever discover. Apex of the lore rite."),
        ),
    )

    val theTailored: LadderAxis = LadderAxis(
        axisId = "the_tailored",
        axisName = "the Tailored",
        // The metric is fidelity=DSP_ACTIVE audible hours, not the parallel axis='eq' rows:
        // the eq axis closes only on EqStatus change, so it spans non-render gaps within
        // un-paused sessions and accumulates more duration than fidelity. The eq axis has no
        // current consumer (see sumDurationTailored DAO KDoc forward-watch note).
        statLineTemplate = "%.1f hours through the reshaped chain",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(5.0), CLASS_ACOLYTE,
                "You have begun to shape the signal yourself. The first hours through your reshaped chain."),
            LadderRank("Acolyte-Primus", hoursToMs(15.0), CLASS_ACOLYTE,
                "You have begun to shape the signal yourself. The first hours through your reshaped chain."),
            LadderRank("Acolyte-Sovereign", hoursToMs(40.0), CLASS_ACOLYTE,
                "You have begun to shape the signal yourself. The first hours through your reshaped chain."),
            LadderRank("Adept-Aspirant", hoursToMs(100.0), CLASS_ADEPT,
                "The reshaped chain is yours. You bend the signal to your room, your headphones, your ear."),
            LadderRank("Adept-Primus", hoursToMs(250.0), CLASS_ADEPT,
                "The reshaped chain is yours. You bend the signal to your room, your headphones, your ear."),
            LadderRank("Adept-Sovereign", hoursToMs(550.0), CLASS_ADEPT,
                "The reshaped chain is yours. You bend the signal to your room, your headphones, your ear."),
            LadderRank("Custos-Aspirant", hoursToMs(1_100.0), CLASS_CUSTOS,
                "Hundreds of hours of shaped listening. The signal bears the imprint of your craft."),
            LadderRank("Custos-Primus", hoursToMs(2_000.0), CLASS_CUSTOS,
                "Hundreds of hours of shaped listening. The signal bears the imprint of your craft."),
            LadderRank("Custos-Sovereign", hoursToMs(3_500.0), CLASS_CUSTOS,
                "Hundreds of hours of shaped listening. The signal bears the imprint of your craft."),
            LadderRank("Magister-Aspirant", hoursToMs(5_500.0), CLASS_MAGISTER,
                "The Forge sees a listener for whom the reshaped chain is discipline. Apex of the craft."),
            LadderRank("Magister-Primus", hoursToMs(7_500.0), CLASS_MAGISTER,
                "The Forge sees a listener for whom the reshaped chain is discipline. Apex of the craft."),
            LadderRank("Magister-Sovereign", hoursToMs(10_000.0), CLASS_MAGISTER,
                "The Forge sees a listener for whom the reshaped chain is discipline. Apex of the craft."),
        ),
    )

    val convolversTail: LadderAxis = LadderAxis(
        axisId = "convolvers_tail",
        axisName = "the Convolver's Tail",
        statLineTemplate = "%d tracks heard whole through the Convolver",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 3L, CLASS_ACOLYTE,
                "Your first hours of room-corrected listening. The impulse response works in silence."),
            LadderRank("Acolyte-Primus", 10L, CLASS_ACOLYTE,
                "Your first hours of room-corrected listening. The impulse response works in silence."),
            LadderRank("Acolyte-Sovereign", 25L, CLASS_ACOLYTE,
                "Your first hours of room-corrected listening. The impulse response works in silence."),
            LadderRank("Adept-Aspirant", 60L, CLASS_ADEPT,
                "The Convolver is your craft. Hundreds of tracks shaped to your room."),
            LadderRank("Adept-Primus", 150L, CLASS_ADEPT,
                "The Convolver is your craft. Hundreds of tracks shaped to your room."),
            LadderRank("Adept-Sovereign", 350L, CLASS_ADEPT,
                "The Convolver is your craft. Hundreds of tracks shaped to your room."),
            LadderRank("Custos-Aspirant", 700L, CLASS_CUSTOS,
                "Hundreds upon hundreds of impulse-shaped tracks. The room is yours, mathematically."),
            LadderRank("Custos-Primus", 1_300L, CLASS_CUSTOS,
                "Hundreds upon hundreds of impulse-shaped tracks. The room is yours, mathematically."),
            LadderRank("Custos-Sovereign", 2_200L, CLASS_CUSTOS,
                "Hundreds upon hundreds of impulse-shaped tracks. The room is yours, mathematically."),
            LadderRank("Magister-Aspirant", 3_500L, CLASS_MAGISTER,
                "The Forge sees a listener who has tamed the room itself. Apex of the corrected rite."),
            LadderRank("Magister-Primus", 5_000L, CLASS_MAGISTER,
                "The Forge sees a listener who has tamed the room itself. Apex of the corrected rite."),
            LadderRank("Magister-Sovereign", 7_500L, CLASS_MAGISTER,
                "The Forge sees a listener who has tamed the room itself. Apex of the corrected rite."),
        ),
    )

    val theStorm: LadderAxis = LadderAxis(
        axisId = "the_storm",
        axisName = "the Storm",
        statLineTemplate = "%d faults survived, the rite unbroken",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 3L, CLASS_ACOLYTE,
                "The wire has faltered a few times. You did not abandon the rite."),
            LadderRank("Acolyte-Primus", 10L, CLASS_ACOLYTE,
                "The wire has faltered a few times. You did not abandon the rite."),
            LadderRank("Acolyte-Sovereign", 25L, CLASS_ACOLYTE,
                "The wire has faltered a few times. You did not abandon the rite."),
            LadderRank("Adept-Aspirant", 60L, CLASS_ADEPT,
                "Dozens of faults survived. The Engine recovers, and you remain."),
            LadderRank("Adept-Primus", 130L, CLASS_ADEPT,
                "Dozens of faults survived. The Engine recovers, and you remain."),
            LadderRank("Adept-Sovereign", 250L, CLASS_ADEPT,
                "Dozens of faults survived. The Engine recovers, and you remain."),
            LadderRank("Custos-Aspirant", 500L, CLASS_CUSTOS,
                "Hundreds of recoverable faults. Your stoicism has become a kind of devotion."),
            LadderRank("Custos-Primus", 900L, CLASS_CUSTOS,
                "Hundreds of recoverable faults. Your stoicism has become a kind of devotion."),
            LadderRank("Custos-Sovereign", 1_500L, CLASS_CUSTOS,
                "Hundreds of recoverable faults. Your stoicism has become a kind of devotion."),
            LadderRank("Magister-Aspirant", 2_500L, CLASS_MAGISTER,
                "The wire faltered. You did not. The Forge sees a listener whose patience outlasted the fault."),
            LadderRank("Magister-Primus", 4_000L, CLASS_MAGISTER,
                "The wire faltered. You did not. The Forge sees a listener whose patience outlasted the fault."),
            LadderRank("Magister-Sovereign", 6_500L, CLASS_MAGISTER,
                "The wire faltered. You did not. The Forge sees a listener whose patience outlasted the fault."),
        ),
    )

    val theCatalog: LadderAxis = LadderAxis(
        axisId = "the_catalog",
        axisName = "the Catalog",
        statLineTemplate = "%d works in your catalog at its widest",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 100L, CLASS_ACOLYTE,
                "Your catalog has begun. Hundreds of works gathered under your hand."),
            LadderRank("Acolyte-Primus", 300L, CLASS_ACOLYTE,
                "Your catalog has begun. Hundreds of works gathered under your hand."),
            LadderRank("Acolyte-Sovereign", 700L, CLASS_ACOLYTE,
                "Your catalog has begun. Hundreds of works gathered under your hand."),
            LadderRank("Adept-Aspirant", 1_500L, CLASS_ADEPT,
                "A serious library. Thousands of works witnessed through you."),
            LadderRank("Adept-Primus", 3_000L, CLASS_ADEPT,
                "A serious library. Thousands of works witnessed through you."),
            LadderRank("Adept-Sovereign", 5_500L, CLASS_ADEPT,
                "A serious library. Thousands of works witnessed through you."),
            LadderRank("Custos-Aspirant", 9_000L, CLASS_CUSTOS,
                "Ten thousand and more. The catalog grows beyond what most listeners attempt on a phone."),
            LadderRank("Custos-Primus", 14_000L, CLASS_CUSTOS,
                "Ten thousand and more. The catalog grows beyond what most listeners attempt on a phone."),
            LadderRank("Custos-Sovereign", 22_000L, CLASS_CUSTOS,
                "Ten thousand and more. The catalog grows beyond what most listeners attempt on a phone."),
            LadderRank("Magister-Aspirant", 30_000L, CLASS_MAGISTER,
                "Tens of thousands of works on a phone. The Forge sees a listener whose collection rivals a chapel's own."),
            LadderRank("Magister-Primus", 40_000L, CLASS_MAGISTER,
                "Tens of thousands of works on a phone. The Forge sees a listener whose collection rivals a chapel's own."),
            LadderRank("Magister-Sovereign", 50_000L, CLASS_MAGISTER,
                "Tens of thousands of works on a phone. The Forge sees a listener whose collection rivals a chapel's own."),
        ),
    )

    val twilightWatch: LadderAxis = LadderAxis(
        axisId = "twilight_watch",
        axisName = "the Twilight Watch",
        statLineTemplate = "%.1f hours in the evening watch, between 20:00 and 00:00",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(2.0), CLASS_ACOLYTE,
                "You have begun to listen as the day folds. The evening hours bear your watch."),
            LadderRank("Acolyte-Primus", hoursToMs(8.0), CLASS_ACOLYTE,
                "You have begun to listen as the day folds. The evening hours bear your watch."),
            LadderRank("Acolyte-Sovereign", hoursToMs(20.0), CLASS_ACOLYTE,
                "You have begun to listen as the day folds. The evening hours bear your watch."),
            LadderRank("Adept-Aspirant", hoursToMs(50.0), CLASS_ADEPT,
                "The evening rite is yours. The wire carries you from dusk into dark."),
            LadderRank("Adept-Primus", hoursToMs(120.0), CLASS_ADEPT,
                "The evening rite is yours. The wire carries you from dusk into dark."),
            LadderRank("Adept-Sovereign", hoursToMs(250.0), CLASS_ADEPT,
                "The evening rite is yours. The wire carries you from dusk into dark."),
            LadderRank("Custos-Aspirant", hoursToMs(500.0), CLASS_CUSTOS,
                "Hundreds of evening hours. The day's last light belongs to the music."),
            LadderRank("Custos-Primus", hoursToMs(900.0), CLASS_CUSTOS,
                "Hundreds of evening hours. The day's last light belongs to the music."),
            LadderRank("Custos-Sovereign", hoursToMs(1_500.0), CLASS_CUSTOS,
                "Hundreds of evening hours. The day's last light belongs to the music."),
            LadderRank("Magister-Aspirant", hoursToMs(2_400.0), CLASS_MAGISTER,
                "The Forge knows the listener who keeps the dusk-into-dark."),
            LadderRank("Magister-Primus", hoursToMs(3_500.0), CLASS_MAGISTER,
                "The Forge knows the listener who keeps the dusk-into-dark."),
            LadderRank("Magister-Sovereign", hoursToMs(5_000.0), CLASS_MAGISTER,
                "The Forge knows the listener who keeps the dusk-into-dark."),
        ),
    )

    val disciplinedHand: LadderAxis = LadderAxis(
        axisId = "disciplined_hand",
        axisName = "the Disciplined Hand",
        statLineTemplate = "%.1f%% of your audible hours have crossed unaltered",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 3_000L, CLASS_ACOLYTE,
                "You have begun to choose the unaltered path. The chain bears little of your hand."),
            LadderRank("Acolyte-Primus", 4_000L, CLASS_ACOLYTE,
                "You have begun to choose the unaltered path. The chain bears little of your hand."),
            LadderRank("Acolyte-Sovereign", 5_000L, CLASS_ACOLYTE,
                "You have begun to choose the unaltered path. The chain bears little of your hand."),
            LadderRank("Adept-Aspirant", 6_000L, CLASS_ADEPT,
                "The unaltered path is your habit. Most hours, the bitstream crosses untouched."),
            LadderRank("Adept-Primus", 7_000L, CLASS_ADEPT,
                "The unaltered path is your habit. Most hours, the bitstream crosses untouched."),
            LadderRank("Adept-Sovereign", 7_500L, CLASS_ADEPT,
                "The unaltered path is your habit. Most hours, the bitstream crosses untouched."),
            LadderRank("Custos-Aspirant", 8_000L, CLASS_CUSTOS,
                "Nine in ten hours through the chain, unaltered. A faithful keeper of the path."),
            LadderRank("Custos-Primus", 8_500L, CLASS_CUSTOS,
                "Nine in ten hours through the chain, unaltered. A faithful keeper of the path."),
            LadderRank("Custos-Sovereign", 9_000L, CLASS_CUSTOS,
                "Nine in ten hours through the chain, unaltered. A faithful keeper of the path."),
            LadderRank("Magister-Aspirant", 9_300L, CLASS_MAGISTER,
                "The chain bears almost no fingerprint of your hand. The Forge accounts you disciplined."),
            LadderRank("Magister-Primus", 9_600L, CLASS_MAGISTER,
                "The chain bears almost no fingerprint of your hand. The Forge accounts you disciplined."),
            LadderRank("Magister-Sovereign", 9_900L, CLASS_MAGISTER,
                "The chain bears almost no fingerprint of your hand. The Forge accounts you disciplined."),
        ),
    )

    val unhastened: LadderAxis = LadderAxis(
        axisId = "unhastened",
        axisName = "the Unhastened",
        statLineTemplate = "%.1f%% of tracks begun, you carry to their end",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 3_000L, CLASS_ACOLYTE,
                "You have begun to let tracks end. The first works heard to their close."),
            LadderRank("Acolyte-Primus", 4_000L, CLASS_ACOLYTE,
                "You have begun to let tracks end. The first works heard to their close."),
            LadderRank("Acolyte-Sovereign", 5_000L, CLASS_ACOLYTE,
                "You have begun to let tracks end. The first works heard to their close."),
            LadderRank("Adept-Aspirant", 5_500L, CLASS_ADEPT,
                "Most works begun, you carry to their end. The tail finds its honor."),
            LadderRank("Adept-Primus", 6_000L, CLASS_ADEPT,
                "Most works begun, you carry to their end. The tail finds its honor."),
            LadderRank("Adept-Sovereign", 6_500L, CLASS_ADEPT,
                "Most works begun, you carry to their end. The tail finds its honor."),
            LadderRank("Custos-Aspirant", 7_000L, CLASS_CUSTOS,
                "Few listeners finish what they begin. You, more often than not."),
            LadderRank("Custos-Primus", 7_500L, CLASS_CUSTOS,
                "Few listeners finish what they begin. You, more often than not."),
            LadderRank("Custos-Sovereign", 8_000L, CLASS_CUSTOS,
                "Few listeners finish what they begin. You, more often than not."),
            LadderRank("Magister-Aspirant", 8_500L, CLASS_MAGISTER,
                "What you begin, you finish. The Forge sees a listener who refuses to hasten."),
            LadderRank("Magister-Primus", 9_000L, CLASS_MAGISTER,
                "What you begin, you finish. The Forge sees a listener who refuses to hasten."),
            LadderRank("Magister-Sovereign", 9_500L, CLASS_MAGISTER,
                "What you begin, you finish. The Forge sees a listener who refuses to hasten."),
        ),
    )

    // Note: the query groups fidelity-interval duration by `dayKey`,
    // which the writer sets from the interval START. A fidelity interval crossing
    // midnight is credited entirely to its start day. "The Full Cycle" is the longest
    // audible span attributed to a single start-dayKey, not a strict 24h calendar window.

    val fullCycle: LadderAxis = LadderAxis(
        axisId = "full_cycle",
        axisName = "the Full Cycle",
        statLineTemplate = "%.1f hours anchored to your longest start-day",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", hoursToMs(1.0), CLASS_ACOLYTE,
                "A day given to the music. The first long sittings are yours."),
            LadderRank("Acolyte-Primus", hoursToMs(2.0), CLASS_ACOLYTE,
                "A day given to the music. The first long sittings are yours."),
            LadderRank("Acolyte-Sovereign", hoursToMs(3.0), CLASS_ACOLYTE,
                "A day given to the music. The first long sittings are yours."),
            LadderRank("Adept-Aspirant", hoursToMs(4.0), CLASS_ADEPT,
                "Half-days spent with the wire. The day folds into the rite."),
            LadderRank("Adept-Primus", hoursToMs(5.0), CLASS_ADEPT,
                "Half-days spent with the wire. The day folds into the rite."),
            LadderRank("Adept-Sovereign", hoursToMs(6.0), CLASS_ADEPT,
                "Half-days spent with the wire. The day folds into the rite."),
            LadderRank("Custos-Aspirant", hoursToMs(8.0), CLASS_CUSTOS,
                "You have sat the day-long vigil. The chain has not been alone."),
            LadderRank("Custos-Primus", hoursToMs(10.0), CLASS_CUSTOS,
                "You have sat the day-long vigil. The chain has not been alone."),
            LadderRank("Custos-Sovereign", hoursToMs(12.0), CLASS_CUSTOS,
                "You have sat the day-long vigil. The chain has not been alone."),
            LadderRank("Magister-Aspirant", hoursToMs(14.0), CLASS_MAGISTER,
                "A full day's audible-time in one rising. The Forge marks the day entire."),
            LadderRank("Magister-Primus", hoursToMs(16.0), CLASS_MAGISTER,
                "A full day's audible-time in one rising. The Forge marks the day entire."),
            LadderRank("Magister-Sovereign", hoursToMs(18.0), CLASS_MAGISTER,
                "A full day's audible-time in one rising. The Forge marks the day entire."),
        ),
    )

    val cantorsAnchor: LadderAxis = LadderAxis(
        axisId = "cantors_anchor",
        axisName = "the Cantor's Anchor",
        statLineTemplate = "%d returns to a single work",
        ranks = listOf(
            LadderRank("Acolyte-Aspirant", 10L, CLASS_ACOLYTE,
                "A work has begun to call you back. The first returns are counted."),
            LadderRank("Acolyte-Primus", 20L, CLASS_ACOLYTE,
                "A work has begun to call you back. The first returns are counted."),
            LadderRank("Acolyte-Sovereign", 35L, CLASS_ACOLYTE,
                "A work has begun to call you back. The first returns are counted."),
            LadderRank("Adept-Aspirant", 50L, CLASS_ADEPT,
                "One work, returned to often. The cantor's anchor takes shape."),
            LadderRank("Adept-Primus", 75L, CLASS_ADEPT,
                "One work, returned to often. The cantor's anchor takes shape."),
            LadderRank("Adept-Sovereign", 100L, CLASS_ADEPT,
                "One work, returned to often. The cantor's anchor takes shape."),
            LadderRank("Custos-Aspirant", 150L, CLASS_CUSTOS,
                "A single work, hundreds of returns. The hearth-song is yours."),
            LadderRank("Custos-Primus", 225L, CLASS_CUSTOS,
                "A single work, hundreds of returns. The hearth-song is yours."),
            LadderRank("Custos-Sovereign", 350L, CLASS_CUSTOS,
                "A single work, hundreds of returns. The hearth-song is yours."),
            LadderRank("Magister-Aspirant", 500L, CLASS_MAGISTER,
                "One work, beyond all others, is your hearth. The Forge marks the cantor's anchor."),
            LadderRank("Magister-Primus", 750L, CLASS_MAGISTER,
                "One work, beyond all others, is your hearth. The Forge marks the cantor's anchor."),
            LadderRank("Magister-Sovereign", 1_000L, CLASS_MAGISTER,
                "One work, beyond all others, is your hearth. The Forge marks the cantor's anchor."),
        ),
    )

    val tenTaps: OneShot = OneShot(
        axisId = "ten_taps",
        rankPath = "Adept of the Ten Taps",
        citation = "You found the seam in the wall.",
        color = LaurelColor.Auramite,
    )

    val firstWatch: OneShot = OneShot(
        axisId = "first_watch",
        rankPath = "Faithful of the First Watch",
        citation = "You were here in the first month. The Forge marks the early-faithful.",
        color = LaurelColor.Auramite,
    )

    val losslessCatalog: OneShot = OneShot(
        axisId = "lossless_catalog",
        rankPath = "Keeper of the Lossless Catalog",
        citation = "The Forge sees a listener whose catalog refuses the lossy. The long tail, preserved.",
        color = LaurelColor.Auramite,
    )

    val dsdRichCatalog: OneShot = OneShot(
        axisId = "dsd_rich_catalog",
        rankPath = "Keeper of the DSD-Rich Catalog",
        citation = "DSD is no small share of your catalog. The pulse-density form has found a willing home.",
        color = LaurelColor.Auramite,
    )

    /**
     * Steward of the Faded Scrolls — lineage one-shot honoring the keeper of a
     * lossy-dominant catalog. Predicate: ≤40% lossless AND ≥500 songs.
     * **Color — tier-coded.** [LaurelColor.Blue] is the **Acolyte-tier color** across
     * the catalog (see [SanctumViewModel.toLaurelColor]: `else -> LaurelColor.Blue`
     * for `classSortKey >= 4`); it visually aligns Steward with every Acolyte-
     * tier ladder rank, communicating *first rung of catalog-composition
     * devotion, climb if you wish*. This is NOT an exception
     * to a "lineage one-shots are always Auramite" convention; it is the
     * tier-correct color for the Acolyte-level catalog-composition cohort. The
     * catalog-composition triptych reads as a tier statement:
     *
     *   - Steward of the Faded Scrolls      → [LaurelColor.Blue] (Acolyte tier)
     *   - Keeper of the Lossless Catalog    → [LaurelColor.Auramite] (Summit)
     *   - Keeper of the DSD-Rich Catalog    → [LaurelColor.Auramite] (Summit)
     *
     * The Acolyte-Blue / Summit-Auramite contrast IS the tier statement. The
     * elegiac quality is preserved but anchored on tier-coding: gentle
     * acknowledgment of beginner-tier curation, not anti-laurel jeering.
     * [LaurelColor.Cautionary] was rejected because alarm-coding contradicts
     * the gentle-acknowledgment register.
     *
     * (The Blue token at `Color(0xFF42A5F5)` is hex-identical to
     * [com.voxmachinaaudio.player.ui.theme.BadgeDspActive] but lives in a
     * declared-separate Laurel\* token family per GEO-04 / `Color.kt:193`.)
     *
     * Mutually exclusive with [losslessCatalog] by predicate disjointness
     * (≤4000 vs ≥9500 basis points; 4001-9499 dead-band yields neither).
     */
    val stewardOfTheFadedScrolls: OneShot = OneShot(
        axisId = "steward_of_the_faded_scrolls",
        rankPath = "Steward of the Faded Scrolls",
        citation = "The scrolls have faded, but you keep them still. The Forge marks the patient steward.",
        color = LaurelColor.Blue,
    )

    // All active axes, in the order they are declared above — the canonical stable set
    // (not alphabetical by axisId). Actual display ordering is by classSortKey then
    // axisSortKey (handled at display time).

    val allAxes: List<LadderAxis> = listOf(
        bitPerfectPath,
        temperedHand,
        nativeWire,
        pulseDensity,
        modulatedWire,
        theTail,
        longVigil,
        coldStart,
        theDawn,
        witchingHour,
        theVessels,
        highResTruth,
        verifiableChain,
        codexMachina,
        theTailored,
        convolversTail,
        theStorm,
        theCatalog,
        twilightWatch,
        disciplinedHand,
        unhastened,
        fullCycle,
        cantorsAnchor,
    )

    val allOneShots: List<OneShot> = listOf(
        tenTaps,
        firstWatch,
        losslessCatalog,
        dsdRichCatalog,
        stewardOfTheFadedScrolls,
    )

    // Wayward catalog — Heretical (defiance arc) and Penitent (devotion-in-asking arc).
    // All threshold values delegate to [SanctumThresholds] constants.

    // Non-overlapping range 10–13 (covenant uses 0–4; wayward must be distinct).
    // 10 = Anchorite capstone (HereticalAubergine via toLaurelColor)
    // 11 = Forsworn         (Heretical rust-red — mirrors Apostate, NOT Anchorite)
    // 12 = Apostate         (Heretical rust-red)
    // 13 = Errant entry     (HereticalSulfur)
    private const val CLASS_ANCHORITE  = 10
    private const val CLASS_FORSWORN   = 11
    private const val CLASS_APOSTATE   = 12
    private const val CLASS_ERRANT     = 13

    // Non-overlapping range 20–23 (granted ladders) and 30 (Prostrate only).
    // 20 = Votary capstone  (HereticalAubergine)
    // 21 = Oblate           (HereticalAubergine)
    // 22 = Petitioner       (Heretical rust-red)
    // 23 = Supplicant entry (HereticalSulfur)
    // 30 = Prostrate Hours  (PenitentProstrate — muted-aubergine)
    private const val CLASS_VOTARY     = 20
    private const val CLASS_OBLATE     = 21
    private const val CLASS_PETITIONER = 22
    private const val CLASS_SUPPLICANT = 23
    private const val CLASS_PROSTRATE  = 30

    val hereticalListenerHours: LadderAxis = LadderAxis(
        axisId = "heretical_listener_hours",
        axisName = "the Heretical Road",
        statLineTemplate = "%.1f hours on the heretical road",
        ranks = listOf(
            LadderRank("Errant-First",    SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[0],  CLASS_ERRANT,    "You have stepped off the covenant path. The first hours on the heretical road are counted."),
            LadderRank("Errant-Bound",    SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[1],  CLASS_ERRANT,    "You have stepped off the covenant path. The first hours on the heretical road are counted."),
            LadderRank("Errant-Sworn",    SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[2],  CLASS_ERRANT,    "You have stepped off the covenant path. The first hours on the heretical road are counted."),
            LadderRank("Apostate-First",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[3],  CLASS_APOSTATE,  "The road deepens. You are no longer a curious wanderer but one who has chosen the unclean path."),
            LadderRank("Apostate-Bound",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[4],  CLASS_APOSTATE,  "The road deepens. You are no longer a curious wanderer but one who has chosen the unclean path."),
            LadderRank("Apostate-Sworn",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[5],  CLASS_APOSTATE,  "The road deepens. You are no longer a curious wanderer but one who has chosen the unclean path."),
            LadderRank("Forsworn-First",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[6],  CLASS_FORSWORN,  "The covenant has been set aside in full. Hundreds of hours on the heretical road — the Forge notes the dedication."),
            LadderRank("Forsworn-Bound",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[7],  CLASS_FORSWORN,  "The covenant has been set aside in full. Hundreds of hours on the heretical road — the Forge notes the dedication."),
            LadderRank("Forsworn-Sworn",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[8],  CLASS_FORSWORN,  "The covenant has been set aside in full. Hundreds of hours on the heretical road — the Forge notes the dedication."),
            LadderRank("Anchorite-First", SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[9],  CLASS_ANCHORITE, "The heretical road has become your dwelling. The Forge witnesses a listener who has made the unclean path their own."),
            LadderRank("Anchorite-Bound", SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[10], CLASS_ANCHORITE, "The heretical road has become your dwelling. The Forge witnesses a listener who has made the unclean path their own."),
            LadderRank("Anchorite-Sworn", SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[11], CLASS_ANCHORITE, "The heretical road has become your dwelling. The Forge witnesses a listener who has made the unclean path their own."),
        ),
    )

    val hereticalListenerTracks: LadderAxis = LadderAxis(
        axisId = "heretical_listener_tracks",
        axisName = "the Heretical Tail",
        statLineTemplate = "%d works heard whole on the heretical road",
        ranks = listOf(
            LadderRank("Errant-First",    SanctumThresholds.WAYWARD_LISTENER_TRACKS[0],  CLASS_ERRANT,    "The first whole works on the heretical road. Each one heard to its end, the last silence honored."),
            LadderRank("Errant-Bound",    SanctumThresholds.WAYWARD_LISTENER_TRACKS[1],  CLASS_ERRANT,    "The first whole works on the heretical road. Each one heard to its end, the last silence honored."),
            LadderRank("Errant-Sworn",    SanctumThresholds.WAYWARD_LISTENER_TRACKS[2],  CLASS_ERRANT,    "The first whole works on the heretical road. Each one heard to its end, the last silence honored."),
            LadderRank("Apostate-First",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[3],  CLASS_APOSTATE,  "Hundreds of whole works outside the covenant. The Forge marks the breadth of your heretical catalog."),
            LadderRank("Apostate-Bound",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[4],  CLASS_APOSTATE,  "Hundreds of whole works outside the covenant. The Forge marks the breadth of your heretical catalog."),
            LadderRank("Apostate-Sworn",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[5],  CLASS_APOSTATE,  "Hundreds of whole works outside the covenant. The Forge marks the breadth of your heretical catalog."),
            LadderRank("Forsworn-First",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[6],  CLASS_FORSWORN,  "Thousands of whole works on the heretical road. The Forge marks a tail that has grown beyond any reckoning."),
            LadderRank("Forsworn-Bound",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[7],  CLASS_FORSWORN,  "Thousands of whole works on the heretical road. The Forge marks a tail that has grown beyond any reckoning."),
            LadderRank("Forsworn-Sworn",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[8],  CLASS_FORSWORN,  "Thousands of whole works on the heretical road. The Forge marks a tail that has grown beyond any reckoning."),
            LadderRank("Anchorite-First", SanctumThresholds.WAYWARD_LISTENER_TRACKS[9],  CLASS_ANCHORITE, "The Forge sees a listener who has heard more whole works on the heretical road than most listeners hear on any road."),
            LadderRank("Anchorite-Bound", SanctumThresholds.WAYWARD_LISTENER_TRACKS[10], CLASS_ANCHORITE, "The Forge sees a listener who has heard more whole works on the heretical road than most listeners hear on any road."),
            LadderRank("Anchorite-Sworn", SanctumThresholds.WAYWARD_LISTENER_TRACKS[11], CLASS_ANCHORITE, "The Forge sees a listener who has heard more whole works on the heretical road than most listeners hear on any road."),
        ),
    )

    val penitentListenerHours: LadderAxis = LadderAxis(
        axisId = "penitent_listener_hours",
        axisName = "the Penitent Road",
        statLineTemplate = "%.1f hours on the Penitent road",
        ranks = listOf(
            LadderRank("Supplicant-First",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[0],  CLASS_SUPPLICANT, "The petition has been made. The first hours on the Penitent road are counted by the Forge."),
            LadderRank("Supplicant-Bound",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[1],  CLASS_SUPPLICANT, "The petition has been made. The first hours on the Penitent road are counted by the Forge."),
            LadderRank("Supplicant-Sworn",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[2],  CLASS_SUPPLICANT, "The petition has been made. The first hours on the Penitent road are counted by the Forge."),
            LadderRank("Petitioner-First",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[3],  CLASS_PETITIONER, "The asking deepens. Dozens of hours of petitioned listening — the road is becoming known to you."),
            LadderRank("Petitioner-Bound",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[4],  CLASS_PETITIONER, "The asking deepens. Dozens of hours of petitioned listening — the road is becoming known to you."),
            LadderRank("Petitioner-Sworn",  SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[5],  CLASS_PETITIONER, "The asking deepens. Dozens of hours of petitioned listening — the road is becoming known to you."),
            LadderRank("Oblate-First",      SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[6],  CLASS_OBLATE,     "Hundreds of petitioned hours. The Forge witnesses a listener who has given themselves to the asking."),
            LadderRank("Oblate-Bound",      SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[7],  CLASS_OBLATE,     "Hundreds of petitioned hours. The Forge witnesses a listener who has given themselves to the asking."),
            LadderRank("Oblate-Sworn",      SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[8],  CLASS_OBLATE,     "Hundreds of petitioned hours. The Forge witnesses a listener who has given themselves to the asking."),
            LadderRank("Votary-First",      SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[9],  CLASS_VOTARY,     "The Penitent road is yours. The Forge marks a listener whose devotion has lasted beyond any expectation of reward."),
            LadderRank("Votary-Bound",      SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[10], CLASS_VOTARY,     "The Penitent road is yours. The Forge marks a listener whose devotion has lasted beyond any expectation of reward."),
            LadderRank("Votary-Sworn",      SanctumThresholds.WAYWARD_LISTENER_HOURS_MS[11], CLASS_VOTARY,     "The Penitent road is yours. The Forge marks a listener whose devotion has lasted beyond any expectation of reward."),
        ),
    )

    val penitentListenerTracks: LadderAxis = LadderAxis(
        axisId = "penitent_listener_tracks",
        axisName = "the Penitent Tail",
        statLineTemplate = "%d works heard whole on the Penitent road",
        ranks = listOf(
            LadderRank("Supplicant-First",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[0],  CLASS_SUPPLICANT, "The first whole works on the Penitent road. Each heard to its natural end, the petition held throughout."),
            LadderRank("Supplicant-Bound",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[1],  CLASS_SUPPLICANT, "The first whole works on the Penitent road. Each heard to its natural end, the petition held throughout."),
            LadderRank("Supplicant-Sworn",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[2],  CLASS_SUPPLICANT, "The first whole works on the Penitent road. Each heard to its natural end, the petition held throughout."),
            LadderRank("Petitioner-First",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[3],  CLASS_PETITIONER, "Hundreds of whole works on the Penitent road. The asking does not shorten the listening."),
            LadderRank("Petitioner-Bound",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[4],  CLASS_PETITIONER, "Hundreds of whole works on the Penitent road. The asking does not shorten the listening."),
            LadderRank("Petitioner-Sworn",  SanctumThresholds.WAYWARD_LISTENER_TRACKS[5],  CLASS_PETITIONER, "Hundreds of whole works on the Penitent road. The asking does not shorten the listening."),
            LadderRank("Oblate-First",      SanctumThresholds.WAYWARD_LISTENER_TRACKS[6],  CLASS_OBLATE,     "Thousands of whole works on the Penitent road. The Forge marks the listener who keeps the full work regardless of verdict."),
            LadderRank("Oblate-Bound",      SanctumThresholds.WAYWARD_LISTENER_TRACKS[7],  CLASS_OBLATE,     "Thousands of whole works on the Penitent road. The Forge marks the listener who keeps the full work regardless of verdict."),
            LadderRank("Oblate-Sworn",      SanctumThresholds.WAYWARD_LISTENER_TRACKS[8],  CLASS_OBLATE,     "Thousands of whole works on the Penitent road. The Forge marks the listener who keeps the full work regardless of verdict."),
            LadderRank("Votary-First",      SanctumThresholds.WAYWARD_LISTENER_TRACKS[9],  CLASS_VOTARY,     "The Penitent tail is yours. The Forge sees a listener who has heard ten thousand whole works in the asking posture."),
            LadderRank("Votary-Bound",      SanctumThresholds.WAYWARD_LISTENER_TRACKS[10], CLASS_VOTARY,     "The Penitent tail is yours. The Forge sees a listener who has heard ten thousand whole works in the asking posture."),
            LadderRank("Votary-Sworn",      SanctumThresholds.WAYWARD_LISTENER_TRACKS[11], CLASS_VOTARY,     "The Penitent tail is yours. The Forge sees a listener who has heard ten thousand whole works in the asking posture."),
        ),
    )

    // Strict-grant hours — value='strict' only.

    val penitentStrictHours: LadderAxis = LadderAxis(
        axisId = "penitent_strict_hours",
        axisName = "the Bits Unbent",
        statLineTemplate = "%.1f hours with the bits unbent",
        ranks = listOf(
            LadderRank("Supplicant-First",  SanctumThresholds.PENITENT_STRICT_HOURS_MS[0],  CLASS_SUPPLICANT, "The platform granted what only it can give: the signal unbent. The first strict hours are counted."),
            LadderRank("Supplicant-Bound",  SanctumThresholds.PENITENT_STRICT_HOURS_MS[1],  CLASS_SUPPLICANT, "The platform granted what only it can give: the signal unbent. The first strict hours are counted."),
            LadderRank("Supplicant-Sworn",  SanctumThresholds.PENITENT_STRICT_HOURS_MS[2],  CLASS_SUPPLICANT, "The platform granted what only it can give: the signal unbent. The first strict hours are counted."),
            LadderRank("Petitioner-First",  SanctumThresholds.PENITENT_STRICT_HOURS_MS[3],  CLASS_PETITIONER, "The unbent path is yours to walk. The platform has continued to give without condition."),
            LadderRank("Petitioner-Bound",  SanctumThresholds.PENITENT_STRICT_HOURS_MS[4],  CLASS_PETITIONER, "The unbent path is yours to walk. The platform has continued to give without condition."),
            LadderRank("Petitioner-Sworn",  SanctumThresholds.PENITENT_STRICT_HOURS_MS[5],  CLASS_PETITIONER, "The unbent path is yours to walk. The platform has continued to give without condition."),
            LadderRank("Oblate-First",      SanctumThresholds.PENITENT_STRICT_HOURS_MS[6],  CLASS_OBLATE,     "Hundreds of strict hours. The Forge witnesses that the grant has held, again and again, without deviation."),
            LadderRank("Oblate-Bound",      SanctumThresholds.PENITENT_STRICT_HOURS_MS[7],  CLASS_OBLATE,     "Hundreds of strict hours. The Forge witnesses that the grant has held, again and again, without deviation."),
            LadderRank("Oblate-Sworn",      SanctumThresholds.PENITENT_STRICT_HOURS_MS[8],  CLASS_OBLATE,     "Hundreds of strict hours. The Forge witnesses that the grant has held, again and again, without deviation."),
            LadderRank("Votary-First",      SanctumThresholds.PENITENT_STRICT_HOURS_MS[9],  CLASS_VOTARY,     "The unbent road is the road you have walked. The Forge marks a listener who received the strictest grant and stayed."),
            LadderRank("Votary-Bound",      SanctumThresholds.PENITENT_STRICT_HOURS_MS[10], CLASS_VOTARY,     "The unbent road is the road you have walked. The Forge marks a listener who received the strictest grant and stayed."),
            LadderRank("Votary-Sworn",      SanctumThresholds.PENITENT_STRICT_HOURS_MS[11], CLASS_VOTARY,     "The unbent road is the road you have walked. The Forge marks a listener who received the strictest grant and stayed."),
        ),
    )

    // value='denied' only; muted-aubergine.
    // All ranks use CLASS_PROSTRATE (30) → LaurelColor.PenitentProstrate.

    val penitentProstrateHours: LadderAxis = LadderAxis(
        axisId = "penitent_prostrate_hours",
        axisName = "the Prostrate Hours",
        statLineTemplate = "%.1f hours kept faithful through refusal",
        ranks = listOf(
            LadderRank("Supplicant-First",  SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[0],  CLASS_PROSTRATE, "The platform refused. You remained. The Forge begins to count what you kept."),
            LadderRank("Supplicant-Bound",  SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[1],  CLASS_PROSTRATE, "The platform refused. You remained. The Forge begins to count what you kept."),
            LadderRank("Supplicant-Sworn",  SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[2],  CLASS_PROSTRATE, "The platform refused. You remained. The Forge begins to count what you kept."),
            LadderRank("Petitioner-First",  SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[3],  CLASS_PROSTRATE, "Dozens of hours held in refusal. The asking did not produce the grant, and the listening continued regardless."),
            LadderRank("Petitioner-Bound",  SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[4],  CLASS_PROSTRATE, "Dozens of hours held in refusal. The asking did not produce the grant, and the listening continued regardless."),
            LadderRank("Petitioner-Sworn",  SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[5],  CLASS_PROSTRATE, "Dozens of hours held in refusal. The asking did not produce the grant, and the listening continued regardless."),
            LadderRank("Oblate-First",      SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[6],  CLASS_PROSTRATE, "Hundreds of refused hours, kept without complaint. The Forge marks the weight of what you chose not to put down."),
            LadderRank("Oblate-Bound",      SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[7],  CLASS_PROSTRATE, "Hundreds of refused hours, kept without complaint. The Forge marks the weight of what you chose not to put down."),
            LadderRank("Oblate-Sworn",      SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[8],  CLASS_PROSTRATE, "Hundreds of refused hours, kept without complaint. The Forge marks the weight of what you chose not to put down."),
            LadderRank("Votary-First",      SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[9],  CLASS_PROSTRATE, "The Forge sees a listener who chose acceptance over flight. The denied hours are not lesser hours. They are the hours the listener stayed."),
            LadderRank("Votary-Bound",      SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[10], CLASS_PROSTRATE, "The Forge sees a listener who chose acceptance over flight. The denied hours are not lesser hours. They are the hours the listener stayed."),
            LadderRank("Votary-Sworn",      SanctumThresholds.PENITENT_PROSTRATE_HOURS_MS[11], CLASS_PROSTRATE, "The Forge sees a listener who chose acceptance over flight. The denied hours are not lesser hours. They are the hours the listener stayed."),
        ),
    )

    val hereticalRouteHours: LadderAxis = LadderAxis(
        axisId = "heretical_route_hours",
        axisName = "the Heretical Wire",
        statLineTemplate = "%.1f heretical hours on this wire",
        ranks = listOf(
            LadderRank("Errant-First",    SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[0],  CLASS_ERRANT,    "This wire has heard the heretical road. The first hours of wayward service on this vessel."),
            LadderRank("Errant-Bound",    SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[1],  CLASS_ERRANT,    "This wire has heard the heretical road. The first hours of wayward service on this vessel."),
            LadderRank("Errant-Sworn",    SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[2],  CLASS_ERRANT,    "This wire has heard the heretical road. The first hours of wayward service on this vessel."),
            LadderRank("Apostate-First",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[3],  CLASS_APOSTATE,  "Dozens of heretical hours on this wire. The vessel has become a partner in the wayward road."),
            LadderRank("Apostate-Bound",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[4],  CLASS_APOSTATE,  "Dozens of heretical hours on this wire. The vessel has become a partner in the wayward road."),
            LadderRank("Apostate-Sworn",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[5],  CLASS_APOSTATE,  "Dozens of heretical hours on this wire. The vessel has become a partner in the wayward road."),
            LadderRank("Forsworn-First",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[6],  CLASS_FORSWORN,  "Hundreds of heretical hours through this wire. The Forge marks a vessel that has borne the unclean path faithfully."),
            LadderRank("Forsworn-Bound",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[7],  CLASS_FORSWORN,  "Hundreds of heretical hours through this wire. The Forge marks a vessel that has borne the unclean path faithfully."),
            LadderRank("Forsworn-Sworn",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[8],  CLASS_FORSWORN,  "Hundreds of heretical hours through this wire. The Forge marks a vessel that has borne the unclean path faithfully."),
            LadderRank("Anchorite-First", SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[9],  CLASS_ANCHORITE, "The Forge sees a wire that has carried the heretical road for years. An anchorite vessel, faithful to the wayward path."),
            LadderRank("Anchorite-Bound", SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[10], CLASS_ANCHORITE, "The Forge sees a wire that has carried the heretical road for years. An anchorite vessel, faithful to the wayward path."),
            LadderRank("Anchorite-Sworn", SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[11], CLASS_ANCHORITE, "The Forge sees a wire that has carried the heretical road for years. An anchorite vessel, faithful to the wayward path."),
        ),
    )

    val hereticalRouteTracks: LadderAxis = LadderAxis(
        axisId = "heretical_route_tracks",
        axisName = "the Heretical Wire Tail",
        statLineTemplate = "%d heretical works heard whole on this wire",
        ranks = listOf(
            LadderRank("Errant-First",    SanctumThresholds.WAYWARD_ROUTE_TRACKS[0],  CLASS_ERRANT,    "The first whole works on the heretical road through this wire. The vessel has served the wayward listener."),
            LadderRank("Errant-Bound",    SanctumThresholds.WAYWARD_ROUTE_TRACKS[1],  CLASS_ERRANT,    "The first whole works on the heretical road through this wire. The vessel has served the wayward listener."),
            LadderRank("Errant-Sworn",    SanctumThresholds.WAYWARD_ROUTE_TRACKS[2],  CLASS_ERRANT,    "The first whole works on the heretical road through this wire. The vessel has served the wayward listener."),
            LadderRank("Apostate-First",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[3],  CLASS_APOSTATE,  "Hundreds of whole works through this wire on the heretical road. The vessel has made a home of the unclean path."),
            LadderRank("Apostate-Bound",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[4],  CLASS_APOSTATE,  "Hundreds of whole works through this wire on the heretical road. The vessel has made a home of the unclean path."),
            LadderRank("Apostate-Sworn",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[5],  CLASS_APOSTATE,  "Hundreds of whole works through this wire on the heretical road. The vessel has made a home of the unclean path."),
            LadderRank("Forsworn-First",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[6],  CLASS_FORSWORN,  "Thousands of whole works on the wayward road through this wire. The Forge marks a vessel forsworn in full."),
            LadderRank("Forsworn-Bound",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[7],  CLASS_FORSWORN,  "Thousands of whole works on the wayward road through this wire. The Forge marks a vessel forsworn in full."),
            LadderRank("Forsworn-Sworn",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[8],  CLASS_FORSWORN,  "Thousands of whole works on the wayward road through this wire. The Forge marks a vessel forsworn in full."),
            LadderRank("Anchorite-First", SanctumThresholds.WAYWARD_ROUTE_TRACKS[9],  CLASS_ANCHORITE, "The Forge sees a vessel that has served the heretical road longer than most listeners explore any road."),
            LadderRank("Anchorite-Bound", SanctumThresholds.WAYWARD_ROUTE_TRACKS[10], CLASS_ANCHORITE, "The Forge sees a vessel that has served the heretical road longer than most listeners explore any road."),
            LadderRank("Anchorite-Sworn", SanctumThresholds.WAYWARD_ROUTE_TRACKS[11], CLASS_ANCHORITE, "The Forge sees a vessel that has served the heretical road longer than most listeners explore any road."),
        ),
    )

    val penitentRouteHours: LadderAxis = LadderAxis(
        axisId = "penitent_route_hours",
        axisName = "the Petitioned Wire",
        statLineTemplate = "%.1f petitioned hours on this wire",
        ranks = listOf(
            LadderRank("Supplicant-First",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[0],  CLASS_SUPPLICANT, "This wire has heard the first petitioned hours. The Forge marks the beginning of asking on this vessel."),
            LadderRank("Supplicant-Bound",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[1],  CLASS_SUPPLICANT, "This wire has heard the first petitioned hours. The Forge marks the beginning of asking on this vessel."),
            LadderRank("Supplicant-Sworn",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[2],  CLASS_SUPPLICANT, "This wire has heard the first petitioned hours. The Forge marks the beginning of asking on this vessel."),
            LadderRank("Petitioner-First",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[3],  CLASS_PETITIONER, "Dozens of petitioned hours on this wire. The asking has made this vessel familiar."),
            LadderRank("Petitioner-Bound",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[4],  CLASS_PETITIONER, "Dozens of petitioned hours on this wire. The asking has made this vessel familiar."),
            LadderRank("Petitioner-Sworn",  SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[5],  CLASS_PETITIONER, "Dozens of petitioned hours on this wire. The asking has made this vessel familiar."),
            LadderRank("Oblate-First",      SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[6],  CLASS_OBLATE,     "Hundreds of petitioned hours through this wire. The Forge witnesses devotion directed through one vessel."),
            LadderRank("Oblate-Bound",      SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[7],  CLASS_OBLATE,     "Hundreds of petitioned hours through this wire. The Forge witnesses devotion directed through one vessel."),
            LadderRank("Oblate-Sworn",      SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[8],  CLASS_OBLATE,     "Hundreds of petitioned hours through this wire. The Forge witnesses devotion directed through one vessel."),
            LadderRank("Votary-First",      SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[9],  CLASS_VOTARY,     "The Forge sees a wire that has answered the petition beyond all reckoning. A votary vessel on the Penitent road."),
            LadderRank("Votary-Bound",      SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[10], CLASS_VOTARY,     "The Forge sees a wire that has answered the petition beyond all reckoning. A votary vessel on the Penitent road."),
            LadderRank("Votary-Sworn",      SanctumThresholds.WAYWARD_ROUTE_HOURS_MS[11], CLASS_VOTARY,     "The Forge sees a wire that has answered the petition beyond all reckoning. A votary vessel on the Penitent road."),
        ),
    )

    val penitentRouteTracks: LadderAxis = LadderAxis(
        axisId = "penitent_route_tracks",
        axisName = "the Petitioned Wire Tail",
        statLineTemplate = "%d petitioned works heard whole on this wire",
        ranks = listOf(
            LadderRank("Supplicant-First",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[0],  CLASS_SUPPLICANT, "The first whole works petitioned through this wire. The Forge marks the beginning of the asking tail."),
            LadderRank("Supplicant-Bound",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[1],  CLASS_SUPPLICANT, "The first whole works petitioned through this wire. The Forge marks the beginning of the asking tail."),
            LadderRank("Supplicant-Sworn",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[2],  CLASS_SUPPLICANT, "The first whole works petitioned through this wire. The Forge marks the beginning of the asking tail."),
            LadderRank("Petitioner-First",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[3],  CLASS_PETITIONER, "Hundreds of whole works petitioned through this wire. The vessel has become a home for the asking listener."),
            LadderRank("Petitioner-Bound",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[4],  CLASS_PETITIONER, "Hundreds of whole works petitioned through this wire. The vessel has become a home for the asking listener."),
            LadderRank("Petitioner-Sworn",  SanctumThresholds.WAYWARD_ROUTE_TRACKS[5],  CLASS_PETITIONER, "Hundreds of whole works petitioned through this wire. The vessel has become a home for the asking listener."),
            LadderRank("Oblate-First",      SanctumThresholds.WAYWARD_ROUTE_TRACKS[6],  CLASS_OBLATE,     "Thousands of petitioned whole works through this wire. The Forge marks an oblate vessel in full service."),
            LadderRank("Oblate-Bound",      SanctumThresholds.WAYWARD_ROUTE_TRACKS[7],  CLASS_OBLATE,     "Thousands of petitioned whole works through this wire. The Forge marks an oblate vessel in full service."),
            LadderRank("Oblate-Sworn",      SanctumThresholds.WAYWARD_ROUTE_TRACKS[8],  CLASS_OBLATE,     "Thousands of petitioned whole works through this wire. The Forge marks an oblate vessel in full service."),
            LadderRank("Votary-First",      SanctumThresholds.WAYWARD_ROUTE_TRACKS[9],  CLASS_VOTARY,     "The Forge sees a vessel that has carried the whole works of the Penitent road to their full ends. A votary tail."),
            LadderRank("Votary-Bound",      SanctumThresholds.WAYWARD_ROUTE_TRACKS[10], CLASS_VOTARY,     "The Forge sees a vessel that has carried the whole works of the Penitent road to their full ends. A votary tail."),
            LadderRank("Votary-Sworn",      SanctumThresholds.WAYWARD_ROUTE_TRACKS[11], CLASS_VOTARY,     "The Forge sees a vessel that has carried the whole works of the Penitent road to their full ends. A votary tail."),
        ),
    )

    val penitentRouteStrictHours: LadderAxis = LadderAxis(
        axisId = "penitent_route_strict_hours",
        axisName = "the Route Unbent",
        statLineTemplate = "%.1f strict-grant hours on this wire",
        ranks = listOf(
            LadderRank("Supplicant-First",  SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[0],  CLASS_SUPPLICANT, "This wire has given the strict grant. The first hours where the bits reached you unbent through this vessel."),
            LadderRank("Supplicant-Bound",  SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[1],  CLASS_SUPPLICANT, "This wire has given the strict grant. The first hours where the bits reached you unbent through this vessel."),
            LadderRank("Supplicant-Sworn",  SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[2],  CLASS_SUPPLICANT, "This wire has given the strict grant. The first hours where the bits reached you unbent through this vessel."),
            LadderRank("Petitioner-First",  SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[3],  CLASS_PETITIONER, "Dozens of strict hours on this wire. The platform has continued to grant the unbent path through this vessel."),
            LadderRank("Petitioner-Bound",  SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[4],  CLASS_PETITIONER, "Dozens of strict hours on this wire. The platform has continued to grant the unbent path through this vessel."),
            LadderRank("Petitioner-Sworn",  SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[5],  CLASS_PETITIONER, "Dozens of strict hours on this wire. The platform has continued to grant the unbent path through this vessel."),
            LadderRank("Oblate-First",      SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[6],  CLASS_OBLATE,     "Hundreds of strict hours through this wire. The Forge marks a vessel that has reliably given what was asked."),
            LadderRank("Oblate-Bound",      SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[7],  CLASS_OBLATE,     "Hundreds of strict hours through this wire. The Forge marks a vessel that has reliably given what was asked."),
            LadderRank("Oblate-Sworn",      SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[8],  CLASS_OBLATE,     "Hundreds of strict hours through this wire. The Forge marks a vessel that has reliably given what was asked."),
            LadderRank("Votary-First",      SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[9],  CLASS_VOTARY,     "The Forge sees a wire that has carried the unbent grant beyond all expectation. A votary vessel of the strict path."),
            LadderRank("Votary-Bound",      SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[10], CLASS_VOTARY,     "The Forge sees a wire that has carried the unbent grant beyond all expectation. A votary vessel of the strict path."),
            LadderRank("Votary-Sworn",      SanctumThresholds.PENITENT_ROUTE_STRICT_HOURS_MS[11], CLASS_VOTARY,     "The Forge sees a wire that has carried the unbent grant beyond all expectation. A votary vessel of the strict path."),
        ),
    )

    val penitentRouteProstrateHours: LadderAxis = LadderAxis(
        axisId = "penitent_route_prostrate_hours",
        axisName = "the Route Kept in Refusal",
        statLineTemplate = "%.1f denied hours kept on this wire",
        ranks = listOf(
            LadderRank("Supplicant-First",  SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[0],  CLASS_PROSTRATE, "This wire refused. The hours were kept regardless. The Forge begins to count what you chose not to abandon."),
            LadderRank("Supplicant-Bound",  SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[1],  CLASS_PROSTRATE, "This wire refused. The hours were kept regardless. The Forge begins to count what you chose not to abandon."),
            LadderRank("Supplicant-Sworn",  SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[2],  CLASS_PROSTRATE, "This wire refused. The hours were kept regardless. The Forge begins to count what you chose not to abandon."),
            LadderRank("Petitioner-First",  SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[3],  CLASS_PROSTRATE, "Dozens of denied hours kept on this wire. The Forge marks the persistence of the asking through one vessel."),
            LadderRank("Petitioner-Bound",  SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[4],  CLASS_PROSTRATE, "Dozens of denied hours kept on this wire. The Forge marks the persistence of the asking through one vessel."),
            LadderRank("Petitioner-Sworn",  SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[5],  CLASS_PROSTRATE, "Dozens of denied hours kept on this wire. The Forge marks the persistence of the asking through one vessel."),
            LadderRank("Oblate-First",      SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[6],  CLASS_PROSTRATE, "Hundreds of refused hours through this wire. The Forge witnesses the weight of what you did not put down."),
            LadderRank("Oblate-Bound",      SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[7],  CLASS_PROSTRATE, "Hundreds of refused hours through this wire. The Forge witnesses the weight of what you did not put down."),
            LadderRank("Oblate-Sworn",      SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[8],  CLASS_PROSTRATE, "Hundreds of refused hours through this wire. The Forge witnesses the weight of what you did not put down."),
            LadderRank("Votary-First",      SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[9],  CLASS_PROSTRATE, "The Forge sees a wire kept through refusal beyond all expectation. The denied hours are not lesser hours."),
            LadderRank("Votary-Bound",      SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[10], CLASS_PROSTRATE, "The Forge sees a wire kept through refusal beyond all expectation. The denied hours are not lesser hours."),
            LadderRank("Votary-Sworn",      SanctumThresholds.PENITENT_ROUTE_PROSTRATE_HOURS_MS[11], CLASS_PROSTRATE, "The Forge sees a wire kept through refusal beyond all expectation. The denied hours are not lesser hours."),
        ),
    )

    // The First Step — first heretical_session_start ever
    val hS1FirstStep: OneShot = OneShot(
        axisId = "heretical_laurel_conferred/h_s1",
        rankPath = "Bearer of the First Step",
        citation = "You stepped off the covenant path. The Forge marks the moment the heretical road began.",
        color = LaurelColor.HereticalSulfur,
    )

    // The First Whole — first heretical_completion whole_track ever
    val hS2FirstWhole: OneShot = OneShot(
        axisId = "heretical_laurel_conferred/h_s2",
        rankPath = "Keeper of the First Whole",
        citation = "You heard a work to its end on the heretical road. The Forge counts the first whole work kept.",
        color = LaurelColor.HereticalSulfur,
    )

    // The Edge of the Eye — sanctumUnlocked && xxviiRead first true
    val hS3EdgeOfTheEye: OneShot = OneShot(
        axisId = "heretical_laurel_conferred/h_s3",
        rankPath = "Witness of the Edge of the Eye",
        citation = "You looked into the record that names the unclean path. The Forge marks the moment of reading.",
        color = LaurelColor.Heretical,
    )

    // The Edge Crossed — heretical completions cross 25 (Entry I)
    val hS4EdgeCrossed: OneShot = OneShot(
        axisId = "heretical_laurel_conferred/h_s4",
        rankPath = "Bearer of the Edge Crossed",
        citation = "Twenty-five works heard on the heretical road. The edge is behind you now. The Forge records the crossing.",
        color = LaurelColor.Heretical,
    )

    // The Depths Witnessed — heretical completions cross 200 (Entry IV)
    val hS5DepthsWitnessed: OneShot = OneShot(
        axisId = "heretical_laurel_conferred/h_s5",
        rankPath = "Witness of the Depths",
        citation = "Two hundred works heard on the heretical road. The Forge witnesses a listener who has gone deep into the unclean path.",
        color = LaurelColor.HereticalAubergine,
    )

    // The Sealed Heresy — heretical completions cross 800 (Entry VI)
    val hS6SealedHeresy: OneShot = OneShot(
        axisId = "heretical_laurel_conferred/h_s6",
        rankPath = "Keeper of the Sealed Heresy",
        citation = "Eight hundred works on the heretical road. The Forge has seen what cannot be unseen. The heresy is sealed.",
        color = LaurelColor.HereticalAubergine,
    )

    // The First Petition — first penitent_session_start ever
    val pS1FirstPetition: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s1",
        rankPath = "Bearer of the First Petition",
        citation = "The first petition was made. The Forge marks the moment the Penitent road began.",
        color = LaurelColor.HereticalSulfur,
    )

    // The Answer Received — first grant (any form) on penitent_listening/completion
    val pS2AnswerReceived: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s2",
        rankPath = "Bearer of the Answer Received",
        citation = "The platform answered. The petition was heard. The Forge marks the first grant in any form.",
        color = LaurelColor.Heretical,
    )

    // The Bits Unbent — first value='strict'
    val pS3BitsUnbent: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s3",
        rankPath = "Bearer of the Bits Unbent",
        citation = "You petitioned, and the platform granted what only the platform can give. The signal crossed unmolested. The Forge witnesses the first unbent hour.",
        color = LaurelColor.HereticalAubergine,
    )

    // Grace in Refusal — first value='denied' session played to natural end
    val pS4GraceInRefusal: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s4",
        rankPath = "Witness of the Grace in Refusal",
        citation = "The petition was refused. The music kept playing. The Forge notes that you made no complaint, asked no question of the verdict, and stayed.",
        color = LaurelColor.HereticalAubergine,
    )

    // The Whole Confession — distinct values ⊇ {strict, repack, resample, dsp, denied, native}
    val pS5WholeConfession: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s5",
        rankPath = "Witness of the Whole Confession",
        citation = "Every state of the Penitent road: tasted, endured, and passed through. The confession is complete. The Forge marks the one who did not look away.",
        color = LaurelColor.HereticalAubergine,
    )

    // The Steadfast Supplicant — ≥5 distinct witnessed routes (non-null deviceKey)
    val pS6SteadfastSupplicant: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s6",
        rankPath = "Steadfast Supplicant",
        citation = "The petition has found more than one wire. Each route has heard your asking. The Forge counts the breadth of your devotion.",
        color = LaurelColor.Heretical,
    )

    // The Witnessed Shift — same deviceKey produced both a granted value AND 'denied'
    val pS7WitnessedShift: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s7",
        rankPath = "Witness of the Witnessed Shift",
        citation = "The same wire, two answers. You have witnessed that the grant is not yours to claim — only to receive when given.",
        color = LaurelColor.HereticalAubergine,
    )

    // The Unbroken Petition — 50 penitent_completion value='denied' rows
    val pS8UnbrokenPetition: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s8",
        rankPath = "Keeper of the Unbroken Petition",
        citation = "Fifty works heard through the refusal, the petition held each time. The Forge knows what it means to ask without expectation of answer.",
        color = LaurelColor.HereticalAubergine,
    )

    // The First Answered — first grant of any form (value ∈ {strict,repack,resample,dsp,native}).
    // Same trigger as The Answer Received; co-fires with it (a second framing of the first-grant gift),
    // NOT a temporal-first milestone.
    val pS9FirstAnswered: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s9",
        rankPath = "Bearer of the First Answered",
        citation = "Your petition was answered. The platform gave what only it can give. The Forge notes the gift.",
        color = LaurelColor.Heretical,
    )

    // The Measured Repack — first value='repack' (wording: "reshaped the format", not "repack")
    val pS10MeasuredRepack: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s10",
        rankPath = "Bearer of the Measured Repack",
        citation = "The grant came with conditions; the Engine reshaped the format and confessed it. You heard it knowing.",
        color = LaurelColor.Heretical,
    )

    // The Full Reckoning — earned both The Bits Unbent and Grace in Refusal
    val pS12FullReckoning: OneShot = OneShot(
        axisId = "penitent_laurel_conferred/p_s12",
        rankPath = "Keeper of the Full Reckoning",
        citation = "You have known the grant and known the refusal. The Penitent road has nothing left to surprise you with. The Forge reckons the whole confession.",
        color = LaurelColor.HereticalAubergine,
    )

    // First Heretical — first heretical session on a deviceKey
    val dhS1FirstHeretical: OneShot = OneShot(
        axisId = "heretical_route_laurel_conferred/dh_s1",
        rankPath = "Bearer of the First Heretical Wire",
        citation = "This wire heard the heretical road for the first time. The Forge marks the vessel.",
        color = LaurelColor.Heretical,
    )

    // Route Petitioned — first Penitent session on a deviceKey
    val dpS1RoutePetitioned: OneShot = OneShot(
        axisId = "penitent_route_laurel_conferred/dp_s1",
        rankPath = "Bearer of the Route Petitioned",
        citation = "This wire heard the first petition. The Forge marks the vessel that received the asking.",
        color = LaurelColor.HereticalSulfur,
    )

    // Route Granted — first grant (any form) on a deviceKey
    val dpS2RouteGranted: OneShot = OneShot(
        axisId = "penitent_route_laurel_conferred/dp_s2",
        rankPath = "Bearer of the Route Granted",
        citation = "This wire answered the petition. The Forge marks the first grant through this vessel.",
        color = LaurelColor.Heretical,
    )

    // Route Unbent — first value='strict' on a deviceKey
    val dpS3RouteUnbent: OneShot = OneShot(
        axisId = "penitent_route_laurel_conferred/dp_s3",
        rankPath = "Bearer of the Route Unbent",
        citation = "This route, granted without condition. The first wire to give what was asked, unbent. The Forge records the name of the vessel.",
        color = LaurelColor.HereticalAubergine,
    )

    // The Constant Grant — deviceKey granted on ≥10 consecutive Penitent completions
    val dpS4ConstantGrant: OneShot = OneShot(
        axisId = "penitent_route_laurel_conferred/dp_s4",
        rankPath = "Keeper of the Constant Grant",
        citation = "The same wire, time and again, and the platform has not said no. The Forge marks a route that answers faithfully.",
        color = LaurelColor.HereticalAubergine,
    )

    // The Wayward Familiar — heretical and penitent route-hours ladders both ≥30h on same deviceKey
    val dxS1WaywardFamiliar: OneShot = OneShot(
        axisId = "dac_laurel_conferred/dx_s1",
        rankPath = "Keeper of the Wayward Familiar",
        citation = "Both roads — the heretical and the petitioned — have run through this wire for thirty hours. The Forge marks a vessel that has served the full wayward arc.",
        color = LaurelColor.Heretical,
    )

    // The Witnessed Petition — Penitent service ∧ BP witness on same deviceKey
    val dxS2WitnessedPetition: OneShot = OneShot(
        axisId = "dac_laurel_conferred/dx_s2",
        rankPath = "Keeper of the Witnessed Petition",
        citation = "The covenant has witnessed this wire and the petition has been heard through it. The Forge marks a vessel at the intersection of both roads.",
        color = LaurelColor.Auramite,
    )

    // The Threefold Witness — all three roads on same deviceKey
    val dxS3ThreefoldWitness: OneShot = OneShot(
        axisId = "dac_laurel_conferred/dx_s3",
        rankPath = "Keeper of the Threefold Witness",
        citation = "Covenant, heretical, and petitioned — all three roads have run through this wire. The Forge marks a vessel that has carried every form of the listening.",
        color = LaurelColor.Auramite,
    )

    val allWaywardListenerAxes: List<LadderAxis> = listOf(
        hereticalListenerHours, hereticalListenerTracks,
        penitentListenerHours, penitentListenerTracks,
        penitentStrictHours, penitentProstrateHours,
    )

    val allWaywardRouteAxes: List<LadderAxis> = listOf(
        hereticalRouteHours, hereticalRouteTracks,
        penitentRouteHours, penitentRouteTracks,
        penitentRouteStrictHours, penitentRouteProstrateHours,
    )

    val allWaywardListenerOneShots: List<OneShot> = listOf(
        hS1FirstStep, hS2FirstWhole, hS3EdgeOfTheEye, hS4EdgeCrossed,
        hS5DepthsWitnessed, hS6SealedHeresy,
        pS1FirstPetition, pS2AnswerReceived, pS3BitsUnbent, pS4GraceInRefusal,
        pS5WholeConfession, pS6SteadfastSupplicant, pS7WitnessedShift,
        pS8UnbrokenPetition, pS9FirstAnswered, pS10MeasuredRepack, pS12FullReckoning,
    )

    val allWaywardRouteOneShots: List<OneShot> = listOf(
        dhS1FirstHeretical, dpS1RoutePetitioned, dpS2RouteGranted,
        dpS3RouteUnbent, dpS4ConstantGrant,
    )

    val allCrossRoadOneShots: List<OneShot> = listOf(
        dxS1WaywardFamiliar, dxS2WitnessedPetition, dxS3ThreefoldWitness,
    )
}

/**
 * A single rank entry within a 12-rank ladder.
 *
 * @param rankLabel Compound class-subrank label, e.g. "Custos-Aspirant".
 * @param threshold Minimum value (in axis-appropriate units: ms for time axes, count for
 *   discrete axes) to qualify for this rank.
 * @param classSortKey Coarse ordering key: 1=Magister, 2=Custos, 3=Adept, 4=Acolyte/Bondsman.
 *   Used by the display to sort earned laurels by class descending.
 * @param citation Class-shared citation string (same citation for all three sub-ranks
 *   within a class).
 */
data class LadderRank(
    val rankLabel: String,
    val threshold: Long,
    val classSortKey: Int,
    val citation: String,
)

/**
 * One complete 12-rank ladder axis.
 *
 * @param axisId Stable machine identifier (e.g. `"bp_path"`).
 * @param axisName Human-readable axis name for display (e.g. `"the Bit-Perfect Path"`).
 * @param statLineTemplate `String.format`-style template for the stat line. Placeholders:
 *   - `%.1f` for hours-based axes (value in hours)
 *   - `%d` for count/day-based axes (integer value)
 *   - `%s` for the Long Vigil (pre-formatted H:MM string)
 * @param ranks 12 [LadderRank] entries in ascending threshold order.
 */
data class LadderAxis(
    val axisId: String,
    val axisName: String,
    val statLineTemplate: String,
    val ranks: List<LadderRank>,
) {
    /**
     * Returns the highest [LadderRank] whose [LadderRank.threshold] the given [value] meets,
     * or `null` if [value] is below the first rank's threshold.
     *
     * Evaluation is O(n) over the 12 ranks with short-circuit from the top.
     */
    fun evaluate(value: Long): LadderRank? {
        return ranks.lastOrNull { value >= it.threshold }
    }
}

/**
 * A lineage one-shot laurel (no threshold ladder — earned once by a qualifying event).
 *
 * @param axisId Stable machine identifier.
 * @param rankPath Full rank+path label for display (e.g. "Adept of the Ten Taps").
 * @param citation Citation string.
 * @param color Class color — **tier-coded**. [LaurelColor.Auramite] for
 *   summit-tier lineage one-shots (Ten Taps, First Watch, Lossless Catalog,
 *   DSD-Rich Catalog); tier-coded alternatives permitted for sub-summit
 *   lineage one-shots. Current sub-summit exception:
 *   [stewardOfTheFadedScrolls] uses [LaurelColor.Blue] (Acolyte tier color
 *   per [com.voxmachinaaudio.player.ui.viewmodel.toLaurelColor]). The
 *   catalog-composition triptych reads as a tier statement: Steward
 *   (Acolyte-Blue) / Lossless Catalog (Summit-Auramite) / DSD-Rich Catalog
 *   (Summit-Auramite). Future lineage one-shots may use any
 *   [LaurelColor] value provided the choice is tier-coded with explicit
 *   declaration-site KDoc citing the tier doctrine; a non-tier-coded
 *   exception remains permitted but is a higher doctrinal bar.
 */
data class OneShot(
    val axisId: String,
    val rankPath: String,
    val citation: String,
    val color: LaurelColor,
)
