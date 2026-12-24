// Route planning on the map, snapped to real streets by the injected routeWaypoints (the on-device router).
// - click to add a waypoint (endpoint)
// - drag a waypoint to move it; click a waypoint to remove it
// - drag the route LINE to insert a new waypoint mid-route and pull it through a point
// - exports the finished route as a GPX track (with elevation)
(function (global) {
  // Bigger, finger-friendly pins on touch screens (easier to grab, drag, and tap-to-remove).
  const COARSE = !!(global.matchMedia && global.matchMedia("(pointer: coarse)").matches);
  const WP_SZ = COARSE ? 26 : 18;
  function wpIcon(n) {
    return L.divIcon({ className: "", html: '<div class="wp">' + n + "</div>", iconSize: [WP_SZ, WP_SZ], iconAnchor: [WP_SZ / 2, WP_SZ / 2] });
  }

  const LOOP_CLOSE_M = 50; // a route that ends this close to its start counts as a loop

  // a bug in the routing code, not a street problem: the hint says so
  const INTERNAL = { error: true, why: { reason: "internal" } };

  // crypto.randomUUID needs a secure context; the phone app's page may not have one.
  function newUuid() {
    const c = global.crypto;
    if (!c) throw new Error("no crypto in this page");
    if (c.randomUUID) return c.randomUUID();
    const b = c.getRandomValues(new Uint8Array(16));
    b[6] = (b[6] & 15) | 64; b[8] = (b[8] & 63) | 128;
    const h = Array.from(b, (x) => x.toString(16).padStart(2, "0")).join("");
    return h.slice(0, 8) + "-" + h.slice(8, 12) + "-" + h.slice(12, 16) + "-" + h.slice(16, 20) + "-" + h.slice(20);
  }
  // Leaflet keeps counting past the antimeridian; GPX and the phone app's messages stop at 180.
  const wrapLng = (lng) => (lng >= -180 && lng <= 180 ? lng : ((((lng + 180) % 360) + 360) % 360) - 180);
  const clampLat = (lat) => Math.max(-90, Math.min(90, lat));

  function RouteTool(map, opts) {
    opts = opts || {};
    this.map = map;
    this.onChange = opts.onChange || null;       // stats
    this.routeWaypoints = opts.routeWaypoints || null; // (pins [{lat,lng}], onProgress({done, total}), stale()) -> Promise<{coords, stats} | {error, why}>
    this.onWaypoints = opts.onWaypoints || null; // waypoint list changed
    this.isNew = opts.isNew || null;         // (lon,lat) -> true if the point is new ground
    this.fogReady = opts.fogReady || null;   // () -> is fog data loaded?
    this.wps = [];            // { marker, latlng, _ri }
    this.routeCoords = [];    // [[lon,lat,ele], ...] from the last successful route
    this.stats = null;        // {km, seconds, ascent, descent} of routeCoords; null while they are not a routed line
    this.routeId = null;      // identifies the route to the phone app and the watch; minted when a route is first applied, new per route
    this.routeCreatedAt = null;
    this.revision = 0;        // moves whenever what routeRecord would return can have changed; readers compare it instead of the GPX
    // One-colour base line (waypoint-only / drag preview / no-fog fallback), plus two
    // fog-aware overlays: solid red where the route breaks new ground, dashed ("hatched")
    // red where you've already defogged.
    // Invisible, extra-thick "hit" line beneath the visible ones so the route is easy to
    // grab, especially with a fingertip. pointer-events:stroke makes it catch pointers
    // along its full width even though it's completely transparent.
    this.hit = L.polyline([], { weight: COARSE ? 30 : 16, opacity: 0, interactive: true }).addTo(map);
    const hitEl = this.hit.getElement && this.hit.getElement();
    if (hitEl) hitEl.setAttribute("pointer-events", "stroke");

    this.line = L.polyline([], { color: "#ff2d55", weight: 4, opacity: 0.95 }).addTo(map);
    this.segNew = L.polyline([], { color: "#ff2d55", weight: 5, opacity: 0.95 }).addTo(map);
    this.segOld = L.polyline([], { color: "#ff2d55", weight: 3.5, opacity: 0.85, dashArray: "2 8", lineCap: "round" }).addTo(map);
    this.active = false;
    this._reqId = 0;
    this._refiningToken = null; // the _reqId of a fixed route whose heights are pending
    this._doneToken = null;     // the _reqId of a fixed route that was refined or settled: it takes no more geometry
    this._suppressClick = false;
    this._grabbing = false;
    this._abortGrab = null;     // set while the line is held: ends the grab without asking for a route

    this._onClick = (e) => {
      if (this._suppressClick) { this._suppressClick = false; return; }
      this.add(e.latlng);
    };

    // Grab the line to insert a waypoint mid-route. mousedown also fires from pointer/touch
    // on modern browsers; the explicit touchstart is a fallback for those without pointer events.
    [this.hit, this.line, this.segNew, this.segOld].forEach((l) => {
      l.on("mousedown", (e) => this._grabLine(e.latlng, e.originalEvent, null));
      const el = l.getElement && l.getElement();
      if (el) L.DomEvent.on(el, "touchstart", (ev) => {
        if (this._grabbing || this.wps.length < 2) return;
        if (ev.touches && ev.touches.length !== 1) return; // ignore pinch/multi-touch
        L.DomEvent.preventDefault(ev);
        this._grabLine(this._touchLatLng(ev.touches[0]), ev, ev.touches[0]);
      });
    });
  }

  RouteTool.prototype._touchLatLng = function (t) {
    const r = this.map.getContainer().getBoundingClientRect();
    return this.map.containerPointToLatLng([t.clientX - r.left, t.clientY - r.top]);
  };

  RouteTool.prototype.setActive = function (on) {
    this.active = on;
    if (on) this.map.on("click", this._onClick);
    else this.map.off("click", this._onClick);
    this.map.getContainer().style.cursor = on ? "crosshair" : "";
  };


  RouteTool.prototype._makeWp = function (latlng, index) {
    const marker = L.marker(latlng, { draggable: true, icon: wpIcon(index + 1) }).addTo(this.map);
    const wp = { marker, latlng, _ri: -1 };
    marker.on("dragend", () => {
      if (!this.wps.includes(wp)) return; // removed while it was dragged: nothing to bring back
      wp.latlng = marker.getLatLng();
      this._emitWps();
      if (!this._grabbing) this._recalc(); // else the drop asks, with this position in it
    });
    marker.on("click", (e) => { L.DomEvent.stop(e); this._remove(wp); });
    return wp;
  };

  RouteTool.prototype.add = function (latlng) {
    if (this._grabbing) return;
    this.wps.push(this._makeWp(latlng, this.wps.length));
    this._emitWps();
    this._recalc();
  };

  RouteTool.prototype._insertAt = function (i, latlng) {
    const wp = this._makeWp(latlng, i);
    this.wps.splice(i, 0, wp);
    this._relabel();
    return wp;
  };

  RouteTool.prototype._remove = function (wp) {
    const i = this.wps.indexOf(wp);
    if (i < 0 || this._grabbing) return; // the grab's moves write to the pin it inserted
    this.map.removeLayer(wp.marker);
    this.wps.splice(i, 1);
    this._relabel();
    this._emitWps();
    this._recalc();
  };
  RouteTool.prototype.removeAt = function (i) { if (this.wps[i]) this._remove(this.wps[i]); };
  RouteTool.prototype.undo = function () { if (this.wps.length) this._remove(this.wps[this.wps.length - 1]); };

  // Replace all waypoints at once (used when adopting a suggested route), in one recalc.
  RouteTool.prototype.setWaypoints = function (latlngs) {
    this._endGrab();
    this._newRoute();
    this.wps.forEach((w) => this.map.removeLayer(w.marker));
    this.wps = latlngs.map((ll, i) => this._makeWp(L.latLng(ll), i));
    this._emitWps();
    this._recalc();
  };

  // Like setWaypoints, but the route is the given geometry as it is (a suggested
  // route handed over from the preview): no routing request until the user edits a pin.
  // stats: {km, seconds, ascent, descent}, as routeWaypoints returns them. Returns a token for
  // refineFixedRoute. `{refining: true}` says better geometry is on its way: routeRecord gives
  // nothing until refineFixedRoute or settleFixedRoute is called for the token, or the route is edited,
  // so a Send cannot hand the watch the flat line that the heights then replace.
  RouteTool.prototype.setFixedRoute = function (latlngs, coords, stats, opts) {
    this._endGrab();
    this._newRoute();
    this.wps.forEach((w) => this.map.removeLayer(w.marker));
    this.wps = latlngs.map((ll, i) => this._makeWp(L.latLng(ll), i));
    this._emitWps();
    ++this._reqId; // a request still in flight must not replace this route
    this._refiningToken = opts && opts.refining ? this._reqId : null;
    try { this._applyRoute(coords, stats); }
    catch (e) { this._refiningToken = null; throw e; } // the caller gets no token to settle with
    return this._reqId;
  };

  // Swap in better geometry and stats for the route setFixedRoute returned the token for (heights
  // that arrived late); ignored once the route was edited, replaced or cleared since, and once it was
  // settled or refined, so geometry that comes after Send was released changes nothing.
  RouteTool.prototype.refineFixedRoute = function (token, coords, stats) {
    if (token !== this._reqId || token === this._doneToken) return false;
    this._doneToken = token;
    this._refiningToken = null;
    this._applyRoute(coords, stats);
    return true;
  };

  // The refinement for the token will not come (no heights): the route as handed over is final.
  // An edit or clear bumps _reqId, which also ends the wait, so nothing can stay blocked.
  RouteTool.prototype.settleFixedRoute = function (token) {
    if (token !== this._reqId) return false;
    this._doneToken = token; // a flag rather than a bump of _reqId: a repeat settle stays true and the token still names this route
    if (this._refiningToken === token) {
      this._refiningToken = null;
      this._touch();
      this._emit(Object.assign({ points: this.wps.length }, this.stats));
    }
    return true;
  };

  // Flip the direction of travel. The waypoints are reversed and the route is asked for
  // again rather than the old geometry being played backwards, so the router picks the legs
  // that are right for the new direction (one-ways, and the correct side of a road that
  // carries a separate path each way).
  RouteTool.prototype.reverse = function () {
    if (this._grabbing || this.wps.length < 2) return false;
    this.wps.reverse();
    this.wps.forEach((w) => { w._ri = -1; }); // they count along the line of the old direction
    this._relabel();
    this._emitWps();
    this._recalc();
    return true;
  };

  RouteTool.prototype.clear = function () {
    this._endGrab();
    ++this._reqId; // a reply still in flight must not bring the route back
    this.wps.forEach((w) => this.map.removeLayer(w.marker));
    this.wps = [];
    this.routeCoords = [];
    this.stats = null;
    this._newRoute();
    this.line.setLatLngs([]);
    this.hit.setLatLngs([]);
    this._clearSegs();
    this._emitWps();
    this._emit(null);
  };

  // A different route, not an edit of this one: the next record gets a new id.
  RouteTool.prototype._newRoute = function () { this.routeId = null; this.routeCreatedAt = null; this._touch(); };

  RouteTool.prototype._touch = function () { this.revision++; };

  // The id and creation time belong to the route, so they are set when its line first exists and an edit keeps them;
  // a page without crypto draws the route all the same, it just has nothing to send.
  RouteTool.prototype._mintId = function () {
    if (this.routeId) return;
    try { this.routeId = newUuid(); this.routeCreatedAt = new Date().toISOString(); }
    catch (e) { console.error("[route] could not mint a route id", e && e.name); }
  };

  RouteTool.prototype._clearSegs = function () { this.segNew.setLatLngs([]); this.segOld.setLatLngs([]); };

  // Draw the routed line. With fog loaded, split it into new-ground vs already-defogged runs
  // (two red styles); otherwise fall back to the single base line.
  RouteTool.prototype._renderLine = function (coords) {
    this.hit.setLatLngs(coords.map((c) => [c[1], c[0]])); // keep the grab target on the routed path
    if (!(this.isNew && this.fogReady && this.fogReady())) {
      this._clearSegs();
      this.line.setLatLngs(coords.map((c) => [c[1], c[0]]));
      return;
    }
    const newRuns = [], oldRuns = [];
    let cur = null, run = null;
    for (let i = 0; i < coords.length - 1; i++) {
      const a = coords[i], b = coords[i + 1];
      const isNew = this.isNew((a[0] + b[0]) / 2, (a[1] + b[1]) / 2);
      if (cur === null) { cur = isNew; run = [[a[1], a[0]]]; }
      else if (isNew !== cur) { (cur ? newRuns : oldRuns).push(run); cur = isNew; run = [[a[1], a[0]]]; }
      run.push([b[1], b[0]]);
    }
    if (run) (cur ? newRuns : oldRuns).push(run);
    this.line.setLatLngs([]);
    this.segNew.setLatLngs(newRuns);
    this.segOld.setLatLngs(oldRuns);
  };

  RouteTool.prototype._relabel = function () {
    this.wps.forEach((w, i) => w.marker.setIcon(wpIcon(i + 1)));
  };
  RouteTool.prototype._emit = function (s) { if (this.onChange) this.onChange(s); };
  RouteTool.prototype._emitWps = function () {
    if (this.onWaypoints) this.onWaypoints(this.wps.map((w) => w.latlng));
  };

  // ----- inserting a waypoint by grabbing the route line -----------------------
  RouteTool.prototype._nearestRouteIndex = function (latlng) {
    let best = 0, bd = Infinity;
    const c = this.routeCoords;
    for (let i = 0; i < c.length; i++) {
      const dx = c[i][0] - latlng.lng, dy = c[i][1] - latlng.lat;
      const d = dx * dx + dy * dy;
      if (d < bd) { bd = d; best = i; }
    }
    return best;
  };

  RouteTool.prototype._insertionIndex = function (latlng) {
    // which waypoint-gap does the grabbed point fall in? -> index to splice at
    if (this.routeCoords.length >= 2 && this.wps.every((w) => w._ri >= 0)) {
      const k = this._nearestRouteIndex(latlng);
      let a = 0;
      for (let i = 0; i < this.wps.length; i++) if (this.wps[i]._ri <= k) a = i;
      return Math.min(Math.max(a + 1, 1), this.wps.length);
    }
    // fallback: nearest straight segment between consecutive waypoints
    let best = 1, bd = Infinity;
    for (let i = 0; i < this.wps.length - 1; i++) {
      const d = L.LineUtil.pointToSegmentDistance(
        this.map.latLngToLayerPoint(latlng),
        this.map.latLngToLayerPoint(this.wps[i].latlng),
        this.map.latLngToLayerPoint(this.wps[i + 1].latlng));
      if (d < bd) { bd = d; best = i + 1; }
    }
    return best;
  };

  RouteTool.prototype._endGrab = function () { if (this._abortGrab) this._abortGrab(); };

  // touch: the Touch that grabbed, null for the mouse
  RouteTool.prototype._grabLine = function (latlng, oe, touch) {
    if (this._grabbing || this.wps.length < 2) return;
    this._grabbing = true;
    if (oe && !touch) L.DomEvent.stop(oe); // stop the mousedown so the map doesn't start panning
    this._suppressClick = true;
    const wp = this._insertAt(this._insertionIndex(latlng), latlng);
    this.stats = null; // the pins changed: routeCoords is the old route until the drop's reply
    ++this._reqId; // a reply or late heights still in flight are for the old pins
    this._touch();
    this._emitWps();
    const map = this.map;
    this._clearSegs(); // show the single base line while dragging; segments redraw on release
    map.dragging.disable();
    const container = map.getContainer();

    const move = (ll) => { wp.latlng = ll; wp.marker.setLatLng(ll); this.line.setLatLngs(this.wps.map((w) => w.latlng)); };
    let cleanup;
    const end = () => {
      cleanup();
      map.dragging.enable();
      this._grabbing = false;
      this._abortGrab = null;
    };
    // deferred: the click that follows a mouseup must still be swallowed
    const unsuppress = () => setTimeout(() => { this._suppressClick = false; }, 0);
    const finish = () => {
      end();
      unsuppress();
      this._emitWps(); // the list was filled at the grab, with the place the line was held
      this._recalc();
    };
    this._abortGrab = () => {
      end();
      // a held button still releases and clicks, which would add a pin; a touch drag ends in no click, so the flag would eat the next tap
      if (touch) this._suppressClick = false;
      else document.addEventListener("mouseup", unsuppress, { once: true });
    };

    if (touch) {
      const own = (list) => Array.prototype.find.call(list || [], (t) => t.identifier === touch.identifier);
      const tmove = (ev) => {
        const t = own(ev.touches);
        if (t) move(this._touchLatLng(t));
        ev.preventDefault();
      };
      const tend = (ev) => { if (own(ev.changedTouches)) finish(); };
      cleanup = () => {
        container.removeEventListener("touchmove", tmove);
        container.removeEventListener("touchend", tend);
        container.removeEventListener("touchcancel", tend);
      };
      container.addEventListener("touchmove", tmove, { passive: false });
      container.addEventListener("touchend", tend);
      container.addEventListener("touchcancel", tend);
    } else {
      const mmove = (ev) => move(ev.latlng);
      // on the document: the button may be released outside the map
      cleanup = () => { map.off("mousemove", mmove); document.removeEventListener("mouseup", finish); };
      map.on("mousemove", mmove);
      document.addEventListener("mouseup", finish);
    }
  };

  // ----- routing ---------------------------------------------------------------
  RouteTool.prototype._recalc = async function () {
    const reqId = ++this._reqId; // also for fewer than two pins: a reply in flight must not redraw the old route
    this.stats = null; // until the reply, routeCoords is the old route and not the pins' route
    this._touch();
    if (this.wps.length < 2) {
      this.routeCoords = [];
      this._clearSegs();
      this.line.setLatLngs(this.wps.map((w) => w.latlng));
      this.hit.setLatLngs(this.wps.map((w) => w.latlng));
      this._emit(this.wps.length ? { points: this.wps.length } : null);
      return;
    }
    this._emit({ points: this.wps.length, loading: true });
    const pins = this.wps.map((w) => ({ lat: w.latlng.lat, lng: w.latlng.lng }));
    const t0 = performance.now();
    const stale = () => reqId !== this._reqId;
    // {done, total}, with waitUntil while a busy server is waited out
    const onProgress = (p) => { if (!stale()) this._emit(Object.assign({ points: this.wps.length, loading: true }, p)); };
    let res;
    try { res = this.routeWaypoints ? await this.routeWaypoints(pins, onProgress, stale) : INTERNAL; }
    catch (e) {
      // the class only: an error message can carry tile numbers, which locate the route
      console.error("[route] routeWaypoints threw", e && e.name);
      res = INTERNAL;
    }
    if (reqId !== this._reqId) return; // superseded
    console.debug("[route]", Math.round(performance.now() - t0) + " ms"); // timing only: positions never reach a log
    if (!res || res.error) {
      this._touch();
      this.routeCoords = this.wps.map((w) => [w.latlng.lng, w.latlng.lat]);
      // one vertex per pin cannot say which gap a grab is in (past the middle the next pin is nearer); the straight segments can
      this.wps.forEach((w) => { w._ri = -1; });
      this._clearSegs();
      this.line.setLatLngs(this.wps.map((w) => w.latlng));
      this.hit.setLatLngs(this.wps.map((w) => w.latlng));
      this._emit(Object.assign({ points: this.wps.length, error: true }, res && res.why ? { why: res.why } : null));
      return;
    }
    this._applyRoute(res.coords, res.stats);
  };

  RouteTool.prototype._applyRoute = function (coords, stats) {
    this.routeCoords = coords;
    this.stats = stats;
    this._touch();
    this._mintId();
    this._renderLine(coords);
    this._indexWaypoints();
    this._emit(Object.assign({ points: this.wps.length }, stats));
  };

  RouteTool.prototype._indexWaypoints = function () {
    // Waypoints lie on the routed path in order, so assign each the nearest route vertex
    // at or after the previous waypoint's. A plain nearest search would map a loop's
    // closing waypoint (same coords as the start) back to index 0, which then poisons
    // _insertionIndex's monotonic scan and makes every line-drag append at the end.
    const c = this.routeCoords;
    let from = 0;
    for (const w of this.wps) {
      let best = from, bd = Infinity;
      for (let i = from; i < c.length; i++) {
        const dx = c[i][0] - w.latlng.lng, dy = c[i][1] - w.latlng.lat;
        const d = dx * dx + dy * dy;
        if (d < bd) { bd = d; best = i; }
      }
      w._ri = best;
      from = best; // the next waypoint can only sit further along the path
    }
  };

  // ----- export ----------------------------------------------------------------
  RouteTool.prototype.toGPX = function () {
    const name = "FogToMaps route";
    // GPX 1.1 metadata keywords carry the route id, so no extension namespace is needed; the watch reads it back to match an activity to this route
    const keywords = /^[0-9a-f-]{36}$/i.test(this.routeId) ? `\n    <keywords>crossfog-route:${this.routeId}</keywords>` : "";
    const pts = this.routeCoords.map((c) => {
      const ele = Number.isFinite(c[2]) ? `<ele>${c[2].toFixed(1)}</ele>` : "";
      return `      <trkpt lat="${c[1].toFixed(6)}" lon="${wrapLng(c[0]).toFixed(6)}">${ele}</trkpt>`;
    }).join("\n");
    return `<?xml version="1.0" encoding="UTF-8"?>
<gpx version="1.1" creator="FogToMaps" xmlns="http://www.topografix.com/GPX/1/1">
  <metadata>
    <copyright author="OpenStreetMap contributors"><license>https://opendatacommons.org/licenses/odbl/</license></copyright>
    <link href="https://www.openstreetmap.org/copyright"><text>Map data © OpenStreetMap contributors</text></link>${keywords}
  </metadata>
  <trk>
    <name>${name}</name>
    <trkseg>
${pts}
    </trkseg>
  </trk>
</gpx>`;
  };

  // Whether routeRecord has a route to give, without building its GPX: what enables the Send button.
  RouteTool.prototype.hasRoute = function () {
    const s = this.stats;
    if (this._refiningToken === this._reqId) return false; // heights pending: see setFixedRoute
    return !!(s && Number.isFinite(s.km) && this.routeId && this.wps.length >= 2 && this.routeCoords.length >= 2);
  };

  // The route as the phone app's `sendRoute` carries it, or null when there is no routed line to send
  // (nothing drawn, a request in flight, a straight-line fallback after a failure). The id and the
  // creation time were set when the route was applied and survive edits, so a re-send replaces the
  // route the watch has; clear or a different route starts over.
  RouteTool.prototype.routeRecord = function () {
    if (!this.hasRoute()) return null;
    const s = this.stats;
    const num = (v) => (Number.isFinite(v) ? v : null);
    const pins = this.wps.map((w) => ({ lat: clampLat(w.latlng.lat), lng: wrapLng(w.latlng.lng) }));
    const closed = this.wps[0].latlng.distanceTo(this.wps[this.wps.length - 1].latlng) < LOOP_CLOSE_M;
    return {
      id: this.routeId,
      createdAt: this.routeCreatedAt,
      mode: closed ? "loop" : "p2p",
      waypoints: pins,
      coords: this.routeCoords.map((c) => (Number.isFinite(c[2]) ? [wrapLng(c[0]), clampLat(c[1]), c[2]] : [wrapLng(c[0]), clampLat(c[1])])),
      stats: { distanceM: s.km * 1000, seconds: num(s.seconds), ascentM: num(s.ascent), descentM: num(s.descent) },
      gpx: this.toGPX(),
    };
  };

  function saveBlob(text, mime, filename) {
    const a = document.createElement("a");
    a.href = URL.createObjectURL(new Blob([text], { type: mime }));
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    setTimeout(() => { URL.revokeObjectURL(a.href); a.remove(); }, 0);
  }

  RouteTool.prototype.downloadGPX = function () {
    if (this.routeCoords.length < 2) return false;
    saveBlob(this.toGPX(), "application/gpx+xml", "fogtomaps-route.gpx");
    return true;
  };

  RouteTool.newUuid = newUuid; // a UUID satisfies the bridge's exportId pattern, so the export reuses the generator
  global.RouteTool = RouteTool;
})(window);
