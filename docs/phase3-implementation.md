# Phase 3 implementation — direct Activity display-route preflight

## Purpose

This phase advances the project from passive display observation to a guarded test of Android's public secondary-display Activity launch path. It does not return to MediaProjection capture.

## Implemented in 0.7.0

- Check whether the device advertises `FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS`.
- For each visible non-default display, call `ActivityManager.isActivityStartAllowedOnDisplay()` for this app's own probe Activity and report the result.
- Before launching the probe, verify the target display is powered on and the system preflight allows the launch.
- Submit `ActivityOptions.setLaunchDisplayId()` only after preflight succeeds.
- In the launched Activity, compare the requested Display ID with the actual Activity Display ID.
- Preserve the unified copy-diagnostics action; no additional diagnostic screen or separate feedback entry is introduced.

## What this proves — and does not prove

A successful result proves only that this firmware allowed this app's new Activity to start on that display. It does not prove that arbitrary third-party apps can be moved there, that an already-running task/window can be migrated, that Samsung's inner-panel compositor output is routed to the cover panel, or that touch input is redirected to an inner-screen window.

The public API conditions launch on the display being public or already hosting an Activity from the app, and on the device supporting secondary-display activities. A private display or rejected policy check must be treated as a platform boundary, not bypassed by changing display IDs.

## Device validation

Use the existing single “复制全部诊断信息” action after one folded-state run and one unfolded-state run when the CI build is complete. No new diagnostic entry is added. If a device result is needed, the copied diagnostic text contains the target display's flags, state, preflight result, and the launched Activity's actual Display ID.

## Next engineering investigation

Continue the main route by researching task/window migration and Samsung foldable display routing separately from Activity launch. Keep display rendering and input forwarding as independent feasibility gates. Do not reintroduce MediaProjection as the default path.
