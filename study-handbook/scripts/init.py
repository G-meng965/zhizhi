#!/usr/bin/env python3
"""Initialize a clean course workspace for study-handbook.

Usage:
  python init.py <workspace-dir> --id <course-id> --title "<课程标题>" [--subtitle "<副标题>"]
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]*$")


def utf8_stdout():
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(encoding="utf-8")
        except Exception:
            pass


def main():
    utf8_stdout()
    ap = argparse.ArgumentParser(description="Create a new study-handbook course workspace")
    ap.add_argument("workspace", help="新课程工作区目录路径")
    ap.add_argument("--id", required=True, help="课程英文 ID（字母/数字/-/_），用于隔离浏览器进度存储")
    ap.add_argument("--title", required=True, help="课程标题")
    ap.add_argument("--subtitle", default="", help="副标题（可选）")
    ap.add_argument("--force", action="store_true", help="允许在已有目录中覆盖初始文件")
    a = ap.parse_args()

    if not ID_RE.match(a.id):
        raise SystemExit("课程 --id 只能包含英文字母、数字、- 和 _，且需以字母或数字开头")

    ws = Path(a.workspace).resolve()
    course_dir = ws / "course"
    cfg_path = course_dir / "course.json"
    if cfg_path.exists() and not a.force:
        raise SystemExit(f"已存在 {cfg_path}；如需覆盖请加 --force")

    for sub in ("sources", "extracted", "course/units", "course/assets", "dist"):
        (ws / sub).mkdir(parents=True, exist_ok=True)

    cfg = {
        "id": a.id,
        "title": a.title,
        "subtitle": a.subtitle or "核心知识精解 · 交互自测手册",
        "version": "1.0",
        "numbering_start": 1,
        "module_label": "第 {n} 章",
        "intro": "",
        "sources": [
            {"id": "课件", "short": "课件", "title": "请替换为实际课件名称", "kind": "PDF"}
        ],
        "modules": [
            {
                "id": "m1",
                "title": "样节模块（确认大纲后替换）",
                "subtitle": "用于验证版式、深度与交互体验。",
                "units": ["u1-1"],
            }
        ],
    }
    cfg_path.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    sample_unit = """---
title: 样节标题（确认后替换）
summary: 用一句话说清本节解决什么问题，让人读完这一行就能抓住主线。
src: 课件 P1-P3
minutes: 5
---

## 核心概念

先从实际问题引入，再用自然流畅的语言把机制讲明白。首次出现的重要术语用 [[术语缩写|中文名称|English Full Name]] 标注，需要记住的关键词用 ==高亮重点== 标出，容易混淆的地方用 !!易错提醒!! 标出。

:::def 核心定义名称
用简洁准确的语言给出标准书面定义。
@plain 用一句大白话说透它到底在解决什么问题。
:::

:::check 本节自检
Q: 用自己的话说明本节核心概念解决什么痛点？
A: 写出最关键的 2～3 个要点，先思考再点开对照即可。
:::
"""
    (course_dir / "units" / "u1-1.md").write_text(sample_unit, encoding="utf-8")
    print(f"已初始化课程工作区：{ws}")
    print("目录结构：")
    print("  sources/    <- 放入原始 PDF / PPTX / DOCX 课件")
    print("  extracted/  <- ingest.py 抽取出的带页码 Markdown")
    print("  course/     <- course.json 与 units/*.md（Agent 编写内容处）")
    print("  dist/       <- build.py 生成的单文件离线 HTML")


if __name__ == "__main__":
    main()
