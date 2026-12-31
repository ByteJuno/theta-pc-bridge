"""
Self-contained local Web Dashboard HTML for Theta PC Bridge (served on 127.0.0.1:18585).
"""

DASHBOARD_HTML = r"""<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>Theta PC Bridge · 连接状态面板</title>
<style>
  :root {
    --bg: #0f1117; --card: #171a23; --card-2: #1f2430; --border: #2a3142;
    --text: #e8ecf5; --muted: #9aa4b8; --accent: #5b8cff; --green: #22c55e;
    --amber: #f59e0b; --red: #ef4444; --mono: ui-monospace, SFMono-Regular, Consolas, monospace;
  }
  * { box-sizing: border-box; }
  body {
    margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif;
    background: var(--bg); color: var(--text); line-height: 1.5; padding: 24px;
  }
  .wrap { max-width: 960px; margin: 0 auto; display: grid; gap: 16px; }
  .header { display: flex; justify-content: space-between; align-items: center; flex-wrap: wrap; gap: 12px; }
  h1 { margin: 0; font-size: 22px; font-weight: 600; display: flex; align-items: center; gap: 10px; }
  .pill {
    display: inline-flex; align-items: center; gap: 8px; padding: 5px 12px;
    border-radius: 999px; font-size: 13px; font-weight: 500; background: var(--card-2); border: 1px solid var(--border);
  }
  .dot { width: 9px; height: 9px; border-radius: 50%; background: var(--muted); }
  .dot.ok { background: var(--green); box-shadow: 0 0 8px rgba(34,197,94,.6); }
  .dot.warn { background: var(--amber); }
  .dot.err { background: var(--red); }
  .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 12px; }
  .card {
    background: var(--card); border: 1px solid var(--border); border-radius: 14px; padding: 16px;
  }
  .card h2 { margin: 0 0 12px; font-size: 15px; color: var(--muted); font-weight: 600; }
  .stat-val { font-size: 22px; font-weight: 700; margin-top: 4px; }
  .stat-sub { font-size: 12px; color: var(--muted); margin-top: 4px; }
  .code-box {
    display: flex; align-items: center; gap: 8px; background: var(--card-2);
    border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px; margin-bottom: 8px;
  }
  .code-text {
    font-family: var(--mono); font-size: 12px; overflow: hidden; text-overflow: ellipsis;
    white-space: nowrap; flex: 1; color: #c7d6ff;
  }
  .tag {
    font-size: 11px; padding: 2px 8px; border-radius: 6px; background: rgba(91,140,255,.16);
    color: #93b4ff; font-weight: 600; white-space: nowrap;
  }
  button {
    background: var(--accent); color: #fff; border: 0; border-radius: 8px;
    padding: 7px 12px; font-size: 13px; font-weight: 500; cursor: pointer; white-space: nowrap;
  }
  button.secondary { background: var(--card-2); color: var(--text); border: 1px solid var(--border); }
  button.danger { background: rgba(239,68,68,.18); color: #fca5a5; border: 1px solid rgba(239,68,68,.35); }
  button:hover { opacity: .9; }
  button:disabled { opacity: .48; cursor: default; }
  .device-actions { display: flex; align-items: center; justify-content: space-between; gap: 12px; flex-wrap: wrap; }
  .device-actions h2 { margin: 0; }
  .actions { display: flex; gap: 8px; flex-wrap: wrap; }
  .log {
    font-family: var(--mono); font-size: 12px; max-height: 280px; overflow-y: auto;
    background: #0b0d12; border: 1px solid var(--border); border-radius: 10px; padding: 10px 12px;
  }
  .log-row { padding: 3px 0; border-bottom: 1px solid rgba(255,255,255,.04); }
  .log-ts { color: var(--muted); margin-right: 8px; }
  .log-err { color: #fca5a5; }
  .log-ok { color: #86efac; }
  .kv { display: grid; grid-template-columns: 120px 1fr; gap: 6px 12px; font-size: 13px; }
  .k { color: var(--muted); }
  .v { font-family: var(--mono); word-break: break-all; }
  .toast {
    position: fixed; bottom: 20px; right: 20px; background: #1e293b; color: #fff;
    padding: 10px 16px; border-radius: 10px; border: 1px solid var(--border);
    opacity: 0; transition: opacity .2s; pointer-events: none; font-size: 13px;
  }
  .toast.show { opacity: 1; }
  .pair-qr { display:block; width:min(432px,100%); margin:16px auto; background:#fff; }
  .pair-note { margin:10px 0; font-size:14px; text-align:center; color:var(--muted); }
  #pairList .code-box { justify-content:space-between; gap:8px; flex-wrap:wrap; }
</style>
</head>
<body>
<div class="wrap">
  <div class="header">
    <h1><span>🔌 Theta PC Bridge</span></h1>
    <div style="display:flex;gap:8px;align-items:center;flex-wrap:wrap;">
      <span class="pill" id="tunnelPill"><span class="dot" id="tunnelDot"></span><span id="tunnelText">加载中...</span></span>
      <span class="pill" id="adbPill"><span class="dot" id="adbDot"></span><span id="adbText">ADB: --</span></span>
    </div>
  </div>

  <div class="grid">
    <div class="card">
      <h2>连接设备</h2>
      <div class="stat-val" id="deviceName">未连接</div>
      <div class="stat-sub" id="deviceAddr">等待手机 Theta 插件连入</div>
    </div>
    <div class="card">
      <h2>本地 ADB 端口</h2>
      <div class="stat-val" id="adbEndpoint">127.0.0.1:18583</div>
      <div class="stat-sub" id="adbDetail">phone.py 默认直连此端口</div>
    </div>
    <div class="card">
      <h2>心跳延迟 / 运行时长</h2>
      <div class="stat-val" id="rttVal">-- ms</div>
      <div class="stat-sub" id="uptimeVal">未建立隧道</div>
    </div>
    <div class="card">
      <h2>活跃流 / 累计流量</h2>
      <div class="stat-val" id="streamVal">0</div>
      <div class="stat-sub" id="trafficVal">↑ 0 B · ↓ 0 B</div>
    </div>
  </div>

  <div class="card device-actions">
    <div>
      <div class="actions" style="align-items:center;">
        <h2>锁屏解锁</h2>
        <span class="pill"><span class="dot" id="unlockDot"></span><span id="unlockText">等待手机连接</span></span>
      </div>
      <div class="stat-sub" id="unlockHint"></div>
    </div>
    <div class="actions">
      <button id="unlockBtn" disabled onclick="deviceAction('/api/device/unlock')">亮屏并解锁</button>
      <button id="lockBtn" class="secondary" disabled onclick="deviceAction('/api/device/lock')">一键锁屏</button>
    </div>
  </div>

  <div class="card">
    <div style="display:flex;justify-content:space-between;align-items:center;margin-bottom:12px;gap:8px;flex-wrap:wrap;">
      <h2 style="margin:0;">连接新手机</h2>
      <div class="actions">
        <button id="pairToggle" onclick="togglePairing()">显示二维码</button>
        <button class="secondary" onclick="reconnectAdb()">重连本地 ADB</button>
        <button class="danger" onclick="rotateToken()">重置配对令牌</button>
      </div>
    </div>
    <div id="pairList" hidden></div>
    <div class="kv" style="margin-top:12px;">
      <div class="k">隧道监听</div><div class="v" id="tunnelListen">--</div>
      <div class="k">证书 SHA-256</div><div class="v" id="certSha">--</div>
      <div class="k">最近错误</div><div class="v" id="lastErr" style="color:#fca5a5;">无</div>
    </div>
  </div>

  <div class="card">
    <h2>实时连接日志</h2>
    <div class="log" id="logBox"></div>
  </div>
</div>
<div class="toast" id="toast"></div>

<script>
function fmtBytes(n) {
  if (n < 1024) return n + ' B';
  if (n < 1048576) return (n / 1024).toFixed(1) + ' KB';
  return (n / 1048576).toFixed(2) + ' MB';
}
function fmtDur(sec) {
  if (!sec || sec < 0) return '未建立隧道';
  const h = Math.floor(sec / 3600), m = Math.floor((sec % 3600) / 60), s = Math.floor(sec % 60);
  return '已在线 ' + (h ? h + 'h ' : '') + (m ? m + 'm ' : '') + s + 's';
}
function toast(msg) {
  const el = document.getElementById('toast');
  el.textContent = msg; el.classList.add('show');
  setTimeout(() => el.classList.remove('show'), 2200);
}
async function copyText(text, label) {
  try { await navigator.clipboard.writeText(text); toast('已复制 ' + label + ' 配对码'); }
  catch (e) { prompt('请手动复制配对码：', text); }
}
let deviceBusy = false;
async function post(path, successMessage) {
  try {
    const r = await fetch(path, { method: 'POST', headers: { 'X-Bridge-CSRF': '__BRIDGE_CSRF__' } });
    if (r.status === 403) return toast('请刷新面板后重试');
    if (!r.ok) throw new Error();
    const result = await r.json();
    toast(result.message || (result.ok ? successMessage : '操作失败'));
  } catch (e) { toast('请求失败，请检查桥接服务'); }
}
async function deviceAction(path) {
  if (deviceBusy) return;
  deviceBusy = true;
  document.getElementById('unlockBtn').disabled = document.getElementById('lockBtn').disabled = true;
  await post(path, '操作完成');
  deviceBusy = false;
  refresh();
}
async function reconnectAdb() {
  await post('/api/adb/reconnect', '已触发 ADB 重连');
  refresh();
}
let pairingTimer, pairingSequence = 0;
function hidePairing() {
  ++pairingSequence;
  clearTimeout(pairingTimer);
  const box = document.getElementById('pairList');
  box.hidden = true;
  box.replaceChildren();
  const toggle = document.getElementById('pairToggle');
  toggle.textContent = '显示二维码';
  toggle.disabled = false;
}
document.addEventListener('visibilitychange', () => { if (document.hidden) hidePairing(); });
window.addEventListener('pagehide', hidePairing);
async function togglePairing() {
  const box = document.getElementById('pairList');
  if (!box.hidden) return hidePairing();
  const toggle = document.getElementById('pairToggle');
  const seq = ++pairingSequence;
  toggle.disabled = true;
  try {
    const res = await fetch('/api/pairing', {method:'POST', headers:{'X-Bridge-CSRF':'__BRIDGE_CSRF__'}});
    if (!res.ok) throw new Error();
    const {qr, pairingCodes: entries} = await res.json();
    if (seq !== pairingSequence) return;
    const note = document.createElement('p');
    note.className = 'pair-note';
    note.textContent = qr ? 'Theta → 电脑桥接 → 扫码连接 · 60 秒后隐藏，请勿分享' : '在 Theta 的电脑桥接中粘贴配对码';
    box.append(note);
    if (qr) {
      const image = document.createElement('img');
      image.src = qr;
      image.alt = '电脑桥接配对二维码';
      image.className = 'pair-qr';
      box.append(image);
    }
    entries.forEach((entry, i) => {
      const row = document.createElement('div'); row.className = 'code-box';
      const tag = document.createElement('span'); tag.className = 'tag';
      tag.textContent = (i === 0 ? '推荐 · ' : '') + entry.label + ' · ' + entry.host;
      const copy = document.createElement('button');
      copy.className = 'secondary'; copy.textContent = '复制配对码';
      copy.onclick = () => copyText(entry.code, entry.label);
      row.append(tag, copy);
      box.append(row);
    });
    box.hidden = false;
    toggle.textContent = '隐藏配对码';
    pairingTimer = setTimeout(hidePairing, 60000);
  } catch {
    if (seq === pairingSequence) toast('无法生成配对码，请刷新面板后重试');
  } finally {
    if (seq === pairingSequence) toggle.disabled = false;
  }
}
async function rotateToken() {
  if (!confirm('重置令牌会断开当前手机连接，需要在手机端重新扫码配对。确定继续？')) return;
  hidePairing();
  await post('/api/token/rotate', '配对令牌已重置');
  refresh();
}
async function refresh() {
  try {
    const r = await fetch('/api/status');
    const d = await r.json();
    const connected = d.connected;
    document.getElementById('tunnelDot').className = 'dot ' + (connected ? 'ok' : 'warn');
    document.getElementById('tunnelText').textContent = connected ? '隧道已连接 (TLS 1.3)' : '等待手机连接';

    const allowed = connected && d.allowRemoteUnlock;
    const ready = allowed && d.unlockConfigured && ['root_local', 'adb_forward'].includes(d.unlockMode);
    document.getElementById('unlockDot').className = 'dot ' + (ready ? 'ok' : 'warn');
    document.getElementById('unlockText').textContent = !connected ? '等待手机连接'
      : !allowed ? '手机已禁用远程解锁' : !d.unlockConfigured ? '未设置密码'
      : !ready ? '解锁不可用' : d.unlockMode === 'root_local' ? '已就绪 · Root 本地' : '已就绪 · ADB 转发';
    document.getElementById('unlockHint').textContent = !connected ? ''
      : !ready ? '请在手机插件的「锁屏解锁」中设置'
      : d.autoUnlockOnConnect ? '隧道连上时自动解锁' : '仅手动解锁';
    document.getElementById('unlockBtn').disabled = deviceBusy || !ready;
    document.getElementById('lockBtn').disabled = deviceBusy || !allowed;

    const adbState = d.adbState || 'disconnected';
    const adbDot = document.getElementById('adbDot');
    adbDot.className = 'dot ' + (adbState === 'device' ? 'ok' : (adbState === 'unauthorized' || adbState === 'offline' ? 'err' : ''));
    document.getElementById('adbText').textContent = 'ADB: ' + adbState;

    document.getElementById('deviceName').textContent = connected ? (d.phoneDevice || 'Android') : '未连接';
    document.getElementById('deviceAddr').textContent = connected
      ? ('来自 ' + d.phoneRemoteAddr + ' → 手机 127.0.0.1:' + d.phoneAdbPort)
      : '请在手机 Theta → 扩展 → 电脑桥接点击连接';
    document.getElementById('adbEndpoint').textContent = '127.0.0.1:' + d.adbLocalPort;
    document.getElementById('adbDetail').textContent = d.adbModel ? ('已识别型号: ' + d.adbModel) : 'phone.py 默认直连此端口';
    document.getElementById('rttVal').textContent = (connected && d.rttMs != null) ? (d.rttMs + ' ms') : '-- ms';
    document.getElementById('uptimeVal').textContent = connected ? fmtDur(d.uptimeSec) : '未建立隧道';
    document.getElementById('streamVal').textContent = d.activeStreams + ' / 累计 ' + d.totalStreams;
    document.getElementById('trafficVal').textContent = '↑ ' + fmtBytes(d.bytesFromPhone) + ' · ↓ ' + fmtBytes(d.bytesToPhone);
    document.getElementById('tunnelListen').textContent = d.tunnelHost + ':' + d.tunnelPort + ' (TLS)';
    document.getElementById('certSha').textContent = d.certSha256;
    document.getElementById('lastErr').textContent = d.lastError || '无';

    const logBox = document.getElementById('logBox');
    logBox.innerHTML = (d.events || []).slice().reverse().map(ev => {
      const cls = ev.level === 'error' ? 'log-err' : (ev.level === 'ok' ? 'log-ok' : '');
      return '<div class="log-row"><span class="log-ts">' + ev.time + '</span><span class="' + cls + '">' +
        ev.message.replace(/</g, '&lt;') + '</span></div>';
    }).join('');
  } catch (e) {}
}
refresh();
setInterval(refresh, 2000);
</script>
</body>
</html>
"""
