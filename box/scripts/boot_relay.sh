#!/data/data/com.termux/files/usr/bin/sh
# Termux:Boot 开机自启脚本 - 拉起豆包中转「看门狗」而非裸 relay 进程
# Termux:Boot 以 Termux 用户身份执行, 环境变量需自行设置
#   start_relay.sh 内部是常驻循环：relay 崩了/主动退出都会自动重拉，
#   并做日志轮转，避免 2026-12-09 那种 accept 异常刷满 /data 的事故。
export PREFIX=/data/data/com.termux/files/usr
export HOME=/data/data/com.termux/files/home
export PATH="$PREFIX/bin:$PATH"
export LD_LIBRARY_PATH="$PREFIX/lib"
cd "$HOME/relay"
# 【2026-12-15】申请 Termux 唤醒锁：盒子会进 Dreaming 休眠，没有 wake lock 时
# Android 会把后台的中转/看门狗一并挂掉（实测 12-15 02:29 就是那样掉的，之后没人拉回来）。
"$PREFIX/bin/termux-wake-lock" >/dev/null 2>&1 || true
mkdir -p data
rm -f data/stop
# 等待网络就绪(开机早期 WiFi 可能还没拿到 IP)
sleep 15
# 防止重复启动: 看门狗已在跑就跳过
if pgrep -f "start_relay.sh" >/dev/null 2>&1; then
    echo "[boot] $(date) relay guard already running, skip" >> relay_launch.log
    exit 0
fi
echo "[boot] $(date) launching relay guard" >> relay_launch.log
nohup sh "$HOME/relay/start_relay.sh" >/dev/null 2>&1 &
echo "[boot] guard pid=$!" >> relay_launch.log
