#!/system/bin/sh
# 音量+ 与 音量- 同时按 -> 在「豆包模式」和「小爱模式」间切换（跑在 shell 域，开机由 init 拉起）
#
# 豆包模式：mivpm 保持运行给 DSP 供电且 DIS_VOICE_WAKEUP 关闭小爱唤醒 -> 豆包持有麦克风，
#   本地 KWS 听「你好豆包 / 小爱同学 / 回到小爱」；喊「小爱同学」即让麦切到小爱模式。
# 小爱模式：mivpm 重启恢复 EN_VOICE_WAKEUP，豆包进程转为 PASSIVE 被动常驻监听（只听「你好豆包」）
#   -> 喊「小爱同学」由小爱 DSP 响应；喊「你好豆包」即切回豆包模式并进入对话。
#
# 小爱唤醒走 SoundTrigger 低功耗通道，不经过 Android AudioRecord 独占，
# 注意（2026-12-27 实测）：PASSIVE 持续占 VOICE_COMMUNICATION 1ch，与小爱 ASR 的
# VOICE_RECOGNITION 3ch 抢麦，MICO.policy 报 REQUEST_RET_NOT_ALLOW，多轮切换后可能出现
# 「能唤醒小爱但识别不了说话」。曾短暂改 PAUSE 彻底放麦，但会失去「你好豆包」语音切回，
# 已按用户要求回退 PASSIVE 保留双向语音唤醒；后续需做小爱唤醒事件协同让麦。
# 豆包模式必须 DIS_VOICE_WAKEUP，否则双活抢答。
#
# 【为什么 mivpm 必须一直跑】它是音频 DSP 采集通道的"供电开关"。
#   stop 掉之后通道下电，无论谁再开麦克风都要重新上电：实测 hw_ptr 前 5 秒完全不动，
#   10-15 秒才爬到 16000 帧/秒 —— 这就是「切回豆包要等 5-10 秒」的真凶（硬件行为）。
#   保持运行后实测：豆包让出时 hw_ptr 仍 16292 帧/秒；豆包重开 worst_read=40ms，零爬坡。
#
# ===== 关键约束（2026-12-08 实测，勿删）=====
# 1) start/stop mivpm 只有 init 域能做。守护进程是 u:r:shell:s0，写 ctl.start/ctl.stop 会被拒
#    （avc: denied { set } property=ctl.mivpm）；shell 域也不能 runcon 到 su 域。
#    → 解法：守护进程只写 debug.doubao.mode 属性（shell 域对 debug.* 有 set 权限），
#      由 /vendor/etc/init/doubao_autostart.rc 的 on property: 规则让 init 去开关 mivpm。
# 2) /proc 挂载是 hidepid=2,gid=3009：只有 readproc 组能看见别的进程。
#    init 拉起的服务若不写 group readproc，pidof / ps -A 一律看不到别人（会误判「没起来」，
#    导致 to_doubao 每次都空等满 4 轮 = 8 秒，这正是「切回豆包要等 5-10 秒」的真正原因）。
#    → rc 里必须 group root input readproc；脚本里优先用 dumpsys 判定，双保险。
# 3) 音量+ 0073 在 /dev/input/event0，音量- 0072 在 /dev/input/event1，不在同一节点，
#    getevent 必须「不带设备名」监听全部。
# 4) getevent 输出全缓冲：用 -c N 读满后进程正常退出才 flush；绝不用 -c 1（会丢同批事件）。
# 5) am 的输出绝不能重定向到 /sdcard（binder 会报 Failed transaction），必须 >/dev/null。
# 6) 本 ROM 无 awk/stdbuf，shell 是 mksh：${var%%|*} 里的 '|' 会被当 glob 的特殊字符而失效，
#    参数展开模式里绝不能用 '|'。
# 7) getevent 两种输出格式都要兼容（5 字段 / 6 字段带设备名）。
# 8) shell 域不能写 /data/local/tmp，日志/状态一律放 /sdcard。

set -f

D=/sdcard
LOG=$D/doubao_toggle.log
MODE=$D/doubao_mode
STATE=$D/doubao_chord.state
SIMSTATE=$D/doubao_chord.sim
TMP=$D/doubao_batch.txt
RAW=$D/doubao_raw.txt
KEY0=$D/doubao_key0
KEY1=$D/doubao_key1
KPID=$D/doubao_keyloop.pid
WKPID=$D/doubao_wake_watch.pid
TOPPID=$D/doubao_top_watch.pid
ACTIVE=$D/doubao_xiaoai_active
LASTACT=$D/doubao_xiaoai_last_act
WAKESTART=$D/doubao_xiaoai_wake_start
PIDF=$D/doubao_toggle.pid
VPM=/system/bin/MiVpmClient
WUWSTATE=$D/doubao_wuw.state
# 切换忙锁：切换耗时可达数秒，期间 watchdog 若按旧模式文件动作会打架（见 toggle()）。
SWITCHING=$D/doubao_switching
PKG=local.lx04.doubao.screen
SVC=$PKG/.VoiceService
LAUNCHER=com.xiaomi.micolauncher/.Launcher
PROP=debug.doubao.mode
OTA_REQ=$D/Android/data/$PKG/files/doubao_ota.req
OTA_LOG=$D/doubao_ota.log
OTA_PREFIX=$D/Android/data/$PKG/files/
ACTION_PAUSE=local.lx04.doubao.screen.action.PAUSE
ACTION_PASSIVE=local.lx04.doubao.screen.action.PASSIVE
ACTION_RESUME=local.lx04.doubao.screen.action.RESUME
DEBOUNCE=3
BATCH=4
WINDOW=1
# ---- 软件切换请求通道（2026-12-09）----
# APK 按钮 / 语音切换词都写「目标模式」到请求文件，守护进程消费后调用对应的
# to_xiaoai()/to_doubao()。与物理按键的 toggle()（反转）并存，三者共用同一套
# 忙锁 + 模式文件，不会双活。
#   REQ_EXT   : app 外部私有目录，getExternalFilesDir(null)，APK 写它无需任何权限。
#               APK 写完会 chmod 666（守护进程不在 sdcard_rw 组、被拒 dac_override）。
#   REQ_INT   : app 内部私有目录，getFilesDir()，绝对可写；但目录权限 700，
#               shell 域完全进不去，故【不轮询】，只作为 APK 侧的备用痕迹。
#   REQ_SIMPLE: /sdcard 根，方便 adb 手工模拟 / 以后接其它来源
REQ_NAME=doubao_switch.req
REQ_EXT=$D/Android/data/$PKG/files/$REQ_NAME
REQ_INT=/data/data/$PKG/files/$REQ_NAME
REQ_SIMPLE=$D/$REQ_NAME

export PATH=/system/bin:/system/xbin:/vendor/bin:$PATH
log() { echo "[toggle] $(date '+%m-%d %H:%M:%S') $*" >> "$LOG"; }
curmode() { cat "$MODE" 2>/dev/null || echo doubao; }
mivpm() { getprop init.svc.mivpm; }

# 进程查询：优先 pidof；失败用 ps 兜底（需 readproc 组，见文件头 2）
pkgpid() {
    p=$(pidof "$PKG" 2>/dev/null)
    if [ -z "$p" ]; then
        line=$(ps -A 2>/dev/null | grep "local.lx04.doubao.screen" | grep -v grep | head -1)
        if [ -n "$line" ]; then set -- $line; p=$2; fi
    fi
    echo "$p"
}

# 就绪判定：VoiceService 是否活着（走 binder，不受 /proc hidepid 影响，最可靠）
svc_up() { dumpsys activity services "$PKG" 2>/dev/null | grep -q "ServiceRecord.*VoiceService"; }

# 豆包 uid（录音会话是按 uid 记的），查一次就缓存
APPUID=""
appuid() {
    if [ -z "$APPUID" ]; then
        u=$(dumpsys package "$PKG" 2>/dev/null | grep -m1 'userId=' | head -1)
        u=${u#*userId=}
        u=${u%%,*}
        case "$u" in ''|*[!0-9]*) u=10046 ;; esac
        APPUID=$u
    fi
    echo "$APPUID"
}

# 真·就绪：音频策略里已经有豆包的录音会话（说明麦克风真的在被采集）
rec_up() {
    u=$(appuid)
    [ -n "$u" ] || return 0
    dumpsys media.audio_policy 2>/dev/null | grep -q "owner uid: $u"
}

# 等录音会话出现（dumpsys 输出很大，300ms 一次就够）
wait_rec() {
    lim=$1; t=0
    while [ $t -lt $lim ]; do
        rec_up && { echo $t; return 0; }
        sleep 0.3
        t=$((t + 300))
    done
    echo "$lim"
    return 1
}

# 等条件成立：$1=条件  $2=超时毫秒（100ms 粒度），回显实际耗时毫秒
wait_until() {
    kind=$1; lim=$2; t=0
    while [ $t -lt $lim ]; do
        case "$kind" in
            svc_up)     svc_up && { echo $t; return 0; } ;;
            svc_down)   svc_up || { echo $t; return 0; } ;;
            mivpm_up)   [ "$(mivpm)" = "running" ] && { echo $t; return 0; } ;;
            mivpm_down) [ "$(mivpm)" = "stopped" ] && { echo $t; return 0; } ;;
        esac
        sleep 0.1
        t=$((t + 100))
    done
    echo "$lim"
    return 1
}

# 写模式属性；值没变就不会触发 init 的 on property 规则，这里强制制造一次变化
set_mode() {
    target=$1
    if [ "$(getprop $PROP)" = "$target" ]; then
        if [ "$target" = "doubao" ]; then setprop $PROP xiaoai; else setprop $PROP doubao; fi
        sleep 0.2
    fi
    setprop $PROP "$target"
}

# 【2026-12-16】播放音量基准。豆包改走 STREAM_VOICE_CALL 播放（本机该流系统衰减 0 dB，
# 而 STREAM_MUSIC 在 16/20 档仍被扣 −6 dB、10/20 档扣 −18 dB，这就是之前「豆包比小爱小」的根因）。
# 实测小爱会自己把档位改回 9~10，所以每次切入豆包都补一次。
# 目标档位可由 /sdcard/doubao_vol 覆盖（1.4.7 起默认 13/20 ≈ 65%：播报不刺耳，
# 且残余回声同比下降，正常音量喊「你好豆包」即可插话打断）。
raise_volume() {
    want=13
    if [ -f "$D/doubao_vol" ]; then
        v=$(cat "$D/doubao_vol" 2>/dev/null)
        case "$v" in ''|*[!0-9]*) ;; *) [ "$v" -ge 1 ] && [ "$v" -le 20 ] && want=$v ;; esac
    fi
    # stream 0 = VOICE_CALL，stream 3 = MUSIC。
    # 250 启用 use_music_stream 后 AEC 才拿得到播放参考，MUSIC 满档固定 −12 dB，
    # 由 APK 侧默认 4× 数字补偿；这里把 stream 3 拉满，避免切模式时被压回 13 档。
    media volume --stream 0 --set "$want" >/dev/null 2>&1
    if [ -f "/data/data/$PKG/files/use_music_stream" ]; then
        media volume --stream 3 --set 20 >/dev/null 2>&1
        log "volume: -> $want/20 (stream 0), 20/20 (stream 3, MUSIC AEC)"
    else
        media volume --stream 3 --set "$want" >/dev/null 2>&1
        log "volume: -> $want/20 (stream 0/3)"
    fi
}

# 确保 mivpm 在跑（它就是给音频 DSP 供电的「稳压器」）。
# 已在跑就什么都不做 —— 绝不能顺手 stop，一 stop DSP 就下电，下次开麦要 10-15 秒才满速。
ensure_mivpm() {
    [ "$(mivpm)" = "running" ] && return 0
    setprop $PROP doubao
    sleep 0.2
    setprop $PROP xiaoai
    wait_until mivpm_up 5000 >/dev/null
}

# 强制 mivpm 重新初始化：它被豆包抢占过后，自己的录音通道虽然还挂着但收不到数据，
# 需要重新走一遍 start 才能重新听人说话。
mivpm_restart() {
    setprop $PROP doubao
    sleep 0.5
    setprop $PROP xiaoai
    wait_until mivpm_up 6000 >/dev/null
}

# 【2026-12-09 双活修复】关掉小爱的「唤醒词检测」，但保留 mivpm 进程继续给 DSP 供电。
#
# 为什么必须这么做：小爱唤醒走的是 SoundTrigger / mdspeech 的 DSP 低功耗通道
# （service list 里有 mivpmserver、media.sound_trigger_hw），它不经过 Android 的
# AudioRecord 麦克风独占，所以「豆包后开抢麦让小爱变聋」这个假设根本不成立 ——
# 只要 mivpm 在运行，喊「小爱同学」小爱就会照常应答，形成双活。
#
# /system/bin/MiVpmClient 是厂商自带的 mivpmserver 命令行客户端。
# 【2026-12-09 13:44 定案】真正控制小爱唤醒的不是 DISWUW：
#   diswuw    -> msg[9]=DISWUW           （实测 13:42:38 发出后，13:42:52 小爱照样 wakeup success）
#   diswakeup -> msg[22]=DIS_VOICE_WAKEUP（正解）
#   enwakeup  -> msg[23]=EN_VOICE_WAKEUP
# mivpm 每次被 mivpm_restart() 重建时，上层 MICO.speech 会自动连发
#   START / ENWUW / SET_WORKING(1) / EN_VOICE_WAKEUP / WAKEUP_SENSE ...
# 所以切小爱靠重启自然恢复，切豆包必须补一次 DIS_VOICE_WAKEUP 把它压回去。
# 客户端启动会自动带一次 DISWUW、退出发 STOP 结束自己的会话；mivpm 进程与 pid 不变，
# DSP 供电保持，豆包录音质量不受影响（播放音调实测 rms≈1800 / worst_read≈40ms）。
vpm_disable_wuw() {
    [ -x "$VPM" ] || { log "vpm: MiVpmClient 不存在，跳过 DIS_VOICE_WAKEUP"; return 1; }
    printf 'diswakeup\nexit\n' | timeout 5 "$VPM" >/dev/null 2>&1
    echo disabled > "$WUWSTATE"
    log "vpm: DIS_VOICE_WAKEUP 已发送（小爱唤醒关闭，mivpm=$(mivpm) 仍保供电）"
}

vpm_enable_wuw() {
    [ -x "$VPM" ] || return 1
    printf 'enwakeup\nexit\n' | timeout 5 "$VPM" >/dev/null 2>&1
    echo enabled > "$WUWSTATE"
    log "vpm: EN_VOICE_WAKEUP 已发送"
}

to_doubao() {
    log "switch -> DOUBAO"
    # 【竞态修复 2026-12-09】模式文件必须最先落盘。旧版把它放在函数末尾（wait_rec 之后），
    # 而 wait_rec 最长 6 秒；这期间 watchdog 每 3 秒读到的还是 xiaoai，于是按
    # 「小爱模式下豆包又占麦」补发 PAUSE，把刚 RESUME 的豆包再按停：
    #   实测 13:42:29 切换 → 13:42:32 误补 PAUSE → wait_rec=6000ms 超时 → 切回来唤不醒。
    echo doubao > "$MODE"
    # 【2026-12-16】把播放音量抬到基准档位。
    # 让每个模式各自持有合适的音量：豆包靠 VOICE_CALL 流播放，实测小爱（mdspeech /
    # 语音助手）会自己把档位改回 9~10，所以每次切入豆包都补一次，保证对话响度稳定。
    # 只抬不降：若用户自己按音量键调到 18/20，这里不会压回去。
    raise_volume
    # 【关键】先确保 mivpm 在跑，让 DSP 采集通道一直通电，豆包重开麦克风才是瞬时的。
    # 实测：mivpm 运行中豆包重开 worst_read=40ms；若 mivpm 是停的，前 5 秒 hw_ptr 完全不动，
    # 要 10-15 秒才爬到 16000 帧/秒（用户感知就是「切回来要等 5-10 秒」）。
    ensure_mivpm
    wm=$(wait_until mivpm_up 4000)
    # 进程被小爱桌面 force-stop 过时，包会处于 stopped 状态。
    # 【2026-12-09 实测】stopped 状态下「前台服务」照样能被拉起，且不等 UI：
    #   am start Activity 会阻塞到冷启动完成（含模型加载），实测 10-12 秒；
    #   am start-foreground-service 约 1 秒返回，进程在后台自己把模型加载完。
    #   所以这里只用服务拉起，绝不为了「清 stopped 标记」去开 Activity（那样会弹到前台）。
    if [ -z "$(pkgpid)" ] || ! svc_up; then
        log "app not running -> start-foreground-service (no UI)"
        am start-foreground-service -a "$ACTION_RESUME" -n "$SVC" >/dev/null 2>&1
        ws=$(wait_until svc_up 6000)
        if ! svc_up; then
            log "fg-service blocked -> fallback explicit activity"
            am start -n "$PKG/.ConversationActivity" >/dev/null 2>&1
            ws=$(wait_until svc_up 8000)
        fi
    fi
    # APK 支持暂停/恢复：进程与唤醒模型一直活着，这里只让它重新抢回麦克风
    am start-foreground-service -a "$ACTION_RESUME" -n "$SVC" >/dev/null 2>&1
    ws=$(wait_until svc_up 6000)
    wr=$(wait_rec 6000)
    # 豆包已握住麦克风之后再关小爱唤醒：此时即便客户端退出顺带发 STOP，
    # 采集通道也由豆包的 AudioRecord 维持供电，不会下电、下次不用爬坡。
    vpm_disable_wuw
    echo doubao > "$MODE"
    log "result: mode=doubao pid=$(pkgpid) mivpm=$(mivpm) wuw=off wait_mivpm=${wm}ms wait_svc=${ws}ms wait_rec=${wr}ms"
}

to_xiaoai() {
    log "switch -> XIAOAI"
    echo xiaoai > "$MODE"   # 同 to_doubao：目标模式先落盘，避免 watchdog 按旧值误动作
    # mivpm 一直在跑但被豆包抢占过，必须重启一次它才能重新听见人说话。
    # 重启后上层 MICO.speech 会自动发 EN_VOICE_WAKEUP 重新打开唤醒（实测 13:43:08），
    # 上次 DIS_VOICE_WAKEUP 的关闭状态随之清空，所以这里不需要显式发 enwakeup。
    # 【1.4.29 让麦时序】先重启 mivpm 让小爱 DSP 与录音通道就绪，再延迟 1 秒发 PASSIVE：
    # 小爱唤醒瞬间的放麦已由 wake_watch 事件协同接管（msg.what=5007 -> PAUSE，
    # 比小爱 app.record.start 早约 1.9s），无需再固定等 3 秒，消除「回到小爱」后
    # 要等 1~2 秒才能喊「你好豆包」的迟滞。1.4.26 曾改 PAUSE 彻底放麦，因失去
    # 双语音唤醒已回退；1.4.25 的 PASSIVE 仍是基线。
    mivpm_restart
    echo enabled > "$WUWSTATE"
    wm=$(wait_until mivpm_up 4000)
    ( sleep 1; [ "$(curmode)" = "xiaoai" ] && [ ! -f "$ACTIVE" ] && { log "PASSIVE delayed start (1s after mivpm restart)"; am start-foreground-service -a "$ACTION_PASSIVE" -n "$SVC" >/dev/null 2>&1; } ) &
    ws=0
    # 【绝对不要 am start 小爱桌面】com.xiaomi.micolauncher 一回到前台就会 force-stop 豆包
    # （logcat: "Force stopping local.lx04.doubao.screen appid=10047 ... from pid 1021"，
    #  1021 就是 mico launcher）。进程被杀 → 切回豆包又变冷启动。已实测：只起 mivpm、
    #  不碰 launcher，豆包可长期存活并保持被动监听。喊「小爱同学」时小爱会自己拉起界面。
    echo xiaoai > "$MODE"
    log "result: mode=xiaoai pid=$(pkgpid) mivpm=$(mivpm) wuw=on wait_svc=${ws}ms wait_mivpm=${wm}ms"
}

toggle() {
    now=$(date +%s)
    last=$(cat "$D/doubao_toggle.last" 2>/dev/null || echo 0)
    if [ $((now - last)) -lt "$DEBOUNCE" ]; then
        log "ignored (debounce ${DEBOUNCE}s)"
        return
    fi
    echo "$now" > "$D/doubao_toggle.last"
    # 切换期间挂忙锁，watchdog 整轮跳过。光靠「模式文件先写」还不够：切换中途
    # 服务/录音本就处于中间态，watchdog 无论按新值还是旧值补发命令都可能打架。
    touch "$SWITCHING"
    if [ "$(curmode)" = "doubao" ]; then to_xiaoai; else to_doubao; fi
    rm -f "$SWITCHING"
}

# ---- 软件切换（APP 按钮 / 语音词）----
# 与 toggle() 的区别：请求里带的是「明确目标」而不是反转。三者同时可用时，
# 若按钮也走反转，用户按了物理键再点按钮就会翻回去，所以必须按目标执行。
# 不套 DEBOUNCE：按钮/语音是明确意图，APK 侧自己做去重；但忙锁必须保留，
# 否则切换中途再来一个请求会把 mivpm / AudioRecord 按成中间态。
switch_to() {
    target=$1
    [ -e "$SWITCHING" ] && { log "switch req: busy, deferred ($target)"; return 1; }
    m=$(curmode)
    if [ "$m" = "$target" ]; then log "switch req: already $target, ignored"; return 0; fi
    touch "$SWITCHING"
    if [ "$target" = "xiaoai" ]; then to_xiaoai; else to_doubao; fi
    rm -f "$SWITCHING"
}

# ---- OTA 静默安装（root 守护，仅 30s 低频 watchdog 调用，绝不进 0.2s 按键循环）----
# APK 侧已校验 SHA-256 与签名，这里只做路径白名单 + 备份 + pm install -r。
ota_install() {
    [ -f "$OTA_REQ" ] || return 0
    apk=""
    read -r apk < "$OTA_REQ" 2>/dev/null || true
    case "$apk" in
        consumed|'') return 0 ;;
    esac
    echo consumed > "$OTA_REQ" 2>/dev/null
    case "$apk" in
        "$OTA_PREFIX"*) ;;
        *) echo "$(date '+%m-%d %H:%M:%S') invalid ota path [$apk]" >> "$OTA_LOG"; return 0 ;;
    esac
    [ -f "$apk" ] || { echo "$(date '+%m-%d %H:%M:%S') apk missing [$apk]" >> "$OTA_LOG"; return 0; }
    touch "$SWITCHING"
    cur=$(pm path "$PKG" 2>/dev/null | head -1)
    cur=${cur#package:}
    if [ -n "$cur" ] && [ -f "$cur" ]; then
        cp -f "$cur" "$D/doubao_ota_backup.apk" 2>/dev/null
    fi
    echo "$(date '+%m-%d %H:%M:%S') installing $apk" >> "$OTA_LOG"
    # 系统应用（/vendor/app）与普通应用统一走 pm install -r：
    # 守护进程受 rc 约束跑在 u:r:shell:s0，SELinux 禁止 remount /vendor，
    # 无法直接覆盖系统分区；Android 对系统应用的标准升级路径就是同签名
    # pm install -r 到 /data/app，系统分区里的基线版保留作兜底，仍带 SYSTEM 标记。
    if pm install -r "$apk" >/dev/null 2>&1; then
        ok=1
        echo "$(date '+%m-%d %H:%M:%S') OK, restarting VoiceService" >> "$OTA_LOG"
    else
        ok=0
        echo "$(date '+%m-%d %H:%M:%S') FAILED, old version kept" >> "$OTA_LOG"
    fi
    if [ "$ok" = "1" ]; then
        : > "$apk" 2>/dev/null   # 守护进程无目录写权限，覆盖清空即可释放空间
        am force-stop "$PKG" >/dev/null 2>&1
        sleep 1
        am start-foreground-service -a "$ACTION_RESUME" -n "$SVC" >/dev/null 2>&1
    fi
    rm -f "$SWITCHING"
    return 0
}

# 消费请求文件：忙锁期间「不标记已消费」，留到下一轮再试，用户意图不会丢。
#
# 【为什么用覆盖内容而不是 rm】app 外部私有目录是 rwxrwx--x（other 只有 x），
# APP 写出来的请求文件是 rw-rw----(u0_a49:sdcard_rw)；sdcardfs 忽略 chmod/chown，
# 所以 APK 侧的 chmod 666 其实无效。真正让它可读的是 rc 里补的 sdcard_rw 组
# （init 只在开机解析 rc，改完必须重启；实测守护进程 Groups 含 1015 后可读）。
# 但守护进程仍没有目录写权限去删除文件，所以这里用「覆盖内容」标记已消费：
# 覆盖文件本身只需文件可写，不需要目录写权限。REQ_SIMPLE 属主 root，同样处理。
consume_request() {
    [ -e "$SWITCHING" ] && return 0
    for f in "$REQ_SIMPLE" "$REQ_EXT"; do
        [ -f "$f" ] || continue
        # 用 shell 内置 read：每 0.2s 调一次，绝不能 cat|head|tr（会 fork 3 个进程，
        # 实测把豆包 worst_feed_ms 从 140ms 推到 650~880ms 并丢音频帧）。
        target=""
        read -r target < "$f" 2>/dev/null || true
        case "$target" in
            consumed|'') continue ;;     # 已消费 / 空：继续看下一个请求文件，别短路
            xiaoai|doubao) ;;
            *) log "switch req: invalid target [$target] from $f, ignored"; echo consumed > "$f" 2>/dev/null; continue ;;
        esac
        # 先标记再执行，避免切换耗时的几秒内同一请求被反复消费。
        echo consumed > "$f" 2>/dev/null
        log "switch req: target=$target from $f"
        switch_to "$target"
        return 0
    done
    return 0
}

# CHORD 判定：$1 = 一批事件文本（多行），兼容 5/6 字段。用文件避免管道子 shell 丢变量。
chord() {
    tu=0; td=0
    if [ -f "$STATE" ]; then read tu td < "$STATE"; fi
    [ -n "$tu" ] || tu=0
    [ -n "$td" ] || td=0
    got=0
    printf '%s\n' "$1" > "$TMP"
    while IFS= read -r line; do
        set -- $line
        sec=${2%%.*}
        case "$sec" in ''|*[!0-9]*) sec=0 ;; esac
        case "$3" in
            /dev/*) evtype=$4; code=$5; val=$6 ;;
            *)      evtype=$3; code=$4; val=$5 ;;
        esac
        [ "$evtype" = "0001" ] || continue
        case "$code:$val" in
            0073:00000001) tu=$sec; got=1 ;;
            0072:00000001) td=$sec; got=1 ;;
        esac
    done < "$TMP"
    echo "$tu $td" > "$STATE"
    [ "$got" = "1" ] || return 1
    [ "$tu" != "0" ] && [ "$td" != "0" ] || return 1
    diff=$((tu - td)); [ "$diff" -lt 0 ] && diff=$((0 - diff))
    if [ "$diff" -le "$WINDOW" ]; then
        echo "0 0" > "$STATE"
        return 0
    fi
    return 1
}

# 二进制直读一个 input 设备：dd 每次读一个 input_event，只把「按下」事件追加成
# "时间戳秒 键码" 两列，主循环据此配对音量+（115）与音量-（114）。
#
# 【结构大小必须按 ABI 走】本机是 armeabi-v7a（32 位 armv7l），input_event =
#   tv_sec(4) + tv_usec(4) + type(2) + code(2) + value(4) = 16 字节；
#   64 位机器才是 24 字节。写成 24 会让 dd 读完 16 字节后干等剩下 8 字节，
#   永远等不到 -> dd 阻塞、按键全丢（2026-12-09 00:50 实测：key0/key1 一直 0 字节）。
#   od -An -tu4 按 4 字节分组：$1=sec $2=usec $3=type|code<<16 $4=value。
#
# 【为什么不用 getevent -c N】不带设备名时它同时监听 5 个设备，而一次「同时按」
# 会产生 8 个事件（+down,syn,-down,syn,+up,syn,-up,syn）。-c 4 会把这一串从中间切开，
# 剩下的半批和下一次按键混在一起，时间戳错位后 state 永久错乱 —— 实测 00:39 之后
# getevent 直接卡在等第 4 个事件上，输出文件 0 字节，按键全部失效。
keyloop() {
    dev=$1; out=$2
    while true; do
        ev=$(dd if="$dev" bs=16 count=1 2>/dev/null | od -An -tu4 -N16 2>/dev/null)
        [ -n "$ev" ] || { sleep 0.1; continue; }
        set -- $ev
        [ $# -ge 4 ] || continue
        sec=$1; tc=$3; val=$4
        [ "$((tc & 65535))" = "1" ] || continue
        [ "$val" = "1" ] || continue
        echo "$sec $((tc >> 16))" >> "$out"
    done
}

case "$1" in
--status)
    echo "mode=$(curmode) mivpm=$(mivpm) prop=$(getprop $PROP) wuw=$(cat "$WUWSTATE" 2>/dev/null || echo unknown) pid=$(pkgpid) svc=$(svc_up && echo up || echo down) rec=$(rec_up && echo on || echo off) uid=$(appuid) req=$(grep -lE '^(xiaoai|doubao)$' "$REQ_SIMPLE" "$REQ_EXT" 2>/dev/null | wc -l)"
    ;;
--reset)
    rm -f "$SIMSTATE" "$STATE" "$TMP" "$WUWSTATE" "$SWITCHING" "$REQ_SIMPLE" "$REQ_EXT" "$REQ_INT"; echo RESET_OK
    ;;
--switch)
    # 手动按目标切换（不经过请求文件），用于验证 to_xiaoai/to_doubao 本身
    case "$2" in
        xiaoai|doubao) switch_to "$2"; echo "mode=$(curmode) mivpm=$(mivpm) wuw=$(cat "$WUWSTATE" 2>/dev/null)" ;;
        *) echo "usage: --switch xiaoai|doubao"; exit 2 ;;
    esac
    ;;
--req)
    # 模拟 APK 写请求，测试「写文件 -> 守护进程消费」整条链路
    case "$2" in
        xiaoai|doubao) echo "$2" > "$REQ_SIMPLE"; echo "request written: $2 (daemon will consume within 0.2s)" ;;
        *) echo "usage: --req xiaoai|doubao"; exit 2 ;;
    esac
    ;;
--vpm-disable)
    vpm_disable_wuw; echo "wuw=$(cat "$WUWSTATE" 2>/dev/null) mivpm=$(mivpm)"
    ;;
--vpm-enable)
    vpm_enable_wuw; echo "wuw=$(cat "$WUWSTATE" 2>/dev/null) mivpm=$(mivpm)"
    ;;
--diag)
    # 诊断：确认守护进程能不能看见别人（readproc 组）、能不能写属性
    {
        echo "diag $(date '+%m-%d %H:%M:%S')"
        echo "  id: $(id)"
        echo "  proc_lines: $(ps -A 2>/dev/null | wc -l)"
        echo "  pidof_doubao: [$(pidof $PKG 2>/dev/null)]"
        echo "  dumpsys_svc: $(svc_up && echo up || echo down)"
        echo "  mivpm: $(mivpm)"
        echo "  prop: [$(getprop $PROP)]"
        echo "  setprop_read: [$(setprop debug.doubao.selftest ok 2>&1; getprop debug.doubao.selftest)]"
    } >> "$LOG"
    echo DIAG_WRITTEN
    ;;
--simulate)
    STATE=$SIMSTATE
    case "$2" in
        chord)  out=$(printf '%s\n' '[   100.000000] 0001 0073 00000001' '[   100.100000] 0001 0072 00000001') ;;
        single) out=$(printf '%s\n' '[   100.000000] 0001 0073 00000001' '[   100.100000] 0001 0073 00000000') ;;
        far)    out=$(printf '%s\n' '[   100.000000] 0001 0073 00000001' '[   103.000000] 0001 0072 00000001') ;;
        real)   out=$(printf '%s\n' '[    7604.085568] /dev/input/event0: 0001 0073 00000001' '[    7604.085600] /dev/input/event0: 0000 0000 00000000' '[    7604.200000] /dev/input/event1: 0001 0072 00000001' '[    7604.200100] /dev/input/event1: 0000 0000 00000000') ;;
        split1) out=$(printf '%s\n' '[   500.000000] 0001 0073 00000001') ;;
        split2) out=$(printf '%s\n' '[   500.400000] 0001 0072 00000001') ;;
        *) echo "UNKNOWN_CASE"; exit 2 ;;
    esac
    if chord "$out"; then echo "SIM_RESULT=CHORD"; else echo "SIM_RESULT=NO_CHORD"; fi
    ;;
--test-toggle)
    log "=== test-toggle before: mode=$(curmode) mivpm=$(mivpm) ==="
    rm -f "$D/doubao_toggle.last" "$STATE"
    toggle
    log "=== test-toggle after: mode=$(curmode) mivpm=$(mivpm) ==="
    ;;
*)
    # ---- 常驻监听 ----
    rm -f "$STATE"
    if [ -f "$PIDF" ]; then
        oldpid=$(cat "$PIDF" 2>/dev/null)
        if [ -n "$oldpid" ] && [ "$oldpid" != "$$" ] && kill -0 "$oldpid" 2>/dev/null; then
            log "another daemon alive (pid $oldpid), exit"
            exit 0
        fi
    fi
    # 开机瞬间 /sdcard 可能尚未可写，重试几次，避免残留旧 PID 导致下次误判「另一个守护存活」
    i=0
    while [ $i -lt 5 ]; do
        echo "$$" > "$PIDF" 2>/dev/null && break
        sleep 1
        i=$((i + 1))
    done
    rm -f "$SWITCHING"   # 上次异常退出可能残留忙锁，否则 watchdog 会永久停摆
    log "daemon started (pid $$) mode=$(curmode) mivpm=$(mivpm) batch=$BATCH window=$WINDOW"
    # 开机 / 守护进程被 init 重启时，若当前是豆包模式就补一次 DIS_VOICE_WAKEUP。
    # 不能只信 WUWSTATE 文件：mivpm 进程一旦重建，进程内的 DISWUW 状态就没了，
    # 而状态文件还是上次的 "disabled"，会漏发导致开机后双活。这里无条件重发。
    # 后台执行，避免 2 秒等待阻塞按键监听。
    if [ "$(curmode)" = "doubao" ]; then
        (
            wait_until mivpm_up 6000 >/dev/null
            sleep 2
            vpm_disable_wuw
        ) &
    fi
    # ---- 小爱唤醒协同让麦（1.4.28）----
    # 小爱唤醒瞬间（msg.what=5007 比 2004 早约 1.4s）发 PAUSE 放麦，
    # 回答播报结束（MSG_TTS_PLAY_FINISH，仅对应回答 TTS，不包括唤醒提示音）+2s
    # 立刻恢复 PASSIVE，保证小爱播完约 3 秒即可喊「你好豆包」切回。
    # 每次新唤醒刷新 WAKESTART，10s 无新唤醒且漏掉 TTS_FINISH 才兜底恢复 PASSIVE。
    if [ -f "$WKPID" ]; then
        for p in $(cat "$WKPID" 2>/dev/null); do kill "$p" 2>/dev/null; done
    fi
    (
        rm -f "$ACTIVE" "$WAKESTART"
        logcat -T 1 -s MICO.speech:I MICO.policy:I 2>/dev/null | while IFS= read -r line; do
            [ "$(curmode)" = "xiaoai" ] || continue
            case "$line" in
                *"msg.what=5007"*|*"msg.what=2004"*)
                    date +%s > "$WAKESTART"
                    touch "$ACTIVE"
                    am start-foreground-service -a "$ACTION_PAUSE" -n "$SVC" >/dev/null 2>&1
                    log "wake_watch: xiaoai wake -> PAUSE"
                    ;;
                *"MSG_TTS_PLAY_FINISH"*)
                    [ -f "$ACTIVE" ] || continue
                    rm -f "$ACTIVE" "$WAKESTART"
                    ( sleep 2; [ "$(curmode)" = "xiaoai" ] && [ ! -f "$ACTIVE" ] && {
                        am start-foreground-service -a "$ACTION_PASSIVE" -n "$SVC" >/dev/null 2>&1
                        log "wake_watch: tts finish -> PASSIVE"
                    } ) &
                    ;;
            esac
        done
    ) &
    wpid=$!
    (
        while :; do
            sleep 3
            [ "$(curmode)" = "xiaoai" ] || continue
            [ -f "$ACTIVE" ] || continue
            now=$(date +%s)
            st=$(cat "$WAKESTART" 2>/dev/null)
            case "$st" in ''|*[!0-9]*) continue ;; esac
            if [ $((now - st)) -ge 10 ]; then
                rm -f "$ACTIVE" "$WAKESTART"
                am start-foreground-service -a "$ACTION_PASSIVE" -n "$SVC" >/dev/null 2>&1
                log "wake_watch: 10s timeout -> PASSIVE"
            fi
        done
    ) &
    echo "$wpid $!" > "$WKPID"
    log "wake_watch started (pid $(cat "$WKPID"))"

    # ---- 豆包模式对话页置顶（1.4.30）----
    # 结束对话后 ConversationActivity 仍在前台，但小爱桌面空闲超时会起
    # com.xiaomi.micolauncher/.module.lockscreen.LockScreenActivity 把对话页顶掉。
    # 只在豆包模式 + 屏保出现时把对话页拉回前台；不干扰主动回桌面，也不影响小爱模式。
    if [ -f "$TOPPID" ]; then
        for p in $(cat "$TOPPID" 2>/dev/null); do kill "$p" 2>/dev/null; done
    fi
    (
        while :; do
            sleep 2
            [ "$(curmode)" = "doubao" ] || continue
            top=$(dumpsys activity activities 2>/dev/null | grep -m1 "mResumedActivity" || true)
            case "$top" in
                *"com.xiaomi.micolauncher"*"LockScreenActivity"*)
                    am start -n "$PKG/.ConversationActivity" -f 0x10000000 >/dev/null 2>&1
                    log "top_watch: lockscreen -> bring conversation to front"
                    ;;
            esac
        done
    ) &
    echo $! > "$TOPPID"
    log "top_watch started (pid $(cat "$TOPPID"))"

    # 看门狗：小爱模式下豆包被 com.xiaomi.micolauncher force-stop 后会变冷启动，
    # 用户再按键切回豆包就要等 10 秒（进程 + 唤醒模型 + DSP 全都要重来）。
    # 对策：发现进程没了就立刻用 ACTION_PASSIVE 把它「预热」起来 ——
    #   进程活着、模型加载完、被动常驻只听主词（不弹窗），小爱模式语音入口不断档。
    WPID=$D/doubao_watchdog.pid
    oldw=$(cat "$WPID" 2>/dev/null)
    if [ -z "$oldw" ] || ! kill -0 "$oldw" 2>/dev/null; then
        (
            n=0
            while true; do
                sleep 3
                n=$((n + 1))
                [ $((n % 10)) -eq 0 ] && ota_install
                # 切换进行中一律跳过：此时服务/录音处于中间态，任何补发 PAUSE
                # 都会把刚 RESUME 的豆包按停（13:42:32 那次误判的教训）。
                [ -f "$SWITCHING" ] && continue
                # 用模式文件判断（属性现在只表示"mivpm 该在跑"，两种模式都是 xiaoai 值）。
                m=$(curmode)
                if [ "$m" = "xiaoai" ]; then
                    # 进程没了：立刻 PASSIVE 预热（进程与模型在内存，只听主词保活语音入口）。
                    if [ -z "$(pkgpid)" ] && [ ! -f "$ACTIVE" ]; then
                        am start-foreground-service -a "$ACTION_PASSIVE" -n "$SVC" >/dev/null 2>&1
                        log "watchdog: 豆包被回收，已 PASSIVE 预热拉起（保活小爱→豆包语音入口）"
                    fi
                else
                    # 豆包模式：mivpm 是 DSP 的"供电开关"，被系统回收就必须拉起来，
                    # 否则下次重开麦克风又要爬坡 10-15 秒。
                    if [ "$(mivpm)" != "running" ]; then
                        log "watchdog: mivpm 掉了，重新拉起（保 DSP 供电）"
                        ensure_mivpm
                        # 新进程上层会发 EN_VOICE_WAKEUP 重新开唤醒，必须补关一次否则双活
                        vpm_disable_wuw
                    fi
                    # 豆包模式进程没了也必须拉回来：小爱桌面（micolauncher）回前台时会
                    # force-stop「上一个前台包」，从豆包页按返回/回桌面就会中招。
                    # force-stop 过的包系统不会自动重启（logcat 无 Start proc），
                    # 这里补一次 RESUME 前台服务：不弹 UI，1 秒内进程回来、模型自己加载。
                    if [ -z "$(pkgpid)" ]; then
                        am start-foreground-service -a "$ACTION_RESUME" -n "$SVC" >/dev/null 2>&1
                        log "watchdog: 豆包模式下进程被回收，已 RESUME 拉起"
                    fi
                fi
            done
        ) &
        echo $! > "$WPID"
    fi
    # ---- 按键监听：每设备一个二进制读者，逐事件聚合（见 keyloop 注释）----
    if [ -f "$KPID" ]; then
        for p in $(cat "$KPID" 2>/dev/null); do kill "$p" 2>/dev/null; done
    fi
    : > "$KPID"; : > "$KEY0"; : > "$KEY1"
    keyloop /dev/input/event0 "$KEY0" &
    echo $! >> "$KPID"
    keyloop /dev/input/event1 "$KEY1" &
    echo $! >> "$KPID"
    log "keyloop started: $(cat "$KPID" | tr '\n' ' ')"
    while true; do
        sleep 0.2
        consume_request   # APP 按钮 / 语音切换词写入的请求，0.2s 内响应
        [ -s "$KEY0" ] || [ -s "$KEY1" ] || continue
        tu=0; td=0
        if [ -f "$STATE" ]; then read tu td < "$STATE"; fi
        case "$tu" in ''|*[!0-9]*) tu=0 ;; esac
        case "$td" in ''|*[!0-9]*) td=0 ;; esac
        for kf in "$KEY0" "$KEY1"; do
            [ -s "$kf" ] || continue
            while read -r sec code; do
                [ "$code" = "115" ] && tu=$sec
                [ "$code" = "114" ] && td=$sec
            done < "$kf"
            : > "$kf"
        done
        echo "$tu $td" > "$STATE"
        [ "$tu" != "0" ] && [ "$td" != "0" ] || continue
        d=$((tu - td)); [ "$d" -lt 0 ] && d=$((0 - d))
        if [ "$d" -le "$WINDOW" ]; then
            echo "0 0" > "$STATE"
            log "CHORD detected (vol+ / vol- down within ${WINDOW}s)"
            toggle
        fi
    done
    ;;
esac
