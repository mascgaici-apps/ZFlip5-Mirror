# Phase 11 — Controlled task migration and concurrent-state experiment

## 1.0.0 (versionCode 17)

1. Task inventory: collect ActivityManager stack/task and focused-window evidence through Shizuku.
2. Isolated task: launch a dedicated TaskProbeActivity in its own document task. It contains no user data and can be closed independently.
3. Bounded DeviceState experiment: dynamically resolve the firmware state named CONCURRENT_INNER_DEFAULT, schedule a 30-second shell watchdog to issue DeviceState reset, then request the state. A manual immediate reset control is also provided.
4. Task migration: accept only a task ID obtained from Android's own app-task inventory for TaskProbeActivity; verify the target display reports non-zero physical size; resolve rootTaskId; issue am display move-stack; then collect post-command task evidence.
5. System UI gate: inventory includes Secondary HOME resolution and SystemUI/window evidence. App-task migration is not treated as HOME/SystemUI migration.

## Safety

- No resolution, density, scaling, SurfaceControl mirroring, or input injection.
- DeviceState request is opt-in and dynamically resolves the exact state name. The UI uses a 30-second watchdog and offers manual reset.
- Task migration is restricted to this app's isolated TaskProbeActivity; it will not target arbitrary third-party tasks.
- A successful command is not proof that the window is visible or touchable. Real-device verification remains required.
- No emulator test is represented as a physical-device test.

## References

- DeviceState shell implementation: https://android.googlesource.com/platform/frameworks/base/+/master/services/core/java/com/android/server/devicestate/DeviceStateManagerShellCommand.java
- ActivityManager shell task/display commands: https://android.googlesource.com/platform/frameworks/base/+/master/services/core/java/com/android/server/am/ActivityManagerShellCommand.java
