// routeWaypoints for the route tool: pins -> street tiles around each leg -> LocalRouter -> heights ->
// estimates. Nothing here talks to a routing service; the only requests are the street and elevation
// tile fetches the injected sources make.
import { LocalRouter } from "./router.ts";
import { sortOutcome } from "./streetDownload.ts";
import { HOLD_AS } from "./streetGrid.ts";

const PAD_M = 1000; // streets are fetched this far around each leg, so a detour past a pin has data
const KY = 110540; // metres per degree of latitude, as the planner uses
const MAX_LEG_M = 30000; // as Suggest's A-to-B cap: farther apart needs a street download past what we allow
const NO_STREETS = { error: true, why: { reason: "no-street-data" } };
const INTERNAL = { error: true, why: { reason: "internal" } };
const SUPERSEDED = { error: true, why: { reason: "superseded" } };
const TOO_FAR = { error: true, why: { reason: "too-far" } };
let warnedHeights = false;

function legM(a: any, b: any) {
  const kx = 111320 * Math.cos((((a.lat + b.lat) / 2) * Math.PI) / 180);
  return Math.hypot((a.lng - b.lng) * kx, (a.lat - b.lat) * KY);
}

// The padded rect of one leg: both pins plus PAD_M on every side.
function legRect(a: any, b: any) {
  const s = Math.min(a.lat, b.lat),
    n = Math.max(a.lat, b.lat);
  const kx = 111320 * Math.cos((Math.max(Math.abs(s), Math.abs(n)) * Math.PI) / 180);
  return {
    s: s - PAD_M / KY,
    n: n + PAD_M / KY,
    w: Math.min(a.lng, b.lng) - PAD_M / kx,
    e: Math.max(a.lng, b.lng) + PAD_M / kx,
  };
}

// What the router needs from its sources; the shapes are the ones the callers pass and are not restated here.
// biome-ignore lint/suspicious/noExplicitAny: injected sources, typed by their own modules
type Deps = { streets: any; streetGraph: () => any; elevation: any; estimates: any };

// streets: StreetIndex (ensureRects); streetGraph() -> GraphPlanner|null; elevation:
// {elevationAt}; estimates: Estimates.
export function create({ streets, streetGraph, elevation, estimates }: Deps) {
  // points: [{lat, lng}] (at least two);
  // onProgress({done, total, waitUntil?}) hears the street download, if one is needed; stale()
  // true means a newer request or a grab of the route line replaced this one, so the download asks
  // for nothing further.
  // -> {coords, stats: {km, seconds, ascent, descent}} or {error: true, why}
  return async function routeWaypoints(points: any, onProgress: any, stale: any) {
    const rects: ReturnType<typeof legRect>[] = [];
    for (let i = 1; i < points.length; i++) {
      if (legM(points[i - 1], points[i]) > MAX_LEG_M) return TOO_FAR;
      rects.push(legRect(points[i - 1], points[i]));
    }
    // a failed download logs its reason, a bug its class, never a message: messages name tiles
    const out = await sortOutcome(
      () => streets.ensureRects(rects, { onProgress, stale, holdAs: HOLD_AS.route }),
      stale,
    );
    switch (out.kind) {
      case "superseded":
        return SUPERSEDED; // replaced by a newer request, which route.js ignores; nothing to log
      case "bug": {
        // a bug is logged even when the request is stale: staleness only keeps it from being shown
        const e = out.error as { name?: string } | null;
        console.error("[route] reading streets threw", e && e.name);
        return out.stale ? SUPERSEDED : INTERNAL;
      }
      case "failed":
        console.warn("[route] streets unavailable", out.facts.reason);
        return { error: true, why: { reason: "streets-fetch", download: out.facts } };
      default:
    }
    const planner = streetGraph();
    if (!planner) return NO_STREETS;
    const router = new (LocalRouter as unknown as new (p: unknown) => any)(planner);
    const route = router.route(points);
    if (!route) return { error: true, why: router.explain(points) };

    // a failed height lookup leaves the line without heights rather than failing the route
    let heights: unknown;
    try {
      heights = await elevation.elevationAt(route.coords);
    } catch (e: any) {
      // tile failures are warned inside the elevation source; this is anything else, once
      if (!warnedHeights) {
        warnedHeights = true;
        console.warn("[route] heights unavailable", e && e.name);
      }
      heights = [];
    }
    const est = estimates.estimate(route.coords, heights);
    // no height arrived: keep the 2D route.coords (routeStats gives the null climb), not heights that claim flat ground
    return {
      coords: est.elevationKnown > 0 ? est.coords : route.coords,
      stats: estimates.routeStats(est),
    };
  };
}

// What the page's `window.RouteLocal` is.
export const RouteLocal = { create };
