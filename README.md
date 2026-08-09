# Decimen 光传（Android）

离线文件传输 · 喷泉码 · 屏幕对摄像头 · **无需网络**。

一份文件化作不停滚动的二维码动画，从一块屏幕飞到另一块屏幕。发送端播放动画二维码，接收端用摄像头逐帧捕获、解码、重组出完整文件——两台设备之间**没有任何网络路径**，也不需要配对或安装 App 之外的任何东西。

> ⚠️ 本目录是**原生 Android 应用**（Kotlin）。网页版的原项目在仓库根目录。

## 功能

- **发送**：选择文件（最大 256 MB）或粘贴文本 → 打包（gzip 智能压缩 + SHA-256）→ 喷泉码编码 → 动画二维码流
- **接收**：摄像头实时扫描 → 逐帧解码 → 喷泉解码 → SHA-256 验证后才交付，可保存文件/文本
- **录制 / 导入**：把二维码流录成 MP4 视频（`视频/Decimen/`），之后用"导入二维码视频"离线还原源文件——通过微信/U盘/云端传视频，在任何地方还原
- **传输设置**：速度（10–60 帧/秒）、每帧字节数（500–2952 B，决定 QR 版本与密度）、纠错等级（L/M/Q/H），改动即时重开流
- **关于**：版本号、GitHub 技术支持、开源地址

## 亮点

- **喷泉码（LT 码）**：发送端无限生成不同的帧，接收端收集任意 ~K×1.15 个不同帧即可还原。**丢帧只耗时间，不损坏正确性**，无需重传、无需握手
- **跨平台协议兼容**：帧协议与网页版 decimen.app 逐字节一致（黄金向量测试固定），可互传
- **性能**：发送端多线程并行编码 QR + 批量像素渲染；接收端用 zxing-cpp（原生 C++ 解码器，与网页版 WASM 同引擎）实时解码，视频导入走 MediaCodec + 原始缓冲回退，兼容各厂商硬件解码器
- **隐私**：不联网、不上传，数据只在你面前的光里流动。但屏幕上的内容任何摄像头都能拍到——这不是加密通道

## 安装

下载 `Decimen-0.8.3.apk` 传到手机，点击安装（需允许"未知来源"）。

要求：Android 8.0（API 26）及以上，需要摄像头权限。

## 从源码构建

环境：JDK 17、Android SDK（compileSdk 35）、Gradle 8.7。

```bash
cd android
./gradlew :app:testDebugUnitTest   # 跑黄金向量 + 单元测试
./gradlew :app:assembleRelease     # 产出 app/build/outputs/apk/release/app-release.apk
```

发布 APK 用 `keystore/release.jks` 签名（AGP 从 `gradle.properties` 读取 `RELEASE_STORE_*` / `RELEASE_KEY_*`）。**别丢这个 keystore**——丢了就无法覆盖升级。

### 目录结构

```
app/src/main/kotlin/app/decimen/
  core/       协议与算法（与网页版逐字节兼容）
    Protocol.kt        帧协议、文件容器、gzip、FNV/SHA-256、splitmix32
    Fountain.kt        LT 喷泉码编解码（dlog 逐字节确定性实现）
    FrameCapacity.kt   帧容量计算
    Snippet.kt        文本片段
    Progress.kt        传输进度估算
  send/       发送端
    SenderFragment.kt  文件/文本选择、设置、直播二维码流
    QrPlayerActivity.kt 全屏播放器 + 录制
    QrVideoRecorder.kt  H.264 编码（MediaCodec）
    QrStreamView.kt     QR 渲染 View
  receive/    接收端
    ReceiverFragment.kt 相机扫描 / 视频导入 / 还原
  AboutFragment.kt    关于页
```

## 线协议（v0.8.0+）

每帧 QR 内容为 22 字节头 + 数据块（little-endian）：

```
magic(0xD1 0x0C) sessionId(u16) seq(u32) k(u32) blockLen(u16) totalLen(u32) payloadFnv(u32)
```

- `k` 在 0.8.0 起从 u16 扩为 **u32**，使文件上限提到 256 MB。这是**不兼容旧版/网页版的破坏性变更**——发送与接收必须都用 0.8.0+
- 文件容器：`DCF2` 魔数 + 元数据（文件名、媒体类型、压缩标记、SHA-256）+ 数据

## 常见问题

- **扫不出/识别率低**：把发送端"每帧字节数"从 2952 降到 1465，速度降到 24–30；贴紧、对焦稳定、调亮屏幕
- **录制的视频还原不了**：确认录到自动停止；接收端"导入二维码视频"会显示 `已尝试 X 帧 · 解码 Y · 解出 Z 块`，据此判断是解码失败还是帧数不足
- **大文件内存不足**：256 MB 文件接收端还原时内存占用较高，低内存设备可能提示内存不足

## License

MIT — 详见根目录 LICENSE。

## 致谢

- **原网页版作者**：[Evan Crawley（Bash Alarmist）](https://github.com/bashalarmistalt/decimen-optical-transfer) —— 创造了这套屏幕对摄像头的喷泉码传输方案与网页实现，本安卓版基于其协议逐字节移植。
- **[bairm101](https://github.com/bairm101/decimen-guangxin)** —— 安卓版的移植、持续开发与**技术支持**：全程真机测试与反馈，推动了本应用的性能调优、设备兼容性修复（各厂商硬件解码器）、大文件支持与录制/导入等功能落地。

