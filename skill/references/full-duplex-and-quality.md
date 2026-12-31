# 全双工对齐、对话质量与音量治理（v1.4.9~1.4.24）

> 仅作信息查询与决策参考：不连接、不管理、不操控硬件设备，不含可执行设备命令。

> 这一节是 1.4 系列的核心方法论。1.3 时代「mute/unmute + 本地固定唤醒词打断 + 字幕按 responseId 去重」会把全双工降级成半双工；**改任何对话质量前先对照本节**，不要凭直觉加开关。

## 1. 按官方 demo 对齐全双工协议

端点为端到端实时语音接口，使用自带 API Key 与全双工 3.0 模型，会话 ID 必带。对照官方示例的结论：

- **全程持续发送 `input_audio_buffer.append`**（16 kHz PCM，20 ms / 640 字节一包），**从不发 `input_audio_mute.commit` / `input_audio_unmute.commit`**；常规插话也不用 `response.cancel`。
- 会话持续保持到点「结束对话」、说退出词或报错；点「打断」只发官方 `response.cancel` 取消当前响应，不结束会话。
- 字幕按「本轮收集、归档时提交、按 `event_id` 去重」，界面用单张连续「对话记录」卡片累积，不拆「上一轮 / 当前」。

常见反模式与症状：

| 反模式 | 症状 |
|---|---|
| 播报时 mute 麦克风、播完 unmute | 一问一答、不能自然插话、点打断像新开一轮 |
| 叠加 `AcousticEchoCanceler.create()` | `VOICE_COMMUNICATION` HAL 已内置 AEC/NS/AGC，双重 AEC 压制近端人声，云端要等播报结束才识别出插话 |
| 用云端 `transcription.started/completed` 无条件清播放或 `response.cancel` | 残余回声触发误判停，豆包自己打断自己 |

## 2. 顶层 `extension`：唱歌与联网（根因翻案）

`extension` 必须与 `session` **平级放在 `session.create` 顶层**；放在 `session` 内部会被服务端静默忽略（不报错）。

- 顶层 `enable_music=true` 在 Seeduplex 1.2.6.1 同一会话内即命中曲库唱歌（实测输出 27.5s、帧间中位音高跳变 0.3 半音；关闭为 7.4s / 1.4），**不需要 O2.0 双引擎**，唱歌期间同样可插话。
- `enable_volc_websearch` + `volc_websearch_type="web_2.0"` 直接用同一把 `X-Api-Key`，无需额外搜索 Key。
- APP 设置抽屉与 Web 8080 页共用 `files/enable_music`、`files/api_websearch` 两个开关；`/api/status` 回显状态，`/api/voice` 保存。

## 3. 播报期回声治理：纯静音门控 + 本地 VAD 开闸

两台音箱的 HAL 与链路不同，但**播报期上行纯静音 + 本地高置信度 VAD 开闸**是统一结论：

- 播报期（`speaking && !cancelPending`）写往上行的 PCM 送 **0（纯静音）**，持续发全 0 帧保活，彻底阻断残余回声被云端 ASR 拼成「你：…」（曾出现静默时欢迎语被识别成「结束对话」、背诗内容被拼进用户输入）。
- 插话完全由本地 VAD 独立判定：用原始 AEC 后信号做 60 Hz 高通 RMS，命中即瞬时开闸恢复上行并 `response.cancel`。
- 判据（实测定稿，不要随意调低）：

| 链路 | 门限 RMS | 连续块 | 起始宽限 | 冷却 |
|---|---|---|---|---|
| 直连（209 一类） | 2200 | 6 块（120 ms） | 2.0 s | 6 s |
| 中转端侧门控（250 一类） | 2800 | 6 块（120 ms） | 2.0 s | 6 s |
| 中转服务兜底 | 2600 | 6 块（120 ms） | 2.0 s | 6 s |

- 中转侧 250 的 HAL AEC 只参考 `STREAM_MUSIC`（A/B 实测 `VOICE_CALL` 残余 RMS 7000~17883，`MUSIC` 为 0 次自打断）；`use_music_stream` 标记切 MUSIC 流，ROM 对该流固定扣 −12 dB，APK 默认 4× 数字补偿。HELLO 上报 `capture=vc`，中转 `PcmAdapter` 增益 12→1.0（旧包不上报则保持 12 兼容）。
- 验证：静默 15~20 秒会话应 0 次本地触发、0 次 `response.cancel`、0 条播报串音；正常音量说「不用说了」应立刻停播并进入下一轮。

## 4. 应用内对话音量滑块（不碰系统音量）

终端用户嫌响度大时**不要改系统档位或守护脚本基准**，用应用内滑块：

1. 偏好 `files/api_dialog_volume`（0~100，默认 **80**），`ApiKeyStore.dialogVolume()` 读取，`dialogLoudness()` 映射 `[-50,0]`。
2. 端侧 `DoubaoDirectSession` 与 `AudioEndpoint` 令 `playGain = outGain * (percent / 100.0)`；机型补偿（如 250 的 4×）保留在外层。
3. `session.create` 的 `session.audio.output.loudness` 与中转 HELLO 的 `loudness` 同步下发。**注意**：实测 `loudness` 从 0→−35 仅降约 18%（RMS 2099→1727），必须与端侧 `playGain` 叠加才能明显调小。
4. APP 设置抽屉与 Web 8080 页各加同一滑块；`/api/status` 返回 `dialog_volume`，`/api/voice` 接受 `volume`；配置重置清 `api_dialog_volume` 恢复 80%。
5. 验证日志：`VOLUME_CFG percent=80 loudness=-10 play_gain=0.80`。

## 5. ASR 判停兜底

用户说完话偶尔云端迟迟不下发 `conversation.item.input_audio_transcription.completed`，界面停在「正在识别输入」。直连 `DoubaoDirectSession` 与中转 `relay.py` 同步实现：

- 收到 `transcription.started` / `delta` 置 `asrActive`；
- 超过 2.5 s 无 `completed` / `failed`，且本地上行 RMS<180 连续 800 ms 时，主动发一次官方 `input_audio_buffer.commit` 推云端判停；
- `completed` / `failed` / `response.created` 复位。正常判停时不触发，不误伤说话中的自然停顿。

## 6. 云端计费与低成本替代路线（选型参考）

火山「豆包实时语音大模型」按 token 后付费：输入音频 80、输出音频 **300**、输入文本 10、输出文本 80、缓存命中 5（元/百万 token）。官方折算输入音频 1 秒≈6.25 token、输出音频 1 秒≈25 token，即 AI 说满 1 分钟≈0.45 元、双方各半≈0.24 元/分钟；全双工 3.0 与旧版 O2.0/SC2.0 共用该价格行，**改 `model` 字段换不到便宜档**。

| 替代 | 官方价格 | 协议与代价 |
|---|---|---|
| 火山 `Doubao-Seed-Realtime-1.0` | 0.2 元/分钟（资源包 0.18） | 另一条实时语音路径，同一把 Key，状态机改看会话创建/取消/完成事件，曲库唱歌限部分精品音色 |
| 阿里百炼 `qwen-audio-3.0-realtime-flash` | 输出文本+音频 12 元/百万 token，输入音频 6、输入文本 1.5（约 0.02~0.04 元/分钟） | OpenAI Realtime 风格 WebSocket + `Bearer`，支持语音打断、`smart_turn_v2`、联网搜索、Function Calling；无火山音色与曲库唱歌，需新账号与重写直连/中转客户端 |
| ASR + 文本 LLM + TTS 串联 | 约 0.06~0.13 元/分钟 | 延迟与插话体验明显倒退，不建议音箱主力 |

## 7. 改动后回归清单

1. 顶层 `extension` 打开唱歌/联网，确认能唱歌、能联网搜索且多轮上下文在；
2. 连问三句确认同一会话不另起一轮，点「打断」后继续对话；
3. 播报中正常音量说「不用说了」能立刻停播，静默 15 秒无自打断、无「你：」串音；
4. 应用内滑块 50% / 80% / 100% 听感线性，`/api/status` 与 APP 设置同步；
5. 说「结束对话」后重新唤醒，界面是干净的新记录，无「尚未收到回复」。
