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

package com.voxmachinaaudio.player.ui.verse

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.Lyrics
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxOrientation

/**
 * The debug-only preview harness: the **moving** venue for the verse band (judged on motion, not on stills).
 *
 * It composes the **real** `NowPlayingScreen` in the real `MainActivity` shell (real ambient,
 * real `Scaffold`, real `AnimatedContent`) and hands it a fixture [VerseFeed]: a fixture clock
 * drives `positionMs` (play, pause, scrub, jump), a selector picks the adversarial fixture, a
 * zone-cell selector frames the screen at one of the six measured cells (when the screen is big
 * enough to hold it), a substrate selector stands in for a light or busy cover, and the carrier
 * state, source count, scrim plateau and reduce-motion are switchable. A floating
 * "Verse harness" pill at the top opens the panel.
 *
 * **No production reachability of the harness.** [VerseHarnessFrame] composes its harness only
 * when [VerseDebugConfig.HARNESS] is true (always false in release; false by default in debug).
 * When false it just calls its content with `verse = null`, on which the standalone
 * `NowPlayingScreen` builds its own production feed; the verse itself is live either way. The
 * collapsed transport zone is pixel-identical OFF the verse (the collapsed-zone baseline rows), not
 * the screen byte-identical to a pre-harness self.
 *
 * What it does NOT do: it reads and writes no setting, touches no playback, and the substrate
 * stand-ins are flat or striped colour, not the app's own ambient styles: pick a blurred-art or
 * AGSL style in the screen's own overflow menu (the three-dot control, top right).
 *
 * **Known harness artefacts** (documented, not cured: they live in the harness alone and reach no
 * release):
 * - The Busy substrate stand-in overshoots its cell by about 10px.
 * - Collapsing hides the navigation bar, so the ambient extends to the full height while the
 *   readout still quotes the pre-collapse figure.
 * - The panel's readout gains a line when a verse composes, shifting the rows beneath it by about 28px.
 */
@Composable
internal fun VerseHarnessFrame(content: @Composable (VerseFeed?) -> Unit) {
    if (!VerseDebugConfig.HARNESS) {
        content(null)
        return
    }
    val harness = remember { VerseHarnessState() }
    ClockEffect(harness)
    CompositionLocalProvider(LocalVerseHarnessOptions provides harness) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val cell = harness.cell
            val fits = cell != HarnessCell.AUTO &&
                cell.widthDp <= maxWidth.value && cell.canvasHeightDp <= maxHeight.value
            if (fits) {
                CompositionLocalProvider(
                    LocalVoxDimensions provides VoxDimensions.from(cell.widthDp, cell.windowHeightDp, cell.orientation),
                ) {
                    Box(Modifier.size(cell.widthDp.dp, cell.canvasHeightDp.dp).align(Alignment.BottomCenter)) {
                        content(harness)
                    }
                }
            } else {
                Box(Modifier.fillMaxSize()) { content(harness) }
            }
            HarnessPanel(harness, cellFits = fits || cell == HarnessCell.AUTO, canvasW = maxWidth.value, canvasH = maxHeight.value, Modifier.align(Alignment.TopCenter))
        }
    }
}

/** The six measured zone cells plus "this screen as it is". */
internal enum class HarnessCell(
    val label: String,
    val widthDp: Int,
    val windowHeightDp: Int,
    val chromeDp: Int,
    val orientation: VoxOrientation,
) {
    AUTO("This screen", 0, 0, 0, VoxOrientation.Portrait),
    COMPACT_SHORT("Compact-Short 320x600", 320, 600, 153, VoxOrientation.Portrait),
    COMPACT("Compact 320x720", 320, 720, 153, VoxOrientation.Portrait),
    REGULAR("Regular 390x844", 390, 844, 153, VoxOrientation.Portrait),
    LARGE("Large 430x932", 430, 932, 153, VoxOrientation.Portrait),
    TABLET_1024("Tablet 1024x600", 1024, 600, 161, VoxOrientation.Landscape),
    TABLET_1280("Tablet 1280x800", 1280, 800, 161, VoxOrientation.Landscape),
    ;

    /** The post-chrome canvas `NowPlayingScreen` is given in production (insets are consumed upstream). */
    val canvasHeightDp: Int get() = windowHeightDp - chromeDp
}

/**
 * The scrim presets of the harness: the long eased ramps (36dp both ways), and one
 * comparison so the plateau can be confirmed by name. [PICK] is what production reads
 * ([VerseTuning.SCRIM_PLATEAU_ALPHA], 0.58, 4.68:1 for the synced current line and every
 * unsynced line over white); [PICK_LIGHT] is the same ramps at the plateau 0.52 (3.78:1,
 * below the 4.5:1 line). Read behind [VerseDebugConfig.HARNESS] only: production never
 * sets one and never asks.
 */
internal enum class VerseScrimPreset { PICK, PICK_LIGHT }

/**
 * The control-glyph sizes of the harness. [PICK] is what production reads (verse control
 * 20dp, swap glyph 18dp, source names 10sp, [VerseTuning]); [PRIOR] is the earlier
 * 24 / 24 / 11sp, kept for the side-by-side only. Read behind [VerseDebugConfig.HARNESS]
 * only: production never sets one and never asks.
 */
internal enum class VerseGlyphScale { PICK, PRIOR }

/**
 * The harness's eye-only comparison figures, kept out of [VerseTuning] so that
 * object holds production figures only. Every read of these sits behind
 * [VerseDebugConfig.HARNESS], whose `BuildConfig.DEBUG && false` a release build folds to
 * `false`, so the shrinker drops them with the branch: a release carries nothing of the harness's
 * comparisons. Never a candidate for production.
 */
internal object VerseHarnessComparisons {
    /**
     * [VerseScrimPreset.PICK_LIGHT]: the 0.52 plateau of the long preset. Over a
     * white substrate it gives a backdrop channel of 125 and about 3.78:1 for the lyric text,
     * below the 4.5:1 floor: shown so the lawful 0.58 can be confirmed against it by name.
     */
    const val PICK_LIGHT_PLATEAU_ALPHA: Float = 0.52f

    /** [VerseGlyphScale.PRIOR]: the earlier verse glyph (24dp). */
    const val PRIOR_TOGGLE_GLYPH_DP: Float = 24f

    /** [VerseGlyphScale.PRIOR]: the earlier swap glyph (24dp). */
    const val PRIOR_SWAP_GLYPH_DP: Float = 24f

    /** [VerseGlyphScale.PRIOR]: the earlier source-name size (`labelSmall`, 11sp). */
    const val PRIOR_SWAP_NAME_SP: Float = 11f
}

/**
 * The harness's [VerseFeed] and [VerseHarnessOptions]: every property is snapshot state, so the
 * host and leaf recompose on change. Its jump step is its own: nothing else reads it.
 */
internal class VerseHarnessState : VerseFeed, VerseHarnessOptions {
    var fixtureIndex by mutableIntStateOf(0)
    var trackSerial by mutableIntStateOf(0)
    var twoSources by mutableStateOf(true)
    var cell by mutableStateOf(HarnessCell.AUTO)
    var playing by mutableStateOf(false)
    var geometry by mutableStateOf<VerseGeometry?>(null)

    /** The leaf's machine, for the phase and countdown readout; null while no leaf is composed. */
    var machine by mutableStateOf<VerseMachine?>(null)
        private set

    private var carrierState by mutableStateOf(VerseCarrierState.Present)
    private var shownState by mutableStateOf(false)
    private var altShownState by mutableStateOf(false)
    private var positionState by mutableLongStateOf(0L)
    private var seekState by mutableIntStateOf(0)
    private var reduceMotionForced by mutableStateOf(false)
    private var substrateState by mutableStateOf(VerseSubstrate.AMBIENT)
    private var scrimPresetState by mutableStateOf<VerseScrimPreset?>(VerseScrimPreset.PICK)
    private var glyphScaleState by mutableStateOf<VerseGlyphScale?>(VerseGlyphScale.PICK)

    val fixture: VerseFixtures.Fixture get() = VerseFixtures.ALL[fixtureIndex]

    private val fixtureRead: LyricRead
        get() = fixture.read.let { if (twoSources) it else it.copy(alternate = null, alternateCarrier = null) }

    override val trackKey: String get() = "fixture:${fixture.id}:$trackSerial"
    override var carrier: VerseCarrierState
        get() = carrierState
        set(value) { carrierState = value }
    override val read: LyricRead? get() = if (carrierState == VerseCarrierState.Present) fixtureRead else null
    override val isVerseShown: Boolean get() = shownState
    override val lyricAltShown: Boolean get() = altShownState
    override val positionMs: Long get() = positionState
    override val seekReleaseCount: Int get() = seekState
    override val reduceMotionOverride: Boolean? get() = if (reduceMotionForced) true else null
    override var substrate: VerseSubstrate
        get() = substrateState
        set(value) { substrateState = value }

    override var scrimPreset: VerseScrimPreset?
        get() = scrimPresetState
        set(value) { scrimPresetState = value }

    override var glyphScale: VerseGlyphScale?
        get() = glyphScaleState
        set(value) { glyphScaleState = value }

    /** Harness only: the forced legibility floor in rows (null = the real table, 3 / 3). */
    override var minRowsOverride: Int? by mutableStateOf(null)

    /** Test-only: the host row flips it to capture the band with and without the edge fade. */
    override var edgeFadeOff: Boolean by mutableStateOf(false)

    var reduceMotion: Boolean
        get() = reduceMotionForced
        set(value) { reduceMotionForced = value }

    override fun onToggleVerse() { shownState = !shownState }
    override fun onToggleAlt() { altShownState = !altShownState }
    override fun onGeometry(geometry: VerseGeometry) { if (this.geometry != geometry) this.geometry = geometry }
    override fun onMachine(machine: VerseMachine?) { this.machine = machine }

    /** A new track: the swap choice clears, the clock restarts, the sticky verse stays. */
    fun nextTrack() {
        trackSerial++
        altShownState = false
        positionState = 0L
    }

    fun selectFixture(index: Int) {
        fixtureIndex = index
        nextTrack()
    }

    fun scrub(positionMs: Long) { positionState = positionMs.coerceIn(0L, fixture.durationMs) }

    /** A seek released (a scrub let go, or a jump): the machine's `SeekReleased`. */
    fun releaseSeek() { seekState++ }

    fun jump(deltaMs: Long) {
        scrub(positionState + deltaMs)
        releaseSeek()
    }

    fun park() {
        scrub(fixture.parkedPositionMs)
        releaseSeek()
    }

    fun advance(deltaMs: Long) {
        val next = positionState + deltaMs
        if (next >= fixture.durationMs) {
            positionState = 0L
            releaseSeek()
        } else {
            positionState = next
        }
    }
}

@Composable
private fun ClockEffect(harness: VerseHarnessState) {
    LaunchedEffect(harness.playing) {
        if (!harness.playing) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            harness.advance((now - last) / 1_000_000L)
            last = now
        }
    }
}

@Composable
private fun HarnessPanel(
    h: VerseHarnessState,
    cellFits: Boolean,
    canvasW: Float,
    canvasH: Float,
    modifier: Modifier,
) {
    var open by remember { mutableStateOf(false) }
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        TextButton(
            onClick = { open = !open },
            modifier = Modifier.background(Color(0xCC101010)),
        ) { Text(if (open) "Verse harness  -" else "Verse harness  +", color = WarmWhiteAccent, fontSize = 12.sp) }
        if (open) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = (canvasH * 0.55f).dp)
                    .background(Color(0xEE101010))
                    .verticalScroll(rememberScrollState())
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Readout(h, cellFits, canvasW, canvasH)

                Label("Clock  ${h.positionMs / 1000}s of ${h.fixture.durationMs / 1000}s")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { h.playing = !h.playing }) { Text(if (h.playing) "Pause" else "Play") }
                    Button(onClick = { h.jump(-HARNESS_JUMP_MS) }) { Text("-10s") }
                    Button(onClick = { h.jump(HARNESS_JUMP_MS) }) { Text("+10s") }
                    Button(onClick = { h.park() }) { Text("Park mid-song") }
                    Button(onClick = { h.nextTrack() }) { Text("Next track") }
                }
                Slider(
                    value = h.positionMs.toFloat(),
                    onValueChange = { h.scrub(it.toLong()) },
                    onValueChangeFinished = { h.releaseSeek() },
                    valueRange = 0f..h.fixture.durationMs.toFloat(),
                )

                Label("Fixture")
                ChipRow(VerseFixtures.ALL.map { it.label }, h.fixtureIndex) { h.selectFixture(it) }
                Label("Zone cell (frames the real screen when this screen can hold it)")
                ChipRow(HarnessCell.entries.map { it.label }, h.cell.ordinal) { h.cell = HarnessCell.entries[it] }
                Label("Substrate (the app's own ambient styles: use the screen's overflow menu)")
                ChipRow(
                    listOf("Ambient (real)", "Near-white", "Saturated yellow", "Busy"),
                    h.substrate.ordinal,
                ) { h.substrate = VerseSubstrate.entries[it] }
                Label("Scrim (PICK = what production reads, eased 36/36 at 0.58; PICK_LIGHT = the same ramps at 0.52, which fails 4.5:1 on a white cover)")
                ChipRow(VerseScrimPreset.entries.map { it.name }, h.scrimPreset?.ordinal ?: -1) { h.scrimPreset = VerseScrimPreset.entries[it] }
                Label("Glyph size (PICK = what production reads: verse control 20dp, swap 18dp, names 10sp; PRIOR = iteration 2, 24 / 24 / 11sp)")
                ChipRow(VerseGlyphScale.entries.map { it.name }, h.glyphScale?.ordinal ?: -1) { h.glyphScale = VerseGlyphScale.entries[it] }
                Label("Carrier state")
                ChipRow(VerseCarrierState.entries.map { it.name }, h.carrier.ordinal) { h.carrier = VerseCarrierState.entries[it] }
                Label("Sources")
                ChipRow(listOf("One", "Two"), if (h.twoSources) 1 else 0) { h.twoSources = it == 1 }
                Label("Floor (harness only: forces the legibility floor so the withheld path can be seen; the real floor is 3 rows)")
                ChipRow(FLOOR_LABELS, FLOOR_VALUES.indexOf(h.minRowsOverride)) { h.minRowsOverride = FLOOR_VALUES[it] }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Switch(checked = h.reduceMotion, onCheckedChange = { h.reduceMotion = it })
                    Label("Reduce motion (forced on; every glide becomes an instant scroll)")
                }
                Label("Collapse the controls with the top chevron; the verse control then appears in the trailing gutter of the vacated zone.")
            }
        }
    }
}

private val FLOOR_LABELS = listOf("Table (3)", "4 rows", "5 rows", "6 rows")
private val FLOOR_VALUES = listOf<Int?>(null, 4, 5, 6)

/** The fixture clock's jump step. */
private const val HARNESS_JUMP_MS = 10_000L

@Composable
private fun Label(text: String) {
    Text(text, color = SoftWhite, fontSize = 12.sp)
}

@Composable
private fun ChipRow(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEachIndexed { i, label ->
            FilterChip(selected = i == selected, onClick = { onSelect(i) }, label = { Text(label, fontSize = 12.sp) })
        }
    }
}

@Composable
private fun Readout(h: VerseHarnessState, cellFits: Boolean, canvasW: Float, canvasH: Float) {
    val g = h.geometry
    val lyrics: Lyrics? = h.read?.primary
    val kind = when (lyrics) {
        is Lyrics.Synced -> "SYNCED"
        is Lyrics.Unsynced -> "UNSYNCED"
        null -> "no text"
    }
    val line1 = if (g == null) "Zone: collapse the controls to measure it."
    else "Zone ${"%.1f".format(g.zoneHeightDp)}dp x ${"%.0f".format(g.hostWidthDp)}dp, text ${"%.0f".format(g.textWidthDp)}dp, " +
        "pitch ${"%.1f".format(g.pitchDp)}dp, ${g.rows} rows -> " + (if (g.subLegible) "SUB-LEGIBLE: withheld" else "composes ($kind)") +
        (h.minRowsOverride?.let { " [floor forced to $it rows]" } ?: "")
    val line2 = "Canvas ${"%.0f".format(canvasW)} x ${"%.0f".format(canvasH)}dp" +
        (if (h.cell != HarnessCell.AUTO && !cellFits) "  -  cell ${h.cell.label} does NOT fit this screen; showing as-is" else "")
    Text(line1, color = WarmWhiteAccent, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    Text(line2, color = SoftWhite.copy(alpha = 0.7f), fontSize = 11.sp)
    if (g != null) {
        // Visual lines the band holds at this cell (a fraction: the row count is its floor) and the declared typography.
        Text(
            "Holds ${"%.1f".format(g.zoneHeightDp / g.pitchDp)} visual lines (${g.rows} whole rows); " +
                "type ${"%.0f".format(g.fontSizeSp)}sp / pitch ${"%.1f".format(g.pitchDp)}dp, " +
                "active ${weightName(VerseTuning.ACTIVE_WEIGHT)}, rest ${weightName(VerseTuning.REST_WEIGHT)}",
            color = SoftWhite.copy(alpha = 0.7f),
            fontSize = 11.sp,
        )
    }
    MachineReadout(h.machine)
}

private fun weightName(w: FontWeight): String = when (w) {
    FontWeight.Medium -> "Medium"
    FontWeight.SemiBold -> "SemiBold"
    FontWeight.Normal -> "Normal"
    FontWeight.Bold -> "Bold"
    else -> "w${w.weight}"
}

/** The machine's phase and the dwell / ceiling countdowns (a frame-ticked clock while the panel is open). */
@Composable
private fun MachineReadout(machine: VerseMachine?) {
    if (machine == null) {
        Text("Machine: no verse is composed.", color = SoftWhite.copy(alpha = 0.7f), fontSize = 11.sp)
        return
    }
    val now: State<Long> = produceNow(machine)
    fun left(deadline: Long): String =
        if (deadline == VerseMachine.NO_DEADLINE) "-" else "${"%.1f".format(maxOf(0L, deadline - now.value) / 1000f)}s"
    Text(
        "Machine ${machine.state.phase}  dwell ${left(machine.dwellDeadlineMs)}  ceiling ${left(machine.ceilingDeadlineMs)}  " +
            "(start values ${VerseTuning.DWELL_MS / 1000}s / ${VerseTuning.CEILING_MS / 1000}s)",
        color = SoftWhite.copy(alpha = 0.7f),
        fontSize = 11.sp,
    )
}

@Composable
private fun produceNow(machine: VerseMachine): State<Long> {
    val now = remember(machine) { mutableLongStateOf(machine.nowMs()) }
    LaunchedEffect(machine) {
        while (true) {
            withFrameNanos { }
            now.longValue = machine.nowMs()
        }
    }
    return now
}
