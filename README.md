# ZFlip5 Mirror

Galaxy Z Flip5 的系统显示路由与外屏独立参数实验项目。

## 当前阶段：0.9.6-device-state-task-capability-probe

- 不再使用 MediaProjection 作为主要显示路径。
- 枚举 Android Display，读取显示 ID、名称、状态、尺寸、DPI、刷新率、旋转与 flags。
- 读取当前 Activity 实际运行的 Display ID 与窗口逻辑边界。
- 分别记录 Display 的真实显示密度与该屏幕应用资源密度，避免把物理 DPI 与应用资源 DPI 混为一谈。
- 使用 ActivityManager.isActivityStartAllowedOnDisplay() 对目标 Display 做系统策略预检，再通过 ActivityOptions.setLaunchDisplayId() 请求本应用 Activity 在外屏启动。
- 对照请求 Display ID 与新 Activity 实际运行的 Display ID，记录系统是否真正接受路由。
- 明确区分“新 Activity 在副屏启动”与“迁移已经运行的第三方 Activity/系统窗口”；后者尚未实现，也不能由该公开 API 推导。
- 一键复制完整诊断信息，方便真机反馈。
- 可选集成 Shizuku UserService，以 ADB shell 身份执行固定的只读系统查询，补充任务、窗口和显示信息。
- 修复 UserService 正常返回结果后，主动解绑触发断开回调覆盖结果的问题。
- 增加 cmd window help 与 Display 0–7 的 wm size / wm density 只读查询，区分面板模式、系统覆盖尺寸和覆盖密度。
- 增加系统默认 HOME Activity 解析、三星 One UI Home 包信息、窗口/任务和触摸显示关联的只读采集。
- 增加“尝试在外屏请求 One UI 原生桌面”实验：通过公开 ActivityOptions 请求系统 HOME 在外屏启动，并记录预检；必须以 Shizuku 任务/窗口诊断确认实际 Display ID，不能把请求成功当作系统桌面已迁移。
- 增加 Android Secondary HOME 解析、SystemUI 包信息、状态栏服务和 WindowManager per-display system-decoration 只读诊断。
- 目标是确认外屏是否具备系统桌面/系统栏所需的系统装饰支持，以及三星 SystemUI 是否为 Display 1 创建了对应窗口。
- 本阶段仍不修改系统显示参数、不写系统装饰配置、不注入触控；这些系统级配置通常需要 OEM/SystemUI 权限，不能由普通第三方 APK 假定可修改。

## 正式签名

本项目直接复用组织中其他 Android 项目已使用的正式签名，不生成新密钥、不要求重复上传。GitHub Actions 从组织级 Actions Secrets 读取：

- `SIGNING_KEYSTORE_BASE64`
- `SIGNING_STORE_PASSWORD`
- `SIGNING_KEY_ALIAS`
- `SIGNING_KEY_PASSWORD`

工作流会检查 keystore、alias、私钥密码，并核对 APK 证书 SHA-256 是否与组织现有正式证书一致。签名密钥只在 runner 临时目录使用，任务结束后清理。若 Actions 报告组织 Secret 不可用，应在组织 Secret 的 Repository access 中授权 `mascgaici-apps/ZFlip5-Mirror`，不需要重新创建或上传凭据。

所有测试交付 APK 必须使用同一正式密钥签名。以后所有版本必须使用同一签名密钥，否则 Android 将拒绝覆盖安装更新。

## 构建

JDK 17、Gradle 8.11.1、Android Gradle Plugin 8.10.1、compileSdk 36。
正式包：`gradle assembleRelease`（必须提供签名环境变量）。

## 真机测试

1. 打开应用，点“刷新显示器诊断”。
2. 点“复制全部诊断信息”，把剪贴板内容直接粘贴回对话。
3. 折叠和展开手机分别采集一次诊断。
4. 在外屏点“尝试在外屏直接启动本应用”，确认新页面实际运行的 Display ID；失败后复制诊断信息。

注意：ActivityOptions 的外屏启动能力由设备是否支持副显示器 Activity、Display 的公开/私有属性及系统策略共同决定。测试本应用成功，不等于任意第三方应用都能被强制迁移到外屏。


## 0.6.0 折叠姿态观测

- 前台监听 Android `TYPE_HINGE_ANGLE` 传感器，显示角度与合拢/中间/平展分类；传感器不可用时明确报告。
- 传感器仅用于观察折叠状态，不会控制物理屏幕或改变系统显示路由。


## 0.7.0 直接显示路由预检

- 对每个非默认 Display 记录本应用 Activity 启动预检结果。
- 发起外屏启动前检查系统是否声明支持副显示器 Activity，并调用公开 API 预检当前目标 Display。
- 只有预检允许时才提交 setLaunchDisplayId 请求；新启动的 Activity 会记录请求 ID 与实际 Display ID 是否一致。
- 这一步只验证系统允许的 Activity 启动目标，不会迁移已经运行的第三方窗口，也不会强制点亮内屏或切换三星物理显示链路。
- 如果预检不允许，保留拒绝原因，不尝试隐藏 API、猜测三星私有命令或修改分辨率/DPI。


## 0.8.1 Shizuku 只读诊断修正

- 在现有“刷新全部诊断（含 Shizuku）”入口中，可选请求 Shizuku 授权。
- 修正服务解绑时诊断结果被断开回调覆盖的问题。
- 授权后通过官方 Shizuku UserService 在 shell 身份下读取 `cmd activity help`、`cmd window help`、`wm size -d` / `wm density -d`（Display 0–3，只读）、`dumpsys activity activities`、`dumpsys window displays` 和 `dumpsys display` 的有限筛选结果.
- 仅用于确认当前固件暴露的任务/显示管理命令、任务所在 Display 与窗口焦点信息。
- wm size 与 wm density 仅查询当前物理值/覆盖值，不传入新尺寸或新密度；不运行 task move、display move 或任何系统修改命令。

## 0.9.0 原生 One UI HOME 路由实验

（0.9.3 在此基础上增加系统装饰与 SystemUI 诊断。）

## 0.9.3 One UI 系统界面路由诊断

- 在统一诊断中解析系统当前默认 HOME Activity，并读取三星 `com.sec.android.app.launcher` 包信息。
- 记录 One UI Home、SystemUI 相关 Activity/窗口与 Display 归属，并补充只读 `dumpsys input` 触摸设备/显示关联信息。
- 新增“尝试在外屏请求 One UI 原生桌面”按钮：对系统 HOME Intent 执行副显示器启动预检，再通过 `ActivityOptions.setLaunchDisplayId()` 发出一次受控请求。
- 请求不会修改系统参数；是否成功必须以系统任务和窗口实际 Display ID 为准。预检拒绝时不发起请求。
- 这不是强制迁移 HOME、SystemUI 或所有系统窗口的实现；用于验证三星固件是否允许公开 API 将原生 HOME 放到外屏。
- Shizuku 未运行或未授权时，普通诊断照常工作；所有输出仍汇总到同一个“复制全部诊断信息”结果中。
- 额外读取系统 SECONDARY_HOME 解析结果、com.android.systemui 包组件、dumpsys window policy、dumpsys statusbar 和 cmd statusbar help，用于区分桌面 HOME、SystemUI 状态栏/通知面板与显示器系统装饰支持。


### 0.9.3 — Shizuku-assisted dynamic display discovery

- Extends fixed read-only `wm size` / `wm density` inventory probes to display IDs 0–7.
- Parses the system-level display geometry returned by the Shizuku UserService and correlates it with public `DisplayManager` candidates.
- Allows route preflight to use a system-discovered display ID even when the app framework does not enumerate a `Display` object; ActivityManager policy preflight remains mandatory.
- Reports system-layer dimensions and the geometry-derived cover-display candidate in the unified diagnostics view.
- Still read-only: no display size/density changes, display power changes, task migration, screen capture, or input injection.


## 0.9.4 三星原生外屏 HOME / 状态策略诊断

- 针对已观察到的 `com.android.systemui/.subscreen.SubHomeActivity`，新增 Secondary HOME 候选解析与 SystemUI Cover Service 组件筛选。
- 新增只读 `dumpsys device_state`、`dumpsys power`，用于对照 CLOSED / OPENED 等折叠状态与三星 Flip 外屏电源策略。
- 新增 SubHomeActivity 任务/可见性专项采集，以及 SurfaceFlinger 物理显示端口、模式和图层线索。
- 所有数据仍汇总在原有统一诊断入口；所有新增 shell 命令均为固定只读查询，不启用/关闭显示器、不修改折叠状态、不修改 DPI/分辨率、不迁移任务、不注入触控。
- 这些诊断用来区分“外屏面板是否存在”“Activity 是否创建/绘制”“系统是否保持 Activity 可见”“外屏是否处于普通 ON 或 DOZE”等不同层次，避免把启动请求误当成原生外屏桌面已接管。


## 0.9.5 外屏显示参数接口核验

- 暂停在 One UI 7.0 上已实测失败的“请求普通 HOME Activity 到外屏”按钮，避免重复触发系统回退。
- 新增 Android `cmd window` 现代 WindowManager shell 接口与旧 `wm` 客户端的并行只读查询，覆盖 Display 0–7 的 size / density。
- 保留 `cmd window help` 与 `wm help`，对比固件实际支持的命令语法。
- 目的：确认外屏参数查询是否真的按 Display ID 生效，并判断 size/density 写入是否可能被旧客户端错误地路由到主屏。
- 本版本不执行任何尺寸、密度或 scaling 写命令；在验证外屏独立写入和可靠回滚之前，不启用临时修改。


## 0.9.6 DeviceState 与任务迁移能力核验

- 通过 Shizuku shell 身份只读采集 DeviceState 支持状态清单、当前状态、基础状态和命令帮助。
- 只读采集 Activity Manager shell 帮助与当前任务/窗口所属 Display，研究已运行任务跨屏迁移，而不是重新启动 Activity。
- 不执行状态覆盖、task/stack/display move、显示尺寸/DPI/scaling 修改、镜像或触控注入。
- 不硬编码其他机型的 DeviceState ID。下一阶段根据 731N / 7310 真机返回的状态名称、任务命令支持情况和显示映射，设计带超时自动恢复与手动恢复入口的受控实验。


## 1.0.0 受控任务迁移与并发状态实验

- 增加统一任务清单采集、独立 TaskProbeActivity、动态识别 CONCURRENT_INNER_DEFAULT 状态、30 秒自动恢复看门狗与手动 reset。
- 任务迁移仅允许本应用独立 TaskProbeActivity，并在迁移前核验目标 Display 尺寸；迁移后采集任务证据。
- 增加 Secondary HOME / SystemUI 核验入口；不将普通任务迁移成功等同于原生桌面迁移成功。
- 不修改分辨率、DPI、scaling，不执行录屏镜像或触摸注入；可见性、触摸与自动恢复必须在真机验证。
