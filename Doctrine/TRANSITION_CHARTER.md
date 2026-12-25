# Transition, Prewarm & Drain-Swap Sub-charter

**Law tier:** Open to amendment

Governs track transitions, prewarm lifecycle, drain-swap mechanics, and generation-awareness.

---

## T1 — Three Commit Paths

Every track transition resolves to exactly one of:

| Path               | Trigger                          | Mechanism                                           |
|--------------------|----------------------------------|-----------------------------------------------------|
| **SOURCE_SWAP**    | SAME_RENDER_REGIME prewarm ready, or a §T14 immediate cut | Deferred drain-swap (§TR6), or the queue charter's §T14 cut. No transport cycle. |
| **TRANSPORT_CYCLE**| REGIME_BREAK prewarm ready       | Full session teardown + rebuild. Audible gap.        |
| **COLD_START**     | Loop, no prewarm, no live session, or a transition the queue charter's §T14 refuses or falls through | Direct StartTrack with null payload. |

Under WIDE, SOURCE_MATCHING and BIT_PERFECT, a user skip, previous or jump with a live session takes the §T14 cut; under WIDE, so do a queue start and the removal of the current track. In a DSD Modulated session (PCM modulated to DSD), a skip, previous or jump takes the cold-start door instead (the queue charter's §T14 STOPGAP); a DSD file under MODULATED_DSD plays in a native session and takes the §T14 cut. The wayward pair (HERETICAL, PENITENT) never reaches the coordinator: its skip stops and restarts its own session, except that under HERETICAL with a skip length set the track skipped to may be mixed in within the running session.

## T2 — Prewarm Lifecycle

```
Idle → Building → Ready → Consumed (by engine) → Idle
                       → Failed → Idle
```

**Trigger threshold (Law P4):** 2 seconds of remaining playback for a local or SAF next track, 8 seconds for an HTTP(S) one. The local figure is worst-case pipeline construction (~861ms) plus a 1-second margin. Expressed as time, converted to frames at session's actual output rate.

**Guards before trigger:**
- `_prewarmTriggered` must be false (no concurrent prewarm)
- `_prewarmContext` must be Idle
- Next track must exist in queue

## T3 — Generation-Awareness (Laws G1, G2, G3, TR3)

Generation is the coordinator's monotonic counter. Incremented unconditionally on:
- Skip forward
- Skip previous
- Stop
- Loop (RepeatMode.ONE restart)

**NOT incremented on:** RepeatMode/ShuffleMode changes (do not alter render regime).

All async prewarm steps check generation at every commit boundary. If stale, work self-cancels and resources release cleanly.

## T4 — Regime Feasibility (Law TR1)

Two regimes are equal iff all fields of the `TransportRegime` data class match (Kotlin structural equality). If equal: `SAME_RENDER_REGIME`. Otherwise: `REGIME_BREAK`.

## T5 — Deferred Drain-Swap (§TR6)

When prewarm is Ready + SAME_RENDER_REGIME + matching generation + active session:

1. New source staged as pending in the domain-appropriate swappable.
2. Current source drains to exhaustion.
3. On exhaustion + pending, auto-commit fires on pacing thread.
4. No StopSession, no transport cycle.

**Domain routing:**
- FloatPayload → SwappablePcmSource.prepareSwap
- IntegerPayload → SwappableByteSource.prepareSwap
- DopPayload / NativePayload → SwappableDsdByteSource.prepareSwap

**DSD boundary doctrine:** Transition may waste old source's remaining queue bytes (up to ~10ms at DSD64). Transport-continuous but not sample-exact. Audibly indistinguishable from gapless.

## T6 — Swap Laws (§PS1–PS7)

The swap laws §PS1–PS7 are stated in `Doctrine/queue_charter.md`.

## T7 — Commit Ordering

At swap staging (prepareSwap):
- Source staged as pending.
- `_prewarmContext` → Idle.
- `_prewarmTriggered` stays true (prevents re-trigger during drain).
- PublishSnapshot (makes SWAP_ARMED observable to UI).
- Queue does NOT advance. TransitionEvent does NOT fire.

At commit (commitDrainSwap, §PS3):
- Queue advances.
- `_prewarmTriggered` → false (re-arms next-next track prewarm).
- TransitionCommitPath recorded as SOURCE_SWAP.
- TrackTransitionEvent emitted.
- Commands executed.

## T8 — Seek Cancels Pending Swap

A seek during a pending drain-swap cancels the pending swap. Prewarm re-triggers naturally when the remaining-frames threshold is crossed again.

## T9 — Transition Activity (The Steady Flame)

UI-facing projection derived from coordinator internals. Not a state machine — pure read-only derivation in `snapshot()`.

| State                      | Condition                                           |
|----------------------------|-----------------------------------------------------|
| INACTIVE                   | No transition in progress.                          |
| PREWARMING                 | Prewarm building or ready (not yet consumed).       |
| SWAP_ARMED                 | Prewarm consumed, source staged, session draining.  |
| TRANSPORT_CYCLE_PENDING    | Regime break ready, waiting for session to end.     |

The cog's rotation speed and glow are driven by this state. No mount/unmount — animated properties on an always-mounted composable.

## T10 — Coordinator Authority (Law L1)

The coordinator decides **which** session. PlaybackEngine decides **how**.

The one lawful exception is the return of the queue pointer to the outgoing track (`fromTrack`) at a drain-swap commit, under every fidelity policy and on every payload. The queue charter's L1 holds its full text; this clause does not restate it.

The coordinator owns:
- Generation
- Queue position
- Prewarm lifecycle
- Transition feasibility
- Commit path selection

The engine owns:
- Session assembly
- USB transport
- DSP pipeline
- Source/sink lifecycle

## T11 — Policy Deferral (Law T4)

Fidelity policy changes are deferred intent. Mid-stream changes do NOT trigger re-scan or session restart. The change takes effect on the next track's session assembly.

During prewarm (isPrewarmActive == true), policy changes are blocked entirely to prevent invalidating mid-build regime assumptions.

---

The bare labels G1–G3, P4, L1, §TR6, §PS1–PS7 and §T14 that this charter cites belong to the queue charter (`Doctrine/queue_charter.md`).
