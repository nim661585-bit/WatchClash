#!/usr/bin/env bash
# WatchClash GitHub 认证助手（被 sync-github.sh source 使用）
#
# 目的：让 GitHub 自动同步不因令牌过期而中断。
# 认证来源优先级（后者作为回退）：
#   1. 环境变量 WATCHCLASH_GH_TOKEN（临时覆盖，适合 CI/一次性操作）
#   2. GitHub App 私钥自动签发安装令牌（推荐永久方案：私钥不过期，每次运行自动换 1 小时令牌）
#      配置方式：编辑 /root/.config/watchclash/github-app.conf
#        APP_ID=123456
#        INSTALLATION_ID=12345678
#        PEM_PATH=/root/.config/watchclash/github-app.pem
#      把 GitHub App 安装到 nim661585-bit/WatchClash（权限：Contents 读写、Administration 只读或读写），
#      下载私钥（.pem）存到上述 PEM_PATH，权限 600。
#   3. 本地保存的 PAT 文件（推荐使用 Classic PAT，Expiration 选 No expiration 永不过期）
#      - /root/.config/watchclash/github_token（新路径）
#      - /root/.watchclash_github_pat（旧路径兼容）
set -euo pipefail

WATCHCLASH_CFG_DIR="${WATCHCLASH_CFG_DIR:-/root/.config/watchclash}"
GITHUB_TOKEN_FILE="${GITHUB_TOKEN_FILE:-$WATCHCLASH_CFG_DIR/github_token}"
LEGACY_TOKEN_FILE="${LEGACY_TOKEN_FILE:-/root/.watchclash_github_pat}"
GITHUB_APP_CONF="${GITHUB_APP_CONF:-$WATCHCLASH_CFG_DIR/github-app.conf}"

_gh_b64url() { openssl base64 -A | tr '+/' '-_' | tr -d '='; }

# 读取 GitHub App 配置，用私钥签发 JWT 换取 installation token（有效期约 1 小时）。
# 成功时输出 token 到 stdout；失败返回非 0。
_github_app_token() {
  [ -f "$GITHUB_APP_CONF" ] || return 1
  local app_id installation_id pem
  app_id=$(grep -E '^APP_ID=' "$GITHUB_APP_CONF" | head -1 | cut -d= -f2- | tr -d '[:space:]"')
  installation_id=$(grep -E '^INSTALLATION_ID=' "$GITHUB_APP_CONF" | head -1 | cut -d= -f2- | tr -d '[:space:]"')
  pem=$(grep -E '^PEM_PATH=' "$GITHUB_APP_CONF" | head -1 | cut -d= -f2- | tr -d '[:space:]"')
  [ -n "$app_id" ] && [ -n "$installation_id" ] && [ -n "$pem" ] && [ -f "$pem" ] || return 1

  local now iat exp header payload sig jwt resp token
  now=$(date +%s)
  iat=$((now - 60))
  exp=$((now + 540))
  header=$(printf '%s' '{"alg":"RS256","typ":"JWT"}' | _gh_b64url)
  payload=$(printf '{"iat":%s,"exp":%s,"iss":"%s"}' "$iat" "$exp" "$app_id" | _gh_b64url)
  sig=$(printf '%s.%s' "$header" "$payload" | openssl dgst -sha256 -sign "$pem" | _gh_b64url)
  jwt="$header.$payload.$sig"

  resp=$(curl -s -X POST \
    -H "Authorization: Bearer $jwt" \
    -H "Accept: application/vnd.github+json" \
    "https://api.github.com/app/installations/$installation_id/access_tokens" 2>/dev/null || true)
  token=$(printf '%s' "$resp" | python3 -c 'import sys,json
try:
    d=json.load(sys.stdin)
    print(d.get("token",""))
except Exception:
    print("")' 2>/dev/null || true)
  [ -n "$token" ] || return 1
  printf '%s' "$token"
}

# 获取可用 token（输出到 stdout，绝不打印到日志）
github_get_token() {
  if [ -n "${WATCHCLASH_GH_TOKEN:-}" ]; then
    printf '%s' "$WATCHCLASH_GH_TOKEN"
    return 0
  fi
  local t=""
  if t=$(_github_app_token) && [ -n "$t" ]; then
    printf '%s' "$t"
    return 0
  fi
  local f
  for f in "$GITHUB_TOKEN_FILE" "$LEGACY_TOKEN_FILE"; do
    if [ -f "$f" ]; then
      t=$(tr -d '[:space:]' < "$f")
      if [ -n "$t" ]; then
        printf '%s' "$t"
        return 0
      fi
    fi
  done
  return 1
}

# 当前认证类型：env / app / token / none
github_auth_kind() {
  if [ -n "${WATCHCLASH_GH_TOKEN:-}" ]; then echo "env"; return 0; fi
  if [ -f "$GITHUB_APP_CONF" ] && _github_app_token >/dev/null 2>&1; then echo "app"; return 0; fi
  local f
  for f in "$GITHUB_TOKEN_FILE" "$LEGACY_TOKEN_FILE"; do
    if [ -f "$f" ] && [ -n "$(tr -d '[:space:]' < "$f")" ]; then echo "token"; return 0; fi
  done
  echo "none"
}

# 人类可读的认证来源说明
github_auth_source() {
  case "$(github_auth_kind)" in
    env) echo "环境变量 WATCHCLASH_GH_TOKEN" ;;
    app) echo "GitHub App 私钥自动签发（配置：$GITHUB_APP_CONF）" ;;
    token)
      if [ -f "$GITHUB_TOKEN_FILE" ] && [ -n "$(tr -d '[:space:]' < "$GITHUB_TOKEN_FILE" 2>/dev/null)" ]; then
        echo "本地 PAT 文件（$GITHUB_TOKEN_FILE）"
      else
        echo "本地 PAT 文件（$LEGACY_TOKEN_FILE）"
      fi
      ;;
    *) echo "未配置" ;;
  esac
}

# 认证体检：显示来源、账号、权限范围、过期时间（不打印 token 本身）
github_auth_status() {
  if [ "$(github_auth_kind)" = "none" ]; then
    echo "GitHub 认证: 未配置"
    echo "  请运行: bash $(dirname "${BASH_SOURCE[0]}")/setup-github-token.sh"
    return 1
  fi
  local token hdr body code login scopes exp
  token=$(github_get_token) || return 1
  hdr=$(mktemp); body=$(mktemp)
  code=$(curl -s -D "$hdr" -o "$body" -w '%{http_code}' \
    -H "Authorization: Bearer $token" "https://api.github.com/user" || echo "000")
  login=$(python3 -c 'import json,sys
try: print(json.load(open(sys.argv[1])).get("login",""))
except Exception: print("")' "$body" 2>/dev/null || true)
  scopes=$(grep -i '^x-oauth-scopes:' "$hdr" | head -1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//' || true)
  exp=$(grep -i '^github-authentication-token-expiration:' "$hdr" | head -1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//' || true)
  rm -f "$hdr" "$body"
  echo "认证来源: $(github_auth_source)"
  echo "API 状态: HTTP $code"
  echo "账号: ${login:-未知}"
  echo "Scopes: ${scopes:-（未返回，可能为细粒度 token / GitHub App 令牌）}"
  if [ "$(github_auth_kind)" = "app" ]; then
    echo "过期时间: 每次运行时自动签发短期令牌（私钥不过期）"
  elif [ -n "$exp" ]; then
    echo "过期时间: $exp"
    echo "  ⚠ 该令牌会到期；如需永久自动同步，请换用 No expiration 的 PAT，或配置 GitHub App 私钥。"
  else
    echo "过期时间: 无（永久有效）"
  fi
}

# 作为独立命令运行：github-auth.sh --status
if [ "${BASH_SOURCE[0]}" = "$0" ]; then
  case "${1:-status}" in
    --status|status) github_auth_status ;;
    *) echo "用法: $0 [--status]"; exit 0 ;;
  esac
fi
