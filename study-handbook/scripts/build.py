#!/usr/bin/env python3
"""Build a single-file, offline HTML study handbook (v2.0 — minimalist linear reading flow).

Usage:
  python build.py <workspace-or-course-dir> [-o OUTPUT.html] [--quiet]

The workspace contains course/course.json and course/units/<unit-id>.md.
Default output: <workspace>/dist/<course title>.html
"""
from __future__ import annotations

import argparse
import base64
import datetime
import hashlib
import io
import json
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
SKILL_ROOT = HERE.parent
sys.path.insert(0, str(HERE))
import hb_render as R  # noqa: E402

ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]*$")
PLACEHOLDER_RE = re.compile(r"TODO|TBD|待补充|此处填写|lorem ipsum", re.I)


def skill_version() -> str:
    try:
        return (SKILL_ROOT / "VERSION").read_text(encoding="utf-8").strip()
    except OSError:
        return "dev"


def utf8_stdout():
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(encoding="utf-8")
        except Exception:
            pass


def locate(path: Path) -> tuple[Path, Path]:
    path = path.resolve()
    if (path / "course.json").is_file():
        return path.parent, path
    if (path / "course" / "course.json").is_file():
        return path, path / "course"
    raise SystemExit(f"找不到 course.json：{path}（应为工作区目录或其中的 course/ 目录）")


def parse_front(text: str) -> tuple[dict, str]:
    text = text.lstrip("\ufeff").replace("\r\n", "\n")
    meta: dict = {}
    m = re.match(r"^---[ \t]*\n(.*?)\n---[ \t]*(?:\n|$)(.*)$", text, re.S)
    if not m:
        return meta, text
    for line in m.group(1).split("\n"):
        if ":" in line and not line.lstrip().startswith("#"):
            k, v = line.split(":", 1)
            meta[k.strip().lower()] = v.strip()
    return meta, m.group(2)


def split_list(v: str) -> list[str]:
    return [x.strip() for x in re.split(r"[,，;；]", v or "") if x.strip()]


def esc(s) -> str:
    return R.esc(s)


def safe_filename(s: str) -> str:
    return re.sub(r'[\\/:*?"<>|\s]+', "_", s).strip("_") or "handbook"


# ------------------------------------------------------------------ load & render

def load_course(course_dir: Path) -> dict:
    report = {"errors": [], "warnings": []}
    try:
        cfg = json.loads((course_dir / "course.json").read_text(encoding="utf-8-sig"))
    except json.JSONDecodeError as e:
        report["errors"].append(f"course.json 不是有效 JSON：{e}")
        return {"report": report}
    for key in ("id", "title", "modules"):
        if not cfg.get(key):
            report["errors"].append(f"course.json 缺少必填字段：{key}")
    if cfg.get("id") and not ID_RE.match(cfg["id"]):
        report["errors"].append("course.json 的 id 只能用英文字母、数字、- 和 _")
    if report["errors"]:
        return {"report": report}

    sources = {}
    for s in cfg.get("sources", []):
        if not s.get("id"):
            report["errors"].append(f"sources 中有条目缺少 id：{s}")
            continue
        sources[str(s["id"])] = s

    start = int(cfg.get("numbering_start", 1))
    label_fmt = cfg.get("module_label", "第 {n} 章")
    modules, units, seen, seen_mods = [], [], set(), set()
    for mi, m in enumerate(cfg["modules"]):
        raw_mid = m.get("id")
        mid = str(raw_mid) if raw_mid not in (None, "") else f"m{mi + start}"
        if not ID_RE.match(mid):
            report["errors"].append(f"模块 id 只能用英文字母、数字、- 和 _：{mid}")
        elif mid in seen_mods:
            report["errors"].append(f"模块 id 重复：{mid}")
        else:
            seen_mods.add(mid)
        num = mi + start
        code = str(m.get("code", num))
        mod = {
            "id": mid,
            "title": m.get("title", f"第 {num} 章"),
            "subtitle": m.get("subtitle", ""),
            "label": m.get("label") or label_fmt.replace("{n}", str(num)),
            "code": code,
            "units": [],
        }
        if not m.get("units"):
            report["warnings"].append(f"模块 {mid} 没有任何单元")
        for ui, uid in enumerate(m.get("units", [])):
            if not ID_RE.match(str(uid)):
                report["errors"].append(f"单元 id 只能用英文字母、数字、- 和 _：{uid}")
                continue
            if uid in seen:
                report["errors"].append(f"单元 id 重复：{uid}")
                continue
            seen.add(uid)
            path = course_dir / "units" / f"{uid}.md"
            if not path.is_file():
                report["errors"].append(f"缺少单元文件：units/{uid}.md")
                continue
            meta, body = parse_front(path.read_text(encoding="utf-8-sig"))
            if meta.get("id") and meta["id"] != uid:
                report["warnings"].append(f"[{uid}] front matter 中 id={meta['id']} 与文件名不一致，以文件名为准")
            for f in ("title", "summary"):
                if not meta.get(f):
                    report["errors"].append(f"[{uid}] front matter 缺少 {f}")
            u = {
                "id": uid,
                "module": mid,
                "code": f"{code}.{ui + 1}",
                "meta": meta,
                "body": body,
                "title": meta.get("title", uid),
                "summary": meta.get("summary", ""),
                "path": path,
            }
            units.append(u)
            mod["units"].append(uid)
        modules.append(mod)
    units_dir = course_dir / "units"
    if units_dir.is_dir():
        for p in sorted(units_dir.glob("*.md")):
            if p.stem not in seen:
                report["warnings"].append(f"units/{p.name} 未列入 course.json 的任何模块，不会被构建")
    return {"cfg": cfg, "modules": modules, "units": units, "sources": sources, "report": report}


def render_units(data: dict, course_dir: Path):
    report = data["report"]
    titles = {u["id"]: u["title"] for u in data["units"]}
    glossary: dict[str, dict] = {}
    total_checks = 0
    for u in data["units"]:
        ctx = R.Ctx(u["id"], course_dir, titles, data["sources"], report)
        u["html"] = R.render(u["body"], ctx)
        meta = u["meta"]
        src_parts = split_list(meta.get("src", ""))
        u["src_text"] = " · ".join(src_parts)
        for s in src_parts:
            first = s.split()[0]
            if data["sources"] and first not in data["sources"]:
                report["warnings"].append(f"[{u['id']}] front matter 的 src 未在 course.json 登记：{first}")
        u["summary_html"] = R.inline(u["summary"], ctx)
        u["tags"] = split_list(meta.get("tags", ""))
        u["prereq"] = split_list(meta.get("prereq", ""))
        for p in u["prereq"]:
            if p not in titles:
                report["errors"].append(f"[{u['id']}] prereq 指向不存在的单元：{p}")
        u["text"] = R.plain(u["html"])
        u["ctx"] = ctx
        total_checks += ctx.checks
        if "==" not in u["body"] and '<mark class="k">' not in u["html"]:
            report["warnings"].append(f"[{u['id']}] 没有任何 ==重点== 标记（默写模式将无重点可遮盖）")
        if PLACEHOLDER_RE.search(u["body"]):
            report["warnings"].append(f"[{u['id']}] 含占位文字（TODO/待补充等）")
        for abbr, zh, en in ctx.terms:
            key = (abbr or zh).lower()
            g = glossary.setdefault(key, {"abbr": abbr, "zh": zh, "en": en, "units": []})
            g["zh"] = g["zh"] or zh
            g["en"] = g["en"] or en
            if u["id"] not in g["units"]:
                g["units"].append(u["id"])
    # Short repeated term mentions get a clean hover tooltip (and data-en for exam-en mode)
    for u in data["units"]:
        def tip(m):
            g = glossary.get(R.html.unescape(m.group(1)), {})
            t = " · ".join(x for x in ((g.get("zh") if g.get("abbr") else ""), g.get("en", "")) if x)
            en_short = g.get("abbr") or g.get("en") or ""
            en_attr = f' data-en="{esc(en_short)}"' if en_short else ""
            return f'<span class="term-s" title="{esc(t)}"{en_attr}>' if t else f'<span class="term-s"{en_attr}>'
        u["html"] = re.sub(r'<span class="term-s" data-term="([^"]*)">', tip, u["html"])
    data["glossary"] = {k: v for k, v in glossary.items() if v["zh"] or v["en"]}
    data["total_checks"] = total_checks


# ------------------------------------------------------------------ HTML assembly

def _split_toc_title(title: str) -> tuple[str, str]:
    """Split '核心问题？要点' or '核心主题：要点' so the sidebar highlights each unit's core question."""
    m = re.search(r"[？?：:]", title)
    if not m:
        return title, ""
    sep = m.group(0)
    idx = m.start()
    head = title[: idx + (1 if sep in "？?" else 0)].strip()
    tail = title[idx + 1 :].strip()
    if len(head) >= 3 and len(tail) >= 3:
        return head, tail
    return title, ""


def _fmt_mod_num(code: str) -> str:
    s = str(code or "").strip()
    return s.zfill(2) if s.isdigit() else s


def load_brand_icons() -> tuple[str, str]:
    """Return (favicon_tag, topbar_logo_img) as pure offline base64 data URIs."""
    brand_dir = SKILL_ROOT / "assets" / "brand"
    trans_p = brand_dir / "zhizhi-logo-transparent.png"
    bg_p = brand_dir / "zhizhi-logo-bg.jpg"
    logo_uri = ""
    fav_uri = ""

    def _to_data_uri(raw: bytes, mime: str) -> str:
        return f"data:{mime};base64,{base64.b64encode(raw).decode('ascii')}"

    try:
        from PIL import Image, ImageDraw  # type: ignore

        if trans_p.is_file():
            im = Image.open(trans_p).convert("RGBA")
            bbox = im.getbbox()
            if bbox:
                im = im.crop(bbox)
            side = max(im.size)
            pad = max(4, int(side * 0.08))
            sq = Image.new("RGBA", (side + pad * 2, side + pad * 2), (0, 0, 0, 0))
            sq.paste(im, (pad + (side - im.width) // 2, pad + (side - im.height) // 2), im)
            sq = sq.resize((96, 96), Image.LANCZOS)
            buf = io.BytesIO()
            sq.save(buf, format="PNG", optimize=True)
            logo_uri = _to_data_uri(buf.getvalue(), "image/png")

        if bg_p.is_file():
            bim = Image.open(bg_p).convert("RGBA").resize((64, 64), Image.LANCZOS)
            mask = Image.new("L", (64, 64), 0)
            ImageDraw.Draw(mask).rounded_rectangle((0, 0, 63, 63), radius=14, fill=255)
            out_im = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
            out_im.paste(bim, (0, 0), mask)
            buf = io.BytesIO()
            out_im.save(buf, format="PNG", optimize=True)
            fav_uri = _to_data_uri(buf.getvalue(), "image/png")
        elif logo_uri:
            fav_uri = logo_uri
    except Exception:
        if trans_p.is_file():
            logo_uri = _to_data_uri(trans_p.read_bytes(), "image/png")
        if bg_p.is_file():
            fav_uri = _to_data_uri(bg_p.read_bytes(), "image/jpeg")
        elif logo_uri:
            fav_uri = logo_uri

    fav_tag = f'<link rel="icon" href="{fav_uri}">' if fav_uri else ""
    logo_tag = f'<img class="tb-logo" src="{logo_uri}" alt="" width="22" height="22">' if logo_uri else ""
    return fav_tag, logo_tag


def build_sidebar(data):
    units = {u["id"]: u for u in data["units"]}
    groups = []
    for m in data["modules"]:
        item_parts = []
        for u in m["units"]:
            if u not in units:
                continue
            main_t, sub_t = _split_toc_title(units[u]["title"])
            sub_html = f'<span class="toc-sub">{esc(sub_t)}</span>' if sub_t else ""
            item_parts.append(
                f'<li><a class="toc-i" href="#u-{u}" data-uid="{u}">'
                f'<span class="toc-code">{esc(units[u]["code"])}</span>'
                f'<span class="toc-txt"><span class="toc-main">{esc(main_t)}</span>{sub_html}</span>'
                f'<span class="toc-dot" aria-hidden="true"></span></a></li>'
            )
        items = "".join(item_parts)
        u_cnt = len(item_parts)
        groups.append(
            f'<div class="toc-g" data-mid="{m["id"]}">'
            f'<button type="button" class="toc-gh" aria-expanded="true">'
            f'<span class="toc-arrow" aria-hidden="true">▾</span>'
            f'<span class="toc-gl">{esc(m["label"])}</span>'
            f'<span class="toc-gc" data-mid-count="{m["id"]}">0/{u_cnt}</span>'
            f'<span class="toc-gt">{esc(m["title"])}</span></button>'
            f'<ul class="toc-l">{items}</ul></div>'
        )
    total_u = len(data["units"])
    return (
        '<aside class="sb" id="sb" aria-label="目录">'
        '<div class="sb-top">'
        '<input type="search" id="q" placeholder="搜索知识点、概念…" aria-label="搜索知识点">'
        '<div class="sb-prog" aria-label="阅读进度概览">'
        f'<div class="sb-prog-top"><span>阅读进度</span><span class="sb-prog-txt" id="sb-prog-txt">0 / {total_u} 节 · 0%</span></div>'
        '<div class="sb-prog-bar" aria-hidden="true"><i id="sb-prog-bar"></i></div>'
        '</div>'
        '<div class="sb-ctrl"><a class="linkbtn" href="#cover">回到路线图</a>'
        '<span><button type="button" class="linkbtn" data-expand-all>展开</button> / '
        '<button type="button" class="linkbtn" data-collapse-all>收起</button></span></div></div>'
        f'<nav class="toc" aria-label="章节导航">{"".join(groups)}'
        '<p class="toc-empty" hidden>没有匹配的章节</p></nav></aside>'
    )


_CSS_COLOR_RE = re.compile(
    r"^(?:#(?:[0-9A-Fa-f]{3}|[0-9A-Fa-f]{4}|[0-9A-Fa-f]{6}|[0-9A-Fa-f]{8})|(?:rgb|hsl)a?\(\s*[0-9.,%\s/+-]+\s*\)|[A-Za-z]{3,24})$"
)
_CSS_SLICE_RE = re.compile(
    r"^(?:\d+(?:\.\d+)?%?(?:\s+\d+(?:\.\d+)?%?){0,3})(?:\s+fill)?$"
)
_CSS_LENGTHS_RE = re.compile(
    r"^(?:\d+(?:\.\d+)?(?:px|em|rem|%))(?:\s+\d+(?:\.\d+)?(?:px|em|rem|%)){0,3}$"
)
_CSS_SINGLE_LEN_RE = re.compile(r"^\d+(?:\.\d+)?(?:px|em|rem|%)$")
_THEME_ASSET_EXTS = {".png", ".svg", ".webp"}
_REQUIRED_SLOTS = (
    "box.sage", "box.sky", "box.honey", "box.coral", "box.wood", "box.lavender",
    "arrow.sage", "arrow.sky", "arrow.honey", "arrow.coral", "arrow.wood", "arrow.loop",
)
_ALLOWED_COLOR_TOKENS = {
    "--bg", "--surface", "--paper-tint", "--paper-deep", "--line", "--line-strong",
    "--text", "--text-strong", "--muted", "--accent", "--head-unit", "--accent-tint",
    "--on-accent", "--sem-c", "--sem-n", "--sem-k", "--sem-f",
    "--green", "--green-tint", "--green-line",
    "--warn", "--warn-tint", "--warn-line",
    "--purple", "--purple-tint", "--purple-line",
    "--mark",
}
_ALLOWED_LEN_TOKENS = {"--radius"}
_SVG_SAFE_NS_RE = re.compile(
    r"""\bxmlns(?::xlink)?\s*=\s*(?:"https?://www\.w3\.org/(?:2000/svg|1999/xlink)"|'https?://www\.w3\.org/(?:2000/svg|1999/xlink)')""",
    re.I,
)
_UNSAFE_SVG_RE = re.compile(
    r"<\s*script\b|<\s*foreignObject\b|\bon[a-z]+\s*=|javascript:|https?://",
    re.I,
)


def _is_unsafe_svg(raw: bytes) -> bool:
    cleaned = _SVG_SAFE_NS_RE.sub("", raw.decode("utf-8", errors="ignore"))
    return bool(_UNSAFE_SVG_RE.search(cleaned))


def _valid_css_val(val, pat: re.Pattern) -> str | None:
    if not isinstance(val, str):
        return None
    s = val.strip()
    if not s or not pat.fullmatch(s):
        return None
    return s


def _read_theme_manifest(themes_root: Path, tid: str, report: dict) -> tuple[Path, dict] | None:
    themes_root_res = themes_root.resolve()
    tdir = (themes_root_res / tid).resolve()
    if not tdir.is_relative_to(themes_root_res) or not tdir.is_dir():
        return None
    manifest_p = (tdir / "manifest.json").resolve()
    if not manifest_p.is_relative_to(tdir) or not manifest_p.is_file():
        return None
    try:
        mf = json.loads(manifest_p.read_text(encoding="utf-8-sig"))
    except Exception as e:
        report["warnings"].append(f"主题包「{tid}」manifest 解析失败：{e}")
        return None
    if not isinstance(mf, dict):
        report["warnings"].append(f"主题包「{tid}」manifest 格式无效（必须为 JSON 对象）")
        return None
    return tdir, mf


def load_theme_pack_css(theme_id, report: dict) -> str:
    """U-09: Load a pluggable offline Theme Pack manifest and inline CSS slot variables safely."""
    themes_root = (SKILL_ROOT / "assets" / "themes").resolve()
    if theme_id is None or theme_id == "":
        tid = "the-tree"
    elif isinstance(theme_id, str):
        tid = theme_id.strip() or "the-tree"
    else:
        report["warnings"].append(f"非法 theme_pack 类型（{type(theme_id).__name__}），已回退为 the-tree")
        tid = "the-tree"

    if not re.match(r"^[A-Za-z0-9_-]+$", tid):
        report["warnings"].append(f"非法 theme_pack 名称「{tid}」，已回退为 the-tree")
        tid = "the-tree"

    loaded = _read_theme_manifest(themes_root, tid, report)
    if loaded is None:
        if tid != "the-tree":
            report["warnings"].append(f"找不到或无法加载主题素材包「{tid}」，已回退为 the-tree")
            tid = "the-tree"
            loaded = _read_theme_manifest(themes_root, tid, report)
    if loaded is None:
        return ""
    tdir, mf = loaded
    sv = mf.get("schemaVersion", 1)
    if sv not in (1, "1"):
        report["warnings"].append(f"主题包「{tid}」schemaVersion={sv!r} 超出当前支持的 v1，将尽力按 v1 槽位兼容加载")

    fallback_loaded = None if tid == "the-tree" else _read_theme_manifest(themes_root, "the-tree", report)

    decls: list[str] = []
    dark_decls: list[str] = []
    tokens_obj = mf.get("tokens") if isinstance(mf.get("tokens"), dict) else {}
    for bucket, target_list in ((tokens_obj.get("light"), decls), (tokens_obj.get("dark"), dark_decls)):
        if not isinstance(bucket, dict):
            continue
        for tk, tv in bucket.items():
            if tk in _ALLOWED_COLOR_TOKENS:
                ok_v = _valid_css_val(tv, _CSS_COLOR_RE)
                if ok_v is None:
                    report["errors"].append(f"主题包「{tid}」颜色 Token {tk} 值非法：{tv!r}")
                else:
                    target_list.append(f"{tk}:{ok_v}")
            elif tk in _ALLOWED_LEN_TOKENS:
                ok_v = _valid_css_val(tv, _CSS_SINGLE_LEN_RE)
                if ok_v is None:
                    report["errors"].append(f"主题包「{tid}」尺寸 Token {tk} 值非法：{tv!r}")
                else:
                    target_list.append(f"{tk}:{ok_v}")
    b9 = mf.get("box9Slice") if isinstance(mf.get("box9Slice"), dict) else {}
    a3 = mf.get("arrow3Slice") if isinstance(mf.get("arrow3Slice"), dict) else {}
    for prop, raw_val, pat in (
        ("--box-9-slice", b9.get("slice"), _CSS_SLICE_RE),
        ("--box-9-width", b9.get("width"), _CSS_LENGTHS_RE),
        ("--box-9-bw", b9.get("borderWidth"), _CSS_LENGTHS_RE),
        ("--arr-3-slice", a3.get("slice"), _CSS_SLICE_RE),
        ("--arr-3-head", a3.get("headWidth"), _CSS_SINGLE_LEN_RE),
        ("--arr-3-tail", a3.get("tailWidth"), _CSS_SINGLE_LEN_RE),
        ("--arr-3-h", a3.get("height"), _CSS_SINGLE_LEN_RE),
    ):
        if raw_val is None:
            continue
        ok_val = _valid_css_val(raw_val, pat)
        if ok_val is None:
            report["errors"].append(f"主题包「{tid}」配置项 {prop} 含有非法 CSS 值：{raw_val!r}")
        else:
            decls.append(f"{prop}:{ok_val}")

    def resolve_slot_file(base_dir: Path, rel_val) -> Path | None:
        if not isinstance(rel_val, str) or not rel_val.strip():
            return None
        fp = (base_dir / rel_val).resolve()
        if not fp.is_relative_to(base_dir):
            report["errors"].append(f"主题包槽位路径越界，已拒绝：{rel_val}")
            return None
        if fp.suffix.lower() not in _THEME_ASSET_EXTS:
            report["errors"].append(f"主题包槽位文件类型不允许：{rel_val}")
            return None
        if not fp.is_file():
            return None
        return fp

    slots = mf.get("slots") if isinstance(mf.get("slots"), dict) else {}
    fb_dir, fb_slots = (fallback_loaded[0], fallback_loaded[1].get("slots") or {}) if fallback_loaded else (None, {})
    all_slot_keys = list(slots.keys())
    for req_k in _REQUIRED_SLOTS:
        if req_k not in slots:
            all_slot_keys.append(req_k)

    missing_boxes: list[str] = []
    file_var_map: dict[Path, str] = {}
    for slot_key in all_slot_keys:
        if not re.match(r"^[a-z0-9._-]+$", str(slot_key)):
            continue
        css_var = "--slot-" + str(slot_key).replace(".", "-")
        fp = resolve_slot_file(tdir, slots.get(slot_key))
        if fp is None and fb_dir is not None and slot_key in fb_slots:
            fp = resolve_slot_file(fb_dir, fb_slots.get(slot_key))
            if fp is not None:
                report["warnings"].append(f"主题包「{tid}」缺少槽位 {slot_key}，已自动回退到 the-tree 素材")
        if fp is None:
            if slot_key in _REQUIRED_SLOTS:
                report["warnings"].append(f"主题包「{tid}」缺少核心槽位 {slot_key}")
            if str(slot_key).startswith("box."):
                missing_boxes.append(str(slot_key)[4:])
            continue
        if fp not in file_var_map:
            raw = fp.read_bytes()
            ext = fp.suffix.lower()
            if ext == ".svg" and _is_unsafe_svg(raw):
                report["errors"].append(f"主题包「{tid}」SVG 素材包含不安全脚本或外链：{fp.name}")
                continue
            mime = "image/svg+xml" if ext == ".svg" else ("image/webp" if ext == ".webp" else "image/png")
            b64 = base64.b64encode(raw).decode("ascii")
            decls.append(f'{css_var}:url("data:{mime};base64,{b64}")')
            file_var_map[fp] = css_var
        else:
            decls.append(f"{css_var}:var({file_var_map[fp]})")

    extra = ""
    if missing_boxes:
        sel = ",".join(f".slot-box.{c}" for c in missing_boxes)
        extra += f"{sel}{{border-image:none;border:1.5px solid var(--line-strong);border-radius:12px;background:var(--paper-tint);padding:10px 14px}}"
    if dark_decls:
        d_body = ";".join(dark_decls)
        extra += (
            f':root[data-theme="dark"]{{{d_body}}}'
            f'@media (prefers-color-scheme:dark){{:root:not([data-theme="light"]){{{d_body}}}}}'
        )
    if tid == "sketch-board":
        extra += (
            ':root[data-theme="dark"] .slot-box{border-style:dashed;border-radius:10px}'
            ':root[data-theme="dark"] .zz-arr,:root[data-theme="dark"] .zz-loop-art{filter:invert(.88)}'
            '@media (prefers-color-scheme:dark){'
            ':root:not([data-theme="light"]) .slot-box{border-style:dashed;border-radius:10px}'
            ':root:not([data-theme="light"]) .zz-arr,'
            ':root:not([data-theme="light"]) .zz-loop-art{filter:invert(.88)}}'
        )
    elif tid == "editorial-ink":
        extra += (
            ':root[data-theme="dark"] .slot-box{border-width:1.2px;border-radius:6px}'
            ':root[data-theme="dark"] .zz-arr,:root[data-theme="dark"] .zz-loop-art{filter:invert(.86)}'
            '@media (prefers-color-scheme:dark){'
            ':root:not([data-theme="light"]) .slot-box{border-width:1.2px;border-radius:6px}'
            ':root:not([data-theme="light"]) .zz-arr,'
            ':root:not([data-theme="light"]) .zz-loop-art{filter:invert(.86)}}'
        )
    return (":root{" + ";".join(decls) + "}" + extra) if (decls or extra) else ""


def _chunk_stages(mods: list[dict]) -> list[list[dict]]:
    """Split modules into balanced visual rows (max 4 stages/row, avoiding lonely 1-item tail when possible)."""
    n = len(mods)
    if n <= 4:
        return [mods] if mods else []
    if n == 5:
        return [mods[:3], mods[3:]]
    if n == 6:
        return [mods[:3], mods[3:]]
    rows: list[list[dict]] = []
    i = 0
    while i < n:
        rem = n - i
        if rem == 5:
            rows.append(mods[i : i + 3])
            rows.append(mods[i + 3 :])
            break
        rows.append(mods[i : i + 4])
        i += 4
    return rows


def _short_unit_sub(u: dict, tail: str) -> str:
    if tail:
        return tail if len(tail) <= 44 else tail[:43] + "…"
    raw = R.plain(u.get("summary_html") or u.get("summary") or "")
    if not raw:
        return ""
    first_clause = re.split(r"[。！？；;]", raw)[0].strip()
    s = first_clause or raw
    return s if len(s) <= 44 else s[:43] + "…"


def build_cover(data, intro_html):
    cfg = data["cfg"]
    kicker = f'<div class="cover-k">{esc(cfg["subtitle"])}</div>' if cfg.get("subtitle") else ""
    units_map = {u["id"]: u for u in data["units"]}
    mods = data["modules"]
    stage_colors = ("sage", "sky", "honey", "coral", "wood", "lavender")
    row_htmls = []
    global_idx = 0
    stage_rows = _chunk_stages(mods)
    for row_idx, row_mods in enumerate(stage_rows):
        cols = []
        for pos_in_row, m in enumerate(row_mods):
            col_name = stage_colors[global_idx % len(stage_colors)]
            arr_name = col_name if col_name in ("sage", "sky", "honey", "coral") else "wood"
            global_idx += 1
            num_txt = _fmt_mod_num(m["code"])
            u_ids = [uid for uid in m["units"] if uid in units_map]
            u_cnt = len(u_ids)
            item_htmls = []
            for uid in u_ids:
                u = units_map[uid]
                main_t, sub_t = _split_toc_title(u["title"])
                sub_txt = _short_unit_sub(u, sub_t)
                sub_el = f'<span class="cr-sub">→ {esc(sub_txt)}</span>' if sub_txt else ""
                item_htmls.append(
                    f'<a class="cr-item" href="#u-{esc(uid)}" data-cr-uid="{esc(uid)}">'
                    f'<span class="cr-dot todo" aria-hidden="true"></span>'
                    f'<span class="cr-item-body"><span class="cr-item-t">'
                    f'<span class="cr-u-code">{esc(u["code"])}</span> {esc(main_t)}</span>'
                    f'{sub_el}</span></a>'
                )
            cols.append(
                f'<div class="cr-col">'
                f'<a class="slot-box {col_name} cr-stage-box rm-n" href="#mod-{esc(m["id"])}" data-mid="{esc(m["id"])}">'
                f'<span class="cr-stage-top">'
                f'<span class="cr-stage-num">{esc(num_txt)} · {esc(m["label"])}</span>'
                f'<span class="rm-cnt">{u_cnt} 节</span></span>'
                f'<span class="cr-stage-title">{esc(m["title"])}</span>'
                f'</a>'
                f'<div class="cr-branch-list">{"".join(item_htmls)}</div>'
                f'</div>'
            )
            if pos_in_row < len(row_mods) - 1:
                cols.append(
                    f'<div class="cr-arr-col" aria-hidden="true">'
                    f'<div class="zz-arr zz-arr-{arr_name}"></div></div>'
                )
        row_htmls.append(f'<div class="cr-row" style="--cr-n:{len(row_mods)}">{"".join(cols)}</div>')
        if row_idx < len(stage_rows) - 1:
            next_first = stage_rows[row_idx + 1][0]
            row_htmls.append(
                f'<div class="cr-row-bridge" aria-hidden="true">'
                f'<span class="cr-bridge-line"></span>'
                f'<span class="cr-bridge-lbl">↓ 承接进入 · {esc(_fmt_mod_num(next_first["code"]))} {esc(next_first["title"])}</span>'
                f'<span class="cr-bridge-line"></span></div>'
            )

    total_u = len(data["units"])
    route_board = (
        '<section class="rm-board" aria-label="全书逻辑思考路线">'
        '<div class="rm-head">'
        '<div><span class="rm-head-t">全书逻辑思考路线</span>'
        '<span class="rm-head-hint">上框定主轴 · 下展直达核心机制</span></div>'
        f'<div class="cr-legend" id="cr-legend" aria-label="阅读进度图例">'
        f'<span><i class="cr-dot done"></i>已读 (<b id="cr-cnt-done">0</b>)</span>'
        f'<span><i class="cr-dot prog"></i>在读 (<b id="cr-cnt-prog">0</b>)</span>'
        f'<span><i class="cr-dot todo"></i>待学 (<b id="cr-cnt-todo">{total_u}</b>)</span>'
        f'</div></div>'
        f'<nav class="cr-board-rows" aria-label="学习思考路线">{"".join(row_htmls)}</nav></section>'
    )
    first_uid = data["units"][0]["id"] if data["units"] else ""
    meta_bits = [f'共 {len(data["modules"])} 个模块 · {len(data["units"])} 节']
    if data["total_checks"]:
        meta_bits.append(f'{data["total_checks"]} 个自检折叠问答')
    if data["sources"]:
        src_names = "、".join(esc(s.get("short") or sid) for sid, s in data["sources"].items())
        meta_bits.append(f"依据：{src_names}")
    legend = (
        '<div class="cover-legend" aria-label="色彩层级图例">'
        '<span class="lg-lbl">阅读色阶</span>'
        '<span class="sem-c">核心概念 / 英文缩写</span>'
        '<span class="sem-n">重要名词与政策</span>'
        '<mark class="k">必背结论（默写遮罩）</mark>'
        '<span class="warn-t">易错与风险</span>'
        '<span class="sem-f">公式与指标</span>'
        '</div>'
    )
    one_liner_html = ""
    if cfg.get("one_liner"):
        one_liner_html = (
            '<div class="cover-chain" aria-label="全书逻辑主线">'
            '<span class="chain-lbl">一句话主线</span>'
            f'<p class="chain-txt">{esc(cfg["one_liner"])}</p></div>'
        )
    intro_block = f'<div class="cover-intro prose">{intro_html}</div>' if intro_html.strip() else ""
    start_btn = f'<a class="btn primary" href="#u-{esc(first_uid)}">开始阅读 ↓</a>' if first_uid else ""
    return (
        f'<header class="cover" id="cover">{kicker}'
        f'<h1>{esc(cfg["title"])}</h1>'
        f'{one_liner_html}'
        f'{intro_block}'
        f'{legend}'
        f'{route_board}'
        f'<div class="cover-foot"><span class="muted">{" · ".join(meta_bits)}</span>'
        f'{start_btn}</div></header>'
    )


def build_stream(data):
    """Render all chapters and units as one continuous, uninterrupted book stream."""
    units_map = {u["id"]: u for u in data["units"]}
    all_units = data["units"]
    n_total = len(all_units)
    pos_map = {u["id"]: idx + 1 for idx, u in enumerate(all_units)}

    sections = []
    for m in data["modules"]:
        num_txt = _fmt_mod_num(m["code"])
        u_cnt = len([u for u in m["units"] if u in units_map])
        sub = f'<p class="ch-sub">{esc(m["subtitle"])}</p>' if m["subtitle"] else ""
        ch_head = (
            f'<header class="ch-head" id="mod-{m["id"]}">'
            f'<div class="ch-num" aria-hidden="true">{esc(num_txt)}</div>'
            f'<div class="ch-main">'
            f'<div class="ch-meta"><span class="ch-label">{esc(m["label"])}</span>'
            f'<span class="ch-cnt">本章共 {u_cnt} 节</span></div>'
            f'<h2>{esc(m["title"])}</h2>{sub}</div></header>'
        )
        arts = []
        for uid in m["units"]:
            u = units_map.get(uid)
            if not u:
                continue
            pos = pos_map[uid]
            meta = u["meta"]
            bits = [f'第 {pos} / {n_total} 节']
            if meta.get("minutes"):
                bits.append(f'约 {esc(meta["minutes"])} 分钟')
            if u["src_text"]:
                bits.append(f'参考：{esc(u["src_text"])}')
            prereq = ""
            if u["prereq"]:
                links = "、".join(
                    f'<a class="ulink" href="#u-{p}">{esc(units_map[p]["code"])} {esc(units_map[p]["title"])}</a>'
                    for p in u["prereq"] if p in units_map
                )
                if links:
                    prereq = f'<span class="u-pre">前置：{links}</span>'
            arts.append(
                f'<article class="unit" id="u-{uid}" data-uid="{uid}">'
                f'<header class="u-h">'
                f'<div class="u-kicker"><span class="u-code">{esc(u["code"])}</span>'
                f'<span class="u-meta-txt">{" · ".join(bits)}</span>{prereq}</div>'
                f'<h3 class="u-t">{esc(u["title"])}</h3>'
                f'<p class="u-sum">{u["summary_html"]}</p></header>'
                f'<div class="u-body prose">{u["html"]}</div></article>'
            )
        sections.append(f'<section class="chapter">{ch_head}{"".join(arts)}</section>')
    return "".join(sections)


def assemble(data, workspace: Path, course_dir: Path) -> str:
    cfg = data["cfg"]
    report = data["report"]
    octx = R.Ctx("overview", course_dir, {u["id"]: u["title"] for u in data["units"]}, data["sources"], report)
    intro_html = R.render(cfg.get("intro", ""), octx)
    assets = SKILL_ROOT / "assets"
    tpl = (assets / "template.html").read_text(encoding="utf-8")
    css = (assets / "style.css").read_text(encoding="utf-8")
    js = (assets / "runtime.js").read_text(encoding="utf-8")
    theme = cfg.get("theme") if isinstance(cfg.get("theme"), dict) else {}
    theme_css = ""
    raw_accent = theme.get("accent")
    if raw_accent is not None and raw_accent != "":
        ok_accent = _valid_css_val(raw_accent, _CSS_COLOR_RE)
        if ok_accent is None:
            report["errors"].append(f"course.json 的 theme.accent 含有非法 CSS 颜色值：{raw_accent!r}")
        else:
            theme_css = f":root{{--accent:{ok_accent}}}"
    raw_pack = cfg.get("theme_pack")
    if raw_pack is None:
        raw_pack = theme.get("pack")
    theme_pack_css = load_theme_pack_css(raw_pack, report)

    payload = {
        "id": cfg["id"],
        "title": cfg["title"],
        "version": str(cfg.get("version", "")),
        "mode": cfg.get("mode", "standard"),
        "modules": [
            {
                "id": m["id"],
                "code": m["code"],
                "label": m["label"],
                "title": m["title"],
                "units": m["units"],
            }
            for m in data["modules"]
        ],
        "units": [
            {
                "id": u["id"],
                "code": u["code"],
                "title": u["title"],
                "mod": u["module"],
                "minSec": max(8, min(25, round(len(u["text"]) / 180))),
                "search": (u["title"] + " " + u["summary"] + " " + " ".join(u["tags"]) + " " + u["text"]).lower(),
            }
            for u in data["units"]
        ],
    }
    digest = hashlib.sha256(json.dumps(payload, ensure_ascii=False, sort_keys=True).encode("utf-8")).hexdigest()[:10]
    built = datetime.datetime.now().strftime("%Y-%m-%d %H:%M")

    fav_tag, logo_tag = load_brand_icons()
    bilingual_on = (cfg.get("mode") == "bilingual-en") or bool(cfg.get("bilingual_toggle"))
    en_btn = (
        '<button type="button" class="tb-btn" id="btn-en" aria-pressed="false" '
        'title="纯英考场视野：隐藏双语专业词的中文释义，点击单个术语可临时偷看">'
        '英考<span class="hide-s">视野</span></button>'
    ) if bilingual_on else ""
    has_vocab = any(u["ctx"].labs.get("vocab") for u in data["units"])
    vocab_btn = (
        '<button type="button" class="tb-btn" id="btn-vocab-only" aria-pressed="false" '
        'title="仅看生词：全书只显示已打勾标记的生词，再次点击恢复全部">'
        '<span><span class="hide-s">仅看</span>生词</span><span class="vb-cnt" id="vocab-total">0</span></button>'
    ) if has_vocab else ""

    src_foot = ""
    if data["sources"]:
        items = "；".join(f'{esc(s.get("short") or sid)}：{esc(s.get("title", ""))}' for sid, s in data["sources"].items())
        src_foot = f'<div class="foot-src">资料依据：{items}</div>'
    footer = (
        f'<footer class="foot">{src_foot}'
        f'<div>{esc(cfg["title"])}{" · v" + esc(cfg["version"]) if cfg.get("version") else ""}'
        f'{" · " + esc(cfg["author"]) if cfg.get("author") else ""} · 构建于 {built} · {digest} · 知枝 study-handbook {esc(skill_version())}</div></footer>'
    )

    main = build_cover(data, intro_html) + build_stream(data) + footer
    data_json = R._safe_json_for_script(payload)
    repl = {
        "{{LANG}}": esc(cfg.get("lang", "zh-CN")),
        "{{TITLE}}": esc(cfg["title"]),
        "{{DESC}}": esc(cfg.get("subtitle", "")),
        "{{ID}}": cfg["id"],
        "<!--{{FAVICON}}-->": fav_tag,
        "<!--{{LOGO}}-->": logo_tag,
        "/*{{CSS}}*/": css + "\n" + theme_pack_css + theme_css,
        "<!--{{EN_BTN}}-->": en_btn,
        "<!--{{VOCAB_BTN}}-->": vocab_btn,
        "<!--{{SIDEBAR}}-->": build_sidebar(data),
        "<!--{{MAIN}}-->": main,
        "{{DATA}}": data_json,
        "/*{{JS}}*/": js,
    }
    pattern = re.compile("|".join(re.escape(k) for k in repl))
    out = pattern.sub(lambda m: repl[m.group(0)], tpl)
    data["digest"] = digest
    return out


def build(path: Path, output: Path | None = None, quiet: bool = False) -> dict:
    workspace, course_dir = locate(path)
    data = load_course(course_dir)
    report = data["report"]
    result = {"workspace": workspace, "course_dir": course_dir, "report": report, "out": None, "data": data}
    if report["errors"]:
        return result
    render_units(data, course_dir)
    html_text = assemble(data, workspace, course_dir)
    if output is None:
        name = safe_filename(data["cfg"].get("output_name") or data["cfg"]["title"])
        output = workspace / "dist" / f"{name}.html"
    if report["errors"]:
        return result
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(html_text, encoding="utf-8")
    result["out"] = output.resolve()
    result["size"] = output.stat().st_size
    return result


def print_report(result: dict):
    rep = result["report"]
    for e in rep["errors"]:
        print(f"  ✗ 错误  {e}")
    for w in rep["warnings"]:
        print(f"  ! 警告  {w}")


def main():
    utf8_stdout()
    ap = argparse.ArgumentParser(description="Build an offline single-file study handbook")
    ap.add_argument("path", help="工作区目录（含 course/）或 course/ 目录")
    ap.add_argument("-o", "--output", help="输出 HTML 路径")
    ap.add_argument("--quiet", action="store_true")
    a = ap.parse_args()
    res = build(Path(a.path), Path(a.output) if a.output else None, a.quiet)
    print_report(res)
    rep = res["report"]
    if rep["errors"]:
        print(f"构建失败：{len(rep['errors'])} 个错误，{len(rep['warnings'])} 个警告。修正 course/ 下的源文件后重试。")
        sys.exit(1)
    d = res["data"]
    print(f"构建完成：{len(d['units'])} 节 / {len(d['modules'])} 模块 / {d['total_checks']} 个自检问答 / {len(d['glossary'])} 个术语，"
          f"{res['size'] / 1024:.0f} KB，{len(rep['warnings'])} 个警告")
    print(f"输出：{res['out']}")


if __name__ == "__main__":
    main()
