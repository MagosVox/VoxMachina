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

package com.voxmachinaaudio.player.data

import androidx.work.impl.WorkManagerImpl

/**
 * Test-side teardown for a WorkManager that a test started with `WorkManager.initialize(context, ...)`.
 * WorkManager has no public reset seam, so a started instance would stay registered, with its database open, after
 * the Robolectric environment of the class that started it is gone, and would leak into later classes in the same JVM.
 * Call [tearDown] at the END of `@After` (in a `finally` around the test's own cancels). It is a no-op when WorkManager
 * was never initialised, and safe to call more than once.
 *
 * Verified against androidx.work 2.11.2 (signatures checked with javap: public static `setDelegate(WorkManagerImpl)`,
 * public `closeDatabase()`, private static `sDefaultInstance`). A different work-runtime version needs re-checking.
 *
 * Three steps, each needed:
 *  1. `closeDatabase()` cancels WorkManager's coroutine scope and closes its `WorkDatabase`. Without it the
 *     database stays open after its environment is gone, and a late invalidation-tracker refresh on a `WM.task`
 *     thread throws "Illegal connection pointer" in a later class, where it fails an unrelated test. It does not
 *     stop WorkManager's `WM.task` executor threads; they stay alive, idle.
 *  2. `setDelegate(null)` clears the delegate instance.
 *  3. Nulling the private static `sDefaultInstance` by reflection. Without it `WorkManagerImpl.initialize` finds
 *     the old, closed instance still set and silently rebinds to it instead of building a fresh one.
 *
 * After this, `WorkManager.getInstance(context)` throws `IllegalStateException` (not initialised), so each test
 * class's `@Before` guard initialises WorkManager afresh for the next test.
 */
object WorkManagerTeardown {
    fun tearDown() {
        if (WorkManagerImpl.isInitialized()) {
            WorkManagerImpl.getInstance()?.closeDatabase()
        }
        WorkManagerImpl.setDelegate(null)
        WorkManagerImpl::class.java.getDeclaredField("sDefaultInstance")
            .apply { isAccessible = true }
            .set(null, null)
    }
}
