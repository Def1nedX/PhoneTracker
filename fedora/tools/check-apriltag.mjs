// Feed the exact PoseSerializer output of AprilTagTest to the PC receiver and game.
// Optional --ws goes through a running, otherwise idle, local PhoneTracker server.
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { on, once } from 'node:events';
import WebSocket from 'ws';
import { createReceiver } from '../protocol.js';
import { Motion } from '../motion.js';

const path = new URL('../../app/build/tag-wire/testDebugUnitTest.jsonl', import.meta.url);
const packets = readFileSync(path, 'utf8').trim().split('\n');
const receive = createReceiver();
const motion = new Motion();
const expected = ['RECOVERING','RECOVERING','TRACKING','LOST','LOST',
  'RECOVERING','RECOVERING','TRACKING','LOST'];
assert.equal(packets.length, expected.length);
const segments = [];
let viewer, phone, events;
try {
  if (process.argv.includes('--ws')) {
    const signal = AbortSignal.timeout(8000);
    const host = '127.0.0.1:' + (process.env.HTTP_PORT ?? '8080');
    viewer = new WebSocket('ws://' + host + '/stream', { origin: 'http://' + host });
    events = on(viewer, 'message', { signal });
    const connected = async () => JSON.parse((await events.next()).value[0]).connected;
    assert.equal(await connected(), false, 'Disconnect any other phone first');
    phone = new WebSocket('ws://127.0.0.1:' + (process.env.PHONE_PORT ?? '8765') + '/');
    await once(phone, 'open', { signal });
    assert.equal(await connected(), true);
  }
  for (const [i, wire] of packets.entries()) {
    const frame = receive(wire);
    assert.equal(frame.seq, i + 1);
    assert.equal(frame.quality, expected[i]);
    let delivered = frame;
    if (phone) {
      phone.send(wire);
      delivered = JSON.parse((await events.next()).value[0]);
      const { node_ms, rtt_ms, ...payload } = delivered;
      assert.deepEqual(payload, frame);
      assert.ok(node_ms >= 0);
    }
    const sample = motion.push(delivered, 33 * i);
    if (expected[i] === 'TRACKING') {
      assert.equal(frame.formation_ms, 10);
      assert.equal(frame.visual_age_ms, 0);
      assert.ok(Math.abs(sample.position.z - .60) < .01);
      assert.ok(Math.abs(sample.quaternion.w) > .999);
      segments.push(sample);
      assert.equal(motion.frames.length, 1);
    } else {
      assert.equal(frame.position, null);
      assert.equal(frame.orientation, null);
      assert.equal(sample, null);
      assert.equal(motion.latest, undefined);
    }
  }
  const [a, b] = segments;
  assert.notEqual(a.epoch, b.epoch);
  assert.notEqual(a.segment, b.segment);
  assert.equal(JSON.parse(packets.at(-1)).tracking_state, 'STOPPED');
  console.log(`AprilTag → ${phone ? 'WebSocket → ' : ''}Motion · 9 packets · 2 distinct epochs with poses · OK`);
} finally {
  await events?.return();
  viewer?.terminate();
  phone?.terminate();
}
