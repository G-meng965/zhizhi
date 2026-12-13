# 全英课程 / 双语期末备考写作规范（`mode: "bilingual-en"`）

当原始课件为全英文教材/PPT，或期末考试采用全英文试卷（但希望用中文无障碍理解底层原理）时，在 `course.json` 中设置：

```json
{
  "mode": "bilingual-en"
}
```

（若普通中文课程含大量高频英文专业术语，也可设置 `"bilingual_toggle": true` 启用顶栏「英考视野」按钮。）

---

## 1. 三层递进原则（拒绝“洋泾浜”混写）

1. **原理精讲层（90% 流畅中文 + 英文术语焊接）**
   - 用最自然、无障碍的中文把逻辑、因果与直觉讲透，绝不做生硬的逐句机翻。
   - 凡是**考场高频专业名词、模型名称、熟词僻义**，首次出现时统一用双行语法焊接英文原词：
     - 缩写类：`[[ROI|投资回报率|Return on Investment]]`
     - 术语类：`[[道德风险|Moral Hazard]]`（两段式：中文在上方、英文在下方；开启顶栏「英考视野」后，中文释义自动隐去，直接显示 `Moral Hazard`，点击可临时偷看中文）
   - 同单元后续复现会自动收束为轻下划线悬停提示，保持行文清净。

2. **定义与踩分层（`:::def` 三轨合一）**
   - 在 `:::def` 中新增 `@en` 槽位，收录**课件原句英文定义或简答题可直接复用的英文踩分句**，并与 `@plain` 白话本质配对：
     ```markdown
     :::def 道德风险 · Moral Hazard
     指交易双方在签约后，掌握信息优势的一方因不必独自承担全部风险后果，而采取损害另一方利益的隐蔽行为。
     @en A situation where one party takes ==excessive risks== after a contract is signed because the ==costs of failure are borne by another party==.
     @plain 买了全险之后开车变莽——反正出事保险公司兜底。
     :::
     ```
   - 在 `@en` 中使用 `==英文关键词==`，可与顶栏「默写自测」无缝联动。

3. **节后真题层（全英题干 + 折叠破题词 + 双轨解析）**
   - 在 `:::check` 中坚持**纯英文原题题干**，避免做中文翻译题导致考场不适应；
   - 通过 `H:` 提供折叠的破题提示（标出 `LEAST likely` / `EXCEPT` / `Distinguish` 等陷阱指令词与对应中文考点），通过 `EN:` 与 `A:` 提供英文示范作答 + 中文逻辑拆解：
     ```markdown
     :::check 本节全英实战（先独立读题，卡壳再点破题提示）
     Q: Which of the following is LEAST likely to lower the Break-Even Point (BEP)?
     - A. Raising unit selling price (P)
     - B. Reducing fixed costs (FC)
     - C. Increasing sales volume by 20%
     - D. Cutting unit variable cost (VC)
     H: 盯住否定词 **LEAST likely**（最不可能）；回顾 `BEP = FC / (P - VC)` 中哪些变量真正决定盈亏平衡点。
     EN: **C.** Changing sales volume moves profit along the revenue-cost line but ==does not alter the Break-Even Point itself==, which depends solely on `FC`, `P`, and `VC`.
     A: 选 **C**。销量增加只会让当前利润远离盈亏线（增大安全边际），并不会改变“至少卖多少件才保本”的临界门槛本身。
     :::
     ```

## 2. 全书末尾的轻量化考场收口

建议在全书最后一个单元末尾（融入正文流，不另建独立弹窗页）附一张 **「高频英文题干指令词与易混术语对照表」**，覆盖 `Distinguish / Evaluate / Justify / Assume / Ceteris paribus / EXCEPT / LEAST likely` 等考场高频审题锚点。
