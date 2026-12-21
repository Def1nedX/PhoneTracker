// Parse integer nanoseconds before any conversion to floating point. Old senders
// used JSON numbers, so their precision may already be limited by JSON.parse.
function ns(value) {
  if (typeof value === 'string' ? !/^(0|[1-9]\d{0,18})$/.test(value)
    : !Number.isInteger(value) || value < 0 || value > 1e19) return;
  const n = BigInt(value);
  if (n <= 9223372036854775807n) return n;
}

function ms(n) {
  return Number(n / 1000000n) + Number(n % 1000000n) / 1e6;
}

export function parseFrame(data) {
  let f;
  try { f = JSON.parse(data.toString()); } catch { return; }
  const { tracking_state, position: p, orientation: q } = f ?? {};
  if (typeof tracking_state !== 'string' || !/^[A-Z_]{1,48}$/.test(tracking_state)) return;
  const timestamp = ns(f.timestamp_ns);
  if (timestamp === undefined) return;
  const out = { timestamp_ns: Number(timestamp), tracking_state, source_ms: ms(timestamp) };
  for (const key of ['seq', 'epoch']) {
    if (f[key] === undefined) continue;
    if (!Number.isSafeInteger(f[key]) || f[key] < 0) return;
    out[key] = f[key];
  }
  for (const key of ['quality', 'reason']) {
    const value = f[key];
    if (typeof value === 'string' && value.length <= (key === 'quality' ? 64 : 256) &&
        value.trim() && !/[\u0000-\u001f]/.test(value)) out[key] = value;
  }
  for (const key of ['gyro_hz', 'accel_hz', 'camera_hz', 'pose_hz', 'send_hz']) {
    if (Number.isFinite(f[key]) && f[key] > 0 && f[key] <= 100000) out[key] = f[key];
  }
  if (tracking_state !== 'TRACKING') return { ...out, position: null, orientation: null };
  if (f.predicted !== undefined) {
    if (typeof f.predicted !== 'boolean') return;
    out.predicted = f.predicted;
  }
  if (f.ar_timestamp_ns !== undefined) {
    const ar = ns(f.ar_timestamp_ns);
    if (ar === undefined || ar > timestamp) return;
    out.ar_timestamp_ns = Number(ar);
  }
  if (!p || !q || ![p.x, p.y, p.z, q.x, q.y, q.z, q.w].every(Number.isFinite)) return;
  const length = Math.hypot(q.x, q.y, q.z, q.w);
  if (!Number.isFinite(length) || length < 1e-8) return;
  out.position = { x: p.x, y: p.y, z: p.z };
  out.orientation = { x: q.x / length, y: q.y / length, z: q.z / length, w: q.w / length };
  const source = ns(f.source_ns);
  const sent = ns(f.send_ns);
  const visual = ns(f.visual_ns);
  if (source) {
    out.source_ms = ms(source);
    if (sent >= source) out.formation_ms = ms(sent - source);
    if (visual && visual <= source) out.visual_age_ms = ms(source - visual);
  }
  if (Number.isFinite(f.correction_m) && f.correction_m >= 0) out.correction_m = f.correction_m;
  return out;
}

// Per sender. Never discard a pause because its camera timestamp is repeated or zero.
export function createReceiver() {
  let lastSeq = -1;
  return data => {
    const frame = parseFrame(data);
    if (!frame) return;
    if (frame.seq !== undefined) {
      if (frame.seq <= lastSeq) return;
      lastSeq = frame.seq;
    }
    return frame;
  };
}

// One in-flight write, one state boundary and the newest live pose per viewer.
export function createPublisher(write, clock) {
  let busy = false, connection, boundary, latest;
  function flush() {
    if (busy || (!connection && !boundary && !latest)) return;
    const item = connection ?? boundary ?? latest;
    if (connection) connection = undefined;
    else if (boundary) boundary = undefined;
    else latest = undefined;
    const { frame, arrival } = item;
    const event = arrival === undefined ? frame : { ...frame, node_ms: clock() - arrival };
    if (event.tracking_state === 'TRACKING' && event.node_ms >= 250) return;
    busy = true;
    write(event, () => { busy = false; flush(); });
  }
  return (frame, arrival) => {
    if ('connected' in frame) {
      connection = { frame };
      boundary = latest = undefined;
    } else if (frame.tracking_state === 'TRACKING') latest = { frame, arrival };
    else {
      latest = undefined;
      boundary = { frame, arrival };
    }
    flush();
  };
}
