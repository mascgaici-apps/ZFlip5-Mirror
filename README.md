# ZFlip5 Mirror

Galaxy Z Flip5 的系统显示路由与外屏独立参数实验项目。

## 当前阶段：0.8.1-shizuku-diagnostics-fix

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
- 增加 cmd window help 与 Display 0–3 的 wm size / wm density 只读查询，区分面板模式、系统覆盖尺寸和覆盖密度。
- 本阶段仍不自动修改系统分辨率/DPI；只有确认设备实际显示 ID、原始值、权限与安全恢复路径后，才设计自动适配.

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
- wm size 与 wm density 仅查询当前物理值/覆盖值，不传入新尺寸或新密度；不运行 task move、display move 或任何系统修改命令.
- Shizuku 未运行或未授权时，普通诊断照常工作；所有输出仍汇总到同一个“复制全部诊断信息”结果中。
