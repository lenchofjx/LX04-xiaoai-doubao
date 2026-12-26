# LX04 Doubao Bridge · 小爱触屏音箱接入豆包

把小米小爱触屏音箱（**LX04**）改造成**豆包语音终端**：说「豆包」它就醒，屏幕上同时显示你说的话和豆包的回答；
还能在**小爱**和**豆包**两种模式之间随时切换（音量双键 / 屏幕按钮 / 语音「回到小爱」三种入口并存）。

**v1.3 起支持标准化交付（BYOK）**：买家自带云端 API Key，音箱端 APK 直连端到端实时语音服务，
**不再必须配一台常开中转机器**；一个 APK 内含「默认端侧直连」与「可选局域网中转」两种模式，在设置页人工切换。
同一个 APK 也可作为 `/vendor/app` 系统应用封进定制 `vendor.img`，配合一键刷机包交付。

> 非官方个人项目，已在两台真实 LX04 上长期运行。
> 适合愿意使用 ADB、Root 与 Docker 的动手玩家。其他型号尚未验证。

---

## 它长什么样

| 待机 | 对话中 | 播报被打断 |
|---|---|---|
| ![待机](docs/images/screen-standby.png) | ![对话](docs/images/screen-dialogue.png) | ![打断](docs/images/screen-interrupted.png) |

*以上是真实音箱界面的截图，文字为测试内容。*

---

## 能做什么

| 能力 | 说明 |
|---|---|
| 本地唤醒 | 说「豆包」进入对话，唤醒判定在音箱本地完成，不依赖网络 |
| 双模式共存 | 小爱原生唤醒与豆包唤醒互斥切换，不会同时响应 |
| 三种切换入口 | 音量 +/- 同时按（反转）／屏幕按钮（指定目标）／语音「回到小爱」 |
| 连续语音 | 一次唤醒后连续问答，回答完自动恢复聆听 |
| 双轮字幕 | 上方保留上一轮简记，下方突出当前问答 |
| 触屏控制 | 开始对话、打断播报、结束对话、回到小爱、返回儿童桌面 |
| 语音打断与结束 | 播报中再说当前唤醒词立刻打断；说「结束对话 / 再见」等结束语直接回待机（v1.4，可分别用 `files/no_voice_interrupt`、`files/no_voice_end` 关闭） |
| 自动待机 | 说结束词或安静约 45 秒，自动关闭当前云端会话 |
| 常驻与自启 | 音箱前台服务开机自启，中转服务带看门狗常驻 |
| 词表可调 | 唤醒词、切换词都是纯文本配置，改一行即生效，不用重编译 |

**硬约束（全部满足才算做完）**

1. 切回豆包必须**即时**（不接受 5–10 秒等待）。
2. 两种模式**不能双活**（不能「喊小爱同学，豆包和小爱都回答」）。
3. 从**小爱桌面**也能唤醒豆包。

---

## 它怎么工作

```mermaid
flowchart LR
    subgraph 音箱 LX04
      A[原厂小爱<br/>mivpm 常驻供 DSP 电] <-->|麦克风抢占| B[豆包 APP<br/>sherpa-onnx 本地唤醒]
      B --> C[屏幕字幕 + 8080 扫码配置页]
    end
    B -->|默认：端侧直连 BYOK<br/>WSS + X-Api-Key| E[端到端实时语音模型]
    B <-->|可选：局域网 + 设备令牌<br/>PCM 16k| D[中转服务<br/>NAS / 盒子 / Termux]
    D <-->|加密 WebSocket| E
```

三个关键设计：

- **mivpm 永远不停。** 它是原厂小爱唤醒进程，也是音频 DSP 采集通道的供电开关。
  一旦 stop，通道下电，下次开麦要重新上电、爬坡 10–15 秒——这正是很多方案里「切回来要等 5–10 秒」的根因，
  是硬件行为，APK 侧绕不过去。保持它常驻后实测：豆包让出麦克风时采集通道仍是满速，重开零爬坡。
- **唤醒判定全在本地。** sherpa-onnx KWS（Zipformer 3.3M）跑在音箱上，命中后才有网络流量。
  唤醒词表是纯文本（`box/model/wake.txt`），改词不用重编译 APK。
- **单引擎 + 命中标签直接返回。** JNI `acceptKeyword()` 直接返回命中的 `@label`，
  不再回放音频做二次判别；命中到开始说话实测 **337–482 ms**（优化前约 3.4 s）。
  推理线程数固定为 1，避免低端 SoC 上线程池空转。

---

## 目录结构

```
.
├── app/src/            Android APP 源码（LX04 上运行）
│   ├── screen/         对话界面、状态接收、前台服务、开机广播
│   └── android/        唤醒引擎、音频采集/播放、会话控制、UI 桥
├── box/                音箱端（Android shell 域）
│   ├── scripts/        守护进程、开机自启、init rc、中转启动
│   └── model/          唤醒词表与切换词表（纯文本，可直接改）
├── relay/              中转服务（NAS / 盒子 / Termux 上运行）
├── tools/              构建脚本、模型下载、KWS 离线实验脚本、部署/重置/音量运维工具
├── tests/              Python 单元测试
├── config/             设备配置模板
└── docs/               部署手册、改造总结报告、最终改造方案
```

---

## 快速开始

### 前置条件

| 条件 | 说明 |
|---|---|
| LX04 触屏音箱 | 已开 ADB（`设置 → 关于 → 版本号` 连点 7 次打开开发者选项）并 root |
| 一台常开机器 | **仅可选中转模式需要**（与音箱同一局域网，能跑 Docker 或 Termux） |
| 豆包语音 API Key | 买家自备的云端 Key（BYOK），**本仓库不提供也不分发** |
| 工具链（仅构建 APK 时需要） | JDK 17、Android SDK 34 + build-tools 34.0.0、NDK r26d/r28c |

### 1. 配置中转

```bash
cd relay
python setup_relay.py            # 交互式：填 NAS IP、音箱 IP、豆包 API Key
docker compose up -d             # 首次会构建镜像
```

`setup_relay.py` 在本地生成 `private/`（含 Key 与设备令牌）与 `.env`，权限 0600。
**这些文件已被 `.gitignore` 排除，不要提交。**

### 2. 构建并安装 APP

```bash
cd tools
python fetch_kws.py              # 拉取并校验固定版本的 sherpa-onnx 运行时与 KWS 模型
python build_runtime.py          # 编译 ARMv7 运行时（关闭 TTS/说话人分离等无用模块）
python build_screen.py           # 产出已签名的 APK
adb install -r android/build/screen/doubao-screen.apk
```

只有要改 Java 代码时才需要完整构建。若只想**改唤醒词**：改 `box/model/wake.txt` 后重新推送即可，不用重编译。

### 3. 部署音箱端守护进程

以 root 推到 `/vendor/bin/`：

```bash
adb push box/scripts/doubao_toggle.sh       /vendor/bin/doubao_toggle.sh
adb push box/scripts/doubao_autostart.sh    /vendor/bin/doubao_autostart.sh
adb push box/scripts/doubao_autostart.rc    /vendor/etc/init/doubao_autostart.rc
adb shell chmod 755 /vendor/bin/doubao_toggle.sh /vendor/bin/doubao_autostart.sh
adb reboot          # init 只在开机解析一次 rc，改完必须重启
```

> **注意**：`/vendor` 在部分 ROM 上是只读的，推送前先 `adb shell mount -o remount,rw /vendor`。
> 推送后务必用 `grep` 校验新特征是否真的落盘（静默失败很常见）。

### 4. 在盒子上跑中转（可选）

如果不用 NAS 而用安卓盒子 / Termux：

```bash
adb push box/scripts/. /data/data/com.termux/files/home/relay/
adb shell sh /data/data/com.termux/files/home/relay/precheck.sh
adb shell sh /data/data/com.termux/files/home/relay/launch.sh
```

---

## 切换入口

| 入口 | 动作 | 落到哪里 | 麦克风 |
|---|---|---|---|
| 音量 +/- 同时按 | **反转**当前模式 | 不变 | 随模式 |
| 设置抽屉「回到小爱」 | 切到小爱 | 系统桌面 | 让给小爱 |
| 设置抽屉「返回儿童桌面」 | 只切界面 | 儿童桌面 | **仍由豆包持有** |
| 语音「回到小爱」 | 切到小爱 | 系统桌面 | 让给小爱 |

v1.3 UI 方案 A 将常驻按钮由 6 个收敛到 3 个（设置、结束对话、打断/开始对话），
其余入口与二维码、Key 检测、唤醒设置、模式切换均收进设置抽屉。

「返回」是零代价的：儿童桌面不会回收豆包进程，所以回到儿童桌面后还能直接喊「豆包」。

「回到小爱」会经过小爱系统桌面，它**回收上一个前台包**（实测竞态，约 0–1/3 概率）。
被回收后看门狗会立刻拉起进程，约 6 秒内切回豆包会等模型加载，之后恢复秒切。
细节与规避方式见 [docs/TOGGLE_DEPLOY.md](docs/TOGGLE_DEPLOY.md)。

---

## 唤醒词表

### APP 内切换（推荐）

豆包对话页顶栏「唤醒词」按钮可选 6 个固定候选词，选中即生效（引擎约 2.4 秒重建）：

| 候选词 | 词表 | 4 档语速召回 | 误报 | 与「回到小爱」共存 |
|---|---|---|---|---|
| 豆包 | `d òu b āo :2.5 #0.20` | 3/4（+60% 漏） | 1/17 | 7/7 |
| 豆包豆包 | `d òu b āo d òu b āo :3.0 #0.15` | 4/4 | 0/17 | 7/7 |
| 你好小豆 | `n ǐ h ǎo x iǎo d òu :3.0 #0.15` | 4/4 | 0/17 | 7/7 |
| 豆包同学 | `d òu b āo t óng x ué :3.0 #0.15` | 4/4 | 0/17 | 7/7 |
| 小豆小豆 | `x iǎo d òu x iǎo d òu :3.0 #0.15` | 4/4 | 0/17 | 7/7 |
| 小豆同学 | `x iǎo d òu t óng x ué :3.0 #0.15` | 4/4 | 0/17 | 7/7 |

数据来源 `tools/kws_ship_config_test.py`（与设备同版本 sherpa-onnx 1.13.5，出货配置 = 候选词 + `回到小爱`，
`max_active_paths=8`；召回含 `-30% / +0% / +20% / +60%` 四档语速）。

选择结果落在 `files/wake_word`，词表写到 `files/model/wake.txt`；服务启动时用
`WakeWords.apply()` 覆盖 assets 里的默认词表，所以选择在重启后仍然有效。
候选词表与阈值必须与 `app/src/screen/WakeWords.java` 的 `CHOICES` 一致。

### 手动改词表

`box/model/wake.txt`（默认值，作为 assets 初值）：

```txt
d òu b āo :2.5 #0.20 @豆包
h uí d ào x iǎo ài :3.0 #0.10 @回到小爱
```

`box/model/wake_switch.txt`（判别器，只在主引擎命中后回看历史时用）：

```txt
h uí d ào x iǎo ài :3.0 #0.10 @回到小爱
h uí d ào x iǎo ài qǐ lái :3.0 #0.10 @回到小爱起来
...
```

语法为 sherpa-onnx 官方格式：`声母韵母 :打分 #阈值 @别名`。

**两条硬约束**（改词表前务必看 [docs/TOGGLE_DEPLOY.md](docs/TOGGLE_DEPLOY.md)）：

1. 词表是**拼音单元**，`tokens.txt` 只有 224 个声母/带调韵母、零汉字。一个词能否用，取决于每个音节能否落到已有单元上（例如轻声的 `ao` 不存在，所以轻声变体无法表达）。用 `sherpa_onnx.text2token(word, tokens=..., tokens_type='ppinyin')` 先验证。
2. 一次只挂**一个**主词。实测 6 个候选词同时挂载时，「豆包豆包」「豆包同学」掉到 **0/4** —— 它们与「豆包」共享 `d òu b āo` 前缀，互相抢 `max_active_paths=8` 的 beam。切换词「回到小爱」音素不同，可以共存（主词召回不受影响）。


---

## v1.3 产品化交付（BYOK）

- **模式判定**：`files/relay_mode` 不存在即默认端侧直连；存在即切局域网中转。设置页人工切换，不做双 APK。
- **扫码配置**：音箱 8080 本机页面固定为 `http://<音箱IP>:8080/update`（IP 动态获取，ZXing 二维码即此地址）；页面免 token 打开并内嵌当前访问令牌供 `/api/*` 调用，API 无令牌返回 403。手机扫码填 Key、自检、清除并轮换令牌、切模式、切换音色与唱歌开关、上传 APK 手动升级。
- **中转 Web 配置页**：`relay_config.py` 由 `start_relay.sh` 守护，监听 `http://<中转盒IP>:8088`（`CONFIG_PORT` 可覆盖），同样采用内嵌访问令牌 + `/api/*` 鉴权；可查看中转与 Key 状态（仅末 4 位掩码）、保存并实测火山引擎 API Key、测试当前 Key、清除 Key，写入 `.secrets/volc-api-key`（0600）后下一个会话即时生效，无需重启音频中转；另提供「开启/停止中转服务」开关，通过 `data/stop` 让看门狗暂停重拉 18878，配置页 8088 常驻可随时恢复。
- **音色与唱歌能力（v1.4.22）**：APP 设置抽屉与 Web 配置页共用「音色选择」下拉（Vivi 2.0、小何 3.0、团子 3.0、少儿故事 3.0、云舟 3.0、小天 3.0、小何 2.0、云舟 2.0、Tim/Dacey 3.0，另支持自定义复刻音色 ID）与「唱歌 / 联网」两个独立开关，选中高亮并同步显示版本号。`enable_music` 与 `enable_volc_websearch` 位于 `session.create` **顶层** `extension.dialog.extra`（与 `session` 平级，放在 `session` 内会被静默忽略），同一 Seeduplex 1.2.6.1 全双工会话内即可曲库唱歌、联网搜索并保留多轮对话与插话；发货重置恢复默认音色、唱歌与联网关闭。
- **发货重置**：`python tools/factory_reset_speaker.py --ip <SPEAKER-IP>`（或 `--serial <USB-SERIAL>`）仅清除白名单凭证与标记，恢复默认直连并输出新配置地址。
- **手动 OTA**：配置页上传 APK，校验同签名与 `assets/ota_version.txt`（`name|code|min_code`）防降级，root 守护 30 秒 watchdog 静默 `pm install -r`；无后台自动检测。
- **系统应用与部署**：`python tools/deploy_lx04.py --serial <USB-SERIAL> --system-app --reboot` 将 APK 装为 `/vendor/app/Doubao/Doubao.apk` 并部署 4 个守护文件；`--apk-only` 日常覆盖安装，`--check` 只读核对。
- **音量与播放流**：默认播报走 `STREAM_VOICE_CALL`（混音器 0 dB），`/sdcard/doubao_vol` 基准 13/20 每次切入补；若本机 HAL AEC 只参考 `STREAM_MUSIC`（如 250），在 `files/use_music_stream` 建标记即切 MUSIC 流，守护脚本将 stream 3 拉满 20/20，APK 侧默认 4× 数字补偿 ROM 固定 −12 dB 衰减，可用 `files/out_gain` 覆盖；`tools/set_volume.py` 查看与调整。
- **一键刷机包**：定制 `vendor.img`（268 MiB ext4）含系统应用与守护脚本，已裁剪停用系统应用；放在原厂刷机 exe 同级同名目录即可覆盖壳内虚拟文件。仓库不分发刷机 exe 与厂商固件。

### v1.4.9~1.4.24 交付基线（APK 1.4.24 / 131）
- **应用内对话音量（1.4.24）**：APP 设置抽屉与 Web 配置页新增 0~100% 音量滑块（默认 80%），只改 APK 内数字增益（`play_gain`）与云端 `audio.output.loudness`，不修改系统音量与守护脚本档位；直连与中转两条链路生效，发货重置恢复 80%。
- **ASR 判停兜底（1.4.24）**：云端已下发 `transcription.started`/`delta` 但迟迟无 `completed`、且本地持续静音 800ms 时，主动发官方 `input_audio_buffer.commit` 触发判停，避免一直停在识别输入状态（直连与中转均支持）。
- **免 Python 买家一键安装（1.4.23）**：`发货包/一键安装豆包.zip` 自带 `adb.exe` 与全部文件，买家双击 `.bat` 输入音箱 IP 即可把 APK 与 native libs 写入 `/vendor/app`（不执行 `pm install` 避免双份注册）、重启由 PackageManager 扫描为纯系统应用；VoiceService 首次启动自动生成默认 `service-config.json`，重启后 `.bat` 自动执行 `pm grant local.lx04.doubao.screen android.permission.RECORD_AUDIO`（从 `/data/app` 切到 `/vendor/app` 后 UID 会变化，必须重新授予录音权限，否则 AudioFlinger 拒绝录音、KWS 无法就绪），开机后扫码填 Key 即可使用。
- **全双工与多轮**：按官方 Python/Web demo 全程持续推 `input_audio_buffer.append`，不发 mute/unmute；连续对话界面，会话内完整累积，点「结束对话」或说退出词才关闭会话。
- **双向语音唤醒**：开机豆包模式，本地 KWS 词表 `你好豆包`（主词）+ `回到小爱` + `小爱同学`（切换词）；喊「小爱同学」豆包让麦给原生小爱，小爱模式 APK 以 `ACTION_PASSIVE` 被动常驻监听只听「你好豆包」，喊即切回豆包并进入对话；会话中云端 ASR 识别「小爱同学」同样退出切小爱。
- **小爱切换让麦时序（守护脚本 1.4.25）**：`box/doubao_toggle.sh` 的 `to_xiaoai()` 必须先 `mivpm_restart` 让小爱 DSP 与录音通道就绪，再延时 3 秒（且确认 `curmode=xiaoai`）才发 `ACTION_PASSIVE`；切勿恢复「先 PASSIVE 占麦、再重启 mivpm」的旧顺序，否则小爱 `app.record.start` 会延迟约 1.9s、`MICO.policy` 报 `REQUEST_RET_NOT_ALLOW`，首句丢失需喊三次。若仍丢首句可延长到 5 秒，或回退小爱模式 `ACTION_PAUSE` 放麦。完整改法与验证命令见 `docs/小爱触屏音箱接入豆包-改造总结报告-去敏版.md` 第十七节。
- **回声与自打断治理**：两台播报期上行送纯静音（全 0 帧保活），本地高置信度 VAD（209 门限 2200 / 250 门限 2800 / 中转 2600，连续 120ms、2s 宽限、6s 冷却）独立判定插话并瞬时开闸 + `response.cancel`；云端 `transcription.started/completed` 不再无条件打断。250 中转采集与音量通路对齐直连版（`VOICE_COMMUNICATION + MONO` + HAL AEC + `capture=vc` 增益 1.0 + MUSIC 流 4× 补偿）。

### v1.4 会话收敛（APK 1.4.4 / 111）

- **立刻打断**：点打断或播报中再说主唤醒词，立即清播放队列、冻结并丢弃在途 `response.*` 事件，等 `response.canceled`（5 秒兜底）后解除静音恢复聆听；会话采集与待机唤醒统一为 `VOICE_COMMUNICATION + MONO + AEC`（共享 `audioSessionId`），送 KWS 的音频经 AGC 归一化、门限 260，连续 3 块人声与 3 秒冷却防 TTS 回声自打断，正常音量即可插话，无需盖过播报（v1.4.7；`files/legacy_mic_barge`、`files/barge_min_rms`、`files/no_voice_interrupt`、`files/barge_debug` 可回退或调参）。
- **语音结束**：ASR 文本命中显式结束语（`is_goodbye`）即清播放、关云端会话、回待机，排除「先不要结束对话」「再见是什么意思」等非结束句。
- **基线一致**：1.4.4 同签名覆盖安装保留凭证与配置，并同步写入 `/vendor/app/Doubao/Doubao.apk` 与一键刷机包 `vendor.img` 基线。

---

## 文档

| 文档 | 内容 |
|---|---|
| [docs/TOGGLE_DEPLOY.md](docs/TOGGLE_DEPLOY.md) | 部署手册、切换链路、诊断命令 |
| [docs/小爱触屏音箱接入豆包-改造总结报告-去敏版.md](docs/小爱触屏音箱接入豆包-改造总结报告-去敏版.md) | 全过程记录（v1.4）、问题与踩坑清单、产品化交付 |
| [docs/小爱触屏音箱接入豆包-最终改造方案-去敏版.md](docs/小爱触屏音箱接入豆包-最终改造方案-去敏版.md) | 可复用方案（v1.4）、BYOK 双模式、系统应用与一键刷机交付 |
| [docs/architecture.md](docs/architecture.md) | 架构细节 |
| [docs/quickstart.md](docs/quickstart.md) | 快速上手 |
| [docs/build.md](docs/build.md) | 构建说明 |

---

## 排错速查

```bash
# 模式与进程
adb shell cat /sdcard/doubao_mode          # doubao / xiaoai
adb shell ps -A | grep lx04
adb shell getprop debug.doubao.mode        # 注意：这是滞后属性，不是真值

# 守护进程
adb shell tail -30 /sdcard/doubao_toggle.log

# 唤醒与音频健康度
adb logcat -d | grep -E "KWS_READY|WAKE_DISCRIM|MIC_FLOW|MIC_STARVED"
```

`MIC_FLOW` 里的 `reads` / `worst_feed_ms` 是判断麦克风是否被饿死的关键指标：
正常稳态 `reads≈250`、`worst_feed_ms` 在 130–170 ms 之间。

---

## 已知限制

- **没有真正的 AEC。** 音箱自己的播报声会被麦克风收回，靠能量门与冷却窗口抑制，
  没有完整全双工回声消除（需要参考信号 + 硬件支持）。
- **唤醒仍是拼音 KWS 的天花板。** 换算法路线（如端侧流式 ASR 文本匹配）才谈得上彻底解决。
- **切换词只做了一半。** 目前只支持语音「回到小爱」，没有语音「切到豆包」。
- **不含账号与家长端。** BYOK、扫码配置、发货重置与手动 OTA 已具备，但没有账号体系、家长端、跨天记忆或内容审核。
- **依赖原厂 mivpm 行为。** 小米系统桌面回收前台包的逻辑不受我们控制。

完整的瓶颈分级与 P0/P1/P2 升级路线见
[最终改造方案](docs/小爱触屏音箱接入豆包-最终改造方案.md)。

---

## 致谢与许可

本项目建立在 [if-lensman/xiaoai-voice-bridge](https://github.com/if-lensman/xiaoai-voice-bridge)（MIT）之上，
LX04 终端与 NAS 中转部分为其实现，本仓库贡献了完整的豆包接入、模式切换、唤醒鲁棒性改造与现场运维经验。

- 本项目代码：[MIT License](LICENSE)
- 第三方组件与模型：[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)
- 唤醒模型：sherpa-onnx `kws-zipformer-wenetspeech-3.3M`，Apache-2.0

**本仓库不包含**：任何 API Key、设备令牌、签名密钥、内网真实地址、厂商固件或解锁工具。
云端语音服务由其运营方在自有账号下提供，使用与计费条款以其为准。
