import test from 'node:test';
import assert from 'node:assert/strict';
import { limits, recorder, recordOptions } from './record.mjs';
import { allowed, decode, play, replayFile } from './replay.mjs';

const pose = { timestamp_ns: 123, tracking_state: 'TRACKING', seq: 1, epoch: 2,
  position: { x: 0, y: 1, z: 2 }, orientation: { x: 0, y: 0, z: 0, w: 1 } };

test('explicit modes, no custom destinations or live path', () => {
  const file = 'test.ndjson';
  assert.throws(() => recordOptions([file]));
  assert.throws(() => replayFile([file]));
  assert.throws(() => replayFile(['--diagnostic', file, '--live']));
  assert.throws(() => recordOptions(['--record', file], '80@example.org'));
  assert.deepEqual(recordOptions(['--record', file], '80'), {
    file, origin: 'http://127.0.0.1', url: 'ws://127.0.0.1/stream',
  });
  const check = (url, origin, host = '127.0.0.1:9999') => allowed({ url, headers: { host, origin } }, 9999);
  assert.ok(check('/diagnostics'));
  assert.ok(!check('/stream'));
  assert.ok(!check('/diagnostics', 'http://127.0.0.1:8080'));
  assert.ok(!check('/diagnostics', undefined, 'example.org'));
});

test('record and replay retain boundaries, not blobs or arbitrary fields', () => {
  let text = '';
  const append = recorder(line => { text += line; });
  append({ connected: true, video: 'secret' }, 0);
  append({ ...pose, source_ms: 42, reason: 'secret', position: { ...pose.position, image: 'secret' } }, 10);
  append({ ...pose, tracking_state: 'PAUSED' }, 10);
  append({ connected: false }, 12);
  assert.ok(!text.includes('secret'));
  const events = decode(text.replace('"seq":1', '"video":"secret","seq":1'));
  assert.ok(!JSON.stringify(events).includes('secret'));
  assert.deepEqual(events.map(e => e.ms), [0, 10, 10, 12]);
  assert.deepEqual(events[1].event, { ...pose, source_ms: 42 });
  assert.equal(events[2].event.position, null);
  assert.equal(events[3].event.connected, false);
});

test('limits stop before excess data is written', () => {
  const lines = [];
  const append = recorder(line => lines.push(line), { ...limits, events: 1 });
  assert.equal(append(pose, 0), false);
  assert.equal(append(pose, 1), false);
  assert.equal(lines.length, 1);
  assert.equal(recorder(assert.fail)(pose, limits.ms), false);
  assert.equal(recorder(assert.fail, { ...limits, bytes: 10 })(pose, 0), false);
});

test('reject invalid or incomplete sessions before playback', () => {
  const line = (ms, event = pose, v = 1) => JSON.stringify({ ms, event, v }) + '\n';
  for (const text of ['', line(0).trim(), line(2) + line(1), line(-1), line(limits.ms),
    line(0, {}), line(0, pose, 2), line(0, { ...pose, position: null })]) {
    assert.throws(() => decode(text));
  }
});

test('diagnostic envelopes follow absolute offsets without accumulating send time', async () => {
  let now = 100;
  const times = [];
  const events = decode([5, 20].map(ms => JSON.stringify({ v: 1, ms, event: pose }) + '\n').join(''));
  await play(events, text => {
    const item = JSON.parse(text);
    assert.equal(item.mode, 'diagnostic-replay');
    assert.equal(item.tracking_state, undefined);
    times.push(now);
    now += 3;
  }, () => now, ms => { now += ms; });
  assert.deepEqual(times, [105, 120]);
});
