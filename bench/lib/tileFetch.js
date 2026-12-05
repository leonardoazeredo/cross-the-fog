// Street source for the bench: the query is built from the rects of the run's ensureRects call, not
// from the tiles, so it matches the entries in bench/cache/overpass/ when a scenario makes the same
// call; the answer is then split per tile and each tile handed to onTile, as the app's sources do.
// PROTOTYPE shim: with PROTO_RULE set, tiles outside the rule are dropped before the index sees them.
"use strict";
const fs = require("fs");
const proto = require("./protoCorridor.js");

function installTileFetch(streets, scenario) {
  const ensureRects = streets.ensureRects.bind(streets);
  let rects = null, all = null, keep = null;
  const spec = process.env.PROTO_RULE;
  if (spec && scenario) {
    const orig = streets._uncovered.bind(streets);
    streets._uncovered = function (r, kind, withStale) {
      all = orig(r, kind, withStale);
      keep = keep || proto.make(spec, scenario, proto.ctx(scenario));
      const kept = all.filter(keep);
      proto.state.last = { all, kept };
      return kept;
    };
  }
  streets.ensureRects = (r, kind, opts) => { rects = r; return ensureRects(r, kind, opts); };
  streets.fetchStreets = async (tiles, kind, onTile) => {
    const q = global.StreetIndex.rectQuery(rects, kind);
    const res = await global.Overpass.post("data=" + encodeURIComponent(q));
    const answers = global.StreetIndex.splitAnswer(res, all || tiles);
    if (!all) {
      if (onTile) for (const t of tiles) onTile(t, answers.get(t.x + ":" + t.y));
      return answers;
    }
    const bytes = (ts) => ts.reduce((s, t) => s + JSON.stringify(answers.get(t.x + ":" + t.y)).length, 0);
    const bAll = bytes(all), bKept = bytes(tiles);
    const fileBytes = JSON.stringify(res).length; // the cached answer, as stored
    if (process.env.PROTO_STATS) fs.appendFileSync(process.env.PROTO_STATS, JSON.stringify({
      rule: spec, scenario: scenario.name, all: all.length, kept: tiles.length,
      reqsAll: proto.nBatches(all), reqsKept: proto.nBatches(tiles),
      fileBytes, bytesKept: Math.round(fileBytes * bKept / bAll)
    }) + "\n");
    const keptAns = new Map(tiles.map((t) => [t.x + ":" + t.y, answers.get(t.x + ":" + t.y)]));
    if (onTile) for (const t of tiles) onTile(t, keptAns.get(t.x + ":" + t.y));
    return keptAns;
  };
}

module.exports = { installTileFetch };
