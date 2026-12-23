// Minimal Leaflet stand-in: just enough surface for the screen half of suggest.ts and the route editor to run in a test.
// The planner needs none of it.
// Geometry helpers are real (haversine); everything visual is a no-op.
"use strict";

function LatLng(lat, lng) { this.lat = lat; this.lng = lng; }
LatLng.prototype.distanceTo = function (o) {
  const R = 6371000, rad = Math.PI / 180;
  const dLat = (o.lat - this.lat) * rad, dLng = (o.lng - this.lng) * rad;
  const a = Math.sin(dLat / 2) ** 2 +
    Math.cos(this.lat * rad) * Math.cos(o.lat * rad) * Math.sin(dLng / 2) ** 2;
  return 2 * R * Math.asin(Math.sqrt(a));
};

function Bounds(a, b) { this.pts = [a, b]; }
Bounds.prototype.extend = function (p) { this.pts.push(p); return this; };

const noopLayer = () => {
  const l = { addTo: () => l, setStyle: () => l, setLatLngs: () => l, setLatLng: () => l, setIcon: () => l, on: () => l, getElement: () => null };
  return l;
};

global.L = {
  latLng: (lat, lng) => (lat instanceof LatLng ? lat : new LatLng(lat, lng)),
  latLngBounds: (a, b) => new Bounds(a, b),
  polyline: noopLayer,
  marker: noopLayer,
  divIcon: () => ({}),
  DomEvent: { stop: () => {}, on: () => {}, preventDefault: () => {} },
  LineUtil: {
    pointToSegmentDistance: (p, a, b) => {
      const dx = b.x - a.x, dy = b.y - a.y, len2 = dx * dx + dy * dy;
      const t = len2 ? Math.max(0, Math.min(1, ((p.x - a.x) * dx + (p.y - a.y) * dy) / len2)) : 0;
      return Math.hypot(p.x - a.x - t * dx, p.y - a.y - t * dy);
    }
  }
};

// listeners by type, so a test can fire them and count the ones left
function eventTarget() {
  const on = new Map();
  const of = (type) => on.get(type) || on.set(type, new Map()).get(type);
  return {
    addEventListener: (type, fn, o) => { if (!of(type).has(fn)) of(type).set(fn, !!(o && o.once)); },
    removeEventListener: (type, fn) => { of(type).delete(fn); },
    fire: (type, ev) => { for (const [fn, once] of [...of(type)]) { if (once) of(type).delete(fn); fn(ev || {}); } },
    count: (type) => of(type).size
  };
}
global.eventTarget = eventTarget;
global.document = eventTarget();

global.fakeMap = () => ({
  on: () => {}, off: () => {}, addLayer: () => {}, removeLayer: () => {},
  fitBounds: () => {}, getContainer: () => ({ style: {} })
});
