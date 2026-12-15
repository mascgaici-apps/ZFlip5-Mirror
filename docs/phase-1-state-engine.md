# Phase 1 — Temporary Dual-Display State Engine

## 本阶段交付目标

先建立一个可审计的状态引擎，不直接盲目切换任何设备状态。第一版只做读取、能力判断、快照、受控覆盖和回滚。

## 设备信息采集

需要记录：
- Build.MODEL、Build.VERSION.SDK_INT、One UI / build fingerprint。
- DisplayManager 返回的每个 Display：ID、uniqueId（若可用）、state、rotation、mode、real size、densityDpi。
- DeviceStateManager 可见的当前状态、基础状态、支持状态列表（若系统允许）。
- Shizuku 是否运行、server UID（2000 表示 ADB shell，0 表示 Root）、应用授权状态。
- 关键命令原始输出、退出码、时间戳。

## 只读命令探测

```sh
cmd device_state print-state
cmd device_state print-states
cmd device_state state
wm size
wm density
dumpsys display
dumpsys window displays
```

注意：不同 Android / OEM 版本的子命令可能不同。执行前先读取帮助或探测命令是否存在；失败只记录，不把失败解释为状态不存在。

## 临时覆盖命令（必须在快照后）

设备状态：
```sh
cmd device_state state <从本机 print-states 得到的候选编号>
cmd device_state state reset
```

显示尺寸与密度：
```sh
wm size <WIDTH>x<HEIGHT> -d <DISPLAY_ID>
wm density <DENSITY> -d <DISPLAY_ID>
wm size reset -d <DISPLAY_ID>
wm density reset -d <DISPLAY_ID>
```

不要把上面的候选状态编号或示例尺寸写死到应用中。每个候选状态必须经过设备能力校验和用户明确启动本轮模式后才可应用。

## 安全事务规则

1. 进入前生成唯一 sessionId，保存原始状态快照到持久化存储。
2. 每执行一条变更命令，记录命令、输出、退出码和完成时间。
3. 任何一步失败，立即按逆序回滚已经成功的变更。
4. 正常退出时先停止画面/触控通道，再恢复显示覆盖，最后解除设备状态覆盖。
5. 恢复不能只依赖 Activity 的 onDestroy；必须在应用下次启动时检测未完成 session 并提供恢复操作。
6. 不将设备状态重置到猜测值；只解除本应用发起的覆盖，并按快照逐项恢复。
7. 如果原先已有用户/系统覆盖，必须保留其原始值；不可简单执行 reset 覆盖用户已有设置。

## 核心验证问题

- F731N Android 16 的 Shizuku ADB shell 是否有权限执行 device_state state 请求？
- 三星实际支持的状态列表中，哪些状态代表展开、折叠或其他姿态？
- 请求候选状态后，内屏 Display 是否从 OFF 变为 ON？外屏是否仍 ON？
- 折叠姿态被覆盖时，物理铰链传感器与三星显示策略是否会再次覆盖请求？
- 两个 Display 的任务/窗口归属是否发生迁移？
- 在每个候选状态退出或命令失败时，能否可靠恢复原状态？

## 验收标准

本阶段只有在以下项目全部有真实设备证据时才算通过：
- 原始快照可读取并保存。
- 支持状态列表可读取，状态编号不硬编码。
- 至少一个候选状态可安全请求并可检测结果。
- 恢复操作可将状态恢复到进入前状态。
- 分辨率/密度覆盖可按 Display ID 独立设置和恢复。
- 失败注入测试不会留下未恢复的显示覆盖。
