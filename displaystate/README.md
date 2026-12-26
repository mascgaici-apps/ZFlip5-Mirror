# Independent display-state module

This Android library is isolated from the mirror runtime and is included as a separate Gradle module.

## First milestone: read-only discovery

- Enumerates displays exposed by Android DisplayManager, including disabled displays when the OEM exposes them.
- Attempts read-only discovery of DeviceStateManager posture states.
- Binds a dedicated Shizuku UserService (`DisplayStateShellService`) for read-only `cmd device_state` and `dumpsys display` diagnostics.
- Uses Shizuku's supported UserService mechanism, not the private/deprecated `Shizuku.newProcess` API.
- Parses supported device-state names dynamically; it does not assume state IDs.
- Resolves only the verified `CLOSED`/`FOLDED` and `CONCURRENT_INNER_DEFAULT` names; inner-only is modeled as clearing the temporary override, not guessing a state ID.
- Exposes a controller boundary for future transitions.
- Rejects all mode-change requests until a device-specific, authorized backend is verified.

## Critical shared-system-state constraint

The existing mirror implementation requests `cmd device_state state 4` and enables cover display 1 when starting the inner-to-cover mirror. It later resets the device-state override when restoring the device state. The two features can be separate code modules, but they share one Android device-state override underneath.

Consequently:
- `DUAL` is already satisfied while the mirror owns its active dual-display state; the display-state module must not issue a second state command.
- `OUTER_ONLY` and `INNER_ONLY` must be blocked while mirroring is active.
- The app-layer `PrivilegedShellMirrorRuntimePort` now calls explicit lifecycle AIDL methods on the existing mirror UserService. The service serializes startup/release, stops touch forwarding, detaches the SurfaceControl layer, releases only its owned device-state override, and closes the singleTask cover Activity after dropping the lifecycle lock (to avoid Binder re-entry deadlocks).
- A mode change must never call `cmd device_state state reset` behind the mirror runtime's back. The app adapter also fails closed if the mirror Binder is unavailable or its ownership status cannot be verified.
- Returning to mirror mode must reacquire the dual-screen state through the mirror runtime's existing start path, not by duplicating its commands.

## Device-specific research

The open-source MIT project `RakinRkz/flip-ctl` documents a Shizuku plus `cmd device_state` route tested on Galaxy Z Flip 5 SM-F731B, Android 16, One UI 8.0. It resolves state IDs dynamically by names such as `CLOSED` and `CONCURRENT_INNER_DEFAULT`, and warns that Samsung may cancel dual-screen mode on screen-off, battery saver, or overheating.

This is strong evidence that the approach is viable on the Flip 5 family, but it is not proof for this target device: SM-F731N with One UI 8.5 still requires on-device capability and recovery testing.

Reference implementation: https://github.com/RakinRkz/flip-ctl (MIT License).

## Safety boundary

The dedicated Shizuku UserService accepts no caller-provided command and exposes only read-only inspection. No state-changing command is implemented. It does not import or call mirror services, SurfaceControl, projection, or touch injection.