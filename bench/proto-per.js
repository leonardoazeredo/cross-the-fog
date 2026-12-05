// PROTOTYPE (throwaway): per-scenario tiles, requests and area ratio for chosen rules.
"use strict";
const fs = require("fs");
const S = "/private/tmp/claude-501/-Users-leo-Lab-defog/5a9f0333-7eec-4e3f-9e5f-036a5f353136/scratchpad/proto-corridor";
const stats = fs.readFileSync(S + "/stats.jsonl", "utf8").trim().split("\n").map((l) => JSON.parse(l));
const per = JSON.parse(fs.readFileSync(S + "/per-scenario.json"));
for (const rule of ["disc0.40+ell1.0"]) {
  console.log("== " + rule);
  for (const s of stats.filter((x) => x.rule === rule)) {
    const p = per.find((x) => x.rule === rule && x.scenario === s.scenario);
    console.log([s.scenario, "tiles " + s.all + "->" + s.kept, "reqs " + s.reqsAll + "->" + s.reqsKept, "MB " + (s.fileBytes / 1e6).toFixed(1) + "->" + (s.bytesKept / 1e6).toFixed(1), "ratio " + (p && p.ratio), "cards " + (p && p.cards)].join(" | "));
  }
}
