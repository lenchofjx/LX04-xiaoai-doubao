---
name: lx04-dual-wake-doubao-direct
display_name: 老安卓语音设备改造知识库
display_name_en: Legacy Voice Device Retrofit Knowledge Base
description: 查询老款安卓触屏音箱与电视盒子接入大模型语音对话时的技术方案、原理与排障知识时使用。提供三条技术路线取舍、开源项目生态对比、本地唤醒与采集前端原理、双助手互斥与让麦时序、全双工对话质量、音频流衰减与增益、BYOK 直连与局域网中转架构、扫码配置与情绪表情联动、服务保活与 OTA 原理，以及喊不醒、抢麦、无声、断联、识别异常等问题的成因分析与排查思路。仅提供信息查询与技术判断，不连接、不管理、不操控任何硬件设备，不提供刷机、安装或设备控制脚本。
description_zh: 老款安卓语音设备接入大模型的技术原理、方案对比与排障知识库，仅作信息查询与决策参考。
description_en: A knowledge base for researching legacy Android touch speakers and TV boxes retrofitted with LLM voice dialogue. Covers architecture trade-offs, open-source ecosystem comparison, local wake-up and audio capture principles, dual-assistant microphone handoff timing, full-duplex dialogue quality, audio stream attenuation and gain, BYOK direct WSS and LAN relay architecture, QR configuration and emotion expressions, keepalive and OTA principles, plus cause analysis for missed wake-up, audio contention, silence, disconnection, and recognition failures. Information and technical judgment only: does not connect to, manage, or control hardware devices and provides no flashing, installation, or device-control scripts.
version: 1.5.0
author: 山星点点
agent_created: true
---

# 老安卓语音设备改造知识库

## 概述

本技能是一本**纯知识型参考资料**，整理自老款安卓触屏音箱（典型为 LX04 一类固件）与电视盒子接入端到端实时语音大模型过程中的选型结论、实测数据与排障经验。它只回答「是什么、为什么、怎么判断、有哪些取舍」，供方案评估与问题诊断时查阅。

**边界声明**：本技能不连接、不管理、不操控任何硬件设备，不执行设备命令，不提供刷机、安装、调试或设备控制脚本，也不代为修改设备配置。涉及固件刷写、系统分区写入或运行时权限的操作，请由具备相应资质的技术人员自行评估风险并依据厂商规范处理。

知识结构上分为「架构与选型」「唤醒与音频」「对话与交互」「稳定性与排障」四组，共 10 份分主题参考文档。

## 用户诉求路由

根据问题按需加载对应文档，不要一次全读：

| 关注点 | 加载文档 |
|---|---|
| 能不能改、三条路线怎么选、成本与替代模型、开源项目生态、适用边界 | `references/solution-overview.md` |
| BYOK 直连与局域网中转的架构差异、凭证存放原则、扫码配置页、Android 8.1 TLS 兼容性 | `references/byok-direct-and-config.md` |
| 全双工协议原理、插话与自打断治理、播报期回声门控、应用内音量、判停兜底、云端计费 | `references/full-duplex-and-quality.md` |
| 喊不醒、要凑近喊、唤醒延迟高、CPU 占用、灵敏度分档与实测数据 | `references/wake-tuning.md` |
| 麦克风独占与 SoundTrigger 区别、双助手互斥原理、让麦时序、看门狗与桌面竞态 | `references/dual-mode-and-daemon.md` |
| 中转服务职责、二进制帧协议、令牌鉴权、休眠保活三层防护、断联排查顺序 | `references/relay-and-keepalive.md` |
| 声音小、系统音量档位与流衰减、音频流选择、AEC 参考与数字增益、削波限幅 | `references/audio-output.md` |
| 手动 OTA 与防降级原理、系统应用化概念、UID 与录音权限关系、Windows 脚本换行符坑 | `references/ota-and-system-app.md` |
| 症状速查表、按类别归档的根因分析与核查要点 | `references/troubleshooting.md` |
| 完整实战复盘、前后数据对比与真实时间线 | `references/case-study.md` |

## 核心判断原则

1. **先链路，后唤醒**：网络与上游建连未通时不要调唤醒参数，否则会把网络问题误判为模型质量差。
2. **先信号，后模型**：绝大多数「喊不醒」出在采集前端（音源、声道、增益门限），不是识别模型不行。
3. **唤醒三要素**：通话类音源通常自带降噪与 AGC；必须单声道；增益门限要按实测底噪与说话电平定，凭感觉设会永不启动。有实测案例中立体声申请拿到「有会话无数据」的死流，改单声道后有效电平相差约 82 倍。
4. **低端 SoC 三条硬约束**：推理线程数取 1；一个进程只留一个采集 worker；单块推理耗时与音频时长之比超过 0.5 就要警惕 CPU 抢占。
5. **命中即返回关键词**：让唤醒引擎直接返回命中词，避免命中后回放历史音频做二次判别（实测曾额外吃掉约 2.95 秒中的 2.95 秒）。
6. **麦克风硬件独占，但让麦时序决定首句识别**：SoundTrigger 低功耗唤醒可与另一路采集并存，但内容识别要开 3ch 录音通道，两路采集并存时可能出现音频策略拒绝（`REQUEST_RET_NOT_ALLOW`）。双助手协同的关键是「先让原厂 DSP 与录音通道就绪，再决定新助手何时恢复被动监听」，切忌先占麦再重启原厂语音服务。
7. **播放流按机型 HAL AEC 参考定**：语音通话流通常恒为 0 dB 衰减；媒体流在低档位可能被扣 6~18 dB。部分机型 HAL 只参考媒体流，不能一概而论。
8. **凭证隔离**：自带凭证模式下凭证只存应用私有目录并收紧权限；中转模式下设备端不接触云端凭证，只认固定帧格式。凭证不得写入文档、仓库或日志。
9. **一个 APK 两种运行模式**：运行模式由单一标记判定并在设置页人工切换，两条路线共用唤醒、采集、播放、字幕与保活逻辑，避免维护双构建线。
10. **Android 8.1 用成熟网络库**：手写 TLS 在低版本可能出现握手成功但服务端不回建会话的假通状态；成熟 HTTP/WebSocket 库组合更稳。
11. **全双工持续推流，播报期上行纯静音 + 本地 VAD 开闸**：播报时发全 0 帧保活、本地高置信度人声命中才瞬时开闸，避免播报声被云端识别成用户插话导致自打断。
12. **`extension` 放会话创建顶层**：唱歌与联网开关与会话参数平级，嵌进会话内部会被静默忽略。
13. **应用内音量与系统音量分层**：应用内 0~100% 滑块同时映射端侧数字增益与云端响度参数；云端响度单独调节幅度有限，需与端侧增益叠加。
14. **判停兜底**：云端已开始转写但长时间未给完成事件、且本地持续静音时，主动提交音频缓冲作为兜底；正常判停不触发。
15. **UID 变化会影响运行时权限**：应用从普通安装迁移到系统分区后 UID 改变，录音运行时权限不会自动继承，这是「装完唤不醒」的常见原因。
16. **shell 脚本换行符红线**：Android 8.1 的 `sh` 不接受 CRLF，且缺少部分 GNU 工具；Windows 侧编辑后必须保持 LF。

## 常见排障切入顺序

| 现象 | 优先判断的层面 |
|---|---|
| 完全喊不醒，但界面按钮能进对话 | 采集音源、声道与增益门限 |
| 能唤醒但要喊多次 | 底噪与说话电平差、双路采集并存 |
| 唤醒后等几秒才响应 | 命中后二次判别、上游会话建立耗时 |
| 说两句就断 | 中转服务存活、休眠保活与监听自愈 |
| 两个助手互相抢答 | 原厂唤醒开关未关闭、存在两条活跃采集流 |
| 声音比原厂小 | 音频流衰减档位、系统音量基准、机型 HAL AEC 参考 |
| 有字幕无声音 | 输出路由、系统静音策略、账号侧音频策略 |
| 切换后首次识别丢句 | 让麦时序与录音通道就绪顺序 |
| 配置页显示连接异常 | 配置文件属主与 SELinux 上下文、token 鉴权 |

## 资源清单

- `references/` — 10 份分主题知识文档，按需加载。
