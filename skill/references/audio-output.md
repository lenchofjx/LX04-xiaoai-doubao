# 输出音量、音频流与增益

> 仅作信息查询与决策参考：不连接、不管理、不操控硬件设备，不含可执行设备命令。

## 问题本质

「同样系统音量下，新助手比原厂/其他音频小」的根因通常不是数字增益，而是**音频流类型不同导致的系统固定衰减**。

原厂语音往往走 DSP 通道（如 mdspeech），绕过 Android 混音器；而自研 APK 走标准 AudioTrack，受混音器的流衰减影响。

## 实测数据（关键）

查看系统 `Stream volumes in dB` 曲线：

结论：**默认播放走 `STREAM_VOICE_CALL`**（恒为 0 dB），媒体流在低档位会被扣掉 6~18 dB。**例外**：若机型 HAL AEC 只参考 `STREAM_MUSIC`（如 250 实测：`VOICE_CALL` 残余回声 RMS 7000~17883，`MUSIC` 为 0 次自打断），则用 `files/use_music_stream` 切 MUSIC 流，守护脚本将该流拉满 20/20；该机 ROM 对 MUSIC 满档仍固定扣 −12 dB（系统音量曲线显示 `3:-12`），APK 侧默认 4× 数字补偿抵消，可被 `files/out_gain` 覆盖。

## 音量三层结构（v1.4.24 定稿）

1. **应用内对话音量（终端用户主手段）**：APP 设置抽屉与 Web 8080 页同步滑块 0~100%，默认 **80%**，存 `files/api_dialog_volume`；只改 APK 端侧 `playGain` 与云端 `session.audio.output.loudness`，**不碰系统音量与小爱响度**。实测云端 `loudness` 0→−35 仅降约 18%（RMS 2099→1727），故必须与端侧增益叠加；配置重置恢复 80%。验证日志 `VOLUME_CFG percent=80 loudness=-10 play_gain=0.80`。
2. **系统档位（守护脚本维护）**：守护脚本在「切入新助手模式」和「开机」时把 `STREAM_VOICE_CALL` 补到基准档（如 13/20≈65%）；只抬不降，用户按音量键调到更高不会被压回。若启用 `use_music_stream`，守护脚本把 stream 3 拉到 20/20、stream 0 维持基准。
3. **机型补偿 / 软件数字增益（底层微调）**：`files/out_gain` 默认 1.0（250 的 MUSIC 流默认 4.0），与对话音量百分比相乘后生效；超过原始电平进入软拐点限幅。

## 为什么不能只设一次音量

实测：手工设到 16/20 后，喊一次原厂助手就被它改回 9~10。所以**音量档位不能依赖一次性设置**，必须在每次模式切换与开机时补偿。

补偿要在 shell 域用 `media volume --stream <流> --set <档位>` 完成。很多 APK 没有 `MODIFY_AUDIO_SETTINGS` 权限，APP 内调用 `setStreamVolume` 会被静默拒绝，不要依赖它。

## 风险与实测排除

切到 `STREAM_VOICE_CALL` 有两个理论风险，都实测排除：

1. **HAL 无 voip 路由段**（`mixer_paths.xml` 只有 normal-playback/low-latency-playback）担心无声 → Android 自动回落到普通播放路径，实测有声音。
2. **AEC 被打开**（日志出现 `AEC on` + `addAudioEffect(), AECOn, need reopen the capture handle`）担心消掉人声或重建采集通道 → 采集质量（`worst_read_ms`、rms 动态）与唤醒（`WAKE_DECIDE cost_ms=0`）均无退化。

## 回退开关

保留一个标记文件（如 `files/use_music_stream`）：建文件即切媒体流，既用于排查无声，也用于 HAL AEC 只参考 MUSIC 的机型（如 250）；删除则恢复语音流。

## 验证方法

待机时没有播放 track 是正常的（按需建会话）。最终判据是听感，改动后让用户实际喊一句确认。

## 软件增益换算

| 增益 | 约等于 |
|---|---|
| 1.0 | 原始电平（默认） |
| 1.3 | +2.3 dB |
| 1.6 | +4.1 dB |
| 2.0 | +6 dB |

建议先试 1.2~1.4，听感发闷或发糊说明压过头，往回收。软拐点从 ±26214 起以 0.15 系数压缩，防削波。
