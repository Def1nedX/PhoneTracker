import * as THREE from 'three';

const HALF_WIDTH = 0.7625;
const HALF_LENGTH = 1.37;
const NET_HEIGHT = 0.1525;

function put(parent, object, x, y, z) {
  object.position.set(x, y, z);
  parent.add(object);
  return object;
}

function solid(color, roughness = 0.55) {
  return new THREE.MeshStandardMaterial({ color, roughness });
}

function lit(color) {
  return new THREE.MeshBasicMaterial({ color, toneMapped: false });
}

// Shared by the contact shadows and the ball's halo; no canvas or shadow pass.
function softSpot() {
  const size = 64;
  const data = new Uint8Array(size * size * 4);
  for (let i = 0; i < size * size; i++) {
    const x = 2 * ((i % size) + 0.5) / size - 1;
    const y = 2 * (Math.floor(i / size) + 0.5) / size - 1;
    data.set([255, 255, 255, 255 * Math.max(0, 1 - x*x - y*y) ** 3], i * 4);
  }
  const texture = new THREE.DataTexture(data, size, size);
  texture.magFilter = THREE.LinearFilter;
  texture.needsUpdate = true;
  return texture;
}

export function createCourt() {
  const scene = new THREE.Scene();
  const camera = new THREE.PerspectiveCamera(46, 1, 0.025, 32);
  scene.background = new THREE.Color(0x091426);
  scene.fog = new THREE.FogExp2(scene.background, 0.065);
  scene.add(new THREE.HemisphereLight(0xe7f5ff, 0x6484ae, 1.65));
  put(scene, new THREE.DirectionalLight(0xfff3de, 2.1), -3, 5, 2);
  put(scene, new THREE.DirectionalLight(0x65dfff, 1.7), 2, 2, -4);

  const cube = new THREE.BoxGeometry();
  const sphere = new THREE.SphereGeometry(1, 32, 20);
  const plane = new THREE.PlaneGeometry();
  const spot = softSpot();
  function shape(parent, geometry, material, x, y, z, w, h, d) {
    const mesh = put(parent, new THREE.Mesh(geometry, material), x, y, z);
    mesh.scale.set(w, h, d);
    return mesh;
  }
  const box = (parent, ...args) => shape(parent, cube, ...args);
  const oval = (parent, ...args) => shape(parent, sphere, ...args);
  function shadow(y, w, d, opacity) {
    const material = new THREE.MeshBasicMaterial({
      color: 0x01091b, map: spot, opacity, transparent: true, depthWrite: false,
    });
    const mesh = shape(scene, plane, material, 0, y, 0, w, d, 1);
    mesh.rotation.x = -Math.PI / 2;
    return mesh;
  }

  const navy = solid(0x152941);
  const white = solid(0xe5f3ff, 0.32);
  const ice = lit(0x71faff);
  const stripe = lit(0xe1faff);
  const steel = solid(0x375471, 0.35);
  const dark = solid(0x060e20, 0.27);
  const sides = [-1, 1];

  // Recessed floor lanes and a softly lit back wall frame the playing area.
  box(scene, solid(0x162840), 0, -0.79, 0, 24, 0.06, 24);
  box(scene, navy, 0, 1.24, -5, 24, 4, 0.1);
  const lane = lit(0x285679);
  box(scene, lane, 0, -0.6, -4.94, 24, 0.025, 0.01);
  for (const s of sides) {
    box(scene, lane, s * 1.45, -0.759, 0, 0.022, 0.002, 9.9);
    for (let i = 0; i < 5; i++) {
      const x = s * (1.45 + i * 0.95);
      box(scene, lane, x, 0.4, -4.94, 0.018, 2, 0.01);
      box(scene, ice, x, 1.2, -4.93, 0.022, 0.38, 0.01);
    }
  }
  shadow(-0.758, 3.8, 5.8, 0.8);

  const width = HALF_WIDTH * 2;
  const length = HALF_LENGTH * 2;
  box(scene, solid(0x106192, 0.83), 0, -0.025, 0, width, 0.05, length);
  box(scene, navy, 0, -0.085, 0, width - 0.02, 0.07, length - 0.02);
  box(scene, ice, 0, -0.054, 0, width - 0.016, 0.006, length - 0.016);
  box(scene, stripe, 0, 0.0003, 0, 0.003, 0.0006, length - 0.04);
  for (const s of sides) {
    box(scene, stripe, s * (HALF_WIDTH - 0.01), 0.0003, 0, 0.02, 0.0006, length);
    box(scene, stripe, 0, 0.0003, s * (HALF_LENGTH - 0.01), width - 0.04, 0.0006, 0.02);
    for (const end of sides) {
      box(scene, steel, s * 0.62, -0.44, end * 1.07, 0.062, 0.64, 0.062);
    }
    box(scene, navy, s * 0.825, 0.05, 0, 0.027, 0.205, 0.035);
    box(scene, steel, s * 0.785, -0.04, 0, 0.11, 0.026, 0.036);
  }

  // Batch the woven net into a single line draw, leaving open sightlines.
  const threads = [];
  for (let i = -55; i <= 55; i++) {
    const x = i * 0.015;
    threads.push(x, 0, 0, x, NET_HEIGHT, 0);
  }
  for (let i = 1; i <= 9; i++) {
    threads.push(-0.825, i * 0.015, 0, 0.825, i * 0.015, 0);
  }
  const weave = new THREE.BufferGeometry();
  weave.setAttribute('position', new THREE.Float32BufferAttribute(threads, 3));
  scene.add(new THREE.LineSegments(weave, new THREE.LineBasicMaterial({
    color: 0x041126, transparent: true, opacity: 0.56, depthWrite: false,
  })));
  box(scene, stripe, 0, NET_HEIGHT - 0.005, 0, 1.68, 0.01, 0.006);

  // The head moves independently so the feed port stays aligned with the serve.
  const robot = put(scene, new THREE.Group(), 0, 0, -1.692);
  box(robot, navy, 0, -0.24, 0, 0.15, 1.04, 0.15);
  oval(robot, white, 0, 0.415, 0, 0.195, 0.2, 0.125);
  const head = put(robot, new THREE.Group(), 0, 0.735, 0);
  oval(head, white, 0, 0, 0, 0.26, 0.17, 0.155);
  oval(head, dark, 0, -0.005, 0.077, 0.222, 0.131, 0.105);
  box(head, steel, 0, 0.19, 0, 0.013, 0.09, 0.013);
  oval(head, ice, 0, 0.243, 0, 0.026, 0.026, 0.026);
  const eyes = [];
  const blush = lit(0xff859f);
  for (const s of sides) {
    oval(head, steel, s * 0.245, 0, 0, 0.047, 0.08, 0.075);
    oval(head, ice, s * 0.27, 0, 0.038, 0.016, 0.045, 0.028);
    eyes.push(oval(head, ice, s * 0.082, 0.013, 0.174, 0.022, 0.041, 0.012));
    oval(head, blush, s * 0.133, -0.031, 0.16, 0.024, 0.009, 0.006);
    oval(robot, steel, s * 0.19, 0.4, 0, 0.061, 0.105, 0.067).rotation.z = s * 0.35;
    oval(robot, white, s * 0.219, 0.32, 0.045, 0.066, 0.068, 0.067);
  }
  put(head, new THREE.Mesh(new THREE.TorusGeometry(0.035, 0.006, 8, 32, Math.PI), ice),
    0, -0.028, 0.18).rotation.z = Math.PI;
  const port = put(robot, new THREE.Group(), 0, 0.32, 0.132);
  put(port, new THREE.Mesh(new THREE.CylinderGeometry(0.072, 0.085, 0.062, 48), navy),
    0, 0, -0.023).rotation.x = Math.PI / 2;
  put(port, new THREE.Mesh(new THREE.CircleGeometry(0.055, 48), lit(0x020715)), 0, 0, 0.009);
  put(port, new THREE.Mesh(new THREE.TorusGeometry(0.055, 0.005, 10, 48), ice), 0, 0, 0.01);

  // Static set was authored relative to the tabletop; moving parts use world metres.
  const arena = new THREE.Group();
  arena.add(...scene.children.slice().filter(child => !child.isLight));
  arena.position.y = .76;
  scene.add(arena);
  const paddle = put(scene, new THREE.Group(), 0, 1.04, 1.54);
  const face = new THREE.MeshBasicMaterial({
    color: 0x38f5ff, transparent: true, opacity: 0.21, depthWrite: false,
    side: THREE.DoubleSide, toneMapped: false,
  });
  const blade = new THREE.CylinderGeometry(1, 1, .012, 64).rotateX(Math.PI / 2).scale(.075, .08, 1);
  put(paddle, new THREE.Mesh(blade, face), 0, 0, 0).renderOrder = 3;
  for (const sign of sides) {
    const rim = new THREE.TorusGeometry(.073, .002, 8, 64).scale(1, .08/.075, 1);
    put(paddle, new THREE.Mesh(rim, sign > 0 ? ice : blush), 0, 0, sign * .004);
  }
  const grip = put(paddle, new THREE.Group(), 0, -.08, 0);
  put(grip, new THREE.Mesh(new THREE.CylinderGeometry(.014, .018, 1, 24), navy), 0, -.5, 0);
  for (const y of [-.035, -.965]) {
    put(grip, new THREE.Mesh(new THREE.CylinderGeometry(.0185, .0185, .07, 24), ice), 0, y, 0);
  }
  const axes = new THREE.AxesHelper(.14);
  const normal = new THREE.ArrowHelper(new THREE.Vector3(0,0,-1), new THREE.Vector3(), .2, 0xffda55);
  const collider = new THREE.LineSegments(new THREE.WireframeGeometry(blade),
    new THREE.LineBasicMaterial({ color: 0x9cff71, transparent: true, opacity: .65 }));
  const spotOnFace = oval(paddle, lit(0xffda55), 0, 0, -.006, .009, .009, .009);
  paddle.add(axes, normal, collider);
  const paddleArrow = new THREE.ArrowHelper(), ballArrow = new THREE.ArrowHelper();
  scene.add(paddleArrow, ballArrow);
  paddleArrow.setColor(0x38f5ff);
  ballArrow.setColor(0xffad51);
  function velocity(arrow, body, vector) {
    const speed = vector?.length() ?? 0;
    arrow.visible = body.visible && speed > .01;
    if (!arrow.visible) return;
    arrow.position.copy(body.position);
    arrow.setDirection(vector.clone().normalize());
    arrow.setLength(Math.min(.8, speed * .1));
  }

  const ball = put(scene, new THREE.Mesh(new THREE.SphereGeometry(0.02, 40, 24),
    new THREE.MeshStandardMaterial({ color: 0xff810a, emissive: 0xff5400, roughness: 0.38, toneMapped: false })),
    0, 1.08, -1.55);
  const halo = new THREE.Sprite(new THREE.SpriteMaterial({
    map: spot, color: 0xff7800, blending: THREE.AdditiveBlending, depthWrite: false, toneMapped: false,
  }));
  halo.scale.setScalar(0.116);
  halo.renderOrder = 2;
  ball.add(halo);
  const contact = shadow(.761, 1, 1, .8);
  function path(color, dashed = false) {
    const geometry = new THREE.BufferGeometry();
    const attribute = new THREE.BufferAttribute(new Float32Array(3 * 512), 3).setUsage(THREE.DynamicDrawUsage);
    geometry.setAttribute('position', attribute);
    const material = dashed ? new THREE.PointsMaterial({ size: .012, color }) : new THREE.LineBasicMaterial({ color });
    const line = dashed ? new THREE.Points(geometry, material) : new THREE.Line(geometry, material);
    line.frustumCulled = false;
    scene.add(line);
    return points => {
      const n = Math.min(points.length, 512);
      for (let i = 0; i < n; i++) attribute.setXYZ(i, points[i].x, points[i].y, points[i].z);
      attribute.needsUpdate = true;
      geometry.setDrawRange(0, n);
    };
  }
  const forecast = path(0x8bffbd, true), tail = path(0xffad51), swing = path(0x72e8ff);
  const marker = put(scene, new THREE.Mesh(new THREE.RingGeometry(.9, 1, 48), stripe), 0, 0, 0);
  marker.visible = false;
  let flashed = -Infinity;
  function impact(event) {
    marker.position.copy(event.point);
    marker.material = event.type === 'hit' ? blush : stripe;
    marker.rotation.x = event.type === 'table' ? -Math.PI/2 : 0;
    if (event.type === 'table') marker.position.y = .764;
    flashed = performance.now();
  }
  function clear() {
    forecast([]); tail([]); swing([]);
    flashed = -Infinity;
    marker.visible = ball.visible = paddle.visible = false;
  }
  clear();

  let lastView, lastHeight, lastDistance;
  function update(nowSeconds, aspect, options = {}, orbit, paddleVelocity, ballVelocity) {
    const { view = 'player', cameraHeight: height = 1.79, cameraDistance: distance = 2.62, fov = 50 } = options;
    grip.scale.y = options.handleLength ?? .11;
    normal.visible = !!options.normal;
    spotOnFace.visible = !!options.contact;
    collider.visible = !!options.collider;
    axes.visible = !!options.axes;
    velocity(paddleArrow, paddle, options.velocities ? paddleVelocity : null);
    velocity(ballArrow, ball, options.velocities ? ballVelocity : null);
    const age = nowSeconds - flashed / 1000;
    marker.visible = !!options.contact && age < .23;
    marker.scale.setScalar(.035 + Math.min(.23, age) * .36);
    if (orbit) orbit.enabled = view === 'free';
    // Resize and FOV changes must not reset a manually positioned camera.
    if (view !== lastView || height !== lastHeight || distance !== lastDistance) {
      lastView = view;
      lastHeight = height;
      lastDistance = distance;
      if (view === 'side') camera.position.set(distance + .98, height + .21, 1);
      else if (view === 'high') camera.position.set(0, height + 1.51, distance + .48);
      else camera.position.set(0, height, distance);
      camera.lookAt(0, .86, .15);
      if (view === 'free' && orbit) {
        orbit.target.set(0, .86, .15);
        orbit.update();
      }
    }
    if (aspect > 0 && (aspect !== camera.aspect || fov !== camera.fov)) {
      camera.aspect = aspect;
      camera.fov = fov;
      camera.updateProjectionMatrix();
    }

    const { x, y, z } = ball.position;
    const clearance = Math.min(HALF_WIDTH - Math.abs(x), HALF_LENGTH - Math.abs(z));
    contact.visible = ball.visible && y >= .76 && clearance > 0;
    if (contact.visible) {
      const height = THREE.MathUtils.clamp(y - .78, 0, 1);
      const diameter = Math.min(0.078 + height * 0.16, clearance * 2);
      contact.position.set(x, .761, z);
      contact.scale.set(diameter, diameter, 1);
      contact.material.opacity = 0.85 / (1 + 3 * height);
    }
    head.position.y = 0.735 + 0.009 * Math.sin(nowSeconds * 2.3);
    head.rotation.z = 0.06 * Math.sin(nowSeconds * 1.45);
    const blink = Math.min(1, Math.abs((nowSeconds % 3.8) - 3.6) / 0.09);
    for (const eye of eyes) eye.scale.y = 0.005 + 0.036 * blink;
  }

  update(0, 16 / 9);
  return { scene, camera, paddle, ball, update, clear, impact, forecast, tail, swing };
}
