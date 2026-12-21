import { Quaternion, Vector3 } from 'three';
import { Rally } from './rally.js';
import { createCourt } from './court.js';
import { Clock, STEP, calibration, blend } from './motion.js';
import { Session } from './session.js';
import { settings } from './settings.js';
import { unlock, play } from './sound.js';

const $ = id => document.getElementById(id);
const text = (id, value) => {
  if ($(id).textContent !== String(value)) $(id).textContent = value;
};
const clock = new Clock(), previousBall = new Vector3();
const tail = [], swing = [], paddleVelocity = new Vector3();
let gameOrbit, previewOrigin, previewGeneration, previewLast;
let motion, court, session, options, controls, transform, generation;
let active = false, previous, current, paddleSpeed, feedback, lastHud, record = 0;
let angularSpeed = 0;
const running = () => ['flight','countdown','interval'].includes(session.phase);
const percent = (a,b) => `${b ? Math.round(100*a/b) : 0}%`;
const recordKey = 'phoneTracker.bestStreak';

function results() {
  const s = session.stats;
  if (s.best > record) {
    record = s.best;
    try { localStorage.setItem(recordKey, String(record)); } catch { /* optional */ }
  }
  text('result', [
    `${s.serves} подач · ${s.hits} касаний (${percent(s.hits,s.serves)})`,
    `На стол ${s.success} (${percent(s.success,s.serves)}) · Промахи ${s.miss} · Ауты ${s.out}`,
    `Сетка ${s.net} · Серия ${s.best} · Рекорд ${record}`,
    `Возврат ср. ${(s.sumSpeed / (s.hits || 1)).toFixed(1)} / макс. ${s.maxSpeed.toFixed(1)} м/с`,
    `Ракетка ср. ${(s.sumPaddle / (s.hits || 1)).toFixed(1)} / макс. ${s.maxPaddle.toFixed(1)} м/с`,
    `В игре ${s.seconds.toFixed(1)} с · Прерываний трекинга ${s.interruptions}`,
  ].join('\n'));
  const map = $('map'), ctx = map.getContext('2d');
  ctx.fillStyle = '#106192';
  ctx.fillRect(0,0,map.width,map.height);
  ctx.strokeStyle = '#fff';
  ctx.strokeRect(0,0,map.width,map.height);
  ctx.fillStyle = '#fff';
  ctx.fillRect(map.width/2,0,1,map.height);
  for (const {x,z} of s.landings) {
    ctx.fillStyle = '#ffb05c';
    ctx.beginPath();
    ctx.arc((x/1.525+.5)*map.width, (1+z/1.37)*map.height, 4, 0, 2*Math.PI);
    ctx.fill();
  }
}
function layoutPanel(finished) {
  // Leave the canvas interactive beside the form, or above it on narrow screens.
  const wide = window.matchMedia('(min-width: 800px)').matches;
  Object.assign($('setup').style, finished ? { left:'', top:'', transform:'', width:'', maxHeight:'' } : wide
    ? { left:'8px', top:'50%', transform:'translateY(-50%)', width:'min(40%, 440px)', maxHeight:'95%' }
    : { left:'50%', top:'99%', transform:'translate(-50%, -100%)', width:'95%', maxHeight:'52%' });
}
function panel(title) {
  const paused = session.phase === 'paused', finished = session.phase === 'finished';
  court.clear();
  previewOrigin = previewLast = null;
  paddleVelocity.setScalar(0);
  layoutPanel(finished);
  $('hud').hidden = true;
  $('setup').hidden = false;
  $('setup').scrollTop = 0;
  $('summary').hidden = !(paused || finished);
  if (paused || finished) results();
  $('options').hidden = $('instructions').hidden = $('ready').hidden = $('start').hidden = finished;
  $('again').hidden = !paused && !finished;
  $('defaults').hidden = paused || finished;
  controls.lock(paused);
  text('phase', paused ? 'ПАУЗА' : finished ? 'ИТОГИ' : '6DOF / ТРЕНИРОВКА');
  text('heading', title);
  text('start', paused ? 'Задать центр и продолжить' : 'Задать центр и начать');
}
function menu() {
  session = new Session(new Rally(), onEvent);
  panel('Подачи робота');
}
function pause(reason) {
  if (!active || !running()) return;
  session.pause();
  panel(reason);
}
export function lost() {
  if (active && running()) session.stats.interruptions++;
  pause('Потеря позы · задай центр заново');
}
function onEvent(event) {
  const { type, after, before, paddleSpeed: speed } = event;
  play(type, options.volume);
  if (type === 'launch') {
    feedback = 'После отскока';
    tail.length = 0;
    previousBall.copy(session.rally.position);
  }
  if (type === 'hit') feedback = options.velocities ? `Касание ${before.toFixed(1)} → ${after.toFixed(1)} м/с · Ракетка ${speed.toFixed(1)}` : 'Касание!';
  if (type === 'net') feedback = 'Сетка';
  if (type === 'table' && !session.pending.hit) feedback = 'Отбивай!';
  if (['hit','table','net'].includes(type)) court.impact(event);
  if (options.prediction && ['launch','hit','net','table'].includes(type)) court.forecast(session.rally.predict());
}
function start() {
  if (!active || running() || session.phase === 'finished') return;
  const now = performance.now(), anchor = motion.anchor(now);
  if (!anchor) return;
  const values = controls.read();
  if (!values) return;
  options = values;
  if (options.volume) unlock();
  generation = motion.generation;
  transform = calibration(anchor, options);
  previous = current = null;
  paddleVelocity.setScalar(0);
  tail.length = swing.length = 0;
  paddleSpeed = lastHud = 0;
  clock.reset(now, now - motion.offset - options.delay);
  session.start(options);
  $('setup').hidden = true;
  $('hud').hidden = false;
  $('start').blur();
}
export function setupGame(orbit, buffer, OrbitControls) {
  motion = buffer;
  controls = settings($('options'));
  window.addEventListener('resize', () => { if (active) layoutPanel(session.phase === 'finished'); });
  try { record = Number(localStorage.getItem(recordKey)) || 0; } catch { /* optional */ }
  $('debug').onclick = () => {
    $('metrics').hidden = !$('metrics').hidden;
    $('debug').setAttribute('aria-expanded', String(!$('metrics').hidden));
  };
  $('play').onclick = () => {
    if (!court) {
      court = createCourt();
      gameOrbit = new OrbitControls(court.camera, orbit.domElement);
      gameOrbit.minDistance = .15;
      gameOrbit.maxDistance = 10;
    }
    gameOrbit.enabled = false;
    if (active && session) results();
    active = !active;
    document.body.classList.toggle('playing', active);
    $('training').hidden = !active;
    text('play', active ? '← К трекеру' : 'Настольный теннис');
    orbit.enabled = !active;
    if (active) menu();
    $('play').blur();
  };
  $('pause').onclick = () => pause('Перерыв');
  $('calibrate').onclick = () => pause('Повторная калибровка');
  $('stop').onclick = () => { session.phase = 'finished'; panel('Серия завершена'); };
  $('again').onclick = menu;
  $('defaults').onclick = controls.reset;
  $('start').onclick = start;
  document.addEventListener('visibilitychange', () => { if (document.hidden) pause('Вкладка скрыта'); });
  window.addEventListener('blur', () => pause('Пауза'));
  document.addEventListener('keydown', e => {
    if (!active || e.repeat) return;
    if (e.key === 'Escape' && !document.fullscreenElement) return $('play').click();
    if (e.target instanceof Element && e.target.matches('input, select, summary, button')) return;
    if (e.code === 'KeyC') pause('Повторная калибровка');
    if (e.code === 'Space') {
      e.preventDefault();
      if (running()) pause('Перерыв');
      else if (session.phase === 'finished') menu();
      else start();
    }
  });
}
function remember(list, point) {
  list.push(point.clone());
  if (list.length > 60) list.shift();
}
export let simulationTicks = 0;
function tick(time) {
  simulationTicks++;
  previous = current;
  current = transform(motion.at(time));
  if (current && (Math.abs(current.position.x) > 1.8 || current.position.y < 0 || current.position.y > 2.6 || Math.abs(current.position.z - options.distance) > 1.5)) {
    pause('Вне зоны · проверь центр');
    return false;
  }
  const continuous = current && previous && current.segment === previous.segment;
  if (continuous) paddleVelocity.subVectors(current.position, previous.position).divideScalar(STEP);
  else paddleVelocity.setScalar(0);
  paddleSpeed = paddleVelocity.length();
  angularSpeed = continuous ? previous.quaternion.angleTo(current.quaternion) / STEP : 0;
  if (!continuous) swing.length = 0;
  if (current && options.swing) remember(swing, current.position);
  if (session.phase === 'flight') previousBall.copy(session.rally.position);
  session.tick(previous, current);
  if (session.phase === 'flight' && options.trail) remember(tail, session.rally.position);
  if (session.phase === 'finished') {
    panel(session.lastResult);
    return false;
  }
}
function renderPlay(now) {
  const { phase, stats: s, rally, pending } = session;
  const flying = phase === 'flight';
  court.paddle.visible = !!current;
  if (current) {
    const pose = previous?.segment === current.segment ? blend(previous,current,clock.alpha) : current;
    court.paddle.position.copy(pose.position);
    court.paddle.quaternion.copy(pose.quaternion);
  }
  court.ball.visible = flying;
  if (flying) court.ball.position.lerpVectors(previousBall,rally.position,clock.alpha);
  else court.forecast([]);
  court.tail(flying ? tail : []);
  court.swing(swing);
  text('serves', `${s.serves + Number(flying)}/${options.mode === 'infinite' ? '∞' : options.count}`);
  text('hits', s.hits + Number(flying && pending.hit));
  text('returns', `${s.success} · ${percent(s.success,s.serves)}`);
  text('streak', s.streak);
  text('hint', !current ? 'Пробел в данных' : flying ? feedback : phase === 'countdown' ? `Приготовься · ${Math.ceil(session.remaining)}` : session.lastResult);
  $('speeds').hidden = !options.velocities;
  if (options.velocities && (!lastHud || now - lastHud > 80)) {
    lastHud = now;
    text('speeds', `Ракетка ${paddleSpeed.toFixed(1)} м/с · ${angularSpeed.toFixed(1)} рад/с` + (flying ? ` · Мяч ${rally.velocity.length().toFixed(1)} м/с · ${rally.spin.length().toFixed(0)} рад/с` : ''));
  }
}
const rest = { position: new Vector3(), quaternion: new Quaternion() };
function preview(now, values) {
  const sample = motion.live(now) ? motion.latest : null;
  if (!sample || previewGeneration !== motion.generation) {
    previewOrigin = previewLast = null;
    previewGeneration = motion.generation;
  }
  previewOrigin ??= sample;
  court.paddle.visible = true;
  const map = calibration(previewOrigin ?? rest, values), pose = map(sample ?? rest);
  court.paddle.position.copy(pose.position);
  court.paddle.quaternion.copy(pose.quaternion);
  if (!sample) paddleVelocity.setScalar(0);
  else if (previewLast !== sample) {
    if (previewLast?.segment === sample.segment) {
      paddleVelocity.subVectors(pose.position, map(previewLast).position).multiplyScalar(1000 / (sample.time - previewLast.time));
    } else paddleVelocity.setScalar(0);
    previewLast = sample;
  }
}
export function drawGame(renderer, now, aspect) {
  if (!active) return false;
  if (running()) {
    if (generation !== motion.generation) lost();
    else {
      const status = clock.update(now, motion, options.delay, session.phase === 'countdown', tick);
      if (status === 'stream') pause('Задержка потока · задай центр заново');
      if (status === 'stall') pause('Задержка браузера · задай центр заново');
      if (status === 'restart') {
        previous = current = null;
        swing.length = 0;
        paddleVelocity.setScalar(0);
        paddleSpeed = angularSpeed = 0;
        session.start(options);
      }
    }
    if (running()) renderPlay(now);
  }
  const editing = session.phase === 'paused' || session.phase === 'menu';
  const canvas = renderer.domElement;
  const width = canvas.clientWidth, height = canvas.clientHeight;
  if (editing && width && height) {
    const wide = window.matchMedia('(min-width: 800px)').matches;
    const x = wide ? -$('setup').offsetWidth / 2 : 0;
    const y = wide ? 0 : $('setup').offsetHeight * .8;
    const view = court.camera.view;
    if (!view?.enabled || view.offsetX !== x || view.offsetY !== y || view.width !== width || view.height !== height)
      court.camera.setViewOffset(width, height, x, y, width, height);
  } else if (court.camera.view?.enabled) court.camera.clearViewOffset();
  if (editing) {
    options = controls.preview();
    preview(now, options);
    const ready = !!motion.anchor(now);
    $('start').disabled = !ready;
    text('ready', ready ? 'Готово · Пробел — старт / пауза · Esc — выход' : motion.live(now) ? 'Удерживай телефон неподвижно…' : 'Подключи телефон и дождись TRACKING');
  }
  court.update(now / 1000, aspect, options, gameOrbit, paddleVelocity, session.rally.velocity);
  renderer.render(court.scene, court.camera);
  return true;
}
