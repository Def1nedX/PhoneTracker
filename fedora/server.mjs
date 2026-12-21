import { createServer } from 'node:http';
import { readFileSync, readdirSync } from 'node:fs';
import { WebSocket, WebSocketServer } from 'ws';
import { createPublisher, createReceiver } from './protocol.js';

function port(name, fallback) {
  const value = process.env[name] ?? String(fallback);
  if (!/^[1-9]\d{0,4}$/.test(value) || Number(value) > 65535) throw new Error(`Invalid ${name}`);
  return Number(value);
}
const httpPort = port('HTTP_PORT', 8080);
const phonePort = port('PHONE_PORT', 8765);
const host = `127.0.0.1${httpPort === 80 ? '' : ':' + httpPort}`;
const origin = `http://${host}`;
const files = new Map();
for (const entry of readdirSync(new URL('.', import.meta.url), { withFileTypes: true })) {
  const name = entry.name;
  if (entry.isFile() && name.endsWith('.js') && !name.endsWith('.test.js') && name !== 'protocol.js') {
    files.set('/' + encodeURIComponent(name), {
      type: 'text/javascript', data: readFileSync(new URL(encodeURIComponent(name), import.meta.url)),
    });
  }
}
for (const [url, file, type] of [
  ['/', 'index.html', 'text/html'],
  ['/style.css', 'style.css', 'text/css'],
  ['/three.module.js', 'node_modules/three/build/three.module.js', 'text/javascript'],
  ['/three.core.js', 'node_modules/three/build/three.core.js', 'text/javascript'],
  ['/OrbitControls.js', 'node_modules/three/examples/jsm/controls/OrbitControls.js', 'text/javascript'],
  ['/RoundedBoxGeometry.js', 'node_modules/three/examples/jsm/geometries/RoundedBoxGeometry.js', 'text/javascript'],
]) {
  files.set(url, { type, data: readFileSync(new URL(file, import.meta.url)) });
}

const local = createServer((req, res) => {
  const file = files.get(req.url);
  if (req.headers.host !== host || req.method !== 'GET' || !file ||
      (req.headers.origin !== undefined && req.headers.origin !== origin)) {
    res.writeHead(404).end();
    return;
  }
  res.writeHead(200, {
    'Content-Type': `${file.type}; charset=utf-8`,
    'X-Content-Type-Options': 'nosniff',
    'X-Frame-Options': 'DENY',
    'Cross-Origin-Resource-Policy': 'same-origin',
    'Cache-Control': 'no-store',
  }).end(file.data);
});
const clock = () => performance.now();
const viewers = new WebSocketServer({ noServer: true, maxPayload: 1024 });
const publishers = new Set();
local.on('upgrade', (req, socket, head) => {
  if (req.url !== '/stream' || req.headers.host !== host || req.headers.origin !== origin) {
    socket.destroy();
    return;
  }
  viewers.handleUpgrade(req, socket, head, client => {
    client.on('error', () => client.terminate());
    const push = createPublisher((event, done) => {
      if (client.readyState !== WebSocket.OPEN) return;
      const timeout = setTimeout(() => client.terminate(), 3000);
      client.send(JSON.stringify(event), error => {
        clearTimeout(timeout);
        if (error) client.terminate();
        else done();
      });
    }, clock);
    publishers.add(push);
    client.on('close', () => publishers.delete(push));
    push({ connected: phone !== null });
  });
});

function publish(event, arrival) {
  for (const push of publishers) push(event, arrival);
}

// One native sender. Ping/pong are WebSocket control frames, not JSON events.
let phone = null;
const input = new WebSocketServer({ host: '0.0.0.0', port: phonePort, path: '/', maxPayload: 8192,
  verifyClient: ({ req }) => req.headers.origin === undefined && !phone,
});
input.on('connection', socket => {
  if (phone) return socket.terminate();
  phone = socket;
  const receive = createReceiver();
  publish({ connected: true });
  let token, start, rtt;
  function ping() {
    if (token || socket.readyState !== WebSocket.OPEN) return socket.terminate();
    start = clock();
    token = Buffer.from(String(start));
    socket.ping(token);
  }
  const heartbeat = setInterval(ping, 3000);
  socket.on('pong', data => {
    if (!token || !data.equals(token)) return;
    rtt = clock() - start;
    token = undefined;
  });
  socket.on('error', () => socket.terminate());
  socket.on('message', (data, binary) => {
    if (binary) return;
    const arrival = clock();
    const frame = receive(data);
    if (!frame) return;
    if (rtt !== undefined) frame.rtt_ms = rtt;
    publish(frame, arrival);
  });
  socket.on('close', () => {
    clearInterval(heartbeat);
    phone = null;
    publish({ connected: false });
  });
  ping();
});
local.listen(httpPort, '127.0.0.1', () => console.log(`Просмотр: ${origin}/`));
input.on('listening', () => console.log(`Телефон: ws://<IPv4 компьютера>:${phonePort}/`));
