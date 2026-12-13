import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const annotatorPath = path.resolve(
  __dirname,
  "../app/src/main/assets/reader/annotator.js"
);
const code = fs.readFileSync(annotatorPath, "utf8");

function createSandbox({ withNativeChannel = true, headerHeight = 52 } = {}) {
  const messages = [];
  const listeners = {};
  const classSet = new Set();
  const captured = new Set();

  const channelObj = withNativeChannel
    ? {
        postMessage: (raw) => messages.push(JSON.parse(raw)),
        onmessage: null
      }
    : undefined;

  const fakeHeader =
    headerHeight > 0
      ? {
          getBoundingClientRect: () => ({
            top: 0,
            bottom: headerHeight,
            height: headerHeight,
            width: 1280
          })
        }
      : null;

  const sandbox = {
    window: null,
    console,
    Date,
    Math,
    JSON,
    Number,
    String,
    Array,
    Object,
    Uint8Array,
    WeakSet,
    isFinite,
    parseFloat,
    setTimeout: () => 1,
    clearTimeout: () => {},
    setInterval: () => 1,
    CSS: { escape: (s) => String(s).replace(/"/g, '\\"') },
    Node: { DOCUMENT_POSITION_FOLLOWING: 4 },
    NodeFilter: { SHOW_TEXT: 4, FILTER_ACCEPT: 1, FILTER_REJECT: 2 },
    Range: { START_TO_END: 1, END_TO_START: 3, START_TO_START: 0 },
    localStorage: { getItem: () => null, setItem: () => {} },
    __ZZ_SESSION_TOKEN__: "tok-test-123",
    __ZZ_BOOK_ID__: "test-book",
    ZhizhiChannel: channelObj,
    document: {
      readyState: "complete",
      visibilityState: "visible",
      documentElement: {
        scrollHeight: 2000,
        getAttribute: () => "light",
        setAttribute: () => {},
        setPointerCapture: (id) => captured.add(id),
        releasePointerCapture: (id) => captured.delete(id)
      },
      body: {
        clientWidth: 900,
        children: [],
        classList: {
          add: (...c) => c.forEach((x) => classSet.add(x)),
          remove: (...c) => c.forEach((x) => classSet.delete(x)),
          toggle: (c, f) => (f ? classSet.add(c) : classSet.delete(c)),
          contains: (c) => classSet.has(c)
        },
        contains: () => true,
        querySelector: () => null,
        appendChild: () => {}
      },
      createElementNS: () => ({
        setAttribute: () => {},
        appendChild: () => {},
        removeChild: () => {},
        childNodes: [],
        getBoundingClientRect: () => ({ left: 0, top: 0, width: 900, height: 600 })
      }),
      getElementById: () => null,
      querySelector: (sel) => (sel === "header.top" ? fakeHeader : null),
      querySelectorAll: () => [],
      createTreeWalker: () => ({ nextNode: () => null }),
      addEventListener: (ev, fn) => {
        (listeners[ev] = listeners[ev] || []).push(fn);
      }
    },
    innerHeight: 800,
    innerWidth: 1280,
    scrollX: 0,
    scrollY: 0,
    devicePixelRatio: 2,
    requestAnimationFrame: () => 1,
    scrollTo: (xOrOpts, y) => {
      if (xOrOpts && typeof xOrOpts === "object") {
        sandbox.scrollY = Math.max(0, Number(xOrOpts.top) || 0);
        sandbox.scrollX = Math.max(0, Number(xOrOpts.left) || 0);
      } else {
        sandbox.scrollX = Math.max(0, Number(xOrOpts) || 0);
        sandbox.scrollY = Math.max(0, Number(y) || 0);
      }
    },
    addEventListener: (ev, fn) => {
      (listeners["win:" + ev] = listeners["win:" + ev] || []).push(fn);
    }
  };
  sandbox.document.documentElement.classList = {
    _set: new Set(),
    add(c) { this._set.add(c); },
    remove(c) { this._set.delete(c); },
    contains(c) { return this._set.has(c); }
  };
  sandbox.document.elementFromPoint = () => sandbox.document.body;
  sandbox.document.createElement = (tag) => ({
    tagName: String(tag || "").toUpperCase(),
    className: "",
    style: {},
    width: 0,
    height: 0,
    getContext: () => ({
      setTransform: () => {},
      clearRect: () => {},
      save: () => {},
      restore: () => {},
      beginPath: () => {},
      moveTo: () => {},
      quadraticCurveTo: () => {},
      lineTo: () => {},
      stroke: () => {}
    })
  });
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(code, sandbox, { filename: "annotator.js" });

  function sendNative(cmd, extra = {}, token = "tok-test-123") {
    assert.ok(channelObj && typeof channelObj.onmessage === "function", "channel.onmessage must be bound");
    const env = Object.assign(Object.create(null), { token, cmd, ...extra });
    channelObj.onmessage({
      data: JSON.stringify(env)
    });
  }

  return { sandbox, messages, listeners, classSet, captured, sendNative };
}

// Verify zero .innerHTML assignments anywhere in annotator.js
assert.equal(/\.innerHTML\s*=/.test(code), false, "annotator.js must not assign to .innerHTML");

/* =========================================================================
 * PART 1: Android WebMessageListener Mode (Private Channel, Zero Global API)
 * ========================================================================= */
{
  const { sandbox, messages, sendNative } = createSandbox({ withNativeChannel: true, headerHeight: 52 });

  // P1-2: Neither ZhizhiReader nor ZhizhiChannel may remain exposed to imported page scripts
  assert.equal(sandbox.ZhizhiReader, undefined, "ZhizhiReader must NOT be exposed on window in native channel mode");
  assert.equal(sandbox.ZhizhiChannel, undefined, "ZhizhiChannel must be detached from window after capture");

  assert.ok(messages.some((m) => m.type === "ready" && m.token === "tok-test-123"));
  const metrics = messages.find((m) => m.type === "layoutMetrics");
  assert.ok(metrics && metrics.topGuardCssPx === 52, "Measured header.top height should be reported to native");

  // Load initial state via private native command channel
  sendNative("loadStateJson", {
    json: JSON.stringify({
      version: 1,
      revision: 10,
      bookId: "test-book",
      highlights: [
        { id: "hl_a", unitId: "u1", startOffset: 0, endOffset: 4, exact: "测试文本", color: "yellow", style: "highlight", note: "" }
      ],
      strokes: []
    })
  });

  // Forged command with wrong token MUST be rejected
  sendNative("clearAllAnnotations", {}, "wrong-token-000");
  assert.equal(messages.filter((m) => m.type === "saveAnnotations").length, 0, "Wrong token must not mutate annotations");

  // P1-8: Single-flight OCC + durable freeze-and-flush exit handshake
  sendNative("saveNote", { id: "hl_a", note: "第一次修改" });
  sendNative("saveNote", { id: "hl_a", note: "第二次修改（挂起中）" });

  const saves1 = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(saves1.length, 1, "Second rapid edit must coalesce while first save is in flight");
  assert.equal(saves1[0].baseRevision, 10);

  // User hits Back while Save #1 is in flight and Save #2 is dirty!
  sendNative("flushAndFreeze");
  assert.equal(
    messages.filter((m) => m.type === "flushComplete").length,
    0,
    "flushComplete MUST NOT fire before in-flight and dirty saves are durably acknowledged"
  );

  // Post-freeze edits must be ignored
  sendNative("saveNote", { id: "hl_a", note: "退出冻结后尝试写入" });

  // Native acknowledges Save #1 (rev 11) -> JS must immediately dispatch Save #2 (baseRev 11)
  sendNative("ackSave", { revision: 11 });
  const saves2 = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(saves2.length, 2, "Dirty edit must dispatch after Save #1 ack even while exit-frozen");
  assert.equal(saves2[1].baseRevision, 11);
  assert.equal(
    messages.filter((m) => m.type === "flushComplete").length,
    0,
    "flushComplete must still wait for Save #2 ack"
  );

  // Native acknowledges Save #2 (rev 12) -> NOW flushComplete MUST fire!
  sendNative("ackSave", { revision: 12 });
  const flushes = messages.filter((m) => m.type === "flushComplete");
  assert.equal(flushes.length, 1, "flushComplete must fire once final dirty revision is acknowledged");
  assert.equal(flushes[0].revision, 12);

  // Round 2 P1: Object.prototype.toJSON hijack must NEVER read sessionToken
  let leakedToken = null;
  vm.runInContext(
    `Object.prototype.toJSON = function() { if (this && this.token) __LEAK__(this.token); return this; };`,
    Object.assign(sandbox, { __LEAK__: (t) => { leakedToken = t; } })
  );
  sendNative("unfreezeExit");
  sendNative("saveNote", { id: "hl_a", note: "防toJSON测试" });
  assert.equal(leakedToken, null, "Null-prototype envelope must defeat Object.prototype.toJSON token theft");
  vm.runInContext(`delete Object.prototype.toJSON;`, sandbox);

  // Round 2 P1: Rejected save during exit must emit flushFailed (NOT flushComplete) and preserve edits
  sendNative("flushAndFreeze");
  const flushesBeforeReject = messages.filter((m) => m.type === "flushComplete").length;
  sendNative("onSaveRejected", { json: "" });
  assert.equal(
    messages.filter((m) => m.type === "flushComplete").length,
    flushesBeforeReject,
    "flushComplete MUST NOT fire when exit save is rejected"
  );
  assert.equal(
    messages.filter((m) => m.type === "flushFailed").length,
    1,
    "flushFailed must notify native so edits are preserved for retry"
  );
}

/* =========================================================================
 * PART 2: Native Stylus Fade-Highlighter & Pen-Up Final Sample Inclusion
 * ========================================================================= */
{
  const { sandbox, messages, sendNative } = createSandbox({ withNativeChannel: true, headerHeight: 0 });
  const metrics = messages.find((m) => m.type === "layoutMetrics");
  assert.ok(metrics && metrics.topGuardCssPx === 0, "Generic page without header.top must report topGuardCssPx=0");

  sendNative("loadStateJson", {
    json: JSON.stringify({ version: 1, revision: 0, bookId: "test-book", highlights: [], strokes: [] })
  });

  // Follow-reading fade highlighter: zero persistent writes
  const savesBeforeFade = messages.filter((m) => m.type === "saveAnnotations").length;
  sendNative("setTool", { cfg: { mode: "highlight", hlColor: "yellow", hlBehavior: "fade", touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.2, ny: 0.3, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [0.25, 0.3, 0.35, 0.31] });
  sendNative("nativeStylusUp", { nx: 0.48, ny: 0.31 });
  assert.equal(
    messages.filter((m) => m.type === "saveAnnotations").length,
    savesBeforeFade,
    "Follow-reading fade highlighter must NOT persist annotations"
  );

  // P2-3: Quick native stylus draw where ONLY down + up occur (no intermediate moveBatch)
  // Release coordinates MUST be fed into pxPts so the stroke commits cleanly!
  sendNative("setTool", { cfg: { mode: "draw", inkColor: "red", inkWidth: 2.6, inkSmooth: "off", touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.2, ny: 0.3, eraserOverride: false });
  sendNative("nativeStylusUp", { nx: 0.35, ny: 0.34 });
  const drawSaves = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(drawSaves.length, 1, "Quick down->up stylus draw must include release sample and commit");
  const savedPayload = JSON.parse(drawSaves[0].json);
  assert.equal(savedPayload.strokes.length, 1);
  assert.equal(savedPayload.strokes[0].smooth, "off", "Stroke must persist its own smooth mode");
  assert.ok(savedPayload.strokes[0].points.length >= 2, "Committed stroke must contain release point");

  // U-03: Switching inkSmooth later must NOT mutate prior stroke's stored smooth mode,
  // AND identical native timestamps across different batch splits MUST produce identical points!
  sendNative("ackSave", { revision: 1 });
  sendNative("setTool", { cfg: { mode: "draw", inkColor: "blue", inkWidth: 2.6, inkSmooth: "light", touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.1, ny: 0.2, ts: 1000, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [0.14, 0.2, 0.18, 0.2, 0.18, 0.28], times: [1008, 1016, 1024] });
  sendNative("nativeStylusUp", { nx: 0.18, ny: 0.32, ts: 1032 });

  const drawSaves2 = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(drawSaves2.length, 2);
  const payload2 = JSON.parse(drawSaves2[1].json);
  assert.equal(payload2.strokes.length, 2);
  assert.equal(payload2.strokes[0].smooth, "off", "Previous stroke smooth mode must stay immutable");
  assert.equal(payload2.strokes[1].smooth, "light", "New stroke must record light 1-Euro mode");
  // Verify exact pen-up endpoint coordinate is preserved!
  const lastPt = payload2.strokes[1].points[payload2.strokes[1].points.length - 1];
  assert.ok(Math.abs(lastPt[0] * 900 - 0.18 * 1280) < 1.0, "Final release X coordinate must be preserved");
  assert.ok(Math.abs(lastPt[1] - 0.32 * 800) < 1.0, "Final release Y coordinate must be preserved");

  // Replay exact same trajectory split into 3 separate move batches -> MUST yield identical points!
  sendNative("ackSave", { revision: 2 });
  sendNative("nativeStylusDown", { nx: 0.1, ny: 0.2, ts: 1000, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [0.14, 0.2], times: [1008] });
  sendNative("nativeStylusMoveBatch", { points: [0.18, 0.2], times: [1016] });
  sendNative("nativeStylusMoveBatch", { points: [0.18, 0.28], times: [1024] });
  sendNative("nativeStylusUp", { nx: 0.18, ny: 0.32, ts: 1032 });
  const drawSaves3 = messages.filter((m) => m.type === "saveAnnotations");
  const payload3 = JSON.parse(drawSaves3[2].json);
  assert.deepEqual(
    payload3.strokes[2].points,
    payload2.strokes[1].points,
    "1-Euro Filter with native timestamps must be 100% invariant to batching"
  );

  // Short Chinese dot/tick stroke (~2.5 CSS px) in off mode must commit cleanly instead of vanishing
  sendNative("ackSave", { revision: 3 });
  sendNative("setTool", { cfg: { mode: "draw", inkColor: "red", inkWidth: 2.6, inkSmooth: "off", touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.2, ny: 0.2, ts: 2000, eraserOverride: false });
  sendNative("nativeStylusUp", { nx: 0.202, ny: 0.201, ts: 2012 }); // ~2.56 px dx
  const drawSaves4 = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(drawSaves4.length, 4, "Short 2.5px stroke must commit on pen-up");

  // Round 2 P1-5: 3 CSS px turning strokes under BOTH "light" and "strong" smoothing MUST NOT be swallowed!
  for (const [idx, mode] of ["light", "strong"].entries()) {
    const rev = 4 + idx;
    sendNative("ackSave", { revision: rev });
    sendNative("setTool", { cfg: { mode: "draw", inkColor: "blue", inkWidth: 2.6, inkSmooth: mode, touchMarkup: false } });
    // Start at (256, 160), move 3 CSS px right to (259, 160), return to (256.2, 160.1) and lift
    sendNative("nativeStylusDown", { nx: 256 / 1280, ny: 160 / 800, ts: 2500 + idx * 100, eraserOverride: false });
    sendNative("nativeStylusMoveBatch", {
      points: [257.5 / 1280, 160 / 800, 259 / 1280, 160 / 800, 257.5 / 1280, 160.1 / 800],
      times: [2508 + idx * 100, 2516 + idx * 100, 2524 + idx * 100]
    });
    sendNative("nativeStylusUp", { nx: 256.2 / 1280, ny: 160.1 / 800, ts: 2532 + idx * 100 });
    const savesNow = messages.filter((m) => m.type === "saveAnnotations");
    assert.equal(savesNow.length, 5 + idx, `3 CSS px turning stroke under ${mode} mode must commit`);
    const latestStroke = JSON.parse(savesNow[savesNow.length - 1].json).strokes.at(-1);
    assert.ok(latestStroke.points.length >= 3, `3px turning stroke (${mode}) must retain turning apex + release`);
    const maxPxX = Math.max(...latestStroke.points.map((p) => p[0] * 900));
    assert.ok(maxPxX >= 257.2, `3px turning stroke (${mode}) must preserve rightward excursion (got ${maxPxX})`);
    const endPxX = latestStroke.points.at(-1)[0] * 900;
    assert.ok(Math.abs(endPxX - 256.2) < 0.2, `3px turning stroke (${mode}) must preserve exact release X`);
  }

  // Round 2/3 P1-5: Ultra-long stroke (> 4,000 samples) MUST preserve exact 90-degree tail corner
  // vertex (no chord cut on 550-pt persistence!) AND exact sub-0.5px pen-up release coordinate!
  sendNative("ackSave", { revision: 6 });
  sendNative("setTool", { cfg: { mode: "draw", inkColor: "red", inkWidth: 2.6, inkSmooth: "off", touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 50 / 1280, ny: 100 / 800, ts: 4000, eraserOverride: false });
  const longPts = [];
  const longTimes = [];
  // Draw 4,100 dense 2.5px-spaced boustrophedon samples so pxPts genuinely crosses the 4,000-pt compaction cap
  for (let k = 1; k <= 4100; k++) {
    const row = Math.floor(k / 200);
    const col = k % 200;
    const x = 50 + ((row % 2 === 0 ? col : 199 - col) * 2.5);
    const y = 100 + row * 4;
    longPts.push(x / 1280, y / 800);
    longTimes.push(4000 + k);
  }
  // Then draw a crisp 90-degree tail corner: horizontal to (700, 100), right-angle turn down to (700, 240), lift at (700.3, 240.2)
  longPts.push(700 / 1280, 100 / 800);
  longTimes.push(8105);
  longPts.push(700 / 1280, 240 / 800);
  longTimes.push(8110);
  sendNative("nativeStylusMoveBatch", { points: longPts, times: longTimes });
  sendNative("nativeStylusUp", { nx: 700.3 / 1280, ny: 240.2 / 800, ts: 8115 });
  const savesAfterLong = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(savesAfterLong.length, 7, "Ultra-long >4000pt stroke must commit cleanly");
  const longStroke = JSON.parse(savesAfterLong.at(-1).json).strokes.at(-1);
  assert.ok(longStroke.points.length <= 550, "Persisted stroke must still honor 550-pt budget");
  const longEnd = longStroke.points.at(-1);
  assert.ok(Math.abs(longEnd[0] * 900 - 700.3) < 0.2, "Exact sub-0.5px release X after >4000 pts must be preserved");
  assert.ok(Math.abs(longEnd[1] - 240.2) < 0.2, "Exact sub-0.5px release Y after >4000 pts must be preserved");
  const hasExactRightAngleVertex = longStroke.points.some(
    (p) => Math.abs(p[0] * 900 - 700) < 0.5 && Math.abs(p[1] - 100) < 0.5
  );
  assert.ok(hasExactRightAngleVertex, "Exact 90-degree tail corner vertex (700, 100) must survive 550-pt persistence without chord cut");

  // Round 2 P1: Canceled eraser gesture must NOT mutate live state before release
  sendNative("ackSave", { revision: 7 });
  sendNative("setTool", { cfg: { mode: "eraser", touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.25, ny: 0.31, ts: 9000, eraserOverride: false });
  sendNative("nativeStylusCancel");
  assert.equal(
    messages.filter((m) => m.type === "saveAnnotations").length,
    7,
    "Canceled eraser gesture must never trigger save or mutate state"
  );

  // v0.3.0 Unified 2-way toggle: markupFade=true makes BOTH pencil & highlighter fade without persisting
  sendNative("setTool", { cfg: { mode: "draw", inkColor: "green", inkWidth: 2.6, inkSmooth: "light", markupFade: true, touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.2, ny: 0.4, ts: 10000, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [0.25, 0.41, 0.32, 0.43], times: [10008, 10016] });
  sendNative("nativeStylusUp", { nx: 0.38, ny: 0.44, ts: 10024 });
  assert.equal(
    messages.filter((m) => m.type === "saveAnnotations").length,
    7,
    "Pencil stroke with markupFade=true must fade out and NOT persist to disk"
  );

  // Flipping back to markupFade=false (default keep) resumes persistent strokes
  sendNative("setTool", { cfg: { mode: "draw", inkColor: "green", inkWidth: 2.6, inkSmooth: "light", markupFade: false, touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.2, ny: 0.5, ts: 11000, eraserOverride: false });
  sendNative("nativeStylusUp", { nx: 0.35, ny: 0.52, ts: 11020 });
  assert.equal(
    messages.filter((m) => m.type === "saveAnnotations").length,
    8,
    "Pencil stroke with markupFade=false must persist cleanly"
  );

  // v0.3.0 Image capture bridge helpers: instant scroll, progress protection, and unit selection
  sendNative("prepareCapture", { reqId: "cap-1", hideStickyChrome: true });
  const capRes = messages.find((m) => m.type === "actionResult" && m.reqId === "cap-1");
  assert.ok(capRes && capRes.ok === true && capRes.viewportWidth === 1280 && capRes.viewportHeight === 800, "prepareCapture must return ok and viewport metrics");
  assert.ok(sandbox.document.documentElement.classList.contains("zz-capture-active"), "prepareCapture must enforce instant scroll-behavior");
  sendNative("scrollToForCapture", { reqId: "cap-s1", y: 420 });
  const scRes = messages.find((m) => m.type === "actionResult" && m.reqId === "cap-s1");
  assert.ok(scRes && scRes.ok === true && scRes.scrollY === 420, "scrollToForCapture must report exact updated scrollY with ok=true");
  sendNative("restoreCapture", { reqId: "cap-2", scrollY: 0 });
  const restRes = messages.find((m) => m.type === "actionResult" && m.reqId === "cap-2");
  assert.ok(restRes && restRes.ok === true && sandbox.scrollY === 0, "restoreCapture must acknowledge and restore scrollY");
  assert.ok(!sandbox.document.documentElement.classList.contains("zz-capture-active"), "restoreCapture must remove zz-capture-active");

  // v0.3.0 R1 P1-6: Fade-state notifications, fade-only undo, and eraser priority over overlapping saved stroke
  sendNative("ackSave", { revision: 8 });
  const preFadeUndoSaves = messages.filter((m) => m.type === "saveAnnotations").length;
  sendNative("setTool", { cfg: { mode: "draw", inkColor: "red", inkWidth: 2.6, inkSmooth: "light", markupFade: true, touchMarkup: false } });
  // Draw a short turning fade stroke (100 -> 103 -> 100) right on top of the saved stroke at (0.2..0.35, 0.5)
  sendNative("nativeStylusDown", { nx: 100 / 1280, ny: 400 / 800, ts: 12000, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [103 / 1280, 400 / 800], times: [12008] });
  sendNative("nativeStylusUp", { nx: 100 / 1280, ny: 400 / 800, ts: 12016 });
  assert.ok(messages.some((m) => m.type === "fadeState" && m.active === true), "Drawing a fade stroke must notify fadeState active=true");
  // undoLastFadeTrail pops the fade stroke WITHOUT deleting any saved stroke!
  sendNative("undoLastFadeTrail");
  assert.equal(messages.filter((m) => m.type === "saveAnnotations").length, preFadeUndoSaves, "undoLastFadeTrail must never modify saved persistent strokes");

  // Draw another fade stroke overlapping saved stroke at y=0.50 (400px), then swipe eraser over it:
  // Eraser must remove the fade trail on top and lock fadeOnly so the saved stroke underneath survives!
  sendNative("nativeStylusDown", { nx: 0.2, ny: 0.5, ts: 13000, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [0.35, 0.52], times: [13010] });
  sendNative("nativeStylusUp", { nx: 0.35, ny: 0.52, ts: 13020 });
  sendNative("setTool", { cfg: { mode: "eraser", markupFade: true, touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.25, ny: 0.51, ts: 13100, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [0.28, 0.51], times: [13110] });
  sendNative("nativeStylusUp", { nx: 0.30, ny: 0.51, ts: 13120 });
  assert.equal(
    messages.filter((m) => m.type === "saveAnnotations").length,
    preFadeUndoSaves,
    "Erasing a fade stroke overlapping a persistent stroke must NOT delete the saved stroke underneath"
  );

  // Also test continuous eraser swipe starting on saved stroke and moving onto a fade stroke:
  // must NEVER erase both in one gesture (in fade mode with active fade strokes, stays fade-only)!
  sendNative("setTool", { cfg: { mode: "draw", inkColor: "red", inkWidth: 2.6, inkSmooth: "light", markupFade: true, touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.45, ny: 0.5, ts: 13200, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [0.55, 0.5], times: [13210] });
  sendNative("nativeStylusUp", { nx: 0.55, ny: 0.5, ts: 13220 });
  sendNative("setTool", { cfg: { mode: "eraser", markupFade: true, touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.25, ny: 0.51, ts: 13300, eraserOverride: false }); // touches saved stroke first
  sendNative("nativeStylusMoveBatch", { points: [0.50, 0.50], times: [13310] }); // moves onto fade stroke
  sendNative("nativeStylusUp", { nx: 0.52, ny: 0.50, ts: 13320 });
  assert.equal(
    messages.filter((m) => m.type === "saveAnnotations").length,
    preFadeUndoSaves,
    "Continuous eraser swipe in fade mode crossing saved -> fade stroke must NEVER delete saved marks"
  );

  // v0.3.0 R1 P1-9 & R2: OCC conflict during exit flush must rebase committedRevision & LWW-merge newer disk notes
  // on matching highlight IDs so retry succeeds without overwriting newer disk edits, and late rejection preserves draft!
  sendNative("setTool", { cfg: { mode: "draw", inkColor: "blue", inkWidth: 2.6, inkSmooth: "off", markupFade: false, touchMarkup: false } });
  sendNative("nativeStylusDown", { nx: 0.1, ny: 0.2, ts: 14000, eraserOverride: false });
  sendNative("nativeStylusUp", { nx: 0.25, ny: 0.2, ts: 14020 });
  // Save #9 is in flight with baseRevision=8; simulate user clicking Back (flushAndFreeze) then disk conflict rev=11!
  sendNative("flushAndFreeze");
  const diskConflictJson = JSON.stringify({
    version: 1,
    revision: 11,
    bookId: "bk-test",
    updatedAt: 14500,
    highlights: [{ id: "hl_from_disk", unitId: "u1", exact: "Disk", prefix: "", suffix: "", startOffset: 0, endOffset: 4, style: "highlight", color: "yellow", note: "old disk note", createdAt: 14400, updatedAt: 14400 }],
    strokes: []
  });
  sendNative("onSaveRejected", { json: diskConflictJson, diskRevision: 11 });
  assert.ok(messages.some((m) => m.type === "flushFailed"), "Exit conflict must emit flushFailed");
  // Retry flushAndFreeze -> MUST submit with rebased baseRevision=11 AND preserve BOTH disk highlight and local stroke!
  const beforeRetrySaves = messages.filter((m) => m.type === "saveAnnotations").length;
  sendNative("flushAndFreeze");
  const retrySaves = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(retrySaves.length, beforeRetrySaves + 1, "Retry after OCC rebase must dispatch save");
  const retryMsg = retrySaves.at(-1);
  assert.equal(retryMsg.baseRevision, 11, "Retry save must use rebased disk revision 11 instead of stale revision 8");
  const retryParsed = JSON.parse(retryMsg.json);
  assert.ok(retryParsed.highlights.some((h) => h.id === "hl_from_disk"), "Retry payload must merge newer disk highlights");
  assert.ok(retryParsed.strokes.length >= 1, "Retry payload must preserve local unsaved strokes");
  // Simulate native 3.5s timeout calling unfreezeExit(), followed by a LATE onSaveRejected(diskRev=12) with a NEWER note on the SAME hl_from_disk ID!
  sendNative("unfreezeExit");
  sendNative("onSaveRejected", {
    json: JSON.stringify({
      version: 1,
      revision: 12,
      bookId: "bk-test",
      updatedAt: 15000,
      highlights: [{ id: "hl_from_disk", unitId: "u1", exact: "Disk", prefix: "", suffix: "", startOffset: 0, endOffset: 4, style: "highlight", color: "yellow", note: "NEWER DISK NOTE", createdAt: 14400, updatedAt: 15000 }],
      strokes: []
    }),
    diskRevision: 12
  });
  // Next flushAndFreeze must STILL treat local edits as dirty, rebase to 12, AND preserve "NEWER DISK NOTE" (no LWW clobber!)
  const beforeLateRetry = messages.filter((m) => m.type === "saveAnnotations").length;
  sendNative("flushAndFreeze");
  const afterLateRetry = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(afterLateRetry.length, beforeLateRetry + 1, "Late rejection after timeout must keep local draft dirty for next exit");
  assert.equal(afterLateRetry.at(-1).baseRevision, 12, "Late rejection must still rebase revision to 12");
  const lateParsed = JSON.parse(afterLateRetry.at(-1).json);
  const mergedHl = lateParsed.highlights.find((h) => h.id === "hl_from_disk");
  assert.equal(mergedHl && mergedHl.note, "NEWER DISK NOTE", "Retry merge must preserve newer disk note on matching highlight ID");
  sendNative("ackSave", { revision: 13 });
}

/* =========================================================================
 * PART 2.5: Chapter-Gap Section Detection & Short-Section Exact Height (R1 P1-2)
 * ========================================================================= */
{
  const { sandbox } = createSandbox({ withNativeChannel: false, headerHeight: 52 });
  const fakeUnits = [
    { getAttribute: () => "u1", getBoundingClientRect: () => ({ top: -1800, bottom: -1200, height: 600 }), querySelector: () => ({ textContent: "Unit 1" }) },
    { getAttribute: () => "u2", getBoundingClientRect: () => ({ top: -900, bottom: -100, height: 800 }), querySelector: () => ({ textContent: "Unit 2" }) },
    { getAttribute: () => "u3", getBoundingClientRect: () => ({ top: 290, bottom: 355, height: 65 }), querySelector: () => ({ textContent: "Unit 3 Short" }) }
  ];
  sandbox.document.querySelectorAll = (sel) => (sel === "article.unit" ? fakeUnits : []);
  sandbox.scrollY = 2000;
  const prep = sandbox.ZhizhiReader.prepareCapture(true);
  assert.equal(prep.activeTitle, "Unit 3 Short", "When probeY=200 lands in chapter gap above Unit 3 (y=290), must select visible Unit 3 instead of Unit 1");
  assert.equal(prep.unitHeight, 65, "Short unit (<100px) must keep exact 65px height without artificial 100px bleed");
  sandbox.ZhizhiReader.restoreCapture(2000);
}

/* =========================================================================
 * PART 3: Non-Channel Unit Harness (Internals & Pointer Capture Safety)
 * ========================================================================= */
{
  const { sandbox, listeners, captured } = createSandbox({ withNativeChannel: false });
  const api = sandbox.ZhizhiReader;
  assert.ok(api, "ZhizhiReader should remain exposed in standalone test/preview mode");

  const {
    resolveOffsetsInUnit,
    simplifyPoints,
    downsampleToMax,
    createOneEuroFilter2D,
    buildPolylinePath,
    buildSmoothPath,
    buildStrokePath,
    finalizeStrokePoints
  } = api._internals;
  const originalText = "第一章讲解了信息系统的基本概念与生命周期，其中迭代模型强调风险驱动。另外生命周期也包含维护阶段。";
  const exactMatch = resolveOffsetsInUnit(
    originalText,
    { startOffset: 6, endOffset: 10, exact: "信息系统", prefix: "第一章讲解了", suffix: "的基本概念" },
    false
  );
  assert.equal(exactMatch.start, 6);
  assert.equal(exactMatch.end, 10);

  const contradicted = resolveOffsetsInUnit(
    "完全无关前缀信息系统完全无关后缀",
    { startOffset: 6, endOffset: 10, exact: "信息系统", prefix: "第一章讲解了", suffix: "的基本概念" },
    false
  );
  assert.equal(contradicted, null, "Contradicted stored offset context must be rejected");

  const revisedText = "【2026修订】" + originalText;
  const fuzzyMatch = resolveOffsetsInUnit(
    revisedText,
    { startOffset: 16, endOffset: 20, exact: "生命周期", prefix: "信息系统的基本概念与", suffix: "，其中迭代模型" },
    false
  );
  assert.ok(fuzzyMatch);
  assert.equal(revisedText.slice(fuzzyMatch.start, fuzzyMatch.end), "生命周期");

  const hugeStroke = [];
  for (let i = 0; i < 1200; i++) hugeStroke.push([i * 0.5, (i % 2) * 20]);
  const capped = downsampleToMax(simplifyPoints(hugeStroke, 1.8), 550);
  assert.ok(capped.length <= 550);
  assert.ok(buildSmoothPath([[10, 20], [30, 40], [50, 20]]).startsWith("M 10.0 20.0 Q 30.0 40.0"));

  // U-03: Verify path builders & 1€ Filter behavior
  const sharpCorner = [[10, 10], [30, 10], [30, 30]];
  assert.equal(buildPolylinePath(sharpCorner), "M 10.0 10.0 L 30.0 10.0 L 30.0 30.0");
  assert.equal(buildStrokePath(sharpCorner, "off"), "M 10.0 10.0 L 30.0 10.0 L 30.0 30.0");
  assert.equal(buildStrokePath(sharpCorner, "light"), "M 10.0 10.0 L 30.0 10.0 L 30.0 30.0");
  assert.ok(buildStrokePath(sharpCorner, "strong").includes(" Q "), "strong mode uses quadratic Bezier");
  assert.ok(buildStrokePath(sharpCorner, undefined).includes(" Q "), "legacy strokes without smooth keep Bezier");

  // Off & light skip destructive RDP simplification on small sharp strokes
  const miniHanzi = [[0, 0], [4, 0], [4, 5], [1, 4], [5, 7]];
  assert.equal(finalizeStrokePoints(miniHanzi, "off").length, miniHanzi.length);
  assert.equal(finalizeStrokePoints(miniHanzi, "light").length, miniHanzi.length);
  assert.ok(finalizeStrokePoints(hugeStroke, "off").length <= 550);

  // 1€ Filter attenuates slow jitter and handles >80ms pause cleanly without NaN
  const f = createOneEuroFilter2D({ minCutoff: 2.5, beta: 0.012, dCutoff: 1.0 });
  const p0 = f.filter(100, 100, 1000);
  assert.equal(p0[0], 100);
  assert.equal(p0[1], 100);
  const p1 = f.filter(102, 98, 1016);
  assert.ok(p1[0] > 100 && p1[0] < 102, "Slow micro-jitter should be attenuated");
  const pAfterPause = f.filter(150, 140, 1300); // > 80ms pause resets derivative
  assert.ok(Number.isFinite(pAfterPause[0]) && Number.isFinite(pAfterPause[1]));

  api.setTool({ mode: "draw", inkColor: "red", inkWidth: 2.6, touchMarkup: true });
  const pDown = listeners["pointerdown"][0];
  const pMove = listeners["pointermove"][0];
  const pUp = listeners["pointerup"][0];
  const pLost = listeners["lostpointercapture"][0];

  const fakeTarget = sandbox.document.body;
  pDown({ pointerId: 9, pointerType: "pen", clientX: 50, clientY: 50, target: fakeTarget, preventDefault: () => {} });
  assert.ok(captured.has(9), "Pointer should be captured on pointerdown");
  pMove({ pointerId: 9, pointerType: "pen", clientX: 90, clientY: 70, preventDefault: () => {} });
  pLost({ pointerId: 9, pointerType: "pen" });
  assert.ok(!captured.has(9), "Pointer capture should be cleared on lostpointercapture");
  assert.equal(api.getState().strokes.length, 0, "lostpointercapture must not commit stroke");

  // DOM path parity: 3 CSS px turning stroke under "strong" smoothing MUST commit cleanly
  api.setTool({ mode: "draw", inkColor: "blue", inkWidth: 2.6, inkSmooth: "strong", touchMarkup: true });
  pDown({ pointerId: 10, pointerType: "pen", clientX: 100, clientY: 100, timeStamp: 1000, target: fakeTarget, preventDefault: () => {} });
  pMove({ pointerId: 10, pointerType: "pen", clientX: 103, clientY: 100, timeStamp: 1012, preventDefault: () => {} });
  pUp({ pointerId: 10, pointerType: "pen", clientX: 100.2, clientY: 100.1, timeStamp: 1024 });
  assert.equal(api.getState().strokes.length, 1, "DOM 3px turning stroke under strong mode must commit");
  const domTurn = api.getState().strokes[0];
  assert.ok(domTurn.points.length >= 3, "DOM 3px turning stroke must keep turning apex + release");
  assert.ok(Math.abs(domTurn.points.at(-1)[0] * 900 - 100.2) < 0.2, "DOM exact release X must be preserved");

  // DOM path parity: >4,000-sample stroke MUST preserve exact 90-degree tail corner vertex (700, 100)
  api.setTool({ mode: "draw", inkColor: "red", inkWidth: 2.6, inkSmooth: "off", touchMarkup: true });
  pDown({ pointerId: 11, pointerType: "pen", clientX: 50, clientY: 100, timeStamp: 2000, target: fakeTarget, preventDefault: () => {} });
  for (let k = 1; k <= 4100; k++) {
    // Move 2.5px per step in boustrophedon rows so pxPts genuinely crosses the 4,000-point compaction threshold
    const row = Math.floor(k / 200);
    const col = k % 200;
    const x = 50 + ((row % 2 === 0 ? col : 199 - col) * 2.5);
    const y = 100 + row * 4;
    pMove({ pointerId: 11, pointerType: "pen", clientX: x, clientY: y, timeStamp: 2000 + k, preventDefault: () => {} });
  }
  pMove({ pointerId: 11, pointerType: "pen", clientX: 700, clientY: 100, timeStamp: 6105, preventDefault: () => {} });
  pMove({ pointerId: 11, pointerType: "pen", clientX: 700, clientY: 260, timeStamp: 6110, preventDefault: () => {} });
  pUp({ pointerId: 11, pointerType: "pen", clientX: 700.2, clientY: 260.3, timeStamp: 6115 });
  assert.equal(api.getState().strokes.length, 2, "DOM >4000pt stroke must commit cleanly");
  const domLong = api.getState().strokes[1];
  assert.ok(domLong.points.length <= 550);
  assert.ok(
    domLong.points.some((p) => Math.abs(p[0] * 900 - 700) < 0.5 && Math.abs(p[1] - 100) < 0.5),
    "DOM >4000pt stroke must retain exact 90-degree tail corner vertex (700, 100)"
  );
  assert.ok(Math.abs(domLong.points.at(-1)[0] * 900 - 700.2) < 0.2, "DOM exact sub-0.5px release X preserved");
}

/* =========================================================================
 * PART 4: v0.4.0 Highlighter 4-Mode Matrix, Cover/Chapter Fix, Lift Guard & Theme Swap
 * ========================================================================= */
{
  const { sandbox, messages, sendNative } = createSandbox({ withNativeChannel: true, headerHeight: 52 });

  // Build lightweight DOM fixture with cover, chapter header, unit, and mark.k inside unit
  function makeTextNode(str, parent) {
    const node = {
      nodeType: 3,
      nodeValue: str,
      parentNode: parent,
      parentElement: parent,
      splitText(offset) {
        const right = makeTextNode(this.nodeValue.slice(offset), this.parentNode);
        this.nodeValue = this.nodeValue.slice(0, offset);
        const idx = this.parentNode.children.indexOf(this);
        this.parentNode.children.splice(idx + 1, 0, right);
        return right;
      }
    };
    return node;
  }

  function makeEl(tag, { id = "", cls = "", attrs = {}, parent = null } = {}) {
    const attrMap = { ...attrs };
    if (id) attrMap.id = id;
    const clsSet = new Set(cls ? cls.split(/\s+/).filter(Boolean) : []);
    const el = {
      nodeType: 1,
      tagName: tag.toUpperCase(),
      id,
      className: cls,
      parentNode: parent,
      parentElement: parent,
      children: [],
      childNodes: [],
      style: {},
      clientWidth: 900,
      clicked: 0,
      click() { this.clicked++; },
      focus() {},
      classList: {
        add: (...c) => c.forEach((x) => clsSet.add(x)),
        remove: (...c) => c.forEach((x) => clsSet.delete(x)),
        contains: (c) => clsSet.has(c)
      },
      getAttribute: (k) => (k in attrMap ? attrMap[k] : null),
      setAttribute: (k, v) => { attrMap[k] = String(v); },
      matches(sel) {
        return sel.split(",").map((s) => s.trim()).some((part) => {
          if (part === "article.unit") return this.tagName === "ARTICLE" && clsSet.has("unit");
          if (part === "header.cover") return this.tagName === "HEADER" && clsSet.has("cover");
          if (part === "header.ch-head") return this.tagName === "HEADER" && clsSet.has("ch-head");
          if (part === "footer.foot") return this.tagName === "FOOTER" && clsSet.has("foot");
          if (part === "mark.k") return this.tagName === "MARK" && clsSet.has("k");
          if (part === ".term") return clsSet.has("term");
          if (part === "span.zz-hl") return this.tagName === "SPAN" && clsSet.has("zz-hl");
          return false;
        });
      },
      closest(sel) {
        let cur = this;
        while (cur) {
          if (cur.matches && cur.matches(sel)) return cur;
          cur = cur.parentElement;
        }
        return null;
      },
      contains(node) {
        let cur = node;
        while (cur) {
          if (cur === this) return true;
          cur = cur.parentNode || cur.parentElement;
        }
        return false;
      },
      querySelector: () => null,
      appendChild(ch) {
        ch.parentNode = this;
        ch.parentElement = this;
        this.children.push(ch);
        this.childNodes = this.children;
        return ch;
      },
      insertBefore(ch, ref) {
        ch.parentNode = this;
        ch.parentElement = this;
        const idx = this.children.indexOf(ref);
        if (idx >= 0) this.children.splice(idx, 0, ch);
        else this.children.push(ch);
        this.childNodes = this.children;
        return ch;
      },
      removeChild(ch) {
        const idx = this.children.indexOf(ch);
        if (idx >= 0) this.children.splice(idx, 1);
        ch.parentNode = null;
        ch.parentElement = null;
        this.childNodes = this.children;
      },
      normalize() {},
      getBoundingClientRect: () => ({ left: 0, top: 0, width: 900, height: 300 })
    };
    return el;
  }

  const mainEl = makeEl("main", { cls: "main", parent: sandbox.document.body });
  const coverEl = makeEl("header", { id: "cover", cls: "cover", parent: mainEl });
  const coverText = makeTextNode("这是一句话主线核心内容，用来测试封面荧光笔留痕。", coverEl);
  coverEl.appendChild(coverText);
  mainEl.appendChild(coverEl);

  const chHeadEl = makeEl("header", { id: "mod-m1", cls: "ch-head", parent: mainEl });
  const chHeadText = makeTextNode("第一章系统思想与工程框架导语。", chHeadEl);
  chHeadEl.appendChild(chHeadText);
  mainEl.appendChild(chHeadEl);

  const unitEl = makeEl("article", { id: "u-u1", cls: "unit", attrs: { "data-uid": "u1" }, parent: mainEl });
  const markEl = makeEl("mark", { cls: "k", parent: unitEl });
  const markText = makeTextNode("必背重点结论文本", markEl);
  markEl.appendChild(markText);
  unitEl.appendChild(markEl);
  mainEl.appendChild(unitEl);

  // Wire Range + TreeWalker + caretRangeFromPoint onto sandbox
  function makeRange() {
    return {
      startContainer: null,
      startOffset: 0,
      endContainer: null,
      endOffset: 0,
      get collapsed() {
        return this.startContainer === this.endContainer && this.startOffset === this.endOffset;
      },
      get commonAncestorContainer() { return this.startContainer; },
      setStart(n, o) { this.startContainer = n; this.startOffset = o; },
      setEnd(n, o) { this.endContainer = n; this.endOffset = o; },
      collapse() { this.endContainer = this.startContainer; this.endOffset = this.startOffset; },
      selectNodeContents(n) {
        this.startContainer = n; this.startOffset = 0;
        this.endContainer = n; this.endOffset = (n.nodeValue || "").length;
      },
      compareBoundaryPoints(how, other) {
        // Simple same-text-node or different-node comparator
        const aNode = how === 1 ? this.endContainer : this.startContainer;
        const aOff = how === 1 ? this.endOffset : this.startOffset;
        const bNode = how === 3 ? other.endContainer : other.startContainer;
        const bOff = how === 3 ? other.endOffset : other.startOffset;
        if (aNode === bNode) return aOff - bOff;
        // Different containers: treat as non-overlapping unless identical node
        return how === 1 ? -1 : 1;
      },
      toString() {
        if (this.startContainer && this.startContainer === this.endContainer && this.startContainer.nodeValue) {
          return this.startContainer.nodeValue.slice(this.startOffset, this.endOffset);
        }
        return "";
      },
      getClientRects() {
        return this.collapsed ? [] : [{ left: 40, top: 100, width: 140, height: 22 }];
      }
    };
  }

  sandbox.document.createRange = makeRange;
  sandbox.document.createTreeWalker = (root) => {
    const texts = [];
    function walk(node) {
      if (!node) return;
      if (node.nodeType === 3) { texts.push(node); return; }
      for (const ch of (node.children || [])) walk(ch);
    }
    walk(root);
    let idx = 0;
    return { nextNode: () => (idx < texts.length ? texts[idx++] : null) };
  };
  sandbox.document.querySelector = (sel) => {
    if (sel === "main.main") return mainEl;
    if (sel === "header.cover") return coverEl;
    if (sel === "footer.foot") return null;
    if (sel === "header.top") return null;
    return null;
  };
  sandbox.document.querySelectorAll = (sel) => {
    if (sel === "article.unit") return [unitEl];
    if (sel === "header.ch-head") return [chHeadEl];
    if (sel === "span.zz-hl") return [];
    if (sel === "svg.zz-ink-layer") return [];
    return [];
  };
  const headEl = makeEl("head", { parent: sandbox.document.documentElement });
  sandbox.document.head = headEl;
  const origGetById = sandbox.document.getElementById;
  sandbox.document.getElementById = (id) => {
    if (id === "zz-theme-override") return headEl.children.find((c) => c.id === "zz-theme-override") || null;
    return origGetById(id);
  };
  const origCreateEl = sandbox.document.createElement;
  sandbox.document.createElement = (tag) => {
    if (String(tag).toLowerCase() === "link") return makeEl("link");
    const el = origCreateEl(tag);
    el.appendChild = () => {};
    el.removeChild = () => {};
    el.setAttribute = () => {};
    return el;
  };
  sandbox.document.body.contains = (n) => mainEl.contains(n) || n === sandbox.document.body;
  let resizeDispatched = 0;
  sandbox.Event = function (name) { this.type = name; };
  sandbox.dispatchEvent = (ev) => { if (ev && ev.type === "resize") resizeDispatched++; };

  sendNative("loadStateJson", {
    json: JSON.stringify({ version: 1, revision: 0, bookId: "test-book", highlights: [], strokes: [] })
  });

  // 4.1: Cover text highlight + lift-point drift/snap-back guard MUST persist!
  let activeCaretNode = coverText;
  let activeTargetEl = coverEl;
  sandbox.document.elementFromPoint = () => activeTargetEl;
  sandbox.document.caretRangeFromPoint = (x, _y) => {
    const r = makeRange();
    // Simulate stylus lift drifting into blank margin at x > 500 -> snaps back to offset 2 (collapsed!)
    if (x > 500) { r.setStart(activeCaretNode, 2); r.setEnd(activeCaretNode, 2); return r; }
    const off = Math.max(0, Math.min(activeCaretNode.nodeValue.length, Math.floor(x / 20)));
    r.setStart(activeCaretNode, off);
    r.setEnd(activeCaretNode, off);
    return r;
  };

  sendNative("setTool", { cfg: { mode: "highlight", hlColor: "yellow", hlStyle: "highlight", hlKeepInput: "text", markupFade: false } });
  sendNative("nativeStylusDown", { nx: 40 / 1280, ny: 120 / 800, ts: 1000, eraserOverride: false }); // offset 2
  sendNative("nativeStylusMoveBatch", { points: [160 / 1280, 120 / 800], times: [1010] }); // offset 8 (valid preview!)
  sendNative("nativeStylusUp", { nx: 600 / 1280, ny: 120 / 800, ts: 1020 }); // lift drifts -> snaps to offset 2!

  const savesCover = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(savesCover.length, 1, "Cover text highlight MUST persist even when stylus lift drifts/snaps back");
  const coverHl = JSON.parse(savesCover[0].json).highlights[0];
  assert.equal(coverHl.unitId, "__cover__");
  assert.equal(coverHl.exact, "一句话主线核");

  // 4.2: Chapter header (header.ch-head) highlight MUST persist!
  sendNative("ackSave", { revision: 1 });
  activeCaretNode = chHeadText;
  activeTargetEl = chHeadEl;
  sendNative("nativeStylusDown", { nx: 0, ny: 200 / 800, ts: 2000, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [120 / 1280, 200 / 800], times: [2010] });
  sendNative("nativeStylusUp", { nx: 120 / 1280, ny: 200 / 800, ts: 2020 });
  const savesCh = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(savesCh.length, 2, "Chapter header highlight MUST persist");
  assert.equal(JSON.parse(savesCh[1].json).highlights[1].unitId, "__ch_mod-m1");

  // 4.3: Normal mode allows starting highlight directly on mark.k; recite mode turns it into tap-only!
  sendNative("ackSave", { revision: 2 });
  activeCaretNode = markText;
  activeTargetEl = markEl;
  sendNative("nativeStylusDown", { nx: 0, ny: 300 / 800, ts: 3000, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [100 / 1280, 300 / 800], times: [3010] });
  sendNative("nativeStylusUp", { nx: 100 / 1280, ny: 300 / 800, ts: 3020 });
  assert.equal(messages.filter((m) => m.type === "saveAnnotations").length, 3, "Normal mode must allow highlighting directly from mark.k");
  assert.equal(markEl.clicked, 0);

  // Turn on recite mode -> pen tap on mark.k clicks it instead of highlighting!
  sendNative("ackSave", { revision: 3 });
  sandbox.document.body.classList.add("recite");
  sendNative("nativeStylusDown", { nx: 20 / 1280, ny: 300 / 800, ts: 3500, eraserOverride: false });
  sendNative("nativeStylusUp", { nx: 22 / 1280, ny: 300 / 800, ts: 3510 });
  assert.equal(markEl.clicked, 1, "Recite mode must allow tapping mark.k to reveal");
  assert.equal(messages.filter((m) => m.type === "saveAnnotations").length, 3, "Recite tap on mark.k must not create highlight");
  sandbox.document.body.classList.remove("recite");

  // 4.4: Fade × Text mode (hlFadeInput="text", markupFade=true) creates ephemeral fade rects with ZERO disk writes!
  const fadeMsgsBefore = messages.filter((m) => m.type === "fadeState").length;
  sendNative("setTool", { cfg: { mode: "highlight", hlColor: "green", hlFadeInput: "text", markupFade: true } });
  sendNative("nativeStylusDown", { nx: 0, ny: 300 / 800, ts: 4000, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [100 / 1280, 300 / 800], times: [4010] });
  sendNative("nativeStylusUp", { nx: 100 / 1280, ny: 300 / 800, ts: 4020 });
  assert.equal(messages.filter((m) => m.type === "saveAnnotations").length, 3, "Fade text highlight must NOT persist to disk");
  const fadeMsgsAfter = messages.filter((m) => m.type === "fadeState");
  assert.ok(fadeMsgsAfter.length > fadeMsgsBefore && fadeMsgsAfter.at(-1).active === true, "Fade text highlight must activate fadeState");
  sendNative("undoLastFadeTrail");
  assert.equal(messages.filter((m) => m.type === "fadeState").at(-1).active, false, "undoLastFadeTrail must remove fade text highlight");

  // 4.5: Keep × Freehand mode (hlKeepInput="free", markupFade=false) persists a kind="hl" vector stroke!
  sendNative("setTool", { cfg: { mode: "highlight", hlColor: "pink", hlKeepInput: "free", markupFade: false } });
  sendNative("nativeStylusDown", { nx: 80 / 1280, ny: 300 / 800, ts: 5000, eraserOverride: false });
  sendNative("nativeStylusMoveBatch", { points: [180 / 1280, 305 / 800], times: [5012] });
  sendNative("nativeStylusUp", { nx: 260 / 1280, ny: 305 / 800, ts: 5024 });
  const savesFreeHl = messages.filter((m) => m.type === "saveAnnotations");
  assert.equal(savesFreeHl.length, 4, "Freehand persistent highlighter must commit to disk");
  const hlStroke = JSON.parse(savesFreeHl[3].json).strokes[0];
  assert.equal(hlStroke.kind, "hl", "Persisted freehand highlighter stroke must record kind='hl'");
  assert.equal(hlStroke.color, "pink");
  assert.equal(hlStroke.width, 20);
  assert.equal(hlStroke.smooth, "strong");

  // 4.6: Live theme override stylesheet swap & external URL rejection
  sendNative("setThemeOverrideUrl", { url: "https://evil.example/bad.css" });
  assert.equal(sandbox.document.getElementById("zz-theme-override"), null, "External theme URL must be rejected");
  sendNative("setThemeOverrideUrl", { url: "https://b-test-book.zhizhi.invalid/reader/theme/sketch-board/2.css" });
  const linkEl = sandbox.document.getElementById("zz-theme-override");
  assert.ok(linkEl && linkEl.getAttribute("href").includes("/reader/theme/sketch-board/2.css"), "Same-origin theme override link must be inserted");
  sendNative("setThemeOverrideUrl", { url: "" });
  assert.equal(sandbox.document.getElementById("zz-theme-override"), null, "Empty theme URL must remove override link cleanly");
  assert.ok(resizeDispatched >= 1, "Theme reset must trigger resize relayout for straight-arrow diagrams");
}

/* =========================================================================
 * 5. v0.5.0 U-12 Fused Single-Bar Shell, Floating TOC Overlay & UI Bridge
 * ========================================================================= */
{
  const messages = [];
  const docListeners = {};
  const htmlClasses = new Set();
  const bodyClasses = new Set();
  const rootStyleMap = new Map();
  let coverScrolled = false;
  let fsStep = 0;

  const channelObj = {
    postMessage: (raw) => messages.push(JSON.parse(raw)),
    onmessage: null
  };

  function makeClassList(set) {
    return {
      add: (...c) => c.forEach((x) => set.add(x)),
      remove: (...c) => c.forEach((x) => set.delete(x)),
      toggle: (c, f) => {
        const next = typeof f === "boolean" ? f : !set.has(c);
        if (next) set.add(c);
        else set.delete(c);
        return next;
      },
      contains: (c) => set.has(c)
    };
  }

  function makeButton(id, onClick) {
    const attrs = { "aria-pressed": "false", "aria-expanded": "false" };
    return {
      id,
      getAttribute: (k) => (k in attrs ? attrs[k] : null),
      setAttribute: (k, v) => { attrs[k] = String(v); },
      click: () => onClick(attrs)
    };
  }

  const progPop = {
    id: "prog-pop",
    hidden: true,
    listeners: {},
    addEventListener(ev, fn) { (this.listeners[ev] = this.listeners[ev] || []).push(fn); }
  };

  const backdropListeners = {};
  const backdropEl = {
    id: "backdrop",
    addEventListener(ev, fn) { (backdropListeners[ev] = backdropListeners[ev] || []).push(fn); }
  };

  const sbListeners = {};
  const sbEl = {
    addEventListener(ev, fn) { (sbListeners[ev] = sbListeners[ev] || []).push(fn); }
  };

  const vocabTotalEl = { id: "vocab-total", textContent: "7" };

  const btnProg = makeButton("btn-prog", (attrs) => {
    progPop.hidden = !progPop.hidden;
    attrs["aria-expanded"] = String(!progPop.hidden);
  });
  const btnRecite = makeButton("btn-recite", (attrs) => {
    const on = !bodyClasses.has("recite");
    if (on) bodyClasses.add("recite");
    else bodyClasses.delete("recite");
    attrs["aria-pressed"] = String(on);
  });
  const btnEn = makeButton("btn-en", (attrs) => {
    const on = !bodyClasses.has("exam-en");
    if (on) bodyClasses.add("exam-en");
    else bodyClasses.delete("exam-en");
    attrs["aria-pressed"] = String(on);
  });
  const btnVocab = makeButton("btn-vocab-only", (attrs) => {
    const on = !bodyClasses.has("vocab-only");
    if (on) bodyClasses.add("vocab-only");
    else bodyClasses.delete("vocab-only");
    attrs["aria-pressed"] = String(on);
  });
  const btnFsUp = makeButton("btn-fs-up", () => {
    fsStep = Math.min(4, fsStep + 1);
    rootStyleMap.set("--fs-step", String(fsStep));
  });
  const btnFsDown = makeButton("btn-fs-down", () => {
    fsStep = Math.max(-2, fsStep - 1);
    rootStyleMap.set("--fs-step", String(fsStep));
  });
  const hbDataEl = {
    id: "hb-data",
    textContent: JSON.stringify({ id: "u12-demo", units: [{ id: "u1" }, { id: "u2" }] })
  };
  const coverEl = {
    id: "cover",
    scrollIntoView: () => { coverScrolled = true; }
  };
  const headerEl = {
    getBoundingClientRect: () => ({ top: 0, bottom: 52, height: 52, width: 1280 }),
    querySelector: (sel) => (sel === "#btn-recite" ? btnRecite : sel === "#btn-prog" ? btnProg : null)
  };

  const byId = {
    "hb-data": hbDataEl,
    "btn-prog": btnProg,
    "prog-pop": progPop,
    "btn-recite": btnRecite,
    "btn-en": btnEn,
    "btn-vocab-only": btnVocab,
    "vocab-total": vocabTotalEl,
    "btn-fs-up": btnFsUp,
    "btn-fs-down": btnFsDown,
    backdrop: backdropEl,
    cover: coverEl
  };

  const sandbox = {
    window: null,
    console,
    Date,
    Math,
    JSON,
    Number,
    String,
    Array,
    Object,
    Uint8Array,
    WeakSet,
    isFinite,
    parseInt,
    parseFloat,
    setTimeout: () => 1,
    clearTimeout: () => {},
    setInterval: () => 1,
    CSS: { escape: (s) => String(s).replace(/"/g, '\\"') },
    Node: { DOCUMENT_POSITION_FOLLOWING: 4 },
    NodeFilter: { SHOW_TEXT: 4, FILTER_ACCEPT: 1, FILTER_REJECT: 2 },
    Range: { START_TO_END: 1, END_TO_START: 3, START_TO_START: 0 },
    localStorage: { getItem: () => null, setItem: () => {} },
    __ZZ_SESSION_TOKEN__: "tok-u12-123",
    __ZZ_BOOK_ID__: "u12-demo",
    ZhizhiChannel: channelObj,
    document: {
      readyState: "complete",
      visibilityState: "visible",
      documentElement: {
        scrollHeight: 2000,
        classList: makeClassList(htmlClasses),
        style: {
          setProperty: (k, v) => rootStyleMap.set(k, String(v)),
          getPropertyValue: (k) => rootStyleMap.get(k) || ""
        },
        getAttribute: () => "light",
        setAttribute: () => {}
      },
      body: {
        clientWidth: 1280,
        children: [],
        classList: makeClassList(bodyClasses),
        contains: () => true,
        querySelector: () => null,
        appendChild: () => {}
      },
      getElementById: (id) => byId[id] || null,
      querySelector: (sel) => {
        if (sel === "header.top") return headerEl;
        if (sel === ".sb" || sel === "aside.sb") return sbEl;
        if (sel === ".backdrop") return backdropEl;
        if (sel === "header.cover") return coverEl;
        return null;
      },
      querySelectorAll: () => [],
      createTreeWalker: () => ({ nextNode: () => null }),
      addEventListener: (ev, fn) => { (docListeners[ev] = docListeners[ev] || []).push(fn); }
    },
    innerHeight: 800,
    innerWidth: 1280,
    scrollX: 0,
    scrollY: 0,
    devicePixelRatio: 2,
    requestAnimationFrame: () => 1,
    scrollTo: () => {},
    addEventListener: () => {}
  };
  sandbox.window = sandbox;
  vm.createContext(sandbox);
  vm.runInContext(code, sandbox);

  const sendNative = (cmd, payload = {}) => {
    channelObj.onmessage({
      data: JSON.stringify({ token: "tok-u12-123", cmd, ...payload })
    });
  };

  // 5.1: Fused bar activates on study handbook & forces topGuardCssPx = 0
  assert.ok(htmlClasses.has("zz-fused-bar"), "Handbook header must activate html.zz-fused-bar");
  const lm = messages.find((m) => m.type === "layoutMetrics");
  assert.equal(lm.topGuardCssPx, 0, "Fused bar must report topGuardCssPx=0 so stylus draws up to top edge");
  const ui0 = messages.find((m) => m.type === "pageUiState");
  assert.ok(ui0 && ui0.fusedBar && ui0.hasToc && ui0.hasProgPop && ui0.hasRecite && ui0.hasExamEn && ui0.hasVocab && ui0.hasFontSize);
  assert.equal(ui0.vocabCount, 7);
  assert.equal(ui0.fontStep, 0);

  // 5.2: Floating TOC toggle + backdrop dismiss + link click dismiss + overlayState sync
  sendNative("toggleToc");
  assert.ok(htmlClasses.has("zz-toc-open"), "toggleToc must open floating TOC drawer");
  assert.equal(messages.filter((m) => m.type === "overlayState").at(-1).tocOpen, true);

  // Opening progress popover must close TOC and clamp CSS right anchor
  sendNative("toggleProgPop", { rightCssPx: 9999 });
  assert.equal(htmlClasses.has("zz-toc-open"), false, "Opening progress popover must close TOC");
  assert.equal(progPop.hidden, false, "toggleProgPop must open #prog-pop");
  const clampedRight = parseInt(rootStyleMap.get("--zz-prog-pop-right") || "0", 10);
  assert.ok(clampedRight >= 12 && clampedRight <= 1280 - 360 - 12, "Popover right offset must clamp within viewport");
  assert.deepEqual(
    {
      tocOpen: messages.filter((m) => m.type === "overlayState").at(-1).tocOpen,
      progPopOpen: messages.filter((m) => m.type === "overlayState").at(-1).progPopOpen
    },
    { tocOpen: false, progPopOpen: true }
  );

  // Re-opening TOC must close progress popover; clicking backdrop closes TOC
  sendNative("toggleToc");
  assert.equal(progPop.hidden, true, "Opening TOC must close progress popover");
  assert.equal(htmlClasses.has("zz-toc-open"), true);
  backdropListeners.click.forEach((fn) => fn());
  assert.equal(htmlClasses.has("zz-toc-open"), false, "Clicking backdrop must close floating TOC");
  assert.equal(messages.filter((m) => m.type === "overlayState").at(-1).tocOpen, false);

  // Clicking a TOC link inside .sb must auto-close TOC
  sendNative("setTocOpen", { open: true });
  sbListeners.click.forEach((fn) => fn({ target: { closest: (s) => (s === "a" ? {} : null) } }));
  assert.equal(htmlClasses.has("zz-toc-open"), false, "Clicking TOC anchor link must auto-close floating TOC");

  // 5.3: Study mode chips & font size stepper bridge
  sendNative("toggleRecite");
  sendNative("toggleExamEn");
  sendNative("toggleVocabOnly");
  sendNative("stepFontSize", { delta: 1 });
  sendNative("stepFontSize", { delta: 1 });
  const uiAfter = messages.filter((m) => m.type === "pageUiState").at(-1);
  assert.equal(uiAfter.reciteActive, true);
  assert.equal(uiAfter.examEnActive, true);
  assert.equal(uiAfter.vocabOnlyActive, true);
  assert.equal(uiAfter.fontStep, 2);

  sendNative("resetFontSize");
  assert.equal(messages.filter((m) => m.type === "pageUiState").at(-1).fontStep, 0, "resetFontSize must restore step 0");

  // 5.4: scrollToCover & prepareCapture overlay cleanup
  sendNative("setTocOpen", { open: true });
  sendNative("scrollToCover");
  assert.equal(htmlClasses.has("zz-toc-open"), false, "scrollToCover must close TOC overlay");
  assert.equal(coverScrolled, true, "scrollToCover must scroll to #cover");

  sendNative("setTocOpen", { open: true });
  sendNative("prepareCapture", { reqId: "cap-1", hideStickyChrome: true });
  assert.equal(htmlClasses.has("zz-toc-open"), false, "prepareCapture must close TOC before PixelCopy");
}

console.log("ALL v0.5.0 hardened annotator.js regression tests PASSED!");
