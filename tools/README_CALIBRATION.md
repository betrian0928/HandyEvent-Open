# 标定工具

HandyEvent 提供应用内 ChArUco 标定和离线事件/RGB 联合标定两种入口。

## 应用内标定

日常使用优先选择应用内的“事件相机内参标定（ChArUco）”。在外置屏幕全屏打开：

```text
tools/charuco_pattern.html?freq=20&mode=darken
```

采集时让标定板覆盖画面的不同位置、尺度和倾角。应用会保存相机参数及质量指标。

## 离线联合标定

`calibrate_offline.py` 面向普通 9 × 6 内角点棋盘格数据，用于离线估计事件相机与手机 RGB 相机之间的相对位姿。

输入会话目录应包含：

- 事件流文件（`.raw` 或 `.dat`）；
- RGB 视频（`.mp4`）；
- 可选的会话元数据（文件名包含 `meta` 的 `.json`）。

安装依赖并运行：

```bash
python -m pip install metavision-core opencv-python numpy
python tools/calibrate_offline.py --session /path/to/calibration_session
```

脚本在会话目录生成 `calibration_result.json`，主要字段包括：

| 字段 | 含义 |
|---|---|
| `K_event`, `dist_event` | 事件相机内参与畸变参数 |
| `K_rgb`, `dist_rgb` | RGB 相机内参与畸变参数 |
| `R`, `T` | 事件相机坐标系到 RGB 相机坐标系的外参 |
| `rms_*` | 各阶段的重投影误差 |

建议使用至少 12 组有效姿态，并同时检查有效配对数量、视角覆盖范围和重投影误差。
