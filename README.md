# ZFlip5 Mirror

Galaxy Z Flip5 的系统显示路由与外屏独立参数实验项目。

## 当前阶段：0.6.0-hinge-observer

- 不再使用 MediaProjection 作为主要显示路径。
- 枚举 Android Display，读取显示 ID、名称、状态、尺寸、DPI、刷新率、旋转与 flags。
- 读取当前 Activity 实际运行的 Display ID 与窗口逻辑边界。
- 分别记录 Display 的真实显示密度与该屏幕应用资源密度，避免把物理 DPI 与应用资源 DPI 混为一谈。
- 使用 Android ActivityOptions.setLaunchDisplayId() 尝试将本应用 Activity 直接启动到外屏。
- 一键复制完整诊断信息，方便真机反馈。
- 本阶段不自动修改系统分辨率/DPI，也不宣称能够强制改变 Samsung 的内外屏物理路由。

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
