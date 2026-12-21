import { Session, launchOptions } from './session.js';
import test from 'node:test';
import assert from 'node:assert/strict';

const hit = { type:'hit', after:8, paddleSpeed:3 };
const options = { mode:'alternate', count:2, interval:.5 };
test('presets never receive custom overrides and target/angle controls are exclusive', () => {
  const o = { mode:'forehand', speed:6, angle:12, direction:1, spin:0, targetX:0 };
  assert.equal(launchOptions(o,0).targetX,undefined);
  assert.equal(launchOptions(o,0).speed,undefined);
  o.mode = 'custom';
  assert.equal(launchOptions(o,1).targetX,0);
  assert.equal(launchOptions(o,1).angle,undefined);
  o.manual = true;
  assert.equal(launchOptions(o,1).targetX,undefined);
  assert.equal(launchOptions(o,1).angle,12);
});
function start(o=options) {
  const rally = {
    launch(value) { this.options = value; },
    step(dt,a,b) { this.args = [dt,a,b]; return this.events ?? []; },
  };
  const session = new Session(rally);
  session.start(o);
  for (let i=0;i<720;i++) session.tick(null,null);
  assert.equal(session.phase,'flight');
  assert.equal(rally.options.index,0);
  return session;
}

test('a gap disables both collision endpoints without freezing the ball', () => {
  const s = start(), a = {segment:1}, b = {segment:2};
  for (const [p,q] of [[null,a],[a,null],[a,b]]) {
    s.tick(p,q);
    assert.deepEqual(s.rally.args,[1/240,null,null]);
  }
  s.tick(b,b);
  assert.deepEqual(s.rally.args,[1/240,b,b]);
});

test('interrupted rally does not commit tentative hit or advance index', () => {
  const s = start();
  s.rally.events = [hit];
  s.tick();
  s.pause();
  assert.equal(s.stats.hits,0);
  assert.equal(s.stats.serves,0);
  s.start(options);
  for (let i=0;i<720;i++) s.tick();
  assert.equal(s.rally.options.index,0);
});

test('net not terminal, one result per serve, next launch uses zero-based index', () => {
  const s = start();
  s.rally.events = [hit,{type:'net'}];
  s.tick();
  assert.equal(s.phase,'flight');
  s.rally.events = [{type:'table',point:{x:.1,z:-1}},{type:'success'}];
  s.tick();
  assert.equal(s.stats.success,1);
  assert.equal(s.stats.net,1);
  assert.equal(s.stats.sumSpeed,8);
  assert.equal(s.stats.landings.length,1);
  for (let i=0;i<120;i++) s.tick();
  assert.equal(s.rally.options.index,1);
  s.rally.events = [{type:'miss'}];
  s.tick();
  assert.equal(s.phase,'finished');
  assert.equal(s.stats.best,1);
  assert.equal(s.stats.streak,0);
});

test('unlimited session continues after configured count', () => {
  const s = start({...options, mode:'infinite',count:1});
  s.rally.events = [{type:'out'}];
  s.tick();
  assert.equal(s.phase,'interval');
  assert.equal(s.stats.out,1);
});
