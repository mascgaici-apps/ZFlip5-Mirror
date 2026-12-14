# Phase 14 — SurfaceFlinger physical-display mirror investigation

## Objective

Determine whether the Samsung Z Flip 5 firmware exposes the AOSP SurfaceFlinger physical-display mirroring backdoor. This is a closer match to the requirement than moving Activity tasks or rendering a MediaProjection preview: it mirrors the source display's SurfaceFlinger layer stack onto a second physical display.

## Source evidence

AOSP Android 15 and Android 16 source contains SurfaceFlinger transaction code 1044:
- Operation 0 mirrors a source display ID onto a destination physical display ID.
- Operation 1 removes the mirror associated with a destination display ID.
- Operation 2 clears all debug display mirrors.
- The implementation explicitly says both source and destination displays must be on.
- Physical display IDs are 64-bit IDs obtained from `dumpsys SurfaceFlinger --display-id`, not DisplayManager's integer IDs.

References:
- Android 16 AOSP SurfaceFlinger source: https://android.googlesource.com/platform/frameworks/native/+/refs/heads/android16-release/services/surfaceflinger/SurfaceFlinger.cpp
- AOSP multi-display documentation and `--display-id` output format: https://source.android.com/docs/core/display/multi_display/displays

This is an AOSP implementation detail, not a public Android SDK contract. Samsung may remove, change, or restrict it. Its presence in AOSP does not prove that it is present on One UI.

## Current implementation

The existing unified read-only diagnostics entry now additionally collects:
1. `dumpsys SurfaceFlinger --display-id` to obtain the physical display IDs.
2. No `service call` is issued. Although AOSP returns `BAD_VALUE` for an invalid operation, Samsung firmware may modify or repurpose the transaction. The app therefore does not probe transaction 1044 until firmware-specific behavior is established.

No display-mirroring operation or undocumented SurfaceFlinger transaction is executed in this phase. No display state, resolution, density, task placement, or input routing is changed.

## Required next evidence

On each target firmware (SM-F7310 Android 15 / One UI 7 and SM-F731N Android 16 / One UI 8.5), collect the normal app diagnostic report while the device is unfolded and while it is folded if possible. Determine:
- whether two physical 64-bit IDs are exposed;
- whether the IDs can be correlated with the inner and cover panels using HWC display number, port, mode, and dimensions;
- whether transaction 1044 is recognized or rejected;
- whether both physical panels can remain powered at the same time under the supported device state.

Only after the source/target mapping is unambiguous should a separately gated mirror test be implemented. That test must have a short automatic rollback, an explicit stop control, and must never use the global clear-all operation as its normal cleanup.

## Important limitations

- The mirror operation does not itself guarantee the requested centered letterbox geometry. Actual output transform must be measured on the phone.
- It mirrors pixels/layers; it does not route cover touch input back to the inner display.
- Secure/protected layers may be blanked or restricted.
- Samsung's power policy may turn the source panel off when folded; the AOSP debug command requires both displays on.
- The experiment must not be presented as a finished solution until actual One UI hardware confirms it.
