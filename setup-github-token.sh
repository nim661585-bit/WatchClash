#!/usr/bin/env bash
# 安装 / 更换 WatchClash 的 GitHub 永久令牌
#
# 用法：
#   bash setup-github-token.sh            # 交互粘贴 token（不回显）
#   printf '%s' 'ghp_xxx' | bash setup-github-token.sh   # 从标准输入读取
#   bash setup-github-token.sh --check    # 查看当前认证状态（账号/权限/过期时间）
#
# 推荐生成方式：
#   https://github.com/settings/tokens → Generate new token (classic)
#   Note 填 WatchClash，Expiration 选 No expiration，勾选 repo，生成后复制 ghp_ 开头的令牌。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
CFG_DIR="${WATCHCLASH_CFG_DIR:-/root/.config/watchclash}"
TOKEN_FILE="$CFG_DIR/github_token"
LEGACY_FILE="/root/.watchclash_github_pat"
OWNER="nim661585-bit"
REPO="WatchClash"

if [ "${1:-}" = "--check" ] || [ "${1:-}" = "status" ]; then
  exec bash "$SCRIPT_DIR/github-auth.sh" --status
fi

TOKEN="${1:-}"
if [ -z "$TOKEN" ]; then
  if [ ! -t 0 ]; then
    TOKEN="$(cat)"
  else
    read -r -s -p "粘贴 GitHub PAT（输入不回显）: " TOKEN
    echo
  fi
fi
TOKEN="$(printf '%s' "$TOKEN" | tr -d '[:space:]')"
if [ -z "$TOKEN" ]; then
  echo "错误: 未提供 token"
  exit 1
fi

HDR=$(mktemp); BODY=$(mktemp)
trap 'rm -f "$HDR" "$BODY"' EXIT

code=""
for try in 1 2 3 4; do
  code=$(curl -s -D "$HDR" -o "$BODY" -w '%{http_code}' --max-time 20 \
    -H "Authorization: Bearer $TOKEN" "https://api.github.com/user" || echo "000")
  [ "$code" = "200" ] && break
  if [ "$code" = "000" ] || [ "$code" -ge 500 ] 2>/dev/null; then
    echo "  GitHub 接口瞬时错误（HTTP $code），第 $try 次重试..."
    sleep 3
  else
    break
  fi
done
if [ "$code" != "200" ]; then
  echo "错误: token 无效、已过期或网络异常（HTTP $code）"
  exit 1
fi
login=$(python3 -c 'import json,sys;print(json.load(open(sys.argv[1])).get("login",""))' "$BODY")
scopes=$(grep -i '^x-oauth-scopes:' "$HDR" | head -1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//' || true)
expiry=$(grep -i '^github-authentication-token-expiration:' "$HDR" | head -1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//' || true)

# 校验权限：经典 PAT 看 scopes；细粒度 PAT 看仓库 permissions
if [ -n "$scopes" ]; then
  case ",$scopes," in
    *",repo,"*) ;;
    *) echo "错误: token 缺少 repo 权限（当前 scopes: $scopes）"; exit 1 ;;
  esac
fi

pcode=$(curl -s -o "$BODY" -w '%{http_code}' \
  -H "Authorization: Bearer $TOKEN" "https://api.github.com/repos/$OWNER/$REPO" || echo "000")
if [ "$pcode" != "200" ]; then
  echo "错误: 无法访问仓库 $OWNER/$REPO（HTTP $pcode），请确认 token 有该仓库权限"
  exit 1
fi
canpush=$(python3 -c 'import json,sys;d=json.load(open(sys.argv[1]));print("1" if d.get("permissions",{}).get("push") else "0")' "$BODY")
if [ "$canpush" != "1" ]; then
  echo "错误: 该账号对 $OWNER/$REPO 没有写权限"
  exit 1
fi

mkdir -p "$CFG_DIR"; chmod 700 "$CFG_DIR"
( umask 077; printf '%s' "$TOKEN" > "$TOKEN_FILE" )
chmod 600 "$TOKEN_FILE"
rm -f "$LEGACY_FILE"

echo "已保存 token 到 $TOKEN_FILE（目录 700 / 文件 600）"
echo "  账号: $login"
echo "  Scopes: ${scopes:-（细粒度 token，未返回 scopes）}"
if [ -n "$expiry" ]; then
  echo "  过期时间: $expiry"
  echo "  ⚠ 这个 token 仍会到期，不是永久令牌。"
  echo "  请到 https://github.com/settings/tokens 重新生成 Classic token，Expiration 选 No expiration，"
  echo "  然后重新运行本脚本替换，即可永久自动同步。"
else
  echo "  过期时间: 无（永久有效）"
  echo "  ✅ 永久自动同步已就绪：以后运行 publish.sh 会自动更新源码与 GitHub Releases。"
fi
