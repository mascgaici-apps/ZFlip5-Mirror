# Phase 10 — DeviceState and running-task migration capability

## Goal

The target is native Samsung/Android UI and already-running app tasks on the cover display. Starting a fresh Activity on Display 1 is not equivalent to moving an existing task, and mirroring pixels is not equivalent to native window and input routing.

## What 0.9.6 adds

The Shizuku UserService performs read-only collection of:

- `cmd device_state print-states`: exact DeviceState identifiers and names exposed by the installed firmware.
- `cmd device_state state`: current state/override, if reported.
- `cmd device_state base-state`: current base state, if reported.
- `cmd device_state help`: supported command syntax.
- `am help`: shell-level task, stack, display and focus command syntax.
- Existing activity/window/display/input dumpsys queries remain the source of task/window/display associations.

All output remains in the existing single diagnostic report and copy action.

## Safety boundary

This version does **not** execute DeviceState overrides, task/stack/display moves, display size/density/scaling writes, SurfaceControl mirroring, or input injection.

State identifiers are firmware-defined and must be discovered, not hard-coded from another Flip model or software build. A command appearing in help does not prove Samsung permits it for every task or system window.

## Next engineering gate

After the unified diagnostic report is available from SM-F731N / Android 16 / One UI 8.5 and, if available, SM-F7310 / Android 15 / One UI 7.0:

1. Compare supported DeviceState names and current/base states.
2. Correlate the cover panel's display ID with system logical displays and active tasks.
3. Determine whether the firmware exposes a safe task migration command and whether it preserves task identity, lifecycle and input focus.
4. Design a bounded experiment with a watchdog and explicit reset path before issuing any state or task mutation.
5. Treat SystemUI, keyguard, IME and permission-dialog routing as separate gates; moving an app task alone cannot satisfy the full native One UI requirement.

## External research

- `RakinRkz/flip-ctl` demonstrates that some Z Flip 5 Android 16 firmware exposes shell-controlled DeviceState overrides, including a concurrent-inner-display state. Its README reports testing on SM-F731B / One UI 8.0, not the user's SM-F731N or SM-F7310. It also documents that Samsung may clear concurrent state on screen-off and warns about conflicts with camera dual preview.
- `KlyCoco/FlipBridge` demonstrates a Shizuku task-handoff experiment for a specific app and a separate SurfaceControl mirror. Neither establishes universal migration of One UI Home, SystemUI, keyguard, IME or all running tasks.

References:
- https://github.com/RakinRkz/flip-ctl
- https://github.com/KlyCoco/FlipBridge
