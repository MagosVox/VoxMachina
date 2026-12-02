# 2.0.6a — Patch Notes (Play Store)

**Version:** 2.0.6a · versionCode 75 · single-change follow-up to 2.0.6.

---

## Play Store "What's new" (ship this)

**Smoother sample-rate changes on USB DACs.**

On some USB DACs, switching sample rate between tracks could occasionally let a
brief burst of garbled sound through before the next track settled. The Engine now
holds the first frames back until the DAC reports its clock is locked — reading the
device's own descriptor to confirm that signal is genuine — so playback begins
clean, from the true first sample, at the new rate.

No new permissions. No library rescan.

### One-line variant
Fixes a rare burst of garbled sound when changing sample rate on some USB DACs —
the Engine now waits for the DAC's own clock-lock signal before playing.

---
