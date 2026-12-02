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

package com.voxmachinaaudio.player.audio.source

/**
 * Marker for a [SeekablePcmSource] whose `close()` is safe to call from ANY thread while another thread
 * is parked inside its `readInterleaved`, and which UNBLOCKS that read: the network decoders cancel the
 * transport first (the OkHttp call), so a read parked on a stalled socket returns within the cancel
 * window instead of waiting out the socket timeout. A reader that wraps such a source may therefore
 * forward a closer's `close()` to it immediately, without waiting for the in-flight call to return.
 * A local file decoder does NOT carry the marker: its native handle
 * must never be closed under a read in flight, so its release stays deferred to the call's exit.
 */
interface ConcurrentCloseSafe
