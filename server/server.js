#!/usr/bin/env node
/**
 * FZver 中继服务器
 *
 * 职责只有三件：房间隔离、成员进出通知、二进制帧原样转发。
 * 服务器不理解画板语义，也不解析 36 字节报文——手机发什么就转给同房间其他人。
 *
 * 控制帧（文本 JSON）：
 *   → {t:"join", room:"482913", name:"Alice"}
 *   ← {t:"joined", room:"482913", peers:["Bob"]}
 *   ← {t:"peer_join", name:"Bob"} / {t:"peer_leave", name:"Bob"}
 *   ← {t:"error", code:"name_taken"|"room_full"|"bad_room"|"not_joined"}
 *
 * 数据帧（二进制）：设备发来的字节流，帧头 0xAA + 长度，原样转发。
 */

const { WebSocketServer } = require('ws');
const http = require('http');

const PORT = Number(process.env.PORT || 8080);
const MAX_ROOM_PEERS = 8;
const PING_INTERVAL = 30000;
const START_AT = Date.now();

/** roomId -> Map<ws, {name, joinedAt}> */
const rooms = new Map();

function log(...args) {
  const d = new Date().toISOString().slice(11, 23);
  console.log(`[${d}]`, ...args);
}

function send(ws, obj) {
  if (ws.readyState === ws.OPEN) ws.send(JSON.stringify(obj));
}

function roomPeers(roomId) {
  const m = rooms.get(roomId);
  return m ? [...m.values()].map((p) => p.name) : [];
}

function leave(ws) {
  const st = ws._kv;
  if (!st || !st.room) return;
  const m = rooms.get(st.room);
  if (!m) return;
  m.delete(ws);
  log(`leave  room=${st.room} name=${st.name} (${m.size} left)`);
  for (const peer of m.keys()) send(peer, { t: 'peer_leave', name: st.name });
  if (m.size === 0) {
    rooms.delete(st.room);
    log(`room=${st.room} 已空，销毁`);
  }
  st.room = null;
}

// HTTP 只用来做健康检查：systemd / 阿里云监控 / 负载均衡探活都看这个。
const httpServer = http.createServer((req, res) => {
  if (req.method === 'GET' && (req.url === '/healthz' || req.url === '/')) {
    let peers = 0;
    for (const m of rooms.values()) peers += m.size;
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' });
    res.end(JSON.stringify({
      ok: true,
      uptime: Math.floor((Date.now() - START_AT) / 1000),
      rooms: rooms.size,
      peers,
    }));
    return;
  }
  res.writeHead(404).end('not found');
});

const wss = new WebSocketServer({ server: httpServer });

httpServer.listen(PORT, () => {
  log(`中继服务器已启动 ws://0.0.0.0:${PORT}`);
  log(`健康检查 http://0.0.0.0:${PORT}/healthz`);
});

wss.on('connection', (ws, req) => {
  ws._kv = { room: null, name: null };
  ws.isAlive = true;
  ws.on('pong', () => { ws.isAlive = true; });
  log(`connect from ${req.socket.remoteAddress}`);

  ws.on('message', (data, isBinary) => {
    const st = ws._kv;

    // ---- 二进制：纯转发 ----
    if (isBinary) {
      if (!st.room) return send(ws, { t: 'error', code: 'not_joined' });
      const m = rooms.get(st.room);
      if (!m) return;
      let n = 0;
      for (const peer of m.keys()) {
        if (peer === ws) continue;
        if (peer.readyState === peer.OPEN) { peer.send(data, { binary: true }); n++; }
      }
      return; // 转发热路径不打日志，否则每秒几百行
    }

    // ---- 文本控制帧 ----
    let msg;
    try { msg = JSON.parse(data.toString()); } catch { return send(ws, { t: 'error', code: 'bad_json' }); }

    if (msg.t === 'join') {
      const roomId = String(msg.room || '');
      const name = String(msg.name || '').slice(0, 15);
      if (!/^\d{6}$/.test(roomId)) return send(ws, { t: 'error', code: 'bad_room' });
      if (!name) return send(ws, { t: 'error', code: 'bad_name' });

      if (st.room) leave(ws);

      let m = rooms.get(roomId);
      if (!m) { m = new Map(); rooms.set(roomId, m); }
      if (m.size >= MAX_ROOM_PEERS) return send(ws, { t: 'error', code: 'room_full' });
      for (const p of m.values()) {
        if (p.name === name) return send(ws, { t: 'error', code: 'name_taken' });
      }

      m.set(ws, { name, joinedAt: Date.now() });
      st.room = roomId;
      st.name = name;

      send(ws, { t: 'joined', room: roomId, peers: [...m.values()].map((p) => p.name).filter((x) => x !== name) });
      for (const peer of m.keys()) {
        if (peer !== ws) send(peer, { t: 'peer_join', name });
      }
      log(`join   room=${roomId} name=${name} (${m.size} peers)`);
      return;
    }

    if (msg.t === 'leave') return leave(ws);
    if (msg.t === 'ping') return send(ws, { t: 'pong' });

    send(ws, { t: 'error', code: 'unknown_type' });
  });

  ws.on('close', () => leave(ws));
  ws.on('error', (e) => log('socket error:', e.message));
});

// 清理僵尸连接
const timer = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) { ws.terminate(); continue; }
    ws.isAlive = false;
    ws.ping();
  }
}, PING_INTERVAL);
wss.on('close', () => clearInterval(timer));

// systemd 停止服务发的是 SIGTERM，两个信号都要接住，别让连接被硬切。
let closing = false;
function shutdown(sig) {
  if (closing) return;
  closing = true;
  log(`收到 ${sig}，关闭中...`);
  clearInterval(timer);
  for (const ws of wss.clients) {
    try { ws.close(1001, 'server shutdown'); } catch { /* 已经断了 */ }
  }
  wss.close();
  httpServer.close(() => process.exit(0));
  // 有连接卡住时别无限等
  setTimeout(() => process.exit(0), 3000).unref();
}

process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));
