// RouteTool's line grab: how it ends, what is refused while it lasts, and where its pin lands; Leaflet stub, no network.
//   node bench/route-grab.test.js
"use strict";
const assert = require("node:assert/strict");
require("./lib/host.js");
require("./lib/leaflet-stub.js"); // this test draws on a fake map or builds the route editor
require("../app/src/engine.ts");
require("../app/src/route.js");
const { RouteTool, L, document } = global;

// a pin that keeps its handlers, so a test can end a drag of it
L.marker = (ll) => {
  const m = { ll, handlers: {}, addTo: () => m, setIcon: () => m, setLatLng: (to) => { m.ll = to; return m; }, getLatLng: () => m.ll, on: (ev, fn) => { m.handlers[ev] = fn; return m; } };
  return m;
};
// the line layers and the grab's handlers, kept so a test can grab the way the page does
L.polyline = () => {
  const el = Object.assign(global.eventTarget(), { setAttribute() {} });
  const l = { handlers: {}, el, addTo: () => l, setLatLngs: () => l, getElement: () => el, on: (ev, fn) => { l.handlers[ev] = fn; return l; } };
  return l;
};
L.DomEvent.on = (el, type, fn) => el.addEventListener(type, fn);
const at = (x) => L.latLng(51, x);
// what Leaflet does when a dragged pin is let go
const dragTo = (wp, x) => { wp.marker.ll = at(x); wp.marker.handlers.dragend(); };
const C = [[13.7, 51], [13.71, 51], [13.72, 51]];
const stats = { km: 1.4, seconds: 1000, ascent: null, descent: null };
console.debug = () => {}; // the editor logs a timing per route
const tick = () => new Promise((r) => setTimeout(r, 0));

// an editor over a map and a container that keep their listeners, so a leftover one is seen
function editor(xs = [13.7, 13.72]) {
  const on = {}, map = global.fakeMap(), box = global.eventTarget();
  box.style = {};
  box.getBoundingClientRect = () => ({ left: 0, top: 0 });
  const t = { asked: [], enabled: 0, dragging: true, answer: async () => ({ coords: C, stats }) };
  map.getContainer = () => box;
  map.on = (ev, fn) => { (on[ev] = on[ev] || new Set()).add(fn); };
  map.off = (ev, fn) => { if (on[ev]) on[ev].delete(fn); };
  map.latLngToLayerPoint = (ll) => ({ x: ll.lng, y: ll.lat });
  map.containerPointToLatLng = ([x, y]) => L.latLng(y, x);
  map.dragging = { disable: () => { t.dragging = false; }, enable: () => { t.dragging = true; t.enabled++; } };
  const tool = new RouteTool(map, { routeWaypoints: (pins) => { t.asked.push(pins.map((p) => p.lng)); return t.answer(); } });
  xs.forEach((x) => tool.add(at(x)));
  t.asked.length = 0;
  tool.setActive(true);
  const touch = (identifier, x) => ({ identifier, clientX: x, clientY: 51 });
  return Object.assign(t, {
    tool, box, touch,
    lngs: () => tool.wps.map((w) => w.latlng.lng),
    click: (x) => [...on.click].forEach((fn) => fn({ latlng: at(x) })),
    move: (x) => [...(on.mousemove || [])].forEach((fn) => fn({ latlng: at(x) })),
    mouseGrab: (x = 13.71) => tool._grabLine(at(x), null, null),
    touchGrab: (identifier = 0, x = 13.71) => tool._grabLine(at(x), null, touch(identifier, x)),
    lift: (identifier, type = "touchend") => box.fire(type, { changedTouches: [touch(identifier, 0)] }),
    listeners: () => (on.mousemove ? on.mousemove.size : 0) + (on.mouseup ? on.mouseup.size : 0) +
      ["touchmove", "touchend", "touchcancel"].reduce((n, e) => n + box.count(e), 0) + document.count("mouseup")
  });
}

const cases = {
  async "a mouse release outside the map ends the grab once"() {
    const t = editor();
    t.mouseGrab();
    t.move(13.715);
    document.fire("mouseup"); // nothing reached the map
    assert.equal(t.dragging, true);
    assert.equal(t.listeners(), 0);
    assert.deepEqual(t.asked, [[13.7, 13.715, 13.72]]);
    document.fire("mouseup");
    assert.equal(t.asked.length, 1, "a second mouseup asks for nothing");
    assert.equal(t.enabled, 1);
    await tick();
    t.click(13.73);
    assert.equal(t.tool.wps.length, 4, "a later click adds a pin");
  },

  async "only the grabbing touch moves the pin and ends the grab"() {
    for (const type of ["touchend", "touchcancel"]) {
      const t = editor();
      t.touchGrab(0);
      t.lift(1, type);
      assert.equal(t.dragging, false, "a second finger's " + type);
      assert.equal(t.asked.length, 0);
      t.box.fire("touchmove", { touches: [t.touch(1, 13.9), t.touch(0, 13.716)], preventDefault() {} });
      assert.equal(t.lngs()[1], 13.716);
      t.box.fire("touchmove", { touches: [t.touch(1, 13.9)], preventDefault() {} });
      assert.equal(t.lngs()[1], 13.716, "the other finger does not move the pin");
      t.lift(0, type);
      assert.equal(t.dragging, true);
      assert.equal(t.listeners(), 0);
      assert.equal(t.enabled, 1);
      assert.equal(t.asked.length, 1);
    }
  },

  async "Reverse, Undo and removing a pin during a grab change nothing"() {
    const t = editor();
    t.mouseGrab();
    const before = t.lngs();
    assert.equal(t.tool.reverse(), false);
    t.tool.undo();
    t.tool.removeAt(0);
    t.tool._remove(t.tool.wps[1]); // what a tap on a pin calls
    assert.deepEqual(t.lngs(), before);
    assert.equal(t.asked.length, 0);
    document.fire("mouseup");
    assert.equal(t.tool.reverse(), true, "allowed again after the release");
  },

  async "no pin is added during a grab"() {
    const t = editor();
    t.touchGrab();
    t.click(13.73); // swallowed as the grab's own click
    t.click(13.74);
    t.tool.add(at(13.75));
    assert.deepEqual(t.lngs(), [13.7, 13.71, 13.72]);
    assert.equal(t.asked.length, 0);
    t.lift(0);
  },

  async "a pin dragged during a grab keeps its place and is routed with the drop"() {
    const t = editor();
    const listed = [];
    t.tool.onWaypoints = (l) => listed.push(l.map((p) => p.lng));
    t.touchGrab();
    dragTo(t.tool.wps[2], 13.73);
    assert.deepEqual(listed[listed.length - 1], [13.7, 13.71, 13.73]);
    assert.equal(t.asked.length, 0);
    t.lift(0);
    assert.deepEqual(t.asked, [[13.7, 13.71, 13.73]]);
  },

  async "the list the page holds has the pins where they are, however the grab ends"() {
    const drag = (t) => t.box.fire("touchmove", { touches: [t.touch(0, 13.716)], preventDefault() {} });
    const ends = {
      mouseup: ["mouseGrab", (t) => t.move(13.716), () => document.fire("mouseup")],
      touchend: ["touchGrab", drag, (t) => t.lift(0)],
      touchcancel: ["touchGrab", drag, (t) => t.lift(0, "touchcancel")],
      "a second finger": ["touchGrab", drag, (t) => { t.lift(1); t.lift(0); }],
      clear: ["touchGrab", drag, (t) => { t.tool.clear(); t.lift(0); }, []],
      setWaypoints: ["mouseGrab", (t) => t.move(13.716), (t) => { t.tool.setWaypoints([at(13.8), at(13.81)]); document.fire("mouseup"); }, [13.8, 13.81]]
    };
    for (const [name, [grab, move, end, left = [13.7, 13.716, 13.72]]] of Object.entries(ends)) {
      const t = editor();
      let listed;
      t.tool.onWaypoints = (l) => { listed = l.map((p) => p.lng); };
      t[grab]();
      move(t);
      end(t);
      assert.deepEqual(listed, left, name);
      assert.deepEqual(t.lngs(), left, name);
    }
  },

  async "a grab started by the line's own mousedown or touchstart ends on the release"() {
    for (const layer of ["hit", "line", "segNew", "segOld"]) {
      const starts = {
        mousedown: [(t) => t.tool[layer].handlers.mousedown({ latlng: at(13.71), originalEvent: {} }), () => document.fire("mouseup")],
        touchstart: [(t) => t.tool[layer].el.fire("touchstart", { touches: [t.touch(3, 13.71)] }), (t) => t.lift(3)]
      };
      for (const [type, [start, release]] of Object.entries(starts)) {
        const t = editor();
        start(t);
        assert.deepEqual(t.lngs(), [13.7, 13.71, 13.72], `${layer} ${type}`);
        release(t);
        assert.equal(t.dragging, true, `${layer} ${type}`);
        assert.equal(t.listeners(), 0, `${layer} ${type}`);
        assert.equal(t.asked.length, 1, `${layer} ${type}`);
      }
    }
  },

  async "the click of a mouse drop adds no pin, and the next one does"() {
    const t = editor();
    t.mouseGrab();
    t.move(13.716);
    document.fire("mouseup");
    t.click(13.716); // the browser sends it in the same task as the release
    assert.equal(t.tool.wps.length, 3);
    await tick();
    t.click(13.73);
    assert.equal(t.tool.wps.length, 4);
  },

  async "a drag that ends on a removed pin brings nothing back"() {
    for (const [remove, left] of [[(t) => t.tool.clear(), []], [(t) => t.tool.setWaypoints([at(13.8), at(13.81)]), [13.8, 13.81]]]) {
      const t = editor();
      const old = t.tool.wps[1];
      remove(t);
      const asked = t.asked.length;
      dragTo(old, 13.73);
      assert.deepEqual(t.lngs(), left);
      assert.equal(t.asked.length, asked);
    }
  },

  async "Clear during a mouse grab leaves no pins, also after the release and its click"() {
    const t = editor();
    t.mouseGrab();
    t.tool.clear();
    assert.equal(t.dragging, true);
    assert.equal(t.enabled, 1);
    assert.equal(t.box.count("touchend"), 0);
    document.fire("mouseup");
    t.click(13.715); // the click of that release
    assert.equal(t.tool.wps.length, 0);
    assert.equal(t.listeners(), 0);
    assert.equal(t.asked.length, 0, "no route for the old pins");
    await tick();
    t.click(13.715);
    assert.equal(t.tool.wps.length, 1);
    document.fire("mouseup");
    assert.equal(t.asked.length, 0);
    assert.equal(t.enabled, 1);
  },

  // the click of a release off the map never comes
  async "a release off the map after Clear does not eat the next click"() {
    const t = editor();
    t.mouseGrab();
    t.tool.clear();
    document.fire("mouseup");
    await tick();
    t.click(13.715);
    assert.equal(t.tool.wps.length, 1);
  },

  async "after Clear during a touch grab, the next tap adds a pin"() {
    const t = editor();
    t.touchGrab();
    t.tool.clear();
    assert.equal(t.dragging, true);
    assert.equal(t.enabled, 1);
    assert.equal(t.listeners(), 0);
    t.click(13.715);
    assert.equal(t.tool.wps.length, 1);
    t.lift(0);
    assert.equal(t.enabled, 1);
  },

  async "setWaypoints ends a grab and asks only for its own pins"() {
    for (const grab of ["mouseGrab", "touchGrab"]) {
      const t = editor();
      t[grab]();
      t.tool.setWaypoints([at(13.8), at(13.81)]);
      assert.equal(t.dragging, true);
      t.lift(0);
      document.fire("mouseup");
      assert.equal(t.listeners(), 0);
      assert.equal(t.enabled, 1);
      assert.deepEqual(t.asked, [[13.8, 13.81]]);
    }
  },

  async "a suggestion adopted during a grab is still the route after the release"() {
    for (const grab of ["mouseGrab", "touchGrab"]) {
      const t = editor();
      t[grab]();
      const token = t.tool.setFixedRoute([at(13.7), at(13.72)], C, stats, { refining: true });
      assert.equal(t.dragging, true);
      t.lift(0);
      document.fire("mouseup");
      assert.equal(t.listeners(), 0);
      assert.equal(t.enabled, 1);
      assert.equal(t.asked.length, 0);
      assert.equal(t.tool.refineFixedRoute(token, C, stats), true);
      assert.equal(t.tool.settleFixedRoute(token), true);
      assert.deepEqual(t.lngs(), [13.7, 13.72]);
      assert.deepEqual(t.tool.routeCoords, C);
      assert.equal(t.tool.hasRoute(), true);
    }
  },

  async "a grab that was released is not ended again"() {
    for (const grab of ["mouseGrab", "touchGrab"]) {
      const t = editor();
      t[grab]();
      t.lift(0);
      document.fire("mouseup");
      t.tool.clear();
      assert.equal(t.enabled, 1);
      assert.equal(t.listeners(), 0);
    }
  },

  async "with a Reverse still unanswered, a grab between the first two pins makes the second"() {
    const t = editor([13.7, 13.71, 13.72]);
    t.tool.setFixedRoute(t.tool.wps.map((w) => w.latlng), C, stats);
    t.answer = () => new Promise(() => {});
    t.tool.reverse();
    t.mouseGrab(13.718);
    assert.deepEqual(t.lngs(), [13.72, 13.718, 13.71, 13.7]);
    document.fire("mouseup");
  },

  async "after a failed route, a grab anywhere in a gap lands in that gap"() {
    const failed = async () => {
      const t = editor([13.7, 13.71, 13.72]);
      t.tool.setFixedRoute(t.tool.wps.map((w) => w.latlng), C, stats);
      t.answer = async () => ({ error: true });
      t.tool._recalc(); // what a dragged pin does: the pins keep their place on the old route
      await tick();
      return t;
    };
    await grabsLand(failed, [[13.702, 1], [13.708, 1], [13.712, 2], [13.718, 2]]);
  },

  async "with a Reverse pending, a grab anywhere in a gap lands in that gap"() {
    const pending = async () => {
      const t = editor([13.7, 13.71, 13.72]);
      t.tool.setFixedRoute(t.tool.wps.map((w) => w.latlng), C, stats);
      t.answer = () => new Promise(() => {});
      t.tool.reverse();
      return t;
    };
    await grabsLand(pending, [[13.718, 1], [13.712, 1], [13.708, 2], [13.702, 2]]);
  },

  // the line leaves the straight segments, so only the routed line can place this grab
  async "a route that succeeds after a failed one decides the gap again"() {
    const t = editor([13.7, 13.71, 13.72]);
    t.answer = async () => ({ error: true });
    t.tool._recalc();
    await tick();
    t.answer = async () => ({ coords: [[13.7, 51], [13.718, 51.01], [13.71, 51], [13.72, 51]], stats });
    t.tool._recalc();
    await tick();
    t.tool._grabLine(L.latLng(51.01, 13.718), null, null);
    assert.equal(t.tool.wps.findIndex((w) => w.latlng.lat === 51.01), 1);
    document.fire("mouseup");
  }
};

// each grab on a fresh editor: [longitude grabbed, index the new pin takes]
async function grabsLand(make, grabs) {
  const got = [];
  for (const [x] of grabs) {
    const t = await make();
    t.mouseGrab(x);
    got.push([x, t.lngs().indexOf(x)]);
    document.fire("mouseup");
  }
  assert.deepEqual(got, grabs);
}

// every case runs, so one red does not hide the others
(async () => {
  for (const [name, run] of Object.entries(cases)) {
    try { await run(); }
    catch (e) { process.exitCode = 1; console.error("FAIL " + name + ": " + e.message); }
    await tick();
  }
  if (!process.exitCode) console.log("route-grab.test.js ok");
})();
