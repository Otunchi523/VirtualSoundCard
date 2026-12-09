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
| 注册一块真正的虚拟声卡（输入型 REMOTE_SUBMIX） | ✅ | `AudioPolicy` + `AudioMix` + 录屏授权令牌（免 `MODIFY_AUDIO_ROUTING`） |
| 让微信 / Discord 把本 App 当成麦克风 | ❌ | 平台沙箱限制：非 root 下无法替换别家 App 的麦克风输入（见下文「为什么走不通」） |
| 把音频注入蜂窝通话 | ⚠️ 需 Shizuku | shell 权限下用 `USAGE_VOICE_COMMUNICATION` 送入通话上行，各机表现需实测 |
| 用 shell 权限录到普通 App 录不到的系统声 | ⚠️ 需 Shizuku | shell 持有 `CAPTURE_AUDIO_OUTPUT`，可开特权 `REMOTE_SUBMIX` |

**这相当于 PC 上虚拟声卡的「一半」**：它提供了一条真实存在于系统音频拓扑里的虚拟输出设备，以及完整的采集 / 处理 / 录制链路；但「抢占另一个 App 的麦克风输入」这一步在非 root 的 Android 上没有公开 API 可以做到。

## 直播场景（抖音直播 / 视频号直播）

界面顶部新增「直播场景」选择：**通用模式 / 抖音直播 / 视频号直播**。选中直播场景后，麦克风链路会自动接上 V2 处理核心，链路顺序是：

```
外接麦克风 → 代码处理(V2) → 虚拟声卡 → 手机版直播伴侣 → 平台
```

切换到直播场景时会自动套用这套路由预设：关闭系统内录（避免把直播伴侣自己的播放声混回来）、关闭扬声器监听（避免和扬声器外放叠加）、打开虚拟总线发布并改用 `USAGE_MEDIA` 发布（这样处理后的声音会进入内录混音，输入型 REMOTE_SUBMIX 里就有它）、打开内置扬声器外放。之后你仍可逐项手动调整。

### 「虚拟声卡 → 直播伴侣」这一步在原生手机上为什么走不通

这是本项目最容易被误解的一点，所以把 AOSP 12 的依据写在这里（都已核对源码）：

| 办法 | 服务端做了什么 | 普通安装的结果 |
| --- | --- | --- |
| `AudioManager.setPreferredDevicesForCapturePreset(...)` | `AudioService.setPreferredDevicesForCapturePreset()` 第一行就是 `enforceModifyAudioRoutingPermission()` | ❌ 需要 `MODIFY_AUDIO_ROUTING`（signature\|privileged），普通安装拿不到，连 shell 包也没声明这个权限 |
| `AudioManager.setCommunicationDevice(device)` | `AudioService` 里有一张 `VALID_COMMUNICATION_DEVICE_TYPES` 白名单（内置听筒/扬声器、蓝牙、有线耳机、USB、助听器、HDMI…） | ❌ `REMOTE_SUBMIX` 不在白名单里，会抛 `IllegalArgumentException: invalid device type 25`；而且这个 API 只接受**输出**设备 |
| 让直播伴侣自己去选虚拟声卡 | 取决于 App 自己的麦克风列表实现 | ⚠️ 有的 App 只列麦克风类型设备；注册成功的新设备有时会出现在列表里 |

所以结论是：**在非 root、没有平台签名的手机上，没有公开 API 能把别的 App 的麦克风输入换成我们的虚拟声卡。**
能落地的是三条物理/工程路径：

1. **内置扬声器外放 → 内置麦拾取**：处理后的声音从扬声器出来，直播伴侣的内置麦把它收进去。风险是房间原声也会被收进去（AEC 一般不会抵消我们这一路，因为 AEC 的参考信号是直播伴侣自己的下行）。
2. **USB 声卡硬件内放**：外接麦 → USB 声卡输入 → 手机采集处理 → 输出到 USB 声卡 → 硬件回路回 USB 麦克风口。这条路没有 AEC、没有拾音损失，是目前最干净的。
3. **平台签名 / root + priv-app**：拿到 `MODIFY_AUDIO_ROUTING` 后，第 1 条表格里的第一行才成立，虚拟声卡才真正能顶替别的 App 的麦克风。

App 里对应的功能：

- **注册虚拟声卡**（`VirtualDeviceRegistrar`）：注册两条混音
  - **recorders 混音**（虚拟麦克风）：规则 `RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET`（VOICE_COMMUNICATION）→ `MIX_TYPE_RECORDERS`，AOSP 叫它 **injector**：「Injects an audio signal into the framework to **replace a recording source**」。我们用 `createAudioTrackSource()` 往里写处理后的声音，**所有用 VOICE_COMMUNICATION 采集的 App（包括直播伴侣）采到的就不是内置麦，而是我们的声音**；系统里同时多出一块输入型 REMOTE_SUBMIX 设备。
  - **players 混音**（发布/监听）：规则 `RULE_MATCH_ATTRIBUTE_USAGE`（USAGE_MEDIA）→ `MIX_TYPE_PLAYERS`，设备变成 OUT_REMOTE_SUBMIX，用 `createAudioRecordSink()` 可以把 submix 里流过的声音录下来做验证。

  > ⚠️ 这两条混音的形状不能随便改：路由标志**必须**是 `ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER`（0x3），而且**不能**调 `setDevice(...)`。
  > 服务端 `AudioService.isPolicyRegisterAllowed()` 写死了「RENDER|LOOPBACK 的混音用录屏授权令牌就够，其它形状要 `MODIFY_AUDIO_ROUTING`」；AOSP 自己的 `AudioPlaybackCaptureConfiguration` 也正是只设 `setFormat` + `setRouteFlags(LOOP_BACK|RENDER)`。少一个 RENDER，普通安装就会被拒。
  > 另外 AOSP 的 `AudioPolicy.checkMixReadyToUse()` 规定：`createAudioTrackSource` 只接受 `MIX_TYPE_RECORDERS` 的混音，`createAudioRecordSink` 只接受 `MIX_TYPE_PLAYERS` 的混音 —— 两者不能接反。
  > 最后一条实践细节：注入生效后，**本 App 自己的麦克风采集也不能再用 VOICE_COMMUNICATION**（会被一起顶替成自激），所以直播场景下内部采集固定用普通 MIC。

- **「发布到虚拟总线 REMOTE_SUBMIX」+「发布时用 USAGE_MEDIA」**：把处理后的声音送进系统 submix，输入型 REMOTE_SUBMIX 里就有它（发布成 `USAGE_MEDIA` 时会自动把系统内录这一路从混合里摘掉，避免自激）。
- **「全局静音麦克风」**：系统级开关，开了之后所有 App 的麦克风采集都是静音的 —— 用来在直播伴侣已经改从虚拟声卡取音之后，把房间原声彻底掐掉（注意：它同样会静音**我们自己的**外接麦采集，用之前先确认注入已经生效）。停止服务会自动恢复。
- **「载波自检」**：播放 1 kHz 测试音的同时，录下系统 submix 里流过的声音，用 Goertzel 测 1 kHz 分量，客观回答「我们的发布到底生效没有」。
- **「链路体检」**：打印隐藏 API 豁免结果、虚拟声卡注册结果、系统输入/输出设备（含地址）、当前正在录音的 App 用的哪个设备。**如果直播伴侣的采集设备变成了我们注册的输入型 REMOTE_SUBMIX，就说明顶替成功了。**

### V2 处理核心（对齐 `douyin_v2_engine.DouyinV2Processor`）

```
PCM16 mono → float32 → 120Hz 高通 → RMS 噪声门/人声增益
  → 背景 tone(0.15×75Hz + 0.90×25Hz, 说话时 duck)
  → L/R 反相矩阵 → clamp[-1,1] → 虚拟声卡
```

| 环节 | 实现 |
| --- | --- |
| 高通 | 二阶 Butterworth（Q = 0.7071）直接型 I 结构 |
| 噪声门 / 人声增益 | 按块 RMS 与 `noise_threshold` 比较，命中用 `voice_gain`，未命中用 `noise_attenuation`，增益上升用 `gain_attack_smooth`、下降用 `gain_release_smooth` 平滑 |
| 背景音 | 75 Hz（`low_wave_*`）+ 25 Hz（`ultra_wave_*`）两个连续相位正弦；有人声时整体压到 `tone_duck_when_voice`，压下用 `duck_down_smooth`、恢复用 `duck_recover_smooth` |
| L/R 反相矩阵 | 输出左右声道互为反相（L = m，R = −m），用于相位抵消 |
| 限幅 | 最后 clamp 到 ±`output_limit` |

14 个参数在界面上全部可调，默认值与 Python 版一致：

| 参数 | 默认值 | 参数 | 默认值 |
| --- | --- | --- | --- |
| highpass_cutoff_hz | 120.0 | low_wave_gain | 0.15 |
| voice_gain | 1.35 | low_wave_hz | 75.0 |
| noise_threshold | 0.012 | ultra_wave_gain | 0.90 |
| noise_attenuation | 0.22 | ultra_wave_hz | 25.0 |
| output_limit | 1.0 | tone_duck_when_voice | 0.42 |
| gain_attack_smooth | 0.10 | gain_release_smooth | 0.18 |
| duck_down_smooth | 0.08 | duck_recover_smooth | 0.035 |

> 反相的左右声道在混音时是**按声道叠加**的，不会被混成单声道互相抵消。

## 音频链路

```
其他 App 播放 ──┐
                ├──► 系统混音 ──┬──► REMOTE_SUBMIX 虚拟总线 ◄── 本 App 写入
麦克风 ─────────┘              │            │
      │  (直播场景) V2 处理     │            └──► 协作 App（自身支持内录通道的）
      └──► 高通/噪声门/背景音/反相/限幅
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

## 虚拟麦克风注入器（v2.3.0，直播链路的正路）

这一版的重点：**用 Shizuku 的 shell 进程注册 AOSP 的 injector 混音**，
让所有用 `VOICE_COMMUNICATION` / `MIC` / `DEFAULT` / `VOICE_RECOGNITION` 采集的 App
（抖音直播伴侣手机版的语音通道就是 `source=7`）**听到的都不是手机麦克风，而是我们写进去的 PCM**。

依据是 GitHub 上两个已发布的开源实现（可直接对照）：

- [prototux/AARE](https://github.com/prototux/AARE) → `audio/ShellMicInjector.kt`：
  「in the Shizuku helper, **as the shell, which holds MODIFY_AUDIO_ROUTING**」
- [Taocrypt/MicMask](https://github.com/Taocrypt/MicMask) → 「借助 Shizuku 以 shell 身份注入麦克风」

关键点（AOSP `android.media.audiopolicy`）：

| 步骤 | 做法 |
| --- | --- |
| 混音规则 | `addRule(attrs{capturePreset=源}, RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET)` → `MIX_TYPE_RECORDERS`（AOSP 称之为 **injector**） |
| 混音 | `setRouteFlags(ROUTE_FLAG_LOOP_BACK=0x2)`，**不设设备** → 系统自动认成 IN_REMOTE_SUBMIX |
| 策略 | `AudioPolicy.Builder(context).addMix(mix).setLooper(looper).build()` → `AudioManager.registerAudioPolicy(policy)` |
| 注入轨 | `AudioTrack(AudioAttributes(usage=USAGE_VIRTUAL_SOURCE=15, tag="addr="+regId))` —— AOSP 的 `addressForTag(mix)` 就是 `"addr=" + regId` |
| PCM | App 把处理后的 PCM 写进 shell 进程的 stdin，shell 进程喂给注入轨 |

为什么这条路能同时解决两个问题：

1. **不再抢麦克风**：注入器接管的是「采集源」，物理麦克风可以完全不被占用，
   直播伴侣也就不会再弹「麦克风权限被抢占 / 暂时无法录音」；
2. **房间原声进不来**：伴侣采到的是我们的处理后声音，不是房间。

配合 App 侧的两个细节：直播场景下**我们自己的采集源用 `CAMCORDER`**（不在注入器顶替的集合里，
所以我们不会把自己顶替、不会自激），以及注入轨的 PCM 走独立的管道。

## 变声器是怎么做的

**WSOLA（waveform similarity overlap-add）+ 线性重采样**：

1. WSOLA 把信号在时间上拉伸 α 倍并保持音高 —— 它会在标称分析位置附近搜索（±64 样本）使波形最连续的偏移，这一步是必需的：普通 OLA 在合成跳距变化时各帧相位不一致，440 Hz 正弦实测会漂到 418 Hz，WSOLA 实测 440.5 Hz。
2. 再按步长 α 重采样，把时长压回原长，音高乘以 α。

音高与时长都有 JVM 单元测试覆盖（440 Hz 正弦经 Goertzel 频谱扫描验证）。

## Shizuku 增强（免 root 的 shell 权限）

**App 内置了官方签名的 Shizuku v13.6.0 安装包**（`app/src/main/assets/shizuku.apk`，Rikka 官方签名，SHA-256 `268b5590…db30`）。首启会询问是否安装，Shizuku 区块也有「安装内置 Shizuku」按钮，一键释放安装包并调起系统安装器。

> Android 不允许应用静默安装其它应用（`INSTALL_PACKAGES` 是系统级权限），所以「装完本 APK 就自动装好 Shizuku」在系统层面做不到；能做到的最接近形态就是**内置安装包 + 一键调起系统安装器**，用户点一次「安装」即可。

装好后在 Shizuku 里给本 App 授权，拿到 shell 权限后解锁三件事：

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
>
> **免 root 启动 Shizuku 的命令**（App 内有「复制无线调试启动命令」按钮）：
> ```sh
> apk_path=$(pm path moe.shizuku.privileged.api) && apk_path=${apk_path#package:} && $(dirname $apk_path)/lib/*/libshizuku.so
> ```

## 把虚拟总线设为系统通信设备

Android 12+ 有 `AudioManager.setCommunicationDevice()`：把 `TYPE_REMOTE_SUBMIX` 设成**通信设备**后，凡是使用 `USAGE_VOICE_COMMUNICATION` 采集的应用（包括不少直播伴侣的语音通道）就会把总线当成麦克风 —— 处理后的声音直接进直播。

App 里对应「把虚拟总线设为通信设备（直播伴侣当麦克风用）」开关。能不能设成**取决于 ROM**，`AudioManager` 会拒绝它不认识的设备类型，日志里会明确写「系统拒绝了通信设备设置」还是「通信设备已设为 …」。

注意：抢占通信设备后，本 App 自己的采集也会被路由到总线，所以开启时采集源会自动从 `VOICE_COMMUNICATION` 换成 `MIC`（否则外接麦就采不到了）。

## 内录失败时的自动兜底

如果 `MediaProjection` 内录起不来（授权没给音频、ROM 不支持等），而 Shizuku 已就绪，App 会**自动改用 shell 特权内录**（`CAPTURE_AUDIO_OUTPUT`），日志里会写「授权内录不可用，已自动改用 Shizuku shell 内录」。

> Android 11+ 有包可见性限制：不在 manifest 里声明 `<queries>` 的话 `getPackageInfo()` 查不到 Shizuku，会误判成「未安装」。本项目已声明。

## 注册系统虚拟声卡（v2.2.1 起是真正可用的版本）

这是让**别的 App 把它当麦克风选**的正路，链路完全不经过扬声器：

```
外接麦克风 → V2 处理 → 注入器(IN_REMOTE_SUBMIX 虚拟声卡) → 直播伴侣的采集源被顶替 → 平台
```

实现按 AOSP `media/java/android/media/audiopolicy/` 的机制（`VirtualDeviceRegistrar`）：

1. 混音规则用 **`RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET`**（VOICE_COMMUNICATION = 7）—— `AudioMixingRule.getTargetMixType()` 只有在这种规则下才返回 `MIX_TYPE_RECORDERS`，而 AOSP 对它的定义是 **injector**：*Injects an audio signal into the framework to **replace a recording source***。用 `RULE_MATCH_ATTRIBUTE_USAGE` 只会得到输出设备（players 混音）。
2. `AudioMix` 的路由标志必须是 `ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER`（0x3），而且**不能**调 `setDevice(...)`：服务端 `AudioService.isPolicyRegisterAllowed()` 只给「RENDER|LOOPBACK」的混音免 `MODIFY_AUDIO_ROUTING`，少一个 RENDER 就会要签名级权限。AOSP 自己的 `AudioPlaybackCaptureConfiguration` 也正是只设 `setFormat` + `setRouteFlags(LOOP_BACK|RENDER)`。
3. `AudioPolicy.Builder.setMediaProjection(projection)` —— AOSP 原文：*A MediaProjection that can project audio allows to register an audio policy LOOPBACK|RENDER **without the MODIFY_AUDIO_ROUTING permission***。**普通安装 + 录屏授权即可，不需要平台签名。**
4. `AudioPolicy.createAudioTrackSource(mix)` 返回绑定该混音的 `AudioTrack`（AOSP 要求它必须来自 `MIX_TYPE_RECORDERS` 的混音），往里写 PCM 就是**顶替**所有用 VOICE_COMMUNICATION 采集的 App 的音源 —— 直播伴侣正是这一类（你日志里的 `source=7`）。
5. **令牌是 `registerAudioPolicy` 的第 7 个参数**（`IMediaProjection`），服务端只看这个参数 —— 跟 `AudioPolicy.Builder.setMediaProjection` 无关。所以我们**直连 `IAudioService`** 把令牌亲手递过去；`config` / 回调 / 令牌分别从 `AudioPolicy.mConfig`、`AudioPolicy.mPolicyCb`、`MediaProjection.mProjection` 这些**私有字段**取（有些 ROM 上 `AudioPolicy` 的方法被 ART 的隐藏 API 检查拦掉，连 `getDeclaredMethod` 都找不到，但字段一般不在限制名单里）。
6. **注入轨自己造**：AOSP `AudioPolicy.addressForTag(mix)` 就是 `"addr=" + regId`，所以等价的公开 API 是 `AudioTrack(AudioAttributes(usage=USAGE_VIRTUAL_SOURCE, tag="addr=<regId>"), mixFormat, ...)` —— 不再依赖被拦的 `AudioPolicy.createAudioTrackSource()`。
7. 注册后，系统设备列表里会出现新的输入型 REMOTE_SUBMIX —— **必须是新出现的那个**：系统本来还有一个（MediaProjection 回放采集用的，地址形如 `ap:xxx:mixp:0`），拿它冒充会得出「已注册」的错误结论。
6. 注入是**开录时生效**的：必须先让本 App 注册好，再让直播伴侣开播。

> ⚠️ **v2.2.1 修掉的历史 bug**：从 v1.x 起，规则/混音/策略三处的 `build()` 都调错了类 ——
> `build()` 在 `...$Builder` 上，`AudioMixingRule` / `AudioMix` / `AudioPolicy` 本身没有这个方法。
> ART 报成 `NoSuchMethodError: android.media.audiopolicy.AudioMixingRule.build []`，
> 看起来像隐藏 API 被拦，其实是「方法不存在」。**所以虚拟声卡一次都没注册成功过。**
> 另外日志里的「隐藏 API 豁免失败」是红鲱鱼：部分 ROM（例如这台 Android 12）的
> `dalvik.system.VMRuntime` 上根本没有 `setHiddenApiExemptions`，而 audiopolicy 属于灰名单，
> 不豁免也能反射调用。

## 把直播伴侣的采集重定向到虚拟声卡（v1.8.0）

虚拟声卡注册出来还不够 —— **必须让直播伴侣去采它**，否则它采的还是系统麦克风，
直播伴侣里就是房间原声（也正是被判违规封直播间的原因）。

`CaptureRouter` 负责这一步，两条路：

| 方式 | 说明 |
| --- | --- |
| `AudioManager.setCommunicationDevice()` | 公开 API（API 31+），影响走通信模式的 App |
| `AudioManager.setPreferredDevicesForCapturePreset()` | 隐藏 API（@SystemApi），更彻底：所有用该采集预设的 App 都改道 |

> **targetSdk 刻意用 28**：ART 对 targetSdk ≤ 28 的应用使用「kDefault」隐藏 API 策略，
> 这时 `max-target-*` 类的接口（如 `AudioPolicy.Builder.setMediaProjection`）**不会被拦**；
> targetSdk 29+ 切到严格策略后，真机实测这个方法反射查找直接抛
> `NoSuchMethodException: android.media.audiopolicy.AudioPolicy$Builder.setMediaProjection`，
> 于是策略拿不到投影令牌 → 服务端按 `AudioService.isPolicyRegisterAllowed()` 要求
> `MODIFY_AUDIO_ROUTING` → 普通安装被拒，注入器注册不上。
> 代价：lint 的 `ExpiredTargetSdkVersion` 需要豁免（已在 `build.gradle.kts` 里 disable），
> 且上架 Google Play 需要按其要求提升 targetSdk —— 侧载自用没影响。

## 链路体检

「直播链路自检」按钮会打印：

- 虚拟声卡（REMOTE_SUBMIX 输入设备）在不在系统设备列表里；
- **此刻谁在录音、录的是哪个设备**（`AudioManager.getActiveRecordingConfigurations()`
  + `AudioRecordingConfiguration.getAudioDevice()`，公开 API）；
- 系统全部输入/输出设备清单。

判据很简单：如果「正在录音的设备」不是我们的 REMOTE_SUBMIX，说明直播伴侣还在用系统麦克风，
它听到的就是房间原声。

## 两个防封预设

| 预设 | 作用 |
| --- | --- |
| **平台合规档** | 关掉 25/75Hz 背景音（持续机器音容易被判成「非语言音频」）、限幅留 1dB 余量、门限略提高 |
| **零语音活动档** | 人声增益 0 —— 平台那一路没有任何语音活动，避免被判「无法识别的语言或文字」（声音改走推流到电脑） |

> 参考实现的日志里写着「这不是理论风险 —— 平台已经这样判过一次」，
> 所以 V2 链路里的常驻低频背景音本身就是封禁风险之一。

## 直播伴侣怎么取到声音

**抖音直播伴侣手机版（`com.ss.android.ugc.livepro`）的音频设置里只能选真实麦克风/声卡**（"系统音频"通道是 PC 版才有），所以不能靠"让它自己选虚拟声卡"。

但**不需要它来选** —— v2.2.1 的注入器（injector）会**直接顶替它的采集源**：
注册一条 `CAPTURE_PRESET = VOICE_COMMUNICATION` 的混音，凡是用这个采集预设的 App
（直播伴侣的语音通道就是 `source=7`）采到的都会变成我们写进去的声音，它连麦克风都碰不到，
房间原声自然也不存在 —— 这也顺带解决了"直播中包括无法识别的语言或文字"被封的问题。

如果注入器在这台 ROM 上不生效（可以看链路体检里「正在录音的来源」的设备有没有变成 REMOTE_SUBMIX），
再退回下面三条物理回路：

| 方式 | 本 App 侧 | 直播伴侣侧 | 质量 |
| --- | --- | --- | --- |
| ① USB 声卡带内放 / MONITOR | 「采集麦克风设备」选该声卡、「监听设备」选该声卡输出 | 选同一个声卡麦克风 | 最干净（硬件 loopback） |
| ② 声卡没有内放 | 「监听设备」选手机内置扬声器 | 用手机内置麦克风 | 有回声 |
| ③ 直播伴侣支持系统音频采集 | 打开「发布到虚拟总线」（`USAGE_UNKNOWN`，在 AOSP 可采集 usage 列表内） | 选「系统声音/内放」 | 干净 |

App 里为此加了三个工具：

- **「播 5 秒测试音（1 kHz）」**：往监听设备和虚拟总线放一段 1 kHz 纯音（不经过 V2 处理），用来确认直播伴侣那边到底能不能收到声音。
- **「直播链路自检」**：打印 Android 版本、当前场景/路由配置、虚拟总线是否可用，以及全部输入/输出设备清单。
- **「采集麦克风设备」选择器**：显式指定采集源（外接 USB 声卡 / 内置麦），并把 `AudioRecord.setPreferredDevice()` 绑上去。

配合外接声卡使用时注意回授：声卡内放会把本 App 的输出混回自己的输入。接口的 loopback 增益小于 1 时链路是收敛的（输出被放大约 `1/(1-α·1.35)` 倍），但仍建议把「监听输出音量」调低一点。

## 已知限制

- **手机上麦克风同一时刻只能给一个 App**。本 App 开着「采集麦克风」时，抖音直播伴侣会直接提示「"虚拟声卡"正在录音，因此"抖音直播伴侣"暂时无法录音」——它拿不到麦克风，直播间就是静音。由此推出两条路：
  - **用手机自带麦克风**（送话器）：只要**注入器生效**就能走通 —— 本 App 独占内置麦采集处理，伴侣改从虚拟声卡取音，全程不碰麦克风，没有抢占问题，房间原声也进不来。这是最干净的方案，一台手机就够，不需要 USB 声卡。
  - **用外接/USB 麦克风 + 物理回路**：把「采集麦克风设备」显式选成那个 USB 麦克风（别用「自动」），本 App 和伴侣各占一个物理麦克风互不抢；伴侣用内置麦拾取我们从扬声器放出去的声音。
  - **内置麦 + 物理回路**：做不到（两个 App 抢同一个内置麦）。
- 「全局静音麦克风」是**系统级**开关，开了之后本 App 自己也只能采到静音 —— 直播前记得关掉。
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
│   ├── PitchShifter.kt          # 变声器（伸缩 + 重采样），内含 LinearResampler
│   ├── PcmRingBuffer.kt         # 采集线程与混音线程之间的缓冲
│   └── WavWriter.kt             # PCM → WAV
├── media/ProjectionActivity.kt  # 申请 MediaProjection 授权
├── shell/
│   ├── ShizukuBridge.kt         # Shizuku（shell 权限）通道
│   └── ShellAudioMain.java      # 以 shell 身份运行的 helper（app_process）
├── Prefs.kt                     # 配置持久化
└── service/CaptureService.kt    # mediaProjection 前台服务
```

## V2 跨语言对拍（Android ↔ Python）

`tools/` 下是一套数值对拍工具，用来验证 Android 版 V2 与 Python 版 `douyin_v2_engine` 的输出是否逐样本一致：

```bash
# 1. 生成参考输入（4 秒，依次覆盖静音/人声/低频隆隆声/门限临界噪声）
python tools/v2_signal.py

# 2. Kotlin 侧跑同一段信号，输出 tools/v2_kotlin_out.wav
./gradlew :app:testDebugUnitTest

# 3. Python 侧跑引擎，输出 tools/v2_python_out.wav
python tools/v2_python_ref.py /path/to/douyin_v2_engine.py

# 4. 逐样本对比
python tools/v2_compare.py
```

对拍报告会给出 RMS、最大绝对偏差、相关系数、首个发散帧的位置，并检查两边是否都满足 L/R 反相。

## License

MIT，见 [LICENSE](LICENSE)。
