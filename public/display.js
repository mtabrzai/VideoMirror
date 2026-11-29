'use strict';

// VideoMirror TV display page. Connects to the in-TV server over WebSocket,
// shows the room code in the lobby, then renders incoming camera JPEG frames
// on a canvas and plays incoming PCM audio through WebAudio.

(function () {
  var canvas = document.getElementById('view');
  var ctx = canvas.getContext('2d');
  var lobby = document.getElementById('lobby');
  var roomEl = document.getElementById('room');
  var lobbyStatus = document.getElementById('lobby-status');
  var hud = document.getElementById('hud');
  var liveEl = document.getElementById('live');
  var resEl = document.getElementById('res');
  var netEl = document.getElementById('net');
  var camoff = document.getElementById('camoff');

  var ws = null;
  var vw = 0, vh = 0, fps = 0;
  var frames = 0, bytes = 0, lastStat = 0;

  // ----- audio -----
  var AC = window.AudioContext || window.webkitAudioContext;
  var actx = null, audioNext = 0, audioRate = 16000;

  function ensureAudio() {
    if (!AC) return;
    if (!actx) {
      try { actx = new AC(); } catch (e) { return; }
      audioNext = 0;
    }
    if (actx.state === 'suspended') { actx.resume(); }
  }

  function playPcm(ab) {
    if (!actx || ab.byteLength < 2) return;
    var n = ab.byteLength / 2;
    var buf = actx.createBuffer(1, n, audioRate);
    var d = buf.getChannelData(0);
    var dv = new DataView(ab);
    for (var i = 0; i < n; i++) d[i] = dv.getInt16(i * 2, true) / 32768;
    var src = actx.createBufferSource();
    src.buffer = buf;
    src.connect(actx.destination);
    var now = actx.currentTime;
    if (audioNext < now - 0.25) audioNext = now + 0.06; // resync if we fell behind
    var t = Math.max(audioNext, now + 0.06);
    if (t > now + 1.0) return; // drop chunk, way too far ahead
    src.start(t);
    audioNext = t + buf.duration;
  }

  // ----- video -----
  function fitCanvas() {
    canvas.width = window.innerWidth;
    canvas.height = window.innerHeight;
  }
  window.addEventListener('resize', fitCanvas);
  fitCanvas();

  function drawFrame(bmp) {
    var cw = canvas.width, ch = canvas.height;
    var bw = bmp.width, bh = bmp.height;
    if (!bw || !bh) return;
    var s = Math.min(cw / bw, ch / bh);
    var dw = bw * s, dh = bh * s;
    ctx.fillStyle = '#000';
    ctx.fillRect(0, 0, cw, ch);
    ctx.drawImage(bmp, (cw - dw) / 2, (ch - dh) / 2, dw, dh);
    if (bmp.close) bmp.close();
    frames++;
  }

  function onBinary(ab) {
    if (ab.byteLength < 9) return;
    var dv = new DataView(ab);
    var type = dv.getUint8(0);
    var payload = ab.slice(9);
    bytes += ab.byteLength;
    if (type === 1) {
      var blob = new Blob([payload], { type: 'image/jpeg' });
      if (window.createImageBitmap) {
        createImageBitmap(blob).then(drawFrame, function () { /* bad frame, skip */ });
      } else {
        var url = URL.createObjectURL(blob);
        var img = new Image();
        img.onload = function () { drawFrame(img); URL.revokeObjectURL(url); };
        img.src = url;
      }
    } else if (type === 2) {
      playPcm(payload);
    }
  }

  // ----- websocket -----
  function connect() {
    var proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
    ws = new WebSocket(proto + location.host + '/ws');
    ws.binaryType = 'arraybuffer';
    ws.onopen = function () {
      ws.send(JSON.stringify({ t: 'hello', role: 'display' }));
    };
    ws.onmessage = function (ev) {
      if (typeof ev.data === 'string') {
        var m;
        try { m = JSON.parse(ev.data); } catch (e) { return; }
        if (m.t === 'welcome') {
          roomEl.textContent = m.room || '----';
        } else if (m.t === 'peer') {
          if (m.n > 0) {
            lobby.style.display = 'none';
            hud.style.display = 'block';
            camoff.style.display = 'none';
            ensureAudio();
          } else {
            lobbyStatus.textContent = 'Waiting for phone…';
            lobby.style.display = 'flex';
            hud.style.display = 'none';
            camoff.style.display = 'none';
            ctx.fillStyle = '#000';
            ctx.fillRect(0, 0, canvas.width, canvas.height);
          }
        } else if (m.t === 'meta') {
          vw = m.w | 0; vh = m.h | 0; fps = m.fps | 0;
          if (m.ar) audioRate = m.ar | 0;
          resEl.textContent = (vw && vh ? vw + '×' + vh + ' @ ' + fps + 'fps' : '');
        } else if (m.t === 'cam') {
          camoff.style.display = m.on ? 'none' : 'flex';
          if (m.on) ensureAudio();
        } else if (m.t === 'err') {
          lobbyStatus.textContent = m.msg || 'Error';
        }
      } else {
        onBinary(ev.data);
      }
    };
    ws.onclose = function () {
      lobbyStatus.textContent = 'Server connection lost — restarting…';
      setTimeout(connect, 1000);
    };
    ws.onerror = function () { try { ws.close(); } catch (e) {} };
  }

  setInterval(function () {
    var now = Date.now();
    if (lastStat) {
      var dt = (now - lastStat) / 1000;
      if (dt > 0) {
        var kbps = Math.round(bytes * 8 / 1024 / dt);
        var f = Math.round(frames / dt);
        netEl.textContent = f + ' fps · ' + kbps + ' kbit/s';
      }
    }
    frames = 0; bytes = 0; lastStat = now;
  }, 1000);

  connect();
})();
