'use strict';

// VideoMirror browser remote: pairs with the TV via room code, then streams
// camera (JPEG frames) + microphone (PCM) as binary WebSocket messages.

(function () {
  var addrEl = document.getElementById('addr');
  var roomEl = document.getElementById('room');
  var connectBtn = document.getElementById('connect');
  var startBtn = document.getElementById('start');
  var stopBtn = document.getElementById('stop');
  var statusEl = document.getElementById('status');
  var errEl = document.getElementById('err');
  var preview = document.getElementById('preview');

  addrEl.value = location.host && location.hostname !== '' && location.port ? location.host : '';

  var ws = null, stream = null, timer = null, audioProc = null, actx = null;
  var canvas = document.createElement('canvas');
  canvas.width = 640; canvas.height = 480;
  var cctx = canvas.getContext('2d');
  var FPS = 15, VW = 640, VH = 480;

  function setStatus(s) { statusEl.textContent = s; }
  function setErr(s) { errEl.textContent = s || ''; }

  function sendText(o) { if (ws && ws.readyState === 1) ws.send(JSON.stringify(o)); }

  function frameHeader(type, ts, len) {
    var b = new Uint8Array(9 + len);
    b[0] = type;
    var dv = new DataView(b.buffer);
    // 64-bit big-endian timestamp (ms) written as two 32-bit halves
    dv.setUint32(1, Math.floor(ts / 4294967296), false);
    dv.setUint32(5, ts >>> 0, false);
    return b;
  }

  function sendBinary(type, payload) {
    if (!ws || ws.readyState !== 1) return;
    var h = frameHeader(type, Date.now(), payload.byteLength || payload.length);
    var out = new Uint8Array(9 + h.length - 9 + (payload.byteLength || payload.length));
    out.set(h.subarray(0, 9), 0);
    out.set(new Uint8Array(payload.buffer || payload, payload.byteOffset || 0, payload.byteLength || payload.length), 9);
    ws.send(out);
  }

  function connect() {
    setErr('');
    var addr = addrEl.value.trim().replace(/^https?:\/\//, '').replace(/\/$/, '');
    if (!addr) { setErr('Enter the TV address.'); return; }
    var room = roomEl.value.trim().toUpperCase();
    if (room.length !== 4) { setErr('Enter the 4-letter room code shown on the TV.'); return; }
    var hostParts = addr.split(':');
    var host = hostParts[0], port = Number(hostParts[1] || 8080);
    setStatus('Connecting to ' + addr + ' …');
    ws = new WebSocket('ws://' + host + ':' + port + '/ws');
    ws.binaryType = 'arraybuffer';
    ws.onopen = function () { sendText({ t: 'hello', role: 'remote', room: room }); };
    ws.onmessage = function (ev) {
      if (typeof ev.data !== 'string') return;
      var m;
      try { m = JSON.parse(ev.data); } catch (e) { return; }
      if (m.t === 'welcome') {
        setStatus('Paired with TV (room ' + m.room + '). Press START CAMERA.');
        startBtn.disabled = false;
      } else if (m.t === 'err') {
        setErr(m.msg || 'Error');
        setStatus('Not connected.');
        try { ws.close(); } catch (e) {}
      }
    };
    ws.onclose = function () {
      setStatus('Disconnected.');
      startBtn.disabled = true; stopBtn.disabled = true;
      stopCapture();
    };
    ws.onerror = function () { setErr('Connection failed — check the address and Wi-Fi.'); };
  }

  function startCapture() {
    setErr('');
    if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
      setErr('Camera API unavailable here (insecure origin?). Use http://localhost or the VM Camera Android app.');
      return;
    }
    navigator.mediaDevices.getUserMedia({
      video: { width: { ideal: VW }, height: { ideal: VH } },
      audio: { echoCancellation: false, noiseSuppression: false }
    }).then(function (s) {
      stream = s;
      preview.srcObject = s;
      var track = s.getVideoTracks()[0];
      var st = track && track.getSettings ? track.getSettings() : {};
      if (st.width) VW = st.width;
      if (st.height) VH = st.height;
      canvas.width = VW; canvas.height = VH;
      sendText({ t: 'meta', w: VW, h: VH, fps: FPS, ar: actx ? actx.sampleRate : 16000 });
      sendText({ t: 'cam', on: true });
      timer = setInterval(captureFrame, 1000 / FPS);
      startAudio(s);
      startBtn.disabled = true; stopBtn.disabled = false;
      setStatus('Streaming ' + VW + '×' + VH + ' @ ' + FPS + ' fps.');
    }).catch(function (e) {
      setErr('Camera/mic blocked: ' + (e && e.message ? e.message : e) +
        ' — on http:// LAN addresses browsers block this; use the VM Camera app.');
    });
  }

  function captureFrame() {
    if (!stream) return;
    cctx.drawImage(preview, 0, 0, VW, VH);
    canvas.toBlob(function (blob) {
      if (!blob) return;
      blob.arrayBuffer().then(function (ab) { sendBinary(1, ab); });
    }, 'image/jpeg', 0.65);
  }

  function startAudio(s) {
    var AC = window.AudioContext || window.webkitAudioContext;
    if (!AC) return;
    actx = actx || new AC();
    if (actx.state === 'suspended') actx.resume();
    var src = actx.createMediaStreamSource(s);
    var proc = actx.createScriptProcessor(2048, 1, 1);
    var gain = actx.createGain();
    gain.gain.value = 0; // never echo the mic to the speaker
    proc.onaudioprocess = function (ev) {
      var input = ev.inputBuffer.getChannelData(0);
      var n = input.length;
      var pcm = new Int16Array(n);
      for (var i = 0; i < n; i++) {
        var v = Math.max(-1, Math.min(1, input[i]));
        pcm[i] = v < 0 ? v * 32768 : v * 32767;
      }
      sendBinary(2, pcm.buffer);
    };
    src.connect(proc);
    proc.connect(gain);
    gain.connect(actx.destination);
    audioProc = proc;
  }

  function stopCapture() {
    if (timer) { clearInterval(timer); timer = null; }
    if (audioProc) { try { audioProc.disconnect(); } catch (e) {} audioProc = null; }
    if (stream) { stream.getTracks().forEach(function (t) { t.stop(); }); stream = null; }
    preview.srcObject = null;
    if (ws && ws.readyState === 1) sendText({ t: 'cam', on: false });
    startBtn.disabled = ws && ws.readyState === 1 ? false : true;
    stopBtn.disabled = true;
  }

  connectBtn.addEventListener('click', connect);
  startBtn.addEventListener('click', startCapture);
  stopBtn.addEventListener('click', function () { stopCapture(); setStatus('Camera stopped. Paired.'); });
})();
