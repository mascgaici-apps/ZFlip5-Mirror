# Phase 9 — Per-display override capability (0.9.5)

## User test result

On SM-F7310 / One UI 7.0, the 0.9.4 attempt to launch the ordinary One UI HOME Activity on the cover display immediately returned to Samsung's native cover desktop. Treat this as a failed route, not a successful migration. The ordinary HOME launch path is no longer presented as the primary action.

## Why display overrides need a capability check

The user authorized temporary resolution/density changes while the feature is active, with restoration when it is disabled. This is technically distinct from moving the inner display's existing windows to the cover display.

AOSP has multiple command paths:
- Legacy `wm` client implementations historically call `setForcedDisplaySize(Display.DEFAULT_DISPLAY, ...)` and `setForcedDisplayDensity(Display.DEFAULT_DISPLAY, ...)`, even when newer help output or OEM wrappers may expose display selectors.
- The modern `cmd window` shell interface documents `size ... [-d DISPLAY_ID]` and `density ... [-d DISPLAY_ID]`.

On vendor firmware, query syntax, write semantics, and display-specific support must not be assumed identical. A read command returning values for Display 1 does not prove a corresponding write targets Display 1.

## 0.9.5 implementation

- Adds parallel read-only queries for `cmd window size -d N` and `cmd window density -d N`, Display 0–7.
- Retains legacy `wm size -d N` and `wm density -d N` queries for comparison.
- Captures both `cmd window help` and `wm help`.
- Removes the user-facing button that repeatedly requested the normal HOME Activity on the cover display after the reported One UI 7.0 fallback.
- No system settings are modified in this build.

## Safety gate before enabling temporary mode

A later transactional profile may only be enabled after:
1. The target cover display ID is stable and confirmed from independent system sources.
2. Modern `cmd window` size and density queries are demonstrably display-specific on that firmware.
3. The app captures exact pre-session size and density override state for both target and default displays.
4. Applying the profile is followed by readback verification; any mismatch immediately restores the captured values.
5. The app persists a recovery record and offers restoration after Activity/process restart; a service teardown must also attempt rollback.
6. No primary-display write is attempted as a fallback.

The initial profile should prefer density-only adaptation. Resolution changes are a separate experiment because the cover panel has a near-square physical aspect ratio while the inner panel is portrait; copying the inner panel's pixel dimensions would not make its UI layout fit the cover display.

## Current limitation

A display override can influence app resource metrics and layout compatibility. It cannot by itself migrate Samsung SystemUI, One UI Home, keyguard, notification shade, or already-running inner-screen windows to another physical display. Those require OEM/SystemUI display routing and window policy support.
