# Z Flip5 Mirror

目标：在不 Root、不刷机的前提下，进入专用模式时，尽可能让 Z Flip5 原本由内屏承载的画面在外屏显示，并由外屏触摸操作对应的内屏界面；退出时恢复进入前的显示与设备状态。

## 开发原则

- 首要目标是原生内屏画面与交互，不是启动器、桌面或应用卡片。
- 允许画面按比例缩小并居中显示，保留留白，不强制铺满外屏。
- 分辨率、密度、折叠设备状态均动态探测，不硬编码设备状态编号。
- 所有临时变更必须先保存原始状态，并有退出恢复、异常恢复和恢复日志。
- 不 Root、不刷机。系统级操作优先评估 Shizuku 的 ADB shell 权限；逐项验证 shell UID 在目标系统版本上的实际授权。
- 一次只推进一个可验证的关键环节。没有真实设备验证，不宣称功能成功。

## 目标设备

- 首要：Samsung SM-F731N，Android 16 / API 36 / One UI 8.5。
- 兼容目标：Samsung SM-F7310，Android 15 / API 35 / One UI 7。

## 阶段路线

1. **特权通道与安全快照**：Shizuku UserService、Shell UID 识别、显示尺寸/密度原值读取、设备状态读取、快照持久化及回滚命令预生成。
2. 临时双屏状态引擎：验证设备状态覆盖权限、状态切换结果、显示器状态变化和安全恢复。
3. **系统显示路由**：验证 DeviceStateToLayoutMap / LogicalDisplayMapper 在设备状态变化时如何把逻辑显示器关联到内外屏；优先让系统默认显示直接落到外屏，不把画面捕获作为首选。
4. 第二显示目标：研究内屏保持点亮、外屏作为第二显示目标承载同一原生内容的可行性；优先系统镜像/SurfaceControl 路径，再评估 MediaProjection 实时帧管线作为兼容后备。外屏保持纵横比、居中与留白。
5. 反向触控：外屏坐标映射到内屏坐标，先实现单指点击/滑动/长按，再评估多点触控。
6. 自动化生命周期：进入/退出、崩溃恢复、重启后的恢复提示、权限状态和日志。
7. 设备兼容与签名发布：先在 F731N 实机验证，再适配 F7310；正式 APK 必须沿用用户提供的既有签名材料，材料不可访问时先说明，不擅自换签。

## 当前实现状态（1.4.6 / versionCode 36）

- 已接入 Shizuku API 13.1.5 和 Provider。
- 已建立 AIDL + Shizuku UserService 特权执行通道。
- Shell 命令采用白名单；包含受限的设备状态切换/恢复命令，以及只读的 wm、dumpsys display、dumpsys window displays、SurfaceFlinger display-id 和 InputManager 诊断。
- 已增加显示参数快照本地持久化，并生成恢复命令预览；读取失败时禁止生成可能误清除用户设置的重置命令。
- 已增加应用图标。
- 已增加显式的“切换为系统展开状态”和“恢复进入前设备状态”操作；切换前持久化原始状态，退出恢复时核验原始 override 是否恢复。
- 新增 SurfaceFlinger 物理显示器镜像实验：运行时读取物理显示器 ID，用户确认枚举顺序后调用 Android 16 SurfaceFlinger transaction 1044 尝试将第一物理显示器镜像到第二物理显示器；提供显式停止镜像操作，并持久化目标物理显示器 ID；停止时向 SurfaceFlinger 1044 号事务传入该目标物理显示器 ID，以关闭对应镜像，避免无目标 ID 时误关闭其他镜像。命令送达不代表画面成功，必须由真机观察确认。Android 15 / 三星定制系统可能不支持该事务。
- 切换前后自动采集 DisplayManager、dumpsys display、WindowManager displays、SurfaceFlinger 物理显示器 ID / 合成层、InputManager viewport、DeviceStateManager 内部状态、USB/Type-C 连接状态、cmd display 帮助、screenrecord 与 screencap 的显示选择参数，用于分析逻辑显示器到物理屏幕的映射、触控路由与有线视频能力。
- 本版本修复了 DeviceStateManager 与 Display.uniqueId 对非公开 SDK API 的直接编译引用，改为反射探测并允许缺失。
- 外屏触控转发改用 Android 13+ 的 TouchInteractionController：按逻辑显示器 ID 单独注册面积较小的外屏控制器，普通触摸默认请求系统继续处理；只有用户显式开启映射模式、且本应用记录了镜像目标时，才将单指触摸按等比居中区域映射到较大的内屏。停止镜像会自动关闭映射。该路径基于公开 API，但仍需在三星 One UI 7/8.5 真机验证；当前仅支持单指手势；触摸坐标转换已抽离为 fit-center 映射器，并增加 Z Flip5 外屏 748×720 到内屏 1080×2640 的单元测试。遇到多指手势时不注入残缺的单指动作，而是清理当前手势并委派系统。显示器旋转发生变化时会重建控制器；若内外屏旋转角度不一致则拒绝注册触控转发，避免错误坐标操作。旋转角度不一致时的坐标变换、多指转发尚未实现。
- 1.4.5 的 Kotlin 源码预编译已通过。1.4.6 新增坐标映射单元测试并已加入 CI；签名校验已改为使用历史 1.3.1 成功构建所验证的组织证书指纹 551159e9…；后续构建将再次核验签名并运行坐标映射单元测试。SurfaceFlinger 镜像事务是否被三星固件接受、是否实际把内屏画面送到外屏，仍需设备运行验证。

## 测试 APK 的签名与覆盖安装约束

- applicationId 固定为 com.zflip5.mirror。
- 之前组织正式证书 SHA-256：9379033c99520d6c90db4d220a1f0872ad92de695539d8ab0e8863229059095f。
- versionCode 从历史版本 18 持续递增，确保系统允许升级。
- GitHub Actions 从组织 Secrets 读取 SIGNING_KEYSTORE_BASE64、SIGNING_STORE_PASSWORD、SIGNING_KEY_ALIAS、SIGNING_KEY_PASSWORD；签名后必须核验 SHA-256 与上述指纹完全一致，失败则不发布 APK。
- 禁止把 debug APK 或不同证书签名的 APK 交付为可覆盖安装测试版。

## 关键限制

Android 的 wm 命令支持按 Display ID 覆盖显示尺寸和密度；DeviceStateManager shell 命令可列出支持状态并请求临时状态覆盖。但设备状态编号及其在三星固件上的实际效果必须从设备动态读取。设备状态覆盖不保证三星一定同时点亮内屏和外屏，也不保证折叠后内屏物理显示管线仍然可用。

Android AOSP 的 LogicalDisplayMapper 会根据设备状态及显示布局配置，把逻辑显示器关联到物理显示设备；该映射属于系统服务内部机制，普通 APK 没有公开 API 可以任意改写。优先通过 DeviceStateManager 状态切换触发系统自身的映射更新，并用 dumpsys / SurfaceFlinger / InputManager 验证结果。若物理映射不能改变，则转向系统镜像 SurfaceControl / mirror display；再检查 screenrecord/screencap 是否可指定内屏；若系统权限仍受限，才使用 MediaProjection 实时帧作为后备。Shizuku ADB shell 权限不等于 Root，也不代表能修改只读的系统显示布局配置。


## Z Flip5 USB-C 与外接显示能力说明

- Samsung 官方产品资料列出 Z Flip5 USB Type-C / USB 3.2 Gen 1，但官方 DeX 兼容说明将此前 Z Flip 型号排除在有线 DeX 外。
- Samsung Members 对 Z Flip5 Type-C 转 HDMI 镜像的答复存在相互矛盾的社区信息；不能仅凭 USB 3.2 标识推断一定支持 DP Alt Mode。
- 本版本增加 `dumpsys usb` 与系统显示命令诊断，但 Android USB 服务不一定会暴露 DP Alt Mode 的全部链路状态。是否有线视频输出仍需以设备与适配器实测为准。
- 即使手机 Type-C 能输出到外接显示器，也不代表可以把该信号直接回接到机身自己的盖屏；机身盖屏是内部显示设备，仍需系统显示路由或软件显示管线。
