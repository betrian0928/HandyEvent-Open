# HandyEvent 快速开始

## 1. 构建

安装 JDK 21、Android Studio 和 Android SDK 36.1：

```bash
git clone https://github.com/betrian0928/HandyEvent-Open.git
cd HandyEvent-Open
./gradlew testDebugUnitTest lintDebug assembleDebug
```

Debug APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。

## 2. 了解公开版边界

开源核心没有内置商业相机控制适配器。USB 扫描和兼容报告可以工作，但设备只有在以下
条件全部满足后才允许连接：

- `DeviceProfile` 明确匹配；
- 对应 `CameraControlAdapterFactory` 已在启动时注册；
- 端点指纹与已验证配置一致。

缺少任一项时 App 会阻止初始化，不会尝试猜测厂商命令。

## 3. 开发算法

P0 主频检测位于 `VibrationFrequencyProcessor.kt`，由 `AlgorithmCoordinator` 在独立线程
运行。新增算法应实现 `EventAlgorithmProcessor`，使用有界输入，并保证关闭状态不加载
资源、不复制事件批。

## 4. 合规接入硬件

1. 仅使用公开文档、明确授权的 SDK 或你有权发布的协议实现；
2. 在 `DeviceProfile` 增加设备身份、几何和经过验证的端点；
3. 实现 `CameraControlAdapter` 并在应用启动时注册；
4. 完成初始化、录制完整性、断开和重连测试；
5. 更新设备矩阵与第三方声明。

不要提交固件、抓包、NDA 材料、USB 序列号或来源不清的厂商代码。
