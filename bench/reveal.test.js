// Reveal: cells revealed by a track under the versioned rules; synthetic tracks, no Sync/.
//   node bench/reveal.test.js
"use strict";
const assert = require("node:assert/strict");
require("./lib/host.js");
require("../app/src/engine.ts");
const { lngLatToCell, cellToLngLat, WORLD_CELLS } = global.FogParser;
const { Reveal } = global;

const R = 6378137; // the sphere the grid is drawn on
const RAD = Math.PI / 180;
const M_PER_DEG = R * RAD;
const H = Reveal.RULES.halfWidthM;
const cellOf = (lon, lat) => { const c = lngLatToCell(lon, lat); return [Math.floor(c.cx), Math.floor(c.cy)]; };
const key = (c) => c[0] + "," + c[1];
const toSet = (arr) => { const s = new Set(); for (let i = 0; i < arr.length; i += 2) s.add(arr[i] + "," + arr[i + 1]); return s; };
const lonShift = (lat, m) => m / (M_PER_DEG * Math.cos(lat * RAD));
const latShift = (m) => m / M_PER_DEG;
const track = (pts, dtMs = 5000, accuracy) => pts.map(([lon, lat], i) => ({ t: 1e12 + i * dtMs, lat, lon, accuracy }));

// independent oracle: every cell in a box whose centre is within h metres of the segment, flat frame at lat0
function oracle(a, b, lat0, h, pad) {
  const kx = M_PER_DEG * Math.cos(lat0 * RAD), ky = M_PER_DEG;
  const A = [a[0] * kx, a[1] * ky], B = [b[0] * kx, b[1] * ky];
  const ca = cellOf(...a), cb = cellOf(...b);
  const out = new Set();
  for (let cx = Math.min(ca[0], cb[0]) - pad; cx <= Math.max(ca[0], cb[0]) + pad; cx++) {
    for (let cy = Math.min(ca[1], cb[1]) - pad; cy <= Math.max(ca[1], cb[1]) + pad; cy++) {
      const c = cellToLngLat(cx + 0.5, cy + 0.5);
      const P = [c.lng * kx, c.lat * ky];
      const dx = B[0] - A[0], dy = B[1] - A[1], len2 = dx * dx + dy * dy;
      const u = len2 === 0 ? 0 : Math.max(0, Math.min(1, ((P[0] - A[0]) * dx + (P[1] - A[1]) * dy) / len2));
      if (Math.hypot(P[0] - A[0] - u * dx, P[1] - A[1] - u * dy) <= h) out.add(cx + "," + cy);
    }
  }
  return out;
}

// RULES
{
  assert.deepEqual({ ...Reveal.RULES }, { version: 1, maxAccuracyM: 50, maxGapS: 60, maxGapM: 150, halfWidthM: 12 });
  assert.ok(Object.isFrozen(Reveal.RULES));
}

// a straight 100 m east-west line at 48.0 N, a point every 5 s
{
  const lat = 48, lon0 = 11;
  const pts = [];
  for (let i = 0; i <= 20; i++) pts.push([lon0 + lonShift(lat, i * 5), lat]);
  const got = toSet(Reveal.reveal(track(pts), Reveal.RULES));
  const want = oracle(pts[0], pts[20], lat, H, 8);
  // the swath is 24 m wide and about 124 m long; a 6.4 m cell at 48 N puts 3 or 4 centres across and 19 or 20 along
  assert.ok(want.size >= 57 && want.size <= 80);
  assert.deepEqual([...got].sort(), [...want].sort());
  // one cell on the line, in the middle: its centre is at most half a cell (3.2 m) off the line
  assert.ok(got.has(key(cellOf(lon0 + lonShift(lat, 50), lat))));
  // the cell 20 m north of the line: its centre is 16.8-23.2 m away
  assert.ok(!got.has(key(cellOf(lon0 + lonShift(lat, 50), lat + latShift(20)))));
  assert.ok(!got.has(key(cellOf(lon0 + lonShift(lat, 50), lat - latShift(20)))));
  // 30 m past the east end: nothing
  assert.ok(!got.has(key(cellOf(lon0 + lonShift(lat, 130), lat))));
  // the cell holding the point 9 m north of the line has its centre 6.6 m off the line, inside 12 m, so the swath is wider than one cell row
  assert.ok(got.has(key(cellOf(lon0 + lonShift(lat, 50), lat + latShift(9)))));
}

// point order inside a segment does not change the answer
{
  const lat = 48, lon0 = 11;
  const a = [lon0, lat], b = [lon0 + lonShift(lat, 100), lat + latShift(40)];
  assert.deepEqual(Reveal.reveal(track([a, b])), Reveal.reveal(track([b, a])));
}

// a gap reveals nothing between ends further apart than 2 * halfWidthM; both ends still reveal
for (const [name, dtMs, metres] of [["120 s", 120000, 100], ["60.001 s", 60001, 100], ["151 m", 5000, 151]]) {
  const lat = 48, lon0 = 11;
  const far = lon0 + lonShift(lat, metres);
  const got = toSet(Reveal.reveal(track([[lon0, lat], [far, lat]], dtMs)));
  assert.ok(got.has(key(cellOf(lon0, lat))), name + " start");
  assert.ok(got.has(key(cellOf(far, lat))), name + " end");
  assert.ok(!got.has(key(cellOf((lon0 + far) / 2, lat))), name + " midpoint");
}

// closer than 2 * halfWidthM the two discs of a gap meet, so the midpoint of a short gap is revealed
{
  const lat = 48, lon0 = 11;
  const near = [[lon0, lat], [lon0 + lonShift(lat, 5), lat]];
  assert.ok(toSet(Reveal.reveal(track(near, 120000))).has(key(cellOf(lon0 + lonShift(lat, 2.5), lat))));
}

// maxGapS and maxGapM themselves join: 60 s apart, and 150 m apart (the flat frame gives just under 150 m here, so the limit itself is tested)
{
  const lat = 48, lon0 = 11;
  const a = [lon0, lat], b = [lon0 + lonShift(lat, 100), lat];
  assert.ok(toSet(Reveal.reveal(track([a, b], 60000))).has(key(cellOf(lon0 + lonShift(lat, 50), lat))), "60 s");
  const c = [lon0 + lonShift(lat, 150), lat];
  assert.ok(toSet(Reveal.reveal(track([a, c], 5000))).has(key(cellOf((a[0] + c[0]) / 2, lat))), "150 m");
}

// a gap in the middle of a longer track splits it into two runs
{
  const lat = 48, lon0 = 11;
  const p = [0, 50, 100, 400, 450, 500].map((m) => [lon0 + lonShift(lat, m), lat]);
  const t = track(p).map((q, i) => ({ ...q, t: 1e12 + i * 5000 + (i >= 3 ? 300000 : 0) }));
  const got = toSet(Reveal.reveal(t));
  assert.ok(got.has(key(cellOf(lon0 + lonShift(lat, 75), lat))));
  assert.ok(got.has(key(cellOf(lon0 + lonShift(lat, 425), lat))));
  assert.ok(!got.has(key(cellOf(lon0 + lonShift(lat, 250), lat))));
}

// a point with accuracy over the limit is dropped and does not join its neighbours
{
  const lat = 48, lon0 = 11;
  const p = [0, 40, 80].map((m) => [lon0 + lonShift(lat, m), lat]);
  // the outer points are 80 m apart in 10 s, so they join; the dropped point sits 60 m off that line to tell the cases apart
  const off = [lon0 + lonShift(lat, 40), lat + latShift(60)];
  const t2 = track([p[0], off, p[2]]);
  t2[1].accuracy = 80.5;
  const got2 = toSet(Reveal.reveal(t2));
  assert.ok(!got2.has(key(cellOf(...off))));
  assert.ok(!got2.has(key(cellOf(off[0], lat + latShift(30)))));
  assert.ok(got2.has(key(cellOf(lon0 + lonShift(lat, 40), lat))));
  assert.deepEqual([...got2].sort(), [...toSet(Reveal.reveal(track([p[0], p[2]], 10000)))].sort());
  // accuracy at the limit and a missing accuracy keep the point
  const kept = track([p[0], off, p[2]]);
  kept[1].accuracy = 50;
  assert.ok(toSet(Reveal.reveal(kept)).has(key(cellOf(...off))));
  kept[1].accuracy = undefined;
  assert.ok(toSet(Reveal.reveal(kept)).has(key(cellOf(...off))));
  // the kept neighbours are 80 s apart, longer than maxGapS, so they do not join and the dropped point does not bridge them
  const wide = track([p[0], off, p[2]], 40000);
  wide[1].accuracy = 80;
  assert.ok(!toSet(Reveal.reveal(wide)).has(key(cellOf(lon0 + lonShift(lat, 40), lat))), "80 s between the kept points is a gap");
}

// a single kept point reveals a disc
{
  const lat = 48, lon0 = 11;
  const got = toSet(Reveal.reveal(track([[lon0, lat]])));
  const want = oracle([lon0, lat], [lon0, lat], lat, H, 6);
  assert.deepEqual([...got].sort(), [...want].sort());
  assert.ok(got.has(key(cellOf(lon0, lat))));
  assert.ok(!got.has(key(cellOf(lon0 + lonShift(lat, 20), lat))));
  assert.ok(!got.has(key(cellOf(lon0, lat + latShift(20)))));
}

// an isolated point between two gaps still reveals
{
  const lat = 48, lon0 = 11;
  const t = track([[lon0, lat], [lon0 + lonShift(lat, 300), lat], [lon0 + lonShift(lat, 600), lat]]);
  const got = toSet(Reveal.reveal(t));
  assert.ok(got.has(key(cellOf(lon0 + lonShift(lat, 300), lat))));
}

// other hemispheres: cells match lngLatToCell of the points
for (const [lon, lat] of [[151.2, -33.9], [-74.0, 40.7], [-151.2, -33.9], [0.0001, 0.0001]]) {
  const pts = [];
  for (let i = 0; i <= 10; i++) pts.push([lon + lonShift(lat, i * 10), lat + latShift(i * 3)]);
  const got = toSet(Reveal.reveal(track(pts)));
  for (const p of pts) assert.ok(got.has(key(cellOf(...p))), `${lon},${lat}`);
  const want = new Set();
  for (let i = 0; i < pts.length - 1; i++) for (const k of oracle(pts[i], pts[i + 1], (pts[i][1] + pts[i + 1][1]) / 2, H, 8)) want.add(k);
  assert.deepEqual([...got].sort(), [...want].sort(), `${lon},${lat}`);
}

// crossing the antimeridian is a gap; the ends still reveal, and only their discs
{
  const got = toSet(Reveal.reveal(track([[179.9999, 0], [-179.9999, 0]])));
  assert.ok(got.has(key(cellOf(179.9999, 0))));
  assert.ok(got.has(key(cellOf(-179.9999, 0))));
  assert.ok(got.size < 2000);
}

// a disc at the antimeridian wraps around the world edge
{
  const seam = toSet(Reveal.reveal(track([[179.99995, 0]])));
  const row = cellOf(179.99995, 0)[1];
  // the cell west of the seam holds the point; cell 0 lies 10.3 m east of it across the seam, inside 12 m
  assert.ok(seam.has(WORLD_CELLS - 1 + "," + row));
  assert.ok(seam.has("0," + row));
  assert.ok(!seam.has("1," + row), "cell 1 is 19.9 m away");
  for (const k of seam) { const [x, y] = k.split(",").map(Number); assert.ok(x >= 0 && x < WORLD_CELLS && y >= 0 && y < WORLD_CELLS); }
}

// the antimeridian gap holds on its own, not only through the distance limit
{
  const loose = { ...Reveal.RULES, maxGapM: 1000 }; // far above the 22 m between the two points
  assert.ok(toSet(Reveal.reveal(track([[179.9999, 0], [-179.9999, 0]]), loose)).size < 2000);
  // 2 degrees apart across the seam but 358 apart in longitude: two discs, not a band round the world
  assert.ok(toSet(Reveal.reveal(track([[179, 10], [-179, 10]], 1000))).size < 2000);
}

// the poles: latitudes clamp, nothing throws, cells stay inside the grid
{
  for (const lat of [89, -89, 90, -90, 85.0511]) {
    const out = Reveal.reveal(track([[10, lat], [10.0001, lat]]));
    assert.ok(out.length > 0, String(lat));
    for (let i = 0; i < out.length; i += 2) {
      assert.ok(out[i] >= 0 && out[i] < WORLD_CELLS && out[i + 1] >= 0 && out[i + 1] < WORLD_CELLS, String(lat));
    }
  }
  // 89 reveals the same cells as 85.0511, the clamp
  assert.deepEqual(Reveal.reveal(track([[10, 89]])), Reveal.reveal(track([[10, 85.0511]])));
}

// a point that cannot be real is left out and counted, not clamped, wrapped or taken as a perfect fix, and the rest of the walk reveals
{
  const fixed = /^[^\d]*$/; // the message names no number from the track
  const throwsFixed = (fn, label) => assert.throws(fn, (e) => (e instanceof RangeError || e instanceof TypeError) && fixed.test(e.message), label);
  const drops = (t) => {
    let counts;
    const out = Reveal.reveal(t, Reveal.RULES, { onDrop: (c) => (counts = c) });
    return { out, counts };
  };
  const good = Reveal.reveal(track([[10, 48]]));
  assert.ok(good.length > 0);
  for (const lat of [90.0001, -90.0001, 91, 1000, -1000]) {
    const { out, counts } = drops(track([[10, lat]]));
    assert.equal(out.length, 0, "lat " + lat);
    assert.deepEqual(counts, { accuracy: 0, nonFinite: 0, invalid: 1 }, "lat " + lat);
  }
  for (const lon of [180.0001, -180.0001, 200, 360, -1000]) {
    const { out, counts } = drops(track([[lon, 10]]));
    assert.equal(out.length, 0, "lon " + lon);
    assert.equal(counts.invalid, 1, "lon " + lon);
  }
  // one impossible point among good ones, wherever it sits: the good ones' cells are all there
  const goodTrack = track([[10, 48], [10.0001, 48], [10.0002, 48]]);
  const want = Reveal.reveal(goodTrack);
  for (const at of [0, 2, 3]) {
    const t = goodTrack.slice();
    t.splice(at, 0, { t: 1e12 + 2500, lat: 148, lon: 10.00015 });
    t.forEach((p, i) => (p.t = 1e12 + i * 5000));
    const { out, counts } = drops(t);
    assert.equal(counts.invalid, 1, "at " + at);
    assert.ok(out.length >= want.length, "at " + at);
    const have = new Set(Array.from({ length: out.length / 2 }, (_, i) => out[2 * i] + ":" + out[2 * i + 1]));
    for (let i = 0; i < want.length; i += 2) assert.ok(have.has(want[i] + ":" + want[i + 1]), "cell kept, at " + at);
  }
  // accuracy: negative, NaN and anything that is not a number
  for (const accuracy of [-1, -0.001, NaN, "-1", "abc", "", "NaN", {}, true]) {
    const { out, counts } = drops(track([[10, 48]], 5000, accuracy));
    assert.equal(out.length, 0, "accuracy " + String(accuracy));
    assert.deepEqual(counts, { accuracy: 0, nonFinite: 0, invalid: 1 }, "accuracy " + String(accuracy));
  }
  // the edges are real: 90 and 180 still read, 0 is a perfect fix, a missing accuracy keeps the point
  for (const [lon, lat] of [[10, 90], [10, -90], [180, 0], [-180, 0]]) assert.ok(Reveal.reveal(track([[lon, lat]])).length > 0, lon + "," + lat);
  for (const accuracy of [0, 50, undefined, null, "5", " 50 "]) assert.ok(Reveal.reveal(track([[10, 48]], 5000, accuracy)).length > 0, "accuracy " + accuracy);
  // a numeric string compares as its number: "80" is worse than the limit and drops the point
  assert.equal(Reveal.reveal(track([[10, 48]], 5000, "80")).length, 0, "a string over the limit");
  // a non-finite coordinate is still dropped, not an error
  assert.equal(Reveal.reveal([{ t: 0, lat: NaN, lon: 10 }]).length, 0);
  // something that is not a point is left out and counted; a track that is not iterable is the one thing that throws
  for (const bad of [null, 42, "x", undefined]) {
    const { out, counts } = drops([bad, ...goodTrack]);
    assert.deepEqual(Array.from(out), Array.from(want), "a non-point among good ones");
    assert.equal(counts.invalid, 1);
  }
  throwsFixed(() => Reveal.reveal(5), "a number for a track");
  throwsFixed(() => Reveal.reveal(null), "no track");
}

// onDrop hears how many points were left out, once per call, so a track that was all filtered out is not an empty one
{
  const calls = [];
  const onDrop = (counts) => calls.push(counts);
  const t = track([[10, 48], [10.0001, 48], [10.0002, 48], [10.0003, 48]]);
  t[1].accuracy = 80;
  t[2].accuracy = 90;
  t.push({ t: t[3].t + 1000, lat: NaN, lon: 10 });
  Reveal.reveal(t, Reveal.RULES, { onDrop });
  assert.deepEqual(calls, [{ accuracy: 2, nonFinite: 1, invalid: 0 }]);
  calls.length = 0;
  Reveal.reveal(track([[10, 48]]), Reveal.RULES, { onDrop });
  assert.deepEqual(calls, [{ accuracy: 0, nonFinite: 0, invalid: 0 }]);
  calls.length = 0;
  assert.equal(Reveal.reveal(track([[10, 48]], 5000, 99), Reveal.RULES, { onDrop }).length, 0);
  assert.deepEqual(calls, [{ accuracy: 1, nonFinite: 0, invalid: 0 }], "every point dropped");
}

// the rules have bounds: a swath a cell cannot hold, or one so wide it walks a huge box per segment, is refused
{
  const rules = (over) => ({ ...Reveal.RULES, ...over });
  const refused = (over) => assert.throws(() => Reveal.reveal(track([[10, 48]]), rules(over)), (e) => e instanceof Error && /reveal rule/.test(e.message), JSON.stringify(over));
  refused({ halfWidthM: 0 });
  refused({ halfWidthM: 6.5 });
  refused({ halfWidthM: 1000.5 });
  refused({ maxGapM: 1000.5 });
  for (const ok of [{ halfWidthM: 7 }, { halfWidthM: 1000 }, { maxGapM: 1000 }, { maxGapM: 0 }]) assert.ok(Reveal.reveal(track([[10, 48]]), rules(ok)).length > 0, JSON.stringify(ok));
  // a point's own cell is revealed at the smallest swath
  assert.ok(toSet(Reveal.reveal(track([[10, 48]]), rules({ halfWidthM: 7 }))).has(key(cellOf(10, 48))));
}

// the output says which rule set made it
{
  assert.equal(Reveal.reveal(track([[10, 48]])).rulesVersion, Reveal.RULES.version);
  assert.equal(Reveal.reveal(track([[10, 48]]), { ...Reveal.RULES, version: 7 }).rulesVersion, 7);
  assert.equal(Reveal.reveal([]).rulesVersion, Reveal.RULES.version, "an empty track too");
}

// deterministic, sorted, unique, Int32Array
{
  const lat = 48, lon0 = 11;
  const pts = [];
  for (let i = 0; i <= 30; i++) pts.push([lon0 + lonShift(lat, i * 8), lat + latShift(Math.sin(i) * 10)]);
  const t = track(pts);
  const a = Reveal.reveal(t), b = Reveal.reveal(t);
  assert.ok(a instanceof Int32Array);
  assert.equal(a.length % 2, 0);
  assert.deepEqual(a, b);
  // repeating the whole track (same cells again) changes nothing
  const twice = Reveal.reveal(t.concat(t.map((p) => ({ ...p, t: p.t + 1e9 }))));
  assert.deepEqual(twice, a);
  for (let i = 2; i < a.length; i += 2) {
    assert.ok(a[i] > a[i - 2] || (a[i] === a[i - 2] && a[i + 1] > a[i - 1]), "sorted by cx then cy, unique");
  }
}

// cells stay on their own edge of the grid at the poles' clamp, in both hemispheres
{
  for (const [lat, edge] of [[85.0511, 0], [89, 0], [-85.0511, WORLD_CELLS - 1], [-89, WORLD_CELLS - 1]]) {
    const out = Reveal.reveal(track([[10, lat], [10 + lonShift(85, 20), lat]]));
    for (let i = 1; i < out.length; i += 2) assert.ok(Math.abs(out[i] - edge) < 40, `lat ${lat}`);
  }
  assert.deepEqual(Reveal.reveal(track([[10, -89]])), Reveal.reveal(track([[10, -85.0511]])));
}

// the padded box is wide enough away from 48 N, east-west and north-south, against an oracle with a wider box
{
  for (const lat of [75, -70, 20]) {
    const a = [30, lat], ew = [30 + lonShift(lat, 100), lat], ns = [30, lat + latShift(100)];
    for (const b of [ew, ns]) {
      const got = toSet(Reveal.reveal(track([a, b], 5000)));
      assert.deepEqual([...got].sort(), [...oracle(a, b, (a[1] + b[1]) / 2, H, 40)].sort(), `lat ${lat}`);
    }
  }
}

// every rule is read from the rules passed in, not fixed at the defaults
{
  const lat = 48, lon0 = 11;
  const a = [lon0, lat], b = [lon0 + lonShift(lat, 100), lat];
  for (const h of [7, 20]) {
    const got = toSet(Reveal.reveal(track([a, b]), { ...Reveal.RULES, halfWidthM: h }));
    assert.deepEqual([...got].sort(), [...oracle(a, b, lat, h, 8)].sort(), "halfWidthM " + h);
  }
  const mid = key(cellOf(lon0 + lonShift(lat, 50), lat));
  assert.ok(!toSet(Reveal.reveal(track([a, b], 5000), { ...Reveal.RULES, maxGapM: 50 })).has(mid));
  assert.ok(toSet(Reveal.reveal(track([a, b], 5000), { ...Reveal.RULES, maxGapM: 500 })).has(mid));
  assert.ok(!toSet(Reveal.reveal(track([a, b], 5000), { ...Reveal.RULES, maxGapS: 2 })).has(mid));
  assert.ok(toSet(Reveal.reveal(track([a, b], 100000), { ...Reveal.RULES, maxGapS: 200 })).has(mid));
  const t = track([a, [lon0 + lonShift(lat, 40), lat + latShift(60)], b]);
  t[1].accuracy = 30;
  const off = key(cellOf(lon0 + lonShift(lat, 40), lat + latShift(60)));
  assert.ok(toSet(Reveal.reveal(t, { ...Reveal.RULES, maxAccuracyM: 40 })).has(off));
  assert.ok(!toSet(Reveal.reveal(t, { ...Reveal.RULES, maxAccuracyM: 20 })).has(off));
  for (const bad of [{ halfWidthM: Infinity }, { maxGapS: Infinity }, { maxAccuracyM: -1 }, { maxGapM: NaN }]) {
    assert.throws(() => Reveal.reveal(track([a]), { ...Reveal.RULES, ...bad }));
  }
  assert.throws(() => Reveal.reveal(track([a]), { halfWidthM: 5 }));
}

// a non-finite point between two good ones is dropped and its neighbours still join
{
  const lat = 48, lon0 = 11;
  const mid = key(cellOf(lon0 + lonShift(lat, 40), lat));
  for (const bad of [{ lat: NaN }, { lon: Infinity }, { t: NaN }]) {
    const t = track([[lon0, lat], [lon0 + lonShift(lat, 40), lat], [lon0 + lonShift(lat, 80), lat]]);
    Object.assign(t[1], bad);
    assert.ok(toSet(Reveal.reveal(t)).has(mid), JSON.stringify(bad));
  }
}

// the join distance counts the north-south part, and equal timestamps are not a gap
{
  const lat = 48, lon0 = 11;
  const a = [lon0, lat];
  const nsMid = key(cellOf(lon0, lat + latShift(75)));
  assert.ok(!toSet(Reveal.reveal(track([a, [lon0, lat + latShift(151)]]))).has(nsMid));
  assert.ok(toSet(Reveal.reveal(track([a, [lon0, lat + latShift(149)]]))).has(key(cellOf(lon0, lat + latShift(74)))));
  // 100 m east and 120 m north is about 156 m
  const diag = [lon0 + lonShift(lat, 100), lat + latShift(120)];
  assert.ok(!toSet(Reveal.reveal(track([a, diag]))).has(key(cellOf((a[0] + diag[0]) / 2, lat + latShift(60)))));
  const same = track([a, [lon0 + lonShift(lat, 100), lat]], 0);
  assert.ok(toSet(Reveal.reveal(same)).has(key(cellOf(lon0 + lonShift(lat, 50), lat))));
}

// the seam from the east side: a point just past it reveals cells on both sides
{
  const seam = toSet(Reveal.reveal(track([[-179.99995, 0]])));
  const row = cellOf(-179.99995, 0)[1];
  assert.ok(seam.has("0," + row));
  assert.ok(seam.has(WORLD_CELLS - 1 + "," + row), "10.3 m west across the seam");
  assert.ok(!seam.has(WORLD_CELLS - 2 + "," + row), "19.9 m away");
  for (const k of seam) { const [x, y] = k.split(",").map(Number); assert.ok(x >= 0 && x < WORLD_CELLS && y >= 0 && y < WORLD_CELLS); }
}

// a long track pushes more keys than the 2^20 that reveal() buffers before it compacts, so the compaction runs; the answer
// is the same as two halves short enough not to compact, merged, and its size is the swath's area in cells
{
  const halfWidthM = 50, stepM = 5, lengthM = 100000;
  const rules = { ...Reveal.RULES, halfWidthM };
  const pts = [];
  // rising 1 km over the 100 km so the swath crosses cell rows and its cell count averages out to its area
  for (let m = 0; m <= lengthM; m += stepM) pts.push([lonShift(0, m), latShift(m / 100)]);
  const t = track(pts, 1000);
  const whole = Reveal.reveal(t, rules);
  const mid = pts.length >> 1;
  const merged = new Set([...toSet(Reveal.reveal(t.slice(0, mid + 1), rules)), ...toSet(Reveal.reveal(t.slice(mid), rules))]);
  assert.deepEqual(toSet(whole), merged);
  const cellM = 2 * Math.PI * R / WORLD_CELLS;
  const area = 2 * halfWidthM * Math.hypot(lengthM, lengthM / 100) + Math.PI * halfWidthM * halfWidthM;
  const cells = whole.length / 2;
  assert.ok(Math.abs(cells - area / (cellM * cellM)) / (area / (cellM * cellM)) < 0.01, `${cells} cells for ${Math.round(area / (cellM * cellM))}`);
  // each segment pushes about 90 keys before dedupe: 20000 segments pass the 2^20 threshold, 10000 stay under it
  const perSegment = (Math.PI * halfWidthM * halfWidthM + 2 * halfWidthM * stepM) / (cellM * cellM);
  assert.ok((pts.length - 1) * perSegment > 1.5 * (1 << 20) && mid * perSegment < 0.9 * (1 << 20));
}

// the compaction threshold doubles past the unique cells, so a long track is compacted a handful of times, not at every point
{
  const lat = 48, lon0 = 11, stepM = 20;
  const pts = [];
  for (let i = 0; i <= 250; i++) pts.push([lon0 + lonShift(lat, i * stepM), lat]);
  const t = track(pts, 1000);
  const never = Reveal.reveal(t, Reveal.RULES, { flushAt: Infinity });
  let compactions = 0;
  const small = Reveal.reveal(t, Reveal.RULES, { flushAt: 16, onCompact: () => { compactions++; } });
  assert.deepEqual(small, never, "compacting early changes nothing in the answer");
  // the unique cells pass a threshold of 16 many times over (asserted below), and the threshold doubles past them; one stuck at 16 would compact at every point (250)
  assert.ok(small.length / 2 > 16 * 16, "the track must pass the threshold many times over");
  assert.ok(compactions >= 2 && compactions < 30, `${compactions} compactions`);
}

// empty and degenerate input
{
  assert.equal(Reveal.reveal([]).length, 0);
  assert.equal(Reveal.reveal(track([[10, 10]], 5000, 500)).length, 0, "every point dropped");
  assert.equal(Reveal.reveal([{ t: 0, lat: NaN, lon: 10 }, { t: 1, lat: 10, lon: Infinity }, { t: NaN, lat: 1, lon: 1 }]).length, 0, "non-finite points are dropped");
  assert.throws(() => Reveal.reveal(track([[10, 10]]), { ...Reveal.RULES, halfWidthM: NaN }));
  assert.throws(() => Reveal.reveal(track([[10, 10]]), { ...Reveal.RULES, maxGapS: -1 }));
  // out-of-order times are a gap, not a segment
  const back = [{ t: 2e12, lat: 48, lon: 11 }, { t: 1e12, lat: 48, lon: 11 + lonShift(48, 50) }];
  assert.ok(!toSet(Reveal.reveal(back)).has(key(cellOf(11 + lonShift(48, 25), 48))));
}

console.log("reveal.test.js ok");
