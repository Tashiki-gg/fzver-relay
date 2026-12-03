#!/usr/bin/env node
/**
 * 中继服务器自测：模拟两部手机，验证房间隔离、进人通知、二进制转发、重名拒绝。
 * 用法：node test_client.js [ws://127.0.0.1:8080]
 */
const WebSocket = require('ws');

const URL = process.argv[2] || 'ws://127.0.0.1:8080';
const ROOM = '482913';
let failed = 0;

function ok(cond, label) {
  console.log(`${cond ? '  PASS' : '  FAIL'}  ${label}`);
  if (!cond) failed++;
}

function makeClient(name, room) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(URL);
    ws.inbox = [];
    ws.binaryInbox = [];
    ws.on('message', (d, isBinary) => {
      if (isBinary) ws.binaryInbox.push(Buffer.from(d));
      else ws.inbox.push(JSON.parse(d.toString()));
    });
    ws.on('open', () => {
      ws.send(JSON.stringify({ t: 'join', room, name }));
      resolve(ws);
    });
    ws.on('error', reject);
  });
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

(async () => {
  console.log(`目标: ${URL}\n`);

  // --- 1. 两台入房 ---
  const a = await makeClient('Alice', ROOM);
  await sleep(150);
  const b = await makeClient('Bob', ROOM);
  await sleep(250);

  const aJoined = a.inbox.find((m) => m.t === 'joined');
  const bJoined = b.inbox.find((m) => m.t === 'joined');
  ok(aJoined && aJoined.room === ROOM, 'A 加入房间成功');
  ok(bJoined && bJoined.peers.includes('Alice'), 'B 入房时能看到已在房的 Alice');
  ok(a.inbox.some((m) => m.t === 'peer_join' && m.name === 'Bob'), 'A 收到 peer_join(Bob)');

  // --- 2. 二进制转发（模拟一帧 36 字节报文）---
  const pkt = Buffer.alloc(36);
  pkt[0] = 1;                       // CMD_DRAW
  pkt.write('Alice', 1, 'ascii');
  pkt.writeInt16LE(10, 18);
  pkt.writeInt16LE(20, 20);
  pkt.writeInt16LE(30, 22);
  pkt.writeInt16LE(40, 24);
  pkt.writeUInt16LE(0xFFFF, 26);
  pkt[28] = 2;
  const frame = Buffer.concat([Buffer.from([0xAA, 36, 0]), pkt]);

  a.send(frame);
  await sleep(200);
  ok(b.binaryInbox.length === 1, 'B 收到 1 个二进制帧');
  ok(b.binaryInbox[0] && b.binaryInbox[0].equals(frame), '帧内容逐字节一致');
  ok(a.binaryInbox.length === 0, 'A 没有收到自己发的帧（不回显）');

  // --- 3. 重名拒绝 ---
  const c = await makeClient('Alice', ROOM);
  await sleep(200);
  ok(c.inbox.some((m) => m.t === 'error' && m.code === 'name_taken'), '同房间重名被拒绝');
  c.close();

  // --- 4. 房间隔离 ---
  const d = await makeClient('Dave', '999111');
  await sleep(150);
  d.send(frame);
  await sleep(200);
  ok(b.binaryInbox.length === 1, '不同房间收不到转发');
  d.close();

  // --- 5. 断线通知 ---
  b.close();
  await sleep(300);
  ok(a.inbox.some((m) => m.t === 'peer_leave' && m.name === 'Bob'), 'A 收到 peer_leave(Bob)');

  a.close();
  await sleep(100);

  console.log(`\n${failed === 0 ? '全部通过' : failed + ' 项失败'}`);
  process.exit(failed === 0 ? 0 : 1);
})();
