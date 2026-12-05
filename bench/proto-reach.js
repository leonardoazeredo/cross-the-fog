// PROTOTYPE (throwaway): per scenario, how many requested tiles the returned suggestions pass through,
// and how far they reach relative to the budget. Prints counts and ratios only, never places.
"use strict";
process.env.PROTO_RULE = "none";
const path = require("path");
const { loadSync, FogParser } = require("./lib/load.js");
const { makeGain } = require("./lib/gain.js");
const { runSuggest } = require("./lib/headless.js");
const proto = require("./lib/protoCorridor.js");
const scenarios = require("./scenarios.js");
const D = 0.025;

(async () => {
  const { fogMap } = loadSync(path.join(__dirname, "..", "Sync"));
  const gain = makeGain(fogMap, FogParser);
  const rows = [];
  for (const sc of scenarios) {
    proto.state.last = null;
    const out = await runSuggest(fogMap, gain, sc);
    if (!out.results.length || !proto.state.last) { rows.push({ scenario: sc.name, note: "no run" }); continue; }
    const c = proto.ctx(sc);
    const all = proto.state.last.all;
    const used = new Set(), usedPer = out.results.map(() => new Set());
    let maxD = 0, maxEll = 0, maxLat = 0;
    out.results.forEach((r, ri) => {
      const cs = r.coords;
      for (let i = 0; i < cs.length; i++) {
        const seg = i ? cs[i - 1] : cs[i], p = cs[i];
        const dM = Math.hypot((p[0] - seg[0]) * c.k.kx, (p[1] - seg[1]) * c.k.ky);
        const n = Math.max(1, Math.ceil(dM / 100));
        for (let j = 1; j <= n; j++) {
          const q = [seg[0] + (p[0] - seg[0]) * j / n, seg[1] + (p[1] - seg[1]) * j / n];
          const key = Math.floor(q[0] / D) + ":" + Math.floor(q[1] / D);
          used.add(key); usedPer[ri].add(key);
          const dA = Math.hypot((q[0] - c.A[0]) * c.k.kx, (q[1] - c.A[1]) * c.k.ky);
          if (sc.mode === "loop") maxD = Math.max(maxD, dA);
          else {
            const dB = Math.hypot((q[0] - c.B[0]) * c.k.kx, (q[1] - c.B[1]) * c.k.ky);
            maxEll = Math.max(maxEll, dA + dB);
            // sideways reach: distance from the straight line, scaled by pad
            const ax = c.A[0] * c.k.kx, ay = c.A[1] * c.k.ky, bx = c.B[0] * c.k.kx, by = c.B[1] * c.k.ky;
            const px = q[0] * c.k.kx, py = q[1] * c.k.ky, dx = bx - ax, dy = by - ay;
            const u = Math.max(0, Math.min(1, ((px - ax) * dx + (py - ay) * dy) / (dx * dx + dy * dy)));
            maxLat = Math.max(maxLat, Math.hypot(px - ax - u * dx, py - ay - u * dy));
          }
        }
      }
    });
    const reqKeys = new Set(all.map((t) => t.x + ":" + t.y));
    const usedReq = [...used].filter((k) => reqKeys.has(k)).length;
    const row = {
      scenario: sc.name, mode: sc.mode, budgetKm: sc.mode === "loop" ? sc.distM / 1000 : +(c.reach / 1000).toFixed(1),
      requested: all.length, used: usedReq, unusedPct: Math.round(100 * (1 - usedReq / all.length)),
      usedPerCard: usedPer.map((s) => s.size).join("/"),
      outsideReq: [...used].filter((k) => !reqKeys.has(k)).length
    };
    if (sc.mode === "loop") row.maxReach_over_L = +(maxD / sc.distM).toFixed(2);
    else { row.maxEll_over_reach = +(maxEll / c.reach).toFixed(2); row.maxLateral_over_pad = +(maxLat / c.pad).toFixed(2); }
    rows.push(row);
  }
  console.table(rows);
  console.log(JSON.stringify(rows));
})();
