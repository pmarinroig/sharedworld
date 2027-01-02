// scene.ts
import * as THREE3 from "./three.module.min.js";

// rig.ts
import * as THREE2 from "./three.module.min.js";

// ../video/src/anim/textures.ts
import * as THREE from "./three.module.min.js";

// ../video/src/anim/util.ts
var clamp01 = (v) => v < 0 ? 0 : v > 1 ? 1 : v;
var lerp = (a, b, t) => a + (b - a) * t;
function mulberry32(seed) {
  let a = seed >>> 0;
  return () => {
    a = a + 1831565813 >>> 0;
    let t = a;
    t = Math.imul(t ^ t >>> 15, t | 1);
    t ^= t + Math.imul(t ^ t >>> 7, t | 61);
    return ((t ^ t >>> 14) >>> 0) / 4294967296;
  };
}
function hash3(x, y, z, seed = 0) {
  let h = x * 374761393 + y * 668265263 + z * 2147483647 + seed * 1274126177 | 0;
  h = Math.imul(h ^ h >>> 13, 1274126177);
  h ^= h >>> 16;
  return (h >>> 0) / 4294967296;
}
function periodicNoise(angle, octaves) {
  let v = 0;
  for (const [freq, amp, phase] of octaves) {
    v += Math.sin(angle * freq + phase) * amp;
  }
  return v;
}
function hexToRgb(hex) {
  const n = parseInt(hex.slice(1), 16);
  return [n >> 16 & 255, n >> 8 & 255, n & 255];
}

// ../video/src/anim/textures.ts
function canvasOf(w, h, paint, seed) {
  const c = document.createElement("canvas");
  c.width = w;
  c.height = h;
  const ctx = c.getContext("2d");
  const img = ctx.createImageData(w, h);
  const r = mulberry32(seed);
  for (let y = 0;y < h; y++) {
    for (let x = 0;x < w; x++) {
      const [pr, pg, pb, pa] = paint(x, y, r);
      const i = (y * w + x) * 4;
      img.data[i] = Math.max(0, Math.min(255, pr));
      img.data[i + 1] = Math.max(0, Math.min(255, pg));
      img.data[i + 2] = Math.max(0, Math.min(255, pb));
      img.data[i + 3] = pa;
    }
  }
  ctx.putImageData(img, 0, 0);
  return c;
}
function toTexture(c) {
  const t = new THREE.CanvasTexture(c);
  t.magFilter = THREE.NearestFilter;
  t.minFilter = THREE.NearestMipmapLinearFilter;
  t.colorSpace = THREE.SRGBColorSpace;
  t.anisotropy = 8;
  t.needsUpdate = true;
  return t;
}
var shade = (c, k, a = 255) => [c[0] * k, c[1] * k, c[2] * k, a];
function noisy(base, spread, dark = 0, light = 0) {
  const c = hexToRgb(base);
  return (_x, _y, r) => {
    const roll = r();
    if (roll < dark) {
      return shade(c, 0.72 + r() * 0.06);
    }
    if (roll > 1 - light) {
      return shade(c, 1.12 + r() * 0.06);
    }
    return shade(c, 1 - spread + r() * spread * 2);
  };
}
var GRASS = "#6fb53f";
var DIRT = "#8c5d3b";
var STONE = "#83858a";
function grassSide() {
  const dirt = noisy(DIRT, 0.1, 0.12, 0.08);
  const grass = noisy(GRASS, 0.08, 0.1, 0.1);
  const r0 = mulberry32(77);
  const depth = Array.from({ length: 16 }, () => 2 + Math.floor(r0() * 3.2));
  return (x, y, r) => y < depth[x] ? grass(x, y, r) : y === depth[x] && r() < 0.5 ? shade(hexToRgb(GRASS), 0.78) : dirt(x, y, r);
}
function ore(fleck) {
  const stone = noisy(STONE, 0.07, 0.12, 0.08);
  const f = hexToRgb(fleck);
  const r0 = mulberry32(fleck.length * 31 + f[0]);
  const spots = new Set;
  for (let i = 0;i < 5; i++) {
    const cx = 2 + Math.floor(r0() * 12);
    const cy = 2 + Math.floor(r0() * 12);
    for (const [dx, dy] of [[0, 0], [1, 0], [0, 1], [1, 1], [-1, 0]]) {
      if (r0() < 0.8) {
        spots.add((cy + dy) * 16 + cx + dx);
      }
    }
  }
  return (x, y, r) => spots.has(y * 16 + x) ? shade(f, 0.85 + r() * 0.3) : stone(x, y, r);
}
function logSide() {
  const bark = hexToRgb("#6b4f2e");
  return (x, _y, r) => {
    const stripe = x % 4 === 0 || (x + 2) % 7 === 0 ? 0.72 : 1;
    return shade(bark, stripe * (0.9 + r() * 0.16));
  };
}
function logTop() {
  const inner = hexToRgb("#b8925a");
  const bark = hexToRgb("#6b4f2e");
  return (x, y, r) => {
    const d = Math.max(Math.abs(x - 7.5), Math.abs(y - 7.5));
    if (d > 6.5) {
      return shade(bark, 0.9 + r() * 0.15);
    }
    const ring = Math.floor(d) % 2 === 0 ? 0.86 : 1;
    return shade(inner, ring * (0.94 + r() * 0.1));
  };
}
function planks(base) {
  const c = hexToRgb(base);
  return (x, y, r) => {
    if (y % 4 === 3) {
      return shade(c, 0.68);
    }
    const row = Math.floor(y / 4);
    const seam = (row % 2 === 0 ? 3 : 11) === x;
    if (seam) {
      return shade(c, 0.74);
    }
    return shade(c, 0.93 + r() * 0.12 - (y % 4 === 0 ? -0.04 : 0));
  };
}
function bricks() {
  const c = hexToRgb("#a9533f");
  const mortar = hexToRgb("#cbbfae");
  return (x, y, r) => {
    const row = Math.floor(y / 4);
    const off = row % 2 === 0 ? 0 : 4;
    if (y % 4 === 3 || (x + off) % 8 === 7) {
      return shade(mortar, 0.88 + r() * 0.1);
    }
    return shade(c, 0.88 + r() * 0.2);
  };
}
function cobble() {
  const c = hexToRgb("#7c7c80");
  const r0 = mulberry32(99);
  const seeds = Array.from({ length: 9 }, () => [r0() * 16, r0() * 16, 0.85 + r0() * 0.3]);
  return (x, y, r) => {
    let best = 1e9;
    let second = 1e9;
    let k = 1;
    for (const [sx, sy, sk] of seeds) {
      const dx = Math.min(Math.abs(x - sx), 16 - Math.abs(x - sx));
      const dy = Math.min(Math.abs(y - sy), 16 - Math.abs(y - sy));
      const d = dx * dx + dy * dy;
      if (d < best) {
        second = best;
        best = d;
        k = sk;
      } else if (d < second) {
        second = d;
      }
    }
    if (Math.sqrt(second) - Math.sqrt(best) < 1.1) {
      return shade(c, 0.58 + r() * 0.08);
    }
    return shade(c, k * (0.92 + r() * 0.12));
  };
}
function glass() {
  const frame = hexToRgb("#dfeef2");
  return (x, y) => {
    if (x === 0 || y === 0 || x === 15 || y === 15) {
      return [frame[0], frame[1], frame[2], 255];
    }
    if ((x + y === 10 || x + y === 11) && x > 2 && y > 2) {
      return [255, 255, 255, 170];
    }
    if (x + y === 20 && x > 6) {
      return [255, 255, 255, 140];
    }
    return [200, 230, 240, 40];
  };
}
function water() {
  const c = hexToRgb("#3d7fe0");
  return (x, y, r) => {
    const wave = Math.sin((x + y * 0.6) * 0.9) > 0.75 ? 1.18 : 1;
    const [pr, pg, pb] = shade(c, wave * (0.94 + r() * 0.1));
    return [pr, pg, pb, 205];
  };
}
function leaves() {
  const c = hexToRgb("#3f8f33");
  return (_x, _y, r) => {
    const roll = r();
    if (roll < 0.14) {
      return shade(c, 0.6);
    }
    if (roll > 0.9) {
      return shade(c, 1.22);
    }
    return shade(c, 0.88 + r() * 0.2);
  };
}
function farmland() {
  const c = hexToRgb("#5b3a22");
  return (x, y, r) => shade(c, (y % 4 === 0 ? 0.78 : 1) * (0.9 + r() * 0.16) + (x % 5 === 0 ? -0.05 : 0));
}
function sprite(kind) {
  const stem = hexToRgb("#4f9a2e");
  return (x, y, r) => {
    const none = [0, 0, 0, 0];
    if (kind === "tuft") {
      const blades = [2, 4, 7, 9, 12, 14];
      for (const b of blades) {
        const top = 4 + b * 7 % 6;
        const bx = b + Math.floor((15 - y) / 7) * (b % 2 === 0 ? -1 : 1);
        if (x === bx && y >= top) {
          return shade(hexToRgb(GRASS), 0.8 + r() * 0.3);
        }
      }
      return none;
    }
    if (kind === "wheat") {
      if (x % 3 === 1 && y > 3) {
        return y < 8 ? shade(hexToRgb("#d6b24a"), 0.9 + r() * 0.2) : shade(hexToRgb("#8fa83a"), 0.9 + r() * 0.2);
      }
      return none;
    }
    const petal = hexToRgb(kind === "poppy" ? "#e0322b" : kind === "dandelion" ? "#f5d22c" : "#5a7fe8");
    if (x === 7 && y >= 8) {
      return shade(stem, 1);
    }
    if ((x === 6 || x === 8) && y === 11) {
      return shade(stem, 0.9);
    }
    const dx = x - 7;
    const dy = y - 6;
    if (dx * dx + dy * dy <= 5) {
      return dx === 0 && dy === 0 ? shade(petal, 0.6) : shade(petal, 0.95 + r() * 0.12);
    }
    return none;
  };
}
var cached = null;
function textures() {
  if (cached) {
    return cached;
  }
  const t = (p, seed) => toTexture(canvasOf(16, 16, p, seed));
  const all = (tex) => [tex, tex, tex, tex, tex, tex];
  const grassTop = t(noisy(GRASS, 0.08, 0.12, 0.1), 1);
  const grassSideT = t(grassSide(), 2);
  const dirt = t(noisy(DIRT, 0.1, 0.12, 0.08), 3);
  const logS = t(logSide(), 8);
  const logT = t(logTop(), 9);
  const farm = t(farmland(), 15);
  cached = {
    faces: {
      grass: [grassSideT, grassSideT, grassTop, dirt, grassSideT, grassSideT],
      dirt: all(dirt),
      stone: all(t(noisy(STONE, 0.07, 0.14, 0.08), 4)),
      coal: all(t(ore("#26262a"), 5)),
      iron: all(t(ore("#d8a27c"), 6)),
      sand: all(t(noisy("#dccf94", 0.06, 0.08, 0.1), 7)),
      water: all(t(water(), 16)),
      log: [logS, logS, logT, logT, logS, logS],
      leaves: all(t(leaves(), 10)),
      planks: all(t(planks("#b98f56"), 11)),
      cobble: all(t(cobble(), 12)),
      glass: all(t(glass(), 13)),
      bricks: all(t(bricks(), 14)),
      farmland: [dirt, dirt, farm, dirt, dirt, dirt]
    },
    sprites: {
      poppy: t(sprite("poppy"), 20),
      dandelion: t(sprite("dandelion"), 21),
      tuft: t(sprite("tuft"), 22),
      wheat: t(sprite("wheat"), 23),
      cornflower: t(sprite("cornflower"), 24)
    }
  };
  return cached;
}

// rig.ts
var PX = 1 / 16;
function face(w, h, paint, seed) {
  const c = document.createElement("canvas");
  c.width = w;
  c.height = h;
  const g = c.getContext("2d");
  const r = mulberry32(seed);
  for (let y = 0;y < h; y++) {
    for (let x = 0;x < w; x++) {
      const base = hexToRgb(paint(x, y));
      const k = 0.95 + r() * 0.09;
      g.fillStyle = `rgb(${base[0] * k},${base[1] * k},${base[2] * k})`;
      g.fillRect(x, y, 1, 1);
    }
  }
  return toTexture(c);
}
var darker = (hex, k) => {
  const c = hexToRgb(hex);
  return `#${c.map((v) => Math.round(v * k).toString(16).padStart(2, "0")).join("")}`;
};
function skinTextures(s, seed) {
  const hairRows = s.hairStyle === "short" ? 1 : 2;
  const eye = (closed) => (x, y) => {
    if (y < hairRows) {
      return s.hair;
    }
    if (s.hairStyle === "long" && (x === 0 || x === 7) && y < 6) {
      return s.hair;
    }
    if (y === 3 && (x === 1 || x === 2 || x === 5 || x === 6)) {
      return darker(s.hair, 0.8);
    }
    if (y === 4) {
      if (closed) {
        return x === 1 || x === 2 || x === 5 || x === 6 ? darker(s.skin, 0.62) : s.skin;
      }
      if (x === 1 || x === 6) {
        return "#ffffff";
      }
      if (x === 2 || x === 5) {
        return s.eyes;
      }
    }
    if (y === 6 && (x === 3 || x === 4)) {
      return darker(s.skin, 0.7);
    }
    if (y === 5 && x >= 2 && x <= 5) {
      return darker(s.skin, 0.93);
    }
    return s.skin;
  };
  const headSide = (flip) => (x, y) => {
    const back = flip ? x < 4 : x >= 4;
    if (y < 3 || back && y < (s.hairStyle === "long" ? 8 : 6)) {
      return s.hair;
    }
    if (y === 5 && (flip ? x === 5 : x === 2)) {
      return darker(s.skin, 0.85);
    }
    return s.skin;
  };
  const headBack = (_x, y) => y < (s.hairStyle === "long" ? 8 : 7) ? s.hair : s.skin;
  const hairTop = () => s.hair;
  const skinFill = () => s.skin;
  const torsoFront = (x, y) => {
    if (y === 0 && x >= 2 && x <= 5) {
      return darker(s.shirt, 0.72);
    }
    if ((x === 3 || x === 4) && y >= 1 && y <= 3) {
      return x === 3 ? s.accent : darker(s.shirt, 0.8);
    }
    if (y >= 7 && y <= 9 && x >= 1 && x <= 6) {
      return darker(s.shirt, 0.86);
    }
    if (y === 11) {
      return s.accent;
    }
    return s.shirt;
  };
  const torsoBack = (x, y) => y === 11 ? s.accent : y < 2 && x > 1 && x < 6 ? darker(s.shirt, 0.84) : s.shirt;
  const torsoSide = (_x, y) => y === 11 ? s.accent : s.shirt;
  const shirtFill = () => s.shirt;
  const arm = (_x, y) => y >= 9 ? s.skin : y === 8 ? s.accent : s.shirt;
  const leg = (x, y) => y >= 10 ? s.shoes : y === 9 ? darker(s.pants, 0.8) : x === 0 && y > 2 ? darker(s.pants, 0.9) : s.pants;
  const shoeFill = () => s.shoes;
  const head = (closed) => [
    face(8, 8, headSide(true), seed + 1),
    face(8, 8, headSide(false), seed + 2),
    face(8, 8, hairTop, seed + 3),
    face(8, 8, skinFill, seed + 4),
    face(8, 8, eye(closed), seed + 5),
    face(8, 8, headBack, seed + 6)
  ];
  const body = [
    face(4, 12, torsoSide, seed + 7),
    face(4, 12, torsoSide, seed + 8),
    face(8, 4, shirtFill, seed + 9),
    face(8, 4, shirtFill, seed + 10),
    face(8, 12, torsoFront, seed + 11),
    face(8, 12, torsoBack, seed + 12)
  ];
  const armT = (i) => [
    face(4, 12, arm, seed + 20 + i),
    face(4, 12, arm, seed + 21 + i),
    face(4, 4, shirtFill, seed + 22 + i),
    face(4, 4, skinFill, seed + 23 + i),
    face(4, 12, arm, seed + 24 + i),
    face(4, 12, arm, seed + 25 + i)
  ];
  const legT = (i) => [
    face(4, 12, leg, seed + 40 + i),
    face(4, 12, leg, seed + 41 + i),
    face(4, 4, () => s.pants, seed + 42 + i),
    face(4, 4, shoeFill, seed + 43 + i),
    face(4, 12, leg, seed + 44 + i),
    face(4, 12, leg, seed + 45 + i)
  ];
  return { headOpen: head(false), headClosed: head(true), body, armL: armT(0), armR: armT(10), legL: legT(0), legR: legT(10) };
}
var mats = (t) => t.map((map) => new THREE2.MeshLambertMaterial({ map }));
function box(w, h, d, textures2, pivotY) {
  const g = new THREE2.BoxGeometry(w * PX, h * PX, d * PX);
  g.translate(0, pivotY * PX, 0);
  const m = new THREE2.Mesh(g, mats(textures2));
  m.castShadow = true;
  m.receiveShadow = true;
  return m;
}
function buildRig(s, seed) {
  const t = skinTextures(s, seed);
  const root = new THREE2.Group;
  const upper = new THREE2.Group;
  upper.position.y = 12 * PX;
  const torso = box(8, 12, 4, t.body, 6);
  const head = box(8, 8, 8, t.headOpen, 4);
  head.position.y = 12 * PX;
  const armL = box(4, 12, 4, t.armL, -5);
  armL.position.set(6 * PX, 10 * PX, 0);
  const armR = box(4, 12, 4, t.armR, -5);
  armR.position.set(-6 * PX, 10 * PX, 0);
  upper.add(torso, head, armL, armR);
  const legL = box(4, 12, 4, t.legL, -6);
  legL.position.set(2 * PX, 12 * PX, 0);
  const legR = box(4, 12, 4, t.legR, -6);
  legR.position.set(-2 * PX, 12 * PX, 0);
  root.add(upper, legL, legR);
  return { root, upper, head, armL, armR, legL, legR, open: head.material, closed: mats(t.headClosed) };
}
var SKINS = {
  dave: { skin: "#e0a77f", hair: "#5a3a22", hairStyle: "fringe", eyes: "#3b6fd6", shirt: "#f08a24", accent: "#fff1d6", pants: "#35456b", shoes: "#2b2b30" },
  leo: { skin: "#c98e66", hair: "#1f1a18", hairStyle: "short", eyes: "#4a3322", shirt: "#3a8ee6", accent: "#e9f4ff", pants: "#3a3a44", shoes: "#f2f2f2" },
  sam: { skin: "#f0c7a3", hair: "#e8c257", hairStyle: "long", eyes: "#2f8a5a", shirt: "#c65bd8", accent: "#ffd6f5", pants: "#2f5f7a", shoes: "#6a3b2a" }
};

// ../video/src/anim/sky.ts
var KEYS = [
  [0, { top: "#6f8fd0", mid: "#e8a8a0", bottom: "#ffc48f", sun: "#ffb27a", sunI: 1.5, hemiSky: "#a9b9e6", hemiGround: "#6b5646", hemiI: 1, stars: 0.05, fog: "#e9b2a4" }],
  [0.1, { top: "#5d9ce8", mid: "#a9cdf2", bottom: "#ffe2bf", sun: "#ffe0b8", sunI: 2.4, hemiSky: "#bcd6ff", hemiGround: "#6f5a45", hemiI: 1.3, stars: 0, fog: "#c9def5" }],
  [0.25, { top: "#4b95ee", mid: "#8cc3f7", bottom: "#d9efff", sun: "#fff6e6", sunI: 2.9, hemiSky: "#c9e2ff", hemiGround: "#76604a", hemiI: 1.45, stars: 0, fog: "#cfe7ff" }],
  [0.4, { top: "#5b8fe0", mid: "#9cc3ee", bottom: "#ffe0b0", sun: "#ffe0a8", sunI: 2.6, hemiSky: "#c4d8f5", hemiGround: "#7a5f45", hemiI: 1.3, stars: 0, fog: "#e6dcc8" }],
  [0.47, { top: "#4f6fc4", mid: "#d99a9a", bottom: "#ffb070", sun: "#ffae5e", sunI: 2.3, hemiSky: "#b0a8d8", hemiGround: "#6d4f3c", hemiI: 1.1, stars: 0, fog: "#f0a888" }],
  [0.53, { top: "#2e3478", mid: "#8a5a8e", bottom: "#ff8a62", sun: "#ff8a5a", sunI: 1.1, hemiSky: "#7d78b8", hemiGround: "#4a3a3a", hemiI: 0.85, stars: 0.25, fog: "#b8708a" }],
  [0.6, { top: "#141a48", mid: "#2f3070", bottom: "#5b4a8a", sun: "#9fb0ff", sunI: 0.9, hemiSky: "#4d5aa0", hemiGround: "#2e2a3a", hemiI: 0.75, stars: 0.8, fog: "#303268" }],
  [0.75, { top: "#0a0e2e", mid: "#172058", bottom: "#27357a", sun: "#aebdff", sunI: 1, hemiSky: "#4a5aa8", hemiGround: "#262436", hemiI: 0.7, stars: 1, fog: "#1c2560" }],
  [0.9, { top: "#1a2360", mid: "#3a3f82", bottom: "#8a6a9a", sun: "#b0b8ff", sunI: 0.8, hemiSky: "#5a64a8", hemiGround: "#3a3040", hemiI: 0.8, stars: 0.6, fog: "#5a4e86" }],
  [1, { top: "#6f8fd0", mid: "#e8a8a0", bottom: "#ffc48f", sun: "#ffb27a", sunI: 1.5, hemiSky: "#a9b9e6", hemiGround: "#6b5646", hemiI: 1, stars: 0.05, fog: "#e9b2a4" }]
];
function mix(a, b, t) {
  const ca = hexToRgb(a);
  const cb = hexToRgb(b);
  return `#${ca.map((v, i) => Math.round(lerp(v, cb[i], t)).toString(16).padStart(2, "0")).join("")}`;
}
function skyAt(phaseIn) {
  const phase = (phaseIn % 1 + 1) % 1;
  let i = 1;
  while (i < KEYS.length - 1 && KEYS[i][0] < phase) {
    i++;
  }
  const [ta, a] = KEYS[i - 1];
  const [tb, b] = KEYS[i];
  const t = clamp01((phase - ta) / (tb - ta));
  const p = {
    top: mix(a.top, b.top, t),
    mid: mix(a.mid, b.mid, t),
    bottom: mix(a.bottom, b.bottom, t),
    sun: mix(a.sun, b.sun, t),
    sunI: lerp(a.sunI, b.sunI, t),
    hemiSky: mix(a.hemiSky, b.hemiSky, t),
    hemiGround: mix(a.hemiGround, b.hemiGround, t),
    hemiI: lerp(a.hemiI, b.hemiI, t),
    stars: lerp(a.stars, b.stars, t),
    fog: mix(a.fog, b.fog, t)
  };
  const ang = phase * Math.PI * 2;
  const sunDir = norm([Math.cos(ang), Math.sin(ang) * 0.9 + 0.12, 0.55]);
  const moonDir = norm([-Math.cos(ang), -Math.sin(ang) * 0.9 + 0.12, 0.55]);
  const night = clamp01((Math.sin(ang - Math.PI) + 0.08) * 4);
  const body = night > 0.5 ? moonDir : sunDir;
  const lightDir = norm([body[0] * 0.8, Math.max(body[1], 0.45), Math.max(body[2], 0.5)]);
  return { ...p, lightDir, sunDir, moonDir, night };
}
function norm(v) {
  const l = Math.hypot(v[0], v[1], v[2]);
  return [v[0] / l, v[1] / l, v[2] / l];
}

// ../video/src/anim/places.ts
var SPOT = {
  daveBuild: { pos: [-2.7, 0.5, -1.5], yaw: Math.PI },
  leoBuild: { pos: [0.75, 0.5, -5], yaw: -Math.PI / 2 },
  samGarden: { pos: [-3.6, 0.5, 2], yaw: 0.35 }
};
var GARDEN = [
  [-3, 3],
  [-4, 3],
  [-2, 3],
  [-5, 3],
  [-3, 4],
  [-4, 4],
  [-2, 4],
  [-5, 4]
];
var KEEP_CLEAR = [...Object.values(SPOT).map((s) => [s.pos[0], s.pos[2]]), ...GARDEN];

// ../video/src/anim/world.ts
var OUTLINE = [
  [2, 0.75, 0.3],
  [3, 0.55, 1.7],
  [5, 0.35, 2.2],
  [7, 0.18, 0.4]
];
var ISLAND_R = 10;
var radiusAt = (angle) => ISLAND_R - 0.2 + periodicNoise(angle, OUTLINE);
var HOUSE = { x0: -5, x1: -1, z0: -7, z1: -3 };
var POND = { cx: 4.6, cz: 3.4, rx: 2.3, rz: 1.8 };
var HILL = { cx: -7.2, cz: 0.5 };
var FARM = { x0: 3, x1: 6, z0: -6, z1: -3 };
function inPond(x, z) {
  const dx = (x - POND.cx) / POND.rx;
  const dz = (z - POND.cz) / POND.rz;
  return dx * dx + dz * dz <= 1;
}
function nearPond(x, z) {
  const dx = (x - POND.cx) / (POND.rx + 1.1);
  const dz = (z - POND.cz) / (POND.rz + 1.1);
  return dx * dx + dz * dz <= 1;
}
function surfaceHeight(x, z) {
  const hill = 2.6 * Math.exp(-((x - HILL.cx) ** 2 + (z - HILL.cz) ** 2) / 9);
  const back = 1.2 * Math.exp(-((x - 1) ** 2 + (z + 9) ** 2) / 8);
  return Math.floor(hill + back + 0.15);
}
function generateWorld() {
  const blocks = [];
  const sprites = [];
  const water2 = [];
  const solid = new Set;
  const key = (x, y, z) => `${x},${y},${z}`;
  const heights = new Map;
  const put = (b) => {
    blocks.push({ order: 0, ...b });
    solid.add(key(b.x, b.y, b.z));
  };
  for (let x = -14;x <= 14; x++) {
    for (let z = -14;z <= 14; z++) {
      const r = Math.hypot(x, z);
      const R = radiusAt(Math.atan2(z, x));
      if (r > R) {
        continue;
      }
      const edge = r / R;
      const pond = inPond(x, z);
      const h = pond ? -1 : surfaceHeight(x, z);
      heights.set(`${x},${z}`, pond ? 0 : h);
      const depth = Math.floor(2 + Math.pow(1 - edge, 0.7) * 10 + hash3(x, 0, z, 5) * 2.6);
      for (let y = h;y >= h - depth; y--) {
        const below = h - y;
        let kind;
        if (y === h) {
          kind = pond ? "sand" : nearPond(x, z) && hash3(x, 1, z) < 0.75 ? "sand" : "grass";
        } else if (below <= 2 + Math.floor(hash3(x, y, z, 2) * 2)) {
          kind = pond ? "sand" : "dirt";
        } else {
          const roll = hash3(x, y, z, 3);
          kind = roll < 0.05 ? "coal" : roll < 0.075 ? "iron" : "stone";
        }
        put({ x, y, z, kind, part: "island" });
      }
      if (pond) {
        water2.push({ x, z, y: 0 });
      }
    }
  }
  const surface = (x, z) => heights.get(`${Math.round(x)},${Math.round(z)}`) ?? 0;
  const tree = (tx, tz, height) => {
    const base = surface(tx, tz);
    const part = "tree";
    let order = 0;
    for (let i = 1;i <= height; i++) {
      put({ x: tx, y: base + i, z: tz, kind: "log", part, order: order++ });
    }
    const top = base + height;
    for (let dy = -2;dy <= 1; dy++) {
      const rad = dy <= -1 ? 2 : 1;
      for (let dx = -rad;dx <= rad; dx++) {
        for (let dz = -rad;dz <= rad; dz++) {
          const corner = Math.abs(dx) === rad && Math.abs(dz) === rad;
          if (corner && (dy === 1 || hash3(tx + dx, dy, tz + dz, 9) < 0.6)) {
            continue;
          }
          if (dx === 0 && dz === 0 && dy <= 0) {
            continue;
          }
          put({ x: tx + dx, y: top + dy, z: tz + dz, kind: "leaves", part, order: order++ });
        }
      }
    }
  };
  tree(-7, 1, 5);
  tree(2, -9, 4);
  tree(8, -1, 6);
  const houseBlocks = [];
  const { x0, x1, z0, z1 } = HOUSE;
  for (let x = x0;x <= x1; x++) {
    for (let z = z0;z <= z1; z++) {
      houseBlocks.push({ x, y: 0, z, kind: "cobble" });
    }
  }
  for (let y = 1;y <= 3; y++) {
    const ring = [];
    for (let x = x0;x <= x1; x++) {
      ring.push([x, z1]);
    }
    for (let z = z1 - 1;z >= z0; z--) {
      ring.push([x1, z]);
    }
    for (let x = x1 - 1;x >= x0; x--) {
      ring.push([x, z0]);
    }
    for (let z = z0 + 1;z < z1; z++) {
      ring.push([x0, z]);
    }
    const hiddenSide = ring.filter(([x, z]) => z === z0 || x === x0 && z !== z1);
    const right = ring.filter(([x, z]) => x === x1 && z !== z0 && z !== z1).sort((a, b) => a[1] - b[1]);
    const front = ring.filter(([, z]) => z === z1).sort((a, b) => b[0] - a[0]);
    const visible = [];
    for (let i = 0;i < Math.max(right.length, front.length); i++) {
      if (right[i]) {
        visible.push(right[i]);
      }
      if (front[i]) {
        visible.push(front[i]);
      }
    }
    for (const [x, z] of [...hiddenSide, ...visible]) {
      const corner = (x === x0 || x === x1) && (z === z0 || z === z1);
      const door = z === z1 && x === x0 + 2 && y <= 2;
      if (door) {
        continue;
      }
      const window = y === 2 && !corner && (z === z1 && (x === x0 + 1 || x === x1 - 1) || x === x1 && z === z0 + 2 || x === x0 && z === z0 + 2);
      houseBlocks.push({ x, y, z, kind: corner ? "log" : window ? "glass" : "planks", hidden: z === z0 || x === x0 && z !== z1 });
    }
  }
  for (let step = 0;step < 4; step++) {
    const y = 4 + step;
    const lo = step - 1;
    for (let x = x0 + lo;x <= x1 - lo; x++) {
      for (let z = z0 + lo;z <= z1 - lo; z++) {
        const rim = x === x0 + lo || x === x1 - lo || z === z0 + lo || z === z1 - lo;
        if (rim || step === 3) {
          houseBlocks.push({ x, y, z, kind: "bricks" });
        }
      }
    }
  }
  for (let y = 5;y <= 8; y++) {
    const clash = houseBlocks.findIndex((b) => b.x === x0 + 1 && b.y === y && b.z === z0 + 1);
    if (clash >= 0) {
      houseBlocks.splice(clash, 1);
    }
    houseBlocks.push({ x: x0 + 1, y, z: z0 + 1, kind: "cobble" });
  }
  houseBlocks.forEach((b, i) => {
    if (b.y === 0) {
      const idx = blocks.findIndex((o) => o.x === b.x && o.y === 0 && o.z === b.z);
      if (idx >= 0) {
        blocks.splice(idx, 1);
      }
    }
    put({ ...b, part: "house", order: i });
  });
  let farmOrder = 0;
  for (let x = FARM.x0;x <= FARM.x1; x++) {
    for (let z = FARM.z0;z <= FARM.z1; z++) {
      const y = surface(x, z);
      const isWater = x === Math.round((FARM.x0 + FARM.x1) / 2) && z === FARM.z0 + 1;
      const idx = blocks.findIndex((o) => o.x === x && o.y === y && o.z === z);
      if (isWater) {
        continue;
      }
      if (idx >= 0) {
        put({ x, y, z, kind: "farmland", part: "farm", order: farmOrder });
      }
      sprites.push({ x, y: y + 1, z, kind: "wheat", rot: 0.4, scale: 1, part: "farm", order: farmOrder++ });
    }
  }
  GARDEN.forEach(([x, z], i) => {
    const kinds = ["poppy", "dandelion", "cornflower"];
    sprites.push({ x, y: surface(x, z) + 1, z, kind: kinds[i % 3], rot: 0.3 + i, scale: 0.85, part: "garden", order: i });
  });
  const taken = new Set(blocks.filter((b) => b.part !== "island").map((b) => `${b.x},${b.z}`));
  const clear = (x, z) => KEEP_CLEAR.some(([cx, cz]) => Math.abs(cx - x) < 1.2 && Math.abs(cz - z) < 1.2);
  let n = 0;
  for (let x = -12;x <= 12; x++) {
    for (let z = -12;z <= 12; z++) {
      const y = surface(x, z);
      const top = blocks.find((b) => b.x === x && b.y === y && b.z === z && b.part === "island");
      if (!top || top.kind !== "grass" || taken.has(`${x},${z}`) || solid.has(key(x, y + 1, z)) || clear(x, z)) {
        continue;
      }
      const roll = hash3(x, 7, z, 11);
      const kind = roll < 0.05 ? "poppy" : roll < 0.085 ? "dandelion" : roll < 0.1 ? "cornflower" : roll < 0.3 ? "tuft" : null;
      if (kind) {
        sprites.push({ x, y: y + 1, z, kind, rot: hash3(x, 1, z, 12) * Math.PI, scale: kind === "tuft" ? 0.9 : 0.8, part: "island", order: n++ });
      }
    }
  }
  return { blocks, sprites, water: water2, surface };
}
var cachedWorld = null;
var world = () => cachedWorld ??= generateWorld();

// scene.ts
var NAMES = ["dave", "sam", "leo"];
var LABEL = { dave: "Dave", sam: "Sam", leo: "Leo" };
var BUILD = ["planks", "bricks", "cobble", "glass", "leaves"];
var DAY = 0.2;
var NIGHT = 0.68;
var MAX_PLACED = 250;
var SAVE_KEY = "sw-island-blocks";
var $ = (id) => document.getElementById(id);
var hero = $("hero");
var stage = $("stage");
var canvas = $("island");
var calm = matchMedia("(prefers-reduced-motion: reduce)").matches;
var rand = mulberry32(20270102);
function start() {
  try {
    return new THREE3.WebGLRenderer({ canvas, antialias: true, alpha: true, powerPreference: "low-power" });
  } catch (e) {
    hero.classList.add("flat");
    throw e;
  }
}
var renderer = start();
renderer.toneMapping = THREE3.ACESFilmicToneMapping;
renderer.toneMappingExposure = 1.05;
renderer.shadowMap.enabled = true;
renderer.shadowMap.type = THREE3.PCFSoftShadowMap;
var scene = new THREE3.Scene;
var camera = new THREE3.PerspectiveCamera(26, 1, 1, 500);
var sun = new THREE3.DirectionalLight("#fff", 2);
sun.castShadow = true;
sun.shadow.mapSize.set(2048, 2048);
Object.assign(sun.shadow.camera, { left: -17, right: 17, top: 17, bottom: -17, near: 1, far: 140 });
sun.shadow.bias = -0.0004;
sun.shadow.normalBias = 0.03;
var hemi = new THREE3.HemisphereLight("#fff", "#888", 1);
scene.add(sun, sun.target, hemi, new THREE3.AmbientLight("#fff", 0.18));
var lamp = new THREE3.PointLight("#ffb45e", 0, 14, 1.4);
lamp.position.set(-3, 2.4, -4.6);
scene.add(lamp);
var w = world();
var tex = textures();
var key = (x, y, z) => `${x},${y},${z}`;
var solid = new Map;
for (const b of w.blocks)
  solid.set(key(b.x, b.y, b.z), b.kind);
var cube = new THREE3.BoxGeometry(1, 1, 1);
var dummy = new THREE3.Object3D;
function setAt(mesh, i, x, y, z, s = 1, rot = 0) {
  dummy.position.set(x, y, z);
  dummy.rotation.set(0, rot, 0);
  dummy.scale.setScalar(s);
  dummy.updateMatrix();
  mesh.setMatrixAt(i, dummy.matrix);
}
var materials = new Map;
var glassMap = tex.faces.glass[0];
function material(map) {
  let m = materials.get(map);
  if (!m) {
    m = new THREE3.MeshLambertMaterial({ map, vertexColors: true, transparent: map === glassMap, depthWrite: map !== glassMap });
    materials.set(map, m);
  }
  return m;
}
var AO = [0.5, 0.68, 0.84, 1];
var cubePos = cube.attributes.position;
var cubeUv = cube.attributes.uv;
var cubeNormal = cube.attributes.normal;
var opaque = (x, y, z) => {
  const k = solid.get(key(x, y, z));
  return k !== undefined && k !== "glass";
};
function buildIsland(blocks, skip) {
  const parts = new Map;
  for (const [k, kind] of blocks) {
    if (skip.has(k))
      continue;
    const at = k.split(",").map(Number);
    for (let f = 0;f < 6; f++) {
      const n = [cubeNormal.getX(f * 4), cubeNormal.getY(f * 4), cubeNormal.getZ(f * 4)];
      const out = at.map((v2, i) => v2 + n[i]);
      const beside = blocks.get(out.join());
      if (beside && !skip.has(out.join()) && (beside !== "glass" || kind === "glass"))
        continue;
      const map = tex.faces[kind][f];
      let part = parts.get(map);
      if (!part)
        parts.set(map, part = { pos: [], normal: [], uv: [], color: [], index: [] });
      const base = part.pos.length / 3;
      const axis = n.findIndex((v2) => v2 !== 0);
      const [u, v] = [0, 1, 2].filter((i) => i !== axis);
      const ao = [];
      for (let c = 0;c < 4; c++) {
        const i = f * 4 + c;
        const d = [cubePos.getX(i), cubePos.getY(i), cubePos.getZ(i)];
        part.pos.push(at[0] + d[0], at[1] + d[1], at[2] + d[2]);
        part.normal.push(...n);
        part.uv.push(cubeUv.getX(i), cubeUv.getY(i));
        const a = [...out];
        const b = [...out];
        const both = [...out];
        a[u] += Math.sign(d[u]);
        b[v] += Math.sign(d[v]);
        both[u] += Math.sign(d[u]);
        both[v] += Math.sign(d[v]);
        const s1 = opaque(...a);
        const s2 = opaque(...b);
        const level = s1 && s2 ? 0 : 3 - Number(s1) - Number(s2) - Number(opaque(...both));
        ao.push(level);
        part.color.push(AO[level], AO[level], AO[level]);
      }
      part.index.push(...(ao[1] + ao[2] >= ao[0] + ao[3] ? [0, 2, 1, 2, 3, 1] : [0, 2, 3, 0, 3, 1]).map((i) => base + i));
    }
  }
  const group = new THREE3.Group;
  for (const [map, part] of parts) {
    const g = new THREE3.BufferGeometry;
    g.setAttribute("position", new THREE3.Float32BufferAttribute(part.pos, 3));
    g.setAttribute("normal", new THREE3.Float32BufferAttribute(part.normal, 3));
    g.setAttribute("uv", new THREE3.Float32BufferAttribute(part.uv, 2));
    g.setAttribute("color", new THREE3.Float32BufferAttribute(part.color, 3));
    g.setIndex(part.index);
    const mesh = new THREE3.Mesh(g, material(map));
    mesh.castShadow = map !== glassMap;
    mesh.receiveShadow = true;
    group.add(mesh);
  }
  return group;
}
var island = new THREE3.Group;
function rebuild(skip) {
  scene.remove(island);
  for (const m of island.children)
    m.geometry.dispose();
  island = buildIsland(solid, skip);
  scene.add(island);
}
var plane = (r) => new THREE3.PlaneGeometry(1, 1).rotateY(r);
var sprites = new Map;
for (const s of w.sprites)
  sprites.set(s.kind, [...sprites.get(s.kind) ?? [], s]);
for (const [kind, list] of sprites) {
  const mat = new THREE3.MeshLambertMaterial({ map: tex.sprites[kind], alphaTest: 0.5, side: THREE3.DoubleSide });
  for (const r of [Math.PI / 4, -Math.PI / 4]) {
    const mesh = new THREE3.InstancedMesh(plane(r), mat, list.length);
    mesh.frustumCulled = false;
    mesh.receiveShadow = true;
    list.forEach((s, i) => setAt(mesh, i, s.x, s.y + (s.scale - 1) / 2, s.z, s.scale, s.rot));
    scene.add(mesh);
  }
}
var waterMap = tex.faces.water[2].clone();
waterMap.wrapS = waterMap.wrapT = THREE3.RepeatWrapping;
var pond = new THREE3.InstancedMesh(new THREE3.PlaneGeometry(1, 1).rotateX(-Math.PI / 2), new THREE3.MeshLambertMaterial({ map: waterMap, transparent: true, opacity: 0.88, depthWrite: false }), w.water.length);
pond.frustumCulled = false;
w.water.forEach((c, i) => setAt(pond, i, c.x, 0.38, c.z));
scene.add(pond);
var cloudMat = new THREE3.MeshLambertMaterial({ color: "#fff", emissive: "#fff", emissiveIntensity: 0.5 });
var sky = new THREE3.Group;
scene.add(sky);
var clouds = [[-7, 2.5, -22, 1.4], [13, 5, -24, 1.7], [-7, -9, -16, 1.5], [12, -8, -12, 1.3]].map(([x, y, z, c]) => {
  const g = new THREE3.Group;
  for (let i = 0;i < 4; i++) {
    const m = new THREE3.Mesh(new THREE3.BoxGeometry(c * (2 + Math.floor(rand() * 2)), c * 0.7, c * (1 + Math.floor(rand() * 2))), cloudMat);
    m.position.set((i - 1.5) * c * 1.1, 0, Math.floor(rand() * 2) * c * 0.5);
    g.add(m);
  }
  g.position.set(x, y, z);
  g.userData.x = x;
  sky.add(g);
  return g;
});
var starPos = new Float32Array(260 * 3);
for (let i = 0;i < 260; i++) {
  const a = rand() * Math.PI * 2;
  starPos.set([Math.cos(a) * 200, -70 + rand() * 170, Math.sin(a) * 200], i * 3);
}
var starGeo = new THREE3.BufferGeometry().setAttribute("position", new THREE3.BufferAttribute(starPos, 3));
var starMat = new THREE3.PointsMaterial({ color: "#fff", size: 3, sizeAttenuation: false, transparent: true, opacity: 0, depthWrite: false });
scene.add(new THREE3.Points(starGeo, starMat));
var wet = new Set(w.water.map((c) => `${c.x},${c.z}`));
var farm = new Set(w.blocks.filter((b) => b.part === "farm").map((b) => `${b.x},${b.z}`));
function walkable([x, z]) {
  if (Math.hypot(x, z) > 8.4 || wet.has(`${x},${z}`) || farm.has(`${x},${z}`))
    return false;
  const y = w.surface(x, z);
  return solid.has(key(x, y, z)) && !solid.has(key(x, y + 1, z)) && !solid.has(key(x, y + 2, z));
}
var stand = ([x, z]) => new THREE3.Vector3(x, w.surface(x, z) + 0.5, z);
var START = { dave: [0, 0], sam: [-3, 2], leo: [3, 0] };
var players = NAMES.map((name, i) => {
  const rig = buildRig(SKINS[name], 100 + i * 100);
  scene.add(rig.root);
  const tag = document.createElement("div");
  tag.className = "tag";
  tag.textContent = LABEL[name];
  tag.setAttribute("aria-hidden", "true");
  $("tags").append(tag);
  const p = stand(START[name]);
  return { name, rig, online: true, scale: 1, cell: START[name], from: p, to: p.clone(), step: 1, goal: [], rest: 0.6 + i * 0.9, yaw: 0.5 - i * 0.4, phase: 0, cheer: 0, tag };
});
var taken = (c, me) => players.some((p) => p !== me && p.online && p.cell[0] === c[0] && p.cell[1] === c[1]);
function wander(me) {
  const start2 = me.cell.join();
  const prev = new Map([[start2, null]]);
  const queue = [me.cell];
  for (let i = 0;i < queue.length && queue.length < 70; i++) {
    const [x, z] = queue[i];
    for (const [dx, dz] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) {
      const n = [x + dx, z + dz];
      if (prev.has(n.join()) || !walkable(n) || Math.abs(w.surface(...n) - w.surface(x, z)) > 1)
        continue;
      prev.set(n.join(), `${x},${z}`);
      queue.push(n);
    }
  }
  const end = queue[Math.floor(rand() * queue.length)];
  const path = [];
  for (let k = end.join();k && k !== start2; k = prev.get(k) ?? null)
    path.unshift(k.split(",").map(Number));
  return path;
}
function turn(from, to, by) {
  const d = (to - from + Math.PI * 3) % (Math.PI * 2) - Math.PI;
  return from + d * Math.min(1, by);
}
function movePlayer(p, dt, t) {
  const want = p.online ? 1 : 0;
  p.scale = calm ? want : p.scale + (want - p.scale) * Math.min(1, dt * 9);
  p.rig.root.visible = p.scale > 0.02;
  if (!p.rig.root.visible)
    return;
  let walking = false;
  if (p.step < 1) {
    walking = true;
    p.step = Math.min(1, p.step + dt * 2.6);
    p.yaw = turn(p.yaw, Math.atan2(p.to.x - p.from.x, p.to.z - p.from.z), dt * 10);
  } else if (p.online && !calm) {
    const next = p.goal[0];
    if (next && walkable(next) && !taken(next, p)) {
      p.goal.shift();
      p.from = p.to;
      p.to = stand(next);
      p.cell = next;
      p.step = 0;
      walking = true;
    } else if ((p.rest -= dt) < 0) {
      p.goal = wander(p);
      p.rest = 1.5 + rand() * 3.5;
    } else {
      p.goal = [];
      p.yaw = turn(p.yaw, view.yaw + 0.35 * (p.name === "sam" ? 1 : -1), dt * 2);
    }
  }
  const climb = p.to.y - p.from.y;
  const hop = climb !== 0 && p.step < 1 ? Math.sin(p.step * Math.PI) * 0.35 : 0;
  p.cheer = Math.max(0, p.cheer - dt);
  const jump = p.cheer > 0 ? Math.abs(Math.sin(p.cheer * 7)) * 0.45 : 0;
  const root = p.rig.root;
  root.position.lerpVectors(p.from, p.to, p.step);
  root.position.y = (climb > 0 ? p.from.y + climb * Math.min(1, p.step * 2) : p.from.y + climb * Math.max(0, p.step * 2 - 1)) + hop + jump;
  root.rotation.y = p.yaw;
  root.scale.set(0.9 * p.scale, 0.9 * p.scale * (p.online ? 1 : 1.25 - p.scale * 0.25), 0.9 * p.scale);
  p.phase += walking ? dt * 10 : 0;
  const swing = walking ? Math.sin(p.phase) * 0.65 : 0;
  const idle = calm ? 0 : Math.sin(t * 1.8 + p.yaw) * 0.04;
  const up = p.cheer > 0 ? -2.7 : 0;
  p.rig.legL.rotation.x = swing;
  p.rig.legR.rotation.x = -swing;
  p.rig.armL.rotation.set(up || -swing, 0, 0.06 + idle);
  p.rig.armR.rotation.set(up || swing, 0, -0.06 - idle);
  p.rig.head.rotation.set(idle, walking ? 0 : Math.sin(t * 0.6 + p.phase) * 0.3, 0);
}
var crown = new THREE3.Group;
{
  const gold = new THREE3.MeshLambertMaterial({ color: "#ffcf3a", emissive: "#a86a00", emissiveIntensity: 0.55 });
  const gem = new THREE3.MeshLambertMaterial({ color: "#ff3b5c", emissive: "#a0102a", emissiveIntensity: 0.6 });
  const add = (a, b, c, x, y, z, m = gold) => {
    const mesh = new THREE3.Mesh(new THREE3.BoxGeometry(a, b, c), m);
    mesh.position.set(x, y, z);
    mesh.castShadow = true;
    crown.add(mesh);
  };
  for (const s of [-1, 1]) {
    add(0.56, 0.13, 0.06, 0, 0.065, s * 0.25);
    add(0.06, 0.13, 0.44, s * 0.25, 0.065, 0);
    add(0.1, 0.07, 0.04, 0, 0.065, s * 0.285, gem);
  }
  for (const x of [-1, 0, 1])
    for (const z of [-1, 0, 1])
      if (x || z)
        add(0.09, x && z ? 0.13 : 0.2, 0.09, x * 0.25, x && z ? 0.195 : 0.23, z * 0.25);
  scene.add(crown);
}
var crownFrom = new THREE3.Vector3;
var head = new THREE3.Vector3;
var crownMove = 1;
var order = [...NAMES];
var host = "dave";
var list = $("players");
var rows = new Map;
for (const p of players) {
  const row = document.createElement("li");
  const face2 = document.createElement("canvas");
  face2.width = face2.height = 8;
  face2.getContext("2d").drawImage(p.rig.open[4].map.image, 0, 0);
  const name = document.createElement("b");
  name.textContent = LABEL[p.name];
  const role = document.createElement("span");
  const button = document.createElement("button");
  button.type = "button";
  button.id = `toggle-${p.name}`;
  button.onclick = () => toggle(p.name);
  row.append(face2, name, role, button);
  list.append(row);
  rows.set(p.name, { row, button });
}
function say(text) {
  $("status").textContent = text;
}
function refresh() {
  for (const p of players) {
    const { row, button } = rows.get(p.name);
    row.classList.toggle("off", !p.online);
    row.querySelector("span").textContent = !p.online ? "offline" : p.name === host ? "host" : "playing";
    row.classList.toggle("host", p.name === host);
    button.textContent = p.online ? "Log off" : "Join";
    button.setAttribute("aria-label", `${p.online ? "Log off" : "Join as"} ${LABEL[p.name]}`);
    p.tag.classList.toggle("host", p.name === host);
  }
}
function toggle(name) {
  const p = players.find((q) => q.name === name);
  const who = LABEL[name];
  p.online = !p.online;
  if (p.online) {
    const free = [START[name], ...NAMES.map((n) => START[n])].find((c) => walkable(c) && !taken(c, p)) ?? p.cell;
    p.cell = free;
    p.from = stand(free);
    p.to = p.from.clone();
    p.step = 1;
    p.goal = [];
    p.cheer = 0.9;
    order.push(name);
    if (!host) {
      host = name;
      crownMove = 1;
      say(`${who} opened the world from the last save and is hosting it.`);
    } else {
      say(`${who} joined. ${LABEL[host]} is still hosting.`);
    }
  } else {
    order = order.filter((n) => n !== name);
    if (host === name) {
      crownFrom.copy(crown.position);
      host = order[0] ?? null;
      if (host) {
        crownMove = calm ? 1 : 0;
        players.find((q) => q.name === host).cheer = 1.8;
        say(`${who} logged off, so ${LABEL[host]} is hosting now.`);
      } else {
        say("Nobody's online. The world is saved on Google Drive until someone opens it again.");
      }
    } else {
      say(`${who} logged off. ${LABEL[host]} is still hosting.`);
    }
  }
  refresh();
}
refresh();
var placed = [];
var picked = "planks";
var popping = new Map;
function drawIsland() {
  rebuild(new Set([...popping.keys()].map((b) => key(b.x, b.y, b.z))));
  $("clear").hidden = placed.length === 0;
}
function store() {
  try {
    localStorage.setItem(SAVE_KEY, JSON.stringify(placed.map((b) => [BUILD.indexOf(b.kind), b.x, b.y, b.z])));
  } catch {}
}
var inside = (x, y, z) => Math.hypot(x, z) < 13 && y > -4 && y < 14;
function put(kind, x, y, z) {
  if (!kind || placed.length >= MAX_PLACED || solid.has(key(x, y, z)) || !inside(x, y, z))
    return null;
  solid.set(key(x, y, z), kind);
  const b = { kind, x, y, z, age: 0 };
  placed.push(b);
  return b;
}
try {
  for (const [k, x, y, z] of JSON.parse(localStorage.getItem(SAVE_KEY) ?? "[]"))
    put(BUILD[k], x, y, z);
} catch {}
drawIsland();
$("clear").onclick = () => {
  for (const b of placed)
    solid.delete(key(b.x, b.y, b.z));
  placed = [];
  for (const m of popping.values())
    scene.remove(m);
  popping.clear();
  drawIsland();
  store();
};
function icon(kind) {
  const c = document.createElement("canvas");
  c.width = c.height = 64;
  const g = c.getContext("2d");
  g.imageSmoothingEnabled = false;
  const side = (i, dark, m) => {
    g.setTransform(...m);
    g.drawImage(tex.faces[kind][i].image, 0, 0, 16, 16);
    g.fillStyle = `rgba(0,0,0,${dark})`;
    if (kind !== "glass")
      g.fillRect(0, 0, 16, 16);
  };
  const u = 26 / 16;
  side(2, 0, [u, u / 2, -u, u / 2, 32, 5]);
  side(4, 0.18, [u, u / 2, 0, 1.75, 6, 18]);
  side(0, 0.38, [u, -u / 2, 0, 1.75, 32, 31]);
  return c;
}
for (const kind of BUILD) {
  const b = document.createElement("button");
  b.type = "button";
  b.id = `slot-${kind}`;
  b.setAttribute("aria-label", `Build with ${kind === "cobble" ? "cobblestone" : kind}`);
  b.setAttribute("aria-pressed", String(kind === picked));
  b.append(icon(kind));
  b.onclick = () => {
    picked = kind;
    for (const s of $("hotbar").children)
      s.setAttribute("aria-pressed", String(s === b));
  };
  $("hotbar").append(b);
}
var ray = new THREE3.Raycaster;
var pointer = new THREE3.Vector2;
var outline = new THREE3.LineSegments(new THREE3.EdgesGeometry(new THREE3.BoxGeometry(1.01, 1.01, 1.01)), new THREE3.LineBasicMaterial({ color: "#10163a" }));
outline.visible = false;
scene.add(outline);
function hit(e) {
  const r = canvas.getBoundingClientRect();
  pointer.set((e.clientX - r.left) / r.width * 2 - 1, 1 - (e.clientY - r.top) / r.height * 2);
  ray.setFromCamera(pointer, camera);
  const dir = ray.ray.direction.toArray();
  const from = ray.ray.at(Math.max(0, camera.userData.dist - 24), new THREE3.Vector3).toArray();
  const at = from.map(Math.round);
  const step = dir.map(Math.sign);
  const next = dir.map((d, i) => d ? (at[i] + step[i] * 0.5 - from[i]) / d : Infinity);
  for (let i = 0;i < 160; i++) {
    const axis = next[0] < next[1] ? next[0] < next[2] ? 0 : 2 : next[1] < next[2] ? 1 : 2;
    const before = [...at];
    at[axis] += step[axis];
    next[axis] += 1 / Math.abs(dir[axis]);
    if (solid.has(at.join()))
      return { at, next: before };
  }
  return null;
}
function build(e) {
  const h = hit(e);
  if (!h)
    return;
  const [x, y, z] = h.next;
  const crowded = players.some((p) => p.online && Math.abs(p.rig.root.position.x - x) < 0.8 && Math.abs(p.rig.root.position.z - z) < 0.8 && y - p.rig.root.position.y < 2 && y - p.rig.root.position.y > -0.5);
  const b = crowded ? null : put(picked, x, y, z);
  if (!b)
    return;
  if (!calm) {
    const mesh = new THREE3.Mesh(cube, tex.faces[picked].map((map) => new THREE3.MeshLambertMaterial({ map, transparent: picked === "glass" })));
    mesh.position.set(x, y, z);
    mesh.scale.setScalar(0.01);
    mesh.castShadow = picked !== "glass";
    popping.set(b, mesh);
    scene.add(mesh);
  }
  drawIsland();
  store();
}
var view = { yaw: 0.5, spin: 0, pitch: 0.4, busy: 0 };
var drag = null;
var hover = null;
canvas.addEventListener("pointerdown", (e) => {
  drag = { id: e.pointerId, x: e.clientX, y: e.clientY, px: e.clientX, moved: false };
});
canvas.addEventListener("pointermove", (e) => {
  hover = e.pointerType === "mouse" ? e : null;
  if (!drag || drag.id !== e.pointerId)
    return;
  if (!drag.moved && Math.hypot(e.clientX - drag.x, e.clientY - drag.y) > 6) {
    drag.moved = true;
    canvas.setPointerCapture(e.pointerId);
  }
  if (drag.moved) {
    view.spin = (drag.px - e.clientX) * 0.0065;
    view.yaw += view.spin;
    drag.px = e.clientX;
    view.busy = 3;
  }
});
canvas.addEventListener("pointerup", (e) => {
  if (drag && !drag.moved) {
    build(e);
    view.busy = 3;
  }
  drag = null;
});
canvas.addEventListener("pointercancel", () => drag = null);
canvas.addEventListener("pointerleave", () => hover = null);
var sharp = 2;
function layout() {
  const c = hero.getBoundingClientRect();
  const s = stage.getBoundingClientRect();
  const W = Math.round(c.width);
  const H = Math.round(c.height);
  renderer.setPixelRatio(Math.min(devicePixelRatio, W < 700 ? 1.75 : 2, sharp));
  renderer.setSize(W, H, false);
  const perBlock = Math.min(s.width / 21.5, s.height / 21);
  camera.aspect = W / H;
  camera.userData.dist = H / (perBlock * 2 * Math.tan(camera.fov * Math.PI / 360));
  camera.setViewOffset(W, H, W / 2 - (s.left - c.left + s.width / 2), H / 2 - (s.top - c.top + s.height / 2), W, H);
}
var resized = new ResizeObserver(layout);
resized.observe(hero);
resized.observe(stage);
var phase = DAY;
var painted = -1;
function paintSky() {
  if (Math.abs(phase - painted) < 0.0005)
    return;
  painted = phase;
  const s = skyAt(phase);
  hero.style.background = `linear-gradient(180deg, ${s.top} 0%, ${s.mid} 55%, ${s.bottom} 100%)`;
  sun.position.set(s.lightDir[0] * 60, s.lightDir[1] * 60, s.lightDir[2] * 60);
  sun.color.set(s.sun);
  sun.intensity = s.sunI;
  hemi.color.set(s.hemiSky);
  hemi.groundColor.set(s.hemiGround);
  hemi.intensity = s.hemiI;
  starMat.opacity = s.stars;
  lamp.intensity = s.stars * 26;
  cloudMat.color.set("#ffffff").multiplyScalar(1 - s.night * 0.72);
  cloudMat.emissiveIntensity = 0.5 * (1 - s.night);
}
function frame(dt, t) {
  const target = host ? DAY : NIGHT;
  const left = ((target - phase) % 1 + 1) % 1;
  if (left > 0.0005 && left < 0.9995)
    phase = calm ? target : (phase + Math.min(left, dt * (0.02 + left * 0.9))) % 1;
  paintSky();
  view.busy -= dt;
  if (!drag) {
    view.spin *= Math.exp(-dt * 4);
    view.yaw += view.spin;
    if (!calm && view.busy < 0)
      view.yaw += dt * 0.05;
  }
  const d = camera.userData.dist;
  camera.position.set(Math.sin(view.yaw) * Math.cos(view.pitch) * d, Math.sin(view.pitch) * d - 0.5, Math.cos(view.yaw) * Math.cos(view.pitch) * d);
  camera.lookAt(0, -0.5, 0);
  sky.rotation.y = view.yaw;
  camera.near = Math.max(1, d - 60);
  camera.far = d + 320;
  camera.updateProjectionMatrix();
  camera.updateMatrixWorld();
  if (!calm) {
    waterMap.offset.set(t * 0.05, t * 0.18);
    clouds.forEach((c, i) => c.position.x = c.userData.x + Math.sin(t * 0.05 + i * 2) * 2);
  }
  for (const p of players)
    movePlayer(p, dt, t);
  const h = players.find((p) => p.name === host);
  crown.visible = !!h;
  if (h) {
    head.copy(h.rig.root.position);
    head.y += 1.84 * h.scale;
    if (crownMove < 1) {
      crownMove = Math.min(1, crownMove + dt * 1.1);
      const e = crownMove * crownMove * (3 - 2 * crownMove);
      crown.position.lerpVectors(crownFrom, head, e);
      crown.position.y += Math.sin(e * Math.PI) * 2.6;
      crown.rotation.y = e * Math.PI * 4 + h.yaw;
    } else {
      crown.position.copy(head);
      crown.rotation.y = h.yaw;
    }
    crown.scale.setScalar(Math.max(h.scale, crownMove < 1 ? 1 : 0.001));
  }
  for (const [b, mesh] of popping) {
    b.age += dt;
    const k = Math.min(1, b.age / 0.22) - 1;
    mesh.scale.setScalar(Math.max(0.01, 1 + k * k * (3.2 * k + 2.2)));
    if (b.age > 0.24) {
      popping.delete(b);
      scene.remove(mesh);
      drawIsland();
    }
  }
  const over = hover && !drag?.moved ? hit(hover) : null;
  outline.visible = !!over;
  if (over)
    outline.position.fromArray(over.at);
  canvas.style.cursor = drag?.moved ? "grabbing" : over ? "pointer" : "grab";
  renderer.render(scene, camera);
  for (const p of players) {
    const show = p.scale > 0.6;
    p.tag.style.opacity = show ? "1" : "0";
    if (!show)
      continue;
    head.copy(p.rig.root.position);
    head.y += p.name === host ? 2.55 : 2.15;
    head.project(camera);
    p.tag.style.transform = `translate(${(head.x + 1) / 2 * hero.clientWidth}px, ${(1 - head.y) / 2 * hero.clientHeight}px) translate(-50%, -100%)`;
  }
}
var visible = true;
var last = 0;
var slow = 0;
function loop(now) {
  if (!visible || document.hidden) {
    last = 0;
    return;
  }
  const dt = last ? Math.min(0.05, (now - last) / 1000) : 0.016;
  slow = Math.max(0, slow + (dt > 0.045 ? 1 : -1));
  if (slow > 40 && sharp > 0.9) {
    sharp = Math.min(sharp, devicePixelRatio) * 0.7;
    slow = 0;
    layout();
  }
  last = now;
  frame(dt, now / 1000);
  requestAnimationFrame(loop);
}
var wake = () => {
  if (!last)
    requestAnimationFrame(loop);
};
new IntersectionObserver(([e]) => {
  visible = e.isIntersecting;
  if (visible)
    wake();
}).observe(hero);
document.addEventListener("visibilitychange", wake);
layout();
frame(0.016, 0);
hero.classList.add("live");
