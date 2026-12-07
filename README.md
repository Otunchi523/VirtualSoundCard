---
name: android-virtual-sound-card
description: 免 root 的 Android 虚拟声卡 App —— 系统声音内录、麦克风变声、REMOTE_SUBMIX 虚拟总线发布、混音监听、WAV 录音
---

# 虚拟声卡 Virtual Sound Card

一个**不需要 root** 的 Android 虚拟声卡 App。仓库：https://github.com/Otunchi523/VirtualSoundCard

- 最低 Android 10（API 29），targetSdk 34，compileSdk 34
- Kotlin + AndroidX，唯一的第三方依赖是 Shizuku API（可选，用于 shell 权限增强）

## 它能做什么

| 目标 | 能否做到 | 机制 |
| --- | --- | --- |
| 录下其他 App 正在播放的声音 | ✅ | `MediaProjection` + `AudioPlaybackCapture` |
| 麦克风变声后自己监听 / 录音 | ✅ | WSOLA 时域伸缩 + 线性重采样（±12 半音） |
| 把混合音频喂给「支持内录通道」的 App | ✅ | 写入系统 `TYPE_REMOTE_SUBMIX` 虚拟总线 |
| 让微信 / Discord 把本 App 当成麦克风 | ❌ | 平台沙箱限制：非 root 下无法替换别家 App 的麦克风输入 |
| 把音频注入蜂窝通话 | ⚠️ 需 Shizuku | shell 权限下用 `USAGE_VOICE_COMMUNICATION` 送入通话上行，各机表现需实测 |
| 用 shell 权限录到普通 App 录不到的系统声 | ⚠️ 需 Shizuku | shell 持有 `CAPTURE_AUDIO_OUTPUT`，可开特权 `REMOTE_SUBMIX` |

**这相当于 PC 上虚拟声卡的「一半」**：它提供了一条真实存在于系统音频拓扑里的虚拟输出设备，以及完整的采集 / 处理 / 录制链路；但「抢占另一个 App 的麦克风输入」这一步在非 root 的 Android 上没有公开 API 可以做到。

## 音频链路

```
其他 App 播放 ──┐
                ├──► 系统混音 ──┬──► REMOTE_SUBMIX 虚拟总线 ◄── 本 App 写入
麦克风 ─────────┘              │            │
                               │            └──► 协作 App（自身支持内录通道的）
                               ├──► 本 App 监听输出（扬声器 / 耳机 / 蓝牙）
                               └──► WAV 录音文件
```

关键设计：

1. 本 App 启动 `MediaProjection` 会话后，系统会暴露一个 `TYPE_REMOTE_SUBMIX` 输出设备。
2. 本 App 用 `AudioTrack.setPreferredDevice(remoteSubmixDevice)` 成为这条总线的写入者。
3. 本 App 用 `AudioRecord` + `AudioPlaybackCaptureConfiguration`（匹配 `USAGE_MEDIA` / `USAGE_GAME`）捕获其他 App 的播放声。
4. **防自激**：本 App 自己写的两路输出都用 `USAGE_UNKNOWN`，而内录只匹配 MEDIA 与 GAME，因此本 App 捕获不到自己的输出。
5. 录音直接写混合缓冲区（而不是回读总线），所以录音内容与自激无关。
6. Android 14+ 要求先启动 `mediaProjection` 前台服务再申请授权，代码按此顺序实现（`ProjectionActivity` → `CaptureService`）。

## 构建

需要 JDK 17、Android SDK（compileSdk 34）、Gradle 8.7。

```bash
gradle :app:assembleRelease          # 产物：app/build/outputs/apk/release/
gradle :app:testDebugUnitTest        # DSP 单元测试（JVM，无需设备）

gradle wrapper --gradle-version 8.7  # 可选：生成 ./gradlew
```

CI 配置见 `ci/build-apk.yml`（复制到 `.github/workflows/build-apk.yml` 即可启用，GitHub 只认该目录）。

## 变声器是怎么做的

**WSOLA（waveform similarity overlap-add）+ 线性重采样**：

1. WSOLA 把信号在时间上拉伸 α 倍并保持音高 —— 它会在标称分析位置附近搜索（±64 样本）使波形最连续的偏移，这一步是必需的：普通 OLA 在合成跳距变化时各帧相位不一致，440 Hz 正弦实测会漂到 418 Hz，WSOLA 实测 440.5 Hz。
2. 再按步长 α 重采样，把时长压回原长，音高乘以 α。

音高与时长都有 JVM 单元测试覆盖（440 Hz 正弦经 Goertzel 频谱扫描验证）。

## Shizuku 增强（免 root 的 shell 权限）

App 会检测 Shizuku 是否已安装，安装后可以给本 App 授权。拿到 shell 权限后解锁三件事：

- **特权内录**：`CAPTURE_AUDIO_OUTPUT` 让 shell 进程能直接开 `REMOTE_SUBMIX`，录到普通 App 录不到的内容（受 DRM 保护、被 `allowAudioPlaybackCapture="false"` 排除的流等）。界面开关「用 shell 权限内录系统声音」。
- **通话注入**：shell 进程用 `USAGE_VOICE_COMMUNICATION`（映射到 `STREAM_VOICE_CALL`）把混合音频送进通话上行链路。界面开关「把混合音频注入蜂窝通话」。
- **音频策略诊断**：以 shell 身份跑 `dumpsys media.audio_policy`，用于排查各家 ROM 的路由差异。

### 实现方式

用 `Shizuku.newProcess()` 以 shell 身份拉起 `app_process`，`CLASSPATH` 指向 App 自己的 APK，让 shell 进程直接加载 App 里的 `ShellAudioMain`：

```
/system/bin/app_process /system/bin com.vsoundcard.app.shell.ShellAudioMain capture
```

- `capture` 模式把系统混音以裸 PCM 写 stdout，App 读进混音缓冲；
- `inject` 模式从 stdin 读裸 PCM，用 `USAGE_VOICE_COMMUNICATION` 的 `AudioTrack` 播放出去。

> **依赖版本说明**：用 `dev.rikka.shizuku:api:12.2.0`，因为 13.x 把 `Shizuku.newProcess(...)` 收成了 private 且不再公开 AIDL，12.2.0 是最后一个公开暴露该方法的版本。
>
> 开启步骤：安装 Shizuku（无线调试启动；root 设备可开机启动）→ 在 Shizuku 里给本 App 授权 → 在本 App 界面打开对应开关。

## 已知限制

- 部分 App（DRM 视频、Spotify 等）声明了 `android:allowAudioPlaybackCapture="false"`，无法被内录 —— 这是系统的隐私设计。
- 通话音频（`USAGE_VOICE_COMMUNICATION`）被 `AudioPlaybackCapture` 明确排除。
- 变声使用实时 WSOLA，音高与时长准确，但相比 PSOLA 仍会有轻微金属感。
- 各家 ROM 对 `TYPE_REMOTE_SUBMIX` 设备的行为有差异，日志会打印实际拿到的设备 id。
- 发布版用 Android Debug key 签名（可直接安装，不适合上架）。

## 目录结构

```
app/src/main/java/com/vsoundcard/app/
├── MainActivity.kt              # 界面：状态、路由、混音、录音、日志
├── Bridge.kt                    # UI ⇄ 服务 的 Intent 契约
├── audio/
│   ├── AudioEngine.kt           # 引擎：采集 → 混音 → 总线/监听/录音
│   ├── EngineConfig.kt          # 配置与状态模型
│   ├── WsolaTimeStretch.kt      # WSOLA 时域伸缩（保音高）
│   ├── LinearResampler.kt       # 线性重采样
│   ├── PitchShifter.kt          # 变声器（伸缩 + 重采样）
│   ├── PcmRingBuffer.kt         # 采集线程与混音线程之间的缓冲
│   └── WavWriter.kt             # PCM → WAV
├── media/ProjectionActivity.kt  # 申请 MediaProjection 授权
├── shell/
│   ├── ShizukuBridge.kt         # Shizuku（shell 权限）通道
│   └── ShellAudioMain.java      # 以 shell 身份运行的 helper（app_process）
├── Prefs.kt                     # 配置持久化
└── service/CaptureService.kt    # mediaProjection 前台服务
```

## License

MIT，见 [LICENSE](LICENSE)。
