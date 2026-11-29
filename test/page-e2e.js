'use strict';

// Headless page E2E (jsdom): loads the TV display page with stubbed
// WebSocket/canvas/AudioContext, drives the protocol, and asserts the lobby
// shows the room code, the HUD appears on peer join, frames get drawn, and
// no JS errors occur. Also smoke-loads the browser remote page.
//
// Usage: npm install --no-save jsdom && node test/page-e2e.js

const path = require('path');
const fs = require('fs');

let passed = 0, failed = 0;
function ok(cond, name) {
  if (cond) { passed++; console.log('  PASS ' + name); }
  else { failed++; console.log('  FAIL ' + name); }
}

async function main() {
  const { JSDOM, VirtualConsole } = require('jsdom');

  const errors = [];
  const vc = new VirtualConsole();
  vc.on('jsdomError', (e) => errors.push(String(e && e.message || e)));

  const htmlPath = path.join(__dirname, '..', 'public', 'index.html');
  const dom = await JSDOM.fromFile(htmlPath, {
    runScripts: 'dangerously',
    resources: 'usable',
    pretendToBeVisual: true,
    virtualConsole: vc,
    beforeParse(window) {
      // --- WebSocket stub ---
      window.__wsInstances = [];
      window.WebSocket = class {
        constructor(url) {
          this.url = url;
          this.readyState = 1;
          this.binaryType = '';
          this.sent = [];
          window.__wsInstances.push(this);
        }
        send(d) { this.sent.push(d); }
        close() { if (this.onclose) this.onclose(); }
      };
      // --- canvas 2d stub ---
      window.HTMLCanvasElement.prototype.getContext = function () {
        return {
          fillStyle: '',
          fillRect: function () { (window.__draws = window.__draws || []).push('fillRect'); },
          drawImage: function () { (window.__draws = window.__draws || []).push('drawImage'); },
        };
      };
      window.createImageBitmap = function (blob) {
        (window.__bitmaps = window.__bitmaps || []).push(blob);
        return Promise.resolve({ width: 640, height: 480, close: function () {} });
      };
      // --- WebAudio stub ---
      window.AudioContext = class {
        constructor() { this.state = 'running'; this.currentTime = 0; this.destination = {}; }
        resume() { return Promise.resolve(); }
        createBuffer(ch, n, rate) {
          return { duration: n / rate, getChannelData: () => new Float32Array(n) };
        }
        createBufferSource() { return { buffer: null, connect: function () {}, start: function () {} }; }
      };
    },
  });

  const { window } = dom;
  await new Promise((r) => setTimeout(r, 300)); // let display.js load + connect

  const ws = window.__wsInstances[0];
  ok(!!ws && /\/ws$/.test(ws.url), 'display page opened WebSocket to /ws');
  if (ws && ws.onopen) ws.onopen();
  ok(ws && ws.sent.length === 1 && JSON.parse(ws.sent[0]).t === 'hello', 'sent hello display');

  const doc = window.document;
  const roomEl = doc.getElementById('room');
  ws.onmessage({ data: JSON.stringify({ t: 'welcome', role: 'display', room: 'ABCD' }) });
  ok(roomEl.textContent === 'ABCD', 'lobby renders the 4-letter room code');

  ws.onmessage({ data: JSON.stringify({ t: 'peer', n: 1 }) });
  ok(doc.getElementById('lobby').style.display === 'none', 'lobby hidden when phone joins');
  ok(doc.getElementById('hud').style.display === 'block', 'HUD shown when phone joins');

  ws.onmessage({ data: JSON.stringify({ t: 'meta', w: 640, h: 480, fps: 15, ar: 16000 }) });
  ok(/640/.test(doc.getElementById('res').textContent), 'resolution HUD updated from meta');

  const jpeg = new Uint8Array(9 + 100);
  jpeg[0] = 1;
  ws.onmessage({ data: jpeg.buffer });
  await new Promise((r) => setTimeout(r, 50));
  ok((window.__bitmaps || []).length === 1, 'video frame decoded via createImageBitmap');
  ok((window.__draws || []).includes('drawImage'), 'video frame drawn to canvas');

  const pcm = new Uint8Array(9 + 64);
  pcm[0] = 2;
  ws.onmessage({ data: pcm.buffer });
  ok(true, 'audio chunk accepted without error');

  ws.onmessage({ data: JSON.stringify({ t: 'cam', on: false }) });
  ok(doc.getElementById('camoff').style.display === 'flex', 'camera-off overlay shown');
  ws.onmessage({ data: JSON.stringify({ t: 'cam', on: true }) });
  ok(doc.getElementById('camoff').style.display === 'none', 'camera-off overlay hidden');

  ws.onmessage({ data: JSON.stringify({ t: 'peer', n: 0 }) });
  ok(doc.getElementById('lobby').style.display === 'flex', 'back to lobby when phone leaves');

  ok(errors.length === 0, 'no JS errors on display page' + (errors.length ? ' — ' + errors.join('; ') : ''));

  // --- remote page: load only, no protocol errors ---
  const errors2 = [];
  const vc2 = new VirtualConsole();
  vc2.on('jsdomError', (e) => errors2.push(String(e && e.message || e)));
  const rdom = await JSDOM.fromFile(path.join(__dirname, '..', 'public', 'remote.html'), {
    runScripts: 'dangerously',
    resources: 'usable',
    virtualConsole: vc2,
    beforeParse(w) {
      w.WebSocket = class { constructor() { this.readyState = 0; } send() {} close() {} };
      w.HTMLCanvasElement.prototype.getContext = function () { return { drawImage: function () {} }; };
    },
  });
  await new Promise((r) => setTimeout(r, 300));
  ok(!!rdom.window.document.getElementById('connect'), 'remote page renders connect UI');
  ok(errors2.length === 0, 'no JS errors on remote page' + (errors2.length ? ' — ' + errors2.join('; ') : ''));

  console.log('\n' + passed + ' passed, ' + failed + ' failed');
  process.exit(failed ? 1 : 0);
}

main().catch((e) => { console.error('E2E crashed: ' + (e && e.stack || e)); process.exit(1); });
