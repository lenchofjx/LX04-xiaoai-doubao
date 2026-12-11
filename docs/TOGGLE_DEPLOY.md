# 音量键切换小爱/豆包 — 部署与验证说明

> 状态：**方案已写好，但尚未在设备上启用**。请在音箱旁按本说明操作。
> 日期：2026-12-08

## 一、原理

| 模式 | mivpm（小爱固件唤醒） | 豆包服务 | 语音唤醒词 |
|---|---|---|---|
| 豆包模式 | `stop`（关） | 前台常驻 | 喊「豆包豆包」 |
| 小爱模式 | `start`（开） | 停止 | 喊「小爱同学」 |

- 小爱的语音唤醒由系统服务 `mivpm`（进程 `MiVpmService`）负责。
  - 已验证：`stop mivpm` → `init.svc.mivpm=stopped` 且进程消失、不会自动重启；`start mivpm` → 立刻恢复。纯命令开关、可逆。
- 切换手势：**音量+ 与 音量- 在 1.5 秒内同时按**（平时几乎不会误触，也不像长按音量+会连调音量）。
- 按键监听用 `getevent` 读原始 input 事件：**只需 `/dev/input/event0`(mtk-kpd)**——音量+ 与 音量- 两个键都在这个设备上（event1 是电源+音量-，用不到）。
  - **坑**：本 ROM 的 `getevent` 一次只接受**一个**设备文件，`getevent -t event0 event1` 会直接打印 Usage 且不监听。所以脚本只监听 event0。
  - adb 为 root 且在 input 组，设备可打开。

## 二、启用前必须先验证的两件事（无人值守做不了，必须人在设备旁）

### 1. 验证 getevent 能捕获真实物理按键
```bash
ADB="D:/WorkBuddy/2026-12-05-13-21-40/tools/platform-tools/adb.exe"
D="$ADB -s 192.168.1.101:5555"
# 开一个 20 秒监听
$D shell "timeout 20 getevent -t /dev/input/event0 > /sdcard/keytest.log 2>&1" &
# 【此时立刻去按音箱音量+/-几下】
# 20 秒后读
$D shell "cat /sdcard/keytest.log"
```
- 看到 `0001 0073 00000001`（音量+按下）、`0001 0072 00000001`（音量-按下）即正常。
- **若日志为空**：说明这个 ROM 的按键不走这两个节点或 getevent 被 SELinux 挡，本方案不成立，停止，别往下做。

### 2. 验证常驻脚本能否在开机自启下稳定存活
上一次「看门狗」方案就栽在这里：新建 init service 不生效、adb shell 退出会杀后台进程。
本脚本必须真正 7×24 常驻。验证方法见第四步「重启验证」。

## 三、部署步骤（验证 1 通过后再做）

```bash
export MSYS_NO_PATHCONV=1
ADB="D:/WorkBuddy/2026-12-05-13-21-40/tools/platform-tools/adb.exe"
D="$ADB -s 192.168.1.101:5555"
SRC="D:/WorkBuddy/2026-12-05-13-21-40/xiaoai-voice-bridge/run/box"

# 1. vendor 分区 remount 可写（重启后会恢复只读，每次都要）
$D shell "mount -o remount,rw /vendor"

# 2. 推送切换脚本
$D push "$SRC/doubao_toggle.sh" /vendor/bin/doubao_toggle.sh
$D shell "chmod 755 /vendor/bin/doubao_toggle.sh; chown root:shell /vendor/bin/doubao_toggle.sh"

# 3. 把切换脚本挂到已验证有效的自启脚本末尾
#    （doubao_autostart.sh 开机确实会执行；在它最后一行之后追加：）
$D shell "cat >> /vendor/bin/doubao_autostart.sh <<'EOF'
# 启动音量键切换守护（后台）
nohup /vendor/bin/doubao_toggle.sh >/dev/null 2>&1 &
EOF
"
$D shell "sync"

# 4. 重启验证（见下一步）
```

> 注意：如果 `nohup ... &` 在开机后仍被系统杀掉（和看门狗一样的坑），
> 则改用 init rc 的 `exec` 方式直接在 `doubao_autostart.rc` 里加一行：
> `exec u:r:shell:s0 -- /system/bin/sh /vendor/bin/doubao_toggle.sh`
> 这是 init 直接托管的进程，存活率最高。

## 四、重启验证

```bash
$D reboot && $D wait-for-device && sleep 40
# 1. 守护进程是否在跑
$D shell "ps -A | grep -i doubao_toggle | grep -v grep"
# 2. 守护日志
$D shell "cat /data/local/tmp/doubao_toggle.log"
# 3. 【设备旁】同时按音量+/-，再看日志是否出现 CHORD detected 和 switch -> ...
# 4. 确认切换结果
$D shell "echo mivpm=\$(getprop init.svc.mivpm); echo doubao_pid=\$(pgrep -f local.lx04.doubao.screen | head -1)"
```

## 五、回滚

```bash
$D shell "mount -o remount,rw /vendor; rm -f /vendor/bin/doubao_toggle.sh"
# 并删除 doubao_autostart.sh 末尾追加的那段 nohup（或整脚本从本地重新 push 干净版）
$D shell "start mivpm; am start-foreground-service -n local.lx04.doubao.screen/.VoiceService"
```

## 六、已知风险 / 待办

1. **getevent 捕获未验证**：无人值守两次测试（真实按键、sendevent 注入）日志均为空。必须设备在身旁实测。
2. **常驻存活未验证**：看门狗有前车之鉴。若 nohup 被杀，改用 init rc exec。
3. **唤醒词仍是「豆包豆包」**：本方案没改唤醒词，切到豆包模式后仍喊「豆包豆包」。
   若想统一喊「小爱同学」唤醒豆包，需另改 `files/model/wake.txt`（项目里已记录方法）。
4. **防抖 3 秒**：连续快速同时按可能被忽略，属预期。
5. 切换脚本里 `to_doubao` 会拉起 ConversationActivity，屏幕上会显示豆包对话界面。

---

## 七、切换入口与界面收尾（2026-12-09 更新）

三条入口，互斥逻辑都在守护进程 `switch_to()`：

| 入口 | 动作 | 请求文件 |
|---|---|---|
| 音量+/- 同时按 | 反转当前模式 | 无（守护进程内部 `toggle`） |
| 豆包页「回到小爱」/「切到豆包」 | 明确目标 | `/sdcard/Android/data/<pkg>/files/doubao_switch.req` |
| 语音「回到小爱」 | 明确目标 xiaoai | 同上（唤醒判别器判定后写） |

**顶部两个按钮别混淆**（2026-12-09 晚定稿）：

| 按钮 | 落点 | 模式 | 麦克风 | 实现 |
|---|---|---|---|---|
| 回到小爱 | 系统桌面 `com.xiaomi.micolauncher` | 切到 xiaoai | 让出（PAUSE） | `switchToXiaoai()` → 写请求 + `HomeReturn.go()` + `finish()` |
| 返回 | 儿童桌面 `com.gkid.gkidshow` | **不变**（仍 doubao） | 仍握着，儿童桌面上可喊「豆包」 | `backToKids()` → `HomeReturn.goKids()`，不 finish |

gkidshow 到前台**不会** force-stop 豆包（实测 pid 不变），所以「返回」是零代价的；
「回到小爱」走 micolauncher，才有下面那段 force-stop 的副作用。

底部「切到豆包」按钮**保留备用**：正常从小爱模式点磁贴进页面时 `onResume` 会自动要回麦克风，
但服务刚重启 / 请求被吞时手动点一次能救回来。

**回桌面用 `HomeReturn.go()`**（`ACTION_MAIN` + `CATEGORY_HOME`，系统默认桌面 = `com.xiaomi.micolauncher/.Launcher`）。
只 `finish()` 会退回任务栈下一层（实测是小爱锁屏 / patchwall 技能页），不是桌面。

**已知代价：micolauncher 会 force-stop「上一个前台包」。**
logcat：`MICO.util ... quit package local.lx04.doubao.screen` → `ActivityManager: Force stopping ... from pid 1037`。
实测这一下是**竞态**的（同一套命令 3 次里 0~1 次被杀），且杀过之后进程不再被记账，后续回桌面通常不杀。
被杀的代价：进程 ~1s 重建、`KWS_READY load_ms≈5200`，这 6 秒内切回豆包会等；之后完全无感（`wait_rec=0ms`）。

**看门狗补了两条自愈**（`doubao_toggle.sh` watchdog）：
- 小爱模式进程没了 → `PAUSE` 预热（切回秒醒）。
- 豆包模式进程没了 → `RESUME` 拉起（原来只管 mivpm，从豆包页按返回被 force-stop 后就永久躺着）。

**切换完成信号**：`VoiceService` 收到 `PAUSE`/`RESUME` 后经 `UiBridge.mode()` 广播 `{"mode":"xiaoai"|"doubao"}`，
界面据此给浮动提示（`ConversationActivity.showHint()`，底部胶囊 1.8s 淡出）并做收尾。
`UiBridge.mode` 必须是 `public`（VoiceService 用反射 `getMethod` 调）。

**小爱模式下从桌面点「豆包对话」**：`ConversationActivity.onResume` 检测 `SessionControl.paused` →
自动写 `doubao` 请求 + 提示「正在切换回豆包…」，不用再按音量双键（实测 0.6s 出声）。

验证命令：
```bash
$D logcat -d | grep -E "HINT|MODE_EVENT|HOME_RETURN|Force stopping local|KWS_READY"
# 期望：HINT 正在切回小爱… → HOME_RETURN home → (可能) Force stopping → 进程 RESUME 自愈
```

---

## 八、唤醒词可配置（2026-12-11）

豆包页顶栏「唤醒词」→ 选固定候选词，立刻生效（引擎重建实测 **2.4 秒**）。

| 环节 | 实现 |
|---|---|
| 候选词与阈值 | `app/src/screen/WakeWords.java` 的 `CHOICES`（6 个） |
| 选择持久化 | `files/wake_word`（只存 id） |
| 词表落盘 | `files/model/wake.txt` = 候选词行 + `回到小爱` 行 |
| 触发重建 | `VoiceService.ACTION_SET_WAKE_WORD` → `SessionControl.reloadRequested` |
| 真正重建点 | `WakeEndpoint.runForever` 外层循环，`captureLoop` 返回 `RELOAD` 时执行 |

**为什么必须重建引擎**：`kws_bridge.cpp` 里 `keywords_file` 是 `create()` 时的字符串，
spotter 创建后不再读文件。改 `wake.txt` 不会自动生效。

**重建时机**：`captureLoop` 一发现 `reloadRequested` 就返回 `RELOAD`，`finally` 先释放麦克风，
外层再新建引擎。这样不必等切到小爱模式才生效；重建窗口没有引擎在跑，不会误唤醒。

**离线实测**（`tools/kws_ship_config_test.py`，与设备同版本 sherpa-onnx 1.13.5，
出货配置 = 候选词 + `回到小爱`，`max_active_paths=8`）：

| 候选词 | 4 档语速召回 | 误报 | 切换词召回 |
|---|---|---|---|
| 豆包 | 3/4（+60% 漏） | 1/17 | 7/7 |
| 豆包豆包 / 你好小豆 / 豆包同学 / 小豆小豆 / 小豆同学 | 4/4 | 0/17 | 7/7 |

**6 个候选词不能同时挂**：实测同时挂载时「豆包豆包」「豆包同学」掉到 0/4——它们与
「豆包」共享 `d òu b āo` 前缀，互相抢 `max_active_paths=8` 的 beam。所以设计成「一次只挂一个」。
切换词「回到小爱」音素完全不同，与任一候选词共存都不影响召回。

**拼音可表达性**：`tokens.txt` 只有 224 个拼音单元、零汉字。加新候选词前先用
`sherpa_onnx.text2token(word, tokens=..., tokens_type='ppinyin')` 确认每个音节都能落到已有单元
（例如轻声 `ao` 不存在，轻声变体无法表达）。

### 已修的 bug：语音切到小爱后模式又被改回豆包

**现象**：语音说「回到小爱」→ 界面回到桌面，但唤醒模式仍是豆包；按钮点「回到小爱」则正常。

**根因**：`ConversationActivity.onResume()` 原来是

```java
leaving=false;                 // 先无条件清空
...
if(!leaving && micPaused()) {  // 条件恒为真
    requestSwitch("doubao");   // 每次都自动抢麦
}
```

语音切换只让页面**退到后台**（不像按钮路径会 `finish()`）。系统在合适时机把它短暂 resume 一下，
`onResume` 就误判成「用户主动进豆包页」，立刻发 `doubao` 请求把小爱模式改回去。
守护进程日志证据：`switch req: target=doubao ... already doubao, ignored` 紧跟在语音切换之后。

**修复**：
1. `onResume` 先记旧值再清空——`boolean returningFromLeave=leaving; leaving=false;`，用旧值判断。
2. `leaveToHome()` 补 `leaving=true`（语音路径原本压根没置位）。

**回归注意**：`leaving=true` 的那次 resume 会跳过自动抢麦并消费掉标志；
用户之后主动点磁贴进来时标志已是 false，仍能自动要回麦克风（实测 0.6s 出声，行为不变）。

> **自测陷阱**：用同一台设备外放 TTS 音频去测唤醒不可靠——默认音源是
> `VOICE_RECOGNITION`（带 AEC），会把自己的扬声器声音消掉，日志表现为
> `rmsL=3 peakL<30`。要复现设备采集效果需临时删 `files/use_voicerec` 改用 `MIC`
> 音源（测完记得恢复）。

