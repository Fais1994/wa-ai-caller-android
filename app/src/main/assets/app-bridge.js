// Android app version of bridge.js: same logic, but talks to the native app through the
// 'waaiNative' message channel instead of a Chrome extension port.
(function () {
  if (typeof waaiNative === 'undefined' || window.__waaiBridged) return;
  window.__waaiBridged = true;
  window.__waaiNoPanel = true;
  const listeners = [];
  waaiNative.onmessage = (e) => {
    let m; try { m = JSON.parse(e.data); } catch (err) { return; }
    listeners.forEach((f) => f(m));
  };
  const port = {
    postMessage: (m) => waaiNative.postMessage(JSON.stringify(m)),
    onMessage: { addListener: (f) => listeners.push(f) },
    onDisconnect: { addListener() {} },
  };
  const chrome = { runtime: { connect: () => port } };
// Isolated-world content script: relays between the page hook and the background
// worker, and (in the main WhatsApp window) draws the "AI Caller" control panel.
(() => {
  const TAG_IN = 'waai-page';
  const TAG_OUT = 'waai-bridge';
  const isTop = window.top === window;
  let port = null;
  let root = null; // panel element (main window only)
  let state = { armed: false, status: 'Idle', transcript: [], brief: '' };

  const toPage = (type, payload = {}) => window.postMessage({ source: TAG_OUT, type, ...payload }, '*');

  function connect() {
    try {
      port = chrome.runtime.connect({ name: 'waai' });
    } catch (e) {
      return; // extension was reloaded; this page needs a refresh
    }
    port.onMessage.addListener(onBg);
    port.onDisconnect.addListener(() => { port = null; setTimeout(connect, 1000); });
    send({ type: 'hello', top: isTop, url: location.href });
  }
  const send = (m) => { if (port) { try { port.postMessage(m); } catch (e) { /* reconnecting */ } } };

  function onBg(m) {
    switch (m.type) {
      case 'state':
        state = m.state;
        toPage('armed', { value: state.armed, monitor: state.monitor });
        render();
        break;
      case 'ai-audio':
        toPage('ai-audio', { b64: m.b64 });
        break;
      case 'ai-interrupt':
        toPage('ai-interrupt');
        break;
      case 'end-call':
        toPage('end-call');
        break;
      case 'tab-stream':
        toPage('tab-stream', { streamId: m.streamId });
        break;
    }
  }

  window.addEventListener('message', (ev) => {
    if (ev.source !== window || !ev.data || ev.data.source !== TAG_IN) return;
    const { source, ...m } = ev.data;
    send(m); // call-started, mic-audio, remote-audio-found, call-ended, error
  });

  connect();

  // ---------------- answer detection ----------------
  // WhatsApp shows a ticking call timer (0:00, 0:01, ...) only once the other person
  // picks up. When a timer ticks while the AI is armed, tell the AI to start talking,
  // because people often answer without a clear "hello".
  const seenTimers = new WeakMap();
  setInterval(() => {
    if (!state.armed || !document.body) return;
    const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
    let n;
    while ((n = walker.nextNode())) {
      const t = n.nodeValue.trim();
      if (!/^\d{1,2}:\d{2}$/.test(t)) continue;
      const holder = n.parentNode; // text nodes may be replaced on each tick; the element stays
      if (!holder) continue;
      const prev = seenTimers.get(holder);
      seenTimers.set(holder, t);
      if (prev !== undefined && prev !== t) { send({ type: 'call-answered' }); return; }
    }
  }, 400);

  // ---------------- panel (main window only) ----------------
  if (!isTop || window.__waaiNoPanel) return; // the Android app draws its own controls

  function el(tag, attrs = {}, text) {
    const e = document.createElement(tag);
    Object.entries(attrs).forEach(([k, v]) => e.setAttribute(k, v));
    if (text) e.textContent = text;
    return e;
  }

  function build() {
    if (root || !document.body) return;
    root = el('div', { id: 'waai-panel', 'aria-label': 'AI Caller panel' });
    const css = el('style');
    css.textContent = `
      #waai-panel{position:fixed;right:16px;bottom:16px;z-index:2147483647;width:320px;background:#111b21;color:#e9edef;
        font:13px/1.4 system-ui,sans-serif;border:1px solid #2a3942;border-radius:10px;box-shadow:0 6px 24px rgba(0,0,0,.4)}
      #waai-panel header{display:flex;justify-content:space-between;align-items:center;padding:8px 10px;cursor:pointer;font-weight:600}
      #waai-panel .body{padding:0 10px 10px}
      #waai-panel.collapsed .body{display:none}
      #waai-panel textarea{width:100%;box-sizing:border-box;height:90px;background:#202c33;color:#e9edef;border:1px solid #2a3942;border-radius:6px;padding:6px;resize:vertical}
      #waai-panel button{margin:6px 6px 0 0;padding:5px 9px;border:0;border-radius:6px;background:#00a884;color:#111b21;font-weight:600;cursor:pointer}
      #waai-panel button.secondary{background:#2a3942;color:#e9edef}
      #waai-panel #waai-status{margin-top:8px;color:#8696a0}
      #waai-panel #waai-transcript{margin-top:8px;max-height:180px;overflow:auto;background:#0b141a;border-radius:6px;padding:6px;white-space:pre-wrap}
      #waai-panel .dot{display:inline-block;width:8px;height:8px;border-radius:50%;margin-right:6px;background:#8696a0}
      #waai-panel.armed .dot{background:#00a884}`;
    const header = el('header', { id: 'waai-header' });
    header.append(el('span', {}, ''), el('span', { id: 'waai-toggle' }, '–'));
    header.firstChild.append(el('span', { class: 'dot' }), document.createTextNode('AI Caller'));
    const body = el('div', { class: 'body' });
    const brief = el('textarea', { id: 'waai-brief', placeholder: 'Brief for the AI: who you are calling, the goal, tone, language, anything it must not say…' });
    const arm = el('button', { id: 'waai-arm' }, 'Arm AI for next call');
    const disarm = el('button', { id: 'waai-disarm', class: 'secondary' }, 'Disarm');
    const speak = el('button', { id: 'waai-speak', class: 'secondary' }, 'AI: speak now');
    const end = el('button', { id: 'waai-end', class: 'secondary' }, 'End AI');
    const copy = el('button', { id: 'waai-copy', class: 'secondary' }, 'Copy transcript');
    const status = el('div', { id: 'waai-status', role: 'status' }, 'Idle');
    const tx = el('div', { id: 'waai-transcript', 'aria-label': 'AI call transcript' });
    body.append(brief, arm, disarm, speak, end, copy, status, tx);
    root.append(css, header, body);
    document.body.appendChild(root);

    header.addEventListener('click', () => root.classList.toggle('collapsed'));
    arm.addEventListener('click', () => send({ type: 'arm', brief: brief.value.trim() }));
    disarm.addEventListener('click', () => send({ type: 'disarm' }));
    speak.addEventListener('click', () => send({ type: 'speak-now' }));
    end.addEventListener('click', () => send({ type: 'end-ai' }));
    copy.addEventListener('click', () => navigator.clipboard.writeText(transcriptText()).catch(() => {}));
    brief.addEventListener('input', () => { brief.dataset.dirty = '1'; });
    render();
  }

  function transcriptText() {
    return (state.transcript || []).map((t) => `${t.who === 'ai' ? 'AI' : 'Them'}: ${t.text}`).join('\n');
  }

  function render() {
    if (!root) return;
    root.classList.toggle('armed', !!state.armed);
    let status = state.status || (state.armed ? 'Armed' : 'Idle');
    if (state.armed && (state.inLevel || state.aiChunks)) {
      const lvl = Math.min(10, Math.round((state.inLevel || 0) * 60));
      status += ` | Hearing: ${'▮'.repeat(lvl)}${'▯'.repeat(10 - lvl)} | AI audio chunks: ${state.aiChunks || 0}`;
    }
    root.querySelector('#waai-status').textContent = status;
    const brief = root.querySelector('#waai-brief');
    if (!brief.dataset.dirty && state.brief && !brief.value) brief.value = state.brief;
    const tx = root.querySelector('#waai-transcript');
    tx.textContent = transcriptText() || '(transcript appears here during the call)';
    tx.scrollTop = tx.scrollHeight;
  }

  const tryBuild = () => { build(); if (!root) setTimeout(tryBuild, 500); };
  // WhatsApp sometimes re-renders the page; put the panel back if it gets removed.
  setInterval(() => { if (root && document.body && !document.body.contains(root)) document.body.appendChild(root); }, 2000);
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', tryBuild);
  else tryBuild();
})();

})();
