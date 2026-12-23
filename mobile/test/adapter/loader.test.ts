import { afterEach, beforeEach, expect, it, vi } from "vitest";
import type { AssignFiles, OutcomeHooks } from "../../web-adapter/loader.js";
import { installOutcomeHooks, loadCopy } from "../../web-adapter/loader.js";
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
