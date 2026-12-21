import { STEP } from './motion.js';

export const outcomes = { success: 'На стол!', miss: 'Промах', out: 'Аут' };
// Numeric overrides take precedence over robot presets, including zero.
export function launchOptions(o, index) {
  const { mode, left, difficulty, speed, spin, sideSpin, targetX, targetZ, spread, angle, direction } = o;
  const base = { mode, left, difficulty, index };
  if (mode !== 'custom') return base;
  return { ...base, speed, spin, sideSpin, ...(o.manual ? { angle, direction } : { targetX, targetZ, spread }) };
}
export class Session {
  constructor(rally, notify = () => {}) {
    this.rally = rally;
    this.notify = notify;
    this.phase = 'menu';
    this.stats = { serves: 0, hits: 0, success: 0, miss: 0, out: 0, net: 0, streak: 0, best: 0,
      seconds: 0, maxSpeed: 0, sumSpeed: 0, maxPaddle: 0, sumPaddle: 0, interruptions: 0, landings: [] };
  }
  start(options) {
    this.options = options;
    this.phase = 'countdown';
    this.remaining = 3;
    this.pending = null;
    this.lastResult = '';
  }
  pause() {
    this.phase = 'paused';
    this.pending = null;
  }
  tick(prev, next) {
    const { stats: s, rally, options } = this;
    if (this.phase === 'countdown' || this.phase === 'interval') {
      this.remaining -= STEP;
      if (this.remaining > 1e-10) return;
      this.phase = 'flight';
      this.pending = { hit: false, net: false };
      rally.launch(launchOptions(options, s.serves));
      this.notify({ type: 'launch' });
      return;
    }
    if (this.phase !== 'flight') return;
    s.seconds += STEP;
    const same = prev && next && prev.segment === next.segment;
    const events = rally.step(STEP, same ? prev : null, same ? next : null);
    const p = this.pending;
    for (const event of events) {
      const { type, point, after, paddleSpeed } = event;
      if (type === 'hit' && !p.hit) Object.assign(p, { hit: true, after, paddleSpeed });
      if (type === 'net') p.net = true;
      if (type === 'table' && p.hit) p.landing = { x: point.x, z: point.z };
      this.notify(event);
      if (!Object.hasOwn(outcomes, type)) continue;
      // Commit the entire serve atomically: interrupted balls never affect accuracy.
      s.serves++;
      s[type]++;
      if (p.hit) {
        s.hits++;
        s.maxSpeed = Math.max(s.maxSpeed, p.after);
        s.sumSpeed += p.after;
        s.sumPaddle += p.paddleSpeed;
        s.maxPaddle = Math.max(s.maxPaddle, p.paddleSpeed);
      }
      if (p.net) s.net++;
      if (p.landing) {
        s.landings.push(p.landing);
        if (s.landings.length > 100) s.landings.shift();
      }
      s.streak = type === 'success' ? s.streak + 1 : 0;
      s.best = Math.max(s.best, s.streak);
      this.lastResult = (p.net ? 'Сетка · ' : '') + outcomes[type];
      this.phase = options.mode !== 'infinite' && s.serves >= options.count ? 'finished' : 'interval';
      this.remaining = options.interval;
      break;
    }
  }
}
