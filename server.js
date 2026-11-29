'use strict';

// VideoMirror — dev/browser server. Mirrors the in-APK Java MiniServer exactly:
// serves public/ (TV display at /, browser remote at /remote) and runs the
// WebSocket room protocol (JSON control + binary media relay).

const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const wsmini = require('./lib/wsmini');

const PORT = Number(process.env.PORT || 8080);
const HOST = process.env.HOST || '0.0.0.0';
const PUBLIC_DIR = path.join(__dirname, 'public');

const ALPHABET = 'ABCDEFGHJKMNPQRSTUVWXYZ23456789';

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.webmanifest': 'application/manifest+json; charset=utf-8',
  '.png': 'image/png',
  '.svg': 'image/svg+xml',
  '.ico': 'image/x-icon',
};

const server = http.createServer((req, res) => {
  const url = new URL(req.url, 'http://localhost');
  if (url.pathname === '/healthz') {
    res.writeHead(200, { 'Content-Type': 'text/plain' });
    res.end('ok');
    return;
  }
  let p = decodeURIComponent(url.pathname);
  if (p === '/') p = '/index.html';
  else if (p === '/remote') p = '/remote.html';
  else if (!path.extname(p)) p += '.html';
  const file = path.normalize(path.join(PUBLIC_DIR, p));
  if (!file.startsWith(PUBLIC_DIR)) {
    res.writeHead(403);
    res.end('forbidden');
    return;
  }
  fs.readFile(file, (err, data) => {
    if (err) {
      res.writeHead(404, { 'Content-Type': 'text/plain' });
      res.end('not found');
      return;
    }
    res.writeHead(200, {
      'Content-Type': MIME[path.extname(file).toLowerCase()] || 'application/octet-stream',
      'Cache-Control': 'no-store',
    });
    res.end(data);
  });
});

// ----- room + relay (mirrors MiniServer.java) -----

function newRoomCode() {
  let code;
  do {
    code = Array.from({ length: 4 }, () => ALPHABET[crypto.randomInt(ALPHABET.length)]).join('');
  } while (code.length !== 4);
  return code;
}

const room = { code: newRoomCode(), display: null, remote: null };

function sendText(c, obj) { if (c && !c.closed) c.send(JSON.stringify(obj)); }

wsmini.attach(server, (conn) => {
  let role = null;
  conn.on('message', (msg) => {
    if (Buffer.isBuffer(msg)) {
      // binary media frame: remote -> display relay, verbatim
      if (role === 'remote' && room.display) room.display.sendBinary(msg);
      return;
    }
    let m;
    try { m = JSON.parse(msg); } catch { return; }
    if (!m || typeof m.t !== 'string') return;
    if (m.t === 'hello') {
      if (m.role === 'display') {
        role = 'display';
        room.display = conn;
        sendText(conn, { t: 'welcome', role: 'display', room: room.code });
        if (room.remote) sendText(room.display, { t: 'peer', n: 1 });
      } else if (m.role === 'remote') {
        if (room.remote && room.remote !== conn) {
          sendText(conn, { t: 'err', msg: 'This TV already has a phone connected' });
          conn.close();
          return;
        }
        if (typeof m.room !== 'string' || m.room.toUpperCase() !== room.code) {
          sendText(conn, { t: 'err', msg: 'Wrong room code' });
          conn.close();
          return;
        }
        role = 'remote';
        room.remote = conn;
        sendText(conn, { t: 'welcome', role: 'remote', room: room.code });
        if (room.display) sendText(room.display, { t: 'peer', n: 1 });
      }
      return;
    }
    if (role === 'remote') {
      // control messages (meta / cam / bye) are relayed to the display as-is
      if (m.t === 'meta' || m.t === 'cam') sendText(room.display, m);
      if (m.t === 'bye') conn.close();
    }
  });
  conn.on('close', () => {
    if (role === 'remote' && room.remote === conn) {
      room.remote = null;
      sendText(room.display, { t: 'cam', on: false });
      sendText(room.display, { t: 'peer', n: 0 });
    } else if (role === 'display' && room.display === conn) {
      room.display = null;
    }
  });
});

server.listen(PORT, HOST, () => {
  console.log('LISTENING ' + server.address().port);
  console.log('VideoMirror dev server on http://' + HOST + ':' + server.address().port + ' (room ' + room.code + ')');
});
