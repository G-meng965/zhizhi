#!/usr/bin/env python3
"""Package the study-handbook skill directory into a clean, shareable ZIP archive.

Usage:
  python pack.py [-o OUTPUT.zip]
"""
from __future__ import annotations

import argparse
import sys
import zipfile
from pathlib import Path

SKILL_ROOT = Path(__file__).resolve().parent.parent
EXCLUDE_DIRS = {"__pycache__", ".git", ".venv", "venv", "node_modules", ".pytest_cache", "dist", "extracted"}
EXCLUDE_SUFFIXES = {".pyc", ".pyo", ".DS_Store"}


def utf8_stdout():
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(encoding="utf-8")
        except Exception:
            pass


def main():
    utf8_stdout()
    ver = (SKILL_ROOT / "VERSION").read_text(encoding="utf-8").strip() if (SKILL_ROOT / "VERSION").is_file() else "dev"
    ap = argparse.ArgumentParser(description="Pack study-handbook skill into a distributable ZIP")
    ap.add_argument("-o", "--output", help="输出 ZIP 路径")
    ap.add_argument("--include-demo-html", action="store_true", help="将示例构建好的 HTML 一并打入包内")
    a = ap.parse_args()

    out = Path(a.output).resolve() if a.output else (SKILL_ROOT.parent / f"study-handbook-{ver}.zip")
    out.parent.mkdir(parents=True, exist_ok=True)

    count = 0
    with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=9) as zf:
        for p in sorted(SKILL_ROOT.rglob("*")):
            if not p.is_file():
                continue
            rel = p.relative_to(SKILL_ROOT)
            if p.suffix in EXCLUDE_SUFFIXES or p.name == ".DS_Store":
                continue
            parts = set(rel.parts[:-1])
            if parts & EXCLUDE_DIRS:
                if not (a.include_demo_html and "dist" in parts and p.suffix == ".html" and not (parts - {"dist", "examples"} & EXCLUDE_DIRS)):
                    continue
            arcname = Path("study-handbook") / rel
            zf.write(p, arcname.as_posix())
            count += 1

    print(f"打包完成：{out}（{count} 个文件，{out.stat().st_size / 1024:.1f} KB）")


if __name__ == "__main__":
    main()
