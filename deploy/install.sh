#!/usr/bin/env bash
#
# FZver 中继服务器一键安装（阿里云 / 其他 Linux 通用）
#
# 用法（在仓库根目录）：
#   sudo bash deploy/install.sh          # 默认 8080
#   sudo bash deploy/install.sh 9000     # 换端口
#
# 做的事：装 Node 20（已装 18+ 则跳过）→ 建 fzver 用户 → 拷到 /opt/fzver-relay
#         → npm ci --omit=dev → 注册 systemd → 放行本机防火墙 → 健康检查
#
# 注意：阿里云“安全组”是云平台层面的，脚本改不了，必须在控制台放行同一端口。

set -euo pipefail

PORT="${1:-8080}"
APP_DIR=/opt/fzver-relay
SVC=fzver-relay
DEPLOY_DIR="$(cd "$(dirname "$0")" && pwd)"
SRC="$(cd "$DEPLOY_DIR/../server" && pwd)"
NODE_VER=v20.18.1

[ "$(id -u)" -eq 0 ] || { echo "请用 root 运行：sudo bash $0"; exit 1; }
[ -f "$SRC/server.js" ] || { echo "找不到 $SRC/server.js，请在仓库根目录运行"; exit 1; }

echo "==> 1/5 检查 Node.js"
need_node=1
if command -v node >/dev/null 2>&1; then
  major="$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)"
  if [ "$major" -ge 18 ] 2>/dev/null; then
    need_node=0
    echo "    已有 Node $(node -v)，跳过"
  fi
fi

install_node_tarball() {
  arch="$(uname -m)"
  case "$arch" in
    x86_64) a=x64 ;;
    aarch64|arm64) a=arm64 ;;
    *) echo "    不支持的架构：$arch"; return 1 ;;
  esac
  url="https://npmmirror.com/mirrors/node/${NODE_VER}/node-${NODE_VER}-linux-${a}.tar.xz"
  fallback="https://nodejs.org/dist/${NODE_VER}/node-${NODE_VER}-linux-${a}.tar.xz"
  tmp="$(mktemp -d)"
  echo "    下载 $url"
  if ! curl -fsSL --connect-timeout 15 "$url" -o "$tmp/node.tar.xz"; then
    echo "    镜像失败，改走官方源"
    curl -fsSL --connect-timeout 15 "$fallback" -o "$tmp/node.tar.xz" || { rm -rf "$tmp"; return 1; }
  fi
  mkdir -p /usr/local/lib/nodejs
  tar -xJf "$tmp/node.tar.xz" -C /usr/local/lib/nodejs
  for b in node npm npx; do
    ln -sf "/usr/local/lib/nodejs/node-${NODE_VER}-linux-${a}/bin/${b}" "/usr/local/bin/${b}"
  done
  rm -rf "$tmp"
  hash -r
}

if [ "$need_node" -eq 1 ]; then
  if ! install_node_tarball; then
    echo "    静态包装不上，改用系统包管理器"
    if command -v dnf >/dev/null 2>&1; then
      dnf install -y nodejs npm
    elif command -v apt-get >/dev/null 2>&1; then
      apt-get update -y && apt-get install -y nodejs npm
    elif command -v yum >/dev/null 2>&1; then
      yum install -y nodejs npm
    else
      echo "    没有可用的包管理器，请手动安装 Node 18+"; exit 1
    fi
  fi
fi
command -v node >/dev/null 2>&1 || { echo "Node 安装失败"; exit 1; }
echo "    Node $(node -v) / npm $(npm -v)"

echo "==> 2/5 创建运行用户"
if ! id -u fzver >/dev/null 2>&1; then
  useradd --system --no-create-home --shell /usr/sbin/nologin fzver
  echo "    已创建 fzver"
else
  echo "    fzver 已存在"
fi

echo "==> 3/5 部署代码到 $APP_DIR"
mkdir -p "$APP_DIR"
cp -f "$SRC/server.js" "$SRC/package.json" "$SRC/package-lock.json" "$APP_DIR/"
cd "$APP_DIR"
npm ci --omit=dev --no-audit --no-fund
chown -R root:root "$APP_DIR"
chmod -R a+rX "$APP_DIR"

echo "==> 4/5 注册 systemd 服务"
sed "s/__PORT__/${PORT}/" "$DEPLOY_DIR/fzver-relay.service" > "/etc/systemd/system/${SVC}.service"
systemctl daemon-reload
systemctl enable --now "$SVC" >/dev/null
sleep 1

echo "==> 5/5 放行本机防火墙"
if command -v firewall-cmd >/dev/null 2>&1 && systemctl is-active --quiet firewalld; then
  firewall-cmd --permanent --add-port="${PORT}/tcp" >/dev/null
  firewall-cmd --reload >/dev/null
  echo "    firewalld 已放行 ${PORT}/tcp"
elif command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -q "Status: active"; then
  ufw allow "${PORT}/tcp" >/dev/null
  echo "    ufw 已放行 ${PORT}/tcp"
else
  echo "    本机防火墙未启用，跳过（阿里云安全组仍需在控制台放行）"
fi

echo
systemctl --no-pager --lines=6 status "$SVC" || true
echo
if curl -fsS "http://127.0.0.1:${PORT}/healthz"; then
  echo
  echo "==> 本机健康检查通过"
else
  echo "==> 健康检查失败，看日志：journalctl -u ${SVC} -n 50 --no-pager"
  exit 1
fi
echo
echo "下一步："
echo "  1. 阿里云控制台 → 安全组 → 入方向放行 TCP ${PORT}"
echo "  2. 浏览器打开 http://<公网IP>:${PORT}/healthz 应返回 {\"ok\":true,...}"
echo "  3. App 服务器地址填 ws://<公网IP>:${PORT}"
