#!/usr/bin/env bash
# WatchClash → GitHub 同步脚本（由 publish.sh 在发布末尾自动调用，也可单独运行）
# 流程：从真实源码重新生成脱敏树 → 推送 main → 创建/更新 Release → 上传 APK
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
REAL_SRC="$ROOT"                                  # 真实源码目录（含敏感/二进制）
SYNC_REPO="/root/.watchclash-github-repo"         # 用于同步的脱敏 git 仓库（工作区外）
DL="/workspace/download"
OWNER="nim661585-bit"
GH_REPO="WatchClash"
API="https://api.github.com"
LANZOU_URL_FILE="/root/.config/watchclash/lanzou_url.txt"
LANZOU_URL=""
[ -f "$LANZOU_URL_FILE" ] && LANZOU_URL="$(tr -d '[:space:]' < "$LANZOU_URL_FILE")"

# 认证：GitHub App 私钥自动签发（永久）→ 本地永久 PAT（No expiration）
# 见 github-auth.sh / setup-github-token.sh
if [ -f "$ROOT/github-auth.sh" ]; then
  # shellcheck disable=SC1091
  source "$ROOT/github-auth.sh"
fi
if ! command -v github_get_token >/dev/null 2>&1; then
  echo "警告: 缺少 github-auth.sh，跳过 GitHub 同步"
  exit 0
fi
if ! PAT=$(github_get_token); then
  echo "警告: 未配置 GitHub 认证，跳过同步。"
  echo "      请运行: bash $ROOT/setup-github-token.sh 设置永久 PAT（No expiration，勾 repo）"
  exit 0
fi
[ -n "$PAT" ] || { echo "警告: GitHub token 为空，跳过同步"; exit 0; }
AUTH="Authorization: Bearer ${PAT}"

# 启动前校验凭据；失效时给出明确处理指引（避免发布到一半才失败）
GH_HDR=$(mktemp)
ME_CODE=""
for try in 1 2 3 4; do
  ME_CODE=$(curl -s -D "$GH_HDR" -o /dev/null -w "%{http_code}" --max-time 20 -H "$AUTH" "$API/user" || echo "000")
  [ "$ME_CODE" = "200" ] && break
  if [ "$ME_CODE" = "000" ] || [ "$ME_CODE" -ge 500 ] 2>/dev/null; then
    echo "  GitHub 接口瞬时错误（HTTP $ME_CODE），第 $try 次重试..."
    sleep 3
  else
    break
  fi
done
if [ "$ME_CODE" != "200" ]; then
  rm -f "$GH_HDR"
  echo "错误: GitHub 认证失效（HTTP $ME_CODE），已跳过同步。"
  echo "      请重新生成 Classic PAT（No expiration，勾 repo）后运行: bash $ROOT/setup-github-token.sh"
  exit 1
fi
GH_EXP=$(grep -i '^github-authentication-token-expiration:' "$GH_HDR" | head -1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//' || true)
rm -f "$GH_HDR"
if [ -n "$GH_EXP" ] && [ "$(github_auth_kind)" != "app" ]; then
  echo "  提示: 当前令牌将于 $GH_EXP 过期；如需永久自动同步，请换 No expiration 的 PAT 或配置 GitHub App 私钥。"
fi

VERSION_NAME=$(grep -E '^versionName=' "$ROOT/release.properties" | cut -d= -f2-)
VERSION_CODE=$(grep -E '^versionCode=' "$ROOT/release.properties" | cut -d= -f2-)
TAG="v${VERSION_NAME}"
APK="$DL/WatchClash_v${VERSION_NAME}_Universal.apk"
[ -f "$APK" ] || { echo "错误: APK 不存在 $APK"; exit 1; }
echo "==> [GitHub] 同步版本 $TAG (code=$VERSION_CODE)"

echo "==> [GitHub] 生成脱敏源码树"
rm -rf "$SYNC_REPO"; mkdir -p "$SYNC_REPO"
cd "$REAL_SRC"
for f in settings.gradle.kts build.gradle.kts gradle.properties release.properties publish.sh sync-github.sh github-auth.sh setup-github-token.sh setup-github-app.sh sync-lanzou.py setup-lanzou.sh proguard-rules.pro; do
  if [ -f "$f" ]; then cp "$f" "$SYNC_REPO/"; fi
done
mkdir -p "$SYNC_REPO/app/src/main/java/com/watchclash/app" "$SYNC_REPO/app/src/main/res" "$SYNC_REPO/report-relay" "$SYNC_REPO/core" "$SYNC_REPO/geodata"
cp app/build.gradle.kts "$SYNC_REPO/app/build.gradle.kts"
cp app/src/main/AndroidManifest.xml "$SYNC_REPO/app/src/main/"
cp app/src/main/java/com/watchclash/app/*.kt "$SYNC_REPO/app/src/main/java/com/watchclash/app/"
cp -r app/src/main/res/layout app/src/main/res/values app/src/main/res/xml app/src/main/res/drawable app/src/main/res/drawable-nodpi app/src/main/res/mipmap-anydpi-v26 "$SYNC_REPO/app/src/main/res/" 2>/dev/null || true
cp report-relay/server.py "$SYNC_REPO/report-relay/" 2>/dev/null || true
# 签名配置脱敏：明文密码改为从 gradle.properties 读取
python3 - "$SYNC_REPO/app/build.gradle.kts" <<'PY'
import sys, re
p = sys.argv[1]
s = open(p, encoding="utf-8").read()
s = re.sub(r'storePassword\s*=\s*"[^"]*"', 'storePassword = (findProperty("WC_STORE_PASSWORD") as String?) ?: "changeit"', s)
s = re.sub(r'keyAlias\s*=\s*"[^"]*"', 'keyAlias = (findProperty("WC_KEY_ALIAS") as String?) ?: "watchclash"', s)
s = re.sub(r'keyPassword\s*=\s*"[^"]*"', 'keyPassword = (findProperty("WC_KEY_PASSWORD") as String?) ?: "changeit"', s)
open(p,"w",encoding="utf-8").write(s)
PY
mv "$SYNC_REPO/app/build.gradle.kts" "$SYNC_REPO/app_build.gradle.kts"
cat > "$SYNC_REPO/core/README.md" <<'EOF'
# mihomo 内核占位目录
内核二进制未随源码发布。mihomo v1.19.34 对应 arm64-v8a / armeabi-v7a，请放入 app/src/main/jniLibs/{abi}/libmihomo.so。现成 APK 请见根目录 README 的下载链接。
EOF
cat > "$SYNC_REPO/geodata/README.md" <<'EOF'
# GeoIP / GeoSite 数据占位目录
geoip.dat / geoip.metadb / geosite.dat 未随源码发布，请放入 app/src/main/assets/geodata/。现成 APK 已内置。
EOF
# 静态文档（README / .gitignore）模板
SRC_DOC="/root/.watchclash-github-docs"
[ -f "$SRC_DOC/README.md" ] && cp "$SRC_DOC/README.md" "$SYNC_REPO/" || true
[ -f "$SRC_DOC/.gitignore" ] && cp "$SRC_DOC/.gitignore" "$SYNC_REPO/" || true
# 蓝奏云下载入口（有链接时注入 README，随版本自动更新）
if [ -n "$LANZOU_URL" ] && [ -f "$SYNC_REPO/README.md" ]; then
  python3 - "$SYNC_REPO/README.md" "$LANZOU_URL" <<'PYIN'
import sys, re
path, url = sys.argv[1], sys.argv[2]
s = open(path, encoding="utf-8").read()
line = "- 蓝奏云（全部版本合集）：" + url + "（打开后请输入提取码，需使用 http）"
if "蓝奏云" in s:
    s = re.sub(r"^- 蓝奏云.*$", line, s, flags=re.M)
else:
    s = s.replace("- GitHub Releases：", line + "\n- GitHub Releases：", 1)
open(path, "w", encoding="utf-8").write(s)
PYIN
fi

echo "==> [GitHub] 推送源码到 main"
cd "$SYNC_REPO"
git init -q
git config user.name "nim661585-bit"
git config user.email "h38264367@gmail.com"
git remote remove origin 2>/dev/null || true
git remote add origin "https://oauth2:${PAT}@github.com/$OWNER/$GH_REPO.git"
git add -A
git commit -q -m "WatchClash $TAG sync" || echo "  无变更，跳过提交"
git branch -M main
GIT_TERMINAL_PROMPT=0 git push -q -u origin main --force
echo "  源码已推送 (main)"

echo "==> [GitHub] 创建/确认 Release $TAG"
# GitHub API 偶发 502/503，带重试查询
get_release() {
  local attempt c
  for attempt in 1 2 3 4; do
    c=$(curl -s -o /tmp/wc_rel.json -w "%{http_code}" -H "$AUTH" "$API/repos/$OWNER/$GH_REPO/releases/tags/$TAG") || c="000"
    if [ "$c" = "200" ] || [ "$c" = "404" ]; then echo "$c"; return 0; fi
    echo "  Release 查询 HTTP $c，第 $attempt 次重试..." >&2
    sleep 3
  done
  echo "$c"; return 1
}
# 统一生成 Release 说明（含蓝奏云链接），创建与复用都会刷新
notes=$(grep -E '^notes=' "$ROOT/release.properties" | cut -d= -f2-)
python3 - "$notes" "$TAG" "$LANZOU_URL" <<'PY' > /tmp/wc_rel_body.json
import sys, json
notes, tag, lanzou_url = sys.argv[1], sys.argv[2], sys.argv[3]
lanzou_line = ("蓝奏云（全部版本合集）：" + lanzou_url + "（打开后请输入提取码，需使用 http 打开）\n\n") if lanzou_url else ""
body = {"tag_name": tag, "name": "WatchClash " + tag,
        "body": (notes + "\n\n" + lanzou_line +
                 "基于 mihomo v1.19.34 的 Android 手表/手机 VPN 客户端，32/64 位通用包。\n\n"
                 "节点测速仅供参考，能否使用请以实际连接为准。\n\n源码与编译说明见仓库 README。"),
        "draft": False, "prerelease": False}
print(json.dumps(body, ensure_ascii=False))
PY
code=$(get_release) || { echo "  错误: 无法查询 Release（HTTP $code），退出"; exit 1; }
if [ "$code" = "200" ]; then
  echo "  Release 已存在，复用并刷新说明"
  REL_ID=$(python3 -c 'import json;print(json.load(open("/tmp/wc_rel.json"))["id"])')
  curl -s -o /dev/null -w "  更新说明 HTTP %{http_code}\n" -X PATCH -H "$AUTH" -H "Content-Type: application/json" \
    "$API/repos/$OWNER/$GH_REPO/releases/$REL_ID" \
    -d "$(python3 -c 'import json;print(json.dumps({"body":json.load(open("/tmp/wc_rel_body.json"))["body"]},ensure_ascii=False))')"
else
  curl -s -o /tmp/wc_rel.json -w "  创建 Release HTTP %{http_code}\n" -X POST -H "$AUTH" -H "Content-Type: application/json" \
    "$API/repos/$OWNER/$GH_REPO/releases" --data-binary @/tmp/wc_rel_body.json
  if ! python3 -c 'import json,sys;d=json.load(open("/tmp/wc_rel.json"));sys.exit(0 if d.get("upload_url") else 1)'; then
    # 422 常见于并发/已存在，重新查询一次
    sleep 2
    code=$(get_release) || true
    if [ "$code" != "200" ]; then
      echo "  创建 Release 失败: $(python3 -c 'import json;print(json.load(open("/tmp/wc_rel.json")).get("message","未知"))' 2>/dev/null)"
      exit 1
    fi
    echo "  Release 已存在，复用"
  fi
fi
UPLOAD_URL=$(python3 -c 'import json;d=json.load(open("/tmp/wc_rel.json"));print(d["upload_url"].split("{")[0] if d.get("upload_url") else "")')
[ -n "$UPLOAD_URL" ] || { echo "  错误: 未获取到 Release upload_url"; exit 1; }

echo "==> [GitHub] 上传 APK（$(du -sh "$APK" | cut -f1)）"
FNAME=$(basename "$APK")
delete_asset_if_exists() {
  local aid
  aid=$(curl -s -H "$AUTH" "$API/repos/$OWNER/$GH_REPO/releases/tags/$TAG" \
    | python3 -c "import sys,json;a=json.load(sys.stdin).get('assets',[]);print(next((x['id'] for x in a if x['name']=='$FNAME'),''))" 2>/dev/null || true)
  if [ -n "$aid" ]; then
    curl -s -o /dev/null -X DELETE -H "$AUTH" "$API/repos/$OWNER/$GH_REPO/releases/assets/$aid" || true
  fi
}
delete_asset_if_exists
uploaded=0
for attempt in 1 2 3; do
  upcode=$(curl -s -o /tmp/wc_upload.json -w "%{http_code}" -X POST -H "$AUTH" -H "Content-Type: application/octet-stream" \
    --data-binary @"$APK" "${UPLOAD_URL}?name=$FNAME") || upcode="000"
  echo "  上传 HTTP $upcode"
  if grep -q '"browser_download_url"' /tmp/wc_upload.json; then uploaded=1; break; fi
  if [ "$upcode" = "000" ] || [ "$upcode" -ge 500 ] 2>/dev/null; then
    echo "  上传遇瞬时错误，第 $attempt 次重试..."; sleep 5; delete_asset_if_exists
  elif [ "$upcode" = "422" ]; then
    delete_asset_if_exists; sleep 2
  else
    break
  fi
done
if [ "$uploaded" = "1" ]; then
  DL_URL=$(python3 -c 'import json;print(json.load(open("/tmp/wc_upload.json"))["browser_download_url"])')
  echo "  APK 直链: $DL_URL"
else
  echo "  APK 上传失败: $(python3 -c 'import json;print(json.load(open("/tmp/wc_upload.json")).get("message","未知"))' 2>/dev/null)"
  exit 1
fi
echo "==> [GitHub] 同步完成 $TAG"
