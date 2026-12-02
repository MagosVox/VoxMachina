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

package com.voxmachinaaudio.player.engine

import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.engine.gain.GainController
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import com.voxmachinaaudio.player.engine.gain.RgSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Path-level composition proof for [PlaybackEngine.prefetchAndSeedLoudnessGain]
 * — scenario (c): a genuine DAO throw falls through WITHOUT seeding and
 * WITHOUT crashing. Rite of the Unbidden Level Gate 4 Veritas [P0] cure
 * (composition proof) + [P2] cure (structural DAO-throw safety — see
 * [PlaybackEngine.prefetchAndSeedLoudnessGain]'s own KDoc for the `try`/`catch`
 * this proves). `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §7/§8/§13 G4.
 *
 * **Remediation Wave 2 [P1] cure (item 4) — resolver injection.** The DAO
 * read + `GainSourceCascade.select` call this test exercises now live behind
 * [PlaybackEngine.loudnessSelectionResolver] (assigned in production by
 * `PlaybackService`, injected here directly) rather than a hardcoded
 * `AppDatabase.getInstance` call inside `prefetchAndSeedLoudnessGain` itself
 * — see that property's own KDoc for the engine→data cycle this closes. The
 * resolver assigned in [allocateEngine] below mirrors `PlaybackService`'s
 * production closure EXACTLY (same try/catch, returning `null` from the
 * resolver on a genuinely caught exception — NEVER folding it into a
 * `Selection`), so this test still forces a genuine DAO throw from the real
 * Room layer and still observes the SAME contract: no seed at all, no
 * crash. The throw now happens inside the resolver's own body rather than
 * inline in the engine method, but the observable behavior is
 * byte-for-byte identical.
 *
 * **No `@Before`/`@After` AppDatabase lifecycle** (deliberate, unlike the
 * sibling scenario classes) — this test needs [AppDatabase.getInstance] to
 * genuinely THROW when the injected resolver's DAO read runs, which
 * a closed/torn-down singleton naturally provides; it constructs and closes
 * its own throwaway instance inline rather than sharing the class-level
 * `@Before`/`@After` shape the other scenario classes use, avoiding any
 * ambiguity about which lifecycle hook the deliberately-broken state belongs to.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackEnginePrefetchLoudnessGainDaoThrowTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private fun setField(engine: PlaybackEngine, name: String, value: Any?) {
        val f = PlaybackEngine::class.java.getDeclaredField(name)
        f.isAccessible = true
        f.set(engine, value)
    }

    private fun invokePrefetch(engine: PlaybackEngine, songId: Long) {
        val m = PlaybackEngine::class.java.getDeclaredMethod("prefetchAndSeedLoudnessGain", Long::class.java)
        m.isAccessible = true
        m.invoke(engine, songId)
    }

    /**
     * Mirrors `PlaybackService`'s production `engine.loudnessSelectionResolver`
     * closure exactly — DAO read via [AppDatabase]; a genuinely thrown
     * exception returns `null` from the resolver itself (never folded into
     * a `Selection` — see [PlaybackEngine.loudnessSelectionResolver]'s own
     * KDoc for why "resolver threw" and "resolver read an unmeasured row"
     * must stay distinguishable at this layer, even though both eventually
     * degenerate to "no wrong gain" one level up).
     */
    private fun productionShapedResolver(): suspend (Long, com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags?) -> com.voxmachinaaudio.player.data.loudness.GainSourceCascade.Selection? =
        resolver@{ songId, tags ->
            val stored = try {
                AppDatabase.getInstance(RuntimeEnvironment.getApplication())
                    .loudnessMeasurementDao()
                    .findBySongId(songId)
            } catch (e: Exception) {
                return@resolver null
            }
            com.voxmachinaaudio.player.data.loudness.GainSourceCascade.select(
                measuredLufs = stored?.integratedLufs,
                measuredTruePeakDbtp = stored?.truePeakDbtp,
                sessionTags = tags,
            )
        }

    private fun allocateEngine(onGainChanged: (Float, Float) -> Unit): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        installUsbRange(engine)
        installTemperedPublisher(engine)
        // Rite of the Returned Level: selecting the sink and the source now pushes the derived factor, so the rig's own set-up
        // writes are muted; the probe counts only the events the test drives.
        var rigArmed = false
        val gc = GainController(dvcEnabled = { true }, onGainChanged = { l, r -> if (rigArmed) onGainChanged(l, r) })
        gc.setRgSink(RgSink.DIGITAL)
        gc.setNormalizationSource(NormalizationSource.LOUDNESS)
        rigArmed = true
        setField(engine, "gainController", gc)
        setField(engine, "appContext", RuntimeEnvironment.getApplication())
        setField(engine, "scope", CoroutineScope(SupervisorJob() + Dispatchers.Default))
        setField(engine, "cachedReplayGainTags", null)
        setField(engine, "loudnessSelectionResolver", productionShapedResolver())
        // Unsafe.allocateInstance bypasses property initializers — drainSwapLoudnessCache's
        // own initializer never runs, so it must be set explicitly (mirrors every other
        // field this helper already sets for the identical reason). prefetchAndSeedLoudnessGain
        // unconditionally consumes this cache (Veritas Wave 1 fixup round 2 [P1] — invalidates
        // any outstanding drain-swap prepare for the same songId), so a real, empty instance
        // is required even though this suite never exercises the drain-swap path itself.
        setField(engine, "drainSwapLoudnessCache", com.voxmachinaaudio.player.engine.gain.DrainSwapLoudnessPendingCache())
        return engine
    }

    @Test
    fun `a DAO throw falls through without seeding and without crashing the process`() {
        // Force a genuine thrown exception from the real DAO layer: obtain
        // the singleton, close its underlying connection, and reset the
        // static reference so the NEXT AppDatabase.getInstance call inside
        // the injected resolver builds a database, but the closed
        // connection this test already broke propagates a real
        // IllegalStateException on first use — the same class of failure
        // `Illegal connection pointer` surfaces on a closed Room instance.
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        val db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        db.close()
        // Deliberately do NOT call AppDatabase.resetForTest() here — the
        // static `instance` field still references the now-CLOSED database,
        // so the next getInstance() call inside the resolver returns the
        // same closed instance, and its DAO call throws for real.

        var gainChangedCalls = 0
        val engine = allocateEngine(onGainChanged = { _, _ -> gainChangedCalls++ })

        // Must not throw out of this call — the DAO exception is caught
        // inside the resolver's own body (returns null from the resolver),
        // never propagated to the caller thread.
        invokePrefetch(engine, 99L)

        // Bounded wait for the launch to settle (fail fast on the closed
        // connection) rather than a race-prone zero-wait assertion.
        Thread.sleep(500)

        assertEquals(
            "a DAO throw must never call onGainChanged — no partial seed. The resolver " +
                "returns null on a genuinely caught exception (never folded into a " +
                "Selection), and prefetchAndSeedLoudnessGain's own `?: return@launch` " +
                "skips seeding entirely on that null — exactly the pre-injection " +
                "no-seed-on-failure behavior.",
            0,
            gainChangedCalls,
        )

        // Clean up the static singleton so it does not leak a closed
        // instance to any OTHER Robolectric test class sharing this JVM fork.
        AppDatabase.resetForTest()
    }
}
