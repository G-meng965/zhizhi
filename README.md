# 知枝（Zhizhi）—— AI 课程资料生成 Skill 与配套安卓平板学习阅读器

> **一句话说清知枝是什么**：知枝不是一个“只能在线聊天的网站”，而是一套由 **「AI 生成端 Skill 工具包」** 与 **「安卓平板学习阅读器」** 组成的离线学习系统。  
> **平时怎么用**：把课件（PPT / PDF / Word / 截图）直接扔给你的 AI Agent，它会按知枝 Skill 生成一份几百 KB 的**纯离线单文件 HTML 复习网页**（电脑、手机双击即看）；如果你有安卓平板和手写笔，再把网页导入**配套安卓 APK 阅读器**即可书架管书、防掌触手写批注与导出高清长图。

---

## 一、零接触快速体验（无需配环境、无需服务器）

### 1. 在线体验成品手册与平板批注模拟（GitHub Pages 静态演示 · 无需配置环境）
- **在线体验主页**：[https://g-meng965.github.io/zhizhi/](https://g-meng965.github.io/zhizhi/)
- **平板横屏手写批注模拟页**（[在线打开涂画](https://g-meng965.github.io/zhizhi/tablet-demo.html) · `docs/tablet-demo.html`）：复用知枝安卓 `v0.5.0` 同源批注内核，可在浏览器直接用鼠标/触屏试用 **荧光笔（不消失 / 2.5s 渐隐 × 贴字 / 自由涂画）**、**铅笔**、**橡皮** 与 **撤销**。
- **5 门新版 `v2.5.1` 课程样书**（全部搭载新版封面逻辑思考路线与 `the-tree` 彩铅绘本包）：
  - 《数据挖掘：理论与实践》：[在线打开](https://g-meng965.github.io/zhizhi/demos/data-mining.html)
  - 《信息系统分析与设计》：[在线打开](https://g-meng965.github.io/zhizhi/demos/isad.html)
  - 《商务规则建模》全英双语：[在线打开](https://g-meng965.github.io/zhizhi/demos/bilingual-rules.html)
  - 《四级高频 700 词》词表版：[在线打开](https://g-meng965.github.io/zhizhi/demos/cet4-700.html)
  - 《英语六级作文与翻译》三天速成：[在线打开](https://g-meng965.github.io/zhizhi/demos/cet6-sprint.html)

> 本地审阅也可直接双击打开 `docs/index.html` 浏览全部演示入口。

### 2. 在安卓平板上安装阅读器（即装即用）
- 下载仓库内签名安装包：[`releases/知枝_v0.5.0_平板横版.apk`](releases/知枝_v0.5.0_平板横版.apk)（Android 8.0+ 横屏平板，深度适配触控笔）。
- 导书方式：支持右上角 **「添书 → 扫描微信/QQ新书」**、**微信/QQ 直接分享至知枝**、以及 **同 Wi-Fi 电脑秒传**。
- 特色手写打磨：真单层 48dp 融合顶栏、笔手分离防掌触、触控笔侧键快切橡皮/撤销、三档 1€ 稳笔滤波、荧光笔 **「不消失 / 2.5 秒渐隐 × 贴字选字 / 自由手绘」** 四模式、带勾画长图导出与三套主题美术包零重载热切换。

---

## 二、给人类用户：如何把「知枝 Skill」装进你自己的 AI Agent

### 第 1 步：获取 Skill
- **方式 A（推荐）**：下载 [`releases/study-handbook-2.5.1.zip`](releases/study-handbook-2.5.1.zip) 并解压得到 `study-handbook/` 文件夹。
- **方式 B**：直接克隆本仓库后使用根目录下的 `study-handbook/`。

### 第 2 步：放到你的 Agent 技能目录
将 `study-handbook/` 放入你所用 AI 工具的 Skills 目录（不同工具常见路径如下，也可直接把文件夹路径发给支持本地读文件的 Agent）：
- Antigravity / 通用工作区：`<你的工作区>/.agent/skills/study-handbook/`
- Claude Code：`.claude/skills/study-handbook/` 或 `~/.claude/skills/study-handbook/`

### 第 3 步：直接把课件扔给 Agent
把老师的 PPT、PDF、Word 或截图发给 Agent，并复制发送这段指令：

```text
请先阅读 study-handbook/SKILL.md 与其中引用的规范文档，帮我把这批课程资料整理成一份「知枝」纯离线单文件 HTML 学习手册，并在构建后运行 check.py --impeccable 完成自检。
```

### 可选增强依赖（仅生成新课件时需要）
- 仅使用核心构建与校验（`init.py` / `build.py` / `check.py`）以及常规 `.pptx` / `.docx` 抽取：**仅需 Python 3.10+ 标准库，零第三方强依赖**。
- 若需要更强的 PDF 分栏/表格还原、扫描件纯 CPU 离线 OCR 或 `D2` 矢量架构图，可按需安装：
  ```bash
  pip install -r study-handbook/requirements-optional.txt
  ```
  另可选安装单二进制 CLI [D2](https://github.com/terrastruct/d2) 以编译 `:::d2` 架构图（未安装时核心彩铅图解 `:::think`、`:::branch`、`:::flow` 仍可 100% 正常使用）。

---

## 三、给 AI Agent 的零接触执行协议（Quickstart for AI Agents）

If you are an AI Agent reading this repository to help a user turn their slides/notes into a Zhizhi handbook:

1. **Read First**: Open [`study-handbook/SKILL.md`](study-handbook/SKILL.md), then read `references/pedagogy.md`, `references/design-paradigm.md`, `references/authoring.md`, and `references/components.md` (add `references/bilingual-exam.md` for English-taught courses).
2. **Initialize & Ingest**:
   ```bash
   python study-handbook/scripts/init.py ./my-course --id my-course --title "课程名称"
   python study-handbook/scripts/ingest.py ./my-course/sources -o ./my-course/extracted
   ```
   *(Quick smoke test right now without user files: `python study-handbook/scripts/build.py study-handbook/examples/demo-payment-security`)*
3. **Author Content Only (Never Hand-Code HTML)**:
   - Write structured `course.json` and `units/*.md` following the 3 core principles (**完整可靠、高效易懂、逻辑连贯**).
   - Use built-in diagram blocks (`:::think`, `:::branch`, `:::flow`, `:::vocab`, `:::d2`) and interactive calculators instead of raw HTML/CSS.
4. **Build & Verify**:
   ```bash
   python study-handbook/scripts/build.py ./my-course
   python study-handbook/scripts/check.py ./my-course/dist/<output>.html --impeccable
   ```
   Ensure `0 errors, 0 warnings`, then deliver the single self-contained `.html` file to the user.

---

## 四、仓库目录结构

```text
.
├── README.md                          # 本说明（面向人类评审与外部 AI Agent）
├── study-handbook/                    # 知枝 Skill v2.5.1 完整工具包（可直接装入 Agent）
│   ├── SKILL.md                       # Agent 主指令入口
│   ├── references/                    # 教学法、视觉范式、组件语法与双语规范
│   ├── scripts/                       # init / ingest / build / check / pack 流水线脚本
│   ├── assets/                        # 暖纸阅读器内核 CSS/JS 与三套离线主题美术包
│   └── examples/demo-payment-security/# 开箱即跑的最小构建示例工程
├── android-reader/                    # 配套安卓平板阅读器源码（Android / Kotlin / WebView）
├── releases/                          # 开箱即用产物（Skill ZIP 包 + 平板签名 APK）
│   ├── study-handbook-2.5.1.zip
│   └── 知枝_v0.5.0_平板横版.apk
└── docs/                              # GitHub Pages 纯静态在线体验站（无需服务器）
    ├── index.html
    ├── assets/                        # 真机实拍截图与品牌图标
    └── demos/                         # 可直接在线点击交互的 3 份代表学科 HTML 手册
```

---

## 五、开源生态致谢

知枝在纯离线稳定性的关键环节优先借力成熟开源项目，核心构建管线、图解引擎与平板批注交互层独立开发完成：
- [PyMuPDF](https://github.com/pymupdf/PyMuPDF) & [PyMuPDF4LLM](https://github.com/pymupdf/RAG) — PDF 解析、物理页码定位与分栏表格还原
- [MarkItDown](https://github.com/microsoft/markitdown) — PPTX / DOCX 办公文档结构化抽取
- [RapidOCR](https://github.com/RapidAI/RapidOCR) — 纯 CPU 离线图片与扫描页文字识别
- [D2](https://github.com/terrastruct/d2) — 声明式架构图离线编译内联 SVG
- [AndroidX WebKit](https://github.com/androidx/androidx) — 安卓平板端纯离线安全容器与本地虚拟源通道
