# 知枝安卓阅读器（Zhizhi Reader Android）· 开发进度与双核审查日志

## 当前状态
- **当前版本**：**v0.5.0（`U-12` 真单层 48dp 融合顶栏、隐藏 HTML 二级栏、左悬浮目录抽屉、单枚留痕/渐隐胶囊 + 手绘黑白主题图标与字号入齿轮设置正式签名版）**
- **完成时间**：2026-12-13
- **主力开发**：Antigravity
- **验收状态**：Node `annotator.js` 回归（含 `U-12` 融合顶栏/悬浮目录/进度浮层/学习芯片/字号桥接全场景）、Kotlin JVM 单元测试、`lintVitalRelease` 0 错误、`apksigner` 钉扎单签名与 `aapt2` 无痛覆盖门禁全部通过
- **最终可安装 APK**：`C:\Users\xiang\Documents\ChatGPT\zhizhi-reader-android\release\知枝_v0.5.0_平板横版.apk`
- **APK 签名校验**：APK Signature Scheme v2 通过（严格单签名者 `Number of signers: 1`），沿用钉扎长期正式签名证书（SHA-256 `b15382b5a5df4cd018843c0d944769df4ceab8fee0c8bd23ac228e4e824fde74`），固定包名 `com.zhizhi.reader`，`versionCode=6`，可在平板上直接覆盖 `v0.1.0`–`v0.4.0` 无损升级。

## 里程碑记录
- [x] **M0–M4（v0.1.0 首版交付，Tag `v0.1.0`）**：绿色便携 Android 构建链落地 `E:\_Local\`、离线双引擎批注（文字锚定高亮 + 分小节 SVG 圈画 + 悬浮批注笔记本 + 精确基线 OCC 乐观锁 + JSON 备份与 Markdown 导出），完成 Codex 3 轮审查与 1280×800 Chromium E2E 验收。
- [x] **M5（v0.2.0 核心体验升级，针对 Xiaomi Pad 5 Pro / MIUI 13.1.4 实测痛点）**：
  - **真·原生笔手分离（`ZhizhiWebView.dispatchTouchEvent`）**：在 Chromium 滚屏手势识别前由 Kotlin 原生拦截 `TOOL_TYPE_STYLUS` / `TOOL_TYPE_ERASER`，手指事件在「仅笔写」态 100% 直通原生 120Hz 滑屏，并支持严格流所有权（防断流、支持掌先落笔后接管、防 `FLAG_CANCELED` 误提交）与动态测量页顶栏放行区；
  - **纯防走神荧光笔**：彻底移除荧光笔态下的任何批注/编辑弹窗；默认 **「跟读渐隐」**（120fps Canvas 锚定滚动容器光带，抬笔保留 2.4 秒后柔和淡出，0 磁盘污染），顶栏一键可切 **「留痕高亮」**；
  - **小米焦点笔侧键 & 原生信号诊断面板**：标注态下支持 `KEYCODE_PAGE_UP`（单按切橡皮/切回当前笔，防长按连发）与 `KEYCODE_PAGE_DOWN`（清渐隐光带 / 撤销），右上角 `⋮` 内置「触控笔与侧键信号检测」实时面板（支持多指、悬停、`GenericMotion` 与 `KeyEvent`）；
  - **三大傻瓜式导书通道**：
    1. **一键「扫描微信/QQ新书」**：一次性开启所有文件访问后自动检索 `Download/WeiXin`、`Download/QQ`、`Tencent/QQfile_recv`、`Tencent/MicroMsg/Download`、`Download`、`Documents`，自动标出「新书 / 可更新 / 已在书架」；
    2. **微信 / QQ 聊天页直接分享或用其他应用打开**（`ACTION_VIEW` / `ACTION_SEND` / `ACTION_SEND_MULTIPLE` 全接入，统一防静默覆盖确认弹窗）；
    3. **按需同 Wi-Fi「电脑传书」**：开窗启动、关窗/切后台即断连的本地拖拽网页服务。
- [x] **M6（v0.2.0 Codex 2 轮独立安全与架构复核收口）**：
  - **阅读器离线与跨书强隔离**：每本书独立虚拟源 `https://b-<bookId>.zhizhi.invalid`（`localStorage` 跨书隔离）+ `addDocumentStartJavaScript` 提前封禁 WebRTC/WebSocket/EventSource/sendBeacon/ServiceWorker + `ServiceWorkerControllerCompat` 403 拦截 + 私有 `JavaScriptReplyProxy` 双向通道（移除 `window.ZhizhiReader` 暴露、分离 `window.ZhizhiChannel`、空原型封包防 `Object.prototype.toJSON` 窃取令牌）；
  - **退出无丢稿握手**：`flushAndFreeze` 等待挂起与排队修订全部确认后才退出；若保存冲突或超时不静默丢稿，弹出重试/留页/放弃三选一对话框；
  - **非破坏式橡皮预览**：擦除手势中仅标 `.zz-erasing` 预览、抬笔确认才写入状态，取消手势绝不污染磁盘；
  - **局域网传书全面加固**：仅绑定检测到的 Wi-Fi IPv4（不绑定 `0.0.0.0`）、79-bit 会话路径令牌 + 128-bit `X-Zhizhi-Token` 请求头 + 严格 `Host`/`Origin`/`Sec-Fetch-Site` 校验 + 有界队列与弱一致迭代器关闭活跃套接字 + 16KB 头部上限与绝对超时 + 流式写临时文件（响应前即时删除）+ 按单 IP 限流防误杀会话 + 统一串行入库队列；
  - **外部 ContentProvider 隔离**：`CancellationSignal` + 独立限时工作线程 + 临时文件暂存，防止卡顿外部提供方阻塞书架队列或耗尽内存；
  - **全量自动化验收通过**：Node `annotator.js` 回归测试全绿、Kotlin 8 项单元测试全绿、`lintVitalRelease` 0 错误、`apksigner` 钉扎证书校验通过、`aapt2` 确认 `versionCode=2 / versionName=0.2.0`。
- [x] **M7（v0.2.1 三项已确认优化落地：`U-03` / `U-07` / `U-08`）**：
  - **品牌更名「知枝」与冷启动柔和淡化（U-08）**：应用展示名、书架主标与 APK 交付名统一更名为 **「知枝」**；严格保留 `applicationId = com.zhizhi.reader`、`zhizhi_reader_prefs` 与 `filesDir/books` 目录保障无痛覆盖升级；新增冷启动居中叶脉 LOGO 柔和淡化入场（进程级标志 `splashShownThisProcess` 保证仅冷启动播一次，旋转/返回/微信分享直开绝不重播），并通过 `UiModeManager.setApplicationNightMode`（API 31+）对齐 Android 12+ 系统启动页深浅色；
  - **手写笔迹平滑三档可选（U-03）**：引入轻量零依赖 **1€ Filter（速度自适应低通滤波）** 并透传 Android 原生 `MotionEvent.eventTime` / `getHistoricalEventTime()` 真实采样时间戳，提供 **关闭（原笔迹）/ 轻度稳笔（默认）/ 强平滑圈画** 三档切换；每条笔迹独立落盘 `smooth` 字段，切换绝不影响历史笔迹且 100% 兼容旧版无 `smooth` 笔迹；落地**保角优先队列 RDP 压缩**（`downsampleToMax`）与共享 `recordDrawSample`，确保 >4,000 点长笔不丢 90° 尾拐角、亚像素抬笔端点精确保留、3 CSS px 折返短笔在轻度/强平滑下不消失；
  - **无痛覆盖更新硬门禁与局域网验签推送（U-07）**：`build_apk.ps1` 强制校验 `Number of signers: 1`、钉扎正式证书指纹、包名/应用名不漂移及 Git 追踪的单调 `versionCode` 底线；「电脑传书」新增 `POST /$sessionToken/upload-apk` 通道，落地独立不可变暂存路径、双标志（`GET_SIGNING_CERTIFICATES | GET_SIGNATURES`）归档验签、防降级拦截、受 `AppPrefs` 保护免被跨进程清理的待装 APK 生命周期管理，以及自有 `ZhizhiFileProvider` 安全拉起系统安装器；同步加固 `LanDropServer` 同步限流永不淘汰已封禁 IP；
  - **三轮 Codex 独立只读审查 + 全量自动化验收**：Node `annotator.js` 回归测试全绿（含 1€ 批处理不变性、3px 折返短笔、>4,000 点 90° 尾拐角与亚像素抬笔）、Kotlin 9 项单元测试全绿、`lintVitalRelease` 0 错误、`apksigner` 单签名钉扎校验通过、`aapt2` 确认 `versionCode=3 / versionName=0.2.1 / label=知枝`。
- [x] **M8（v0.3.0 实装交付：`U-06a` / `U-06b` / `U-09` 生长槽位 / 导出带勾画图片 / Codex 审查全面加固）**：
  - **U-06a 极简暖纸书架与 3 套 GPT 生长意象**：顶栏收敛为「品牌 + 弹性搜索 + 嫩芽添书 + 彩铅齿轮」，暖木「最近在读」横幅仅对真正打开过的书籍展示，内置 3 套 GPT 彩铅生长意象（A 圆润种子 / B 压花叶脉 / C 日系斜枝开花，默认 C，设置可切）；修正 `199/200` 进度取整提前误标「已学完」或终态开花；书卡 `⋮` 保留单书 JSON 备份与损坏批注直接恢复（`replaceCorruptTarget=true`），全库备份自动跳过坏书并提示以防卡死健康书籍；
  - **U-06b 单层常驻融合顶栏与双向留痕/渐隐开关**：`52dp` 单层顶栏（外包 `fillViewport` 横向滚动防窄屏/大字体裁切）同时常驻「已读数量/进度」、「荧光笔/铅笔/橡皮」、「4 色色板（点橡皮不缩回）」、「撤销」与「不消失（默认留痕）↔ 渐隐（约 2.5 秒渐隐，同时作用于荧光笔与铅笔）」双向按钮；笔触粗细与三档 1€ 平滑移入齿轮设置；渐隐与持久化撤销/橡皮严格隔离（一笔橡皮绝不同时删渐隐线和已保存勾画），DOM 与原生两路共用 `recordFadeDrawSample` 保留短回钩极值与安全抽稀；兼顾旧版 `touchMarkup=true` 升级首滑防误画、笔模式下点已有高亮弹窗、外接全键盘 PageUp/PageDown 不被误拦截、只读态禁用撤销与清空；
  - **导出带勾画高清 PNG（替代阅读页 Markdown/JSON 导出）**：基于 `PixelCopy` + `WebView.postVisualStateCallback` 帧同步 + 瞬时滚动（`html.zz-capture-active` 关闭平滑滚动），支持「当前画面」与「当前小节长图（上限 8 屏、24 MiB 内存红线 + 宽屏缩放 ≤1600px、直接流式压缩 PNG）」；采集前自动关闭批注抽屉、隐藏粘性侧栏 `.sb` 并保护 `localStorage` 阅读进度不被滚动污染；修复章节间隙选错第一节、PixelCopy 取消位图回收竞争、API 29+ `IS_PENDING` 发布校验与 API 26–28 另存跨生命周期流式复制；
  - **OCC 退出冲突 LWW 合并与防丢稿加固**：退出期保存冲突时合并磁盘较新笔记并推进 `committedRevision` 使重试一次成功；迟到拒绝跨 3.5 秒超时仍保留本地待保存草稿不静默丢稿；
  - **全量自动化验收通过**：Node `annotator.js` 回归测试全绿（覆盖章节间隙检测、渐隐撤销/橡皮隔离、连续划过不混擦、OCC 冲突 LWW 合并与超时迟到拒绝）、Kotlin 12 项单元测试全绿、`lintVitalRelease` 0 错误、`apksigner` 单签名钉扎校验通过、`aapt2` 确认 `versionCode=4 / versionName=0.3.0 / label=知枝`，`build_apk.ps1` 单调底线已同步升至 `4L`。
- [x] **M9（v0.4.0 实装交付：`U-10` 荧光笔双独立自由/选字模式与留痕缺陷根治 + `U-11` 可插拔主题美术包引擎）**：
  - **荧光笔四象限独立设置（`U-10`）**：阅读页齿轮设置拆分为 `荧光笔（不消失）：自由 | 选字`（默认选字）与 `荧光笔（渐隐）：自由 | 选字`（默认自由）；新增「渐隐 × 选字」（贴字矩形自动渐隐，0 落盘、与持久化撤销/橡皮严格隔离）与「不消失 × 自由」（独立 `mix-blend-mode` 混合层矢量荧光笔迹，通过向后兼容的 `InkStroke.kind = "hl"` 与 `pink` 颜色落盘保存，支持橡皮擦除、撤销与高清图导出）；
  - **根治三处不消失荧光笔丢失/拦笔 Bug**：① 封面（`header.cover`）、章头（`header.ch-head`）与页脚（`footer.foot`）全部纳入稳定锚定容器（`__cover__` / `__ch_<id>` / `__foot__`），彻底消除“封面/章头能预览松手消失”；② `nativeUp` / `pointerup` 缓存最后有效非空选区末点，抬笔漂移或短划不再吞掉已预览高亮；③ `mark.k` / `.term` 仅在开启「默写自测 / 英考视野」时走 `tap-only`，普通阅读可直接起笔标记；
  - **可插拔主题美术包引擎（`U-11` · Slot Contract v1）**：内置 3 套同源主题包（默认 `the-tree` 彩铅绘本、`sketch-board` 手绘白板、`editorial-ink` 素纸青墨，外加「跟随书本默认」），由 `ThemePackRepository` + `BookAssetPathHandler` 通过同源 `/reader/theme/<id>/<rev>.css` 零重载实时热切换；支持书架设置导入与管理外部 `.zip` / `.zztheme.zip` 主题包（自动剥离单层压缩目录、缺失槽位自动回退 `the-tree`、可选加载 C 类书架生长图与顶栏图标，严格执行包体上限、防 Zip-Slip、SVG 脚本/外链拦截与 CSS 白名单校验）；
  - **全量自动化验收通过**：Node `annotator.js` 回归测试全绿（覆盖封面/章头高亮、抬笔回弹保护、`mark.k` 双态、渐隐选字、自由留痕与同源主题覆写）、Kotlin 16 项单元测试全绿（含 `ThemePackRepositoryTest` 真实内置包与恶意 ZIP/SVG 拦截测试）、`lintVitalRelease` 0 错误、`apksigner` 单签名钉扎校验通过、`aapt2` 确认 `versionCode=5 / versionName=0.4.0 / label=知枝`，`build_apk.ps1` 单调底线已同步升至 `5L`。
