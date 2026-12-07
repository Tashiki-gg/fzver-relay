# 阿里云部署 FZver 中继服务器

目标：让两台手机（各连一块画板）通过公网服务器同步。整套东西只有一个 Node 进程，
默认监听 `8080`，内存占用约 40MB，1 核 1G 的入门 ECS 足够。

---

## 0. 准备

| 项目 | 说明 |
|---|---|
| ECS 公网 IP | 控制台实例列表里的「公网 IP」，不是 `ip addr` 看到的私网地址 |
| SSH | root 或可 `sudo` 的账号 + 密码/密钥 |
| 安全组 | 需要能加入方向规则（默认只开 22） |
| 系统 | Alibaba Cloud Linux 3 / Ubuntu 20.04+ / CentOS 7+ 都行 |

---

## 1. 把代码放到服务器

**方式 A：直接 clone（推荐，仓库是公开的）**

```bash
ssh root@<公网IP>
git clone https://github.com/Tashiki-gg/fzver-relay.git
cd fzver-relay
```

**方式 B：只传 server 和 deploy 两个目录**

在本地 PowerShell 执行：

```powershell
scp -r D:\esp32\server D:\esp32\deploy root@<公网IP>:/root/fzver
```

---

## 2. 一键安装

```bash
cd /root/fzver-relay          # 或 /root/fzver
sudo bash deploy/install.sh   # 想换端口：sudo bash deploy/install.sh 9000
```

脚本会依次做：

1. 检查 Node，低于 18 就从 npmmirror 装 Node 20（失败回退官方源，再失败用系统包管理器）
2. 创建无登录权限的 `fzver` 用户
3. 代码拷到 `/opt/fzver-relay`，`npm ci --omit=dev`
4. 注册 `fzver-relay.service`，开机自启 + 崩溃 3 秒重拉
5. 放行本机 firewalld/ufw 的端口（**云安全组它改不了**）
6. 调 `/healthz` 自检

成功时最后几行是：

```
Active: active (running)
{"ok":true,"uptime":3,"rooms":0,"peers":0}
==> 本机健康检查通过
```

---

## 3. 放行阿里云安全组

控制台 → ECS → 实例 → 点实例 ID → 安全组 → 配置规则 → **入方向** → 手动添加：

| 授权策略 | 协议类型 | 端口范围 | 授权对象 | 描述 |
|---|---|---|---|---|
| 允许 | 自定义 TCP | 8080/8080 | 0.0.0.0/0 | fzver relay |

> 只给自己用的话，授权对象可以填家里的公网 IP，减少被扫。
> 改完立即生效，不用重启实例。

---

## 4. 验证

浏览器或本地终端：

```bash
curl http://<公网IP>:8080/healthz
# {"ok":true,"uptime":42,"rooms":1,"peers":2}
```

`peers` 是当前在线连接数，两台手机连上后应该是 2。

跑一遍功能自测（本地有 Node 即可）：

```bash
cd server
npm install
node test_client.js ws://<公网IP>:8080
```

9 项全 PASS 说明房间隔离、进出通知、二进制转发都正常。

---

## 5. App 侧配置

1. 安装 `dist/FZverRelay-3.0-pink.apk`
2. 右下角「设置」→ 服务器地址填 `ws://<公网IP>:8080`，保存
3. 房间号填 6 位数字（两台手机必须一致），名字不能相同
4. 回主界面点「开始中继」，设备列表里连接画板

> 用 IP 直连时**不要**写 `wss://`，也**不要**带路径。

---

## 6. 域名 + wss（可选）

什么时候需要：

- 想用 `wss://relay.example.com` 而不是裸 IP
- 走 443 端口，绕过某些只放行 443 的公司/校园网

**备案提醒**：服务器在中国大陆地域时，域名解析到 80/443 提供 Web 服务**必须完成 ICP 备案**，
否则会被阻断。没备案就用 `ws://IP:8080`，这个端口不受影响。香港/新加坡地域不需要备案。

步骤：

```bash
# 1. 域名 A 记录指向公网 IP；安全组放行 443
# 2. 装 nginx 与 certbot
dnf install -y nginx certbot python3-certbot-nginx   # Ubuntu: apt install -y nginx certbot python3-certbot-nginx
# 3. 应用配置（先改 server_name 和证书路径）
cp deploy/nginx-fzver.conf /etc/nginx/conf.d/fzver-relay.conf
nginx -t && systemctl reload nginx
# 4. 签证书
certbot --nginx -d relay.example.com
```

配置里已经处理了 `Upgrade` 头和 3600s 长连接超时——这两项漏了会出现「能连上、几十秒后断」。

之后 App 填 `wss://relay.example.com`。

---

## 7. 日常运维

```bash
systemctl status fzver-relay          # 状态
systemctl restart fzver-relay         # 重启
journalctl -u fzver-relay -f          # 实时日志
journalctl -u fzver-relay --since "1 hour ago"
ss -lntp | grep 8080                  # 端口占用
curl -s localhost:8080/healthz        # 本机探活
```

更新代码：

```bash
cd /root/fzver-relay
git pull
sudo bash deploy/install.sh
```

（脚本可重复执行，会覆盖 `/opt/fzver-relay` 并重启服务。）

---

## 8. 排障

| 现象 | 排查顺序 |
|---|---|
| 浏览器打不开 `/healthz` | ① `systemctl status` 是否 running ② `ss -lntp \| grep 8080` 是否有进程 ③ 安全组是否放行 ④ 本机 firewalld/ufw |
| 服务起不来 | `journalctl -u fzver-relay -n 50`；多为 Node 版本过低或 8080 被占 |
| 本机能 curl、外网不行 | 99% 是安全组；其次确认用的是公网 IP 不是私网 IP |
| App 一直「连接中」 | 地址是否 `ws://` 开头、端口是否写对、手机网络是否允许该端口 |
| 连上了但不同步 | 房间号是否一致、名字是否重复（重名会被服务器拒绝）、设备是否连上 |
| 用一阵就断 | 中间有代理/NAT 超时；用 nginx 方案并确认 `proxy_read_timeout` |
| wss 握手失败 | 证书链、域名是否备案、系统时间是否准确（`timedatectl`） |

---

## 9. 安全说明

这个中继**没有鉴权**：知道 IP 和房间号的人就能加入并往画布上画。房间号相当于口令。

- 房间号用随机 6 位，不要用 `123456`
- 不要把公网 IP 发到公开群
- 服务以 `fzver` 普通用户运行，`ProtectSystem=full` + `NoNewPrivileges`，被拿下也拿不到 root
- 需要更强隔离时，可以在 `server.js` 的 `join` 分支加一个房间口令校验，
  App 设置页同步加一个输入框——需要的话我可以做
