import { createHash } from "node:crypto";
import { describe, expect, it, vi } from "vitest";
import type { NativeToWeb } from "../../../src/bridge/protocol.js";
import { HistoryKeyLostError, HistoryOpenFailedError } from "../../../src/db/openHistory.js";
import { createFlows } from "../../../src/flows/compose.js";
import { createReleaseFailures } from "../../../src/flows/releaseFailures.js";
import {
  createMemoryActivityStore,
  createMemoryRouteStore,
} from "../../../src/history/memoryStores.js";
import type { ActivityStore } from "../../../src/history/types.js";
import { createFakeWatchLink } from "../../../src/link/fakeWatchLink.js";
import { createMemoryFileStore } from "../../support/memoryFileStore.js";
import { route } from "../history/fixtures.js";

const revisionOf = async (gpx: string) => createHash("sha256").update(gpx, "utf8").digest("hex");

const A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const GPX =
  '<gpx><trk><trkseg><trkpt lat="51.4769" lon="0.0005"><time>2026-03-01T10:00:00Z</time></trkpt></trkseg></trk></gpx>';

function setup() {
  const link = createFakeWatchLink();
  const activities = createMemoryActivityStore();
  const routes = createMemoryRouteStore();
  const sent: NativeToWeb[] = [];
  const flows = createFlows({
    revisionOf,
    link,
    activities,
    routes,
    send: (m) => sent.push(m),
    now: () => 0,
  });
  return { link, activities, routes, sent, flows };
}

const settle = async () => {
  for (let i = 0; i < 20; i++) await Promise.resolve();
};

// A restore swaps the database file: the store from then on is a new one, without what the old held.
function swappableActivities(): { store: ActivityStore; swap(): void; corrupt(n: number): void } {
  let current = createMemoryActivityStore();
  let corruptRows = 0;
  return {
    store: {
      add: (a) => current.add(a),
      list: () => current.list(),
      listReadable: async () => ({ items: await current.list(), unreadable: corruptRows }),
      get: (id) => current.get(id),
      gpx: (id) => current.gpx(id),
      delete: (id) => current.delete(id),
    },
    swap() {
      current = createMemoryActivityStore();
    },
    corrupt(n) {
      corruptRows = n;
    },
  };
}

function setupWithRestore(restore: (swap: () => void) => Promise<boolean>) {
  const link = createFakeWatchLink();
  const activities = swappableActivities();
  const sent: NativeToWeb[] = [];
  const flows = createFlows({
    revisionOf,
    link,
    activities: activities.store,
    routes: createMemoryRouteStore(),
    send: (m) => sent.push(m),
    backup: { backup: async () => {}, restore: () => restore(activities.swap) },
    now: () => 0,
  });
  return { link, activities: activities.store, sent, flows, corrupt: activities.corrupt };
}

describe("composed flows", () => {
  it("tells the page how many stored walks will not release, once per change and again to a page that loads", async () => {
    const link = createFakeWatchLink();
    const sent: NativeToWeb[] = [];
    const flows = createFlows({
      revisionOf,
      link: {
        ...link,
        release: async () => {
          throw new Error("cannot delete the staged copy");
        },
      },
      activities: createMemoryActivityStore(),
      routes: createMemoryRouteStore(),
      send: (m) => sent.push(m),
      releaseFailures: createReleaseFailures(createMemoryFileStore()),
      now: () => 0,
    });
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    const stuck = () => sent.filter((m) => m.type === "stuckReleases");

    await flows.handOffNow();
    await flows.handOffNow();
    expect(stuck()).toEqual([]);
    await flows.handOffNow();
    await flows.handOffNow();
    expect(stuck()).toEqual([{ v: 1, type: "stuckReleases", count: 1 }]);

    await flows.ready();
    expect(stuck()).toHaveLength(2);
  });

  it("tells the page when the count drops to zero, then stops, and keeps the last count through a pass with none", async () => {
    const link = createFakeWatchLink();
    const sent: NativeToWeb[] = [];
    const failing = { release: true, counts: false };
    const real = createReleaseFailures(createMemoryFileStore());
    const flows = createFlows({
      revisionOf,
      link: {
        ...link,
        release: async (id: string) => {
          if (failing.release) throw new Error("cannot delete the staged copy");
          await link.release(id);
        },
      },
      activities: createMemoryActivityStore(),
      routes: createMemoryRouteStore(),
      send: (m) => sent.push(m),
      releaseFailures: {
        ...real,
        stuck: async () => {
          if (failing.counts) throw new Error("io error");
          return real.stuck();
        },
      },
      now: () => 0,
    });
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    const stuck = () => sent.filter((m) => m.type === "stuckReleases");

    for (let i = 0; i < 3; i++) await flows.handOffNow();
    expect(stuck()).toEqual([{ v: 1, type: "stuckReleases", count: 1 }]);

    failing.counts = true;
    await flows.handOffNow();
    expect(stuck()).toHaveLength(1);
    await flows.ready();
    expect(stuck()).toHaveLength(2);

    failing.counts = false;
    failing.release = false;
    await flows.handOffNow();
    expect(stuck().at(-1)).toEqual({ v: 1, type: "stuckReleases", count: 0 });
    const sentCount = stuck().length;
    await flows.ready();
    expect(stuck()).toHaveLength(sentCount);
  });

  it("tells the page the history could not be opened, then retries the open, the hand-off and the list", async () => {
    const link = createFakeWatchLink();
    const memory = createMemoryActivityStore();
    let failing = true;
    const sent: NativeToWeb[] = [];
    const flows = createFlows({
      revisionOf,
      link,
      activities: {
        ...memory,
        listReadable: async () => {
          if (failing) throw new HistoryOpenFailedError(new Error("locked"));
          return memory.listReadable();
        },
      },
      routes: createMemoryRouteStore(),
      send: (m) => sent.push(m),
      now: () => 0,
    });
    await flows.ready();
    expect(sent).toContainEqual({ v: 1, type: "historyState", state: "openFailed" });
    sent.length = 0;
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });

    failing = false;
    await flows.retryHistory();
    await settle();

    expect(sent[0]).toEqual({ v: 1, type: "historyState", state: "ready" });
    // The last list holds the walk the hand-off stored, so the list was published again after it.
    const lists = sent.filter(
      (m): m is Extract<NativeToWeb, { type: "activities" }> => m.type === "activities",
    );
    expect(lists.at(-1)?.items.map((i) => i.id)).toEqual([A]);
    expect(await link.pendingActivities()).toEqual([]);
  });

  it("does not repeat the history state to the same page, and says it again to a page that loaded", async () => {
    const link = createFakeWatchLink();
    const sent: NativeToWeb[] = [];
    const keyLost = { v: 1, type: "historyState", state: "keyLost" };
    const flows = createFlows({
      revisionOf,
      link,
      activities: {
        ...createMemoryActivityStore(),
        listReadable: async () => {
          throw new HistoryKeyLostError();
        },
      },
      routes: createMemoryRouteStore(),
      send: (m) => sent.push(m),
      now: () => 0,
    });
    await flows.ready();
    expect(sent).toContainEqual(keyLost);

    sent.length = 0;
    await flows.handOffNow();
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    await flows.handOffNow();
    expect(sent).not.toContainEqual(keyLost);

    await flows.ready();
    expect(sent).toContainEqual(keyLost);
  });

  it("retries a history that still does not open without a second state, a notice or a rejection", async () => {
    const link = createFakeWatchLink();
    const sent: NativeToWeb[] = [];
    const flows = createFlows({
      revisionOf,
      link,
      activities: {
        ...createMemoryActivityStore(),
        listReadable: async () => {
          throw new HistoryOpenFailedError(new Error("locked"));
        },
      },
      routes: createMemoryRouteStore(),
      send: (m) => sent.push(m),
      now: () => 0,
    });
    await flows.ready();
    sent.length = 0;

    await expect(flows.retryHistory()).resolves.toBeUndefined();
    await settle();

    expect(sent).toEqual([]);
  });

  it("hands off what is already staged when started and publishes the history", async () => {
    const { link, sent, flows } = setup();
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    sent.length = 0;
    flows.start();
    await settle();

    expect(await link.pendingActivities()).toEqual([]);
    expect(sent).toEqual([expect.objectContaining({ type: "activities" })]);
    expect(
      (sent[0] as Extract<NativeToWeb, { type: "activities" }>).items.map((i) => i.id),
    ).toEqual([A]);
  });

  it("hands off an activity as soon as it is staged, until stopped", async () => {
    const { link, activities, flows } = setup();
    const stop = flows.start();
    await settle();

    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    await settle();
    expect(await activities.get(A)).not.toBeNull();

    stop();
    const B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
    link.stage({ activityId: B, encoderVersion: "e", gpx: GPX });
    await settle();
    expect(await activities.get(B)).toBeNull();
  });

  it("started twice hands off and listens once", async () => {
    const { link, activities, sent, flows } = setup();
    const stop = flows.start();
    flows.start();
    await settle();
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    await settle();
    expect(sent.filter((m) => m.type === "activities")).toHaveLength(1);
    expect(await activities.get(A)).not.toBeNull();
    stop();
    link.setStatus({ paired: true, reachable: true });
    await settle();
    expect(sent.filter((m) => m.type === "linkStatus")).toEqual([]);
  });

  it("publishes nothing when the hand-off stored nothing", async () => {
    const { sent, flows } = setup();
    flows.start();
    await settle();
    expect(sent).toEqual([]);
  });

  it("sends the history and the link status when the page is ready", async () => {
    const { sent, flows } = setup();
    await flows.ready();
    expect(sent.map((m) => m.type)).toEqual(["activities", "linkStatus"]);
  });

  it("routes the page's messages to the send and history flows", async () => {
    const { link, sent, flows } = setup();
    await flows.sendRoute(route());
    expect(link.queued()).toHaveLength(1);
    await flows.needTrack(A);
    await flows.deleteActivity(A);
    expect(sent.map((m) => m.type)).toEqual(["routeStatus", "trackUnavailable", "activities"]);
  });

  it("hands off now and publishes once an activity was stored", async () => {
    const { link, activities, sent, flows } = setup();
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    sent.length = 0;

    await flows.handOffNow();

    expect(await activities.get(A)).not.toBeNull();
    expect(sent).toEqual([expect.objectContaining({ type: "activities" })]);
  });

  it("publishes nothing when a hand-off pass stores nothing", async () => {
    const { sent, flows } = setup();

    await flows.handOffNow();

    expect(sent).toEqual([]);
  });

  it("tells the page how many staged items cannot be read, each time the count changes", async () => {
    const { link, sent, flows } = setup();
    link.stageUnreadable(A);

    await flows.handOffNow();
    expect(sent).toEqual([{ v: 1, type: "unreadableActivities", count: 1 }]);

    await flows.handOffNow();
    expect(sent).toHaveLength(1);

    await link.release(A);
    await flows.handOffNow();
    expect(sent.at(-1)).toEqual({ v: 1, type: "unreadableActivities", count: 0 });
  });

  it("adds the stored walks that cannot be read to the staged ones in one count", async () => {
    const { link, sent, flows, corrupt } = setupWithRestore(async () => true);
    link.stageUnreadable(A);
    await flows.handOffNow();
    expect(sent).toEqual([{ v: 1, type: "unreadableActivities", count: 1 }]);

    corrupt(2);
    await flows.ready();
    expect(
      sent
        .filter((m) => m.type === "unreadableActivities")
        .map((m) => (m as { count: number }).count),
    ).toEqual([1, 3, 3]); // the change, then ready's repeat for a new page

    corrupt(0);
    sent.length = 0;
    await flows.ready();
    expect(sent.filter((m) => m.type === "unreadableActivities").at(-1)).toEqual({
      v: 1,
      type: "unreadableActivities",
      count: 1,
    });
  });

  it("leaves the page with the count of the last pass when an earlier one waits longer for its list", async () => {
    const { link, activities, routes } = setup();
    const unread = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
    const sent: NativeToWeb[] = [];
    let listed = () => {};
    const slow = new Promise<void>((resolve) => {
      listed = resolve;
    });
    const flows = createFlows({
      revisionOf,
      link,
      activities: { ...activities, listReadable: () => slow.then(activities.listReadable) },
      routes,
      send: (m) => sent.push(m),
      now: () => 0,
    });
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    link.stageUnreadable(unread);
    const earlier = flows.handOffNow();
    await settle();
    await link.release(unread);
    await flows.handOffNow();
    listed();
    await earlier;

    expect(sent.flatMap((m) => (m.type === "unreadableActivities" ? [m.count] : []))).toEqual([
      1, 0,
    ]);
  });

  it("repeats a count above zero when the page is ready, since a new page shows none", async () => {
    const { link, sent, flows } = setup();
    link.stageUnreadable(A);
    await flows.handOffNow();
    sent.length = 0;

    await flows.ready();
    expect(sent.map((m) => m.type)).toEqual(["activities", "unreadableActivities", "linkStatus"]);
  });

  it("repeats a stored-row count on every ready when nothing is staged, for a page that reloaded", async () => {
    const { sent, flows, corrupt } = setupWithRestore(async () => true);
    corrupt(2);
    await flows.ready();
    sent.length = 0;

    // The change was already sent and is not sent twice, so the repeat is all a reloaded page gets.
    await flows.ready();
    expect(sent.filter((m) => m.type === "unreadableActivities")).toEqual([
      { v: 1, type: "unreadableActivities", count: 2 },
    ]);
  });

  it("keeps the last count when a pass has none to give", async () => {
    const { link, activities, routes } = setup();
    link.stageUnreadable(A);
    const sent: NativeToWeb[] = [];
    let broken = false;
    const flaky = {
      ...link,
      unreadableActivities: async () => {
        if (broken) throw new Error("module unavailable");
        return link.unreadableActivities();
      },
    };
    const flows = createFlows({
      revisionOf,
      link: flaky,
      activities,
      routes,
      send: (m) => sent.push(m),
      now: () => 0,
    });
    await flows.handOffNow();
    broken = true;
    const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    await flows.handOffNow();
    warn.mockRestore();
    expect(sent).toEqual([{ v: 1, type: "unreadableActivities", count: 1 }]);
  });

  it("does not reject, at start, on hand-off or on ready, when the page cannot be told the count", async () => {
    const link = createFakeWatchLink();
    link.stageUnreadable(A);
    const flows = createFlows({
      revisionOf,
      link,
      activities: createMemoryActivityStore(),
      routes: createMemoryRouteStore(),
      send: () => {
        throw new Error("no web view");
      },
      now: () => 0,
    });
    const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    try {
      flows.start();
      await settle();
      await expect(flows.handOffNow()).resolves.toBeUndefined();
      await expect(flows.ready()).resolves.toBeUndefined();
      expect(warn).toHaveBeenCalled();
      for (const args of warn.mock.calls) expect(args).toEqual([expect.any(String), "Error"]);
    } finally {
      warn.mockRestore();
    }
  });

  it("finishes the hand-off that was running when stopped, and starts no other", async () => {
    const { link, activities, flows } = setup();
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    const stop = flows.start();
    stop();
    await settle();
    expect(await activities.get(A)).not.toBeNull();

    const B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
    link.stage({ activityId: B, encoderVersion: "e", gpx: GPX });
    await settle();
    expect(await activities.get(B)).toBeNull();
  });

  it("hands an export chunk to the export flow when there is one, and has no export handler otherwise", async () => {
    const chunk = { exportId: "e1", name: "abcd", index: 0, total: 1, files: 1, data: "" };
    const onChunk = vi.fn(async () => {});
    const withExport = createFlows({
      revisionOf,
      link: createFakeWatchLink(),
      activities: createMemoryActivityStore(),
      routes: createMemoryRouteStore(),
      send: () => {},
      exportFlow: { onChunk, abandon: async () => {}, clear: async () => {} },
      now: () => 0,
    });
    await withExport.exportBinary?.(chunk);
    expect(onChunk).toHaveBeenCalledExactlyOnceWith(chunk);
    expect(setup().flows.exportBinary).toBeUndefined();
  });

  it("builds the backup, restore and settings flows only where the platform has them", async () => {
    const bare = setup().flows;
    expect([bare.backup, bare.restore, bare.settings, bare.settingsApplied]).toEqual([
      undefined,
      undefined,
      undefined,
      undefined,
    ]);

    const onSettings = vi.fn();
    const onApplied = vi.fn();
    const backup = vi.fn(async () => {});
    const restore = vi.fn(async () => true);
    const flows = createFlows({
      revisionOf,
      link: createFakeWatchLink(),
      activities: createMemoryActivityStore(),
      routes: createMemoryRouteStore(),
      send: () => {},
      backup: { backup, restore },
      settings: { request: async () => "{}", apply: async () => {}, onSettings, onApplied },
      now: () => 0,
    });
    await flows.backup?.();
    expect(backup).toHaveBeenCalledOnce();
    expect(await flows.restore?.()).toBe(true);
    await flows.settings?.('{"a":1}');
    expect(onSettings).toHaveBeenCalledExactlyOnceWith('{"a":1}');
    expect(onApplied).not.toHaveBeenCalled();
    await flows.settingsApplied?.();
    expect(onApplied).toHaveBeenCalledOnce();
    expect(onSettings).toHaveBeenCalledOnce();
  });

  it("does not lose an activity handed over between restore confirmation and swap", async () => {
    let confirmed!: () => void;
    const confirmation = new Promise<void>((resolve) => {
      confirmed = resolve;
    });
    const { link, activities, flows } = setupWithRestore(async (swap) => {
      await confirmation;
      link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
      await flows.handOffNow();
      swap();
      return true;
    });
    flows.start();
    await settle();

    const restored = flows.restore?.();
    confirmed();
    expect(await restored).toBe(true);
    await settle();

    expect(await activities.get(A)).not.toBeNull();
    expect(await link.pendingActivities()).toEqual([]);
  });

  it("does not lose an activity whose commit was already running when the restore began", async () => {
    let commit!: () => void;
    const committing = new Promise<void>((resolve) => {
      commit = resolve;
    });
    const link = createFakeWatchLink();
    const activities = swappableActivities();
    const slow: ActivityStore = {
      ...activities.store,
      add: async (a) => {
        await committing;
        return activities.store.add(a);
      },
    };
    const flows = createFlows({
      revisionOf,
      link,
      activities: slow,
      routes: createMemoryRouteStore(),
      send: () => {},
      backup: {
        backup: async () => {},
        restore: async () => {
          commit();
          await settle();
          activities.swap();
          return true;
        },
      },
      now: () => 0,
    });
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    const handOff = flows.handOffNow();
    await settle();

    expect(await flows.restore?.()).toBe(true);
    await handOff;
    await settle();

    expect(await activities.store.get(A)).not.toBeNull();
    expect(await link.pendingActivities()).toEqual([]);
  });

  it("runs a hand-off held by a restore that failed", async () => {
    let fail!: (e: Error) => void;
    const { link, activities, flows } = setupWithRestore(
      () =>
        new Promise<boolean>((_, reject) => {
          fail = reject;
        }),
    );
    flows.start();
    await settle();

    const restored = flows.restore?.();
    await settle();
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    await settle();
    expect(await activities.get(A)).toBeNull();

    fail(new Error("not a backup"));
    await expect(restored).rejects.toThrow("not a backup");
    await settle();
    expect(await activities.get(A)).not.toBeNull();
    expect(await link.pendingActivities()).toEqual([]);
  });

  it("runs a hand-off held by a restore once the restore ends, and publishes it", async () => {
    let finish!: (replaced: boolean) => void;
    const { link, activities, sent, flows } = setupWithRestore(
      () =>
        new Promise<boolean>((resolve) => {
          finish = resolve;
        }),
    );
    flows.start();
    await settle();

    const restored = flows.restore?.();
    await settle();
    link.stage({ activityId: A, encoderVersion: "e", gpx: GPX });
    await settle();
    expect(await activities.get(A)).toBeNull();
    expect(await link.pendingActivities()).toHaveLength(1);

    finish(false);
    expect(await restored).toBe(false);
    await settle();
    expect(await activities.get(A)).not.toBeNull();
    expect(await link.pendingActivities()).toEqual([]);
    expect(sent.map((m) => m.type)).toEqual(["activities"]);
  });
});
