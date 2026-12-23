// RouteTool.routeRecord: the route as the phone app's `sendRoute` message carries it; Leaflet stub, no network.
//   node bench/route-record.test.js
"use strict";
const assert = require("node:assert/strict");
require("./lib/host.js");
require("./lib/leaflet-stub.js"); // this test draws on a fake map or builds the route editor
require("../app/src/engine.ts");
require("../app/src/route.js");
const { RouteTool, L } = global;

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/;
const ISO = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z$/;
const pins = [L.latLng(51, 13.7), L.latLng(51, 13.71)];
const C = [[13.7, 51, 120.5], [13.705, 51.001, 121], [13.71, 51, 119]];
const stats = { km: 0.7, seconds: 520, ascent: 3.5, descent: 5 };

function fresh(opts) { return new RouteTool(global.fakeMap(), opts || {}); }

// a tool whose line can be grabbed and dropped through the handlers route.js puts on the map
function grabbable(opts) {
  const tool = fresh(opts);
  tool.map.latLngToLayerPoint = (ll) => ({ x: ll.lng, y: ll.lat });
  tool.map.dragging = { disable() {}, enable() {} };
  tool.grab = () => tool._grabLine(L.latLng(51.001, 13.705), null, null);
  tool.drop = () => global.document.fire("mouseup");
  return tool;
}
const tick = () => new Promise((r) => setImmediate(r));

// no route yet
{
  const tool = fresh();
  assert.equal(tool.routeRecord(), null, "nothing to send before a route exists");
}

// a handed-over route
{
  const tool = fresh();
  tool.setFixedRoute(pins, C, stats);
  const rec = tool.routeRecord();
  assert.match(rec.id, UUID);
  assert.match(rec.createdAt, ISO);
  assert.equal(rec.mode, "p2p", "start and end are apart");
  assert.equal("travelMode" in rec, false, "a route has no travel mode");
  assert.deepEqual(rec.waypoints, [{ lat: 51, lng: 13.7 }, { lat: 51, lng: 13.71 }]);
  assert.deepEqual(rec.coords, C);
  assert.deepEqual(rec.stats, { distanceM: 700, seconds: 520, ascentM: 3.5, descentM: 5 });
  assert.match(rec.gpx, new RegExp(`<keywords>crossfog-route:${rec.id}</keywords>`), "the GPX names the record's own id");
  assert.equal((rec.gpx.match(/<trkpt /g) || []).length, 3);
  assert.equal(rec.targetDistanceM, undefined, "a drawn or handed-over route has no target");
}

// the id follows the route: stable through edits, new after a clear or another route
{
  const tool = fresh();
  tool.setFixedRoute(pins, C, stats);
  const first = tool.routeRecord();
  assert.equal(tool.routeRecord().id, first.id, "asking twice gives one id");
  assert.equal(tool.routeRecord().createdAt, first.createdAt);

  tool._applyRoute([...C, [13.72, 51.001, 118]], { ...stats, km: 0.9 });
  const edited = tool.routeRecord();
  assert.equal(edited.id, first.id, "an edit keeps the id, so a re-send replaces the route the watch has");
  assert.equal(edited.stats.distanceM, 900);
  assert.notEqual(edited.gpx, first.gpx);

  const token = tool._reqId;
  tool.refineFixedRoute(token, C, stats);
  assert.equal(tool.routeRecord().id, first.id, "heights arriving late keep the id");

  tool.clear();
  assert.equal(tool.routeRecord(), null, "a cleared route has no record");
  tool.setFixedRoute(pins, C, stats);
  assert.notEqual(tool.routeRecord().id, first.id, "a new route after a clear is a new id");

  const second = tool.routeRecord().id;
  tool.setFixedRoute(pins, C, stats);
  assert.notEqual(tool.routeRecord().id, second, "adopting another route replaces the route, id included");
  const third = tool.routeRecord().id;
  tool.setWaypoints(pins);
  tool._applyRoute(C, stats);
  assert.notEqual(tool.routeRecord().id, third, "replacing every waypoint is a new route");
}

// reading never changes anything: the id exists from the moment the route does, and hasRoute / revision are cheap
{
  const tool = fresh();
  assert.equal(tool.hasRoute(), false);
  const r0 = tool.revision;
  tool.setFixedRoute(pins, C, stats);
  assert.match(tool.routeId, UUID, "the id is minted when the route is created, not when it is first asked for");
  const createdAt = tool.routeCreatedAt;
  assert.match(createdAt, ISO);
  assert.equal(tool.hasRoute(), true);
  const r1 = tool.revision;
  assert.ok(r1 > r0, "a new route is a new revision");
  tool.hasRoute(); tool.routeRecord(); tool.routeRecord();
  assert.equal(tool.revision, r1, "reads do not move the revision");
  assert.equal(tool.routeRecord().id, tool.routeId);
  assert.equal(tool.routeRecord().createdAt, createdAt);

  tool._applyRoute([...C, [13.72, 51.001, 118]], { ...stats, km: 0.9 });
  assert.ok(tool.revision > r1, "an edit of the line is a new revision");
  assert.equal(tool.routeId, tool.routeRecord().id);

  const r2 = tool.revision;
  tool.clear();
  assert.equal(tool.hasRoute(), false);
  assert.equal(tool.routeId, null);
  assert.ok(tool.revision > r2, "a clear is a new revision");

  // refining: no route to send until the heights settle
  const t = fresh();
  const token = t.setFixedRoute(pins, C, stats, { refining: true });
  assert.equal(t.hasRoute(), false);
  const rr = t.revision;
  t.settleFixedRoute(token);
  assert.equal(t.hasRoute(), true);
  assert.ok(t.revision > rr, "settling makes the route sendable: a new revision");
}

// a line drag moves the pins before the reply: the old stats are not the pins' route
{
  const tool = fresh();
  tool.map.latLngToLayerPoint = (ll) => ({ x: ll.lng, y: ll.lat });
  tool.map.dragging = { disable() {}, enable() {} };
  tool.setFixedRoute(pins, C, stats);
  const before = tool.revision;
  assert.equal(tool.hasRoute(), true);
  tool._grabLine(L.latLng(51.001, 13.705), null, null);
  assert.equal(tool.stats, null, "grabbing the line clears the stats of the old pins");
  assert.equal(tool.hasRoute(), false);
  assert.equal(tool.routeRecord(), null);
  assert.ok(tool.revision > before);
  tool.clear(); // ends the grab, whose listener would outlive this case on the shared document
  global.document.fire("mouseup");
}

// no crypto: the route still draws, it just cannot be sent
{
  const crypto = Object.getOwnPropertyDescriptor(globalThis, "crypto");
  Object.defineProperty(globalThis, "crypto", { value: undefined, configurable: true });
  const realError = console.error;
  const logged = [];
  console.error = (...a) => logged.push(a.join(" "));
  try {
    const tool = fresh();
    assert.doesNotThrow(() => tool.setFixedRoute(pins, C, stats));
    assert.equal(tool.routeCoords.length, 3, "the line is drawn");
    assert.equal(tool.hasRoute(), false, "no id, nothing to send");
    assert.equal(tool.routeRecord(), null);
    assert.ok(logged.some((l) => /Error/.test(l)), "the error class is logged");
  } finally {
    console.error = realError;
    if (crypto) Object.defineProperty(globalThis, "crypto", crypto); else delete globalThis.crypto;
  }
}

// a loop
{
  const tool = fresh();
  tool.setFixedRoute([pins[0], L.latLng(51.002, 13.7), L.latLng(51.00002, 13.70001)], C, stats);
  assert.equal(tool.routeRecord().mode, "loop", "it ends where it began");
}

// stats the page does not know are null, never undefined or absent
{
  const tool = fresh();
  tool.setFixedRoute(pins, C.map((c) => [c[0], c[1]]), { km: 0.7, seconds: null, ascent: null, descent: null });
  const rec = tool.routeRecord();
  assert.deepEqual(rec.stats, { distanceM: 700, seconds: null, ascentM: null, descentM: null });
  assert.deepEqual(rec.coords[0], [13.7, 51], "a 2D point stays 2D");

  const odd = fresh();
  odd.setFixedRoute(pins, [[13.7, 51, null], [13.71, 51, 100]], { km: 0.7 });
  const r2 = odd.routeRecord();
  assert.deepEqual(r2.coords, [[13.7, 51], [13.71, 51, 100]], "a missing height never travels as null");
  assert.deepEqual(r2.stats, { distanceM: 700, seconds: null, ascentM: null, descentM: null });
}

// longitudes past the antimeridian wrap into [-180, 180]
{
  const tool = fresh();
  tool.setFixedRoute([L.latLng(10, 190), L.latLng(10, 191)], [[190, 10], [191, 10]], { km: 100, seconds: 1, ascent: 0, descent: 0 });
  const rec = tool.routeRecord();
  assert.deepEqual(rec.waypoints.map((w) => w.lng), [-170, -169]);
  assert.deepEqual(rec.coords.map((c) => c[0]), [-170, -169]);
}

// heights still on the way: no record to send until they land, are given up on, or the route is cleared
(async () => {
  const flat = { km: 0.7, seconds: 520, ascent: null, descent: null };
  let changes = 0;
  const tool = fresh({ onChange: () => { changes++; } });
  const token = tool.setFixedRoute(pins, C, flat, { refining: true });
  assert.equal(tool.routeRecord(), null, "the flat route is not sent while its heights are pending");
  assert.equal(tool.refineFixedRoute(token, C, stats), true);
  assert.ok(tool.routeRecord(), "refined route can be sent");
  assert.equal(tool.routeRecord().stats.ascentM, 3.5);

  const t2 = fresh({ onChange: () => { changes++; } });
  const tok2 = t2.setFixedRoute(pins, C, flat, { refining: true });
  const before = changes;
  assert.equal(t2.settleFixedRoute(tok2), true, "heights never came: settle with the flat route");
  assert.ok(t2.routeRecord(), "settled route can be sent");
  assert.ok(changes > before, "settling tells the send control");
  assert.equal(t2.settleFixedRoute(tok2 + 1), false, "a stale token settles nothing");

  const t3 = fresh();
  const tok3 = t3.setFixedRoute(pins, C, flat, { refining: true });
  t3.clear();
  assert.equal(t3.settleFixedRoute(tok3), false);
  assert.equal(t3.routeRecord(), null, "cleared");
  const t5 = fresh({ onChange: () => { throw new Error("boom"); } });
  assert.throws(() => t5.setFixedRoute(pins, C, flat, { refining: true }));
  assert.ok(t5.routeRecord(), "a failed hand-over leaves no pending block behind");
  const t4 = fresh();
  t4.setFixedRoute(pins, C, flat); // no heights expected: sendable at once
  assert.ok(t4.routeRecord());

  // late heights after the route was released for Send change nothing: coords, stats, record and revision stay
  const late = { km: 9, seconds: 1, ascent: 9, descent: 9 };
  const lateC = [[13.7, 51, 1], [13.71, 51, 2]];
  const t6 = fresh();
  const tok6 = t6.setFixedRoute(pins, C, flat, { refining: true });
  assert.equal(t6.settleFixedRoute(tok6), true);
  const rec6 = JSON.stringify(t6.routeRecord()), rev6 = t6.revision, stats6 = JSON.stringify(t6.stats), coords6 = JSON.stringify(t6.routeCoords);
  assert.equal(t6.refineFixedRoute(tok6, lateC, late), false, "refine after settle is refused");
  assert.equal(JSON.stringify(t6.routeRecord()), rec6, "the record Send holds (id and createdAt included) is unchanged");
  assert.equal(t6.revision, rev6, "the send control is not told of a change");
  assert.equal(JSON.stringify(t6.stats), stats6);
  assert.equal(JSON.stringify(t6.routeCoords), coords6);
  assert.equal(t6.settleFixedRoute(tok6), true, "settle twice is harmless");
  assert.equal(t6.revision, rev6, "and the second settle tells nothing either");
  assert.equal(JSON.stringify(t6.routeRecord()), rec6);

  // one refine settles the route too: a second one is refused, and main.js's settle after a refine is harmless
  const t7 = fresh();
  const tok7 = t7.setFixedRoute(pins, C, flat, { refining: true });
  assert.equal(t7.refineFixedRoute(tok7, C, stats), true, "refine before settle still works");
  const rec7 = JSON.stringify(t7.routeRecord()), rev7 = t7.revision;
  assert.equal(t7.refineFixedRoute(tok7, lateC, late), false, "a second refine is refused: the first one settled it");
  assert.equal(t7.settleFixedRoute(tok7), true);
  assert.equal(JSON.stringify(t7.routeRecord()), rec7);
  assert.equal(t7.revision, rev7);

  // a new hand-over after a settled one is refinable on its own token
  const t8 = fresh();
  const tok8 = t8.setFixedRoute(pins, C, flat, { refining: true });
  t8.settleFixedRoute(tok8);
  const tok8b = t8.setFixedRoute(pins, C, flat, { refining: true });
  assert.notEqual(tok8b, tok8);
  assert.equal(t8.refineFixedRoute(tok8b, C, stats), true, "the new hand-over is refinable though the old token was settled");
})().then(async () => {
  // no record while the line is only a guess: routing in flight, or failed
  const tool = fresh();
  let release;
  tool.routeWaypoints = () => new Promise((r) => { release = r; });
  tool.add(pins[0]);
  tool.add(pins[1]);
  assert.equal(tool.routeRecord(), null, "while routing, the old geometry is not the route");
  release({ coords: C, stats });
  await new Promise((r) => setImmediate(r));
  assert.ok(tool.routeRecord(), "once routed there is a record");

  tool.routeWaypoints = async () => ({ error: true, why: { reason: "no-path" } });
  tool.add(L.latLng(51.01, 13.72));
  await new Promise((r) => setImmediate(r));
  assert.equal(tool.routeRecord(), null, "a straight-line fallback is not a route to send");

  // an edit while heights are pending: its own reply releases Send, and the heights for the replaced route are ignored
  const flatStats = { km: 0.7, seconds: 520, ascent: null, descent: null };
  const edited = fresh({ routeWaypoints: async () => ({ coords: C, stats }) });
  const oldToken = edited.setFixedRoute(pins, C, flatStats, { refining: true });
  assert.equal(edited.routeRecord(), null, "heights pending: nothing to send");
  edited.reverse();
  assert.equal(edited.routeRecord(), null, "routing the edit: nothing to send");
  await new Promise((r) => setImmediate(r));
  assert.ok(edited.routeRecord(), "the edit's reply releases Send without the old heights");
  assert.equal(edited.refineFixedRoute(oldToken, C, { km: 9, seconds: 1, ascent: 1, descent: 1 }), false, "late heights for the replaced route are ignored");
  assert.equal(edited.routeRecord().stats.distanceM, 700, "the edited route keeps its own stats");

  // the heights wait has a deadline: one that never ends gives the fallback, so the route can settle
  const { Elevation } = global;
  const timed = fresh();
  const timedToken = timed.setFixedRoute(pins, C, flatStats, { refining: true });
  const heights = await Elevation.within(new Promise(() => {}), 10, []);
  assert.deepEqual(heights, [], "a wait that runs out gives the fallback");
  timed.settleFixedRoute(timedToken);
  assert.ok(timed.routeRecord(), "the settle releases Send");
  const lateHeights = new Promise((r) => setTimeout(() => r([120, 121, 119]), 20));
  assert.deepEqual(await Elevation.within(lateHeights, 1000, []), [120, 121, 119], "heights in time are returned");
  assert.deepEqual(await Elevation.within(new Promise((r) => setTimeout(() => r([1, 2, 3]), 20)), 5, []), [], "heights after the deadline are not");

  // adoptRoute lives in main.js, which Node cannot load, so read its source: a heights request that never answers would hold Send forever
  const fs = require("node:fs");
  const mainJs = fs.readFileSync(require("node:path").join(__dirname, "..", "app", "src", "main.js"), "utf8");
  const start = mainJs.indexOf("async function adoptRoute");
  const end = mainJs.indexOf("function setSeg");
  assert.ok(start >= 0 && end > start, "the adoptRoute slice is found");
  const body = mainJs.slice(start, end);
  assert.match(body, /Elevation\.within\(elevation\.elevationAt\(coords\), HEIGHTS_WAIT_MS, \[\]\)/, "the heights wait is bounded");
  assert.match(body, /finally \{[\s\S]*route\.settleFixedRoute\(token\)/, "the route settles in the finally");

  // a grab while a routing answer is pending: the answer is for the pins before the grab
  {
    const answers = [], stales = [];
    const tool = grabbable({ routeWaypoints: (p, onProgress, stale) => { stales.push(stale); return new Promise((r) => answers.push(r)); } });
    tool.setFixedRoute(pins, C, stats);
    tool.reverse(); // asks for a route, which stays pending
    tool.grab();
    const replaced = stales[0]();
    answers[0]({ coords: C, stats });
    await tick();
    assert.equal(tool.hasRoute(), false, "an answer landing mid-drag is not the route");
    assert.equal(tool.routeRecord(), null);
    assert.equal(replaced, true, "the grab tells the pending request to stop");
    tool.drop();
    answers[1]({ coords: C, stats });
    await tick();
    assert.ok(tool.routeRecord(), "the drop's own answer is");
  }

  // a grab while a suggestion's heights are pending; main.js refines, then settles whatever refine said
  {
    const tool = grabbable({ routeWaypoints: async () => ({ coords: C, stats }) });
    const token = tool.setFixedRoute(pins, C, flatStats, { refining: true });
    tool.grab();
    assert.equal(tool.refineFixedRoute(token, C, stats), false, "heights landing mid-drag are refused");
    assert.equal(tool.settleFixedRoute(token), false);
    assert.equal(tool.hasRoute(), false);
    assert.equal(tool.routeRecord(), null);
    tool.drop();
    await tick();
    assert.ok(tool.routeRecord(), "the drop's own answer is a route");
  }

  // the same when the heights never come and only the settle arrives
  {
    let emits = 0;
    const tool = grabbable({ onChange: () => { emits++; }, routeWaypoints: async () => ({ coords: C, stats }) });
    const token = tool.setFixedRoute(pins, C, flatStats, { refining: true });
    tool.grab();
    const before = emits;
    assert.equal(tool.settleFixedRoute(token), false, "a settle landing mid-drag settles nothing");
    assert.equal(emits, before, "and reports no stats for the dragged pins");
    assert.equal(tool.hasRoute(), false);
    assert.equal(tool.routeRecord(), null);
    tool.drop();
    await tick();
    assert.ok(tool.routeRecord());
  }

  console.log("route-record.test.js ok");
});
