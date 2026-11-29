'use strict';

// Smoke suite: drives real HTTP + WebSocket clients against a running server.
//   node test/smoke.js                 -> spawns `node server.js` (Node port of the protocol)
//   node test/smoke.js --java <cp>     -> spawns `java -cp <cp> com.videomirror.tv.MiniServer public 0`
// Verifies: healthz, pages, traversal block, welcome/err, room pairing,
// peer events, meta/cam relay, binary media relay, disconnect handling.

const http = require('http');
const net = require('net');
const crypto = require('crypto');
const { spawn } = require('child_process');
const path = require('path');

const GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';

let passed = 0;
let failed = 0;
function ok(cond, name) {
  if (cond) { passed++; console.log('  PASS ' + name); }
  else { failed++; console.log('  FAIL ' + name); }
}

function get(port, rawPath) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port, path: rawPath, method: 'GET' }, (res) => {
      const chunks = [];
      res.on('data', (c) => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode, body: Buffer.concat(chunks).toString('utf8') }));
    });
    req.on('error', reject);
    req.end();
  });
}

// --- minimal WS client (client frames masked per RFC 6455) ---
class TestWs {
  constructor(port) {
    this.port = port;
    this.buf = Buffer.alloc(0);
    this.frags = [];
    this.waiters = [];
    this.closed = false;
  }
  connect() {
    return new Promise((resolve, reject) => {
      const key = crypto.randomBytes(16).toString('base64');
      this.sock = net.connect(this.port, '127.0.0.1', () => {
        this.sock.write(
          'GET /ws HTTP/1.1\r\nHost: 127.0.0.1:' + this.port + '\r\n' +
          'Upgrade: websocket\r\nConnection: Upgrade\r\n' +
          'Sec-WebSocket-Key: ' + key + '\r\nSec-WebSocket-Version: 13\r\n\r\n'
        );
      });
      let hs = Buffer.alloc(0);
      const onData = (d) => {
        if (!this.upgraded) {
          hs = Buffer.concat([hs, d]);
          const idx = hs.indexOf('\r\n\r\n');
          if (idx === -1) return;
          const head = hs.subarray(0, idx).toString('utf8');
          if (!head.includes('101')) return reject(new Error('upgrade failed: ' + head.split('\r\n')[0]));
          this.upgraded = true;
          this.sock.removeListener('data', onData);
          this.sock.on('data', (dd) => this._onData(dd));
          const rest = hs.subarray(idx + 4);
          if (rest.length) this._onData(rest);
          resolve();
        }
      };
      this.sock.on('data', onData);
      this.sock.on('error', reject);
    });
  }
  _onData(d) {
    this.buf = this.buf.length ? Buffer.concat([this.buf, d]) : d;
    for (;;) {
      if (this.buf.length < 2) return;
      const b0 = this.buf[0], b1 = this.buf[1];
      const fin = (b0 & 0x80) !== 0, op = b0 & 0x0f;
      let len = b1 & 0x7f, off = 2;
      if (len === 126) { if (this.buf.length < 4) return; len = this.buf.readUInt16BE(2); off = 4; }
      else if (len === 127) { if (this.buf.length < 10) return; len = Number(this.buf.readBigUInt64BE(2)); off = 10; }
      if (this.buf.length < off + len) return;
      let payload = Buffer.from(this.buf.subarray(off, off + len));
      this.buf = this.buf.subarray(off + len);
      if (op === 8) { this.closed = true; this._flush(); return; }
      if (op === 9) { this._send(0xA, payload); continue; }
      if (op === 10) continue;
      if (op === 0 || op === 1 || op === 2) {
        if (op !== 0) { this.frags = []; this.fragOp = op; }
        this.frags.push(payload);
        if (fin) {
          const full = Buffer.concat(this.frags);
          const op0 = this.fragOp;
          this.frags = [];
          this._emit(op0 === 1 ? full.toString('utf8') : full);
        }
      }
    }
  }
  _emit(msg) {
    const ws = this.waiters;
    if (ws.length) {
      const w = ws.shift();
      if (typeof msg === 'string' ? w.text : !w.text) w.resolve(msg);
      else w.resolve(msg); // lenient: resolve with whatever arrived
    } else {
      this.pending = this.pending || [];
      this.pending.push(msg);
    }
  }
  _flush() {
    const ws = this.waiters;
    while (ws.length) ws.shift().resolve(null);
  }
  next(isText) {
    if (this.pending && this.pending.length) {
      const m = this.pending.shift();
      return Promise.resolve(m);
    }
    return new Promise((resolve) => this.waiters.push({ text: isText, resolve }));
  }
  _send(op, payload) {
    const mask = crypto.randomBytes(4);
    const len = payload.length;
    let header;
    if (len < 126) header = Buffer.from([0x80 | op, 0x80 | len]);
    else if (len < 65536) { header = Buffer.allocUnsafe(4); header[0] = 0x80 | op; header[1] = 0x80 | 126; header.writeUInt16BE(len, 2); }
    else { header = Buffer.allocUnsafe(10); header[0] = 0x80 | op; header[1] = 0x80 | 127; header.writeBigUInt64BE(BigInt(len), 2); }
    const masked = Buffer.allocUnsafe(len);
    for (let i = 0; i < len; i++) masked[i] = payload[i] ^ mask[i & 3];
    this.sock.write(Buffer.concat([header, mask, masked]));
  }
  sendText(s) { this._send(0x1, Buffer.from(s, 'utf8')); }
  sendBinary(b) { this._send(0x2, b); }
  close() { try { this._send(0x8, Buffer.alloc(0)); } catch {} this.sock.destroy(); }
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

async function waitJson(ws, pred, timeoutMs = 3000) {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    const m = await Promise.race([ws.next(true), sleep(Math.max(1, deadline - Date.now())).then(() => null)]);
    if (m === null) return null;
    if (typeof m === 'string') {
      try { const j = JSON.parse(m); if (!pred || pred(j)) return j; } catch { /* not json */ }
    }
    if (Date.now() > deadline) return null;
  }
}

async function run(port) {
  console.log('target port ' + port);

  const health = await get(port, '/healthz');
  ok(health.status === 200 && health.body === 'ok', 'GET /healthz');

  const index = await get(port, '/');
  ok(index.status === 200 && index.body.includes('id="room"'), 'GET / serves display page');

  const remote = await get(port, '/remote');
  ok(remote.status === 200 && remote.body.includes('START CAMERA'), 'GET /remote serves remote page');

  const trav = await get(port, '/%2e%2e/%2e%2e/server.js');
  ok(trav.status === 403 || trav.status === 404, 'path traversal blocked (' + trav.status + ')');

  // display connects, gets room code
  const disp = new TestWs(port);
  await disp.connect();
  disp.sendText(JSON.stringify({ t: 'hello', role: 'display' }));
  const welcome = await waitJson(disp, (j) => j.t === 'welcome');
  ok(!!welcome && welcome.role === 'display' && /^[A-Z2-9]{4}$/.test(welcome.room || ''), 'display welcome with 4-letter room');
  const room = welcome.room;

  // remote with wrong room -> err
  const bad = new TestWs(port);
  await bad.connect();
  bad.sendText(JSON.stringify({ t: 'hello', role: 'remote', room: 'ZZZZ' }));
  const err = await waitJson(bad, (j) => j.t === 'err');
  ok(!!err && /wrong room/i.test(err.msg || ''), 'wrong room code rejected');
  bad.close();

  // remote with right room -> welcome + display sees peer n=1
  const rem = new TestWs(port);
  await rem.connect();
  rem.sendText(JSON.stringify({ t: 'hello', role: 'remote', room }));
  const rw = await waitJson(rem, (j) => j.t === 'welcome');
  ok(!!rw && rw.role === 'remote', 'remote welcome on correct room');
  const peer = await waitJson(disp, (j) => j.t === 'peer');
  ok(!!peer && peer.n === 1, 'display notified peer joined');

  // second remote while occupied -> err
  const rem2 = new TestWs(port);
  await rem2.connect();
  rem2.sendText(JSON.stringify({ t: 'hello', role: 'remote', room }));
  const err2 = await waitJson(rem2, (j) => j.t === 'err');
  ok(!!err2 && /already/i.test(err2.msg || ''), 'second phone rejected (room full)');
  rem2.close();

  // meta + cam relay
  rem.sendText(JSON.stringify({ t: 'meta', w: 640, h: 480, fps: 15, ar: 16000 }));
  const meta = await waitJson(disp, (j) => j.t === 'meta');
  ok(!!meta && meta.w === 640 && meta.ar === 16000, 'meta relayed to display');
  rem.sendText(JSON.stringify({ t: 'cam', on: true }));
  const cam = await waitJson(disp, (j) => j.t === 'cam');
  ok(!!cam && cam.on === true, 'cam relayed to display');

  // binary media relay, verbatim
  const videoFrame = Buffer.concat([Buffer.from([1]), crypto.randomBytes(8), crypto.randomBytes(500)]);
  const audioFrame = Buffer.concat([Buffer.from([2]), crypto.randomBytes(8), crypto.randomBytes(1280)]);
  rem.sendBinary(videoFrame);
  rem.sendBinary(audioFrame);
  const b1 = await Promise.race([disp.next(false), sleep(3000).then(() => null)]);
  const b2 = await Promise.race([disp.next(false), sleep(3000).then(() => null)]);
  ok(Buffer.isBuffer(b1) && b1.equals(videoFrame), 'video binary frame relayed verbatim');
  ok(Buffer.isBuffer(b2) && b2.equals(audioFrame), 'audio binary frame relayed verbatim');

  // remote disconnect -> display gets cam off + peer n=0
  rem.close();
  const off = await waitJson(disp, (j) => j.t === 'cam' && j.on === false);
  const gone = await waitJson(disp, (j) => j.t === 'peer' && j.n === 0);
  ok(!!off, 'display notified camera off on disconnect');
  ok(!!gone, 'display notified peer left on disconnect');

  disp.close();
}

async function startNode() {
  const child = spawn(process.execPath, [path.join(__dirname, '..', 'server.js')], {
    env: { ...process.env, PORT: '0', HOST: '127.0.0.1' },
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const port = await new Promise((resolve, reject) => {
    let buf = '';
    child.stdout.on('data', (d) => {
      buf += d.toString();
      const m = buf.match(/LISTENING (\d+)/);
      if (m) resolve(Number(m[1]));
    });
    child.on('exit', (c) => reject(new Error('server exited ' + c)));
    setTimeout(() => reject(new Error('server start timeout')), 10000);
  });
  return { child, port };
}

async function startJava(cp) {
  const javaBin = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', 'java') : 'java';
  const child = spawn(javaBin, ['-cp', cp, 'com.videomirror.tv.MiniServer', path.join(__dirname, '..', 'public'), '0'], {
    stdio: ['ignore', 'pipe', 'inherit'],
  });
  const port = await new Promise((resolve, reject) => {
    let buf = '';
    child.stdout.on('data', (d) => {
      buf += d.toString();
      const m = buf.match(/LISTENING (\d+)/);
      if (m) resolve(Number(m[1]));
    });
    child.on('exit', (c) => reject(new Error('java exited ' + c)));
    setTimeout(() => reject(new Error('java start timeout')), 15000);
  });
  return { child, port };
}

(async () => {
  const javaCp = process.argv.includes('--java') ? process.argv[process.argv.indexOf('--java') + 1] : null;
  let srv;
  try {
    srv = javaCp ? await startJava(javaCp) : await startNode();
  } catch (e) {
    console.error('could not start server: ' + e.message);
    process.exit(1);
  }
  try {
    await run(srv.port);
  } catch (e) {
    failed++;
    console.log('  FAIL suite crashed: ' + (e && e.stack || e));
  }
  srv.child.kill('SIGKILL');
  await new Promise((r) => { srv.child.on('exit', r); setTimeout(r, 3000); });
  console.log('\n' + passed + ' passed, ' + failed + ' failed');
  process.exit(failed ? 1 : 0);
})();
