# Phase 5.1 — One UI SystemUI and per-display system-decoration diagnostics

## Objective

Determine whether the Galaxy Z Flip5 cover display is configured to host native system decorations and whether Samsung SystemUI creates the corresponding windows on that display. This follows the native HOME routing probe; it does not replace the One UI launcher with a custom launcher.

## Why this is separate from HOME

Android separates launcher HOME activities from SystemUI-managed windows. Status bar, notification shade, Quick Settings, keyguard, navigation bar, and IME have different display policies and permissions. A successful HOME Activity launch does not prove any of these system windows are present on the cover display.

AOSP multi-display documentation describes per-display system-decoration configuration, a distinct SECONDARY_HOME resolution path, and SystemUI/OEM responsibilities for creating per-display decoration windows. Some relevant listener and configuration interfaces are hidden/system-only:
https://source.android.com/docs/core/display/multi_display/system-decorations

## Added read-only collection in 0.9.1

- Resolve both the default HOME and SECONDARY_HOME categories.
- Inspect Samsung One UI Home and Android SystemUI package metadata.
- Capture task/window/display associations with system-decoration and IME-target filter terms.
- Inspect WindowManager display policy and StatusBar service state.
- Read the statusbar shell help output to discover supported commands without invoking state-changing operations.
- Retain display size/density queries as read-only.

## Safety and interpretation

- No command in this phase writes display size, density, display settings, status bar state, or task placement.
- cmd statusbar help is help output only; no expand/collapse/disable command is invoked.
- HOME Activity placement, SECONDARY_HOME resolution, system decorations, and SystemUI window creation are separate facts. Diagnostics must not infer one from another.
- AOSP configuration interfaces such as per-display system-decoration settings and display-window listeners are not general third-party app APIs. If the Samsung build does not expose an authorized shell path, the app must report that limitation instead of pretending it can enable native SystemUI on the cover screen.

## Next implementation decision

Use the F731N folded-state report to determine whether Display 1 supports system decorations, whether Samsung has a SECONDARY_HOME component, and whether status/navigation/notification/keyguard windows are attached to Display 1. Then choose the next route: supported OEM mechanism, authorized shell route, or a documented platform permission boundary.
