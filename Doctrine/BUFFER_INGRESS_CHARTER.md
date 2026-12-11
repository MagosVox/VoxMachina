# Buffer & Ingress Sub-charter

**Law tier:** Open to amendment

Governs ring buffers, producer threads, pipeline depth, starvation, and source ownership.

---

## B1 — Universal Producer Pattern

All software decoders follow one pipeline:

```
Decoder → producer thread → ring buffer → session pacing loop
```

Decode latency is fully decoupled from pacing latency. The pacing loop never reads directly from a decoder.

## B2 — Thread Priority Hierarchy

| Thread              | Priority | Rationale                                              |
|---------------------|----------|--------------------------------------------------------|
| Pacing loop         | -19      | USB deadline. Same level as AudioFlinger mixer.        |
| Native transport    | -19      | URB submit/reap in C++.                                |
| Float producer      | -18      | Must stay close behind pacing to keep ring buffer fed. |
| Byte producer       | -18      | Integer bypass — same discipline.                      |
| Everything else     | 0        | Default.                                               |

Without -18, Android aggressively deprioritizes producers when backgrounded, causing ring buffer starvation and audible skips.

## B3 — Ring Buffer Sizing

- **PCM capacity:** 10 seconds of audio, byte-capped at 2 MB via `TransportBudget.cappedDecodeBufferFrames`.
- **1-second floor (every pipeline, PCM and DSD):** `maxOf(2MB-capped 10s, 1s floor)`. At high rates the 2MB cap yields sub-second buffers. The 1-second floor ensures the ring buffer always holds at least 1 second regardless of rate. Without this, DSD512 stereo (2,822,400 byte-frames/sec) would only get ~0.37s from the 2MB cap.
- **Read chunk:** 100ms per producer iteration (`sampleRateHz / 10`).
- **Ready latch:** `minOf(0.5s, capacity/2)` of buffered frames, in every pipeline. Prevents cold-start underrun from storage I/O latency.

Files shorter than the ready threshold unblock via EOS.

## B4 — EOS Latch

`frames == 0 && upstream.isExhausted` is the ONLY end-of-stream signal.

Zero-read alone is transient starvation — NOT end of stream. Transient starvation: 1ms sleep, retry.

## B5 — Exception Safety

On producer thread exception: signal EOS so consumer's `isExhausted` becomes true. Without this, the pacing loop hangs forever — reads empty buffer, `isExhausted` is false, parks, retries.

CountDownLatch counts down on failure to unblock any ViewModel await.

## B6 — Backpressure

Zero-allocation offset retry on `PcmIngressResult.BufferFull`. The `offsetSamples` parameter avoids `copyOfRange` on partial-write retry. 1ms sleep between retries.

## B7 — Starvation Timeout

Zero frames produced for longer than the source's wall-clock ceiling = terminal failure. The ceiling is 5 seconds for a local source and 30 seconds for a network source (`PacedStreamingSession.starvationTimeoutNsFor`). Throws `IllegalStateException`. Catches genuinely broken decoders without false-positives on scheduling delays.

Unbounded silence from a stalled decoder is undiagnosed failure.

## B8 — Seek Contract

The pacing loop must NOT call `upstream.seekTo()` directly — that races with the producer thread. Instead:

1. Pacing loop sets atomic `pendingSeekFrame`.
2. Producer thread detects the pending seek on its own iteration.
3. Producer flushes ring buffer, seeks upstream, resumes fill.

For DSD assembler-based sessions (DoP/DSD Native), seek routes through the assembler directly (block-aligned).

## B9 — Pipeline Depth & Position Truth

```
correctedFrames = (framesEmitted - pipelineDepthFrames).coerceAtLeast(0)
positionMs = correctedFrames * 1000L / outputSampleRateHz
```

Pipeline depth is cached at snapshot cadence (100ms), not per-chunk (10ms), to reduce JNI crossings from ~100/s to ~10/s. Cached value stale by at most 100ms — acceptable for pacing.

## B10 — Ownership

| Entity           | Creates        | Reads         | Flushes       | Closes         |
|------------------|----------------|---------------|---------------|----------------|
| Ring buffer      | Pipeline build | Pacing loop   | Producer (seek)| Session finally |
| Producer thread  | Pipeline build | —             | On seek       | Session finally |
| Upstream decoder | Orchestrator   | Producer      | —             | Producer/Pipeline |
| Luminous ring (display tap) | Process-static, first use (`Ring::Global()`) | UI reader only, once per frame, through native `copySince` | Never flushed: producers bump the epoch at a stamp-domain discontinuity or discarded content (open/sink swap, track recreate, re-arm, the USB reservoir flush) | Never closed or freed; the owner token is taken at the first `start()` (USB: at transport open) and released at close |

Session owns all sources and sinks. Closes exactly once in the `finally` block on termination.

**The Luminous ring row.** The ring is NOT a pipeline buffer: it carries
reduced display entries (one 0.125 ms point each, 16384 of them: 2.048 s), never audio, and no pacing or fill decision reads it. Its ownership is declared here so
that B10 stays the one ledger of who creates, reads, flushes and closes a buffer.
- **Single producer** at a time, by an atomic owner token taken at the first `start()` and released at close; a later
  take displaces the earlier owner, whose taps become no-ops (lifecycle order is not trusted; displacement is for
  display channels only, an audio-path buffer must never copy it). The ISO worker, the
  AAudio data callback and the AudioTrack pacing thread (PCM and `ENCODING_DSD`) are the three producer threads.
  The USB producer's token is taken at transport open (before the worker starts) and released after the worker is
  joined; its epoch sites are open (take), release, lease re-arm and the reservoir flush (bumped under
  `g_transport_mutex`); the drain swap is not an epoch. The USB tap sits
  after gain and BEFORE the post-gain transport CRC: on an integrity-eligible, unity-gain session the witness
  proves it read-only; on non-eligible sessions (Wide, EQ), and under DVC or normalisation, it proves nothing.
- **Read-only** on the audio buffers it taps; zero allocation, lock or JVM call on a real-time thread.
- The reader's copy renews a 500 ms lease; a producer with no reader disarms itself.
- Full statement: `Doctrine/architecture.md`, "The Luminous Ring".

## B11 — DSD Byte Source Queues

DSD sources maintain per-channel byte queues:
- **DSF (BLOCK_PER_CHANNEL):** Queue initialized at `maxOf(blockSize * 2, 8192)` per channel. Read chunk = one complete block group.
- **DFF (BYTE_INTERLEAVED):** Queue initialized at 8192 per channel. Read chunk = `4096 * channelCount`.

Queues auto-expand (2x) on overflow. Remaining DSD payload tracked to avoid reading trailing metadata.

## B12 — Silence Doctrine (`queue.T13`)

Silence is data. During pause, formatted silence is written to maintain DAC clock lock. Pre-roll writes silence only — `framesEmitted` stays at 0 until first real audio frame.

DSD silence uses idle byte pattern (0x69, or bit-reversed), not PCM zeros (which represent max negative DC in DSD).

---

## ID index

Labels this charter once carried, and the clause that now holds each. They are this charter's own former labels; `charter.H4` and `registry.H4` are other laws.

| Former label | Clause |
|---|---|
| Law H4 | B4 |
| Law T13, in B7's heading | B7 where the cite is the stall timeout; where it is silence frames, "Law T13" is `queue.T13`, which B12 cites |
| Law F11 | B8 |
| §TC5 | B9 |
| §TC4, in B12's body | B12 |
