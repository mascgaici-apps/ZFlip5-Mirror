# Independent display-state module

This Android library is deliberately isolated from the mirror runtime.

## First milestone: read-only discovery

- Enumerates displays exposed by Android DisplayManager.
- Attempts read-only discovery of DeviceStateManager posture states.
- Separates fold/posture information from physical display power/routing capability.
- Exposes a controller boundary for future transitions.
- Rejects all mode-change requests until a device-specific, authorized backend is verified.

## Safety boundary

This module does not import or call mirror services, SurfaceControl, screen projection,
touch injection, shell command execution, display-size overrides, or density overrides.
It does not change the inner or cover display state.

Do not implement a transition backend until the supported Samsung/One UI mechanism
has been verified on the target SM-F731N and a rollback path has been tested.


## Build status

The module is included as an app dependency so the normal release compilation validates its Kotlin sources. Validation artifacts are not install candidates; the app version remains unchanged until a separately authorized integration build.
