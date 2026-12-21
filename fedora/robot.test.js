import test from 'node:test';
import assert from 'node:assert/strict';
import { Rally } from './rally.js';
import { feed } from './robot.js';
import { Session } from './session.js';

for (const mode of ['center', 'forehand', 'backhand', 'alternate', 'random', 'fast', 'topspin', 'backspin', 'infinite']) {
  test(`${mode} clears net and lands on player half`, () => {
    for (const difficulty of [1, 2, 3]) {
      const r = new Rally();
      r.launch({ mode, difficulty, index: 0 });
      const [bounce] = r.step(2);
      assert.equal(bounce.type, 'table');
      assert.ok(Math.abs(bounce.point.z - .93) < .01);
      if (mode === 'center') assert.equal(bounce.point.x, 0);
    }
  });
}

test('game session alternates preset feeds and counts each unreturned ball once', () => {
  const events = [];
  const game = new Session(new Rally(), e => events.push(e));
  game.start({ mode: 'alternate', difficulty: 1, count: 2, interval: .5, speed: 1 });
  for (let i = 0; i < 5000 && game.phase !== 'finished'; i++) game.tick(null, null);
  assert.equal(game.phase, 'finished');
  assert.deepEqual(events.map(e => e.type), ['launch', 'table', 'miss', 'launch', 'table', 'miss']);
  assert.ok(events[1].point.x > 0 && events[4].point.x < 0);
  for (const i of [1, 4]) assert.ok(Math.abs(events[i].point.z - .93) < .01);
  assert.equal(game.stats.serves, 2);
  assert.equal(game.stats.miss, 2);
});

test('alternate starts forehand; mirror for left hand', () => {
  const vx = (index, left) => feed({ mode: 'alternate', index, left }).velocity.x;
  assert.ok(vx(0, false) > 0);
  assert.equal(vx(0, false), -vx(1, false));
  assert.equal(vx(0, true), vx(1, false));
});

test('custom angles and SI units', () => {
  const shot = feed({ mode: 'custom', angle: 30, direction: 90, speed: 6, spin: -40, sideSpin: 10 });
  assert.deepEqual(shot.position.toArray(), [0, 1.08, -1.55]);
  assert.deepEqual(shot.spin.toArray(), [-40, 10, 0]);
  assert.ok(Math.abs(shot.velocity.y - 3) < 1e-9 && shot.velocity.x > 5 && Math.abs(shot.velocity.z) < 1e-9);
});

test('automatic aim corrects for sidespin', () => {
  const r = new Rally();
  r.launch({ mode: 'custom', speed: 6, sideSpin: 80, targetX: -.3, targetZ: .85 });
  const [bounce] = r.step(1);
  assert.equal(bounce.type, 'table');
  assert.ok(Math.abs(bounce.point.x + .3) < .005 && Math.abs(bounce.point.z - .85) < .005);
});
