#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Gate #118 (v6.6.899): fxliang/rime.toy joined the mandatory update check.

User request 2026-12-26: https://github.com/fxliang/rime.toy must be checked
before EVERY build, same discipline as Rust (checklist 6.9), librime
(checklist 6.8) and MiniIME (gate #101).

rime.toy publishes no GitHub releases, so its assessed baseline is the head
commit sha of the default `rust` branch. The gate pins:
  1. the GitHub /commits?sha=rust&per_page=1 endpoint and repo URL;
  2. baseline parsing from the checklist "更新必查基线：rime.toy" section;
  3. sha comparison that BLOCKS (not merely warns) on a head change;
  4. the report/console lines, plus offline WARN-reuse and no runtime creep.

Fail-first: one invariants() checker is reused on real sources and on
defective fixtures; every fixture must trip at least one invariant.
"""
import re
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(ROOT, "tools"))
from rust_gate_common import Gate

G = Gate(118, "upstream-rimetoy")

API = "https://api.github.com/repos/fxliang/rime.toy/commits?sha=rust&per_page=1"
REPO = "https://github.com/fxliang/rime.toy"
BASELINE = "e74d7b4446155105cefb13f85d78bb63ce0b1965"
SECTION = "### 更新必查基线：rime.toy"

# (source text, marker, human label). All four elements plus the guard rails.
UP_MARKERS = (
    ('GITHUB_RIMETOY = "%s"' % API, "rime.toy /commits endpoint"),
    ('RIMETOY_REPO = "%s"' % REPO, "repository URL constant"),
    ("def github_rimetoy()", "rime.toy commit probe function"),
    ("upstream_rimetoy, rimetoy_note = github_rimetoy()", "probe is called in main"),
    ('rimetoy_sec = section(text, "%s")' % SECTION, "checklist baseline section parsed"),
    ('"rimetoy": rimetoy.group(1) if rimetoy else ""', "baseline enters the dict"),
    ('elif upstream_rimetoy != base["rimetoy"]:', "head sha comparison"),
    ('problems.append("rime.toy 上游', "new head is a blocking problem"),
    ('warnings.append("rime.toy 上游提交', "offline WARN reuses baseline"),
    ('"- rime.toy：上游提交', "report line present"),
    ('print("rime.toy 上游', "console line present"),
    ("GPL-3.0 只学思路", "licence discipline documented"),
)

CHECKLIST_MARKERS = (
    (SECTION, "baseline section heading"),
    ("最新已评估提交 **`%s`**" % BASELINE, "assessed baseline commit %s" % BASELINE),
    ("Condense documentation into current status and validation boundaries",
     "baseline commit message recorded"),
    (REPO, "repository URL recorded in checklist"),
    ("门禁 #118", "gate #118 recorded in checklist"),
    ("`fxliang/rime.toy`", "fixed checklist row present"),
)

BUILD_MARKERS = (
    ("check_upstream_versions.py", "upstream gate still wired"),
    ("check_upstream_miniime.py", "gate #101 still wired"),
    ("check_upstream_rimetoy.py", "gate #118 wired"),
)


def invariants(up_src, checklist, build_src, manifest):
    """Single checker for the real tree and for every defective fixture."""
    bad = []
    for marker, label in UP_MARKERS:
        if marker not in up_src:
            bad.append("upstream check missing " + label)
    for marker, label in CHECKLIST_MARKERS:
        if marker not in checklist:
            bad.append("checklist missing " + label)
    for marker, label in BUILD_MARKERS:
        if marker not in build_src:
            bad.append("build_apk.py missing " + label)
    # Baseline must be parseable by the same regex the upstream gate uses.
    i = checklist.find(SECTION)
    sec = checklist[i:] if i >= 0 else ""
    m = re.search(r"\b([0-9a-f]{40})\b", sec)
    if not m or m.group(1) != BASELINE:
        bad.append("checklist baseline does not resolve to " + BASELINE)
    if "Log." in up_src:
        bad.append("upstream check must stay zero-logcat")
    if "android.permission.INTERNET" in manifest:
        bad.append("INTERNET permission must stay absent")
    if 'allowBackup="false"' not in manifest:
        bad.append("allowBackup=false must stay in the manifest")
    return bad


def verdict(upstream, baseline, offline=False):
    """Reference model: FAIL blocks, WARN reuses baseline, PASS builds."""
    if offline or not upstream:
        return "WARN"
    if not baseline:
        return "FAIL"
    return "FAIL" if upstream != baseline else "PASS"


def main():
    up = G.read("tools/check_upstream_versions.py")
    checklist = G.read("更新必查项目清单.md")
    build = G.read("tools/build_apk.py")
    manifest = G.read("src/AndroidManifest.xml")

    real = invariants(up, checklist, build, manifest)
    for b in real:
        print("FAIL real tree: " + b)
    G.ok(not real, "real tree satisfies all rime.toy update-check invariants")

    # --- fail-first fixtures: each must break at least one invariant -----
    fixtures = []

    def mutated(label, **kw):
        fixtures.append((label, invariants(kw.get("up", up),
                                          kw.get("checklist", checklist),
                                          kw.get("build", build),
                                          kw.get("manifest", manifest))))

    mutated("no API endpoint", up=up.replace('GITHUB_RIMETOY = "%s"' % API, ""))
    mutated("no repo constant", up=up.replace('RIMETOY_REPO = "%s"' % REPO, ""))
    mutated("no probe function", up=up.replace("def github_rimetoy()", "def unused_probe()"))
    mutated("probe never called",
            up=up.replace("upstream_rimetoy, rimetoy_note = github_rimetoy()", ""))
    mutated("no baseline section parsed",
            up=up.replace('rimetoy_sec = section(text, "%s")' % SECTION,
                          'rimetoy_sec = ""'))
    mutated("no baseline in dict",
            up=up.replace('"rimetoy": rimetoy.group(1) if rimetoy else ""', ""))
    mutated("no sha comparison",
            up=up.replace('elif upstream_rimetoy != base["rimetoy"]:', "elif False:"))
    mutated("new head only warns",
            up=up.replace('problems.append("rime.toy 上游',
                          'warnings.append("rime.toy 上游'))
    mutated("offline silently skipped",
            up=up.replace('warnings.append("rime.toy 上游提交', ""))
    mutated("no report line", up=up.replace('"- rime.toy：上游提交', '"- (omitted)'))
    mutated("no console line", up=up.replace('print("rime.toy 上游', 'print("(omitted)'))
    mutated("checklist baseline lowered",
            checklist=checklist.replace("最新已评估提交 **`%s`**" % BASELINE,
                                        "最新已评估提交 **`" + "1" * 40 + "`**"))
    mutated("checklist section removed",
            checklist=checklist.replace(SECTION, "### (removed)"))
    mutated("fixed checklist row removed",
            checklist=checklist.replace("`fxliang/rime.toy`", "`unknown/repo`"))
    mutated("gate #118 unwired",
            build=build.replace("check_upstream_rimetoy.py", "check_omitted.py"))
    mutated("gate #101 unwired",
            build=build.replace("check_upstream_miniime.py", "check_omitted.py"))
    mutated("logcat leak", up=up + '\nLog.d("x", "y");\n')
    mutated("INTERNET permission added",
            manifest=manifest.replace("</manifest>",
                                      '<uses-permission android:name="android.permission.INTERNET"/>\n</manifest>'))

    for label, bad in fixtures:
        G.ok(bool(bad), "fixture rejected: " + label
             + ("" if bad else " (rubber stamp!)"))

    # --- reference model -------------------------------------------------
    cases = (
        (BASELINE, BASELINE, False, "PASS"),            # assessed head builds
        (BASELINE[::-1], BASELINE, False, "FAIL"),
        ("", BASELINE, False, "WARN"),                  # offline: reuse baseline
        (BASELINE[::-1], BASELINE, True, "WARN"),       # explicit offline
        (BASELINE[::-1], "", False, "FAIL"),            # no assessed baseline blocks
    )
    for upstream, base, offline, want in cases:
        G.ok(verdict(upstream, base, offline) == want,
             "reference verdict(%.8r, %.8r, offline=%s) == %s"
             % (upstream, base, offline, want))

    return G.finish()


if __name__ == "__main__":
    sys.exit(main())
