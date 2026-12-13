/* Anki2 アプリ(WebView)で、ブラウザにはあって WebView にないものを、端末の機能で埋める。
   どのフレーム(カードの iframe も)でも、ページの最初に動く。 */
(function () {
  var A = window.A2App;
  if (!A || window.__a2shim) return;
  window.__a2shim = 1;
  var fire = function (target, type, props) {
    var e = new Event(type);
    if (props) for (var k in props) { try { Object.defineProperty(e, k, { value: props[k] }); } catch (x) {} }
    try { target.dispatchEvent(e); } catch (x) {}
    var h = target['on' + type];
    if (typeof h === 'function') { try { h.call(target, e); } catch (x) { setTimeout(function () { throw x; }); } }
  };

  /* ── 読み上げ(speechSynthesis)→ 端末の読み上げ(TextToSpeech) ── */
  function Utterance(text) {
    var t = new EventTarget();
    t.text = text == null ? '' : String(text); t.lang = ''; t.voice = null; t.rate = 1; t.pitch = 1; t.volume = 1;
    t.onstart = t.onend = t.onerror = t.onboundary = t.onpause = t.onresume = t.onmark = null;
    return t;
  }
  var syn = new EventTarget(), queue = [], voices = [], timer = null;
  syn.onvoiceschanged = null;
  syn.getVoices = function () { return voices.slice(); };
  syn.speak = function (u) {
    var lang = u.lang || (u.voice && u.voice.lang) || '';
    var id = A.ttsSpeak(String(u.text || ''), lang, u.voice ? String(u.voice.voiceURI || '') : '', +u.rate || 1, +u.pitch || 1);
    queue.push({ id: id, u: u, st: 'pending' });
    if (!timer) timer = setInterval(tick, 60);
  };
  function tick() {
    for (var i = 0; i < queue.length; i++) {
      var x = queue[i], st = A.ttsState(x.id);
      if (st === 'speaking' && x.st === 'pending') { x.st = 'speaking'; fire(x.u, 'start'); }
      else if (st === 'done' || st === 'error' || st === 'gone') {
        if (x.st === 'pending') fire(x.u, 'start');
        queue.splice(i--, 1);
        if (st === 'error') fire(x.u, 'error', { error: 'synthesis-failed' }); else fire(x.u, 'end');
      }
    }
    if (!queue.length) { clearInterval(timer); timer = null; }
  }
  syn.cancel = function () { A.ttsCancel(); };
  syn.pause = function () {}; syn.resume = function () {};
  Object.defineProperty(syn, 'speaking', { get: function () { return queue.length > 0; } });
  Object.defineProperty(syn, 'pending', { get: function () { return queue.length > 1; } });
  Object.defineProperty(syn, 'paused', { get: function () { return false; } });
  (function loadVoices(n) {
    var L = []; try { L = JSON.parse(A.ttsVoices() || '[]'); } catch (e) {}
    if (L.length) {
      voices = L.map(function (v) { return { name: v.name, lang: v.lang, voiceURI: v.name, localService: !!v.local, 'default': false }; });
      fire(syn, 'voiceschanged');
    } else if (n < 60) setTimeout(function () { loadVoices(n + 1); }, 400);
  })(0);
  try { Object.defineProperty(window, 'speechSynthesis', { value: syn, configurable: true, writable: true }); } catch (e) { window.speechSynthesis = syn; }
  try { Object.defineProperty(window, 'SpeechSynthesisUtterance', { value: Utterance, configurable: true, writable: true }); } catch (e) { window.SpeechSynthesisUtterance = Utterance; }

  /* ── 声の聞き取り(SpeechRecognition)→ 端末の聞き取り(SpeechRecognizer) ── */
  function Recognition() {
    var r = new EventTarget();
    r.lang = ''; r.continuous = false; r.interimResults = false; r.maxAlternatives = 1;
    r.onstart = r.onend = r.onresult = r.onerror = r.onspeechstart = r.onspeechend = r.onaudiostart = r.onaudioend = r.onsoundstart = r.onsoundend = r.onnomatch = null;
    var id = 0, t = null, results = [];
    r.start = function () {
      if (id) throw new DOMException('already started', 'InvalidStateError');
      results = [];
      id = A.sttStart(r.lang || navigator.language || 'ja-JP', !!r.interimResults, r.maxAlternatives || 1);
      t = setInterval(function () {
        var ev = []; try { ev = JSON.parse(A.sttPoll(id) || '[]'); } catch (e) {}
        ev.forEach(function (x) {
          if (x.type === 'start') { fire(r, 'start'); fire(r, 'audiostart'); }
          else if (x.type === 'speechstart') { fire(r, 'soundstart'); fire(r, 'speechstart'); }
          else if (x.type === 'speechend') { fire(r, 'speechend'); fire(r, 'soundend'); }
          else if (x.type === 'result') {
            var res = (x.alts || []).map(function (s, i) { return { transcript: s, confidence: (x.conf && x.conf[i]) || 0 }; });
            res.isFinal = !!x.final; res.item = function (i) { return res[i]; };
            results[0] = res;
            var list = results.slice(); list.item = function (i) { return list[i]; };
            fire(r, 'result', { results: list, resultIndex: 0 });
          }
          else if (x.type === 'error') fire(r, 'error', { error: x.error, message: x.error });
          else if (x.type === 'end') { clearInterval(t); t = null; id = 0; fire(r, 'audioend'); fire(r, 'end'); }
        });
      }, 80);
    };
    r.stop = function () { if (id) A.sttStop(id); };
    r.abort = function () { if (id) A.sttAbort(id); };
    return r;
  }
  try { Object.defineProperty(window, 'SpeechRecognition', { value: Recognition, configurable: true, writable: true }); } catch (e) {}
  try { Object.defineProperty(window, 'webkitSpeechRecognition', { value: Recognition, configurable: true, writable: true }); } catch (e) {}

  /* ── 画面を消さない(wakeLock)・振動・コピー ── */
  try {
    Object.defineProperty(navigator, 'wakeLock', { configurable: true, value: { request: function () {
      A.keepAwake(true);
      var s = new EventTarget(); s.type = 'screen'; s.released = false; s.onrelease = null;
      s.release = function () { if (!s.released) { s.released = true; A.keepAwake(false); fire(s, 'release'); } return Promise.resolve(); };
      return Promise.resolve(s);
    } } });
  } catch (e) {}
  try { navigator.vibrate = function (p) { try { A.vibrate(JSON.stringify(p)); } catch (e) {} return true; }; } catch (e) {}
  try {
    var cb = navigator.clipboard || {};
    cb.writeText = function (t) { A.copy(String(t == null ? '' : t)); return Promise.resolve(); };
    if (!navigator.clipboard) Object.defineProperty(navigator, 'clipboard', { value: cb, configurable: true });
  } catch (e) {}

  /* ── 印刷 → 端末の印刷(PDF に保存もできる) ── */
  window.print = function () { A.print('<!DOCTYPE html>' + document.documentElement.outerHTML, document.title || 'Anki2'); };

  /* ── 書き出し(<a download> の blob: / data:)→ 端末の「ダウンロード」に保存 ── */
  function save(href, name) {
    fetch(href).then(function (r) { return r.blob(); }).then(function (b) {
      var id = A.dlBegin(name || 'download', b.type || 'application/octet-stream'), CH = 512 * 1024, pos = 0;
      (function next() {
        if (pos >= b.size) { A.dlEnd(id); return; }
        var fr = new FileReader();
        fr.onload = function () { A.dlChunk(id, String(fr.result).split(',')[1] || ''); pos += CH; next(); };
        fr.onerror = function () { A.dlFail(id); };
        fr.readAsDataURL(b.slice(pos, pos + CH));
      })();
    }).catch(function () { A.toast('保存できなかった'); });
  }
  var isLocal = function (a) { return a && a.hasAttribute && a.hasAttribute('download') && /^(blob:|data:)/.test(a.href || ''); };
  var origClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () { if (isLocal(this)) { save(this.href, this.getAttribute('download')); return; } return origClick.call(this); };
  document.addEventListener('click', function (e) {
    var a = e.target && e.target.closest && e.target.closest('a[download]');
    if (isLocal(a)) { e.preventDefault(); e.stopPropagation(); save(a.href, a.getAttribute('download')); }
  }, true);

  /* ── 上下のバーの色を、アプリの背景に合わせる(いちばん上のフレームだけ) ── */
  if (window.top === window) {
    var last = '';
    var report = function () {
      var els = [document.body, document.documentElement], c = '';
      for (var i = 0; i < els.length; i++) { if (!els[i]) continue; var v = getComputedStyle(els[i]).backgroundColor; if (v && !/rgba\(0, 0, 0, 0\)|transparent/.test(v)) { c = v; break; } }
      if (c && c !== last) { last = c; A.setBars(c); }
    };
    var hook = function () {
      report();
      try { new MutationObserver(report).observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme', 'class', 'style'] }); } catch (e) {}
      try { matchMedia('(prefers-color-scheme: dark)').addEventListener('change', report); } catch (e) {}
      setInterval(report, 3000);
    };
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', hook); else hook();
  }
})();
