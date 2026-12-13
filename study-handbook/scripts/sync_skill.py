#!/usr/bin/env python3
"""Sync 01_知枝工具包/ -> .agent/skills/study-handbook/ and built-in theme packs -> Android reader (stdlib only)."""
from __future__ import annotations

import shutil
import sys
from pathlib import Path

SKILL_SRC = Path(__file__).resolve().parent.parent
WORKSPACE = SKILL_SRC.parent
SKILL_DST = WORKSPACE / ".agent" / "skills" / "study-handbook"
ANDROID_THEMES_DST = WORKSPACE.parent / "zhizhi-reader-android" / "app" / "src" / "main" / "assets" / "themes"
EXCLUDE_DIRS = {"__pycache__", ".d2-cache", "dist", "extracted", ".git"}
EXCLUDE_SUFFIXES = {".pyc", ".pyo"}


def utf8_stdout():
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(encoding="utf-8")
        except Exception:
            pass


def sync_dir(src: Path, dst: Path) -> int:
    if dst.exists():
        shutil.rmtree(dst)
    count = 0
    for p in sorted(src.rglob("*")):
        if not p.is_file():
            continue
        rel = p.relative_to(src)
        if set(rel.parts[:-1]) & EXCLUDE_DIRS or p.suffix in EXCLUDE_SUFFIXES:
            continue
        out = dst / rel
        out.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(p, out)
        count += 1
    return count


def main():
    utf8_stdout()
    count = sync_dir(SKILL_SRC, SKILL_DST)
    print(f"同步完成：{SKILL_SRC.name} -> {SKILL_DST}（{count} 个文件）")

    themes_src = SKILL_SRC / "assets" / "themes"
    if themes_src.is_dir() and ANDROID_THEMES_DST.parent.is_dir():
        t_count = sync_dir(themes_src, ANDROID_THEMES_DST)
        print(f"同步内置主题包 -> {ANDROID_THEMES_DST}（{t_count} 个文件）")


if __name__ == "__main__":
    main()
