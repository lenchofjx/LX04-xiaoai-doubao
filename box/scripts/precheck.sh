#!/system/bin/sh
export PREFIX=/data/data/com.termux/files/usr
export HOME=/data/data/com.termux/files/home
export PATH="$PREFIX/bin:$PATH"
export LD_LIBRARY_PATH="$PREFIX/lib"
cd "$HOME/relay"
echo "=== python version ==="
python --version 2>&1
echo "=== websockets ==="
python -c "import websockets; print(websockets.__version__)" 2>&1
echo "=== compile check ==="
python -m py_compile box_relay.py cloud.py relay.py transport.py pcm.py screen_text.py session_policy.py 2>&1 && echo COMPILE_OK
echo "=== device ip in box_relay ==="
grep -n "DEVICE_IP\|192.168" box_relay.py
