# Phase 8 — Samsung SubHome and cover-state probe (0.9.4)

## Why this phase exists

The SM-F7310 Android 15 diagnostic report already showed a Samsung SystemUI task on Display 1:

- `com.android.systemui/.subscreen.SubHomeActivity`
- task type HOME
- bounds 748×720
- Display 1

That is stronger evidence than a generic HOME launch request. The next investigation should follow Samsung's own secondary-home and cover-display state machine rather than assume that the regular One UI Launcher can simply be moved to the cover display.

A public reverse-engineering report for a Z Flip 4 on Android 16 / One UI 8 describes `SubHomeActivity` as a SECONDARY_HOME component and documents a case where it rendered a first frame but was subsequently stopped by system visibility/power policy. This is a useful hypothesis, not proof that the Z Flip 5 firmware behaves identically.

## 0.9.4 additions

The single unified Shizuku read-only report now collects:

- SystemUI package component lines focused on `SubHomeActivity`, `SubScreenFallback`, `SysUICoverService`, `SECONDARY_HOME`, and cover-service permission names.
- All resolvable SECONDARY_HOME activity candidates through PackageManager shell query.
- `dumpsys device_state` lines showing named device states and current/committed state.
- `dumpsys power` lines related to Samsung Flip cover support, cover-closed state, wakefulness, and display/Doze policy.
- A focused ActivityManager excerpt around SubHomeActivity and related SystemUI tasks.
- SurfaceFlinger display port/mode and matching SubHome/Cover layer lines.

## Questions this phase separates

1. Does Android enumerate the physical cover display?
2. Does SystemUI register a dedicated SECONDARY_HOME and cover service?
3. Is SubHomeActivity present on Display 1, and is it resumed, visible, stopped, or destroyed?
4. Does the physical cover display report ON, DOZE, or DOZE_SUSPEND?
5. Does SurfaceFlinger report a physical HWC display/port and a SubHome layer?
6. Do the device-state and Samsung power-policy outputs agree with the app's hinge observation?

## Safety

Every new command is a fixed read-only diagnostic. The app does not run `cmd display enable-display`, `disable-display`, `power-reset`, any `wm size/density` write, task migration, hidden API, or input injection. This phase intentionally does not attempt to spoof hinge/cover state or bypass Samsung SystemUI policy.

## Next decision

Compare the unified report from SM-F7310 Android 15 and SM-F731N Android 16. If SubHome is already resumed and visible while the cover panel is ON, the next investigation is SystemUI window/decorations and app task routing. If SubHome is stopped or the panel remains in DOZE, investigate the OEM state/power policy boundary first. Do not change display parameters until the display identity, active state, original values, and rollback path are all confirmed.
