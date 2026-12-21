import test from 'node:test';
import assert from 'node:assert/strict';
import { Vector3 } from 'three';
import { createCourt } from './court.js';

test('free view survives resize and FOV changes; presets disable orbit', () => {
  const { camera, update } = createCourt();
  const orbit = { target: new Vector3(), update() {} };
  const options = { view:'free', cameraHeight:2, cameraDistance:3, fov:60 };
  update(0, 2, options, orbit);
  assert.ok(orbit.enabled);
  assert.deepEqual(camera.position, new Vector3(0,2,3));
  camera.position.x = 1;
  orbit.target.x = .4;
  update(1, 1, { ...options, fov:70 }, orbit);
  assert.equal(camera.position.x, 1);
  assert.equal(orbit.target.x, .4);
  assert.equal(camera.fov, 70);
  assert.equal(camera.aspect, 1);
  update(2, 1, { ...options, view:'player' }, orbit);
  assert.equal(orbit.enabled, false);
  assert.equal(camera.position.x, 0);
});

test('debug helpers toggle without replacing paddle geometry', () => {
  const { paddle, update } = createCourt();
  const helpers = paddle.children.filter(c => ['AxesHelper','ArrowHelper','LineSegments'].includes(c.type));
  assert.equal(helpers.length, 3);
  for (const on of [true, false]) {
    update(1, 1, { axes:on, normal:on, collider:on, handleLength:.19 });
    assert.ok(helpers.every(h => h.visible === on));
    assert.equal(paddle.children.find(c => c.isGroup).scale.y, .19);
  }
});
