# -*- coding: utf-8 -*-
"""把打好的 release APK 发成 GitHub Release。

本机**没有 gh CLI**，但 Git 凭据管理器里存着能推 origin 的 token，
所以走 `git credential fill` 取凭据 + GitHub REST API，不需要额外配置。

前置：先出包
    ./gradlew assembleFullRelease assembleLiteRelease assembleTinyRelease

用法：
    python tools/release.py --tag v1.0.7 --notes-file notes.md --dry-run
    python tools/release.py --tag v1.0.7 --name "v1.0.7 一句话" --notes-file notes.md

--dry-run 只校验：凭据能不能用、APK 在不在、版本号对不对，不创建任何东西。
"""

import argparse
import json
import os
import re
import subprocess
import sys
import urllib.error
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
API = "https://api.github.com"
UA = "MetroAndroid-release/1.0"
# 1.3.1 起只发一个包：ocr / lite / tiny flavor 均已移除
FLAVORS = ["full"]


def git(*args):
    """在项目根目录执行 git 命令并返回标准输出。"""
    return subprocess.run(["git", "-C", ROOT] + list(args),
                          capture_output=True, text=True, check=True).stdout.strip()


def token():
    """从 Git 凭据管理器取 github.com 的密码（就是能推 origin 的那个 token）。"""
    p = subprocess.run(["git", "credential", "fill"],
                       input="protocol=https\nhost=github.com\n\n",
                       capture_output=True, text=True)
    cred = dict(l.split("=", 1) for l in p.stdout.strip().splitlines() if "=" in l)
    tok = cred.get("password", "")
    if not tok:
        raise SystemExit("拿不到 GitHub 凭据：git push 能用的话这里才有；"
                         "否则请手动在网页上发布。")
    return tok


def repo_slug():
    """从 git remote 地址解析 GitHub 仓库标识。"""
    url = git("remote", "get-url", "origin")
    m = re.search(r"github\.com[:/]([^/]+)/([^/.]+)", url)
    if not m:
        raise SystemExit("origin 不是 GitHub 仓库：%s" % url)
    return "%s/%s" % (m.group(1), m.group(2))


def apk_paths():
    """收集各构建变体的 APK 输出路径。"""
    out = {}
    for f in FLAVORS:
        p = os.path.join(ROOT, "app", "build", "outputs", "apk", f,
                         "release", "app-%s-release.apk" % f)
        if os.path.exists(p):
            out[f] = p
    return out


def build_meta(flavor):
    """读取 APK 构建元数据，提取文件名与版本信息。"""
    p = os.path.join(ROOT, "app", "build", "outputs", "apk", flavor,
                     "release", "output-metadata.json")
    with open(p, encoding="utf-8") as fp:
        el = json.load(fp)["elements"][0]
    return el["versionCode"], el["versionName"]


def call(url, tok, method="GET", body=None, ctype="application/json", raw=None):
    """调用 GitHub API 并处理鉴权、重试与错误响应。"""
    headers = {"Authorization": "Bearer " + tok,
               "Accept": "application/vnd.github+json",
               "User-Agent": UA}
    data = None
    if raw is not None:
        headers["Content-Type"] = ctype
        data = raw
    elif body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=900) as r:
            payload = r.read()
            return json.loads(payload) if payload.strip() else {}
    except urllib.error.HTTPError as exc:
        raise SystemExit("GitHub API %s %s：%s" % (
            method, url, exc.read()[:300].decode("utf-8", "replace")))


def main():
    """命令行入口：解析参数、执行主流程并输出结果。"""
    ap = argparse.ArgumentParser()
    ap.add_argument("--tag", required=True, help="如 v1.0.7（带 v）")
    ap.add_argument("--name", help="发行版标题，默认同 tag")
    ap.add_argument("--notes-file", help="正文 Markdown 文件")
    ap.add_argument("--notes", help="正文（和 --notes-file 二选一）")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    slug = repo_slug()
    apks = apk_paths()
    if not apks:
        raise SystemExit("没找到 release APK，先跑 ./gradlew assembleFullRelease "
                         "assembleLiteRelease assembleTinyRelease")

    print("仓库 %s / tag %s" % (slug, args.tag))
    for flavor, p in apks.items():
        code, name = build_meta(flavor)
        expect = str(name).split("-")[0]
        print("  %-5s versionCode=%-4s versionName=%-10s %5.1f MB"
              % (flavor, code, name, os.path.getsize(p) / 1048576.0))
        if args.tag.lstrip("v") != expect:
            print("  ⚠️ APK 的 versionName(%s) 和 tag(%s) 对不上，确认是不是发错版本"
                  % (name, args.tag))

    if "full" not in apks:
        print("  ⚠️ 没有 full 包（用户默认装这个）")

    tok = token()
    me = call(API + "/repos/" + slug, tok)
    print("  凭据可用，目标仓库：%s" % me.get("full_name"))

    notes = args.notes or ""
    if args.notes_file:
        with open(args.notes_file, encoding="utf-8") as fp:
            notes = fp.read()
    if not notes.strip():
        raise SystemExit("正文是空的：用 --notes 或 --notes-file 给一段发版说明")

    if args.dry_run:
        print("dry-run：正文 %d 字符，将上传 %d 个包，未做任何改动"
              % (len(notes), len(apks)))
        return 0

    rel = call(API + "/repos/%s/releases" % slug, tok, method="POST", body={
        "tag_name": args.tag, "name": args.name or args.tag,
        "body": notes, "draft": False, "prerelease": False})
    print("已创建 %s" % rel["html_url"])

    for flavor, p in apks.items():
        name = "MetroAndroid-%s-%s.apk" % (args.tag.lstrip("v"), flavor)
        url = rel["upload_url"].split("{")[0] + "?name=" + name
        with open(p, "rb") as fp:
            raw = fp.read()
        a = call(url, tok, method="POST",
                 ctype="application/vnd.android.package-archive", raw=raw)
        print("  上传 %-32s %5.1f MB  %s"
              % (a["name"], a["size"] / 1048576.0, a["state"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
