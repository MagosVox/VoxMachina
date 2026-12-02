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

package com.voxmachinaaudio.player.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Rite of the Awaited Load, G1 proof (§5, invariants I1-I3), for each of the twelve bridges of §1.
 *
 * Method: each bridge class is defined afresh in its own child-first [HookLoader], so every test sees
 * a never-loaded bridge with no reflection on its fields. `System.loadLibrary` called from a class of
 * that loader asks the loader's `findLibrary` first; the hook counts that call (one count = one load
 * attempt), signals that the load is in progress, and holds it there until the test releases it. The
 * real `ensureLoaded()` is driven by reflection; no native method is ever called.
 *
 * I1: thread A enters the load and is held; thread B then calls `ensureLoaded()`. B must not return
 * while A is held (on base B reads `loadAttempted == true, loaded == false` unlocked and returns false
 * at once). Then A is released and B must see A's outcome.
 * Success leg: the hook hands back a real loadable library (a per-test copy of the JDK's own `jaas`
 * library), so the load genuinely succeeds and B must see `true`. Failure leg: the hook returns null,
 * the JDK finds no such library and throws, and B must see `false` only after A has finished.
 * I2: after the load, a caller returns the same answer while the test holds the bridge's monitor
 * (so without the lock), with no second load attempt.
 * I3: after a failed load every later call returns false and the hook count stays 1.
 *
 * Fails on base: not run against base. The claim rests on two things: [BaseOrderCopy], which keeps only
 * the base ORDER of `ensureLoaded` (flag set before the load), and the `git show HEAD:` check that each
 * of the twelve base bridges has that order; [baseOrderIsRefusedMidLoad] proves the same harness catches it.
 *
 * Limits: the success leg loads a stand-in library, not the bridge's own (absent on the JVM); the copy
 * is taken from the running JDK (`bin/` on Windows, `lib/` elsewhere). The race is forced by holding
 * the load open, not by timing, so it is deterministic; it does not exercise the JMM visibility half
 * of I2 (`@Volatile`), which the structural pin below supplements.
 */
@RunWith(Parameterized::class)
class AwaitedLoadRaceTest(private val bridgeName: String) {

    companion object {
        private const val PKG = "com.voxmachinaaudio.player"

        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun bridges(): List<Array<Any>> = listOf(
            "audio.decode.FfmpegNativeBridge",
            "heretical.decode.FfmpegNativeBridge",
            "audio.decode.FlacNativeBridge",
            "heretical.decode.FlacNativeBridge",
            "audio.dsd.DstNativeBridge",
            "heretical.dsd.DstNativeBridge",
            "audio.wavpack.WavpackDsdNativeBridge",
            "heretical.wavpack.WavpackDsdNativeBridge",
            "audio.fingerprint.ChromaprintNativeBridge",
            "audio.tagworker.TaglibNativeBridge",
            "audio.tagworker.TagWorkerDebugCrashBridge",
            "data.enrichment.writeback.FfmpegPayloadWitnessBridge",
        ).map { arrayOf<Any>(it) }

        /** Every bounded wait; at most five per test (25 s), so each test stays within 30 s. */
        const val AWAIT_S = 5L

        /** A real library the JVM can load from any class loader: a fresh copy per test, since the JDK
         *  refuses one library file from a second class loader. */
        fun freshLoadableLibrary(): String {
            val home = File(System.getProperty("java.home"))
            val name = System.mapLibraryName("jaas")
            val source = listOf(File(home, "bin/$name"), File(home, "lib/$name")).firstOrNull { it.isFile }
                ?: error("no $name under $home to stand in for the bridge library")
            val copy = File.createTempFile("awaited_load_", "_$name")
            source.copyTo(copy, overwrite = true)
            copy.deleteOnExit()
            return copy.absolutePath
        }

        /** Holds A in the load, runs B, and returns what B saw (and whether B finished mid-load). */
        fun race(className: String, libPath: String?): RaceResult {
            val loader = HookLoader(AwaitedLoadRaceTest::class.java.classLoader!!, className, libPath)
            val cls = loader.loadClass(className)
            val instance = cls.getDeclaredField("INSTANCE").get(null)
            val ensure = cls.getDeclaredMethod("ensureLoaded").apply { isAccessible = true }
            fun call(): Boolean = ensure.invoke(instance) as Boolean

            val aResult = AtomicReference<Boolean?>(null)
            val bResult = AtomicReference<Boolean?>(null)
            val a = Thread { aResult.set(call()) }
            val b = Thread { bResult.set(call()) }
            try {
                a.start()
                assertTrue("A never reached the load", loader.inLoad.await(AWAIT_S, TimeUnit.SECONDS))
                b.start()
                // Hold the load open until B has either returned (refused: the base flaw) or is blocked
                // on the bridge's monitor waiting for the load (the cure). No fixed sleep.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_S)
                while (b.isAlive && b.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    Thread.sleep(1)
                }
                // The deadline path fails: a run that never saw B blocked on the monitor or returned
                // proves nothing either way, so it cannot pass.
                assertTrue(
                    "B was neither blocked on the bridge monitor nor returned within ${AWAIT_S}s (state ${b.state})",
                    !b.isAlive || b.state == Thread.State.BLOCKED,
                )
                val bDoneMidLoad = !b.isAlive
                val bSawMidLoad = bResult.get()
                loader.release.countDown()
                a.join(TimeUnit.SECONDS.toMillis(AWAIT_S))
                b.join(TimeUnit.SECONDS.toMillis(AWAIT_S))
                assertFalse("A did not finish", a.isAlive)
                assertFalse("B did not finish", b.isAlive)
                return RaceResult(loader, instance, ::call, aResult.get(), bResult.get(), bDoneMidLoad, bSawMidLoad)
            } finally {
                loader.release.countDown()
            }
        }
    }

    class RaceResult(
        val loader: HookLoader,
        val instance: Any,
        val call: () -> Boolean,
        val a: Boolean?,
        val b: Boolean?,
        val bDoneMidLoad: Boolean,
        val bSawMidLoad: Boolean?,
    )

    private val fqcn = "$PKG.$bridgeName"

    @Test
    fun secondCallerWaitsForASuccessfulLoadAndSeesTrue() {
        val r = race(fqcn, freshLoadableLibrary())
        assertFalse("I1: B returned ${r.bSawMidLoad} while the load was in progress", r.bDoneMidLoad)
        assertEquals("A's load succeeded", true, r.a)
        assertEquals("I1: B saw the finished load", true, r.b)
        assertEquals("one load attempt", 1, r.loader.calls.get())
        // I2: once loaded, the answer comes without the lock and without a second attempt.
        val viaFastPath = AtomicReference<Boolean?>(null)
        synchronized(r.instance) {
            val t = Thread { viaFastPath.set(r.call()) }
            t.start()
            t.join(TimeUnit.SECONDS.toMillis(AWAIT_S))
            assertFalse("I2: a caller needed the lock after the load", t.isAlive)
        }
        assertEquals(true, viaFastPath.get())
        assertEquals("I2: no second load attempt", 1, r.loader.calls.get())
    }

    @Test
    fun failedLoadIsAwaitedThenRefusedForeverWithOneAttempt() {
        val r = race(fqcn, null)
        assertFalse("I1: B returned ${r.bSawMidLoad} while the load was in progress", r.bDoneMidLoad)
        assertEquals(false, r.a)
        assertEquals(false, r.b)
        repeat(5) { assertFalse("I3: a later call after the failed load", r.call()) }
        val later = AtomicReference<Boolean?>(null)
        Thread { later.set(r.call()) }.apply { start(); join(TimeUnit.SECONDS.toMillis(AWAIT_S)) }
        assertEquals("I3: another thread after the failed load", false, later.get())
        assertEquals("I3: the failed load was attempted once", 1, r.loader.calls.get())
    }

    /** Structural supplement (never the proof): in ensureLoaded the flag is set after the load, and it
     *  is @Volatile so the unlocked read that sees it true also sees `loaded`. */
    @Test
    fun sourceSetsFlagAfterLoadAndFlagIsVolatile() {
        val root = listOf(File("app/src/main/java"), File("src/main/java")).first { it.isDirectory }
        val src = File(root, fqcn.replace('.', '/') + ".kt").readText()
        assertTrue("loadAttempted must be @Volatile", Regex("""@Volatile\s+private var loadAttempted\b""").containsMatchIn(src))
        val body = src.substringAfter("private fun ensureLoaded(): Boolean {")
        val set = body.indexOf("loadAttempted = true")
        val load = body.indexOf("System.loadLibrary(LIB_NAME)")
        val ret = body.indexOf("return loaded", startIndex = maxOf(load, 0))
        assertTrue("one flag write", set >= 0 && src.indexOf("loadAttempted = true") == src.lastIndexOf("loadAttempted = true"))
        assertTrue("flag set after the load and before the locked return", load in 0 until set && set < ret)
    }
}

/** Main's base ORDER only (flag set BEFORE the load), as `git show HEAD:` shows it in the twelve bridges.
 *  Not verbatim: it drops the bridges' `@Volatile`, their `Log.e` and their `loadErrorMessage`. */
object BaseOrderCopy {
    private const val LIB_NAME = "awaited_load_base_order_copy"
    private var loadAttempted = false
    private var loaded = false

    private fun ensureLoaded(): Boolean {
        if (loadAttempted) return loaded
        synchronized(this) {
            if (loadAttempted) return loaded
            loadAttempted = true
            loaded = runCatching {
                System.loadLibrary(LIB_NAME)
                true
            }.getOrElse { false }
            return loaded
        }
    }
}

/** Control: the same harness catches the base order, so the twelve parameterized tests fail on base. */
class AwaitedLoadBaseOrderControlTest {
    @Test
    fun baseOrderIsRefusedMidLoad() {
        val r = AwaitedLoadRaceTest.race(BaseOrderCopy::class.java.name, AwaitedLoadRaceTest.freshLoadableLibrary())
        assertTrue("base: B returns while the load is in progress", r.bDoneMidLoad)
        assertEquals("base: B is refused although the load then succeeds", false, r.bSawMidLoad)
        assertEquals(true, r.a)
    }
}

/** Child-first for one class (and its nested classes); `findLibrary` is the held, counted load. */
class HookLoader(
    private val parentLoader: ClassLoader,
    private val target: String,
    private val libPath: String?,
) : ClassLoader(parentLoader) {
    val calls = AtomicInteger(0)
    val inLoad = CountDownLatch(1)
    val release = CountDownLatch(1)

    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (name != target && !name.startsWith("$target$")) return super.loadClass(name, resolve)
        synchronized(this) {
            findLoadedClass(name)?.let { return it }
            val bytes = parentLoader.getResourceAsStream(name.replace('.', '/') + ".class")!!.use { it.readBytes() }
            return defineClass(name, bytes, 0, bytes.size)
        }
    }

    override fun findLibrary(libname: String): String? {
        calls.incrementAndGet()
        inLoad.countDown()
        release.await(AwaitedLoadRaceTest.AWAIT_S, TimeUnit.SECONDS)
        return libPath
    }
}
