import test from 'node:test';
import assert from 'node:assert/strict';
import { Vector3, Quaternion } from 'three';
import { Rally } from './rally.js';

function pose(z, yaw = 0) {
  return { position: new Vector3(0, 1.16, z), quaternion: new Quaternion().setFromAxisAngle(new Vector3(0, 1, 0), yaw) };
}
function setup() {
  const r = new Rally();
  r.launch();
  r.bounced = true;
  r.position.set(0, 1.16, 1.3);
  r.velocity.set(0, 2, 4);
  return r;
}

for (const dt of [.005, 1 / 30]) {
  for (const yaw of [0, Math.PI]) test(`return on face ${yaw}, step ${dt}`, () => {
    const r = setup(), events = [];
    for (let i = 0; i < 2 / dt; i++) {
      events.push(...r.step(dt, pose(1.36 - i * dt, yaw), pose(1.36 - (i + 1) * dt, yaw)));
    }
    assert.deepEqual(events.map(e => e.type), ['hit', 'table', 'success']);
    assert.ok(Math.abs(events[0].paddleSpeed - 1) < 1e-8);
    assert.ok(events.every(e => e.point.isVector3 && [e.before, e.after, e.paddleSpeed].every(Number.isFinite)));
    assert.ok(events[1].point.z < 0);
  });
}

test('rotation alone sweeps through ball between endpoint poses', () => {
  const r = setup();
  r.position.x = .05;
  r.velocity.setScalar(0);
  const [hit] = r.step(.03, pose(1.34), pose(1.34, Math.PI));
  assert.equal(hit.type, 'hit');
  assert.ok(hit.paddleSpeed > 3 && hit.after > 3);
});

test('fast translation cannot skip the blade; outside the rim misses', () => {
  for (const x of [0, .09, .096]) {
    const r = setup();
    r.position.x = x;
    const events = r.step(.002, pose(1.4), pose(1.2));
    assert.equal(events.some(e => e.type === 'hit'), x < .095);
  }
});

test('net has an immediate terminal outcome; relaunch resets state', () => {
  const r = new Rally();
  r.launch({ mode: 'custom', speed: 5, angle: 0, direction: 0 });
  // Aim directly at the mesh near the centre.
  r.position.set(0, .85, -.1);
  assert.deepEqual(r.step(.1).map(e => e.type), ['net', 'miss']);
  assert.deepEqual(r.step(.1), []);
  r.launch();
  assert.deepEqual(r.step(3).map(e => e.type), ['table', 'miss']);
});

test('predict is a detached snapshot, including the first bounce', () => {
  const r = new Rally();
  r.launch({ mode: 'topspin' });
  const before = JSON.stringify(r), path = r.predict();
  assert.equal(JSON.stringify(r), before);
  assert.ok(path.length > 30);
  path[0].setScalar(0);
  assert.equal(r.position.y, 1.08);
  for (const point of path.slice(1)) {
    r.step(1 / 60);
    assert.ok(point.equals(r.position));
  }
});

test('rounded edge contact deflects outward, not a flat expanded rectangle', () => {
  const r = setup();
  r.position.set(.7725, .81, .5);
  r.velocity.set(0, -3, 0);
  const [edge] = r.step(.02);
  assert.equal(edge.type, 'table');
  assert.equal(edge.point.x, .7625);
  assert.ok(r.velocity.x > 0);
});
