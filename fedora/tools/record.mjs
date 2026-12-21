import { closeSync, openSync, writeFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import WebSocket from 'ws';
import { parseFrame } from '../protocol.js';

export const limits = { ms: 120000, bytes: 8 * 1024 * 1024, events: 30000, line: 4096 };

// Rebuild from allowed fields; never copy arbitrary strings, blobs or nested extras.
export function sanitize(event) {
  if (typeof event?.connected === 'boolean') return { connected: event.connected };
  const frame = parseFrame(JSON.stringify(event));
  if (!frame) throw new Error('Некорректная поза');
  delete frame.reason;
  if (frame.quality && !/^[A-Z_]{1,48}$/.test(frame.quality)) frame.quality = 'UNKNOWN';
  for (const key of ['source_ms', 'formation_ms', 'visual_age_ms', 'node_ms', 'rtt_ms']) {
    if (Number.isFinite(event[key]) && event[key] >= 0) frame[key] = event[key];
  }
  return frame;
}

export function recorder(write, cap = limits) {
  let bytes = 0, count = 0;
  return (event, elapsed) => {
    if (elapsed >= cap.ms || count >= cap.events) return false;
    const line = JSON.stringify({ v: 1, ms: Math.floor(elapsed), event: sanitize(event) }) + '\n';
    const size = Buffer.byteLength(line);
    if (size > cap.line || bytes + size > cap.bytes) return false;
    write(line);
    bytes += size;
    return ++count < cap.events && bytes < cap.bytes;
  };
}

export function recordOptions(args, port = process.env.HTTP_PORT ?? '8080') {
  const [flag, file] = args;
  if (args.length !== 2 || flag !== '--record' || !file.endsWith('.ndjson')) {
    throw new Error('node tools/record.mjs --record FILE.ndjson');
  }
  if (!/^[1-9]\d{0,4}$/.test(port) || Number(port) > 65535) throw new Error('HTTP_PORT');
  const origin = new URL(`http://127.0.0.1:${port}`).origin;
  return { file, origin, url: origin.replace('http:', 'ws:') + '/stream' };
}

function record({ file, origin, url }) {
  const fd = openSync(file, 'wx', 0o600);
  const append = recorder(line => writeFileSync(fd, line));
  const start = performance.now();
  const socket = new WebSocket(url, { origin, maxPayload: 8192, handshakeTimeout: 5000,
    followRedirects: false, perMessageDeflate: false });
  let finished = false;
  function stop(error) {
    if (finished) return;
    finished = true;
    clearTimeout(timer);
    socket.terminate();
    closeSync(fd);
    if (error) fail(error);
  }
  const timer = setTimeout(stop, limits.ms);
  process.once('SIGINT', () => stop());
  socket.on('error', stop);
  socket.on('close', () => stop());
  socket.on('message', (data, binary) => {
    if (finished || binary) return;
    try {
      if (!append(JSON.parse(data.toString()), performance.now() - start)) stop();
    } catch (error) { stop(error); }
  });
}

function fail(error) {
  console.error(error.message);
  process.exitCode = 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try { record(recordOptions(process.argv.slice(2))); } catch (error) { fail(error); }
}
