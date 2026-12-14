# Phase 4 — Shizuku read-only system task/display diagnostics

## Why this phase

The Android public task repositioning API documented as `ActivityManager.AppTask.moveTaskTo(TaskLocation,...)` is API 37 and requires `REPOSITION_SELF_WINDOWS`. The current target devices run Android 16 / API 36, so this API is not available to the app on those devices. It is also an app-task API, not a general API for moving arbitrary third-party tasks.

Shizuku can provide a shell-identity UserService on non-root devices, but ADB/shell permissions vary by Android version and OEM. This must be measured rather than assumed.

## Implemented in 0.8.1

- Integrate the official Shizuku API and provider.
- Use the official UserService mechanism, not the deprecated newProcess method.
- Add one optional Shizuku permission request inside the existing unified diagnostics flow.
- Execute only fixed read-only commands:
  - `cmd activity help`
  - `cmd window help`
  - read-only `wm size -d 0..3` and `wm density -d 0..3`
  - filtered `dumpsys activity activities`
  - filtered `dumpsys window displays`
  - filtered `dumpsys display`
- Include shell UID and command results in the existing full diagnostic text.
- Do not issue task movement, display routing, resolution/density changes, or input-injection commands.
- Fix UserService teardown handling so a normal disconnect cannot overwrite a successfully collected diagnostic result.

## What the result will tell us

The output can show whether Samsung's Android 16 firmware exposes relevant activity/display shell commands and how current tasks/windows are associated with displays. It cannot by itself prove that moving a third-party task is permitted or that the inner-panel compositor output can be redirected.

## Next stage

Analyze the actual F731N command/permission output and Samsung framework behavior. Only after identifying a supported and reversible path should a separate, explicit user-confirmed movement experiment be considered. Rendering and input forwarding remain separate feasibility gates.
