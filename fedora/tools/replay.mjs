import { closeSync, constants, fstatSync, openSync, readSync } from 'node:fs';
import { setTimeout as delay } from 'node:timers/promises';
import { pathToFileURL } from 'node:url';
import { WebSocketServer } from 'ws';
import { limits, sanitize } from './record.mjs';

export function replayFile(args) {
  const [flag, file] = args;
  if (args.length !== 2 || flag !== '--diagnostic' || !file.endsWith('.ndjson')) {
    throw new Error('node tools/replay.mjs --diagnostic FILE.ndjson');
  }
  return file;
}

export function load(file) {
  const fd = openSync(file, constants.O_RDONLY | constants.O_NONBLOCK | constants.O_NOFOLLOW);
  try {
    const stat = fstatSync(fd);
    if (!stat.isFile() || !stat.size || stat.size > limits.bytes) throw new Error('Размер или тип файла');
    const data = Buffer.alloc(stat.size);
    let offset = 0;
    while (offset < data.length) {
      const n = readSync(fd, data, offset, data.length - offset);
      if (!n) throw new Error('Файл обрезан');
      offset += n;
    }
    return decode(new TextDecoder('utf-8', { fatal: true }).decode(data));
  } finally { closeSync(fd); }
}

export function decode(text) {
  const events = [];
  let last = 0, start = 0;
  while (start < text.length) {
    const end = text.indexOf('\n', start);
    if (end < 0 || end - start >= limits.line || events.length >= limits.events) {
      throw new Error('Нарушен формат или лимит записи');
    }
    const { v, ms, event } = JSON.parse(text.slice(start, end));
    if (v !== 1 || !Number.isInteger(ms) || ms < last || ms >= limits.ms) {
      throw new Error('Неверная версия или метка времени');
    }
    events.push({ mode: 'diagnostic-replay', ms, event: sanitize(event) });
    last = ms;
    start = end + 1;
  }
  if (!events.length) throw new Error('Пустая запись');
  return events;
}

export async function play(events, send, clock = () => performance.now(), sleep = delay) {
  const start = clock();
  for (const item of events) {
    const wait = item.ms - (clock() - start);
    if (wait > 0) await sleep(wait);
    await send(JSON.stringify(item));
  }
}

export function allowed(req, port) {
  return req.url === '/diagnostics' && req.headers.host === `127.0.0.1:${port}` &&
    req.headers.origin === undefined;
}

function serve(events) {
  let taken = false;
  const server = new WebSocketServer({ host: '127.0.0.1', port: 0, maxPayload: 1024,
    verifyClient: ({ req }) => !taken && allowed(req, server.address().port),
  });
  const timer = setTimeout(() => server.close(), 30000);
  server.on('error', error => { clearTimeout(timer); fail(error); });
  server.on('listening', () => {
    console.log(`DIAGNOSTIC REPLAY ws://127.0.0.1:${server.address().port}/diagnostics`);
  });
  server.once('connection', client => {
    taken = true;
    clearTimeout(timer);
    server.close(); // no second subscriber
    const abort = new AbortController();
    const deadline = setTimeout(() => client.terminate(), limits.ms + 5000);
    client.on('close', () => { clearTimeout(deadline); abort.abort(); });
    client.on('error', () => client.terminate());
    client.on('message', () => client.terminate());
    const send = text => new Promise((resolve, reject) => {
      client.send(text, error => error ? reject(error) : resolve());
    });
    play(events, send, undefined, ms => delay(ms, undefined, { signal: abort.signal }))
      .then(() => client.close(1000))
      .catch(error => { if (!abort.signal.aborted) fail(error); client.terminate(); });
  });
}

function fail(error) {
  console.error(error.message);
  process.exitCode = 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try { serve(load(replayFile(process.argv.slice(2)))); } catch (error) { fail(error); }
}
