# ZFlip5 Mirror

Galaxy Z Flip5 的系统显示路由与外屏独立参数实验项目。

## 当前阶段：0.4.0-display-routing

- 不再使用 MediaProjection 作为主要显示路径。
- 枚举 Android Display，读取显示 ID、名称、状态、尺寸、DPI、刷新率、旋转与 flags。
- 读取当前 Activity 实际运行的 Display ID 与窗口逻辑边界。
- 使用 Android ActivityOptions.setLaunchDisplayId() 尝试将本应用 Activity 直接启动到外屏。
- 一键复制完整诊断信息，方便真机反馈。
- 本阶段不自动修改系统分辨率/DPI，也不宣称能够强制改变 Samsung 的内外屏物理路由。

## 正式签名

所有可交付测试 APK 必须使用同一份 Android keystore 签名。GitHub Actions 需要配置以下 Repository Secrets：

- `ANDROID_KEYSTORE_BASE64`：JKS/PKCS12 keystore 文件的 Base64 内容。
- `ANDROID_KEYSTORE_PASSWORD`：keystore 密码。
- `ANDROID_KEY_ALIAS`：签名 key alias。
- `ANDROID_KEY_PASSWORD`：签名 key 密码。

密钥文件和密码不得提交到仓库，也不要粘贴到聊天中。配置位置：GitHub 仓库 → Settings → Secrets and variables → Actions → New repository secret。

如需生成 Base64，可在本地对 keystore 文件执行：
`base64 -w 0 your-release-key.jks`
Windows PowerShell 可使用：
`[Convert]::ToBase64String([IO.File]::ReadAllBytes("your-release-key.jks"))`

务必备份 keystore 和密码。以后所有版本必须使用同一签名密钥，否则 Android 将拒绝覆盖安装更新。

## 构建

JDK 17、Gradle 8.11.1、Android Gradle Plugin 8.10.1、compileSdk 36。
正式包：`gradle assembleRelease`（必须提供签名环境变量）。

## 真机测试

1. 打开应用，点“刷新显示器诊断”。
2. 点“复制全部诊断信息”，把剪贴板内容直接粘贴回对话。
3. 折叠和展开手机分别采集一次诊断。
4. 在外屏点“尝试在外屏直接启动本应用”，确认新页面实际运行的 Display ID；失败后复制诊断信息。

注意：ActivityOptions 的外屏启动能力由设备是否支持副显示器 Activity、Display 的公开/私有属性及系统策略共同决定。测试本应用成功，不等于任意第三方应用都能被强制迁移到外屏。
