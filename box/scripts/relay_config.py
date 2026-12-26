"""LAN web configuration for the relay's Volcano Engine API key.

Runs alongside box_relay.py (started by start_relay.sh). Standard library only.
The key lives in .secrets/volc-api-key (mode 0600) and cloud.read_key() reads
it on every new cloud connection, so save/clear takes effect immediately
without restarting the audio relay.

Endpoints:
  GET  /            dark mobile-friendly page, embeds the access token
  GET  /api/status  key status + relay status (key is never echoed)
  POST /api/key     save key (optionally verify against the cloud first)
  POST /api/clear   delete key
  POST /api/test    verify current or supplied key with a real handshake
All /api/* requests require the token (X-Token header or ?t=).
"""
import asyncio
import hmac
import json
import os
import re
import secrets
import stat
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

ROOT = Path(__file__).resolve().parent
SECRETS = ROOT / '.secrets'
KEY_FILE = SECRETS / 'volc-api-key'
TOKEN_FILE = SECRETS / 'config_token'
STATUS_FILE = ROOT / 'data' / 'service-status.json'
PORT = int(os.environ.get('CONFIG_PORT', '8088'))
VERSION = 'relay 1.4.22'
KEY_RE = re.compile(r'^[A-Za-z0-9_.-]{16,256}$')


def ensure_token():
    SECRETS.mkdir(parents=True, exist_ok=True)
    if TOKEN_FILE.is_file():
        token = TOKEN_FILE.read_text(encoding='utf-8').strip()
        if token:
            return token
    token = secrets.token_hex(16)
    fd = os.open(str(TOKEN_FILE), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, 'w', encoding='utf-8') as out:
        out.write(token)
    return token


TOKEN = ensure_token()


def key_status():
    try:
        value = KEY_FILE.read_text(encoding='utf-8').strip()
    except Exception:
        value = ''
    return bool(KEY_RE.fullmatch(value)), value[-4:] if value else ''


def write_key(value):
    SECRETS.mkdir(parents=True, exist_ok=True)
    tmp = SECRETS / 'volc-api-key.tmp'
    fd = os.open(str(tmp), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, 'w', encoding='utf-8') as out:
        out.write(value)
    tmp.replace(KEY_FILE)
    try:
        os.chmod(str(KEY_FILE), 0o600)
    except Exception:
        pass


def clear_key():
    KEY_FILE.unlink(missing_ok=True)


def relay_status():
    try:
        data = json.loads(STATUS_FILE.read_text(encoding='utf-8'))
        return {
            'running': bool(data.get('running')),
            'active_session': bool(data.get('active_session')),
            'completed_sessions': int(data.get('completed_sessions', 0)),
        }
    except Exception:
        return {'running': False, 'active_session': False, 'completed_sessions': 0}


async def verify_key(key):
    """Real Seeduplex handshake; returns (ok, message)."""
    try:
        import websockets
        url = 'wss://openspeech.bytedance.com/api/v3/duplex/realtime/dialogue'
        async with websockets.connect(
            url, additional_headers={'X-Api-Key': key},
            proxy=None, compression=None,
            open_timeout=10, close_timeout=3, max_size=2 * 1024 * 1024,
        ) as ws:
            await ws.send(json.dumps({
                'type': 'session.create',
                'session': {
                    'model': '1.2.6.1',
                    'audio': {
                        'input': {'format': {'type': 'pcm', 'rate': 16000}},
                        'output': {'format': {'type': 'pcm_s16le', 'rate': 24000},
                                   'voice': 'zh_female_vv_jupiter_bigtts'},
                    },
                },
            }))
            while True:
                event = json.loads(await asyncio.wait_for(ws.recv(), 10))
                kind = event.get('type')
                if kind == 'session.created':
                    await ws.send(json.dumps({'type': 'session.close'}))
                    return True, '密钥可用，已连通豆包'
                if kind == 'error':
                    err = event.get('error') or event
                    code = err.get('code') if isinstance(err, dict) else str(err)
                    msg = err.get('message') if isinstance(err, dict) else ''
                    return False, '云端拒绝：%s %s' % (code, str(msg or '')[:120])
    except Exception as exc:
        return False, '连接失败：%s' % type(exc).__name__


HTML = '''<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>豆包中转配置</title><style>
*{box-sizing:border-box}body{margin:0;background:#0C1421;color:#E8F0FA;font:15px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;padding:18px}
main{max-width:560px;margin:0 auto}h1{font-size:20px;margin:0 0 4px}.sub{color:#7F91AA;font-size:12px;margin-bottom:16px}
.card{background:#162131;border:1px solid #23344C;border-radius:12px;padding:14px;margin-bottom:12px}
.card h2{font-size:13px;color:#83DDC7;margin:0 0 8px}.row{display:flex;justify-content:space-between;gap:8px;font-size:13px;margin:5px 0;color:#C3D0E2}
.tag{display:inline-block;padding:2px 8px;border-radius:99px;font-size:11px;background:#1E9C86;color:#0C1421;font-weight:600}.tag.off{background:#3A4A61;color:#C3D0E2}
input[type=password],input[type=text]{width:100%;padding:10px 12px;border-radius:8px;border:1px solid #2C4059;background:#0F1A29;color:#E8F0FA;font-size:14px;outline:none}
input:focus{border-color:#1E9C86}button{display:inline-block;padding:9px 14px;border:0;border-radius:8px;background:#1E9C86;color:#0C1421;font-size:13px;font-weight:600;cursor:pointer;margin:8px 6px 0 0}
button.gray{background:#2A3B52;color:#C3D0E2}button.red{background:#6B2D3A;color:#FFDCE2}button:disabled{opacity:.5;cursor:default}
#msg{font-size:13px;min-height:20px;margin-top:8px;color:#83DDC7}.err{color:#FF9AA9}.hint{color:#7F91AA;font-size:12px;margin-top:8px}
code{background:#0F1A29;padding:1px 6px;border-radius:4px;color:#83DDC7}
</style></head><body><main>
<h1>豆包中转 · Web 配置</h1><div class="sub" id="ver"></div>
<div class="card"><h2>服务状态</h2>
<div class="row"><span>中转音频服务（18878）</span><span id="relayState"></span></div>
<div class="row"><span>当前 API Key</span><span id="keyState"></span></div>
<div class="row"><span>已完成会话</span><span id="sessions"></span></div>
</div>
<div class="card"><h2>火山引擎 API Key</h2>
<input id="key" type="password" placeholder="粘贴新的 X-Api-Key（修改后即时生效，无需重启中转）" autocomplete="off">
<button onclick="saveKey()">保存并测试</button><button class="gray" onclick="testKey()">测试当前密钥</button><button class="red" onclick="clearKey()">清除密钥</button>
<div id="msg"></div>
<div class="hint">Key 仅保存在中转盒 <code>.secrets/volc-api-key</code>（权限 0600），页面只显示末 4 位，不会回显完整密钥。</div>
</div>
</main><script>
var T=__TOKEN__;
function show(t,err){var m=document.getElementById('msg');m.textContent=t;m.className=err?'err':''}
function api(path,data){return fetch(path,{method:'POST',headers:{'Content-Type':'application/json','X-Token':T},body:JSON.stringify(data||{})}).then(function(r){return r.json()})}
function status(){fetch('/api/status?t='+T).then(function(r){return r.json()}).then(function(d){
  document.getElementById('ver').textContent=d.version+' · '+d.token_hint;
  document.getElementById('relayState').innerHTML=d.relay_running?'<span class="tag">运行中</span>':'<span class="tag off">未运行</span>';
  document.getElementById('keyState').innerHTML=d.key_set?'<span class="tag">已配置 ····'+d.key_mask+'</span>':'<span class="tag off">未配置</span>';
  document.getElementById('sessions').textContent=d.completed_sessions;
})}
function saveKey(){var k=document.getElementById('key').value.trim();if(!k){show('请先粘贴 Key',true);return}
  show('正在保存并测试…');api('/api/key',{key:k,test:true}).then(function(d){show(d.message,!d.ok);if(d.ok)document.getElementById('key').value='';status()})}
function testKey(){show('正在测试…');api('/api/test',{}).then(function(d){show(d.message,!d.ok)})}
function clearKey(){if(!confirm('确认清除中转服务的 API Key？'))return;api('/api/clear',{}).then(function(d){show(d.message,!d.ok);status()})}
status();
</script></body></html>'''


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        sys.stderr.write('[config] %s - %s\n' % (self.address_string(), fmt % args))

    def _send(self, code, body, ctype='application/json; charset=utf-8'):
        raw = body.encode('utf-8') if isinstance(body, str) else json.dumps(body, ensure_ascii=False).encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', ctype)
        self.send_header('Content-Length', str(len(raw)))
        self.send_header('Cache-Control', 'no-store')
        self.end_headers()
        self.wfile.write(raw)

    def _authorized(self, parsed):
        supplied = self.headers.get('X-Token') or (parse_qs(parsed.query).get('t') or [''])[0]
        return bool(supplied) and hmac.compare_digest(supplied, TOKEN)

    def do_GET(self):
        parsed = urlparse(self.path)
        if parsed.path == '/':
            self._send(200, HTML.replace('__TOKEN__', json.dumps(TOKEN)), 'text/html; charset=utf-8')
            return
        if parsed.path == '/api/status':
            if not self._authorized(parsed):
                self._send(403, {'ok': False, 'message': '访问令牌无效'})
                return
            key_set, mask = key_status()
            st = relay_status()
            self._send(200, {'ok': True, 'version': VERSION, 'token_hint': '配置页已内嵌访问令牌',
                             'key_set': key_set, 'key_mask': mask,
                             'relay_running': st['running'], 'active_session': st['active_session'],
                             'completed_sessions': st['completed_sessions']})
            return
        self._send(404, {'ok': False, 'message': 'Not found'})

    def do_POST(self):
        parsed = urlparse(self.path)
        if not self._authorized(parsed):
            self._send(403, {'ok': False, 'message': '访问令牌无效'})
            return
        try:
            length = int(self.headers.get('Content-Length', '0'))
            body = json.loads(self.rfile.read(min(length, 4096)).decode('utf-8')) if length else {}
        except Exception:
            body = {}
        if parsed.path == '/api/key':
            key = str(body.get('key', '')).strip()
            if not KEY_RE.fullmatch(key):
                self._send(200, {'ok': False, 'message': 'Key 格式不正确（16~256 位字母/数字/_.-）'})
                return
            if body.get('test', True):
                ok, message = asyncio.run(verify_key(key))
                if not ok:
                    self._send(200, {'ok': False, 'message': message + '（未保存）'})
                    return
            else:
                message = '下一个会话即时生效'
            write_key(key)
            self._send(200, {'ok': True, 'message': '已保存，' + message})
            return
        if parsed.path == '/api/clear':
            clear_key()
            self._send(200, {'ok': True, 'message': '已清除 API Key，下一个会话即时生效'})
            return
        if parsed.path == '/api/test':
            key = str(body.get('key', '')).strip()
            if not key:
                key = KEY_FILE.read_text(encoding='utf-8').strip() if KEY_FILE.is_file() else ''
            if not KEY_RE.fullmatch(key):
                self._send(200, {'ok': False, 'message': '当前未配置有效 Key'})
                return
            ok, message = asyncio.run(verify_key(key))
            self._send(200, {'ok': ok, 'message': message})
            return
        self._send(404, {'ok': False, 'message': 'Not found'})


def main():
    os.umask(0o077)
    server = ThreadingHTTPServer(('0.0.0.0', PORT), Handler)
    print('[config] listening on 0.0.0.0:%d, key_set=%s' % (PORT, key_status()[0]), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == '__main__':
    main()
