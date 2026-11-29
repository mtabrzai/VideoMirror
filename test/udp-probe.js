'use strict';

// UDP discovery probe: sends VIDEOMIRROR_DISCOVER 1 to 127.0.0.1:8772 and expects
// a `VIDEOMIRROR 1 <ip> <port> <name>` reply from a running MiniServer.
// Usage: node test/udp-probe.js [udpPort]

const dgram = require('dgram');
const udpPort = Number(process.argv[2] || 8772);

const sock = dgram.createSocket('udp4');
let done = false;
sock.on('message', (msg) => {
  const s = msg.toString('utf8').trim();
  if (/^VIDEOMIRROR 1 \d+\.\d+\.\d+\.\d+ \d+ .+/.test(s)) {
    done = true;
    console.log('PASS udp discovery reply: ' + s);
    process.exit(0);
  }
});
sock.on('error', (e) => {
  console.log('FAIL udp socket error: ' + e.message);
  process.exit(1);
});
sock.send('VIDEOMIRROR_DISCOVER 1', udpPort, '127.0.0.1', () => {});
setTimeout(() => {
  if (!done) {
    console.log('FAIL udp discovery: no reply on port ' + udpPort);
    process.exit(1);
  }
}, 4000);
