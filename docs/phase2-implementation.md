# Phase 2 implementation

## Scope

This phase adds dynamic display lifecycle handling on top of the phase 1 MediaProjection proof of concept.

- The foreground projection service registers a `DisplayManager.DisplayListener`.
- When a display is added, changed, or removed, the service re-evaluates the available non-default, powered-on display and creates, retains, or dismisses the `Presentation` accordingly.
- If the cover display becomes available after capture starts, the service can attach the presentation without restarting the capture session.
- The main activity refreshes display diagnostics automatically while it is resumed.
- Projection shutdown is guarded against re-entrant stop callbacks. The current frame is no longer explicitly recycled while a presentation might still be drawing it.

## Important limitations

This is still a diagnostic prototype, not the finished inner-to-cover mirroring product. It still uses MediaProjection and a CPU Bitmap copy path. It does not yet provide a Samsung-specific inner-panel frame source, fold-state API integration, touch injection, Shizuku/ADB control, or low-latency GPU rendering. Display events also do not prove that a Samsung firmware exposes the physical cover panel as a presentation-capable display.

## Phase 2 device test

1. Install the phase 2 debug APK over phase 1 if Android permits it. Both are debug builds signed by the same CI debug key; this is not a production signing identity.
2. Open the app and save/copy the diagnostics for all visible displays.
3. Start capture and grant Android's screen-capture permission.
4. While capture remains active, fold and unfold the phone. Observe whether the display count, state, and presentation recover without restarting capture.
5. If the cover display is not exposed as a secondary display, record that result; do not infer that changing a display ID or density will solve it.
6. Stop capture using the app button and confirm the ongoing notification disappears.

## Build identity

- versionName: `0.2.0-phase2`
- versionCode: `2`
- minSdk: 29
- targetSdk: 35
- compileSdk: 36
