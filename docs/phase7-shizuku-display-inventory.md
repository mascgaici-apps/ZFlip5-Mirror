# Phase 7 — Shizuku-assisted display inventory (0.9.3)

## Motivation

On SM-F7310 / Android 15, the 0.9.0 app-side DisplayManager enumeration showed only the default display, while the current app Activity was already on Display 1 at 748x720. Shizuku's read-only `wm size -d 1` independently reported a 748x720 display. This proves that app-side enumeration can be incomplete on this Samsung firmware.

## 0.9.3 implementation

- Expand read-only `wm size -d N` and `wm density -d N` probes from IDs 0–3 to IDs 0–7.
- Parse the existing fixed-command output in the app. Prefer an override size when present; otherwise use physical size. Keep density as a separate reported attribute.
- Derive cover-like candidates from aspect ratio and relative pixel area compared with the system default display; do not treat a numeric display ID as inherently internal or external.
- Merge candidates discovered through the public DisplayManager API with the Shizuku system inventory.
- Allow ActivityManager's display-start preflight and `ActivityOptions.setLaunchDisplayId()` to use the discovered numeric ID even when `DisplayManager.getDisplay(id)` returns null. The app reports this distinction explicitly.
- Include system-level dimensions and the geometry-derived candidate in the single unified diagnostic report.

## Safety and limits

All added commands are fixed read-only `wm size` / `wm density` queries. No `wm` write/reset command is issued. No display power control, task migration, MediaProjection, hidden API, or input injection is added. The ActivityManager preflight remains mandatory before any route request.

The geometry classifier is a candidate detector, not an authoritative physical-panel identity service. Unusual aspect ratios, display overrides, unavailable primary-display size, or Samsung's private-display policy may still prevent a reliable match. A successful preflight/request does not prove that Samsung has moved One UI HOME, SystemUI decorations, notifications, Quick Settings, or Keyguard.

## Next investigation

Compare the 0.9.3 unified report on both SM-F7310 Android 15 and SM-F731N Android 16. If the shell inventory finds the cover display while DisplayManager does not, investigate whether ActivityManager allows app launch on that ID and whether the target is private. If system-level display inventory itself omits the cover display, inspect Samsung's `SubHomeActivity` and display policy rather than guessing IDs or changing global display parameters.
