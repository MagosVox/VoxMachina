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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Rite of the Stated Room G4 (§18.3 fold 5): the ONE way a test builds a bare [DspChainManager] (Unsafe.allocateInstance, no constructor).
 *
 * Every write of the manager's two room inputs ([DspChainManager.loadedConvolverIr], [DspChainManager.activeConvolverProcessor]) goes
 * through a Kotlin setter that republishes [DspChainManager.roomIrFlow], which reads the leaf lock and sets the backing flow. A bare shell has
 * those fields null, and the republish would NPE, so the helper injects them BY FIELD NAME: [ROOM_IR_BACKING] (the mutable flow),
 * [ROOM_IR_PUBLIC] (its read-only view, which `roomIrFlow` returns) and [ROOM_IR_LOCK]. Production does not tolerate the missing fields
 * (the edge case is made unreachable, not handled); the helper is where the shells are made whole.
 *
 * Rite of the Held Room: the engine's intent ([DspChainManager.convolverConfiguration]) publishes [DspChainManager.roomIntentFlow] from its private
 * setter through the leaf lock [ROOM_INTENT_LOCK], so those three fields ([ROOM_INTENT_BACKING], [ROOM_INTENT_PUBLIC], [ROOM_INTENT_LOCK]) are
 * injected here too: the test seam [DspChainManager.setRoomIntentForTest] and the delta acts write through that setter.
 *
 * [DspChainManagerShellGuardTest] fails if the manager gains a non-null-initialised reference field that is neither injected here nor
 * declared there as deliberately left to each test.
 */
internal object DspChainManagerShell {
    const val ROOM_IR_BACKING = "_roomIrFlow"
    const val ROOM_IR_PUBLIC = "roomIrFlow"
    const val ROOM_IR_LOCK = "roomIrLock"
    const val ROOM_INTENT_BACKING = "_roomIntentFlow"
    const val ROOM_INTENT_PUBLIC = "roomIntentFlow"
    const val ROOM_INTENT_LOCK = "roomIntentLock"
    // Rite of the Founded Chain: the startup restore's failure record. The pending flag is a primitive boolean: a bare shell reads false (no restore pending).
    const val ROOM_RESTORE_FAILURE_BACKING = "_roomRestoreFailure"
    const val ROOM_RESTORE_FAILURE_PUBLIC = "roomRestoreFailure"

    /** Every field this helper injects, by name. The guard test reads this set. */
    val INJECTED: Set<String> = setOf(
        ROOM_IR_BACKING, ROOM_IR_PUBLIC, ROOM_IR_LOCK, ROOM_INTENT_BACKING, ROOM_INTENT_PUBLIC, ROOM_INTENT_LOCK,
        ROOM_RESTORE_FAILURE_BACKING, ROOM_RESTORE_FAILURE_PUBLIC,
    )

    private val unsafe: Unsafe by lazy {
        Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
    }

    private fun field(name: String): Field =
        DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }

    /** A bare [DspChainManager] with the room-IR publication fabric injected (flow starts at null, as in production). */
    fun allocate(): DspChainManager {
        val m = unsafe.allocateInstance(DspChainManager::class.java) as DspChainManager
        inject(m)
        return m
    }

    /** Injects the room-IR flow, its read-only view and its lock into [m] (an already-allocated bare manager). */
    fun inject(m: DspChainManager) {
        val backing = MutableStateFlow<ConvolverIr?>(null)
        put(m, ROOM_IR_BACKING, backing)
        put(m, ROOM_IR_PUBLIC, backing.asStateFlow())
        put(m, ROOM_IR_LOCK, Any())
        val intent = MutableStateFlow<ConvolverConfiguration?>(null)
        put(m, ROOM_INTENT_BACKING, intent)
        put(m, ROOM_INTENT_PUBLIC, intent.asStateFlow())
        put(m, ROOM_INTENT_LOCK, Any())
        val restoreFailure = MutableStateFlow<ConvolverIrLoader.LoadResult.Failure?>(null)
        put(m, ROOM_RESTORE_FAILURE_BACKING, restoreFailure)
        put(m, ROOM_RESTORE_FAILURE_PUBLIC, restoreFailure.asStateFlow())
    }

    private fun put(m: Any, name: String, v: Any?) {
        val f = field(name)
        require(!Modifier.isStatic(f.modifiers)) { "$name is static" }
        unsafe.putObject(m, unsafe.objectFieldOffset(f), v)
    }
}
