#!/system/bin/sh
# 豆包中转常驻看门狗（<中转盒IP> 盒子 / Termux）
#   - relay 进程一退出就重拉（崩溃、监听 socket 失效主动退出都算）
#   - 日志轮转：超过 8MB 原地截断只保留末尾 100 行，另有后台每 20 秒巡检。
#     2026-12-09 事故：asyncio accept 异常无限重试，16 小时把 relay_launch.log
#     刷到 1GB、/data 只剩 48MB、18878 掉监听，音箱报 SESSION_FAILED。
#   - data/stop 会让 relay 优雅退出，但 guard 仍会重拉；要彻底停请 kill 本脚本。
export PREFIX=/data/data/com.termux/files/usr
export HOME=/data/data/com.termux/files/home
export PATH="$PREFIX/bin:$PATH"
export LD_LIBRARY_PATH="$PREFIX/lib"
cd "$HOME/relay" || exit 1
mkdir -p data
LOG=relay_launch.log

rotate_log() {
    size=$(wc -c < "$LOG" 2>/dev/null || echo 0)
    if [ "$size" -gt 8388608 ]; then
        tail -100 "$LOG" > "$LOG.tail" 2>/dev/null
        cat "$LOG.tail" > "$LOG"
        rm -f "$LOG.tail"
        echo "[guard] $(date) log rotated (was ${size}B)" >> "$LOG"
    fi
}

# 后台监控：即便 relay 卡在异常循环里不退出，也不会再把磁盘写满
( while true; do sleep 20; rotate_log; done ) &
MON=$!
# Web 配置服务（8088）：配置/清除中转 API Key，与音频 relay 独立，崩溃自动重拉
CLOG=relay_config.log
( while true; do
    python -u relay_config.py >> "$CLOG" 2>&1
    echo "[config-guard] $(date) relay_config exited rc=$?, restart in 3s" >> "$CLOG"
    sleep 3
  done ) &
CFG=$!
trap 'kill $MON $CFG 2>/dev/null' 0

while true; do
    # data/stop 存在时看门狗暂停重拉（Web 配置服务不受影响，仍可点「开启」恢复）
    if [ -f data/stop ]; then
        sleep 2
        continue
    fi
    rotate_log
    echo "[guard] $(date) starting relay" >> "$LOG"
    python -u box_relay.py >> "$LOG" 2>&1
    echo "[guard] $(date) relay exited rc=$?, restart in 3s" >> "$LOG"
    sleep 3
done
