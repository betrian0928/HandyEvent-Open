# HandyEvent 架构说明

本文只描述稳定的模块边界和扩展入口。内部实现以源码与测试为准。

## 设计目标

HandyEvent 把手机作为事件相机的便携主机，优先保证采集会话可记录、可检查、可导出，
同时为预览和端侧算法提供受控的数据入口。

核心原则：

1. RAW录制与交互式处理隔离；
2. 设备能力由明确的配置描述，不根据传感器名称猜测板卡协议；
3. 回调数据的所有权清晰，异步消费者不持有可复用上游数组；
4. 预览与算法采用有界队列，避免无界内存增长；
5. 算法关闭时不加载模型，也不复制事件批。

## 数据流

```text
Android USB Host
    │
    ▼
UsbReader ───────────────────────────────► RAW writer
    │                                        │
    │                                        └──► session + integrity metadata
    ▼
bounded preview queue
    │
    ▼
Evt3Decoder
    │
    ▼
EventStreamRepository
    ├──► EventRenderer / OpenGlEventBackend
    ├──► AlgorithmCoordinator
    ├──► calibration consumers
    └──► experimental event–RGB processing
```

## 模块索引

### 设备与传输

| 文件 | 职责 |
|---|---|
| `DeviceProfile.kt` | 已知设备身份、几何与能力描述 |
| `DeviceCompatibility.kt` | 兼容级别判断与诊断报告 |
| `CameraControlAdapter.kt` | 可选硬件控制接口与进程内注册表 |
| `UsbReader.kt` | USB请求、录制写入和会话完整性计数 |
| `Evt3Decoder.kt` | EVT3事件与时间戳解码 |
| `EventStreamRepository.kt` | 连接状态和解码事件分发 |

### 预览与回放

| 文件 | 职责 |
|---|---|
| `EventRenderer.kt` | 事件画面状态与Canvas渲染 |
| `OpenGlEventBackend.kt` | OpenGL事件渲染后端 |
| `PreviewFragment.kt` | 主预览、录制入口和叠加层 |
| `PlaybackEngine.kt` | RAW按传感器时间轴回放 |
| `GalleryFragment.kt` | 会话浏览、选择和管理 |

### 录制与数据

| 文件 | 职责 |
|---|---|
| `RecordingManager.kt` | 会话目录、RAW头、元数据与结束状态 |
| `CaptureConfig.kt` | 可序列化的采集配置 |
| `ImuCollector.kt` | 手机IMU采集 |
| `RgbCameraRepository.kt` | CameraX RGB帧共享入口 |
| `ExportHelper.kt` | ZIP和Android系统分享 |
| `WifiFileServer.kt` | 用户主动开启的局域网下载 |

### 算法

| 文件 | 职责 |
|---|---|
| `AlgorithmContracts.kt` | 算法状态、输入与结果契约 |
| `AlgorithmCoordinator.kt` | 算法生命周期、线程和结果发布 |
| `LatestEventBatchMailbox.kt` | 两槽、latest-wins事件批所有权 |
| `VibrationFrequencyProcessor.kt` | 主频检测处理器 |
| `VibrationFrequencyEstimator.kt` | 纯计算频率估计 |

### 标定与几何

| 文件 | 职责 |
|---|---|
| `CalibrationManager.kt` | 标定数据采集与OpenCV求解 |
| `CalibrationQuality.kt` | 标定质量判据 |
| `RgbWarpToEvent.kt` | RGB到事件坐标映射 |
| `PreviewGeometryMapper.kt` | 传感器坐标到预览坐标映射 |
| `*CalibrationFragment.kt` | 内参、双目和交互式标定页面 |

### 实验性插帧

`VfiEngine.kt`、`EventFlowEngine.kt`、`VfiOfflineProcessor.kt` 和对应Fragment属于研究边界，
不参与USB/RAW录制的核心正确性承诺。后续神经网络应通过独立算法接口接入，并在录制结束后
进行首轮端侧推理验证。

## 扩展规则

### 增加事件算法

1. 实现独立处理器，不直接引用USB对象；
2. 从协调器接收拥有明确生命周期的事件批；
3. 使用有界队列并公开丢弃计数；
4. 结果携带传感器时间戳和源几何；
5. 在真实录制负载下验证RAW完整性不受影响。

### 增加相机

1. 先增加设备身份和能力描述；
2. 基于公开文档或明确授权资料实现独立 `CameraControlAdapter`；
3. 声明事件格式与传感器几何；
4. 完成连接、录制、重连和完整性回归；
5. 更新兼容矩阵后再开放连接。

本仓库不接受固件、抓包、NDA资料、来源不清的命令序列或受限制SDK源码。

## 测试边界

纯Kotlin测试覆盖解码、时间轴、配置、队列所有权、算法协调和完整性逻辑；Android测试
覆盖平台交互。任何涉及USB、相机供电或持续吞吐的改变仍需要真实设备回归。
