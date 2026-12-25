import { readFileSync } from "node:fs";
import { describe, expect, it, vi } from "vitest";
import { createHandOffFlow, createRestoreHold } from "../../../src/flows/handOff.js";
import { createReleaseFailures } from "../../../src/flows/releaseFailures.js";
import { parseGpx } from "../../../src/history/gpx.js";
import { createMemoryActivityStore } from "../../../src/history/memoryStores.js";
import { createFakeWatchLink } from "../../../src/link/fakeWatchLink.js";
import type { ActivityOffer } from "../../../src/link/types.js";
import { createMemoryFileStore } from "../../support/memoryFileStore.js";

const A = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const B = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const ROUTE = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";
const NOW = Date.parse("2026-03-02T08:00:00Z");

// Two points 3 s apart, about 13 m; the start decides the activity's place in the history.
function gpx(start: string): string {
  const t = Date.parse(start);
  const at = (ms: number) => new Date(t + ms).toISOString();
  return (
    `<gpx><metadata><extensions><gmap:stepCount>9</gmap:stepCount></extensions></metadata><trk><trkseg>` +
    `<trkpt lat="51.4769" lon="0.0005"><time>${at(0)}</time></trkpt>` +
    `<trkpt lat="51.4770" lon="0.0006"><time>${at(3000)}</time></trkpt>` +
    `</trkseg></trk></gpx>`
  );
}

function offer(id: string, start: string, over: Partial<ActivityOffer> = {}): ActivityOffer {
  return { activityId: id, encoderVersion: "enc-1", gpx: gpx(start), ...over };
}

function setup() {
  const link = createFakeWatchLink();
  const activities = createMemoryActivityStore();
  const flow = createHandOffFlow({ link, activities, parseGpx, now: () => NOW });
  return { link, activities, flow };
}

// A hand-off whose release fails while `failing.on`, counting the failures in `fs`.
function withFailures(fs = createMemoryFileStore()) {
  const link = createFakeWatchLink();
  const activities = createMemoryActivityStore();
  const failing = { on: true };
  const flow = createHandOffFlow({
    link: {
      ...link,
      release: async (id: string) => {
        if (failing.on) throw new Error("cannot delete the staged copy");
        await link.release(id);
      },
    },
    activities,
    parseGpx,
    now: () => NOW,
    releaseFailures: createReleaseFailures(fs),
  });
  return { link, flow, failing, fs };
}

describe("hand-off release failures", () => {
  it("reports a walk as stuck after the third pass whose release failed, and not before", async () => {
    const { link, flow } = withFailures();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    expect((await flow.run()).stuck).toBe(0);
    expect((await flow.run()).stuck).toBe(0);
    expect((await flow.run()).stuck).toBe(1);
    expect((await flow.run()).stuck).toBe(1);
  });

  it("goes on counting from the file after a restart", async () => {
    const first = withFailures();
    first.link.stage(offer(A, "2026-03-01T10:00:00Z"));
    await first.flow.run();
    await first.flow.run();

    const second = withFailures(first.fs);
    second.link.stage(offer(A, "2026-03-01T10:00:00Z"));
    expect((await second.flow.run()).stuck).toBe(1);
  });

  it("forgets the count when the release finally works", async () => {
    const { link, flow, failing } = withFailures();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    await flow.run();
    await flow.run();
    await flow.run();
    failing.on = false;
    expect(await flow.run()).toMatchObject({ released: 1, stuck: 0 });
    failing.on = true;
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    expect((await flow.run()).stuck).toBe(0);
  });

  it("drops the count of a staged copy that is gone", async () => {
    const { link, flow } = withFailures();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    await flow.run();
    await flow.run();
    await link.release(A);
    await flow.run();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    expect((await flow.run()).stuck).toBe(0);
  });

  it("counts nothing for a pass a restore held, so the limit is reached only by passes that tried", async () => {
    const { link, flow } = withFailures();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    await flow.run();
    await flow.hold(() => flow.run());
    expect((await flow.run()).stuck).toBe(0);
    expect((await flow.run()).stuck).toBe(1);
  });

  it("counts nothing when the hold starts mid-pass, after the commit", async () => {
    const link = createFakeWatchLink();
    const memory = createMemoryActivityStore();
    let commit!: () => void;
    const gate = new Promise<void>((resolve) => {
      commit = resolve;
    });
    const record = vi.fn(async () => 1);
    const flow = createHandOffFlow({
      link: {
        ...link,
        release: async () => {
          throw new Error("cannot delete the staged copy");
        },
      },
      activities: {
        add: async (a) => {
          await gate;
          return memory.add(a);
        },
      },
      parseGpx,
      now: () => NOW,
      releaseFailures: {
        record,
        forget: async () => {},
        prune: async () => {},
        stuck: async () => 0,
      },
    });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    const pass = flow.run();
    await new Promise((r) => setTimeout(r, 0));
    const held = flow.hold(async () => {
      commit();
      return await pass;
    });
    expect(await held).toMatchObject({ stored: 1, released: 0 });
    expect(record).not.toHaveBeenCalled();
  });

  it("keeps the staged copy of a walk while a start can still bring an older history back, and counts no failure", async () => {
    const { link, failing, fs } = withFailures();
    failing.on = false;
    const activities = createMemoryActivityStore();
    let provisional = true;
    const flow = createHandOffFlow({
      link,
      activities: { add: async (a) => ({ ...(await activities.add(a)), provisional }) },
      parseGpx,
      now: () => NOW,
      releaseFailures: createReleaseFailures(fs),
    });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    for (const stored of [1, 0, 0, 0]) {
      expect(await flow.run()).toEqual({ stored, released: 0, unreadable: 0, stuck: 0 });
    }
    expect(link.released()).toEqual([]);

    provisional = false;
    expect(await flow.run()).toMatchObject({ stored: 0, released: 1 });
    expect(link.released()).toEqual([A]);
  });

  it("stores the walk and gives no stuck count when only recording the failure throws", async () => {
    const link = createFakeWatchLink();
    const activities = createMemoryActivityStore();
    const flow = createHandOffFlow({
      link: {
        ...link,
        release: async () => {
          throw new Error("cannot delete the staged copy");
        },
      },
      activities,
      parseGpx,
      now: () => NOW,
      releaseFailures: {
        record: async () => {
          throw new Error("disk full");
        },
        forget: async () => {},
        prune: async () => {},
        stuck: async () => 5,
      },
    });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    const result = await flow.run();
    expect(result).toEqual({ stored: 1, released: 0, unreadable: 0 });
    expect(result).not.toHaveProperty("stuck");
    expect((await activities.list()).map((a) => a.id)).toEqual([A]);
  });

  it("gives no stuck count when the failure file cannot be read", async () => {
    const fs = createMemoryFileStore();
    const { link, flow } = withFailures({
      ...fs,
      readText: async () => {
        throw new Error("io error");
      },
    });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    const result = await flow.run();
    expect(result).toMatchObject({ stored: 1, released: 0 });
    expect(result).not.toHaveProperty("stuck");
  });

  it("gives no stuck count when the counts cannot be read, and the walk is still stored", async () => {
    const link = createFakeWatchLink();
    const activities = createMemoryActivityStore();
    const flow = createHandOffFlow({
      link,
      activities,
      parseGpx,
      now: () => NOW,
      releaseFailures: {
        record: async () => {
          throw new Error("disk full");
        },
        forget: async () => {
          throw new Error("disk full");
        },
        prune: async () => {
          throw new Error("disk full");
        },
        stuck: async () => {
          throw new Error("disk full");
        },
      },
    });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    const result = await flow.run();
    expect(result).toEqual({ stored: 1, released: 1, unreadable: 0 });
    expect(result).not.toHaveProperty("stuck");
  });
});

describe("hand-off", () => {
  it("stores a staged offer, then releases it", async () => {
    const { link, activities, flow } = setup();
    link.stage(offer(A, "2026-03-01T10:00:00Z", { routeId: ROUTE }));

    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 0 });

    const stored = await activities.get(A);
    expect(stored).toMatchObject({
      id: A,
      routeId: ROUTE,
      startedAt: "2026-03-01T10:00:00.000Z",
      endedAt: "2026-03-01T10:00:03.000Z",
      receivedAt: "2026-03-02T08:00:00.000Z",
      encoderVersion: "enc-1",
      stats: { durationS: 3, steps: 9 },
    });
    expect(await activities.gpx(A)).toBe(gpx("2026-03-01T10:00:00Z"));
    expect(stored?.track).toHaveLength(2);
    expect(await link.pendingActivities()).toEqual([]);
    expect(link.released()).toEqual([A]);
  });

  it("stores a walk with one bad point, with the skipped count in its stats", async () => {
    const { link, activities, flow } = setup();
    const bad = gpx("2026-03-01T10:00:00Z").replace(
      "<trkpt",
      '<trkpt lat="95" lon="0"><time>2026-03-01T10:00:01Z</time></trkpt><trkpt',
    );
    link.stage(offer(A, "2026-03-01T10:00:00Z", { gpx: bad }));

    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 0 });
    expect((await activities.get(A))?.stats.skippedPoints).toBe(1);
    expect((await activities.get(A))?.track).toHaveLength(2);
  });

  it("stores a walk the watch's own encoder wrote", async () => {
    const { link, activities, flow } = setup();
    const gpxText = readFileSync(
      new URL("../../fixtures/watch-encoded-walk.gpx", import.meta.url),
      "utf8",
    );
    link.stage(offer(A, "2026-03-01T10:00:00Z", { gpx: gpxText }));

    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 0 });
    expect(await activities.get(A)).toMatchObject({
      startedAt: "2026-03-01T10:00:00.000Z",
      endedAt: "2026-03-01T10:01:00.000Z",
      stats: { durationS: 33, distanceM: 71.5, steps: 47, heartRateAvg: 98, heartRateMax: 104 },
    });
    expect((await activities.get(A))?.track).toHaveLength(4);
    expect(await activities.gpx(A)).toBe(gpxText);
  });

  // The native sink stages an activity again when the watch resends it after the page released it
  // (the staging store keeps nothing of released ids); this store keeps that from becoming a second walk.
  it("stores a resent activity once: staged again after its release, it is released and not stored twice", async () => {
    const { link, activities, flow } = setup();
    const resent = offer(A, "2026-03-01T10:00:00Z");
    link.stage(resent);
    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 0 });

    link.stage(resent);
    expect(await flow.run()).toEqual({ stored: 0, released: 1, unreadable: 0 });

    expect(await activities.list()).toHaveLength(1);
    expect(link.released()).toEqual([A, A]);
    expect(await link.pendingActivities()).toEqual([]);
  });

  it("does nothing when nothing is staged", async () => {
    const { flow, link } = setup();
    expect(await flow.run()).toEqual({ stored: 0, released: 0, unreadable: 0 });
    expect(link.released()).toEqual([]);
  });

  it("repeats the release after a crash between the commit and the release, and stores nothing twice", async () => {
    const { link, activities } = setup();
    let crash = true;
    const crashing = {
      ...link,
      release: async (id: string) => {
        if (crash) {
          crash = false;
          throw new Error("process died");
        }
        await link.release(id);
      },
    };
    const flow = createHandOffFlow({
      link: crashing,
      activities,
      parseGpx,
      now: () => NOW,
    });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));

    expect(await flow.run()).toEqual({ stored: 1, released: 0, unreadable: 0 });
    expect(await link.pendingActivities()).toHaveLength(1);

    expect(await flow.run()).toEqual({ stored: 0, released: 1, unreadable: 0 });
    expect(await link.pendingActivities()).toEqual([]);
    expect(await activities.list()).toHaveLength(1);
  });

  it("leaves the offer staged when the commit fails, and stores it on the next run", async () => {
    const { link, activities } = setup();
    let fail = true;
    const flaky = {
      add: async (a: Parameters<typeof activities.add>[0]) => {
        if (fail) {
          fail = false;
          throw new Error("disk full");
        }
        return activities.add(a);
      },
    };
    const flow = createHandOffFlow({ link, activities: flaky, parseGpx, now: () => NOW });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));

    expect(await flow.run()).toEqual({ stored: 0, released: 0, unreadable: 0 });
    expect(link.released()).toEqual([]);
    expect(await link.pendingActivities()).toHaveLength(1);

    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 0 });
  });

  it("stores one activity when the same offer is staged twice", async () => {
    const { link, activities, flow } = setup();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    link.stage(offer(A, "2026-03-01T10:00:00Z"));

    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 0 });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    expect(await flow.run()).toEqual({ stored: 0, released: 1, unreadable: 0 });
    expect(await activities.list()).toHaveLength(1);
  });

  it("stores two offers staged out of order and lists them by start time", async () => {
    const { link, activities, flow } = setup();
    link.stage(offer(B, "2026-03-01T12:00:00Z"));
    link.stage(offer(A, "2026-03-01T10:00:00Z"));

    expect(await flow.run()).toEqual({ stored: 2, released: 2, unreadable: 0 });
    expect((await activities.list()).map((a) => a.id)).toEqual([B, A]);
  });

  it("leaves an unparsable offer staged and still handles the others", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const { link, activities, flow } = setup();
    link.stage(offer(A, "2026-03-01T10:00:00Z", { gpx: "<gpx></gpx>" }));
    link.stage(offer(B, "2026-03-01T12:00:00Z"));

    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 1 });
    expect((await link.pendingActivities()).map((p) => p.activityId)).toEqual([A]);
    expect((await activities.list()).map((a) => a.id)).toEqual([B]);
    expect(link.released()).toEqual([B]);
    expect(JSON.stringify(warn.mock.calls)).not.toContain(A);
    warn.mockRestore();
  });

  it("skips an offer that disappears between the list and the read", async () => {
    const { link, activities } = setup();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    link.stage(offer(B, "2026-03-01T12:00:00Z"));
    const vanishing = {
      ...link,
      readActivity: async (id: string) => {
        if (id === A) throw new Error("activity is not staged");
        return link.readActivity(id);
      },
    };
    const flow = createHandOffFlow({ link: vanishing, activities, parseGpx, now: () => NOW });

    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 0 });
  });

  it("leaves an offer staged when it names a different id than the staged one", async () => {
    const { link, activities } = setup();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    const mismatched = { ...link, readActivity: async () => offer(B, "2026-03-01T10:00:00Z") };
    const flow = createHandOffFlow({ link: mismatched, activities, parseGpx, now: () => NOW });

    expect(await flow.run()).toEqual({ stored: 0, released: 0, unreadable: 1 });
    expect(await activities.list()).toEqual([]);
    expect(link.released()).toEqual([]);
  });

  it("counts the staged items the phone cannot read, leaves them staged and handles the others", async () => {
    const { link, activities, flow } = setup();
    link.stageUnreadable(A);
    link.stage(offer(B, "2026-03-01T12:00:00Z"));

    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 1 });
    expect((await activities.list()).map((a) => a.id)).toEqual([B]);
    expect(link.released()).toEqual([B]);
    expect(await flow.run()).toEqual({ stored: 0, released: 0, unreadable: 1 });
  });

  it("gives no count when the phone cannot say how many items it cannot read", async () => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const { link, activities } = setup();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    const broken = {
      ...link,
      unreadableActivities: async () => {
        throw new Error("module unavailable");
      },
    };
    const flow = createHandOffFlow({ link: broken, activities, parseGpx, now: () => NOW });
    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: null });
    warn.mockRestore();
  });

  it("does not reject when the list of staged offers cannot be read", async () => {
    const { link, activities } = setup();
    const broken = {
      ...link,
      pendingActivities: async () => {
        throw new Error("module unavailable");
      },
    };
    const flow = createHandOffFlow({ link: broken, activities, parseGpx, now: () => NOW });
    expect(await flow.run()).toEqual({ stored: 0, released: 0, unreadable: null });
  });

  it("never runs two passes at once, and an offer staged mid-pass is picked up after it", async () => {
    const { link, activities } = setup();
    let open = 0;
    let overlap = false;
    let gate!: () => void;
    const held = new Promise<void>((resolve) => {
      gate = resolve;
    });
    const slow = {
      ...link,
      readActivity: async (id: string) => {
        open++;
        if (open > 1) overlap = true;
        if (id === A) await held;
        const read = await link.readActivity(id);
        open--;
        return read;
      },
    };
    const flow = createHandOffFlow({ link: slow, activities, parseGpx, now: () => NOW });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));

    const first = flow.run();
    await Promise.resolve();
    link.stage(offer(B, "2026-03-01T12:00:00Z"));
    const second = flow.run();
    const third = flow.run();
    gate();

    expect(await first).toEqual({ stored: 1, released: 1, unreadable: 0 });
    expect(await second).toEqual({ stored: 1, released: 1, unreadable: 0 });
    expect(await third).toEqual(await second);
    expect(overlap).toBe(false);
    expect((await activities.list()).map((a) => a.id)).toEqual([B, A]);
  });

  it("keeps the staged copy of an activity that commits while a restore holds the hand-off", async () => {
    const { link, activities } = setup();
    let commit!: () => void;
    const committed = new Promise<void>((resolve) => {
      commit = resolve;
    });
    const slow = {
      add: async (a: Parameters<typeof activities.add>[0]) => {
        await committed;
        return activities.add(a);
      },
    };
    const flow = createHandOffFlow({ link, activities: slow, parseGpx, now: () => NOW });
    link.stage(offer(A, "2026-03-01T10:00:00Z"));

    const pass = flow.run();
    await new Promise((r) => setTimeout(r, 0));
    const restore = flow.hold(async () => {
      commit();
      return await pass;
    });

    expect(await restore).toEqual({ stored: 1, released: 0, unreadable: 0 });
    expect(link.released()).toEqual([]);
    expect((await link.pendingActivities()).map((p) => p.activityId)).toEqual([A]);
  });

  it("starts no offer while held, and takes it on the first run after the hold", async () => {
    const { link, activities, flow } = setup();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));

    expect(await flow.hold(() => flow.run())).toEqual({
      stored: 0,
      released: 0,
      unreadable: null,
    });
    expect(await activities.list()).toEqual([]);
    expect(await link.pendingActivities()).toHaveLength(1);

    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 0 });
    expect(link.released()).toEqual([A]);
  });

  it("returns what the held work returns, and ends the hold when that work fails", async () => {
    const { link, flow } = setup();
    await expect(flow.hold(async () => "done")).resolves.toBe("done");
    await expect(
      flow.hold(async () => {
        throw new Error("restore failed");
      }),
    ).rejects.toThrow("restore failed");

    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    expect(await flow.run()).toEqual({ stored: 1, released: 1, unreadable: 0 });
  });
});

describe("the hold of the restores of all screens", () => {
  /** Begins a restore and returns what ends it. */
  function restoreOf(hold: ReturnType<typeof createRestoreHold>, alone: () => void) {
    let end = () => {};
    const work = new Promise<void>((resolve) => {
      end = resolve;
    });
    const over = hold.during(() => work, alone);
    return () => {
      end();
      return over;
    };
  }

  it("lasts until the last of two restores ends, and is told to each screen that is there then", async () => {
    const hold = createRestoreHold();
    const heard: string[] = [];
    hold.onEnd(() => heard.push("first"));
    const leave = hold.onEnd(() => heard.push("gone"));
    const endFirst = restoreOf(hold, () => heard.push("alone"));
    const endSecond = restoreOf(hold, () => heard.push("alone"));
    hold.onEnd(() => heard.push("second"));
    leave();

    await endFirst();
    expect({ held: hold.held(), heard }).toEqual({ held: true, heard: [] });
    await endSecond();
    expect({ held: hold.held(), heard }).toEqual({ held: false, heard: ["first", "second"] });
    await restoreOf(hold, () => heard.push("alone"))();
    expect(heard).toEqual(["first", "second", "first", "second"]);
  });

  it("is told to the screen of the last restore alone when no screen is there", async () => {
    const hold = createRestoreHold();
    const heard: string[] = [];
    hold.onEnd(() => heard.push("gone"))();
    const endFirst = restoreOf(hold, () => heard.push("first"));
    const endSecond = restoreOf(hold, () => heard.push("second"));
    await endFirst();
    await endSecond();
    expect(heard).toEqual(["second"]);
  });
});

describe("the hand-offs of two screens at once over one staged walk", () => {
  function twoScreens() {
    const { link, activities } = setup();
    link.stage(offer(A, "2026-03-01T10:00:00Z"));
    const fs = createMemoryFileStore();
    const flowOn = (own: Partial<typeof link> = {}) =>
      createHandOffFlow({
        link: { ...link, ...own },
        activities,
        parseGpx,
        now: () => NOW,
        releaseFailures: createReleaseFailures(fs),
      });
    return { link, activities, fs, flowOn };
  }
  const nothingFailed = { unreadable: 0, stuck: 0 };

  it("store it once, and a release of the copy that is gone is no failure", async () => {
    const { link, activities, fs, flowOn } = twoScreens();
    const both = await Promise.all([flowOn().run(), flowOn().run()]);
    expect(both).toEqual([
      { stored: 1, released: 1, ...nothingFailed },
      { stored: 0, released: 1, ...nothingFailed },
    ]);
    expect(link.released()).toEqual([A, A]);
    expect(await activities.list()).toHaveLength(1);
    expect([...fs.files.keys()]).toEqual([]);
  });

  it("count nothing when the copy goes between the list and the read of the other", async () => {
    const { link, activities, fs, flowOn } = twoScreens();
    const late = flowOn({
      readActivity: async (id) => {
        await flowOn().run();
        return link.readActivity(id);
      },
    });
    expect(await late.run()).toEqual({ stored: 0, released: 0, ...nothingFailed });
    expect(await activities.list()).toHaveLength(1);
    expect([...fs.files.keys()]).toEqual([]);
  });
});
