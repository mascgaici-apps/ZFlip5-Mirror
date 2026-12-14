# Phase 6 — Dynamic display discovery (0.9.2)

## Problem observed on SM-F7310 / Android 15

The 0.9.0 diagnostic reported:
- Current Activity Display ID = 1
- Current Activity window bounds = 748 × 720 px
- Shizuku `dumpsys activity activities` contained Display #1 tasks, including the PhoneBridge/Mirror task and Samsung SystemUI `SubHomeActivity`
- `wm size -d 1` returned 748x720
- The app-side DisplayManager enumeration reported only one display and the route probe incorrectly concluded that no powered secondary display existed.

This demonstrates that DisplayManager enumeration and the Activity's actual display attachment can disagree on this Samsung firmware.

## 0.9.2 changes

- Remove the hard requirement that a candidate secondary display must report `STATE_ON`.
- Build candidates from DisplayManager's current list and the current Activity's attached Display.
- Identify cover-like geometry by aspect ratio and relative pixel area, not by a fixed Display ID.
- Give the current Activity display a strong confidence preference because the app is already rendering there.
- Keep ActivityManager's `isActivityStartAllowedOnDisplay` preflight as a separate system-policy check.
- Add diagnostic output showing whether the Activity display is present in DisplayManager's enumeration and the dynamically discovered candidates.
- No resolution/DPI writes, no task migration, no screen capture, and no input injection.

## Important limits

This is a discovery and routing-probe correction, not proof that One UI HOME or all SystemUI surfaces can be migrated. If the app is opened only on the inner display and Samsung omits the cover display from both DisplayManager and the current Activity context, this public-API fallback may still have no candidate. The next step is to correlate Shizuku's read-only `dumpsys display` / `dumpsys activity activities` data with app-side candidates and design a robust shell-assisted discovery path without assuming numeric display IDs.

## Device-specific evidence

The supplied SM-F7310 diagnostic also showed `com.android.systemui/.subscreen.SubHomeActivity` as a HOME-type task on Display #1. This is a useful Samsung-native cover-home lead, but it does not establish that the ordinary One UI launcher or the full status/notification/keyguard stack can be routed there.
