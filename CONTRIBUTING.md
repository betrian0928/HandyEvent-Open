# Contributing to HandyEvent

欢迎提交可复现的问题、设备兼容报告、文档、测试和范围清晰的Pull Request。

## 开始之前

以下改动请先创建issue讨论：

- 新事件相机或板卡协议；
- USB/RAW数据路径；
- 文件格式或兼容性变化；
- 大型算法、依赖或UI重构。

## 本地检查

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug
```

涉及真实设备时，请记录手机、Android版本、相机、固件、供电方式、测试时长和会话完整性
结果。性能结果按 [docs/PERFORMANCE.md](docs/PERFORMANCE.md) 的定义报告。

## 代码边界

- 传输、预览和算法改动应拆分为独立提交；
- 异步消费者必须明确拥有自己的输入数据；
- 新队列必须有界，并提供过载行为；
- 未验证设备保持fail-closed；
- 设备相关改动需要真实硬件验证；
- 新增纯计算逻辑应包含单元测试。

## 新设备

使用 [Device support模板](.github/ISSUE_TEMPLATE/device-support.md)，并阅读
[设备兼容性](docs/DEVICE_COMPATIBILITY.md)。传感器、分辨率或VID/PID相同不足以证明板卡
协议兼容。

## 第三方内容

不要提交来源或再分发许可不明确的模型、数据集、抓包、固件、论文、图片、字体或厂商代码。
新增依赖和资产时同步更新 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## Pull Request检查

- [ ] 改动范围和用户影响已说明；
- [ ] 相关测试已通过；
- [ ] 没有密钥、序列号、私人录制或本机路径；
- [ ] 设备相关行为有真实硬件记录；
- [ ] 新依赖和资产包含来源与许可；
- [ ] 用户文档和兼容矩阵已同步更新。
