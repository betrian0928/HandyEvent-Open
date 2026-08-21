# HandyEvent

[English](README.en.md) · 简体中文

**HandyEvent** 是面向事件相机的 Android 现场采集与端侧算法框架。它把 EVT3 解码、
实时预览、RAW 会话、手机 RGB/IMU、标定、回放、导出和算法运行入口放进一台手机。

> 本仓库是设备中立的开源核心。它不包含任何相机厂商的专用启动序列、私有控制协议、
> 固件或受限制 SDK。实时相机连接必须通过来源和授权清晰的
> `CameraControlAdapter` 接入；没有适配器时 App 会安全阻止初始化。

## 主要能力

| 模块 | 当前能力 |
|---|---|
| 采集框架 | Android USB Host、异步事件流读取、可插拔相机控制边界 |
| EVT3 | RAW 保存、时间戳展开、实时解码与回放 |
| 预览 | Canvas/OpenGL 渲染、旋转、时间窗口和显示模式 |
| 会话 | 可选 RGB/IMU、元数据、完整性状态、分享和局域网导出 |
| P0 算法 | 事件主频检测；开发样机上的风扇试验覆盖约 40–170 Hz |
| 标定 | 事件内参、RGB 内参、事件–RGB 双目标定、闪烁 ChArUco 工具 |
| 研究接口 | 有界算法队列、事件–RGB 处理与插帧实验模块 |

## 公开版硬件边界

- Android 7.0 及以上并支持 USB Host/OTG；
- `DeviceProfile` 可描述 USB 身份、几何、事件格式和板卡传输类型；
- 仓库仅保留基于公开 OpenEB 信息的 EVK4 识别项，未内置其 Treuzell 适配器；
- 未知设备只生成诊断报告，不会因为传感器或端点相似就收到控制命令；
- 任何新增适配器都必须说明协议来源、再分发权和真实硬件测试范围。

因此，当前开源快照主要用于代码审阅、算法开发和合规的硬件适配，不代表下载后即可驱动
某一款商业相机。详见 [设备兼容性](docs/DEVICE_COMPATIBILITY.md)。

## 架构

```text
CameraControlAdapter (separate, optional)
              │
Android USB capture ─────────────► RAW session writer
              │
              └─► bounded preview queue ─► EVT3 decoder ─► renderer
                                                   │
                                                   └─► algorithm coordinator
```

控制面与数据面分离：厂商相关初始化只存在于适配器边界，USB 数据接收、录制、解码、预览
和算法框架保持设备中立。模块说明见 [架构文档](docs/ARCHITECTURE.md)。

## 构建

推荐环境：JDK 21、Android Studio、Android SDK 36.1。

```bash
git clone https://github.com/betrian0928/HandyEvent-Open.git
cd HandyEvent-Open
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

主要依赖：AndroidX / CameraX、OpenCV 4.10、Material Components。

## 算法开发

P0 频率检测通过 `AlgorithmContracts` 和 `AlgorithmCoordinator` 接入，与 USB/RAW 回调
隔离并采用 latest-wins 有界输入。新增算法不应阻塞采集线程，也不应持有上游复用数组。
详情见 [架构文档](docs/ARCHITECTURE.md)。

## 项目状态

- **可复用核心**：EVT3 解码、预览、RAW 会话、回放、导出、完整性元数据；
- **实验功能**：频率估计、标定、事件–RGB 融合与插帧；
- **外部边界**：商业相机控制适配器、固件与厂商 SDK 不在本仓库发布。

HandyEvent 是研究与现场验证工具，不是校准计量或安全关键设备。

## 文档

- [快速开始](docs/GETTING_STARTED.md)
- [架构说明](docs/ARCHITECTURE.md)
- [设备兼容性](docs/DEVICE_COMPATIBILITY.md)
- [性能口径](docs/PERFORMANCE.md)
- [贡献指南](CONTRIBUTING.md)
- [第三方声明](THIRD_PARTY_NOTICES.md)

## 许可证

原创 HandyEvent 代码按 [GPL-3.0-only](LICENSE) 发布。第三方依赖、硬件适配器、数据、
厂商资料和商标继续受各自条款约束；参见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
