const sounds = {
  launch: [290, 540, .09], hit: [1050, 330, .065], table: [650, 260, .05], net: [165, 90, .12],
  success: [620, 1240, .19], miss: [245, 125, .22], out: [310, 130, .17],
};
let context;
export function unlock() {
  if (!window.AudioContext) return;
  try {
    context ??= new AudioContext();
    context.resume().catch(() => {});
  } catch { /* Audio is optional. */ }
}
export function play(type, volume) {
  if (!volume || context?.state !== 'running' || !sounds[type]) return;
  const [from, to, length] = sounds[type];
  const t = context.currentTime;
  const tone = context.createOscillator(), env = context.createGain();
  tone.type = 'triangle';
  tone.frequency.setValueAtTime(from, t);
  tone.frequency.exponentialRampToValueAtTime(to, t + length);
  env.gain.setValueAtTime(0, t);
  env.gain.linearRampToValueAtTime(volume * .002, t + .003);
  env.gain.exponentialRampToValueAtTime(.0001, t + length);
  tone.connect(env).connect(context.destination);
  tone.start(t);
  tone.stop(t + length);
}
