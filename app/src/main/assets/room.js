/* WandDash 3D room view.
 * Coordinates in meters: x = left wall (0) to right wall (W), z = window wall (0) to door (D), y = floor up.
 * Renders only on demand (state change or camera move) so the Fire tablet stays cool. */
(function(){
const W = 2.6, D = 4.4, H = 2.5;

const SLOTS = {
  ceiling:   {name:'Decken-LED',   zone:'room',  strip:true},
  desk_led:  {name:'Tisch-LED',    zone:'desk',  strip:true},
  shelf_led: {name:'Regal-LED',    zone:'shelf', strip:true},
  printer:   {name:'3D-Drucker',   zone:'desk'},
  dryer:     {name:'Trockenbox',   zone:'desk'},
  solder:    {name:'Lötstation',   zone:'desk'},
  monitors:  {name:'Monitore',     zone:'desk'},
  pc:        {name:'PC',           zone:'desk'},
  laser:     {name:'Laser',        zone:'shelf'}
};
const ZONES = {
  room:  {name:'Zimmer',      pos:[1.30, 2.15, 4.95], look:[1.30, 0.85, 1.10], fov:68},
  desk:  {name:'Schreibtisch',pos:[1.25, 1.62, 2.75], look:[1.25, 1.22, 0.25], fov:60},
  shelf: {name:'Regal & Laser',pos:[0.95, 1.65, 2.75], look:[2.35, 0.85, 1.70], fov:62}
};
const GUESS = [
  [/decke|ceiling/, 'ceiling'], [/schreibtisch|tisch|desk/, 'desk_led'], [/regal|kallax|shelf/, 'shelf_led'],
  [/drucker|printer|3d/, 'printer'], [/trock|dryer|filament/, 'dryer'], [/löt|loet|solder/, 'solder'],
  [/monitor|bildschirm|screen/, 'monitors'], [/\bpc\b|rechner|computer/, 'pc'], [/laser|xtool/, 'laser']
];

let renderer, scene, camera, canvas, wrap, raf = 0, ready = false, failed = false;
let zone = 'room';
const cam = {pos:new THREE.Vector3(), look:new THREE.Vector3(), fov:68};
let anim = null;
const pick = [];            // meshes that react to taps
const slotParts = {};       // slot -> {mats:[...], halos:[...], light}
const OFF = new THREE.Color('#1d2333');

function slotOf(d){
  if (cfg.room && d.key in cfg.room) return cfg.room[d.key] || '';
  const n = (d.name || '').toLowerCase();
  for (const [re, s] of GUESS) if (re.test(n)) return s;
  return '';
}
function zoneOfDevice(d){ const s = slotOf(d); return s && SLOTS[s] ? SLOTS[s].zone : 'room'; }

/* ---------- materials + helpers ---------- */
const M = c => new THREE.MeshLambertMaterial({color:c});
const mWall = M('#a4a7c4'), mFloor = M('#5a4a42'), mWhite = M('#eef0f6'), mWood = M('#b98a5a'),
  mDark = M('#20232c'), mBlack = M('#121318'), mGlass = M('#1b2a52'), mFrame = M('#6b3f26');
function box(w, h, d, mat, x, y, z, parent){
  const m = new THREE.Mesh(new THREE.BoxGeometry(w, h, d), mat);
  m.position.set(x + w / 2, y + h / 2, z + d / 2); (parent || scene).add(m); return m;
}
let haloTex;
function halo(){ if (haloTex) return haloTex;
  const c = document.createElement('canvas'); c.width = 4; c.height = 64; const g = c.getContext('2d');
  const gr = g.createLinearGradient(0, 0, 0, 64); gr.addColorStop(0, 'rgba(255,255,255,1)'); gr.addColorStop(1, 'rgba(255,255,255,0)');
  g.fillStyle = gr; g.fillRect(0, 0, 4, 64); return haloTex = new THREE.CanvasTexture(c); }
function part(slot){ return slotParts[slot] = slotParts[slot] || {mats:[], halos:[], light:null, emis:[]}; }
/* LED strip: thin bright bar + soft glow plane spreading from it */
function strip(slot, a, b, glowDir, glowLen){
  const p = part(slot); const mat = new THREE.MeshBasicMaterial({color:OFF.clone()}); p.mats.push(mat);
  const len = a.distanceTo(b); const bar = new THREE.Mesh(new THREE.BoxGeometry(len, 0.025, 0.025), mat);
  bar.position.copy(a).add(b).multiplyScalar(.5); bar.lookAt(b); bar.rotateY(Math.PI / 2); scene.add(bar);
  bar.userData.slot = slot; pick.push(bar);
  const hm = new THREE.MeshBasicMaterial({map:halo(), transparent:true, opacity:0, blending:THREE.AdditiveBlending, depthWrite:false, side:THREE.DoubleSide});
  const pl = new THREE.Mesh(new THREE.PlaneGeometry(len, glowLen), hm);
  const along = b.clone().sub(a).normalize();
  const mid = a.clone().add(b).multiplyScalar(.5).add(glowDir.clone().multiplyScalar(glowLen / 2));
  pl.position.copy(mid);
  const normal = new THREE.Vector3().crossVectors(along, glowDir).normalize();
  const m4 = new THREE.Matrix4().makeBasis(along, glowDir.clone().multiplyScalar(-1), normal);
  pl.quaternion.setFromRotationMatrix(m4); scene.add(pl); p.halos.push(hm);
}
function device(slot, meshes){ const p = part(slot);
  meshes.forEach(m => { m.material = m.material.clone(); p.emis.push(m.material); m.userData.slot = slot; pick.push(m); }); }
function zoneHit(z, meshes){ meshes.forEach(m => { m.userData.zone = z; if (!pick.includes(m)) pick.push(m); }); }

/* ---------- build the room ---------- */
function build(){
  scene = new THREE.Scene(); scene.background = new THREE.Color('#070b18');
  scene.add(new THREE.AmbientLight('#6f78a8', .42));
  const dl = new THREE.DirectionalLight('#c8d0ff', .22); dl.position.set(1.5, 3, 3); scene.add(dl);

  // shell: floor, ceiling, left/right/window walls (door wall left open for the camera)
  box(W, .02, D, mFloor, 0, -.02, 0);
  box(W, .02, D, M('#8f92b0'), 0, H, 0);
  box(.02, H, D, mWall, -.02, 0, 0);
  box(.02, H, D, mWall, W, 0, 0);
  box(W, H, .02, mWall, 0, 0, -.02);
  // window with frame + curtain rod
  box(1.2, 1.35, .03, mFrame, .70, .88, 0); box(1.08, 1.23, .035, mGlass, .76, .94, 0);
  box(.04, 1.23, .04, mFrame, 1.28, .94, 0);
  box(1.6, .02, .02, mDark, .5, 2.33, .12);

  // left: wall cabinets up high, black panels, bed
  box(.42, .55, 2.3, mWhite, 0, 1.92, .95);
  for (let i = 0; i < 7; i++) box(.02, .38, .2, mBlack, 0, 1.15, 2.3 + i * .27);
  const bedFrame = box(.95, .32, 2.05, mWhite, .02, 0, 2.3);
  const mattress = box(.9, .14, 1.98, M('#e4e6f2'), .045, .32, 2.33);
  const blanket = box(.92, .1, 1.1, M('#24466a'), .035, .43, 2.35);
  const pillow = box(.6, .12, .35, M('#2f5a7a'), .17, .44, 2.32);
  zoneHit('room', [bedFrame, mattress, blanket, pillow]);

  // desk + wooden overhead frame
  const top = box(1.65, .04, .78, mWhite, .45, .72, .04);
  const legs = [box(.05, .72, .05, mDark, .5, 0, .1), box(.05, .72, .05, mDark, 2.0, 0, .1),
    box(.05, .72, .05, mDark, .5, 0, .72), box(.05, .72, .05, mDark, 2.0, 0, .72)];
  const posts = [box(.06, .78, .06, mWood, .47, .76, .5), box(.06, .78, .06, mWood, 2.02, .76, .5)];
  const shelf = box(1.65, .04, .5, mWood, .45, 1.5, .04);
  const beam = box(1.65, .07, .06, mWood, .45, 1.47, .5);
  const sideShelf = box(.35, .03, .3, mWood, .5, 1.02, .2);
  const chairSeat = box(.48, .08, .45, mBlack, 1.02, .48, 1.2);
  const chairBack = box(.46, .55, .05, mBlack, 1.03, .62, 1.62);
  const chairPost = box(.06, .4, .06, mDark, 1.23, .08, 1.4);
  const chairBase = box(.55, .04, .55, mDark, 1.0, .04, 1.15);
  zoneHit('desk', [top, ...legs, ...posts, shelf, beam, sideShelf, chairSeat, chairBack, chairPost, chairBase]);

  // desk devices
  const mon1 = box(.62, .37, .03, mBlack, .82, .93, .3), mon1s = box(.58, .33, .01, M('#d9e4ff'), .84, .95, .335);
  const mon2 = box(.48, .32, .03, mBlack, 1.48, .95, .32), mon2s = box(.44, .28, .01, M('#20283c'), 1.5, .97, .355);
  const stand = box(.05, .2, .05, mDark, 1.2, .76, .25);
  const kb = box(.42, .02, .14, mDark, .95, .76, .6);
  device('monitors', [mon1, mon1s, mon2, mon2s, stand]); zoneHit('desk', [kb]);
  const solder = box(.18, .14, .16, M('#1e3e58'), .55, 1.05, .25); device('solder', [solder]);
  const pc = box(.24, .5, .48, mBlack, 1.98, .76, .2); const pcGlass = box(.01, .44, .42, M('#262b40'), 1.97, .79, .23);
  device('pc', [pc, pcGlass]);
  // RGB fans: always a little colorful when the PC is on
  [['#ff4fd8', .34], ['#4fd2ff', .5], ['#a6ff4f', .66]].forEach(([c, z]) => {
    const f = new THREE.Mesh(new THREE.CircleGeometry(.07, 20), new THREE.MeshBasicMaterial({color:OFF.clone()}));
    f.position.set(1.965, .98 + (z - .34) * .0, .2 + z * .55); f.rotation.y = -Math.PI / 2; scene.add(f); part('pc').mats.push(f.material); f.userData.slot = 'pc'; pick.push(f); f.userData.fan = c; });
  // printer (Ender 3 V3 SE) + filament dryer on the overhead shelf
  const pBase = box(.42, .08, .38, mBlack, .95, 1.54, .07);
  const pBed = box(.3, .02, .3, M('#2a2f40'), 1.01, 1.62, .11);
  const pL = box(.04, .45, .04, mBlack, .97, 1.62, .2), pR = box(.04, .45, .04, mBlack, 1.33, 1.62, .2);
  const pTop = box(.42, .04, .05, mBlack, .95, 2.07, .2);
  const pHead = box(.1, .08, .08, M('#30364a'), 1.1, 1.78, .2);
  device('printer', [pBase, pBed, pL, pR, pTop, pHead]);
  const dryer = box(.24, .22, .2, M('#dfe6f2'), .6, 1.54, .12); device('dryer', [dryer]);

  // right: Kallax shelf with laser on top, floating shelves, pegboard, drawer cabinet
  const kallax = box(.4, .78, 2.1, mWhite, W - .4, 0, .95);
  for (let i = 0; i < 5; i++) box(.02, .3, .36, mDark, W - .42, .06, 1.0 + i * .41);
  zoneHit('shelf', [kallax]);
  const laser = box(.42, .24, .55, M('#f2f3f7'), W - .42, .78, 1.0); const laserLid = box(.4, .03, .53, M('#ffb15a'), W - .41, 1.02, 1.01);
  device('laser', [laser, laserLid]);
  box(.25, .03, .9, mDark, W - .25, 1.75, .55); box(.25, .03, .9, mDark, W - .25, 2.05, .55);
  box(.02, .5, .35, mWood, W - .02, 1.3, 1.65);
  const drawers = box(.38, 1.0, .8, M('#2a2d36'), W - .38, 0, 3.45); zoneHit('shelf', [drawers]);

  // LED strips
  const v = (x, y, z) => new THREE.Vector3(x, y, z);
  strip('ceiling', v(.45, H - .04, .03), v(W - .03, H - .04, .03), v(0, -1, 0), .9);
  strip('ceiling', v(W - .03, H - .04, .03), v(W - .03, H - .04, 3.4), v(0, -1, 0), .9);
  strip('ceiling', v(.03, H - .04, .03), v(.03, H - .04, .9), v(0, -1, 0), .6);
  strip('desk_led', v(.5, .78, .06), v(2.0, .78, .06), v(0, 1, 0), .55);
  strip('shelf_led', v(W - .03, .8, 1.0), v(W - .03, .8, 2.9), v(0, 1, 0), .6);

  // colored room lights (fixed count, intensity 0 when off: no shader recompiles)
  [['ceiling', 1.3, 2.2, 1.8, 6], ['desk_led', 1.25, .95, .4, 2.6], ['shelf_led', 2.3, 1.0, 1.9, 2.6]].forEach(([s, x, y, z, dist]) => {
    const l = new THREE.PointLight('#ffffff', 0, dist, 1.4); l.position.set(x, y, z); scene.add(l); part(s).light = l; });
  // status beacons on devices (small glowing dots)
  Object.entries({printer:[1.15, 2.13, .22], dryer:[.72, 1.78, .22], solder:[.64, 1.21, .33], monitors:[1.15, .9, .34], pc:[2.1, 1.28, .3], laser:[W - .21, 1.07, 1.27]})
    .forEach(([s, [x, y, z]]) => { const m = new THREE.Mesh(new THREE.SphereGeometry(.025, 10, 8), new THREE.MeshBasicMaterial({color:OFF.clone()}));
      m.position.set(x, y, z); scene.add(m); part(s).mats.push(m.material); m.userData.slot = s; pick.push(m); });
}

/* ---------- state -> scene ---------- */
function slotState(slot){
  const devs = allDevices().filter(d => slotOf(d) === slot);
  if (slot === 'printer' && cfg.octo && cfg.octo.url && typeof pr !== 'undefined' && pr.connected) {
    const printing = /^(Printing|Paused|Pausing)/.test(pr.state || '');
    return {on:true, color:new THREE.Color(printing ? (/^Paus/.test(pr.state) ? '#FFB547' : '#3DE6FF') : '#5CF2A0'), devs};
  }
  const onDev = devs.find(d => st[d.key] && st[d.key].on);
  if (!onDev) return {on:false, devs};
  const s = st[onDev.key]; let c = s.rgb != null ? new THREE.Color(glow(s.rgb)) : new THREE.Color(SLOTS[slot].strip ? '#8B6CFF' : '#3DE6FF');
  return {on:true, color:c, bri:(s.bri ?? 100) / 100, devs};
}
function sync(){
  if (!ready) return;
  for (const slot in slotParts){
    const p = slotParts[slot], s = slotState(slot), on = s.on;
    p.mats.forEach(m => m.color.copy(on ? s.color : OFF));
    if (slot === 'pc') p.mats.forEach(m => { const f = pick.find(x => x.material === m && x.userData.fan); if (f) m.color.set(on ? f.userData.fan : OFF); });
    p.halos.forEach(h => { h.color.copy(on ? s.color : OFF); h.opacity = on ? .45 * (0.4 + .6 * (s.bri ?? 1)) : 0; });
    p.emis.forEach(m => m.emissive && m.emissive.copy(on ? s.color.clone().multiplyScalar(.28) : new THREE.Color(0)));
    if (p.light){ p.light.color.copy(on ? s.color : OFF); p.light.intensity = on ? (slot === 'ceiling' ? 1.0 : .9) * (0.4 + .6 * (s.bri ?? 1)) : 0; }
  }
  draw();
}

/* ---------- camera + drawing ---------- */
function applyCam(){
  camera.position.copy(cam.pos); camera.lookAt(cam.look); camera.fov = cam.fov;
  const w = canvas.clientWidth, h = canvas.clientHeight, panel = document.body.classList.contains('panel-open') ? Math.min(440, w * .45) : 0;
  camera.aspect = w / h;
  if (panel) camera.setViewOffset(w, h, panel / 2, 0, w, h); else camera.clearViewOffset();
  camera.updateProjectionMatrix();
}
function draw(){ if (!ready || raf) return; raf = requestAnimationFrame(frame); }
function frame(t){
  raf = 0;
  if (anim){ const k = Math.min(1, (t - anim.t0) / 650), e = k < .5 ? 2 * k * k : 1 - Math.pow(-2 * k + 2, 2) / 2;
    cam.pos.lerpVectors(anim.p0, anim.p1, e); cam.look.lerpVectors(anim.l0, anim.l1, e); cam.fov = anim.f0 + (anim.f1 - anim.f0) * e;
    if (k >= 1) anim = null; }
  applyCam(); renderer.render(scene, camera);
  if (anim) raf = requestAnimationFrame(frame);
}
function goZone(z){
  zone = z; const Z = ZONES[z];
  anim = {t0:performance.now(), p0:cam.pos.clone(), l0:cam.look.clone(), f0:cam.fov,
    p1:new THREE.Vector3(...Z.pos), l1:new THREE.Vector3(...Z.look), f1:Z.fov};
  document.querySelectorAll('.zchip').forEach(c => c.classList.toggle('on', c.dataset.z === z));
  $('#zname').textContent = Z.name; $('#zback').style.visibility = z === 'room' ? 'hidden' : 'visible';
  openPanel(true); if (typeof render === 'function') render(); draw();
}
function resize(){
  if (!ready) return; const w = wrap.clientWidth, h = wrap.clientHeight; if (!w || !h) return;
  renderer.setSize(w, h, false); draw();
}

/* ---------- taps ---------- */
function onTap(ev){
  const r = canvas.getBoundingClientRect();
  const x = ((ev.clientX - r.left) / r.width) * 2 - 1, y = -((ev.clientY - r.top) / r.height) * 2 + 1;
  const ray = new THREE.Raycaster(); ray.setFromCamera(new THREE.Vector2(x, y), camera);
  const hit = ray.intersectObjects(pick, false)[0];
  if (!hit){ if (zone !== 'room') goZone('room'); else openPanel(!document.body.classList.contains('panel-open')); return; }
  const u = hit.object.userData;
  const z = u.slot ? SLOTS[u.slot].zone : u.zone;
  // overview: a tap on something at the desk or shelf zooms there first
  if (z !== zone && z !== 'room'){ goZone(z); return; }
  if (u.slot){
    if (u.slot === 'printer' && cfg.octo && cfg.octo.url){ openPanel(true); return; }
    const devs = allDevices().filter(d => slotOf(d) === u.slot);
    if (!devs.length){ toast(SLOTS[u.slot].name + ': noch kein Gerät zugeordnet (Einstellungen → Zimmer)'); return; }
    const want = devs.some(d => !st[d.key]?.on);
    Promise.all(devs.filter(d => !!st[d.key]?.on !== want).map(toggle));
    return;
  }
  if (z === 'room' && zone !== 'room') goZone('room'); else openPanel(true);
}

function openPanel(open){
  document.body.classList.toggle('panel-open', !!open); draw();
}

/* ---------- public ---------- */
window.Room = {
  SLOTS, slotOf, zoneOfDevice,
  get zone(){ return zone; },
  enabled(){ return !failed && cfg.roomView !== false && !!window.THREE; },
  init(){
    if (ready || failed) return;
    wrap = $('#roomwrap'); canvas = $('#room3d');
    try {
      renderer = new THREE.WebGLRenderer({canvas, antialias:true, powerPreference:'low-power'});
      renderer.setPixelRatio(Math.min(1.5, window.devicePixelRatio || 1));
    } catch(e){ failed = true; toast('3D geht auf diesem Gerät nicht, zeige Kacheln'); return; }
    camera = new THREE.PerspectiveCamera(68, 1, .05, 30);
    build();
    const Z = ZONES.room; cam.pos.set(...Z.pos); cam.look.set(...Z.look); cam.fov = Z.fov;
    ready = true;
    let down = null;
    canvas.addEventListener('pointerdown', e => down = {x:e.clientX, y:e.clientY});
    canvas.addEventListener('pointerup', e => { if (down && Math.hypot(e.clientX - down.x, e.clientY - down.y) < 12) onTap(e); down = null; });
    window.addEventListener('resize', resize);
    document.querySelectorAll('.zchip').forEach(c => c.onclick = () => goZone(c.dataset.z));
    $('#zback').onclick = () => goZone('room');
    $('#pclose').onclick = () => openPanel(false);
    resize(); sync();
  },
  sync, resize, goZone, openPanel
};
})();
