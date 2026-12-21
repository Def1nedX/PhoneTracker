import { Quaternion, Vector3 } from 'three';

export const R = .02, HEIGHT = .76, DT = 1 / 480;
const mass = .0027, inertia = 2 / 3 * mass * R ** 2; // thin spherical shell
const air = .5 * 1.225 * Math.PI * R ** 2 / mass;
const clamp = (x, limit) => Math.max(-limit, Math.min(limit, x));

function acceleration(v, w) {
  const speed = v.length();
  // Lift coefficient linear in spin ratio at low spin, saturating at .35.
  const lift = air * Math.min(.6 * R, .35 * speed / (w.length() || 1));
  const a = new Vector3().crossVectors(w, v).multiplyScalar(lift)
    .addScaledVector(v, -air * .47 * speed);
  a.y -= 9.81;
  return a;
}

// Explicit midpoint. Shared by aiming, live simulation and trajectory preview.
export function fly(p, v, w, dt) {
  const mid = v.clone().addScaledVector(acceleration(v, w), dt / 2);
  p.addScaledVector(mid, dt);
  v.addScaledVector(acceleration(mid, w), dt);
  w.multiplyScalar(Math.exp(-.22 * dt));
}

export function impulse(v, w, n, surface, restitution, friction) {
  const arm = n.clone().multiplyScalar(-R);
  const slip = new Vector3().crossVectors(w, arm).add(v).sub(surface);
  const closing = -slip.dot(n);
  if (closing <= 0) return false;
  const j = mass * (1 + restitution) * closing;
  const tangent = slip.addScaledVector(n, closing)
    .multiplyScalar(-1 / (1 / mass + R ** 2 / inertia)).clampLength(0, friction * j);
  v.addScaledVector(n, j / mass).addScaledVector(tangent, 1 / mass);
  w.addScaledVector(arm.cross(tangent), 1 / inertia);
  return true;
}

export function motion(prev, next, dt) {
  if (!prev || !next) return null;
  const linear = next.position.clone().sub(prev.position).divideScalar(dt);
  const dq = next.quaternion.clone().multiply(prev.quaternion.clone().invert()).normalize();
  const axis = new Vector3(dq.x, dq.y, dq.z);
  const angle = 2 * Math.atan2(axis.length(), Math.abs(dq.w));
  const angular = axis.normalize().multiplyScalar((dq.w < 0 ? -angle : angle) / dt);
  return { prev, next, dt, linear, angular };
}

// Euclidean projection onto a solid elliptic cylinder. Outside the ellipse,
// solve the monotone Lagrange multiplier equation, not a radial rescaling.
function blade(q) {
  const a = .075, b = .08, h = .006;
  const x = q.x, y = q.y;
  if ((x / a) ** 2 + (y / b) ** 2 > 1) {
    let lo = 0, hi = b * Math.hypot(x, y);
    for (let i = 0; i < 28; ++i) {
      const k = (lo + hi) / 2;
      if ((a * x / (a*a + k)) ** 2 + (b * y / (b*b + k)) ** 2 > 1) lo = k;
      else hi = k;
    }
    q.x *= a*a / (a*a + hi);
    q.y *= b*b / (b*b + hi);
  }
  q.z = clamp(q.z, h);
}

const boxes = [
  ['table', new Vector3(0, HEIGHT - .015, 0), new Vector3(.7625, .015, 1.37)],
  ['net', new Vector3(0, HEIGHT + .07625, 0), new Vector3(.915, .07625, .001)],
  ...[-1, 1].map(sign => ['net', new Vector3(sign * .915, HEIGHT + .07625, 0), new Vector3(.01, .07625, .01)])
];

// Conservative advancement on each short flight chord. Distance to the
// moving solid can shrink no faster than relative translation + |ω| * radius.
export function sweep(p, end, dt, paddle, offset) {
  const delta = end.clone().sub(p);
  const center = new Vector3(), orientation = new Quaternion();
  const ball = new Vector3(), point = new Vector3(), n = new Vector3();
  let best = null;
  function check(type, origin, half, bound) {
    let u = 0;
    for (let i = 0; i < 96 && u <= (best?.u ?? 1); i++) {
      ball.copy(p).addScaledVector(delta, u);
      if (type === 'hit') {
        const { prev, next } = paddle;
        const t = (offset + dt * u) / paddle.dt;
        center.lerpVectors(prev.position, next.position, t);
        orientation.slerpQuaternions(prev.quaternion, next.quaternion, t);
        point.subVectors(ball, center).applyQuaternion(orientation.invert());
        blade(point);
        point.applyQuaternion(orientation.invert()).add(center);
      } else {
        point.subVectors(ball, origin);
        point.set(clamp(point.x, half.x), clamp(point.y, half.y), clamp(point.z, half.z)).add(origin);
      }
      const gap = n.subVectors(ball, point).length() - R;
      if (gap <= 1e-7) {
        const surface = new Vector3();
        if (type === 'hit') surface.subVectors(point, center).cross(paddle.angular).negate().add(paddle.linear);
        const relative = delta.clone().addScaledVector(surface, -dt);
        if (n.lengthSq() < 1e-20) n.copy(relative).negate();
        n.normalize();
        if (relative.dot(n) < 0) best = { type, u, n: n.clone(), point: point.clone(), surface };
        return;
      }
      if (gap > bound * (1 - u)) return;
      u += gap / bound;
    }
  }
  const travel = delta.length();
  for (const [type, origin, half] of boxes) check(type, origin, half, travel);
  if (paddle) {
    const relative = delta.clone().addScaledVector(paddle.linear, -dt).length();
    center.lerpVectors(paddle.prev.position, paddle.next.position, offset / paddle.dt);
    if (p.distanceTo(center) <= R + .081 + relative)
      check('hit', null, null, relative + .081 * paddle.angular.length() * dt);
  }
  return best;
}
