# Phase 1 implementation notes

## Implemented
- Native Kotlin Android application skeleton (application ID: `com.zflip5.mirror`).
- Runtime DisplayManager enumeration: display ID, name, state, real dimensions, density, mode refresh rate, rotation and flags.
- User-mediated MediaProjection consent flow.
- MediaProjection foreground service with notification and explicit stop action.
- ImageReader-based frame acquisition and bitmap conversion.
- Secondary-display Presentation renderer; chooses an active non-default display at runtime rather than assuming a fixed ID.
- GitHub Actions debug APK workflow targeting Android SDK 36 and JDK 17.

## Not yet implemented
- Samsung-specific inner-panel capture independent of Android's currently exposed capture source.
- Fold-state-aware source switching and reliable capture continuation after the inner panel powers down.
- Touch injection / accessibility gesture forwarding / Shizuku bridge.
- Hardware-accelerated low-latency rendering and sustained frame pacing.
- Release signing and a signed installable APK.

## First-device evidence required
On SM-F731N, collect diagnostics in both unfolded and folded states. Record whether Display 1 remains present and ON, whether the Presentation appears on the cover display, and whether the capture frame counter continues after folding. A MediaProjection session may capture the currently exposed logical display rather than a physically isolated inner panel; the test determines what this firmware actually exposes.
