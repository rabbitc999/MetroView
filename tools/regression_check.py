#!/usr/bin/env python3
"""MetroAndroid 一键离线回归。

把以前只能靠真机/肉眼确认的改动变成可重复执行的检查：
线网数据一致性 -> 路线基线 -> JS 语法 -> 已删功能残留 -> 资源引用一致性
-> JVM 单测 -> full debug/release 构建 -> APK 内容核对。

用法：
    python tools/regression_check.py
    python tools/regression_check.py --no-build   # 只跑数据/静态/单测，不构建 APK
    REGRESSION_ONLINE=1 python tools/regression_check.py  # gradle 允许联网拉依赖

任何一步失败都会打印该步输出尾部并以非零码退出，便于 CI 或提交前使用。
"""

from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
import zipfile
from collections import defaultdict
from pathlib import Path
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app"
RES = APP / "src/main/res"
JAVA = APP / "src/main/java"
ASSETS = APP / "src/main/assets"
MAP_JSON_DIR = ROOT / "map" / "json"

CHECK_TYPES = {
    "id", "layout", "drawable", "string", "color", "dimen",
    "style", "menu", "bool", "array", "integer", "xml",
}
VALUE_TAG_TYPES = {
    "color": "color", "dimen": "dimen", "string": "string",
    "string-array": "array", "integer-array": "array", "array": "array",
    "integer": "integer", "bool": "bool", "style": "style",
    "attr": "attr", "declare-styleable": "styleable",
}


def tail(text: str, lines: int = 40) -> str:
    """只保留文本最后若干非空行，便于报告错误。"""
    parts = [p for p in text.splitlines() if p.strip()]
    return "\n".join(parts[-lines:])


def run(cmd: list[str], *, env: dict[str, str] | None = None) -> str:
    """执行命令并返回输出，失败时按需抛出异常。"""
    print("  $ " + " ".join(cmd), flush=True)
    proc = subprocess.run(
        cmd, cwd=ROOT, env=env, text=True,
        encoding="utf-8", errors="replace",
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
    )
    if proc.returncode != 0:
        raise AssertionError(f"命令退出码 {proc.returncode}\n{tail(proc.stdout)}")
    return proc.stdout


def gradle_env() -> dict[str, str]:
    """本机 JAVA_HOME 可能被误设成 ...\\bin，自动纠正，避免每次手改。"""
    env = os.environ.copy()
    java_home = env.get("JAVA_HOME", "")
    if java_home and Path(java_home).name.lower() == "bin":
        env["JAVA_HOME"] = str(Path(java_home).parent)
    return env


def gradle(*tasks: str) -> str:
    """执行 Gradle 构建任务并返回输出。"""
    exe = "gradlew.bat" if os.name == "nt" else "./gradlew"
    cmd = [str(ROOT / exe), *tasks, "--console=plain"]
    if os.environ.get("REGRESSION_ONLINE") != "1":
        cmd.append("--offline")
    return run(cmd, env=gradle_env())


def read(rel: str) -> str:
    """读取项目内的文本文件。"""
    return (ROOT / rel).read_text(encoding="utf-8", errors="replace")


# ---------------------------------------------------------------------------
# 1. 数据与路线基线
# ---------------------------------------------------------------------------

# 回归检查按数据→路由→脚本→资源→构建的顺序执行，先失败先定位。
def check_maps() -> None:
    """校验内置地图数据结构与一致性。"""
    out = run([sys.executable, "tools/unify_maps.py", "--check"])
    if "Traceback" in out:
        raise AssertionError(tail(out))


def check_route_baseline() -> None:
    """运行基准路线用例，检查换乘与票价结果是否漂移。"""
    out = run([sys.executable, "tools/route_planner.py", "深圳", "福田口岸", "双拥街"])
    expectations = [
        (r"总时间\s+58\.9\s*分钟", "总时间 58.9 分钟"),
        (r"距离\s+28\.7\s*千米", "距离 28.7 千米"),
        (r"23\s*站后到达", "23 站"),
        (r"换乘\s+0\s*次", "换乘 0 次"),
    ]
    missing = [label for pattern, label in expectations if not re.search(pattern, out)]
    if missing:
        raise AssertionError("深圳基线漂移：" + "、".join(missing) + "\n" + tail(out, 12))


def check_js_syntax() -> None:
    """校验 map/ 源码可编译、assets 与源码一致，并用 node 检查语法。"""
    node = shutil.which("node")
    if not node:
        raise AssertionError("未找到 node，无法编译校验地图脚本")
    run([node, "map/build.mjs", "--check"])
    run([node, "--check", str(ASSETS / "html" / "map.js")])


# ---------------------------------------------------------------------------
# 2. 已删功能残留 / 资源引用一致性
# ---------------------------------------------------------------------------

def check_no_resurrections() -> None:
    """检查已移除文件是否被重新引入。"""
    removed = [
        "app/src/main/assets/history.js",
        "app/src/main/java/com/rabbitc/subway/activity/HistoryActivity.java",
        "app/src/main/java/com/rabbitc/subway/view/TimelineView.java",
        "app/src/main/java/com/rabbitc/subway/data/MapBundle.java",
        "app/src/tiles",
        "app/src/main/assets/tiles",
        # 地图前端资源已迁到 assets/html/，旧的 assets 根目录副本不再允许出现
        "app/src/main/assets/map.js",
        "app/src/main/assets/map.html",
        "app/src/main/assets/map.css",
        "app/src/main/assets/d3.min.js",
    ]
    for rel in removed:
        if (ROOT / rel).exists():
            raise AssertionError(f"已删除的文件/目录又出现了：{rel}")

    html = read("app/src/main/assets/html/map.html")
    if "history.js" in html:
        raise AssertionError("map.html 仍引用 history.js")
    mapjs = read("app/src/main/assets/html/map.js").lower()
    for token in ("loadbasemap", "basemaplayer", "tilelayer"):
        if token in mapjs:
            raise AssertionError(f"map.js 仍保留瓦片底图逻辑：{token}")
    if "history.js" in read("app/src/main/AndroidManifest.xml"):
        raise AssertionError("Manifest 残留历史地图引用")

    gradle = read("app/build.gradle.kts")
    for flavor in ("lite", "tiny", "ocr"):
        if f'create("{flavor}")' in gradle:
            raise AssertionError(f"build.gradle.kts 仍有 {flavor} flavor")
    if 'create("full")' not in gradle:
        raise AssertionError("build.gradle.kts 缺少 full flavor")
    if "mlkit" in gradle.lower():
        raise AssertionError("build.gradle.kts 仍有 ML Kit 依赖")
    if "gzip" not in read("app/src/main/java/com/rabbitc/subway/data/DataLoader.java").lower():
        raise AssertionError("DataLoader 里找不到 gzip 线网包格式")


def collect_resource_defs() -> dict[str, set[str]]:
    """扫描资源目录，收集已定义的资源名。"""
    defs: dict[str, set[str]] = defaultdict(set)
    for p in RES.rglob("*"):
        if not p.is_file():
            continue
        folder_type = p.relative_to(RES).parts[0].split("-")[0]
        if folder_type in CHECK_TYPES:
            defs[folder_type].add(p.stem)

    for p in RES.rglob("*.xml"):
        text = p.read_text(encoding="utf-8", errors="replace")
        for tag, name in re.findall(r'<([A-Za-z-]+)[^>]*?\bname="([^"]+)"', text):
            kind = VALUE_TAG_TYPES.get(tag)
            if kind:
                defs[kind].add(name)
        defs["id"].update(re.findall(r'@\+id/([A-Za-z0-9_]+)', text))
        defs["id"].update(re.findall(r'type="id"[^>]*?name="([^"]+)"', text))
    return defs


def collect_resource_refs() -> dict[str, set[str]]:
    """扫描 Kotlin/Java 源码，收集资源引用。"""
    refs: dict[str, set[str]] = defaultdict(set)
    files = list(JAVA.rglob("*.kt")) + list(JAVA.rglob("*.java"))
    for p in files:
        text = p.read_text(encoding="utf-8", errors="replace")
        # 负向回溯排除 android.R.xxx（框架资源不在本项目的 res 下）
        for kind, name in re.findall(r'(?<![\w.])R\.([a-z]+)\.([A-Za-z0-9_]+)', text):
            if kind in CHECK_TYPES:
                refs[kind].add(name)

    for p in RES.rglob("*.xml"):
        text = p.read_text(encoding="utf-8", errors="replace")
        for kind, name in re.findall(r'(?<![\w@:])@\+?([a-z]+)/([A-Za-z0-9_.]+)', text):
            if kind not in CHECK_TYPES:
                continue
            if kind == "style" and "." in name:
                continue  # Material/AppCompat 等依赖库样式
            refs[kind].add(name)
    return refs


def check_resource_refs() -> None:
    """比对 Android 资源定义与代码引用，发现失效引用。"""
    defs = collect_resource_defs()
    refs = collect_resource_refs()
    problems = []
    for kind in sorted(refs):
        missing = sorted(refs[kind] - defs[kind])
        if missing:
            problems.append(f"R.{kind}: " + ", ".join(missing))
    if problems:
        raise AssertionError("资源引用找不到定义：\n" + "\n".join(problems))


# ---------------------------------------------------------------------------
# 3. 单测 / 构建 / APK
# ---------------------------------------------------------------------------

SCENARIO_DIR = APP / "src/test/resources/jdchat/scenarios"
# 具名回归矩阵：每条对应 CompactionResilienceTest 里的一个真实失败模式。
REQUIRED_REGRESSIONS = {f"JD-CHAT-{i:03d}" for i in range(1, 8)}


def check_scenario_corpus() -> None:
    """校验场景语料与预期结果是否一致。"""
    fixtures = {p.stem for p in SCENARIO_DIR.glob("*.jsonl")}
    expected = set(json.loads((SCENARIO_DIR / "expected.json").read_text(encoding="utf-8")))
    if fixtures != expected:
        raise AssertionError(f"fixture 与 expected 不配对：fixture={sorted(fixtures)} expected={sorted(expected)}")
    if len(fixtures) < 5:
        raise AssertionError(f"录制场景过少：{len(fixtures)}")
    for path in sorted(SCENARIO_DIR.glob("*.jsonl")):
        lines = [line for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
        events = [json.loads(line) for line in lines]
        seqs = [e["seq"] for e in events]
        if seqs != list(range(1, len(seqs) + 1)):
            raise AssertionError(f"{path.name} seq 不是从 1 连续：{seqs[:10]}")
        if "base64" in path.read_text(encoding="utf-8"):
            raise AssertionError(f"{path.name} 把图片 base64 写进了日志")
    print(f"  录制场景：{len(fixtures)} 个，fixture/expected 配对，seq 连续，无 base64")


def check_regression_matrix() -> None:
    """汇总回归测试矩阵的执行结果。"""
    results = APP / "build/test-results/testFullDebugUnitTest"
    ids = []
    for xml in results.glob("TEST-*.xml"):
        root = ElementTree.parse(xml).getroot()
        for case in root.iter("testcase"):
            ids += re.findall(r"JD-CHAT-\d{3}", case.get("name", ""))
    found = set(ids)
    if len(ids) != len(found):
        raise AssertionError(f"回归编号重复：{sorted(ids)}")
    missing = sorted(REQUIRED_REGRESSIONS - found)
    extra = sorted(found - REQUIRED_REGRESSIONS)
    if missing:
        raise AssertionError(f"回归用例缺失：{missing}")
    if extra:
        raise AssertionError(f"回归矩阵未登记新编号：{extra}（确认后更新 REQUIRED_REGRESSIONS）")
    print(f"  具名回归：{len(found)} 条齐全（JD-CHAT-001…{max(found)}）")


def check_unit_tests() -> None:
    """运行单元测试并解析失败用例。"""
    gradle(":app:testFullDebugUnitTest")
    results = APP / "build/test-results/testFullDebugUnitTest"
    tests = failures = skipped = 0
    for xml in results.glob("TEST-*.xml"):
        root = ElementTree.parse(xml).getroot()
        tests += int(root.get("tests", 0))
        failures += int(root.get("failures", 0)) + int(root.get("errors", 0))
        skipped += int(root.get("skipped", 0))
    if tests == 0:
        raise AssertionError("没有解析到任何测试结果")
    print(f"  JVM 单测：{tests} 项，失败 {failures}，跳过 {skipped}")
    if failures:
        raise AssertionError(f"{failures} 项单测失败")


def check_build() -> None:
    # 不要手动删 APK：删掉产物后 Gradle 偶尔仍把 package 任务判成 up-to-date，
    # 导致下一次校验读到不存在的文件。交给 assemble 自己判断是否重打包。
    """执行 Gradle 构建任务并校验结果。"""
    gradle(":app:assembleFullDebug", ":app:assembleFullRelease")


def decode_apk_name(name: str) -> str:
    """从 APK 文件名还原中文变体名。"""
    try:
        return name.encode("cp437").decode("utf-8")
    except (UnicodeEncodeError, UnicodeDecodeError):
        return name


def check_apks() -> None:
    """校验构建产物 APK 是否齐全、命名是否正确。"""
    expected_maps = sorted(p.name for p in MAP_JSON_DIR.glob("*.json"))
    if len(expected_maps) != 16:
        raise AssertionError(f"map/json 地图数量应为 16，实际 {len(expected_maps)}")
    expected = {f"assets/map/{name}" for name in expected_maps}
    # WebView 离线前端资源：页面/样式/编译后的脚本 + 必须随时在包里的 d3。
    expected_front = {
        "assets/html/map.html",
        "assets/html/map.css",
        "assets/html/map.js",
        "assets/html/d3.min.js",
    }

    for rel in (
        "app/build/outputs/apk/full/debug/app-full-debug.apk",
        "app/build/outputs/apk/full/release/app-full-release.apk",
    ):
        apk = ROOT / rel
        if not apk.exists():
            raise AssertionError(f"APK 不存在：{rel}")
        with zipfile.ZipFile(apk) as zf:
            # AGP 打出的中文资源名没有 UTF-8 flag，zipfile 会按 CP437 解码，需还原。
            names = {decode_apk_name(n) for n in zf.namelist()}
            missing = sorted(expected - names)
            if missing:
                raise AssertionError(f"{rel} 缺少地图：{missing}")
            missing_front = sorted(expected_front - names)
            if missing_front:
                raise AssertionError(f"{rel} 缺少地图前端资源：{missing_front}")
            banned = sorted(
                n for n in names
                if ("tiles/" in n or "basemap" in n.lower() or "mlkit" in n.lower()
                    or n in {"assets/map.js", "assets/map.html", "assets/map.css", "assets/d3.min.js"})
            )
            if banned:
                raise AssertionError(f"{rel} 含已删除内容：{banned[:10]}")
        print(f"  {rel}: {len(expected_maps)} 城地图齐全，0 瓦片/ML Kit 条目")


def prepare_map_assets() -> None:
    """先跑 map/build.mjs，把 TS 与 map/json 源码生成到 assets（干净检出也可直接回归）。"""
    node = shutil.which("node")
    if not node:
        raise AssertionError("未找到 node，无法构建地图前端与线网副本")
    run([node, "map/build.mjs"])


def main() -> int:
    """命令行入口：解析参数、执行主流程并输出结果。"""
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--no-build", action="store_true", help="跳过构建与 APK 校验")
    args = parser.parse_args()

    try:
        prepare_map_assets()
    except Exception as exc:  # noqa: BLE001
        print(f"地图资源准备失败：{exc}")
        return 1

    checks = [
        ("线网数据一致性", check_maps),
        ("深圳路线基线", check_route_baseline),
        ("地图构建与语法", check_js_syntax),
        ("已删功能残留", check_no_resurrections),
        ("资源引用一致性", check_resource_refs),
        ("录制场景语料", check_scenario_corpus),
        ("JVM 单元测试", check_unit_tests),
        ("具名回归矩阵", check_regression_matrix),
    ]
    if not args.no_build:
        checks += [
            ("full debug/release 构建", check_build),
            ("APK 内容核对", check_apks),
        ]

    print(f"MetroAndroid 回归检查（{len(checks)} 步）\n")
    results = []
    for i, (name, fn) in enumerate(checks, 1):
        print(f"[{i}/{len(checks)}] {name}", flush=True)
        try:
            fn()
            print(f"[PASS] {name}\n", flush=True)
            results.append((name, True))
        except Exception as exc:  # noqa: BLE001 - 校验脚本需要汇总所有失败
            print(f"[FAIL] {name}: {exc}\n", flush=True)
            results.append((name, False))

    passed = sum(ok for _, ok in results)
    print("=" * 52)
    for name, ok in results:
        print(f"  {'PASS' if ok else 'FAIL'}  {name}")
    print(f"{passed}/{len(results)} 步通过")
    return 0 if passed == len(results) else 1


if __name__ == "__main__":
    sys.exit(main())
