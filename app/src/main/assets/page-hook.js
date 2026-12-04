// Runs in the WhatsApp Web page itself (MAIN world), before WhatsApp's own code.
// While the AI is armed it:
//   1. hands WhatsApp an AI-generated audio track instead of your microphone,
//   2. taps the other person's audio and streams it (16 kHz PCM) to the extension,
//   3. plays the AI's replies (24 kHz PCM) into that track.
(() => {
  if (window.__waaiHooked) return;
  window.__waaiHooked = true;

  const TAG_IN = 'waai-bridge';
  const TAG_OUT = 'waai-page';
  const log = (...a) => console.debug('[WA-AI]', ...a);

  let armed = false;
  let monitor = true;          // also play the AI voice on this computer's speakers
  let ctx = null;              // AudioContext
  let aiDest = null;           // MediaStreamAudioDestinationNode -> track given to WhatsApp
  let aiMonitorGain = null;
  let aiTrackIssued = false;   // this window handed WhatsApp the AI track
  let nextPlayTime = 0;
  const playing = new Set();
  const tappedTracks = new Set();
  const issuedTrackIds = new Set(); // AI tracks we handed out (never tap our own voice)
  const liveIssued = new Set();
  let hangupTimer = null;
  // WhatsApp re-requests the mic several times during a call; only treat it as a
  // hang-up when none of our tracks has been live for a few seconds.
  function checkHangup() {
    clearTimeout(hangupTimer);
    hangupTimer = setTimeout(() => {
      if (callLive && liveIssued.size === 0) onRemoteEnded('WhatsApp released the microphone');
    }, 4000);
  }
  let tapNodes = [];
  let mixer = null;
  let micMeta = null; // label/settings of the user's real microphone, to dress up the AI track
  let callLive = false;

  const post = (type, payload = {}) => window.postMessage({ source: TAG_OUT, type, ...payload }, '*');

  function ensureAudio() {
    if (!ctx) {
      ctx = new (window.AudioContext || window.webkitAudioContext)({ latencyHint: 'interactive' });
      aiDest = ctx.createMediaStreamDestination();
      aiMonitorGain = ctx.createGain();
      aiMonitorGain.gain.value = monitor ? 1 : 0;
      aiMonitorGain.connect(ctx.destination);
      // A real microphone is never perfectly silent; WhatsApp flags pure zeros as
      // "microphone not working". Add a very faint noise floor (about -66 dBFS).
      const noiseBuf = ctx.createBuffer(1, ctx.sampleRate * 2, ctx.sampleRate);
      const nd = noiseBuf.getChannelData(0);
      for (let i = 0; i < nd.length; i++) nd[i] = (Math.random() * 2 - 1) * 0.0005;
      const noise = ctx.createBufferSource();
      noise.buffer = noiseBuf;
      noise.loop = true;
      noise.connect(aiDest);
      noise.start();
      // one mixer + one processor for everything we hear from the call
      mixer = ctx.createGain();
      const proc = ctx.createScriptProcessor(2048, 1, 1);
      const sink = ctx.createGain();
      sink.gain.value = 0;
      proc.onaudioprocess = onRemoteAudio;
      mixer.connect(proc);
      proc.connect(sink);
      sink.connect(ctx.destination);
    }
    if (ctx.state === 'suspended') ctx.resume().catch(() => {});
    return ctx;
  }

  // ---------- 1. Microphone swap ----------
  const md = navigator.mediaDevices;
  if (md && md.getUserMedia) {
    const origGUM = md.getUserMedia.bind(md);
    window.__waaiOrigGUM = origGUM;
    md.getUserMedia = async function (constraints) {
      if (!armed || !constraints || !constraints.audio) return origGUM(constraints);
      ensureAudio();
      if (!micMeta) {
        // Open the real mic briefly (permission + device checks), copy its details, then release it.
        try {
          const real = await origGUM({ audio: constraints.audio });
          const t = real.getAudioTracks()[0];
          micMeta = { label: t.label, settings: t.getSettings(), caps: t.getCapabilities ? t.getCapabilities() : {}, cons: t.getConstraints() };
          real.getTracks().forEach((x) => x.stop());
        } catch (e) { log('real mic unavailable', e); micMeta = { label: 'Default', settings: {}, caps: {}, cons: {} }; }
      }
      const aiClone = aiDest.stream.getAudioTracks()[0].clone();
      issuedTrackIds.add(aiClone.id);
      liveIssued.add(aiClone);
      try {
        const base = aiClone.getSettings();
        Object.defineProperty(aiClone, 'label', { get: () => micMeta.label });
        aiClone.getSettings = () => ({ ...base, ...micMeta.settings });
        aiClone.getCapabilities = () => micMeta.caps;
        aiClone.getConstraints = () => micMeta.cons;
      } catch (e) { log('could not dress AI track', e); }
      const origStop = aiClone.stop.bind(aiClone);
      aiClone.stop = () => { origStop(); liveIssued.delete(aiClone); checkHangup(); };
      const tracks = [aiClone];
      if (constraints.video) {
        try {
          const v = await origGUM({ video: constraints.video });
          v.getVideoTracks().forEach((t) => tracks.push(t));
        } catch (e) { log('video request failed', e); }
      }
      aiTrackIssued = true;
      if (!callLive) { callLive = true; post('call-started'); }
      log('handed AI audio track to WhatsApp');
      return new MediaStream(tracks);
    };
  }

  // ---------- 2. Tap the other person's audio ----------
  function tapStream(stream, origin) {
    if (!armed || !stream || !stream.getAudioTracks) return;
    const aiTrack = aiDest && aiDest.stream.getAudioTracks()[0];
    const fresh = stream.getAudioTracks().filter(
      (t) => !tappedTracks.has(t.id) && !issuedTrackIds.has(t.id) &&
        (!aiTrack || t.id !== aiTrack.id) && t.readyState === 'live'
    );
    if (!fresh.length) return;
    ensureAudio();
    fresh.forEach((t) => {
      tappedTracks.add(t.id);
      t.addEventListener('ended', () => onRemoteEnded('remote track ended'));
    });
    // Chrome only feeds remote WebRTC audio into Web Audio if a media element also consumes it.
    const keepAlive = new Audio();
    keepAlive.muted = true;
    keepAlive.srcObject = new MediaStream(fresh);
    keepAlive.play().catch(() => {});

    const src = ctx.createMediaStreamSource(new MediaStream(fresh));
    src.connect(mixer);
    tapNodes.push({ src, keepAlive });
    if (!callLive) { callLive = true; post('call-started'); }
    post('remote-audio-found', { origin });
    log('tapping remote audio via', origin);
  }

  function onRemoteAudio(e) {
    if (!armed || !callLive) return;
    const input = e.inputBuffer.getChannelData(0);
    const ratio = ctx.sampleRate / 16000;
    const outLen = Math.floor(input.length / ratio);
    const pcm = new Int16Array(outLen);
    let energy = 0;
    for (let i = 0; i < outLen; i++) {
      const start = Math.floor(i * ratio);
      const end = Math.min(input.length, Math.floor((i + 1) * ratio));
      let sum = 0;
      for (let j = start; j < end; j++) sum += input[j];
      const v = Math.max(-1, Math.min(1, sum / Math.max(1, end - start)));
      energy += v * v;
      pcm[i] = v < 0 ? v * 0x8000 : v * 0x7fff;
    }
    post('mic-audio', { b64: toB64(pcm.buffer), level: Math.sqrt(energy / Math.max(1, outLen)) });
  }

  const OrigPC = window.RTCPeerConnection;
  if (OrigPC) {
    class HookedPC extends OrigPC {
      constructor(...args) {
        super(...args);
        this.addEventListener('track', (e) => {
          if (e.track && e.track.kind === 'audio') tapStream(e.streams[0] || new MediaStream([e.track]), 'peer-connection');
        });
        this.addEventListener('connectionstatechange', () => {
          if (['closed', 'failed'].includes(this.connectionState)) onRemoteEnded('connection ' + this.connectionState);
        });
      }
    }
    window.RTCPeerConnection = HookedPC;
    if (window.webkitRTCPeerConnection) window.webkitRTCPeerConnection = HookedPC;
  }

  const srcObjDesc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'srcObject');
  if (srcObjDesc && srcObjDesc.set) {
    Object.defineProperty(HTMLMediaElement.prototype, 'srcObject', {
      configurable: true,
      enumerable: srcObjDesc.enumerable,
      get() { return srcObjDesc.get.call(this); },
      set(v) {
        srcObjDesc.set.call(this, v);
        try { if (v instanceof MediaStream && !this.muted) tapStream(v, 'media-element'); } catch (e) { /* ignore */ }
      },
    });
  }

  // WhatsApp Web's calls run in its own WebAssembly engine and play the other person's
  // voice through Web Audio straight to the speakers. Mirror anything WhatsApp connects
  // to a speaker output into a stream we can tap.
  const ctxTaps = new WeakMap(); // page AudioContext -> MediaStreamAudioDestinationNode
  const outputTaps = new Set();
  const origConnect = AudioNode.prototype.connect;
  AudioNode.prototype.connect = function (target, ...rest) {
    const result = origConnect.call(this, target, ...rest);
    try {
      if (target instanceof AudioDestinationNode && this.context !== ctx) {
        let tap = ctxTaps.get(this.context);
        if (!tap) {
          tap = this.context.createMediaStreamDestination();
          ctxTaps.set(this.context, tap);
          log('found page audio output, sample rate', this.context.sampleRate);
        }
        origConnect.call(this, tap);
        outputTaps.add(tap);
        if (armed) tapStream(tap.stream, 'audio-output');
      }
    } catch (e) { log('connect hook error', e); }
    return result;
  };

  // Fallback: capture the whole tab's audio (enabled by clicking "Use tab audio" in the panel)
  async function tapTab(streamId) {
    try {
      const gum = window.__waaiOrigGUM || md.getUserMedia.bind(md);
      const s = await gum({ audio: { mandatory: { chromeMediaSource: 'tab', chromeMediaSourceId: streamId } }, video: false });
      // tab capture silences the tab, so replay it locally
      const replay = new Audio();
      replay.srcObject = s;
      replay.play().catch(() => {});
      setMonitor(false); // avoid feeding the AI its own voice
      tapStream(s, 'tab-capture');
    } catch (e) {
      post('error', { message: 'Tab audio capture failed: ' + e.message });
    }
  }

  function onRemoteEnded(reason) {
    if (!callLive) return;
    callLive = false;
    post('call-ended', { reason });
  }

  // ---------- 3. Play the AI's voice ----------
  function playPcm24(b64, rate) {
    ensureAudio();
    const bytes = fromB64(b64);
    const pcm = new Int16Array(bytes.buffer, 0, Math.floor(bytes.byteLength / 2));
    if (!pcm.length) return;
    const buf = ctx.createBuffer(1, pcm.length, rate || 24000);
    const ch = buf.getChannelData(0);
    for (let i = 0; i < pcm.length; i++) ch[i] = pcm[i] / 0x8000;
    const node = ctx.createBufferSource();
    node.buffer = buf;
    node.connect(aiDest);
    node.connect(aiMonitorGain);
    const t = Math.max(ctx.currentTime + 0.02, nextPlayTime);
    node.start(t);
    nextPlayTime = t + buf.duration;
    playing.add(node);
    node.onended = () => playing.delete(node);
  }

  function interrupt() {
    playing.forEach((n) => { try { n.stop(); } catch (e) { /* ignore */ } });
    playing.clear();
    nextPlayTime = 0;
  }

  function setMonitor(on) {
    monitor = on;
    if (aiMonitorGain) aiMonitorGain.gain.value = on ? 1 : 0;
  }

  function clickEndCall() {
    const sel = [
      '[aria-label="End call"]', '[aria-label*="end call" i]', '[aria-label*="hang up" i]',
      '[aria-label*="termina" i]', '[aria-label*="raccrocher" i]',
      '[data-icon="call-end"]', '[data-icon*="end-call"]', '[data-icon*="call-end"]', '[data-icon*="hangup"]',
    ];
    for (const s of sel) {
      const el = document.querySelector(s);
      if (el) {
        (el.closest('button,[role="button"]') || el).click();
        log('clicked end call via', s);
        return true;
      }
    }
    return false;
  }

  function teardown() {
    interrupt();
    tapNodes.forEach(({ src, keepAlive }) => {
      try { src.disconnect(); keepAlive.srcObject = null; } catch (e) { /* ignore */ }
    });
    tapNodes = [];
    tappedTracks.clear();
    aiTrackIssued = false;
    callLive = false;
  }

  // ---------- messages from the extension ----------
  window.addEventListener('message', (ev) => {
    if (ev.source !== window || !ev.data || ev.data.source !== TAG_IN) return;
    const m = ev.data;
    switch (m.type) {
      case 'armed':
        armed = !!m.value;
        if (typeof m.monitor === 'boolean') setMonitor(m.monitor);
        if (!armed) teardown();
        else outputTaps.forEach((t) => tapStream(t.stream, 'audio-output'));
        break;
      case 'ai-audio':
        if (aiTrackIssued || callLive) playPcm24(m.b64, m.rate);
        break;
      case 'ai-interrupt':
        interrupt();
        break;
      case 'end-call':
        clickEndCall();
        break;
      case 'tab-stream':
        tapTab(m.streamId);
        break;
    }
  });

  // ---------- helpers ----------
  function toB64(buf) {
    const u8 = new Uint8Array(buf);
    let s = '';
    for (let i = 0; i < u8.length; i += 0x8000) s += String.fromCharCode.apply(null, u8.subarray(i, i + 0x8000));
    return btoa(s);
  }
  function fromB64(b64) {
    const s = atob(b64);
    const u8 = new Uint8Array(s.length);
    for (let i = 0; i < s.length; i++) u8[i] = s.charCodeAt(i);
    return u8;
  }

  log('hooks installed in', location.href);
})();
