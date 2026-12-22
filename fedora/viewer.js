import * as THREE from 'three';
import { setupGame, lost, drawGame, simulationTicks } from './game.js';
import { Motion } from './motion.js';
import { OrbitControls } from './OrbitControls.js';
import { RoundedBoxGeometry } from './RoundedBoxGeometry.js';

const canvas = document.querySelector('canvas');
const state = document.querySelector('#state');
const fps = document.querySelector('#fps');
const coords = document.querySelector('#coords');
const emptyCoords = coords.innerHTML;
const sensorReadout = document.createElement('span');
coords.before(sensorReadout);
const reference = document.createTextNode('');
sensorReadout.append(reference, coords);
const fullscreen = document.createElement('button');
function fullscreenLabel() {
  fullscreen.textContent = document.fullscreenElement ? 'Выйти из полного экрана' : 'Полный экран';
}
if (document.fullscreenEnabled) {
  document.querySelector('header').append(fullscreen);
  document.addEventListener('fullscreenchange', fullscreenLabel);
  fullscreenLabel();
  fullscreen.onclick = async () => {
    fullscreen.blur();
    try {
      if (document.fullscreenElement) await document.exitFullscreen();
      else await document.documentElement.requestFullscreen();
    } catch { fullscreen.textContent = 'Полный экран недоступен'; }
  };
}
const renderer = new THREE.WebGLRenderer({ canvas, antialias: true });
renderer.setPixelRatio(Math.min(devicePixelRatio, 2));
const scene = new THREE.Scene();
scene.background = new THREE.Color(0x0c1421);
const camera = new THREE.PerspectiveCamera(45, 1, 0.001, 500);
camera.position.set(0.22, 0.17, 0.42);
const orbit = new OrbitControls(camera, canvas);
orbit.enableDamping = true;
orbit.minDistance = 0.045;
orbit.maxDistance = 100;
new ResizeObserver(() => {
  const { clientWidth: w, clientHeight: h } = canvas;
  if (!w || !h) return;
  renderer.setSize(w, h, false);
  camera.aspect = w / h;
  camera.updateProjectionMatrix();
}).observe(canvas.parentElement);

scene.add(new THREE.GridHelper(10, 100, 0x425675, 0x23334b));
scene.add(new THREE.HemisphereLight(0xeef7ff, 0x7085aa, 2));
const key = new THREE.DirectionalLight(0xffffff, 2.4);
key.position.set(2, 4, 3);
scene.add(key);
function axes(size) {
  return new THREE.AxesHelper(size).setColors(0xff657a, 0x67ed99, 0x65aaff);
}
scene.add(axes(0.3));
const phone = new THREE.Group();
phone.visible = false;
scene.add(phone);
const motion = new Motion();
setupGame(orbit, motion, OrbitControls);
phone.add(axes(0.115));
function part(w, h, d, radius, color, x, y, z) {
  const mesh = new THREE.Mesh(new RoundedBoxGeometry(w, h, d, 4, radius),
    new THREE.MeshStandardMaterial({ color, roughness: 0.38, metalness: 0.25 }));
  mesh.position.set(x, y, z);
  phone.add(mesh);
}
// Metres, portrait: glass faces +Z, speaker at +Y, cameras on the back.
part(0.074, 0.154, 0.009, 0.004, 0x95aac4, 0, 0, 0);
part(0.072, 0.152, 0.003, 0.0015, 0x111a26, 0, 0, 0.0035);
part(0.067, 0.14, 0.001, 0.0005, 0x167aab, 0, 0, 0.005);
part(0.016, 0.0016, 0.001, 0.0005, 0x62718a, 0, 0.073, 0.005);
part(0.022, 0.0015, 0.0006, 0.0003, 0xe2faff, 0, -0.066, 0.0056);
part(0.002, 0.018, 0.003, 0.001, 0x607696, 0.037, 0.025, 0);
for (const y of [0.062, 0.045]) {
  const lens = new THREE.Mesh(new THREE.CylinderGeometry(0.007, 0.007, 0.003, 32),
    new THREE.MeshStandardMaterial({ color: 0x13223c }));
  lens.rotation.x = Math.PI / 2;
  lens.position.set(0.023, y, -0.005);
  phone.add(lens);
}
function center() {
  const target = phone.visible ? phone.position : new THREE.Vector3();
  camera.position.sub(orbit.target).add(target);
  orbit.target.copy(target);
  orbit.update();
}
document.querySelector('#center').onclick = center;

const geometry = new THREE.BufferGeometry();
const points = new THREE.BufferAttribute(new Float32Array(4096 * 6), 3);
points.setUsage(THREE.DynamicDrawUsage);
geometry.setAttribute('position', points);
geometry.setDrawRange(0, 0);
const trail = new THREE.LineSegments(geometry, new THREE.LineBasicMaterial({ color: 0x46edcf }));
trail.frustumCulled = false;
scene.add(trail);
const history = [];
let dirty = false;
function clearTrail() {
  history.length = 0;
  geometry.setDrawRange(0, 0);
}
document.querySelector('#clear').onclick = clearTrail;
function updateTrail(now) {
  while (history.length && now - history[0].time > 5000) {
    history.shift();
    dirty = true;
  }
  if (!dirty) return;
  let count = 0;
  for (let i = 1; i < history.length; i++) {
    if (!history[i].join) continue;
    for (const { x, y, z } of [history[i - 1], history[i]]) points.setXYZ(count++, x, y, z);
  }
  points.needsUpdate = true;
  geometry.setDrawRange(0, count);
  dirty = false;
}

const arrivals = [];
const labels = new Map([['TRACKING', 'Отслеживание'], ['PAUSED', 'Пауза'], ['STOPPED', 'Остановлено']]);
let connected = false;
let last = 0;
let tracking = false;
let first = true;
let telemetry = {}, rendered = 0, since = performance.now(), previousTicks = 0;
const metric = key => Number.isFinite(telemetry[key]) ? telemetry[key].toFixed(1) : '—';
function diagnostics(now) {
  rendered++;
  if (now - since < 500) return;
  const rate = Math.round(rendered * 1000 / (now - since));
  const ticks = Math.round((simulationTicks - previousTicks) * 1000 / (now - since));
  previousTicks = simulationTicks;
  rendered = 0;
  since = now;
  const text = `Рендер ${rate} FPS · Вход ${arrivals.length} Гц · Пропуски ${motion.drops}\n` +
    `Гиро ${metric('gyro_hz')} · Акс ${metric('accel_hz')} · Кадры камеры ${metric('camera_hz')} Гц\n` +
    `Поза ${metric('pose_hz')} · Отправка ${metric('send_hz')} · Симуляция ${ticks} Гц\n` +
    `Опора ${metric('visual_age_ms')} мс · Состояние ${telemetry.tracking_state ?? '—'}\n` +
    `RTT ${metric('rtt_ms')} · Сборка ${metric('formation_ms')} · Node ${metric('node_ms')} мс\n` +
    `Джиттер ${motion.jitter.toFixed(1)} · С приёма ${connected ? Math.round(now-last) : '—'} мс\n` +
    `Поправка ${Number.isFinite(telemetry.correction_m) ? (1000*telemetry.correction_m).toFixed(1) : '—'} мм · Epoch ${telemetry.epoch ?? '—'} · № ${telemetry.seq ?? '—'}\n` +
    `${telemetry.quality ?? telemetry.tracking_state ?? '—'} ${telemetry.reason ?? ''}`;
  document.querySelector('#metrics').textContent = text;
}
let pendingStatus = null;
function status(text, live = false) {
  pendingStatus = text;
  tracking = live;
  phone.visible = live;
  if (!live) lost();
}
function updateReadout() {
  if (pendingStatus === null) return;
  if (state.textContent !== pendingStatus) state.textContent = pendingStatus;
  state.classList.toggle('live', tracking);
  const source = telemetry.reason?.startsWith('APRILTAG') ? 'Camera2 · сцена' : 'androidSensorPose';
  reference.data = tracking ? source + ' · ' : '';
  const p = phone.position;
  coords.innerHTML = tracking
    ? `<b>X</b> ${p.x.toFixed(3)} &nbsp; <b>Y</b> ${p.y.toFixed(3)} &nbsp; <b>Z</b> ${p.z.toFixed(3)} м`
    : emptyCoords;
  pendingStatus = null;
}
function reset(online, message) {
  connected = online;
  last = performance.now();
  arrivals.length = 0;
  first = true;
  motion.reset();
  telemetry = {};
  clearTrail();
  status(message);
}
function receive(frame) {
  if ('connected' in frame) {
    reset(frame.connected, frame.connected ? 'Ожидание данных' : 'Телефон не подключён');
    return;
  }
  const now = performance.now();
  telemetry = frame;
  const segment = motion.segment, generation = motion.generation;
  const sample = motion.push(frame, now);
  const join = tracking && motion.segment === segment;
  if (generation !== motion.generation) lost();
  last = now;
  arrivals.push(now);
  const mode = frame.tracking_state;
  const source = frame.reason?.startsWith('APRILTAG') ? 'Camera2' : 'ARCore';
  const label = frame.quality === 'INERTIAL_ONLY' ? 'Только IMU' : frame.predicted ? `${source} + IMU прогноз` : 'Отслеживание';
  status(sample ? label : mode === 'TRACKING' ? 'Нет надёжной позы' : labels.get(mode) ?? mode, !!sample);
  if (!sample) return;
  const p = sample.position;
  phone.position.copy(p);
  phone.quaternion.copy(sample.quaternion);
  if (first) center();
  first = false;
  history.push({ ...p, time: now, join });
  if (history.length > 4097) history.shift();
  dirty = true;
}
function connect() {
  const socket = new WebSocket(`${location.protocol === 'https:' ? 'wss' : 'ws'}://${location.host}/stream`);
  socket.onmessage = event => receive(JSON.parse(event.data));
  socket.onclose = () => {
    reset(false, 'Нет связи с сервером · Повторное подключение…');
    setTimeout(connect, 1500);
  };
}
connect();
renderer.setAnimationLoop(() => {
  const now = performance.now();
  if (connected && tracking && now - last >= 1000) status('Нет свежих данных');
  while (arrivals.length && now - arrivals[0] >= 1000) arrivals.shift();
  diagnostics(now);
  if (fps.textContent !== String(arrivals.length)) fps.textContent = String(arrivals.length);
  updateReadout();
  if (drawGame(renderer, now, camera.aspect)) return;
  updateTrail(now);
  orbit.update();
  renderer.render(scene, camera);
});
