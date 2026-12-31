## [技能包 1.5.0 个人主体知识库版] — 2026-12-31

- 为符合开放平台个人主体服务类目（无「工具 > 设备管理」），技能包重定位为**纯知识/信息查询型**：`skill/` 与发布包 `dist/lx04-dual-wake-doubao-direct-personal.zip`。
- 改动：重写 SKILL.md 描述与边界声明（仅信息查询与决策参考，不连接/管理/操控硬件）；删除 `scripts/` 三个设备操作脚本；10 份 references 全量去除可执行命令与设备路径，仅保留原理、实测数据、参数表与排查思路；版本号 1.5.0。
- 预检：11 条目、39351 字节、md5 `ab1b6fbe…`；frontmatter 必填齐全，display_name 12 字符 / display_name_en 43 字符，LF、无敏感词与命令残留、zip 回读一致。
- 提交审核时服务类目选「工具 > 信息查询」或「工具 > 办公」，市场展示分类「效率工具」。

## [双线分离] — 2026-12-28

- **音箱主线回退至 1.5.9|141**：209/250 两台小爱音箱回退到车机适配前的 1.5.9（不含任何车机触控代码），仓库 `app/src/` 同步还原；后续音箱改动只走主线。
- **车机独立版本 car-1.6.3|145**：`car/ConversationActivity.java` 单独保存车机触控校准（Y 轴 `y'=0.956y+7` 按 `files/touch_y_calib` 启用，X 镜像 `x'=w-x` 按 `files/mirror_touch` 可选启用，默认均关闭）；车机当前仅启用 `touch_y_calib`。车机版产物 `car-1.6.3.apk` 单独维护，不再与音箱同步。
- 车机唤醒排障：`com.aispeech.lyra.daemon`（uid 10031）常占 `input source 1` 2ch 录音，与豆包 `VOICE_COMMUNICATION` 1ch 双路并存，非硬抢占；此前喊话无响应是豆包 KWS 采集循环未运行，重启 VoiceService 后 `KWS_READY` 恢复。

## [1.6.0~1.6.2] — 2026-12-28

- **车机触控镜像可选适配（默认关闭）**：`ConversationActivity.dispatchTouchEvent()` 增加 `files/mirror_touch` 标记，存在时按 `x' = w - x` 水平翻转触摸坐标；只影响本 Activity，不动系统分区与其他 App，删标记即关闭。
- 排查记录：Jancar 8227L 车机 GT9xx 曾出现 X 轴左右镜像（点右上角报 99、/data/system/input-manager-state.xml 仿射校准在厂商 ROM 上未生效已撤回），但车机两次重启后驱动方向自行恢复正常（点右上角报 988~992、点左上角报 16~23）。**车机当前不需要也不应启用 `mirror_touch`**，标记已移除；该开关仅保留给确属镜像的设备备用，两台 LX04 亦无标记。

## [1.5.9] — 2026-12-28

- **会话异常退出 UI 复位**：`DoubaoDirectSession` / `AudioEndpoint` 的 `finally` 在 `SessionControl.clear()` 后补发 `UiBridge.resetStaleSession()`（`{"state":"standby","only_if_active":true}`）。`StateReceiver` 仅在界面仍停在 `connecting/listening/thinking/speaking/interrupting` 时转 standby 并清上一轮文本，不覆盖 `error`/`switching`/`need_key` 及正常已结束的 `standby`。
- 修复配置 Key 期间或网络抖动导致会话建连后异常退出时，界面卡在「正在听你说」、而「打断 / 结束对话」因 `active=false` 被 `SessionControl.request()` 拦截失灵的问题；复位后「开始对话」与本地唤醒立即可用。
- 三端验证：两台 LX04 音箱系统应用覆写重启；车机普通应用安装（不碰系统分区），真实会话异常关闭后界面自动回到「待机 · 本地唤醒 / 说声「你好豆包」，开始聊天」。

## [1.5.7~1.5.8] — 2026-12-27

- **点图标启动必须进豆包模式（1.5.7）**：小爱模式 PASSIVE（`paused=false, passive=true`）下 `ConversationActivity.onResume()` 原先只判 `micPaused()`，导致点图标打开对话页却未切模式、`doubao_mode` 仍为 `xiaoai`（屏保置顶与小爱唤醒仲裁都失效）。新增 `micPassive()` 判定，PAUSE 或 PASSIVE 均自动写 `doubao` 切换请求。
- **leaving 标志加 1.5 秒有效期（1.5.8）**：切回小爱遗留的 `leaving=true` 若未被消费，会把用户随后主动点图标的 resume 误判成「离开后的短暂 resume」而吞掉切模式请求。加 `leavingAt` 时间戳，超过 1.5s 的 resume 一律视为主动进入。
- 250 端到端验证：`xiaoai + passive` → 点图标 → 自动 `switch -> DOUBAO`、`MODE=doubao` → 模拟屏保 → 2s 内 `top_watch` 拉回对话页置顶。

## [守护脚本 1.4.30] — 2026-12-27

- **豆包模式对话页置顶防屏保**：结束对话后 `ConversationActivity` 仍在前台，但小爱桌面空闲超时启动 `com.xiaomi.micolauncher/.module.lockscreen.LockScreenActivity` 会把它顶掉。新增 `top_watch` 后台轮询（2s）：仅当 `curmode=doubao` 且前台为小爱屏保时，拉回对话页置顶；不干扰主动回桌面，小爱模式完全不干预。209 模拟屏保验证：2 秒内命中 `top_watch: lockscreen -> bring conversation to front` 并恢复前台。

## [1.5.6] — 2026-12-27

- **用户输入驱动表情**：`EmotionEngine.feedUserText()` 从 `input_audio_transcription.delta/completed` 识别显式表情指令（「给一个开心的表情」「生气的样子」「笑一个」「收起表情」等），命中后强制保持 8 秒且优先级高于回复文本与韵律；要求带明确指令词或短句（≤8 字），防长句闲聊误触发。
- **新增「生气」表情**：`angry` 为第 8 种情绪，暖红 `#FF7A6B` 眼环 + 粗「八」字下压眉 + 收窄眼环 + 下弯嘴；悬浮胶囊在所有状态下同步情绪标签（不再限定 speaking）。

## [1.5.5] — 2026-12-27

- **双向唤醒协同放麦**：小爱模式被动监听（PASSIVE）下，豆包先听到「小爱同学 / 回到小爱」时主动 `paused=true` 放麦，让小爱 ASR 独占 `VOICE_RECOGNITION` 3ch，避免双路采集并存导致「小爱同学要喊两遍」；同时写 `WAKESTART`/`ACTIVE` 接入 `wake_watch` 的 TTS_FINISH+2s 恢复或 10s 兜底。

## [守护脚本 1.4.29] — 2026-12-27

- **「回到小爱」后立刻喊豆包的迟滞**：实测根因在 `to_xiaoai()` 固定 `sleep 3` 才发 `ACTION_PASSIVE`（切回小爱→PASSIVE 就绪共 4 秒），而非 APK 的 5 秒抑制窗口。
- 小爱唤醒瞬间的放麦已由 `wake_watch` 事件协同接管，故 `to_xiaoai()` 延迟 3s→**1s**；`wake_watch` 每次新唤醒刷新 `WAKESTART`，兜底超时 30s→**10s**，避免漏 `TTS_FINISH` 时长时间听不到豆包。250 回归：切回小爱→PASSIVE 就绪从 4s 缩到 2s。

## [1.5.0~1.5.2] — 2026-12-27

### 新增
- **全屏表情窗口（1.5.0）**：`RobotFaceView` 纯 Canvas 整屏即脸（深黑蓝 `#08131E` + 青色圆环眼 `#5FE0E0` + 白色眼珠 + 微笑弧），无外框、无按钮、无字幕，仅一个悬浮状态胶囊；整屏点击＝开始对话/打断，点胶囊返回聊天窗口，聊天窗口顶栏「表情 ›」进入表情窗口。10 状态映射 + 20ms RMS 联动 + `files/no_avatar` 降级。
- **端侧情绪融合（1.5.1）**：`EmotionEngine` 文本关键词（最长匹配）+ 播报 PCM 100ms 韵律（平均 RMS/方差/过零率/静音占比）推断 7 种情绪（高兴/难过/兴奋/着急/惊讶/温柔/平静），驱动眼型、眼珠、嘴型、腮红与光晕；悬浮胶囊同步显示情绪标签。
- **权限基线工具（1.5.2）**：`tools/permission_baseline.py`（save/show/restore）记录 `persist.mi.aivs.ip`、micolauncher 两项 app-op、HOME、doubao_mode 到 `/sdcard/doubao_permission_baseline.txt`，已有基线拒绝覆盖，恢复时原无记录用 `default`、空属性回写空值。
- **播报增益百分比档位（1.5.2）**：`files/api_gain_percent`（−20%~+60%、10% 一档、默认 0%），设置抽屉、Web 配置页与 `tools/set_volume.py --gain-percent` 同步，只调豆包回答不改系统音量；顺带修复 `set_volume.py` 在无 `su` 设备上的写文件问题。

## [1.5.4] — 2026-12-27

- **待机唤醒提示**：结束对话回到 `standby` 时同步清空 `user`/`assistant`，常驻显示「说声「<当前唤醒词>」，开始聊天」（青绿色），底栏同步提示；不再被上一轮文本挤掉。
- **切换抑制窗口缩短**：`WakeEndpoint` 的 `SWITCH_COOLDOWN_MS` 5000→3000、`SWITCH_SUPPRESS_MS` 5000→2000，消除「回到小爱」后要等 1~2 秒才能再喊「你好豆包」的迟滞，仍保留尾音与同句防误触。

## [1.5.3] — 2026-12-27

- **播报增益滑块修复**：`refreshVoicePanel()` 把百分比直接当 SeekBar 进度（`percent+20` 为 0~80，而 `max=8`），导致数字变、滑块不动；改为 `(percent+20)/10`。

## [守护脚本 1.4.28] — 2026-12-27

- **小爱唤醒协同让麦**：实测 `MSG_TTS_PLAY_FINISH` 只对应回答 TTS 结束（唤醒提示音结束不触发），故保留旧的快速恢复节奏：`msg.what=5007`（比 `2004` 早约 1.4s）发 `ACTION_PAUSE` 放麦，`MSG_TTS_PLAY_FINISH` +2 秒恢复 `ACTION_PASSIVE`，小爱回答播完约 3 秒即可喊「你好豆包」切回；另加 30 秒超时兜底防漏事件。
- 曾试过 1.4.26 `ACTION_PAUSE` 彻底放麦（失去双语音唤醒）与 1.4.27 静默 10 秒恢复（拖慢切回），均已回退；1.4.25 的 PASSIVE + 3 秒延迟仍是让麦基线。

# 变更日志

## [守护脚本 1.4.25] — 2026-12-26

### 修复
- **小爱切换首句识别延迟**：`to_xiaoai()` 调整为先 `mivpm_restart`、延时 3 秒且确认 `curmode=xiaoai` 后才发 `ACTION_PASSIVE`，避免豆包 PASSIVE 与小爱 `voice recognition` 抢内置麦克风（实测小爱 `app.record.start` 延迟 1.885s、`MICO.policy` 报 `REQUEST_RET_NOT_ALLOW`）；保留双向语音入口。完整改法与验证命令见去敏文档第十七/二十节。


## [1.4.24] — 2026-12-26（版本码 131）

### 新增
- **应用内对话音量滑块**：APP 设置抽屉与 Web 配置页同步新增 0~100% 滑块，默认 80%；仅作用于 APK 端侧数字增益与云端 `audio.output.loudness`，不改系统音量。
- **ASR 判停兜底**：云端开始识别但迟迟不 `completed` 且本地静音 800ms 时，主动发送官方 `input_audio_buffer.commit`，直连与中转均支持。


## [1.4.23] — 2026-12-26（版本码 130）

### 修复
- **首次系统应用安装**：`VoiceService` 在 `service-config.json` 缺失时自动生成默认直连配置，无需电脑预置；`deploy_lx04.py` 不再因安装前找不到包而退出（兼容刚刷完原厂包的首次安装）。


本项目的迭代节奏以「实测结论」驱动。每条记录都对应一次真机验证。

## [1.4.22] — 2026-12-26（版本码 129）

v1.4.9~1.4.22 依据火山官方 Python/Web demo 与两台真机实测重构，取代 v1.4.8 的 O2.0 双引擎方案（已撤销）。

### 修复
- **唱歌跑调真正根因（1.4.9）**：`extension` 应为 `session.create` 顶层字段（与 `session` 平级），此前放在 `session` 内部被服务端静默忽略，与模型版本无关；撤销 O2.0 双引擎及全部凭据，删除 `O2oSingingClient.java` / `o2o_sing.py`。
- **一问一答与打断失效（1.4.10~1.4.12）**：官方 demo 全程持续 `input_audio_buffer.append`、不 mute/unmute；会话保持至「结束对话」，点「打断」只取消当前响应；UI 改为单张连续对话卡片。
- **APP 检测密钥 IOException（1.4.11）**：`verify()` 空参回退本机 Key；补 `session.id`；移除叠加 AEC（HAL 已内置）。
- **Spinner 初始化误弹与残留记录（1.4.13~1.4.14）**：同步选中项时先摘监听；待机清空 transcript；会话内完整累积（6000 字符保尾）。
- **250 播报回声串音与自打断（1.4.17~1.4.22）**：中转采集对齐 `VOICE_COMMUNICATION + MONO` + HAL AEC + 共用 `audioSessionId`，HELLO `capture=vc` 增益 12→1.0；250 固定 MUSIC 流（HAL AEC 参考）+ 4× 补偿 −12 dB；两台播报期上行纯静音 + 本地 VAD 开闸，去掉云端 `started/completed` 无条件取消。

### 新增
- **顶层 extension 唱歌与联网（1.4.9~1.4.10）**：`enable_music`、`enable_volc_websearch` + `volc_websearch_type="web_2.0"`，同一全双工会话内生效；APP 设置抽屉与 Web 页音色下拉、唱歌/联网独立开关、唤醒词下拉与版本号同步。
- **语音让麦切换（1.4.15~1.4.16，1.4.26 定案）**：豆包模式 KWS 加「小爱同学」切换词，命中让麦给小爱；小爱模式 1.4.16 曾尝试 `ACTION_PASSIVE`，1.4.26 已回退为 `ACTION_PAUSE` 彻底放麦，切回豆包改用音量双键或设置页；会话中云端 ASR 识别「小爱同学」退出（直连与中转切换帧）。
- **本地 VAD 插话与本地人声门控（1.4.12~1.4.22）**：209 门限 2200 / 250 门限 2800 / 中转 2600，连续 120ms、2s 宽限、6s 冷却，命中瞬时开闸并 `response.cancel`；唱歌期间同样可插话。

### 验证
- 顶层 `extension` 唱歌实测输出 27.5s、帧间中位音高跳变 0.3 半音（关闭为 7.4s / 1.4）；官方 `RealtimeClient` 双轮上下文实测通过；3 词同表离线双音色召回与负例验证通过。
- 1.4.22|129 已部署 209（直连）、250（中转/双向语音唤醒）与 120 中转，两台各 12 秒静默播报 0 次自打断、0 条播报串音，用户实测背诗打断与双向切换均通过。

## [1.4.7] — 2026-12-25

### 变更

- **语音打断通路对齐转正**：会话采集由 `MIC + STEREO` 统一为 `VOICE_COMMUNICATION + MONO + AcousticEchoCanceler`，`AudioTrack` 与 `AudioRecord` 共用 `audioSessionId`；取消 ×12 硬放大，改为对送 KWS 的音频做 AGC 归一化（目标 RMS 2600，上限 12 倍），打断门限降为 260，正常音量喊「你好豆包」即可打断，无需盖过播报声。离线录下播放参考与麦克风数据做交叉相关，相关性仅 0.14，证实 HAL 已消掉线性回声，残余 ~600 RMS 为非线性残差，软件自适应滤波无效。
- **默认播放音量 16/20 → 13/20**：播报更柔和且残余回声同比降低；`/sdcard/doubao_vol` 仍可覆盖。

### 修复

- **系统应用部署脚本误卸载**：`deploy_lx04.py --system-app` 不再对已系统应用化的机器执行 `pm uninstall -k`（该 ROM 上会禁用 `/vendor/app` 系统包、清空 `RECORD_AUDIO` 授权并变更 UID，留下 ghost 记录），改为覆盖 `/vendor/app` 基线后执行 `pm install -r` + `pm enable` + `pm grant RECORD_AUDIO`。
- **灰度开关**：`files/legacy_mic_barge` 回退旧裸麦通路，`files/no_aec`、`files/barge_min_rms`、`files/no_voice_interrupt`、`files/barge_debug` 分别控制 AEC、门限、语音打断与电平日志。

### 验证

- 1.4.7（版本码 114）在两台音箱上实测 `BARGE_CAPTURE src=VOICE_COMMUNICATION ch=MONO aec=on barge_min=260.0`，欢迎语播报期 KWS 误命中 0 次，音量 13/20；`/vendor/app/Doubao/Doubao.apk` 基线同步更新，两份去敏文档升至 v1.4.7。

## [1.4.6] — 2026-12-25

### 新增

- **配置页音色切换与唱歌开关**：`POST /api/voice` 接受 `voice` 与 `music`，状态新增 `voice` / `enable_music`；预设 S2S 全双工主推音色与中英 / 美式英语音色，并支持自定义复刻音色 ID。偏好存 `files/voice_type` 与 `files/enable_music`。
- **Seeduplex 全双工唱歌能力**：开启后 `session.create` 携带 `extension.dialog.extra.enable_music=true`；`/api/test` 用当前音色与开关做真实会话往返校验，直连与中转链路均生效（中转随 HELLO 握手帧上报，旧版音箱不带字段时沿用默认音色）。

### 变更

- 1.4.6（版本码 113）已在两台音箱分别验证直连与中转模式下的音色切换与唱歌开关，非法音色 ID 被拒；`/vendor/app/Doubao/Doubao.apk` 基线同步更新，两份去敏文档升至 v1.4.6。
- 采集通路 P0 对齐代码随版合入但由 `files/p0_aec` 默认关闭，不影响 1.4.5 既有行为。

## [1.4.5] — 2026-12-25

### 修复

- **配置地址指向固定机器 / 携带随机串**：`ConfigServer.lanAddress()` 在 `WifiManager` 取到 0 时逐级回退到 `NetworkInterface`（优先 `wlan0`）与 `getprop dhcp.wlan0.ipaddress`，不再硬编码单台设备 IP；二维码与屏幕地址统一为 `http://<音箱IP>:8080/update`，页面免令牌打开并内嵌当前令牌供 `/api/*` 调用（API 无令牌仍 403，清除 Key 会轮换令牌使旧页面失效）。
- **纯系统应用本地唤醒失效**：Android 8.1 不会从 `/vendor/app` 预装 APK 自动解压 native libs，导致 `libsherpa-onnx-c-api.so` 加载失败、唤醒循环反复重试。`deploy_lx04.py --system-app` 现从 APK 提取 `lib/armeabi-v7a/*.so` 到 `/vendor/app/Doubao/lib/arm/`（0644、`vendor_app_file:s0`），并将库体积计入 `/vendor` 空间估算。

### 变更

- 1.4.5（版本码 112）已在两台音箱分别验证直连与中转模式；`/vendor/app/Doubao/Doubao.apk` 基线同步更新，两份去敏文档升至 v1.4.5。

## [1.4.4] — 2026-12-25

### 修复

- **点打断要等播完才停**：直连会话补齐 `cancelResponse` / `clearPlayback` / `finishResponse` 状态机，立刻清播放队列并冻结在途 `response.*`（音频与字幕），收到 `response.canceled` 后解除静音（实测 252 ms 确认 / 266 ms unmute），5 秒兜底；不在播报时点打断直接恢复监听。
- **语音打断无效**：直连分支接入本地 KWS 抢话检测，播报中再说当前主唤醒词即可打断；高通 RMS 门限 + 连续 3 块人声 + 3 秒冷却 + 关键词命中防 TTS 回声自打断，`files/no_voice_interrupt` 可关闭。
- **说「结束对话」仍继续监听**：移植 `session_policy.is_goodbye` 显式结束语判定，命中即清播放、关云端会话、回待机，13 正例 / 8 反例通过；`files/no_voice_end` 可关闭。
- **增量构建重复 ZIP 条目**：基线 APK 已含 `assets/licenses/*` 与 `assets/ota_version.txt` 时跳过写入，避免 `apksigner` 报 Duplicate ZIP entry。

### 变更

- 1.4.4（版本码 111）同签名覆盖安装保留凭证与配置，并同步写入 `/vendor/app/Doubao/Doubao.apk` 基线；两份去敏文档更新至 v1.4。

## [1.3.0] — 2026-12-25

### 新增

- **BYOK 单 APK 双模式**：默认端侧直连火山引擎 Seeduplex（自带 Key，不经云中转），
  可选局域网中转，设置页人工切换；`files/relay_mode` 存在与否决定模式，清 Key 不改模式。
- **8080 扫码配置页**：ZXing 二维码 + 随机 token 鉴权（无 token 403）；支持 Key 保存与自检、
  清除并轮换 token、运行模式切换、APK 手动上传升级。UI 方案 A 常驻按钮 6→3。
- **手动 OTA**：配置页人工上传 APK，校验同签名与 `assets/ota_version.txt`（`name|code|min_code`）
  防降级，root 守护 30s watchdog 静默 `pm install -r`；移除后台自动检测。
- **运维工具**：`tools/deploy_lx04.py`（`--system-app` / `--apk-only` / `--check`）、`tools/set_volume.py`、`tools/permission_baseline.py`（权限基线备份与回退）。
- **系统应用化**：`/vendor/app/Doubao/Doubao.apk` + 4 个守护文件；

### 修复

- **直连字幕与多轮对话**：修复 `responseId` 过早 retired 导致文字停在「正在组织回答」，
  以及 unmute 早于播放完成、flush 后播放头基准未归零导致第二轮失声。
- **Android 8.1 TLS/WS 假通**：手写 SSLSocket 握手成功但服务端不回 `session.create`，
  改用 OkHttp 3.14.9 + Okio 1.17.2。
- **输出音量偏小**：播报改走 `STREAM_VOICE_CALL`（恒 0 dB），`raise_volume()` 每次切入补音量基准
  抵消小爱改档位，`out_gain` 软拐点限幅防削波。
- **系统应用 OTA**：shell SELinux 域禁止 remount `/vendor`，改走标准 `pm install -r`；
  去掉 `pm path` 对 `base.apk` 后缀的依赖；PID 文件写入 5 次重试。

### 文档

- 改造总结报告与最终改造方案同步更新至 v1.3（去敏版），并同步飞书云文档。

## [0.2.0] — 2026-12-10

### 新增

- **三种切换入口并存**：音量双键（反转）、屏幕按钮（指定目标）、语音「回到小爱」，
  互斥逻辑统一收敛到守护进程的 `switch_to()`。
- **APP 按钮切换**：屏幕顶部「回到小爱」／「返回」，底部保留「切到豆包」作为备用。
- **语音切换词**：判别器词表 `box/model/wake_switch.txt`，命中主唤醒词后回看最近 2.5 秒音频判定。
- **浮动提示胶囊**：所有一次性反馈统一为界面底部浮起提示，1.8 秒自动淡出。
- **看门狗自愈**：小爱模式进程缺失时 `PAUSE` 预热，豆包模式进程缺失时 `RESUME` 拉起。
- **部署与文档**：`docs/TOGGLE_DEPLOY.md`、改造总结报告、最终改造方案（含横向对比与升级路线）。

### 修复

- **唤醒词鲁棒性**：主词由四字「豆包豆包」改为两字「豆包」（`:2.5 #0.20`），
  离线召回从 8/13 提升到 11/13，快读连读与儿化音不再漏识别。
- **采集前端削波**：固定 ×12 硬钳位改为 RMS 自适应 AGC（目标 RMS 2600，增益 1.0–40.0，
  SMOOTH 0.5，静音回落）。硬钳位正是「语速一快就识别不了」的物理原因。
- **切换后误唤醒**：切换命中后阻塞等待 `paused` 落地，并跳过前 0.5 秒再做二次判别，
  消除同一句尾音造成的二次触发。
- **TTS 自打断**：默认关闭 `voice_interrupt`，并为打断链路加 RMS 归一化、
  能量门（`RMS>180`）、连续 3 块确认与 3000 ms 冷却。
- **回桌面落点**：只 `finish()` 会退回上一级页面（小爱锁屏／技能页）。
  新增 `HomeReturn`，显式发 `ACTION_MAIN + CATEGORY_HOME` 落到系统桌面。
- **请求通道权限**：sdcardfs 忽略 `chmod/chown`，守护进程 rc 需补 `sdcard_rw` 组
  （init 只在开机解析 rc，改完必须重启）。
- **守护进程性能**：请求消费改用 shell 内置 `read`，消除每 0.2 秒 3 次 fork
  造成的 `worst_feed_ms` 654–883 ms 抖动。

### 已知问题

- 无真正 AEC，播报回声靠能量门抑制。
- 语音切换只支持「回到小爱」，未实现「切到豆包」。
- 切回小爱经过系统桌面时存在约 0–1/3 概率的进程回收竞态，看门狗已兜底但无法根除。

## [0.1.0] — 2026-12-08

### 新增

- LX04 上的豆包对话 APP：本地唤醒（sherpa-onnx KWS）、连续语音、双轮字幕、触屏控制。
- NAS / 盒子中转服务：音频转换、会话中转、字幕下发。
- 开机自启与常驻看门狗。

### 修复

- 中转服务日志无限增长导致磁盘写满（2026-12-09 事故，16 小时刷到 1GB）。
- 监听 socket 失效后 asyncio `_accept_connection` 抛 `OSError(EINVAL)` 无限重试。

---

**说明**：本仓库建立在 [if-lensman/xiaoai-voice-bridge](https://github.com/if-lensman/xiaoai-voice-bridge)（MIT）之上。
0.1.0 及之前的部分由原作者实现，本仓库贡献始于 0.2.0。
