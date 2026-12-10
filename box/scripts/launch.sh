#!/system/bin/sh
# 后台常驻启动中转（nohup 风格：用 setsid + 重定向）
export PREFIX=/data/data/com.termux/files/usr
export HOME=/data/data/com.termux/files/home
export PATH="$PREFIX/bin:$PATH"
export LD_LIBRARY_PATH="$PREFIX/lib"
cd "$HOME/relay"
mkdir -p data
# 先清掉旧的 stop 标记
rm -f data/stop
# 用 sh 后台运行，输出重定向到日志
nohup sh "$HOME/relay/start_relay.sh" >/dev/null 2>&1 &
echo "launched pid=$!"
sleep 3
echo "=== status ==="
cat data/service-status.json 2>/dev/null
echo "=== log ==="
cat relay_launch.log 2>/dev/null | tail -10
