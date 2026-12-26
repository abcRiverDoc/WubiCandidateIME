#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Pre-build gate (project rule 2026-12-01, permanent): upstream freshness.

Before EVERY APK build:
  1. rustc must be at the newest version recorded in 更新必查项目清单.md AND
     `rustup check` must not report an available stable update.
  2. librime upstream release must equal the version assessed in the checklist.
     A newer release FAILS the build until it is assessed, its useful ideas are
     migrated, and the checklist baseline is updated (see §6.8).
  3. v6.6.681 (user request 2026-12-25): the MiniIME releases page
     (jackaltong/offline-Input-Method-Editor) joins the mandatory update
     check. Its latest release must equal the assessed baseline in checklist
     checklist baseline section; a newer release FAILS the build until it is
     reviewed and the baseline is raised. Pre-releases/drafts are ignored.
  4. v6.6.899 (user request 2026-12-26): fxliang/rime.toy joins the mandatory
     update check. It publishes no releases, so the head commit sha on the
     default `rust` branch must equal the assessed baseline in checklist
     section "更新必查基线：rime.toy"; any change FAILS the build until the
     new commits are reviewed and the baseline is raised.
  5. Migrated librime ideas (flat sorted arrays) must still be present and
     gated in build_apk.py.

Offline behaviour: network failure is reported as WARN and the checklist
baseline is reused, so an offline machine can still build. Nothing is silently
skipped: every run writes docs/上游版本检查报告.md.

Exit 0 = pass, 1 = fail (blocking).
"""
import glob
import json
import os
import re
import subprocess
import sys
import urllib.request
from datetime import datetime

try:
    sys.stdout.reconfigure(errors="replace")
    sys.stderr.reconfigure(errors="replace")
except Exception:
    pass

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CHECKLIST = os.path.join(ROOT, "更新必查项目清单.md")
REPORT = os.path.join(ROOT, "docs", "上游版本检查报告.md")
GITHUB_LATEST = "https://api.github.com/repos/rime/librime/releases/latest"
# v6.6.681: third mandatory upstream -- MiniIME releases page.
GITHUB_MINIIME = "https://api.github.com/repos/jackaltong/offline-Input-Method-Editor/releases/latest"
MINIIME_RELEASES = "https://github.com/jackaltong/offline-Input-Method-Editor/releases"
# v6.6.899: fourth mandatory upstream -- rime.toy (commit-based, no releases).
GITHUB_RIMETOY = "https://api.github.com/repos/fxliang/rime.toy/commits?sha=rust&per_page=1"
RIMETOY_REPO = "https://github.com/fxliang/rime.toy"
RUST_BLOG = "https://blog.rust-lang.org/"


def vtuple(s):
    """'1.100.1' -> (1, 100, 1); ignores v prefix / suffixes."""
    nums = re.findall(r"\d+", s or "")
    return tuple(int(x) for x in nums[:3]) if nums else (0,)


def section(text, marker):
    i = text.find(marker)
    if i < 0:
        return ""
    j = text.find("\n### ", i + len(marker))
    return text[i:j if j > 0 else len(text)]


def checklist_baselines():
    with open(CHECKLIST, "r", encoding="utf-8") as f:
        text = f.read()
    rust_sec = section(text, "### 6.9")
    libr_sec = section(text, "### 6.8")
    # v6.6.681: assessed MiniIME baseline lives in its own checklist section.
    mini_sec = section(text, "### 更新必查基线：MiniIME")
    # v6.6.899: rime.toy has no releases; the assessed baseline is a commit sha.
    rimetoy_sec = section(text, "### 更新必查基线：rime.toy")
    rust = re.search(r"最新稳定?\s*\*{0,2}(\d+\.\d+\.\d+)", rust_sec)
    lib = re.search(r"(?:librime\s*)?最新\s*\*{0,2}(\d+\.\d+\.\d+)", libr_sec)
    mini = re.search(r"最新\s*\*{0,2}(\d+\.\d+\.\d+)", mini_sec)
    rimetoy = re.search(r"\b([0-9a-f]{40})\b", rimetoy_sec)
    return {
        "rust": rust.group(1) if rust else "",
        "librime": lib.group(1) if lib else "",
        "miniime": mini.group(1) if mini else "",
        "rimetoy": rimetoy.group(1) if rimetoy else "",
        "has_flat_migration": "嵌套哈希" in text and "扁平" in text,
    }


def local_rust():
    try:
        p = subprocess.run(["rustc", "--version"], capture_output=True,
                           text=True, timeout=20)
        m = re.search(r"rustc\s+(\d+\.\d+\.\d+)", p.stdout or "")
        return m.group(1) if m else ""
    except Exception:
        return ""


def rustup_pending():
    """Return (raw_line, available_version_or_EMPTY) without failing offline."""
    try:
        p = subprocess.run(["rustup", "check"], capture_output=True,
                           text=True, timeout=20)
        blob = (p.stdout or "") + (p.stderr or "")
        m = re.search(r"update available:[^\n]*?->\s*(\d+\.\d+\.\d+)", blob)
        m2 = re.search(r"(\d+\.\d+\.\d+)[^\n]*->[^\n]*(\d+\.\d+\.\d+)", blob)
        avail = m.group(1) if m else (m2.group(2) if m2 else "")
        line = ""
        for ln in blob.splitlines():
            if "stable" in ln and ("update available" in ln or "up to date" in ln):
                line = ln.strip()
                break
        return line, avail
    except Exception as e:
        return "rustup check 不可用: %s" % e, ""


def github_librime():
    """Return (version, note). Network failure -> ('', note)."""
    try:
        req = urllib.request.Request(
            GITHUB_LATEST,
            headers={"User-Agent": "cyime-tools-upstream-check/1.0",
                     "Accept": "application/vnd.github+json"})
        with urllib.request.urlopen(req, timeout=8) as r:
            data = json.loads(r.read().decode("utf-8", "replace"))
        tag = data.get("tag_name") or ""
        date = (data.get("published_at") or "")[:10]
        return tag.lstrip("vV"), "GitHub %s (%s)" % (tag, date)
    except Exception as e:
        return "", "网络不可用: %s" % e


def github_miniime():
    """Latest formal MiniIME release -> (version, note); '' when unavailable.

    Pre-releases and drafts are never an assessed-stable baseline: the
    /releases/latest endpoint already excludes them, and we double check the
    flags so a hand-edited API response cannot raise the baseline by accident.
    """
    try:
        req = urllib.request.Request(
            GITHUB_MINIIME,
            headers={"User-Agent": "cyime-tools-upstream-check/1.0",
                     "Accept": "application/vnd.github+json"})
        with urllib.request.urlopen(req, timeout=8) as r:
            data = json.loads(r.read().decode("utf-8", "replace"))
        if data.get("draft") or data.get("prerelease"):
            return "", "上游为 draft/prerelease，按基线小节约定略过: %s" % (
                data.get("tag_name") or "无 tag")
        tag = data.get("tag_name") or ""
        date = (data.get("published_at") or "")[:10]
        return tag.lstrip("vV"), "GitHub %s (%s)" % (tag, date)
    except Exception as e:
        return "", "网络不可用: %s" % e


def github_rimetoy():
    """Head commit sha of rime.toy's default `rust` branch -> (sha, note).

    rime.toy publishes no GitHub releases, so its mandatory baseline is a
    commit sha. Network failure -> ('', note); offline reuses the checklist
    baseline with a WARN rather than silently skipping the check.
    """
    try:
        req = urllib.request.Request(
            GITHUB_RIMETOY,
            headers={"User-Agent": "cyime-tools-upstream-check/1.0",
                     "Accept": "application/vnd.github+json"})
        with urllib.request.urlopen(req, timeout=8) as r:
            data = json.loads(r.read().decode("utf-8", "replace"))
        if isinstance(data, list):
            data = data[0] if data else {}
        sha = data.get("sha") or ""
        commit = data.get("commit") or {}
        date = ((commit.get("committer") or {}).get("date") or "")[:10]
        msg = (commit.get("message") or "").splitlines()[0]
        return sha, "GitHub %s (%s) %s" % (sha[:8], date, msg)
    except Exception as e:
        return "", "网络不可用: %s" % e


def main():
    base = checklist_baselines()
    rust = local_rust()
    rust_line, rust_avail = rustup_pending()
    upstream_lib, lib_note = github_librime()
    upstream_mini, mini_note = github_miniime()
    upstream_rimetoy, rimetoy_note = github_rimetoy()

    problems = []
    warnings = []

    if not rust:
        problems.append("无法读取本机 rustc 版本（rustc 不在 PATH？）")
    elif not base["rust"]:
        warnings.append("清单 §6.9 未记录上游 Rust 版本，沿用本机版本 %s" % rust)
    elif vtuple(rust) < vtuple(base["rust"]):
        problems.append("本机 rustc %s < 清单记录的最新稳定 %s；"
                        "请先 `rustup update stable` 再打包" % (rust, base["rust"]))
    if rust_avail and rust and vtuple(rust_avail) > vtuple(rust):
        problems.append("rustup check 提示有更新 %s -> %s；请先升级再打包"
                        % (rust, rust_avail))
    if "update available" in rust_line and not rust_avail:
        problems.append("rustup check 报告有可用更新但版本号无法解析：%s" % rust_line)

    if not upstream_lib:
        warnings.append("librime 上游版本" + lib_note + "；沿用清单基线 %s"
                        % (base["librime"] or "未知"))
    elif not base["librime"]:
        problems.append("清单 §6.8 未记录已评估的 librime 基线，无法比对上游 %s"
                        % upstream_lib)
    elif vtuple(upstream_lib) > vtuple(base["librime"]):
        problems.append("librime 上游 %s > 清单已评估 %s；请先评估新提交、"
                        "迁移有用功能并更新清单 §6.8 后再打包"
                        % (upstream_lib, base["librime"]))

    # v6.6.681: MiniIME releases page is the third mandatory update check.
    if not upstream_mini:
        warnings.append("MiniIME 上游版本" + mini_note + "；沿用清单基线 %s"
                        % (base["miniime"] or "未知"))
    elif not base["miniime"]:
        problems.append("清单 MiniIME 基线小节未记录已评估版本，无法比对上游 %s"
                        % upstream_mini)
    elif vtuple(upstream_mini) > vtuple(base["miniime"]):
        problems.append("MiniIME 上游 %s > 清单已评估 %s；请先阅读新 release、"
                        "评估可借鉴项并更新清单 MiniIME 基线小节后再打包（%s）"
                        % (upstream_mini, base["miniime"], MINIIME_RELEASES))

    # v6.6.899: rime.toy is the fourth mandatory update check (commit sha).
    if not upstream_rimetoy:
        warnings.append("rime.toy 上游提交" + rimetoy_note + "；沿用清单基线 %s"
                        % (base["rimetoy"][:8] if base["rimetoy"] else "未知"))
    elif not base["rimetoy"]:
        problems.append("清单 rime.toy 基线小节未记录已评估 commit，无法比对上游 %s"
                        % upstream_rimetoy[:8])
    elif upstream_rimetoy != base["rimetoy"]:
        problems.append("rime.toy 上游提交 %s 与清单已评估 %s 不同；请先阅读新提交、"
                        "评估可借鉴架构机制（GPL-3.0 只学思路）并更新清单 rime.toy 基线小节后再打包（%s）"
                        % (upstream_rimetoy[:8], base["rimetoy"][:8], RIMETOY_REPO))

    flat_asset = os.path.join(ROOT, "assets", "rime", "pinyin_terra.idx.bin")
    with open(os.path.join(ROOT, "tools", "build_apk.py"), "r",
              encoding="utf-8") as f:
        build_src = f.read()
    if not os.path.isfile(flat_asset):
        problems.append("缺少 assets/rime/pinyin_terra.idx.bin（librime 扁平索引迁移丢失）")
    if "check_pinyin_flat.py" not in build_src:
        problems.append("build_apk.py 未接入 check_pinyin_flat.py 门禁（迁移回归丢失）")
    if not base["has_flat_migration"]:
        warnings.append("清单未记录 librime 扁平索引迁移结论")

    # v66c (2026-12-02): Android platform / targetSdk must move together.
    # A stale android-35 sitting next to a new android-36 would otherwise
    # compile silently against the old API surface, and a manifest that
    # declares 36 while the newest platform is 35 cannot be trusted either.
    plats = sorted(glob.glob(os.path.join(ROOT, "toolchain", "platform", "*",
                                         "android.jar")))
    if not plats:
        problems.append("toolchain/platform 下没有 android.jar")
    else:
        newest = os.path.basename(os.path.dirname(plats[-1]))
        newest_api = newest.split("-")[-1]
        with open(os.path.join(ROOT, "src", "AndroidManifest.xml"), "r",
                  encoding="utf-8") as f:
            mf = f.read()
        m = re.search(r'android:targetSdkVersion="(\d+)"', mf)
        if not m:
            problems.append("AndroidManifest.xml 缺少 targetSdkVersion")
        elif m.group(1) != newest_api:
            problems.append("targetSdkVersion=%s 但最新 platform 是 %s；请对齐后再打包"
                            % (m.group(1), newest_api))
        if "sorted(glob.glob" not in build_src:
            problems.append("build_apk.py 未按版本排序选 platform"
                            "（可能静默使用旧 android.jar）")

    lines = [
        "# 上游版本检查报告",
        "",
        "> 项目永久规则：每次打包前先检查 Rust、librime、MiniIME releases 与 rime.toy；把新的有用功能迁移进来，",
        "> 在确保功能稳定的前提下尽可能提升性能，最终确保包内程序这些上游都是最新已评估版本。",
        "",
        "- 检查时间：%s" % datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "- Rust：本机 **%s**，清单基线 **%s**，rustup：%s"
        % (rust or "未知", base["rust"] or "未记录", rust_line or "无输出"),
        "- librime：上游 **%s**（%s），清单已评估 **%s**"
        % (upstream_lib or "未能确认", lib_note, base["librime"] or "未记录"),
        "- MiniIME：上游 **%s**（%s），清单已评估 **%s**，releases 页 %s"
        % (upstream_mini or "未能确认", mini_note,
           base["miniime"] or "未记录", MINIIME_RELEASES),
        "- rime.toy：上游提交 **%s**（%s），清单已评估 **%s**，仓库 %s"
        % (upstream_rimetoy[:8] if upstream_rimetoy else "未能确认", rimetoy_note,
           base["rimetoy"][:8] if base["rimetoy"] else "未记录", RIMETOY_REPO),
        "- 已迁移功能：嵌套哈希→扁平排序数组 = %s（Gate check_pinyin_flat.py）"
        % ("已落地" if os.path.isfile(flat_asset) and
           "check_pinyin_flat.py" in build_src else "缺失"),
        "",
        "## 阻断项",
        "",
    ]
    lines += ["- " + p for p in problems] if problems else ["- 无"]
    lines += ["", "## 警告项", ""]
    lines += ["- " + w for w in warnings] if warnings else ["- 无"]
    os.makedirs(os.path.dirname(REPORT), exist_ok=True)
    with open(REPORT, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")

    print("== 打包前上游版本检查 ==")
    print("Rust 本机 %s / 清单 %s / %s" %
          (rust or "未知", base["rust"] or "未记录", rust_line or "rustup 无输出"))
    print("librime 上游 %s / 清单已评估 %s (%s)" %
          (upstream_lib or "未能确认", base["librime"] or "未记录", lib_note))
    print("MiniIME 上游 %s / 清单已评估 %s (%s)" %
          (upstream_mini or "未能确认", base["miniime"] or "未记录", mini_note))
    print("rime.toy 上游 %s / 清单已评估 %s (%s)" %
          (upstream_rimetoy[:8] if upstream_rimetoy else "未能确认",
           base["rimetoy"][:8] if base["rimetoy"] else "未记录", rimetoy_note))
    for w in warnings:
        print("[!] " + w)
    for p in problems:
        print("[FAIL] " + p)
    print("[OK] 报告 -> %s" % REPORT)
    if problems:
        return 1
    print("[OK] 上游版本检查通过 (%d warnings)" % len(warnings))
    return 0


if __name__ == "__main__":
    sys.exit(main())
