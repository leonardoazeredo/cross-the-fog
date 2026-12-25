import { createHash } from "node:crypto";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { RestoreFailedAfterStagingError } from "../../src/backup/restore.js";
import type { NativeToWeb, WebToNative } from "../../src/bridge/protocol.js";
import type { Controller } from "../../src/controller.js";
import { createController } from "../../src/controller.js";
import { COPY } from "../../src/copy.js";
import { createBackupFlows } from "../../src/flows/backup.js";
import type { Flows } from "../../src/flows/types.js";
import { createReloadGuard } from "../../src/fog/reloadGuard.js";
import type { SourceFile } from "../../src/fog/store.js";
import { createFogStore } from "../../src/fog/store.js";
import type { MemoryFileStore } from "../support/memoryFileStore.js";
import { createMemoryFileStore } from "../support/memoryFileStore.js";

const A = new Uint8Array([1, 2, 3]);
const B = new Uint8Array([4, 5, 6]);
const C = new Uint8Array([7, 8, 9]);
const aSrc = "file:///cache/a.zip";
const bSrc = "file:///cache/b.zip";
const cSrc = "file:///cache/c.zip";
const LONG = new Uint8Array(9).fill(1);
const longSrc = "file:///cache/long.zip";
const sources = { [aSrc]: A, [bSrc]: B, [cSrc]: C, [longSrc]: LONG };
const NOW = Date.parse("2026-10-01T09:00:00.000Z");

const ready: WebToNative = { v: 1, type: "ready" };
const pickBackup: WebToNative = { v: 1, type: "pickBackup" };

function sha(bytes: Uint8Array): string {
  return createHash("sha256").update(bytes).digest("hex");
}

function deferred<T>(): { promise: Promise<T>; resolve(v: T): void; reject(e: unknown): void } {
  let res!: (v: T) => void;
  let rej!: (e: unknown) => void;
  const promise = new Promise<T>((resolve, reject) => {
    res = resolve;
    rej = reject;
  });
  return { promise, resolve: res, reject: rej };
}

interface Harness {
  fs: MemoryFileStore;
  store: ReturnType<typeof createFogStore>;
  c: Controller;
  sent: NativeToWeb[];
  remounts: { count: number; load: number };
  notified: string[];
  released: string[];
  exited: { value: boolean };
  clock: { value: number };
  picks: Array<SourceFile | null>;
  pickFile: ReturnType<typeof vi.fn>;
  confirmReplace: ReturnType<typeof vi.fn>;
  confirmClear: ReturnType<typeof vi.fn>;
  shareExport: ReturnType<typeof vi.fn>;
  openExternal: ReturnType<typeof vi.fn>;
  openAbout: ReturnType<typeof vi.fn>;
  openPairing: ReturnType<typeof vi.fn>;
  busy: boolean[];
  flows: { [K in keyof Flows]-?: ReturnType<typeof vi.fn> };
  devAddActivity: ReturnType<typeof vi.fn>;
}

function createHarness(
  opts: {
    devHandler?: boolean;
    releaseFails?: boolean;
    releasing?: (uri: string) => Promise<void>;
    bareFlows?: boolean;
    chunkBytes?: number;
  } = {},
): Harness {
  const fs = createMemoryFileStore({ sources });
  const clock = { value: NOW };
  const store = createFogStore(fs, {
    sha256Hex: (b) => Promise.resolve(sha(b)),
    now: () => clock.value,
  });
  const guard = createReloadGuard(fs);
  const sent: NativeToWeb[] = [];
  const remounts = { count: 0, load: 0 };
  const notified: string[] = [];
  const released: string[] = [];
  const exited = { value: false };
  const picks: Array<SourceFile | null> = [];
  const pickFile = vi.fn(() => Promise.resolve(picks.shift() ?? null));
  const confirmReplace = vi.fn(() => Promise.resolve(true));
  const confirmClear = vi.fn(() => Promise.resolve(true));
  const shareExport = vi.fn(() => Promise.resolve());
  const openExternal = vi.fn(() => Promise.resolve());
  const openAbout = vi.fn();
  const openPairing = vi.fn();
  const busy: boolean[] = [];
  const devAddActivity = vi.fn(() => Promise.resolve());
  const done = () => Promise.resolve();
  const flows = {
    ready: vi.fn(done),
    sendRoute: vi.fn(done),
    needTrack: vi.fn(done),
    deleteActivity: vi.fn(done),
    retryHistory: vi.fn(done),
    unpair: vi.fn(done),
    exportBinary: vi.fn(done),
    backup: vi.fn(done),
    restore: vi.fn(() => Promise.resolve(false)),
    settings: vi.fn(done),
    settingsApplied: vi.fn(done),
  };

  const c = createController({
    store,
    guard,
    fs,
    send: (msg) => sent.push(msg),
    remount: (load) => {
      remounts.count++;
      remounts.load = load;
    },
    pickFile,
    confirmReplace,
    confirmClear,
    notify: (text) => notified.push(text),
    shareExport,
    openExternal,
    openAbout,
    openPairing,
    exitApp: () => {
      exited.value = true;
    },
    releaseSource: (uri) => {
      released.push(uri);
      return opts.releaseFails
        ? Promise.reject(new Error(`cannot delete ${uri} under /data/user/0`))
        : (opts.releasing?.(uri) ?? Promise.resolve());
    },
    now: () => clock.value,
    setBusy: (on) => busy.push(on),
    chunkBytes: opts.chunkBytes ?? 1_048_576,
    flows: opts.bareFlows
      ? {
          ready: flows.ready,
          sendRoute: flows.sendRoute,
          needTrack: flows.needTrack,
          deleteActivity: flows.deleteActivity,
          retryHistory: flows.retryHistory,
          unpair: flows.unpair,
        }
      : flows,
    ...(opts.devHandler === false ? {} : { devAddActivity }),
  });

  return {
    fs,
    store,
    c,
    sent,
    remounts,
    notified,
    released,
    exited,
    clock,
    picks,
    pickFile,
    confirmReplace,
    confirmClear,
    shareExport,
    openExternal,
    openAbout,
    openPairing,
    busy,
    flows,
    devAddActivity,
  };
}

async function saveToStore(
  store: ReturnType<typeof createFogStore>,
  uri: string,
  name: string,
): Promise<void> {
  await store.beginImport({ uri, name }, "picker");
  await store.promotePending();
}

// A spy left on the console would hand its lines to the next test.
afterEach(() => vi.restoreAllMocks());

it("first run sends none", async () => {
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage(ready);
  expect(h.sent).toEqual([{ v: 1, type: "none" }]);
});

it("tells the flows the page is ready once it has the reload message", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  h.flows.ready.mockImplementation(async () => {
    expect(h.sent.map((m) => m.type)).toEqual(["reload"]);
  });
  await h.c.start();
  await h.c.onWebMessage(ready);
  expect(h.flows.ready).toHaveBeenCalledTimes(1);
});

it("tells the flows again each time the page reloads", async () => {
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage(ready);
  expect(h.flows.ready).toHaveBeenCalledTimes(2);
});

it("keeps the reload going when the flows' ready throws", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  h.flows.ready.mockRejectedValue(new Error("flow bug"));
  await h.c.start();
  // The flow's failure reaches the caller; the reload the controller already sent is not undone by it.
  await expect(h.c.onWebMessage(ready)).rejects.toThrow("flow bug");
  expect(h.sent.map((m) => m.type)).toContain("reload");
  h.sent.length = 0;

  await h.c.onWebMessage({ v: 1, type: "needBytes", fingerprint: sha(A) });
  expect(h.sent.at(-1)).toMatchObject({ type: "chunk", fingerprint: sha(A), index: 0 });
});

it("reloads the saved copy", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  expect(h.sent).toEqual([
    {
      v: 1,
      type: "reload",
      fingerprint: sha(A),
      name: "a.zip",
      savedAt: "2026-10-01T09:00:00.000Z",
      size: 3,
      role: "current",
    },
  ]);
});

it("streams only the active copy", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  h.sent.length = 0;

  await h.c.onWebMessage({ v: 1, type: "needBytes", fingerprint: sha(B) });
  expect(h.sent).toHaveLength(0);

  await h.c.onWebMessage({ v: 1, type: "needBytes", fingerprint: sha(A) });
  expect(h.sent.at(-1)).toMatchObject({ type: "chunk", fingerprint: sha(A), index: 0 });
});

it("imports a picked backup and keeps it after a good load", async () => {
  const h = createHarness();
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  expect(h.remounts.count).toBe(1);
  expect(h.released).toContain(bSrc);
  await h.c.onWebMessage(ready);
  expect(h.sent.at(-1)).toMatchObject({ type: "reload", role: "pending", fingerprint: sha(B) });
  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(B), ok: true, tiles: 2 });
  expect((await h.store.current())?.sha256).toBe(sha(B));
  expect(h.remounts.count).toBe(1);
});

it("a bad import keeps the saved fog and says so", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  expect(h.remounts.count).toBe(1);
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage({
    v: 1,
    type: "loaded",
    fingerprint: sha(B),
    ok: false,
    reason: "noTiles",
  });
  expect((await h.store.current())?.sha256).toBe(sha(A));
  expect(h.remounts.count).toBe(2);
  h.sent.length = 0;
  await h.c.onWebMessage(ready);
  expect(h.sent.at(-2)).toMatchObject({ type: "reload", role: "current", fingerprint: sha(A) });
  expect(h.sent.at(-1)).toEqual({ v: 1, type: "notice", text: COPY.notABackup });
});

it("a bad first import says so with nothing saved", async () => {
  const h = createHarness();
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  expect(h.remounts.count).toBe(1);
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage({
    v: 1,
    type: "loaded",
    fingerprint: sha(B),
    ok: false,
    reason: "noTiles",
  });
  expect(h.remounts.count).toBe(2);
  h.sent.length = 0;
  await h.c.onWebMessage(ready);
  expect(h.sent[0]).toEqual({ v: 1, type: "none" });
  expect(h.sent[1]).toEqual({ v: 1, type: "notice", text: COPY.notABackup });
});

it("RF2: a second pickBackup during the pick is ignored", async () => {
  const h = createHarness();
  await h.c.start();
  const pick = deferred<SourceFile | null>();
  h.pickFile.mockReturnValueOnce(pick.promise);
  void h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledTimes(1);
  pick.resolve(null);
});

it("RF2: a share during an import waits, then asks", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const pick = deferred<SourceFile | null>();
  h.pickFile.mockReturnValueOnce(pick.promise);
  const pickMsg = h.c.onWebMessage(pickBackup);

  await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
  expect(h.confirmReplace).not.toHaveBeenCalled();

  pick.resolve({ uri: bSrc, name: "b.zip" });
  await pickMsg;
  expect(h.remounts.count).toBe(1);

  await h.c.onWebMessage(ready);
  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(B), ok: true, tiles: 2 });

  expect(h.confirmReplace).toHaveBeenCalledWith("c.zip");
  expect(h.remounts.count).toBe(2);
  expect((await h.store.pending())?.sha256).toBe(sha(C));
});

it("asks before replacing with a shared file, and Cancel changes nothing", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  h.confirmReplace.mockResolvedValueOnce(false);
  await h.c.start();
  await h.c.onIncoming({ uri: bSrc, name: "b.zip" });
  expect(h.confirmReplace).toHaveBeenCalledWith("b.zip");
  expect(h.released).toContain(bSrc);
  expect((await h.store.current())?.sha256).toBe(sha(A));
  expect(h.remounts.count).toBe(0);
});

it("imports a shared file without asking when nothing is saved", async () => {
  const h = createHarness();
  await h.c.start();
  await h.c.onIncoming({ uri: bSrc, name: "b.zip" });
  expect(h.confirmReplace).not.toHaveBeenCalled();
  expect(h.remounts.count).toBe(1);
});

it("RF5: a non-zip share or pick gets the toast and no import", async () => {
  const h = createHarness();
  await h.c.start();
  await h.c.onIncoming({ uri: "file:///x/photo.jpg", name: "photo.jpg" });
  h.picks.push({ uri: "file:///x/notes.txt", name: "notes.txt" });
  await h.c.onWebMessage(pickBackup);
  expect(h.notified).toEqual([COPY.zipOnly, COPY.zipOnly]);
  expect(h.remounts.count).toBe(0);
  expect(h.released).toContain("file:///x/photo.jpg");
});

it("trips the guard after two crashed reloads", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  await h.c.onProcessGone();
  await h.c.onWebMessage(ready);
  await h.c.onProcessGone();
  await h.c.onWebMessage(ready);
  expect(h.sent.at(-1)).toEqual({
    v: 1,
    type: "reloadSuspended",
    savedAt: "2026-10-01T09:00:00.000Z",
  });
});

// The saved fog is A, the page died on it twice, and the next start would be suspended.
describe("the count of a page that died, when the same file is imported again", () => {
  const loadedA: WebToNative = { v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 2 };
  let warn: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  });
  afterEach(() => warn.mockRestore());

  const diedOnA = async (times: number) => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    for (let i = 0; i < times; i++) {
      await h.c.onWebMessage(ready);
      await h.c.onProcessGone();
    }
    h.picks.push({ uri: aSrc, name: "a.zip" });
    return h;
  };
  const nextStart = async (h: Harness) => {
    await h.c.onWebMessage(ready);
    return h.sent.findLast((m) => m.type === "reload" || m.type === "reloadSuspended");
  };

  it("is cleared by a kept import", async () => {
    const h = await diedOnA(2);
    await h.c.onWebMessage(ready);
    expect(h.sent.at(-1)).toMatchObject({ type: "reloadSuspended" });
    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage(loadedA);
    expect(h.busy).toEqual([true, false]);
    expect(await nextStart(h)).toMatchObject({ type: "reload", role: "current" });
    expect(noNotice(h)).toEqual([]); // kept, so not dropped with a word
    expect(warn).not.toHaveBeenCalled();
  });

  it("does not keep the import waiting while it is cleared", async () => {
    const h = await diedOnA(1);
    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage(ready);
    const gate = deferred<void>();
    const read = h.fs.readText;
    h.fs.readText = async (name) => {
      if (name === "restoring.json") await gate.promise;
      return read(name);
    };
    const verdict = h.c.onWebMessage(loadedA);
    await vi.waitFor(() => expect(h.busy).toEqual([true, false]));
    gate.resolve();
    await verdict;
  });

  it("stands when that import did not load", async () => {
    const h = await diedOnA(2);
    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage({
      v: 1,
      type: "loaded",
      fingerprint: sha(A),
      ok: false,
      reason: "memory",
    });
    expect(await nextStart(h)).toMatchObject({ type: "reloadSuspended" });
  });

  it("is cleared by the saved copy's verdict, also when the import has staged its copy by then", async () => {
    const h = await diedOnA(1);
    await h.c.onWebMessage(ready); // the second start on it
    const begin = h.store.beginImport;
    vi.spyOn(h.store, "beginImport").mockImplementation(async (...args) => {
      const meta = await begin(...args);
      await h.c.onWebMessage(loadedA);
      return meta;
    });
    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage(ready);
    await h.c.onProcessGone(); // so the import is not what clears it
    expect(await nextStart(h)).toMatchObject({ type: "reload", role: "current" });
  });

  it("keeps the import, and logs the class, when the count cannot be cleared", async () => {
    const h = await diedOnA(1);
    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage(ready);
    const remove = h.fs.remove.bind(h.fs);
    h.fs.remove = async (name) => {
      if (name === "restoring.json") throw new Error("path detail");
      return remove(name);
    };
    await expect(h.c.onWebMessage(loadedA)).resolves.toBeUndefined();
    expect(h.busy).toEqual([true, false]);
    expect(h.notified).toEqual([]);
    expect(await h.store.pending()).toBeNull();
    expect(warn.mock.calls).toEqual([
      ["crossfog: controller could not clear the reload attempts", "Error"],
    ]);
    await nextStart(h);
    expect(noNotice(h)).toEqual([]); // kept, so not dropped with a word
  });

  it.each([
    ["read", "while the store is read for it", true],
    ["read", "after the page was replaced", false],
    ["deleted", "while the store is read for it", true],
    ["deleted", "after the page was replaced", false],
  ] as const)(
    "ends no import when the saved copy's verdict cannot clear it (not %s, the import staged %s)",
    async (how, _w, during) => {
      const h = createHarness();
      await saveToStore(h.store, aSrc, "a.zip");
      await h.c.start();
      await h.c.onWebMessage(ready, 0);
      const gate = during ? holdNextPending(h) : null;
      const verdict = during ? h.c.onWebMessage(loadedA, 0) : null;
      await gate?.reached;
      h.picks.push({ uri: bSrc, name: "b.zip" });
      await h.c.onWebMessage(pickBackup, 0);
      const op = how === "read" ? "readText" : "remove";
      const real = h.fs[op] as (name: string) => Promise<unknown>;
      h.fs[op] = (async (name: string) => {
        if (name === "restoring.json") throw new Error("path detail");
        return real.call(h.fs, name);
      }) as never;
      gate?.release();
      await (verdict ?? h.c.onWebMessage(loadedA, 0));
      h.fs[op] = real as never;

      expect(warn.mock.calls).toContainEqual([
        "crossfog: controller could not clear the reload attempts",
        "Error",
      ]);
      expect(h.busy).toEqual([true]);
      await h.c.onWebMessage(ready, 1);
      await h.c.onWebMessage(loadedB, 1);
      expect(h.busy).toEqual([true, false]);
      expect((await h.store.current())?.sha256).toBe(sha(B));
      expect([...h.notified, ...noNotice(h)]).toEqual([]);
    },
  );
});

describe("a saved copy the phone could not read", () => {
  const needBytesA: WebToNative = { v: 1, type: "needBytes", fingerprint: sha(A) };
  const suspended = (h: Harness) => h.sent.some((m) => m.type === "reloadSuspended");
  let warn: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  });
  afterEach(() => warn.mockRestore());
  const started = async (opts?: { chunkBytes: number }) => {
    const h = createHarness(opts);
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    return h;
  };
  const unreadable = async () => {
    throw new Error("path detail");
  };
  // A start whose copy goes bad after the page was told of it. The page asks twice, as it may: one attempt is meant.
  const failedStart = async (h: Harness, damage: (h: Harness) => void) => {
    await h.c.onWebMessage(ready);
    const { list, readBytes } = h.fs;
    const files = new Map(h.fs.files);
    damage(h);
    await h.c.onWebMessage(needBytesA);
    await h.c.onWebMessage(needBytesA);
    Object.assign(h.fs, { list, readBytes });
    for (const [name, data] of files) if (name !== "restoring.json") h.fs.files.set(name, data);
  };
  const noRead = (h: Harness) => {
    h.fs.readBytes = unreadable;
  };

  const NOT_SENT = ["crossfog: controller could not send the saved fog to the page", "Error"];
  it.each<[string, (h: Harness) => void, string[]]>([
    ["the file cannot be read", noRead, NOT_SENT],
    ["the file is missing", (h) => h.fs.files.delete(`${sha(A)}.zip`), NOT_SENT],
    [
      "its pointer cannot be read",
      (h) => {
        h.fs.list = unreadable;
      },
      ["crossfog: controller could not read the saved fog for the page", "Error"],
    ],
    [
      "the folder lists as empty",
      (h) => {
        h.fs.list = async () => [];
      },
      ["crossfog: controller could not read the saved fog for the page", "SavedFogUnreadError"],
    ],
    [
      "its pointer is gone",
      (h) => h.fs.files.delete("current-000001.json"),
      ["crossfog: controller the page asked for a copy the store no longer has"],
    ],
  ])("does not count towards the guard when %s", async (_w, damage, line) => {
    const h = await started();
    for (let i = 0; i < 4; i++) await failedStart(h, damage);
    expect(h.sent.filter((m) => m.type === "reload")).toHaveLength(4);
    expect(suspended(h)).toBe(false);
    expect(h.fs.files.has("restoring.json")).toBe(false);
    expect(warn.mock.calls).toEqual(Array(8).fill(line)); // four starts that ask twice each
  });

  it("keeps a dead page's count when the same file, imported next, cannot be read", async () => {
    const h = await started();
    await h.c.onWebMessage(ready);
    await h.c.onProcessGone();
    const before = h.fs.files.get("restoring.json");
    h.picks.push({ uri: aSrc, name: "a.zip" });
    await h.c.onWebMessage(pickBackup);
    await failedStart(h, noRead);
    expect(h.fs.files.get("restoring.json")).toEqual(before);
  });

  it("keeps the count of a start before it in which the page died", async () => {
    const h = await started();
    await h.c.onWebMessage(ready);
    await h.c.onProcessGone();
    await failedStart(h, noRead);
    await h.c.onWebMessage(ready);
    await h.c.onProcessGone();
    await h.c.onWebMessage(ready);
    expect(suspended(h)).toBe(true);
  });

  it("still counts a start whose page got a part of the copy before the sending failed", async () => {
    const h = await started({ chunkBytes: 1 });
    const push = h.sent.push.bind(h.sent);
    h.sent.push = (msg) => {
      if (msg.type === "chunk" && msg.index === 1) throw new Error("path detail");
      return push(msg);
    };
    for (let i = 0; i < 2; i++) {
      await h.c.onWebMessage(ready);
      await h.c.onWebMessage(needBytesA);
    }
    expect(h.sent.flatMap((m) => (m.type === "chunk" ? [m.index] : []))).toEqual([0, 0]);
    await h.c.onWebMessage(ready);
    expect(suspended(h)).toBe(true);
  });

  it("still counts a start whose page got the whole copy and asked again in vain", async () => {
    const h = await started();
    for (let i = 0; i < 2; i++) {
      await h.c.onWebMessage(ready);
      await h.c.onWebMessage(needBytesA);
      const read = h.fs.readBytes;
      h.fs.readBytes = unreadable;
      await h.c.onWebMessage(needBytesA);
      h.fs.readBytes = read;
    }
    await h.c.onWebMessage(ready);
    expect(suspended(h)).toBe(true);
  });

  it("still counts a start whose page died during the read", async () => {
    const h = await started();
    for (let i = 0; i < 2; i++) {
      const read = h.fs.readBytes;
      const gate = deferred<Uint8Array>();
      h.fs.readBytes = () => gate.promise;
      await h.c.onWebMessage(ready);
      const asking = h.c.onWebMessage(needBytesA);
      await new Promise((resolve) => setTimeout(resolve, 0));
      await h.c.onProcessGone();
      gate.reject(new Error("path detail"));
      await asking;
      h.fs.readBytes = read;
    }
    await h.c.onWebMessage(ready);
    expect(suspended(h)).toBe(true);
  });

  it("logs a count it could not take back by class, and does not reject", async () => {
    const h = await started();
    await h.c.onWebMessage(ready);
    h.fs.readBytes = unreadable;
    h.fs.remove = unreadable;
    await expect(h.c.onWebMessage(needBytesA)).resolves.toBeUndefined();
    expect(warn.mock.calls).toEqual([
      NOT_SENT,
      ["crossfog: controller could not take back a reload attempt", "Error"],
    ]);
  });
});

it("Retry lifts the suspension", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  await h.c.onProcessGone();
  await h.c.onWebMessage(ready);
  await h.c.onProcessGone();
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage({ v: 1, type: "retryReload" });
  await h.c.onWebMessage(ready);
  expect(h.sent.at(-1)).toMatchObject({ type: "reload", role: "current" });
});

it("Clear asks first, then empties the store", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  h.confirmClear.mockResolvedValueOnce(false);
  await h.c.onWebMessage({ v: 1, type: "clearSavedFog" });
  expect(await h.store.current()).not.toBeNull();
  expect(h.remounts.count).toBe(0);
  await h.c.onWebMessage({ v: 1, type: "clearSavedFog" });
  expect(await h.store.current()).toBeNull();
  expect(h.remounts.count).toBe(1);
});

it("an import that crashes the WebView is discarded with a notice", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  expect(h.remounts.count).toBe(1);
  await h.c.onWebMessage(ready);
  await h.c.onProcessGone();
  expect(await h.store.pending()).toBeNull();
  expect(h.remounts.count).toBe(2);
  h.sent.length = 0;
  await h.c.onWebMessage(ready);
  expect(h.sent.at(-2)).toMatchObject({ type: "reload", role: "current", fingerprint: sha(A) });
  expect(h.sent.at(-1)).toEqual({ v: 1, type: "notice", text: COPY.importFailed });
});

it("an import left over from an app crash is discarded at start", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
  await h.c.start();
  expect(await h.store.pending()).toBeNull();
  await h.c.onWebMessage(ready);
  expect(h.sent.at(-2)).toMatchObject({ type: "reload", role: "current", fingerprint: sha(A) });
  expect(h.sent.at(-1)).toEqual({ v: 1, type: "notice", text: COPY.importFailed });
});

it("an export failure shows a toast", async () => {
  const h = createHarness();
  await h.c.start();
  h.shareExport.mockRejectedValueOnce(new Error("share failed"));
  await h.c.onWebMessage({
    v: 1,
    type: "export",
    filename: "fog.json",
    mime: "application/json",
    text: "{}",
  });
  expect(h.notified).toContain(COPY.exportFailed);
});

it("back twice within 2 s exits", async () => {
  const h = createHarness();
  await h.c.start();
  h.c.onBackPressed();
  await h.c.onWebMessage({ v: 1, type: "back:result", handled: false });
  expect(h.notified).toContain(COPY.pressBackAgain);
  expect(h.exited.value).toBe(false);
  h.clock.value += 1500;
  h.c.onBackPressed();
  await h.c.onWebMessage({ v: 1, type: "back:result", handled: false });
  expect(h.exited.value).toBe(true);
});

it("back twice over 2 s apart shows two toasts and no exit", async () => {
  const h = createHarness();
  await h.c.start();
  h.c.onBackPressed();
  await h.c.onWebMessage({ v: 1, type: "back:result", handled: false });
  h.clock.value += 2500;
  h.c.onBackPressed();
  await h.c.onWebMessage({ v: 1, type: "back:result", handled: false });
  expect(h.notified).toHaveLength(2);
  expect(h.notified[1]).toBe(COPY.pressBackAgain);
  expect(h.exited.value).toBe(false);
});

it("forwards the back button to the page", async () => {
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage(ready);
  h.sent.length = 0;
  h.c.onBackPressed();
  expect(h.sent.at(-1)).toEqual({ v: 1, type: "back" });
});

it("onBackPressed before ready sends nothing", async () => {
  const h = createHarness();
  await h.c.start();
  h.c.onBackPressed();
  expect(h.sent).toHaveLength(0);
});

it("openExternal delegates to the dep", async () => {
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage({ v: 1, type: "openExternal", url: "https://fogofworld.app" });
  expect(h.openExternal).toHaveBeenCalledWith("https://fogofworld.app");
});

it("openExternal that rejects tells the user and does not throw", async () => {
  const warn = vi.spyOn(console, "warn").mockImplementation(() => {});
  const h = createHarness();
  h.openExternal.mockRejectedValueOnce(new Error("no app for https://private.example/x"));
  await h.c.start();
  await expect(
    h.c.onWebMessage({ v: 1, type: "openExternal", url: "https://private.example/x" }),
  ).resolves.toBeUndefined();
  expect(h.notified).toEqual([COPY.openLinkFailed]);
  expect(JSON.stringify(warn.mock.calls)).not.toContain("private.example");
  warn.mockRestore();
});

it.each(["openAbout", "openPairing"] as const)("%s delegates to the dep", async (type) => {
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage({ v: 1, type });
  expect([h.openAbout, h.openPairing].map((fn) => fn.mock.calls.length)).toEqual(
    type === "openAbout" ? [1, 0] : [0, 1],
  );
});

it("unpair goes to the flow", async () => {
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage({ v: 1, type: "unpair" });
  expect(h.flows.unpair).toHaveBeenCalledOnce();
});

it("back:result with handled=true does not exit or notify", async () => {
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage({ v: 1, type: "back:result", handled: true });
  expect(h.exited.value).toBe(false);
  expect(h.notified).toHaveLength(0);
});

it("a successful reload resets the crash guard so a later crash does not suspend", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  await h.c.onProcessGone();
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 5 });
  await h.c.onProcessGone();
  h.sent.length = 0;
  await h.c.onWebMessage(ready);
  expect(h.sent.at(-1)).toMatchObject({ type: "reload", role: "current" });
});

it("loaded with wrong fingerprint and no pending is a no-op", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  const remountsBefore = h.remounts.count;
  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(B), ok: true, tiles: 1 });
  expect(h.remounts.count).toBe(remountsBefore);
  expect((await h.store.current())?.sha256).toBe(sha(A));
});

it("loaded with non-matching pending fingerprint is a no-op", async () => {
  const h = createHarness();
  await h.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
  await h.c.start();
  await h.c.onWebMessage(ready);
  const remountsBefore = h.remounts.count;
  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(C), ok: true, tiles: 1 });
  expect(h.remounts.count).toBe(remountsBefore);
});

it("RF2: queued share is processed after a bad import", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const pick = deferred<SourceFile | null>();
  h.pickFile.mockReturnValueOnce(pick.promise);
  const pickMsg = h.c.onWebMessage(pickBackup);

  await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
  expect(h.confirmReplace).not.toHaveBeenCalled();

  pick.resolve({ uri: bSrc, name: "b.zip" });
  await pickMsg;
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage({
    v: 1,
    type: "loaded",
    fingerprint: sha(B),
    ok: false,
    reason: "noTiles",
  });

  expect(h.confirmReplace).toHaveBeenCalledWith("c.zip");
  expect(h.remounts.count).toBeGreaterThanOrEqual(2);
});

it.each([
  ["a load with damaged tiles", { ok: true, tiles: 2, corrupt: 1 }, COPY.damagedTiles(1)],
  ["a failed load", { ok: false, reason: "noTiles" }, COPY.notABackup],
  ["a broken archive", { ok: false, reason: "corrupt" }, COPY.damagedBackup],
] as const)(
  "puts the saved fog back and says why before it asks about a queued share (%s)",
  async (_what, verdict, text) => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    const pick = deferred<SourceFile | null>();
    h.pickFile.mockReturnValueOnce(pick.promise);
    const pickMsg = h.c.onWebMessage(pickBackup);
    await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
    pick.resolve({ uri: bSrc, name: "b.zip" });
    await pickMsg;
    await h.c.onWebMessage(ready);
    const answer = deferred<boolean>();
    let atQuestion: { pending: unknown; remounts: number } | null = null;
    h.confirmReplace.mockImplementationOnce(async () => {
      atQuestion = { pending: await h.store.pending(), remounts: h.remounts.count };
      return answer.promise;
    });
    h.sent.length = 0;

    const loaded = h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(B), ...verdict });
    await vi.waitFor(() => expect(atQuestion).not.toBeNull());
    // the copy is dropped and the page reloaded before the question
    expect(atQuestion).toEqual({ pending: null, remounts: 2 });
    await h.c.onWebMessage(ready);
    expect(h.sent.find((m) => m.type === "reload")).toMatchObject({
      role: "current",
      fingerprint: sha(A),
    });
    // a toast: a notice kept for the next `ready` could be the share's
    expect(h.notified).toEqual([text]);
    expect(noNotice(h)).toEqual([]);

    h.sent.length = 0;
    answer.resolve(true);
    await loaded;
    await h.c.onWebMessage(ready);
    expect(h.sent.find((m) => m.type === "reload")).toMatchObject({ fingerprint: sha(C) });
    expect(noNotice(h)).toEqual([]);
  },
);

// A share that is taken with no `ready` in between: Replace tapped at once, or nothing saved and no question asked.
async function importingWithShareQueued(savedBefore: boolean): Promise<Harness> {
  const h = createHarness();
  if (savedBefore) await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const pick = deferred<SourceFile | null>();
  h.pickFile.mockReturnValueOnce(pick.promise);
  const pickMsg = h.c.onWebMessage(pickBackup);
  await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
  pick.resolve({ uri: bSrc, name: "b.zip" });
  await pickMsg;
  await h.c.onWebMessage(ready);
  h.sent.length = 0;
  return h;
}

async function saidOnceAndNotOnTheSharesPage(h: Harness, text: string): Promise<void> {
  await h.c.onWebMessage(ready);
  expect(h.sent.find((m) => m.type === "reload")).toMatchObject({ fingerprint: sha(C) });
  expect(noNotice(h)).toEqual([]);
  expect(h.notified).toEqual([text]);
}

it.each([
  ["damaged, Replace tapped at once", true, { ok: true, tiles: 2, corrupt: 1 }, "damaged"],
  ["failed, Replace tapped at once", true, { ok: false, reason: "noTiles" }, "failed"],
  ["failed, nothing saved", false, { ok: false, reason: "noTiles" }, "failed"],
] as const)(
  "keeps a dropped copy's notice off the share's page (%s)",
  async (_w, saved, verdict, why) => {
    const h = await importingWithShareQueued(saved);

    await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(B), ...verdict });

    const text = why === "damaged" ? COPY.damagedTiles(1) : COPY.notABackup;
    await saidOnceAndNotOnTheSharesPage(h, text);
  },
);

it.each([true, false])(
  "keeps the notice of a copy that could not be kept off the share's page (saved before: %s)",
  async (savedBefore) => {
    const h = await importingWithShareQueued(savedBefore);
    const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    failCreatingPointers(h);

    await h.c.onWebMessage(loadedB);

    await saidOnceAndNotOnTheSharesPage(h, COPY.importFailed);
    warn.mockRestore();
  },
);

it("clearSavedFog during an active import is ignored", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const pick = deferred<SourceFile | null>();
  h.pickFile.mockReturnValueOnce(pick.promise);
  void h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage({ v: 1, type: "clearSavedFog" });
  expect(h.confirmClear).not.toHaveBeenCalled();
  pick.resolve(null);
});

it("needBytes streams using the pending meta when fingerprint matches pending", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage(ready);
  h.sent.length = 0;
  await h.c.onWebMessage({ v: 1, type: "needBytes", fingerprint: sha(B) });
  expect(h.sent.at(-1)).toMatchObject({ type: "chunk", fingerprint: sha(B) });
});

it("pickFile returning null cancels import without notifying", async () => {
  const h = createHarness();
  await h.c.start();
  h.picks.push(null);
  await h.c.onWebMessage(pickBackup);
  expect(h.notified).toHaveLength(0);
  expect(h.remounts.count).toBe(0);
  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledTimes(2);
});

it("shows the import as busy from the start of the work until the page has loaded it", async () => {
  const h = createHarness();
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  expect(h.busy).toEqual([true]);
  await h.c.onWebMessage(ready);
  expect(h.busy).toEqual([true]);
  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(B), ok: true, tiles: 2 });
  expect(h.busy).toEqual([true, false]);
});

it("is not busy while the file picker is open, nor after it is cancelled", async () => {
  const h = createHarness();
  await h.c.start();
  const pick = deferred<SourceFile | null>();
  h.pickFile.mockReturnValueOnce(pick.promise);
  const picking = h.c.onWebMessage(pickBackup);
  await vi.waitFor(() => expect(h.pickFile).toHaveBeenCalled());
  expect(h.busy).not.toContain(true);
  pick.resolve(null);
  await picking;
  expect(h.busy).not.toContain(true);
});

it("clears busy when the page says the backup is not a backup", async () => {
  const h = createHarness();
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage({
    v: 1,
    type: "loaded",
    fingerprint: sha(B),
    ok: false,
    reason: "noTiles",
  });
  expect(h.busy).toEqual([true, false]);
});

it("clears busy when the import fails before the page is involved", async () => {
  const h = createHarness();
  h.picks.push({ uri: "file:///cache/missing.zip", name: "missing.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  expect(h.busy).toEqual([true, false]);
  expect(h.remounts.count).toBe(0);
});

it("clears busy when the WebView dies during an import", async () => {
  const h = createHarness();
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage(ready);
  await h.c.onProcessGone();
  expect(h.busy).toEqual([true, false]);
});

it("stays busy across the hand-over to a share that waited for the import", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(B), ok: true, tiles: 2 });
  expect(h.busy).toEqual([true, false, true]);
});

const routeId = "6f1c1a52-3f1e-4c55-9d52-0a1d6c2b7e10";
const activityId = "0b9d8c1e-7a44-4f0b-8f3e-2d5c9a6b1f77";
const route: Extract<WebToNative, { type: "sendRoute" }>["route"] = {
  id: routeId,
  createdAt: "2026-10-01T09:00:00.000Z",
  mode: "p2p",
  waypoints: [
    { lat: 10, lng: 20 },
    { lat: 10.01, lng: 20.01 },
  ],
  coords: [
    [20, 10],
    [20.01, 10.01],
  ],
  stats: { distanceM: 1000, seconds: 700, ascentM: 3, descentM: 1 },
  gpx: "<gpx/>",
};
const chunk = {
  exportId: "e1",
  name: "abcdef123456",
  index: 0,
  total: 2,
  files: 1,
  data: "AAEC",
};

it.each<[string, WebToNative, keyof Flows, unknown[]]>([
  ["sendRoute", { v: 1, type: "sendRoute", route }, "sendRoute", [route]],
  ["needTrack", { v: 1, type: "needTrack", activityId }, "needTrack", [activityId]],
  ["deleteActivity", { v: 1, type: "deleteActivity", activityId }, "deleteActivity", [activityId]],
  ["exportBinary", { v: 1, type: "exportBinary", ...chunk }, "exportBinary", [chunk]],
  ["backup", { v: 1, type: "backup" }, "backup", []],
  ["restore", { v: 1, type: "restore" }, "restore", []],
  ["retryHistory", { v: 1, type: "retryHistory" }, "retryHistory", []],
  ["settings", { v: 1, type: "settings", json: "{}" }, "settings", ["{}"]],
  ["settingsApplied", { v: 1, type: "settingsApplied" }, "settingsApplied", []],
])("routes %s to its flow once and to no other", async (_, msg, flow, args) => {
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage(msg);
  expect(h.flows[flow]).toHaveBeenCalledExactlyOnceWith(...args);
  for (const [name, fn] of Object.entries(h.flows)) {
    if (name !== flow) expect(fn).not.toHaveBeenCalled();
  }
  expect(h.sent).toEqual([]);
});

it("reloads the page after a restore that replaced the data", async () => {
  const h = createHarness();
  await h.c.start();
  h.flows.restore.mockResolvedValueOnce(true);
  await h.c.onWebMessage({ v: 1, type: "restore" });
  expect(h.remounts.count).toBe(1);
});

it("ignores the export, backup, restore and settings messages where the platform has no such flow", async () => {
  const h = createHarness({ bareFlows: true });
  await h.c.start();
  const chunk = { exportId: "e1", name: "abcd", index: 0, total: 1, files: 1, data: "" };
  for (const msg of [
    { v: 1, type: "exportBinary", ...chunk },
    { v: 1, type: "backup" },
    { v: 1, type: "restore" },
    { v: 1, type: "settings", json: "{}" },
    { v: 1, type: "settingsApplied" },
  ] as const) {
    await h.c.onWebMessage(msg);
  }
  expect(h.remounts.count).toBe(0);
  expect(h.notified).toEqual([]);
  expect(h.flows.deleteActivity).not.toHaveBeenCalled();
  expect(h.flows.sendRoute).not.toHaveBeenCalled();
  await h.c.onWebMessage({ v: 1, type: "pickBackup" });
  expect(h.notified).not.toContain(COPY.restoreRunning);
});

it("leaves the page alone after a restore that changed nothing", async () => {
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage({ v: 1, type: "restore" });
  expect(h.remounts.count).toBe(0);
});

it("refuses a restore while an import is running and says why", async () => {
  const h = createHarness();
  await h.c.start();
  const pick = deferred<SourceFile | null>();
  h.pickFile.mockReturnValueOnce(pick.promise);
  void h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage({ v: 1, type: "restore" });
  expect(h.flows.restore).not.toHaveBeenCalled();
  expect(h.notified).toContain(COPY.restoreBusy);
  pick.resolve(null);
});

it("lets the next message through after a restore it refused", async () => {
  const h = createHarness();
  await h.c.start();
  const pick = deferred<SourceFile | null>();
  h.pickFile.mockReturnValueOnce(pick.promise);
  const importing = h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage({ v: 1, type: "restore" });
  pick.resolve(null);
  await importing;
  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledTimes(2);
  expect(h.notified).not.toContain(COPY.restoreRunning);
});

it("refuses an import, a clear and a shared file while a restore runs", async () => {
  const h = createHarness();
  await h.c.start();
  const restoring = deferred<boolean>();
  h.flows.restore.mockReturnValueOnce(restoring.promise);
  const running = h.c.onWebMessage({ v: 1, type: "restore" });
  await Promise.resolve();
  await h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage({ v: 1, type: "clearSavedFog" });
  await h.c.onIncoming({ uri: bSrc, name: "b.zip" });
  expect(h.pickFile).not.toHaveBeenCalled();
  expect(h.confirmClear).not.toHaveBeenCalled();
  expect(h.notified.filter((t) => t === COPY.restoreRunning)).toHaveLength(3);
  restoring.resolve(false);
  await running;
  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledOnce();
});

it("releases the cached copy of a share it refuses while a restore runs, once", async () => {
  const h = createHarness();
  await h.c.start();
  const restoring = deferred<boolean>();
  h.flows.restore.mockReturnValueOnce(restoring.promise);
  const running = h.c.onWebMessage({ v: 1, type: "restore" });
  await Promise.resolve();

  await h.c.onIncoming({ uri: bSrc, name: "b.zip" });

  expect(h.notified).toEqual([COPY.restoreRunning]);
  expect(h.released).toEqual([bSrc]);
  restoring.resolve(false);
  await running;
});

it("still refuses a share during a restore when its cached copy cannot be released, and logs the class only", async () => {
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const h = createHarness({ releaseFails: true });
  await h.c.start();
  const restoring = deferred<boolean>();
  h.flows.restore.mockReturnValueOnce(restoring.promise);
  const running = h.c.onWebMessage({ v: 1, type: "restore" });
  await Promise.resolve();

  await expect(h.c.onIncoming({ uri: bSrc, name: "b.zip" })).resolves.toBeUndefined();

  expect(h.notified).toEqual([COPY.restoreRunning]);
  expect(warn.mock.calls).toEqual([["crossfog: import could not release a source file", "Error"]]);
  restoring.resolve(false);
  await running;
  warn.mockRestore();
});

it("keeps the cached copy a waiting share still needs when the same file is refused during a restore", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const question = deferred<boolean>();
  h.confirmReplace.mockReturnValueOnce(question.promise);
  const first = h.c.onIncoming({ uri: bSrc, name: "b.zip" });
  await vi.waitFor(() => expect(h.confirmReplace).toHaveBeenCalledOnce());
  const restoring = deferred<boolean>();
  h.flows.restore.mockReturnValueOnce(restoring.promise);
  const running = h.c.onWebMessage({ v: 1, type: "restore" });
  await Promise.resolve();

  await h.c.onIncoming({ uri: bSrc, name: "b.zip" });
  expect(h.notified).toContain(COPY.restoreRunning);
  expect(h.released).toEqual([]);

  question.resolve(true);
  await first;
  expect(h.released).toEqual([bSrc]);
  restoring.resolve(false);
  await running;
});

it("refuses a second restore and keeps the first one guarded until it ends", async () => {
  const h = createHarness();
  await h.c.start();
  const restoring = deferred<boolean>();
  h.flows.restore.mockReturnValueOnce(restoring.promise);
  const running = h.c.onWebMessage({ v: 1, type: "restore" });
  await Promise.resolve();

  await h.c.onWebMessage({ v: 1, type: "restore" });
  expect(h.notified).toEqual([COPY.restoreRunning]);
  expect(h.flows.restore).toHaveBeenCalledOnce();

  await h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage({ v: 1, type: "clearSavedFog" });
  await h.c.onIncoming({ uri: bSrc, name: "b.zip" });
  expect(h.pickFile).not.toHaveBeenCalled();
  expect(h.confirmClear).not.toHaveBeenCalled();
  expect(h.notified.filter((t) => t === COPY.restoreRunning)).toHaveLength(4);
  restoring.resolve(false);
  await running;
  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledOnce();
});

it("keeps the copy a restore staged when a verdict follows a second restore", async () => {
  const h = createHarness();
  await h.c.start();
  const gate = deferred<void>();
  h.flows.restore.mockResolvedValue(false).mockImplementationOnce(async () => {
    await h.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
    await gate.promise;
    await h.store.promotePending();
    return true;
  });
  const running = h.c.onWebMessage({ v: 1, type: "restore" });
  await vi.waitFor(async () => expect(await h.store.pending()).not.toBeNull());

  await h.c.onWebMessage({ v: 1, type: "restore" });
  await h.c.onWebMessage(loadedB);

  expect((await h.store.pending())?.sha256).toBe(sha(B));
  gate.resolve();
  await running;
  expect((await h.store.current())?.sha256).toBe(sha(B));
});

it("refuses a second restore as running, not busy, when an import runs beside the first", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const question = deferred<boolean>();
  h.confirmReplace.mockReturnValueOnce(question.promise);
  const sharing = h.c.onIncoming({ uri: bSrc, name: "b.zip" });
  await vi.waitFor(() => expect(h.confirmReplace).toHaveBeenCalledOnce());
  const restoring = deferred<boolean>();
  h.flows.restore.mockReturnValueOnce(restoring.promise);
  const running = h.c.onWebMessage({ v: 1, type: "restore" });
  await Promise.resolve();
  question.resolve(true);
  await sharing;

  await h.c.onWebMessage({ v: 1, type: "restore" });

  expect(h.notified).toEqual([COPY.restoreRunning]);
  expect(h.flows.restore).toHaveBeenCalledOnce();
  restoring.resolve(false);
  await running;
});

it("refuses a pick until the reload guard's reset ends, and allows it after the reset or the restore rejects", async () => {
  const h = createHarness();
  await h.c.start();
  const reset = deferred<void>();
  const remove = vi.spyOn(h.fs, "remove").mockReturnValueOnce(reset.promise);
  h.flows.restore.mockResolvedValueOnce(true);
  const running = h.c.onWebMessage({ v: 1, type: "restore" }).catch(() => undefined);
  await vi.waitFor(() => expect(remove).toHaveBeenCalledWith("restoring.json"));

  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).not.toHaveBeenCalled();
  reset.reject(new Error("x"));
  await running;
  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledTimes(1);

  h.flows.restore.mockRejectedValueOnce(new Error("x"));
  await h.c.onWebMessage({ v: 1, type: "restore" }).catch(() => undefined);
  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledTimes(2);
});

it("leaves no guard set after a restore that a running backup turned away", async () => {
  const h = createHarness();
  await h.c.start();
  const gate = deferred<{ status: "cancelled" }>();
  const flows = createBackupFlows({
    backup: { run: () => gate.promise },
    restore: { run: async () => "cancelled" },
    notify: (text) => h.notified.push(text),
    alert: (text) => h.notified.push(text),
  });
  h.flows.backup.mockImplementation(flows.backup);
  h.flows.restore.mockImplementation(flows.restore);
  const backingUp = h.c.onWebMessage({ v: 1, type: "backup" });
  await Promise.resolve();

  await h.c.onWebMessage({ v: 1, type: "restore" });
  expect(h.notified).toEqual([COPY.backupRunning]);

  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledOnce();
  h.confirmClear.mockResolvedValueOnce(false);
  await h.c.onWebMessage({ v: 1, type: "clearSavedFog" });
  expect(h.confirmClear).toHaveBeenCalledOnce();
  await h.c.onIncoming({ uri: bSrc, name: "b.zip" });
  expect((await h.store.pending())?.sha256).toBe(sha(B));
  expect(h.notified).toEqual([COPY.backupRunning]);
  gate.resolve({ status: "cancelled" });
  await backingUp;
});

it("waits for the flow before the next page message is handled", async () => {
  const h = createHarness();
  const gate = deferred<void>();
  h.flows.backup.mockReturnValueOnce(gate.promise);
  await h.c.start();
  let done = false;
  const handled = h.c.onWebMessage({ v: 1, type: "backup" }).then(() => {
    done = true;
  });
  await Promise.resolve();
  expect(done).toBe(false);
  gate.resolve();
  await handled;
  expect(done).toBe(true);
});

afterEach(() => {
  vi.unstubAllGlobals();
});

it("runs the developer add-activity action in a debug app", async () => {
  vi.stubGlobal("__DEV__", true);
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage({ v: 1, type: "devAddActivity" });
  expect(h.devAddActivity).toHaveBeenCalledOnce();
});

it("ignores the developer add-activity message in a release app", async () => {
  vi.stubGlobal("__DEV__", false);
  const h = createHarness();
  await h.c.start();
  await h.c.onWebMessage({ v: 1, type: "devAddActivity" });
  expect(h.devAddActivity).not.toHaveBeenCalled();
  expect(h.sent).toEqual([]);
});

it("does nothing for the developer add-activity message in a debug app with no handler wired", async () => {
  vi.stubGlobal("__DEV__", true);
  const h = createHarness({ devHandler: false });
  await h.c.start();
  await h.c.onWebMessage({ v: 1, type: "devAddActivity" });
  expect(h.devAddActivity).not.toHaveBeenCalled();
  expect(h.sent).toEqual([]);
});

// tsc checks the handler map against the union, so a message that passed the schema has an entry. One that did
// not (a caller that skipped the parse) names no entry of the map's own and is dropped with no effect and no error.
// The names of Object.prototype are types it has no handler for too: a lookup by type must not find a function there.
it.each(["mystery", "constructor", "toString", "hasOwnProperty", "__proto__"])(
  "does nothing, and says nothing, for the type %s, which it has no handler for",
  async (type) => {
    const h = createHarness();
    await h.c.start();
    await expect(
      h.c.onWebMessage({ v: 1, type } as unknown as WebToNative),
    ).resolves.toBeUndefined();
    expect(h.sent).toEqual([]);
    expect(h.notified).toEqual([]);
    expect(h.remounts.count).toBe(0);
    expect(h.busy).toEqual([]);
    expect(h.released).toEqual([]);
    expect(h.exited.value).toBe(false);
    for (const fn of [
      h.pickFile,
      h.confirmReplace,
      h.confirmClear,
      h.shareExport,
      h.openExternal,
      h.openAbout,
      h.openPairing,
      h.devAddActivity,
    ]) {
      expect(fn).not.toHaveBeenCalled();
    }
    for (const fn of Object.values(h.flows)) expect(fn).not.toHaveBeenCalled();
  },
);

// A store read can fail while an import waits for the page's verdict; WebShell does not await onWebMessage,
// so a rejection here would be unhandled and leave the import busy.
const importingHarness = async (): Promise<Harness> => {
  const h = createHarness();
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  return h;
};
const loadedB: WebToNative = { v: 1, type: "loaded", fingerprint: sha(B), ok: true, tiles: 2 };

it("ends the import and says so when the store read fails on loaded", async () => {
  const h = await importingHarness();
  await h.c.onWebMessage(ready);
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  vi.spyOn(h.store, "pending").mockRejectedValue(new Error("secret detail"));
  await expect(h.c.onWebMessage(loadedB)).resolves.toBeUndefined();
  expect(h.busy).toEqual([true, false]);
  expect(h.notified).toEqual([COPY.importFailed]);
  expect(warn.mock.calls).toEqual([
    ["crossfog: controller could not read the saved fog on loaded", "Error"],
  ]);
  vi.restoreAllMocks();
  h.picks.push({ uri: cSrc, name: "c.zip" });
  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledTimes(2);
});

it("ends the import and says so when the store read fails on ready", async () => {
  const h = await importingHarness();
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  vi.spyOn(h.store, "pending").mockRejectedValue(new Error("x"));
  await expect(h.c.onWebMessage(ready)).resolves.toBeUndefined();
  expect(h.busy).toEqual([true, false]);
  expect(h.notified).toEqual([COPY.importFailed]);
});

it("ends the import and says so when the store read fails on needBytes", async () => {
  const h = await importingHarness();
  await h.c.onWebMessage(ready);
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  vi.spyOn(h.store, "pending").mockRejectedValue(new Error("x"));
  await expect(
    h.c.onWebMessage({ v: 1, type: "needBytes", fingerprint: sha(B) }),
  ).resolves.toBeUndefined();
  expect(h.busy).toEqual([true, false]);
  expect(h.notified).toEqual([COPY.importFailed]);
});

it("does not tell the user an import failed when a store read fails with no import running", async () => {
  const h = createHarness();
  await h.c.start();
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  vi.spyOn(h.store, "pending").mockRejectedValue(new Error("x"));
  await expect(h.c.onWebMessage(ready)).resolves.toBeUndefined();
  expect(h.notified).toEqual([]);
  expect(h.busy).toEqual([]);
});

it("leaves a pick that is still choosing a file alone when a store read fails", async () => {
  const h = createHarness();
  await h.c.start();
  const pick = deferred<SourceFile | null>();
  h.pickFile.mockReturnValueOnce(pick.promise);
  const picking = h.c.onWebMessage(pickBackup);
  await vi.waitFor(() => expect(h.pickFile).toHaveBeenCalled());
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  vi.spyOn(h.store, "pending").mockRejectedValue(new Error("x"));
  await h.c.onWebMessage(ready);
  vi.restoreAllMocks();
  expect(h.notified).toEqual([]);
  await h.c.onWebMessage(pickBackup);
  expect(h.pickFile).toHaveBeenCalledTimes(1);
  pick.resolve({ uri: bSrc, name: "b.zip" });
  await picking;
  expect(h.remounts.count).toBe(1);
});

it("hands a share that waited for the import over when a store read ends it", async () => {
  const h = await importingHarness();
  await h.c.onWebMessage(ready);
  await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  vi.spyOn(h.store, "pending").mockRejectedValue(new Error("x"));
  await h.c.onWebMessage(loadedB);
  vi.restoreAllMocks();
  expect(h.busy).toEqual([true, false, true]);
  expect(h.remounts.count).toBe(2);
});

it("still runs the flows' ready, and sends no verdict, when the store read fails on ready", async () => {
  const h = createHarness();
  await h.c.start();
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  vi.spyOn(h.store, "pending").mockRejectedValue(new Error("x"));
  await h.c.onWebMessage(ready);
  expect(h.flows.ready).toHaveBeenCalledTimes(1);
  expect(h.sent.filter((m) => m.type === "none" || m.type === "reload")).toEqual([]);
});

it.each([
  ["", false],
  [", which cannot be read either", true],
])(
  "says once that an import failed when a ready's read fails while the dead page's copy is dropped%s",
  async (_w, unreadable) => {
    const h = await importingHarness();
    vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const read = deferred<never>();
    vi.spyOn(h.store, "pending").mockImplementationOnce(() => read.promise);
    const readying = h.c.onWebMessage(ready);
    await vi.waitFor(() => expect(h.store.pending).toHaveBeenCalled());
    const drop = deferred<void>();
    const discard = h.store.discardPending;
    vi.spyOn(h.store, "discardPending").mockImplementationOnce(async () => {
      await drop.promise;
      await discard();
    });
    if (unreadable) vi.mocked(h.store.pending).mockRejectedValueOnce(new Error("x"));
    const gone = h.c.onProcessGone();
    await vi.waitFor(() => expect(h.store.discardPending).toHaveBeenCalled());
    read.reject(new Error("x"));
    await readying;
    drop.resolve();
    await gone;
    h.sent.length = 0;
    await h.c.onWebMessage(ready);

    expect(h.notified).toEqual([]);
    expect(h.sent).toEqual([
      { v: 1, type: "none" },
      { v: 1, type: "notice", text: COPY.importFailed },
    ]);
    expect(h.busy).toEqual([true, false]);
    vi.restoreAllMocks();
  },
);

// The page posts its verdict, dies, and the phone hears of the death first.
it.each([
  ["good", { v: 1, type: "loaded", fingerprint: sha(B), ok: true, tiles: 2 }],
  ["bad", { v: 1, type: "loaded", fingerprint: sha(B), ok: false, reason: "checksum" }],
] as const)(
  "says once that an import failed when a %s verdict comes while its copy, which cannot be read, is dropped",
  async (_w, verdict) => {
    const h = await savedThenImportingB();
    vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const drop = deferred<void>();
    const discard = h.store.discardPending;
    const discards = vi.spyOn(h.store, "discardPending").mockImplementationOnce(async () => {
      await drop.promise;
      await discard();
    });
    vi.spyOn(h.store, "pending").mockRejectedValueOnce(new Error("x"));
    const gone = h.c.onProcessGone();
    await vi.waitFor(() => expect(discards).toHaveBeenCalled());
    await h.c.onWebMessage(verdict);
    drop.resolve();
    await gone;
    h.sent.length = 0;
    await h.c.onWebMessage(ready);

    expect(h.sent).toEqual([
      expect.objectContaining({ role: "current", fingerprint: sha(A) }),
      { v: 1, type: "notice", text: COPY.importFailed },
    ]);
    expect(h.notified).toEqual([]);
    expect(h.busy).toEqual([true, false]);
    expect(discards).toHaveBeenCalledOnce();
  },
);

// Holds the nth file operation from now on; `undefined` once there are fewer.
function holdOperation(h: Harness, n: number) {
  const reached = deferred<true>();
  const gate = deferred<void>();
  let left = n;
  for (const op of ["list", "readText", "createText", "remove"] as const) {
    const real = h.fs[op].bind(h.fs) as (...args: string[]) => Promise<unknown>;
    h.fs[op] = (async (...args: string[]) => {
      if (--left === 0) {
        reached.resolve(true);
        await gate.promise;
      }
      return real(...args);
    }) as never;
  }
  return { reached: reached.promise, release: () => gate.resolve() };
}

// `pending.json` does not parse, and the page dies at each file operation that its `ready` makes.
describe("a page that dies while its ready is handled", () => {
  it.each([
    ["before the ready goes on", false],
    ["while the ready goes on", true],
  ])("tells the next page, once, that the import failed (cleaned up %s)", async (_w, beside) => {
    vi.spyOn(console, "warn").mockImplementation(() => undefined);
    let steps = 0;
    for (let n = 1; ; n++) {
      expect(steps).toBeLessThan(60);
      const h = createHarness();
      await saveToStore(h.store, aSrc, "a.zip");
      h.picks.push({ uri: bSrc, name: "b.zip" });
      await h.c.start();
      await h.c.onWebMessage(pickBackup);
      h.fs.files.set("pending.json", new TextEncoder().encode("{"));
      const { reached, release } = holdOperation(h, n);
      const readying = h.c.onWebMessage(ready);
      if (!(await Promise.race([reached, readying]))) break;
      steps++;

      const gone = h.c.onProcessGone();
      if (!beside) await gone;
      release();
      await Promise.all([gone, readying]);
      // What the dead page was sent is lost. Once the ready itself had claimed the import, a toast has said it.
      h.sent.length = 0;
      await h.c.onWebMessage(ready);
      await h.c.onWebMessage(ready);

      const notices = h.sent.flatMap((m) => (m.type === "notice" ? [m.text] : []));
      expect([...h.notified, ...notices], `step ${n}`).toEqual([COPY.importFailed]);
      expect(h.busy, `step ${n}`).toEqual([true, false]);
      expect((await h.store.current())?.sha256).toBe(sha(A));
    }
    expect(steps).toBeGreaterThan(6); // past the notices and into the clean-up of `copyGone`
    vi.restoreAllMocks();
  });

  it("does not hand the notice to the dead page's ready while a queued share is being released", async () => {
    const gate = deferred<void>();
    const h = createHarness({
      releasing: async (uri) => (uri === cSrc ? gate.promise : undefined),
    });
    const pick = deferred<SourceFile | null>();
    h.pickFile.mockReturnValueOnce(pick.promise);
    await h.c.start();
    const picking = h.c.onWebMessage(pickBackup);
    await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
    pick.resolve({ uri: bSrc, name: "b.zip" });
    await picking;
    const { reached, release } = holdOperation(h, 1);
    const readying = h.c.onWebMessage(ready);
    await reached;

    const gone = h.c.onProcessGone();
    await vi.waitFor(() => expect(h.released).toContain(cSrc)); // the notice is queued by then
    release();
    await readying;
    expect(noNotice(h)).toEqual([]);
    gate.resolve();
    await gone;
    await h.c.onWebMessage(ready);
    expect(noNotice(h)).toEqual([{ v: 1, type: "notice", text: COPY.importFailed }]);
    expect(h.notified).toEqual([]);
  });
});

describe("a ready that finds no pending copy", () => {
  const damagePending = (h: Harness) =>
    h.fs.files.set("pending.json", new TextEncoder().encode('{"name":"b.zi'));
  const GONE = ["crossfog: import the staged copy is missing or cannot be read"];
  let warn: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    vi.restoreAllMocks();
    warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  });
  afterEach(() => vi.restoreAllMocks());

  it("ends a waiting import as failed, once, when its pending.json does not parse", async () => {
    const h = await savedThenImportingB();
    damagePending(h);
    h.sent.length = 0;

    await h.c.onWebMessage(ready);
    expect(h.busy).toEqual([true, false]);
    expect(h.sent).toEqual([expect.objectContaining({ role: "current", fingerprint: sha(A) })]);
    await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 2 });
    await h.c.onWebMessage(ready);

    expect(h.notified).toEqual([COPY.importFailed]);
    expect(warn.mock.calls).toEqual([GONE]);
    expect((await h.store.current())?.sha256).toBe(sha(A));
    // asked before `recover`, which clears up by itself: the import's own end removes its copy, and only that one
    expect(h.fs.files.has(`${sha(B)}.zip`)).toBe(false);
    expect(h.fs.files.has(`${sha(A)}.zip`)).toBe(true);
    // nothing is left for the next start to report a second time
    expect(await h.store.recover()).toEqual({ discardedPending: false });
    await h.c.onWebMessage(pickBackup);
    expect(h.pickFile).toHaveBeenCalledTimes(2);
  });

  it("ends it when the file is missing and nothing is saved", async () => {
    const h = await importingHarness();
    h.fs.files.delete("pending.json");
    await h.c.onWebMessage(ready);
    expect(h.sent).toEqual([{ v: 1, type: "none" }]);
    expect(h.busy).toEqual([true, false]);
    expect(h.notified).toEqual([COPY.importFailed]);
  });

  it("ends it once for two readys whose reads overlap", async () => {
    const h = await importingHarness();
    damagePending(h);
    await Promise.all([h.c.onWebMessage(ready), h.c.onWebMessage(ready)]);
    expect(h.busy).toEqual([true, false]);
    expect(h.notified).toEqual([COPY.importFailed]);
  });

  it("takes the queued share, and keeps its copy", async () => {
    const h = await importingHarness();
    await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
    damagePending(h);
    await h.c.onWebMessage(ready);
    expect(h.busy).toEqual([true, false, true]);
    expect((await h.store.pending())?.sha256).toBe(sha(C));
    await h.c.onWebMessage(ready);
    expect(h.sent.at(-1)).toMatchObject({ type: "reload", role: "pending", fingerprint: sha(C) });
    expect(h.notified).toEqual([COPY.importFailed]);
  });

  it("is told once when the page dies before it, and the file does not outlive the import", async () => {
    const h = await savedThenImportingB();
    await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
    damagePending(h);
    h.sent.length = 0;

    await h.c.onProcessGone();
    expect(h.busy).toEqual([true, false]);
    expect(h.released).toContain(cSrc);
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage(ready);

    expect(noNotice(h)).toEqual([{ v: 1, type: "notice", text: COPY.importFailed }]);
    expect(h.notified).toEqual([]);
    expect(h.sent[0]).toMatchObject({ type: "reload", role: "current", fingerprint: sha(A) });
    expect(await h.store.recover()).toEqual({ discardedPending: false });
  });

  it("is not told a second time when the page dies while the ready ends it", async () => {
    const h = await importingHarness();
    damagePending(h);
    const gate = deferred<void>();
    const discard = h.store.discardPending;
    vi.spyOn(h.store, "discardPending").mockImplementationOnce(async () => {
      await gate.promise;
      await discard();
    });
    const readying = h.c.onWebMessage(ready);
    await vi.waitFor(() => expect(h.store.discardPending).toHaveBeenCalled());
    await h.c.onProcessGone();
    gate.resolve();
    await readying;
    await h.c.onWebMessage(ready);
    expect(h.notified).toEqual([COPY.importFailed]);
    expect(noNotice(h)).toEqual([]);
    expect(h.busy.at(-1)).toBe(false);
  });

  it("is not told that a kept import failed when the page dies as it is kept", async () => {
    const h = await importingHarness();
    await h.c.onWebMessage(ready);
    const promote = h.store.promotePending;
    vi.spyOn(h.store, "promotePending").mockImplementation(async () => {
      await promote();
      await h.c.onProcessGone();
    });
    await h.c.onWebMessage(loadedB);
    await h.c.onWebMessage(ready);
    expect(noNotice(h)).toEqual([]);
    expect(h.sent.at(-1)).toMatchObject({ role: "current", fingerprint: sha(B) });
  });

  it("is told, and the restore's copy left alone, when the page dies while a restore is staging", async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    const question = deferred<boolean>();
    h.confirmReplace.mockReturnValueOnce(question.promise);
    const sharing = h.c.onIncoming({ uri: bSrc, name: "b.zip" });
    await vi.waitFor(() => expect(h.confirmReplace).toHaveBeenCalled());
    const restoring = deferred<boolean>();
    h.flows.restore.mockReturnValueOnce(restoring.promise);
    const running = h.c.onWebMessage({ v: 1, type: "restore" });
    question.resolve(true);
    await sharing;
    const discard = vi.spyOn(h.store, "discardPending");
    vi.spyOn(h.store, "pending").mockResolvedValueOnce(null);
    await h.c.onProcessGone();
    expect(discard).not.toHaveBeenCalled();
    expect(h.busy).toEqual([true, false]);
    await h.c.onWebMessage(ready);
    expect(noNotice(h)).toHaveLength(1);
    restoring.resolve(false);
    await running;
  });

  it("does not hold the flows up behind the queued share's question", async () => {
    const h = await savedThenImportingB();
    await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
    const question = deferred<boolean>();
    h.confirmReplace.mockReturnValueOnce(question.promise);
    damagePending(h);
    h.flows.ready.mockClear();
    const readying = h.c.onWebMessage(ready);
    await vi.waitFor(() => expect(h.confirmReplace).toHaveBeenCalled());
    expect(h.flows.ready).toHaveBeenCalledOnce();
    question.resolve(false);
    await readying;
  });

  it("ends it when the flows' ready throws", async () => {
    const h = await importingHarness();
    damagePending(h);
    h.flows.ready.mockRejectedValue(new Error("flow bug"));
    await expect(h.c.onWebMessage(ready)).rejects.toThrow("flow bug");
    await vi.waitFor(() => expect(h.busy).toEqual([true, false]));
  });

  it("still ends it when the damaged file cannot be cleared", async () => {
    const h = await importingHarness();
    damagePending(h);
    failRemovingPending(h);
    await h.c.onWebMessage(ready);
    expect(h.busy).toEqual([true, false]);
    expect(h.notified).toEqual([COPY.importFailed]);
  });

  it("ends nothing during a pick, before anything is staged", async () => {
    const h = createHarness();
    await h.c.start();
    const pick = deferred<SourceFile | null>();
    h.pickFile.mockReturnValueOnce(pick.promise);
    const picking = h.c.onWebMessage(pickBackup);
    await vi.waitFor(() => expect(h.pickFile).toHaveBeenCalled());
    await h.c.onWebMessage(ready);
    expect(h.notified).toEqual([]);

    pick.resolve({ uri: bSrc, name: "b.zip" });
    await picking;
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage(loadedB);
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(h.notified).toEqual([]);
  });

  it("ends nothing when the copy was staged while the store was being read", async () => {
    const h = createHarness();
    await h.c.start();
    const read = deferred<null>();
    vi.spyOn(h.store, "pending").mockReturnValueOnce(read.promise);
    const readying = h.c.onWebMessage(ready);
    await vi.waitFor(() => expect(h.store.pending).toHaveBeenCalled());
    h.picks.push({ uri: bSrc, name: "b.zip" });
    await h.c.onWebMessage(pickBackup);
    read.resolve(null);
    await readying;

    expect(h.notified).toEqual([]);
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage(loadedB);
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(h.busy).toEqual([true, false]);
  });

  it("leaves the import to the next ready between the staging and the wait for the verdict", async () => {
    const h = createHarness();
    await h.c.start();
    const begin = h.store.beginImport;
    vi.spyOn(h.store, "beginImport").mockImplementation(async (...args) => {
      const meta = await begin(...args);
      damagePending(h);
      await h.c.onWebMessage(ready);
      expect(h.notified).toEqual([]);
      return meta;
    });
    h.picks.push({ uri: bSrc, name: "b.zip" });
    await h.c.onWebMessage(pickBackup);
    expect(h.remounts.count).toBe(1);
    await h.c.onWebMessage(ready);
    expect(h.busy).toEqual([true, false]);
    expect(h.notified).toEqual([COPY.importFailed]);
  });

  it("says nothing of an import whose good verdict is being kept", async () => {
    const h = await importingHarness();
    await h.c.onWebMessage(ready);
    const promote = h.store.promotePending;
    vi.spyOn(h.store, "promotePending").mockImplementation(async () => {
      await promote();
      await h.c.onWebMessage(ready);
    });
    await h.c.onWebMessage(loadedB);
    expect(h.notified).toEqual([]);
    expect(h.busy).toEqual([true, false]);
    expect((await h.store.current())?.sha256).toBe(sha(B));
  });

  it("touches nothing while a restore runs, and ends the import at the ready after it", async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    // the one way both run: the share's question was open when the restore began
    const question = deferred<boolean>();
    h.confirmReplace.mockReturnValueOnce(question.promise);
    const sharing = h.c.onIncoming({ uri: bSrc, name: "b.zip" });
    await vi.waitFor(() => expect(h.confirmReplace).toHaveBeenCalled());
    const gate = deferred<void>();
    h.flows.restore.mockImplementationOnce(async () => {
      await gate.promise;
      await h.store.beginImport({ uri: cSrc, name: "c.zip" }, "picker");
      await h.store.promotePending();
      return true;
    });
    const running = h.c.onWebMessage({ v: 1, type: "restore" });
    question.resolve(true);
    await sharing;
    const discard = vi.spyOn(h.store, "discardPending");
    vi.spyOn(h.store, "pending").mockResolvedValueOnce(null); // the restore is between removing the file and writing it
    await h.c.onWebMessage(ready);
    expect(discard).not.toHaveBeenCalled();
    expect(h.notified).toEqual([]);

    gate.resolve();
    await running;
    await h.c.onWebMessage(ready);
    expect(h.busy).toEqual([true, false]);
    expect(h.notified).toEqual([COPY.importFailed]);
    expect((await h.store.current())?.sha256).toBe(sha(C));
  });
});

// A promote that failed or a pending copy that cannot be read must not leave a copy the user was told had failed:
// these run over the real FogStore, failing single file operations underneath it, or its `pending()` read where a test says so.
const savedThenImportingB = async (): Promise<Harness> => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage(ready);
  return h;
};
const failCreatingPointers = (h: Harness): void => {
  const real = h.fs.createText.bind(h.fs);
  h.fs.createText = async (name, text) => {
    if (name.startsWith("current-")) throw new Error("path detail");
    return real(name, text);
  };
};
const failRemovingPending = (h: Harness): void => {
  const real = h.fs.remove.bind(h.fs);
  h.fs.remove = async (name) => {
    if (name === "pending.json") throw new Error("path detail");
    return real(name);
  };
};
const noNotice = (h: Harness) => h.sent.filter((m) => m.type === "notice");

it("a failed promote drops the copy, puts the previous fog back and says so once", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  failCreatingPointers(h);
  h.sent.length = 0;

  await h.c.onWebMessage(loadedB);

  expect(await h.store.pending()).toBeNull();
  expect((await h.store.current())?.sha256).toBe(sha(A));
  expect(h.remounts.count).toBe(2);
  expect(h.notified).toEqual([]);
  expect(h.busy.at(-1)).toBe(false);
  expect(warn.mock.calls).toEqual([["crossfog: import could not keep an import", "Error"]]);

  await h.c.onWebMessage(ready);
  expect(h.sent.find((m) => m.type === "reload")).toMatchObject({
    role: "current",
    fingerprint: sha(A),
  });
  expect(noNotice(h)).toEqual([{ v: 1, type: "notice", text: COPY.importFailed }]);
  expect(await h.store.recover()).toEqual({ discardedPending: false });
});

// Returns the working remove, for the next start's recover, which runs on a store that works again.
const failRemovingOldPointer = (h: Harness): (() => void) => {
  const real = h.fs.remove.bind(h.fs);
  h.fs.remove = async (name) => {
    if (name.startsWith("current-")) throw new Error("path detail");
    return real(name);
  };
  return () => {
    h.fs.remove = real;
  };
};

it("a promote that fails removing the old pointer has still saved the new fog, so the import is done", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const repair = failRemovingOldPointer(h);
  h.sent.length = 0;

  await h.c.onWebMessage(loadedB);

  expect((await h.store.current())?.sha256).toBe(sha(B));
  expect(await h.store.pending()).toBeNull();
  expect(h.remounts.count).toBe(1);
  expect(h.notified).toEqual([]);
  expect(h.busy.at(-1)).toBe(false);
  expect(warn.mock.calls).toEqual([["crossfog: import could not keep an import", "Error"]]);

  await h.c.onWebMessage(ready);
  expect(noNotice(h)).toEqual([]);
  repair();
  expect(await h.store.recover()).toEqual({ discardedPending: false });
});

const failRemovingZips = (h: Harness): void => {
  const real = h.fs.remove.bind(h.fs);
  h.fs.remove = async (name) => {
    if (name.endsWith(".zip")) throw new Error("path detail");
    return real(name);
  };
};

it("a promote that fails in its last step, after pending.json is gone, has still saved the new fog", async () => {
  const h = await savedThenImportingB();
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  failRemovingZips(h);
  h.sent.length = 0;

  await h.c.onWebMessage(loadedB);

  // The staged copy is read before the promote: afterwards pending.json is already gone.
  expect(await h.store.pending()).toBeNull();
  expect((await h.store.current())?.sha256).toBe(sha(B));
  expect(h.remounts.count).toBe(1);
  expect(h.notified).toEqual([]);
  expect(h.busy.at(-1)).toBe(false);
  expect(noNotice(h)).toEqual([]);
});

it("a promote that fails removing pending.json has still saved the new fog; the copy it cannot clear makes the next start say the import failed", async () => {
  const h = await savedThenImportingB();
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const real = h.fs.remove.bind(h.fs);
  failRemovingPending(h);
  h.sent.length = 0;

  await h.c.onWebMessage(loadedB);

  expect((await h.store.current())?.sha256).toBe(sha(B));
  expect(h.remounts.count).toBe(1);
  expect(h.notified).toEqual([]);
  expect(h.busy.at(-1)).toBe(false);
  expect(noNotice(h)).toEqual([]);

  // recover reads what is saved: the new fog is, so the import is not reported as failed.
  h.fs.remove = real;
  expect(await h.store.recover()).toEqual({ discardedPending: false });
  expect((await h.store.current())?.sha256).toBe(sha(B));
});

it("a failed promote with nothing saved before leaves no fog and says so once", async () => {
  const h = createHarness();
  h.picks.push({ uri: bSrc, name: "b.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage(ready);
  failCreatingPointers(h);
  h.sent.length = 0;

  await h.c.onWebMessage(loadedB);
  await h.c.onWebMessage(ready);

  expect(h.sent.find((m) => m.type === "none")).toBeDefined();
  expect(noNotice(h)).toEqual([{ v: 1, type: "notice", text: COPY.importFailed }]);
  expect(await h.store.recover()).toEqual({ discardedPending: false });
});

it("a failed promote whose copy cannot be dropped says so now and leaves the page alone", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  failCreatingPointers(h);
  failRemovingPending(h);
  h.sent.length = 0;

  await expect(h.c.onWebMessage(loadedB)).resolves.toBeUndefined();

  expect(h.notified).toEqual([COPY.importFailed]);
  expect(h.remounts.count).toBe(1);
  expect(noNotice(h)).toEqual([]);
  expect(h.busy.at(-1)).toBe(false);
  expect((await h.store.current())?.sha256).toBe(sha(A));
  expect(warn.mock.calls).toEqual([
    ["crossfog: import could not keep an import", "Error"],
    ["crossfog: import could not drop an import it could not keep", "Error"],
  ]);
});

it("a page that dies while its pending copy cannot be read still loses the copy", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const read = vi.spyOn(h.store, "pending").mockRejectedValueOnce(new Error("path detail"));

  await h.c.onProcessGone();
  read.mockRestore();

  expect(await h.store.pending()).toBeNull();
  h.sent.length = 0;
  await h.c.onWebMessage(ready);
  expect(h.sent.find((m) => m.type === "reload")).toMatchObject({
    role: "current",
    fingerprint: sha(A),
  });
  expect(noNotice(h)).toEqual([{ v: 1, type: "notice", text: COPY.importFailed }]);
  expect(warn.mock.calls).toEqual([
    ["crossfog: import could not read an interrupted import", "Error"],
  ]);
});

it("a page that dies while its pending copy can neither be read nor dropped says so once", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  vi.spyOn(h.store, "pending").mockRejectedValueOnce(new Error("path detail"));
  failRemovingPending(h);

  await expect(h.c.onProcessGone()).resolves.toBeUndefined();

  expect(h.busy.at(-1)).toBe(false);
  expect(h.notified).toEqual([]);
  h.sent.length = 0;
  await h.c.onWebMessage(ready);
  expect(noNotice(h)).toEqual([{ v: 1, type: "notice", text: COPY.importFailed }]);
  expect(warn.mock.calls).toEqual([
    ["crossfog: import could not read an interrupted import", "Error"],
    ["crossfog: import could not drop an interrupted import", "Error"],
  ]);
});

it("a share queued behind an import whose promote failed is staged after the unkept copy is dropped", async () => {
  const h = await savedThenImportingB();
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
  failCreatingPointers(h);
  h.sent.length = 0;

  await h.c.onWebMessage(loadedB);
  await h.c.onWebMessage(ready);

  expect((await h.store.pending())?.sha256).toBe(sha(C));
  expect(h.sent.find((m) => m.type === "reload")).toMatchObject({
    role: "pending",
    fingerprint: sha(C),
  });
  expect((await h.store.current())?.sha256).toBe(sha(A));
});

it("a verdict on a copy that could not be dropped does not keep it", async () => {
  const h = await savedThenImportingB();
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  vi.spyOn(h.store, "pending").mockRejectedValueOnce(new Error("path detail"));
  const realRemove = h.fs.remove.bind(h.fs);
  failRemovingPending(h);

  await h.c.onProcessGone();
  h.sent.length = 0;
  await h.c.onWebMessage(ready);
  expect(h.sent.find((m) => m.type === "reload")).toMatchObject({ role: "pending" });
  await h.c.onWebMessage(loadedB);

  expect((await h.store.current())?.sha256).toBe(sha(A));
  expect(h.notified).toEqual([]);
  h.fs.remove = realRemove;
});

it("a verdict on a leftover copy drops it and reloads the page onto the saved fog", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
  await h.c.onWebMessage(ready);
  expect(h.sent.find((m) => m.type === "reload")).toMatchObject({ role: "pending" });
  const mounts = h.remounts.count;

  await h.c.onWebMessage(loadedB);

  expect(await h.store.pending()).toBeNull();
  expect((await h.store.current())?.sha256).toBe(sha(A));
  expect(h.remounts.count).toBe(mounts + 1);
  h.sent.length = 0;
  await h.c.onWebMessage(ready);
  expect(noNotice(h)).toEqual([]);
});

it("a verdict on the copy a running restore staged leaves it for the restore to promote", async () => {
  const h = createHarness();
  await h.c.start();
  const gate = deferred<boolean>();
  h.flows.restore.mockImplementation(async () => {
    await h.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
    await gate.promise;
    await h.store.promotePending();
    return true;
  });
  const restoring = h.c.onWebMessage({ v: 1, type: "restore" });
  await vi.waitFor(async () => expect(await h.store.pending()).not.toBeNull());

  await h.c.onProcessGone();
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage(loadedB);

  expect((await h.store.pending())?.sha256).toBe(sha(B));
  gate.resolve(true);
  await restoring;
  expect((await h.store.current())?.sha256).toBe(sha(B));
});

// What a restore leaves when its promote saved the fog and pending.json could not be removed, twice.
it("serves a pending.json left beside the same saved fog, then drops it on the page's verdict", async () => {
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const h = createHarness();
  await h.c.start();
  await h.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
  const remove = h.fs.remove.bind(h.fs);
  failRemovingPending(h);
  await expect(h.store.promotePending()).rejects.toThrow();
  h.fs.remove = remove;
  h.sent.length = 0;
  const mounts = h.remounts.count;

  await h.c.onWebMessage(ready);
  expect(h.sent.at(-1)).toMatchObject({ type: "reload", role: "pending", fingerprint: sha(B) });
  await h.c.onWebMessage(loadedB);
  expect(h.remounts.count).toBe(mounts + 1);
  await h.c.onWebMessage(ready);

  expect(h.sent.at(-1)).toMatchObject({ type: "reload", role: "current", fingerprint: sha(B) });
  expect(await h.store.pending()).toBeNull();
  expect(noNotice(h)).toEqual([]);
  warn.mockRestore();
});

it("puts the page back on the saved fog after an import with damaged tiles", async () => {
  const h = await savedThenImportingB();

  await h.c.onWebMessage({ ...loadedB, corrupt: 1 });
  h.sent.length = 0;
  await h.c.onWebMessage(ready);

  expect(h.remounts.count).toBe(2);
  expect(h.sent.find((m) => m.type === "reload")).toMatchObject({
    role: "current",
    fingerprint: sha(A),
  });
  expect(noNotice(h)).toEqual([{ v: 1, type: "notice", text: COPY.damagedTiles(1) }]);
});

it("leaves a saved copy that loads with damaged tiles as it is", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  const mounts = h.remounts.count;

  await h.c.onWebMessage({ ...loadedB, fingerprint: sha(A), corrupt: 2 });

  expect((await h.store.current())?.sha256).toBe(sha(A));
  expect(h.remounts.count).toBe(mounts);
  expect(h.notified).toEqual([]);
});

it("lets a running restore keep its copy, whatever the page says of its tiles", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const gate = deferred<boolean>();
  h.flows.restore.mockImplementation(async () => {
    await h.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
    await gate.promise;
    await h.store.promotePending();
    return true;
  });
  const restoring = h.c.onWebMessage({ v: 1, type: "restore" });
  await vi.waitFor(async () => expect(await h.store.pending()).not.toBeNull());
  await h.c.onWebMessage(ready);
  await h.c.onWebMessage({ ...loadedB, corrupt: 2 });
  gate.resolve(true);
  await restoring;

  expect((await h.store.current())?.sha256).toBe(sha(B));
});

const reasonLine = ["crossfog: controller the page could not load the saved fog", "checksum"];
const badVerdict = (fingerprint: string): WebToNative => ({
  v: 1,
  type: "loaded",
  fingerprint,
  ok: false,
  reason: "checksum",
});

it("logs why the page could not load a saved copy, and nothing for one that loaded", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);

  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 1 });
  expect(warn).not.toHaveBeenCalled();
  await h.c.onWebMessage(badVerdict(sha(A)));

  expect(warn.mock.calls).toEqual([reasonLine]);
  warn.mockRestore();
});

it("logs the reason before the pending copy is looked up", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  h.fs.readText = async () => {
    throw new Error("path detail");
  };

  await h.c.onWebMessage(badVerdict(sha(B)));

  expect(warn.mock.calls[0]).toEqual(reasonLine);
  warn.mockRestore();
});

// The saved backup imported again: the same fingerprint for the saved and the pending copy.
describe("a verdict on the saved copy while the same file is imported", () => {
  let warn: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  });
  afterEach(() => warn.mockRestore());

  const reimporting = async () => {
    const h = createHarness();
    await saveToStore(h.store, bSrc, "b.zip");
    await h.c.start();
    await h.c.onWebMessage(ready);
    h.picks.push({ uri: bSrc, name: "b.zip" });
    return h;
  };
  const stillWaitingThenKept = async (h: Harness) => {
    expect((await h.store.pending())?.sha256).toBe(sha(B));
    expect(h.busy).toEqual([true]);
    expect(h.remounts.count).toBe(1);
    await h.c.onWebMessage(ready);
    expect(h.sent.at(-1)).toMatchObject({ type: "reload", role: "pending" });
    await h.c.onWebMessage(loadedB);
    expect(h.busy).toEqual([true, false]);
    expect(await h.store.pending()).toBeNull();
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(h.notified).toEqual([]);
  };

  it.each([
    ["good", loadedB],
    ["bad", badVerdict(sha(B))],
  ])("leaves the pending copy alone between the staging and the wait (%s)", async (_w, verdict) => {
    const h = await reimporting();
    const begin = h.store.beginImport;
    vi.spyOn(h.store, "beginImport").mockImplementation(async (...args) => {
      const meta = await begin(...args);
      await h.c.onWebMessage(verdict);
      return meta;
    });
    await h.c.onWebMessage(pickBackup);
    await stillWaitingThenKept(h);
  });

  it("leaves it alone when an earlier page was served that file as the pending one", async () => {
    const h = createHarness();
    await h.c.start();
    h.picks.push({ uri: bSrc, name: "b.zip" }, { uri: bSrc, name: "b.zip" });
    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage(loadedB);
    await h.c.onWebMessage({ v: 1, type: "retryReload" });
    await h.c.onWebMessage(ready);
    expect(h.sent.at(-1)).toMatchObject({ type: "reload", role: "current" });
    const begin = h.store.beginImport;
    vi.spyOn(h.store, "beginImport").mockImplementation(async (...args) => {
      const meta = await begin(...args);
      await h.c.onWebMessage(badVerdict(sha(B)));
      return meta;
    });
    await h.c.onWebMessage(pickBackup);
    expect((await h.store.pending())?.sha256).toBe(sha(B));
  });

  it("leaves it alone after the reload, before the new page is ready", async () => {
    const h = await reimporting();
    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage(badVerdict(sha(B)));
    await stillWaitingThenKept(h);
  });

  it("leaves it alone when the new page is served it while the store is read", async () => {
    const h = await reimporting();
    const gate = deferred<void>();
    const pending = h.store.pending;
    vi.spyOn(h.store, "pending").mockImplementationOnce(async () => {
      await gate.promise;
      return pending();
    });
    const verdict = h.c.onWebMessage(badVerdict(sha(B)));
    await vi.waitFor(() => expect(h.store.pending).toHaveBeenCalled());
    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage(ready);
    gate.resolve();
    await verdict;
    await stillWaitingThenKept(h);
  });
});

describe("a page that dies while the file of an import is picked or copied", () => {
  // The picker of a pick is open over the saved fog A, and the page under it dies and is replaced.
  const diedUnderThePicker = async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    await h.c.onWebMessage(ready);
    const pick = deferred<SourceFile | null>();
    h.pickFile.mockReturnValueOnce(pick.promise);
    const picking = h.c.onWebMessage(pickBackup);
    await vi.waitFor(() => expect(h.pickFile).toHaveBeenCalled());
    await h.c.onProcessGone();
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 2 });
    return { h, pick, picking };
  };

  it("leaves it the running one: no second pick, no restore and no clear starts beside it", async () => {
    const { h, pick, picking } = await diedUnderThePicker();
    expect(h.sent.at(-1)).toMatchObject({ role: "current", fingerprint: sha(A) });

    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage({ v: 1, type: "restore" });
    await h.c.onWebMessage({ v: 1, type: "clearSavedFog" });
    expect(h.pickFile).toHaveBeenCalledTimes(1);
    expect(h.flows.restore).not.toHaveBeenCalled();
    expect(h.confirmClear).not.toHaveBeenCalled();
    expect(h.notified).toEqual([COPY.restoreBusy]);

    pick.resolve({ uri: bSrc, name: "b.zip" });
    await picking;
    await h.c.onWebMessage(ready);
    expect(h.sent.at(-1)).toMatchObject({ role: "pending", fingerprint: sha(B) });
    await h.c.onWebMessage(loadedB);
    expect(h.busy).toEqual([true, false]);
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(noNotice(h)).toEqual([]);
  });

  it("stays busy, and alone, while the file is still being copied", async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    await h.c.onWebMessage(ready);
    const copying = deferred<void>();
    const importFrom = h.fs.importFrom.bind(h.fs);
    h.fs.importFrom = async (...args) => {
      await copying.promise;
      return importFrom(...args);
    };
    h.picks.push({ uri: bSrc, name: "b.zip" });
    const picking = h.c.onWebMessage(pickBackup);
    await vi.waitFor(() => expect(h.busy).toEqual([true]));

    await h.c.onProcessGone();
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage(pickBackup);
    expect(h.busy).toEqual([true]);
    expect(h.pickFile).toHaveBeenCalledTimes(1);

    copying.resolve();
    await picking;
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage(loadedB);
    expect(h.busy).toEqual([true, false]);
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(h.notified).toEqual([]);
  });

  it("keeps a share queued behind it, which is asked about once it has ended", async () => {
    const { h, pick, picking } = await diedUnderThePicker();
    await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
    await h.c.onProcessGone(); // once more, with the share queued
    expect(h.confirmReplace).not.toHaveBeenCalled();
    expect(h.released).toEqual([]);

    pick.resolve({ uri: bSrc, name: "b.zip" });
    await picking;
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage(loadedB);
    expect(h.confirmReplace).toHaveBeenCalledExactlyOnceWith("c.zip");
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect((await h.store.pending())?.sha256).toBe(sha(C));
    expect(h.released).toEqual([bSrc, cSrc]);
  });

  it("ends it, tells the user once and serves the saved fog again when a later page dies of its copy", async () => {
    const { h, pick, picking } = await diedUnderThePicker();
    pick.resolve({ uri: bSrc, name: "b.zip" });
    await picking;
    await h.c.onWebMessage(ready);

    await h.c.onProcessGone();
    expect(h.busy).toEqual([true, false]);
    expect(await h.store.pending()).toBeNull();
    h.sent.length = 0;
    await h.c.onWebMessage(ready);
    expect(h.sent).toEqual([
      expect.objectContaining({ type: "reload", role: "current", fingerprint: sha(A) }),
      { v: 1, type: "notice", text: COPY.importFailed },
    ]);
    expect(h.notified).toEqual([]);
    await h.c.onWebMessage(pickBackup);
    expect(h.pickFile).toHaveBeenCalledTimes(2);
  });

  it("ends it only for the death of a page that was made for its copy, whenever that is staged", async () => {
    let [before, after] = [0, 0];
    for (const k of STEPS) {
      const { h, pick, picking } = await diedUnderThePicker();
      const mounts = h.remounts.count;
      let atDeath = 0;
      await apart(
        k,
        () => {
          pick.resolve({ uri: bSrc, name: "b.zip" });
          return picking;
        },
        () => {
          atDeath = h.remounts.count;
          return h.c.onProcessGone();
        },
      );
      h.sent.length = 0;
      await h.c.onWebMessage(ready);
      if (atDeath === mounts) {
        before++;
        expect(h.sent.at(-1), `step ${k}`).toMatchObject({ role: "pending", fingerprint: sha(B) });
        await h.c.onWebMessage(loadedB);
        expect((await h.store.current())?.sha256, `step ${k}`).toBe(sha(B));
        expect(noNotice(h), `step ${k}`).toEqual([]);
      } else {
        after++;
        expect((await h.store.current())?.sha256, `step ${k}`).toBe(sha(A));
        expect(noNotice(h), `step ${k}`).toHaveLength(1);
      }
      expect(h.busy, `step ${k}`).toEqual([true, false]);
    }
    expect(before).toBeGreaterThan(0);
    expect(after).toBeGreaterThan(0);
  });

  it("ends it without a word when the picker is cancelled", async () => {
    const { h, pick, picking } = await diedUnderThePicker();
    pick.resolve(null);
    await picking;
    await h.c.onWebMessage(ready);
    expect(h.notified).toEqual([]);
    expect(noNotice(h)).toEqual([]);
    expect(h.busy.at(-1)).toBe(false);
    await h.c.onWebMessage(pickBackup);
    expect(h.pickFile).toHaveBeenCalledTimes(2);
  });
});

// A read for the page's `ready` or its verdict is held, B is staged meanwhile, and then the read fails or answers.
describe("a read that belongs to another import", () => {
  let warn: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  });
  const holdPending = (h: Harness) => {
    const read = deferred<never>();
    const spy = vi.spyOn(h.store, "pending").mockImplementationOnce(() => read.promise);
    return { read, reached: () => vi.waitFor(() => expect(spy).toHaveBeenCalled()) };
  };

  it.each([
    ["ready", ready, "could not read the saved fog on ready"],
    [
      "verdict on the saved copy",
      { v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 2 },
      "could not read the saved fog on loaded",
    ],
  ] as const)("does not end it when it fails, for a %s", async (_w, msg, line) => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    await h.c.onWebMessage(ready);
    const { read, reached } = holdPending(h);
    const handling = h.c.onWebMessage(msg);
    await reached();
    h.picks.push({ uri: bSrc, name: "b.zip" });
    await h.c.onWebMessage(pickBackup);
    read.reject(new Error("path detail"));
    await handling;

    expect(warn.mock.calls).toEqual([[`crossfog: controller ${line}`, "Error"]]);
    expect(h.busy).toEqual([true]);
    await h.c.onWebMessage(ready);
    expect(h.sent.at(-1)).toMatchObject({ role: "pending", fingerprint: sha(B) });
    await h.c.onWebMessage(loadedB);
    expect(h.busy).toEqual([true, false]);
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(h.notified).toEqual([]);
  });

  // What a failed drop left is served again, and its verdict lands while the next import copies its file.
  it("does not drop its copy by a verdict on a leftover's", async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    await h.store.beginImport({ uri: cSrc, name: "c.zip" }, "picker");
    await h.c.onWebMessage(ready);
    expect(h.sent.at(-1)).toMatchObject({ role: "pending", fingerprint: sha(C) });
    const leftover = await h.store.pending();
    const { reached, read } = holdPending(h);
    const verdict = h.c.onWebMessage({ ...loadedB, fingerprint: sha(C) });
    await reached();
    const begin = h.store.beginImport;
    vi.spyOn(h.store, "beginImport").mockImplementationOnce(async (...args) => {
      const meta = await begin(...args);
      read.resolve(leftover as never);
      await verdict;
      return meta;
    });
    h.picks.push({ uri: bSrc, name: "b.zip" });
    await h.c.onWebMessage(pickBackup);

    await h.c.onWebMessage(ready);
    expect(h.sent.at(-1)).toMatchObject({ role: "pending", fingerprint: sha(B) });
    await h.c.onWebMessage(loadedB);
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(h.busy).toEqual([true, false]);
    expect(h.notified).toEqual([]);
  });

  // The first import of B ends as failed during the read, and the share behind it is the same file.
  it("does not decide it by a verdict on the copy of the import before it", async () => {
    const h = await savedThenImportingB();
    await h.c.onIncoming({ uri: bSrc, name: "b.zip" });
    const { reached, read } = holdPending(h);
    const verdict = h.c.onWebMessage(badVerdict(sha(B)));
    await reached();
    vi.spyOn(h.store, "pending").mockRejectedValueOnce(new Error("path detail"));
    await h.c.onWebMessage(ready); // the read that ends the first one
    expect(h.notified).toEqual([COPY.importFailed]);
    expect(h.busy).toEqual([true, false, true]);
    read.resolve((await h.store.pending()) as never);
    await verdict;

    expect(h.busy).toEqual([true, false, true]);
    await h.c.onWebMessage(ready);
    await h.c.onWebMessage(loadedB);
    expect(h.busy).toEqual([true, false, true, false]);
    expect((await h.store.current())?.sha256).toBe(sha(B));
  });
});

// The phone numbers the loads of the page; what a replaced one had already posted, or was still waiting for, comes late.
describe("a page that was replaced", () => {
  const LATE = "crossfog: controller a message came late, of a page that was replaced";
  let warn: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  });

  // Its `ready` stops at the nth file operation, and goes on only once the test lets it.
  const heldReady = async (n: number) => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    const { reached, release } = holdOperation(h, n);
    const readying = h.c.onWebMessage(ready, 0);
    const held = await Promise.race([reached, readying]);
    const letGo = async () => {
      release();
      await readying;
    };
    return { h, held, letGo };
  };
  const HELD_AT = Array.from({ length: 40 }, (_, k) => k + 1);

  it("sends the new page nothing, at whatever read of its ready it was replaced, and the import goes on", async () => {
    let steps = 0;
    for (const n of HELD_AT) {
      const { h, held, letGo } = await heldReady(n);
      if (!held) break;
      steps++;
      h.picks.push({ uri: bSrc, name: "b.zip" });
      await h.c.onWebMessage(pickBackup, 0);
      expect(h.remounts.count).toBe(1);
      h.sent.length = 0;
      await h.c.onWebMessage(ready, 1);
      const before = h.flows.ready.mock.calls.length;
      await letGo();
      expect(h.flows.ready.mock.calls.length, `step ${n}`).toBe(before);
      await h.c.onWebMessage(needBytesB, 1);

      expect(h.sent, `step ${n}`).toEqual([
        expect.objectContaining({ type: "reload", role: "pending", fingerprint: sha(B) }),
        expect.objectContaining({ type: "chunk", fingerprint: sha(B) }),
      ]);
      await h.c.onWebMessage(loadedB, 1);
      expect(h.busy, `step ${n}`).toEqual([true, false]);
      expect((await h.store.current())?.sha256).toBe(sha(B));
    }
    expect(steps).toBeGreaterThan(5); // past the store and into the guard
  });

  it("takes no notice of a failed import from the page after it, at whatever read of its ready", async () => {
    let steps = 0;
    for (const n of HELD_AT) {
      const { h, held, letGo } = await heldReady(n);
      if (!held) break;
      steps++;
      h.picks.push({ uri: bSrc, name: "b.zip" });
      await h.c.onWebMessage(pickBackup, 0);
      await h.c.onWebMessage(ready, 1);
      await h.c.onWebMessage(badVerdict(sha(B)), 1);
      h.sent.length = 0;
      await letGo();
      await h.c.onWebMessage(ready, 1); // posted before the reload, heard after it
      expect(h.sent, `step ${n}`).toEqual([]);

      await h.c.onWebMessage(ready, 2);
      expect(h.sent, `step ${n}`).toEqual([
        expect.objectContaining({ type: "reload", role: "current", fingerprint: sha(A) }),
        { v: 1, type: "notice", text: COPY.importFailed },
      ]);
      expect(h.notified).toEqual([]);
    }
    expect(steps).toBeGreaterThan(5);
  });

  it("gets no copy and decides no import by a message that comes late, which is logged", async () => {
    const h = await savedThenImportingB(); // the ready of page 1
    await h.c.onWebMessage({ v: 1, type: "retryReload" });
    await h.c.onWebMessage(ready, 2);
    h.sent.length = 0;

    await h.c.onWebMessage(needBytesB, 1);
    await h.c.onWebMessage(badVerdict(sha(B)), 1);
    await h.c.onWebMessage(ready, 1);
    expect(h.sent).toEqual([]);
    expect(h.busy).toEqual([true]);
    expect(warn.mock.calls).toEqual([
      [LATE, "needBytes"],
      [LATE, "loaded"],
      [LATE, "ready"],
    ]);
    await h.c.onWebMessage(needBytesB, 2);
    expect(chunks(h)).toBe(1);
    await h.c.onWebMessage(loadedB, 2);
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(h.remounts).toEqual({ count: 2, load: 2 });
  });

  it("ends no import by a read for its ready that fails after the reload", async () => {
    const h = await importingHarness();
    const read = deferred<never>();
    const spy = vi.spyOn(h.store, "pending").mockImplementationOnce(() => read.promise);
    const readying = h.c.onWebMessage(ready, 1);
    await vi.waitFor(() => expect(spy).toHaveBeenCalled());
    await h.c.onWebMessage({ v: 1, type: "retryReload" }, 1);
    await h.c.onWebMessage(ready, 2);
    read.reject(new Error("path detail"));
    await readying;

    expect(h.notified).toEqual([]);
    await h.c.onWebMessage(loadedB, 2);
    expect(h.busy).toEqual([true, false]);
    expect((await h.store.current())?.sha256).toBe(sha(B));
  });

  it("counts no start on the saved copy, which it was not sent", async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    const gate = holdNextPending(h);
    const readying = h.c.onWebMessage(ready, 0);
    await gate.reached;
    await h.c.onWebMessage({ v: 1, type: "retryReload" }, 0);
    gate.release();
    await readying;
    expect(h.fs.files.has("restoring.json")).toBe(false);
  });

  it("is replaced once when its death is told of twice", async () => {
    const h = await savedThenImportingB();
    await Promise.all([h.c.onProcessGone(1), h.c.onProcessGone(1)]);
    expect(h.remounts).toEqual({ count: 2, load: 2 });
  });

  it("still clears the reload count of the file it loaded", async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    await h.c.onWebMessage(ready, 0);
    await h.c.onWebMessage({ v: 1, type: "retryReload" });
    await h.c.onWebMessage(ready, 1);
    expect(h.fs.files.has("restoring.json")).toBe(true);
    await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 1 }, 0);
    expect(h.fs.files.has("restoring.json")).toBe(false);
  });

  it("is still heard on what the user asked of it", async () => {
    const h = createHarness();
    await h.c.start();
    await h.c.onWebMessage({ v: 1, type: "retryReload" });
    await h.c.onWebMessage({ v: 1, type: "deleteActivity", activityId }, 0);
    expect(h.flows.deleteActivity).toHaveBeenCalledExactlyOnceWith(activityId);
  });

  it("ends no import by its death, which is told of late", async () => {
    const h = await savedThenImportingB();
    await h.c.onProcessGone(0);
    expect(h.remounts.count).toBe(1);
    expect(h.busy).toEqual([true]);
    await h.c.onWebMessage(loadedB, 1);
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(h.notified).toEqual([]);
  });

  it("leaves a leftover copy to the page after it, which is served it again", async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    await h.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
    await h.c.onWebMessage(ready, 0);
    const gate = holdNextPending(h);
    const verdict = h.c.onWebMessage(loadedB, 0);
    await gate.reached;
    await h.c.onProcessGone(0);
    gate.release();
    await verdict;
    expect(h.remounts.count).toBe(1);

    await h.c.onWebMessage(ready, 1);
    expect(h.sent.at(-1)).toMatchObject({ role: "pending", fingerprint: sha(B) });
    await h.c.onWebMessage(loadedB, 1);
    expect(await h.store.pending()).toBeNull();
    expect((await h.store.current())?.sha256).toBe(sha(A));
    expect(h.remounts.count).toBe(2);
  });
});

it("logs a request for a copy that is not the one being served, without its fingerprint", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  await h.c.onWebMessage(needBytesB);
  expect(chunks(h)).toBe(0);
  expect(warn.mock.calls).toEqual([
    ["crossfog: controller the page asked for a copy it is not being served"],
  ]);
  warn.mockRestore();
});

describe("the notice of a failed import", () => {
  const loadedA = { v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 2 } as const;
  const needBytesA = { v: 1, type: "needBytes", fingerprint: sha(A) } as const;
  const SHOWN_MS = 3_000;
  const told = (h: Harness) => h.sent.flatMap((m) => (m.type === "notice" ? [m.text] : []));

  // Page 2 is made and has not said that it is ready; the notice waits for it.
  const failed = async (saved = true) => {
    const h = createHarness();
    if (saved) await saveToStore(h.store, aSrc, "a.zip");
    h.picks.push({ uri: bSrc, name: "b.zip" });
    await h.c.start();
    await h.c.onWebMessage(pickBackup, 0);
    await h.c.onWebMessage(ready, 1);
    await h.c.onWebMessage(badVerdict(sha(B)), 1);
    h.sent.length = 0;
    return h;
  };

  // The last step is a page that dies with everything sent to it and no verdict given.
  it.each([
    ["with a saved copy", true],
    ["with nothing saved", false],
  ])(
    "is told once on the page that lives, wherever the one before it dies (%s)",
    async (_w, saved) => {
      let steps = 0;
      for (let held = true; held; steps++) {
        expect(steps).toBeLessThan(60);
        const h = await failed(saved);
        const { reached, release } = holdOperation(h, steps + 1);
        const serving = h.c
          .onWebMessage(ready, 2)
          .then(() => (saved ? h.c.onWebMessage(needBytesA, 2) : undefined));
        held = (await Promise.race([reached, serving])) === true;
        const gone = h.c.onProcessGone(2);
        release();
        await Promise.all([serving, gone]);
        h.sent.length = 0; // whatever it was sent, nobody saw
        await h.c.onWebMessage(ready, 3);
        expect(told(h), `step ${steps}`).toEqual([COPY.importFailed]);

        if (saved) await h.c.onWebMessage(loadedA, 3);
        else h.clock.value += SHOWN_MS;
        await h.c.onWebMessage({ v: 1, type: "retryReload" }, 3);
        await h.c.onWebMessage(ready, 4);
        expect(told(h), `step ${steps}`).toEqual([COPY.importFailed]);
        expect(h.notified).toEqual([]);
      }
      expect(steps).toBeGreaterThan(saved ? 8 : 2);
    },
  );

  it("is told once on one page, which says twice that it is ready", async () => {
    const h = await failed();
    await h.c.onWebMessage(ready, 2);
    await h.c.onWebMessage(ready, 2);
    expect(told(h)).toEqual([COPY.importFailed]);
  });

  it("waits for the next page however long a page had it, when that page dies before its verdict", async () => {
    const h = await failed();
    await h.c.onWebMessage(ready, 2);
    h.clock.value += 100 * SHOWN_MS;
    await h.c.onProcessGone(2);
    h.sent.length = 0;
    await h.c.onWebMessage(ready, 3);
    expect(told(h)).toEqual([COPY.importFailed]);
  });

  it("is over with the page's verdict, one that comes just after its death too", async () => {
    for (const deadFirst of [false, true]) {
      const h = await failed();
      await h.c.onWebMessage(ready, 2);
      const both = deadFirst
        ? [h.c.onProcessGone(2), h.c.onWebMessage(loadedA, 2)]
        : [h.c.onWebMessage(loadedA, 2), h.c.onProcessGone(2)];
      await Promise.all(both);
      h.sent.length = 0;
      await h.c.onWebMessage(ready, 3);
      expect(told(h)).toEqual([]);
    }
  });

  // Each has no verdict to give, so the time that it had the notice on the screen decides.
  const NO_VERDICT: [string, () => Promise<Harness>][] = [
    [
      "nothing saved",
      async () => {
        const h = await failed(false);
        await h.c.onWebMessage(ready, 2);
        expect(h.sent[0]).toEqual({ v: 1, type: "none" });
        return h;
      },
    ],
    [
      "a saved copy that is suspended",
      async () => {
        const h = await failed();
        const guard = createReloadGuard(h.fs);
        await guard.beforeReload(sha(A));
        await guard.beforeReload(sha(A));
        await h.c.onWebMessage(ready, 2);
        expect(h.sent[0]).toMatchObject({ type: "reloadSuspended" });
        return h;
      },
    ],
    [
      "a saved copy that cannot be read",
      async () => {
        const h = await failed();
        vi.spyOn(h.store, "pending").mockRejectedValueOnce(new Error("path detail"));
        await h.c.onWebMessage(ready, 2);
        return h;
      },
    ],
    [
      "a saved copy that cannot be sent",
      async () => {
        const h = await failed();
        await h.c.onWebMessage(ready, 2);
        vi.spyOn(h.store, "pending").mockRejectedValueOnce(new Error("path detail"));
        await h.c.onWebMessage(needBytesA, 2);
        return h;
      },
    ],
    [
      "a saved copy that is gone when it is asked for",
      async () => {
        const h = await failed();
        await h.c.onWebMessage(ready, 2);
        await h.store.clear();
        await h.c.onWebMessage(needBytesA, 2);
        return h;
      },
    ],
  ];
  it.each(NO_VERDICT)(
    "is not told for ever by a page with no verdict to give: %s",
    async (_w, page2) => {
      vi.spyOn(console, "warn").mockImplementation(() => undefined);
      for (const end of ["death", "reload"] as const) {
        for (const [ms, again] of [
          [SHOWN_MS - 1, [COPY.importFailed]],
          [SHOWN_MS, []],
        ] as const) {
          const h = await page2();
          expect(told(h)).toEqual([COPY.importFailed]);
          h.clock.value += ms;
          if (end === "death") await h.c.onProcessGone(2);
          else await h.c.onWebMessage({ v: 1, type: "retryReload" }, 2);
          h.sent.length = 0;
          await h.c.onWebMessage(ready, 3);
          expect(told(h), `${end} after ${ms} ms`).toEqual(again);
        }
      }
    },
  );

  it("is not told again by the page of the next import, once it was on the screen", async () => {
    const h = await failed();
    await h.c.onWebMessage(ready, 2); // still loading the saved copy
    h.clock.value += SHOWN_MS;
    h.picks.push({ uri: bSrc, name: "b.zip" });
    await h.c.onWebMessage(pickBackup, 2);
    h.sent.length = 0;
    await h.c.onWebMessage(ready, 3);
    expect(h.sent).toEqual([expect.objectContaining({ role: "pending", fingerprint: sha(B) })]);
  });
});

it("ends the import when the copy cannot be sent to the page", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  h.fs.readBytes = async () => {
    throw new Error("path detail");
  };

  await h.c.onWebMessage({ v: 1, type: "needBytes", fingerprint: sha(B) });

  expect(h.busy.at(-1)).toBe(false);
  expect(h.notified).toEqual([COPY.importFailed]);
  expect(warn.mock.calls).toEqual([
    ["crossfog: controller could not send the saved fog to the page", "Error"],
  ]);
  warn.mockRestore();
});

describe("a page that asks for a copy the store no longer has", () => {
  const ASKED = ["crossfog: controller the page asked for a copy the store no longer has"];
  let warn: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  });
  afterEach(() => warn.mockRestore());

  it("ends the import as failed, once, and logs it", async () => {
    const h = await savedThenImportingB();
    h.fs.files.set("pending.json", new TextEncoder().encode("{"));

    await h.c.onWebMessage(needBytesB);
    expect(h.busy).toEqual([true, false]);
    await h.c.onWebMessage(needBytesB);
    await h.c.onWebMessage(ready);

    expect(warn.mock.calls[0]).toEqual(ASKED);
    expect(h.busy).toEqual([true, false]);
    expect(h.notified).toEqual([COPY.importFailed]);
    expect((await h.store.current())?.sha256).toBe(sha(A));
    expect(await h.store.recover()).toEqual({ discardedPending: false });
  });

  it("takes the share queued behind it", async () => {
    const h = await importingWithShareQueued(true);
    h.fs.files.delete("pending.json");
    await h.c.onWebMessage(needBytesB);
    expect(h.busy).toEqual([true, false, true]);
    expect((await h.store.pending())?.sha256).toBe(sha(C));
  });

  it("says and ends nothing when the request was stopped during the read", async () => {
    const h = await savedThenImportingB();
    const gate = holdNextRead(h);
    const asking = h.c.onWebMessage(needBytesB);
    await new Promise((resolve) => setTimeout(resolve, 0));
    h.fs.files.delete("pending.json");
    await h.c.onWebMessage({ v: 1, type: "retryReload" });
    gate.resolve();
    await asking;
    expect(warn).not.toHaveBeenCalled();
    expect(h.busy).toEqual([true]);
    expect(h.notified).toEqual([]);
  });

  // The page is served the saved copy beside an import that waits: a restore, begun while the share's question was
  // open, had just taken pending.json away, and then changes nothing.
  const savedCopyBesideAnImport = async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    const question = deferred<boolean>();
    h.confirmReplace.mockReturnValueOnce(question.promise);
    const sharing = h.c.onIncoming({ uri: bSrc, name: "b.zip" });
    await vi.waitFor(() => expect(h.confirmReplace).toHaveBeenCalled());
    const restoring = deferred<boolean>();
    h.flows.restore.mockReturnValueOnce(restoring.promise);
    const running = h.c.onWebMessage({ v: 1, type: "restore" });
    question.resolve(true);
    await sharing;
    vi.spyOn(h.store, "pending").mockResolvedValueOnce(null);
    await h.c.onWebMessage(ready);
    expect(h.sent.at(-1)).toMatchObject({ role: "current", fingerprint: sha(A) });
    restoring.resolve(false);
    await running;
    return h;
  };

  it("only logs it for the saved copy, and leaves an import that waits on another copy alone", async () => {
    const h = await savedCopyBesideAnImport();
    vi.spyOn(h.store, "current").mockResolvedValueOnce(null);

    await h.c.onWebMessage({ v: 1, type: "needBytes", fingerprint: sha(A) });

    expect(warn.mock.calls).toEqual([ASKED]);
    expect(h.busy).toEqual([true]);
    expect((await h.store.pending())?.sha256).toBe(sha(B));
  });

  it.each([
    ["request", { v: 1, type: "needBytes", fingerprint: sha(A) }, "for the page"],
    ["verdict", { v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 2 }, "on loaded"],
  ] as const)(
    "leaves that import alone too when the read for a %s fails",
    async (_w, msg, where) => {
      const h = await savedCopyBesideAnImport();
      vi.spyOn(h.store, "pending").mockRejectedValueOnce(new Error("path detail"));
      await h.c.onWebMessage(msg);

      expect(warn.mock.calls).toEqual([
        [`crossfog: controller could not read the saved fog ${where}`, "Error"],
      ]);
      expect(h.busy).toEqual([true]);
      expect(h.notified).toEqual([]);
      expect((await h.store.pending())?.sha256).toBe(sha(B));
    },
  );

  it("leaves alone an import of that same file which begins while the guard is written", async () => {
    const h = createHarness();
    await saveToStore(h.store, bSrc, "b.zip");
    await h.c.start();
    await h.c.onWebMessage(ready);
    vi.spyOn(h.store, "current").mockResolvedValueOnce(null);
    const gate = deferred<void>();
    const remove = h.fs.remove.bind(h.fs);
    h.fs.remove = async (name) => {
      if (name === "restoring.json") await gate.promise;
      return remove(name);
    };
    const asking = h.c.onWebMessage(needBytesB);
    await vi.waitFor(() => expect(warn.mock.calls).toEqual([ASKED]));
    h.picks.push({ uri: bSrc, name: "b.zip" });
    await h.c.onWebMessage(pickBackup);
    await h.c.onWebMessage(ready);
    gate.resolve();
    await asking;

    expect(h.busy).toEqual([true]);
    expect(h.notified).toEqual([]);
    expect((await h.store.pending())?.sha256).toBe(sha(B));
  });

  it("clears nothing while a restore runs", async () => {
    const h = createHarness();
    await saveToStore(h.store, aSrc, "a.zip");
    await h.c.start();
    const question = deferred<boolean>();
    h.confirmReplace.mockReturnValueOnce(question.promise);
    const sharing = h.c.onIncoming({ uri: bSrc, name: "b.zip" });
    await vi.waitFor(() => expect(h.confirmReplace).toHaveBeenCalled());
    const restoring = deferred<boolean>();
    h.flows.restore.mockReturnValueOnce(restoring.promise);
    const running = h.c.onWebMessage({ v: 1, type: "restore" });
    question.resolve(true);
    await sharing;
    await h.c.onWebMessage(ready);
    await h.store.beginImport({ uri: cSrc, name: "c.zip" }, "picker"); // the restore stages over the import's copy
    await h.c.onWebMessage(needBytesB);
    expect(warn.mock.calls).toEqual([ASKED]);
    expect((await h.store.pending())?.sha256).toBe(sha(C));
    restoring.resolve(true);
    await running;
  });
});

it("leaves the import alone when a stream a reload stopped fails", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const gate = deferred<Uint8Array>();
  h.fs.readBytes = () => gate.promise;

  const streaming = h.c.onWebMessage({ v: 1, type: "needBytes", fingerprint: sha(B) });
  await vi.waitFor(() => expect(h.busy).toEqual([true]));
  await new Promise((resolve) => setTimeout(resolve, 0));
  await h.c.onWebMessage({ v: 1, type: "retryReload" });
  gate.reject(new Error("path detail"));
  await streaming;

  expect(h.busy.at(-1)).toBe(true);
  expect(h.notified).toEqual([]);
  warn.mockRestore();
});

// Holds the next read of the pending copy, the first thing a verdict asks of the store.
function holdNextPending(h: Harness) {
  const reached = deferred<void>();
  const gate = deferred<void>();
  const pending = h.store.pending.bind(h.store);
  vi.spyOn(h.store, "pending").mockImplementationOnce(async () => {
    const read = await pending();
    reached.resolve();
    await gate.promise;
    return read;
  });
  return { reached: reached.promise, release: () => gate.resolve() };
}

// Holds the next file read, the first thing a `needBytes` asks of the store.
function holdNextRead(h: Harness): ReturnType<typeof deferred<void>> {
  const gate = deferred<void>();
  const readText = h.fs.readText.bind(h.fs);
  h.fs.readText = async (name) => {
    h.fs.readText = readText;
    await gate.promise;
    return readText(name);
  };
  return gate;
}
const needBytesB: WebToNative = { v: 1, type: "needBytes", fingerprint: sha(B) };
const chunks = (h: Harness) => h.sent.filter((m) => m.type === "chunk").length;

it.each([
  ["the copy cannot be sent", "stream"],
  ["the store cannot be read", "store"],
])(
  "leaves the new page's import alone when it was reloaded during the reads and then %s",
  async (_w, fails) => {
    const h = await savedThenImportingB();
    const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const gate = holdNextRead(h);
    h.fs.readBytes = async () => {
      throw new Error("path detail");
    };
    h.sent.length = 0;

    const streaming = h.c.onWebMessage(needBytesB);
    await new Promise((resolve) => setTimeout(resolve, 0));
    await h.c.onWebMessage({ v: 1, type: "retryReload" });
    if (fails === "stream") gate.resolve();
    else gate.reject(new Error("path detail"));
    await streaming;

    expect(chunks(h)).toBe(0);
    expect(h.busy.at(-1)).toBe(true);
    expect(h.notified).toEqual([]);
    // a reloaded page's copy is not read any more, so there only the store can fail
    expect(warn.mock.calls).toEqual(
      fails === "store"
        ? [["crossfog: controller could not read the saved fog for the page", "Error"]]
        : [],
    );
    warn.mockRestore();
  },
);

it("does not read the copy for a request its page was reloaded out of", async () => {
  const h = await savedThenImportingB();
  const gate = holdNextRead(h);
  const read = vi.spyOn(h.fs, "readBytes");

  const streaming = h.c.onWebMessage(needBytesB);
  await new Promise((resolve) => setTimeout(resolve, 0));
  await h.c.onWebMessage({ v: 1, type: "retryReload" });
  gate.resolve();
  await streaming;

  expect(read).not.toHaveBeenCalled();
});

it("ends the import when an earlier request's stream fails with no reload", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const gate = deferred<Uint8Array>();
  const readBytes = h.fs.readBytes.bind(h.fs);
  h.fs.readBytes = () => {
    h.fs.readBytes = readBytes;
    return gate.promise;
  };

  const first = h.c.onWebMessage(needBytesB);
  await new Promise((resolve) => setTimeout(resolve, 0));
  await h.c.onWebMessage(needBytesB);
  gate.reject(new Error("path detail"));
  await first;

  expect(h.busy.at(-1)).toBe(false);
  warn.mockRestore();
});

it("sends the copy for each of two requests from one page", async () => {
  const h = await savedThenImportingB();
  h.sent.length = 0;

  await Promise.all([h.c.onWebMessage(needBytesB), h.c.onWebMessage(needBytesB)]);

  expect(chunks(h)).toBe(2);
});

it("leaves the new page's import alone when an earlier request's stream fails after a reload", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const gate = deferred<Uint8Array>();
  const readBytes = h.fs.readBytes.bind(h.fs);
  h.fs.readBytes = () => {
    h.fs.readBytes = readBytes;
    return gate.promise;
  };

  const first = h.c.onWebMessage(needBytesB);
  await new Promise((resolve) => setTimeout(resolve, 0));
  await h.c.onWebMessage(needBytesB);
  await h.c.onWebMessage({ v: 1, type: "retryReload" });
  gate.reject(new Error("path detail"));
  await first;

  expect(h.busy.at(-1)).toBe(true);
  expect(h.notified).toEqual([]);
  warn.mockRestore();
});

// Asks for B, whose bytes come only when the test gives them.
async function askingForB() {
  const h = await savedThenImportingB();
  const bytes = deferred<Uint8Array>();
  h.fs.readBytes = () => bytes.promise;
  const asking = h.c.onWebMessage(needBytesB);
  await new Promise((resolve) => setTimeout(resolve, 0));
  return { h, bytes, asking };
}

it("keeps sending the served copy after a verdict on another one", async () => {
  const { h, bytes, asking } = await askingForB();
  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 1 });
  bytes.resolve(B);
  await asking;
  expect(chunks(h)).toBe(1);

  await h.c.onWebMessage(loadedB);
  expect((await h.store.current())?.sha256).toBe(sha(B));
  expect(h.notified).toEqual([]);
});

it.each([
  ["comes", (bytes: { resolve(b: Uint8Array): void }) => bytes.resolve(B)],
  ["fails", (bytes: { reject(e: unknown): void }) => bytes.reject(new Error("path detail"))],
])(
  "keeps an import whose good verdict lands while its copy is still read, when the rest %s",
  async (_w, end) => {
    const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const { h, bytes, asking } = await askingForB();
    await h.c.onWebMessage(loadedB);
    end(bytes);
    await asking;

    expect(chunks(h)).toBe(0);
    expect((await h.store.current())?.sha256).toBe(sha(B));
    expect(h.busy).toEqual([true, false]);
    expect(h.notified).toEqual([]);
    warn.mockRestore();
  },
);

it("stops sending between two chunks when a good verdict lands, and keeps the import", async () => {
  const h = createHarness({ chunkBytes: 1 });
  h.picks.push({ uri: longSrc, name: "long.zip" });
  await h.c.start();
  await h.c.onWebMessage(pickBackup);
  await h.c.onWebMessage(ready);
  const fingerprint = sha(LONG);
  let verdict: Promise<void> | null = null;
  const push = h.sent.push.bind(h.sent);
  h.sent.push = (msg) => {
    if (msg.type === "chunk")
      verdict ??= h.c.onWebMessage({ v: 1, type: "loaded", fingerprint, ok: true, tiles: 2 });
    return push(msg);
  };

  await h.c.onWebMessage({ v: 1, type: "needBytes", fingerprint });
  await verdict;

  expect(chunks(h)).toBeGreaterThan(0);
  expect(chunks(h)).toBeLessThan(LONG.length);
  expect((await h.store.current())?.sha256).toBe(fingerprint);
  expect(h.busy).toEqual([true, false]);
  expect(h.notified).toEqual([]);
});

it("sends a reloaded page its copy when it asks again", async () => {
  const h = await savedThenImportingB();
  await h.c.onWebMessage(needBytesB);
  await h.c.onWebMessage({ v: 1, type: "retryReload" });
  await h.c.onWebMessage(ready);
  h.sent.length = 0;

  await h.c.onWebMessage(needBytesB);

  expect(chunks(h)).toBe(1);
});

it("says once that an import failed when its stream fails as the dead page is cleaned up", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const stream = deferred<Uint8Array>();
  h.fs.readBytes = () => stream.promise;

  const streaming = h.c.onWebMessage(needBytesB);
  await new Promise((resolve) => setTimeout(resolve, 0));
  const read = holdNextRead(h);
  const gone = h.c.onProcessGone();
  await new Promise((resolve) => setTimeout(resolve, 0));
  stream.reject(new Error("path detail"));
  await streaming;
  read.resolve();
  await gone;
  h.sent.length = 0;
  await h.c.onWebMessage(ready);

  expect(h.notified).toEqual([]);
  expect(h.sent.filter((m) => m.type === "notice")).toHaveLength(1);
  warn.mockRestore();
});

it("sends nothing for a late request of the page that was reloaded", async () => {
  const h = await savedThenImportingB();
  await h.c.onWebMessage({ v: 1, type: "retryReload" });
  h.sent.length = 0;

  await h.c.onWebMessage(needBytesB);

  expect(chunks(h)).toBe(0);
});

// The verdict is held on its first `pending` read or `discardPending`, and the stream fails meanwhile.
it.each([
  ["the discard", "discardPending", false],
  ["the discard, with a share queued", "discardPending", true],
  ["the read before it", "pending", false],
  ["the read before it, with a share queued", "pending", true],
] as const)(
  "says once that an import failed when its stream fails during %s",
  async (_w, held, queued) => {
    const h = queued ? await importingWithShareQueued(true) : await savedThenImportingB();
    const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const stream = deferred<Uint8Array>();
    const readBytes = h.fs.readBytes.bind(h.fs);
    h.fs.readBytes = () => {
      h.fs.readBytes = readBytes;
      return stream.promise;
    };
    const streaming = h.c.onWebMessage(needBytesB);
    await new Promise((resolve) => setTimeout(resolve, 0));

    const gate = deferred<void>();
    const real = h.store[held].bind(h.store);
    vi.spyOn(h.store, held).mockImplementationOnce((async () => {
      await gate.promise;
      return real();
    }) as never);
    const verdict = h.c.onWebMessage({
      v: 1,
      type: "loaded",
      fingerprint: sha(B),
      ok: false,
      reason: "noTiles",
    });
    await new Promise((resolve) => setTimeout(resolve, 0));
    stream.reject(new Error("path detail"));
    await streaming;
    gate.resolve();
    await verdict;
    h.sent.length = 0;

    if (queued) {
      await saidOnceAndNotOnTheSharesPage(h, COPY.notABackup);
    } else {
      await h.c.onWebMessage(ready);
      expect(h.notified).toEqual([]);
      expect(h.sent.filter((m) => m.type === "notice")).toHaveLength(1);
    }
    warn.mockRestore();
  },
);

it("says once that an import failed when the dead page asks for the copy as it is cleaned up", async () => {
  const h = await savedThenImportingB();
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  h.fs.readBytes = async () => {
    throw new Error("path detail");
  };
  const gate = deferred<void>();
  const pending = h.store.pending.bind(h.store);
  vi.spyOn(h.store, "pending").mockImplementationOnce(async () => {
    await gate.promise;
    return pending();
  });
  const gone = h.c.onProcessGone();
  await new Promise((resolve) => setTimeout(resolve, 0));
  await h.c.onWebMessage(needBytesB);
  gate.resolve();
  await gone;
  h.sent.length = 0;
  await h.c.onWebMessage(ready);

  expect(h.notified).toEqual([]);
  expect(h.sent.filter((m) => m.type === "notice")).toHaveLength(1);
  warn.mockRestore();
});

it("clears the reload guard when the page could not load the saved copy", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  await h.c.onWebMessage(ready);
  expect(h.fs.files.has("restoring.json")).toBe(true);
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);

  await h.c.onWebMessage({
    v: 1,
    type: "loaded",
    fingerprint: sha(A),
    ok: false,
    reason: "unzip",
  });

  expect(h.fs.files.has("restoring.json")).toBe(false);
  warn.mockRestore();
});

// The flow that words a restore's outcome and decides the reload (`createBackupFlows`) over the real store; the
// restore's own steps are scripted and the backup half is a stub.
function realRestoreFlow(h: Harness, run: () => Promise<"restored">) {
  const flows = createBackupFlows({
    backup: { run: async () => ({ status: "cancelled" }) },
    restore: { run },
    notify: (text) => h.notified.push(text),
    alert: (text) => h.notified.push(text),
  });
  h.flows.restore.mockImplementation(flows.restore);
}

it("puts the page back on the previous fog when a restore fails after the page was served its staged copy", async () => {
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const gate = deferred<void>();
  realRestoreFlow(h, async () => {
    await h.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
    await gate.promise;
    await h.store.discardPending();
    throw new RestoreFailedAfterStagingError(new Error("replace failed"));
  });
  const restoring = h.c.onWebMessage({ v: 1, type: "restore" });
  await vi.waitFor(async () => expect(await h.store.pending()).not.toBeNull());
  await h.c.onProcessGone();
  await h.c.onWebMessage(ready);
  expect(h.sent.at(-1)).toMatchObject({ type: "reload", fingerprint: sha(B) });
  const mounts = h.remounts.count;

  gate.resolve();
  await restoring;
  expect(h.remounts.count).toBe(mounts + 1);
  h.sent.length = 0;
  await h.c.onWebMessage(ready);

  expect(h.sent.at(-1)).toMatchObject({ type: "reload", fingerprint: sha(A) });
  expect(h.notified.filter((t) => t === COPY.restoreFailed)).toHaveLength(1);
  expect(await h.store.pending()).toBeNull();
  warn.mockRestore();
});

it("leaves the page alone when a restore fails before it staged anything", async () => {
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const mounts = h.remounts.count;
  realRestoreFlow(h, async () => {
    throw new Error("could not copy the backup");
  });

  await h.c.onWebMessage({ v: 1, type: "restore" });

  expect(h.remounts.count).toBe(mounts);
  expect(h.notified.filter((t) => t === COPY.restoreFailed)).toHaveLength(1);
  warn.mockRestore();
});

it("reloads the page once, with no failure notice, after a restore that succeeded", async () => {
  const h = createHarness();
  await h.c.start();
  const mounts = h.remounts.count;
  realRestoreFlow(h, async () => "restored");

  await h.c.onWebMessage({ v: 1, type: "restore" });

  expect(h.remounts.count).toBe(mounts + 1);
  expect(h.notified).toEqual([COPY.restoreDone]);
});

it("a verdict on the saved fog while a restore runs still clears the reload guard", async () => {
  const h = createHarness();
  await saveToStore(h.store, aSrc, "a.zip");
  await h.c.start();
  const gate = deferred<boolean>();
  h.flows.restore.mockImplementation(() => gate.promise);
  const restoring = h.c.onWebMessage({ v: 1, type: "restore" });

  await h.c.onProcessGone();
  await h.c.onWebMessage(ready);
  expect(h.fs.files.has("restoring.json")).toBe(true);
  await h.c.onWebMessage({ v: 1, type: "loaded", fingerprint: sha(A), ok: true, tiles: 1 });

  expect(h.fs.files.has("restoring.json")).toBe(false);
  gate.resolve(false);
  await restoring;
});

// The page dies while something else is ending the import: every number of microtasks apart, in both orders, from
// before the other has started on it until after it is done.
const STEPS = Array.from({ length: 41 }, (_, k) => k);

async function apart(k: number, first: () => Promise<void>, second: () => Promise<void>) {
  const one = first();
  for (let i = 0; i < k; i++) await null;
  await Promise.all([one, second()]);
}

async function outcome(h: Harness) {
  await h.c.onWebMessage(ready); // shows a queued notice
  const saved = await h.store.current();
  return {
    saved: saved?.name,
    zip: saved ? h.fs.files.get(`${saved.sha256}.zip`) : undefined,
    pending: h.fs.files.has("pending.json"),
    busy: h.busy.at(-1),
    said: [...h.notified, ...noNotice(h).map((m) => (m.type === "notice" ? m.text : ""))],
  };
}

const keptA = { saved: "a.zip", zip: A, pending: false, busy: false };
const keptB = { saved: "b.zip", zip: B, pending: false, busy: false };
const badB: WebToNative = {
  v: 1,
  type: "loaded",
  fingerprint: sha(B),
  ok: false,
  reason: "noTiles",
};

it.each([
  ["a good verdict", loadedB, { ...keptB, said: [] }],
  ["a bad verdict", badB, { ...keptA, said: [COPY.notABackup] }],
  ["a damaged verdict", { ...loadedB, corrupt: 1 }, { ...keptA, said: [COPY.damagedTiles(1)] }],
  // the copy is gone: the next `ready` finds no pending.json
  ["a missing copy", ready, { ...keptA, said: [COPY.importFailed] }],
] as const)("leaves %s to end the import when the page dies after it", async (_w, msg, want) => {
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  for (const k of STEPS) {
    const h = await savedThenImportingB();
    if (msg === ready) h.fs.files.delete("pending.json");
    h.sent.length = 0;
    let endedBeforeDeath = false;
    await apart(
      k,
      () => h.c.onWebMessage(msg),
      () => {
        endedBeforeDeath = h.busy.at(-1) === false;
        return h.c.onProcessGone();
      },
    );
    expect({ k, ...(await outcome(h)) }).toEqual({ k, ...want });
    if (k === STEPS.length - 1) expect(endedBeforeDeath).toBe(true);
  }
  vi.restoreAllMocks();
});

it.each([
  ["a good verdict", loadedB],
  ["a bad verdict", badB],
  ["a damaged verdict", { ...loadedB, corrupt: 1 }],
  ["a missing copy", ready],
] as const)("ends the import once when the page dies before %s", async (_w, msg) => {
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  for (const k of STEPS) {
    const h = await savedThenImportingB();
    if (msg === ready) h.fs.files.delete("pending.json");
    await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
    h.sent.length = 0;
    await apart(
      k,
      () => h.c.onProcessGone(),
      () => h.c.onWebMessage(msg),
    );
    expect({ k, ...(await outcome(h)) }).toEqual({ k, ...keptA, said: [COPY.importFailed] });
    // dropped with the import the death ended: its cached copy goes, and it is not taken
    expect(h.released.filter((u) => u === cSrc)).toHaveLength(1);
  }
  vi.restoreAllMocks();
});

it.each([
  ["a good verdict", "promotePending", loadedB, "b.zip"],
  ["a bad verdict", "discardPending", badB, "a.zip"],
  ["a missing copy", "discardPending", ready, "a.zip"],
] as const)(
  "takes a share queued behind %s once, though the page dies",
  async (_w, held, msg, saved) => {
    vi.spyOn(console, "warn").mockImplementation(() => undefined);
    const h = await savedThenImportingB();
    if (msg === ready) h.fs.files.delete("pending.json");
    const gate = deferred<void>();
    const real = h.store[held].bind(h.store);
    vi.spyOn(h.store, held).mockImplementationOnce(async () => {
      await gate.promise;
      await real();
    });
    h.confirmReplace.mockClear();

    const ending = h.c.onWebMessage(msg);
    await new Promise((resolve) => setTimeout(resolve, 0));
    await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
    await h.c.onProcessGone();
    expect(h.released).not.toContain(cSrc);
    gate.resolve();
    await ending;

    expect(h.confirmReplace).toHaveBeenCalledTimes(1);
    expect((await h.store.pending())?.name).toBe("c.zip");
    expect((await h.store.current())?.name).toBe(saved);
    expect(h.released.filter((u) => u === cSrc)).toHaveLength(1);
    vi.restoreAllMocks();
  },
);

it("drops nothing when the import ends while the dead page's copy is being read", async () => {
  const h = await savedThenImportingB();
  await h.c.onIncoming({ uri: cSrc, name: "c.zip" });
  const gate = deferred<void>();
  const pending = h.store.pending.bind(h.store);
  vi.spyOn(h.store, "pending").mockImplementationOnce(async () => {
    const read = await pending();
    await gate.promise;
    return read;
  });
  h.sent.length = 0;

  const gone = h.c.onProcessGone();
  await new Promise((resolve) => setTimeout(resolve, 0));
  await h.c.onWebMessage(loadedB);
  gate.resolve();
  await gone;

  expect((await h.store.pending())?.name).toBe("c.zip");
  expect((await h.store.current())?.name).toBe("b.zip");
  expect(h.notified).toEqual([]);
  await h.c.onWebMessage(ready);
  expect(noNotice(h)).toEqual([]);
  vi.restoreAllMocks();
});

it("says once that a copy is gone when the page dies as it is dropped and cannot be read", async () => {
  const h = await savedThenImportingB();
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  h.fs.files.delete("pending.json");
  const gate = deferred<void>();
  const discard = h.store.discardPending.bind(h.store);
  vi.spyOn(h.store, "discardPending").mockImplementationOnce(async () => {
    await gate.promise;
    await discard();
  });
  h.sent.length = 0;

  const ending = h.c.onWebMessage(ready);
  await new Promise((resolve) => setTimeout(resolve, 0));
  vi.spyOn(h.store, "pending").mockRejectedValueOnce(new Error("path detail"));
  await h.c.onProcessGone();
  gate.resolve();
  await ending;
  vi.restoreAllMocks();

  expect(await outcome(h)).toEqual({ ...keptA, said: [COPY.importFailed] });
});

it("sends a reloaded page its copy while the verdict on the dead one is still saving it", async () => {
  const h = await savedThenImportingB();
  const saving = deferred<void>();
  const promote = h.store.promotePending.bind(h.store);
  vi.spyOn(h.store, "promotePending").mockImplementationOnce(async () => {
    await saving.promise;
    await promote();
  });
  const verdict = h.c.onWebMessage(loadedB);
  await new Promise((resolve) => setTimeout(resolve, 0));
  await h.c.onProcessGone();
  h.sent.length = 0;
  await h.c.onWebMessage(ready);
  expect(h.sent.find((m) => m.type === "reload")).toMatchObject({ role: "pending" });

  // The request's first read of the store is before the promote; a second one would be after it.
  let reads = 0;
  for (const name of ["current", "pending"] as const) {
    const read = h.store[name].bind(h.store);
    vi.spyOn(h.store, name).mockImplementation(async () => {
      if (++reads === 2) {
        saving.resolve();
        await verdict;
      }
      return read();
    });
  }
  await h.c.onWebMessage(needBytesB);

  expect(chunks(h)).toBe(1);
  expect(h.notified).toEqual([]);
  saving.resolve();
  await verdict;
  vi.restoreAllMocks();
});
