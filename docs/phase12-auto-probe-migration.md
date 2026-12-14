# Phase 12 — Automated isolated task migration

## Purpose
The 1.0.0 field test showed that the user-facing flow could return to Samsung's cover-card HOME without presenting the app task. The earlier workflow split task creation and migration across separate buttons, making it easy to run migration before the dedicated probe existed.

## Changes in 1.1.0
- Replaces separate manual creation/migration steps with one Shizuku-controlled action.
- Launches only `com.zflip5.mirror/.TaskProbeActivity` on Display 0.
- Finds the probe's own RootTask from ActivityManager output and moves only that RootTask to the selected cover display.
- Samples task ownership and visibility three times after the move.
- Captures a focused WindowManager excerpt to distinguish task ownership from window/focus visibility.
- Classifies missing task, task not retained on target display, target display but invisible, or target display and visible.
- Corrects shell result formatting so line breaks are real newlines.

## Safety boundaries
- No third-party app tasks are moved.
- No display size or density is modified.
- No DeviceState override is requested by the automated migration action.
- No screen capture, SurfaceControl mirroring, or touch injection is used.
- A visible task is still not proof that touch, HOME, SystemUI, Keyguard, or IME routing works.

## Device validation
Requires a physical SM-F7310 / SM-F731N. Emulator results cannot establish Samsung cover-display policy behavior.
