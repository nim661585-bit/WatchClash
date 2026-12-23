#!/usr/bin/env python3
"""WatchClash 蓝奏云自动上传与链接同步。

用法：
  python3 sync-lanzou.py --check                 # 仅验证 cookie 登录
  python3 sync-lanzou.py <apk_path> [folder_id]  # 上传 APK，输出分享链接 JSON

上传后会把分享链接写入 /root/.config/watchclash/lanzou_url.txt（供其它脚本读取），
并在 stdout 输出一行 JSON：{"url": "...", "pwd": "...", "fid": 123, "name": "..."}
"""
import json
import os
import sys

CFG_DIR = os.environ.get("WATCHCLASH_CFG_DIR", "/root/.config/watchclash")
COOKIE_FILE = os.path.join(CFG_DIR, "lanzou_cookie.json")
ACCOUNT_FILE = os.path.join(CFG_DIR, "lanzou_account.json")
URL_FILE = os.path.join(CFG_DIR, "lanzou_url.txt")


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


def main():
    from lanzou.api import LanZouCloud

    args = sys.argv[1:]
    lz = LanZouCloud()
    if not args or args[0] == "--check":
        if login(lz):
            print("蓝奏云登录成功")
            sys.exit(0)
        sys.exit(1)

    apk = args[0]
    folder_id = int(args[1]) if len(args) > 1 else -1
    if not os.path.isfile(apk):
        print(f"错误: 文件不存在 {apk}", file=sys.stderr)
        sys.exit(1)
    if not login(lz):
        sys.exit(1)

    fid_holder = {}

    def uploaded_handler(fid, is_file):
        if is_file:
            fid_holder["fid"] = int(fid)

    code = lz.upload_file(apk, folder_id=folder_id, uploaded_handler=uploaded_handler)
    if code != lz.SUCCESS:
        print(f"错误: 上传失败（code={code}）", file=sys.stderr)
        sys.exit(1)

    fid = fid_holder.get("fid")
    if not fid:
        # 兜底：按文件名在目标目录查找
        name = os.path.basename(apk)
        files = lz.get_file_list(folder_id)
        item = files.find_by_name(name)
        if item:
            fid = int(item.id)
    if not fid:
        print("错误: 上传成功但未取到文件 ID", file=sys.stderr)
        sys.exit(1)

    share = lz.get_share_info(fid)
    if share.code != lz.SUCCESS or not share.url:
        print(f"错误: 获取分享链接失败（code={share.code}）", file=sys.stderr)
        sys.exit(1)

    url = share.url
    pwd = getattr(share, "pwd", "") or ""
    # 带提取码的完整链接，用户点开即可下载、无需手动输入提取码
    full_url = url + ("?pwd=" + pwd if pwd else "")
    result = {"url": full_url, "pwd": pwd, "fid": fid, "name": os.path.basename(apk)}

    os.makedirs(CFG_DIR, exist_ok=True)
    with open(URL_FILE, "w", encoding="utf-8") as f:
        f.write(full_url)
    os.chmod(URL_FILE, 0o600)

    print(json.dumps(result, ensure_ascii=False))


if __name__ == "__main__":
    main()
