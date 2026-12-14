# Phase 5 — Native One UI HOME display-routing experiment

## Objective

Determine whether the Samsung One UI Home activity can be launched on the active Galaxy Z Flip5 cover display using public Android multi-display APIs, and whether the system actually places its task and windows on that display.

This is a first controlled probe toward the project goal: the native One UI desktop and native system content on the cover display. It is not a replacement launcher and does not claim to migrate the complete SystemUI process.

## Implemented in 0.9.0

- Resolve the current system HOME activity through the standard MAIN + HOME intent.
- Record the resolved component and preflight the active non-default display with `ActivityManager.isActivityStartAllowedOnDisplay()`.
- If the system advertises secondary-display Activity support and the preflight allows the request, submit HOME with `ActivityOptions.setLaunchDisplayId()`.
- Add read-only Shizuku collection for:
  - HOME intent resolution through PackageManager shell.
  - Samsung One UI Home package metadata (`com.sec.android.app.launcher`).
  - HOME/launcher/SystemUI task and window associations.
  - Input device and display viewport associations through `dumpsys input`.
- Keep the existing app-on-cover launch probe as a control experiment.

## Interpretation rules

- A successful call to `startActivity()` proves only that the request was submitted.
- The resolved HOME component is not proof that the task moved.
- The experiment is successful only if subsequent task/window diagnostics show the native HOME task and its relevant windows on the cover Display ID.
- SystemUI panels, keyguard, notification shade, permission controllers, and IME are separate window/process paths. Moving HOME alone does not prove these are routed.
- If Samsung rejects the preflight or keeps HOME on Display 0, record that limitation. Do not attempt hidden APIs or modify display settings as a workaround in this phase.

## Safety

- No root, firmware flashing, display size/density writes, task-move shell commands, or input injection.
- The HOME launch experiment is initiated only by an explicit tap in the app.
- Existing system display parameters remain unchanged.

## Next decision

Use the F731N Android 16 result to decide whether a public-API route exists. If not, investigate Samsung-specific supported interfaces and shell capabilities separately. Rendering, window/task placement, and input routing remain independent requirements for the full One UI experience.
