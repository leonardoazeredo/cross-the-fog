import { describe, expect, it } from "vitest";
import { encode, type NativeToWeb, parseNativeToWeb } from "../../../src/bridge/protocol.js";
import { COPY } from "../../../src/copy.js";
import { HistoryKeyLostError, HistoryOpenFailedError } from "../../../src/db/openHistory.js";
import { createHistoryFlow } from "../../../src/flows/history.js";
import {
  createMemoryActivityStore,
  createMemoryRouteStore,
} from "../../../src/history/memoryStores.js";
import type { Activity } from "../../../src/history/types.js";
import { activity, route } from "../history/fixtures.js";

const ID = (n: number) => `1111111${n}-1111-4111-8111-111111111111`;

function setup() {
  const activities = createMemoryActivityStore();
  const routes = createMemoryRouteStore();
  const sent: NativeToWeb[] = [];
  const flow = createHistoryFlow({ activities, routes, send: (m) => sent.push(m) });
  return { activities, routes, sent, flow };
}

function valid(sent: NativeToWeb[]): void {
  for (const m of sent) expect(parseNativeToWeb(encode(m))).toEqual(m);
}

function longTrack(n: number): Activity["track"] {
  return Array.from({ length: n }, (_, i) => ({ t: 1e12 + i * 3000, lat: 48.1, lon: 11.5 }));
}

describe("history with walks that cannot be read", () => {
  it("publishes the readable ones and reports how many were left out", async () => {
    const activities = createMemoryActivityStore();
    await activities.add(activity({ id: ID(1) }));
    const sent: NativeToWeb[] = [];
    const counts: number[] = [];
    const flow = createHistoryFlow({
      activities: {
        ...activities,
        listReadable: async () => ({ items: await activities.list(), unreadable: 2 }),
      },
      routes: createMemoryRouteStore(),
      send: (m) => sent.push(m),
      onUnreadable: (n) => counts.push(n),
    });
    await flow.publish();
    expect(counts).toEqual([2]);
    expect(sent.map((m) => m.type)).toEqual(["activities"]);
  });

  it("leaves out a row whose stats have the wrong shape and counts it", async () => {
    const activities = createMemoryActivityStore();
    await activities.add(activity({ id: ID(1) }));
    await activities.add(activity({ id: ID(2) }));
    const good = await activities.list();
    const wrong = [{}, { durationS: -1, distanceM: 1 }].map((stats, i) => ({
      ...good[0]!,
      id: ID(3 + i),
      stats,
    })) as unknown as typeof good;
    const sent: NativeToWeb[] = [];
    const counts: number[] = [];
    const flow = createHistoryFlow({
      activities: {
        ...activities,
        listReadable: async () => ({ items: [...wrong, ...good], unreadable: 1 }),
      },
      routes: createMemoryRouteStore(),
      send: (m) => sent.push(m),
      onUnreadable: (n) => counts.push(n),
    });
    await flow.publish();
    expect(counts).toEqual([3]);
    const msg = sent[0];
    expect(msg?.type === "activities" && msg.items.map((i) => i.id)).toEqual(good.map((i) => i.id));
    valid(sent);
  });

  it("does not report a count when the list failed", async () => {
    const counts: number[] = [];
    const flow = createHistoryFlow({
      activities: {
        listReadable: async () => {
          throw new Error("x");
        },
        get: async () => null,
        delete: async () => false,
      },
      routes: createMemoryRouteStore(),
      send: () => undefined,
      onUnreadable: (n) => counts.push(n),
    });
    await flow.publish();
    expect(counts).toEqual([]);
  });

  it("publishes even when the report throws", async () => {
    const sent: NativeToWeb[] = [];
    const flow = createHistoryFlow({
      activities: createMemoryActivityStore(),
      routes: createMemoryRouteStore(),
      send: (m) => sent.push(m),
      onUnreadable: () => {
        throw new Error("x");
      },
    });
    await expect(flow.publish()).resolves.toBeUndefined();
    expect(sent.map((m) => m.type)).toEqual(["activities"]);
  });
});

// A flow whose list fails with the given error until failWith(null) makes it work.
function failing(error: Error | null) {
  let current = error;
  const activities = createMemoryActivityStore();
  const sent: NativeToWeb[] = [];
  const flow = createHistoryFlow({
    routes: createMemoryRouteStore(),
    activities: {
      ...activities,
      listReadable: async () => {
        if (current) throw current;
        return activities.listReadable();
      },
    },
    send: (m) => sent.push(m),
  });
  return {
    flow,
    sent,
    failWith: (e: Error | null) => {
      current = e;
    },
  };
}

describe("history", () => {
  it("publishes the summaries newest first, without the track or the file", async () => {
    const { activities, sent, flow } = setup();
    await activities.add(activity({ id: ID(1), startedAt: "2026-03-01T10:00:00Z" }));
    await activities.add(activity({ id: ID(2), startedAt: "2026-03-03T10:00:00Z" }));
    await activities.add(activity({ id: ID(3), startedAt: "2026-03-02T10:00:00Z" }));

    await flow.publish();

    expect(sent).toHaveLength(1);
    const msg = sent[0];
    expect(msg).toMatchObject({ v: 1, type: "activities" });
    if (msg?.type !== "activities") throw new Error("expected activities");
    expect(msg.items.map((i) => i.id)).toEqual([ID(2), ID(3), ID(1)]);
    expect(msg.items[0]).not.toHaveProperty("track");
    expect(msg.items[0]).not.toHaveProperty("gpx");
    valid(sent);
  });

  it("publishes an empty list for an empty history", async () => {
    const { sent, flow } = setup();
    await flow.publish();
    expect(sent).toEqual([{ v: 1, type: "activities", items: [] }]);
  });

  it("sends 4500 points as three track messages, each with index below total", async () => {
    const { activities, sent, flow } = setup();
    await activities.add(activity({ id: ID(1), track: longTrack(4500) }));

    await flow.needTrack(ID(1));

    expect(
      sent.map((m) => (m.type === "track" ? [m.index, m.total, m.points.length] : null)),
    ).toEqual([
      [0, 3, 2000],
      [1, 3, 2000],
      [2, 3, 500],
    ]);
    for (const m of sent) expect(m).toMatchObject({ type: "track", activityId: ID(1) });
    valid(sent);
  });

  it("sends exactly 2000 points as one message and 2001 as two", async () => {
    const { activities, sent, flow } = setup();
    await activities.add(activity({ id: ID(1), track: longTrack(2000) }));
    await activities.add(activity({ id: ID(2), track: longTrack(2001) }));
    await flow.needTrack(ID(1));
    expect(sent).toHaveLength(1);
    sent.length = 0;
    await flow.needTrack(ID(2));
    expect(sent).toHaveLength(2);
  });

  it("sends one empty message for a track without points, so the page can finish", async () => {
    const { activities, sent, flow } = setup();
    await activities.add(activity({ id: ID(1), track: [] }));
    await flow.needTrack(ID(1));
    expect(sent).toEqual([
      { v: 1, type: "track", activityId: ID(1), index: 0, total: 1, points: [] },
    ]);
    valid(sent);
  });

  it("sends the followed route's geometry with the first chunk only", async () => {
    const { activities, routes, sent, flow } = setup();
    const followed = route({ id: ID(5) });
    await routes.save(followed);
    await activities.add(activity({ id: ID(1), routeId: ID(5), track: longTrack(2500) }));

    await flow.needTrack(ID(1));

    expect(sent).toHaveLength(2);
    expect(sent[0]).toMatchObject({ index: 0, route: { coords: followed.coords } });
    expect(sent[1]).not.toHaveProperty("route");
    valid(sent);
  });

  it("sends no route for an activity that followed none", async () => {
    const { activities, sent, flow } = setup();
    await activities.add(activity({ id: ID(1) }));
    await flow.needTrack(ID(1));
    expect(sent[0]).not.toHaveProperty("route");
  });

  it("sends the track alone when the followed route is not stored", async () => {
    const { activities, sent, flow } = setup();
    await activities.add(activity({ id: ID(1), routeId: ID(5) }));
    await flow.needTrack(ID(1));
    expect(sent).toHaveLength(1);
    expect(sent[0]).not.toHaveProperty("route");
    valid(sent);
  });

  it("sends the track alone when reading the followed route fails", async () => {
    const { activities, routes, sent } = setup();
    const flow = createHistoryFlow({
      activities,
      routes: {
        get: async () => {
          throw new Error("database is locked");
        },
      },
      send: (m) => sent.push(m),
    });
    await routes.save(route({ id: ID(5) }));
    await activities.add(activity({ id: ID(1), routeId: ID(5) }));

    await flow.needTrack(ID(1));

    expect(sent).toHaveLength(1);
    expect(sent[0]).toMatchObject({ type: "track", index: 0 });
    expect(sent[0]).not.toHaveProperty("route");
  });

  it("says the track is gone for an activity it does not have, so the page stops waiting", async () => {
    const { sent, flow } = setup();
    await flow.needTrack(ID(9));
    expect(sent).toEqual([
      { v: 1, type: "trackUnavailable", activityId: ID(9), reason: "notFound" },
    ]);
    valid(sent);
  });

  it("deletes the activity and publishes the rest", async () => {
    const { activities, sent, flow } = setup();
    await activities.add(activity({ id: ID(1) }));
    await activities.add(activity({ id: ID(2), startedAt: "2026-03-02T10:00:00Z" }));

    await flow.deleteActivity(ID(2));

    expect(await activities.get(ID(2))).toBeNull();
    expect(sent).toHaveLength(1);
    expect(
      (sent[0] as Extract<NativeToWeb, { type: "activities" }>).items.map((i) => i.id),
    ).toEqual([ID(1)]);
    valid(sent);
  });

  it("publishes again after deleting an id that is already gone", async () => {
    const { sent, flow } = setup();
    await flow.deleteActivity(ID(9));
    expect(sent).toEqual([{ v: 1, type: "activities", items: [] }]);
  });

  it("tells the page when the store fails, and does not reject", async () => {
    const { activities, sent } = setup();
    const flow = createHistoryFlow({
      routes: createMemoryRouteStore(),
      activities: {
        ...activities,
        delete: async () => {
          throw new Error("database is locked");
        },
        listReadable: async () => {
          throw new Error("database is locked");
        },
        get: async () => {
          throw new Error("database is locked");
        },
      },
      send: (m) => sent.push(m),
    });
    await expect(flow.deleteActivity(ID(1))).resolves.toBeUndefined();
    await expect(flow.needTrack(ID(1))).resolves.toBeUndefined();
    await expect(flow.publish()).resolves.toBeUndefined();
    expect(sent).toEqual([
      { v: 1, type: "notice", text: COPY.activityDeleteFailed },
      { v: 1, type: "trackUnavailable", activityId: ID(1), reason: "readFailed" },
      { v: 1, type: "notice", text: COPY.historyListFailed },
    ]);
    valid(sent);
  });

  it("says the list is out of date when a delete went through but the list cannot be read", async () => {
    const { activities, sent } = setup();
    await activities.add(activity({ id: ID(1) }));
    const flow = createHistoryFlow({
      routes: createMemoryRouteStore(),
      activities: {
        ...activities,
        listReadable: async () => {
          throw new Error("database is locked");
        },
      },
      send: (m) => sent.push(m),
    });
    await flow.deleteActivity(ID(1));
    expect(await activities.get(ID(1))).toBeNull();
    expect(sent).toEqual([{ v: 1, type: "notice", text: COPY.historyListFailed }]);
  });

  it("tells the page the key is lost, with no notice beside it", async () => {
    const { flow, sent } = failing(new HistoryKeyLostError());
    await flow.publish();
    expect(sent).toEqual([{ v: 1, type: "historyState", state: "keyLost" }]);
    valid(sent);
  });

  it("tells the page the history could not be opened, without the error's text", async () => {
    const { flow, sent } = failing(
      new HistoryOpenFailedError(new Error("disk at /data/user/0 is full")),
    );
    await flow.publish();
    expect(sent).toEqual([{ v: 1, type: "historyState", state: "openFailed" }]);
  });

  it("says a state once, then again when it changes", async () => {
    const { flow, sent, failWith } = failing(new HistoryKeyLostError());
    await flow.publish();
    await flow.publish();
    expect(sent).toHaveLength(1);
    failWith(null);
    await flow.publish();
    await flow.publish();
    expect(sent).toEqual([
      { v: 1, type: "historyState", state: "keyLost" },
      { v: 1, type: "historyState", state: "ready" },
      { v: 1, type: "activities", items: [] },
      { v: 1, type: "activities", items: [] },
    ]);
  });

  it("says the state again to a page that loaded after it", async () => {
    const { flow, sent } = failing(new HistoryKeyLostError());
    await flow.publish();
    flow.pageLoaded();
    await flow.publish();
    expect(sent).toEqual([
      { v: 1, type: "historyState", state: "keyLost" },
      { v: 1, type: "historyState", state: "keyLost" },
    ]);
  });

  it("adds the list notice, not a state, when the list fails on an open database", async () => {
    const { flow, sent } = failing(new Error("database is locked"));
    await flow.publish();
    expect(sent).toEqual([{ v: 1, type: "notice", text: COPY.historyListFailed }]);
  });

  it("tells the page the track failed when sending fails midway through its chunks, so it stops waiting", async () => {
    const { activities } = setup();
    await activities.add(activity({ id: ID(1), track: longTrack(4500) }));
    const sent: NativeToWeb[] = [];
    let calls = 0;
    const flow = createHistoryFlow({
      activities,
      routes: createMemoryRouteStore(),
      send: (m) => {
        if (calls++ === 1) throw new Error("no web view");
        sent.push(m);
      },
    });
    await expect(flow.needTrack(ID(1))).resolves.toBeUndefined();
    // The first chunk went out whole and said how many there were; the failed second is not retried.
    expect(sent).toHaveLength(2);
    expect(sent[0]).toMatchObject({ type: "track", activityId: ID(1), index: 0, total: 3 });
    expect((sent[0] as Extract<NativeToWeb, { type: "track" }>).points).toHaveLength(2000);
    expect(sent[1]).toEqual({
      v: 1,
      type: "trackUnavailable",
      activityId: ID(1),
      reason: "readFailed",
    });
    valid(sent);
  });

  it("does not reject when the failure notice cannot be sent either", async () => {
    const { activities } = setup();
    await activities.add(activity({ id: ID(1), track: longTrack(4500) }));
    const sent: NativeToWeb[] = [];
    const flow = createHistoryFlow({
      activities,
      routes: createMemoryRouteStore(),
      send: (m) => {
        if (sent.length === 1) throw new Error("no web view");
        sent.push(m);
      },
    });
    await expect(flow.needTrack(ID(1))).resolves.toBeUndefined();
    expect(sent).toHaveLength(1);
  });

  it("tells the page the track failed when even the first chunk cannot be sent", async () => {
    const { activities } = setup();
    await activities.add(activity({ id: ID(1) }));
    const sent: NativeToWeb[] = [];
    let calls = 0;
    const flow = createHistoryFlow({
      activities,
      routes: createMemoryRouteStore(),
      send: (m) => {
        if (calls++ === 0) throw new Error("no web view");
        sent.push(m);
      },
    });
    await expect(flow.needTrack(ID(1))).resolves.toBeUndefined();
    expect(sent).toEqual([
      { v: 1, type: "trackUnavailable", activityId: ID(1), reason: "readFailed" },
    ]);
  });

  it("does not reject when the page cannot be told", async () => {
    const activities = createMemoryActivityStore();
    await activities.add(activity({ id: ID(1) }));
    const flow = createHistoryFlow({
      activities,
      routes: createMemoryRouteStore(),
      send: () => {
        throw new Error("no web view");
      },
    });
    await expect(flow.needTrack(ID(1))).resolves.toBeUndefined();
    await expect(flow.needTrack(ID(9))).resolves.toBeUndefined();
  });

  it("does not reject when a delete fails and the page cannot be told", async () => {
    const flow = createHistoryFlow({
      activities: {
        ...createMemoryActivityStore(),
        delete: async () => {
          throw new Error("disk full");
        },
      },
      routes: createMemoryRouteStore(),
      send: () => {
        throw new Error("no web view");
      },
    });
    await expect(flow.deleteActivity(ID(1))).resolves.toBeUndefined();
  });
});
