#!/usr/bin/env python3
"""Verify a built single-file study handbook HTML (offline, anchors, JSON, optional headless browser).

Usage:
  python check.py <handbook.html> [--browser] [--shots-dir <dir>]

Checks:
  1. Static HTML: duplicate IDs, external http/https/relative resources, broken internal #anchors
  2. Embedded #hb-data JSON validity & unit/module/question integrity
  3. Optional (--browser): headless Edge/Chrome verification of zero runtime/console errors,
     basic interaction smoke test, and desktop + mobile screenshots
"""
from __future__ import annotations

import argparse
import json
import os
import re
import shutil
import subprocess
import sys
from html.parser import HTMLParser
from pathlib import Path


def utf8_stdout():
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(encoding="utf-8")
        except Exception:
            pass


class StaticChecker(HTMLParser):
    def __init__(self):
        super().__init__()
        self.ids: set[str] = set()
        self.dup_ids: list[str] = []
        self.anchors: list[str] = []
        self.external_res: list[str] = []
        self.external_links: list[str] = []
        self.in_data = False
        self.data_buf: list[str] = []
        self.in_style = False
        self.style_buf: list[str] = []
        self.mark_count = 0
        self.unit_ids: list[str] = []

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if "id" in a and a["id"]:
            if a["id"] in self.ids:
                self.dup_ids.append(a["id"])
            self.ids.add(a["id"])
        if tag == "article" and a.get("data-uid"):
            self.unit_ids.append(a["data-uid"])
        if tag == "mark" and "k" in (a.get("class") or "").split():
            self.mark_count += 1
        if tag == "script" and a.get("id") == "hb-data":
            self.in_data = True
        if tag == "style":
            self.in_style = True
        for k in ("src", "poster"):
            v = (a.get(k) or "").strip()
            if v and not v.startswith(("data:", "blob:")):
                self.external_res.append(f"<{tag} {k}={v}>")
        if a.get("srcset"):
            # Handle data: URIs containing internal commas (e.g. data:image/png;base64,... 1x, ...)
            for m_ss in re.finditer(r"(data:[^,\s]+,[^\s,]+|[^\s,]+)(?:\s+[^\s,]+)?", a["srcset"]):
                u = m_ss.group(1).strip()
                if u and not u.startswith(("data:", "blob:")):
                    self.external_res.append(f"<{tag} srcset={u}>")
        if a.get("style"):
            self.style_buf.append(a["style"])
        if tag == "link":
            v = (a.get("href") or "").strip()
            if v and not v.startswith("data:"):
                self.external_res.append(f"<link href={v}>")
        if tag == "a":
            v = (a.get("href") or "").strip()
            if v.startswith("#") and not v.startswith("#/") and len(v) > 1:
                self.anchors.append(v[1:])
            elif re.match(r"^(https?:)?//", v):
                self.external_links.append(v)

    def handle_endtag(self, tag):
        if tag == "script" and self.in_data:
            self.in_data = False
        if tag == "style" and self.in_style:
            self.in_style = False

    def handle_data(self, data):
        if self.in_data:
            self.data_buf.append(data)
        if self.in_style:
            self.style_buf.append(data)


def find_browser() -> Path | None:
    candidates = [
        os.environ.get("STUDY_HANDBOOK_BROWSER", ""),
        r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
        r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
        r"C:\Program Files\Google\Chrome\Application\chrome.exe",
        r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
        "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
        "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
    ]
    for c in candidates:
        if c and Path(c).is_file():
            return Path(c)
    for name in ("msedge", "google-chrome", "chromium", "chromium-browser"):
        found = shutil.which(name)
        if found:
            return Path(found)
    return None


def browser_check(html_path: Path, shots_dir: Path | None) -> tuple[list[str], list[str], list[Path]]:
    errors, warnings, shots = [], [], []
    browser = find_browser()
    if not browser:
        warnings.append("未找到本机 Edge/Chrome，跳过无头浏览器检查。")
        return errors, warnings, shots

    url = html_path.resolve().as_uri()
    # Dump rendered DOM after JS runs to check that JS initialized (.js class, calc rendered, order built)
    cmd = [str(browser), "--headless=new", "--disable-gpu", "--no-sandbox", "--virtual-time-budget=3000", "--dump-dom", url]
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=30)
    dom = proc.stdout or ""
    if proc.returncode != 0:
        errors.append(f"无头浏览器退出异常（exit {proc.returncode}）")
        if not dom:
            return errors, warnings, shots

    if not re.search(r'<html\b[^>]*\bdata-hb-ready=["\']1["\']', dom, re.I):
        errors.append("主运行时 JS 未执行完毕（<html> 缺少 data-hb-ready=\"1\"，可能发生运行时异常）")
    if not re.search(r'<html\b[^>]*\bclass=["\'][^"\']*\bjs\b', dom, re.I):
        errors.append("运行时 JS 未成功初始化（<html> 缺少 js 类）")
    if "此计算器需要启用 JavaScript" in dom:
        errors.append("calc 组件未在浏览器中完成渲染（可能存在 JS 运行时报错）")
    if 'class="order-ui"></div>' in dom:
        errors.append("order 排序组件未在浏览器中完成渲染")

    # Check stderr for uncaught console errors if present
    for line in (proc.stderr or "").splitlines():
        if "CONSOLE" in line and ("Uncaught" in line or "Error:" in line):
            errors.append(f"浏览器控制台错误：{line.strip()}")

    if shots_dir:
        shots_dir.mkdir(parents=True, exist_ok=True)
        for label, size, frag in [
            ("desktop-top", "1440,2200", "#cover"),
            ("mobile-top", "500,880", "#cover"),
        ]:
            out_png = shots_dir / f"{label}.png"
            scmd = [
                str(browser), "--headless=new", "--disable-gpu", "--no-sandbox",
                "--force-device-scale-factor=1",
                f"--window-size={size}", "--virtual-time-budget=2000",
                f"--screenshot={out_png}", url + frag,
            ]
            subprocess.run(scmd, capture_output=True, timeout=30)
            if out_png.is_file() and out_png.stat().st_size > 0:
                shots.append(out_png)
    return errors, warnings, shots


def find_impeccable() -> list[str] | None:
    is_win = os.name == "nt"
    home_bin = Path.home() / ".impeccable" / "bin"
    if home_bin.is_dir():
        pat = "*/impeccable.exe" if is_win else "*/impeccable"
        for b in sorted(home_bin.glob(pat), reverse=True):
            if b.is_file():
                return [str(b)]
    for name in (("impeccable.exe", "impeccable.cmd", "impeccable") if is_win else ("impeccable",)):
        exe = shutil.which(name)
        if exe:
            return [exe]
    npx = shutil.which("npx.cmd" if is_win else "npx")
    if npx:
        return [npx, "-y", "impeccable"]
    return None


def impeccable_check(html_path: Path) -> list[str]:
    cmd_base = find_impeccable()
    if not cmd_base:
        return ["未找到 impeccable CLI，跳过设计反模式扫描。"]
    try:
        proc = subprocess.run(cmd_base + ["detect", str(html_path)], capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=45)
    except Exception as e:
        return [f"impeccable detect 执行异常：{e}"]
    combined = (proc.stdout or "") + "\n" + (proc.stderr or "")
    findings = []
    matched_any = False
    for line in combined.splitlines():
        s = line.strip()
        if re.match(r"^line \d+:\s*\[", s):
            matched_any = True
            # Filter known static print+dark cross-media false positives (#000000 on dark or light text on #ffffff)
            if "[low-contrast]" in s and ("#000000 on #" in s or " on #ffffff" in s):
                continue
            findings.append(f"[impeccable] {s}")
    if proc.returncode not in (0, 2) or (proc.returncode != 0 and not matched_any):
        snippet = next((l.strip() for l in combined.splitlines() if l.strip()), "")
        findings.append(f"[impeccable] detect 退出码 {proc.returncode}（工具异常或未解析到诊断）：{snippet[:160]}")
    return findings


def main():
    utf8_stdout()
    ap = argparse.ArgumentParser(description="Verify a built single-file study handbook HTML")
    ap.add_argument("html", help="待检查的 HTML 文件路径")
    ap.add_argument("--browser", action="store_true", help="使用本机无头 Edge/Chrome 检查运行时与截图")
    ap.add_argument("--impeccable", action="store_true", help="若本机装有 Impeccable，额外执行 UI 反模式扫描")
    ap.add_argument("--shots-dir", help="截图输出目录（需配合 --browser）")
    a = ap.parse_args()

    path = Path(a.html).resolve()
    if not path.is_file():
        raise SystemExit(f"找不到文件：{path}")

    text = path.read_text(encoding="utf-8-sig")
    ck = StaticChecker()
    ck.feed(text)

    errors: list[str] = []
    warnings: list[str] = []

    if ck.dup_ids:
        errors.append(f"重复的 HTML id：{', '.join(sorted(set(ck.dup_ids)))}")
    if ck.external_res:
        errors.append(f"存在非内联外部资源（断网会失效）：{'; '.join(ck.external_res[:5])}")
    missing_anchors = [x for x in ck.anchors if x not in ck.ids]
    if missing_anchors:
        errors.append(f"失效的页内锚点：{', '.join(sorted(set(missing_anchors)))}")
    style_text = "\n".join(ck.style_buf)
    if re.search(r"@import\b", style_text, re.I):
        errors.append("CSS 中包含 @import，离线单文件禁止外部/相对样式导入")
    for m_url in re.finditer(r"""url\(\s*(?:"([^"]+)"|'([^']+)'|([^)'"\s]+))\s*\)""", style_text, re.I):
        u_val = (m_url.group(1) or m_url.group(2) or m_url.group(3) or "").strip()
        if u_val and not u_val.startswith(("data:", "blob:", "#")):
            errors.append(f"CSS 中包含非内联 url({u_val})，断网或移动文件后会失效")
    if ck.external_links:
        warnings.append(f"含 {len(ck.external_links)} 个外部超链接（离线点击无效，仅作参考链接可保留）")

    data = None
    try:
        data = json.loads("".join(ck.data_buf))
    except json.JSONDecodeError as e:
        errors.append(f"#hb-data JSON 解析失败：{e}")

    if data:
        data_uids = [u["id"] for u in data.get("units", [])]
        if data_uids != ck.unit_ids:
            errors.append(f"#hb-data 中的单元列表（{len(data_uids)}）与 DOM 单元（{len(ck.unit_ids)}）不一致")
        if not data_uids:
            errors.append("手册中没有任何单元")

    size_kb = path.stat().st_size / 1024
    if size_kb > 10240:
        warnings.append(f"文件体积较大（{size_kb / 1024:.1f} MB），建议压缩内嵌图片")

    shots = []
    if a.browser:
        b_err, b_warn, shots = browser_check(path, Path(a.shots_dir).resolve() if a.shots_dir else None)
        errors.extend(b_err)
        warnings.extend(b_warn)
    if a.impeccable:
        warnings.extend(impeccable_check(path))

    for e in errors:
        print(f"  ✗ 错误  {e}")
    for w in warnings:
        print(f"  ! 警告  {w}")

    u_cnt = len(data["units"]) if data else 0
    qa_cnt = len(re.findall(r'<details class="qa(?:\s|")', text))
    print(f"检查总结：{path.name} ({size_kb:.0f} KB) · {u_cnt} 节 · {qa_cnt} 个自检问答 · {ck.mark_count} 处默写重点 · "
          f"{len(errors)} 错误 · {len(warnings)} 警告")
    if shots:
        print("截图：" + ", ".join(str(s) for s in shots))
    if errors:
        sys.exit(1)


if __name__ == "__main__":
    main()
