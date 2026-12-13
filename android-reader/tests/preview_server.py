#!/usr/bin/env python3
"""
Local tablet-landscape preview & real-Chromium E2E verification server for
annotator.js + annotator.css on a real Zhizhi HTML handbook (1280x800).
"""
import http.server
import os
import re
import socketserver

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SAMPLE_HTML = os.path.join(ROOT, "app", "src", "main", "assets", "samples", "sample-isad.html")
READER_DIR = os.path.join(ROOT, "app", "src", "main", "assets", "reader")

MOCK_BRIDGE_JS = r"""
<style>
#zz-harness { position: fixed; bottom: 14px; right: 14px; z-index: 99999; background: #FFFDF9; color: #27221E; border: 1px solid #CCC0AC; border-radius: 10px; padding: 10px 12px; font: 12.5px/1.5 system-ui, sans-serif; box-shadow: 0 6px 20px rgba(0,0,0,0.14); max-width: 390px; }
#zz-harness button { margin: 2px 4px 2px 0; padding: 4px 9px; border-radius: 6px; border: 1px solid #CCC0AC; background: #F3EEE5; cursor: pointer; font-size: 12px; }
#zz-harness button.primary { background: #2C5270; color: #FFFDF9; border-color: #2C5270; }
#zz-e2e-report { margin-top: 8px; white-space: pre-wrap; font-family: ui-monospace, monospace; font-size: 11.5px; max-height: 220px; overflow-y: auto; }
</style>
<script>
(function(){
  var KEY = 'zz-preview-annotations';
  window.__ZZ_BOOK_ID__ = 'preview-isad';
  window.__ZZ_EVENTS__ = [];
  window.ZhizhiBridge = {
    getInitialAnnotations: function() {
      return localStorage.getItem(KEY) || JSON.stringify({version:1, bookId:'preview-isad', highlights:[], strokes:[]});
    },
    saveAnnotations: function(jsonStr) {
      localStorage.setItem(KEY, jsonStr);
      window.__ZZ_EVENTS__.push({type:'save', len: jsonStr.length});
    },
    requestNoteEditor: function(id, exact, note) {
      window.__ZZ_EVENTS__.push({type:'noteEditor', id:id, exact:exact, note:note});
    },
    setEditableFocused: function(f) {
      window.__ZZ_EVENTS__.push({type:'editable', focused:!!f});
    },
    onThemeChanged: function(t) {
      window.__ZZ_EVENTS__.push({type:'theme', theme:t});
    },
    onUndoStateChanged: function(v) {
      window.__ZZ_EVENTS__.push({type:'undo', canUndo:!!v});
    },
    onProgressChanged: function(pct, r, tot, uid, title) {
      window.__ZZ_EVENTS__.push({type:'progress', pct:pct, r:r, tot:tot, uid:uid});
    },
    onAnnotatorReady: function() {
      window.__ZZ_EVENTS__.push({type:'ready'});
    }
  };

  window.addEventListener('DOMContentLoaded', function(){
    var panel = document.createElement('div');
    panel.id = 'zz-harness';
    panel.innerHTML = '<div><strong>Zhizhi E2E Harness</strong></div>'
      + '<div style="margin-top:6px;">'
      + '<button id="zz-run-e2e" class="primary">Run E2E Suite</button>'
      + '<button id="zz-verify-reload">Verify After Reload</button>'
      + '<button id="zz-clear-storage">Reset</button>'
      + '</div><pre id="zz-e2e-report">Ready.</pre>';
    document.body.appendChild(panel);

    var out = document.getElementById('zz-e2e-report');
    function log(line) { out.textContent += '\n' + line; }

    document.getElementById('zz-clear-storage').addEventListener('click', function(){
      localStorage.removeItem(KEY);
      out.textContent = 'Storage cleared.';
    });

    document.getElementById('zz-run-e2e').addEventListener('click', function(){
      out.textContent = 'Running real-DOM E2E suite...';
      var fails = 0;
      function check(name, cond, detail) {
        if (cond) log('[PASS] ' + name + (detail ? ' (' + detail + ')' : ''));
        else { fails++; log('[FAIL] ' + name + (detail ? ' (' + detail + ')' : '')); }
      }
      try {
        localStorage.removeItem(KEY);
        window.ZhizhiReader.loadStateJson(JSON.stringify({version:1, bookId:'preview-isad', highlights:[], strokes:[]}));

        // 1. Find first unit with p > mark.k
        var unit = document.querySelector('article.unit');
        var mark = unit && unit.querySelector('p mark.k');
        check('1_unit_and_mark_found', !!(unit && mark), unit ? unit.getAttribute('data-uid') : 'none');

        var lenBefore = window.ZhizhiReader._internals.collectTextNodes(unit).text.length;

        // 2. Cross-tag selection spanning before mark.k into mark.k
        var prevText = mark.previousSibling;
        while (prevText && prevText.nodeType !== 3) prevText = prevText.previousSibling;
        var markText = mark.firstChild;
        while (markText && markText.nodeType !== 3) markText = markText.firstChild;
        var r = document.createRange();
        if (prevText && prevText.nodeValue.length >= 3) {
          r.setStart(prevText, Math.max(0, prevText.nodeValue.length - 3));
        } else {
          r.setStart(markText, 0);
        }
        r.setEnd(markText, Math.min(markText.nodeValue.length, 6));
        var sel = window.getSelection();
        sel.removeAllRanges();
        sel.addRange(r);

        var okHl = window.ZhizhiReader.highlightSelection('highlight', 'yellow', false);
        var spans = unit.querySelectorAll('span.zz-hl');
        var markStillInDom = document.contains(mark) && mark.tagName === 'MARK';
        var lenAfterHl = window.ZhizhiReader._internals.collectTextNodes(unit).text.length;
        check('2_cross_tag_highlight', okHl && spans.length >= 1 && markStillInDom, 'spans=' + spans.length);
        check('3_offset_invariance_after_hl', lenBefore === lenAfterHl, lenBefore + '===' + lenAfterHl);

        // 3. Save note & check CSS-only note badge offset invariance
        var aid = window.ZhizhiReader.getState().highlights[0].id;
        var okNote = window.ZhizhiReader.saveNote(aid, '平板横屏跨标签批注测试');
        var lenAfterNote = window.ZhizhiReader._internals.collectTextNodes(unit).text.length;
        var hasNoteAttr = unit.querySelector('span.zz-hl[data-zz-has-note="1"]') !== null;
        check('4_note_and_invariance', okNote && hasNoteAttr && lenBefore === lenAfterNote, 'len=' + lenAfterNote);

        // 4. Recite mode click protection
        document.getElementById('btn-recite').click();
        var reciteOn = document.body.classList.contains('recite');
        var spanInsideMark = mark.querySelector('span.zz-hl') || mark;
        spanInsideMark.click();
        var markShown = mark.classList.contains('show');
        var popHiddenInRecite = !document.querySelector('.zz-pop') || document.querySelector('.zz-pop').hidden;
        document.getElementById('btn-recite').click();
        check('5_recite_mode_safe', reciteOn && markShown && popHiddenInRecite, 'shown=' + markShown);

        // 5. Click span outside mark.k -> popover opens -> switch to underline
        var outsideSpan = null;
        var allHl = unit.querySelectorAll('span.zz-hl');
        for (var i = 0; i < allHl.length; i++) {
          if (!allHl[i].closest('mark.k')) { outsideSpan = allHl[i]; break; }
        }
        (outsideSpan || allHl[0]).click();
        var pop = document.querySelector('.zz-pop');
        var popVisible = !!(pop && !pop.hidden);
        var ulBtn = pop && pop.querySelector('[data-s="underline"]');
        if (ulBtn) ulBtn.click();
        var isUnderline = !!unit.querySelector('span.zz-hl.zz-style-underline');
        check('6_popover_and_underline', popVisible && isUnderline, 'pop=' + popVisible);

        // 6. Scroll unit into view & simulate stylus SVG stroke
        unit.scrollIntoView({ behavior: 'instant', block: 'start' });
        window.ZhizhiReader.setTool({ mode: 'draw', inkColor: 'red', inkWidth: 3.0, touchMarkup: true });
        var ur = unit.getBoundingClientRect();
        var sx = ur.left + 80, sy = ur.top + 140;
        var pTarget = document.elementFromPoint(sx, sy) || unit;
        pTarget.dispatchEvent(new PointerEvent('pointerdown', { bubbles: true, cancelable: true, pointerId: 7, pointerType: 'pen', clientX: sx, clientY: sy }));
        for (var k = 1; k <= 5; k++) {
          document.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, cancelable: true, pointerId: 7, pointerType: 'pen', clientX: sx + k * 35, clientY: sy + (k % 2 === 0 ? 18 : -10) }));
        }
        document.dispatchEvent(new PointerEvent('pointerup', { bubbles: true, pointerId: 7, pointerType: 'pen', clientX: sx + 175, clientY: sy + 8 }));
        var svgPath = unit.querySelector('svg.zz-ink-layer path');
        var strokeCount = window.ZhizhiReader.getState().strokes.length;
        check('7_stylus_svg_stroke', !!svgPath && strokeCount === 1, 'strokes=' + strokeCount);

        // 7. Theme sync event
        document.getElementById('btn-theme').click();
        var themeEv = window.__ZZ_EVENTS__.some(function(e){ return e.type === 'theme'; });
        check('8_theme_bridge_event', themeEv);

        // Return to browse mode so highlight is cleanly visible
        window.ZhizhiReader.setTool({ mode: 'browse' });
        log(fails === 0 ? '\nE2E_SUITE_PASSED' : '\nE2E_SUITE_FAILED (' + fails + ')');
      } catch (err) {
        log('EXCEPTION: ' + (err && err.stack ? err.stack : err));
      }
    });

    document.getElementById('zz-verify-reload').addEventListener('click', function(){
      var hl = document.querySelectorAll('span.zz-hl.zz-style-underline[data-zz-has-note="1"]').length;
      var st = document.querySelectorAll('svg.zz-ink-layer path').length;
      var stLen = window.ZhizhiReader.getState().strokes.length;
      var hlLen = window.ZhizhiReader.getState().highlights.length;
      out.textContent = 'After reload:\n'
        + 'restored_hl_spans=' + hl + ' (state=' + hlLen + ')\n'
        + 'restored_svg_paths=' + st + ' (state=' + stLen + ')\n'
        + ((hl >= 1 && st === 1 && hlLen === 1 && stLen === 1) ? 'RELOAD_VERIFY_PASSED' : 'RELOAD_VERIFY_FAILED');
      if (hl >= 1) {
        window.ZhizhiReader.scrollToAnnotation(window.ZhizhiReader.getState().highlights[0].id);
      }
    });
  });
})();
</script>
"""


class Handler(http.server.BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def do_GET(self):
        if self.path in ("/", "/index.html"):
            html = open(SAMPLE_HTML, "r", encoding="utf-8").read()
            css_tag = '<link rel="stylesheet" href="/reader/annotator.css">'
            js_tag = MOCK_BRIDGE_JS + '<script src="/reader/annotator.js" defer></script>'
            html = re.sub(r"</head\s*>", lambda m: css_tag + m.group(0), html, count=1, flags=re.I)
            html = re.sub(r"</body\s*>", lambda m: js_tag + m.group(0), html, count=1, flags=re.I)
            data = html.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        elif self.path == "/reader/annotator.css":
            self._serve_file(os.path.join(READER_DIR, "annotator.css"), "text/css; charset=utf-8")
        elif self.path == "/reader/annotator.js":
            self._serve_file(os.path.join(READER_DIR, "annotator.js"), "application/javascript; charset=utf-8")
        else:
            self.send_response(404)
            self.end_headers()

    def _serve_file(self, path, mime):
        data = open(path, "rb").read()
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


if __name__ == "__main__":
    socketserver.TCPServer.allow_reuse_address = True
    with socketserver.TCPServer(("127.0.0.1", 8791), Handler) as httpd:
        print("PREVIEW_READY http://127.0.0.1:8791/", flush=True)
        httpd.serve_forever()
