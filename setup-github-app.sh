#!/usr/bin/env bash
# 配置 WatchClash 的 GitHub App 私钥（永不过期方案）
# 一次配置后，每次运行 publish.sh 会自动用私钥签发 1 小时有效的安装令牌，
# 不再依赖会过期的 PAT。
#
# 用法：
#   bash setup-github-app.sh --app-id <APP_ID> --installation-id <INSTALL_ID> --pem <私钥路径>
#   printf '%s' "$(cat key.pem)" | bash setup-github-app.sh --app-id <APP_ID> --installation-id <INSTALL_ID> --pem -
#   bash setup-github-app.sh --check      # 查看当前认证状态
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
CFG_DIR="${WATCHCLASH_CFG_DIR:-/root/.config/watchclash}"
CONF="$CFG_DIR/github-app.conf"
PEM_OUT="$CFG_DIR/github-app.pem"
OWNER="nim661585-bit"
REPO="WatchClash"

APP_ID=""
INSTALLATION_ID=""
PEM_ARG=""
while [ $# -gt 0 ]; do
  case "$1" in
    --app-id) APP_ID="${2:-}"; shift 2 ;;
    --installation-id) INSTALLATION_ID="${2:-}"; shift 2 ;;
    --pem) PEM_ARG="${2:-}"; shift 2 ;;
    --check) exec bash "$SCRIPT_DIR/github-auth.sh" --status ;;
    -h|--help) sed -n '2,12p' "$0"; exit 0 ;;
    *) echo "未知参数: $1"; exit 1 ;;
  esac
done

if [ -z "$APP_ID" ]; then read -r -p "GitHub App ID: " APP_ID; fi
if [ -z "$INSTALLATION_ID" ]; then read -r -p "Installation ID: " INSTALLATION_ID; fi
if [ -z "$PEM_ARG" ]; then
  read -r -p "私钥 .pem 文件路径（或输入 - 从标准输入粘贴）: " PEM_ARG
fi
[ -n "$APP_ID" ] && [ -n "$INSTALLATION_ID" ] && [ -n "$PEM_ARG" ] || { echo "错误: 参数不完整"; exit 1; }

TMP_DIR=$(mktemp -d)
trap 'rm -rf "$TMP_DIR"' EXIT
TMP_PEM="$TMP_DIR/app.pem"
if [ "$PEM_ARG" = "-" ]; then
  cat > "$TMP_PEM"
else
  [ -f "$PEM_ARG" ] || { echo "错误: 找不到私钥文件 $PEM_ARG"; exit 1; }
  cp "$PEM_ARG" "$TMP_PEM"
fi
chmod 600 "$TMP_PEM"
if ! openssl pkey -in "$TMP_PEM" -noout >/dev/null 2>&1; then
  echo "错误: 不是有效的 PEM 私钥文件"
  exit 1
fi

# 先临时验证，不改动现有配置
TMP_CONF="$TMP_DIR/github-app.conf"
cat > "$TMP_CONF" <<EOF
APP_ID=$APP_ID
INSTALLATION_ID=$INSTALLATION_ID
PEM_PATH=$TMP_PEM
EOF

echo "==> 验证 GitHub App 私钥..."
if ! TOKEN=$(GITHUB_APP_CONF="$TMP_CONF" bash -c 'set -euo pipefail; source "$1"; _github_app_token' _ "$SCRIPT_DIR/github-auth.sh"); then
  echo "错误: 无法换取安装令牌。请检查："
  echo "  1) App ID / Installation ID 是否填对"
  echo "  2) 私钥是否是该 App 生成的（未过期/未删除）"
  echo "  3) App 是否已安装到账号 $OWNER 并授权仓库 $REPO"
  exit 1
fi
echo "    安装令牌获取成功"

RCODE=$(curl -s -o "$TMP_DIR/repo.json" -w '%{http_code}' \
  -H "Authorization: Bearer $TOKEN" "https://api.github.com/repos/$OWNER/$REPO" || echo "000")
if [ "$RCODE" != "200" ]; then
  echo "错误: 令牌无法访问仓库 $OWNER/$REPO（HTTP $RCODE）。"
  echo "  请在 App 设置 → Install App 中把 $REPO 加入授权仓库，并确认 Contents 权限为 Read and write。"
  exit 1
fi
PUSHP=$(python3 -c 'import json,sys
try:
    print("1" if json.load(open(sys.argv[1])).get("permissions",{}).get("push") else "0")
except Exception:
    print("0")' "$TMP_DIR/repo.json" 2>/dev/null || true)
if [ "$PUSHP" != "1" ]; then
  echo "⚠ 安装令牌可以读取仓库，但未检测到 push 权限。"
  echo "  请到 App 设置 → Permissions & events → Repository permissions，把 Contents 改为 Read and write，并在安装时重新确认。"
  echo "  仍继续保存配置，但发布同步可能失败。"
fi

echo "==> 保存配置"
mkdir -p "$CFG_DIR"; chmod 700 "$CFG_DIR"
cp "$TMP_PEM" "$PEM_OUT"
chmod 600 "$PEM_OUT"
cat > "$CONF" <<EOF
APP_ID=$APP_ID
INSTALLATION_ID=$INSTALLATION_ID
PEM_PATH=$PEM_OUT
EOF
chmod 600 "$CONF"

echo "✅ GitHub App 私钥已配置"
echo "  App ID: $APP_ID"
echo "  Installation ID: $INSTALLATION_ID"
echo "  私钥: $PEM_OUT（权限 600）"
echo "  配置: $CONF（权限 600）"
echo "  仓库访问: HTTP $RCODE，push 权限: $([ "$PUSHP" = "1" ] && echo '已具备' || echo '未确认')"
echo "  以后每次运行 publish.sh 会自动签发短期令牌并同步源码与 Releases，私钥不过期。"
