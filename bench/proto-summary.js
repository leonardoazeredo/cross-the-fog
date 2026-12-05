// PROTOTYPE (throwaway): rule runs -> cost table. Reads stats.jsonl (the PROTO_STATS file of the rule runs) and bench/out/r_*.json.
"use strict";
const fs = require("fs");
const S = "/private/tmp/claude-501/-Users-leo-Lab-defog/5a9f0333-7eec-4e3f-9e5f-036a5f353136/scratchpad/proto-corridor";
const bm = new Map(JSON.parse(fs.readFileSync("bench/out/base2.json")).scenarios.map((s) => [s.scenario, s]));
const best = (s) => Math.max(0, ...((s && s.results) || []).map((r) => r.areaKm2));
const stats = fs.readFileSync(S + "/stats.jsonl", "utf8").trim().split("\n").map((l) => JSON.parse(l));
const rules = [...new Set(stats.map((s) => s.rule))];
const sum = (r, k) => r.reduce((a, x) => a + x[k], 0);
const pct = (a, b) => Math.round(100 * (1 - a / b));
const out = [], per = [];
for (const rule of rules) {
  const c = JSON.parse(fs.readFileSync("bench/out/r_" + rule.replace(/[+.]/g, "_") + ".json")).scenarios;
  const rows = stats.filter((s) => s.rule === rule);
  const loop = rows.filter((x) => !/p2p/.test(x.scenario)), p2p = rows.filter((x) => /p2p/.test(x.scenario));
  const ratios = [], worse = [], failed = [];
  for (const s of c) {
    const b = bm.get(s.scenario);
    if (!b || !b.results) continue;
    const r = best(s) / best(b);
    ratios.push(r);
    per.push({ rule, scenario: s.scenario, ratio: +r.toFixed(2), cards: (s.results || []).length });
    if (!s.results || !s.results.length) { failed.push(s.scenario); continue; }
    if (r < 0.95) worse.push(s.scenario.replace("neustadt-", "n-") + " " + r.toFixed(2));
  }
  ratios.sort((a, b) => a - b);
  out.push({
    rule,
    loopTiles: sum(loop, "all") + "->" + sum(loop, "kept") + " (-" + pct(sum(loop, "kept"), sum(loop, "all")) + "%)",
    p2pTiles: sum(p2p, "all") + "->" + sum(p2p, "kept") + " (-" + pct(sum(p2p, "kept"), sum(p2p, "all")) + "%)",
    MB: (sum(rows, "fileBytes") / 1e6).toFixed(1) + "->" + (sum(rows, "bytesKept") / 1e6).toFixed(1) + " (-" + pct(sum(rows, "bytesKept"), sum(rows, "fileBytes")) + "%)",
    reqs: sum(rows, "reqsAll") + "->" + sum(rows, "reqsKept"),
    secNextGIS: (sum(rows, "reqsAll") - sum(rows, "reqsKept")) * 5,
    secOverpassDe: (sum(rows, "reqsAll") - sum(rows, "reqsKept")) * 50,
    median: ratios[Math.floor(ratios.length / 2)].toFixed(2), min: ratios[0].toFixed(2),
    worse: worse.join(", ") || "-", failed: failed.join(",") || "-",
    fewerCards: c.filter((s) => bm.get(s.scenario) && bm.get(s.scenario).results && (s.results || []).length < bm.get(s.scenario).results.length).map((s) => s.scenario.replace("neustadt-", "n-") + " " + bm.get(s.scenario).results.length + "->" + (s.results || []).length).join(", ") || "-"
  });
}
console.table(out);
console.log(JSON.stringify(out));
const base = stats.filter((s) => s.rule === rules[0]);
console.log("per scenario (tiles, requests, MB):\n" + base.map((s) => [s.scenario, s.all, s.reqsAll, (s.fileBytes / 1e6).toFixed(1)].join(" ")).join("\n"));
fs.writeFileSync(S + "/per-scenario.json", JSON.stringify(per));
