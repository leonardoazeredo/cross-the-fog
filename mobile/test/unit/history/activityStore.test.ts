import { describe, expect, it, vi } from "vitest";
import { migrate } from "../../../src/db/schema.js";
import { createActivityStore } from "../../../src/history/activityStore.js";
import { createMemoryActivityStore } from "../../../src/history/memoryStores.js";
import type { ActivityStore } from "../../../src/history/types.js";
import { createNodeSqliteDriver } from "../../support/nodeSqliteDriver.js";
import { activity } from "./fixtures.js";

const impls: [string, () => Promise<ActivityStore>][] = [
  [
    "sqlite",
    async () => {
      const db = createNodeSqliteDriver(":memory:");
      await migrate(db);
      return createActivityStore(db);
    },
  ],
  ["memory", async () => createMemoryActivityStore()],
];

describe.each(impls)("activity store (%s)", (_name, make) => {
  it("stores a new activity", async () => {
    const s = await make();
    expect(await s.add(activity())).toEqual({ stored: true });
  });

  it("leaves the first record alone when the same id comes again", async () => {
    const s = await make();
    await s.add(activity({ gpx: "first" }));
    expect(await s.add(activity({ gpx: "second" }))).toEqual({ stored: false });
    expect(await s.gpx(activity().id)).toBe("first");
    expect(await s.list()).toHaveLength(1);
  });

  it("lists newest start first with the summary fields only", async () => {
    const s = await make();
    await s.add(
      activity({ id: "a0000000-0000-4000-8000-000000000001", startedAt: "2026-01-01T08:00:00Z" }),
    );
    await s.add(
      activity({
        id: "a0000000-0000-4000-8000-000000000002",
        startedAt: "2026-02-01T08:00:00Z",
        routeId: "22222222-2222-4222-8222-222222222222",
      }),
    );
    await s.add(
      activity({ id: "a0000000-0000-4000-8000-000000000003", startedAt: "2026-02-01T08:00:00.5Z" }),
    );
    const list = await s.list();
    expect(list.map((a) => a.id.slice(-1))).toEqual(["3", "2", "1"]);
    expect(list[1]?.routeId).toBe("22222222-2222-4222-8222-222222222222");
    expect(list[0]).not.toHaveProperty("gpx");
    expect(list[0]).not.toHaveProperty("track");
    expect(list[0]).not.toHaveProperty("receivedAt");
    expect(list[0]).not.toHaveProperty("routeId");
  });

  it("gives back the record with its track, and the GPX only from gpx()", async () => {
    const s = await make();
    const a = activity({ routeId: "22222222-2222-4222-8222-222222222222" });
    await s.add(a);
    const { gpx, ...detail } = a;
    expect(await s.get(a.id)).toEqual(detail);
    expect(await s.gpx(a.id)).toBe(gpx);
  });

  it("returns null for an unknown id", async () => {
    const s = await make();
    const unknown = "33333333-3333-4333-8333-333333333333";
    expect(await s.get(unknown)).toBeNull();
    expect(await s.gpx(unknown)).toBeNull();
  });

  it("deletes once, then reports nothing to delete", async () => {
    const s = await make();
    await s.add(activity());
    expect(await s.delete(activity().id)).toBe(true);
    expect(await s.delete(activity().id)).toBe(false);
    expect(await s.get(activity().id)).toBeNull();
  });

  it("does not share state with the record that was added", async () => {
    const s = await make();
    const a = activity();
    await s.add(a);
    a.track.push({ t: 9, lat: 0, lon: 0 });
    expect((await s.get(a.id))?.track).toHaveLength(2);
  });
});

describe("activity store (sqlite) at rest", () => {
  it("keeps the GPX deflated, not as text", async () => {
    const db = createNodeSqliteDriver(":memory:");
    await migrate(db);
    const gpx = `<gpx>${'<trkpt lat="48.1" lon="11.5"/>'.repeat(100)}</gpx>`;
    await createActivityStore(db).add(activity({ gpx }));
    const [row] = await db.all<{ gpx_deflated: Uint8Array }>("SELECT gpx_deflated FROM activities");
    expect(row?.gpx_deflated).toBeInstanceOf(Uint8Array);
    expect(row?.gpx_deflated.length).toBeLessThan(gpx.length / 4);
    expect(new TextDecoder().decode(row?.gpx_deflated)).not.toContain("<gpx>");
    expect(await createActivityStore(db).gpx(activity().id)).toBe(gpx);
    expect(await createActivityStore(db).get(activity().id)).not.toHaveProperty("gpx");
  });

  it("still returns the track when the stored GPX cannot be inflated", async () => {
    const db = createNodeSqliteDriver(":memory:");
    await migrate(db);
    await createActivityStore(db).add(activity());
    await db.run("UPDATE activities SET gpx_deflated = ?", [new Uint8Array([1, 2, 3])]);
    const detail = await createActivityStore(db).get(activity().id);
    expect(detail?.track).toEqual(activity().track);
    await expect(createActivityStore(db).gpx(activity().id)).rejects.toThrow(/invalid zlib data/);
    await expect(createActivityStore(db).gpx("unknown-id")).resolves.toBeNull();
  });

  it("rejects a stored GPX whose checksum is wrong instead of returning corrupted text", async () => {
    const db = createNodeSqliteDriver(":memory:");
    await migrate(db);
    await createActivityStore(db).add(activity());
    const [row] = await db.all<{ gpx_deflated: Uint8Array }>("SELECT gpx_deflated FROM activities");
    const damaged = (row as { gpx_deflated: Uint8Array }).gpx_deflated.slice();
    damaged[damaged.length - 1] = (damaged[damaged.length - 1] as number) ^ 0xff;
    await db.run("UPDATE activities SET gpx_deflated = ?", [damaged]);
    await expect(createActivityStore(db).gpx(activity().id)).rejects.toThrow(/checksum/);
    expect((await createActivityStore(db).get(activity().id))?.track).toEqual(activity().track);
  });
});

describe("activity store order", () => {
  async function make() {
    const db = createNodeSqliteDriver(":memory:");
    await migrate(db);
    return createActivityStore(db);
  }

  it("breaks a tie on the start time by id, descending", async () => {
    const s = await make();
    const at = "2026-01-01T08:00:00Z";
    await s.add(activity({ id: "a0000000-0000-4000-8000-000000000001", startedAt: at }));
    await s.add(activity({ id: "a0000000-0000-4000-8000-000000000003", startedAt: at }));
    await s.add(activity({ id: "a0000000-0000-4000-8000-000000000002", startedAt: at }));
    expect((await s.list()).map((i) => i.id.slice(-1))).toEqual(["3", "2", "1"]);
  });

  it("orders by the instant, not the text, when a time carries an offset", async () => {
    const s = await make();
    // 07:00-05:00 is 12:00Z, later than 08:00Z although the text sorts earlier, and it has the lower id.
    await s.add(
      activity({
        id: "a0000000-0000-4000-8000-000000000001",
        startedAt: "2026-01-01T07:00:00-05:00",
      }),
    );
    await s.add(
      activity({ id: "a0000000-0000-4000-8000-000000000002", startedAt: "2026-01-01T08:00:00Z" }),
    );
    expect((await s.list()).map((i) => i.id.slice(-1))).toEqual(["1", "2"]);
  });
});

describe("activity store with a row whose JSON does not parse", () => {
  const GOOD = "a0000000-0000-4000-8000-000000000001";
  const BAD = "a0000000-0000-4000-8000-000000000002";
  async function make() {
    const db = createNodeSqliteDriver(":memory:");
    await migrate(db);
    const s = createActivityStore(db);
    await s.add(activity({ id: GOOD, startedAt: "2026-01-01T08:00:00Z" }));
    await s.add(activity({ id: BAD, startedAt: "2026-02-01T08:00:00Z" }));
    return { s, db };
  }

  it("lists the other rows and counts the one it could not read", async () => {
    const { s, db } = await make();
    await db.run("UPDATE activities SET stats_json = '{' WHERE id = ?", [BAD]);
    const got = await s.listReadable();
    expect(got.items.map((i) => i.id)).toEqual([GOOD]);
    expect(got.unreadable).toBe(1);
    expect((await s.list()).map((i) => i.id)).toEqual([GOOD]);
  });

  it("logs nothing that quotes the row, since a JSON.parse error message carries its input", async () => {
    const { s, db } = await make();
    const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
    const error = vi.spyOn(console, "error").mockImplementation(() => {});
    try {
      await db.run("UPDATE activities SET stats_json = '{planted-row-text' WHERE id = ?", [BAD]);
      expect((await s.listReadable()).unreadable).toBe(1);
      expect(JSON.stringify([...warn.mock.calls, ...error.mock.calls])).not.toContain(
        "planted-row-text",
      );
    } finally {
      warn.mockRestore();
      error.mockRestore();
    }
  });

  it("counts a row with a stats value that is not an object", async () => {
    const { s, db } = await make();
    await db.run("UPDATE activities SET stats_json = 'null' WHERE id = ?", [BAD]);
    expect((await s.listReadable()).unreadable).toBe(1);
  });

  it("counts nothing when every row reads", async () => {
    const { s } = await make();
    expect((await s.listReadable()).unreadable).toBe(0);
  });

  it("still throws from get for the bad row", async () => {
    const { s, db } = await make();
    await db.run("UPDATE activities SET track_json = '[secret' WHERE id = ?", [BAD]);
    await expect(s.get(BAD)).rejects.toThrow(SyntaxError);
    expect((await s.get(GOOD))?.id).toBe(GOOD);
  });
});
