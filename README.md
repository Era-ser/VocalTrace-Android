# 声迹 · VocalTrace (Android)

离线运行的 Android（Jetpack Compose + Material 3）人声分离、歌唱音高识别、吉他和弦/节奏分析、歌词对齐与实时测音练习应用，提供 **Lite 轻量版（23.8 MB）** 与 **Full 完整版（409.7 MB）** 两种构建风味。

> Offline Android vocal pitch tracker, live microphone & system audio playback capture (`AudioPlaybackCapture`) monitor with scale reference lines, guitar chord/strum analysis, synced lyrics & reference score overlay.
>
> 🖥️ Windows 桌面版请见配套仓库：[Era-ser/VocalTrace](https://github.com/Era-ser/VocalTrace)

## Lite 轻量版 vs Full 完整版

| 特性 | Lite 轻量版 (`lite`) | Full 完整版 (`full`) |
| --- | --- | --- |
| APK 体积（`arm64-v8a`） | **23.8 MB** | **409.7 MB** |
| 内置模型 | 仅 `swift-f0.onnx`（132 KB） | `swift-f0.onnx` + `Kim_Vocal_2.onnx` + `rmvpe_int8_static.onnx` + `SenseVoiceSmall` |
| 实时测音（麦克风 / 系统内录） | 纯 YIN 极低延迟 + 音阶参考线 | 同左 |
| 歌曲人声分离与音高识别 | DSP 谐波人声增强 + SwiftF0 + YIN | UVR-MDX-NET 分离 + RMVPE + SwiftF0 + YIN |
| 歌词对齐 | 声学起音 + 音符边界对齐 | 声学对齐 + SenseVoiceSmall 多语种 CTC 强制对齐/听写 |
| 吉他和弦 / BPM / 扫弦 / Capo | 完整支持 | 完整支持 |
| 对照谱叠加 & MIDI 导出 | 完整支持 | 完整支持 |
| 隐私与联网 | 完全离线，无 `INTERNET` 权限 | 完全离线，无 `INTERNET` 权限 |

## 核心功能

- **实时测音（麦克风 & 手机系统内录）与音阶参考线**：
  - 纯 YIN 极低延迟实时追踪麦克风人声（85–3000 Hz 带通滤波 + 滞回能量门限 + 20 ms 分块）。
  - 基于 Android **`AudioPlaybackCapture`（`MediaProjection` 前台服务）** 实时捕获手机内其他应用播放的系统声音；默认开启「**内录快速人声分离**」（Hann 分析 + Tukey 平顶窗重建、谐波显著度与八度保护），可随时热切换回原始混音。
  - 支持「**双路跟唱（内录 + 麦克风）**」（金色宽带/菱形 ◇ = 手机内录，青/红/蓝细线/圆点 ● = 你的麦克风）、实时「**双路八度等效（忽略 ±12 半音）**」开关（切换即重算评分）以及「**跟唱延迟补偿（0–300 ms）**」。
  - 实时 `-50¢ .. +50¢` 音分调音条，支持自然大调 / 自然小调 / 大调五声 / 小调五声 / 十二半音 × 12 调参考线。
- **高稳定离线 AI 推理**：锁定 `onnxruntime-android:1.19.2`（无 `TelemetryInitializer` 启动 `ContentProvider` 闪退，不含 `INTERNET` / `ACCESS_NETWORK_STATE` 权限），内置崩溃日志记录（`last_crash.txt`）。
- **宽屏 / 全面屏横竖屏自适应**：针对 OPPO Find X9s（`2760×1256`、`~2.20:1` 超长屏，`android.max_aspect=2.4`）优化横竖屏排版与触控交互。
- **完整吉他与歌词练唱工作流**：72 种和弦识别、BPM 与扫弦方向/力度检测、Capo 智能推荐、增强 LRC / ASS / MusicXML 歌词解析、标准对照谱导入叠加与单/双轨 MIDI 导出。

## 快速开始

### 方式一：下载已签名 APK（推荐）

从 [GitHub Releases](https://github.com/Era-ser/VocalTrace-Android/releases) 下载对应版本的 APK（要求 Android 8.0+ / API 26+，`arm64-v8a`）：

- **轻量推荐**：`VocalTrace-v2.3.3-lite-oppo-findx9s.apk`（`23.8 MB`）
- **完整 AI 版**：`VocalTrace-v2.3.3-full-oppo-findx9s.apk`（`409.7 MB`）

### 方式二：从源码编译

环境要求：JDK 17、Android SDK 34（Gradle 8.7 / AGP 8.5.2 / Kotlin 1.9.25）。仓库已跟踪 `app/src/main/assets/models/swift-f0.onnx`（132 KB），**Lite 版克隆后即可直接构建**；Full 版需先按 [app/src/full/assets/models/README.md](app/src/full/assets/models/README.md) 放置大体积 ONNX 模型。

```powershell
# Windows 一键编译（默认 Lite Release，自动探测 JDK 17 与 Android SDK）
.\build.cmd
# 可选参数：lite（默认）| debug | full | test
.\build.cmd test
.\build.cmd debug
.\build.cmd full
```

```bash
# 运行单元测试（Lite 与 Full 两个风味）
./gradlew testLiteDebugUnitTest testFullDebugUnitTest

# 构建 Lite Release APK
./gradlew assembleLiteRelease

# 构建 Full Release APK（需先放置 Full 版模型）
./gradlew assembleFullRelease
```

> 提示：请勿提交 `local.properties`、`.jks`/`.keystore` 或构建产物；Android Studio 打开后会自动生成本机 `local.properties`。`settings.gradle.kts` 已配置阿里云镜像并保留 `google()` 与 `mavenCentral()` 作为后备。

## 目录结构

```text
VocalTraceAndroid/
├─ app/src/main/
│  ├─ java/com/vocaltrace/android/
│  │  ├─ MainActivity.kt               # 主界面与系统内录/权限菜单
│  │  ├─ engine/                       # 音高、分离、和弦、节奏、歌词、对照谱、MIDI 与内录服务
│  │  └─ ui/                           # Jetpack Compose PitchCanvas、对话框、Theme 与 ViewModel
│  ├─ assets/models/swift-f0.onnx      # 轻量级 F0 模型（132 KB，Lite/Full 共用）
│  └─ res/                             # 图标、主题与字符串资源
├─ app/src/full/assets/models/         # Full 版大体积模型目录（权重不入库，含 README.md）
├─ app/src/test/                       # 本地 JUnit / Robolectric 单元测试
├─ app/src/androidTest/                # 真机基准测试与样例音频
├─ gradle/wrapper/                     # Gradle 8.7 Wrapper
├─ licenses/                           # 第三方开源组件许可原文
└─ LICENSE                             # MIT License
```

## 开源许可与致谢

本项目源码采用 [MIT License](LICENSE)。所涉及的第三方组件及模型遵循各自许可（原文见 `licenses/`）：

| 组件 / 模型 | 许可 |
| --- | --- |
| [ONNX Runtime Android](https://github.com/microsoft/onnxruntime) (`1.19.2`) | [MIT](licenses/ONNXRuntime-LICENSE.txt) |
| [SwiftF0](https://github.com/lars76/swift-f0) | [MIT](licenses/SwiftF0-LICENSE.txt) |
| [UVR / MDX-Net (`Kim_Vocal_2`)](https://github.com/Anjok07/ultimatevocalremovergui)（Full 版） | [MIT](licenses/MDXNet-LICENSE.txt) |
| [RMVPE](https://github.com/Dream-High/RMVPE)（Full 版） | [MIT](licenses/RMVPE-LICENSE.txt) |
| [SenseVoiceSmall](https://github.com/FunAudioLLM/SenseVoice)（Full 版） | [FunASR / ModelScope License](licenses/SenseVoice-LICENSE.txt) |
