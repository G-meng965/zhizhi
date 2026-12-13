/* Zhizhi Reader Android · Hardened Offline Dual-Engine Annotator
   - Main-frame WebMessageListener channel + closure-scoped sessionToken
   - Exact base-revision OCC + save ack/rollback + client-side storage bounds
   - Pure DOM API popover (zero innerHTML), cross-unit selection, overlap chooser
   - Captured single-pointer session (setPointerCapture + lostpointercapture), batched eraser, ResizeObserver SVG */
(function (global) {
  "use strict";

  var VALID_STYLES = { highlight: true, underline: true, textcolor: true };
  var VALID_COLORS = { yellow: true, green: true, blue: true, pink: true };
  var VALID_INK_SMOOTH = { off: true, light: true, strong: true };
  var VALID_HL_INPUT = { free: true, text: true };
  var SMOOTH_PRESETS = {
    light: { minCutoff: 2.5, beta: 0.012, dCutoff: 1.0, minDistSq: 2.25 },
    strong: { minCutoff: 1.5, beta: 0.007, dCutoff: 1.0, minDistSq: 6 }
  };
  var INK_HEX = { red: "#C43C2E", pink: "#D1546A", blue: "#2C5270", green: "#1B6445", yellow: "#D49B00" };
  var INK_HEX_DARK = { red: "#F08070", pink: "#F08A9D", blue: "#8AB5D9", green: "#78C7A0", yellow: "#EBC352" };
  var HL_STROKE_HEX = { yellow: "#F5CE42", green: "#58C78E", blue: "#62ACEE", pink: "#EA788E", red: "#EA788E" };
  var HL_STROKE_HEX_DARK = { yellow: "#E2B638", green: "#52B788", blue: "#68A8E5", pink: "#E67A8E", red: "#E67A8E" };
  var HL_FREE_WIDTH = 20;
  var SWEEP_RGBA = {
    yellow: "rgba(246, 213, 92, 0.45)",
    green: "rgba(114, 207, 159, 0.42)",
    blue: "rgba(120, 184, 240, 0.42)",
    pink: "rgba(236, 134, 152, 0.42)"
  };
  var FADE_RGB = {
    yellow: "245, 206, 66",
    green: "88, 199, 142",
    blue: "98, 172, 238",
    pink: "234, 120, 142"
  };
  var FADE_INK_RGB = {
    red: "196, 60, 46",
    blue: "44, 82, 112",
    green: "27, 100, 69",
    yellow: "212, 155, 0"
  };
  var FADE_INK_RGB_DARK = {
    red: "240, 128, 112",
    blue: "138, 181, 217",
    green: "120, 199, 160",
    yellow: "235, 195, 82"
  };
  var FADE_HOLD_MS = 2400;
  var FADE_OUT_MS = 850;

  // Client-side bounds aligned strictly with Kotlin BookModels.kt limits
  var MAX_HIGHLIGHTS = 5000;
  var MAX_STROKES = 3000;
  var MAX_EXACT_LEN = 10000;
  var MAX_NOTE_LEN = 20000;
  var MAX_STROKE_POINTS = 550;

  var SKIP_SELECTOR = "script, style, noscript, svg, .calc, button, input, select, textarea, .zz-ink-layer, .zz-pop, .zz-sweep-layer";
  var INTERACTIVE_SELECTOR = "header.top, .sb, .prog-pop, .zz-pop, button, a, input, select, textarea, summary, .calc, .order-ui, .steps, .tabs";

  var sessionToken = typeof __ZZ_SESSION_TOKEN__ === "string" ? __ZZ_SESSION_TOKEN__ : "";
  var initialBookId = typeof __ZZ_BOOK_ID__ === "string" ? __ZZ_BOOK_ID__ : (global.__ZZ_BOOK_ID__ || "");

  // Capture pristine built-ins & native WebMessage channel BEFORE any imported book script runs.
  var nativeJsonStringify = JSON.stringify;
  var nativeJsonParse = JSON.parse;
  var nativeObjectCreate = Object.create;
  var nativeObjectKeys = Object.keys;
  var nativeChannel = (global.ZhizhiChannel && typeof global.ZhizhiChannel.postMessage === "function")
    ? global.ZhizhiChannel
    : null;
  var boundPostMessage = nativeChannel ? nativeChannel.postMessage.bind(nativeChannel) : null;

  if (nativeChannel) {
    // Detach global channel reference so imported book scripts cannot access or spoof the bridge.
    try { delete global.ZhizhiChannel; } catch (e) {}
    if (global.ZhizhiChannel) {
      try {
        Object.defineProperty(global, "ZhizhiChannel", {
          value: undefined,
          writable: false,
          configurable: false
        });
      } catch (e) {}
    }
  }

  function postNative(type, payload) {
    // Null-prototype envelope prevents Object.prototype.toJSON from ever intercepting sessionToken.
    var msg = nativeObjectCreate(null);
    msg.type = type;
    msg.token = sessionToken;
    if (payload) {
      var keys = nativeObjectKeys(payload);
      for (var i = 0; i < keys.length; i++) {
        var k = keys[i];
        if (k !== "token" && k !== "type") msg[k] = payload[k];
      }
    }
    if (boundPostMessage) {
      try {
        boundPostMessage(nativeJsonStringify(msg));
        return;
      } catch (e) {}
    }
    var b = global.ZhizhiBridge;
    if (!b) return;
    try {
      if (type === "saveAnnotations" && b.saveAnnotations) b.saveAnnotations(msg.json);
      else if (type === "requestNoteEditor" && b.requestNoteEditor) b.requestNoteEditor(msg.id, msg.exact, msg.note);
      else if (type === "editableFocused" && b.setEditableFocused) b.setEditableFocused(!!msg.focused);
      else if (type === "themeChanged" && b.onThemeChanged) b.onThemeChanged(msg.theme);
      else if (type === "undoState" && b.onUndoStateChanged) b.onUndoStateChanged(!!msg.canUndo);
      else if (type === "progressChanged" && b.onProgressChanged) {
        b.onProgressChanged(msg.percent, msg.readCount, msg.totalCount, msg.activeUid, msg.activeTitle);
      } else if (type === "ready" && b.onAnnotatorReady) b.onAnnotatorReady();
    } catch (e) {}
  }

  var state = {
    version: 1,
    revision: 0,
    bookId: initialBookId,
    updatedAt: 0,
    highlights: [],
    strokes: []
  };

  var committedRevision = 0;
  var saveInFlight = false;
  var saveDirty = false;
  var hasHydrated = false;
  var isRestoring = false;
  var isExitFrozen = false;
  var exitRetryPending = false;
  var isCapturingPage = false;
  var captureProgressKey = "";
  var captureSavedProgressRaw = null;
  var lastReportedFadeActive = false;
  var isFusedBarActive = false;
  var isTocOpenState = false;
  var lastOverlaySig = "";
  var lastUiStateSig = "";

  var tool = {
    mode: "browse",
    hlColor: "yellow",
    hlStyle: "highlight",
    hlBehavior: "keep", // "keep" (默认不消失留痕) | "fade" (涂画后消失)
    hlFadeInput: "free", // "free" (自由涂画渐隐) | "text" (选字高亮渐隐)
    hlKeepInput: "text", // "text" (选字高亮留痕) | "free" (自由涂画留痕)
    markupFade: false,  // Unified 2-way switch: false = 不消失（默认）, true = 涂画后消失（作用于荧光笔与铅笔）
    inkColor: "red",
    inkWidth: 2.6,
    inkSmooth: "light", // "off" (原笔迹) | "light" (1€ 轻度稳笔) | "strong" (强平滑圈画)
    touchMarkup: false
  };

  function activeHlAction() {
    var isFade = !!(tool.markupFade || tool.hlBehavior === "fade");
    if (isFade) {
      return tool.hlFadeInput === "text" ? "fade-hl-text" : "fade-hl";
    }
    return tool.hlKeepInput === "free" ? "keep-hl-free" : "keep-hl";
  }

  var undoStack = [];
  var MAX_UNDO = 30;
  var activePopId = null;
  var activePopOverlapIds = [];
  var popEl = null;
  var sweepLayer = null;
  var fadeCanvas = null;
  var fadeCtx = null;
  var fadeStrokes = [];
  var fadeRafId = 0;
  var activeFadeStroke = null;
  var nativeGesture = null;
  var activeGesture = null;
  var unitResizeObserver = null;
  var observedUnits = typeof WeakSet !== "undefined" ? new WeakSet() : null;

  /* ---------- Utilities & Stable Readable Scope ---------- */
  function now() { return Date.now(); }

  function genId(prefix) {
    return (prefix || "a") + "_" + now().toString(36) + "_" + Math.random().toString(36).slice(2, 7);
  }

  function isDarkTheme() {
    var t = document.documentElement.getAttribute("data-theme");
    if (t === "dark") return true;
    if (t === "light") return false;
    return !!(global.matchMedia && global.matchMedia("(prefers-color-scheme: dark)").matches);
  }

  function currentThemeName() { return isDarkTheme() ? "dark" : "light"; }

  function getHbData() {
    var el = document.getElementById("hb-data");
    if (!el) return null;
    try { return JSON.parse(el.textContent || "{}"); } catch (e) { return null; }
  }

  function getReadableRoot() {
    return document.querySelector("main.main") || document.querySelector("main") || document.body;
  }

  var SECTION_CONTAINER_SELECTOR = "article.unit, header.cover, header.ch-head, footer.foot";

  function markReadableRoots() {
    var root = getReadableRoot();
    if (root && root.classList) root.classList.add("zz-readable-root");
    var cover = document.querySelector("header.cover");
    if (cover) {
      if (cover.classList) cover.classList.add("zz-readable-root");
      if (cover.getAttribute && !cover.getAttribute("data-zz-uid") && cover.setAttribute) {
        cover.setAttribute("data-zz-uid", "__cover__");
      }
    }
    var chHeads = document.querySelectorAll("header.ch-head");
    for (var c = 0; c < chHeads.length; c++) {
      var ch = chHeads[c];
      if (ch.classList) ch.classList.add("zz-readable-root");
      if (ch.getAttribute && !ch.getAttribute("data-zz-uid") && ch.setAttribute) {
        ch.setAttribute("data-zz-uid", "__ch_" + (ch.id || ("idx-" + (c + 1))));
      }
    }
    var units = document.querySelectorAll("article.unit");
    for (var i = 0; i < units.length; i++) {
      var u = units[i];
      if (u.getAttribute && !u.getAttribute("data-zz-uid") && u.setAttribute) {
        var stable = u.getAttribute("data-uid") || u.id || ("unit-idx-" + (i + 1));
        u.setAttribute("data-zz-uid", stable);
      }
    }
    var foot = document.querySelector("footer.foot");
    if (foot) {
      if (foot.classList) foot.classList.add("zz-readable-root");
      if (foot.getAttribute && !foot.getAttribute("data-zz-uid") && foot.setAttribute) {
        foot.setAttribute("data-zz-uid", "__foot__");
      }
    }
  }

  function getUnitContainers() {
    markReadableRoots();
    var units = Array.prototype.slice.call(document.querySelectorAll("article.unit"));
    if (units.length > 0) {
      var list = [];
      var cover = document.querySelector("header.cover");
      if (cover) list.push(cover);
      var chHeads = document.querySelectorAll("header.ch-head");
      for (var c = 0; c < chHeads.length; c++) list.push(chHeads[c]);
      for (var i = 0; i < units.length; i++) list.push(units[i]);
      var foot = document.querySelector("footer.foot");
      if (foot) list.push(foot);
      return list;
    }
    var root = getReadableRoot();
    return root ? [root] : [];
  }

  function getCaptureUnitContainers() {
    markReadableRoots();
    var units = Array.prototype.slice.call(document.querySelectorAll("article.unit"));
    if (units.length > 0) return units;
    var root = getReadableRoot();
    return root ? [root] : [];
  }

  function getUnitId(el) {
    if (!el) return "__main__";
    if (el.getAttribute) {
      var zzUid = el.getAttribute("data-zz-uid");
      if (zzUid) return zzUid;
    }
    if (el.matches && el.matches(SECTION_CONTAINER_SELECTOR)) {
      return el.getAttribute("data-zz-uid") || el.getAttribute("data-uid") || el.id || "__main__";
    }
    return "__main__";
  }

  function findUnitById(unitId) {
    var units = getUnitContainers();
    if (!unitId || unitId === "__main__") {
      return units.length === 1 && getUnitId(units[0]) === "__main__" ? units[0] : getReadableRoot();
    }
    for (var i = 0; i < units.length; i++) {
      if (getUnitId(units[i]) === unitId) return units[i];
    }
    return null;
  }

  function findContainingUnit(node) {
    var el = node && node.nodeType === 1 ? node : (node ? node.parentElement : null);
    if (!el) return getReadableRoot();
    var unit = el.closest ? el.closest(SECTION_CONTAINER_SELECTOR) : null;
    return unit || getReadableRoot();
  }

  function getUnitTitle(unitEl) {
    if (!unitEl) return "";
    var uid = getUnitId(unitEl);
    if (uid === "__cover__") return "封面与思考路线";
    if (uid === "__foot__") return "资料依据";
    var h = unitEl.querySelector ? unitEl.querySelector("h2, h1, h3, .u-title") : null;
    return h ? (h.textContent || "").replace(/\s+/g, " ").trim().slice(0, 60) : "";
  }

  function isSkippedNode(node) {
    var el = node && node.nodeType === 1 ? node : (node ? node.parentElement : null);
    return !!(el && el.closest && el.closest(SKIP_SELECTOR));
  }

  function collectTextNodes(unitEl) {
    var list = [];
    if (!unitEl) return { nodes: list, text: "" };
    var walker = document.createTreeWalker(
      unitEl,
      NodeFilter.SHOW_TEXT,
      {
        acceptNode: function (n) {
          if (!n.nodeValue || !n.nodeValue.length) return NodeFilter.FILTER_REJECT;
          if (isSkippedNode(n)) return NodeFilter.FILTER_REJECT;
          return NodeFilter.FILTER_ACCEPT;
        }
      },
      false
    );
    var offset = 0;
    var parts = [];
    var cur;
    while ((cur = walker.nextNode())) {
      var len = cur.nodeValue.length;
      list.push({ node: cur, start: offset, end: offset + len });
      parts.push(cur.nodeValue);
      offset += len;
    }
    return { nodes: list, text: parts.join("") };
  }

  function rangeToUnitOffsets(unitEl, range) {
    var collected = collectTextNodes(unitEl);
    var nodes = collected.nodes;
    if (!nodes.length) return null;

    var startOffset = -1;
    var endOffset = -1;

    for (var i = 0; i < nodes.length; i++) {
      var item = nodes[i];
      var tNode = item.node;
      var nodeRange = document.createRange();
      nodeRange.selectNodeContents(tNode);

      var cmpRangeEndToNodeStart = range.compareBoundaryPoints(Range.START_TO_END, nodeRange);
      var cmpRangeStartToNodeEnd = range.compareBoundaryPoints(Range.END_TO_START, nodeRange);
      if (cmpRangeEndToNodeStart <= 0 || cmpRangeStartToNodeEnd >= 0) continue;

      var localStart = range.startContainer === tNode
        ? Math.max(0, Math.min(tNode.nodeValue.length, range.startOffset))
        : 0;
      var localEnd = range.endContainer === tNode
        ? Math.max(0, Math.min(tNode.nodeValue.length, range.endOffset))
        : tNode.nodeValue.length;

      if (localEnd <= localStart) continue;
      if (startOffset === -1) startOffset = item.start + localStart;
      endOffset = item.start + localEnd;
    }

    if (startOffset < 0 || endOffset <= startOffset) return null;
    var exact = collected.text.slice(startOffset, endOffset);
    if (!exact.trim()) return null;
    if (exact.length > MAX_EXACT_LEN) {
      endOffset = startOffset + MAX_EXACT_LEN;
      exact = collected.text.slice(startOffset, endOffset);
    }
    return {
      unitId: getUnitId(unitEl),
      unitTitle: getUnitTitle(unitEl),
      startOffset: startOffset,
      endOffset: endOffset,
      exact: exact,
      prefix: collected.text.slice(Math.max(0, startOffset - 24), startOffset),
      suffix: collected.text.slice(endOffset, Math.min(collected.text.length, endOffset + 24))
    };
  }

  /**
   * Consistent candidate scorer for quote + context re-anchoring.
   * Evaluates ALL occurrences uniformly (never lets a contradicted stored offset bypass context checks).
   */
  function resolveOffsetsInUnit(unitText, ann, requireStrongContext) {
    if (!unitText || !ann || !ann.exact) return null;
    var exact = ann.exact;
    var pre = ann.prefix || "";
    var suf = ann.suffix || "";
    var hasContext = !!(pre || suf);

    function scoreOccurrence(idx) {
      var ctxScore = 0;
      if (pre) {
        var left = unitText.slice(Math.max(0, idx - pre.length), idx);
        if (left === pre) ctxScore += 30;
        else if (pre.length >= 6 && left.slice(-6) === pre.slice(-6)) ctxScore += 14;
        else if (pre.length >= 3 && left.slice(-3) === pre.slice(-3)) ctxScore += 6;
        else ctxScore -= 12;
      }
      if (suf) {
        var right = unitText.slice(idx + exact.length, idx + exact.length + suf.length);
        if (right === suf) ctxScore += 30;
        else if (suf.length >= 6 && right.slice(0, 6) === suf.slice(0, 6)) ctxScore += 14;
        else if (suf.length >= 3 && right.slice(0, 3) === suf.slice(0, 3)) ctxScore += 6;
        else ctxScore -= 12;
      }
      var exactOffsetBonus = (idx === ann.startOffset) ? 10 : 0;
      var distPenalty = Math.min(12, Math.abs(idx - (ann.startOffset || 0)) * 0.004);
      return {
        start: idx,
        end: idx + exact.length,
        ctxScore: ctxScore,
        total: ctxScore + exactOffsetBonus - distPenalty
      };
    }

    var candidates = [];
    var pos = 0;
    while (true) {
      var idx = unitText.indexOf(exact, pos);
      if (idx === -1) break;
      candidates.push(scoreOccurrence(idx));
      pos = idx + 1;
    }
    if (!candidates.length) return null;

    candidates.sort(function (a, b) { return b.total - a.total; });
    var top = candidates[0];
    var second = candidates.length > 1 ? candidates[1] : null;

    // Require non-contradicting context if context was recorded
    if (hasContext && top.ctxScore < 0) return null;
    if (requireStrongContext) {
      if (hasContext && top.ctxScore < 12) return null;
      if (!hasContext && (candidates.length > 1 || exact.length < 12)) return null;
      if (second && (top.total - second.total) < 6) return null;
    } else if (second && Math.abs(top.ctxScore - second.ctxScore) < 4 && top.ctxScore <= 0 && exact.length < 10) {
      return null;
    }

    return { start: top.start, end: top.end, ctxScore: top.ctxScore, total: top.total };
  }

  function wrapOffsetsInUnit(unitEl, start, end, ann) {
    var collected = collectTextNodes(unitEl);
    var slices = [];
    for (var i = 0; i < collected.nodes.length; i++) {
      var item = collected.nodes[i];
      if (item.end <= start || item.start >= end) continue;
      var localStart = Math.max(0, start - item.start);
      var localEnd = Math.min(item.node.nodeValue.length, end - item.start);
      if (localEnd > localStart) {
        slices.push({ node: item.node, localStart: localStart, localEnd: localEnd });
      }
    }
    if (!slices.length) return [];

    var style = VALID_STYLES[ann.style] ? ann.style : "highlight";
    var color = VALID_COLORS[ann.color] ? ann.color : "yellow";
    var hasNote = !!(ann.note && ann.note.trim());
    var created = [];

    for (var j = slices.length - 1; j >= 0; j--) {
      var sl = slices[j];
      var textNode = sl.node;
      var parent = textNode.parentNode;
      if (!parent) continue;

      var target = textNode;
      if (sl.localEnd < target.nodeValue.length) target.splitText(sl.localEnd);
      if (sl.localStart > 0) target = target.splitText(sl.localStart);

      var span = document.createElement("span");
      span.className = "zz-hl zz-style-" + style + " zz-c-" + color;
      span.setAttribute("data-zz-aid", ann.id);
      if (hasNote) span.setAttribute("data-zz-has-note", "1");
      if (j === slices.length - 1) span.setAttribute("data-zz-last", "1");

      parent.insertBefore(span, target);
      span.appendChild(target);
      created.push(span);
    }
    return created;
  }

  function unwrapAllHighlights() {
    var spans = Array.prototype.slice.call(document.querySelectorAll("span.zz-hl"));
    var parents = [];
    for (var i = 0; i < spans.length; i++) {
      var sp = spans[i];
      var parent = sp.parentNode;
      if (!parent) continue;
      while (sp.firstChild) parent.insertBefore(sp.firstChild, sp);
      parent.removeChild(sp);
      if (parents.indexOf(parent) === -1) parents.push(parent);
    }
    for (var p = 0; p < parents.length; p++) {
      if (parents[p] && parents[p].normalize) parents[p].normalize();
    }
  }

  function renderAllHighlights() {
    unwrapAllHighlights();
    var allUnits = getUnitContainers();
    var list = state.highlights || [];
    var unresolvedIds = [];

    for (var i = 0; i < list.length; i++) {
      var ann = list[i];
      var unitEl = findUnitById(ann.unitId);
      var resolved = null;

      if (unitEl) {
        var col = collectTextNodes(unitEl);
        resolved = resolveOffsetsInUnit(col.text, ann, false);
      }

      // Cross-unit fallback works even if a revised handbook collapsed to 1 unit
      if (!resolved && allUnits.length > 0) {
        var matches = [];
        for (var u = 0; u < allUnits.length; u++) {
          var candEl = allUnits[u];
          if (candEl === unitEl) continue;
          var candCol = collectTextNodes(candEl);
          var candRes = resolveOffsetsInUnit(candCol.text, ann, true);
          if (candRes) matches.push({ el: candEl, res: candRes });
        }
        if (matches.length === 1) {
          unitEl = matches[0].el;
          resolved = matches[0].res;
          ann.unitId = getUnitId(unitEl);
        }
      }

      if (unitEl && resolved) {
        ann.startOffset = resolved.start;
        ann.endOffset = resolved.end;
        ann.unresolved = false;
        wrapOffsetsInUnit(unitEl, resolved.start, resolved.end, ann);
      } else {
        ann.unresolved = true;
        unresolvedIds.push(ann.id);
      }
    }
    return unresolvedIds;
  }

  /* ---------- Exact Base-Revision OCC Persistence & Undo ---------- */
  function takeSnapshot() {
    return JSON.stringify({ highlights: state.highlights, strokes: state.strokes });
  }

  function pushUndo(snapshot) {
    undoStack.push(snapshot);
    if (undoStack.length > MAX_UNDO) undoStack.shift();
    notifyUndoState();
  }

  function clearUndoHistory() {
    undoStack = [];
    notifyUndoState();
  }

  function notifyUndoState() {
    postNative("undoState", { canUndo: undoStack.length > 0 });
  }

  function dispatchSaveNow() {
    if (isRestoring) return;
    var hasAsyncChannel = !!boundPostMessage;
    var baseRev = committedRevision;
    state.revision = baseRev + 1;
    state.updatedAt = now();
    if (hasAsyncChannel) {
      // Single-flight OCC: do NOT advance committedRevision until native ackSave confirms disk commit!
      saveInFlight = true;
      saveDirty = false;
    } else {
      // Synchronous test harness fallback without ackSave
      committedRevision = state.revision;
    }
    postNative("saveAnnotations", {
      baseRevision: baseRev,
      json: nativeJsonStringify(state)
    });
  }

  function persistState() {
    if (isRestoring || isExitFrozen) return;
    if (saveInFlight) {
      saveDirty = true;
      return;
    }
    dispatchSaveNow();
  }

  function addHighlightFromRange(range, style, color, openNoteAfter) {
    if (!range || range.collapsed || isRestoring || isExitFrozen) return null;
    var units = getUnitContainers();
    var anchors = [];
    for (var i = 0; i < units.length; i++) {
      var anchor = rangeToUnitOffsets(units[i], range);
      if (anchor) anchors.push(anchor);
    }
    if (!anchors.length) return null;
    if (state.highlights.length + anchors.length > MAX_HIGHLIGHTS) {
      postNative("limitWarning", { message: "本书高亮数量已达上限（" + MAX_HIGHLIGHTS + " 处）" });
      return null;
    }

    pushUndo(takeSnapshot());
    var created = [];
    for (var k = 0; k < anchors.length; k++) {
      var a = anchors[k];
      var ann = {
        id: genId("hl"),
        unitId: a.unitId,
        unitTitle: a.unitTitle,
        startOffset: a.startOffset,
        endOffset: a.endOffset,
        exact: a.exact,
        prefix: a.prefix,
        suffix: a.suffix,
        style: VALID_STYLES[style] ? style : "highlight",
        color: VALID_COLORS[color] ? color : "yellow",
        note: "",
        createdAt: now(),
        updatedAt: now()
      };
      state.highlights.push(ann);
      created.push(ann);
    }
    renderAllHighlights();
    persistState();

    var primary = created[0];
    if (openNoteAfter && primary) {
      postNative("requestNoteEditor", { id: primary.id, exact: primary.exact, note: "" });
    }
    return primary;
  }

  function findHighlight(id) {
    for (var i = 0; i < state.highlights.length; i++) {
      if (state.highlights[i].id === id) return state.highlights[i];
    }
    return null;
  }

  function updateHighlight(id, patch) {
    if (isRestoring || isExitFrozen) return false;
    var ann = findHighlight(id);
    if (!ann) return false;
    pushUndo(takeSnapshot());
    if (patch.color && VALID_COLORS[patch.color]) ann.color = patch.color;
    if (patch.style && VALID_STYLES[patch.style]) ann.style = patch.style;
    if (typeof patch.note === "string") ann.note = patch.note.slice(0, MAX_NOTE_LEN);
    ann.updatedAt = now();
    renderAllHighlights();
    persistState();
    return true;
  }

  function deleteHighlight(id) {
    if (isRestoring || isExitFrozen) return false;
    var idx = -1;
    for (var i = 0; i < state.highlights.length; i++) {
      if (state.highlights[i].id === id) { idx = i; break; }
    }
    if (idx === -1) return false;
    pushUndo(takeSnapshot());
    state.highlights.splice(idx, 1);
    hidePopover();
    renderAllHighlights();
    persistState();
    return true;
  }

  /* ---------- Pure-DOM Floating Edit Popover (Zero innerHTML!) ---------- */
  function collectOverlapIds(targetEl) {
    var ids = [];
    var cur = targetEl;
    while (cur && cur !== document.body) {
      if (cur.matches && cur.matches("span.zz-hl")) {
        var aid = cur.getAttribute("data-zz-aid");
        if (aid && ids.indexOf(aid) === -1) ids.push(aid);
      }
      cur = cur.parentElement;
    }
    return ids;
  }

  function ensurePopover() {
    if (popEl) return popEl;
    popEl = document.createElement("div");
    popEl.className = "zz-pop";
    popEl.hidden = true;
    popEl.addEventListener("click", function (e) {
      e.stopPropagation();
      var sw = e.target.closest ? e.target.closest("[data-pick-aid]") : null;
      if (sw) {
        activePopId = sw.getAttribute("data-pick-aid");
        refreshPopoverContent(activePopId);
        return;
      }
      var dot = e.target.closest ? e.target.closest(".zz-pop-dot") : null;
      if (dot && activePopId) {
        updateHighlight(activePopId, { color: dot.getAttribute("data-c") });
        refreshPopoverContent(activePopId);
        return;
      }
      var btn = e.target.closest ? e.target.closest(".zz-pop-btn") : null;
      if (!btn || !activePopId) return;
      var act = btn.getAttribute("data-act");
      if (act === "style") {
        updateHighlight(activePopId, { style: btn.getAttribute("data-s") });
        refreshPopoverContent(activePopId);
      } else if (act === "note") {
        var ann = findHighlight(activePopId);
        hidePopover();
        if (ann) postNative("requestNoteEditor", { id: ann.id, exact: ann.exact, note: ann.note || "" });
      } else if (act === "delete") {
        deleteHighlight(activePopId);
      }
    });
    document.body.appendChild(popEl);
    return popEl;
  }

  function makeBtn(cls, label, attrs) {
    var b = document.createElement("button");
    b.type = "button";
    b.className = cls;
    if (label) b.textContent = label;
    if (attrs) {
      var keys = Object.keys(attrs);
      for (var i = 0; i < keys.length; i++) b.setAttribute(keys[i], attrs[keys[i]]);
    }
    return b;
  }

  function refreshPopoverContent(id) {
    var ann = findHighlight(id);
    if (!ann) { hidePopover(); return; }
    var el = ensurePopover();
    while (el.firstChild) el.removeChild(el.firstChild);

    if (activePopOverlapIds.length > 1) {
      var row = document.createElement("div");
      row.className = "zz-pop-overlap";
      var lbl = document.createElement("span");
      lbl.textContent = "重叠标记：";
      row.appendChild(lbl);
      for (var oi = 0; oi < activePopOverlapIds.length; oi++) {
        var oid = activePopOverlapIds[oi];
        row.appendChild(makeBtn("zz-pop-btn" + (oid === id ? " on" : ""), "#" + (oi + 1), { "data-pick-aid": oid }));
      }
      el.appendChild(row);
    }

    var colors = ["yellow", "green", "blue", "pink"];
    for (var c = 0; c < colors.length; c++) {
      var col = colors[c];
      el.appendChild(makeBtn("zz-pop-dot" + (ann.color === col ? " on" : ""), "", { "data-c": col, "aria-label": col }));
    }

    var sep1 = document.createElement("span");
    sep1.className = "zz-pop-sep";
    el.appendChild(sep1);

    var styles = [
      { id: "highlight", label: "底色" },
      { id: "underline", label: "划线" },
      { id: "textcolor", label: "改字" }
    ];
    for (var s = 0; s < styles.length; s++) {
      var st = styles[s];
      el.appendChild(makeBtn("zz-pop-btn" + (ann.style === st.id ? " on" : ""), st.label, { "data-act": "style", "data-s": st.id }));
    }

    var sep2 = document.createElement("span");
    sep2.className = "zz-pop-sep";
    el.appendChild(sep2);

    el.appendChild(makeBtn("zz-pop-btn", ann.note ? "编辑批注" : "记批注", { "data-act": "note" }));
    el.appendChild(makeBtn("zz-pop-btn danger", "删除", { "data-act": "delete" }));

    if (ann.note && ann.note.trim()) {
      var preview = document.createElement("div");
      preview.className = "zz-pop-note-preview";
      preview.textContent = ann.note;
      el.appendChild(preview);
    }
  }

  function showPopoverForSpan(spanEl, overlapIds) {
    activePopOverlapIds = overlapIds || [];
    activePopId = activePopOverlapIds[0] || spanEl.getAttribute("data-zz-aid");
    refreshPopoverContent(activePopId);
    var el = ensurePopover();
    el.hidden = false;
    var rect = spanEl.getBoundingClientRect();
    var popRect = el.getBoundingClientRect();
    var left = Math.max(12, Math.min(window.innerWidth - popRect.width - 12, rect.left + rect.width / 2 - popRect.width / 2));
    var top = rect.top - popRect.height - 10;
    if (top < 60) top = rect.bottom + 10;
    top = Math.max(12, Math.min(window.innerHeight - popRect.height - 12, top));
    el.style.left = Math.round(left) + "px";
    el.style.top = Math.round(top) + "px";
  }

  function hidePopover() {
    activePopId = null;
    activePopOverlapIds = [];
    if (popEl) popEl.hidden = true;
  }

  /* ---------- Caret Range Helpers ---------- */
  function ensureSweepLayer() {
    if (sweepLayer) return sweepLayer;
    sweepLayer = document.createElement("div");
    sweepLayer.className = "zz-sweep-layer";
    document.body.appendChild(sweepLayer);
    return sweepLayer;
  }

  function caretPointFromXY(x, y) {
    if (document.caretRangeFromPoint) {
      var r = document.caretRangeFromPoint(x, y);
      if (r && r.startContainer) return { node: r.startContainer, offset: r.startOffset };
    }
    if (document.caretPositionFromPoint) {
      var p = document.caretPositionFromPoint(x, y);
      if (p && p.offsetNode) return { node: p.offsetNode, offset: p.offset };
    }
    return null;
  }

  function buildRangeFromPoints(a, b) {
    if (!a || !b) return null;
    try {
      var rA = document.createRange();
      rA.setStart(a.node, a.offset);
      rA.collapse(true);
      var rB = document.createRange();
      rB.setStart(b.node, b.offset);
      rB.collapse(true);

      var r = document.createRange();
      if (rA.compareBoundaryPoints(Range.START_TO_START, rB) <= 0) {
        r.setStart(a.node, a.offset);
        r.setEnd(b.node, b.offset);
      } else {
        r.setStart(b.node, b.offset);
        r.setEnd(a.node, a.offset);
      }
      return r;
    } catch (e) {
      return null;
    }
  }

  function isValidTextRange(r) {
    if (!r || r.collapsed) return false;
    try {
      var txt = typeof r.toString === "function" ? String(r.toString()) : "";
      if (txt.trim().length > 0) return true;
      var rects = typeof r.getClientRects === "function" ? r.getClientRects() : null;
      return !!(rects && rects.length > 0);
    } catch (e) {
      return false;
    }
  }

  function commitFadeTextRange(range, colorName) {
    if (!isValidTextRange(range)) return false;
    var rects = typeof range.getClientRects === "function" ? range.getClientRects() : null;
    if (!rects || !rects.length) return false;
    var anc = range.commonAncestorContainer || range.startContainer;
    var ancEl = anc && anc.nodeType === 1 ? anc : (anc ? anc.parentElement : null);
    var sEl = findScrollContainer(ancEl);
    var off = getScrollOffset(sEl);
    var sx = off[0], sy = off[1];
    var anchored = [];
    for (var i = 0; i < rects.length; i++) {
      var rc = rects[i];
      if (rc.width < 1 || rc.height < 1) continue;
      anchored.push([rc.left + sx, rc.top + sy, rc.width, rc.height]);
    }
    if (!anchored.length) return false;
    ensureFadeCanvas();
    fadeStrokes.push({
      kind: "hl-rects",
      color: VALID_COLORS[colorName] ? colorName : "yellow",
      scrollEl: sEl,
      rects: anchored,
      endedAt: now()
    });
    notifyFadeState();
    scheduleFadeRender();
    return true;
  }

  function renderSweepPreview(range, colorName) {
    var layer = ensureSweepLayer();
    while (layer.firstChild) layer.removeChild(layer.firstChild);
    if (!range || range.collapsed) return;
    var rects = range.getClientRects();
    var fill = SWEEP_RGBA[colorName] || SWEEP_RGBA.yellow;
    for (var i = 0; i < rects.length; i++) {
      var rc = rects[i];
      if (rc.width < 1 || rc.height < 1) continue;
      var box = document.createElement("div");
      box.className = "zz-sweep-rect";
      box.style.left = rc.left + "px";
      box.style.top = rc.top + "px";
      box.style.width = rc.width + "px";
      box.style.height = rc.height + "px";
      box.style.background = fill;
      layer.appendChild(box);
    }
  }

  function clearSweepPreview() {
    if (sweepLayer) {
      while (sweepLayer.firstChild) sweepLayer.removeChild(sweepLayer.firstChild);
    }
  }

  /* ---------- Follow-Reading Fade Highlighter Ribbon (120fps Canvas, Scroll-Anchored) ---------- */
  function viewportToClient(nx, ny) {
    var vv = global.visualViewport;
    if (vv && vv.width > 0 && vv.height > 0) {
      return [vv.offsetLeft + nx * vv.width, vv.offsetTop + ny * vv.height];
    }
    return [nx * window.innerWidth, ny * window.innerHeight];
  }

  function findScrollContainer(el) {
    var cur = el;
    var rootScroll = document.scrollingElement || document.documentElement;
    while (cur && cur !== document.body && cur !== rootScroll) {
      if (cur.nodeType === 1 && global.getComputedStyle) {
        try {
          var cs = global.getComputedStyle(cur);
          var oy = cs.overflowY;
          var ox = cs.overflowX;
          var scrollableY = (oy === "auto" || oy === "scroll") && cur.scrollHeight > cur.clientHeight + 2;
          var scrollableX = (ox === "auto" || ox === "scroll") && cur.scrollWidth > cur.clientWidth + 2;
          if (scrollableY || scrollableX) return cur;
        } catch (e) {}
      }
      cur = cur.parentElement;
    }
    return null;
  }

  function getScrollOffset(scrollEl) {
    if (scrollEl) {
      return [scrollEl.scrollLeft || 0, scrollEl.scrollTop || 0];
    }
    return [window.scrollX || 0, window.scrollY || 0];
  }

  function ensureFadeCanvas() {
    if (fadeCanvas && fadeCtx) return fadeCanvas;
    fadeCanvas = document.createElement("canvas");
    fadeCanvas.className = "zz-fade-canvas";
    document.body.appendChild(fadeCanvas);
    fadeCtx = fadeCanvas.getContext ? fadeCanvas.getContext("2d") : null;
    resizeFadeCanvas();
    return fadeCanvas;
  }

  function resizeFadeCanvas() {
    if (!fadeCanvas || !fadeCtx) return;
    var dpr = Math.min(2, window.devicePixelRatio || 1);
    var w = Math.max(1, Math.round(window.innerWidth));
    var h = Math.max(1, Math.round(window.innerHeight));
    if (fadeCanvas.width !== Math.round(w * dpr) || fadeCanvas.height !== Math.round(h * dpr)) {
      fadeCanvas.width = Math.round(w * dpr);
      fadeCanvas.height = Math.round(h * dpr);
      fadeCtx.setTransform(dpr, 0, 0, dpr, 0, 0);
    }
  }

  function scheduleFadeRender() {
    if (fadeRafId || typeof requestAnimationFrame !== "function") return;
    fadeRafId = requestAnimationFrame(renderFadeFrame);
  }

  function renderFadeFrame() {
    fadeRafId = 0;
    if (!fadeCanvas || !fadeCtx) return;
    resizeFadeCanvas();
    var w = window.innerWidth;
    var h = window.innerHeight;
    fadeCtx.clearRect(0, 0, w, h);

    var ts = now();
    var dark = isDarkTheme();
    var hlBaseAlpha = dark ? 0.42 : 0.48;
    var inkBaseAlpha = 0.88;
    var inkRgbMap = dark ? FADE_INK_RGB_DARK : FADE_INK_RGB;

    var alive = [];
    for (var i = 0; i < fadeStrokes.length; i++) {
      var st = fadeStrokes[i];
      var isInk = st.kind === "ink";
      var isRects = st.kind === "hl-rects";
      var baseAlpha = isInk ? inkBaseAlpha : hlBaseAlpha;
      var alpha = baseAlpha;
      if (st.endedAt > 0) {
        var elapsed = ts - st.endedAt;
        if (elapsed >= FADE_HOLD_MS + FADE_OUT_MS) continue;
        if (elapsed > FADE_HOLD_MS) {
          var t = (elapsed - FADE_HOLD_MS) / FADE_OUT_MS;
          alpha = baseAlpha * (1 - t * t);
        }
      }
      alive.push(st);

      var off = getScrollOffset(st.scrollEl);
      var sx = off[0];
      var sy = off[1];

      if (isRects) {
        var rList = st.rects || [];
        if (!rList.length) continue;
        var rectRgb = FADE_RGB[st.color] || FADE_RGB.yellow;
        fadeCtx.save();
        fadeCtx.fillStyle = "rgba(" + rectRgb + ", " + alpha.toFixed(3) + ")";
        for (var ri = 0; ri < rList.length; ri++) {
          var rr = rList[ri];
          var rx = rr[0] - sx;
          var ry = rr[1] - sy;
          var rw = rr[2];
          var rh = rr[3];
          if (fadeCtx.roundRect) {
            fadeCtx.beginPath();
            fadeCtx.roundRect(rx, ry, rw, rh, 3);
            fadeCtx.fill();
          } else if (fadeCtx.fillRect) {
            fadeCtx.fillRect(rx, ry, rw, rh);
          }
        }
        fadeCtx.restore();
        continue;
      }

      if (!st.pts || st.pts.length < 2) continue;

      fadeCtx.save();
      fadeCtx.beginPath();
      fadeCtx.lineCap = "round";
      fadeCtx.lineJoin = "round";
      fadeCtx.lineWidth = isInk ? (st.width || 2.6) : HL_FREE_WIDTH;
      var rgb = isInk ? (inkRgbMap[st.color] || inkRgbMap.red) : (FADE_RGB[st.color] || FADE_RGB.yellow);
      fadeCtx.strokeStyle = "rgba(" + rgb + ", " + alpha.toFixed(3) + ")";
      fadeCtx.moveTo(st.pts[0][0] - sx, st.pts[0][1] - sy);
      if (isInk && (st.smooth === "off" || st.smooth === "light")) {
        for (var q = 1; q < st.pts.length; q++) {
          fadeCtx.lineTo(st.pts[q][0] - sx, st.pts[q][1] - sy);
        }
      } else {
        for (var p = 1; p < st.pts.length - 1; p++) {
          var mx = ((st.pts[p][0] + st.pts[p + 1][0]) / 2) - sx;
          var my = ((st.pts[p][1] + st.pts[p + 1][1]) / 2) - sy;
          fadeCtx.quadraticCurveTo(st.pts[p][0] - sx, st.pts[p][1] - sy, mx, my);
        }
        var last = st.pts[st.pts.length - 1];
        fadeCtx.lineTo(last[0] - sx, last[1] - sy);
      }
      fadeCtx.stroke();
      fadeCtx.restore();
    }
    fadeStrokes = alive;
    notifyFadeState();
    if (fadeStrokes.length > 0) {
      scheduleFadeRender();
    }
  }

  function notifyFadeState() {
    var active = fadeStrokes.length > 0;
    if (active !== lastReportedFadeActive) {
      lastReportedFadeActive = active;
      postNative("fadeState", { active: active, count: fadeStrokes.length });
    }
  }

  function clearFadeTrails() {
    fadeStrokes = [];
    activeFadeStroke = null;
    if (fadeCtx && fadeCanvas) {
      fadeCtx.clearRect(0, 0, window.innerWidth, window.innerHeight);
    }
    notifyFadeState();
  }

  function undoLastFadeTrail() {
    if (!fadeStrokes.length) {
      notifyFadeState();
      return false;
    }
    var removed = fadeStrokes.pop();
    if (activeFadeStroke === removed) activeFadeStroke = null;
    renderFadeFrame();
    notifyFadeState();
    return true;
  }

  function eraseFadeStrokeAt(clientX, clientY) {
    if (!fadeStrokes.length) return false;
    var hitRadiusSq = 20 * 20;
    var kept = [];
    var removedAny = false;
    for (var i = 0; i < fadeStrokes.length; i++) {
      var st = fadeStrokes[i];
      var off = getScrollOffset(st.scrollEl);
      var sx = off[0], sy = off[1];
      var hit = false;
      if (st.kind === "hl-rects") {
        var rList = st.rects || [];
        for (var ri = 0; ri < rList.length; ri++) {
          var rr = rList[ri];
          var rx = rr[0] - sx;
          var ry = rr[1] - sy;
          if (clientX >= rx - 8 && clientX <= rx + rr[2] + 8 && clientY >= ry - 8 && clientY <= ry + rr[3] + 8) {
            hit = true;
            break;
          }
        }
      } else {
        var pts = st.pts || [];
        if (pts.length === 1) {
          var dx0 = clientX - (pts[0][0] - sx);
          var dy0 = clientY - (pts[0][1] - sy);
          if (dx0 * dx0 + dy0 * dy0 <= hitRadiusSq) hit = true;
        } else {
          for (var k = 0; k < pts.length - 1; k++) {
            if (pointSegDistSq(
              clientX, clientY,
              pts[k][0] - sx, pts[k][1] - sy,
              pts[k + 1][0] - sx, pts[k + 1][1] - sy
            ) <= hitRadiusSq) {
              hit = true;
              break;
            }
          }
        }
      }
      if (hit) {
        removedAny = true;
        if (activeFadeStroke === st) activeFadeStroke = null;
      } else {
        kept.push(st);
      }
    }
    if (removedAny) {
      fadeStrokes = kept;
      renderFadeFrame();
      notifyFadeState();
    }
    return removedAny;
  }

  var MAX_FADE_DRAW_PTS = 2000;
  function appendFadeDrawPoint(pts, pt) {
    if (pts.length >= MAX_FADE_DRAW_PTS) {
      var compacted = [pts[0]];
      for (var i = 2; i < pts.length - 1; i += 2) {
        compacted.push(pts[i]);
      }
      compacted.push(pts[pts.length - 1]);
      pts.length = 0;
      for (var j = 0; j < compacted.length; j++) pts.push(compacted[j]);
    }
    pts.push(pt);
  }

  /**
   * Unified fade-pencil sampler for BOTH DOM pointer and native stylus paths:
   * matches persistent recordDrawSample() for 1€ filtering, short-turn raw apex preservation,
   * and safe compaction at MAX_FADE_DRAW_PTS (never truncates tail or draws a straight chord).
   */
  function recordFadeDrawSample(g, rawX, rawY, sampleTs, isFinalRelease) {
    var dsq = (rawX - g.startPx) * (rawX - g.startPx) + (rawY - g.startPy) * (rawY - g.startPy);
    if (dsq > g.rawApexDistSq) {
      g.rawApexDistSq = dsq;
      g.rawApexPt = [rawX, rawY];
    }
    var pts = g.stroke.pts;
    if (!isFinalRelease) {
      var ptOut = g.filter2d ? g.filter2d.filter(rawX, rawY, sampleTs) : [rawX, rawY];
      var last = pts[pts.length - 1];
      var minD2 = drawMinDistSq(g.inkSmooth);
      if ((ptOut[0] - last[0]) * (ptOut[0] - last[0]) + (ptOut[1] - last[1]) * (ptOut[1] - last[1]) >= minD2) {
        appendFadeDrawPoint(pts, [ptOut[0], ptOut[1]]);
        return true;
      }
      return false;
    }
    var changed = false;
    if (pts.length === 1 && g.rawApexDistSq >= 4) {
      var ap = g.rawApexPt;
      var p0 = pts[0];
      if ((ap[0] - p0[0]) * (ap[0] - p0[0]) + (ap[1] - p0[1]) * (ap[1] - p0[1]) > 1e-6) {
        appendFadeDrawPoint(pts, [ap[0], ap[1]]);
        changed = true;
      }
    }
    var tail = pts[pts.length - 1];
    if ((rawX - tail[0]) * (rawX - tail[0]) + (rawY - tail[1]) * (rawY - tail[1]) > 1e-6) {
      appendFadeDrawPoint(pts, [rawX, rawY]);
      changed = true;
    }
    return changed;
  }

  /* ---------- Per-Unit SVG Vector Ink Engine ---------- */
  function ensureResizeObserver() {
    if (unitResizeObserver || typeof ResizeObserver === "undefined") return unitResizeObserver;
    var timer = 0;
    unitResizeObserver = new ResizeObserver(function () {
      clearTimeout(timer);
      timer = setTimeout(function () { renderAllStrokes(); }, 90);
    });
    return unitResizeObserver;
  }

  function ensureInkSvg(unitEl, isHlLayer) {
    if (!unitEl) return null;
    if (unitEl.classList) unitEl.classList.add("zz-readable-root");
    var wantHl = !!isHlLayer;
    var svg = null;
    if (unitEl.children) {
      for (var i = 0; i < unitEl.children.length; i++) {
        var ch = unitEl.children[i];
        if (ch.tagName && ch.tagName.toLowerCase() === "svg" && ch.classList && ch.classList.contains("zz-ink-layer")) {
          var chIsHl = ch.classList.contains("zz-ink-hl-layer");
          if (chIsHl === wantHl) {
            svg = ch;
            break;
          }
        }
      }
    }
    if (!svg) {
      svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
      svg.setAttribute("class", wantHl ? "zz-ink-layer zz-ink-hl-layer" : "zz-ink-layer");
      unitEl.appendChild(svg);
    }
    var ro = ensureResizeObserver();
    if (ro && observedUnits && !observedUnits.has(unitEl)) {
      observedUnits.add(unitEl);
      ro.observe(unitEl);
    }
    return svg;
  }

  function pointSegDistSq(px, py, x1, y1, x2, y2) {
    var dx = x2 - x1, dy = y2 - y1;
    if (dx === 0 && dy === 0) return (px - x1) * (px - x1) + (py - y1) * (py - y1);
    var t = ((px - x1) * dx + (py - y1) * dy) / (dx * dx + dy * dy);
    t = Math.max(0, Math.min(1, t));
    var cx = x1 + t * dx, cy = y1 + t * dy;
    return (px - cx) * (px - cx) + (py - cy) * (py - cy);
  }

  function simplifyPoints(pts, eps) {
    if (pts.length <= 3) return pts;
    var epsSq = eps * eps;
    var keep = new Uint8Array(pts.length);
    keep[0] = 1;
    keep[pts.length - 1] = 1;
    var stack = [[0, pts.length - 1]];
    while (stack.length) {
      var seg = stack.pop();
      var a = seg[0], b = seg[1];
      var maxDist = 0, idx = -1;
      for (var i = a + 1; i < b; i++) {
        var d = pointSegDistSq(pts[i][0], pts[i][1], pts[a][0], pts[a][1], pts[b][0], pts[b][1]);
        if (d > maxDist) { maxDist = d; idx = i; }
      }
      if (maxDist > epsSq && idx !== -1) {
        keep[idx] = 1;
        stack.push([a, idx]);
        stack.push([idx, b]);
      }
    }
    var out = [];
    for (var k = 0; k < pts.length; k++) if (keep[k]) out.push(pts[k]);
    return out;
  }

  /**
   * Corner-preserving point budget reducer (top-down max-deviation RDP heap):
   * Always retains pts[0], pts[n-1], and the highest-curvature vertices anywhere in the
   * stroke (including late 90-degree tail corners after >4,000 samples) within maxPts.
   */
  function downsampleToMax(pts, maxPts) {
    if (!pts || pts.length <= maxPts) return pts;
    if (maxPts <= 2) return [pts[0], pts[pts.length - 1]];
    var n = pts.length;
    var keep = new Uint8Array(n);
    keep[0] = 1;
    keep[n - 1] = 1;
    var keptCount = 2;

    function makeSeg(a, b) {
      if (b - a <= 1) return null;
      var bestIdx = -1, bestDist = -1;
      var ax = pts[a][0], ay = pts[a][1], bx = pts[b][0], by = pts[b][1];
      for (var i = a + 1; i < b; i++) {
        var d = pointSegDistSq(pts[i][0], pts[i][1], ax, ay, bx, by);
        if (d > bestDist) { bestDist = d; bestIdx = i; }
      }
      if (bestIdx === -1 || bestDist <= 0) return null;
      return { a: a, b: b, idx: bestIdx, dist: bestDist };
    }

    var heap = [];
    function heapPush(item) {
      if (!item) return;
      heap.push(item);
      var i = heap.length - 1;
      while (i > 0) {
        var p = (i - 1) >> 1;
        if (heap[p].dist >= heap[i].dist) break;
        var tmp = heap[p]; heap[p] = heap[i]; heap[i] = tmp;
        i = p;
      }
    }
    function heapPop() {
      if (!heap.length) return null;
      var top = heap[0];
      var last = heap.pop();
      if (heap.length) {
        heap[0] = last;
        var i = 0, len = heap.length;
        while (true) {
          var l = (i << 1) + 1, r = l + 1, largest = i;
          if (l < len && heap[l].dist > heap[largest].dist) largest = l;
          if (r < len && heap[r].dist > heap[largest].dist) largest = r;
          if (largest === i) break;
          var tmp = heap[i]; heap[i] = heap[largest]; heap[largest] = tmp;
          i = largest;
        }
      }
      return top;
    }

    heapPush(makeSeg(0, n - 1));
    while (keptCount < maxPts && heap.length) {
      var seg = heapPop();
      keep[seg.idx] = 1;
      keptCount++;
      heapPush(makeSeg(seg.a, seg.idx));
      heapPush(makeSeg(seg.idx, seg.b));
    }

    var out = [];
    for (var k = 0; k < n; k++) if (keep[k]) out.push(pts[k]);
    return out;
  }

  /**
   * 1€ Filter (Casiez et al., CHI 2012) for 2D CSS-pixel stylus coordinates.
   * Adapts cutoff frequency to real-time velocity: removes low-speed hand jitter
   * while preserving sharp corners on fast strokes with near-zero lag.
   * Pauses > 80 ms automatically reset derivative memory.
   */
  function createOneEuroFilter2D(preset) {
    var minCutoff = preset.minCutoff;
    var beta = preset.beta;
    var dCutoff = preset.dCutoff;
    var lastT = 0;
    var xPrev = 0, yPrev = 0;
    var dxPrev = 0, dyPrev = 0;
    var initialized = false;

    function alpha(cutoff, dt) {
      var tau = 1.0 / (2.0 * Math.PI * cutoff);
      return 1.0 / (1.0 + tau / dt);
    }

    return {
      filter: function (x, y, tMs) {
        var t = (typeof tMs === "number" && isFinite(tMs)) ? tMs : now();
        if (!initialized) {
          initialized = true;
          lastT = t;
          xPrev = x;
          yPrev = y;
          dxPrev = 0;
          dyPrev = 0;
          return [x, y];
        }
        var gapMs = t - lastT;
        lastT = t;
        var dt;
        if (gapMs > 80) {
          dxPrev = 0;
          dyPrev = 0;
          dt = 1.0 / 60.0;
        } else {
          dt = Math.max(0.001, gapMs / 1000.0);
        }
        var aD = alpha(dCutoff, dt);
        var dx = (x - xPrev) / dt;
        var dy = (y - yPrev) / dt;
        var edx = dxPrev + aD * (dx - dxPrev);
        var edy = dyPrev + aD * (dy - dyPrev);
        dxPrev = edx;
        dyPrev = edy;

        var cx = minCutoff + beta * Math.abs(edx);
        var cy = minCutoff + beta * Math.abs(edy);
        var xHat = xPrev + alpha(cx, dt) * (x - xPrev);
        var yHat = yPrev + alpha(cy, dt) * (y - yPrev);
        xPrev = xHat;
        yPrev = yHat;
        return [xHat, yHat];
      }
    };
  }

  function sanitizeInkSmooth(raw) {
    return (raw && VALID_INK_SMOOTH[raw]) ? raw : "light";
  }

  function drawMinDistSq(smoothMode) {
    if (smoothMode === "off") return 1;
    if (smoothMode === "light") return SMOOTH_PRESETS.light.minDistSq;
    return SMOOTH_PRESETS.strong.minDistSq;
  }

  function buildPolylinePath(pxPoints) {
    if (!pxPoints || pxPoints.length < 2) return "";
    var d = "M " + pxPoints[0][0].toFixed(1) + " " + pxPoints[0][1].toFixed(1);
    for (var i = 1; i < pxPoints.length; i++) {
      d += " L " + pxPoints[i][0].toFixed(1) + " " + pxPoints[i][1].toFixed(1);
    }
    return d;
  }

  function buildSmoothPath(pxPoints) {
    if (!pxPoints || pxPoints.length < 2) return "";
    var d = "M " + pxPoints[0][0].toFixed(1) + " " + pxPoints[0][1].toFixed(1);
    if (pxPoints.length === 2) {
      return d + " L " + pxPoints[1][0].toFixed(1) + " " + pxPoints[1][1].toFixed(1);
    }
    for (var i = 1; i < pxPoints.length - 1; i++) {
      var mx = ((pxPoints[i][0] + pxPoints[i + 1][0]) / 2).toFixed(1);
      var my = ((pxPoints[i][1] + pxPoints[i + 1][1]) / 2).toFixed(1);
      d += " Q " + pxPoints[i][0].toFixed(1) + " " + pxPoints[i][1].toFixed(1) + " " + mx + " " + my;
    }
    var last = pxPoints[pxPoints.length - 1];
    return d + " L " + last[0].toFixed(1) + " " + last[1].toFixed(1);
  }

  /** Renders each stroke strictly by its own stored smooth mode; legacy strokes without smooth keep Bezier. */
  function buildStrokePath(pxPoints, smoothMode) {
    if (smoothMode === "off" || smoothMode === "light") {
      return buildPolylinePath(pxPoints);
    }
    return buildSmoothPath(pxPoints);
  }

  function finalizeStrokePoints(pxPts, smoothMode) {
    if (!pxPts || pxPts.length < 2) return pxPts || [];
    if (smoothMode === "strong") {
      return downsampleToMax(simplifyPoints(pxPts, 1.2), MAX_STROKE_POINTS);
    }
    // Both "off" (raw) and "light" (1€ Filter) skip destructive pen-up RDP corner rounding
    return downsampleToMax(pxPts, MAX_STROKE_POINTS);
  }

  function appendDrawPoint(g, pt) {
    if (g.pxPts.length >= 4000) {
      // Compact older points in-place so ultra-long strokes never drop subsequent tail corners
      g.pxPts = downsampleToMax(g.pxPts, 2000);
    }
    g.pxPts.push(pt);
  }

  function updateRawApex(g, rawPx, rawPy) {
    var dsq = (rawPx - g.startPx) * (rawPx - g.startPx) + (rawPy - g.startPy) * (rawPy - g.startPy);
    if (dsq > g.rawApexDistSq) {
      g.rawApexDistSq = dsq;
      g.rawApexPt = [rawPx, rawPy];
    }
  }

  /**
   * Shared stroke sampler for both DOM pointer events and native MotionEvent stylus batches:
   * - Filters move samples with 1€ Filter when enabled and compacts safely at 4,000 pts.
   * - On pen-up release, preserves short turning-stroke apexes (>= 2 CSS px reach) even if
   *   intermediate filtered moves stayed below minDistSq, and always appends the exact raw
   *   release coordinate whenever it differs from the last recorded point.
   */
  function recordDrawSample(g, rawPx, rawPy, w, sampleTs, isFinalRelease) {
    updateRawApex(g, rawPx, rawPy);
    if (!isFinalRelease) {
      var ptOut = g.filter2d ? g.filter2d.filter(rawPx, rawPy, sampleTs) : [rawPx, rawPy];
      var px = Math.max(0, Math.min(w, ptOut[0]));
      var py = Math.max(0, ptOut[1]);
      var last = g.pxPts[g.pxPts.length - 1];
      var minD2 = drawMinDistSq(g.inkSmooth);
      if ((px - last[0]) * (px - last[0]) + (py - last[1]) * (py - last[1]) >= minD2) {
        appendDrawPoint(g, [px, py]);
        return true;
      }
      return false;
    }
    var changed = false;
    if (g.pxPts.length === 1 && g.rawApexDistSq >= 4) {
      var ap = g.rawApexPt;
      var p0 = g.pxPts[0];
      if ((ap[0] - p0[0]) * (ap[0] - p0[0]) + (ap[1] - p0[1]) * (ap[1] - p0[1]) > 1e-6) {
        appendDrawPoint(g, [ap[0], ap[1]]);
        changed = true;
      }
    }
    var tail = g.pxPts[g.pxPts.length - 1];
    var endMovedSq = (rawPx - tail[0]) * (rawPx - tail[0]) + (rawPy - tail[1]) * (rawPy - tail[1]);
    if (endMovedSq > 1e-6) {
      appendDrawPoint(g, [rawPx, rawPy]);
      changed = true;
    }
    return changed;
  }

  function strokeColorHex(colorName) {
    var map = isDarkTheme() ? INK_HEX_DARK : INK_HEX;
    return map[colorName] || map.red;
  }

  function hlStrokeColorHex(colorName) {
    var map = isDarkTheme() ? HL_STROKE_HEX_DARK : HL_STROKE_HEX;
    return map[colorName] || map.yellow;
  }

  function hlStrokeOpacity() {
    return isDarkTheme() ? 0.36 : 0.44;
  }

  function renderAllStrokes() {
    var activePathEl = (activeGesture && (activeGesture.mode === "draw" || activeGesture.mode === "keep-hl-free"))
      ? activeGesture.pathEl
      : null;
    var nativePathEl = (nativeGesture && (nativeGesture.mode === "draw" || nativeGesture.mode === "keep-hl-free"))
      ? nativeGesture.pathEl
      : null;
    var existingSvgs = document.querySelectorAll("svg.zz-ink-layer");
    for (var s = 0; s < existingSvgs.length; s++) {
      var svg = existingSvgs[s];
      var children = Array.prototype.slice.call(svg.childNodes);
      for (var c = 0; c < children.length; c++) {
        if (children[c] !== activePathEl && children[c] !== nativePathEl) svg.removeChild(children[c]);
      }
    }
    var strokes = state.strokes || [];
    for (var i = 0; i < strokes.length; i++) {
      var st = strokes[i];
      var unitEl = findUnitById(st.unitId);
      if (!unitEl) continue;
      var isHl = st.kind === "hl";
      var targetSvg = ensureInkSvg(unitEl, isHl);
      var svgRect = targetSvg.getBoundingClientRect ? targetSvg.getBoundingClientRect() : null;
      var w = (svgRect && svgRect.width > 10) ? svgRect.width : (unitEl.clientWidth || st.refWidth || 900);
      var pxPts = [];
      for (var p = 0; p < st.points.length; p++) {
        pxPts.push([st.points[p][0] * w, st.points[p][1]]);
      }
      var path = document.createElementNS("http://www.w3.org/2000/svg", "path");
      path.setAttribute("d", buildStrokePath(pxPts, st.smooth));
      path.setAttribute("fill", "none");
      path.setAttribute("stroke", isHl ? hlStrokeColorHex(st.color) : strokeColorHex(st.color));
      path.setAttribute("stroke-width", String(st.width || (isHl ? HL_FREE_WIDTH : 2.6)));
      path.setAttribute("stroke-linecap", "round");
      path.setAttribute("stroke-linejoin", "round");
      path.setAttribute("stroke-opacity", String(isHl ? hlStrokeOpacity() : (st.opacity || 0.88)));
      path.setAttribute("data-zz-sid", st.id);
      targetSvg.appendChild(path);
    }
  }

  function clearErasePreview() {
    var marked = document.querySelectorAll(".zz-erasing");
    for (var i = 0; i < marked.length; i++) {
      if (marked[i].classList) marked[i].classList.remove("zz-erasing");
    }
  }

  function markErasingHighlightDom(aid) {
    var segs = document.querySelectorAll('span.zz-hl[data-zz-aid="' + CSS.escape(aid) + '"]');
    for (var i = 0; i < segs.length; i++) {
      if (segs[i].classList) segs[i].classList.add("zz-erasing");
    }
  }

  function markErasingStrokeDom(sid) {
    var paths = document.querySelectorAll('svg.zz-ink-layer path[data-zz-sid="' + CSS.escape(sid) + '"]');
    for (var i = 0; i < paths.length; i++) {
      if (paths[i].classList) paths[i].classList.add("zz-erasing");
    }
  }

  /**
   * Tracks eraser hits visually WITHOUT mutating live state during the gesture,
   * so an earlier save acknowledgment or canceled eraser stroke can never persist provisional deletions.
   */
  function collectEraseHitAt(gesture, clientX, clientY) {
    // Strictly isolate fade trails from persistent marks within any single eraser gesture:
    // 1. In fade mode while fade trails exist, erasing targets fade trails only (never destroys saved marks).
    // 2. Once a gesture hits a fade trail, lock fadeOnly=true; once it hits a saved mark, lock persistentOnly=true,
    //    so one continuous swipe can NEVER erase both a fade trail and a saved mark!
    if (gesture.fadeOnly || (tool.markupFade && fadeStrokes.length > 0)) {
      if (eraseFadeStrokeAt(clientX, clientY)) {
        gesture.fadeOnly = true;
      }
      return false;
    }
    if (!gesture.persistentOnly && eraseFadeStrokeAt(clientX, clientY)) {
      gesture.fadeOnly = true;
      gesture.erasedHlIds = [];
      gesture.erasedStrokeIds = [];
      gesture.changed = false;
      clearErasePreview();
      return false;
    }

    var changed = false;
    var target = document.elementFromPoint(clientX, clientY);
    var hlSpan = target && target.closest ? target.closest("span.zz-hl") : null;
    if (hlSpan) {
      var aid = hlSpan.getAttribute("data-zz-aid");
      if (aid && gesture.erasedHlIds.indexOf(aid) === -1) {
        gesture.erasedHlIds.push(aid);
        markErasingHighlightDom(aid);
        changed = true;
      }
    }

    var unitEl = target ? findContainingUnit(target) : null;
    if (!unitEl || !state.strokes.length) return changed;
    var uid = getUnitId(unitEl);
    var svg = ensureInkSvg(unitEl, false);
    var svgRect = svg.getBoundingClientRect();
    var lx = clientX - svgRect.left;
    var ly = clientY - svgRect.top;
    var w = svgRect.width || unitEl.clientWidth || 900;

    for (var i = 0; i < state.strokes.length; i++) {
      var st = state.strokes[i];
      if (st.unitId !== uid) continue;
      if (gesture.erasedStrokeIds.indexOf(st.id) !== -1) continue;
      var hitR = st.kind === "hl" ? 22 : 18;
      var hitRadiusSq = hitR * hitR;
      for (var k = 0; k < st.points.length - 1; k++) {
        if (pointSegDistSq(lx, ly, st.points[k][0] * w, st.points[k][1], st.points[k + 1][0] * w, st.points[k + 1][1]) <= hitRadiusSq) {
          gesture.erasedStrokeIds.push(st.id);
          markErasingStrokeDom(st.id);
          changed = true;
          break;
        }
      }
    }
    if (changed) gesture.persistentOnly = true;
    return changed;
  }

  function commitEraseGesture(g) {
    clearErasePreview();
    if (!g || (!g.erasedHlIds.length && !g.erasedStrokeIds.length)) return;
    if (isRestoring || isExitFrozen) return;
    var hlMap = {};
    for (var i = 0; i < g.erasedHlIds.length; i++) hlMap[g.erasedHlIds[i]] = true;
    var stMap = {};
    for (var j = 0; j < g.erasedStrokeIds.length; j++) stMap[g.erasedStrokeIds[j]] = true;

    var prevHlLen = state.highlights.length;
    var prevStLen = state.strokes.length;
    var nextHl = state.highlights.filter(function (h) { return !hlMap[h.id]; });
    var nextSt = state.strokes.filter(function (s) { return !stMap[s.id]; });
    if (nextHl.length === prevHlLen && nextSt.length === prevStLen) return;

    pushUndo(takeSnapshot());
    state.highlights = nextHl;
    state.strokes = nextSt;
    renderAllHighlights();
    renderAllStrokes();
    persistState();
  }

  /* ---------- Captured Single-Pointer Gesture Session ---------- */
  function isMarkupPointer(e) {
    if (e.pointerType === "pen") return true;
    if (e.pointerType === "mouse") return e.button === 0 || e.buttons === 1;
    if (e.pointerType === "touch") return !!tool.touchMarkup;
    return false;
  }

  function isInteractiveControl(target) {
    return !!(target && target.closest && target.closest(INTERACTIVE_SELECTOR));
  }

  function isInsideReadableArea(target) {
    var root = getReadableRoot();
    return !!(root && target && (target === root || root.contains(target)));
  }

  function tryCapturePointer(pointerId) {
    var el = document.documentElement;
    if (el && typeof el.setPointerCapture === "function") {
      try { el.setPointerCapture(pointerId); } catch (e) {}
    }
  }

  function tryReleasePointer(pointerId) {
    var el = document.documentElement;
    if (el && typeof el.releasePointerCapture === "function") {
      try { el.releasePointerCapture(pointerId); } catch (e) {}
    }
  }

  function cancelActiveGesture() {
    if (!activeGesture) return;
    var g = activeGesture;
    activeGesture = null;
    tryReleasePointer(g.pointerId);
    clearSweepPreview();
    if ((g.mode === "fade-hl" || g.mode === "fade-draw") && g.stroke) {
      g.stroke.endedAt = now();
      if (activeFadeStroke === g.stroke) activeFadeStroke = null;
      scheduleFadeRender();
    } else if ((g.mode === "draw" || g.mode === "keep-hl-free") && g.pathEl && g.pathEl.parentNode) {
      g.pathEl.parentNode.removeChild(g.pathEl);
    } else if (g.mode === "eraser") {
      clearErasePreview();
    }
  }

  function shouldBlockNativeTouchScroll(e) {
    if (tool.mode === "browse" || isRestoring) return false;
    if (isInteractiveControl(e.target) || !isInsideReadableArea(e.target)) return false;
    if (e.touches && e.touches.length > 1) return false;
    if (tool.touchMarkup) return true;
    var touches = e.changedTouches || e.touches;
    if (touches && touches.length > 0) {
      for (var i = 0; i < touches.length; i++) {
        if (touches[i].touchType === "stylus") return true;
      }
    }
    return false;
  }

  document.addEventListener("touchstart", function (e) {
    if (shouldBlockNativeTouchScroll(e)) e.preventDefault();
  }, { passive: false });

  document.addEventListener("touchmove", function (e) {
    if (shouldBlockNativeTouchScroll(e)) e.preventDefault();
  }, { passive: false });

  document.addEventListener("pointerdown", function (e) {
    if (tool.mode === "browse" || isRestoring || isExitFrozen) return;
    if (activeGesture) return;
    if (!isMarkupPointer(e)) return;
    if (isInteractiveControl(e.target) || !isInsideReadableArea(e.target)) return;

    hidePopover();

    if (tool.mode === "highlight") {
      var hlAct = activeHlAction();
      if (hlAct === "fade-hl") {
        e.preventDefault();
        tryCapturePointer(e.pointerId);
        ensureFadeCanvas();
        var sEl = findScrollContainer(e.target);
        var sOff = getScrollOffset(sEl);
        var fStroke = {
          kind: "hl",
          color: tool.hlColor,
          scrollEl: sEl,
          pts: [[e.clientX + sOff[0], e.clientY + sOff[1]]],
          endedAt: 0
        };
        fadeStrokes.push(fStroke);
        activeFadeStroke = fStroke;
        activeGesture = { mode: "fade-hl", pointerId: e.pointerId, stroke: fStroke };
        notifyFadeState();
        scheduleFadeRender();
        return;
      }
      if (hlAct === "keep-hl-free") {
        if (state.strokes.length >= MAX_STROKES) {
          postNative("limitWarning", { message: "本书圈画数量已达上限（" + MAX_STROKES + " 笔）" });
          return;
        }
        var hlUnitEl = findContainingUnit(e.target);
        if (!hlUnitEl) return;
        e.preventDefault();
        tryCapturePointer(e.pointerId);
        var hlSvg = ensureInkSvg(hlUnitEl, true);
        var hlSvgRect = hlSvg.getBoundingClientRect();
        var hlW = hlSvgRect.width || hlUnitEl.clientWidth || 900;
        var hlPx0 = Math.max(0, Math.min(hlW, e.clientX - hlSvgRect.left));
        var hlPy0 = Math.max(0, e.clientY - hlSvgRect.top);
        var hlOp = hlStrokeOpacity();
        var hlPathEl = document.createElementNS("http://www.w3.org/2000/svg", "path");
        hlPathEl.setAttribute("fill", "none");
        hlPathEl.setAttribute("stroke", hlStrokeColorHex(tool.hlColor));
        hlPathEl.setAttribute("stroke-width", String(HL_FREE_WIDTH));
        hlPathEl.setAttribute("stroke-linecap", "round");
        hlPathEl.setAttribute("stroke-linejoin", "round");
        hlPathEl.setAttribute("stroke-opacity", String(hlOp));
        hlSvg.appendChild(hlPathEl);
        var hlFilter = createOneEuroFilter2D(SMOOTH_PRESETS.strong);
        var hlStartTs = (typeof e.timeStamp === "number" && e.timeStamp > 0) ? e.timeStamp : now();
        hlFilter.filter(hlPx0, hlPy0, hlStartTs);
        activeGesture = {
          mode: "keep-hl-free",
          strokeKind: "hl",
          pointerId: e.pointerId,
          unitEl: hlUnitEl,
          unitId: getUnitId(hlUnitEl),
          svg: hlSvg,
          inkColor: tool.hlColor,
          inkWidth: HL_FREE_WIDTH,
          inkOpacity: hlOp,
          inkSmooth: "strong",
          filter2d: hlFilter,
          startPx: hlPx0,
          startPy: hlPy0,
          rawApexPt: [hlPx0, hlPy0],
          rawApexDistSq: 0,
          pathEl: hlPathEl,
          pxPts: [[hlPx0, hlPy0]]
        };
        return;
      }
      var pt = caretPointFromXY(e.clientX, e.clientY);
      if (!pt || isSkippedNode(pt.node)) return;
      e.preventDefault();
      tryCapturePointer(e.pointerId);
      activeGesture = {
        mode: hlAct === "fade-hl-text" ? "fade-hl-text" : "highlight",
        pointerId: e.pointerId,
        startPt: pt,
        lastPt: pt,
        lastValidPt: null,
        hasPreview: false,
        hlColor: tool.hlColor,
        hlStyle: tool.hlStyle,
        moved: false
      };
    } else if (tool.mode === "draw") {
      if (tool.markupFade) {
        e.preventDefault();
        tryCapturePointer(e.pointerId);
        ensureFadeCanvas();
        var fdScroll = findScrollContainer(e.target);
        var fdOff = getScrollOffset(fdScroll);
        var fdSmooth = sanitizeInkSmooth(tool.inkSmooth);
        var fdFilter = fdSmooth === "off" ? null : createOneEuroFilter2D(SMOOTH_PRESETS[fdSmooth]);
        var fdX0 = e.clientX + fdOff[0];
        var fdY0 = e.clientY + fdOff[1];
        var fdTs = (typeof e.timeStamp === "number" && e.timeStamp > 0) ? e.timeStamp : now();
        if (fdFilter) fdFilter.filter(fdX0, fdY0, fdTs);
        var fdStroke = {
          kind: "ink",
          color: tool.inkColor,
          width: tool.inkWidth,
          smooth: fdSmooth,
          scrollEl: fdScroll,
          pts: [[fdX0, fdY0]],
          endedAt: 0
        };
        fadeStrokes.push(fdStroke);
        activeFadeStroke = fdStroke;
        activeGesture = {
          mode: "fade-draw",
          pointerId: e.pointerId,
          stroke: fdStroke,
          inkSmooth: fdSmooth,
          filter2d: fdFilter,
          startPx: fdX0,
          startPy: fdY0,
          rawApexPt: [fdX0, fdY0],
          rawApexDistSq: 0
        };
        notifyFadeState();
        scheduleFadeRender();
        return;
      }
      if (state.strokes.length >= MAX_STROKES) {
        postNative("limitWarning", { message: "本书圈画数量已达上限（" + MAX_STROKES + " 笔）" });
        return;
      }
      var unitEl = findContainingUnit(e.target);
      if (!unitEl) return;
      e.preventDefault();
      tryCapturePointer(e.pointerId);
      var svg = ensureInkSvg(unitEl);
      var svgRect = svg.getBoundingClientRect();
      var w = svgRect.width || unitEl.clientWidth || 900;
      var px0 = Math.max(0, Math.min(w, e.clientX - svgRect.left));
      var py0 = Math.max(0, e.clientY - svgRect.top);
      var pathEl = document.createElementNS("http://www.w3.org/2000/svg", "path");
      pathEl.setAttribute("fill", "none");
      pathEl.setAttribute("stroke", strokeColorHex(tool.inkColor));
      pathEl.setAttribute("stroke-width", String(tool.inkWidth));
      pathEl.setAttribute("stroke-linecap", "round");
      pathEl.setAttribute("stroke-linejoin", "round");
      pathEl.setAttribute("stroke-opacity", "0.88");
      svg.appendChild(pathEl);
      var smoothMode = sanitizeInkSmooth(tool.inkSmooth);
      var filter2d = smoothMode === "off" ? null : createOneEuroFilter2D(SMOOTH_PRESETS[smoothMode]);
      var startTs = (typeof e.timeStamp === "number" && e.timeStamp > 0) ? e.timeStamp : now();
      if (filter2d) filter2d.filter(px0, py0, startTs);
      activeGesture = {
        mode: "draw",
        pointerId: e.pointerId,
        unitEl: unitEl,
        unitId: getUnitId(unitEl),
        svg: svg,
        inkColor: tool.inkColor,
        inkWidth: tool.inkWidth,
        inkSmooth: smoothMode,
        filter2d: filter2d,
        startPx: px0,
        startPy: py0,
        rawApexPt: [px0, py0],
        rawApexDistSq: 0,
        pathEl: pathEl,
        pxPts: [[px0, py0]]
      };
    } else if (tool.mode === "eraser") {
      e.preventDefault();
      tryCapturePointer(e.pointerId);
      activeGesture = {
        mode: "eraser",
        pointerId: e.pointerId,
        erasedHlIds: [],
        erasedStrokeIds: [],
        changed: false
      };
      if (collectEraseHitAt(activeGesture, e.clientX, e.clientY)) {
        activeGesture.changed = true;
      }
    }
  }, { passive: false });

  document.addEventListener("pointermove", function (e) {
    if (!activeGesture || e.pointerId !== activeGesture.pointerId) return;
    e.preventDefault();

    if (activeGesture.mode === "fade-hl") {
      var pOff = getScrollOffset(activeGesture.stroke.scrollEl);
      var dx = e.clientX + pOff[0];
      var dy = e.clientY + pOff[1];
      var pts = activeGesture.stroke.pts;
      var prev = pts[pts.length - 1];
      if ((dx - prev[0]) * (dx - prev[0]) + (dy - prev[1]) * (dy - prev[1]) >= 9 && pts.length < 1500) {
        pts.push([dx, dy]);
        scheduleFadeRender();
      }
    } else if (activeGesture.mode === "fade-draw") {
      var fdOff2 = getScrollOffset(activeGesture.stroke.scrollEl);
      var rawFdX = e.clientX + fdOff2[0];
      var rawFdY = e.clientY + fdOff2[1];
      var fdTs2 = (typeof e.timeStamp === "number" && e.timeStamp > 0) ? e.timeStamp : now();
      if (recordFadeDrawSample(activeGesture, rawFdX, rawFdY, fdTs2, false)) {
        scheduleFadeRender();
      }
    } else if (activeGesture.mode === "highlight" || activeGesture.mode === "fade-hl-text") {
      var pt = caretPointFromXY(e.clientX, e.clientY);
      if (pt && !isSkippedNode(pt.node) && isInsideReadableArea(pt.node)) {
        activeGesture.lastPt = pt;
        activeGesture.moved = true;
        var r = buildRangeFromPoints(activeGesture.startPt, pt);
        if (isValidTextRange(r)) {
          activeGesture.lastValidPt = pt;
          activeGesture.hasPreview = true;
          renderSweepPreview(r, activeGesture.hlColor);
        } else if (activeGesture.lastValidPt) {
          var prevR = buildRangeFromPoints(activeGesture.startPt, activeGesture.lastValidPt);
          renderSweepPreview(prevR, activeGesture.hlColor);
        }
      }
    } else if (activeGesture.mode === "draw" || activeGesture.mode === "keep-hl-free") {
      var svgRect = activeGesture.svg.getBoundingClientRect();
      var w = svgRect.width || activeGesture.unitEl.clientWidth || 900;
      var rawPx = Math.max(0, Math.min(w, e.clientX - svgRect.left));
      var rawPy = Math.max(0, e.clientY - svgRect.top);
      var sampleTs = (typeof e.timeStamp === "number" && e.timeStamp > 0) ? e.timeStamp : now();
      if (recordDrawSample(activeGesture, rawPx, rawPy, w, sampleTs, false)) {
        activeGesture.pathEl.setAttribute("d", buildStrokePath(activeGesture.pxPts, activeGesture.inkSmooth));
      }
    } else if (activeGesture.mode === "eraser") {
      if (collectEraseHitAt(activeGesture, e.clientX, e.clientY)) {
        activeGesture.changed = true;
      }
    }
  }, { passive: false });

  document.addEventListener("pointerup", function (e) {
    if (!activeGesture || e.pointerId !== activeGesture.pointerId) return;
    var g = activeGesture;
    activeGesture = null;
    tryReleasePointer(g.pointerId);

    if (g.mode === "fade-hl" || g.mode === "fade-draw") {
      if (g.mode === "fade-draw" && typeof e.clientX === "number" && typeof e.clientY === "number") {
        var upFdOff = getScrollOffset(g.stroke.scrollEl);
        var upFdTs = (typeof e.timeStamp === "number" && e.timeStamp > 0) ? e.timeStamp : now();
        recordFadeDrawSample(g, e.clientX + upFdOff[0], e.clientY + upFdOff[1], upFdTs, true);
      }
      g.stroke.endedAt = now();
      if (activeFadeStroke === g.stroke) activeFadeStroke = null;
      scheduleFadeRender();
    } else if (g.mode === "highlight" || g.mode === "fade-hl-text") {
      if (typeof e.clientX === "number" && typeof e.clientY === "number") {
        var upPt = caretPointFromXY(e.clientX, e.clientY);
        if (upPt && !isSkippedNode(upPt.node) && isInsideReadableArea(upPt.node)) {
          var candR = buildRangeFromPoints(g.startPt, upPt);
          if (isValidTextRange(candR)) {
            g.lastPt = upPt;
            g.lastValidPt = upPt;
            g.hasPreview = true;
          }
        }
      }
      clearSweepPreview();
      var chosenPt = g.lastValidPt || (g.moved ? g.lastPt : null);
      if (chosenPt && (g.hasPreview || g.moved)) {
        var r = buildRangeFromPoints(g.startPt, chosenPt);
        if (isValidTextRange(r)) {
          if (g.mode === "fade-hl-text") commitFadeTextRange(r, g.hlColor);
          else addHighlightFromRange(r, g.hlStyle, g.hlColor, false);
        }
      }
    } else if (g.mode === "draw" || g.mode === "keep-hl-free") {
      var svgRectUp = g.svg.getBoundingClientRect();
      var wUp = svgRectUp.width || g.unitEl.clientWidth || 900;
      if (typeof e.clientX === "number" && typeof e.clientY === "number") {
        var endPx = Math.max(0, Math.min(wUp, e.clientX - svgRectUp.left));
        var endPy = Math.max(0, e.clientY - svgRectUp.top);
        var upTsDom = (typeof e.timeStamp === "number" && e.timeStamp > 0) ? e.timeStamp : now();
        recordDrawSample(g, endPx, endPy, wUp, upTsDom, true);
      }
      if (g.pxPts.length >= 2 && g.rawApexDistSq >= 4) {
        var finalized = finalizeStrokePoints(g.pxPts, g.inkSmooth);
        var w = wUp;
        var normPts = [];
        for (var i = 0; i < finalized.length; i++) {
          normPts.push([
            Number(Math.max(0, Math.min(1, finalized[i][0] / w)).toFixed(4)),
            Number(Math.max(0, Math.min(250000, finalized[i][1])).toFixed(1))
          ]);
        }
        var isHlKind = g.mode === "keep-hl-free" || g.strokeKind === "hl";
        pushUndo(takeSnapshot());
        state.strokes.push({
          id: genId("st"),
          unitId: g.unitId,
          kind: isHlKind ? "hl" : "pen",
          color: g.inkColor,
          width: g.inkWidth,
          opacity: isHlKind ? (g.inkOpacity || hlStrokeOpacity()) : 0.88,
          refWidth: Math.round(w),
          smooth: g.inkSmooth,
          points: normPts,
          createdAt: now()
        });
        renderAllStrokes();
        persistState();
      } else if (g.pathEl && g.pathEl.parentNode) {
        g.pathEl.parentNode.removeChild(g.pathEl);
      }
    } else if (g.mode === "eraser") {
      if (g.changed) commitEraseGesture(g);
      else clearErasePreview();
    }
  }, { passive: true });

  document.addEventListener("pointercancel", function (e) {
    if (activeGesture && e.pointerId === activeGesture.pointerId) cancelActiveGesture();
  }, { passive: true });
  document.addEventListener("lostpointercapture", function (e) {
    if (activeGesture && e.pointerId === activeGesture.pointerId) cancelActiveGesture();
  }, { passive: true });
  window.addEventListener("blur", cancelActiveGesture);
  document.addEventListener("visibilitychange", function () {
    if (document.visibilityState !== "visible") cancelActiveGesture();
  });

  document.addEventListener("click", function (e) {
    if (popEl && !popEl.hidden && !(e.target.closest && e.target.closest(".zz-pop"))) {
      var clickedHl = e.target.closest ? e.target.closest("span.zz-hl") : null;
      if (!clickedHl) { hidePopover(); return; }
    }
    var hl = e.target.closest ? e.target.closest("span.zz-hl") : null;
    if (!hl) return;

    if (document.body.classList.contains("recite") && hl.closest("mark.k")) return;
    if (document.body.classList.contains("exam-en") && hl.closest(".term")) return;

    // Allow tapping existing highlights to open note/color popover in browse mode OR pen-only pencil mode!
    // Keep highlighter mode distraction-free and eraser mode dedicated to erasing.
    if (tool.mode === "browse" || (!tool.touchMarkup && tool.mode === "draw")) {
      var sel = window.getSelection();
      if (sel && !sel.isCollapsed && sel.toString().trim().length > 0) return;
      var overlapIds = collectOverlapIds(hl);
      if (overlapIds.length) showPopoverForSpan(hl, overlapIds);
    }
  });

  function isEditableEl(el) {
    if (!el) return false;
    var tag = (el.tagName || "").toUpperCase();
    return tag === "INPUT" || tag === "TEXTAREA" || !!el.isContentEditable;
  }
  document.addEventListener("focusin", function (e) {
    postNative("editableFocused", { focused: isEditableEl(e.target) });
  });
  document.addEventListener("focusout", function () {
    setTimeout(function () {
      postNative("editableFocused", { focused: isEditableEl(document.activeElement) });
    }, 30);
  });

  /* ---------- Theme & Progress Sync ---------- */
  var lastReportedTheme = "";
  function reportTheme() {
    var t = currentThemeName();
    if (t !== lastReportedTheme) {
      lastReportedTheme = t;
      renderAllStrokes();
      postNative("themeChanged", { theme: t });
    }
  }

  var lastProgressSig = "";
  function reportProgress() {
    if (!hasHydrated || isCapturingPage) return; // Never overwrite stored progress during boot or capture scrolling
    var hb = getHbData();
    var units = (hb && hb.units) || [];
    var total = units.length;
    var readCount = 0;
    var pct = 0;
    var activeUid = "";
    var activeTitle = "";

    var locEl = document.getElementById("loc");
    if (locEl && locEl.textContent) activeTitle = locEl.textContent.trim();

    if (hb && hb.id && total > 0) {
      try {
        var raw = JSON.parse(localStorage.getItem("hb:" + hb.id + ":progress") || "null");
        if (raw) {
          if (Array.isArray(raw.read)) readCount = raw.read.length;
          else if (raw.read && typeof raw.read === "object") {
            readCount = Object.keys(raw.read).filter(function (k) { return raw.read[k]; }).length;
          }
          if (raw.lastUid) activeUid = raw.lastUid;
        }
      } catch (e) {}
      pct = Math.round((readCount / total) * 100);
    } else {
      var maxScroll = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
      var ratio = Math.min(1, Math.max(0, window.scrollY / maxScroll));
      pct = Math.round(ratio * 100);
      activeUid = "scroll:" + ratio.toFixed(4);
    }

    var sig = pct + "|" + readCount + "|" + total + "|" + activeUid + "|" + activeTitle;
    if (sig !== lastProgressSig) {
      lastProgressSig = sig;
      postNative("progressChanged", {
        percent: pct,
        readCount: readCount,
        totalCount: total,
        activeUid: activeUid,
        activeTitle: activeTitle
      });
    }
  }

  /* ---------- Native Android TOOL_TYPE_STYLUS Pipeline (Zero WebView pointercancel!) ---------- */
  function cancelNativeGesture() {
    if (!nativeGesture) return;
    var g = nativeGesture;
    nativeGesture = null;
    clearSweepPreview();
    if ((g.mode === "fade-hl" || g.mode === "fade-draw") && g.stroke) {
      g.stroke.endedAt = now();
      if (activeFadeStroke === g.stroke) activeFadeStroke = null;
      scheduleFadeRender();
    } else if ((g.mode === "draw" || g.mode === "keep-hl-free") && g.pathEl && g.pathEl.parentNode) {
      g.pathEl.parentNode.removeChild(g.pathEl);
    } else if (g.mode === "eraser") {
      clearErasePreview();
    }
  }

  function nativeDown(nx, ny, eraserOverride, eventTimeMs) {
    if (tool.mode === "browse" || isRestoring || isExitFrozen) return;
    cancelActiveGesture();
    cancelNativeGesture();
    hidePopover();

    var ptClient = viewportToClient(nx, ny);
    var cx = ptClient[0];
    var cy = ptClient[1];
    var target = document.elementFromPoint(cx, cy);
    var effectiveMode = eraserOverride ? "eraser" : tool.mode;

    // Allow pen tapping interactive controls (sidebar links, details summary; recite/exam-en masks ONLY when active!)
    var tapSel = INTERACTIVE_SELECTOR;
    if (document.body && document.body.classList) {
      if (document.body.classList.contains("recite")) tapSel += ", mark.k";
      if (document.body.classList.contains("exam-en")) tapSel += ", .term";
    }
    var interactive = target && target.closest ? target.closest(tapSel) : null;
    if (interactive && effectiveMode !== "eraser") {
      nativeGesture = {
        mode: "tap-only",
        startX: cx,
        startY: cy,
        maxDistSq: 0,
        tapTarget: interactive
      };
      return;
    }

    if (effectiveMode === "highlight") {
      var nHlAct = activeHlAction();
      if (nHlAct === "fade-hl") {
        ensureFadeCanvas();
        var sEl = findScrollContainer(target);
        var sOff = getScrollOffset(sEl);
        var fStroke = {
          kind: "hl",
          color: tool.hlColor,
          scrollEl: sEl,
          pts: [[cx + sOff[0], cy + sOff[1]]],
          endedAt: 0
        };
        fadeStrokes.push(fStroke);
        activeFadeStroke = fStroke;
        nativeGesture = {
          mode: "fade-hl",
          startX: cx,
          startY: cy,
          maxDistSq: 0,
          stroke: fStroke
        };
        notifyFadeState();
        scheduleFadeRender();
      } else if (nHlAct === "keep-hl-free") {
        if (state.strokes.length >= MAX_STROKES) {
          postNative("limitWarning", { message: "本书圈画数量已达上限（" + MAX_STROKES + " 笔）" });
          return;
        }
        var hlUnitEl = target ? findContainingUnit(target) : getReadableRoot();
        if (!hlUnitEl) return;
        var hlSvg = ensureInkSvg(hlUnitEl, true);
        var hlSvgRect = hlSvg.getBoundingClientRect();
        var hlW = hlSvgRect.width || hlUnitEl.clientWidth || 900;
        var hlPx0 = Math.max(0, Math.min(hlW, cx - hlSvgRect.left));
        var hlPy0 = Math.max(0, cy - hlSvgRect.top);
        var hlOp = hlStrokeOpacity();
        var hlPathEl = document.createElementNS("http://www.w3.org/2000/svg", "path");
        hlPathEl.setAttribute("fill", "none");
        hlPathEl.setAttribute("stroke", hlStrokeColorHex(tool.hlColor));
        hlPathEl.setAttribute("stroke-width", String(HL_FREE_WIDTH));
        hlPathEl.setAttribute("stroke-linecap", "round");
        hlPathEl.setAttribute("stroke-linejoin", "round");
        hlPathEl.setAttribute("stroke-opacity", String(hlOp));
        hlSvg.appendChild(hlPathEl);
        var nHlFilter = createOneEuroFilter2D(SMOOTH_PRESETS.strong);
        var nHlTs = (typeof eventTimeMs === "number" && isFinite(eventTimeMs) && eventTimeMs > 0) ? eventTimeMs : now();
        nHlFilter.filter(hlPx0, hlPy0, nHlTs);
        nativeGesture = {
          mode: "keep-hl-free",
          strokeKind: "hl",
          startX: cx,
          startY: cy,
          startPx: hlPx0,
          startPy: hlPy0,
          rawApexPt: [hlPx0, hlPy0],
          rawApexDistSq: 0,
          maxDistSq: 0,
          unitEl: hlUnitEl,
          unitId: getUnitId(hlUnitEl),
          svg: hlSvg,
          inkColor: tool.hlColor,
          inkWidth: HL_FREE_WIDTH,
          inkOpacity: hlOp,
          inkSmooth: "strong",
          filter2d: nHlFilter,
          lastSampleTs: nHlTs,
          pathEl: hlPathEl,
          pxPts: [[hlPx0, hlPy0]]
        };
      } else {
        var pt = caretPointFromXY(cx, cy);
        if (!pt || isSkippedNode(pt.node)) return;
        nativeGesture = {
          mode: nHlAct === "fade-hl-text" ? "fade-hl-text" : "keep-hl",
          startX: cx,
          startY: cy,
          maxDistSq: 0,
          startPt: pt,
          lastPt: pt,
          lastValidPt: null,
          hasPreview: false,
          hlColor: tool.hlColor,
          hlStyle: tool.hlStyle
        };
      }
    } else if (effectiveMode === "draw") {
      if (tool.markupFade) {
        ensureFadeCanvas();
        var nfScroll = findScrollContainer(target);
        var nfOff = getScrollOffset(nfScroll);
        var nfSmooth = sanitizeInkSmooth(tool.inkSmooth);
        var nfFilter = nfSmooth === "off" ? null : createOneEuroFilter2D(SMOOTH_PRESETS[nfSmooth]);
        var nfTs = (typeof eventTimeMs === "number" && isFinite(eventTimeMs) && eventTimeMs > 0) ? eventTimeMs : now();
        var nfX0 = cx + nfOff[0];
        var nfY0 = cy + nfOff[1];
        if (nfFilter) nfFilter.filter(nfX0, nfY0, nfTs);
        var nfStroke = {
          kind: "ink",
          color: tool.inkColor,
          width: tool.inkWidth,
          smooth: nfSmooth,
          scrollEl: nfScroll,
          pts: [[nfX0, nfY0]],
          endedAt: 0
        };
        fadeStrokes.push(nfStroke);
        activeFadeStroke = nfStroke;
        nativeGesture = {
          mode: "fade-draw",
          startX: cx,
          startY: cy,
          startPx: nfX0,
          startPy: nfY0,
          rawApexPt: [nfX0, nfY0],
          rawApexDistSq: 0,
          maxDistSq: 0,
          stroke: nfStroke,
          inkSmooth: nfSmooth,
          filter2d: nfFilter,
          lastSampleTs: nfTs
        };
        notifyFadeState();
        scheduleFadeRender();
        return;
      }
      if (state.strokes.length >= MAX_STROKES) {
        postNative("limitWarning", { message: "本书圈画数量已达上限（" + MAX_STROKES + " 笔）" });
        return;
      }
      var unitEl = target ? findContainingUnit(target) : getReadableRoot();
      if (!unitEl) return;
      var svg = ensureInkSvg(unitEl);
      var svgRect = svg.getBoundingClientRect();
      var w = svgRect.width || unitEl.clientWidth || 900;
      var px0 = Math.max(0, Math.min(w, cx - svgRect.left));
      var py0 = Math.max(0, cy - svgRect.top);
      var pathEl = document.createElementNS("http://www.w3.org/2000/svg", "path");
      pathEl.setAttribute("fill", "none");
      pathEl.setAttribute("stroke", strokeColorHex(tool.inkColor));
      pathEl.setAttribute("stroke-width", String(tool.inkWidth));
      pathEl.setAttribute("stroke-linecap", "round");
      pathEl.setAttribute("stroke-linejoin", "round");
      pathEl.setAttribute("stroke-opacity", "0.88");
      svg.appendChild(pathEl);
      var nSmooth = sanitizeInkSmooth(tool.inkSmooth);
      var nFilter = nSmooth === "off" ? null : createOneEuroFilter2D(SMOOTH_PRESETS[nSmooth]);
      var nStartTs = (typeof eventTimeMs === "number" && isFinite(eventTimeMs) && eventTimeMs > 0) ? eventTimeMs : now();
      if (nFilter) nFilter.filter(px0, py0, nStartTs);
      nativeGesture = {
        mode: "draw",
        startX: cx,
        startY: cy,
        startPx: px0,
        startPy: py0,
        rawApexPt: [px0, py0],
        rawApexDistSq: 0,
        maxDistSq: 0,
        unitEl: unitEl,
        unitId: getUnitId(unitEl),
        svg: svg,
        inkColor: tool.inkColor,
        inkWidth: tool.inkWidth,
        inkSmooth: nSmooth,
        filter2d: nFilter,
        lastSampleTs: nStartTs,
        pathEl: pathEl,
        pxPts: [[px0, py0]]
      };
    } else if (effectiveMode === "eraser") {
      nativeGesture = {
        mode: "eraser",
        startX: cx,
        startY: cy,
        maxDistSq: 0,
        erasedHlIds: [],
        erasedStrokeIds: [],
        changed: false
      };
      if (collectEraseHitAt(nativeGesture, cx, cy)) nativeGesture.changed = true;
    }
  }

  function applyNativeSample(g, cx, cy, minDistSq, sampleTs, isFinalRelease) {
    var dsq = (cx - g.startX) * (cx - g.startX) + (cy - g.startY) * (cy - g.startY);
    if (dsq > g.maxDistSq) g.maxDistSq = dsq;

    if (g.mode === "fade-hl") {
      var off = getScrollOffset(g.stroke.scrollEl);
      var pts = g.stroke.pts;
      var prev = pts[pts.length - 1];
      var dx = cx + off[0], dy = cy + off[1];
      if ((dx - prev[0]) * (dx - prev[0]) + (dy - prev[1]) * (dy - prev[1]) >= minDistSq && pts.length < 1500) {
        pts.push([dx, dy]);
      }
    } else if (g.mode === "fade-draw") {
      var nfOff2 = getScrollOffset(g.stroke.scrollEl);
      var rawX = cx + nfOff2[0], rawY = cy + nfOff2[1];
      recordFadeDrawSample(g, rawX, rawY, sampleTs, isFinalRelease);
    } else if (g.mode === "draw" || g.mode === "keep-hl-free") {
      var svgRect = g.svg.getBoundingClientRect();
      var w = svgRect.width || g.unitEl.clientWidth || 900;
      var rawPx = Math.max(0, Math.min(w, cx - svgRect.left));
      var rawPy = Math.max(0, cy - svgRect.top);
      recordDrawSample(g, rawPx, rawPy, w, sampleTs, isFinalRelease);
    } else if (g.mode === "eraser") {
      if (collectEraseHitAt(g, cx, cy)) g.changed = true;
    }
  }

  function nativeMoveBatch(flatCoords, timesMs) {
    if (!nativeGesture || !flatCoords || flatCoords.length < 2) return;
    var g = nativeGesture;
    var lastCx = g.startX;
    var lastCy = g.startY;
    var count = Math.floor(flatCoords.length / 2);
    var hasNativeTimes = Array.isArray(timesMs) && timesMs.length === count;
    var batchNow = now();
    var prevTs = g.lastSampleTs || (batchNow - 8);
    var rawGap = batchNow - prevTs;
    var stepDt = 4;
    var baseTs = prevTs + 4;
    if (!hasNativeTimes) {
      if (rawGap > 80) {
        baseTs = batchNow - Math.max(0, (count - 1) * 4);
        stepDt = 4;
      } else {
        var span = Math.max(count * 2, Math.min(80, rawGap > 0 ? rawGap : count * 4));
        stepDt = span / count;
        baseTs = prevTs + stepDt;
      }
    }

    var lastSampleTs = prevTs;
    for (var i = 0; i + 1 < flatCoords.length; i += 2) {
      var ptClient = viewportToClient(flatCoords[i], flatCoords[i + 1]);
      lastCx = ptClient[0];
      lastCy = ptClient[1];
      var sampleIdx = i >> 1;
      var sTs;
      if (hasNativeTimes && typeof timesMs[sampleIdx] === "number" && isFinite(timesMs[sampleIdx])) {
        sTs = timesMs[sampleIdx];
      } else {
        sTs = baseTs + sampleIdx * stepDt;
      }
      lastSampleTs = sTs;
      applyNativeSample(g, lastCx, lastCy, 6, sTs, false);
    }
    g.lastSampleTs = lastSampleTs;

    if (g.mode === "fade-hl" || g.mode === "fade-draw") {
      scheduleFadeRender();
    } else if (g.mode === "draw" || g.mode === "keep-hl-free") {
      g.pathEl.setAttribute("d", buildStrokePath(g.pxPts, g.inkSmooth));
    } else if (g.mode === "keep-hl" || g.mode === "fade-hl-text") {
      var pt = caretPointFromXY(lastCx, lastCy);
      if (pt && !isSkippedNode(pt.node) && isInsideReadableArea(pt.node)) {
        g.lastPt = pt;
        var r = buildRangeFromPoints(g.startPt, pt);
        if (isValidTextRange(r)) {
          g.lastValidPt = pt;
          g.hasPreview = true;
          renderSweepPreview(r, g.hlColor);
        } else if (g.lastValidPt) {
          var prevR = buildRangeFromPoints(g.startPt, g.lastValidPt);
          renderSweepPreview(prevR, g.hlColor);
        }
      }
    }
  }

  function nativeUp(nx, ny, eventTimeMs) {
    if (!nativeGesture) return;
    var g = nativeGesture;
    nativeGesture = null;

    var ptClient = viewportToClient(nx, ny);
    var cx = ptClient[0];
    var cy = ptClient[1];
    var upTs = (typeof eventTimeMs === "number" && isFinite(eventTimeMs) && eventTimeMs > 0) ? eventTimeMs : now();

    // Feed true raw release coordinates through the active tool's sampling path before finalizing
    applyNativeSample(g, cx, cy, 0.25, upTs, true);

    if (g.mode === "tap-only") {
      if (g.maxDistSq < 100 && g.tapTarget) {
        if (g.tapTarget.focus) try { g.tapTarget.focus(); } catch (e) {}
        if (g.tapTarget.click) try { g.tapTarget.click(); } catch (e) {}
      }
      return;
    }

    if (g.mode === "fade-hl" || g.mode === "fade-draw") {
      g.stroke.endedAt = now();
      if (activeFadeStroke === g.stroke) activeFadeStroke = null;
      scheduleFadeRender();
      return;
    }

    if (g.mode === "keep-hl" || g.mode === "fade-hl-text") {
      var endPt = caretPointFromXY(cx, cy);
      if (endPt && !isSkippedNode(endPt.node) && isInsideReadableArea(endPt.node)) {
        var candR = buildRangeFromPoints(g.startPt, endPt);
        if (isValidTextRange(candR)) {
          g.lastPt = endPt;
          g.lastValidPt = endPt;
          g.hasPreview = true;
        }
      }
      clearSweepPreview();
      var finalPt = g.lastValidPt || g.lastPt;
      if (finalPt && (g.hasPreview || g.maxDistSq >= 16)) {
        var r = buildRangeFromPoints(g.startPt, finalPt);
        if (isValidTextRange(r)) {
          if (g.mode === "fade-hl-text") commitFadeTextRange(r, g.hlColor);
          else addHighlightFromRange(r, g.hlStyle, g.hlColor, false);
        }
      }
      return;
    }

    if (g.mode === "draw" || g.mode === "keep-hl-free") {
      // Allow short Chinese dots/ticks/turns (>= 2 CSS px reach) to commit cleanly without disappearing on pen-up
      if (g.pxPts.length >= 2 && (g.maxDistSq >= 4 || g.rawApexDistSq >= 4)) {
        g.pathEl.setAttribute("d", buildStrokePath(g.pxPts, g.inkSmooth));
        var finalized = finalizeStrokePoints(g.pxPts, g.inkSmooth);
        var svgRect = g.svg.getBoundingClientRect();
        var w = svgRect.width || g.unitEl.clientWidth || 900;
        var normPts = [];
        for (var i = 0; i < finalized.length; i++) {
          normPts.push([
            Number(Math.max(0, Math.min(1, finalized[i][0] / w)).toFixed(4)),
            Number(Math.max(0, Math.min(250000, finalized[i][1])).toFixed(1))
          ]);
        }
        var isHlKind = g.mode === "keep-hl-free" || g.strokeKind === "hl";
        pushUndo(takeSnapshot());
        state.strokes.push({
          id: genId("st"),
          unitId: g.unitId,
          kind: isHlKind ? "hl" : "pen",
          color: g.inkColor,
          width: g.inkWidth,
          opacity: isHlKind ? (g.inkOpacity || hlStrokeOpacity()) : 0.88,
          refWidth: Math.round(w),
          smooth: g.inkSmooth,
          points: normPts,
          createdAt: now()
        });
        renderAllStrokes();
        persistState();
      } else if (g.pathEl && g.pathEl.parentNode) {
        g.pathEl.parentNode.removeChild(g.pathEl);
      }
      return;
    }

    if (g.mode === "eraser") {
      if (g.changed) commitEraseGesture(g);
      else clearErasePreview();
    }
  }

  function reportLayoutMetrics() {
    var topPx = 0;
    if (!isFusedBarActive) {
      try {
        var hdr = document.querySelector("header.top");
        if (hdr && hdr.getBoundingClientRect) {
          var rc = hdr.getBoundingClientRect();
          if (rc.height > 0 && rc.top >= -2 && rc.top < 24 && rc.bottom <= 120) {
            topPx = Math.ceil(rc.bottom);
          }
        }
      } catch (e) {}
    }
    postNative("layoutMetrics", { topGuardCssPx: topPx });
  }

  /* ---------- U-12 Fused Single-Bar Shell Bridge (TOC Overlay, Progress Popover, Recite, Font Size) ---------- */
  function isProgPopVisible() {
    var pop = document.getElementById("prog-pop");
    return !!(pop && !pop.hidden);
  }

  function readFontStep() {
    try {
      var rootStyle = document.documentElement && document.documentElement.style;
      var raw = rootStyle && rootStyle.getPropertyValue ? rootStyle.getPropertyValue("--fs-step") : "";
      if (raw !== "" && raw != null) {
        var parsed = parseInt(String(raw).trim(), 10);
        if (isFinite(parsed)) return Math.max(-2, Math.min(4, parsed));
      }
      var hb = getHbData();
      if (hb && hb.id) {
        var p = nativeJsonParse(localStorage.getItem("hb:" + hb.id + ":prefs") || "{}");
        if (p && typeof p.fs === "number" && isFinite(p.fs)) {
          return Math.max(-2, Math.min(4, Math.round(p.fs)));
        }
      }
    } catch (e) {}
    return 0;
  }

  function readVocabCount() {
    var el = document.getElementById("vocab-total");
    if (!el || !el.textContent) return 0;
    var n = parseInt(String(el.textContent).trim(), 10);
    return (isFinite(n) && n >= 0) ? n : 0;
  }

  function reportOverlayState(force) {
    var tocOpen = !!isTocOpenState;
    var progOpen = isProgPopVisible();
    var sig = (tocOpen ? "1" : "0") + "|" + (progOpen ? "1" : "0");
    if (!force && sig === lastOverlaySig) return;
    lastOverlaySig = sig;
    postNative("overlayState", { tocOpen: tocOpen, progPopOpen: progOpen });
  }

  function reportPageUiState(force) {
    var btnRecite = document.getElementById("btn-recite");
    var btnEn = document.getElementById("btn-en");
    var btnVocab = document.getElementById("btn-vocab-only");
    var btnFsUp = document.getElementById("btn-fs-up");
    var btnFsDown = document.getElementById("btn-fs-down");
    var btnProg = document.getElementById("btn-prog");
    var progPop = document.getElementById("prog-pop");
    var sbEl = document.querySelector(".sb") || document.querySelector("aside.sb");
    var bodyCls = document.body && document.body.classList;

    var payload = {
      fusedBar: !!isFusedBarActive,
      hasToc: !!sbEl,
      hasProgPop: !!(btnProg && progPop),
      hasRecite: !!btnRecite,
      reciteActive: !!(btnRecite && (
        (btnRecite.getAttribute && btnRecite.getAttribute("aria-pressed") === "true") ||
        (bodyCls && bodyCls.contains("recite"))
      )),
      hasExamEn: !!btnEn,
      examEnActive: !!(btnEn && (
        (btnEn.getAttribute && btnEn.getAttribute("aria-pressed") === "true") ||
        (bodyCls && bodyCls.contains("exam-en"))
      )),
      hasVocab: !!btnVocab,
      vocabOnlyActive: !!(btnVocab && (
        (btnVocab.getAttribute && btnVocab.getAttribute("aria-pressed") === "true") ||
        (bodyCls && bodyCls.contains("vocab-only"))
      )),
      vocabCount: readVocabCount(),
      hasFontSize: !!(btnFsUp && btnFsDown),
      fontStep: readFontStep()
    };
    var sig = nativeJsonStringify(payload);
    if (!force && sig === lastUiStateSig) return;
    lastUiStateSig = sig;
    postNative("pageUiState", payload);
  }

  function closeProgPopIfOpen() {
    var pop = document.getElementById("prog-pop");
    var btn = document.getElementById("btn-prog");
    if (pop && !pop.hidden) {
      if (btn && typeof btn.click === "function") {
        try { btn.click(); } catch (e) {}
      }
      if (!pop.hidden) {
        pop.hidden = true;
        if (btn && btn.setAttribute) btn.setAttribute("aria-expanded", "false");
      }
    }
  }

  function setTocOpenInternal(open) {
    var sbEl = document.querySelector(".sb") || document.querySelector("aside.sb");
    var next = !!(open && sbEl);
    if (next) {
      closeProgPopIfOpen();
      hidePopover();
    }
    isTocOpenState = next;
    if (isFusedBarActive) {
      if (document.documentElement && document.documentElement.classList) {
        document.documentElement.classList.toggle("zz-toc-open", next);
      }
    } else if (sbEl) {
      var sbBtn = document.getElementById("sb-toggle");
      if (sbBtn && typeof sbBtn.click === "function") {
        try { sbBtn.click(); } catch (e) {}
      }
    }
    reportOverlayState(false);
    return isTocOpenState;
  }

  function closeAllPageOverlays() {
    if (isTocOpenState) {
      isTocOpenState = false;
      if (document.documentElement && document.documentElement.classList) {
        document.documentElement.classList.remove("zz-toc-open");
      }
    }
    closeProgPopIfOpen();
    hidePopover();
    reportOverlayState(false);
  }

  function setupFusedAppBar() {
    var hdr = document.querySelector("header.top");
    var isHandbookHeader = !!(hdr && (
      document.getElementById("hb-data") ||
      (hdr.querySelector && (
        hdr.querySelector("#sb-toggle") ||
        hdr.querySelector("#btn-recite") ||
        hdr.querySelector("#btn-fs-up") ||
        hdr.querySelector("#btn-prog")
      ))
    ));
    if (isHandbookHeader) {
      isFusedBarActive = true;
      if (document.documentElement && document.documentElement.classList) {
        document.documentElement.classList.add("zz-fused-bar");
      }
      var sbEl = document.querySelector(".sb") || document.querySelector("aside.sb");
      if (sbEl) {
        var backdrop = document.getElementById("backdrop") || document.querySelector(".backdrop");
        if (!backdrop && document.createElement && document.body && document.body.appendChild) {
          backdrop = document.createElement("div");
          backdrop.className = "backdrop";
          backdrop.id = "backdrop";
          document.body.appendChild(backdrop);
        }
        if (backdrop && backdrop.addEventListener) {
          backdrop.addEventListener("click", function () {
            setTocOpenInternal(false);
          });
        }
        if (sbEl.addEventListener) {
          sbEl.addEventListener("click", function (e) {
            if (e && e.target && e.target.closest && e.target.closest("a")) {
              setTocOpenInternal(false);
            }
          });
        }
      }
      document.addEventListener("keydown", function (e) {
        if (e && e.key === "Escape" && isTocOpenState) {
          setTocOpenInternal(false);
        }
      });
    }

    var progPop = document.getElementById("prog-pop");
    if (progPop) {
      if (progPop.addEventListener) {
        progPop.addEventListener("click", function () {
          setTimeout(function () {
            reportProgress();
            reportOverlayState(false);
          }, 60);
        });
      }
      if (global.MutationObserver) {
        var popMo = new MutationObserver(function () {
          reportOverlayState(false);
        });
        popMo.observe(progPop, { attributes: true, attributeFilter: ["hidden"] });
      }
    }

    if (global.MutationObserver) {
      if (document.body) {
        var bodyMo = new MutationObserver(function () {
          reportPageUiState(false);
        });
        bodyMo.observe(document.body, { attributes: true, attributeFilter: ["class"] });
      }
      var vocabTotal = document.getElementById("vocab-total");
      if (vocabTotal) {
        var vocabMo = new MutationObserver(function () {
          reportPageUiState(false);
        });
        vocabMo.observe(vocabTotal, { childList: true, characterData: true, subtree: true });
      }
    }
  }

  /* ---------- Internal API (Private over WebMessageListener on Android; exposed only in test harness) ---------- */
  var api = {
    setTool: function (cfg) {
      if (!cfg) return;
      cancelActiveGesture();
      cancelNativeGesture();
      if (cfg.mode) tool.mode = cfg.mode;
      if (cfg.hlColor && VALID_COLORS[cfg.hlColor]) tool.hlColor = cfg.hlColor;
      if (cfg.hlStyle && VALID_STYLES[cfg.hlStyle]) tool.hlStyle = cfg.hlStyle;
      if (cfg.hlFadeInput && VALID_HL_INPUT[cfg.hlFadeInput]) tool.hlFadeInput = cfg.hlFadeInput;
      if (cfg.hlKeepInput && VALID_HL_INPUT[cfg.hlKeepInput]) tool.hlKeepInput = cfg.hlKeepInput;
      if (typeof cfg.markupFade === "boolean") {
        tool.markupFade = cfg.markupFade;
        tool.hlBehavior = cfg.markupFade ? "fade" : "keep";
      } else if (cfg.hlBehavior === "fade" || cfg.hlBehavior === "keep") {
        tool.hlBehavior = cfg.hlBehavior;
      }
      if (cfg.inkColor && INK_HEX[cfg.inkColor]) tool.inkColor = cfg.inkColor;
      if (typeof cfg.inkWidth === "number" && cfg.inkWidth > 0) tool.inkWidth = cfg.inkWidth;
      if (cfg.inkSmooth && VALID_INK_SMOOTH[cfg.inkSmooth]) tool.inkSmooth = cfg.inkSmooth;
      if (typeof cfg.touchMarkup === "boolean") tool.touchMarkup = cfg.touchMarkup;

      document.body.classList.remove("zz-mode-browse", "zz-mode-highlight", "zz-mode-draw", "zz-mode-eraser");
      document.body.classList.add("zz-mode-" + tool.mode);
      document.body.classList.toggle("zz-touch-markup", !!tool.touchMarkup);
      hidePopover();
    },

    prepareCapture: function (hideStickyChrome) {
      cancelActiveGesture();
      cancelNativeGesture();
      closeAllPageOverlays();
      isCapturingPage = true;
      if (document.documentElement && document.documentElement.classList) {
        document.documentElement.classList.add("zz-capture-active");
      }
      captureProgressKey = "";
      captureSavedProgressRaw = null;
      try {
        var hb = getHbData();
        if (hb && hb.id) {
          captureProgressKey = "hb:" + hb.id + ":progress";
          captureSavedProgressRaw = localStorage.getItem(captureProgressKey);
        }
      } catch (e) {}

      var prevScrollY = window.scrollY || 0;
      var vpW = window.innerWidth || 1280;
      var vpH = window.innerHeight || 800;
      var headerPx = 0;
      if (!isFusedBarActive) {
        try {
          var hdr = document.querySelector("header.top");
          if (hdr && hdr.getBoundingClientRect) {
            var hrc = hdr.getBoundingClientRect();
            if (hrc.height > 0 && hrc.bottom <= 120) headerPx = Math.ceil(hrc.bottom);
          }
        } catch (e) {}
      }
      if (hideStickyChrome) {
        document.body.classList.add("zz-capture-hide-chrome");
      }
      var units = getCaptureUnitContainers();
      var targetUnit = null;
      var probeY = Math.max(headerPx + 24, vpH * 0.25);
      // Pass 1: unit spanning probeY
      for (var i = 0; i < units.length; i++) {
        var rc = units[i].getBoundingClientRect ? units[i].getBoundingClientRect() : null;
        if (!rc) continue;
        if (rc.top <= probeY && rc.bottom > probeY) {
          targetUnit = units[i];
          break;
        }
      }
      // Pass 2: unit with largest visible overlap inside [headerPx, vpH] (fixes chapter-gap fallback to unit 0!)
      if (!targetUnit) {
        var bestOverlap = 0;
        for (var j = 0; j < units.length; j++) {
          var rj = units[j].getBoundingClientRect ? units[j].getBoundingClientRect() : null;
          if (!rj) continue;
          var visTop = Math.max(headerPx, rj.top);
          var visBot = Math.min(vpH, rj.bottom);
          var overlap = Math.max(0, visBot - visTop);
          if (overlap > bestOverlap) {
            bestOverlap = overlap;
            targetUnit = units[j];
          }
        }
      }
      // Pass 3: nearest unit to viewport top
      if (!targetUnit && units.length) {
        var bestDist = Infinity;
        for (var k = 0; k < units.length; k++) {
          var rk = units[k].getBoundingClientRect ? units[k].getBoundingClientRect() : null;
          if (!rk) continue;
          var dist = Math.min(Math.abs(rk.top - headerPx), Math.abs(rk.bottom - headerPx));
          if (dist < bestDist) {
            bestDist = dist;
            targetUnit = units[k];
          }
        }
        if (!targetUnit) targetUnit = units[0];
      }
      var unitTop = prevScrollY;
      var unitHeight = vpH;
      var activeTitle = "";
      if (targetUnit && targetUnit.getBoundingClientRect) {
        var ur = targetUnit.getBoundingClientRect();
        unitTop = Math.max(0, Math.floor(ur.top + prevScrollY));
        unitHeight = Math.max(1, Math.ceil(ur.height));
        activeTitle = getUnitTitle(targetUnit);
      }
      return {
        ok: true,
        scrollY: prevScrollY,
        scrollHeight: document.documentElement.scrollHeight || unitHeight,
        viewportWidth: vpW,
        viewportHeight: vpH,
        headerHeight: headerPx,
        unitTop: unitTop,
        unitHeight: unitHeight,
        activeTitle: activeTitle
      };
    },

    scrollToForCapture: function (y) {
      var targetY = Math.max(0, Number(y) || 0);
      try {
        window.scrollTo({ top: targetY, left: 0, behavior: "instant" });
      } catch (e) {
        window.scrollTo(0, targetY);
      }
      if (fadeStrokes.length > 0) renderFadeFrame();
      return {
        ok: true,
        scrollY: window.scrollY || 0,
        viewportWidth: window.innerWidth || 0,
        viewportHeight: window.innerHeight || 0
      };
    },

    restoreCapture: function (scrollY) {
      document.body.classList.remove("zz-capture-hide-chrome");
      if (typeof scrollY === "number" && isFinite(scrollY)) {
        var backY = Math.max(0, scrollY);
        try {
          window.scrollTo({ top: backY, left: 0, behavior: "instant" });
        } catch (e) {
          window.scrollTo(0, backY);
        }
      }
      document.documentElement.classList.remove("zz-capture-active");
      if (captureProgressKey) {
        try {
          if (captureSavedProgressRaw === null) localStorage.removeItem(captureProgressKey);
          else localStorage.setItem(captureProgressKey, captureSavedProgressRaw);
        } catch (e) {}
      }
      captureProgressKey = "";
      captureSavedProgressRaw = null;
      isCapturingPage = false;
      if (fadeStrokes.length > 0) scheduleFadeRender();
      return true;
    },

    onNativeStylusDown: nativeDown,
    onNativeStylusMoveBatch: nativeMoveBatch,
    onNativeStylusUp: nativeUp,
    onNativeStylusCancel: cancelNativeGesture,
    clearFadeTrails: clearFadeTrails,
    undoLastFadeTrail: undoLastFadeTrail,

    setRestoring: function (flag) {
      isRestoring = !!flag;
      if (isRestoring) {
        cancelActiveGesture();
        cancelNativeGesture();
        hidePopover();
      }
    },

    flushPending: function () {
      cancelActiveGesture();
      cancelNativeGesture();
      reportProgress();
      if (saveDirty && !saveInFlight && !isRestoring) {
        dispatchSaveNow();
      }
      return !saveInFlight && !saveDirty;
    },

    flushAndFreeze: function () {
      isExitFrozen = true;
      exitRetryPending = true;
      cancelActiveGesture();
      cancelNativeGesture();
      hidePopover();
      reportProgress();
      if (saveDirty && !saveInFlight && !isRestoring) {
        dispatchSaveNow();
      }
      if (!saveInFlight && !saveDirty) {
        exitRetryPending = false;
        postNative("flushComplete", { revision: committedRevision });
        return true;
      }
      return false;
    },

    unfreezeExit: function () {
      isExitFrozen = false;
      // NOTE: keep exitRetryPending true so a late onSaveRejected after timeout NEVER wipes unsaved local edits!
    },

    discardExitRetry: function () {
      isExitFrozen = false;
      exitRetryPending = false;
      saveDirty = false;
    },

    ackSave: function (committedRev) {
      saveInFlight = false;
      if (typeof committedRev === "number" && committedRev > committedRevision) {
        committedRevision = committedRev;
        state.revision = committedRev;
      }
      if (saveDirty && !isRestoring) {
        dispatchSaveNow();
      } else {
        exitRetryPending = false;
        if (isExitFrozen) {
          postNative("flushComplete", { revision: committedRevision });
        }
      }
    },

    onSaveRejected: function (latestJson, diskRevision) {
      saveInFlight = false;
      if (isExitFrozen || exitRetryPending) {
        // Merge newer disk revision into local draft and rebase committedRevision so retrying succeeds cleanly
        // without losing EITHER disk's newer changes OR the user's unsaved local edits!
        var wasExitFrozen = isExitFrozen;
        isExitFrozen = false;
        saveDirty = true;
        if (typeof diskRevision === "number" && diskRevision > committedRevision) {
          committedRevision = diskRevision;
          state.revision = diskRevision;
        }
        if (latestJson) {
          try {
            var disk = nativeJsonParse(latestJson);
            if (disk && typeof disk === "object") {
              var diskRev = typeof disk.revision === "number" ? disk.revision : 0;
              if (diskRev > committedRevision) {
                committedRevision = diskRev;
                state.revision = diskRev;
              }
              var localHlIdxById = {};
              for (var i = 0; i < state.highlights.length; i++) localHlIdxById[state.highlights[i].id] = i;
              var diskHls = Array.isArray(disk.highlights) ? disk.highlights : [];
              for (var j = 0; j < diskHls.length; j++) {
                var dhl = diskHls[j];
                if (!dhl || !dhl.id) continue;
                var existingIdx = localHlIdxById[dhl.id];
                if (existingIdx !== undefined) {
                  var lhl = state.highlights[existingIdx];
                  var dTs = Number(dhl.updatedAt) || 0;
                  var lTs = Number(lhl.updatedAt) || 0;
                  if (dTs > lTs) {
                    var merged = Object.assign({}, dhl);
                    if (!merged.note && lhl.note) merged.note = lhl.note;
                    state.highlights[existingIdx] = merged;
                  } else if (!lhl.note && dhl.note) {
                    lhl.note = dhl.note;
                    lhl.updatedAt = Math.max(lTs, dTs);
                  }
                } else if (state.highlights.length < MAX_HIGHLIGHTS) {
                  localHlIdxById[dhl.id] = state.highlights.length;
                  state.highlights.push(dhl);
                }
              }
              var localStById = {};
              for (var k = 0; k < state.strokes.length; k++) localStById[state.strokes[k].id] = true;
              var diskSts = Array.isArray(disk.strokes) ? disk.strokes : [];
              for (var m = 0; m < diskSts.length; m++) {
                if (diskSts[m] && diskSts[m].id && !localStById[diskSts[m].id] && state.strokes.length < MAX_STROKES) {
                  state.strokes.push(diskSts[m]);
                }
              }
              renderAllHighlights();
              renderAllStrokes();
            }
          } catch (e) {}
        }
        if (wasExitFrozen) {
          postNative("flushFailed", { reason: "save_rejected", revision: committedRevision });
        }
        return;
      }
      saveDirty = false;
      if (latestJson) {
        api.loadStateJson(latestJson);
      }
    },

    highlightSelection: function (style, color, openNoteAfter) {
      if (isExitFrozen) return false;
      var sel = window.getSelection();
      if (!sel || sel.rangeCount === 0 || sel.isCollapsed) return false;
      var range = sel.getRangeAt(0).cloneRange();
      var ann = addHighlightFromRange(range, style || "highlight", color || "yellow", !!openNoteAfter);
      try { sel.removeAllRanges(); } catch (e) {}
      return !!ann;
    },

    getSelectedText: function () {
      var sel = window.getSelection();
      return sel ? sel.toString() : "";
    },

    clearSelection: function () {
      var sel = window.getSelection();
      if (sel) { try { sel.removeAllRanges(); } catch (e) {} }
    },

    saveNote: function (id, noteText) {
      return updateHighlight(id, { note: String(noteText == null ? "" : noteText) });
    },

    deleteHighlight: function (id) {
      return deleteHighlight(id);
    },

    scrollToAnnotation: function (id) {
      var span = document.querySelector('span.zz-hl[data-zz-aid="' + CSS.escape(id) + '"]');
      if (!span) return false;
      var parentDetails = span.closest ? span.closest("details") : null;
      while (parentDetails) {
        parentDetails.open = true;
        parentDetails = parentDetails.parentElement ? parentDetails.parentElement.closest("details") : null;
      }
      span.scrollIntoView({ behavior: "smooth", block: "center" });
      var allSegs = document.querySelectorAll('span.zz-hl[data-zz-aid="' + CSS.escape(id) + '"]');
      for (var i = 0; i < allSegs.length; i++) {
        allSegs[i].classList.remove("zz-flash");
        void allSegs[i].offsetWidth;
        allSegs[i].classList.add("zz-flash");
      }
      return true;
    },

    restorePositionAndEnableProgress: function (lastLocation) {
      if (lastLocation && typeof lastLocation === "string") {
        if (lastLocation.indexOf("scroll:") === 0) {
          var ratio = parseFloat(lastLocation.slice(7));
          if (isFinite(ratio) && ratio > 0 && ratio <= 1) {
            var maxScroll = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
            window.scrollTo(0, Math.round(ratio * maxScroll));
          }
        } else {
          var el = findUnitById(lastLocation);
          if (el && el.scrollIntoView) el.scrollIntoView({ behavior: "instant", block: "start" });
        }
      }
      hasHydrated = true;
      reportProgress();
      return true;
    },

    undo: function () {
      cancelActiveGesture();
      cancelNativeGesture();
      if (!undoStack.length || isRestoring || isExitFrozen) return false;
      var raw = undoStack.pop();
      try {
        var prev = nativeJsonParse(raw);
        state.highlights = prev.highlights || [];
        state.strokes = prev.strokes || [];
        hidePopover();
        renderAllHighlights();
        renderAllStrokes();
        persistState();
        notifyUndoState();
        return true;
      } catch (e) {
        return false;
      }
    },

    clearStrokes: function () {
      cancelActiveGesture();
      cancelNativeGesture();
      if (!state.strokes.length || isRestoring || isExitFrozen) return false;
      pushUndo(takeSnapshot());
      state.strokes = [];
      renderAllStrokes();
      persistState();
      return true;
    },

    clearAllAnnotations: function () {
      cancelActiveGesture();
      cancelNativeGesture();
      if ((!state.highlights.length && !state.strokes.length) || isRestoring || isExitFrozen) return false;
      pushUndo(takeSnapshot());
      state.highlights = [];
      state.strokes = [];
      hidePopover();
      renderAllHighlights();
      renderAllStrokes();
      persistState();
      return true;
    },

    loadStateJson: function (jsonStr) {
      cancelActiveGesture();
      cancelNativeGesture();
      hidePopover();
      clearUndoHistory();
      saveInFlight = false;
      saveDirty = false;
      isRestoring = false;
      try {
        var parsed = nativeJsonParse(jsonStr || "{}");
        state.version = parsed.version || 1;
        state.revision = typeof parsed.revision === "number" ? parsed.revision : 0;
        committedRevision = state.revision;
        state.bookId = parsed.bookId || state.bookId;
        state.updatedAt = parsed.updatedAt || 0;
        state.highlights = Array.isArray(parsed.highlights) ? parsed.highlights : [];
        state.strokes = Array.isArray(parsed.strokes) ? parsed.strokes : [];
        var unresolvedIds = renderAllHighlights();
        renderAllStrokes();
        postNative("unresolvedSync", { unresolvedIds: unresolvedIds });
        return true;
      } catch (e) {
        return false;
      }
    },

    applyThemeFromNative: function (theme) {
      if (theme !== "light" && theme !== "dark") return;
      document.documentElement.setAttribute("data-theme", theme);
      var hb = getHbData();
      if (hb && hb.id) {
        try {
          var key = "hb:" + hb.id + ":prefs";
          var p = nativeJsonParse(localStorage.getItem(key) || "{}");
          p.theme = theme;
          localStorage.setItem(key, nativeJsonStringify(p));
        } catch (e) {}
      }
      reportTheme();
    },

    setThemeOverrideUrl: function (url) {
      var existing = document.getElementById("zz-theme-override");
      var href = (typeof url === "string") ? url.trim() : "";
      function triggerRelayout() {
        try {
          if (typeof Event === "function") window.dispatchEvent(new Event("resize"));
        } catch (e) {}
      }
      if (!href) {
        if (existing && existing.parentNode) existing.parentNode.removeChild(existing);
        triggerRelayout();
        return true;
      }
      // Strictly accept same-origin /reader/theme/ paths only
      if (href.indexOf("/reader/theme/") === -1) return false;
      if (existing) {
        existing.onload = triggerRelayout;
        existing.setAttribute("href", href);
      } else {
        var link = document.createElement("link");
        link.id = "zz-theme-override";
        link.setAttribute("rel", "stylesheet");
        link.onload = triggerRelayout;
        link.setAttribute("href", href);
        var targetHead = document.head || document.documentElement;
        if (targetHead && targetHead.appendChild) targetHead.appendChild(link);
      }
      return true;
    },

    toggleToc: function () {
      return setTocOpenInternal(!isTocOpenState);
    },

    setTocOpen: function (open) {
      return setTocOpenInternal(!!open);
    },

    toggleProgPop: function (rightCssPx) {
      var btn = document.getElementById("btn-prog");
      var pop = document.getElementById("prog-pop");
      if (!btn || !pop) return false;
      var wasOpen = !pop.hidden;
      if (!wasOpen) {
        setTocOpenInternal(false);
        hidePopover();
        var vpW = window.innerWidth || 1280;
        var popW = Math.min(360, vpW - 24);
        var reqRight = (typeof rightCssPx === "number" && isFinite(rightCssPx)) ? rightCssPx : 16;
        var maxRight = Math.max(12, vpW - popW - 12);
        var clampedRight = Math.max(12, Math.min(maxRight, Math.round(reqRight)));
        if (document.documentElement && document.documentElement.style && document.documentElement.style.setProperty) {
          document.documentElement.style.setProperty("--zz-prog-pop-right", clampedRight + "px");
        }
      }
      if (typeof btn.click === "function") {
        btn.click();
      } else {
        pop.hidden = wasOpen;
      }
      reportOverlayState(false);
      return !pop.hidden;
    },

    closeOverlays: function () {
      closeAllPageOverlays();
      return true;
    },

    toggleRecite: function () {
      var btn = document.getElementById("btn-recite");
      if (!btn || typeof btn.click !== "function") return false;
      btn.click();
      reportPageUiState(false);
      return true;
    },

    toggleExamEn: function () {
      var btn = document.getElementById("btn-en");
      if (!btn || typeof btn.click !== "function") return false;
      btn.click();
      reportPageUiState(false);
      return true;
    },

    toggleVocabOnly: function () {
      var btn = document.getElementById("btn-vocab-only");
      if (!btn || typeof btn.click !== "function") return false;
      btn.click();
      reportPageUiState(false);
      return true;
    },

    stepFontSize: function (delta) {
      var d = Number(delta) || 0;
      if (!d) return readFontStep();
      var btn = document.getElementById(d > 0 ? "btn-fs-up" : "btn-fs-down");
      if (btn && typeof btn.click === "function") {
        var steps = Math.min(6, Math.abs(Math.round(d)));
        for (var i = 0; i < steps; i++) btn.click();
      }
      setTimeout(renderAllStrokes, 40);
      reportPageUiState(false);
      return readFontStep();
    },

    resetFontSize: function () {
      var cur = readFontStep();
      if (cur !== 0) {
        var btn = document.getElementById(cur > 0 ? "btn-fs-down" : "btn-fs-up");
        if (btn && typeof btn.click === "function") {
          var steps = Math.min(8, Math.abs(cur));
          for (var i = 0; i < steps; i++) btn.click();
        }
      }
      setTimeout(renderAllStrokes, 40);
      reportPageUiState(false);
      return readFontStep();
    },

    scrollToCover: function () {
      closeAllPageOverlays();
      var cover = document.getElementById("cover") || document.querySelector("header.cover");
      if (cover && typeof cover.scrollIntoView === "function") {
        cover.scrollIntoView({ behavior: "smooth", block: "start" });
      } else if (typeof window.scrollTo === "function") {
        window.scrollTo({ top: 0, behavior: "smooth" });
      }
      setTimeout(reportProgress, 200);
      return true;
    },

    getState: function () { return state; },

    _internals: {
      collectTextNodes: collectTextNodes,
      resolveOffsetsInUnit: resolveOffsetsInUnit,
      simplifyPoints: simplifyPoints,
      downsampleToMax: downsampleToMax,
      createOneEuroFilter2D: createOneEuroFilter2D,
      buildPolylinePath: buildPolylinePath,
      buildSmoothPath: buildSmoothPath,
      buildStrokePath: buildStrokePath,
      finalizeStrokePoints: finalizeStrokePoints,
      buildRangeFromPoints: buildRangeFromPoints
    }
  };

  function handleNativeCommand(raw) {
    if (typeof raw !== "string" || !raw) return;
    var msg;
    try { msg = nativeJsonParse(raw); } catch (e) { return; }
    if (!msg || msg.token !== sessionToken) return;
    switch (msg.cmd) {
      case "setTool": api.setTool(msg.cfg); break;
      case "loadStateJson": api.loadStateJson(msg.json); break;
      case "applyThemeFromNative": api.applyThemeFromNative(msg.theme); break;
      case "setThemeOverrideUrl": api.setThemeOverrideUrl(msg.url); break;
      case "restorePositionAndEnableProgress": api.restorePositionAndEnableProgress(msg.lastLocation); break;
      case "ackSave": api.ackSave(msg.revision); break;
      case "onSaveRejected": api.onSaveRejected(msg.json, msg.diskRevision); break;
      case "setRestoring": api.setRestoring(!!msg.flag); break;
      case "flushAndFreeze": api.flushAndFreeze(); break;
      case "unfreezeExit": api.unfreezeExit(); break;
      case "discardExitRetry": api.discardExitRetry(); break;
      case "highlightSelection": {
        var ok = api.highlightSelection(msg.style, msg.color, !!msg.openNoteAfter);
        postNative("actionResult", { reqId: msg.reqId || "", ok: ok });
        break;
      }
      case "copySelection": {
        var txt = api.getSelectedText();
        api.clearSelection();
        postNative("actionResult", { reqId: msg.reqId || "", text: txt });
        break;
      }
      case "saveNote": api.saveNote(msg.id, msg.note); break;
      case "deleteHighlight": api.deleteHighlight(msg.id); break;
      case "scrollToAnnotation": api.scrollToAnnotation(msg.id); break;
      case "undo": api.undo(); break;
      case "clearStrokes": api.clearStrokes(); break;
      case "clearAllAnnotations": api.clearAllAnnotations(); break;
      case "clearFadeTrails": api.clearFadeTrails(); break;
      case "undoLastFadeTrail": api.undoLastFadeTrail(); break;
      case "nativeStylusDown": api.onNativeStylusDown(msg.nx, msg.ny, !!msg.eraserOverride, msg.ts); break;
      case "nativeStylusMoveBatch": api.onNativeStylusMoveBatch(msg.points, msg.times); break;
      case "nativeStylusUp": api.onNativeStylusUp(msg.nx, msg.ny, msg.ts); break;
      case "nativeStylusCancel": api.onNativeStylusCancel(); break;
      case "prepareCapture": {
        var info = api.prepareCapture(!!msg.hideStickyChrome);
        postNative("actionResult", {
          reqId: msg.reqId || "",
          ok: !!info.ok,
          scrollY: info.scrollY,
          scrollHeight: info.scrollHeight,
          viewportWidth: info.viewportWidth,
          viewportHeight: info.viewportHeight,
          headerHeight: info.headerHeight,
          unitTop: info.unitTop,
          unitHeight: info.unitHeight,
          activeTitle: info.activeTitle
        });
        break;
      }
      case "scrollToForCapture": {
        var sr = api.scrollToForCapture(msg.y);
        postNative("actionResult", {
          reqId: msg.reqId || "",
          ok: !!sr.ok,
          scrollY: sr.scrollY,
          viewportWidth: sr.viewportWidth,
          viewportHeight: sr.viewportHeight
        });
        break;
      }
      case "restoreCapture": {
        api.restoreCapture(msg.scrollY);
        postNative("actionResult", { reqId: msg.reqId || "", ok: true });
        break;
      }
      case "toggleToc": api.toggleToc(); break;
      case "setTocOpen": api.setTocOpen(!!msg.open); break;
      case "toggleProgPop": api.toggleProgPop(msg.rightCssPx); break;
      case "closeOverlays": api.closeOverlays(); break;
      case "toggleRecite": api.toggleRecite(); break;
      case "toggleExamEn": api.toggleExamEn(); break;
      case "toggleVocabOnly": api.toggleVocabOnly(); break;
      case "stepFontSize": api.stepFontSize(msg.delta); break;
      case "resetFontSize": api.resetFontSize(); break;
      case "scrollToCover": api.scrollToCover(); break;
    }
  }

  if (nativeChannel) {
    nativeChannel.onmessage = function (ev) {
      handleNativeCommand(ev && ev.data);
    };
  } else {
    // Expose global API ONLY outside Android WebMessageListener mode (desktop preview / unit tests)
    global.ZhizhiReader = api;
  }

  /* ---------- Bootstrap ---------- */
  function bootstrap() {
    markReadableRoots();
    setupFusedAppBar();

    if (!nativeChannel && global.ZhizhiBridge && global.ZhizhiBridge.getInitialAnnotations) {
      try {
        var initJson = global.ZhizhiBridge.getInitialAnnotations();
        if (initJson) api.loadStateJson(initJson);
        hasHydrated = true;
      } catch (e) {}
    }

    if (global.MutationObserver) {
      var mo = new MutationObserver(reportTheme);
      mo.observe(document.documentElement, { attributes: true, attributeFilter: ["data-theme"] });
    }
    if (global.matchMedia) {
      var mqDark = global.matchMedia("(prefers-color-scheme: dark)");
      if (mqDark && mqDark.addEventListener) {
        mqDark.addEventListener("change", reportTheme);
      }
    }
    reportTheme();
    reportLayoutMetrics();
    reportPageUiState(true);
    reportOverlayState(true);

    var resizeTimer = 0;
    window.addEventListener("resize", function () {
      clearTimeout(resizeTimer);
      resizeTimer = setTimeout(function () {
        renderAllStrokes();
        hidePopover();
        reportLayoutMetrics();
      }, 120);
    });

    var progTimer = 0;
    document.addEventListener("scroll", function () {
      hidePopover();
      if (fadeStrokes.length > 0) scheduleFadeRender();
      clearTimeout(progTimer);
      progTimer = setTimeout(reportProgress, 600);
    }, { passive: true, capture: true });
    setInterval(reportProgress, 2500);

    postNative("ready", {});
  }

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", bootstrap);
  } else {
    bootstrap();
  }
})(window);
