# 知枝 · Study Handbook Skill（v2.5.1）

把课程课件（`PDF` / `PPTX` / `DOCX` / 扫描截图 / 复习提纲 / 全英真题）整理并构建为**面向 PC 与平板横屏、极简暖纸绘本感、纯离线单文件交互式 HTML 学习手册**的跨 Agent 技能包。

生成的 HTML 手册**不依赖任何服务器或网络**：电脑/手机浏览器双击即可使用；若配合**知枝安卓平板阅读器（v0.5.0）**，还能实现书架管理、防掌触手写、侧键快切橡皮/撤销、「不消失 / 2.5 秒渐隐」双态荧光笔批注与高清长图导出。

---

## 一、零接触快速上手（给人类使用者 / 评审老师）

1. **安装 Skill 到你的 AI Agent**：
   - 将本目录 `study-handbook/`（或 Release 中的压缩包解压后）放入你所用 AI 工具的 Skills 目录，例如：
     - `.agent/skills/study-handbook/`（Antigravity / 通用工作区技能目录）
     - `~/.claude/skills/study-handbook/` 或 `.claude/skills/study-handbook/`（Claude Code）
     - 也可直接把本目录路径告诉支持本地文件夹阅读的 AI 编程/桌面 Agent。
2. **直接把课件扔给 Agent**：
   对你的 Agent 发送类似下面的一句话：
   > 请先阅读 `study-handbook/SKILL.md`，帮我把这批课程 PPT/PDF 整理成一份知枝离线学习手册。
3. **打开生成的纯离线 HTML**：
   Agent 会自动抽取课件、按「完整可靠、高效易懂、逻辑连贯」三宗旨编写精讲源稿并构建出单个 `.html` 文件（几百 KB），双击即可离线阅读、做题、默写自测与参数演算。

---

## 二、Agent 零接触执行协议（给 AI Agent）

如果你是接管本任务的 AI Agent，请严格按以下顺序工作：

1. **先读规范**：阅读 [SKILL.md](SKILL.md)，再按需查阅 `references/pedagogy.md`、`references/design-paradigm.md`、`references/authoring.md`、`references/components.md`（全英课程加读 `references/bilingual-exam.md`）。
2. **初始化课程工作区并抽取课件**：
   ```bash
   python "<SKILL_DIR>/scripts/init.py" "./courses/<course-slug>" --id <course-id> --title "<课程标题>"
   python "<SKILL_DIR>/scripts/ingest.py" "./courses/<course-slug>/sources" -o "./courses/<course-slug>/extracted"
   ```
3. **编写课程源稿**（禁止手写整份 HTML/CSS/JS）：
   - 仅编辑 `<WS>/course/course.json` 与 `<WS>/course/units/*.md`；
   - 图解优先使用内置彩铅组件 `:::think`、`:::branch`、`:::flow` 及词表 `:::vocab`，复杂多层架构使用 `:::d2`（若本机安装 `D2` CLI 会自动离线编译为内联 SVG）。
4. **构建与自动化质检**：
   ```bash
   python "<SKILL_DIR>/scripts/build.py" "./courses/<course-slug>"
   python "<SKILL_DIR>/scripts/check.py" "./courses/<course-slug>/dist/<文件名>.html" --impeccable
   ```
   确认输出 `0 错误 · 0 警告` 后，将最终单文件 `.html` 交付给用户。

---

## 三、环境依赖说明（渐进增强，核心零强依赖）

- **必选基础环境**：仅 **Python 3.10+** 标准库即可完成 `init.py`、`build.py`、`check.py`、`pack.py` 与常规 `.pptx`/`.docx` 抽取，以及完整 `the-tree` / `sketch-board` / `editorial-ink` 离线主题包打包。
- **可选增强组件**（按需安装，缺失时自动优雅回退）：
  ```bash
  pip install -r requirements-optional.txt
  ```
  包含 `pymupdf`、`pymupdf4llm`（PDF 精确页码与分栏表格还原）、`rapidocr-onnxruntime`（纯 CPU 离线图页/扫描件 OCR）、`markitdown`（办公文档转换），以及独立单二进制 `D2` CLI（用于 `:::d2` 矢量架构图渲染）。
- **快速自检样例**：仓库内置最小示范工程 `examples/demo-payment-security`，可直接运行 `python scripts/build.py examples/demo-payment-security` 验证本地构建链路是否畅通。
