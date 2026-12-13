/* study-handbook v2.4 · minimalist offline runtime (linear reading + ScrollSpy + auto progress ring + labs) */
(function () {
  "use strict";

  var dataEl = document.getElementById("hb-data");
  if (!dataEl) return;
  var DATA = JSON.parse(dataEl.textContent || "{}");
  var UNITS = DATA.units || [];
  var MODULES = DATA.modules || [];
  var UNIT_MAP = {};
  var UNIT_IDX = {};
  UNITS.forEach(function (u, i) { UNIT_MAP[u.id] = u; UNIT_IDX[u.id] = i; });

  var PREF_KEY = "hb:" + DATA.id + ":prefs";
  function loadPrefs() {
    try { return JSON.parse(localStorage.getItem(PREF_KEY) || "{}"); } catch (e) { return {}; }
  }
  function savePrefs(p) {
    try { localStorage.setItem(PREF_KEY, JSON.stringify(p)); } catch (e) {}
  }
  var prefs = loadPrefs();

  function $(sel, root) { return (root || document).querySelector(sel); }
  function $$(sel, root) { return Array.prototype.slice.call((root || document).querySelectorAll(sel)); }

  /* ---------- Sidebar, Theme, Font size, Recite ---------- */
  var rootEl = document.documentElement;
  var bodyEl = document.body;
  var mqMobile = window.matchMedia("(max-width: 960px)");
  var sbToggle = $("#sb-toggle");
  var backdrop = $("#backdrop");

  function closeMobileSb() {
    bodyEl.classList.remove("sb-open");
    if (sbToggle && mqMobile.matches) sbToggle.setAttribute("aria-expanded", "false");
  }

  if (sbToggle) {
    sbToggle.addEventListener("click", function () {
      if (mqMobile.matches) {
        var open = bodyEl.classList.toggle("sb-open");
        sbToggle.setAttribute("aria-expanded", String(open));
      } else {
        var hide = bodyEl.classList.toggle("sb-hide");
        sbToggle.setAttribute("aria-expanded", String(!hide));
      }
    });
  }
  if (backdrop) backdrop.addEventListener("click", closeMobileSb);
  $$(".sb a").forEach(function (a) { a.addEventListener("click", closeMobileSb); });

  var btnTheme = $("#btn-theme");
  if (btnTheme) {
    btnTheme.addEventListener("click", function () {
      var cur = rootEl.getAttribute("data-theme");
      if (!cur) cur = window.matchMedia("(prefers-color-scheme: dark)").matches ? "dark" : "light";
      var next = cur === "dark" ? "light" : "dark";
      rootEl.setAttribute("data-theme", next);
      prefs.theme = next;
      savePrefs(prefs);
    });
  }

  function stepFont(delta) {
    var next = Math.max(-2, Math.min(4, Number(prefs.fs || 0) + delta));
    prefs.fs = next;
    rootEl.style.setProperty("--fs-step", String(next));
    savePrefs(prefs);
  }
  var btnDown = $("#btn-fs-down");
  var btnUp = $("#btn-fs-up");
  if (btnDown) btnDown.addEventListener("click", function () { stepFont(-1); });
  if (btnUp) btnUp.addEventListener("click", function () { stepFont(1); });

  /* Recite mode: masks ==highlights== AND collapses all <details.qa> drawers in one click */
  var btnRecite = $("#btn-recite");
  if (btnRecite) {
    btnRecite.addEventListener("click", function () {
      var on = bodyEl.classList.toggle("recite");
      btnRecite.setAttribute("aria-pressed", String(on));
      if (on) {
        $$("details.qa[open], details.qa-cue[open]").forEach(function (d) { d.open = false; });
      } else {
        $$("mark.k.show").forEach(function (el) { el.classList.remove("show"); });
      }
    });
  }

  /* Pure-English exam vision mode: hides Chinese gloss on bilingual terms & collapses C-03 exercise translations */
  function syncZhButtons() {
    var examOn = bodyEl.classList.contains("exam-en");
    $$("details.qa-zh-wrap").forEach(function (wrap) {
      var btn = $("[data-zh-toggle]", wrap);
      if (!btn) return;
      var open = !!wrap.open;
      if (examOn) {
        btn.textContent = open ? "收起本题译文" : "偷看本题译文";
      } else {
        btn.textContent = open ? "收起中文译文" : "展开中文译文";
      }
    });
  }

  $$("details.qa-zh-wrap").forEach(function (wrap) {
    wrap.addEventListener("toggle", syncZhButtons);
  });
  syncZhButtons();

  var btnEn = $("#btn-en");
  if (btnEn) {
    btnEn.addEventListener("click", function () {
      var on = bodyEl.classList.toggle("exam-en");
      btnEn.setAttribute("aria-pressed", String(on));
      if (on) {
        $$("details.qa-zh-wrap").forEach(function (d) { d.open = false; });
      } else {
        $$(".term.peek").forEach(function (el) { el.classList.remove("peek"); });
      }
      syncZhButtons();
    });
  }

  document.addEventListener("click", function (e) {
    if (bodyEl.classList.contains("recite")) {
      var mark = e.target.closest("mark.k");
      if (!mark) {
        var vmean = e.target.closest(".v-mean");
        if (vmean) mark = $("mark.k", vmean);
      }
      if (mark) mark.classList.toggle("show");
    }
    if (bodyEl.classList.contains("exam-en")) {
      var term = e.target.closest(".term");
      if (term) term.classList.toggle("peek");
    }
  });

  /* Expand/collapse all answers inside a check section */
  $$("[data-toggle-group]").forEach(function (btn) {
    btn.addEventListener("click", function () {
      var sec = btn.closest(".check-sec");
      if (!sec) return;
      var list = $$("details.qa", sec);
      var anyClosed = list.some(function (d) { return !d.open; });
      list.forEach(function (d) { d.open = anyClosed; });
    });
  });

  /* ---------- Sidebar search & accordion ---------- */
  var qInput = $("#q");
  var tocEmpty = $(".toc-empty");
  if (qInput) {
    qInput.addEventListener("input", function () {
      var query = qInput.value.trim().toLowerCase();
      var visible = 0;
      $$(".toc-g").forEach(function (g) {
        var inG = 0;
        $$(".toc-i", g).forEach(function (a) {
          var u = UNIT_MAP[a.getAttribute("data-uid")];
          var show = !query || (u && u.search.indexOf(query) !== -1);
          a.parentElement.hidden = !show;
          if (show) { inG++; visible++; }
        });
        g.hidden = inG === 0;
        if (query && inG > 0) {
          g.classList.remove("closed");
          var gh = $(".toc-gh", g);
          if (gh) gh.setAttribute("aria-expanded", "true");
        }
      });
      if (tocEmpty) tocEmpty.hidden = visible > 0;
    });
  }

  $$(".toc-gh").forEach(function (btn) {
    btn.addEventListener("click", function () {
      var g = btn.closest(".toc-g");
      if (!g) return;
      var closed = g.classList.toggle("closed");
      btn.setAttribute("aria-expanded", String(!closed));
    });
  });
  var expBtn = $("[data-expand-all]");
  var colBtn = $("[data-collapse-all]");
  if (expBtn) expBtn.addEventListener("click", function () {
    $$(".toc-g").forEach(function (g) {
      g.classList.remove("closed");
      var gh = $(".toc-gh", g);
      if (gh) gh.setAttribute("aria-expanded", "true");
    });
  });
  if (colBtn) colBtn.addEventListener("click", function () {
    $$(".toc-g").forEach(function (g) {
      g.classList.add("closed");
      var gh = $(".toc-gh", g);
      if (gh) gh.setAttribute("aria-expanded", "false");
    });
  });

  /* ---------- ScrollSpy + whisper reading progress hairline + automatic dwell-and-advance progress ring ---------- */
  var PROG_KEY = "hb:" + DATA.id + ":progress";
  var RING_C = 2 * Math.PI * 9;
  var POP_C = 2 * Math.PI * 20;

  function escHtml(s) {
    return String(s == null ? "" : s)
      .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;");
  }

  function loadProg() {
    var base = { read: {}, dwell: {}, lastUid: "" };
    try {
      var raw = JSON.parse(localStorage.getItem(PROG_KEY) || "null");
      if (raw && typeof raw === "object") {
        if (Array.isArray(raw.read)) {
          raw.read.forEach(function (id) { if (UNIT_MAP[id]) base.read[id] = true; });
        } else if (raw.read && typeof raw.read === "object") {
          Object.keys(raw.read).forEach(function (id) { if (raw.read[id] && UNIT_MAP[id]) base.read[id] = true; });
        }
        if (raw.dwell && typeof raw.dwell === "object") {
          Object.keys(raw.dwell).forEach(function (id) {
            if (UNIT_MAP[id] && Number(raw.dwell[id]) > 0) base.dwell[id] = Math.min(600, Math.floor(Number(raw.dwell[id])));
          });
        }
        if (raw.lastUid && UNIT_MAP[raw.lastUid]) base.lastUid = raw.lastUid;
      }
    } catch (e) {}
    return base;
  }

  function saveProg() {
    try {
      localStorage.setItem(PROG_KEY, JSON.stringify({
        read: Object.keys(prog.read).filter(function (id) { return prog.read[id]; }),
        dwell: prog.dwell,
        lastUid: prog.lastUid
      }));
    } catch (e) {}
  }

  var prog = loadProg();
  var activeUid = "";
  var activeIdx = -1;
  var lastActiveAt = Date.now();
  var resetArmed = false;

  var btnProg = $("#btn-prog");
  var progPop = $("#prog-pop");
  var progArc = $("#prog-arc");
  var progPct = $("#prog-pct");
  var sbProgTxt = $("#sb-prog-txt");
  var sbProgBar = $("#sb-prog-bar");

  function minDwellFor(uid) {
    var u = UNIT_MAP[uid];
    return (u && u.minSec) ? Number(u.minSec) : 10;
  }

  function countRead() {
    var n = 0;
    UNITS.forEach(function (u) { if (prog.read[u.id]) n++; });
    return n;
  }

  function markRead(uid) {
    if (!uid || !UNIT_MAP[uid] || prog.read[uid]) return false;
    prog.read[uid] = true;
    saveProg();
    renderProgress();
    return true;
  }

  function renderProgress() {
    var total = UNITS.length;
    var done = countRead();
    var pct = total ? Math.round((done / total) * 100) : 0;

    if (progArc) {
      progArc.setAttribute("stroke-dasharray", RING_C.toFixed(2));
      progArc.setAttribute("stroke-dashoffset", (RING_C * (1 - pct / 100)).toFixed(2));
    }
    if (progPct) progPct.textContent = pct + "%";
    if (sbProgTxt) sbProgTxt.textContent = done + " / " + total + " 节 · " + pct + "%";
    if (sbProgBar) sbProgBar.style.width = pct + "%";

    $$(".toc-i").forEach(function (a) {
      var uid = a.getAttribute("data-uid");
      a.classList.toggle("read", !!prog.read[uid]);
    });

    MODULES.forEach(function (m) {
      var mTotal = m.units.length;
      var mDone = 0;
      m.units.forEach(function (uid) { if (prog.read[uid]) mDone++; });
      var cntEl = $('[data-mid-count="' + m.id + '"]');
      if (cntEl) {
        cntEl.textContent = mDone + "/" + mTotal;
        cntEl.classList.toggle("done", mTotal > 0 && mDone === mTotal);
      }
      var rmCard = $('.rm-n[data-mid="' + m.id + '"]');
      if (rmCard) {
        rmCard.classList.toggle("done", mTotal > 0 && mDone === mTotal);
        var rmCnt = $(".rm-cnt", rmCard);
        if (rmCnt && mTotal > 0) {
          rmCnt.textContent = mDone > 0 ? ("已读 " + mDone + "/" + mTotal + " 节") : (mTotal + " 节");
        }
      }
    });

    /* U-05 Cover fine-grained unit progress dots */
    var crDone = 0, crProg = 0, crTodo = 0;
    $$(".cr-item[data-cr-uid]").forEach(function (a) {
      var uid = a.getAttribute("data-cr-uid");
      var isRead = !!prog.read[uid];
      var isProg = !isRead && (uid === activeUid || uid === prog.lastUid || (prog.dwell[uid] || 0) >= 3);
      var dot = $(".cr-dot", a);
      if (dot) {
        dot.classList.toggle("done", isRead);
        dot.classList.toggle("prog", isProg);
        dot.classList.toggle("todo", !isRead && !isProg);
      }
      a.classList.toggle("is-cur", uid === activeUid && !!activeUid);
      if (isRead) crDone++;
      else if (isProg) crProg++;
      else crTodo++;
    });
    var elDone = $("#cr-cnt-done");
    var elProg = $("#cr-cnt-prog");
    var elTodo = $("#cr-cnt-todo");
    if (elDone) elDone.textContent = String(crDone);
    if (elProg) elProg.textContent = String(crProg);
    if (elTodo) elTodo.textContent = String(crTodo);

    if (progPop && !progPop.hidden) renderPopover();
  }

  function renderPopover() {
    if (!progPop) return;
    var total = UNITS.length;
    var done = countRead();
    var pct = total ? Math.round((done / total) * 100) : 0;
    var offset = (POP_C * (1 - pct / 100)).toFixed(2);
    var resumeHtml = "";
    var targetUid = prog.lastUid || (UNITS[0] && UNITS[0].id) || "";
    if (targetUid && UNIT_MAP[targetUid]) {
      var tu = UNIT_MAP[targetUid];
      resumeHtml = '<a class="pp-resume" href="#u-' + escHtml(tu.id) + '" data-pp-jump>继续阅读：'
        + escHtml(tu.code + " " + tu.title) + ' →</a>';
    }

    var modsHtml = MODULES.map(function (m) {
      var mTotal = m.units.length;
      var mDone = 0;
      var dots = m.units.map(function (uid) {
        var u = UNIT_MAP[uid];
        if (!u) return "";
        var isRead = !!prog.read[uid];
        if (isRead) mDone++;
        var isCur = uid === activeUid;
        var cls = "pp-u" + (isRead ? " read" : "") + (isCur ? " cur" : "");
        var tip = u.code + " " + u.title + (isRead ? "（已阅读）" : "（未读完）");
        return '<a class="' + cls + '" href="#u-' + escHtml(uid) + '" title="' + escHtml(tip) + '" data-pp-jump>'
          + escHtml(u.code) + (isRead ? " ✓" : "") + '</a>';
      }).join("");
      var mPct = mTotal ? Math.round((mDone / mTotal) * 100) : 0;
      var doneCls = (mTotal > 0 && mDone === mTotal) ? " done" : "";
      return '<div class="pp-mod">'
        + '<div class="pp-mod-top">'
        + '<a class="pp-mod-name" href="#mod-' + escHtml(m.id) + '" data-pp-jump>' + escHtml(m.label + " · " + m.title) + '</a>'
        + '<span class="pp-mod-cnt' + doneCls + '">' + mDone + "/" + mTotal + '</span></div>'
        + '<div class="pp-bar" aria-hidden="true"><i style="width:' + mPct + '%"></i></div>'
        + '<div class="pp-dots">' + dots + '</div></div>';
    }).join("");

    progPop.innerHTML =
      '<div class="pp-head">'
      + '<div class="pp-ring-box">'
      + '<svg class="prog-ring" viewBox="0 0 48 48" width="48" height="48" aria-hidden="true">'
      + '<circle class="prog-bg" cx="24" cy="24" r="20" />'
      + '<circle class="prog-arc" cx="24" cy="24" r="20" stroke-dasharray="' + POP_C.toFixed(2) + '" stroke-dashoffset="' + offset + '" />'
      + '</svg><span class="pp-ring-num">' + pct + '%</span></div>'
      + '<div class="pp-meta">'
      + '<div class="pp-title">已读 ' + done + ' / ' + total + ' 节</div>'
      + '<div class="pp-sub">每节有效阅读并翻至下一节时自动计入已读</div>'
      + resumeHtml + '</div></div>'
      + '<div class="pp-list">' + modsHtml + '</div>'
      + '<div class="pp-foot"><span>本地离线自动保存</span>'
      + '<button type="button" class="pp-reset" id="pp-reset">' + (resetArmed ? "再次点击确认清空" : "重置进度") + '</button></div>';
  }

  function closeProgPop() {
    if (!progPop || progPop.hidden) return;
    progPop.hidden = true;
    resetArmed = false;
    if (btnProg) btnProg.setAttribute("aria-expanded", "false");
  }

  if (btnProg && progPop) {
    btnProg.addEventListener("click", function (e) {
      e.stopPropagation();
      var willOpen = progPop.hidden;
      progPop.hidden = !willOpen;
      resetArmed = false;
      btnProg.setAttribute("aria-expanded", String(willOpen));
      if (willOpen) renderPopover();
    });
    progPop.addEventListener("click", function (e) {
      if (e.target.closest("[data-pp-jump]")) {
        closeProgPop();
        return;
      }
      var rb = e.target.closest("#pp-reset");
      if (rb) {
        if (!resetArmed) {
          resetArmed = true;
          rb.textContent = "再次点击确认清空";
        } else {
          prog = { read: {}, dwell: {}, lastUid: activeUid };
          resetArmed = false;
          saveProg();
          renderProgress();
        }
      }
    });
    document.addEventListener("click", function (e) {
      if (!progPop.hidden && !e.target.closest(".prog-wrap")) closeProgPop();
    });
    document.addEventListener("keydown", function (e) {
      if (e.key === "Escape") closeProgPop();
    });
  }

  function touchActivity() { lastActiveAt = Date.now(); }
  ["scroll", "pointerdown", "keydown", "wheel", "touchstart"].forEach(function (ev) {
    window.addEventListener(ev, touchActivity, { passive: true });
  });

  function checkLastUnitComplete() {
    if (!UNITS.length || activeIdx !== UNITS.length - 1 || !activeUid) return;
    var nearBottom = (window.scrollY + window.innerHeight) >= (document.documentElement.scrollHeight - 180);
    if (nearBottom && (prog.dwell[activeUid] || 0) >= minDwellFor(activeUid)) {
      markRead(activeUid);
    }
  }

  /* 1-second active dwell ticker: counts only while tab is visible and user was recently active */
  var tickCount = 0;
  setInterval(function () {
    if (document.visibilityState !== "visible" || !activeUid) return;
    if (Date.now() - lastActiveAt > 90000) return;
    prog.dwell[activeUid] = Math.min(600, (prog.dwell[activeUid] || 0) + 1);
    tickCount++;
    checkLastUnitComplete();
    if (tickCount % 5 === 0) saveProg();
  }, 1000);

  var unitEls = $$("article.unit");
  var locEl = $("#loc");
  var readFill = $("#read-fill");
  var toTop = $("#to-top");
  var rafId = 0;

  function updateScroll() {
    rafId = 0;
    var y = window.scrollY;
    var maxScroll = Math.max(1, document.documentElement.scrollHeight - window.innerHeight);
    if (readFill) readFill.style.width = Math.min(100, Math.max(0, (y / maxScroll) * 100)).toFixed(1) + "%";
    if (toTop) toTop.hidden = y < 400;

    var nextUid = "";
    var threshold = 110;
    for (var i = 0; i < unitEls.length; i++) {
      if (unitEls[i].getBoundingClientRect().top <= threshold) {
        nextUid = unitEls[i].getAttribute("data-uid") || "";
      }
    }
    var nextIdx = nextUid && UNIT_IDX[nextUid] != null ? UNIT_IDX[nextUid] : -1;

    if (nextUid !== activeUid) {
      /* Auto-mark previous unit as read ONLY when user dwelt enough AND advanced to a later unit */
      if (activeUid && nextIdx > activeIdx && (prog.dwell[activeUid] || 0) >= minDwellFor(activeUid)) {
        markRead(activeUid);
      }
      activeUid = nextUid;
      activeIdx = nextIdx;
      if (activeUid) {
        prog.lastUid = activeUid;
        saveProg();
      }
    }
    checkLastUnitComplete();

    $$(".toc-i").forEach(function (a) {
      a.classList.toggle("on", a.getAttribute("data-uid") === activeUid);
    });
    if (locEl) {
      var u = activeUid && UNIT_MAP[activeUid];
      locEl.textContent = u ? (u.code + " " + u.title) : "";
    }
  }

  window.addEventListener("scroll", function () {
    if (!rafId) rafId = requestAnimationFrame(updateScroll);
  }, { passive: true });
  if (toTop) toTop.addEventListener("click", function () { window.scrollTo({ top: 0, behavior: "smooth" }); });
  renderProgress();
  updateScroll();

  /* ---------- Tabs ---------- */
  $$(".tabs").forEach(function (box) {
    var btns = $$(".tab-btn", box);
    var panels = $$(".tab-p", box);
    btns.forEach(function (btn) {
      btn.addEventListener("click", function () {
        var idx = btn.getAttribute("data-tab");
        btns.forEach(function (b) {
          var on = b === btn;
          b.classList.toggle("on", on);
          b.setAttribute("aria-selected", String(on));
        });
        panels.forEach(function (p) { p.classList.toggle("on", p.getAttribute("data-panel") === idx); });
      });
    });
  });

  /* ---------- Steps ---------- */
  $$(".steps").forEach(function (box) {
    var steps = $$(".step", box);
    var dots = $$(".step-dot", box);
    var prev = $("[data-step-prev]", box);
    var next = $("[data-step-next]", box);
    var count = $(".step-count", box);
    if (!steps.length) return;
    var cur = 0;

    function renderStep(i) {
      cur = Math.max(0, Math.min(steps.length - 1, i));
      steps.forEach(function (s, k) { s.classList.toggle("on", k === cur); });
      dots.forEach(function (d, k) { d.classList.toggle("on", k === cur); });
      if (prev) prev.disabled = cur === 0;
      if (next) next.disabled = cur === steps.length - 1;
      if (count) count.textContent = (cur + 1) + " / " + steps.length;
    }

    if (prev) prev.addEventListener("click", function () { renderStep(cur - 1); });
    if (next) next.addEventListener("click", function () { renderStep(cur + 1); });
    dots.forEach(function (d, k) { d.addEventListener("click", function () { renderStep(k); }); });
    renderStep(0);
  });

  /* ---------- Flashcards ---------- */
  $$(".card").forEach(function (card) {
    card.addEventListener("click", function () {
      var flip = card.classList.toggle("flip");
      card.setAttribute("aria-pressed", String(flip));
    });
  });

  /* ---------- Ordering exercise ---------- */
  function shuffle(arr) {
    var a = arr.slice();
    for (var i = a.length - 1; i > 0; i--) {
      var j = Math.floor(Math.random() * (i + 1));
      var t = a[i]; a[i] = a[j]; a[j] = t;
    }
    if (a.length > 1 && a.every(function (x, k) { return x.i === k; })) {
      var tmp = a[0]; a[0] = a[1]; a[1] = tmp;
    }
    return a;
  }

  $$(".order").forEach(function (box) {
    var keyItems = $$(".order-key li", box).map(function (li, idx) {
      return { i: idx, html: li.innerHTML };
    });
    var ui = $(".order-ui", box);
    if (!ui || !keyItems.length) return;

    ui.innerHTML = '<div class="order-ans"></div><div class="order-pool"></div>'
      + '<div class="order-act"><button type="button" class="btn sm primary" data-ord-check>核对顺序</button>'
      + '<button type="button" class="btn sm ghost" data-ord-reset>重置</button>'
      + '<span class="order-msg" aria-live="polite"></span></div>';

    var ansEl = $(".order-ans", ui);
    var poolEl = $(".order-pool", ui);
    var msgEl = $(".order-msg", ui);

    function reset() {
      box.classList.remove("ok", "bad");
      msgEl.textContent = "";
      ansEl.innerHTML = "";
      poolEl.innerHTML = "";
      shuffle(keyItems).forEach(function (it) {
        var b = document.createElement("button");
        b.type = "button";
        b.className = "ord";
        b.setAttribute("data-i", String(it.i));
        b.innerHTML = it.html;
        poolEl.appendChild(b);
      });
    }

    ui.addEventListener("click", function (e) {
      var ord = e.target.closest(".ord");
      if (!ord) return;
      ord.classList.remove("right", "wrong");
      box.classList.remove("ok", "bad");
      msgEl.textContent = "";
      if (ord.parentElement === poolEl) ansEl.appendChild(ord);
      else poolEl.appendChild(ord);
    });

    $("[data-ord-check]", ui).addEventListener("click", function () {
      var chosen = $$(".ord", ansEl);
      if (chosen.length < keyItems.length) {
        box.classList.remove("ok");
        box.classList.add("bad");
        msgEl.textContent = "还有 " + (keyItems.length - chosen.length) + " 步未排入。";
        return;
      }
      var right = 0;
      chosen.forEach(function (b, pos) {
        var ok = Number(b.getAttribute("data-i")) === pos;
        b.classList.toggle("right", ok);
        b.classList.toggle("wrong", !ok);
        if (ok) right++;
      });
      var allOk = right === keyItems.length;
      box.classList.toggle("ok", allOk);
      box.classList.toggle("bad", !allOk);
      msgEl.textContent = allOk ? "✓ 顺序完全正确" : ("已排对 " + right + " / " + keyItems.length + " 步，点击标红项撤回调整。");
    });

    $("[data-ord-reset]", ui).addEventListener("click", reset);
    reset();
  });

  /* ---------- Interactive Declarative Calculators ---------- */
  var CALC_HELPERS = {
    big: function (x) { return BigInt(Math.trunc(Number(x))); },
    modPow: function (base, exp, mod) {
      var b = BigInt(base), e = BigInt(exp), m = BigInt(mod);
      if (m <= 0n) throw new Error("模数须为正整数");
      if (e < 0n) throw new Error("指数不能为负");
      var r = 1n;
      b = ((b % m) + m) % m;
      while (e > 0n) {
        if (e & 1n) r = (r * b) % m;
        e >>= 1n;
        b = (b * b) % m;
      }
      return r <= BigInt(Number.MAX_SAFE_INTEGER) ? Number(r) : r.toString();
    },
    gcd: function (a, b) {
      a = Math.abs(Math.trunc(Number(a)));
      b = Math.abs(Math.trunc(Number(b)));
      while (b) { var t = a % b; a = b; b = t; }
      return a;
    },
    modInv: function (a, m) {
      a = Math.trunc(Number(a)); m = Math.trunc(Number(m));
      if (m <= 0) throw new Error("模数须为正整数");
      var oldR = ((a % m) + m) % m, r = m, oldS = 1, s = 0;
      while (r !== 0) {
        var q = Math.floor(oldR / r);
        var tr = oldR - q * r; oldR = r; r = tr;
        var ts = oldS - q * s; oldS = s; s = ts;
      }
      if (oldR !== 1) throw new Error("不互质，无逆元");
      return ((oldS % m) + m) % m;
    },
    isPrime: function (n) {
      n = Math.trunc(Number(n));
      if (n < 2) return false;
      if (n % 2 === 0) return n === 2;
      for (var i = 3; i * i <= n; i += 2) if (n % i === 0) return false;
      return true;
    },
    hash: function (str) {
      str = String(str);
      var h1 = 0x811c9dc5, h2 = 0x9e3779b1;
      for (var i = 0; i < str.length; i++) {
        var c = str.charCodeAt(i);
        h1 ^= c; h1 = Math.imul(h1, 0x01000193);
        h2 ^= c + i; h2 = Math.imul(h2, 0x85ebca6b);
        h2 = (h2 << 13) | (h2 >>> 19);
      }
      h1 ^= h1 >>> 16; h1 = Math.imul(h1, 0x7feb352d); h1 ^= h1 >>> 15;
      h2 ^= h2 >>> 16; h2 = Math.imul(h2, 0x846ca68b); h2 ^= h2 >>> 16;
      return (h1 >>> 0).toString(16).padStart(8, "0").toUpperCase()
        + (h2 >>> 0).toString(16).padStart(8, "0").toUpperCase();
    },
    codes: function (str) {
      return Array.from(String(str)).map(function (c) { return c.charCodeAt(0); });
    }
  };

  $$(".calc").forEach(function (box) {
    var cfgEl = $(".calc-cfg", box);
    var ui = $(".calc-ui", box);
    if (!cfgEl || !ui) return;
    var cfg;
    try { cfg = JSON.parse(cfgEl.textContent || "{}"); } catch (e) { return; }
    var inputs = cfg.inputs || [];
    var outputs = cfg.outputs || [];

    var inWrap = document.createElement("div");
    inWrap.className = "calc-in";
    var ctrls = {};

    inputs.forEach(function (inp) {
      var lbl = document.createElement("label");
      var span = document.createElement("span");
      span.textContent = inp.label || inp.id;
      lbl.appendChild(span);

      var ctrl;
      if (Array.isArray(inp.options)) {
        ctrl = document.createElement("select");
        inp.options.forEach(function (opt) {
          var o = document.createElement("option");
          var val = typeof opt === "object" ? opt.value : opt;
          var txt = typeof opt === "object" ? (opt.label || opt.value) : opt;
          o.value = String(val);
          o.textContent = String(txt);
          if (String(val) === String(inp.value)) o.selected = true;
          ctrl.appendChild(o);
        });
      } else {
        ctrl = document.createElement("input");
        ctrl.type = inp.type || (typeof inp.value === "number" ? "number" : "text");
        ctrl.value = inp.value != null ? String(inp.value) : "";
        if (inp.min != null) ctrl.min = String(inp.min);
        if (inp.max != null) ctrl.max = String(inp.max);
        if (inp.step != null) ctrl.step = String(inp.step);
        if (inp.placeholder) ctrl.placeholder = String(inp.placeholder);
      }
      lbl.appendChild(ctrl);
      inWrap.appendChild(lbl);
      ctrls[inp.id] = { el: ctrl, spec: inp };
    });

    var outWrap = document.createElement("div");
    outWrap.className = "calc-out";
    var outEls = outputs.map(function (o) {
      var row = document.createElement("div");
      row.className = "calc-row";
      var l = document.createElement("span");
      l.className = "calc-l";
      l.textContent = o.label || o.id || "";
      var out = document.createElement("output");
      row.appendChild(l);
      row.appendChild(out);
      outWrap.appendChild(row);
      return { spec: o, el: out };
    });

    ui.innerHTML = "";
    if (inputs.length) ui.appendChild(inWrap);
    ui.appendChild(outWrap);

    function evaluate() {
      var scope = {};
      Object.keys(CALC_HELPERS).forEach(function (k) { scope[k] = CALC_HELPERS[k]; });
      inputs.forEach(function (inp) {
        var c = ctrls[inp.id];
        var raw = c.el.value;
        var isNum = (inp.type === "number") || (!inp.type && typeof inp.value === "number");
        scope[inp.id] = isNum ? (raw === "" ? NaN : Number(raw)) : raw;
      });
      outEls.forEach(function (item) {
        var keys = Object.keys(scope);
        var vals = keys.map(function (k) { return scope[k]; });
        try {
          var fn = Function.apply(null, keys.concat(['"use strict"; return (' + item.spec.expr + ");"]));
          var v = fn.apply(null, vals);
          if (typeof v === "number" && !Number.isFinite(v)) throw new Error("超出计算范围");
          if (item.spec.id) scope[item.spec.id] = v;
          var text = typeof v === "boolean" ? (v ? "是" : "否")
            : (typeof v === "number" && item.spec.digits != null ? v.toFixed(item.spec.digits) : String(v));
          if (item.spec.unit) text += " " + item.spec.unit;
          item.el.textContent = text;
          item.el.classList.remove("err");
        } catch (err) {
          item.el.textContent = "无法计算（" + (err && err.message ? err.message : "请检查输入") + "）";
          item.el.classList.add("err");
          if (item.spec.id) scope[item.spec.id] = NaN;
        }
      });
    }

    inWrap.addEventListener("input", evaluate);
    inWrap.addEventListener("change", evaluate);
    evaluate();
  });

  /* ---------- Lightweight Offline Vocabulary Checklist (:::vocab) ---------- */
  var vocabBlocks = $$(".vocab");
  if (vocabBlocks.length) {
    var VOCAB_KEY = "hb:" + DATA.id + ":vocab";
    var vMarked = {};
    try {
      var vRaw = JSON.parse(localStorage.getItem(VOCAB_KEY) || "null");
      if (vRaw && Array.isArray(vRaw.marked)) {
        vRaw.marked.forEach(function (id) { vMarked[id] = true; });
      }
    } catch (e) {}

    function saveVocab() {
      try {
        localStorage.setItem(VOCAB_KEY, JSON.stringify({
          marked: Object.keys(vMarked).filter(function (k) { return vMarked[k]; })
        }));
      } catch (e) {}
    }

    var btnVocabOnly = $("#btn-vocab-only");
    var vocabTotalEl = $("#vocab-total");

    function syncVocabBlock(box) {
      var rows = $$(".v-row", box);
      var cnt = 0;
      rows.forEach(function (tr) {
        var vid = tr.getAttribute("data-vid");
        var on = !!vMarked[vid];
        if (on) cnt++;
        tr.classList.toggle("is-marked", on);
        var btn = $(".v-chk", tr);
        if (btn) btn.setAttribute("aria-pressed", String(on));
      });
      var stat = $("[data-v-stat]", box);
      if (stat) {
        stat.textContent = "已标 " + cnt + " / " + rows.length;
        stat.classList.toggle("has-mark", cnt > 0);
      }
      var cbtn = $("[data-v-clear]", box);
      if (cbtn) {
        cbtn.hidden = cnt === 0;
        if (cnt === 0) {
          cbtn.classList.remove("armed");
          cbtn.textContent = "清空";
        }
      }
      var filtering = bodyEl.classList.contains("vocab-only") || box.classList.contains("is-local-only");
      var allHidden = filtering && cnt === 0;
      box.classList.toggle("is-all-hidden", allHidden);
      var emptyEl = $(".v-empty", box);
      if (emptyEl) emptyEl.hidden = !allHidden;
      return cnt;
    }

    function syncAllVocab() {
      var total = 0;
      vocabBlocks.forEach(function (box) { total += syncVocabBlock(box); });
      if (vocabTotalEl) {
        vocabTotalEl.textContent = String(total);
        vocabTotalEl.classList.toggle("has-mark", total > 0);
      }
    }

    vocabBlocks.forEach(function (box) {
      box.addEventListener("click", function (e) {
        var chk = e.target.closest(".v-chk");
        if (chk) {
          var tr = chk.closest(".v-row");
          var vid = tr && tr.getAttribute("data-vid");
          if (!vid) return;
          if (vMarked[vid]) delete vMarked[vid];
          else vMarked[vid] = true;
          var cbtn = $("[data-v-clear]", box);
          if (cbtn) { cbtn.classList.remove("armed"); cbtn.textContent = "清空"; }
          saveVocab();
          syncAllVocab();
          return;
        }
        var fbtn = e.target.closest("[data-v-filter]");
        if (fbtn) {
          var on = box.classList.toggle("is-local-only");
          fbtn.setAttribute("aria-pressed", String(on));
          syncVocabBlock(box);
          return;
        }
        var cbtn2 = e.target.closest("[data-v-clear]");
        if (cbtn2) {
          if (!cbtn2.classList.contains("armed")) {
            cbtn2.classList.add("armed");
            cbtn2.textContent = "确认清空";
          } else {
            $$(".v-row", box).forEach(function (tr) {
              var vid = tr.getAttribute("data-vid");
              if (vid) delete vMarked[vid];
            });
            cbtn2.classList.remove("armed");
            cbtn2.textContent = "清空";
            saveVocab();
            syncAllVocab();
          }
        }
      });
    });

    if (btnVocabOnly) {
      btnVocabOnly.addEventListener("click", function () {
        var on = bodyEl.classList.toggle("vocab-only");
        btnVocabOnly.setAttribute("aria-pressed", String(on));
        syncAllVocab();
      });
    }

    syncAllVocab();
  }

  /* ---------- U-04 Reusable Straight-Arrow Split & Merge Layout (:::branch) ---------- */
  var branchDiagrams = $$(".zz-branch");
  if (branchDiagrams.length) {
    function readArrowMetrics(stage) {
      var probe = document.createElement("div");
      probe.className = "zz-arr";
      probe.style.position = "absolute";
      probe.style.visibility = "hidden";
      probe.style.width = "100px";
      stage.appendChild(probe);
      var cs = window.getComputedStyle ? window.getComputedStyle(probe) : null;
      var h = cs ? parseFloat(cs.height) : 20;
      var head = cs ? parseFloat(cs.borderRightWidth) : 20;
      var tail = cs ? parseFloat(cs.borderLeftWidth) : 8;
      probe.remove();
      return {
        h: (isFinite(h) && h > 4) ? h : 20,
        head: (isFinite(head) && head > 4) ? head : 20,
        tail: (isFinite(tail) && tail >= 2) ? tail : 8
      };
    }

    function makeStraightArrow(stage, x1, y1, x2, y2, colorName, metrics, maxHeadPx) {
      var dx = x2 - x1;
      var dy = y2 - y1;
      var len = Math.hypot(dx, dy);
      if (len < 6) return null;
      var m = metrics || readArrowMetrics(stage);
      var deg = (Math.atan2(dy, dx) * 180) / Math.PI;
      var el = document.createElement("div");
      el.className = "zz-arr zz-arr-" + (colorName || "wood") + " zz-dyn-conn";
      el.setAttribute("aria-hidden", "true");
      el.style.position = "absolute";
      el.style.left = x1.toFixed(1) + "px";
      var effH = (maxHeadPx && maxHeadPx < m.h) ? Math.max(10, maxHeadPx) : m.h;
      el.style.top = (y1 - effH / 2).toFixed(1) + "px";
      if (effH !== m.h) el.style.height = effH.toFixed(1) + "px";
      el.style.width = len.toFixed(1) + "px";
      var headW = maxHeadPx ? Math.min(m.head, maxHeadPx) : m.head;
      var tailW = m.tail;
      if (len < headW + tailW + 1) {
        var scale = Math.max(0.05, (len - 1) / (headW + tailW));
        headW = headW * scale;
        tailW = tailW * scale;
      }
      if (headW !== m.head || tailW !== m.tail) {
        var hw = headW.toFixed(1) + "px";
        var tw = tailW.toFixed(1) + "px";
        el.style.borderWidth = "0 " + hw + " 0 " + tw;
        el.style.borderImageWidth = "0 " + hw + " 0 " + tw;
      }
      el.style.transformOrigin = "0 50%";
      el.style.transform = "rotate(" + deg.toFixed(2) + "deg)";
      stage.appendChild(el);
      return el;
    }

    function makeVerticalDropStem(stage, x, yTop, yBottom, colorName) {
      var h = yBottom - yTop;
      if (h < 4) return null;
      var el = document.createElement("div");
      el.className = "zz-ext-stem zz-ext-stem-" + (colorName || "wood") + " zz-dyn-conn";
      el.setAttribute("aria-hidden", "true");
      el.style.left = (x - 1).toFixed(1) + "px";
      el.style.top = yTop.toFixed(1) + "px";
      el.style.height = h.toFixed(1) + "px";
      stage.appendChild(el);
      return el;
    }

    function makeEdgeLabel(stage, x, y, text, extraCls) {
      if (!text) return null;
      var el = document.createElement("span");
      el.className = "zz-edge-lbl zz-dyn-conn" + (extraCls ? " " + extraCls : "");
      el.textContent = text;
      el.style.left = x.toFixed(1) + "px";
      el.style.top = y.toFixed(1) + "px";
      if (!extraCls) el.style.transform = "translate(-50%, -50%)";
      stage.appendChild(el);
      return el;
    }

    function placeAndAvoidLabels(stage, sRect, labels) {
      if (!labels.length) return;
      var boxes = labels.map(function (item) {
        var r = item.el.getBoundingClientRect();
        var w = r.width || Math.min(148, item.text.length * 13 + 18);
        var h = r.height || 24;
        var cx = item.leftAligned ? (item.x + w / 2) : item.x;
        var minCx = w / 2 + 4;
        var maxCx = Math.max(minCx, sRect.width - w / 2 - 4);
        cx = Math.max(minCx, Math.min(maxCx, cx));
        var cy = Math.max(h / 2 + 2, Math.min(sRect.height - h / 2 - 2, item.y));
        return { item: item, w: w, h: h, cx: cx, cy: cy };
      });
      boxes.sort(function (a, b) { return a.cx - b.cx; });
      for (var pass = 0; pass < 3; pass++) {
        for (var i = 1; i < boxes.length; i++) {
          for (var j = 0; j < i; j++) {
            var a = boxes[j];
            var b = boxes[i];
            var ox = (a.w + b.w) / 2 + 6 - Math.abs(b.cx - a.cx);
            var oy = (a.h + b.h) / 2 + 4 - Math.abs(b.cy - a.cy);
            if (ox > 0 && oy > 0) {
              // First try horizontal separation within canvas bounds if space permits, else vertical push
              var minBCx = b.w / 2 + 4;
              var maxBCx = Math.max(minBCx, sRect.width - b.w / 2 - 4);
              if (b.cx + ox <= maxBCx) {
                b.cx += ox;
              } else {
                var upY = a.cy - (a.h + b.h) / 2 - 4;
                var dnY = a.cy + (a.h + b.h) / 2 + 4;
                var upOk = upY - b.h / 2 >= 2;
                var dnOk = dnY + b.h / 2 <= sRect.height - 2;
                if (dnOk && (!upOk || Math.abs(dnY - b.cy) <= Math.abs(upY - b.cy))) b.cy = dnY;
                else if (upOk) b.cy = upY;
                else b.cy = Math.max(b.h / 2 + 2, Math.min(sRect.height - b.h / 2 - 2, dnY));
              }
            }
          }
        }
      }
      boxes.forEach(function (bx) {
        var el = bx.item.el;
        el.style.transform = "translate(-50%, -50%)";
        el.style.left = bx.cx.toFixed(1) + "px";
        el.style.top = bx.cy.toFixed(1) + "px";
      });
    }

    function syncStepLevels(cols) {
      /* Reset first so narrow/stacked viewports never retain stale heights */
      cols.forEach(function (col) {
        for (var i = 0; i < col.children.length; i++) {
          var ch = col.children[i];
          if (ch.classList.contains("br-step")) {
            ch.style.minHeight = "";
            var card = $(".br-card", ch);
            if (card) card.style.minHeight = "";
          }
        }
      });
      if (cols.length < 2) return;
      var r0 = cols[0].getBoundingClientRect();
      var r1 = cols[1].getBoundingClientRect();
      if (r0.width <= 0 || r1.width <= 0 || Math.abs(r0.top - r1.top) > 8) return;

      var byDepth = {};
      var cardsByDepth = {};
      cols.forEach(function (col) {
        for (var i = 0; i < col.children.length; i++) {
          var ch = col.children[i];
          if (!ch.classList.contains("br-step")) continue;
          var d = ch.getAttribute("data-step-depth");
          if (d == null) continue;
          var card = null;
          for (var ci = 0; ci < ch.children.length; ci++) {
            if (ch.children[ci].classList.contains("br-card")) { card = ch.children[ci]; break; }
          }
          if (card) {
            if (!cardsByDepth[d]) cardsByDepth[d] = [];
            cardsByDepth[d].push(card);
          }
          if (!ch.classList.contains("br-step-has-sub")) {
            if (!byDepth[d]) byDepth[d] = [];
            byDepth[d].push(ch);
          }
        }
      });
      Object.keys(cardsByDepth).forEach(function (d) {
        var cg = cardsByDepth[d];
        if (cg.length < 2) return;
        var maxCH = 0;
        cg.forEach(function (c) { var h = c.getBoundingClientRect().height; if (h > maxCH) maxCH = h; });
        if (maxCH > 0) cg.forEach(function (c) { c.style.minHeight = Math.ceil(maxCH) + "px"; });
      });
      Object.keys(byDepth).forEach(function (d) {
        var group = byDepth[d];
        if (group.length < 2) return;
        var maxH = 0;
        group.forEach(function (el) {
          var h = el.getBoundingClientRect().height;
          if (h > maxH) maxH = h;
        });
        if (maxH > 0) {
          group.forEach(function (el) { el.style.minHeight = Math.ceil(maxH) + "px"; });
        }
      });
    }

    function layoutMergeArrows(mergeStage, tails, mergeTarget, mColor) {
      $$(".zz-dyn-conn", mergeStage).forEach(function (n) { n.remove(); });
      var mRect = mergeStage.getBoundingClientRect();
      if (mRect.width < 20 || mRect.height < 16) return;
      var mMetrics = readArrowMetrics(mergeStage);
      var tRect = mergeTarget.getBoundingClientRect();
      var tCenter = tRect.width > 0 ? ((tRect.left + tRect.width / 2) - mRect.left) : (mRect.width / 2);

      var validTails = [];
      tails.forEach(function (tail) {
        var bRect = tail.getBoundingClientRect();
        if (bRect.width > 0) {
          var bottomY = bRect.bottom;
          if (tail.classList.contains("br-card") && tail.parentElement && tail.parentElement.classList.contains("br-step")) {
            var subl = $(".br-sublist", tail.parentElement);
            if (subl) {
              var slRect = subl.getBoundingClientRect();
              if (slRect.height > 0 && slRect.bottom > bottomY) bottomY = slRect.bottom;
            }
          }
          validTails.push({
            bx: (bRect.left + bRect.width / 2) - mRect.left,
            by: (bottomY - mRect.top) + 4
          });
        }
      });
      validTails.sort(function (a, b) { return a.bx - b.bx; });
      var nTails = validTails.length;
      if (!nTails) return;
      var usableW = tRect.width > 0 ? Math.min(tRect.width * 0.78, Math.max(0, (nTails - 1) * 44)) : 0;
      var spacing = nTails > 1 ? (usableW / (nTails - 1)) : mMetrics.h;
      var maxHead = nTails > 1 ? Math.max(10, Math.min(mMetrics.head, spacing * 0.85)) : mMetrics.head;
      var targetY = mRect.height - 2;

      validTails.forEach(function (pt, ti) {
        var tx = nTails <= 1
          ? tCenter
          : (tCenter - usableW / 2 + (usableW * ti) / (nTails - 1));
        /* If this branch ended high above mergeStage (asymmetric sibling columns), drop vertically inside its
           OWN column down to y=2 first so the diagonal convergence arrow NEVER crosses taller sibling cards! */
        var fanStartY = pt.by;
        if (pt.by < -6) {
          makeVerticalDropStem(mergeStage, pt.bx, pt.by, 4, mColor);
          fanStartY = 2;
        }
        makeStraightArrow(mergeStage, pt.bx, fanStartY, tx, targetY, mColor, mMetrics, maxHead);
      });
    }

    function layoutForkGroup(group) {
      var stage = null;
      var childrenWrap = null;
      var parentBox = null;
      for (var i = 0; i < group.children.length; i++) {
        var ch = group.children[i];
        if (ch.classList.contains("zz-fork-stage")) stage = ch;
        else if (ch.classList.contains("zz-fork-children")) childrenWrap = ch;
        else if (ch.classList.contains("zz-fork-parent")) parentBox = $(".slot-box", ch) || ch;
      }
      if (!parentBox && group.classList.contains("zz-fork-sub")) {
        var stepEl = group.closest(".br-step");
        if (stepEl) {
          for (var si = 0; si < stepEl.children.length; si++) {
            if (stepEl.children[si].classList.contains("br-card")) {
              parentBox = stepEl.children[si];
              break;
            }
          }
        }
        if (!parentBox) {
          var prev = group.previousElementSibling;
          if (prev) parentBox = $(".slot-box", prev) || prev;
        }
      }
      if (!stage || !childrenWrap) return;
      $$(".zz-dyn-conn", stage).forEach(function (n) { n.remove(); });
      var cols = Array.prototype.slice.call(childrenWrap.children);
      if (!cols.length) return;

      if (!group.classList.contains("zz-fork-sub")) {
        syncStepLevels(cols);
      }

      var sRect = stage.getBoundingClientRect();
      if (sRect.width < 20 || sRect.height < 16) return;
      var metrics = readArrowMetrics(stage);

      var px = sRect.width / 2;
      if (parentBox) {
        var pRect = parentBox.getBoundingClientRect();
        if (pRect.width > 0) px = (pRect.left + pRect.width / 2) - sRect.left;
      }
      var stemColor = stage.getAttribute("data-stem-color") || "wood";
      var stemLabel = stage.getAttribute("data-stem-label") || "";
      var metas = $$(".zz-fork-meta", stage);

      var vy = Math.round(sRect.height * (stemLabel ? 0.44 : 0.38));
      makeStraightArrow(stage, px, 2, px, vy, stemColor, metrics);
      if (stemLabel) {
        var stemEl = makeEdgeLabel(stage, px + 14, (2 + vy) / 2, stemLabel, "zz-stem-lbl");
        if (stemEl) {
          var sr = stemEl.getBoundingClientRect();
          if (sr.right > sRect.right - 4) {
            stemEl.style.left = Math.max(4, px - sr.width - 14).toFixed(1) + "px";
          }
        }
      }

      var placedEdgeLabels = [];
      cols.forEach(function (col, idx) {
        var head = $(".zz-branch-head", col) || col;
        var cRect = head.getBoundingClientRect();
        if (cRect.width <= 0) return;
        var cx = (cRect.left + cRect.width / 2) - sRect.left;
        var cy = sRect.height - 2;
        var meta = metas[idx];
        var colName = (meta && meta.getAttribute("data-color")) || stemColor;
        var edgeLbl = (meta && meta.getAttribute("data-edge-label")) || "";
        makeStraightArrow(stage, px, vy, cx, cy, colName, metrics);
        if (edgeLbl) {
          var dx = cx - px;
          var dy = cy - vy;
          var mx = px + dx * 0.48;
          var my = vy + dy * 0.48;
          var leftAligned = Math.abs(dx) < 12;
          var lx = leftAligned ? (mx + 14) : mx;
          var ly = leftAligned ? my : (my + 16);
          var lblEl = makeEdgeLabel(stage, lx, ly, edgeLbl, leftAligned ? "zz-stem-lbl" : "");
          if (lblEl) {
            placedEdgeLabels.push({ el: lblEl, x: lx, y: ly, text: edgeLbl, leftAligned: leftAligned });
          }
        }
      });
      placeAndAvoidLabels(stage, sRect, placedEdgeLabels);

      /* Mid-branch sub-fork convergence stages (data-sub-merge="1"): connect mid-step @sub leaves to next step */
      $$('.zz-merge-stage[data-sub-merge="1"]', childrenWrap).forEach(function (subMerge) {
        var prevStep = subMerge.previousElementSibling;
        var nextEl = subMerge.nextElementSibling;
        if (nextEl && nextEl.classList.contains("br-fallback-merge")) nextEl = nextEl.nextElementSibling;
        var nextCard = nextEl ? ($(".br-card", nextEl) || nextEl) : null;
        if (prevStep && nextCard) {
          var subTails = $$('[data-sub-tail="1"]', prevStep);
          if (subTails.length) {
            layoutMergeArrows(subMerge, subTails, nextCard, subMerge.getAttribute("data-stem-color") || "wood");
          }
        }
      });

      /* Optional bottom convergence stage (@merge): connect ALL terminal boxes cleanly without crossing sibling cards */
      var mergeStage = null;
      var mergeTarget = null;
      for (var k = 0; k < group.children.length; k++) {
        var ch2 = group.children[k];
        if (ch2.classList.contains("zz-merge-stage")) mergeStage = ch2;
        else if (ch2.classList.contains("zz-merge-target")) mergeTarget = $(".slot-box", ch2) || ch2;
      }
      if (mergeStage && mergeTarget) {
        var tails = $$('[data-merge-tail="1"]', childrenWrap);
        if (!tails.length) {
          tails = cols.map(function (col) {
            var boxes = $$(".slot-box", col);
            return boxes.length ? boxes[boxes.length - 1] : col;
          });
        }
        layoutMergeArrows(mergeStage, tails, mergeTarget, mergeStage.getAttribute("data-stem-color") || "wood");
      }
    }

    function layoutAllBranches() {
      /* Layout nested sub-forks first so outer @merge sees final heights */
      var allGroups = $$(".zz-fork-group");
      allGroups.forEach(function (g) {
        if (g.classList.contains("zz-fork-sub")) layoutForkGroup(g);
      });
      allGroups.forEach(function (g) {
        if (!g.classList.contains("zz-fork-sub")) layoutForkGroup(g);
      });
    }

    var branchRaf = 0;
    function scheduleBranchLayout() {
      if (branchRaf) return;
      branchRaf = requestAnimationFrame(function () {
        branchRaf = 0;
        layoutAllBranches();
      });
    }

    layoutAllBranches();
    window.addEventListener("resize", scheduleBranchLayout);
    window.addEventListener("beforeprint", layoutAllBranches);
    window.addEventListener("afterprint", scheduleBranchLayout);
    if (window.matchMedia) {
      var printMq = window.matchMedia("print");
      if (printMq && printMq.addEventListener) {
        printMq.addEventListener("change", layoutAllBranches);
      }
    }
    if (sbToggle) sbToggle.addEventListener("click", function () { setTimeout(scheduleBranchLayout, 60); });
    if (typeof ResizeObserver !== "undefined") {
      var bro = new ResizeObserver(scheduleBranchLayout);
      branchDiagrams.forEach(function (d) { bro.observe(d); });
    }
    if (document.fonts && document.fonts.ready) {
      document.fonts.ready.then(scheduleBranchLayout);
    }
  }

  document.documentElement.setAttribute("data-hb-ready", "1");
})();
