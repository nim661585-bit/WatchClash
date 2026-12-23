#!/usr/bin/env bash
# WatchClash 一键发布脚本
# 用法：只改 release.properties 的版本号/说明，然后运行  ./publish.sh
# 流程：构建 → 复制 APK → 生成 version.json → 生成下载页 → 公网验证
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
DL="/workspace/download"
PROPS="$ROOT/release.properties"
BASE_URL="https://aeeee7c87813854d1.app.workbuddy.host"
SHARE="SLH2TS5GWT"

echo "==> 读取 release.properties"
VERSION_NAME=$(grep -E '^versionName=' "$PROPS" | cut -d= -f2-)
VERSION_CODE=$(grep -E '^versionCode=' "$PROPS" | cut -d= -f2-)
if [ -z "$VERSION_NAME" ] || [ -z "$VERSION_CODE" ]; then
  echo "错误: release.properties 缺少 versionName/versionCode"; exit 1
fi
echo "    版本: $VERSION_NAME (code=$VERSION_CODE)"

echo "==> 构建 APK"
cd "$ROOT"
gradle assembleRelease --offline -q

APK_SRC="$ROOT/app/build/outputs/apk/release/app-release.apk"
APK_NAME="WatchClash_v${VERSION_NAME}_Universal.apk"
cp "$APK_SRC" "$DL/$APK_NAME"
echo "    APK -> $DL/$APK_NAME ($(stat -c%s "$DL/$APK_NAME") 字节)"

# 打包鸿蒙原生工程源码。注意：托管站屏蔽 .zip/.tar 等压缩后缀（返回 403），
# 故额外以 .bin 后缀发布（内容仍是 zip），下载后改名为 .zip 即可解压。
HARMONY_SRC="$ROOT/../harmony-watchclash"
if [ -d "$HARMONY_SRC" ]; then
  ( cd "$(dirname "$HARMONY_SRC")" && rm -f "$DL/WatchClash_HarmonyOS_NEXT_src.zip" && zip -r -q "$DL/WatchClash_HarmonyOS_NEXT_src.zip" harmony-watchclash )
  cp "$DL/WatchClash_HarmonyOS_NEXT_src.zip" "$DL/WatchClash_HarmonyOS_NEXT_src.bin"
  echo "    鸿蒙源码 -> $DL/WatchClash_HarmonyOS_NEXT_src.bin ($(stat -c%s "$DL/WatchClash_HarmonyOS_NEXT_src.bin") 字节)"
fi

# 已编译的鸿蒙 HAP（含 mihomo 内核，未签名）：基于开源 ArkClash 构建，若存在则一并发布，用户自行签名后安装
HARMONY_HAP="$ROOT/../arkclash-ref/dist/ArkClash-0.7.2-debug-unsigned.hap"
if [ -f "$HARMONY_HAP" ]; then
  cp "$HARMONY_HAP" "$DL/WatchClash_HarmonyOS_mihomo_unsigned.hap"
  echo "    鸿蒙 HAP -> $DL/WatchClash_HarmonyOS_mihomo_unsigned.hap ($(stat -c%s "$DL/WatchClash_HarmonyOS_mihomo_unsigned.hap") 字节)"
fi

# 打包 iOS 原生工程源码（同样以 .bin 后缀发布）
IOS_SRC="$ROOT/../ios-watchclash"
if [ -d "$IOS_SRC" ]; then
  ( cd "$(dirname "$IOS_SRC")" && rm -f "$DL/WatchClash_iOS_src.zip" && zip -r -q "$DL/WatchClash_iOS_src.zip" ios-watchclash )
  cp "$DL/WatchClash_iOS_src.zip" "$DL/WatchClash_iOS_src.bin"
  echo "    iOS 源码 -> $DL/WatchClash_iOS_src.bin ($(stat -c%s "$DL/WatchClash_iOS_src.bin") 字节)"
fi

echo "==> 上传 APK 到蓝奏云"
LANZOU_URL=""
LANZOU_PWD=""
LANZOU_URL_FILE="/root/.config/watchclash/lanzou_url.txt"
LANZOU_COOKIE="/root/.config/watchclash/lanzou_cookie.json"
if [ -f "$LANZOU_COOKIE" ] && [ -f "$ROOT/sync-lanzou.py" ]; then
  if LANZOU_OUT=$(python3 "$ROOT/sync-lanzou.py" "$DL/$APK_NAME" 2>&1); then
    LANZOU_URL=$(printf '%s' "$LANZOU_OUT" | python3 -c 'import sys,json;print(json.load(sys.stdin).get("url",""))' 2>/dev/null || true)
    LANZOU_PWD=$(printf '%s' "$LANZOU_OUT" | python3 -c 'import sys,json;print(json.load(sys.stdin).get("pwd",""))' 2>/dev/null || true)
    echo "    蓝奏云文件夹上传成功: $LANZOU_URL"
  else
    echo "    警告: 蓝奏云上传失败（不影响其它发布）: $(echo "$LANZOU_OUT" | tail -1)"
  fi
else
  echo "    未配置蓝奏云 Cookie，跳过上传（运行 setup-lanzou.sh 后即可自动上传）"
fi

echo "==> 生成 version.json 与下载页"
python3 - "$PROPS" "$DL" "$VERSION_NAME" "$VERSION_CODE" "$BASE_URL" "$SHARE" "$APK_NAME" "$LANZOU_URL" "$LANZOU_PWD" <<'PY'
import sys, json
props_file, dl, ver_name, ver_code, base, share, apk_name, lanzou_url, lanzou_pwd = sys.argv[1:10]

# 读取配置（key=value，忽略注释）
cfg = {}
for line in open(props_file, encoding="utf-8"):
    line = line.strip()
    if not line or line.startswith("#") or "=" not in line:
        continue
    k, v = line.split("=", 1)
    cfg[k.strip()] = v.strip()

download_url = f"{base}/{apk_name}?sharecode={share}"
home_url = f"{base}/index.html?sharecode={share}"
notes = cfg.get("notes", f"v{ver_name} 更新")
notes_json = notes.replace("\\", "\\\\").replace('"', '\\"').replace("\n", "\\n")
lanzou_json = lanzou_url.replace("\\", "\\\\").replace('"', '\\"')
lanzou_pwd_json = lanzou_pwd.replace("\\", "\\\\").replace('"', '\\"')
import re as _re
_alt_urls = []
if lanzou_url:
    for _h in ('pan.iyiy7.com', 'www.iyiy7.com', 'wwx.iyiy7.com'):
        _alt_urls.append(_re.sub(r'://[^/]+/', '://' + _h + '/', lanzou_url, count=1))
lanzou_tip = (
    '蓝奏云文件夹收录全部历史版本，打开后请输入提取码 <b>' + lanzou_pwd + '</b> 查看；'
    '请用<b>系统浏览器</b>打开 http 链接（不要 https，不要用微信内置浏览器）。<br>'
    '若提示找不到网页，可换备用域名：' +
    ' · '.join('<a href="' + u + '" target="_blank" rel="noopener">' + u.split('/')[2] + '</a>' for u in _alt_urls) +
    '（也可切换流量/WiFi 或把 DNS 改为 114.114.114.114）'
) if lanzou_url else ''
lanzou_btn = ('<a class="gh" href="' + lanzou_url + '" target="_blank" rel="noopener">'
              '蓝奏云下载（全部版本）</a>'
              '<div class="tip" style="margin-top:8px">' + lanzou_tip + '</div>') if lanzou_url else ''

version_json = """{
  "versionCode": %s,
  "versionName": "%s",
  "downloadUrl": "%s",
  "homeUrl": "%s",
  "lanzouUrl": "%s",
  "lanzouPwd": "%s",
  "notes": "%s"
}
""" % (ver_code, ver_name, download_url, home_url, lanzou_json, lanzou_pwd_json, notes_json)
open(f"{dl}/version.json", "w", encoding="utf-8").write(version_json)

highlight = cfg.get("highlight", "")
changelog = cfg.get("changelog", "")
items = [x.strip() for x in changelog.split("|") if x.strip()]
changelog_html = "<br>".join(f"{i+1}. {x}" for i, x in enumerate(items))

html = """<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>WatchClash 下载</title>
<style>
  * { margin: 0; padding: 0; box-sizing: border-box; }
  body {
    font-family: -apple-system, "PingFang SC", "Microsoft YaHei", sans-serif;
    background: #0f1115; color: #e6e8eb; min-height: 100vh;
    display: flex; align-items: center; justify-content: center; padding: 24px;
  }
  .card {
    background: #1a1d24; border: 1px solid #2a2e38; border-radius: 16px;
    padding: 36px 32px; max-width: 440px; width: 100%; text-align: center;
    box-shadow: 0 12px 40px rgba(0,0,0,.4);
  }
  .logo {
    width: 64px; height: 64px; border-radius: 14px;
    background: linear-gradient(135deg, #4f8cff, #7b5cff);
    display: flex; align-items: center; justify-content: center;
    font-size: 30px; font-weight: 700; color: #fff; margin: 0 auto 20px;
  }
  h1 { font-size: 22px; margin-bottom: 6px; }
  .ver { color: #9aa3b2; font-size: 14px; margin-bottom: 24px; }
  .meta {
    text-align: left; background: #14161c; border-radius: 10px;
    padding: 14px 16px; font-size: 13px; color: #b7bec9;
    margin-bottom: 24px; line-height: 1.9;
  }
  .meta b { color: #e6e8eb; }
  a.dl {
    display: block; background: linear-gradient(135deg, #4f8cff, #7b5cff);
    color: #fff; text-decoration: none; font-size: 17px; font-weight: 600;
    padding: 15px 0; border-radius: 12px; margin-bottom: 14px;
  }
  a.dl:active { opacity: .85; }
  .tip { font-size: 12px; color: #7d8590; line-height: 1.7; }
  .block { text-align: left; background: #14161c; border-radius: 10px; padding: 14px 16px; font-size: 13px; color: #b7bec9; margin-top: 18px; line-height: 1.9; }
  .block b { color: #e6e8eb; }
  .ok { color: #57c98a; }
  .no { color: #e07676; }
  a.alt {
    display: block; background: #14161c; border: 1px solid #2a4a6a;
    color: #7fb2ff; text-decoration: none; font-size: 14px; font-weight: 600;
    padding: 12px 0; border-radius: 12px; margin-top: 12px;
  }
  a.alt:active { opacity: .85; }
  a.gh {
    display: block; background: #14161c; border: 1px solid #30363d;
    color: #e6e8eb; text-decoration: none; font-size: 14px; font-weight: 600;
    padding: 12px 0; border-radius: 12px; margin-top: 12px;
  }
  a.gh:active { opacity: .85; }
  .stats-head { display: flex; align-items: center; justify-content: space-between; font-size: 12px; color: #9aa3b2; margin-bottom: 8px; }
  .stats-head .live-dot { color: #57c98a; font-weight: 600; }
  .stats { display: grid; grid-template-columns: repeat(3, 1fr); gap: 6px; margin-bottom: 8px; }
  .stat { background: #14161c; border-radius: 10px; padding: 10px 3px; border: 1px solid transparent; transition: border-color .3s; }
  .stat.hot { border-color: #2f6b4f; background: #12201a; }
  .stat.pulse { border-color: #57c98a; }
  .stat .num { display: block; font-size: 18px; font-weight: 700; color: #7fb2ff; font-variant-numeric: tabular-nums; }
  .stat.hot .num { color: #57c98a; }
  .stat .lbl { display: block; font-size: 10px; color: #7d8590; margin-top: 3px; }
  .stat-detail { font-size: 11px; color: #5b6370; margin-bottom: 20px; line-height: 1.7; text-align: left; }
  .stat-detail .live { color: #57c98a; }
</style>
</head>
<body>
  <div class="card">
    <div class="logo">W</div>
    <h1>WatchClash</h1>
    <div class="ver">v__VER__ · 32/64 位通用包</div>
    <div class="stats-head">
      <span>📊 实时下载量统计</span>
      <span class="live-dot">● 每 3 秒自动刷新</span>
    </div>
    <div class="stats">
      <div class="stat hot" id="cardToday"><span class="num" id="statToday">--</span><span class="lbl">今日下载</span></div>
      <div class="stat"><span class="num" id="statTotal">--</span><span class="lbl">累计下载</span></div>
      <div class="stat"><span class="num" id="statPv">--</span><span class="lbl">页面访问</span></div>
      <div class="stat"><span class="num" id="statApk">--</span><span class="lbl">安卓 APK</span></div>
      <div class="stat"><span class="num" id="statHap">--</span><span class="lbl">鸿蒙 HAP</span></div>
      <div class="stat"><span class="num" id="statClient">--</span><span class="lbl">App内更新</span></div>
    </div>
    <div class="stat-detail" id="statDetail"><span class="live">● 实时</span> 统计加载中…</div>
    <div class="meta">
      <b>架构</b>：arm64-v8a + armeabi-v7a（自动匹配设备）<br>
      <b>内核</b>：mihomo v1.19.34（两套对应架构内核）<br>
      <b>协议</b>：SS/SSR/VMess/VLESS/Trojan/Hysteria/Hysteria2/TUIC/SSH/Snell/Naive/WireGuard<br>
      <b>内置</b>：GeoIP/GeoSite 数据库（离线可用）<br>
      <b>功能</b>：节点选择 · 节点测速 · 全局/规则/直连 · 一键更新节点 · 删除配置 · 导出日志 · 检测更新 · 官网入口 · 剩余流量显示<br>
      <b>本次更新</b>：__HIGHLIGHT__<br>
      <b>大小</b>：约 57 MB（含两套内核）<br>
      <b>适配</b>：OPPO Watch X2 Mini 等 Android 手表 / 手机
    </div>
    <a class="dl" href="__DOWNLOAD__" download>下载安卓版 APK</a>
    <div class="tip">点击上方按钮下载安装包。<br>若浏览器提示风险，请选择「仍要下载 / 保留」。</div>
    __LANZOU_BTN__

    <a class="gh" href="__GITHUB__" target="_blank" rel="noopener">在 GitHub 查看源码</a>
    <div class="tip" style="margin-top:8px">
      GitHub 仓库：github.com/nim661585-bit/WatchClash<br>
      这里仅存放源码；历次版本安装包请使用上方蓝奏云下载入口。
    </div>

    <div class="block">
      <b>📱 设备兼容自查（下载前先看）</b><br>
      <span class="ok">✅ 可直接装安卓 APK</span>：安卓手机/平板（Android 5.0+）、OPPO Watch 等安卓/Wear OS 手表、老鸿蒙 HarmonyOS 2/3/4<br>
      <span class="no">❌ 无法装安卓 APK</span>：纯血鸿蒙 HarmonyOS NEXT / 5 / 6、Apple Watch、三星 Tizen 老表、RTOS 手环<br>
      <span style="color:#9aa3b2">纯血鸿蒙用户请看下方「鸿蒙原生版」，那是另一套工程，不能装 APK。</span>
    </div>

    <a class="alt" href="__HARMONY_HAP__" download>下载鸿蒙安装包（HAP，含内核，未签名）</a>
    <div class="tip" style="margin-top:8px">
      这是已编译的 <b>HarmonyOS NEXT 安装包 .hap</b>（未签名），<b>已内置 mihomo v1.19.34 内核</b>、VPN 隧道、完整界面与离线 GeoIP/GeoSite 数据。<br>
      安装前需先自行签名：用 DevEco Studio 或 hap-sign-tool 注入你的证书后再装到设备。<br>
      <span class="no">注意：VPN 权限为受限能力，安装后需在设备上授权 VPN；未在本环境真机验证，实际代理效果以真机为准。</span>
    </div>

    <a class="alt" href="__HARMONY_SRC__" download>下载鸿蒙原生版工程源码（HarmonyOS NEXT）</a>
    <div class="tip" style="margin-top:8px">
      鸿蒙原生版是 <b>ArkTS 工程源码</b>（压缩包）。托管站限制压缩后缀，文件名为 <b>.bin</b>：<br>
      下载后把后缀 <b>.bin 改为 .zip</b> 再解压即可。<br>
      需用 DevEco Studio 编译签名为 .hap 后安装，不是现成安装包；<br>
      内核与 VPN 通道需开发者接手完成（详见包内 README）。
    </div>

    <a class="alt" href="__IOS_SRC__" download>下载苹果版工程源码（iPhone/iPad）</a>
    <div class="tip" style="margin-top:8px">
      苹果版是 <b>Swift 工程源码</b>（压缩包，同样为 .bin 后缀，改为 .zip 解压）。<br>
      需在 Mac 上用 Xcode 编译签名为 .ipa；<br>
      <span class="no">Apple Watch 无法独立运行 VPN，本版仅支持 iPhone/iPad。</span><br>
      VPN 权限为受限能力，内核与隧道需开发者接手（详见包内 README）。
    </div>

    <div class="block" style="margin-bottom:0">
      <b>v__VER__ 更新说明</b><br>
      __CHANGELOG__
    </div>
  </div>
<script>
(function () {
  var search = window.location.search || '';
  function set(id, v) { var el = document.getElementById(id); if (el) el.textContent = v; }
  function fmt(n) { n = Number(n) || 0; return n >= 10000 ? (n / 10000).toFixed(1) + '万' : String(n); }
  var lastTotal = -1;
  function refresh() {
    fetch('/stats' + search, { cache: 'no-store' })
      .then(function (r) { return r.json(); })
      .then(function (d) {
        if (!d || !d.ok) return;
        var today = Number(d.today_downloads) || 0;
        var total = Number(d.total_downloads) || 0;
        set('statToday', fmt(today));
        set('statTotal', fmt(total));
        set('statPv', fmt(d.page_views));
        set('statClient', fmt(d.client_downloads));
        var files = d.files || {};
        var apk = 0, hap = 0;
        Object.keys(files).forEach(function (k) {
          if (k.indexOf('.apk') >= 0) apk += files[k];
          else if (k.indexOf('.hap') >= 0) hap += files[k];
        });
        set('statApk', fmt(apk));
        set('statHap', fmt(hap));
        var card = document.getElementById('cardToday');
        if (card && lastTotal >= 0 && total > lastTotal) {
          card.classList.add('pulse');
          setTimeout(function () { card.classList.remove('pulse'); }, 1200);
        }
        lastTotal = total;
        var detail = document.getElementById('statDetail');
        if (detail) {
          var t = new Date(d.updated_at * 1000);
          var hh = ('0' + t.getHours()).slice(-2);
          var mm = ('0' + t.getMinutes()).slice(-2);
          var ss = ('0' + t.getSeconds()).slice(-2);
          detail.innerHTML = '<span class="live">● 实时</span> 更新于 ' + hh + ':' + mm + ':' + ss + ' · 今日下载 ' + today + ' 次 · 累计 ' + total + ' 次';
        }
      })
      .catch(function () {});
  }
  refresh();
  setInterval(refresh, 3000);
})();
</script>
</body>
</html>
"""
html = (html.replace("__VER__", ver_name)
            .replace("__HIGHLIGHT__", highlight)
            .replace("__DOWNLOAD__", download_url)
            .replace("__GITHUB__", "https://github.com/nim661585-bit/WatchClash")
            .replace("__LANZOU_BTN__", lanzou_btn)
            .replace("__HARMONY_HAP__", f"{base}/WatchClash_HarmonyOS_mihomo_unsigned.hap?sharecode={share}")
            .replace("__HARMONY_SRC__", f"{base}/WatchClash_HarmonyOS_NEXT_src.bin?sharecode={share}")
            .replace("__IOS_SRC__", f"{base}/WatchClash_iOS_src.bin?sharecode={share}")
            .replace("__CHANGELOG__", changelog_html))
open(f"{dl}/index.html", "w", encoding="utf-8").write(html)
print("    version.json + index.html 已生成")
PY

echo "==> 公网验证"
for f in index.html version.json "$APK_NAME"; do
  CODE=$(curl -s -o /dev/null -w "%{http_code}" "$BASE_URL/$f?sharecode=$SHARE")
  echo "    $f -> HTTP $CODE"
  [ "$CODE" = "200" ] || { echo "错误: $f 不可访问"; exit 1; }
done

echo "==> 同步到 GitHub"
if [ -f "$ROOT/sync-github.sh" ]; then
  bash "$ROOT/sync-github.sh" || echo "警告: GitHub 同步失败，但下载站发布已完成"
fi

echo "==> 发布完成: v$VERSION_NAME"
echo "    下载页: $BASE_URL/index.html?sharecode=$SHARE"
