# Independent display-state module

This Android library is isolated from the mirror runtime and is included as a separate Gradle module.

## First milestone: read-only discovery

- Enumerates displays exposed by Android DisplayManager, including disabled displays when the OEM exposes them.
- Attempts read-only discovery of DeviceStateManager posture states.
- Uses a separate Shizuku shell inspector for read-only device-state and display diagnostics.
- Parses supported device-state names dynamically; it does not assume state IDs.
- Exposes a controller boundary for future transitions.
- Rejects all mode-change requests until a device-specific, authorized backend is verified.

## Critical shared-system-state constraint

The existing mirror implementation itself requests `cmd device_state state 4` when starting the inner-to-cover mirror and resets that override when restoring the device state. This means the two features are logically separate modules but they share one Android device-state override underneath.

Consequently:
- `DUAL` can be considered already satisfied while the mirror is active; do not issue a second state command.
- `OUTER_ONLY` and `INNER_ONLY` must be blocked while mirroring is active.
- Before either single-screen mode is requested, a future coordinator must ask the mirror runtime to stop cleanly, detach its SurfaceControl layer, stop touch forwarding, and release its device-state ownership.
- A mode change must never call `cmd device_state state reset` behind the mirror runtime's back.
- Returning to mirror mode must reacquire the dual-screen state through the mirror runtime's existing start path, not by duplicating its commands.

## Device-specific research

The open-source MIT project `RakinRkz/flip-ctl` documents a working Shizuku plus `cmd device_state` route on Galaxy Z Flip 5 SM-F731B, Android 16, One UI 8.0. It dynamically resolves names such as `CLOSED` and `CONCURRENT_INNER_DEFAULT` instead of assuming numeric IDs. It also documents that Samsung can cancel the dual-screen state on screen-off, battery saver, or overheating.

This is strong evidence that the approach is viable on the Flip 5 family, but it is not proof for this target device: SM-F731N with One UI 8.5 still requires on-device capability and recovery testing.

Reference implementation: https://github.com/RakinRkz/flip-ctl (MIT License).

## Safety boundary

This module does not import or call mirror services, SurfaceControl, projection, touch injection, display-size overrides, or density overrides. Its Shizuku inspector is read-only. No state-changing command is currently implemented.