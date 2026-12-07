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
node test_client.js                          # 默认连 ws://127.0.0.1:8080
node test_client.js ws://1.2.3.4:8080        # 也可以测远端
```

## 健康检查

除 WebSocket 外，同一个端口还提供 HTTP 探活，给 systemd / 云监控 / 负载均衡用：

```bash
curl http://127.0.0.1:8080/healthz
# {"ok":true,"uptime":123,"rooms":2,"peers":4}
```

`rooms` 是当前房间数，`peers` 是在线连接数。

## 部署到公网服务器

阿里云 ECS 的一键安装脚本在 `deploy/install.sh`，完整步骤见
[docs/DEPLOY-ALIYUN.md](../docs/DEPLOY-ALIYUN.md)。

```bash
sudo bash deploy/install.sh        # 装 Node、注册 systemd、放行防火墙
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
   New-NetFirewallRule -DisplayName "FZver Relay 8080" -Direction Inbound -LocalPort 8080 -Protocol TCP -Action Allow
   ```
4. `netstat -ano | findstr :8080` 确认在监听

## 后面换成公网

代码不用改，把 `ws://` 换成 `wss://` 即可，域名证书由反向代理（Nginx/Caddy）负责。
Caddy 最省事：`caddy reverse-proxy --from relay.example.com --to 127.0.0.1:8080`。
