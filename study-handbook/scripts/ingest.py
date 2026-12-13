#!/usr/bin/env python3
"""Extract PDF / PPTX / DOCX / MD / TXT courseware into page-numbered Markdown.

知枝 · Study Handbook v2.2.0

Usage:
  python ingest.py <source-file-or-dir> -o <output-dir> [--id SRC_ID] [--ocr auto|all|off] [--layout auto|off] [--render-visuals]

Backends (graceful fallback):
  - PDF  : PyMuPDF (+ optional pymupdf4llm layout/tables + optional RapidOCR on image/scan pages) -> pypdf -> markitdown
  - PPTX : built-in stdlib zipfile+XML (preserves slide numbers, tables & notes)
           or markitdown when --prefer-markitdown is set
  - DOCX : markitdown (if installed) -> python-docx -> built-in stdlib zipfile+XML
  - MD/TXT: copied as UTF-8 with light metadata header

Outputs:
  <output-dir>/<stem>.md        Page-numbered Markdown ready for agent reading
  <output-dir>/manifest.json    File list, SHA-256, page/slide counts, backend, OCR stats & warnings
"""
from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

SUPPORTED = {".pdf", ".pptx", ".docx", ".md", ".txt"}
_OCR_ENGINE = None
_OCR_CHECKED = False


def utf8_stdout():
    for s in (sys.stdout, sys.stderr):
        try:
            s.reconfigure(encoding="utf-8")
        except Exception:
            pass


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def clean_text(text: str) -> str:
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


def get_ocr_engine():
    global _OCR_ENGINE, _OCR_CHECKED
    if not _OCR_CHECKED:
        _OCR_CHECKED = True
        try:
            from rapidocr_onnxruntime import RapidOCR  # type: ignore
            _OCR_ENGINE = RapidOCR()
        except Exception:
            _OCR_ENGINE = None
    return _OCR_ENGINE


def run_page_ocr(page, dpi: int = 160) -> str:
    engine = get_ocr_engine()
    if engine is None:
        return ""
    try:
        pix = page.get_pixmap(dpi=dpi)
        res, _ = engine(pix.tobytes("png"))
        if not res:
            return ""
        lines = []
        for item in res:
            if len(item) >= 2 and str(item[1]).strip():
                conf = float(item[2]) if len(item) >= 3 else 1.0
                if conf >= 0.45:
                    lines.append(str(item[1]).strip())
        return clean_text("\n".join(lines))
    except Exception:
        return ""


# ------------------------------------------------------------------ PDF

def extract_pdf(
    path: Path,
    render_dir: Path | None = None,
    sid: str = "pdf",
    ocr_mode: str = "auto",
    layout_mode: str = "auto",
) -> dict:
    warnings: list[str] = []
    # 1) PyMuPDF (+ optional pymupdf4llm + optional RapidOCR)
    try:
        try:
            import pymupdf as fitz  # type: ignore
        except ImportError:
            import fitz  # type: ignore

        llm_mod = None
        if layout_mode != "off":
            try:
                import pymupdf4llm  # type: ignore
                llm_mod = pymupdf4llm
            except ImportError:
                llm_mod = None

        ocr_avail = (ocr_mode != "off") and (get_ocr_engine() is not None)
        if ocr_mode == "all" and not ocr_avail:
            warnings.append("指定了 --ocr all 但未安装 rapidocr-onnxruntime，已跳过 OCR。")

        doc = fitz.open(str(path))
        pages = []
        low_text_pages = []
        ocr_pages = []
        ocr_chars = 0
        rendered = []
        used_layout = False
        md_chunks: list[str] | None = None
        if llm_mod is not None:
            try:
                chunks = llm_mod.to_markdown(doc, page_chunks=True, use_ocr=False)
                if isinstance(chunks, list) and len(chunks) == len(doc):
                    md_chunks = [clean_text(c.get("text", "") if isinstance(c, dict) else str(c)) for c in chunks]
            except Exception:
                md_chunks = None

        for idx, page in enumerate(doc, 1):
            raw_txt = clean_text(page.get_text("text"))
            txt = raw_txt
            if md_chunks is not None and len(raw_txt) >= 20:
                md_txt = md_chunks[idx - 1]
                if md_txt and len(md_txt) >= len(raw_txt) * 0.55:
                    txt = md_txt
                    used_layout = True

            imgs = len(page.get_images(full=False))
            is_low_text = len(raw_txt) < 40 and imgs > 0
            if is_low_text:
                low_text_pages.append(idx)
                if render_dir is not None:
                    render_dir.mkdir(parents=True, exist_ok=True)
                    img_path = render_dir / f"{sid}_P{idx}.png"
                    page.get_pixmap(dpi=130).save(str(img_path))
                    rendered.append(img_path.name)

            ocr_txt = ""
            should_ocr = ocr_avail and ((ocr_mode == "auto" and is_low_text) or (ocr_mode == "all" and imgs > 0))
            if should_ocr:
                ocr_txt = run_page_ocr(page)
                if ocr_txt:
                    ocr_pages.append(idx)
                    ocr_chars += len(ocr_txt)

            if txt and ocr_txt:
                if len(raw_txt) < 40:
                    body = f"{txt}\n\n> [RapidOCR 图像补全]\n\n{ocr_txt}"
                else:
                    body = f"{txt}\n\n> [RapidOCR 补充图内文字]\n\n{ocr_txt}"
            elif ocr_txt:
                body = f"> [RapidOCR 图像抽取]\n\n{ocr_txt}"
            elif txt:
                body = txt
            else:
                body = "（本页无可选中文本，可能为扫描件或纯图页）"

            pages.append(f"## P{idx}\n\n{body}")

        n = len(doc)
        doc.close()

        backend_parts = ["pymupdf4llm" if used_layout else "pymupdf"]
        if ocr_pages:
            backend_parts.append("rapidocr")
        backend_name = "+".join(backend_parts)

        unresolved = [p for p in low_text_pages if p not in ocr_pages]
        if unresolved:
            sample = ", ".join(f"P{p}" for p in unresolved[:10])
            more = f" 等共 {len(unresolved)} 页" if len(unresolved) > 10 else ""
            hint = f"（已渲染 {len(rendered)} 张到 pages/ 供看图核对）" if rendered else "（可加 --render-visuals 渲染供看图核对）"
            warnings.append(f"仍有文字很少的图页：{sample}{more}{hint}")
        return {
            "backend": backend_name,
            "pages": n,
            "text": "\n\n---\n\n".join(pages),
            "warnings": warnings,
            "ocr_pages": ocr_pages,
            "ocr_chars": ocr_chars,
        }
    except ImportError:
        pass

    # 2) pypdf
    try:
        from pypdf import PdfReader  # type: ignore

        reader = PdfReader(str(path))
        pages = []
        for idx, page in enumerate(reader.pages, 1):
            txt = clean_text(page.extract_text() or "")
            pages.append(f"## P{idx}\n\n{txt or '（本页未能抽取文本）'}")
        return {"backend": "pypdf", "pages": len(reader.pages), "text": "\n\n---\n\n".join(pages), "warnings": warnings, "ocr_pages": [], "ocr_chars": 0}
    except ImportError:
        pass

    # 3) MarkItDown
    try:
        from markitdown import MarkItDown  # type: ignore

        res = MarkItDown().convert(str(path))
        warnings.append("使用 MarkItDown 抽取 PDF，物理页码可能不准确；建议安装 PyMuPDF (`pip install pymupdf`) 以获得精确页码。")
        return {"backend": "markitdown", "pages": None, "text": clean_text(res.text_content or ""), "warnings": warnings, "ocr_pages": [], "ocr_chars": 0}
    except ImportError:
        pass

    raise RuntimeError("无法抽取 PDF：请安装 PyMuPDF（推荐：`pip install pymupdf`）或 markitdown。")


# ------------------------------------------------------------------ PPTX

def _xml_text(elem: ET.Element) -> list[str]:
    paras = []
    for p in elem.iter():
        if p.tag.endswith("}p") or p.tag == "p":
            runs = [t.text for t in p.iter() if (t.tag.endswith("}t") or t.tag == "t") and t.text]
            line = "".join(runs).strip()
            if line:
                paras.append(line)
    return paras


def _pptx_tables(root: ET.Element) -> list[str]:
    out = []
    for tbl in root.iter():
        if not (tbl.tag.endswith("}tbl") or tbl.tag == "tbl"):
            continue
        rows = []
        for tr in tbl:
            if not (tr.tag.endswith("}tr") or tr.tag == "tr"):
                continue
            cells = []
            for tc in tr:
                if tc.tag.endswith("}tc") or tc.tag == "tc":
                    cells.append(" ".join(_xml_text(tc)).replace("|", "\\|"))
            if cells:
                rows.append(cells)
        if rows:
            cols = max(len(r) for r in rows)
            norm = [r + [""] * (cols - len(r)) for r in rows]
            md = ["| " + " | ".join(norm[0]) + " |", "| " + " | ".join(["---"] * cols) + " |"]
            md += ["| " + " | ".join(r) + " |" for r in norm[1:]]
            out.append("\n".join(md))
    return out


def extract_pptx(path: Path, prefer_markitdown: bool = False) -> dict:
    warnings: list[str] = []
    if prefer_markitdown:
        try:
            from markitdown import MarkItDown  # type: ignore

            res = MarkItDown().convert(str(path))
            return {"backend": "markitdown", "pages": None, "text": clean_text(res.text_content or ""), "warnings": warnings, "ocr_pages": [], "ocr_chars": 0}
        except ImportError:
            warnings.append("未安装 markitdown，已自动回退到内置 PPTX 解析器。")
        except Exception as e:
            warnings.append(f"markitdown 解析 PPTX 失败（{e}），已自动回退到内置 PPTX 解析器。")

    slides_md = []
    with zipfile.ZipFile(path, "r") as zf:
        slide_names = [n for n in zf.namelist() if re.fullmatch(r"ppt/slides/slide\d+\.xml", n)]
        slide_names.sort(key=lambda n: int(re.search(r"slide(\d+)\.xml$", n).group(1)))
        for idx, sname in enumerate(slide_names, 1):
            root = ET.fromstring(zf.read(sname))
            parts = []
            non_table = []
            for sp in root.iter():
                if sp.tag.endswith("}txBody") or sp.tag == "txBody":
                    non_table.extend(_xml_text(sp))
            if non_table:
                parts.append("\n".join(non_table))
            tables = _pptx_tables(root)
            if tables:
                parts.extend(tables)
            num = re.search(r"slide(\d+)\.xml$", sname).group(1)
            note_name = f"ppt/notesSlides/notesSlide{num}.xml"
            if note_name in zf.namelist():
                nroot = ET.fromstring(zf.read(note_name))
                ntxt = [l for l in _xml_text(nroot) if l != num]
                if ntxt:
                    parts.append("> 讲者备注：" + " ".join(ntxt))
            slides_md.append(f"## P{idx}\n\n" + ("\n\n".join(parts) if parts else "（本页无文字，可能为纯图页）"))
    return {"backend": "stdlib-pptx", "pages": len(slides_md), "text": "\n\n---\n\n".join(slides_md), "warnings": warnings, "ocr_pages": [], "ocr_chars": 0}


# ------------------------------------------------------------------ DOCX

def extract_docx(path: Path) -> dict:
    warnings: list[str] = []
    try:
        from markitdown import MarkItDown  # type: ignore

        res = MarkItDown().convert(str(path))
        return {"backend": "markitdown", "pages": None, "text": clean_text(res.text_content or ""), "warnings": warnings, "ocr_pages": [], "ocr_chars": 0}
    except ImportError:
        pass
    except Exception as e:
        warnings.append(f"markitdown 解析 DOCX 失败（{e}），已自动回退。")

    try:
        import docx  # type: ignore

        d = docx.Document(str(path))
        blocks = []
        for child in d.element.body.iterchildren():
            tag = child.tag.split("}")[-1]
            if tag == "p":
                p = docx.text.paragraph.Paragraph(child, d)
                t = p.text.strip()
                if not t:
                    continue
                style = (p.style.name or "").lower() if p.style else ""
                m = re.search(r"heading\s*(\d)|标题\s*(\d)", style)
                if m:
                    lvl = min(6, max(1, int(m.group(1) or m.group(2))))
                    blocks.append("#" * lvl + " " + t)
                else:
                    blocks.append(t)
            elif tag == "tbl":
                tbl = docx.table.Table(child, d)
                rows = [[c.text.strip().replace("\n", " ").replace("|", "\\|") for c in r.cells] for r in tbl.rows]
                if rows:
                    cols = max(len(r) for r in rows)
                    norm = [r + [""] * (cols - len(r)) for r in rows]
                    md = ["| " + " | ".join(norm[0]) + " |", "| " + " | ".join(["---"] * cols) + " |"]
                    md += ["| " + " | ".join(r) + " |" for r in norm[1:]]
                    blocks.append("\n".join(md))
        return {"backend": "python-docx", "pages": None, "text": clean_text("\n\n".join(blocks)), "warnings": warnings, "ocr_pages": [], "ocr_chars": 0}
    except ImportError:
        pass
    except Exception as e:
        warnings.append(f"python-docx 解析失败（{e}），已自动回退到内置 XML 解析器。")

    with zipfile.ZipFile(path, "r") as zf:
        root = ET.fromstring(zf.read("word/document.xml"))
    body = None
    for el in root:
        if el.tag.endswith("}body") or el.tag == "body":
            body = el
            break
    blocks = []
    if body is not None:
        for child in body:
            tag = child.tag.split("}")[-1]
            if tag == "p":
                txt = "".join(t.text for t in child.iter() if (t.tag.endswith("}t") or t.tag == "t") and t.text).strip()
                if txt:
                    blocks.append(txt)
            elif tag == "tbl":
                rows = []
                for tr in child:
                    if tr.tag.split("}")[-1] != "tr":
                        continue
                    cells = []
                    for tc in tr:
                        if tc.tag.split("}")[-1] == "tc":
                            c = " ".join(_xml_text(tc)).replace("|", "\\|")
                            cells.append(c)
                    if cells:
                        rows.append(cells)
                if rows:
                    cols = max(len(r) for r in rows)
                    norm = [r + [""] * (cols - len(r)) for r in rows]
                    md = ["| " + " | ".join(norm[0]) + " |", "| " + " | ".join(["---"] * cols) + " |"]
                    md += ["| " + " | ".join(r) + " |" for r in norm[1:]]
                    blocks.append("\n".join(md))
    return {"backend": "stdlib-docx", "pages": None, "text": clean_text("\n\n".join(blocks)), "warnings": warnings, "ocr_pages": [], "ocr_chars": 0}


# ------------------------------------------------------------------ main

def ingest_one(
    src: Path,
    out_dir: Path,
    src_id: str | None = None,
    prefer_markitdown: bool = False,
    render_visuals: bool = False,
    ocr_mode: str = "auto",
    layout_mode: str = "auto",
) -> dict:
    sid = src_id or re.sub(r"[^A-Za-z0-9\u4e00-\u9fff_-]+", "_", src.stem).strip("_") or "source"
    ext = src.suffix.lower()
    if ext == ".pdf":
        res = extract_pdf(
            src,
            render_dir=(out_dir / "pages") if render_visuals else None,
            sid=sid,
            ocr_mode=ocr_mode,
            layout_mode=layout_mode,
        )
    elif ext == ".pptx":
        res = extract_pptx(src, prefer_markitdown=prefer_markitdown)
    elif ext == ".docx":
        res = extract_docx(src)
    elif ext in (".md", ".txt"):
        res = {"backend": "plain", "pages": None, "text": clean_text(src.read_text(encoding="utf-8-sig", errors="replace")), "warnings": [], "ocr_pages": [], "ocr_chars": 0}
    else:
        raise RuntimeError(f"不支持的文件类型：{ext}")

    out_file = out_dir / f"{sid}.md"
    ocr_note = f"（OCR 补全 {len(res['ocr_pages'])} 页 / {res['ocr_chars']} 字）" if res.get("ocr_pages") else ""
    header = [
        f"# {src.name}",
        "",
        f"- 来源 ID：`{sid}`",
        f"- 原文件：`{src.name}`",
        f"- 抽取后端：`{res['backend']}`{ocr_note}",
        f"- 页数/幻灯片数：`{res['pages'] if res['pages'] is not None else '未分页'}`",
        f"- SHA-256：`{sha256_file(src)[:16]}`",
        "",
        "---",
        "",
    ]
    out_file.write_text("\n".join(header) + res["text"] + "\n", encoding="utf-8")
    return {
        "id": sid,
        "file": src.name,
        "kind": ext.lstrip(".").upper(),
        "backend": res["backend"],
        "pages": res["pages"],
        "chars": len(res["text"]),
        "ocr_pages": res.get("ocr_pages", []),
        "ocr_chars": res.get("ocr_chars", 0),
        "sha256": sha256_file(src),
        "extracted": out_file.name,
        "warnings": res["warnings"],
    }


def main():
    utf8_stdout()
    ap = argparse.ArgumentParser(description="Extract PDF/PPTX/DOCX courseware into page-numbered Markdown (知枝 v2.2)")
    ap.add_argument("target", help="单个课件文件，或包含多个课件的目录")
    ap.add_argument("-o", "--out", help="输出目录（默认：<target同级>/extracted 或 <target>/../extracted）")
    ap.add_argument("--id", help="仅处理单文件时指定来源 ID")
    ap.add_argument("--prefer-markitdown", action="store_true", help="PPTX 也优先使用 MarkItDown")
    ap.add_argument("--render-visuals", action="store_true", help="将 PDF 中少字多图的页面渲染到 extracted/pages/ 供看图核对")
    ap.add_argument("--ocr", choices=["auto", "all", "off"], default="auto", help="RapidOCR 图像文字补全策略（默认 auto：仅对少字图页自动 OCR）")
    ap.add_argument("--layout", choices=["auto", "off"], default="auto", help="pymupdf4llm 版面与表格增强（默认 auto）")
    a = ap.parse_args()

    target = Path(a.target).resolve()
    if target.is_file():
        files = [target]
        default_out = target.parent.parent / "extracted" if target.parent.name == "sources" else target.parent / "extracted"
    elif target.is_dir():
        files = sorted(p for p in target.iterdir() if p.is_file() and p.suffix.lower() in SUPPORTED)
        default_out = target.parent / "extracted" if target.name == "sources" else target / "extracted"
    else:
        raise SystemExit(f"找不到路径：{target}")

    if not files:
        raise SystemExit(f"未找到可处理的课件文件（支持：{', '.join(sorted(SUPPORTED))}）")

    out_dir = Path(a.out).resolve() if a.out else default_out
    out_dir.mkdir(parents=True, exist_ok=True)

    manifest = []
    errors = 0
    used_ids: set[str] = set()
    for f in files:
        try:
            base_id = (a.id if len(files) == 1 and a.id else
                       re.sub(r"[^A-Za-z0-9\u4e00-\u9fff_-]+", "_", f.stem).strip("_") or "source")
            sid = base_id
            if sid in used_ids:
                sid = f"{base_id}_{f.suffix.lstrip('.').lower()}"
            n_dup = 2
            while sid in used_ids:
                sid = f"{base_id}_{n_dup}"
                n_dup += 1
            used_ids.add(sid)
            entry = ingest_one(
                f,
                out_dir,
                src_id=sid,
                prefer_markitdown=a.prefer_markitdown,
                render_visuals=a.render_visuals,
                ocr_mode=a.ocr,
                layout_mode=a.layout,
            )
            manifest.append(entry)
            pg = f"{entry['pages']} 页" if entry["pages"] is not None else "连续文本"
            ocr_info = f", OCR 补全 {len(entry['ocr_pages'])} 页/{entry['ocr_chars']} 字" if entry["ocr_pages"] else ""
            print(f"  ✓ {f.name} -> {entry['extracted']} ({entry['backend']}, {pg}, {entry['chars']} 字{ocr_info})")
            for w in entry["warnings"]:
                print(f"    ! 提示：{w}")
        except Exception as e:
            errors += 1
            print(f"  ✗ {f.name}: {e}")

    (out_dir / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"抽取完成：{len(manifest)} 份成功，{errors} 份失败。清单：{out_dir / 'manifest.json'}")
    if errors:
        sys.exit(1)


if __name__ == "__main__":
    main()
