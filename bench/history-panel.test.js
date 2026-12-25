// HistoryPanel's pure helpers (how an activity summary reads on a card) and the Send button's chip,
// over a stand-in button; no DOM, no network.
//   node bench/history-panel.test.js
"use strict";
const assert = require("node:assert/strict");
global.window = global;
require("../app/src/history.js");
const { formatDuration, formatDistance, paceSecondsPerKm, formatPace, statLines, formatStart } = global.HistoryPanel;

// duration
{
  assert.equal(formatDuration(3725), "1 h 02 min");
  assert.equal(formatDuration(3600), "1 h 00 min");
  assert.equal(formatDuration(3599.7), "1 h 00 min", "rounds to the minute, carrying into the hour");
  assert.equal(formatDuration(2700), "45 min");
  assert.equal(formatDuration(59), "59 s");
  assert.equal(formatDuration(0), "0 s");
  assert.equal(formatDuration(-5), "0 s", "a negative duration never prints a minus");
  assert.equal(formatDuration(NaN), "–", "a missing figure prints a dash");
}

// distance
{
  assert.equal(formatDistance(4321, "metric"), "4.3 km");
  assert.equal(formatDistance(1000, "metric"), "1.0 km");
  assert.equal(formatDistance(850, "metric"), "850 m");
  assert.equal(formatDistance(4321, "imperial"), "2.7 mi");
  assert.equal(formatDistance(80, "imperial"), "262 ft");
  assert.equal(formatDistance(0, "metric"), "0 m");
}

// pace
{
  assert.equal(paceSecondsPerKm(5000, 1800), 360);
  assert.equal(paceSecondsPerKm(50, 600), null, "too short a distance for a pace");
  assert.equal(paceSecondsPerKm(5000, 0), null);
  assert.equal(formatPace(360, "metric"), "6:00 /km");
  assert.equal(formatPace(372, "metric"), "6:12 /km");
  assert.equal(formatPace(360, "imperial"), "9:39 /mi");
  assert.equal(formatPace(null, "metric"), null);
}

// start time
{
  const s = formatStart("2026-03-03T10:05:00Z", "en-GB", "UTC");
  assert.match(s, /2026/);
  assert.match(s, /10:05/);
  assert.equal(formatStart("not a date"), "", "an unreadable date prints nothing");
}

// the lines under a card's title
{
  const base = { id: "11111111-1111-4111-8111-111111111111", startedAt: "2026-03-03T10:00:00Z", endedAt: "2026-03-03T11:02:05Z" };
  const full = { ...base, stats: { durationS: 3725, distanceM: 4321, paceSPerKm: 862, steps: 5400, heartRateAvg: 112.4, heartRateMax: 141 } };
  assert.deepEqual(statLines(full, "metric"), ["4.3 km", "1 h 02 min", "14:22 /km", "5400 steps", "♥ 112 avg · 141 max"]);

  const noSteps = { ...base, stats: { durationS: 1800, distanceM: 5000 } };
  const lines = statLines(noSteps, "metric");
  assert.deepEqual(lines, ["5.0 km", "30 min", "6:00 /km"], "pace falls back to distance over duration");
  assert.ok(!lines.some((l) => /steps/.test(l)), "no steps line without steps");
  assert.ok(!lines.some((l) => /♥/.test(l)), "no heart line without heart rate");

  const noPace = { ...base, stats: { durationS: 600, distanceM: 40 } };
  assert.deepEqual(statLines(noPace, "imperial"), ["131 ft", "10 min"], "less ground than the minimum for a pace has none");

  const skipped = { ...base, stats: { durationS: 1800, distanceM: 5000, skippedPoints: 1 } };
  assert.equal(statLines(skipped, "metric").at(-1), "1 point skipped");
  assert.equal(statLines({ ...base, stats: { ...skipped.stats, skippedPoints: 3 } }, "metric").at(-1), "3 points skipped");
  assert.ok(!statLines({ ...base, stats: { ...skipped.stats, skippedPoints: 0 } }, "metric").some((l) => /skipped/.test(l)), "no line for none");

  const onlyAvg = { ...base, stats: { durationS: 1800, distanceM: 5000, heartRateAvg: 98 } };
  assert.ok(statLines(onlyAvg, "metric").includes("♥ 98 avg"), "heart rate with only an average");
}

// Send to watch: the chip never stays blank after a tap the phone did not take or never answered
{
  const { createSendControl, REPLY_TIMEOUT_MS } = global.HistoryPanel;
  assert.ok(REPLY_TIMEOUT_MS > 0);
  const timers = [];
  const realSetTimeout = global.setTimeout, realClearTimeout = global.clearTimeout, realError = console.error;
  global.setTimeout = (fn, ms) => { timers.push({ fn, ms, live: true }); return timers.length; };
  global.clearTimeout = (h) => { if (timers[h - 1]) timers[h - 1].live = false; };
  const fire = () => timers.splice(0).forEach((t) => { if (t.live) t.fn(); });
  function control(send) {
    let onClick = null;
    const btn = { disabled: true, addEventListener: (_, fn) => { onClick = fn; } }, chip = { textContent: "" }, hint = { textContent: "" };
    const route = { has: true, revision: 1, gpx: "<gpx/>" };
    const sentRecords = [];
    const ctl = createSendControl({
      button: btn, chip, hint, getRecord: () => ({ id: "r1", gpx: route.gpx }), hasRoute: () => route.has, revision: () => route.revision, canSend: () => true,
      // stands in for Sha256.hex: any pure function of the text shows the chip comparing contents
      contentHash: (text) => "hash:" + text,
      send: (rec) => { sentRecords.push(rec); send(rec); }
    });
    return { ctl, chip, hint, btn, route, sentRecords, tap: () => onClick() };
  }
  try {
    const errors = [];
    console.error = (...a) => errors.push(a.join(" "));
    const thrown = control(() => { throw new TypeError("bridge gone"); });
    thrown.tap();
    assert.equal(thrown.chip.textContent, "Could not send", "a send that throws reads as failed");
    assert.ok(errors.some((e) => /TypeError/.test(e)), "the error class is logged");

    const silent = control(() => {});
    silent.tap();
    assert.equal(silent.chip.textContent, "");
    assert.ok(timers.some((t) => t.live && t.ms === REPLY_TIMEOUT_MS), "the tap starts the reply timeout");
    fire();
    assert.equal(silent.chip.textContent, "Could not send", "no answer from the phone reads as failed");

    const answered = control(() => {});
    answered.tap();
    answered.ctl.routeStatus({ routeId: "r1", state: "waiting" });
    fire();
    assert.equal(answered.chip.textContent, "Queued for the watch", "an answered send is never timed out");
    assert.equal(answered.hint.textContent, "Walks and routes move while this app and the watch app are both open, on the same Wi-Fi.", "a route that waits says when it moves");
    answered.route.revision++;
    answered.ctl.update();
    assert.equal(answered.hint.textContent, "", "an edit takes the hint away with the chip");

    // routes the phone had to drop: the line shows when no route state does, outranks "Not paired" and is
    // outranked by the status of a route that was sent; sending again clears it
    const lost = control(() => {});
    lost.ctl.linkStatus({ paired: false, reachable: false });
    assert.equal(lost.chip.textContent, "Not paired");
    lost.ctl.linkStatus({ paired: false, reachable: false, unsentRoutes: 1 });
    assert.equal(lost.chip.textContent, "A route could not be sent. Send it again.");
    lost.ctl.linkStatus({ paired: true, reachable: false });
    assert.equal(lost.chip.textContent, "A route could not be sent. Send it again.", "a later status without the count keeps the line");
    lost.ctl.linkStatus({ paired: true, reachable: false, unsentRoutes: 2 });
    assert.equal(lost.chip.textContent, "3 routes could not be sent. Send them again.", "counts add up until the user sends again");
    lost.tap();
    assert.equal(lost.chip.textContent, "", "sending again clears the line");
    lost.ctl.routeStatus({ routeId: "r1", state: "waiting" });
    assert.equal(lost.chip.textContent, "Queued for the watch");
    lost.ctl.linkStatus({ paired: true, reachable: false, unsentRoutes: 1 });
    assert.equal(lost.chip.textContent, "Queued for the watch", "a route's own status outranks the line");
    lost.ctl.linkStatus({ paired: true, reachable: false, unsentRoutes: 0 });
    lost.ctl.linkStatus({ paired: true, reachable: false, unsentRoutes: -4 });
    lost.ctl.linkStatus({ paired: true, reachable: false, unsentRoutes: "2" });
    lost.route.revision++;
    lost.ctl.update();
    assert.equal(lost.chip.textContent, "A route could not be sent. Send it again.", "an edit blanks the route's status and the line shows again, once; zero, negative and text counts add nothing");

    // The revision is the hash of the GPX of this send, so a late answer for an earlier send of the same
    // route id (edited and sent again) cannot say "On the watch" for the new one.
    const sendTwice = control(() => {});
    sendTwice.tap();
    assert.equal(sendTwice.sentRecords[0].revision, "hash:<gpx/>", "the record carries the hash of its GPX");
    assert.equal(sendTwice.sentRecords[0].gpx, "<gpx/>");
    sendTwice.ctl.routeStatus({ routeId: "r1", state: "waiting", revision: "hash:<gpx/>" });
    assert.equal(sendTwice.chip.textContent, "Queued for the watch");
    sendTwice.route.gpx = "<gpx v='2'/>"; sendTwice.route.revision++;
    sendTwice.ctl.update();
    assert.equal(sendTwice.chip.textContent, "", "an edit blanks the chip");
    sendTwice.tap();
    assert.equal(sendTwice.sentRecords[1].revision, "hash:<gpx v='2'/>");
    sendTwice.ctl.routeStatus({ routeId: "r1", state: "onWatch", revision: "hash:<gpx/>" });
    assert.equal(sendTwice.chip.textContent, "", "a late answer for v1 before the phone has answered v2 is ignored");
    sendTwice.ctl.routeStatus({ routeId: "r1", state: "waiting", revision: "hash:<gpx v='2'/>" });
    sendTwice.ctl.routeStatus({ routeId: "r1", state: "onWatch", revision: "hash:<gpx/>" });
    assert.equal(sendTwice.chip.textContent, "Queued for the watch", "a late onWatch for v1 does not say On the watch once v2 is waiting");
    sendTwice.ctl.routeStatus({ routeId: "r1", state: "failed", revision: "hash:<gpx/>" });
    assert.equal(sendTwice.chip.textContent, "Queued for the watch", "nor does a late failure of v1");
    sendTwice.ctl.routeStatus({ routeId: "r1", state: "onWatch", revision: "hash:<gpx v='2'/>" });
    assert.equal(sendTwice.chip.textContent, "On the watch", "the answer for v2 does");

    // The phone refuses a send whose revision is not the hash of its GPX with a failure that carries the page's
    // own revision, so the refusal shows at once instead of after the reply timeout.
    const refused = control(() => {});
    refused.tap();
    refused.ctl.routeStatus({ routeId: "r1", state: "failed", revision: refused.sentRecords[0].revision });
    assert.equal(refused.chip.textContent, "Could not send");

    // A failure that says why (the phone's staging key cannot be used) shows that text in place of the
    // general line; a why that is not a non-empty string, or a status that is not a failure, does not.
    const WHY = "The phone's transfer key can't be used. Nothing was deleted.";
    const why = control(() => {});
    why.tap();
    why.ctl.routeStatus({ routeId: "r1", state: "failed", why: WHY, revision: why.sentRecords[0].revision });
    assert.equal(why.chip.textContent, WHY, "a failure shows its reason");
    for (const odd of ["", 5, null, {}]) {
      const o = control(() => {});
      o.tap();
      o.ctl.routeStatus({ routeId: "r1", state: "failed", why: odd, revision: o.sentRecords[0].revision });
      assert.equal(o.chip.textContent, "Could not send", "a reason that is no text is ignored");
    }
    const ok = control(() => {});
    ok.tap();
    ok.ctl.routeStatus({ routeId: "r1", state: "onWatch", why: WHY, revision: ok.sentRecords[0].revision });
    assert.equal(ok.chip.textContent, "On the watch", "only a failure shows a reason");
    why.ctl.routeStatus({ routeId: "r1", state: "waiting", revision: why.sentRecords[0].revision });
    assert.equal(why.chip.textContent, "Queued for the watch", "a later status drops the reason");
    why.ctl.routeStatus({ routeId: "r1", state: "failed", revision: why.sentRecords[0].revision });
    assert.equal(why.chip.textContent, "Could not send", "a later failure without a reason does not bring the old one back");
    // A reason belongs to the send it answered: a new tap that then gets no answer reads as the general line.
    const again = control(() => {});
    again.tap();
    again.ctl.routeStatus({ routeId: "r1", state: "failed", why: WHY, revision: again.sentRecords[0].revision });
    again.tap();
    fire();
    assert.equal(again.chip.textContent, "Could not send", "the reason of an earlier send is not shown for the next");

    // A hash that cannot be computed reads as a failed send, logs only the class and never throws from the tap.
    const brokenCtl = (() => {
      let onClick = null;
      const btn = { disabled: true, addEventListener: (_, fn) => { onClick = fn; } }, chip = { textContent: "" }, hint = { textContent: "" };
      createSendControl({
        button: btn, chip, hint, getRecord: () => ({ id: "r1", gpx: "<gpx/>" }), hasRoute: () => true, revision: () => 1, canSend: () => true,
        contentHash: () => { throw new TypeError("no digest"); }, send: () => { throw new Error("send must not run"); }
      });
      return { chip, tap: () => onClick() };
    })();
    // a hash that fails on a later tap does not leave the earlier send as the one the chip speaks for
    const later = (() => {
      let onClick = null, fail = false;
      const btn = { disabled: true, addEventListener: (_, fn) => { onClick = fn; } }, chip = { textContent: "" }, hint = { textContent: "" };
      const route = { revision: 1 };
      const ctl = createSendControl({
        button: btn, chip, hint, getRecord: () => ({ id: "r1", gpx: "<gpx v" + route.revision + "/>" }), hasRoute: () => true, revision: () => route.revision, canSend: () => true,
        contentHash: (text) => { if (fail) throw new TypeError("no digest"); return "hash:" + text; }, send: () => {}
      });
      return { ctl, chip, route, tap: () => onClick(), failNext: () => { fail = true; } };
    })();
    later.tap();
    later.route.revision++;
    later.failNext();
    later.tap();
    assert.equal(later.chip.textContent, "Could not send");
    later.ctl.update();
    assert.equal(later.chip.textContent, "Could not send", "a refresh with no further edit keeps the failure of this tap");

    errors.length = 0;
    brokenCtl.chip.textContent = "On the watch";
    brokenCtl.tap();
    assert.equal(brokenCtl.chip.textContent, "Could not send");
    assert.ok(errors.some((e) => /TypeError/.test(e)) && !errors.some((e) => /no digest/.test(e)), "the class is logged, not the message");

    // A status with no revision (a phone or watch build from before revisions) is matched by route id alone,
    // as it was; a revision that is present must match, whatever its shape.
    const legacy = control(() => {});
    legacy.tap();
    legacy.ctl.routeStatus({ routeId: "r1", state: "onWatch" });
    assert.equal(legacy.chip.textContent, "On the watch", "no revision: accepted by id");
    const odd = control(() => {});
    odd.tap();
    for (const revision of ["", "x", 5, {}]) odd.ctl.routeStatus({ routeId: "r1", state: "onWatch", revision });
    assert.equal(odd.chip.textContent, "", "a revision that is present and not this send's is ignored");
    odd.ctl.routeStatus({ routeId: "r1", state: "onWatch", revision: null });
    assert.equal(odd.chip.textContent, "On the watch", "null reads as absent, like JSON null for any optional field");

    // the button follows hasRoute without building a record; an edit (a new revision) blanks the chip
    const edited = control(() => {});
    edited.ctl.update();
    assert.equal(edited.btn.disabled, false);
    edited.tap();
    edited.ctl.routeStatus({ routeId: "r1", state: "onWatch" });
    assert.equal(edited.chip.textContent, "On the watch");
    edited.route.revision++;
    edited.ctl.update();
    assert.equal(edited.chip.textContent, "", "an edit blanks the chip");
    edited.ctl.routeStatus({ routeId: "r1", state: "onWatch" });
    assert.equal(edited.chip.textContent, "", "a status for the route as it was is ignored");
    edited.route.has = false;
    edited.ctl.update();
    assert.equal(edited.btn.disabled, true);
  } finally {
    global.setTimeout = realSetTimeout; global.clearTimeout = realClearTimeout; console.error = realError;
  }
}

console.log("history-panel.test.js ok");
