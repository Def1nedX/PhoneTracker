import test from 'node:test';
import assert from 'node:assert/strict';
import { Vector3 } from 'three';
import { impulse, fly, R } from './physics.js';

test('normal restitution, friction and angular momentum about contact', () => {
  const v = new Vector3(1, -4, 0), w = new Vector3();
  const momentum = () => 2 / 3 * R ** 2 * w.z - R * v.x;
  const before = momentum();
  impulse(v, w, new Vector3(0, 1, 0), new Vector3(), .9, .5);
  assert.ok(Math.abs(momentum() - before) < 1e-10);
  assert.ok(Math.abs(v.y - 3.6) < 1e-10);
  assert.ok(w.z < 0 && Math.abs(v.x + w.z * R) < 1e-10);
});

test('sliding contact limited by Coulomb friction', () => {
  const v = new Vector3(10, -1, 0);
  impulse(v, new Vector3(), new Vector3(0, 1, 0), new Vector3(), 1, .1);
  assert.ok(Math.abs(v.x - 9.8) < 1e-10);
});

test('drag, spin decay and Magnus direction for +Z flight', () => {
  const p = new Vector3(), v = new Vector3(0, 0, 8), w = new Vector3(80, 60, 0);
  fly(p, v, w, .01);
  assert.ok(v.x > 0 && v.y < -.0981 && v.z < 8 && w.length() < 100);
});
