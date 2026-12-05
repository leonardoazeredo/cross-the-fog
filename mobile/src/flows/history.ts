import { activitySummary } from "../bridge/messages.js";
import { type NativeToWeb, type RouteRecord, TRACK_CHUNK_POINTS } from "../bridge/protocol.js";
import { COPY } from "../copy.js";
import { HistoryKeyLostError, HistoryOpenFailedError } from "../db/openHistory.js";
import type { ActivityStore, RouteStore } from "../history/types.js";
import { warnClass } from "./warn.js";

export interface HistoryDeps {
  activities: Pick<ActivityStore, "listReadable" | "get" | "delete">;
  routes: Pick<RouteStore, "get">;
  send(msg: NativeToWeb): void;
  /** How many stored walks the last list could not read; called after each list that got an answer. */
  onUnreadable?(count: number): void;
}

export interface HistoryFlow {
  /**
   * Sends the activity summaries, newest first, or a notice that the page's list is out of date (nothing while
   * the key is lost: the startup alert already says so). Never rejects.
   */
  publish(): Promise<void>;
  /** Sends one activity's track in chunks, or `trackUnavailable` when the activity is gone or cannot be read. Never rejects. */
  needTrack(id: string): Promise<void>;
  /** Deletes the activity, then publishes the rest. Never rejects. */
  deleteActivity(id: string): Promise<void>;
}

const warn = (what: string, e: unknown) => warnClass("history", what, e);

export function createHistoryFlow(deps: HistoryDeps): HistoryFlow {
  const { activities, routes, send } = deps;

  async function publish(): Promise<void> {
    let items: Awaited<ReturnType<typeof activities.listReadable>>["items"];
    let unreadable: number;
    try {
      const read = await activities.listReadable();
      items = read.items;
      unreadable = read.unreadable;
    } catch (e) {
      warn("could not list the activities", e);
      // The page keeps the last list it was sent, which after a delete still shows the deleted row.
      // A lost key and a database that did not open were already announced by the startup alert, and every page
      // load would repeat the notice. A list that fails on an open database still gets it.
      if (!(e instanceof HistoryKeyLostError || e instanceof HistoryOpenFailedError)) {
        trySend({ v: 1, type: "notice", text: COPY.historyListFailed });
      }
      return;
    }
    // The page drops the whole list when one item fails its schema, so a row whose stats parse but are
    // the wrong shape is counted as unreadable here rather than taking every walk off the screen.
    const valid = items.filter((item) => activitySummary.safeParse(item).success);
    unreadable += items.length - valid.length;
    trySend({ v: 1, type: "activities", items: valid });
    try {
      deps.onUnreadable?.(unreadable);
    } catch (e) {
      warn("could not report the unreadable walks", e);
    }
  }

  function trySend(msg: NativeToWeb): void {
    try {
      send(msg);
    } catch (e) {
      warn("could not reach the page", e);
    }
  }

  async function trackMessages(id: string): Promise<NativeToWeb[]> {
    const activity = await activities.get(id);
    // Deleted since the page listed it: without an answer the detail shows only its timeout line, not why.
    if (!activity) return [{ v: 1, type: "trackUnavailable", activityId: id, reason: "notFound" }];
    const { track } = activity;
    // The history panel draws the route beside the track; a route that cannot be read costs only that line.
    let route: { coords: RouteRecord["coords"] } | undefined;
    if (activity.routeId != null) {
      try {
        const stored = await routes.get(activity.routeId);
        if (stored) route = { coords: stored.coords };
      } catch (e) {
        warn("could not read a followed route", e);
      }
    }
    // An empty track still needs one message: the page counts chunks, and `total` is at least 1.
    const total = Math.max(1, Math.ceil(track.length / TRACK_CHUNK_POINTS));
    const messages: NativeToWeb[] = [];
    for (let index = 0; index < total; index++) {
      const points = track.slice(index * TRACK_CHUNK_POINTS, (index + 1) * TRACK_CHUNK_POINTS);
      messages.push({
        v: 1,
        type: "track",
        activityId: id,
        index,
        total,
        points,
        ...(index === 0 && route ? { route } : {}),
      });
    }
    return messages;
  }

  return {
    publish,

    async needTrack(id) {
      let messages: NativeToWeb[];
      try {
        messages = await trackMessages(id);
      } catch (e) {
        warn("could not read a track", e);
        messages = [{ v: 1, type: "trackUnavailable", activityId: id, reason: "readFailed" }];
      }
      try {
        for (const msg of messages) send(msg);
      } catch (e) {
        warn("could not send a track", e);
        // The page waits for the chunks it was promised; chunks that went out are dropped by the adapter when this
        // arrives. An answer that already was a trackUnavailable is not turned into another reason.
        if (messages[0]?.type === "track") {
          trySend({ v: 1, type: "trackUnavailable", activityId: id, reason: "readFailed" });
        }
      }
    },

    async deleteActivity(id) {
      try {
        await activities.delete(id);
      } catch (e) {
        warn("could not delete an activity", e);
        trySend({ v: 1, type: "notice", text: COPY.activityDeleteFailed });
        return;
      }
      await publish();
    },
  };
}
