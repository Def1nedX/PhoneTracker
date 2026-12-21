import test from 'node:test';
import assert from 'node:assert/strict';
import { parseFrame, createReceiver, createPublisher } from './protocol.js';

const pose = {
  timestamp_ns: 1200456, tracking_state: 'TRACKING',
  position: { x: 1, y: 2, z: 3 }, orientation: { x: 0, y: 0, z: 0, w: 2 },
};
const wire = fields => Buffer.from(JSON.stringify({ ...pose, ...fields }));

test('legacy numeric frame and sub-ms fallback', () => {
  const frame = parseFrame(wire({ predicted: true, ar_timestamp_ns: 10 }));
  assert.equal(frame.orientation.w, 1);
  assert.equal(frame.ar_timestamp_ns, 10);
  assert.ok(Math.abs(frame.source_ms - 1.200456) < 1e-12);
  assert.equal(frame.formation_ms, undefined);
});

test('subtract exact ns before conversion; server metrics cannot be supplied by phone', () => {
  const frame = parseFrame(wire({ timestamp_ns: '9007199254740993', source_ns: '9007199254740993',
    visual_ns: '9007199254740992', send_ns: '9007199254740994', epoch: 5, seq: 22,
    quality: 'GOOD', reason: 'imu', camera_hz: 60, correction_m: 0, node_ms: 2, rtt_ms: 3, connected: false }));
  assert.equal(typeof frame.timestamp_ns, 'number');
  assert.equal(frame.formation_ms, 0.000001);
  assert.equal(frame.visual_age_ms, 0.000001);
  assert.equal(frame.epoch, 5);
  assert.equal(frame.camera_hz, 60);
  assert.equal(frame.correction_m, 0);
  for (const key of ['node_ms', 'rtt_ms', 'connected']) assert.ok(!(key in frame));
});

test('reject malformed core fields, omit unknown diagnostics', () => {
  for (const timestamp_ns of ['1e6', '-1', '9223372036854775808', 1.5, null, {}]) {
    assert.equal(parseFrame(wire({ timestamp_ns })), undefined);
  }
  assert.equal(parseFrame(wire({ orientation: { x: 0, y: 0, z: 0, w: 0 } })), undefined);
  assert.equal(parseFrame('{'), undefined);
  const f = parseFrame(wire({ source_ns: '500001', send_ns: '4', gyro_hz: -1, correction_m: -1 }));
  assert.equal(f.source_ms, 0.500001);
  for (const key of ['formation_ms', 'gyro_hz', 'correction_m']) assert.ok(!(key in f));
});

test('sequence gaps, invalid frame, zero-time pause and reconnect', () => {
  const receive = createReceiver();
  assert.ok(receive(wire({ seq: 2 })));
  assert.equal(receive(wire({ seq: 3, position: null })), undefined);
  const pause = receive(wire({ seq: 3, tracking_state: 'PAUSED', timestamp_ns: '0' }));
  assert.equal(pause.position, null);
  assert.equal(pause.orientation, null);
  assert.equal(receive(wire({ seq: 3 })), undefined);
  assert.ok(receive(wire({ seq: 7 })));
  assert.equal(receive(wire({ seq: 6 })), undefined);
  assert.ok(createReceiver()(wire({ seq: 1 })));
});

test('slow viewer keeps connection, pause and freshest pose; drops stale samples', () => {
  const events = [];
  let done;
  const push = createPublisher((frame, cb) => { events.push(frame); done = cb; }, () => 500);
  push({ connected: false });
  push({ connected: true });
  push(pose, 450);
  push({ tracking_state: 'PAUSED' }, 451);
  push({ ...pose, seq: 4 }, 452);
  push({ ...pose, seq: 5 }, 453);
  done(); done(); done();
  assert.equal(events[1].connected, true);
  assert.equal(events[2].tracking_state, 'PAUSED');
  assert.equal(events[3].seq, 5);
  assert.equal(events[3].node_ms, 47);
  push(pose, 1);
  done();
  assert.equal(events.length, 4);
});
