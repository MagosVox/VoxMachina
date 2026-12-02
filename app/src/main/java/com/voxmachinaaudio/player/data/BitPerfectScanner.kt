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

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.collection.LruCache
import com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.data.db.isLosslessClass
import com.voxmachinaaudio.player.audio.dsd.DsdCodecNames
import com.voxmachinaaudio.player.audio.dsd.DsdStructuralRejectException
import com.voxmachinaaudio.player.audio.dsd.parseDsdHeader
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.engine.PlaybackEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * Scans the library against the connected DAC to determine which tracks
 * can be delivered bit-perfectly. User-initiated, runs on IO dispatcher.
 *
 * **Sieve:** raw-codec LOSSY MIMEs (`audio/mpeg`, `audio/mp3`, `audio/aac`,
 * `audio/vorbis`, `audio/opus`) are rejected at a string compare via
 * [LosslessContainerOracle.canRejectByMimeAlone] without native probe.
 * Container LOSSY MIMEs (`audio/mp4`, `audio/ogg`, `audio/x-ms-wma`),
 * UNKNOWN MIMEs, null MIMEs, and LOSSLESS/UNCOMPRESSED/DSD MIMEs all
 * proceed to probe so codec-priority can recover ALAC-in-m4a, FLAC-in-Ogg,
 * WMA Lossless, and null-MIME WavPack on HiBy ROMs. A song whose stored codec
 * classifies LOSSLESS or UNCOMPRESSED proceeds to probe whatever its MIME.
 *
 * **Stride:** the probe cohort is probed in parallel via
 * `Semaphore(8)` on standard devices, `Semaphore(2)` on lowRam.
 * Header probe is IO-bound (binder IPC + native header read); N=8 is
 * well under storage-controller saturation and Dispatchers.IO's 64-thread cap.
 * N=2 on lowRam bounds concurrent FD + native handle pressure, not CPU.
 *
 * **Topology Bar:** `channelCount > 2` is rejected at the verdict step before
 * invoking [PlaybackEngine.isBitPerfectCapable]. Stereo (2) and mono (1) qualify;
 * mono admitted via MONO_DUPE_PERMISSIVE in `RegimeClassifier`. Multichannel
 * cannot be admitted by any engine path against stereo profiles.
 * A TrueHD or MLP stream that inscribes a stereo presentation probes as that
 * presentation's two channels and passes this bar as the stereo source it is (Charter
 * §I.2 footnote).
 *
 * **Reentrancy:** reentrant `scan()` calls are serialized under `scanMutex` —
 * the second call suspends until the active scan completes, then re-runs.
 *
 * **Per-song exception boundary:** lexically inside `probeSourceSpec`'s
 * existing `try/catch(Exception)`. No `coroutineScope`-level catch is added —
 * a single bad file must not cancel sibling coroutines.
 *
 * **Memorial (file-spec cache):** `SourceSpec` is a fact about the *file*, not the DAC.
 * An in-process [LruCache] keyed by [FileFingerprint] `(uri, dateModified, fileSize)` stores
 * probe results across scans. On DAC swap, only `isBitPerfectCapable` is recomputed — the
 * native probe is skipped. The cache survives DAC disconnect; `_results` does not (diag.P4).
 * Cache is dynamically sized at scan time: `maxOf(32768, songs.size)` on standard devices,
 * 32768 on lowRam — warm scans are ≤1s unconditionally on standard devices regardless of
 * library size. Songs with `fileSize == null` always bypass the cache (null-fileSize bypass
 * runs before cache lookup to prevent spurious collisions under data-class equals semantics).
 *
 * Results are volatile — cleared on DAC disconnect (diag.P4: absent beats fabricated).
 */
open class BitPerfectScanner(
    private val context: Context,
    private val engine: PlaybackEngine?,
    /**
     * Injectable for unit tests — overrides [ActivityManager.isLowRamDevice] when non-null.
     * Null (default) in production: the lazy property reads the real [ActivityManager].
     */
    internal val isLowRamDeviceOverride: Boolean? = null,
) {
    /**
     * Primary production constructor. Engine is non-nullable in production use.
     * The secondary internal constructor (taking nullable engine) exists for test subclasses
     * that override all engine-delegating methods and never access the engine directly.
     */
    constructor(context: Context, engine: PlaybackEngine) : this(context, engine, null)
    private val _results = MutableStateFlow<List<Song>>(emptyList())
    val results: StateFlow<List<Song>> = _results.asStateFlow()

    private val _scanProgress = MutableStateFlow<ScanProgress?>(null)
    val scanProgress: StateFlow<ScanProgress?> = _scanProgress.asStateFlow()

    data class ScanProgress(val current: Int, val total: Int)

    /**
     * Forward-only publish of the parallel completion count. Probes finish on several threads, so
     * the value returned by `done.incrementAndGet()` can reach the flow out of order; this keeps
     * the published count from ever stepping back. Precedent: the TR7 monotonic max-fold
     * (`PacedStreamingSession.monotonicAdvanceTrackGeneration`, and `QueueEventBridge`'s
     * `queueSessionGeneration` `updateAndGet { maxOf }`).
     *
     * The null branch deliberately publishes: a mid-scan `clear()` nulls the flow, and the next
     * probe's publish follows it, as before.
     */
    internal fun publishForward(n: Int, total: Int) {
        _scanProgress.update { cur -> if (cur == null || cur.current < n) ScanProgress(n, total) else cur }
    }

    private val scanMutex = Mutex()

    /**
     * True when the device reports low-RAM via [ActivityManager.isLowRamDevice].
     * [isLowRamDeviceOverride] short-circuits the [ActivityManager] query in unit tests.
     * Evaluated once at first use (lazy); stable across the process lifetime.
     */
    private val isLowRamDevice: Boolean by lazy {
        isLowRamDeviceOverride
            ?: (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                ?.isLowRamDevice
            ?: false
    }

    /**
     * Scan all songs against the currently connected DAC.
     * Populates [results] with tracks that are bit-perfect capable.
     *
     * The scan is serialized under [scanMutex]: reentrant calls suspend until
     * the active scan completes, then re-run with fresh state. This prevents
     * two parallel scans from racing on [_results] and [_scanProgress] writes.
     *
     * Cancellation: the `try { ... } finally { _scanProgress.value = null }` block
     * ensures the progress bar is cleared on cancellation — without it, the UI
     * would be left pinned at the last (current, total) emission.
     */
    suspend fun scan(songs: List<Song>) = withContext(Dispatchers.IO) {
        if (!isDacConnected()) {
            _results.value = emptyList()
            _scanProgress.value = null
            return@withContext
        }

        scanMutex.withLock {
            try {
                val semaphore = Semaphore(if (isLowRamDevice) 2 else 8)

                // ── Memorial: dynamic cache sizing ────────────────────────────
                // Capacity: maxOf(32768, songs.size) on standard devices; 32768 on lowRam.
                // Resize-up replaces (entries lost — library grew; acceptable).
                // Resize-down does NOT happen: the `<` condition prevents shrinking, so
                // a prior-scan cache with more capacity is retained as-is on a smaller scan.
                val cap = if (isLowRamDevice) 32768 else maxOf(32768, songs.size)
                if ((specCache?.maxSize() ?: 0) < cap) {
                    specCache = LruCache(cap)
                }

                // Partition into probe candidates and raw-codec LOSSY rejects.
                // Container LOSSY MIMEs (mp4 / mp4a-latm / ogg / x-ms-wma),
                // UNKNOWN MIMEs, null MIMEs, and LOSSLESS/UNCOMPRESSED/DSD all
                // bypass to probe — codec-priority at probe time is their verdict.
                //
                // **DSD-label bypass:**
                // Songs whose URI or filename ends in `.dsf`/`.dff` ALSO bypass the Sieve,
                // even when `canRejectByMimeAlone` would reject by raw-LOSSY MIME alone.
                // This handles OEM ROMs that mislabel DSF/DFF files as `audio/mpeg` and
                // friends — the witness ladder in `parseDsdHeader` (URI ext / displayName
                // ext / magic-byte sniff) is the gate; `song.isDsd` is NOT consulted here.
                // Pure raw-LOSSY MIMEs without a DSD extension hint
                // (the millions-of-MP3s cohort) still get rejected without probe — the
                // performance contract of the Sieve is preserved.
                //
                // **Stored-codec bypass:** a song whose
                // stored codec (the one our readers found at scan) classifies LOSSLESS or
                // UNCOMPRESSED also bypasses, whatever its MIME (the witnessed case: a TrueHD
                // `.m4a` Android types `audio/mpeg`). A song with no stored codec, or a lossy or
                // unknown one, is sieved by its MIME.
                val (probeCandidates, rejected) = songs.partition {
                    isLikelyDsdByLabel(it) ||
                        isLosslessClass(LosslessContainerOracle.classifyCodec(it.codec)) ||
                        !LosslessContainerOracle.canRejectByMimeAlone(it.mimeType, it.isDsd)
                }
                val total = songs.size

                // Single batched emission after Sieve partition — not per-rejected-song.
                _scanProgress.value = ScanProgress(rejected.size, total)

                // ── Seed completion counter ───────────────────────────────────
                // Pre-seeded with rejected.size so terminal emission reaches total.
                // Function-local lifetime — must NOT be promoted to an instance field.
                val done = AtomicInteger(rejected.size)

                val probeResults: List<Song?> = coroutineScope {
                    probeCandidates.map { song ->
                        async {
                            semaphore.withPermit {
                                probeAndClassify(song, done, total)
                            }
                        }
                    }.awaitAll()
                }

                // After awaitAll(): the counter reaches total by construction (rejected.size seed
                //   + one increment per probe candidate = songs.size), and the published value
                //   reaches it because every probe publish goes through publishForward, which
                //   never steps back.
                _results.value = probeResults.filterNotNull()
                _scanProgress.value = null
                Log.i(TAG, "Bit-perfect scan complete: ${probeResults.count { it != null }}/$total tracks capable")
            } finally {
                _scanProgress.value = null
            }
        }
    }

    /**
     * Whether a DAC is currently connected. Delegates to [PlaybackEngine.hasDacConnected].
     * `internal open` to allow test subclasses to inject a controlled DAC state.
     */
    internal open fun isDacConnected(): Boolean = engine?.hasDacConnected ?: false

    /**
     * Delegates to [PlaybackEngine.isBitPerfectCapable].
     * `internal open` to allow test subclasses to inject a controlled capability result.
     */
    internal open fun checkBitPerfectCapable(
        sampleRateHz: Int,
        channelCount: Int,
        bitDepth: Int,
        codecClass: CodecClass,
        encoding: SourceEncoding = SourceEncoding.PCM,
        dsdRateMultiplier: Int? = null,
    ): Boolean = engine?.isBitPerfectCapable(
        sampleRateHz = sampleRateHz,
        channelCount = channelCount,
        sourceBitDepth = bitDepth,
        codecClass = codecClass,
        encoding = encoding,
        dsdRateMultiplier = dsdRateMultiplier,
    ) ?: false

    /** Clear results — called on DAC disconnect. */
    fun clear() {
        _results.value = emptyList()
        _scanProgress.value = null
    }

    internal data class SourceSpec(
        val sampleRateHz: Int,
        val channelCount: Int,
        val bitDepth: Int,
        val codecClass: CodecClass,
        val encoding: SourceEncoding = SourceEncoding.PCM,
        val dsdRateMultiplier: Int? = null,
    )

    /**
     * Stable file identity used as cache key for the Memorial (file-spec cache).
     *
     * `fileSize` is nullable per [Song.fileSize]. Songs with `fileSize == null` bypass
     * the cache entirely — the null-check runs BEFORE cache lookup to prevent two
     * null-fileSize entries with the same `uri + dateModified` from colliding under
     * data-class equals semantics.
     */
    internal data class FileFingerprint(
        val uri: String,
        val dateModified: Long,
        val fileSize: Long?,
    )

    /**
     * In-process file-spec cache (Memorial). Keyed by [FileFingerprint]; stores [SourceSpec].
     *
     * Dynamically sized at scan time: `maxOf(32768, songs.size)` on standard devices; 32768
     * on lowRam. Resize-up replaces the cache (entries lost — acceptable; library grew).
     * Resize-down does NOT happen (`<` condition prevents shrinking).
     *
     * Survives DAC disconnect. Only `_results` and `_scanProgress` are cleared on disconnect.
     * Lifecycle: process-lifetime. A `Song` whose `dateModified` advances is automatically
     * a fresh fingerprint (cache miss) — stale-spec edge (Samsung-class in-place rewrite
     * preserving size+dateModified) is a known limitation documented in §Scope item 6.
     *
     * `internal` visibility to permit test assertions on [LruCache.maxSize] for sizing tests.
     */
    internal var specCache: LruCache<FileFingerprint, SourceSpec>? = null
        private set

    /**
     * Probe and classify a single song in the Stride (parallel probe cohort).
     *
     * Steps:
     * 1. `coroutineContext.ensureActive()` — cooperative cancellation check.
     * 2. Probe via `probeSourceSpec` (exception boundary is its own `try/catch`).
     * 3. **Topology Bar:** `channelCount !in 1..2` → reject without `isBitPerfectCapable` call.
     * 4. Invoke `engine.isBitPerfectCapable`.
     * 5. Increment `done` and emit progress.
     *
     * `done` and `total` are function-local to [scan] and passed as parameters
     * here. Do NOT promote them to instance fields — function-local lifetime
     * makes per-scan accounting unambiguous under the reentrancy guard.
     *
     * @param song The candidate song to probe.
     * @param done Shared atomic counter; pre-seeded with the Sieve rejection count.
     * @param total Total song count for progress denominator.
     * @return The song (with updated sampleRate/bitDepth) if admitted, null otherwise.
     */
    private suspend fun probeAndClassify(song: Song, done: AtomicInteger, total: Int): Song? {
        currentCoroutineContext().ensureActive()

        // Construct ensureActive lambda ONCE from the live coroutine context.
        // currentCoroutineContext() is suspend — must be called here (suspend fun),
        // NOT inside the () -> Unit lambda body.
        val scanContext = currentCoroutineContext()
        val ensureActive: () -> Unit = { scanContext.ensureActive() }

        // ── Memorial: cache lookup ────────────────────────────────────────────
        // Build fingerprint. Null-fileSize bypass runs FIRST — two null-fileSize songs
        // with the same uri+dateModified would compare equal under data-class semantics,
        // causing spurious collisions. They must never reach cache.get().
        val fingerprint = if (song.fileSize != null) {
            FileFingerprint(
                uri = song.uri,
                dateModified = song.dateModified,
                fileSize = song.fileSize,
            )
        } else {
            null // null-fileSize: bypass cache; fall through to probe directly
        }

        val cachedSpec: SourceSpec? = fingerprint?.let { specCache?.get(it) }

        if (cachedSpec != null) {
            // Cache hit: recompute Topology Bar + DAC-match step; skip native probe.
            if (cachedSpec.channelCount !in 1..2) {
                publishForward(done.incrementAndGet(), total)
                return null
            }
            val admitted = checkBitPerfectCapable(
                sampleRateHz = cachedSpec.sampleRateHz,
                channelCount = cachedSpec.channelCount,
                bitDepth = cachedSpec.bitDepth,
                codecClass = cachedSpec.codecClass,
                encoding = cachedSpec.encoding,
                dsdRateMultiplier = cachedSpec.dsdRateMultiplier,
            )
            publishForward(done.incrementAndGet(), total)
            return if (admitted) {
                if (cachedSpec.encoding == SourceEncoding.DSD) {
                    song.copy(sampleRate = cachedSpec.sampleRateHz, bitDepth = null)
                } else {
                    song.copy(sampleRate = cachedSpec.sampleRateHz, bitDepth = cachedSpec.bitDepth)
                }
            } else null
        }

        // Cache miss (or null-fileSize bypass): probe the file.
        // probeSourceSpec's own try/catch(Exception) is the per-song exception shield.
        // Do NOT add a wrapping try/catch here — a SecurityException or IOException from
        // one song must not cancel sibling coroutines in the enclosing coroutineScope.
        val spec = probeSourceSpec(song, ensureActive) ?: run {
            publishForward(done.incrementAndGet(), total)
            return null
        }

        // Cache populate: only on successful probe, never on null (probe failure).
        // fingerprint is non-null iff fileSize is non-null (null-fileSize never populates).
        if (fingerprint != null) {
            specCache?.put(fingerprint, spec)
        }

        // ── Topology Bar ─────────────────────────────────────────────────────
        // Vox renders to stereo USB DACs. channelCount > 2 is inadmissible by
        // output topology — RegimeAdmissionFilter Stage 4 rejects it against
        // any stereo profile. Mono (1) qualifies via MONO_DUPE_PERMISSIVE.
        if (spec.channelCount !in 1..2) {
            publishForward(done.incrementAndGet(), total)
            return null
        }

        val admitted = checkBitPerfectCapable(
            sampleRateHz = spec.sampleRateHz,
            channelCount = spec.channelCount,
            bitDepth = spec.bitDepth,
            codecClass = spec.codecClass,
            encoding = spec.encoding,
            dsdRateMultiplier = spec.dsdRateMultiplier,
        )

        publishForward(done.incrementAndGet(), total)

        return if (admitted) {
            if (spec.encoding == SourceEncoding.DSD) {
                song.copy(sampleRate = spec.sampleRateHz, bitDepth = null)
            } else {
                song.copy(sampleRate = spec.sampleRateHz, bitDepth = spec.bitDepth)
            }
        } else null
    }

    /**
     * Probe source spec using the same native decoders the engine uses.
     * One source of truth (§I.1): the bit-perfect scanner reads from the same
     * decoder that will deliver the audio at playback time.
     *
     * Three probe branches:
     * - **DSD:** [parseDsdHeader] consulted FIRST, before FLAC and FFmpeg gates.
     *   Recognition is the parser's own four-witness ladder (container-MIME →
     *   URI extension → displayName extension → magic-byte sniff). `song.isDsd`
     *   is NOT consulted at the gate — the witness ladder is the gate.
     *   Uses `contentResolver.openInputStream` (InputStream factory required by
     *   the pure-JVM DSF/DFF byte-reader parsers). Deliberately distinct from
     *   the `openFileDescriptor + detachFd` path used for FLAC/FFmpeg native bridges
     *   — not a copy-paste oversight.
     * - **FLAC:** [FlacNativeBridge] when [parseDsdHeader] returns null AND MIME is
     *   `audio/flac` or `audio/x-flac`.
     * - **Else:** [FfmpegNativeBridge] when [parseDsdHeader] returns null AND not FLAC;
     *   a decoder-reported DSD codec is excluded with a logged reason.
     *
     * Fallback: none. If probe fails, the track is excluded.
     *
     * `internal open` to allow test subclasses to inject controlled probe results
     * without requiring native bridge binaries. The `try/catch(Exception)` exception
     * boundary at the call site is the per-song shield — overrides must NOT add
     * their own outer try/catch (that would silently swallow the shield test).
     *
     * @param ensureActive Cancellation hook; forwarded to [parseDsdHeader]. Constructed
     *   by [probeAndClassify] from the live coroutine context — never a no-op in production.
     */
    internal open fun probeSourceSpec(song: Song, ensureActive: () -> Unit): SourceSpec? {
        val mime = song.mimeType
        val isFlac = mime == "audio/flac" || mime == "audio/x-flac"

        return try {
            // ── DSD branch: parseDsdHeader FIRST ─────────────────────────────
            // The witness ladder (container-MIME → URI ext → displayName ext →
            // magic-byte sniff) is the gate. song.isDsd is NOT consulted.
            // openInputStream (not openFileDescriptor) — required by the pure-JVM
            // DSF/DFF byte readers inside parseDsdHeader.
            val info = parseDsdHeader(
                uriString = song.uri,
                displayName = song.fileName,
                mimeType = song.mimeType,
                openStream = { raw -> context.contentResolver.openInputStream(Uri.parse(raw)) },
                // -1L on any failure / non-regular FD; consumed by the unknown-size carve-out.
                openSize = { raw ->
                    try {
                        context.contentResolver.openFileDescriptor(Uri.parse(raw), "r")?.use { it.statSize } ?: -1L
                    } catch (_: java.io.FileNotFoundException) { -1L
                    } catch (_: SecurityException) { -1L }
                },
                ensureActive = ensureActive,
                // Opt in to the typed structural reject. Without it a `.dsf`/`.dff` whose container our
                // strict parser refuses comes back as `null` = "not DSD", falls to the FFmpeg gate below, and
                // LosslessContainerOracle classifies its `dsd_*` codec as LOSSLESS PCM - the
                // seatbelt would launder the silent decode into the bit-perfect-capable set.
                rethrowStructuralReject = true,
            )
            if (info != null) {
                // Witness ladder fired — this IS a DSD file.
                // Inner ?: return null: DsdStreamInfo with dsdRate == null means recognized
                // DSD file at an unrecognized rate. Probe failure shape (I9) — must NOT
                // fall through to FFmpeg (which would mis-classify as PCM). Must NOT cache.
                val dsdRate = info.dsdRate ?: return null
                return SourceSpec(
                    sampleRateHz = info.sampleRateHz.toInt(),
                    channelCount = info.channelCount,
                    bitDepth = BIT_DEPTH_DSD_INTERNAL,
                    codecClass = CodecClass.LOSSLESS,
                    encoding = SourceEncoding.DSD,
                    dsdRateMultiplier = dsdRate.multiplier,
                )
            }
            // info == null: not a DSD file (witness ladder found nothing).
            // Fall through to FLAC/FFmpeg gate — do NOT return null here.

            // ── FLAC / FFmpeg branch ──────────────────────────────────────────
            // openFileDescriptor + detachFd: required by the native bridges.
            val uri = Uri.parse(song.uri)
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            val fd = pfd.detachFd()

            if (isFlac) {
                probeWithFlac(fd, song)
            } else {
                probeWithFfmpeg(fd, song, mime)
            }
        } catch (e: DsdStructuralRejectException) {
            // A recognised DSD container the Engine's own parser refused is EXCLUDED from the capable
            // set - the probe-failure shape (null, never cached, never handed to the FFmpeg gate).
            // Exclusion from a capability filter is the filter working: the track stays in the library.
            Log.w(TAG, "Excluded from bit-perfect set - DSD container structurally refused: " +
                "${song.title}: ${e.message}")
            null
        } catch (e: Exception) {
            // MUST rethrow CancellationException before logging — it extends Exception in
            // Kotlin and would otherwise be silently swallowed here, undoing the parser-level
            // rethrow in DsdHeaderProbe.kt:297 one frame up. Mirrors that guard exactly.
            if (e is CancellationException) throw e
            Log.w(TAG, "Failed to probe ${song.title}: ${e.message}")
            null
        }
    }

    private fun probeWithFlac(fd: Int, song: Song): SourceSpec? {
        val handle = FlacNativeBridge.openFromFd(fd)
        if (handle == 0L) return null
        return try {
            val info = FlacNativeBridge.getSourceInfo(handle) ?: return null
            SourceSpec(
                sampleRateHz = info.sampleRate,
                channelCount = info.channels,
                bitDepth = info.bitDepth,
                codecClass = CodecClass.LOSSLESS,
            )
        } finally {
            FlacNativeBridge.close(handle)
        }
    }

    private fun probeWithFfmpeg(fd: Int, song: Song, mime: String?): SourceSpec? {
        val handle = FfmpegNativeBridge.openFromFd(fd)
        if (handle == 0L) return null
        return try {
            val info = FfmpegNativeBridge.getSourceInfo(handle) ?: return null
            // The header probe above did not recognise this file as DSD, yet the decoder reports a DSD
            // codec (a .dff behind a leading ID3v2 tag; a DSD file the header probe could not read on a
            // transient open failure; any unrecognised DSD container FFmpeg can open). The player
            // refuses such a file typed, so the capable set must not list it: exclude with a logged
            // reason. The oracle below would otherwise admit the dsd_* codec as LOSSLESS PCM at the
            // decoder's decimated rate.
            if (DsdCodecNames.isDsdCodec(info.codecName)) {
                Log.w(TAG, "Excluded from bit-perfect set - decoder reports a DSD codec the " +
                    "Engine's header probe did not recognise (${info.codecName}): ${song.title}")
                return null
            }
            // Codec-priority: oracle takes (mime, codecName, isDsd) and returns the demuxer's
            // verdict when available — FFmpeg's parsed codec name is more truthful than the MIME
            // label.
            // Lossless allowlist (charter.B1/B2/B3).
            // The decoder's name and profile give the table's name
            // (DTS-HD Master Audio is `dts_hd_ma`, LOSSLESS; every other DTS is `dts`).
            val codecClass = LosslessContainerOracle.classify(
                mime = mime,
                codecName = com.voxmachinaaudio.player.common.ffmpegTableCodecName(info.codecName, info.profile),
                isDsd = song.isDsd,
            )
            SourceSpec(
                sampleRateHz = info.sampleRate,
                channelCount = info.channels,
                bitDepth = info.bitDepth,
                codecClass = codecClass,
            )
        } finally {
            FfmpegNativeBridge.close(handle)
        }
    }

    /**
     * DSD-label suspicion: song carries a `.dsf` or `.dff` extension on either its URI
     * last-segment or its `fileName`. Used by the Sieve to bypass `canRejectByMimeAlone`
     * for songs that an OEM ROM may have mislabeled with a raw-LOSSY MIME (e.g.
     * HiBy/AK pathology that MP3-labels every file).
     *
     * The `parseDsdHeader` witness ladder inside `probeSourceSpec` is the actual gate;
     * this predicate exists only to ensure such songs *reach* the probe. Pure-MP3 songs
     * (no DSD extension hint) continue to short-circuit at the Sieve — the millions-of-
     * MP3s performance contract is preserved.
     *
     * `song.isDsd` is NOT consulted (the upstream MIME-derived flag is
     * not the right oracle for "is this file actually DSD").
     */
    private fun isLikelyDsdByLabel(song: Song): Boolean {
        val uriLastSegment = song.uri
            .substringBeforeLast('?')
            .substringBeforeLast('#')
            .substringAfterLast('/')
        if (uriLastSegment.endsWith(".dsf", ignoreCase = true)) return true
        if (uriLastSegment.endsWith(".dff", ignoreCase = true)) return true
        if (song.fileName.endsWith(".dsf", ignoreCase = true)) return true
        if (song.fileName.endsWith(".dff", ignoreCase = true)) return true
        return false
    }

    companion object {
        private const val TAG = "BitPerfectScanner"

        /**
         * Internal sentinel for [SourceSpec.bitDepth] on the DSD branch.
         *
         * Value `1` is semantically truthful (DSD is 1-bit-per-sample) and cannot collide
         * with any legitimate PCM bit depth in [SourceSpec] because DSD path selection is
         * via `encoding == SourceEncoding.DSD`, not via bit depth.
         *
         * **MUST NOT propagate to [Song.bitDepth]**.
         * `Song.copy(bitDepth = null)` is mandatory for all DSD admission emissions.
         * Emitting `bitDepth = 1` to a Song violates the DSD bit-depth invariant,
         * contaminates the bit-depth facet picker, and renders "1-bit" on DSD rows in UI.
         */
        internal const val BIT_DEPTH_DSD_INTERNAL = 1
    }
}
