# 本地服务器

中继服务器：房间隔离 + 二进制转发。服务器不理解画板语义，只搬字节。

## 跑起来

```bash
cd server
npm install
npm start          # 默认 8080
```

自测（不需要设备）：

```bash
node test_client.js
```

## 控制帧

| 方向 | 消息 |
|---|---|
| 客户端 → | `{t:"join", room:"482913", name:"Alice"}` |
| 服务器 → | `{t:"joined", room, peers:[...]}` |
| 服务器 → | `{t:"peer_join", name}` / `{t:"peer_leave", name}` |
| 服务器 → | `{t:"error", code:"name_taken"\|"room_full"\|"bad_room"\|"not_joined"}` |

数据帧是**二进制**消息，原样转发给同房间其他人，不做任何解析。

## 手机连不上时排查

1. 手机和电脑在同一 WiFi？跨网段不行
2. 地址写的是**电脑的局域网 IP**，不是 `localhost`
3. Windows 防火墙放行 8080 入站：
   ```powershell
   New-NetFirewallRule -DisplayName "KingVer Relay 8080" -Direction Inbound -LocalPort 8080 -Protocol TCP -Action Allow
   ```
4. `netstat -ano | findstr :8080` 确认在监听

## 后面换成公网

代码不用改，把 `ws://` 换成 `wss://` 即可，域名证书由反向代理（Nginx/Caddy）负责。
Caddy 最省事：`caddy reverse-proxy --from relay.example.com --to 127.0.0.1:8080`。
