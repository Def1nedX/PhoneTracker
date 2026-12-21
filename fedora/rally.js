import { Vector3 } from 'three';
import { DT, R, HEIGHT, fly, impulse, motion, sweep } from './physics.js';
import { feed } from './robot.js';

export class Rally {
  position = new Vector3();
  velocity = new Vector3();
  spin = new Vector3();
  active = false;

  launch(options = {}) {
    const initial = feed(options);
    this.position.copy(initial.position);
    this.velocity.copy(initial.velocity);
    this.spin.copy(initial.spin);
    this.bounced = this.hit = false;
    this.active = true;
    this.time = 0;
  }

  step(dt, prev = null, next = null) {
    const events = [];
    if (!this.active || !Number.isFinite(dt) || dt <= 0) return events;
    const paddle = motion(prev, next, dt);
    const { position: p, velocity: v, spin: w } = this;
    const finish = (type, point = p) => {
      this.active = false;
      events.push({ type, point: point.clone(), before: v.length(), after: v.length(), paddleSpeed: 0 });
    };
    const end = new Vector3(), finalV = new Vector3(), finalW = new Vector3();
    let elapsed = 0;
    while (this.active && dt - elapsed > 1e-12) {
      const h = Math.min(DT, dt - elapsed);
      fly(end.copy(p), finalV.copy(v), finalW.copy(w), h);
      const contact = sweep(p, end, h, this.hit ? null : paddle, elapsed);
      const duration = h * (contact?.u ?? 1);
      this.time += duration;
      elapsed += duration;
      if (!contact) {
        p.copy(end);
        v.copy(finalV);
        w.copy(finalW);
      } else {
        const { type, point, n, surface } = contact;
        fly(p, v, w, duration);
        p.copy(point).addScaledVector(n, R + 1e-6);
        const before = v.length();
        const rubber = type === 'hit';
        impulse(v, w, n, surface, rubber ? .84 : type === 'net' ? .08 : .89, rubber ? .85 : .22);
        events.push({ type, point, before, after: v.length(), paddleSpeed: surface.length() });
        if (type === 'net') finish(this.hit ? 'out' : 'miss', point);
        else if (rubber) {
          this.hit = true;
          if (!this.bounced) finish('out', point); // volley
        } else {
          const top = point.y >= HEIGHT - 1e-7 && n.y > 0;
          if (this.hit) finish(top && point.z < 0 ? 'success' : 'out', point);
          else if (this.bounced || !top || point.z <= 0) finish('miss', point);
          else this.bounced = true;
        }
      }
      if (this.active && (p.y <= R || Math.abs(p.z) > 3 || Math.abs(p.x) > 2.5 || this.time >= 6))
        finish(this.hit ? 'out' : 'miss');
    }
    return events;
  }

  predict() {
    if (!this.active) return [];
    const copy = new Rally();
    copy.position.copy(this.position);
    copy.velocity.copy(this.velocity);
    copy.spin.copy(this.spin);
    copy.active = true;
    copy.hit = this.hit;
    copy.bounced = this.bounced;
    copy.time = this.time;
    const path = [copy.position.clone()];
    while (copy.active) {
      copy.step(1 / 60);
      path.push(copy.position.clone());
    }
    return path;
  }
}
