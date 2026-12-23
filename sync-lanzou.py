#!/usr/bin/env python3
"""WatchClash 蓝奏云自动上传与链接同步。

所有安装包统一收纳到蓝奏云文件夹「小猫手表版历史版本」，对外只暴露该文件夹的
分享链接（包含全部历史版本与后续新版本），并写入 lanzou_url.txt 供其它脚本读取。

用法：
  python3 sync-lanzou.py --check                    # 仅验证 cookie 登录
  python3 sync-lanzou.py --folder                   # 仅创建/读取文件夹分享链接
  python3 sync-lanzou.py --import-history <dir>     # 把目录下所有历史 APK 补传进文件夹（跳过已存在）
  python3 sync-lanzou.py <apk_path>                 # 上传单个 APK 到文件夹（同版本覆盖，保留其它版本）

stdout 输出一行 JSON：{"url": 文件夹分享链接, "pwd": 提取码, "folderId": 文件夹ID,
                        "fid": 文件ID, "name": 云端文件名}
"""
import json
import os
import re
import sys

CFG_DIR = os.environ.get("WATCHCLASH_CFG_DIR", "/root/.config/watchclash")
COOKIE_FILE = os.path.join(CFG_DIR, "lanzou_cookie.json")
ACCOUNT_FILE = os.path.join(CFG_DIR, "lanzou_account.json")
URL_FILE = os.path.join(CFG_DIR, "lanzou_url.txt")
FOLDER_FILE = os.path.join(CFG_DIR, "lanzou_folder.json")

# 蓝奏云中显示的文件夹名与安装包名前缀（可直接改这里）
FOLDER_NAME = "小猫手表版历史版本"
FOLDER_DESC = "WatchClash 各版本安装包合集（持续更新）"
CLOUD_PREFIX = "小猫手表版"


def load_cookie():
    if not os.path.isfile(COOKIE_FILE):
        return None
    try:
        with open(COOKIE_FILE, encoding="utf-8") as f:
            d = json.load(f)
        if d.get("ylogin") and d.get("phpdisk_info"):
            return d
    except Exception:
        pass
    return None


def load_account():
    if not os.path.isfile(ACCOUNT_FILE):
        return None
    try:
        with open(ACCOUNT_FILE, encoding="utf-8") as f:
            d = json.load(f)
        if d.get("username") and d.get("passwd"):
            return d
    except Exception:
        pass
    return None


def login(lz):
    # 优先用 Cookie 登录（稳定）；没有 Cookie 时尝试账号密码登录（部分账号可用）
    cookie = load_cookie()
    if cookie:
        code = lz.login_by_cookie(cookie)
        if code == lz.SUCCESS:
            return True
        print(f"提示: Cookie 登录失败（code={code}），尝试账号密码…", file=sys.stderr)

    account = load_account()
    if account:
        code = lz.login(account["username"], account["passwd"])
        if code == lz.SUCCESS:
            # 把账号密码登录得到的 Cookie 持久化，后续优先用 Cookie
            got = lz.get_cookie()
            ylogin = got.get("ylogin", "")
            phpdisk = got.get("phpdisk_info", "")
            if ylogin and phpdisk:
                os.makedirs(CFG_DIR, exist_ok=True)
                with open(COOKIE_FILE, "w", encoding="utf-8") as f:
                    json.dump({"ylogin": ylogin, "phpdisk_info": phpdisk}, f)
                os.chmod(COOKIE_FILE, 0o600)
            return True
        print(f"错误: 账号密码登录失败（code={code}），该账号可能需改用 Cookie 登录", file=sys.stderr)
        return False

    if not cookie:
        print("错误: 未配置蓝奏云登录凭据，请先运行 setup-lanzou.sh", file=sys.stderr)
    return False


def cloud_name_for(apk):
    """根据本地 APK 文件名生成云端文件名，例如 小猫手表版_v1.33.11.apk。"""
    base = os.path.basename(apk)
    m = re.match(r"WatchClash_v(.+?)(?:_(?:Universal|armeabi-v7a|arm64-v8a))?\.apk$", base)
    if m:
        return f"{CLOUD_PREFIX}_v{m.group(1)}.apk"
    return f"{CLOUD_PREFIX}.apk"


def save_folder(folder_id, url, pwd):
    os.makedirs(CFG_DIR, exist_ok=True)
    with open(FOLDER_FILE, "w", encoding="utf-8") as f:
        json.dump({"id": folder_id, "url": url, "pwd": pwd, "name": FOLDER_NAME}, f,
                  ensure_ascii=False)
    os.chmod(FOLDER_FILE, 0o600)
    # lanzou_url.txt 统一保存文件夹分享链接，供 publish.sh / sync-github.sh 复用
    with open(URL_FILE, "w", encoding="utf-8") as f:
        f.write(url)
    os.chmod(URL_FILE, 0o600)


def folder_url_of(share_url, pwd):
    return share_url + ("?pwd=" + pwd if pwd else "")


def ensure_folder(lz):
    """确保蓝奏云历史版本文件夹存在，返回 (folder_id, full_url, pwd)。"""
    folder_id = None
    if os.path.isfile(FOLDER_FILE):
        try:
            folder_id = int(json.load(open(FOLDER_FILE, encoding="utf-8"))["id"])
        except Exception:
            folder_id = None

    # 校验已记录的文件夹是否仍然可用；失效则重新查找/创建
    if folder_id:
        share = lz.get_share_info(folder_id, is_file=False)
        if share.code == lz.SUCCESS and share.url:
            url = folder_url_of(share.url, share.pwd or "")
            save_folder(folder_id, url, share.pwd or "")
            return folder_id, url, share.pwd or ""
        folder_id = None

    # 按名称查找已有文件夹
    for d in lz.get_dir_list(-1):
        if d.name == FOLDER_NAME:
            folder_id = int(d.id)
            break
    if not folder_id:
        folder_id = int(lz.mkdir(-1, FOLDER_NAME, FOLDER_DESC))
    share = lz.get_share_info(folder_id, is_file=False)
    if share.code != lz.SUCCESS or not share.url:
        print(f"错误: 获取文件夹分享链接失败（code={share.code}）", file=sys.stderr)
        sys.exit(1)
    pwd = share.pwd or ""
    url = folder_url_of(share.url, pwd)
    save_folder(folder_id, url, pwd)
    return folder_id, url, pwd


def upload_one(lz, apk, folder_id):
    """上传单个 APK 到文件夹，返回 (fid, cloud_name)。同版本旧文件会被替换。"""
    import shutil
    import tempfile
    cloud_name = cloud_name_for(apk)
    tmpdir = tempfile.mkdtemp(prefix="wc_lanzou_")
    upload_copy = os.path.join(tmpdir, cloud_name)
    shutil.copyfile(apk, upload_copy)

    fid_holder = {}

    def uploaded_handler(fid, is_file):
        if is_file:
            fid_holder["fid"] = int(fid)

    try:
        code = lz.upload_file(upload_copy, folder_id=folder_id, uploaded_handler=uploaded_handler)
    finally:
        shutil.rmtree(tmpdir, ignore_errors=True)
    if code != lz.SUCCESS:
        print(f"错误: 上传失败（code={code}） {cloud_name}", file=sys.stderr)
        sys.exit(1)

    fid = fid_holder.get("fid")
    if not fid:
        files = lz.get_file_list(folder_id)
        item = files.find_by_name(cloud_name)
        if item:
            fid = int(item.id)
    if not fid:
        print(f"错误: 上传成功但未取到文件 ID（{cloud_name}）", file=sys.stderr)
        sys.exit(1)

    # 仅清理同版本旧文件（保留其它历史版本）
    try:
        for item in lz.get_file_list(folder_id):
            nm = getattr(item, "name", "") or ""
            if int(item.id) != fid and nm == cloud_name:
                lz.delete(int(item.id), is_file=True)
    except Exception:
        pass

    return fid, cloud_name


def main():
    from lanzou.api import LanZouCloud

    args = sys.argv[1:]
    lz = LanZouCloud()
    if not args or args[0] == "--check":
        if login(lz):
            print("蓝奏云登录成功")
            sys.exit(0)
        sys.exit(1)
    if not login(lz):
        sys.exit(1)

    if args[0] == "--folder":
        fid, url, pwd = ensure_folder(lz)
        print(json.dumps({"folderId": fid, "url": url, "pwd": pwd}, ensure_ascii=False))
        return

    if args[0] == "--import-history":
        if len(args) < 2 or not os.path.isdir(args[1]):
            print("错误: 目录不存在", file=sys.stderr)
            sys.exit(1)
        folder_id, url, pwd = ensure_folder(lz)
        existing = {getattr(x, "name", "") for x in lz.get_file_list(folder_id)}
        apks = sorted(
            (os.path.join(args[1], f) for f in os.listdir(args[1])
             if re.match(r"WatchClash_v.+\.apk$", f)),
            key=lambda p: [int(x) if x.isdigit() else x for x in re.split(r"[._]", os.path.basename(p))],
        )
        uploaded = 0
        skipped = 0
        for apk in apks:
            cname = cloud_name_for(apk)
            if cname in existing:
                skipped += 1
                print(f"  跳过已存在: {cname}", flush=True)
                continue
            print(f"  上传中: {cname} ({os.path.getsize(apk) / 1048576:.1f} MB)", flush=True)
            fid, name = upload_one(lz, apk, folder_id)
            existing.add(name)
            uploaded += 1
            print(f"    完成 fid={fid}", flush=True)
        print(json.dumps({"folderId": folder_id, "url": url, "pwd": pwd,
                          "uploaded": uploaded, "skipped": skipped}, ensure_ascii=False))
        return

    apk = args[0]
    if not os.path.isfile(apk):
        print(f"错误: 文件不存在 {apk}", file=sys.stderr)
        sys.exit(1)
    folder_id, url, pwd = ensure_folder(lz)
    fid, cloud_name = upload_one(lz, apk, folder_id)
    result = {"url": url, "pwd": pwd, "folderId": folder_id,
              "fid": fid, "name": cloud_name}
    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
