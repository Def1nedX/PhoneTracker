import { Euler, Quaternion, Vector3, MathUtils } from 'three';

export const STALE = 120;
export const STEP = 1 / 240;
export function blend(a, b, t) {
  return { position: a.position.clone().lerp(b.position, t), quaternion: a.quaternion.clone().slerp(b.quaternion, t) };
}

// Timestamps are source milliseconds. The lower envelope of arrival - source
// estimates a clock offset including the minimum transport delay, not latency.
export class Motion {
  constructor() {
    this.generation = this.drops = this.segment = 0;
    this.frames = [];
    this.reset();
  }
  reset() {
    this.frames.length = 0;
    this.generation++;
    this.segment++;
    this.offset = Infinity;
    this.jitter = 0;
  }
  get latest() { return this.frames.at(-1); }
  live(now) {
    // A burst queued behind a slow render is fresh by arrival but stale by source.
    return !!this.latest && now - this.latest.arrival < STALE &&
      now - this.offset - this.latest.time < STALE;
  }
  push(frame, arrival) {
    const { position: p, orientation: q, quality, seq, epoch } = frame;
    const time = Number.isFinite(frame.source_ms) ? frame.source_ms : frame.timestamp_ns / 1e6;
    if (frame.tracking_state !== 'TRACKING' || (quality !== undefined && !['TRACKING', 'INERTIAL_ONLY'].includes(quality)) ||
        !p || !q || ![time, p.x, p.y, p.z, q.x, q.y, q.z, q.w].every(Number.isFinite) || Math.hypot(q.x,q.y,q.z,q.w) < 1e-8) {
      this.reset();
      return null;
    }
    const position = new Vector3().copy(p);
    const quaternion = new Quaternion(q.x,q.y,q.z,q.w).normalize();
    const a = this.latest;
    if (a) {
      const dt = time - a.time, gap = arrival - a.arrival;
      const n = seq - a.seq;
      if (epoch !== a.epoch || dt <= 0 || dt >= STALE || n <= 0 ||
          position.distanceTo(a.position) > Math.min(.5, .04 + dt * .018) ||
          quaternion.angleTo(a.quaternion) > Math.min(1.6, .18 + dt * .05)) {
        this.reset();
      } else {
        this.jitter += (Math.abs(gap - dt) - this.jitter) / 16;
        if (n > 1) this.drops += n - 1;
        if (n > 1 || dt > 55 || (seq === undefined) !== (a.seq === undefined)) this.segment++;
        this.offset += gap * .001;
      }
    }
    this.offset = Math.min(this.offset, arrival - time);
    const sample = { time, arrival, position, quaternion, seq, epoch, segment: this.segment };
    this.frames.push(sample);
    while (this.frames.length > 512 || time - this.frames[0].time > 1200) this.frames.shift();
    return sample;
  }
  at(time) {
    const f = this.frames;
    if (!f.length || time < f[0].time || time > this.latest.time) return null;
    let l = 0, r = f.length - 1;
    while (l < r) {
      const m = (l + r) >> 1;
      if (f[m].time < time) l = m + 1; else r = m;
    }
    const b = f[l], a = f[l - 1];
    if (b.time === time) return b;
    if (!a || a.segment !== b.segment) return null;
    return { ...blend(a, b, (time - a.time) / (b.time - a.time)), segment: b.segment };
  }
  // Average a still window. Align quaternion hemispheres before summing.
  anchor(now) {
    if (!this.live(now)) return null;
    const b = this.latest, position = new Vector3(), quaternion = new Quaternion(0,0,0,0);
    // Only averaging may cross a small hole. Never merge physics segments.
    let missing = 0;
    for (let i = this.frames.length - 1; i >= 0; i--) {
      const a = this.frames[i], q = a.quaternion, next = this.frames[i + 1];
      if (a.epoch !== b.epoch || a.position.distanceTo(b.position) > .025 || q.angleTo(b.quaternion) > .09) return null;
      if (next) {
        const dt = next.time - a.time, gap = next.arrival - a.arrival;
        if (dt > 40 || gap < 0 || gap > 60) return null;
        if (next.segment !== a.segment) {
          const lost = next.seq - a.seq - 1;
          if (!Number.isSafeInteger(b.epoch) || !Number.isSafeInteger(lost) || lost < 1 || lost > 2) return null;
          missing += lost;
        }
      }
      position.add(a.position);
      const s = q.dot(b.quaternion) < 0 ? -1 : 1;
      quaternion.set(quaternion.x+s*q.x, quaternion.y+s*q.y, quaternion.z+s*q.z, quaternion.w+s*q.w);
      // At 30 Hz the first 300 ms contain only 10–11 samples. Keep checking
      // earlier frames in this same still segment until both minima are met.
      const count = this.frames.length - i;
      if (b.time - a.time >= 300 && count >= 12) {
        if (missing > Math.min(6, Math.ceil(count * .08))) return null;
        return { position: position.divideScalar(count), quaternion: quaternion.normalize() };
      }
    }
    return null;
  }
}

export function calibration(anchor, options) {
  const inverse = anchor.quaternion.clone().invert();
  const rest = new Vector3(options.centerX, options.height, options.distance);
  const mount = new Quaternion().setFromEuler(new Euler(...[options.pitch, options.yaw, options.roll].map(MathUtils.degToRad), 'YXZ'));
  // Blade -Z is the marked face. Flip about the grip, not the tracking frame.
  if (options.face === 'screen') mount.multiply(new Quaternion().setFromAxisAngle(new Vector3(0,1,0), Math.PI));
  const offset = new Vector3(0, options.handleLength ?? 0, 0).applyQuaternion(mount)
    .add(new Vector3(options.offsetX, options.offsetY, options.offsetZ));
  return sample => {
    if (!sample) return null;
    const quaternion = inverse.clone().multiply(sample.quaternion);
    const position = sample.position.clone().sub(anchor.position).applyQuaternion(inverse).multiplyScalar(options.gain)
      .add(rest).add(offset.clone().applyQuaternion(quaternion)).sub(offset);
    return { position, quaternion: quaternion.multiply(mount), segment: sample.segment };
  };
}

const MAX_REPLAY = 300, START_GRACE = 500;
export class Clock {
  reset(now, source) {
    this.last = now;
    this.source = source;
    this.remainder = 0;
    this.waiting = false;
  }
  // Caller checks generation first. Freeze while queued messages drain;
  // never move the clock forward until the trajectory is available.
  update(now, motion, delay, countdown, tick) {
    const target = now - motion.offset - delay;
    const elapsed = now - this.last;
    if (!motion.live(now) || Math.abs(target - motion.latest.time) > STALE) {
      this.waiting = true;
      return elapsed >= 0 && elapsed < (countdown ? START_GRACE : MAX_REPLAY) ? 'wait' : 'stream';
    }
    // A live sample may still trail the delayed cursor while a burst drains.
    if ((this.waiting || elapsed >= STALE) && elapsed < MAX_REPLAY && target > motion.latest.time) {
      this.waiting = true;
      return 'wait';
    }
    if (this.advance(now, target, tick, motion)) return 'ok';
    if (!countdown || elapsed < 0 || elapsed >= START_GRACE) return 'stall';
    this.reset(now, target);
    return 'restart';
  }
  advance(now, target, tick, motion) {
    const elapsed = now - this.last;
    if (elapsed < 0 || elapsed > MAX_REPLAY) return false;
    const total = this.remainder + elapsed / 1000;
    // Slew the input cursor, never rewind or change the simulation timestep.
    const rate = MathUtils.clamp(1 + (target - this.source - total * 1000) / 500, .98, 1.02);
    if (this.waiting || elapsed >= STALE) {
      // Monotonic segments: equal endpoints prove coverage of every step.
      const end = this.source + Math.floor((total + 1e-12) / STEP) * STEP * 1000 * rate;
      const first = motion?.at(this.source);
      if (!first || first.segment !== motion.at(end)?.segment) return false;
    }
    this.last = now;
    this.waiting = false;
    this.remainder = total;
    while (this.remainder + 1e-12 >= STEP) {
      this.source += STEP * 1000 * rate;
      this.remainder -= STEP;
      if (tick(this.source) === false) break;
    }
    return true;
  }
  get alpha() { return MathUtils.clamp(this.remainder / STEP, 0, 1); }
}
