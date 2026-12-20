/* WandDash 3D room view.
 * Coordinates in meters: x = left wall (0) to right wall (W), z = window wall (0) to door (D), y = floor up.
 * Renders only on demand (state change or camera move) so the Fire tablet stays cool. */
(function(){
const W = 2.4, D = 3.4, H = 2.5;

const SLOTS = {
  ceiling:   {name:'Decken-LED',   zone:'room',  strip:true},
  desk_led:  {name:'Tisch-LED',    zone:'desk',  strip:true},
  shelf_led: {name:'Regal-LED',    zone:'shelf', strip:true},
  door_led:  {name:'Tür & Bett/Tisch-LED', zone:'door', also:['room'], strip:true},
  printer:   {name:'3D-Drucker',   zone:'desk'},
  dryer:     {name:'Trockenbox',   zone:'desk'},
  solder:    {name:'Lötstation',   zone:'desk'},
  hotair:    {name:'Heißluft (Skottel)', zone:'desk'},
  pc:        {name:'PC',           zone:'desk'},
  usb:       {name:'Drucker-LED (USB)', zone:'desk', strip:true},
  laser:     {name:'Laser',        zone:'shelf'}
};
const ZONES = {
  room:  {name:'Zimmer',      pos:[1.20, 2.20, 4.05], look:[1.20, 0.80, 0.90], fov:70},
  desk:  {name:'Schreibtisch',pos:[1.05, 1.62, 2.55], look:[1.05, 1.22, 0.25], fov:62},
  shelf: {name:'Regal & Laser',pos:[0.75, 1.70, 2.55], look:[2.15, 0.85, 1.40], fov:64},
  door:  {name:'Tür',         pos:[1.22, 1.62, 1.05], look:[1.22, 1.00, 3.40], fov:66}
};
const GUESS = [
  [/tür|tuer|door|bett|bed/, 'door_led'], [/decke|ceiling/, 'ceiling'], [/schreibtisch|tisch|desk/, 'desk_led'], [/regal|kallax|shelf/, 'shelf_led'],
  [/drucker|printer|3d/, 'printer'], [/trock|dryer|filament|sunlu/, 'dryer'], [/skottel|föhn|foehn|heißluft|heissluft|hot ?air/, 'hotair'], [/löt|loet|solder/, 'solder'],
  [/\bpc\b|rechner|computer/, 'pc'], [/usb/, 'usb'], [/laser|xtool/, 'laser']
];

let renderer, scene, camera, canvas, wrap, raf = 0, ready = false, failed = false;
let zone = 'room';
const cam = {pos:new THREE.Vector3(), look:new THREE.Vector3(), fov:68};
let anim = null;
const pick = [];            // meshes that react to taps
const slotParts = {};       // slot -> {mats:[...], halos:[...], light}
const OFF = new THREE.Color('#1d2333');

function slotOf(d){
  // 'none' = deliberately nowhere; empty/unknown = guess from the name
  if (cfg.room && cfg.room[d.key] === 'none') return '';
  if (cfg.room && SLOTS[cfg.room[d.key]]) return cfg.room[d.key];
  const n = (d.name || '').toLowerCase();
  for (const [re, s] of GUESS) if (re.test(n)) return s;
  return '';
}
function zoneOfDevice(d){ const s = slotOf(d); return s && SLOTS[s] ? SLOTS[s].zone : 'room'; }
function inZone(d, z){ const s = slotOf(d); if (!s || !SLOTS[s]) return z === 'room'; return SLOTS[s].zone === z || (SLOTS[s].also || []).includes(z); }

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
  g.fillStyle = gr; g.fillRect(0, 0, 4, 64); haloTex = new THREE.CanvasTexture(c); haloTex.flipY = false; return haloTex; }
function part(slot){ return slotParts[slot] = slotParts[slot] || {mats:[], halos:[], light:null, emis:[]}; }
/* LED strip: thin bright bar + soft glow plane spreading from it */
function strip(slot, a, b, glowDir, glowLen, parent){ parent = parent || scene;
  const p = part(slot); const mat = new THREE.MeshBasicMaterial({color:OFF.clone()}); p.mats.push(mat);
  const len = a.distanceTo(b); const bar = new THREE.Mesh(new THREE.BoxGeometry(len, 0.025, 0.025), mat);
  bar.position.copy(a).add(b).multiplyScalar(.5); bar.lookAt(b); bar.rotateY(Math.PI / 2); parent.add(bar);
  bar.userData.slot = slot;
  const hit = new THREE.Mesh(new THREE.BoxGeometry(len, .18, .18), new THREE.MeshBasicMaterial({visible:false}));
  hit.position.copy(bar.position); hit.quaternion.copy(bar.quaternion); parent.add(hit); hit.userData.slot = slot; pick.push(hit, bar);
  const hm = new THREE.MeshBasicMaterial({map:halo(), transparent:true, opacity:0, blending:THREE.AdditiveBlending, depthWrite:false, side:THREE.DoubleSide});
  const pl = new THREE.Mesh(new THREE.PlaneGeometry(len, glowLen), hm);
  const along = b.clone().sub(a).normalize();
  const mid = a.clone().add(b).multiplyScalar(.5).add(glowDir.clone().multiplyScalar(glowLen / 2));
  pl.position.copy(mid);
  const normal = new THREE.Vector3().crossVectors(along, glowDir).normalize();
  const m4 = new THREE.Matrix4().makeBasis(along, glowDir.clone().normalize(), normal);
  pl.quaternion.setFromRotationMatrix(m4); parent.add(pl); p.halos.push(hm);
}
function device(slot, meshes){ const p = part(slot);
  meshes.forEach(m => { m.material = m.material.clone(); p.emis.push(m.material); m.userData.slot = slot; pick.push(m); }); }
function zoneHit(z, meshes){ meshes.forEach(m => { m.userData.zone = z; if (!pick.includes(m)) pick.push(m); }); }

/* ---------- build the room ---------- */
let doorGroup;
function build(){
  scene = new THREE.Scene(); scene.background = new THREE.Color('#070b18');
  scene.add(new THREE.AmbientLight('#6f78a8', .42));
  const dl = new THREE.DirectionalLight('#c8d0ff', .22); dl.position.set(1.5, 3, 2); scene.add(dl);
  const KX = W - .4;                  // front edge of the long white shelf on the right wall

  // shell: tiled floor, ceiling, left/right/window walls
  box(W, .02, D, M('#b9bccb'), 0, -.02, 0);
  box(W, .02, D, M('#8f92b0'), 0, H, 0);
  box(.02, H, D, mWall, -.02, 0, 0);
  box(.02, H, D, mWall, W, 0, 0);
  box(W, H, .02, mWall, 0, 0, -.02);
  // window with frame + curtain rod
  box(1.2, 1.35, .03, mFrame, .55, .88, 0); box(1.08, 1.23, .035, mGlass, .61, .94, 0);
  box(.04, 1.23, .04, mFrame, 1.13, .94, 0);
  box(1.7, .02, .02, mDark, .35, 2.33, .12);

  // right wall: white shelf over the whole room length, laser + drawer organizer on top
  const kallax = box(.4, .78, D, mWhite, KX, 0, 0);
  for (let z = .9; z < D - .35; z += .4) box(.02, .3, .34, mDark, KX - .015, .06, z);
  zoneHit('shelf', [kallax]);
  const laser = box(.4, .24, .55, M('#f2f3f7'), KX, .78, 1.05), laserLid = box(.38, .03, .53, M('#ffb15a'), KX + .01, 1.02, 1.06);
  device('laser', [laser, laserLid]);
  const drawers = box(.34, .5, .6, M('#2a2d36'), KX + .03, .78, D - 1.1); zoneHit('shelf', [drawers]);
  box(.25, .03, .9, mDark, W - .25, 1.75, .55); box(.25, .03, .9, mDark, W - .25, 2.05, .55);
  box(.02, .5, .35, mWood, W - .02, 1.3, 1.7);

  // desk from the left wall to the shelf, wooden overhead frame
  const DW = KX;
  const top = box(DW, .04, .78, mWhite, 0, .72, .04);
  const legs = [box(.05, .72, .05, mDark, .05, 0, .1), box(.05, .72, .05, mDark, DW - .1, 0, .1),
    box(.05, .72, .05, mDark, .05, 0, .72), box(.05, .72, .05, mDark, DW - .1, 0, .72)];
  const posts = [box(.06, .78, .06, mWood, .3, .76, .5), box(.06, .78, .06, mWood, DW - .12, .76, .5)];
  const shelf = box(DW - .3, .04, .5, mWood, .3, 1.5, .04);
  const beam = box(DW - .3, .07, .06, mWood, .3, 1.47, .5);
  const sideShelf = box(.35, .03, .3, mWood, .38, 1.02, .2);
  const chairSeat = box(.48, .08, .45, mBlack, .92, .48, 1.05);
  const chairBack = box(.46, .55, .05, mBlack, .93, .62, 1.47);
  const chairPost = box(.06, .4, .06, mDark, 1.13, .08, 1.25);
  const chairBase = box(.55, .04, .55, mDark, .9, .04, 1.0);
  zoneHit('desk', [top, ...legs, ...posts, shelf, beam, sideShelf, chairSeat, chairBack, chairPost, chairBase]);

  // desk devices
  const mon1 = box(.62, .37, .03, mBlack, .78, .93, .3), mon1s = box(.58, .33, .01, M('#d9e4ff'), .8, .95, .335);
  const mon2 = box(.48, .32, .03, mBlack, 1.44, .95, .32), mon2s = box(.44, .28, .01, M('#20283c'), 1.46, .97, .355);
  const stand = box(.05, .2, .05, mDark, 1.16, .76, .25);
  const kb = box(.42, .02, .14, mDark, .9, .76, .6);
  zoneHit('desk', [mon1, mon1s, mon2, mon2s, stand, kb]);
  // soldering station under the mini shelf, hot air station (Skottel) on top of it
  const solder = box(.18, .13, .16, M('#1e3e58'), .4, .76, .24); device('solder', [solder]);
  const hotair = box(.2, .15, .17, M('#2b2f3a'), .39, 1.05, .22), hotairGun = box(.04, .14, .04, M('#d8dbe6'), .61, 1.05, .3);
  device('hotair', [hotair, hotairGun]);
  const pcX = DW - .3;
  const pc = box(.24, .5, .48, mBlack, pcX, .76, .2), pcGlass = box(.01, .44, .42, M('#262b40'), pcX - .01, .79, .23);
  device('pc', [pc, pcGlass]);
  [['#ff4fd8', 0], ['#4fd2ff', 1], ['#a6ff4f', 2]].forEach(([c, i]) => {
    const f = new THREE.Mesh(new THREE.CircleGeometry(.055, 20), new THREE.MeshBasicMaterial({color:OFF.clone()}));
    f.position.set(pcX - .02, 1.0, .3 + i * .13); f.rotation.y = -Math.PI / 2; scene.add(f);
    part('pc').mats.push(f.material); f.userData.slot = 'pc'; f.userData.fan = c; pick.push(f); });
  // printer + filament dryer on the overhead shelf
  const pBase = box(.42, .08, .38, mBlack, .85, 1.54, .07);
  const pBed = box(.3, .02, .3, M('#2a2f40'), .91, 1.62, .11);
  const pL = box(.04, .45, .04, mBlack, .87, 1.62, .2), pR = box(.04, .45, .04, mBlack, 1.23, 1.62, .2);
  const pTop = box(.42, .04, .05, mBlack, .85, 2.07, .2);
  const pHead = box(.1, .08, .08, M('#30364a'), 1.0, 1.78, .2);
  device('printer', [pBase, pBed, pL, pR, pTop, pHead]);
  const dryer = box(.24, .22, .2, M('#dfe6f2'), .5, 1.54, .12); device('dryer', [dryer]);

  // left wall: bed from the desk edge towards the door, wardrobe in the corner, cabinets above the bed
  const BZ = .84, BL = D - .6 - BZ;
  const bedFrame = box(.95, .32, BL, mWhite, .02, 0, BZ);
  const mattress = box(.9, .14, BL - .06, M('#e4e6f2'), .045, .32, BZ + .03);
  const blanket = box(.92, .1, BL * .55, M('#24466a'), .035, .43, BZ + BL * .4);
  const pillow = box(.6, .12, .35, M('#2f5a7a'), .17, .44, BZ + .05);
  zoneHit('room', [bedFrame, mattress, blanket, pillow]);
  box(.4, .5, BL, mWhite, 0, 1.68, BZ);                 // wall cabinets, a bit below the ceiling LEDs
  for (let i = 0; i < 6; i++) box(.02, .34, .2, mBlack, 0, 1.12, BZ + .3 + i * .27);
  const wardrobe = box(.6, 2.0, .58, mWhite, 0, 0, D - .6); zoneHit('door', [wardrobe]);

  // door wall: only shown when looking at the door (the overview camera sits behind it)
  doorGroup = new THREE.Group(); scene.add(doorGroup);
  const wallMat = new THREE.MeshLambertMaterial({color:'#a4a7c4'});
  const dX0 = .78, dX1 = 1.66, dH = 2.02;
  [[0, dX0, 0, H], [dX1, W, 0, H], [dX0, dX1, dH, H]].forEach(([x0, x1, y0, y1]) => {
    const pl = new THREE.Mesh(new THREE.PlaneGeometry(x1 - x0, y1 - y0), wallMat);
    pl.position.set((x0 + x1) / 2, (y0 + y1) / 2, D); pl.rotation.y = Math.PI; doorGroup.add(pl); });
  const door = box(dX1 - dX0, dH, .04, M('#151826'), dX0, 0, D - .02, doorGroup);
  const doorWood = box(dX1 - dX0 - .1, .55, .01, M('#7a4a2a'), dX0 + .05, .05, D - .03, doorGroup);
  const towel = box(.22, 1.1, .03, M('#5d7fb0'), dX0 + .4, .55, D - .06, doorGroup);
  const sign = box(1.05, .3, .05, M('#e8e8ee'), dX0 - .1, dH + .06, D - .06, doorGroup);
  for (let i = 0; i < 4; i++){ const r = new THREE.Mesh(new THREE.PlaneGeometry(.12, .42), M('#c0262f'));
    r.position.set(dX0 + .02 + i * .27, dH + .21, D - .086); r.rotation.set(0, Math.PI, .8); doorGroup.add(r); }
  zoneHit('door', [door, doorWood, towel, sign]);

  // LED strips
  const v = (x, y, z) => new THREE.Vector3(x, y, z), cy = H - .04;
  // ceiling: all the way around, also behind the wall cabinets
  strip('ceiling', v(.03, cy, .03), v(W - .03, cy, .03), v(0, -1, 0), .9);
  strip('ceiling', v(W - .03, cy, .03), v(W - .03, cy, D - .03), v(0, -1, 0), .9);
  strip('ceiling', v(.03, cy, .03), v(.03, cy, D - .03), v(0, -1, 0), .9);
  strip('ceiling', v(.03, cy, D - .03), v(W - .03, cy, D - .03), v(0, -1, 0), .9, doorGroup);
  // USB light bar on top of the printer frame, shining down onto the print bed
  strip('usb', v(.87, 2.06, .26), v(1.25, 2.06, .26), v(0, -1, 0), .4);
  // desk light: under the brown beam / shelf the printer stands on, shining down
  strip('desk_led', v(.36, 1.46, .5), v(DW - .12, 1.46, .5), v(0, 0, -1), .42);
  // white shelf, front to back (wall socket)
  strip('shelf_led', v(W - .03, .8, .05), v(W - .03, .8, D - .05), v(0, 1, 0), .6);
  // door socket: frame around the door + strip behind the bed and behind the desk up to the shelf
  strip('door_led', v(dX0 - .02, .05, D - .03), v(dX0 - .02, dH, D - .03), v(-1, 0, 0), .35, doorGroup);
  strip('door_led', v(dX0 - .02, dH, D - .03), v(dX1 + .02, dH, D - .03), v(0, 1, 0), .3, doorGroup);
  strip('door_led', v(dX1 + .02, dH, D - .03), v(dX1 + .02, .05, D - .03), v(1, 0, 0), .35, doorGroup);
  strip('door_led', v(.03, .78, D - .62), v(.03, .78, .03), v(0, 1, 0), .5);
  strip('door_led', v(.03, .78, .03), v(KX, .78, .03), v(0, 1, 0), .55);

  // colored room lights (fixed count, intensity 0 when off)
  [['ceiling', 1.2, 2.2, 1.4, 5], ['door_led', .6, .95, 1.2, 3.2], ['desk_led', 1.05, 1.3, .45, 2.2], ['shelf_led', 2.1, 1.0, 1.7, 3.2]].forEach(([s, x, y, z, dist]) => {
    const l = new THREE.PointLight('#ffffff', 0, dist, 1.4); l.position.set(x, y, z); scene.add(l); part(s).light = l; });
  // status dots on devices
  Object.entries({printer:[1.05, 2.13, .22], dryer:[.62, 1.78, .22], solder:[.49, .9, .41], hotair:[.49, 1.21, .40], pc:[pcX + .12, 1.28, .3], laser:[KX + .2, 1.07, 1.32]})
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
  quick(); draw();
}

/* quick light buttons for the current zone (e.g. the desk light) */
function quick(){
  const box = $('#zquick'); if (!box) return; box.innerHTML = '';
  Object.entries(SLOTS).filter(([k, v]) => v.strip && (v.zone === zone || (v.also || []).includes(zone))).forEach(([k, v]) => {
    const s = slotState(k); const b = document.createElement('button');
    b.className = 'qbtn glass' + (s.on ? ' on' : ''); if (s.on) b.style.setProperty('--c', '#' + s.color.getHexString());
    b.innerHTML = '<i></i>'; b.appendChild(document.createTextNode(v.name + (s.devs.length ? '' : ' zuordnen')));
    b.onclick = () => {
      if (!s.devs.length){ assign(k); return; }
      const want = s.devs.some(d => !st[d.key]?.on);
      Promise.all(s.devs.filter(d => !!st[d.key]?.on !== want).map(toggle));
    };
    box.appendChild(b);
  });
}
/* pick a device for a slot right from the dashboard */
function assign(slot){
  const devs = allDevices(); if (!devs.length){ toast('Noch keine Geräte eingerichtet'); return; }
  const sh = $('#assign'); $('#assignTitle').textContent = SLOTS[slot].name + ': welches Gerät?';
  const list = $('#assignList'); list.innerHTML = '';
  devs.forEach(d => { const c = document.createElement('button'); c.className = 'chip' + (slotOf(d) === slot ? ' on' : ''); c.textContent = d.name;
    c.onclick = () => { cfg.room = cfg.room || {}; cfg.room[d.key] = slotOf(d) === slot ? 'none' : slot; saveCfg(); sh.classList.remove('show'); render(); };
    list.appendChild(c); });
  sh.classList.add('show');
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
  zone = z; if (doorGroup) doorGroup.visible = z !== 'room'; const Z = ZONES[z];
  anim = {t0:performance.now(), p0:cam.pos.clone(), l0:cam.look.clone(), f0:cam.fov,
    p1:new THREE.Vector3(...Z.pos), l1:new THREE.Vector3(...Z.look), f1:Z.fov};
  document.querySelectorAll('.zchip').forEach(c => c.classList.toggle('on', c.dataset.z === z));
  $('#zname').textContent = Z.name; $('#zback').style.visibility = z === 'room' ? 'hidden' : 'visible';
  openPanel(false); if (typeof render === 'function') render(); draw();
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
  const shown = o => { for (; o; o = o.parent) if (!o.visible) return false; return true; };
  const zoneOf = o => o.userData.slot ? SLOTS[o.userData.slot].zone : o.userData.zone;
  // zoomed in: only things of this view react, everything else is ignored (also when it is in front)
  const hit = ray.intersectObjects(pick, false).find(h => shown(h.object) && (zone === 'room' || zoneOf(h.object) === zone));
  if (!hit && zone !== 'room') return;
  if (!hit) return;
  const u = hit.object.userData;
  const z = u.slot ? SLOTS[u.slot].zone : u.zone;
  // overview: a tap on something at the desk, shelf or door zooms there first
  if (zone === 'room' && z !== 'room'){ goZone(z); return; }
  // zoomed in: things that belong to another view do nothing here
  if (zone !== 'room' && z !== zone) return;
  if (u.slot){
    if (u.slot === 'printer' && cfg.octo && cfg.octo.url && cfg.octo.key && typeof openPrinterCam === 'function'){ openPrinterCam(); return; }
    const devs = allDevices().filter(d => slotOf(d) === u.slot);
    if (!devs.length){ assign(u.slot); return; }
    const want = devs.some(d => !st[d.key]?.on);
    Promise.all(devs.filter(d => !!st[d.key]?.on !== want).map(toggle));
    return;
  }
}

function openPanel(open){
  document.body.classList.toggle('panel-open', !!open); draw();
}

/* ---------- public ---------- */
window.Room = {
  SLOTS, slotOf, zoneOfDevice, inZone, assign,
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
    doorGroup.visible = false; ready = true;
    let down = null;
    canvas.addEventListener('pointerdown', e => down = {x:e.clientX, y:e.clientY});
    canvas.addEventListener('pointerup', e => { if (down && Math.hypot(e.clientX - down.x, e.clientY - down.y) < 12) onTap(e); down = null; });
    window.addEventListener('resize', resize);
    document.querySelectorAll('.zchip').forEach(c => c.onclick = () => goZone(c.dataset.z));
    $('#zback').onclick = () => goZone('room');
    $('#pclose').onclick = () => openPanel(false);
    $('#phandle').onclick = () => openPanel(true);
    resize(); sync();
  },
  sync, resize, goZone, openPanel
};
})();
