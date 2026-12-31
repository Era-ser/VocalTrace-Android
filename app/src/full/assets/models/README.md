# Full 完整版 AI 模型清单 (`app/src/full/assets/models/`)

因 Full 版模型权重体积较大（其中 `sense-voice/model.int8.onnx` 为 **228.15 MB**，超过 GitHub 单文件 **100 MB** 硬限制），本仓库不直接提交以下文件。

> 说明：**Lite 轻量版 (`lite`)** 仅依赖仓库已内置跟踪的 `app/src/main/assets/models/swift-f0.onnx`（135,090 B，SHA-256 `6385E8C2EBC3872E82C9FF5946228DE44CD3BE77A750EA53698B7DBFE94B0A22`），克隆后可直接编译运行。

如需自行构建 **Full 完整版 (`full`)** APK，请将以下文件放入本目录并核对 SHA-256：

| 相对路径 | 用途 | 字节数 | SHA-256 | 许可 |
| --- | --- | ---: | --- | --- |
| `Kim_Vocal_2.onnx` | UVR-MDX-NET 人声/伴奏分离 | 66,759,214 | `CE74EF3B6A6024CE44211A07BE9CF8BC6D87728CC852A68AB34EB8E58CDE9C8B` | [MIT](../../../../../licenses/MDXNet-LICENSE.txt) |
| `rmvpe_int8_static.onnx` | RMVPE 静态 INT8 歌唱音高显著度 | 98,579,751 | `C0279E7FF13A255A1442FA0234913AE9B4ED70FB71C7ADEB7D16EAE7225D5FDB` | [MIT](../../../../../licenses/RMVPE-LICENSE.txt) |
| `sense-voice/model.int8.onnx` | SenseVoiceSmall 多语种 CTC 歌词对齐/听写 | 239,233,841 | `C71F0CE00BEC95B07744E116345E33D8CBBE08CEF896382CF907BF4B51A2CD51` | [FunASR](../../../../../licenses/SenseVoice-LICENSE.txt) |
| `sense-voice/tokens.txt` | SenseVoice 词表 | 315,894 | `F449EB28DC567533D7FA59BE34E2ABCA8784F771850C78A47FB731A31429A1DC` | 同上 |

> 这些模型与 Windows 桌面版 [Era-ser/VocalTrace](https://github.com/Era-ser/VocalTrace) 使用的权重完全一致，也可直接从 Windows 便携包 `models/` 目录复制。
