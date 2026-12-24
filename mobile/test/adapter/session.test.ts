import { createHash } from "node:crypto";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { encodeBase64 } from "../../src/bridge/base64.js";
import type { NativeToWeb, WebToNative } from "../../src/bridge/protocol.js";
import type { FogCache } from "../../web-adapter/fogCache.js";
import type { LoadOutcome } from "../../web-adapter/loader.js";
import type { PageApi } from "../../web-adapter/pageApi.js";
import { createSession, createStatusActions, type SessionDeps } from "../../web-adapter/session.js";
import type { Status } from "../../web-adapter/status.js";

// the receiver is not a session dependency: a throw while the chunks are joined is put in through the module
const joining = vi.hoisted(() => ({ fault: null as Error | null }));
vi.mock("../../web-adapter/receive.js", async (original) => {
  const real = await original<typeof import("../../web-adapter/receive.js")>();
  return {
    createReceiver: (...args: Parameters<typeof real.createReceiver>) => {
      const receiver = real.createReceiver(...args);
      return {
        accept: async (chunk: Parameters<typeof receiver.accept>[0]) => {
          if (joining.fault) throw joining.fault;
          return receiver.accept(chunk);
        },
      };
    },
  };
});

async function sha256Hex(bytes: Uint8Array): Promise<string> {
  return createHash("sha256").update(bytes).digest("hex");
}

const bytes = new Uint8Array([1, 2, 3, 4, 5]);
const fp = await sha256Hex(bytes);
const name = "fog.zip";
const savedAt = "2026-09-28T12:00:00.000Z";
const size = bytes.length;

function chunkMessages(b: Uint8Array, fp: string): NativeToWeb[] {
  return [{ v: 1, type: "chunk", fingerprint: fp, index: 0, total: 1, data: encodeBase64(b) }];
}

function makeCache(data: Map<string, Uint8Array> = new Map()): FogCache {
  const store = new Map(data);
  return {
    get: async (k) => store.get(k) ?? null,
    putOnly: async (k, v) => {
      store.clear();
      store.set(k, v);
    },
    clearAll: async () => store.clear(),
    getReveal: async () => null,
    putReveal: async () => {},
    deleteReveal: async () => {},
    revealIds: async () => [],
  };
}

function makeStatus(): Status & { calls: unknown[][] } {
  const calls: unknown[][] = [];
  const rec =
    (method: string) =>
    (...args: unknown[]) => {
      calls.push([method, ...args]);
    };
  return {
    calls,
    showSaved: rec("showSaved") as Status["showSaved"],
    showProgress: rec("showProgress") as Status["showProgress"],
    showRetry: rec("showRetry") as Status["showRetry"],
    showNotice: rec("showNotice") as Status["showNotice"],
    hide: rec("hide") as Status["hide"],
  };
}

let sent: WebToNative[];
let cache: FogCache;
let status: Status & { calls: unknown[][] };
let loadOutcomes: LoadOutcome[];
let dispatched: NativeToWeb[];
const pageApi: PageApi = { dispatch: (m) => dispatched.push(m) };
const noSettings = { collect: () => "{}", apply: () => true };

beforeEach(() => {
  dispatched = [];
  sent = [];
  cache = makeCache();
  status = makeStatus();
  loadOutcomes = [];
});

function makeSession(loadOutcomeQueue?: LoadOutcome[]) {
  const queue = loadOutcomeQueue ?? loadOutcomes;
  return createSession({
    send: (m) => sent.push(m),
    cache,
    status,
    load: async () => queue.shift() ?? { ok: true, tiles: 2 },
    sha256Hex,
    handleBack: () => true,
    pageApi,
    settings: noSettings,
  });
}

it("createStatusActions wires all four actions to protocol messages", () => {
  const isolated: WebToNative[] = [];
  const actions = createStatusActions((m) => isolated.push(m));
  actions.update();
  actions.clear();
  actions.about();
  actions.retry();
  expect(isolated).toEqual([
    { v: 1, type: "pickBackup" },
    { v: 1, type: "clearSavedFog" },
    { v: 1, type: "openAbout" },
    { v: 1, type: "retryReload" },
  ]);
});

it("shows partial progress as chunks arrive", async () => {
  const bigBytes = new Uint8Array([1, 2, 3, 4, 5, 6]);
  const bigFp = await sha256Hex(bigBytes);
  function bigChunk(index: number): NativeToWeb {
    return {
      v: 1,
      type: "chunk",
      fingerprint: bigFp,
      index,
      total: 2,
      data: encodeBase64(bigBytes.slice(index * 3, (index + 1) * 3)),
    };
  }
  loadOutcomes = [{ ok: true, tiles: 1 }];
  const sess = makeSession();
  await sess.onMessage({
    v: 1,
    type: "reload",
    fingerprint: bigFp,
    name,
    savedAt,
    size: bigBytes.length,
    role: "current",
  });
  expect(status.calls).toContainEqual(["showProgress", 0, bigBytes.length]);
  await sess.onMessage(bigChunk(0));
  expect(status.calls).toContainEqual(["showProgress", 3, bigBytes.length]);
  await sess.onMessage(bigChunk(1));
  expect(sent).toContainEqual({ v: 1, type: "loaded", fingerprint: bigFp, ok: true, tiles: 1 });
});

it("sends exactly one retry needBytes on the first mismatch", async () => {
  const sess = makeSession();
  await sess.onMessage({
    v: 1,
    type: "reload",
    fingerprint: fp,
    name,
    savedAt,
    size,
    role: "current",
  });
  const badChunk: NativeToWeb = {
    v: 1,
    type: "chunk",
    fingerprint: fp,
    index: 0,
    total: 1,
    data: encodeBase64(new Uint8Array([9])),
  };
  await sess.onMessage(badChunk);
  expect(sent.filter((m) => m.type === "needBytes")).toHaveLength(2);
  expect(sent.filter((m) => m.type === "loaded")).toHaveLength(0);
});

it("loads a copy whose chunks arrive intact after a bad first attempt", async () => {
  const sess = makeSession();
  await sess.onMessage({
    v: 1,
    type: "reload",
    fingerprint: fp,
    name,
    savedAt,
    size,
    role: "current",
  });
  await sess.onMessage({
    v: 1,
    type: "chunk",
    fingerprint: fp,
    index: 0,
    total: 1,
    data: encodeBase64(new Uint8Array([9])),
  });
  for (const chunk of chunkMessages(bytes, fp)) await sess.onMessage(chunk);
  expect(sent).toContainEqual({ v: 1, type: "loaded", fingerprint: fp, ok: true, tiles: 2 });
  expect(sent.filter((m) => m.type === "loaded")).toHaveLength(1);
});

it("ignores a chunk that arrives with no copy being received", async () => {
  const sess = makeSession();
  for (const chunk of chunkMessages(bytes, fp)) await sess.onMessage(chunk);
  expect(sent).toEqual([]);
  expect(status.calls).toEqual([]);
});

it("first run: none empties the cache and hides the line", async () => {
  const c = makeCache(new Map([[fp, bytes]]));
  const sess = createSession({
    send: (m) => sent.push(m),
    cache: c,
    status,
    load: async () => ({ ok: true, tiles: 2 }),
    sha256Hex,
    handleBack: () => false,
    pageApi,
    settings: noSettings,
  });
  await sess.onMessage({ v: 1, type: "none" });
  expect(await c.get(fp)).toBeNull();
  expect(status.calls).toContainEqual(["hide"]);
  expect(sent).toEqual([]);
});

it("reloads from the cache without asking native", async () => {
  cache = makeCache(new Map([[fp, bytes]]));
  loadOutcomes = [{ ok: true, tiles: 2 }];
  const sess = makeSession();
  await sess.onMessage({
    v: 1,
    type: "reload",
    fingerprint: fp,
    name,
    savedAt,
    size,
    role: "current",
  });
  expect(sent).toEqual([{ v: 1, type: "loaded", fingerprint: fp, ok: true, tiles: 2 }]);
  expect(status.calls).toContainEqual(["showSaved", { name, savedAt }]);
});

it("asks for the bytes on a miss, and caches them after a good load", async () => {
  const OLD = "0".repeat(64);
  cache = makeCache(new Map([[OLD, new Uint8Array([9])]]));
  loadOutcomes = [{ ok: true, tiles: 2 }];
  const sess = makeSession();
  await sess.onMessage({
    v: 1,
    type: "reload",
    fingerprint: fp,
    name,
    savedAt,
    size,
    role: "pending",
  });
  expect(sent[0]).toEqual({ v: 1, type: "needBytes", fingerprint: fp });
  for (const chunk of chunkMessages(bytes, fp)) {
    await sess.onMessage(chunk);
  }
  expect(sent).toContainEqual({ v: 1, type: "loaded", fingerprint: fp, ok: true, tiles: 2 });
  expect(await cache.get(fp)).toEqual(bytes);
  expect(await cache.get(OLD)).toBeNull();
});

it("a failed import leaves the old cache entry alone", async () => {
  const OLD = "0".repeat(64);
  const oldBytes = new Uint8Array([9]);
  cache = makeCache(new Map([[OLD, oldBytes]]));
  loadOutcomes = [{ ok: false, reason: "noTiles" }];
  const sess = makeSession();
  await sess.onMessage({
    v: 1,
    type: "reload",
    fingerprint: fp,
    name,
    savedAt,
    size,
    role: "pending",
  });
  for (const chunk of chunkMessages(bytes, fp)) {
    await sess.onMessage(chunk);
  }
  expect(sent).toContainEqual({
    v: 1,
    type: "loaded",
    fingerprint: fp,
    ok: false,
    reason: "noTiles",
  });
  expect(await cache.get(OLD)).toEqual(oldBytes);
  expect(status.calls.map((c) => c[0])).not.toContain("showRetry");
});

it("a failed saved copy shows the retry panel", async () => {
  loadOutcomes = [{ ok: false, reason: "noTiles" }];
  cache = makeCache(new Map([[fp, bytes]]));
  const sess = makeSession();
  await sess.onMessage({
    v: 1,
    type: "reload",
    fingerprint: fp,
    name,
    savedAt,
    size,
    role: "current",
  });
  expect(status.calls).toContainEqual(["showRetry", "failed"]);
});

it("retries a checksum mismatch once, then reports checksum", async () => {
  const sess = makeSession();
  await sess.onMessage({
    v: 1,
    type: "reload",
    fingerprint: fp,
    name,
    savedAt,
    size,
    role: "current",
  });
  // wrong data triggers a checksum mismatch in the receiver
  const badChunk: NativeToWeb = {
    v: 1,
    type: "chunk",
    fingerprint: fp,
    index: 0,
    total: 1,
    data: encodeBase64(new Uint8Array([9])),
  };
  await sess.onMessage(badChunk);
  const needBytesCount = sent.filter((m) => m.type === "needBytes").length;
  expect(needBytesCount).toBeGreaterThanOrEqual(1);
  await sess.onMessage(badChunk);
  expect(sent).toContainEqual({
    v: 1,
    type: "loaded",
    fingerprint: fp,
    ok: false,
    reason: "checksum",
  });
});

it("ignores chunks for another fingerprint when active", async () => {
  const sess = makeSession();
  await sess.onMessage({
    v: 1,
    type: "reload",
    fingerprint: fp,
    name,
    savedAt,
    size,
    role: "current",
  });
  const otherFp = "c".repeat(64);
  await sess.onMessage({
    v: 1,
    type: "chunk",
    fingerprint: otherFp,
    index: 0,
    total: 1,
    data: encodeBase64(bytes),
  });
  expect(sent.filter((m) => m.type === "loaded")).toHaveLength(0);
});

it("reloadSuspended shows the suspended panel", async () => {
  const sess = makeSession();
  await sess.onMessage({ v: 1, type: "reloadSuspended", savedAt });
  expect(status.calls).toContainEqual(["showRetry", "suspended"]);
});

it("notice shows its text", async () => {
  const sess = makeSession();
  await sess.onMessage({ v: 1, type: "notice", text: "Hello!" });
  expect(status.calls).toContainEqual(["showNotice", "Hello!"]);
});

it("back reports whether the sheet closed", async () => {
  const sess = createSession({
    send: (m) => sent.push(m),
    cache,
    status,
    load: async () => ({ ok: true, tiles: 2 }),
    sha256Hex,
    handleBack: () => true,
    pageApi,
    settings: noSettings,
  });
  await sess.onMessage({ v: 1, type: "back" });
  expect(sent).toContainEqual({ v: 1, type: "back:result", handled: true });

  const sess2 = createSession({
    send: (m) => sent.push(m),
    cache,
    status,
    load: async () => ({ ok: true, tiles: 2 }),
    sha256Hex,
    handleBack: () => false,
    pageApi,
    settings: noSettings,
  });
  await sess2.onMessage({ v: 1, type: "back" });
  expect(sent).toContainEqual({ v: 1, type: "back:result", handled: false });
});

const routeId = "6f1c1a52-3f1e-4c55-9d52-0a1d6c2b7e10";
const activityId = "0b9d8c1e-7a44-4f0b-8f3e-2d5c9a6b1f77";

it.each<NativeToWeb>([
  { v: 1, type: "routeStatus", routeId, state: "onWatch" },
  { v: 1, type: "linkStatus", paired: true, reachable: true },
  { v: 1, type: "activities", items: [] },
  { v: 1, type: "track", activityId, index: 0, total: 1, points: [] },
  { v: 1, type: "trackUnavailable", activityId, reason: "notFound" },
  { v: 1, type: "unreadableActivities", count: 1 },
  { v: 1, type: "historyState", state: "keyLost" },
  { v: 1, type: "stuckReleases", count: 2 },
])("dispatches a native $type message to the page API", async (msg) => {
  const sess = makeSession();
  await sess.onMessage(msg);
  expect(dispatched).toEqual([msg]);
  expect(sent).toEqual([]);
  expect(status.calls).toEqual([]);
});

it("does not dispatch the fog messages to the page API", async () => {
  const sess = makeSession();
  await sess.onMessage({ v: 1, type: "notice", text: "Hello!" });
  await sess.onMessage({ v: 1, type: "none" });
  expect(dispatched).toEqual([]);
});

it("ignores a message type it does not know", async () => {
  const sess = makeSession();
  await sess.onMessage({ v: 1, type: "mystery" } as unknown as NativeToWeb);
  expect(dispatched).toEqual([]);
  expect(sent).toEqual([]);
  expect(status.calls).toEqual([]);
});

it("answers needSettings with the page's settings", async () => {
  const sess = createSession({
    send: (m) => sent.push(m),
    cache,
    status,
    load: async () => ({ ok: true, tiles: 2 }),
    sha256Hex,
    handleBack: () => false,
    pageApi,
    settings: { collect: () => '{"f2m_units":"metric"}', apply: () => true },
  });
  await sess.onMessage({ v: 1, type: "needSettings" });
  expect(sent).toEqual([{ v: 1, type: "settings", json: '{"f2m_units":"metric"}' }]);
});

it("applies settings first and confirms after", async () => {
  const order: string[] = [];
  const sess = createSession({
    send: (m) => {
      order.push(m.type);
      sent.push(m);
    },
    cache,
    status,
    load: async () => ({ ok: true, tiles: 2 }),
    sha256Hex,
    handleBack: () => false,
    pageApi,
    settings: {
      collect: () => "{}",
      apply: () => {
        order.push("apply");
        return true;
      },
    },
  });
  await sess.onMessage({ v: 1, type: "applySettings", json: "{}" });
  expect(order).toEqual(["apply", "settingsApplied"]);
});

it("does not confirm settings it could not apply", async () => {
  const sess = createSession({
    send: (m) => sent.push(m),
    cache,
    status,
    load: async () => ({ ok: true, tiles: 2 }),
    sha256Hex,
    handleBack: () => false,
    pageApi,
    settings: { collect: () => "{}", apply: () => false },
  });
  await sess.onMessage({ v: 1, type: "applySettings", json: "{}" });
  expect(sent).toEqual([]);
});

it.each([
  ["pending", 2, false],
  ["pending", undefined, true],
  // a saved copy that loads with damaged tiles is the saved fog still
  ["current", 2, true],
] as const)("a %s copy with %s damaged tiles is cached: %s", async (role, corrupt, cached) => {
  cache = makeCache(new Map([["other", new Uint8Array([9])]]));
  const session = makeSession([{ ok: true, tiles: 1, ...(corrupt && { corrupt }) }]);
  await session.onMessage({ v: 1, type: "reload", fingerprint: fp, name, savedAt, size, role });
  for (const m of chunkMessages(bytes, fp)) await session.onMessage(m);

  expect(sent.at(-1)).toEqual({
    v: 1,
    type: "loaded",
    fingerprint: fp,
    ok: true,
    tiles: 1,
    ...(corrupt && { corrupt }),
  });
  expect((await cache.get(fp)) !== null).toBe(cached);
  expect((await cache.get("other")) !== null).toBe(!cached);
});

describe("a failure on the way ends the import with one verdict", () => {
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  beforeEach(() => {
    joining.fault = null;
    warn.mockClear();
  });

  type Role = "current" | "pending";
  const reload = (role: Role = "pending"): NativeToWeb => ({
    v: 1,
    type: "reload",
    fingerprint: fp,
    name,
    savedAt,
    size,
    role,
  });
  const lastChunk = () => chunkMessages(bytes, fp)[0] as NativeToWeb;
  const corrupted = (): NativeToWeb => chunkMessages(new Uint8Array([9]), fp)[0] as NativeToWeb;
  const verdicts = () => sent.filter((m) => m.type === "loaded");
  const retries = () => status.calls.filter((c) => c[0] === "showRetry");
  const boom = () => new TypeError("Sync/secret-name");

  function session(over: Partial<SessionDeps> = {}) {
    return createSession({
      send: (m) => sent.push(m),
      cache,
      status,
      load: async () => ({ ok: true, tiles: 2 }),
      sha256Hex,
      handleBack: () => true,
      pageApi,
      settings: noSettings,
      ...over,
    });
  }
  const failed = (reason: "memory" | "unknown") => ({
    v: 1,
    type: "loaded",
    fingerprint: fp,
    ok: false,
    reason,
  });
  const LOAD = "crossfog: load failed";
  const logged = (...lines: [string, string][]) => expect(warn.mock.calls).toEqual(lines);

  it.each<[string, () => Partial<SessionDeps>, "memory" | "unknown", string]>([
    [
      "while the chunks are joined",
      () => {
        joining.fault = new RangeError("Array buffer allocation failed");
        return {};
      },
      "memory",
      "RangeError",
    ],
    [
      "while the hash is made",
      () => ({ sha256Hex: () => Promise.reject(boom()) }),
      "unknown",
      "TypeError",
    ],
    [
      "at the hand-over",
      () => ({
        load: () => {
          throw boom();
        },
      }),
      "unknown",
      "TypeError",
    ],
  ])("%s", async (_where, over, reason, kind) => {
    for (const role of ["pending", "current"] as const) {
      sent = [];
      status = makeStatus();
      const s = session(over());
      await s.onMessage(reload(role));
      await s.onMessage(lastChunk());
      // a repeat of the chunk gets no second verdict
      await s.onMessage(lastChunk());

      expect(verdicts()).toEqual([failed(reason)]);
      expect(retries()).toEqual(role === "current" ? [["showRetry", "failed"]] : []);
    }
    logged([LOAD, kind], [LOAD, kind]);
  });

  it("drops the receive state of a copy whose chunk failed", async () => {
    const chunk = (index: number, part: Uint8Array): NativeToWeb => ({
      v: 1,
      type: "chunk",
      fingerprint: fp,
      index,
      total: 2,
      data: encodeBase64(part),
    });
    const first = chunk(0, bytes.slice(0, 2));
    const second = chunk(1, bytes.slice(2));
    const s = session();
    await s.onMessage(reload());
    joining.fault = new RangeError("Array buffer allocation failed");
    await s.onMessage(first);
    joining.fault = null;

    await s.onMessage(first);
    await s.onMessage(second);

    expect(verdicts()).toEqual([failed("memory")]);
  });

  it("for a cached copy whose hand-over throws", async () => {
    cache = makeCache(new Map([[fp, bytes]]));
    const s = session({ load: () => Promise.reject(boom()) });
    await s.onMessage(reload("current"));
    expect(verdicts()).toEqual([failed("unknown")]);
    expect(retries()).toEqual([["showRetry", "failed"]]);
  });

  it("for a cache that cannot be read", async () => {
    const s = session({ cache: { ...cache, get: () => Promise.reject(boom()) } });
    await s.onMessage(reload());
    expect(verdicts()).toEqual([failed("unknown")]);
    logged([LOAD, "TypeError"]);
  });

  it("answers once when the last chunk arrives twice without waiting", async () => {
    const load = vi.fn(async (): Promise<LoadOutcome> => ({ ok: true, tiles: 2 }));
    const s = session({ load });
    await s.onMessage(reload());
    await Promise.all([s.onMessage(lastChunk()), s.onMessage(lastChunk())]);

    expect(verdicts()).toHaveLength(1);
    expect(load).toHaveBeenCalledOnce();
  });

  it("asks again once, with no verdict, when a corrupted last chunk arrives twice", async () => {
    const s = session();
    await s.onMessage(reload());
    await Promise.all([s.onMessage(corrupted()), s.onMessage(corrupted())]);

    expect(verdicts()).toEqual([]);
    expect(sent.filter((m) => m.type === "needBytes")).toHaveLength(2);
  });

  it("says nothing of a chunk that throws after its copy was replaced", async () => {
    let throwLate: (e: Error) => void = () => {};
    const s = session({
      sha256Hex: () =>
        new Promise((_resolve, reject) => {
          throwLate = reject;
        }),
    });
    await s.onMessage(reload());
    const first = s.onMessage(lastChunk());
    await s.onMessage(reload());
    throwLate(boom());
    await first;

    expect(verdicts()).toEqual([]);
    logged([LOAD, "TypeError"]);
  });

  it("keeps the newer copy when an older one's load throws late", async () => {
    let throwLate: (e: Error) => void = () => {};
    const load = vi
      .fn<SessionDeps["load"]>()
      .mockImplementationOnce(
        () =>
          new Promise((_resolve, reject) => {
            throwLate = reject;
          }),
      )
      .mockResolvedValue({ ok: true, tiles: 2 });
    const s = session({ load });
    await s.onMessage(reload());
    const first = s.onMessage(lastChunk());
    await vi.waitFor(() => expect(load).toHaveBeenCalled());
    await s.onMessage(reload());
    throwLate(boom());
    await first;
    await s.onMessage(lastChunk());

    expect(verdicts()).toEqual([
      failed("unknown"),
      { v: 1, type: "loaded", fingerprint: fp, ok: true, tiles: 2 },
    ]);
  });

  it.each(["pending", "current"] as const)(
    "sends no second verdict for a throw after a good one (%s)",
    async (role) => {
      const s = session({ cache: { ...cache, putOnly: () => Promise.reject(boom()) } });
      await s.onMessage(reload(role));
      await s.onMessage(lastChunk());

      expect(verdicts()).toEqual([{ v: 1, type: "loaded", fingerprint: fp, ok: true, tiles: 2 }]);
      expect(retries()).toEqual([]);
      logged(["crossfog: failed after the verdict", "TypeError"]);
    },
  );

  it("sends checksum once, also when something throws after it", async () => {
    status.showRetry = () => {
      throw boom();
    };
    const s = session();
    await s.onMessage(reload("current"));
    await s.onMessage(corrupted());
    await s.onMessage(corrupted());

    expect(verdicts()).toEqual([
      { v: 1, type: "loaded", fingerprint: fp, ok: false, reason: "checksum" },
    ]);
    logged(["crossfog: failed after the verdict", "TypeError"]);
  });

  it.each([
    ["current", [["showRetry", "failed"]]],
    ["pending", []],
  ] as const)("shows Retry after a second mismatch of a %s copy only", async (role, shown) => {
    const s = session();
    await s.onMessage(reload(role));
    await s.onMessage(corrupted());
    expect(retries()).toEqual([]);
    await s.onMessage(corrupted());
    expect(verdicts()).toHaveLength(1);
    expect(retries()).toEqual(shown);
  });

  it("logs any other handler that throws by class, with no verdict", async () => {
    const s = session({
      handleBack: () => {
        throw boom();
      },
    });
    await expect(s.onMessage({ v: 1, type: "back" })).resolves.toBeUndefined();

    expect(sent).toEqual([]);
    expect(warn.mock.calls).toEqual([["crossfog: message handler failed", "TypeError"]]);
  });
});
