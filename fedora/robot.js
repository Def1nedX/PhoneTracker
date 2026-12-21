import { Vector3 } from 'three';
import { DT, fly, HEIGHT, R } from './physics.js';

const rad = Math.PI / 180;
const clamp = (x, min, max) => Math.max(min, Math.min(max, x));
const finite = (x, fallback) => Number.isFinite(x) ? x : fallback;

function launchVector(speed, pitch, yaw) {
  const horizontal = speed * Math.cos(pitch);
  return new Vector3(horizontal * Math.sin(yaw), speed * Math.sin(pitch), horizontal * Math.cos(yaw));
}

// Shoot through the desired first bounce, compensating for drag and spin.
function aim(start, target, speed, spin) {
  const distance = target.z - start.z;
  let yaw = Math.atan2(target.x, distance), pitch = .1;
  for (let i = 0; i < 10; i++) {
    const p = start.clone(), w = spin.clone(), v = launchVector(speed, pitch, yaw);
    const old = new Vector3();
    for (let j = 0; j < 180 && p.z < target.z; j++) {
      old.copy(p);
      fly(p, v, w, 4 * DT);
    }
    if (p.z < target.z) break;
    p.lerp(old, (p.z - target.z) / (p.z - old.z));
    if (p.distanceTo(target) < .0002) break;
    yaw = clamp(yaw + (target.x - p.x) / distance, -.7, .7);
    pitch = clamp(pitch + (target.y - p.y) / distance, -.5, .7);
  }
  return { pitch, yaw };
}

export function feed(o = {}) {
  const level = clamp(Math.round(finite(o.difficulty, 1)), 1, 3);
  const side = (o.left ? -1 : 1) * (.16 + .06 * level);
  let x = 0;
  switch (o.mode) {
    case 'forehand': x = side; break;
    case 'backhand': x = -side; break;
    case 'alternate': x = o.index % 2 ? -side : side; break;
    case 'random': case 'infinite': x = side * (2 * Math.random() - 1); break;
  }
  const spread = clamp(finite(o.spread, 0), 0, 1);
  x = finite(o.targetX, x) + (spread ? spread * (2 * Math.random() - 1) : 0);
  const target = new Vector3(clamp(x, -.74, .74), HEIGHT + R, clamp(finite(o.targetZ, .93), .1, 1.35));
  const position = new Vector3(0, 1.08, -1.55);
  const speed = clamp(finite(o.speed, (o.mode === 'fast' ? 7 : 6) + .45 * (level - 1)), .1, 40);
  const preset = o.mode === 'topspin' ? 1 : o.mode === 'backspin' ? -1 : 0;
  const spin = new Vector3(finite(o.spin, preset * (55 + 15 * level)), finite(o.sideSpin, 0), 0);
  const auto = Number.isFinite(o.angle) && Number.isFinite(o.direction) ? {} : aim(position, target, speed, spin);
  const pitch = Number.isFinite(o.angle) ? o.angle * rad : auto.pitch;
  const yaw = Number.isFinite(o.direction) ? o.direction * rad : auto.yaw;
  return { position, velocity: launchVector(speed, pitch, yaw), spin };
}
