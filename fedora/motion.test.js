import test from 'node:test';
import assert from 'node:assert/strict';
import { Vector3, Quaternion } from 'three';
import { Motion, Clock, calibration } from './motion.js';

const pose = (source_ms, seq, epoch = 0) => ({ tracking_state: 'TRACKING', source_ms, seq, epoch,
  position: new Vector3(), orientation: new Quaternion() });

test('source_ms preserves sub-ms time, shortest rotation and no extrapolation', () => {
  const m = new Motion();
  m.push(pose(.25,1),500);
  const b = pose(10.25,2);
  b.position.x = .1;
  b.orientation.setFromAxisAngle(new Vector3(0,1,0), .5);
  m.push(b,501);
  assert.equal(m.at(5.25).position.x,.05);
  assert.ok(Math.abs(m.at(5.25).quaternion.angleTo(new Quaternion())-.25)<1e-6);
  assert.equal(m.at(11),null);
  assert.equal(m.at(0),null);
});

test('legacy timestamps and inertial quality accepted only during tracking', () => {
  const m = new Motion();
  const f = { ...pose(undefined), timestamp_ns: 12345678, quality: 'INERTIAL_ONLY' };
  assert.equal(m.push(f,1).time,12.345678);
  assert.equal(m.push({...f, tracking_state:'PAUSED'},2),null);
  assert.equal(m.push({...f, quality:'LOST'},3),null);
  assert.equal(m.latest,undefined);
});

test('loss, epoch, discontinuity, regression, stale sample invalidate old timeline', () => {
  const m = new Motion();
  for (const [f,t] of [[pose(0,1),0],[pose(10,2,1),10],[pose(9,3,1),11],[pose(150,4,1),150],
    [{...pose(155,5,1),position:new Vector3(2,0,0)},155],[pose(300,6,1),160]]) {
    const old = m.generation;
    m.push(f,t);
    assert.equal(m.frames.length,1);
    if (t) assert.ok(m.generation>old);
  }
  assert.equal(m.live(300),false);
});

test('a queued burst is stale until caught up, not a change of source coordinates', () => {
  const m = new Motion();
  m.push(pose(0,1),10);
  const generation = m.generation;
  m.push(pose(5,2),160);
  assert.equal(m.live(160),false);
  for (let i=2;i<=30;i++) m.push(pose(i*5,i+1),160);
  assert.equal(m.live(160),true);
  assert.equal(m.generation,generation);
  assert.equal(m.at(12).time,undefined); // interpolated, not a raw sample
  assert.equal(m.at(12).position.length(),0);
});

test('no interpolation across missing sequence numbers', () => {
  const m = new Motion();
  m.push(pose(0,1),1);
  m.push(pose(10,3),2);
  assert.equal(m.at(5),null);
  assert.equal(m.drops,1);
  assert.notEqual(m.at(0).segment,m.at(10).segment);
});

test('stable calibration handles opposite quaternion signs and applies local offset', () => {
  const m = new Motion();
  for (let i=0;i<=30;i++) {
    const f = pose(i*10,i);
    if (i%2) f.orientation.w = -1;
    m.push(f,i*10);
  }
  const map = calibration(m.anchor(301), { centerX:0,height:1,distance:1.5, pitch:0,yaw:0,roll:0, offsetX:0,offsetY:.1,offsetZ:0,gain:1 });
  assert.deepEqual(map(m.latest).position,new Vector3(0,1,1.5));
  const rotated = map({ position:new Vector3(), quaternion:new Quaternion().setFromAxisAngle(new Vector3(0,0,1), Math.PI/2) });
  assert.ok(rotated.position.distanceTo(new Vector3(-.1,.9,1.5)) < 1e-8);
  assert.equal(m.anchor(500),null);
});

test('30 Hz visual tracking needs twelve still poses in the same epoch for grip calibration', () => {
  const m = new Motion();
  const add = (i, epoch) => m.push(pose(i * 1000 / 30, i + 1, epoch), i * 1000 / 30);
  for (let i = 0; i < 11; i++) add(i, 1);
  assert.equal(m.anchor(334), null);
  add(11, 1);
  assert.ok(m.anchor(367));
  const before = m.latest;
  m.push({ tracking_state: 'PAUSED', position: null, orientation: null }, 400);
  for (let i = 13; i < 24; i++) add(i, 2);
  assert.equal(m.anchor(767), null);
  assert.notEqual(before.segment, m.latest.segment);
  assert.equal(m.at(400), null);
  add(24, 2);
  assert.ok(m.anchor(800));
});

function windowOfPoses(skip = [], edit = () => {}) {
  const m = new Motion();
  for (let i = 0; i <= 60; i++) {
    if (skip.includes(i)) continue;
    const f = pose(i * 5, i, 4);
    edit(f, i);
    m.push(f, i * 5);
  }
  return m;
}

test('anchor tolerates two isolated losses in 300 ms without bridging either physics gap', () => {
  const m = windowOfPoses([15, 45]);
  assert.ok(m.anchor(300));
  assert.equal(m.drops, 2);
  for (const t of [75, 225]) {
    assert.equal(m.at(t), null);
    assert.notEqual(m.at(t - 5).segment, m.at(t + 5).segment);
  }
  assert.ok(windowOfPoses([15,16]).anchor(300));
});

test('anchor rejects excessive holes, mixed epochs, sparse windows, movement and stalls', () => {
  assert.equal(windowOfPoses([15,16,17]).anchor(300), null);
  assert.equal(windowOfPoses([5,10,15,20,25,30,35]).anchor(300), null);
  assert.equal(windowOfPoses([15], (f,i) => { if (i > 15) f.epoch++; }).anchor(300), null);
  assert.equal(windowOfPoses([15], f => { delete f.epoch; }).anchor(300), null);
  assert.equal(windowOfPoses([15], (f,i) => { if (i === 14) f.position.x = .026; }).anchor(300), null);
  assert.equal(windowOfPoses([15], (f,i) => { if (i === 16) f.orientation.setFromAxisAngle(new Vector3(1,0,0), .1); }).anchor(300), null);
  assert.equal(windowOfPoses([0]).anchor(300), null);
  const sparse = new Motion();
  for (let i = 0; i <= 10; i++) sparse.push(pose(i*30,i), i*30);
  assert.equal(sparse.anchor(300), null);
  for (const [source, arrival] of [[45,0],[0,65]]) {
    const m = new Motion();
    for (let i = 0; i <= 30; i++) m.push(pose(i*10 + (i >= 15 ? source : 0), i), i*10 + (i >= 15 ? arrival : 0));
    assert.equal(m.anchor(300 + arrival), null);
  }
});

test('screen face reverses normal, not grip lever or rest center', () => {
  const rest = windowOfPoses().latest;
  for (const face of ['screen','back']) {
    const map = calibration(rest, { face, handleLength:.12, centerX:0,height:1,distance:1.5,
      pitch:0,yaw:0,roll:0, offsetX:0,offsetY:0,offsetZ:0,gain:1 });
    const n = new Vector3(0,0,-1).applyQuaternion(map(rest).quaternion);
    assert.equal(n.z, face === 'screen' ? 1 : -1);
    assert.deepEqual(map(rest).position, new Vector3(0,1,1.5));
    const turned = map({ ...rest, quaternion:new Quaternion().setFromAxisAngle(new Vector3(0,0,1), Math.PI/2) });
    assert.ok(turned.position.distanceTo(new Vector3(-.12,.88,1.5)) < 1e-8);
  }
});

test('queued startup waits without ticks, then replays full history without restarting countdown', () => {
  const m = windowOfPoses(), c = new Clock();
  c.reset(300,255);
  let ticks = 0;
  const tick = () => ticks++;
  assert.equal(c.update(445,m,45,true,tick),'wait');
  assert.equal(ticks,0);
  for (let i=61;i<=100;i++) m.push(pose(i*5,i,4),500);
  assert.equal(c.update(500,m,45,true,tick),'ok');
  assert.equal(ticks,48);
  assert.equal(c.update(650,m,45,false,tick),'wait');
  assert.equal(c.update(800,m,45,false,tick),'stream');
  assert.equal(c.update(1000,m,45,true,tick),'stream');
  assert.equal(ticks,48);
});

test('only countdown may restart after incomplete history; long stalls never replay', () => {
  for (const countdown of [false,true]) {
    const c = new Clock(), m = windowOfPoses([40]);
    c.reset(100,55);
    assert.equal(c.update(300,m,45,countdown,()=>assert.fail()),countdown ? 'restart' : 'stall');
    assert.equal(c.source,countdown ? 255 : 55);
    for (let i=61;i<=160;i++) m.push(pose(i*5,i,4),i*5);
    assert.equal(c.update(800,m,45,countdown,()=>assert.fail()),'stall');
  }
});

test('fixed steps independent of rendering frequency, long stalls are rejected', () => {
  for (const hz of [30,60,90,144]) {
    const c = new Clock();
    c.reset(0,1000);
    const ticks = [];
    for (let i=1;i<=hz;i++) c.advance(i*1000/hz,1000+i*1000/hz,t => ticks.push(t));
    assert.equal(ticks.length,240);
    assert.ok(Math.abs(ticks.at(-1)-2000)<1e-6);
    assert.equal(c.advance(1200,2200,()=>assert.fail()),false);
  }
});
