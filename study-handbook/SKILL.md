---
name: study-handbook
description: 知枝（Zhizhi）学习手册生成工具：将课程课件（PDF / PPTX / DOCX / 复习提纲 / 全英真题）整理并构建为面向 PC 与平板横屏、极简纸感、可离线顺畅阅读的单文件交互式 HTML 学习手册。适用于系统精讲手册、期末冲刺复习册与全英课程双语备考。
---

# 知枝 · Study Handbook v2.5.1

## 制作资料三宗旨（最高总纲，所有环节无条件服从）

1. **完整可靠性（守底线）**：涵盖参考文件的全部核心知识点，不漏考点、不凭空编造；可自行检索补充辅助理解的素材，但须与原件权威口径分明；若有删略、缺失页或口径冲突，必须特地向用户说明。
2. **高效易懂性（提效率）**：一切排版与交互功能仅为便于阅读和理解服务，拒绝多余点击与炫技装饰；想尽办法用尽可能简洁、直击本质的语言把知识讲清楚。
3. **逻辑连贯性（建体系）**：让知识沿一条严谨、连贯的主线推进，使学生清楚**为什么先学这一点、它和前面有什么联系，以及怎样引出下一步**。

---

本 Skill 把**内容精讲**与**页面工程**彻底分离：你只负责提纯课件、编写叙事流畅的 `course.json` 和 `units/*.md`，再调用脚本一键生成**面向 PC 端与平板横屏、暖纸绘本感、单页连续流畅阅读**的离线单文件 HTML：
- **默认彩绘皮肤 + 可插拔槽位协议（`U-09` / Slot Contract v1）**：默认内联 `the-tree`（彩铅水彩绘本包，仅 ~38 KB），离壳可直接完整打开；内置 `sketch-board` / `editorial-ink` 替换皮肤，并支持在知枝安卓阅读器（`v0.4.0+`）中自由热切换或导入外部 `.zip` 主题包。
- **核心阅读与图解能力**：`72rem` 宽展视野 + 克制四级彩字标题 + 封面「一句话主线」与细粒度彩铅思考路线（`U-05`）+ 左侧 ScrollSpy 双行目录 + 顶栏百分比自动阅读进度环 + 「上框下展」思考图 `:::think` + 直箭头复用分裂/汇聚导图 `:::branch` + 9-slice 流程卡 `:::flow` + D2 离线矢量架构图 `:::d2` + 轻量离线词表 `:::vocab` + 一键默写自测 + 全英课程专属 `bilingual-en` 双语备考模式（含 `C-03` 习题 `ZH:` 折叠译文）。

> **核心约束**：不手写整份 HTML/CSS/JS；严格遵守 `references/design-paradigm.md`（**封面与正文严禁写入工具链/版本对比等开发日志**；**默认禁用翻牌组件**；**成对/多概念辨析强制分行**；**普通中文课不塞 `@en` 英文定义与纯英考题**）；每门课必须在 `02_课程/<课程名>/` 独立工作区中制作。

## 运行环境与工具链分工

- **Python 3.10+（核心零强制依赖）**：`init.py`、`build.py`、`check.py`、`sync_skill.py`、`pack.py` 与 PPTX/DOCX 基础抽取仅用标准库。
- **课件解析增强（`ingest.py`）**：`pymupdf` + `pymupdf4llm`（精确页码/分栏/表格还原）+ `rapidocr-onnxruntime`（纯 CPU 离线自动补全扫描页与纯图 PPT）+ `markitdown`/`python-docx`。
- **离线图解体系（`build.py`）**：
  - 优先用 **`:::think`**（线性推进 + 框下无框展开机理）、**`:::branch`**（`1→N` 分裂 / `1→N→1` 汇聚 / `@sub` 二级分叉 / `@loop` 闭环）与 **`:::flow`**（3–5 步线性流程），自动吃满 `the-tree` 彩铅绘本风格且可随安卓阅读器一键换肤；
  - 多层系统架构与复杂网状依赖用 **`:::d2`**（本机装有 `D2` CLI 时自动编译为纯静态内联 `<svg>` 并缓存至 `course/.d2-cache/`）。
- **规范审核与审校**：`check.py --impeccable` 做静态离线与反模式门禁；复杂排错与全书终审可配合官方插件 **Chrome DevTools** 与 **Elephant-Goldfish Model**。

## 标准工作流（4 步 · 开课三问确认边界）

假设本 Skill 位于 `<SKILL_DIR>`（本工作区为 `01_知枝工具包`），新课程工作区位于 `<WS>`（如 `02_课程/<课程名>`）：

### 第 1 步：初始化工作区与抽取课件

1. 初始化课程工作区：
   ```bash
   python "<SKILL_DIR>/scripts/init.py" "<WS>" --id <英文ID> --title "<课程标题>"
   ```
2. 抽取 PDF / PPTX / DOCX（默认开启 `pymupdf4llm` 表格版面增强与 `RapidOCR` 少字图页自动补全）：
   ```bash
   python "<SKILL_DIR>/scripts/ingest.py" "<WS>/sources" -o "<WS>/extracted"
   ```
3. 核对 `<WS>/extracted/manifest.json`：关注 `ocr_pages` 补全结果与残余 `warnings`，对复杂图页用看图能力核对；若原件存在缺页或模糊无法辨认处，如实记录待告知用户。

### 第 2 步：开课三问与规划大纲（确认点 1）

阅读 `references/pedagogy.md` 与 `references/design-paradigm.md`（全英课程加读 `references/bilingual-exam.md`），先用**开课三问**（3 个简短选择题）与用户确认边界，再呈报逻辑主线与大纲：
1. **语言模式**：纯中文精讲（默认），还是全英课程/双语期末备考（`mode: "bilingual-en"`）？
2. **篇幅节奏**：系统完整精讲（覆盖全课件），还是考前冲刺速刷（明确标出删略范围）？
3. **推进方式**：先做 1 节样节试读确认手感，还是直接全本推进？

### 第 3 步：编写样节并核验（确认点 2）

按需阅读 `references/authoring.md` 与 `references/components.md`，写入 `<WS>/course/units/<uid>.md` 并更新 `<WS>/course/course.json`（推荐填写 `one_liner` 呈现封面一句话主线；默认启用 `the-tree` 彩铅主题包，无需手填）：
- **封面清净**：不写工具链或开发简介（`intro` 默认留空）。
- **来源收归节首**：在 front matter 的 `src:` 标注章节与页码范围，正文清净顺读。
- **概念辨析分行**：成对或多概念对比强制一行一概念或用规整表格，禁用翻牌。
- **图解选用得当**：演进/因果展开优先用 `:::think`、分化/汇聚用 `:::branch`、短流程用 `:::flow`，多层网状架构用 `:::d2`（顶层 `direction: down` + 子分组 `grid-columns: 2/3`）。

构建并执行规范性审核：
```bash
python "<SKILL_DIR>/scripts/build.py" "<WS>"
python "<SKILL_DIR>/scripts/check.py" "<WS>/dist/<文件名>.html" --impeccable
```
交付完整 Windows 路径由用户亲自试读把关。

### 第 4 步：全量扩写、口径核查与最终交付（确认点 3）

按确认后的深度与语气补齐其余章节，对照三宗旨核验：① 是否完整覆盖原件（若有删略须特地说明）；② 是否简洁无多余交互；③ 节与节之间承接是否流畅连贯。跑完 `build.py` + `check.py --impeccable` 确认 **0 错误 · 0 警告**，交付完整 Windows 路径并同步更新 `00_项目管理/项目入口与当前状态.md`。
