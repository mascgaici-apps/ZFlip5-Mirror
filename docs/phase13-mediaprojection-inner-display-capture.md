# Phase 13 — MediaProjection display capture proof of concept

Version: 1.2.0 (versionCode 19)

## Purpose

The prior experiment attempted to move an app task from the inner/default display to the cover display. The user confirmed that the independent test window never appeared on the cover display, although concurrent dual-screen mode could be enabled.

This phase tests a different layer: capture the system-selected full-screen display through the user-consented MediaProjection API and render the captured frames into a SurfaceView in a separate app Activity. The Activity is launched on the same display where the user opened PhoneBridge, allowing a cover-screen-launched instance to show the captured stream on the cover screen.

## Safety and permission boundaries

- Requires the Android system's explicit screen-capture consent for each session.
- Uses a MediaProjection foreground service as required by modern Android versions.
- Does not use hidden SurfaceControl APIs, root, privileged permissions, screen-size/DPI overrides, task migration, touch injection, or DeviceState overrides.
- Protected/secure windows may be blanked by Android.
- The preview is visual capture only; it does not route touch input back to the captured display.
- The capture source is the system-selected full-screen display. The public MediaProjection API does not let this app force the Samsung inner physical panel as the source by display ID. This experiment determines what the system actually supplies while folded.

## Device test

1. Install over the existing app; do not uninstall.
2. Open PhoneBridge on the cover display if Samsung allows it.
3. Open the inner-display capture / cover preview experiment.
4. Tap the request full-screen capture button.
5. In Android's system picker, choose the entire screen, not a single app window, then approve.
6. Keep the preview page open and fold the phone.
7. Observe whether the preview continues to show the inner-screen desktop/app, changes to the Samsung cover UI, freezes, or becomes black.
8. If finished, tap stop. Closing the experiment page also releases the projection and foreground service.

## Interpretation

- Inner-screen app/desktop remains visible: there is a viable pixel-capture path to investigate for a cover-screen renderer.
- Preview switches to cover UI: Samsung/Android is redirecting the logical default display content during fold; MediaProjection alone cannot preserve the hidden inner UI.
- Preview goes black/freezes: the source display may be powered down, capture may be revoked, or the OEM may block this route. Use the app status text and system behavior to distinguish.
- This does not yet implement native One UI HOME/SystemUI relocation or touch forwarding.
