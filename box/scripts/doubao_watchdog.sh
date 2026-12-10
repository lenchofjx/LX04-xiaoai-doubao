#!/system/bin/sh
# 豆包看门狗：小爱唤醒会抢占 MIC 导致豆包永久失聪，
# 这里监听小爱的唤醒音频事件，延迟等它播报完后重启豆包服务重建录音通道。
LOG=/data/local/tmp/doubao_watchdog.log
PKG=local.lx04.doubao.screen
SVC=$PKG/.VoiceService

log() { echo "[watchdog] $(date '+%m-%d %H:%M:%S') $*" >> "$LOG"; }

log "watchdog started (pid $$)"

# 清空历史日志，避免把旧事件当成新唤醒
logcat -c 2>/dev/null

# 只监听小爱音频策略相关日志；AUDIO_SOURCE_WAKEUP 表示小爱唤醒/释放唤醒通道
logcat -s MICO.policy:I 2>/dev/null | while IFS= read -r line; do
    case "$line" in
        *AUDIO_SOURCE_WAKEUP*)
            log "xiaoai wake event: $line"
            # 防止同一轮唤醒重复触发
            sleep 12
            # 等小爱播报完并释放 MIC 后，重建豆包录音通道
            if pgrep -f "$PKG" >/dev/null 2>&1; then
                am stop-service "$SVC" >/dev/null 2>&1
                sleep 1
                am start-foreground-service -n "$SVC" >/dev/null 2>&1
                log "doubao service restarted after xiaoai wake"
            else
                am start-foreground-service -n "$SVC" >/dev/null 2>&1
                log "doubao service was down, started"
            fi
            ;;
    esac
done
