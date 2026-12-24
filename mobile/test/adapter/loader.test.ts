import { createHash } from "node:crypto";
import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { encodeBase64 } from "../../src/bridge/base64.js";
import type { FogCache } from "../../web-adapter/fogCache.js";
import type { AssignFiles, LoadOutcome, OutcomeHooks } from "../../web-adapter/loader.js";
import { installOutcomeHooks, loadCopy } from "../../web-adapter/loader.js";
import { createSession, type SessionDeps } from "../../web-adapter/session.js";
import type { Status } from "../../web-adapter/status.js";
import {
  backupWithDamagedTiles,
  makeBackup,
  notABackup,
  STANDARD_EXTRAS,
  STANDARD_TILES,
  standardBackup,
} from "../fixtures/make-backup.js";
import { installFakeUpstream } from "./support/fakeUpstream.js";
import { loadUpstreamDom } from "./support/upstreamDom.js";

let zipInput: HTMLInputElement;
let hooks: OutcomeHooks;

const assignFiles: AssignFiles = (input, file) =>
  Object.defineProperty(input, "files", {
    value: Object.assign([], { 0: file, length: 1 }),
    configurable: true,
  });

const load = (bytes: Uint8Array) => loadCopy(bytes, "fog.zip", { zipInput, hooks, assignFiles });

beforeEach(() => {
  loadUpstreamDom(document);
  installFakeUpstream(window, document);
  zipInput = document.getElementById("zip") as HTMLInputElement;
  hooks = installOutcomeHooks(window);
});

afterEach(() => {
  vi.useRealTimers();
});

it("RF4: reports ok and the tile count for the standard backup", async () =>
  expect(await load(standardBackup())).toEqual({ ok: true, tiles: 2 }));

it("reports noTiles for a zip without tiles", async () =>
  expect(await load(notABackup())).toEqual({ ok: false, reason: "noTiles" }));

it("a good backup carries no corrupt count", async () => {
  const outcome = await load(standardBackup());
  expect(outcome).toEqual({ ok: true, tiles: 2 });
  expect(outcome).not.toHaveProperty("corrupt");
});

it("does not call a plain file named like a tile id damaged", async () => {
  const bytes = makeBackup(STANDARD_TILES, {
    ...STANDARD_EXTRAS,
    "Sync/Snapshot": new TextEncoder().encode("junk"),
  });
  expect(await load(bytes)).toEqual({ ok: true, tiles: 2 });
});

it("counts damaged tile files beside the tiles that decoded", async () =>
  expect(await load(backupWithDamagedTiles(3))).toEqual({ ok: true, tiles: 2, corrupt: 3 }));

it("reports corrupt, not noTiles, when tile files are there and none decodes", async () =>
  expect(await load(backupWithDamagedTiles(2, false))).toEqual({ ok: false, reason: "corrupt" }));

it("still reports noTiles when nothing that looks like a tile is there", async () => {
  await load(backupWithDamagedTiles(2, false)); // leaves a count on the page from the load before
  hooks = installOutcomeHooks(window);
  expect(await load(notABackup())).toEqual({ ok: false, reason: "noTiles" });
});

it("treats a page that publishes no count as no damage", async () => {
  (window as unknown as Record<string, unknown>).CrossfogPage = undefined;
  expect(await load(backupWithDamagedTiles(2, false))).toEqual({ ok: false, reason: "noTiles" });
});

it("reports unzip for bytes that aren't a zip", async () =>
  expect(await load(new Uint8Array([1, 2, 3]))).toEqual({ ok: false, reason: "unzip" }));

it("reports memory when unzip runs out of memory", async () => {
  const winAny = window as unknown as Record<string, unknown>;
  (winAny.FogZip as Record<string, unknown>).unzip = () => {
    throw new RangeError("Array buffer allocation failed");
  };
  const memHooks = installOutcomeHooks(window);
  expect(
    await loadCopy(standardBackup(), "fog.zip", { zipInput, hooks: memHooks, assignFiles }),
  ).toEqual({ ok: false, reason: "memory" });
});

it("reports unknown when unzip isn't called within 30 s", async () => {
  vi.useFakeTimers();
  const clone = zipInput.cloneNode(true) as HTMLInputElement;
  zipInput.replaceWith(clone);
  zipInput = clone;
  const p = load(standardBackup());
  await vi.advanceTimersByTimeAsync(30_000);
  expect(await p).toEqual({ ok: false, reason: "unknown" });
});

it("counts only this load's tiles when defog merges loads", async () => {
  await load(standardBackup());
  expect(await load(standardBackup())).toEqual({ ok: true, tiles: 2 });
});

it("names a missing upstream global", () => {
  delete (window as { FogZip?: unknown }).FogZip;
  expect(() => installOutcomeHooks(window)).toThrow("adapter contract: FogZip.unzip missing");
});

it("names a missing FogParser.FogMap.prototype.addTile", () => {
  (window as unknown as Record<string, unknown>).FogParser = { FogMap: { prototype: {} } };
  expect(() => installOutcomeHooks(window)).toThrow(
    "adapter contract: FogParser.FogMap.prototype.addTile missing",
  );
});

// Offsets are patched into a good backup; 0xfffffff0 is past the end without being the ZIP64 marker.
const SIG_CENTRAL = 0x02014b50;
const PAST_END = 0xfffffff0;

function patched(change: (dv: DataView, central: number, eocd: number) => void): Uint8Array {
  const bytes = standardBackup();
  const dv = new DataView(bytes.buffer);
  const eocd = bytes.length - 22;
  const central = dv.getUint32(eocd + 16, true);
  expect(dv.getUint32(central, true)).toBe(SIG_CENTRAL);
  change(dv, central, eocd);
  return bytes;
}

it.each([
  [
    "central directory",
    (dv: DataView, _c: number, eocd: number) => dv.setUint32(eocd + 16, PAST_END, true),
  ],
  ["local header", (dv: DataView, c: number) => dv.setUint32(c + 42, PAST_END, true)],
])("reports corrupt, not memory, for a %s offset past the end", async (_what, change) =>
  expect(await load(patched(change))).toEqual({ ok: false, reason: "corrupt" }),
);

it("reports corrupt, not memory, for a ZIP64 record offset past the end", async () => {
  const good = standardBackup();
  const eocd = good.length - 22;
  // A ZIP64 locator goes just before the EOCD, whose saturated count sends the reader to it.
  const bytes = new Uint8Array(good.length + 20);
  bytes.set(good.subarray(0, eocd));
  bytes.set(good.subarray(eocd), eocd + 20);
  const dv = new DataView(bytes.buffer);
  dv.setUint32(eocd, 0x07064b50, true);
  dv.setBigUint64(eocd + 8, BigInt(PAST_END), true);
  dv.setUint16(eocd + 20 + 10, 0xffff, true);
  expect(await load(bytes)).toEqual({ ok: false, reason: "corrupt" });
});

it("reports memory when the inflater throws a RangeError", async () => {
  // Method 8 in the first central entry sends it to the inflater.
  const bytes = patched((dv, central) => dv.setUint16(central + 10, 8, true));
  const winAny = window as unknown as { pako: { inflateRaw(data: Uint8Array): Uint8Array } };
  winAny.pako.inflateRaw = () => {
    throw new RangeError("Array buffer allocation failed");
  };
  expect(await load(bytes)).toEqual({ ok: false, reason: "memory" });
});

it("still loads when an entry claims more data than the file holds", async () => {
  const bytes = patched((dv, central) => dv.setUint32(central + 20, PAST_END, true));
  expect(await load(bytes)).toEqual({ ok: true, tiles: 2 });
});

it("counts an entry whose data starts past the end as damaged and loads the other", async () => {
  // The longest extra field in the second tile's local header puts its data past the end.
  const bytes = patched((dv, central) => {
    const second = central + 46 + dv.getUint16(central + 28, true);
    dv.setUint16(dv.getUint32(second + 42, true) + 28, 0xffff, true);
  });
  expect(await load(bytes)).toEqual({ ok: true, tiles: 1, corrupt: 1 });
});

it("still returns the entries when the directory claims more than it holds", async () => {
  const bytes = patched((dv, _c, eocd) => dv.setUint16(eocd + 10, 1000, true));
  expect(await load(bytes)).toEqual({ ok: true, tiles: 2 });
});

// The second directory entry of the standard backup.
const second = (dv: DataView, central: number) => central + 46 + dv.getUint16(central + 28, true);

it.each([
  ["the second directory entry", (dv: DataView, c: number) => dv.setUint32(second(dv, c), 0, true)],
  [
    "a local header",
    (dv: DataView, c: number) => dv.setUint32(dv.getUint32(second(dv, c) + 42, true), 0, true),
  ],
])("refuses the whole backup for a wrong signature in %s", async (_what, change) =>
  expect(await load(patched(change))).toEqual({ ok: false, reason: "corrupt" }),
);

it("loads every entry when the directory claims fewer than it holds", async () => {
  const bytes = patched((dv, _c, eocd) => dv.setUint16(eocd + 10, 1, true));
  expect(await load(bytes)).toEqual({ ok: true, tiles: 2 });
});

const pakoOf = () =>
  (window as unknown as { pako: { inflateRaw(data: Uint8Array): Uint8Array | undefined } }).pako;

// The first entry's data: after its local header, which has no extra field.
const firstData = (dv: DataView, central: number) =>
  dv.getUint32(central + 42, true) + 30 + dv.getUint16(central + 28, true);

it.each([
  ["an unknown method", 99, undefined],
  ["a damaged deflate stream", 8, undefined],
  ["a stream cut short", 8, () => undefined],
])("counts a tile with %s and loads the other", async (_what, method, inflateRaw) => {
  if (inflateRaw) pakoOf().inflateRaw = inflateRaw;
  const bytes = patched((dv, central) => {
    dv.setUint16(central + 10, method, true);
    // 0x07 opens a final block of the reserved type, which the inflater throws on
    if (method === 8) dv.setUint8(firstData(dv, central), 0x07);
  });
  expect(await load(bytes)).toEqual({ ok: true, tiles: 1, corrupt: 1 });
});

it("counts nothing for an unreadable file that is no tile", async () => {
  // the directory entry after the two tiles is the first extra, a plain file
  const bytes = patched((dv, central) => {
    const third = second(dv, second(dv, central));
    dv.setUint16(third + 10, 99, true);
  });
  expect(await load(bytes)).toEqual({ ok: true, tiles: 2 });
});

it("reports unknown, not a wrong file, for a fault of our own, and logs its class only", async () => {
  const warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  pakoOf().inflateRaw = () => {
    throw new ReferenceError("Sync/secret-name is not defined");
  };
  const bytes = patched((dv, central) => dv.setUint16(central + 10, 8, true));
  expect(await load(bytes)).toEqual({ ok: false, reason: "unknown" });
  expect(warn.mock.calls).toEqual([["crossfog: zip not opened", "ReferenceError"]]);
  warn.mockRestore();
});

it("does not forward a reason unzip.ts does not give", async () => {
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  (window as unknown as { FogZip: { unzip(): never } }).FogZip.unzip = () => {
    throw Object.assign(new Error("x"), { reason: "bad-id" });
  };
  hooks = installOutcomeHooks(window);
  expect(await load(standardBackup())).toEqual({ ok: false, reason: "unknown" });
  vi.restoreAllMocks();
});

const fiveTiles = () =>
  makeBackup([0, 1, 2, 3, 4].map((x) => ({ x, y: 256, blocks: [{ bx: 0, by: 0, fill: 0xff }] })));

function outOfMemoryOnThirdTile(): void {
  const pako = (window as unknown as { pako: { inflate(data: Uint8Array): Uint8Array } }).pako;
  const { inflate } = pako;
  let calls = 0;
  pako.inflate = (data) => {
    if (++calls === 3) throw new RangeError("Array buffer allocation failed");
    return inflate(data);
  };
}

it("reports memory, not a success with damage, for a RangeError on the third of five tiles", async () => {
  outOfMemoryOnThirdTile();
  expect(await load(fiveTiles())).toEqual({ ok: false, reason: "memory" });
});

it("does not cache a copy that ran out of memory on the way", async () => {
  outOfMemoryOnThirdTile();
  const bytes = fiveTiles();
  const fingerprint = createHash("sha256").update(bytes).digest("hex");
  const sent: unknown[] = [];
  const putOnly = vi.fn(async () => {});
  const session = createSession({
    send: (m: unknown) => sent.push(m),
    cache: { get: async () => null, putOnly } as unknown as FogCache,
    status: { showProgress() {}, showSaved() {}, showRetry() {} } as unknown as Status,
    load: (b: Uint8Array, name: string): Promise<LoadOutcome> =>
      loadCopy(b, name, { zipInput, hooks, assignFiles }),
    sha256Hex: async (b: Uint8Array) => createHash("sha256").update(b).digest("hex"),
  } as unknown as SessionDeps);
  const copy = { name: "fog.zip", savedAt: "2026-01-01T00:00:00.000Z", size: bytes.length };
  await session.onMessage({ v: 1, type: "reload", fingerprint, role: "pending", ...copy });
  const data = encodeBase64(bytes);
  await session.onMessage({ v: 1, type: "chunk", fingerprint, index: 0, total: 1, data });

  expect(sent.at(-1)).toEqual({ v: 1, type: "loaded", fingerprint, ok: false, reason: "memory" });
  expect(putOnly).not.toHaveBeenCalled();
});

it.each([
  [new RangeError("x"), "memory"],
  [new Error("x"), "unknown"],
])("reads at the timeout what stopped a file that could not be read (%s)", async (e, reason) => {
  vi.useFakeTimers();
  const assign: AssignFiles = (input) =>
    Object.defineProperty(input, "files", {
      value: [{ arrayBuffer: async () => Promise.reject(e) }],
      configurable: true,
    });
  const outcome = loadCopy(standardBackup(), "fog.zip", { zipInput, hooks, assignFiles: assign });
  await vi.advanceTimersByTimeAsync(30_000);
  expect(await outcome).toEqual({ ok: false, reason });
});

it("takes no other value of failed for a failure", async () => {
  const page = (window as unknown as { CrossfogPage: { lastImport: object } }).CrossfogPage;
  page.lastImport = Object.defineProperty({ corrupt: 0 }, "failed", {
    get: () => "Sync/name",
    set() {},
  });
  expect(await load(standardBackup())).toEqual({ ok: true, tiles: 2 });
});

it("leaves no timer behind a hand-over that threw, to end the next load", async () => {
  vi.useFakeTimers();
  const thrown: AssignFiles = () => {
    throw new Error("no DataTransfer");
  };
  expect(() =>
    loadCopy(standardBackup(), "fog.zip", { zipInput, hooks, assignFiles: thrown }),
  ).toThrow("no DataTransfer");

  await vi.advanceTimersByTimeAsync(10_000);
  // an input nothing listens to: the load ends only by its own timeout
  let outcome: LoadOutcome | null = null;
  void loadCopy(standardBackup(), "fog.zip", {
    zipInput: document.createElement("input"),
    hooks,
    assignFiles,
  }).then((o) => {
    outcome = o;
  });
  await vi.advanceTimersByTimeAsync(20_000);
  expect(outcome).toBeNull();
  await vi.advanceTimersByTimeAsync(10_000);
  expect(outcome).toEqual({ ok: false, reason: "unknown" });
});

it("leaves no timer behind a finished load, to end a later one", async () => {
  vi.useFakeTimers();
  const first = load(standardBackup());
  await vi.advanceTimersByTimeAsync(10_000);
  expect(await first).toMatchObject({ ok: true });

  let outcome: LoadOutcome | null = null;
  void loadCopy(standardBackup(), "fog.zip", {
    zipInput: document.createElement("input"),
    hooks,
    assignFiles,
  }).then((o) => {
    outcome = o;
  });
  await vi.advanceTimersByTimeAsync(20_000);
  expect(outcome).toBeNull();
  await vi.advanceTimersByTimeAsync(10_000);
  expect(outcome).toEqual({ ok: false, reason: "unknown" });
});

// Loads a good backup whose bytes the page has only after `ms`, so its unzip is called that late.
function loadArrivingAfter(ms: number): Promise<LoadOutcome> {
  const arrayBuffer = () =>
    new Promise((resolve) =>
      setTimeout(() => resolve(new Uint8Array(standardBackup()).buffer), ms),
    );
  const slow: AssignFiles = (input) =>
    Object.defineProperty(input, "files", { value: [{ arrayBuffer }], configurable: true });
  return loadCopy(standardBackup(), "fog.zip", { zipInput, hooks, assignFiles: slow });
}

type Unzip = (buf: ArrayBuffer) => unknown[];

// Puts a stand-in for the page's own unzip under the hooks.
function unzipWith(standIn: (real: Unzip, buf: ArrayBuffer) => unknown[]): void {
  const zip = (window as unknown as { FogZip: { unzip: Unzip } }).FogZip;
  const real = zip.unzip;
  zip.unzip = (buf) => standIn(real, buf);
  hooks = installOutcomeHooks(window);
}

// The page is held by the unzip, so its timers only come due; advancing them inside it is the worst order.
const holdPage = () => vi.advanceTimersByTime(31_000);

it("takes a backup that needs over 30 s to unzip", async () => {
  vi.useFakeTimers();
  unzipWith((real, buf) => {
    holdPage();
    return real(buf);
  });
  const outcome = load(standardBackup());
  await vi.advanceTimersByTimeAsync(0);
  expect(await outcome).toEqual({ ok: true, tiles: 2 });
  expect(vi.getTimerCount()).toBe(0);
});

it("says what an unzip that throws after 30 s threw", async () => {
  vi.useFakeTimers();
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
  unzipWith(() => {
    holdPage();
    throw new RangeError("Array buffer allocation failed");
  });
  const outcome = load(standardBackup());
  await vi.advanceTimersByTimeAsync(0);
  expect(await outcome).toEqual({ ok: false, reason: "memory" });
  expect(vi.getTimerCount()).toBe(0);
  vi.restoreAllMocks();
});

// A page that unzips twice in one load; the next load is armed as soon as that one ends, so before the second
// unzip's outcome comes.
function afterTwoUnzips(next: () => Promise<LoadOutcome>) {
  const zip = (window as unknown as { FogZip: { unzip: Unzip } }).FogZip;
  const again = (buf: ArrayBuffer) => zip.unzip(buf);
  const page = document.createElement("input");
  page.addEventListener("change", () => {
    again(new Uint8Array(notABackup()).buffer);
    again(new Uint8Array(notABackup()).buffer);
  });
  const first = loadCopy(notABackup(), "fog.zip", { zipInput: page, hooks, assignFiles });
  return { first, second: first.then(next) };
}

it("lets a second unzip in one load end neither that load twice nor the next one", async () => {
  vi.useFakeTimers();
  const { first, second } = afterTwoUnzips(() => loadArrivingAfter(100));
  await vi.advanceTimersByTimeAsync(30_000);
  expect(await first).toEqual({ ok: false, reason: "noTiles" });
  expect(await second).toEqual({ ok: true, tiles: 2 });
});

it("lets a second unzip in one load leave the next one its 30 s, no less and no more", async () => {
  vi.useFakeTimers();
  const deaf = { zipInput: document.createElement("input"), hooks, assignFiles };
  const { first, second } = afterTwoUnzips(() => loadCopy(standardBackup(), "fog.zip", deaf));
  let outcome: LoadOutcome | null = null;
  void second.then((o) => {
    outcome = o;
  });
  await vi.advanceTimersByTimeAsync(29_999);
  expect(await first).toEqual({ ok: false, reason: "noTiles" });
  expect(outcome).toBeNull();
  await vi.advanceTimersByTimeAsync(1);
  expect(outcome).toEqual({ ok: false, reason: "unknown" });
});

it("gives each of three loads started together its own outcome", async () => {
  const outcomes = [load(notABackup()), load(standardBackup()), load(backupWithDamagedTiles(1))];
  expect(await Promise.all(outcomes)).toEqual([
    { ok: false, reason: "noTiles" },
    { ok: true, tiles: 2 },
    { ok: true, tiles: 2, corrupt: 1 },
  ]);
});

it("gives a load its own 30 s when the one before it never reached unzip", async () => {
  vi.useFakeTimers();
  const deaf = { zipInput: document.createElement("input"), hooks, assignFiles };
  const first = loadCopy(standardBackup(), "fog.zip", deaf);
  await vi.advanceTimersByTimeAsync(20_000);
  const second = loadArrivingAfter(29_900);
  // its turn comes when the first one ends, at 30 s, and its bytes just inside 30 s from there
  await vi.advanceTimersByTimeAsync(10_000);
  expect(await first).toEqual({ ok: false, reason: "unknown" });
  await vi.advanceTimersByTimeAsync(30_000);
  expect(await second).toEqual({ ok: true, tiles: 2 });
});
