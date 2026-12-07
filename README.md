# 虚拟声卡 Virtual Sound Card

一个**不需要 root** 的 Android 虚拟声卡 App：系统声音内录、麦克风变声、虚拟总线发布、混音监听、本地录音。

最低支持 **Android 10（API 29）**，编译目标 API 34。

---

## 能力边界（先看这个）

在**没有 root** 的 stock Android 上，平台不允许一个 App 替换另一个 App 的麦克风输入。所以这个 App 能做到什么、做不到什么：

| 目标 | 能否做到 | 机制 |
| --- | --- | --- |
| 录下其他 App 正在播放的声音 | ✅ | `MediaProjection` + `AudioPlaybackCapture` |
| 麦克风变声后自己监听 / 录音 | ✅ | 本 App 内完成（WSOLA 时域伸缩 + 重采样） |
| 把混合音频喂给「支持内录通道」的 App | ✅ | 写入系统 `TYPE_REMOTE_SUBMIX` 虚拟总线 |
| 让微信 / Discord 把本 App 当成麦克风 | ❌ | 平台沙箱限制，需要目标 App 自己支持内录通道，或 root |
| 把音频注入蜂窝通话 | ❌（v1） | 需要 shell 级别权限，见下方 Shizuku 路线 |

换句话说：**这相当于 PC 上虚拟声卡的「一半」**——它提供了一条真正存在于系统音频拓扑里的虚拟输出设备，并提供了完整的采集 / 处理 / 录制链路；但「抢占另一个 App 的麦克风输入」这一步在非 root 的 Android 上没有公开 API 可以做到。

---

## 音频链路

```
其他 App 播放 ──┐
                ├──► 系统混音 ──┬──► REMOTE_SUBMIX 虚拟总线 ◄── 本 App 写入
麦克风 ─────────┘              │            │
                               │            └──► 协作 App（自身支持内录通道的）
                               ├──► 本 App 监听输出（扬声器 / 耳机 / 蓝牙）
                               └──► WAV 录音文件
```

几个关键设计：

1. 本 App 启动 `MediaProjection` 会话后，系统会暴露一个 `TYPE_REMOTE_SUBMIX` 输出设备。
2. 本 App 用 `AudioTrack.setPreferredDevice(remoteSubmixDevice)` 成为这条总线的写入者，把处理后的混合音频「发布」上去。
3. 本 App 用 `AudioRecord` + `AudioPlaybackCaptureConfiguration`（匹配 `USAGE_MEDIA` / `USAGE_GAME`）捕获其他 App 的播放声。
4. **防自激**：本 App 自己写的两路输出（总线 / 监听）都使用 `USAGE_UNKNOWN`，而内录配置只匹配 MEDIA 与 GAME，因此本 App 捕获不到自己的输出，不会形成反馈回路。
5. 录音直接写混合缓冲区（而不是回读总线），所以录音内容与自激无关。

---

## 构建

需要 JDK 17 与 Android SDK（`compileSdk 34`），以及 Gradle 8.7。

```bash
gradle :app:assembleRelease          # 产物：app/build/outputs/apk/release/
gradle :app:testDebugUnitTest        # DSP 单元测试（JVM，无需设备）

gradle wrapper --gradle-version 8.7  # 可选：生成 ./gradlew 后改用 wrapper 构建
```

仓库带 GitHub Actions 配置（`ci/build-apk.yml`）：推送或手动触发即可构建 APK，tag `v*` 会同时挂到 Release 上，`main` 分支会更新一个 `latest` 滚动 Release。

> **启用 CI 的一步操作**：把 `ci/build-apk.yml` 复制到仓库的 `.github/workflows/build-apk.yml` 即可（GitHub 只认 `.github/workflows/` 下的工作流）。
> 当前仓库由自动化账号写入，该账号没有被授予 GitHub 的 "Workflows: write" 权限，所以配置文件暂时放在 `ci/` 下。
>
> CI 直接安装 Gradle 8.7，因此仓库里没有提交 `gradle-wrapper.jar` 这个二进制文件。

DSP 相关代码是纯 Kotlin，不依赖 Android，所以变声器的音高准确度、时长保持、WAV 文件头都有 JVM 单元测试覆盖。

---

## Shizuku 增强路线（v2，尚未实现）

App 会检测 Shizuku 是否已安装。要解锁 shell 级别的音频能力：

1. 安装 Shizuku（无线调试启动；root 设备可开机启动）。
2. 在 Shizuku 里给本 App 授权。
3. 接入以下依赖与权限：

```kotlin
// build.gradle.kts
implementation("dev.rikka.shizuku:api:13.1.5")
implementation("dev.rikka.shizuku:provider:13.1.5")

// AndroidManifest.xml
<uses-permission android:name="moe.shizuku.manager.permission.API_V23" />
```

可解锁的能力：

- `CAPTURE_AUDIO_OUTPUT`：以 shell 身份直接开 `REMOTE_SUBMIX` 录音，**不再需要录屏授权**；
- `CALL_AUDIO_INTERCEPTION`（Android 13+）：`AudioManager.getCallUplinkInjectionAudioTrack()`，把音频注入蜂窝通话上行链路；
- shell 身份下的 `dumpsys media.audio_policy`，用于排查各家 ROM 的音频路由差异。

实现范式：用 `Shizuku.newProcess()` 以 shell 身份拉起 `app_process`，在子进程里反射调用上述隐藏 API，再通过管道把 PCM 传回主进程。

---

## 已知限制

- 部分 App（DRM 视频、Spotify 等）声明了 `android:allowAudioPlaybackCapture="false"`，无法被内录 —— 这是系统的隐私设计，不是 bug。
- 通话音频（`USAGE_VOICE_COMMUNICATION`）被 `AudioPlaybackCapture` 明确排除，无法通过内录拿到。
- 变声使用实时 WSOLA（带波形相似度搜索的相位对齐），音高与时长都准确；相比 PSOLA 仍会有轻微金属感。
- 各家 ROM 对 `TYPE_REMOTE_SUBMIX` 设备的行为有差异（例如是否同时外放），日志里会打印实际拿到的设备 id。

---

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
└── service/CaptureService.kt    # mediaProjection 前台服务
```

---

## License

MIT，见 [LICENSE](LICENSE)。
