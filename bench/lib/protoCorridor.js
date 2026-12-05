// PROTOTYPE (throwaway): which tiles a run may keep, by rule. The cached request stays the whole
// rect (so the bench cache hits); tiles a rule drops never reach the index.
"use strict";
const TILE_DEG = 0.025;

const mpd = (lat) => ({ kx: 111320 * Math.cos(lat * Math.PI / 180), ky: 110540 });
const tb = (t) => ({ s: t.y * TILE_DEG, n: (t.y + 1) * TILE_DEG, w: t.x * TILE_DEG, e: (t.x + 1) * TILE_DEG });

// sample points of a tile (corners, edges, interior) so a distance rule can ask "does the tile touch it"
function samples(t, n = 6) {
  const b = tb(t), out = [];
  for (let i = 0; i <= n; i++) for (let j = 0; j <= n; j++) out.push([b.w + (b.e - b.w) * i / n, b.s + (b.n - b.s) * j / n]);
  return out;
}
const dist = (p, q, k) => Math.hypot((p[0] - q[0]) * k.kx, (p[1] - q[1]) * k.ky);
// distance from p to segment a-b in metres
function segDist(p, a, b, k) {
  const ax = a[0] * k.kx, ay = a[1] * k.ky, bx = b[0] * k.kx, by = b[1] * k.ky, px = p[0] * k.kx, py = p[1] * k.ky;
  const dx = bx - ax, dy = by - ay, l2 = dx * dx + dy * dy;
  const u = l2 ? Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / l2)) : 0;
  return Math.hypot(px - (ax + u * dx), py - (ay + u * dy));
}
const near = (t, f) => samples(t).some(f);

function ctx(sc) {
  const A = [sc.a[1], sc.a[0]], k = mpd(sc.a[0]);
  if (sc.mode === "loop") return { A, k, L: sc.distM };
  const B = [sc.b[1], sc.b[0]], km = mpd((sc.a[0] + sc.b[0]) / 2);
  const straight = dist(A, B, km);
  const reach = Math.max(sc.targetM || 0, straight * 1.5) * (1 + sc.buffer);
  const pad = Math.min(4000, Math.sqrt(Math.max(0, reach * reach - straight * straight)) / 2 + 300);
  return { A, B, k: km, straight, reach, pad };
}

// Rule specs, joined with "+" (all must keep the tile):
//   none
//   disc<k>  loop: within k * L of the start
//   ell<k>   p2p: dA + dB <= k * reach (ellipse; k = 1 is the hard limit of the detour budget)
//   stad<k>  p2p: within k * pad of the straight line A-B
//   ring<k>  loop: discs of k * 0.16 L round 8 circle-loop centres (0.16 L = L / 2 pi) plus the start
// Each adds 400 m of slack for the cache-grid snap, as the app's own rects do.
function make(spec, sc, c) {
  const fs = spec.split("+").map((part) => {
    if (part === "none") return () => true;
    const m = /^([a-z]+)([0-9.]*)$/.exec(part);
    const k = parseFloat(m[2]);
    const loop = sc.mode === "loop";
    if (m[1] === "disc") return loop ? (t) => near(t, (p) => dist(p, c.A, c.k) <= k * c.L + 400) : () => true;
    if (m[1] === "ell") return !loop ? (t) => near(t, (p) => dist(p, c.A, c.k) + dist(p, c.B, c.k) <= k * c.reach + 400) : () => true;
    if (m[1] === "stad") return !loop ? (t) => near(t, (p) => segDist(p, c.A, c.B, c.k) <= k * c.pad + 400) : () => true;
    if (m[1] === "ring") {
      if (!loop) return () => true;
      const r = 0.16 * c.L, cs = [c.A];
      for (let i = 0; i < 8; i++) { const a = i * Math.PI / 4; cs.push([c.A[0] + Math.sin(a) * r / c.k.kx, c.A[1] + Math.cos(a) * r / c.k.ky]); }
      return (t) => near(t, (p) => cs.some((q) => dist(p, q, c.k) <= k * r + 400));
    }
    throw new Error("unknown rule " + part);
  });
  return (t) => fs.every((f) => f(t));
}

// the app's batching (streets.js batches()): requests the tiles would take
function nBatches(tiles) {
  const left = tiles.slice(); let n = 0;
  const block = (t) => Math.floor(t.x / 2) + ":" + Math.floor(t.y / 2);
  while (left.length) {
    const b = block(left[0]);
    const mates = left.filter((t) => block(t) === b).slice(0, 4);
    const batch = mates.concat(left.filter((t) => block(t) !== b).slice(0, 4 - mates.length));
    for (const t of batch) left.splice(left.indexOf(t), 1);
    n++;
  }
  return n;
}

const state = { last: null };
module.exports = { make, ctx, nBatches, state };
