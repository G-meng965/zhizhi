"""Markdown-like renderer for 知枝 · study-handbook v2.2 unit files. Standard library only.

Syntax reference: ../references/authoring.md, ../references/components.md, ../references/bilingual-exam.md
"""
from __future__ import annotations

import base64
import hashlib
import html
import json
import mimetypes
import os
import re
import shutil
import subprocess
from itertools import zip_longest
from pathlib import Path

CALLOUTS = {
    "def": "规范定义",
    "key": "核心结论",
    "warn": "易错提醒",
    "tip": "理解提示",
    "analogy": "白话类比",
    "mnemonic": "记忆口诀",
    "example": "案例拆解",
    "note": "拓展补充",
    "exam": "考法提示",
    "summary": "本节小结",
}
CALC_HELPERS = {"modPow", "gcd", "modInv", "isPrime", "hash", "big", "codes"}

LIST_RE = re.compile(r"^(\s*)([-*+]|\d+[.)])\s+(.*)$")
DIR_RE = re.compile(r"^(:{3,})\s*([A-Za-z][\w-]*)\s*(.*?)\s*$")
FENCE_RE = re.compile(r"^\s*(```|~~~)(.*)$")
RAW_START_RE = re.compile(r"^<(svg|div|table|figure|details|section|img|iframe|video|audio|ul|ol|p)\b", re.I)
IDENT_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*$")
CJK = r"\u2e80-\u9fff\uf900-\ufaff\uff00-\uffef\u3000-\u303f"


def esc(s) -> str:
    return html.escape(str(s), quote=True)


def plain(fragment: str) -> str:
    """Strip tags and collapse whitespace (for search index / summaries)."""
    fragment = re.sub(r"<script\b.*?</script>", " ", fragment, flags=re.S | re.I)
    text = re.sub(r"<[^>]+>", " ", fragment)
    return re.sub(r"\s+", " ", html.unescape(text)).strip()


class Ctx:
    """Per-unit rendering context; collects terms, sources, links, checks and diagnostics."""

    def __init__(self, uid, base_dir, unit_titles, sources, report):
        self.uid = uid
        self.base_dir = Path(base_dir)
        self.unit_titles = unit_titles
        self.sources = sources
        self.report = report
        self.terms: list[tuple[str, str, str]] = []
        self.seen_terms: set[str] = set()
        self.srcs: list[str] = []
        self.links: list[str] = []
        self.checks: int = 0
        self.n = 0
        self.qn = 0
        self.img_bytes = 0
        self.labs: dict[str, int] = {}

    def nid(self, prefix="b"):
        self.n += 1
        return f"{self.uid}-{prefix}{self.n}"

    def warn(self, msg):
        self.report["warnings"].append(f"[{self.uid}] {msg}")

    def error(self, msg):
        self.report["errors"].append(f"[{self.uid}] {msg}")

    def lab(self, kind):
        self.labs[kind] = self.labs.get(kind, 0) + 1


# ---------------------------------------------------------------- inline

def split_pipes(s: str, maxsplit: int = -1) -> list[str]:
    """Split on | but not inside [[...]], `code`, or when escaped as \\|."""
    parts, buf, depth, code, i = [], [], 0, False, 0
    while i < len(s):
        ch = s[i]
        if ch == "\\" and i + 1 < len(s) and s[i + 1] == "|":
            buf.append("|")
            i += 2
            continue
        if ch == "`":
            code = not code
        elif not code and s.startswith("[[", i):
            depth += 1
            buf.append("[[")
            i += 2
            continue
        elif not code and depth and s.startswith("]]", i):
            depth -= 1
            buf.append("]]")
            i += 2
            continue
        if ch == "|" and not code and depth == 0 and (maxsplit < 0 or len(parts) < maxsplit):
            parts.append("".join(buf))
            buf = []
        else:
            buf.append(ch)
        i += 1
    parts.append("".join(buf))
    return parts


def src_chip(s: str, ctx: Ctx) -> str:
    s = s.strip()
    if not s:
        return ""
    ctx.srcs.append(s)
    first = s.split()[0]
    src = ctx.sources.get(first)
    if ctx.sources and src is None:
        ctx.warn(f"来源未在 course.json 的 sources 中登记：{first}")
    if src:
        label = (src.get("short") or first) + s[len(first):]
        title = src.get("title", "")
    else:
        label, title = s, ""
    return f'<span class="src" title="{esc(title)}">{esc(label.strip())}</span>'


ALLOWED_IMG_EXTS = {".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".avif"}


def _safe_json_for_script(obj) -> str:
    return (
        json.dumps(obj, ensure_ascii=False)
        .replace("<", "\\u003c")
        .replace(">", "\\u003e")
        .replace("\u2028", "\\u2028")
        .replace("\u2029", "\\u2029")
    )


def _image(path: str, alt: str, ctx: Ctx) -> str:
    if re.match(r"^(https?:)?//", path):
        ctx.warn(f"外部图片在断网时无法显示，建议下载到 course/assets/：{path}")
        return f'<img src="{esc(path)}" alt="{esc(alt)}" loading="lazy">'
    if path.startswith("data:"):
        return f'<img src="{esc(path)}" alt="{esc(alt)}">'
    base_res = ctx.base_dir.resolve()
    p = (ctx.base_dir / path).resolve()
    if not p.is_relative_to(base_res):
        ctx.error(f"图片路径超出课程目录边界，已拒绝内联：{path}")
        return f'<span class="missing">[越界图片：{esc(path)}]</span>'
    if p.suffix.lower() not in ALLOWED_IMG_EXTS:
        ctx.error(f"不支持内联该文件类型作为图片：{path}")
        return f'<span class="missing">[非法图片类型：{esc(path)}]</span>'
    if not p.is_file():
        ctx.error(f"图片不存在：{path}（路径相对 course/ 目录）")
        return f'<span class="missing">[缺图：{esc(path)}]</span>'
    data = p.read_bytes()
    ctx.img_bytes += len(data)
    if len(data) > 400_000:
        ctx.warn(f"图片较大（{len(data) // 1024} KB），建议压缩或缩小：{path}")
    mime = "image/svg+xml" if p.suffix.lower() == ".svg" else (mimetypes.guess_type(p.name)[0] or "application/octet-stream")
    b64 = base64.b64encode(data).decode("ascii")
    return f'<img src="data:{mime};base64,{b64}" alt="{esc(alt)}" loading="lazy">'


def _term_or_link(inner: str, ctx: Ctx) -> str:
    inner = inner.strip()
    if inner.startswith("#"):
        uid, _, label = inner[1:].partition("|")
        uid, label = uid.strip(), label.strip()
        ctx.links.append(uid)
        if uid not in ctx.unit_titles:
            ctx.error(f"链接到不存在的单元：{uid}")
        text = inline(label, ctx) if label else esc(ctx.unit_titles.get(uid, uid))
        return f'<a class="ulink" href="#u-{esc(uid)}">{text}</a>'
    parts = [p.strip() for p in split_pipes(inner)]
    if len(parts) >= 3:
        abbr, zh, en = parts[0], parts[1], parts[2]
    elif len(parts) == 2:
        abbr, zh, en = "", parts[0], parts[1]
    else:
        abbr, zh, en = parts[0], "", ""
    key = (abbr or zh).lower()
    ctx.terms.append((abbr, zh, en))
    first = key not in ctx.seen_terms
    ctx.seen_terms.add(key)
    if not first or (not zh and not en) or (not abbr and not en):
        label = abbr or zh
        return f'<span class="term-s" data-term="{esc(key)}">{esc(label)}</span>'
    top = f"<b>{esc(abbr)}</b>" if abbr else ""
    if zh:
        top += f'<span class="t-zh">{esc(zh)}</span>'
    sub = f'<span class="t-en">{esc(en)}</span>' if en else ""
    cls = "term term-bi" if (not abbr and zh and en) else "term"
    return f'<span class="{cls}" data-term="{esc(key)}"><span class="t-top">{top}</span>{sub}</span>'


def inline(text: str, ctx: Ctx) -> str:
    store: list[str] = []

    def ph(s: str) -> str:
        store.append(s)
        return f"\x00{len(store) - 1}\x00"

    text = re.sub(r"`([^`\n]+)`", lambda m: ph(f"<code>{esc(m.group(1))}</code>"), text)
    text = re.sub(r"\[\[(.+?)\]\]", lambda m: ph(_term_or_link(m.group(1), ctx)), text)
    text = re.sub(r"\{src:\s*([^}]*)\}", lambda m: ph(src_chip(m.group(1), ctx)), text)
    text = re.sub(r"!\[([^\]]*)\]\(([^)\s]+)\)", lambda m: ph(_image(m.group(2), m.group(1), ctx)), text)

    def link(m):
        label, url = m.group(1), m.group(2)
        extra = "" if url.startswith("#") else ' target="_blank" rel="noopener"'
        return ph(f'<a href="{esc(url)}"{extra}>{inline(label, ctx)}</a>')

    text = re.sub(r"\[([^\]]+)\]\(([^)\s]+)\)", link, text)
    text = html.escape(text, quote=False)
    text = re.sub(r"&lt;(/?)(br|sub|sup|small|u|kbd|b|i|s)\s*/?&gt;", r"<\1\2>", text, flags=re.I)
    text = re.sub(r"\*\*(.+?)\*\*", r"<strong>\1</strong>", text)
    text = re.sub(r"==(.+?)==", r'<mark class="k">\1</mark>', text)
    text = re.sub(r"!!(.+?)!!", r'<span class="warn-t">\1</span>', text)
    text = re.sub(r"%%(.+?)%%", r'<span class="sem-c">\1</span>', text)
    text = re.sub(r"@@(.+?)@@", r'<span class="sem-n">\1</span>', text)
    text = re.sub(r"\^\^(.+?)\^\^", r'<span class="sem-f">\1</span>', text)
    text = re.sub(r"(?<![*A-Za-z0-9])\*(?=\S)(.+?)(?<=\S)\*(?![*A-Za-z0-9])", r"<em>\1</em>", text)
    text = re.sub(r"(?<!\^)\^([^\s^]+)\^(?!\^)", r"<sup>\1</sup>", text)
    for _ in range(3):
        if "\x00" not in text:
            break
        text = re.sub(r"\x00(\d+)\x00", lambda m: store[int(m.group(1))], text)
    return text


def join_lines(lines: list[str]) -> str:
    out = lines[0]
    for line in lines[1:]:
        if re.search(f"[{CJK}]$", out) and re.match(f"[{CJK}]", line):
            out += line
        else:
            out += " " + line
    return out


# ---------------------------------------------------------------- blocks

def _indent(line: str) -> int:
    line = line.expandtabs(4)
    return len(line) - len(line.lstrip(" "))


def _dedent(lines: list[str]) -> list[str]:
    lines = [l.expandtabs(4) for l in lines]
    ind = min((_indent(l) for l in lines if l.strip()), default=0)
    return [l[ind:] if l.strip() else "" for l in lines]


def parse_list(lines, i, ctx):
    m = LIST_RE.match(lines[i])
    base = _indent(lines[i])
    ordered = m.group(2)[0].isdigit()
    start = int(re.match(r"\d+", m.group(2)).group()) if ordered else 1
    items: list[list[str]] = []
    n = len(lines)
    while i < n:
        line = lines[i].expandtabs(4)
        if not line.strip():
            j = i + 1
            while j < n and not lines[j].strip():
                j += 1
            if j < n and items:
                nm = LIST_RE.match(lines[j])
                if _indent(lines[j]) > base or (nm and _indent(lines[j]) == base and nm.group(2)[0].isdigit() == ordered):
                    items[-1].append("")
                    i = j
                    continue
            break
        mm = LIST_RE.match(line)
        ci = _indent(line)
        if mm and base <= ci <= base + 1:
            if mm.group(2)[0].isdigit() != ordered:
                break
            items.append([mm.group(3)])
            i += 1
            continue
        if ci > base and items:
            items[-1].append(line)
            i += 1
            continue
        break
    lis = []
    for it in items:
        head = inline(it[0], ctx)
        rest = [l for l in it[1:]]
        child = blocks(_dedent(rest), ctx) if any(l.strip() for l in rest) else ""
        lis.append(f"<li>{head}{child}</li>")
    tag = "ol" if ordered else "ul"
    st = f' start="{start}"' if ordered and start != 1 else ""
    return f"<{tag}{st}>{''.join(lis)}</{tag}>", i


def table(rows, ctx):
    def cells(r):
        r = r.strip()
        if r.startswith("|"):
            r = r[1:]
        if r.endswith("|") and not r.endswith("\\|"):
            r = r[:-1]
        return [c.strip() for c in split_pipes(r)]

    head = cells(rows[0])
    aligns = []
    for c in cells(rows[1]):
        c = c.strip()
        aligns.append("center" if c.startswith(":") and c.endswith(":") else "right" if c.endswith(":") else "")

    def attr(k):
        a = aligns[k] if k < len(aligns) else ""
        return ' style="text-align:%s"' % a if a else ""

    out = ['<div class="tbl"><table><thead><tr>']
    for k, c in enumerate(head):
        out.append(f"<th{attr(k)}>{inline(c, ctx)}</th>")
    out.append("</tr></thead><tbody>")
    for r in rows[2:]:
        out.append("<tr>")
        for k, c in enumerate(cells(r)):
            out.append(f"<td{attr(k)}>{inline(c, ctx)}</td>")
        out.append("</tr>")
    out.append("</tbody></table></div>")
    return "".join(out)


def blocks(lines: list[str], ctx: Ctx) -> str:
    out: list[str] = []
    para: list[str] = []
    i, n = 0, len(lines)

    def flush():
        if para:
            out.append("<p>" + inline(join_lines(para), ctx) + "</p>")
            para.clear()

    while i < n:
        line = lines[i]
        s = line.strip()
        if not s:
            flush()
            i += 1
            continue
        m = FENCE_RE.match(line)
        if m:
            flush()
            fence = m.group(1)
            j, buf = i + 1, []
            while j < n and not lines[j].strip().startswith(fence):
                buf.append(lines[j])
                j += 1
            out.append(f"<pre><code>{esc(chr(10).join(_dedent(buf)))}</code></pre>")
            i = j + 1
            continue
        m = DIR_RE.match(s)
        if m:
            flush()
            colons, typ, arg = m.group(1), m.group(2).lower(), m.group(3)
            j, body = i + 1, []
            while j < n and lines[j].strip() != colons:
                body.append(lines[j])
                j += 1
            if j >= n:
                ctx.error(f"“{colons}{typ}” 块没有闭合（需要单独一行 {colons}），起始内容：{s[:30]}")
            out.append(directive(typ, arg, body, ctx))
            i = j + 1
            continue
        if re.fullmatch(r":{3,}", s):
            ctx.warn(f"多余的闭合标记 {s}（可能是块嵌套时冒号数量不对）")
            i += 1
            continue
        m = re.match(r"^(#{1,6})\s+(.*)$", s)
        if m:
            flush()
            lvl = min(4, max(2, len(m.group(1))))
            out.append(f"<h{lvl}>{inline(m.group(2), ctx)}</h{lvl}>")
            i += 1
            continue
        if re.fullmatch(r"(-{3,}|\*{3,}|_{3,})", s):
            flush()
            out.append("<hr>")
            i += 1
            continue
        if s.startswith("|") and i + 1 < n and re.match(r"^\s*\|?\s*:?-{2,}", lines[i + 1]):
            flush()
            j, rows = i, []
            while j < n and lines[j].strip().startswith("|"):
                rows.append(lines[j].strip())
                j += 1
            out.append(table(rows, ctx))
            i = j
            continue
        if s.startswith(">"):
            flush()
            j, buf = i, []
            while j < n and lines[j].strip().startswith(">"):
                buf.append(re.sub(r"^\s*>\s?", "", lines[j]))
                j += 1
            out.append("<blockquote>" + blocks(buf, ctx) + "</blockquote>")
            i = j
            continue
        if RAW_START_RE.match(s):
            flush()
            j, buf = i, []
            if s.lower().startswith("<svg"):
                while j < n:
                    buf.append(lines[j])
                    j += 1
                    if "</svg>" in buf[-1].lower():
                        break
            else:
                while j < n and lines[j].strip():
                    buf.append(lines[j])
                    j += 1
            out.append("\n".join(buf))
            i = j
            continue
        if LIST_RE.match(line):
            flush()
            h, i = parse_list(lines, i, ctx)
            out.append(h)
            continue
        para.append(s)
        i += 1
    flush()
    return "\n".join(out)


# ---------------------------------------------------------------- directives

def _sections(body, marker):
    pre, secs = [], []
    pat = re.compile(rf"^\s*@{re.escape(marker)}(?:\s+(.*)|\s*)$")
    for line in body:
        m = pat.match(line)
        if m:
            secs.append([(m.group(1) or "").strip(), []])
        elif secs:
            secs[-1][1].append(line)
        else:
            pre.append(line)
    return pre, secs


def _lab_head(kind_label, arg, ctx, extra=""):
    title = f'<span class="lab-t">{inline(arg, ctx)}</span>' if arg else ""
    return f'<div class="lab-h"><span class="lab-tag">{kind_label}</span>{title}{extra}</div>'


def callout(typ, arg, body, ctx):
    """Render flat editorial callout. :::def supports optional @formula, @en and @plain lines."""
    formula_lines, en_lines, plain_lines, main_lines = [], [], [], []
    if typ == "def":
        for line in body:
            m_f = re.match(r"^\s*@formula\s+(.*)$", line)
            m_e = re.match(r"^\s*@en\s+(.*)$", line)
            m_p = re.match(r"^\s*@plain\s+(.*)$", line)
            if m_f:
                formula_lines.append(m_f.group(1).strip())
            elif m_e:
                en_lines.append(m_e.group(1).strip())
            elif m_p:
                plain_lines.append(m_p.group(1).strip())
            else:
                main_lines.append(line)
    else:
        main_lines = body
    title = f'<span class="box-title">{inline(arg, ctx)}</span>' if arg else ""
    formula_html = (f'<div class="def-formula">{"<br>".join(inline(f, ctx) for f in formula_lines)}</div>'
                    if formula_lines else "")
    en_html = (f'<div class="def-en"><span class="en-lbl">EN 定义</span><div>{blocks(en_lines, ctx)}</div></div>'
               if en_lines else "")
    plain_html = (f'<div class="def-plain"><span class="plain-lbl">白话本质</span><div>{blocks(plain_lines, ctx)}</div></div>'
                  if plain_lines else "")
    return (f'<aside class="box box-{typ}"><div class="box-h"><span class="box-tag">{CALLOUTS[typ]}</span>{title}</div>'
            f'<div class="box-b">{blocks(main_lines, ctx)}{formula_html}</div>{en_html}{plain_html}</aside>')


def d_qa(arg, body, ctx):
    ctx.checks += 1
    return (f'<details class="qa"><summary><span class="qa-arr" aria-hidden="true">▸</span>'
            f'<span class="qa-q">{inline(arg or "点击展开查看解析", ctx)}</span>'
            f'<span class="qa-hint">展开参考</span></summary>'
            f'<div class="qa-b">{blocks(body, ctx)}</div></details>')


SLOT_COLORS = ("sage", "sky", "honey", "coral", "wood", "lavender")
ARROW_COLORS = ("sage", "sky", "honey", "coral", "wood")


def _slot_color(raw: str, fallback_idx: int = 0) -> str:
    c = (raw or "").strip().lower()
    if c in SLOT_COLORS:
        return c
    return SLOT_COLORS[fallback_idx % len(SLOT_COLORS)]


def _arrow_color(raw: str) -> str:
    c = (raw or "").strip().lower()
    return c if c in ARROW_COLORS else "wood"


def d_check(arg, body, ctx):
    """Lightweight click-to-reveal self-check list (supports bilingual exam ZH:/H:/EN:/options).

    Format inside :::check 标题:
      Q: 问题内容（支持纯英题干）
      ZH: 可选中文题干译文（C-03，默认折叠，开启英考视野自动收起）
      - A. 可选选项（可选）
      H: 破题提示 / 题意锚点（可选，独立折叠）
      EN: 英文考场示范作答（可选）
      A: 参考答案与解析（可多行）
    """
    items, cur, field = [], None, None
    q_indent = 0
    zh_indent = 0
    opt_punct_re = re.compile(r"^-\s+[A-Ha-h][.、．:：)）](?:\s+.*|$)")
    opt_loose_re = re.compile(r"^-\s+[A-Ha-h][.、．:：)）\s]")
    for raw in body:
        line = raw.rstrip()
        s = line.strip()
        ind = _indent(raw)
        m = re.match(r"^Q[:：]\s*(.*)$", s)
        if m:
            cur = {"q": m.group(1).strip(), "zh": [], "opts": [], "h": [], "en": [], "a": []}
            items.append(cur)
            field = "q"
            q_indent = ind
            continue
        if cur is None:
            continue
        m = re.match(r"^(?:ZH|译|译文|题干译文)[:：]\s*(.*)$", s, re.I)
        if m:
            field = "zh"
            zh_indent = ind
            if m.group(1).strip():
                cur["zh"].append(m.group(1).strip())
            continue
        m = re.match(r"^(?:H|Hint|提示)[:：]\s*(.*)$", s, re.I)
        if m:
            field = "h"
            if m.group(1).strip():
                cur["h"].append(m.group(1).strip())
            continue
        m = re.match(r"^EN[:：]\s*(.*)$", s)
        if m:
            field = "en"
            if m.group(1).strip():
                cur["en"].append(m.group(1).strip())
            continue
        m = re.match(r"^A[:：]\s*(.*)$", s)
        if m:
            field = "a"
            if m.group(1).strip():
                cur["a"].append(m.group(1))
            continue
        if (
            (field in ("q", "opts") and opt_loose_re.match(s))
            or (field == "zh" and not cur["opts"] and ind <= q_indent and opt_punct_re.match(s))
        ):
            cur["opts"].append(s[1:].strip())
            field = "opts"
            continue
        if field == "q" and s:
            cur["q"] += " " + s
        elif field == "opts" and s and cur["opts"]:
            cur["opts"][-1] += " " + s
        elif field in ("zh", "h", "en", "a"):
            if field == "zh" and ind > zh_indent:
                cur[field].append(line)
            else:
                cur[field].append(line)
    if not items:
        ctx.error("check 块里没有问题（每题以 Q: 开头，A: 写参考答案）")
        return ""
    ctx.lab("check")
    rows = []
    for idx, it in enumerate(items, 1):
        ctx.checks += 1
        en_html = (
            f'<div class="ans-en"><span class="ans-tag">EN 示范作答</span><div>{blocks(it["en"], ctx)}</div></div>'
            if any(l.strip() for l in it["en"]) else ""
        )
        zh_html = blocks(it["a"], ctx) if any(l.strip() for l in it["a"]) else ("" if en_html else '<p class="muted">（略）</p>')
        ans_html = en_html + zh_html
        qzh_html = (
            f'<details class="qa-zh-wrap">'
            f'<summary class="qa-zh-btn" data-zh-toggle>展开中文译文</summary>'
            f'<div class="qa-zh-b">{blocks(it["zh"], ctx)}</div></details>'
            if any(l.strip() for l in it["zh"]) else ""
        )
        has_rich = bool(it["opts"] or any(l.strip() for l in it["h"]) or qzh_html)
        if not has_rich:
            rows.append(
                f'<details class="qa"><summary><span class="qa-arr" aria-hidden="true">▸</span>'
                f'<span class="qa-num">{idx:02d}</span>'
                f'<span class="qa-q">{inline(it["q"], ctx)}</span>'
                f'<span class="qa-hint">点击看答案</span></summary>'
                f'<div class="qa-b">{ans_html}</div></details>'
            )
        else:
            opts_html = (
                '<ul class="qa-opts">' + "".join(f"<li>{inline(o, ctx)}</li>" for o in it["opts"]) + "</ul>"
                if it["opts"] else ""
            )
            cue_html = (
                f'<details class="qa-cue"><summary>破题提示 / 题意锚点</summary>'
                f'<div class="qa-cue-b">{blocks(it["h"], ctx)}</div></details>'
                if any(l.strip() for l in it["h"]) else ""
            )
            rows.append(
                f'<div class="qa-card">'
                f'<div class="qa-stem"><span class="qa-num">{idx:02d}</span><div class="qa-q">{inline(it["q"], ctx)}</div></div>'
                f'{qzh_html}{opts_html}{cue_html}'
                f'<details class="qa qa-sub"><summary><span class="qa-arr" aria-hidden="true">▸</span>'
                f'<span class="qa-q">查看参考答案与解析</span><span class="qa-hint">点击展开</span></summary>'
                f'<div class="qa-b">{ans_html}</div></details></div>'
            )
    toggle = '<button type="button" class="linkbtn" data-toggle-group>全部展开 / 收起</button>'
    return f'<div class="check-sec">{_lab_head("自检回顾", arg or "先自己想一遍，再点开对照", ctx, toggle)}{"".join(rows)}</div>'


def d_grid(arg, body, ctx):
    """Clean 2-column editorial grid for atomic concepts / core pillars.

    Format:
      @item 标签 | 标题
      正文说明
    """
    pre, secs = _sections(body, "item")
    if not secs:
        ctx.error("grid 块里没有任何 @item")
        return blocks(body, ctx)
    cards = []
    for head, ls in secs:
        parts = split_pipes(head, 1)
        if len(parts) == 2:
            kicker, title = parts[0].strip(), parts[1].strip()
        else:
            kicker, title = "", parts[0].strip()
        k_html = f'<div class="atom-k">{inline(kicker, ctx)}</div>' if kicker else ""
        t_html = f'<div class="atom-t">{inline(title, ctx)}</div>' if title else ""
        cards.append(f'<div class="atom">{k_html}{t_html}<div class="atom-b">{blocks(ls, ctx)}</div></div>')
    cap = f'<div class="grid-t">{inline(arg, ctx)}</div>' if arg else ""
    intro = blocks(pre, ctx) if any(l.strip() for l in pre) else ""
    return f'<div class="atom-wrap">{cap}{intro}<div class="atom-grid">{"".join(cards)}</div></div>'


def d_tabs(arg, body, ctx):
    pre, secs = _sections(body, "tab")
    if not secs:
        ctx.error("tabs 块里没有任何 @tab 标题")
        return blocks(body, ctx)
    ctx.lab("tabs")
    btns, panels = [], []
    for k, (t, ls) in enumerate(secs):
        on = " on" if k == 0 else ""
        btns.append(f'<button type="button" class="tab-btn{on}" role="tab" aria-selected="{str(k == 0).lower()}" data-tab="{k}">{inline(t, ctx)}</button>')
        panels.append(f'<div class="tab-p{on}" role="tabpanel" data-panel="{k}"><div class="tab-pt">{inline(t, ctx)}</div>{blocks(ls, ctx)}</div>')
    head = f'<div class="tabs-t">{inline(arg, ctx)}</div>' if arg else ""
    intro = blocks(pre, ctx) if any(l.strip() for l in pre) else ""
    return f'<div class="tabs">{head}{intro}<div class="tab-bar" role="tablist">{"".join(btns)}</div>{"".join(panels)}</div>'


def d_steps(arg, body, ctx):
    pre, secs = _sections(body, "step")
    if not secs:
        ctx.error("steps 块里没有任何 @step")
        return blocks(body, ctx)
    ctx.lab("steps")
    lanes = None
    intro_lines = []
    for line in pre:
        m = re.match(r"^\s*@lanes\s+(.*)$", line)
        if m:
            lanes = [x.strip() for x in split_pipes(m.group(1))]
        else:
            intro_lines.append(line)
    steps = []
    for k, (t, ls) in enumerate(secs):
        state = None
        rest = []
        for line in ls:
            m = re.match(r"^\s*@state\s+(.*)$", line)
            if m and state is None:
                state = [x.strip() for x in split_pipes(m.group(1))]
            else:
                rest.append(line)
        lane_html = ""
        if state is not None:
            if not lanes:
                ctx.error("steps 使用了 @state 但没有先声明 @lanes")
            else:
                if len(state) != len(lanes):
                    ctx.warn(f"steps 第 {k + 1} 步的 @state 有 {len(state)} 格，但 @lanes 有 {len(lanes)} 个角色")
                boxes = []
                for name, cell in zip_longest(lanes, state, fillvalue=""):
                    st = "idle"
                    mm = re.match(r"^\[(on|warn|ok|off)\]\s*(.*)$", cell)
                    if mm:
                        st, cell = mm.group(1), mm.group(2)
                    boxes.append(f'<div class="lane lane-{st}"><div class="lane-n">{inline(name, ctx)}</div><div class="lane-c">{inline(cell, ctx)}</div></div>')
                lane_html = '<div class="lanes">' + '<span class="lane-arr" aria-hidden="true">→</span>'.join(boxes) + "</div>"
        on = " on" if k == 0 else ""
        steps.append(f'<div class="step{on}" data-step="{k}"><div class="step-h"><span class="step-no">第 {k + 1} 步</span>'
                     f'<span class="step-t">{inline(t, ctx)}</span></div>{lane_html}<div class="step-b">{blocks(rest, ctx)}</div></div>')
    dots = "".join(f'<button type="button" class="step-dot" data-step-go="{k}" aria-label="第 {k + 1} 步"></button>' for k in range(len(secs)))
    nav = (f'<div class="step-nav"><button type="button" class="btn sm" data-step-prev>← 上一步</button>'
           f'<span class="step-dots">{dots}</span><span class="step-count"></span>'
           f'<button type="button" class="btn sm primary" data-step-next>下一步 →</button></div>')
    intro = f'<div class="lab-intro">{blocks(intro_lines, ctx)}</div>' if any(l.strip() for l in intro_lines) else ""
    return f'<div class="steps lab">{_lab_head("分步推演", arg, ctx)}{intro}{"".join(steps)}{nav}</div>'


def d_flow(arg, body, ctx):
    items = []
    for idx, line in enumerate(body):
        m = LIST_RE.match(line)
        if m:
            raw_item = m.group(3).strip()
            col = _slot_color("", idx)
            m_col = re.match(r"^\[(sage|sky|honey|coral|wood|lavender)\]\s*(.*)$", raw_item, re.I)
            if m_col:
                col = m_col.group(1).lower()
                raw_item = m_col.group(2).strip()
            parts = [p.strip() for p in split_pipes(raw_item)]
            t = parts[0] if parts else ""
            d = " | ".join(parts[1:]) if len(parts) > 1 else ""
            items.append((col, t, d))
        elif line.strip():
            ctx.warn(f"flow 中非列表行被忽略：{line.strip()[:30]}")
    if len(items) < 2:
        ctx.error("flow 至少需要 2 个节点（每行以 - 开头）")
    ctx.lab("flow")
    parts_html = []
    for idx, (col, t, d) in enumerate(items):
        arr_html = (
            f'<span class="flow-arr" aria-hidden="true">'
            f'<span class="zz-arr zz-arr-{_arrow_color(col)}"></span></span>'
            if idx < len(items) - 1 else ""
        )
        parts_html.append(
            f'<div class="flow-step">'
            f'<div class="flow-n slot-box {col} compact">'
            f'<div class="flow-t">{inline(t, ctx)}</div>'
            + (f'<div class="flow-d">{inline(d, ctx)}</div>' if d else "")
            + f"</div>{arr_html}</div>"
        )
    cap = f"<figcaption>{inline(arg, ctx)}</figcaption>" if arg else ""
    return f'<figure class="flow">{cap}<div class="flow-row">{"".join(parts_html)}</div></figure>'


def _find_colon_outside_code(s: str) -> int:
    in_code = False
    brace_depth = 0
    bracket_depth = 0
    i, n = 0, len(s)
    while i < n:
        ch = s[i]
        if ch == "`":
            in_code = not in_code
            i += 1
            continue
        if not in_code:
            if ch == "{":
                brace_depth += 1
            elif ch == "}" and brace_depth > 0:
                brace_depth -= 1
            elif s[i : i + 2] == "[[":
                bracket_depth += 1
                i += 2
                continue
            elif s[i : i + 2] == "]]" and bracket_depth > 0:
                bracket_depth -= 1
                i += 2
                continue
            elif brace_depth == 0 and bracket_depth == 0 and ch in (":", "："):
                return i
        i += 1
    return -1


def _render_think_notes(lines: list[str], ctx: Ctx) -> str:
    """Render concise unboxed thinking-map notes supporting colored branch tags and indented chains."""
    out: list[str] = []
    para_buf: list[str] = []

    def flush_para():
        if para_buf:
            out.append(f'<div class="tm-note-line">{inline(join_lines(para_buf), ctx)}</div>')
            para_buf.clear()

    for raw in lines:
        expanded = raw.expandtabs(4)
        s = expanded.strip()
        if not s:
            flush_para()
            continue
        indent = len(expanded) - len(expanded.lstrip(" "))
        m_tag = re.match(r"^[-*+]\s+\[(sage|sky|honey|coral|warn|wood|lavender)\]\s*(.*)$", s, re.I)
        if m_tag:
            flush_para()
            tag_c = m_tag.group(1).lower()
            rest = m_tag.group(2).strip()
            sep_idx = _find_colon_outside_code(rest)
            if sep_idx >= 0:
                head = rest[: sep_idx + 1].strip()
                tail = rest[sep_idx + 1 :].strip()
                out.append(
                    f'<div class="tm-branch-group">'
                    f'<div class="tm-branch-tag tm-c-{tag_c}">{inline(head, ctx)}</div>'
                    + (f'<div class="tm-chain">{inline(tail, ctx)}</div>' if tail else "")
                    + "</div>"
                )
            else:
                out.append(f'<div class="tm-branch-group"><div class="tm-branch-tag tm-c-{tag_c}">{inline(rest, ctx)}</div></div>')
            continue
        m_li = LIST_RE.match(expanded)
        if m_li:
            flush_para()
            content = m_li.group(3).strip()
            if indent >= 2:
                out.append(f'<div class="tm-indent">{inline(content, ctx)}</div>')
            else:
                out.append(f'<div class="tm-bullet">{inline(content, ctx)}</div>')
            continue
        para_buf.append(s)
    flush_para()
    return "".join(out)


def d_think(arg, body, ctx):
    """U-04 '上框下展' Thinking Map: colored 9-slice top cards + straight arrows + unboxed derivations underneath.

    Format inside :::think 可选标题:
      @node sage | 核心问题或主干节点 | 可选副标
      框下展开说明（支持普通段落、- [sage] 分支标签：推演链、缩进 - → 子链）
    """
    pre, secs = _sections(body, "node")
    if not secs:
        ctx.error("think 块里没有任何 @node 节点")
        return blocks(body, ctx)
    ctx.lab("think")
    cols = []
    valid_nodes = []
    for idx, (head, ls) in enumerate(secs):
        parts = [p.strip() for p in split_pipes(head)]
        col = _slot_color("", idx)
        if len(parts) >= 2 and parts[0].lower() in SLOT_COLORS:
            col = parts[0].lower()
            parts = parts[1:]
        title = parts[0] if parts else ""
        sub = " | ".join(p for p in parts[1:] if p) if len(parts) > 1 else ""
        if not title:
            ctx.error(f"think 块第 {idx + 1} 个 @node 缺少节点标题")
            continue
        valid_nodes.append((col, title, sub, ls))
    if not valid_nodes:
        return ""
    for idx, (col, title, sub, ls) in enumerate(valid_nodes):
        sub_html = f"<small>{inline(sub, ctx)}</small>" if sub else ""
        notes_html = _render_think_notes(ls, ctx)
        cols.append(
            f'<div class="tm-col">'
            f'<div class="slot-box {col} tm-box"><span>{inline(title, ctx)}</span>{sub_html}</div>'
            + (f'<div class="tm-notes">{notes_html}</div>' if notes_html else "")
            + "</div>"
        )
        if idx < len(valid_nodes) - 1:
            cols.append(
                f'<div class="tm-arrow-col" aria-hidden="true">'
                f'<div class="zz-arr zz-arr-{_arrow_color(col)}"></div></div>'
            )
    head_html = f'<figcaption class="tm-cap">{inline(arg, ctx)}</figcaption>' if arg else ""
    intro = f'<div class="tm-intro">{blocks(pre, ctx)}</div>' if any(l.strip() for l in pre) else ""
    return (
        f'<figure class="zz-diagram zz-think" data-cols="{len(valid_nodes)}">'
        f'{head_html}{intro}<div class="tm-row" style="--tm-n:{len(valid_nodes)}">{"".join(cols)}</div></figure>'
    )


def _parse_colored_node(raw: str, fallback_idx: int) -> tuple[str, str, str]:
    parts = [p.strip() for p in split_pipes(raw)]
    col = _slot_color("", fallback_idx)
    if len(parts) >= 2 and parts[0].lower() in SLOT_COLORS:
        col = parts[0].lower()
        parts = parts[1:]
    title = parts[0] if parts else ""
    sub = " | ".join(p for p in parts[1:] if p) if len(parts) > 1 else ""
    return col, title, sub


def _split_arrow_edge(text: str) -> tuple[str, str]:
    m = re.match(r"^(.*?)\s*(?:->|→)\s*(.+)$", text)
    if m and m.group(1).strip():
        return m.group(1).strip(), m.group(2).strip()
    return "", text.strip()


def d_branch(arg, body, ctx):
    """U-04 Split/Branching Diagram reusing standard 9-slice boxes + rotated straight-arrow slots.

    Directly models stem-arrow -> vertex -> N angled straight arrows (zero custom fork bitmaps!):
      @root wood | 主干节点标题 | 可选副标题
      @stem 春秋战国
      @branch sage | 贬义
      - 子节点 1 | 可选副标题
      > 可选无框细点
      - 子节点 2
      @branch sky | 褒义
      - 子节点 A | 可选副标题
        @sub honey | 条件 1 -> 叶子 A1 | 补充   (也支持 条件 1 | 叶子 A1 | 补充)
        @sub coral | 条件 2 -> 叶子 A2
      @merge coral | 可选底部汇聚节点 | 副标题
      @loop 可选回环反馈说明
    """
    root = None
    stem_label = ""
    stem_color = "wood"
    branches: list[dict] = []
    cur_br = None
    merge_node = None
    loop_text = ""

    for raw in body:
        s = raw.strip()
        if not s:
            continue
        m = re.match(r"^@root(?:\s+(.*)|\s*)$", s, re.I)
        if m:
            root = _parse_colored_node((m.group(1) or "").strip(), 4)
            continue
        m = re.match(r"^@stem(?:\s+(.*)|\s*)$", s, re.I)
        if m:
            parts = [p.strip() for p in split_pipes((m.group(1) or "").strip())]
            if len(parts) >= 2 and parts[0].lower() in ARROW_COLORS:
                stem_color, stem_label = parts[0].lower(), " | ".join(parts[1:])
            else:
                stem_label = parts[0] if parts else ""
            continue
        m = re.match(r"^@branch(?:\s+(.*)|\s*)$", s, re.I)
        if m:
            parts = [p.strip() for p in split_pipes((m.group(1) or "").strip())]
            col = _slot_color("", len(branches))
            if parts and parts[0].lower() in SLOT_COLORS:
                col = parts[0].lower()
                parts = parts[1:]
            edge_lbl = " | ".join(p for p in parts if p)
            cur_br = {"color": col, "edge": edge_lbl, "steps": []}
            branches.append(cur_br)
            continue
        m = re.match(r"^@sub(?:\s+(.*)|\s*)$", s, re.I)
        if m:
            if cur_br is None or not cur_br["steps"]:
                ctx.error("branch 中的 @sub 必须紧跟在对应分支的 `- 节点` 之后")
                continue
            parent_step = cur_br["steps"][-1]
            raw_sub = (m.group(1) or "").strip()
            parts = [p.strip() for p in split_pipes(raw_sub)]
            col = _slot_color("", len(parent_step["subs"]) + 1)
            if len(parts) >= 2 and parts[0].lower() in SLOT_COLORS:
                col = parts[0].lower()
                parts = parts[1:]
            if len(parts) >= 3:
                sub_edge, sub_t, sub_d = parts[0], parts[1], " | ".join(p for p in parts[2:] if p)
            elif len(parts) == 2:
                e_lhs, t_lhs = _split_arrow_edge(parts[0])
                if e_lhs:
                    sub_edge, sub_t, sub_d = e_lhs, t_lhs, parts[1]
                else:
                    sub_edge, sub_t, sub_d = "", parts[0], parts[1]
            elif len(parts) == 1:
                sub_edge, sub_t = _split_arrow_edge(parts[0])
                sub_d = ""
            else:
                sub_edge, sub_t, sub_d = "", "", ""
            if not sub_t:
                ctx.error(f"branch 中存在缺少叶子标题的 @sub：{s[:40]}")
                continue
            parent_step["subs"].append({"color": col, "edge": sub_edge, "title": sub_t, "sub": sub_d})
            continue
        m = re.match(r"^@merge(?:\s+(.*)|\s*)$", s, re.I)
        if m:
            merge_node = _parse_colored_node((m.group(1) or "").strip(), 3)
            cur_br = None
            continue
        m = re.match(r"^@loop(?:\s+(.*)|\s*)$", s, re.I)
        if m:
            loop_text = (m.group(1) or "").strip()
            continue
        if cur_br is not None:
            if s.startswith(">"):
                note_txt = s[1:].strip()
                if cur_br["steps"]:
                    cur_br["steps"][-1]["notes"].append(note_txt)
                continue
            m_li = LIST_RE.match(raw)
            if m_li:
                bullet = m_li.group(2)
                content = m_li.group(3).strip()
                if bullet in ("*", "+") and cur_br["steps"]:
                    cur_br["steps"][-1]["notes"].append(content)
                else:
                    parts = [p.strip() for p in split_pipes(content)]
                    scol = cur_br["color"]
                    if len(parts) >= 2 and parts[0].lower() in SLOT_COLORS:
                        scol = parts[0].lower()
                        parts = parts[1:]
                    st_t = parts[0] if parts else ""
                    st_d = " | ".join(p for p in parts[1:] if p) if len(parts) > 1 else ""
                    cur_br["steps"].append({"color": scol, "title": st_t, "sub": st_d, "notes": [], "subs": []})
                continue
            if cur_br["steps"]:
                cur_br["steps"][-1]["notes"].append(s)

    if not root or not root[1] or not branches:
        ctx.error("branch 块至少需要 1 个非空 @root 和 1 个 @branch（每分支内用 - 写节点）")
        return ""
    valid_branches = []
    for idx, br in enumerate(branches):
        if not br["steps"]:
            ctx.error(f"branch 的第 {idx + 1} 个分支「{br['edge'] or '未命名'}」里没有任何 `- 节点`")
            continue
        valid_branches.append(br)
    if not valid_branches:
        return ""
    ctx.lab("branch")

    r_col, r_t, r_d = root
    root_html = (
        f'<div class="zz-fork-parent">'
        f'<div class="slot-box {r_col} br-root">'
        f'<div class="br-t">{inline(r_t, ctx)}</div>'
        + (f'<div class="br-d">{inline(r_d, ctx)}</div>' if r_d else "")
        + "</div></div>"
    )
    stem_fallback = f'<div class="br-fallback-stem">↓ {inline(stem_label, ctx)}</div>' if stem_label else ""

    stem_attr = f' data-stem-label="{esc(stem_label)}"' if stem_label else ""
    fork_arrows = []
    for idx, br in enumerate(valid_branches):
        ea = _arrow_color(stem_color)
        lbl_attr = f' data-edge-label="{esc(br["edge"])}"' if br["edge"] else ""
        fork_arrows.append(f'<span class="zz-fork-meta" data-idx="{idx}" data-color="{ea}"{lbl_attr}></span>')

    col_htmls = []
    for idx, br in enumerate(valid_branches):
        steps_out = []
        edge_mob = f'<div class="br-mob-edge">↳ {inline(br["edge"], ctx)}</div>' if br["edge"] else ""
        n_steps = len(br["steps"])
        for s_idx, st in enumerate(br["steps"]):
            is_last_step = s_idx == n_steps - 1
            cls_head = " zz-branch-head" if s_idx == 0 else ""
            tail_attr = ' data-merge-tail="1"' if (is_last_step and not st["subs"]) else ""
            sub_h = f'<div class="br-d">{inline(st["sub"], ctx)}</div>' if st["sub"] else ""
            notes_h = (
                '<div class="br-sublist">' + "".join(f'<div>{inline(nt, ctx)}</div>' for nt in st["notes"]) + "</div>"
                if st["notes"] else ""
            )
            sub_html = ""
            if st["subs"]:
                sub_metas = "".join(
                    f'<span class="zz-fork-meta" data-idx="{si}" data-color="{_arrow_color(st["color"])}"'
                    + (f' data-edge-label="{esc(sb["edge"])}"' if sb["edge"] else "")
                    + "></span>"
                    for si, sb in enumerate(st["subs"])
                )
                leaf_tail_attr = ' data-merge-tail="1"' if is_last_step else ' data-sub-tail="1"'
                sub_cards = "".join(
                    f'<div class="br-sub-col">'
                    + (f'<div class="br-mob-edge">↳ {inline(sb["edge"], ctx)}</div>' if sb["edge"] else "")
                    + f'<div class="slot-box {sb["color"]} compact br-leaf zz-branch-head"{leaf_tail_attr}>'
                    f'<div class="br-t">{inline(sb["title"], ctx)}</div>'
                    + (f'<div class="br-d">{inline(sb["sub"], ctx)}</div>' if sb["sub"] else "")
                    + "</div></div>"
                    for sb in st["subs"]
                )
                sub_html = (
                    f'<div class="zz-fork-group zz-fork-sub">'
                    f'<div class="zz-fork-stage zz-fork-stage-sm" data-stem-color="{_arrow_color(st["color"])}">{sub_metas}</div>'
                    f'<div class="zz-fork-children br-sub-grid" style="--br-n:{len(st["subs"])}">{sub_cards}</div></div>'
                )
            has_sub_cls = " br-step-has-sub" if st["subs"] else ""
            steps_out.append(
                f'<div class="br-step{has_sub_cls}" data-step-depth="{s_idx}">'
                f'<div class="slot-box {st["color"]} br-card{cls_head}"{tail_attr}>'
                f'<div class="br-t">{inline(st["title"], ctx)}</div>{sub_h}</div>'
                f'{notes_h}{sub_html}</div>'
            )
            if s_idx < n_steps - 1:
                if st["subs"]:
                    steps_out.append(
                        f'<div class="zz-merge-stage zz-merge-stage-sm" data-sub-merge="1" data-stem-color="{_arrow_color(st["color"])}"></div>'
                        f'<div class="br-fallback-merge">↘ 以上子分支汇聚至下一步</div>'
                    )
                else:
                    steps_out.append(
                        f'<div class="br-down-wrap" aria-hidden="true">'
                        f'<div class="zz-arr zz-arr-{_arrow_color(st["color"])} zz-arr-down"></div></div>'
                    )
        col_htmls.append(f'<div class="br-col" data-br-idx="{idx}">{edge_mob}{"".join(steps_out)}</div>')

    merge_html = ""
    if merge_node and merge_node[1]:
        m_col, m_t, m_d = merge_node
        merge_html = (
            f'<div class="zz-merge-stage" data-stem-color="{_arrow_color(stem_color)}"></div>'
            f'<div class="br-fallback-merge">↘ 各分支汇聚至</div>'
            f'<div class="zz-merge-target">'
            f'<div class="slot-box {m_col} br-root">'
            f'<div class="br-t">{inline(m_t, ctx)}</div>'
            + (f'<div class="br-d">{inline(m_d, ctx)}</div>' if m_d else "")
            + "</div></div>"
        )

    loop_html = (
        f'<div class="br-loop">'
        f'<div class="zz-loop-art" aria-hidden="true"></div>'
        f'<span class="br-loop-txt">{inline(loop_text, ctx)}</span></div>'
        if loop_text else ""
    )

    cap = f'<figcaption class="tm-cap">{inline(arg, ctx)}</figcaption>' if arg else ""
    return (
        f'<figure class="zz-diagram zz-branch">'
        f'{cap}'
        f'<div class="zz-fork-group">'
        f'{root_html}'
        f'{stem_fallback}'
        f'<div class="zz-fork-stage" data-stem-color="{_arrow_color(stem_color)}"{stem_attr}>{"".join(fork_arrows)}</div>'
        f'<div class="zz-fork-children br-cols" style="--br-n:{len(valid_branches)}">{"".join(col_htmls)}</div>'
        f'{merge_html}'
        f'</div>{loop_html}</figure>'
    )


def d_order(arg, body, ctx):
    items = [LIST_RE.match(l).group(3) for l in body if LIST_RE.match(l)]
    if len(items) < 2:
        ctx.error("order 至少需要 2 个列表项（按正确顺序书写）")
    ctx.lab("order")
    lis = "".join(f'<li data-i="{k}">{inline(t, ctx)}</li>' for k, t in enumerate(items))
    return (f'<div class="order lab">{_lab_head("流程排序", arg or "把下列步骤排成正确顺序", ctx)}'
            f'<p class="lab-hint">依次点击下方卡片排出顺序；点已排好的卡片可以撤回。</p>'
            f'<ol class="order-key">{lis}</ol><div class="order-ui"></div></div>')


def d_cards(arg, body, ctx):
    cards = []
    for line in body:
        m = LIST_RE.match(line)
        if not m:
            continue
        front, sep, back = m.group(3).partition("::")
        if not sep:
            ctx.warn(f"cards 行缺少 :: 分隔正反面：{front[:30]}")
        cards.append(f'<button type="button" class="card" aria-pressed="false"><span class="card-f">{inline(front.strip(), ctx)}</span>'
                     f'<span class="card-b">{inline(back.strip(), ctx)}</span></button>')
    if not cards:
        ctx.error("cards 里没有卡片（格式：- 正面 :: 背面）")
    ctx.lab("cards")
    return (f'<div class="cards lab">{_lab_head("翻面速记", arg, ctx)}<p class="lab-hint">先在心里回忆，再轻点卡片翻面核对。</p>'
            f'<div class="card-grid">{"".join(cards)}</div></div>')


def d_quiz(arg, body, ctx):
    """Legacy/optional quiz directive — renders as clean click-to-reveal drawers (no pressure)."""
    qs, cur, field = [], None, None
    for raw in body:
        line = raw.rstrip()
        s = line.strip()
        m = re.match(r"^Q[:：]\s*(.*)$", s)
        if m:
            cur = {"q": [m.group(1)], "opts": [], "a": [], "e": []}
            qs.append(cur)
            field = "q"
            continue
        if cur is None:
            continue
        m = re.match(r"^-\s*\[( |x|X)\]\s*(.*)$", s)
        if m:
            cur["opts"].append([m.group(1).lower() == "x", m.group(2)])
            field = "opt"
            continue
        m = re.match(r"^([AES])[:：]\s*(.*)$", s)
        if m:
            k = m.group(1).lower()
            field = k if k in ("a", "e") else "skip"
            if field in ("a", "e") and m.group(2).strip():
                cur[field].append(m.group(2))
            continue
        if field == "opt" and s:
            cur["opts"][-1][1] += " " + s
        elif field in ("q", "a", "e"):
            cur[field].append(line)
    if not qs:
        ctx.error("quiz 里没有题目（每题以 Q: 开头）")
        return ""
    ctx.lab("check")
    rows = []
    for idx, q in enumerate(qs, 1):
        ctx.checks += 1
        stem = inline(join_lines([l.strip() for l in q["q"] if l.strip()]), ctx)
        opts_html = ""
        ans_head = ""
        if q["opts"]:
            letters = []
            lis = []
            for k, (ok, t) in enumerate(q["opts"]):
                if not re.match(r"^[A-Ha-h][.、．:：)）\s]", t):
                    t = f"{chr(65 + k)}. {t}"
                if ok:
                    letters.append(chr(65 + k))
                lis.append(f"<li>{inline(t, ctx)}</li>")
            opts_html = f'<ul class="qa-opts">{"".join(lis)}</ul>'
            if letters:
                ans_head = f'<p><strong>参考答案：{"".join(letters)}</strong></p>'
        ans_body = (blocks(q["a"], ctx) if any(l.strip() for l in q["a"]) else "") + (
            blocks(q["e"], ctx) if any(l.strip() for l in q["e"]) else ""
        )
        rows.append(
            f'<div class="qa-wrap">{opts_html}<details class="qa"><summary><span class="qa-arr" aria-hidden="true">▸</span>'
            f'<span class="qa-num">{idx:02d}</span><span class="qa-q">{stem}</span>'
            f'<span class="qa-hint">点击看解析</span></summary><div class="qa-b">{ans_head}{ans_body}</div></details></div>'
        )
    toggle = '<button type="button" class="linkbtn" data-toggle-group>全部展开 / 收起</button>'
    return f'<div class="check-sec">{_lab_head("自检回顾", arg or "先思考，再点击展开答案", ctx, toggle)}{"".join(rows)}</div>'


def d_calc(arg, body, ctx):
    src = "\n".join(body).strip()
    try:
        cfg = json.loads(src)
    except json.JSONDecodeError as e:
        ctx.error(f"calc 的 JSON 无效：{e}")
        return ""
    ids = set()
    for x in cfg.get("inputs", []):
        if not IDENT_RE.match(str(x.get("id", ""))):
            ctx.error(f"calc 输入 id 必须是英文标识符：{x.get('id')}")
        ids.add(x.get("id"))
    for o in cfg.get("outputs", []):
        if "expr" not in o:
            ctx.error(f"calc 输出缺少 expr：{o}")
        if o.get("id"):
            if not IDENT_RE.match(o["id"]):
                ctx.error(f"calc 输出 id 必须是英文标识符：{o['id']}")
            ids.add(o["id"])
    clash = ids & CALC_HELPERS
    if clash:
        ctx.error(f"calc 的 id 与内置函数重名：{', '.join(clash)}")
    if not cfg.get("outputs"):
        ctx.error("calc 至少需要一个 outputs")
    ctx.lab("calc")
    payload = _safe_json_for_script(cfg)
    note = f'<p class="lab-hint">{inline(cfg["note"], ctx)}</p>' if cfg.get("note") else ""
    return (f'<div class="calc lab">{_lab_head("动手演算", arg, ctx)}<script type="application/json" class="calc-cfg">{payload}</script>'
            f'<div class="calc-ui"><p class="lab-hint">（此计算器需要启用 JavaScript）</p></div>{note}</div>')


def d_raw(arg, body, ctx):
    text = "\n".join(body)
    if "<script" in text.lower():
        ctx.warn("raw 块包含 <script>：请确认它不依赖网络且不会与页面脚本冲突")
    return text


def find_d2() -> str | None:
    env_bin = os.environ.get("D2_BIN", "").strip()
    if env_bin and Path(env_bin).is_file():
        return env_bin
    found = shutil.which("d2")
    if found:
        return found
    local_app = os.environ.get("LOCALAPPDATA", "")
    candidates = [
        Path(local_app) / "Programs" / "d2" / "bin" / "d2.exe" if local_app else None,
        Path(local_app) / "Programs" / "d2" / "d2.exe" if local_app else None,
        Path(r"C:\Program Files\D2\d2.exe"),
        Path("/usr/local/bin/d2"),
        Path("/opt/homebrew/bin/d2"),
    ]
    for p in candidates:
        if p and p.is_file():
            return str(p)
    return None


def _scope_svg_ids(svg: str, prefix: str) -> str:
    """Prefix every id and #id reference inside an embedded SVG to avoid cross-diagram ID collisions."""
    ids = set(re.findall(r'\bid="([^"]+)"', svg))
    if not ids:
        return svg
    # Replace longest IDs first to prevent partial prefix clobbering
    for old in sorted(ids, key=len, reverse=True):
        new = f"{prefix}-{old}"
        svg = svg.replace(f'id="{old}"', f'id="{new}"')
        svg = svg.replace(f"url(#{old})", f"url(#{new})")
        svg = svg.replace(f'href="#{old}"', f'href="#{new}"')
        svg = svg.replace(f'xlink:href="#{old}"', f'xlink:href="#{new}"')
    return svg


def d_d2(arg, body, ctx):
    """Compile a D2 diagram block offline into crisp inline SVG (with disk cache)."""
    src = "\n".join(body).strip()
    if not src:
        ctx.error("d2 块内容为空")
        return ""
    h = hashlib.sha256(src.encode("utf-8")).hexdigest()[:16]
    cache_dir = ctx.base_dir / ".d2-cache"
    cache_file = cache_dir / f"{h}.svg"
    svg = ""
    if cache_file.is_file():
        svg = cache_file.read_text(encoding="utf-8")
    else:
        d2_bin = find_d2()
        if not d2_bin:
            ctx.warn("未检测到本机 d2 CLI 且无缓存，:::d2 图解已回退为源码显示（可安装 D2 后重新构建）")
            cap = f"<figcaption>{inline(arg, ctx)}</figcaption>" if arg else ""
            return f'<figure class="fig fig-d2"><pre><code>{esc(src)}</code></pre>{cap}</figure>'
        try:
            proc = subprocess.run(
                [d2_bin, "--theme=1", "--pad=16", "--no-xml-tag", "-", "-"],
                input=src,
                capture_output=True,
                text=True,
                encoding="utf-8",
                errors="replace",
                timeout=30,
            )
            if proc.returncode != 0 or "<svg" not in (proc.stdout or ""):
                ctx.error(f"d2 编译失败：{(proc.stderr or proc.stdout).strip()[:200]}")
                return ""
            svg = proc.stdout.strip()
            cache_dir.mkdir(parents=True, exist_ok=True)
            cache_file.write_text(svg, encoding="utf-8")
        except Exception as e:
            ctx.error(f"d2 执行异常：{e}")
            return ""
    svg = re.sub(r"^\s*<\?xml[^>]*\?>\s*", "", svg)
    svg = _scope_svg_ids(svg, ctx.nid("d2"))
    vb = re.search(r'viewBox="[^"]*?\s([0-9.]+)\s+([0-9.]+)"', svg)
    if vb and float(vb.group(1)) > 1150:
        ctx.warn(f"d2 图解宽度偏大（{int(float(vb.group(1)))}×{int(float(vb.group(2)))}px），在正文栏内缩放后字号偏小；建议改用 direction: down 或分组双行布局")
    ctx.lab("d2")
    cap = f"<figcaption>{inline(arg, ctx)}</figcaption>" if arg else ""
    return f'<figure class="fig fig-d2"><div class="d2-svg">{svg}</div>{cap}</figure>'


def d_vocab(arg, body, ctx):
    """Lightweight offline vocabulary checklist table (check-to-mark, filter marked, recite-mode mask).

    Format inside :::vocab 可选标题:
      - 1 | program | 节目；程序
      - 15 | economy | 节约 | 四级常考：经济
    Also accepts 2-column `- word | meaning` (auto-numbered).
    """
    rows_data = []
    auto_no = 0
    for line in body:
        s = line.strip()
        if not s:
            continue
        m = LIST_RE.match(line)
        content = m.group(3) if m else s
        parts = [p.strip() for p in split_pipes(content)]
        if len(parts) < 2:
            ctx.warn(f"vocab 行缺少 | 分隔符，已忽略：{s[:30]}")
            continue
        auto_no += 1
        if len(parts) == 2:
            no, word, meaning, note = str(auto_no), parts[0], parts[1], ""
        elif len(parts) == 3:
            no, word, meaning, note = parts[0], parts[1], parts[2], ""
        else:
            no, word, meaning, note = parts[0], parts[1], parts[2], " | ".join(parts[3:])
        rows_data.append((no, word, meaning, note))
    if not rows_data:
        ctx.error("vocab 块里没有任何词条（格式：- 序号 | 英文 | 中文释义）")
        return ""
    ctx.lab("vocab")
    gid = ctx.nid("vg")
    tr_html = []
    for idx, (no, word, meaning, note) in enumerate(rows_data, 1):
        vid = f"{gid}-{idx}"
        word_html = inline(word, ctx)
        mean_html = inline(meaning, ctx)
        note_html = f'<span class="v-note">（{inline(note, ctx)}）</span>' if note else ""
        if '<mark class="k">' not in mean_html:
            mean_cell = f'<mark class="k">{mean_html}{note_html}</mark>'
        else:
            mean_cell = f"{mean_html}{note_html}"
        label_word = plain(word_html) or word
        tr_html.append(
            f'<tr class="v-row" data-vid="{esc(vid)}">'
            f'<td class="v-no">{esc(no)}</td>'
            f'<td class="v-word">{word_html}</td>'
            f'<td class="v-mean">{mean_cell}</td>'
            f'<td class="v-ck"><button type="button" class="v-chk" aria-pressed="false" '
            f'aria-label="标记生词 {esc(label_word)}"><span class="v-box" aria-hidden="true"></span></button></td>'
            f'</tr>'
        )
    title_html = f'<span class="v-title">{inline(arg, ctx)}</span>' if arg else ""
    total = len(rows_data)
    return (
        f'<div class="vocab" data-vgroup="{esc(gid)}">'
        f'<div class="v-bar">{title_html}'
        f'<span class="v-stat" data-v-stat>已标 0 / {total}</span>'
        f'<span class="v-act">'
        f'<button type="button" class="v-fbtn" data-v-filter aria-pressed="false">仅看已标</button>'
        f'<button type="button" class="v-cbtn" data-v-clear hidden>清空</button>'
        f'</span></div>'
        f'<div class="v-wrap"><table class="v-tbl">'
        f'<colgroup><col class="v-col-no"><col class="v-col-w"><col class="v-col-m"><col class="v-col-ck"></colgroup>'
        f'<thead><tr><th class="v-th-no">#</th><th>词汇</th><th>核心释义</th><th class="v-th-ck">生词</th></tr></thead>'
        f'<tbody>{"".join(tr_html)}</tbody></table></div>'
        f'<div class="v-empty" hidden>本组暂无已标生词</div>'
        f'</div>'
    )


def d_figure(arg, body, ctx):
    cap = f"<figcaption>{inline(arg, ctx)}</figcaption>" if arg else ""
    return f'<figure class="fig">{blocks(body, ctx)}{cap}</figure>'


DIRECTIVES = {
    "qa": d_qa,
    "check": d_check,
    "grid": d_grid,
    "tabs": d_tabs,
    "steps": d_steps,
    "flow": d_flow,
    "think": d_think,
    "branch": d_branch,
    "order": d_order,
    "cards": d_cards,
    "quiz": d_quiz,
    "calc": d_calc,
    "d2": d_d2,
    "raw": d_raw,
    "vocab": d_vocab,
    "figure": d_figure,
}


def directive(typ, arg, body, ctx):
    if typ in CALLOUTS:
        return callout(typ, arg, body, ctx)
    fn = DIRECTIVES.get(typ)
    if fn is None:
        ctx.error(f"未知的块类型 :::{typ}（可用：{', '.join(list(CALLOUTS) + list(DIRECTIVES))}）")
        return blocks(body, ctx)
    return fn(arg, body, ctx)


def render(text: str, ctx: Ctx) -> str:
    return blocks(text.replace("\r\n", "\n").replace("\r", "\n").split("\n"), ctx)
