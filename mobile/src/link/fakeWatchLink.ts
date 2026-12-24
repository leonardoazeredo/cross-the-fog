import { z } from "zod";
import type { RouteRecord } from "../bridge/protocol.js";
import {
  type ActivityOffer,
  type LinkStatus,
  PairError,
  type PairFailure,
  type PendingActivity,
  type WatchLink,
  type WatchLinkEvents,
} from "./types.js";

export interface FakeWatchLink extends WatchLink {
  /** The watch handed an activity to the phone's staging store. */
  stage(offer: ActivityOffer): void;
  /**
   * Counts one staged item the native side cannot read, as after a lost staging alias. It is never
   * listed; `id` only lets `release` drop it.
   */
  stageUnreadable(id: string): void;
  /** A queued route the native side could not read; `discardUnreadableRoutes` removes and counts it. */
  stageUnreadableRoute(id: string): void;
  setStatus(status: LinkStatus): void;
  /** The next `pair` rejects with this reason and changes nothing; the one after it succeeds again. */
  failNextPair(reason: PairFailure): void;
  /** The watch saved a queued route; without `revision` it speaks like a watch that sends none. */
  confirmRoute(routeId: string, revision?: string): void;
  /** The phone gave up on a queued route and moved it out of the queue; it leaves `queued()`. */
  setRouteAside(routeId: string, revision?: string): void;
  /** The latest route queued under each id; `confirmRoute` does not remove it. */
  queued(): RouteRecord[];
  /** Every UUID passed to `release`, in order, known or not; a malformed id is refused and not recorded. */
  released(): string[];
}

type Listeners = { [E in keyof WatchLinkEvents]: Set<(payload: WatchLinkEvents[E]) => void> };

export function createFakeWatchLink(): FakeWatchLink {
  const staged = new Map<string, ActivityOffer>();
  const unreadable = new Set<string>();
  const unreadableRoutes = new Set<string>();
  const routes = new Map<string, RouteRecord>();
  const releasedIds: string[] = [];
  let currentStatus: LinkStatus = { paired: false, reachable: false };
  let nextPairFailure: PairFailure | null = null;
  const listeners: Listeners = {
    activityStaged: new Set(),
    linkStatus: new Set(),
    routeSaved: new Set(),
    routeSetAside: new Set(),
  };

  function emit<E extends keyof WatchLinkEvents>(event: E, payload: WatchLinkEvents[E]) {
    for (const fn of [...listeners[event]]) fn(payload);
  }

  // Copies throughout, so a caller cannot change what the next call returns.
  const withoutFile = ({
    activityId,
    routeId,
    encoderVersion,
  }: ActivityOffer): PendingActivity => ({
    activityId,
    ...(routeId === undefined ? {} : { routeId }),
    encoderVersion,
  });

  return {
    async pair() {
      const reason = nextPairFailure;
      nextPairFailure = null;
      if (reason) throw new PairError(reason);
      currentStatus = { paired: true, reachable: false };
      emit("linkStatus", { ...currentStatus });
    },
    // A pairing here is over at once, so there is never one to end.
    async cancelPair() {},
    async unpair() {
      currentStatus = { paired: false, reachable: false };
      emit("linkStatus", { ...currentStatus });
    },
    async status() {
      return { ...currentStatus };
    },
    async queueRoute(route) {
      routes.set(route.id, structuredClone(route));
    },
    async pendingActivities() {
      return [...staged.values()].map(withoutFile);
    },
    async unreadableActivities() {
      return unreadable.size;
    },
    async discardUnreadableRoutes() {
      const removed = unreadableRoutes.size;
      unreadableRoutes.clear();
      return removed;
    },
    async readActivity(id) {
      const offer = staged.get(id);
      if (!offer) throw new Error("activity is not staged");
      return { ...offer };
    },
    async release(id) {
      // The native side answers ERR_INVALID_ID for an id that is not a UUID (it also refuses the nil
      // and max UUIDs, which this lets through); a flow that passes a bad id must fail here too.
      if (!z.uuid().safeParse(id).success) throw new Error("invalid id");
      releasedIds.push(id);
      staged.delete(id);
      unreadable.delete(id);
    },
    on(event, fn) {
      const set = listeners[event] as Set<typeof fn>;
      set.add(fn);
      return () => {
        set.delete(fn);
      };
    },
    stage(offer) {
      staged.set(offer.activityId, { ...offer });
      emit("activityStaged", { activityId: offer.activityId });
    },
    stageUnreadable(id) {
      unreadable.add(id);
    },
    stageUnreadableRoute(id) {
      unreadableRoutes.add(id);
    },
    failNextPair(reason) {
      nextPairFailure = reason;
    },
    setStatus(status) {
      currentStatus = { ...status };
      emit("linkStatus", { ...currentStatus });
    },
    confirmRoute(routeId, revision) {
      if (!routes.has(routeId)) throw new Error("route is not queued");
      emit("routeSaved", { routeId, ...(revision === undefined ? {} : { revision }) });
    },
    setRouteAside(routeId, revision) {
      if (!routes.delete(routeId)) throw new Error("route is not queued");
      emit("routeSetAside", { routeId, ...(revision === undefined ? {} : { revision }) });
    },
    queued: () => [...routes.values()].map((r) => structuredClone(r)),
    released: () => [...releasedIds],
  };
}
