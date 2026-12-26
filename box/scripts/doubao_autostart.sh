#!/system/bin/sh
# 开机自启（放 /vendor/bin/，由 /vendor/etc/init/doubao_autostart.rc 触发；跑在 shell 域）
#   1) 等系统/音频就绪后拉起豆包对话前台服务
#   2) 把默认模式设为 doubao（mivpm 由 rc 在开机时 start 起来并保持运行 —— 它给 DSP 供电，
#      停掉的话下次开麦克风要爬坡 10-15 秒）
#   3) 记一条自检：能看见几个进程、能不能读属性（readproc 组是否生效）
# 注：shell 域不能写 /data/local/tmp，日志一律写 /sdcard。
sleep 15
export PATH=/system/bin:/system/xbin:/vendor/bin:$PATH
LOG=/sdcard/doubao_autostart.log
PKG=local.lx04.doubao.screen

# am 输出绝不能重定向到 /sdcard（会 binder 失败），必须 >/dev/null
# 【2026-12-09 改】不再用 am start Activity 清 stopped 标记：前台服务本身在 stopped 状态下
# 也能被拉起，且不会阻塞到 Activity 首帧、不会弹窗。开机本来就是豆包模式，直接 RESUME
# （顺带清掉上一次关机时可能残留的 PAUSE 落盘标记）。
am start-foreground-service -a $PKG.action.RESUME -n $PKG/.VoiceService >/dev/null 2>&1
i=0
while [ $i -lt 8 ]; do
    am start-foreground-service -a $PKG.action.RESUME -n $PKG/.VoiceService >/dev/null 2>&1
    if dumpsys activity services "$PKG" 2>/dev/null | grep -q "ServiceRecord.*VoiceService"; then
        break
    fi
    sleep 2
    i=$((i + 1))
done

echo doubao > /sdcard/doubao_mode

# 【2026-12-16】开机把播放音量抬到基准档位（1.4.7 起默认 13/20 ≈ 65%）。
# 豆包走 STREAM_VOICE_CALL 播放，该流系统衰减 0 dB；小爱会自己改档位，所以开机要补一次。
# 目标档位可由 /sdcard/doubao_vol 覆盖。
WANT_VOL=13
if [ -f /sdcard/doubao_vol ]; then
    V=$(cat /sdcard/doubao_vol 2>/dev/null)
    case "$V" in ''|*[!0-9]*) ;; *) [ "$V" -ge 1 ] && [ "$V" -le 20 ] && WANT_VOL=$V ;; esac
fi
media volume --stream 0 --set $WANT_VOL >/dev/null 2>&1
media volume --stream 3 --set $WANT_VOL >/dev/null 2>&1

# 关掉小爱的语音唤醒，避免开机后「喊小爱同学，豆包和小爱都回答」的双活。
# 必须用 diswakeup（msg[22]=DIS_VOICE_WAKEUP）；diswuw 只是 msg[9]=DISWUW，
# 实测关不掉小爱（上层重启 mivpm 时发的是 EN_VOICE_WAKEUP，粒度不同）。
# mivpm 进程保留，继续给音频 DSP 采集通道供电（停掉下次开麦要爬坡 10-15 秒）。
# 守护进程启动时也会补发一次，这里是开机路径的双保险。
printf 'diswakeup\nexit\n' | timeout 5 /system/bin/MiVpmClient >/dev/null 2>&1
echo disabled > /sdcard/doubao_wuw.state

echo "[autostart] $(date '+%m-%d %H:%M:%S') mode=doubao wuw=disabled tries=$i mivpm=$(getprop init.svc.mivpm) proc_lines=$(ps -A 2>/dev/null | wc -l) pidof=[$(pidof $PKG 2>/dev/null)] id=[$(id)]" >> "$LOG"
