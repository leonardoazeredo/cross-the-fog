// The History tab and the Send to watch button. The phone app's adapter feeds it (CrossfogPage.history,
// .routeStatus, .linkStatus); everything it asks of the phone goes out through callbacks, so it holds no
// reference to window.crossfog, which the adapter installs after this file has run.
(function (global) {
  const MIN_PACE_M = 100; // a pace over less ground than this is noise
  const CONFIRM_MS = 5000; // how long the first tap on Delete or Unpair stays armed
  // How long a track, a route send or an unpair waits for the phone's first answer. All are a local read or write,
  // well under a second; a needTrack the phone drops as malformed, a dropped sendRoute whose id is no UUID,
  // or a lost message gets no answer at all.
  const REPLY_TIMEOUT_MS = 15000;
  const TRACK_NOTES = {
    notFound: "This activity is no longer on the phone.",
    readFailed: "The phone could not read this track.",
    timeout: "The phone did not send the track. Go back and open the activity again.",
    offline: "This page is not running in the app, so the track cannot be loaded."
  };
  const DELETE_OFFLINE = "This page is not running in the app, so nothing was deleted.";
  const UNPAIR_FAILED = "Could not unpair. Try again.";
  // Under "Your watch is paired." and "Queued for the watch": without it nothing says why a walk or a route does not move.
  const LINK_HINT = "Walks and routes move while this app and the watch app are both open, on the same Wi-Fi.";

  // ----- formatting (pure) -------------------------------------------------------
  function formatDuration(seconds) {
    if (!Number.isFinite(seconds)) return "–";
    const s = Math.max(0, seconds);
    if (s < 60) return Math.round(s) + " s";
    const minutes = Math.round(s / 60), h = Math.floor(minutes / 60), m = minutes % 60;
    return h > 0 ? h + " h " + String(m).padStart(2, "0") + " min" : m + " min";
  }

  function formatDistance(meters, units) {
    if (!Number.isFinite(meters)) return "–";
    const m = Math.max(0, meters);
    if (units === "imperial") return m >= 160.9344 ? (m / 1609.344).toFixed(1) + " mi" : Math.round(m * 3.28084) + " ft";
    return m >= 1000 ? (m / 1000).toFixed(1) + " km" : Math.round(m) + " m";
  }

  function paceSecondsPerKm(distanceM, durationS) {
    if (!(distanceM >= MIN_PACE_M) || !(durationS > 0)) return null;
    return durationS / (distanceM / 1000);
  }

  function formatPace(secondsPerKm, units) {
    if (!Number.isFinite(secondsPerKm) || secondsPerKm <= 0) return null;
    const perUnit = units === "imperial" ? secondsPerKm * 1.609344 : secondsPerKm;
    const total = Math.round(perUnit), m = Math.floor(total / 60), s = total % 60;
    return m + ":" + String(s).padStart(2, "0") + (units === "imperial" ? " /mi" : " /km");
  }

  function formatStart(iso, locale, timeZone) {
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return "";
    return new Intl.DateTimeFormat(locale, { weekday: "short", day: "numeric", month: "short", year: "numeric", hour: "2-digit", minute: "2-digit", timeZone }).format(d);
  }

  // What a card says under its title: distance and duration always (a dash when missing); pace, steps and heart rate leave their line out when the summary lacks them.
  function statLines(summary, units) {
    const st = summary.stats, lines = [formatDistance(st.distanceM, units), formatDuration(st.durationS)];
    const pace = formatPace(st.paceSPerKm != null ? st.paceSPerKm : paceSecondsPerKm(st.distanceM, st.durationS), units);
    if (pace) lines.push(pace);
    if (st.steps != null) lines.push(Math.round(st.steps) + " steps");
    const heart = [];
    if (st.heartRateAvg != null) heart.push(Math.round(st.heartRateAvg) + " avg");
    if (st.heartRateMax != null) heart.push(Math.round(st.heartRateMax) + " max");
    if (heart.length) lines.push("♥ " + heart.join(" · "));
    if (st.skippedPoints > 0) lines.push(Math.round(st.skippedPoints) + (Math.round(st.skippedPoints) === 1 ? " point skipped" : " points skipped"));
    return lines;
  }

  // ----- the panel -----------------------------------------------------------------
  // opts: { root, onNeedTrack(id), onDelete(id), onShown(), map, getUnits() }; onShown runs after a track is drawn, so the page can drop the bottom sheet that would hide it.
  // onNeedTrack and onDelete return false when there is no phone to ask; anything else counts as asked.
  // onRetry asks the phone to open the history again (the Try again of a history that could not be opened).
  // onPair opens the phone's own screen that scans the watch's QR; canPair() is false in a plain browser.
  // onUnpair asks the phone to forget the watch; setPaired(false) or unpairFailed() answers it.
  function create(opts) {
    const root = opts.root, doc = root.ownerDocument, map = opts.map;
    const listEl = root.querySelector("#historyList"), detailEl = root.querySelector("#historyDetail"), emptyEl = root.querySelector("#historyEmpty");
    const unreadableEl = root.querySelector("#historyUnreadable"), stateEl = root.querySelector("#historyState"), stuckEl = root.querySelector("#historyStuck");
    const pairRow = root.querySelector("#pairRow"), pairStatus = root.querySelector("#pairStatus"), pairBtn = root.querySelector("#pairBtn");
    const pairHint = root.querySelector("#pairHint");
    const unpairBtn = root.querySelector("#unpairBtn"), unpairError = root.querySelector("#unpairError");
    const units = () => (opts.getUnits ? opts.getUnits() : "metric");
    let items = [];
    let unreadable = 0;
    let stuck = 0; // walks stored whose staged copy the phone could not clear
    let paired = null; // null until the phone has told it; until then the row shows no status
    let state = "ready"; // "keyLost" and "openFailed" say why the list is empty
    let open = null; // { id, points, route, trackNote, deleteNote } while a card is open
    let overlay = null; // the lines "Show on map" drew
    let armTimer = null;
    let trackTimer = null;
    let unpairArm = null; // the timer of a first tap on Unpair
    let unpairWait = null; // the timer of an unpair the phone has not answered
    let unpairDidFail = false;

    // Text only, never markup: every figure comes from the watch.
    function el(tag, className, text) {
      const e = doc.createElement(tag);
      if (className) e.className = className;
      if (text != null) e.textContent = text;
      return e;
    }
    function button(text, className, onClick) {
      const b = el("button", className, text);
      b.type = "button";
      b.addEventListener("click", onClick);
      return b;
    }

    function summaryHead(s) {
      const head = el("div", "histTop");
      head.appendChild(el("b", null, formatStart(s.startedAt)));
      return head;
    }
    function summaryFacts(s) {
      const facts = el("div", "histFacts");
      statLines(s, units()).forEach((t) => facts.appendChild(el("span", null, t)));
      return facts;
    }

    function clearOverlay() {
      if (overlay) overlay.forEach((l) => map.removeLayer(l));
      overlay = null;
    }
    function disarm() { if (armTimer) { global.clearTimeout(armTimer); armTimer = null; } }
    function stopWaiting() { if (trackTimer) { global.clearTimeout(trackTimer); trackTimer = null; } }

    function disarmUnpair() { if (unpairArm) { global.clearTimeout(unpairArm); unpairArm = null; } }
    function stopUnpairWait() { if (unpairWait) { global.clearTimeout(unpairWait); unpairWait = null; } }
    function failUnpair() { stopUnpairWait(); unpairDidFail = true; paintUnpair(); }

    // A screen reader speaks a line again when its text is written again, also with the same words.
    function say(line, text) { if (line.textContent !== text) line.textContent = text; }

    // Drawn from the state alone, so a redraw of the tab cannot show an armed button as unarmed.
    function paintUnpair() {
      // Without a phone the whole row is away, so that is not asked here.
      const shown = open == null && paired === true;
      if (!shown) disarmUnpair();
      unpairBtn.style.display = shown ? "" : "none";
      unpairBtn.textContent = unpairArm ? "Confirm unpair" : "Unpair";
      unpairBtn.classList.toggle("armed", unpairArm != null);
      unpairBtn.disabled = unpairWait != null;
      unpairError.style.display = shown && unpairDidFail ? "" : "none";
      say(unpairError, unpairDidFail ? UNPAIR_FAILED : "");
    }

    function closeDetail() {
      disarm();
      stopWaiting();
      clearOverlay();
      open = null;
      render();
    }

    function drawOnMap() {
      if (!map.getPane("routes")) { map.createPane("routes"); map.getPane("routes").style.zIndex = 450; }
      const layers = [];
      const route = open.route && open.route.coords && open.route.coords.length >= 2 ? open.route.coords : null;
      // the followed route first, so the walked track draws over it
      // the colour is --accent's value: Leaflet writes it as an SVG attribute, where a CSS variable is not reliable
      if (route) layers.push(global.L.polyline(route.map((c) => [c[1], c[0]]), { pane: "routes", color: "#3b4ad9", weight: 4, opacity: 0.7, dashArray: "6 8", interactive: false }));
      layers.push(global.L.polyline(open.points.map((p) => [p.lat, p.lon]), { pane: "routes", color: "#ff2d55", weight: 4, opacity: 0.95, interactive: false }));
      layers.forEach((l) => l.addTo(map));
      overlay = layers;
      map.fitBounds(layers[layers.length - 1].getBounds(), { padding: [30, 30] });
      if (opts.onShown) opts.onShown();
    }

    function renderDetail() {
      disarm(); // the buttons are rebuilt unarmed, so a pending confirm must not outlive them
      detailEl.textContent = "";
      const s = items.find((x) => x.id === open.id);
      if (!s) { closeDetail(); return; }
      detailEl.appendChild(button("← All activities", "ghost histBack", closeDetail));
      const card = el("div", "card");
      card.appendChild(summaryHead(s));
      card.appendChild(summaryFacts(s));
      if (s.routeId) card.appendChild(el("div", "muted", "Followed a route you planned."));

      const row = el("div", "row");
      const ready = open.points != null && open.points.length > 0;
      const showBtn = button(overlay ? "Hide from map" : "Show on map", "act grow histShow", () => {
        if (overlay) clearOverlay(); else drawOnMap();
        renderDetail();
      });
      showBtn.disabled = !ready;
      row.appendChild(showBtn);

      const delBtn = button("Delete", "ghost grow histDelete", () => {
        if (!armTimer) {
          // First tap arms it; a dialog would block the page.
          delBtn.textContent = "Confirm delete";
          delBtn.classList.add("armed");
          armTimer = global.setTimeout(() => { armTimer = null; delBtn.textContent = "Delete"; delBtn.classList.remove("armed"); }, CONFIRM_MS);
          return;
        }
        if (opts.onDelete(open.id) === false) {
          open.deleteNote = DELETE_OFFLINE;
          renderDetail();
          return;
        }
        closeDetail();
      });
      row.appendChild(delBtn);
      card.appendChild(row);

      if (open.deleteNote) card.appendChild(el("div", "muted", open.deleteNote));
      if (open.points == null) card.appendChild(el("div", "muted", open.trackNote || "Loading the track…"));
      else if (!ready) card.appendChild(el("div", "muted", "This activity recorded no track points."));
      detailEl.appendChild(card);
    }

    // The line is rebuilt each time so Try again never keeps a handler from an earlier state.
    function renderState(inDetail) {
      stateEl.textContent = "";
      stateEl.style.display = !inDetail && state !== "ready" ? "" : "none";
      if (state === "keyLost") {
        stateEl.textContent = "Your history is locked: its key on this phone is gone. Restore a backup to get your walks back.";
      } else if (state === "openFailed") {
        stateEl.appendChild(el("div", null, "Your history could not be opened."));
        stateEl.appendChild(button("Try again", "ghost", () => {
          opts.onRetry();
        }));
      }
    }

    function render() {
      const inDetail = open != null;
      listEl.style.display = inDetail ? "none" : "";
      detailEl.style.display = inDetail ? "" : "none";
      emptyEl.style.display = !inDetail && items.length === 0 && state === "ready" ? "" : "none";
      const showPairing = !inDetail && opts.canPair();
      pairRow.style.display = showPairing ? "" : "none";
      pairHint.textContent = showPairing && paired ? LINK_HINT : "";
      say(pairStatus, paired === null ? "" : paired ? "Your watch is paired." : "No watch is paired.");
      pairBtn.textContent = paired ? "Pair again" : "Pair watch";
      paintUnpair();
      if (stateEl) renderState(inDetail);
      if (unreadableEl) {
        unreadableEl.style.display = !inDetail && unreadable > 0 ? "" : "none";
        unreadableEl.textContent = unreadable === 1 ? "1 walk could not be read." : unreadable + " walks could not be read.";
      }
      if (stuckEl) {
        stuckEl.style.display = !inDetail && stuck > 0 ? "" : "none";
        stuckEl.textContent = (stuck === 1 ? "1 walk is" : stuck + " walks are") + " saved, but the phone could not clear " + (stuck === 1 ? "its" : "their") + " waiting copy. Nothing is lost; it tries again each time.";
      }
      if (inDetail) { renderDetail(); return; }
      listEl.textContent = "";
      items.forEach((s) => {
        const card = el("div", "histCard");
        card.setAttribute("role", "button");
        card.tabIndex = 0;
        card.dataset.id = s.id;
        card.appendChild(summaryHead(s));
        card.appendChild(summaryFacts(s));
        const pick = () => openCard(s.id);
        card.addEventListener("click", pick);
        card.addEventListener("keydown", (e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); pick(); } });
        listEl.appendChild(card);
      });
    }

    // Replaces "Loading the track…" with why no track is coming; ignored once points arrived or the card moved on.
    function noteTrack(activityId, note) {
      if (!open || open.id !== activityId || open.points != null) return;
      stopWaiting();
      open.trackNote = note;
      renderDetail();
    }

    function openCard(id) {
      disarm();
      stopWaiting();
      clearOverlay();
      open = { id, points: null, route: null, trackNote: null, deleteNote: null };
      render();
      let asked;
      try {
        asked = opts.onNeedTrack(id);
      } catch (e) {
        console.error("crossfog: could not ask the phone for a track", e instanceof Error ? e.name : typeof e);
        noteTrack(id, TRACK_NOTES.timeout);
        return;
      }
      if (asked === false) { noteTrack(id, TRACK_NOTES.offline); return; }
      trackTimer = global.setTimeout(() => { trackTimer = null; noteTrack(id, TRACK_NOTES.timeout); }, REPLY_TIMEOUT_MS);
    }

    pairBtn.addEventListener("click", () => {
      disarmUnpair();
      unpairDidFail = false;
      paintUnpair();
      opts.onPair();
    });
    unpairBtn.addEventListener("click", () => {
      if (!unpairArm) {
        unpairDidFail = false;
        unpairArm = global.setTimeout(() => { unpairArm = null; paintUnpair(); }, CONFIRM_MS);
        paintUnpair();
        return;
      }
      disarmUnpair();
      // The line is of the attempt before this one.
      unpairDidFail = false;
      // Before the call, so an answer that comes inside it is not waited for.
      unpairWait = global.setTimeout(() => { unpairWait = null; failUnpair(); }, REPLY_TIMEOUT_MS);
      paintUnpair();
      try {
        opts.onUnpair();
      } catch (e) {
        console.error("crossfog: could not ask the phone to unpair", e instanceof Error ? e.name : typeof e);
        failUnpair();
      }
    });

    return {
      // Newest first, whatever order the phone sends.
      setActivities(list) {
        items = list.slice().sort((a, b) => Date.parse(b.startedAt) - Date.parse(a.startedAt));
        if (open && !items.some((x) => x.id === open.id)) { disarm(); stopWaiting(); clearOverlay(); open = null; }
        render();
      },
      // A track that comes after the timeout still shows.
      setTrack(activityId, points, route) {
        if (!open || open.id !== activityId) return;
        stopWaiting();
        open.points = points;
        open.route = route || null;
        renderDetail();
      },
      // The phone's answer to a needTrack it has no track for; reason is notFound or readFailed.
      trackUnavailable(activityId, reason) { noteTrack(activityId, TRACK_NOTES[reason] || TRACK_NOTES.readFailed); },
      // Walks the watch handed over that the phone keeps but cannot read; 0 hides the line.
      setUnreadable(count) { unreadable = count; render(); },
      setStuck(count) { stuck = count; render(); },
      setState(next) { state = next; render(); },
      setPaired(next) {
        paired = next;
        disarmUnpair();
        // Not paired is what an unpair asks for, also one whose answer was lost or said that it failed.
        if (!paired) { stopUnpairWait(); unpairDidFail = false; }
        render();
      },
      // The phone's answer to an unpair it could not do. With nothing paired there is nothing to say of it.
      unpairFailed() { if (paired) failUnpair(); },
      // Card text formats distances and paces in the chosen units, so a toggle needs a re-render.
      refresh() { render(); },
    };
  }

  // ----- Send to watch -------------------------------------------------------------
  const STATUS_TEXT = { waiting: "Queued for the watch", onWatch: "On the watch", failed: "Could not send" };

  // opts: { button, chip, hint, getRecord() -> RouteRecord | null, hasRoute() -> boolean, revision() -> number,
  //         contentHash(gpx) -> string, send(record), canSend() }
  // hasRoute is the cheap "is there something to send" (getRecord builds the whole GPX); revision moves
  // whenever the route may have changed. The chip speaks for the route as it was when sent: an edit or a
  // clear blanks it, and a status for any other route is ignored.
  // A route keeps its id through edits, so the id alone cannot tell the send a status answers. The record
  // sent carries `revision`, the SHA-256 of its GPX (contentHash), the phone checks it against its own and
  // puts it on every status; a status whose revision is not this send's is ignored, so a late answer for v1
  // cannot say "On the watch" for v2. A status with no revision (a build from before revisions) is matched
  // by route id alone, as it was.
  function createSendControl(opts) {
    const btn = opts.button, chip = opts.chip, hint = opts.hint;
    let sent = null; // { id, revision, hash } of the record last sent: the route's change counter and the hash of its GPX
    let state = null; // waiting | onWatch | failed, for `sent`
    let why = null; // the phone's own words for a failure, when it sent any
    let paired = null;
    let unsent = 0; // routes the phone had to drop, until the user sends again
    let replyTimer = null;

    // A record that cannot be built (no crypto, a bad route) leaves the button off; it must not break the route UI that called update().
    function record() {
      try { return opts.getRecord(); }
      catch (e) { console.error("crossfog: could not build the route record"); return null; }
    }
    function hasRoute() {
      try { return !!opts.hasRoute(); }
      catch (e) { console.error("crossfog: could not check the route"); return false; }
    }
    function currentIs() { return sent != null && hasRoute() && opts.revision() === sent.revision; }
    function paint() {
      btn.disabled = !(opts.canSend() && hasRoute());
      // A route's own status outranks the line about routes lost earlier, which outranks "Not paired":
      // the user has to send those routes again whether or not the watch is paired.
      chip.textContent = state ? (state === "failed" && why) || STATUS_TEXT[state] : unsent > 0 ? unsentText(unsent) : paired === false ? "Not paired" : "";
      hint.textContent = state === "waiting" ? LINK_HINT : "";
    }
    function unsentText(n) {
      return n === 1 ? "A route could not be sent. Send it again." : n + " routes could not be sent. Send them again.";
    }

    btn.addEventListener("click", () => {
      const rec = record();
      if (!rec || !opts.canSend()) return;
      state = null;
      why = null;
      unsent = 0;
      if (replyTimer) global.clearTimeout(replyTimer);
      replyTimer = null;
      let hash = null;
      try {
        hash = opts.contentHash(rec.gpx);
        sent = { id: rec.id, revision: opts.revision(), hash };
        opts.send({ ...rec, revision: hash });
        // No answer at all means the phone never took the route; a "waiting" answer is not timed out, as the watch may connect much later.
        replyTimer = global.setTimeout(() => {
          replyTimer = null;
          if (state === null && currentIs()) { state = "failed"; paint(); }
        }, REPLY_TIMEOUT_MS);
      } catch (e) {
        console.error("crossfog: could not hand the route to the phone", e instanceof Error ? e.name : typeof e);
        // This tap owns the failure, whether the hash or the send threw: an earlier send's `sent` must not stay.
        sent = { id: rec.id, revision: opts.revision(), hash };
        state = "failed";
      }
      paint();
    });

    return {
      // The route changed (or went away).
      update() {
        if (state && !currentIs()) { sent = null; state = null; why = null; }
        paint();
      },
      routeStatus(msg) {
        if (!sent || msg.routeId !== sent.id || !STATUS_TEXT[msg.state] || !currentIs()) return;
        if (msg.revision != null && msg.revision !== sent.hash) return;
        state = msg.state;
        // Fixed text from the phone; ignored unless it is a non-empty string.
        why = msg.state === "failed" && typeof msg.why === "string" && msg.why ? msg.why : null;
        paint();
      },
      linkStatus(msg) {
        paired = msg.paired;
        // Only a whole count above zero: a later status without one keeps what the user has not acted on.
        if (Number.isInteger(msg.unsentRoutes) && msg.unsentRoutes > 0) unsent += msg.unsentRoutes;
        paint();
      },
    };
  }

  // Finds the tab's elements and connects them to the phone. `phone()` returns window.crossfog or null:
  // that object is installed after this file has run, so it is looked up at each use.
  // opts: { doc, map, getUnits(), getRecord(), hasRoute(), revision(), phone(), onShown() }
  function install(opts) {
    const doc = opts.doc, phone = opts.phone;
    const panel = create({
      root: doc.getElementById("historyPane"), map: opts.map, getUnits: opts.getUnits, onShown: opts.onShown,
      onNeedTrack: (id) => { const p = phone(); if (!p) return false; p.needTrack(id); return true; },
      onDelete: (id) => { const p = phone(); if (!p) return false; p.deleteActivity(id); return true; },
      onRetry: () => { const p = phone(); if (p && p.retryHistory) p.retryHistory(); },
      canPair: () => phone() != null,
      onPair: () => { const p = phone(); if (p) p.openPairing(); },
      onUnpair: () => { const p = phone(); if (p) p.unpair(); }
    });
    // The pairing row shows only with a phone, which is there once the page has loaded.
    global.addEventListener("load", () => panel.refresh());
    const send = createSendControl({
      button: doc.getElementById("sendWatch"), chip: doc.getElementById("sendStatus"), hint: doc.getElementById("sendHint"),
      getRecord: opts.getRecord, hasRoute: opts.hasRoute, revision: opts.revision,
      contentHash: (gpx) => global.Sha256.hex(gpx),
      canSend: () => phone() != null,
      send: (record) => phone().sendRoute(record)
    });
    // Both speak of the pairing: the chip beside Send, and the row above the walks.
    const linkStatus = (msg) => { send.linkStatus(msg); panel.setPaired(msg.paired); };
    return { panel, send, linkStatus };
  }

  global.HistoryPanel = { REPLY_TIMEOUT_MS, install, create, createSendControl, formatDuration, formatDistance, paceSecondsPerKm, formatPace, formatStart, statLines };
})(window);
