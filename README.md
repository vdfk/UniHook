# UniHook

基于 Modern Xposed API 的 LSPosed 模块，支持 Android 12L+ (minSdk 32)。

## 功能

- **Microsoft Edge (Stable / Beta / Dev)**：

修复被破坏的 CRX 侧载。

- **系统设置** *（仅在 HyperOS 4 CN ROM 上测试，不适用于其他系统）*：

在已连接 Wi-Fi 详情页增加「断开连接」选项，允许在不关闭设备 Wi-Fi 的前提下断开当前网络。

- **系统界面** *（仅在 HyperOS 4 CN ROM 上测试，不适用于其他系统）*：

控制中心 Wi-Fi 快捷列表点击已连接/正在连接的网络断开连接。

为焦点通知添加可清除状态，在清除所有消息时同步清除。

- **系统桌面** *（仅在 HyperOS 4 Rust/Flutter 桌面测试，不适用于旧版 Java 桌面）*：

长按最近任务卡片二级菜单的设置按钮打开原生设置（按住 400ms 震动反馈并直接跳转原生应用信息页）。

点击最近任务卡片上方的应用名进入应用详情页。

- **CASIO WATCHES**：

强制使用游客模式：允许在不登录账号的情况下添加、查看并控制手表。

## 构建

需要 JDK 21 与 Android SDK（Platform 37）：

```shell
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

Release 构建需在 `app/keystore/` 下提供 `androidkey.jks` 与 `keystore.properties`（配置见 `app/keystore/keystore.properties.example`）。