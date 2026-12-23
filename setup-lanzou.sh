#!/usr/bin/env bash
# 配置 WatchClash 的蓝奏云登录 Cookie（自动上传 APK 需要）
#
# 用法：
#   printf '%s' 'ylogin=12345; phpdisk_info=xxxx' | bash setup-lanzou.sh   # Cookie 方式
#   bash setup-lanzou.sh 'ylogin=12345; phpdisk_info=xxxx'
#   bash setup-lanzou.sh --account '用户名' '密码'                          # 账号密码方式（备选，仅部分账号可用）
#   bash setup-lanzou.sh --check        # 查看当前配置是否有效
#
# 获取 Cookie：
#   1. 电脑浏览器登录 https://pc.woozooo.com （蓝奏云）
#   2. 按 F12 → Network（网络）→ 刷新页面 → 点任意 account.php 请求
#   3. 在 Request Headers 里找到 Cookie，复制整段（含 ylogin 和 phpdisk_info）
#   4. 直接粘贴发给我，或运行本脚本粘贴
#
# 注意：蓝奏云没有官方 API，Cookie 是网页登录态，会过期（不像 GitHub PAT 能永久）。
#       过期后重新获取并运行本脚本替换即可，其它配置无需改动。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
CFG_DIR="${WATCHCLASH_CFG_DIR:-/root/.config/watchclash}"
COOKIE_FILE="$CFG_DIR/lanzou_cookie.json"
ACCOUNT_FILE="$CFG_DIR/lanzou_account.json"

if [ "${1:-}" = "--check" ]; then
  exec python3 "$SCRIPT_DIR/sync-lanzou.py" --check
fi

if [ "${1:-}" = "--account" ]; then
  USER="${2:-}"
  PASS="${3:-}"
  if [ -z "$USER" ] || [ -z "$PASS" ]; then echo "错误: 需提供用户名和密码"; exit 1; fi
  mkdir -p "$CFG_DIR"; chmod 700 "$CFG_DIR"
  python3 - "$USER" "$PASS" "$ACCOUNT_FILE" <<'PY'
import sys, json
user, passwd, path = sys.argv[1], sys.argv[2], sys.argv[3]
with open(path, 'w', encoding='utf-8') as f:
    json.dump({'username': user, 'passwd': passwd}, f)
print('账号密码已保存（权限 600）')
PY
  chmod 600 "$ACCOUNT_FILE"
  echo "==> 验证蓝奏云登录..."
  python3 "$SCRIPT_DIR/sync-lanzou.py" --check
  exit $?
fi

RAW="${1:-}"
if [ -z "$RAW" ]; then
  if [ ! -t 0 ]; then RAW="$(cat)"; else read -r -p "粘贴蓝奏云 Cookie: " RAW; fi
fi
RAW="$(printf '%s' "$RAW" | tr -d '\r\n')"
if [ -z "$RAW" ]; then echo "错误: 未提供 Cookie"; exit 1; fi

mkdir -p "$CFG_DIR"; chmod 700 "$CFG_DIR"
python3 - "$RAW" "$COOKIE_FILE" <<'PY'
import sys, json, re
raw, path = sys.argv[1], sys.argv[2]
cookie = {}
# 支持两种输入：完整 Cookie 字符串，或 JSON
try:
    obj = json.loads(raw)
    if isinstance(obj, dict):
        cookie = {k: str(v) for k, v in obj.items()}
except Exception:
    pass
if not cookie:
    for part in raw.split(';'):
        if '=' in part:
            k, v = part.split('=', 1)
            cookie[k.strip()] = v.strip()
ylogin = cookie.get('ylogin', '')
phpdisk = cookie.get('phpdisk_info', '')
if not ylogin or not phpdisk:
    print('错误: Cookie 中缺少 ylogin 或 phpdisk_info，请确认复制了完整 Cookie')
    sys.exit(1)
with open(path, 'w', encoding='utf-8') as f:
    json.dump({'ylogin': ylogin, 'phpdisk_info': phpdisk}, f)
print('Cookie 已保存（仅含 ylogin / phpdisk_info）')
PY
chmod 600 "$COOKIE_FILE"

echo "==> 验证蓝奏云登录..."
python3 "$SCRIPT_DIR/sync-lanzou.py" --check
