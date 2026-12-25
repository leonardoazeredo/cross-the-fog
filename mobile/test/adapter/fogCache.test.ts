import { IDBFactory } from "fake-indexeddb";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { encodeBase64 } from "../../src/bridge/base64.js";
import { openFogCache, type RevealStamp } from "../../web-adapter/fogCache.js";
import { createSession } from "../../web-adapter/session.js";

const A = "a".repeat(64);
const B = "b".repeat(64);
const ACT = "11111111-1111-4111-8111-111111111111";
const OTHER = "22222222-2222-4222-8222-222222222222";
const a = new Uint8Array([1, 2, 3]);
const b = new Uint8Array([4, 5, 6]);

let idb: IDBFactory;
beforeEach(() => {
  idb = new IDBFactory();
});

it("misses, then hits after putOnly", async () => {
  const c = await openFogCache(idb, true);
  expect(await c.get(A)).toBeNull();
  await c.putOnly(A, a);
  expect(await c.get(A)).toEqual(a);
});

it("keeps only the latest copy", async () => {
  const c = await openFogCache(idb, true);
  await c.putOnly(A, a);
  await c.putOnly(B, b);
  expect(await c.get(A)).toBeNull();
  expect(await c.get(B)).toEqual(b);
});

it("survives being reopened", async () => {
  await (await openFogCache(idb, true)).putOnly(A, a);
  expect(await (await openFogCache(idb, true)).get(A)).toEqual(a);
});

it("clearAll empties it", async () => {
  const c = await openFogCache(idb, true);
  await c.putOnly(A, a);
  await c.clearAll();
  expect(await c.get(A)).toBeNull();
});

it("does nothing when disabled", async () => {
  const c = await openFogCache(idb, false);
  await c.putOnly(A, a);
  expect(await c.get(A)).toBeNull();
});

it("never rejects when IndexedDB is broken", async () => {
  const broken = {
    open: () => {
      throw new Error("SecurityError");
    },
  } as unknown as IDBFactory;
  const c = await openFogCache(broken, true);
  await expect(c.putOnly(A, a)).resolves.toBeUndefined();
  expect(await c.get(A)).toBeNull();
});

it("does nothing when idb is undefined", async () => {
  const c = await openFogCache(undefined, true);
  await c.putOnly(A, a);
  expect(await c.get(A)).toBeNull();
});

const stamp = (rulesVersion: number, changes: Partial<RevealStamp> = {}): RevealStamp => ({
  rulesVersion,
  rulesHash: "abc",
  endedAt: "2026-01-01T11:00:00Z",
  distanceM: 1000,
  ...changes,
});

describe("reveals", () => {
  const cells = new Int32Array([1, 2, 3, 4, 5, 6]);

  it("round-trips a reveal with its rules version", async () => {
    const c = await openFogCache(idb, true);
    expect(await c.getReveal(ACT)).toBeNull();
    await c.putReveal(ACT, stamp(3), cells);
    const got = await c.getReveal(ACT);
    expect(got).toMatchObject(stamp(3));
    expect(Array.from(new Int32Array(got?.cells ?? new ArrayBuffer(0)))).toEqual([
      1, 2, 3, 4, 5, 6,
    ]);
  });

  it("treats a record without the fingerprint fields as missing", async () => {
    const c = await openFogCache(idb, true);
    await new Promise<void>((resolve, reject) => {
      const req = idb.open("crossfog");
      req.onsuccess = () => {
        const db = req.result;
        const tx = db.transaction("reveals", "readwrite");
        tx.objectStore("reveals").put({ rulesVersion: 1, cells: new ArrayBuffer(8) }, ACT);
        tx.oncomplete = () => {
          db.close();
          resolve();
        };
        tx.onerror = () => reject(tx.error);
      };
    });
    expect(await c.getReveal(ACT)).toBeNull();
  });

  it("drops the reveals of the earlier database version and keeps the import copy", async () => {
    await new Promise<void>((resolve, reject) => {
      const req = idb.open("crossfog", 2);
      req.onupgradeneeded = () => {
        req.result.createObjectStore("copies");
        req.result.createObjectStore("reveals");
      };
      req.onsuccess = () => {
        const db = req.result;
        const tx = db.transaction(["copies", "reveals"], "readwrite");
        tx.objectStore("copies").put(a, A);
        tx.objectStore("reveals").put({ rulesVersion: 1, cells: new ArrayBuffer(8) }, ACT);
        tx.oncomplete = () => {
          db.close();
          resolve();
        };
        tx.onerror = () => reject(tx.error);
      };
    });
    const c = await openFogCache(idb, true);
    expect(await c.revealIds()).toEqual([]);
    expect(await c.get(A)).toEqual(a);
  });

  it("stores a copy, so a later change to the array does not reach the cache", async () => {
    const c = await openFogCache(idb, true);
    const mine = new Int32Array([7, 8]);
    await c.putReveal(ACT, stamp(1), mine);
    mine[0] = 99;
    const got = await c.getReveal(ACT);
    expect(Array.from(new Int32Array(got?.cells ?? new ArrayBuffer(0)))).toEqual([7, 8]);
  });

  it("stores only the cells of a view, not the buffer behind it", async () => {
    const c = await openFogCache(idb, true);
    const backing = new Int32Array([1, 2, 3, 4, 5, 6]);
    await c.putReveal(ACT, stamp(1), backing.subarray(2, 4));
    const got = await c.getReveal(ACT);
    expect(Array.from(new Int32Array(got?.cells ?? new ArrayBuffer(0)))).toEqual([3, 4]);
  });

  it("overwrites an earlier reveal of the same activity", async () => {
    const c = await openFogCache(idb, true);
    await c.putReveal(ACT, stamp(1), cells);
    await c.putReveal(ACT, stamp(2), new Int32Array([9, 9]));
    const got = await c.getReveal(ACT);
    expect(got?.rulesVersion).toBe(2);
    expect(new Int32Array(got?.cells ?? new ArrayBuffer(0)).length).toBe(2);
  });

  it("deleteReveal removes one reveal and revealIds lists the rest", async () => {
    const c = await openFogCache(idb, true);
    await c.putReveal(ACT, stamp(1), cells);
    await c.putReveal(OTHER, stamp(1), cells);
    expect((await c.revealIds()).sort()).toEqual([ACT, OTHER].sort());
    await c.deleteReveal(ACT);
    expect(await c.getReveal(ACT)).toBeNull();
    expect(await c.revealIds()).toEqual([OTHER]);
  });

  it("deleting an unknown reveal is harmless", async () => {
    const c = await openFogCache(idb, true);
    await expect(c.deleteReveal(ACT)).resolves.toBeUndefined();
  });

  it("survives being reopened", async () => {
    await (await openFogCache(idb, true)).putReveal(ACT, stamp(4), cells);
    const got = await (await openFogCache(idb, true)).getReveal(ACT);
    expect(got?.rulesVersion).toBe(4);
  });

  it("is untouched by clearAll, which belongs to the import copy", async () => {
    const c = await openFogCache(idb, true);
    await c.putOnly(A, a);
    await c.putReveal(ACT, stamp(1), cells);
    await c.clearAll();
    expect(await c.get(A)).toBeNull();
    expect(await c.revealIds()).toEqual([ACT]);
  });

  it("is untouched by putOnly, which replaces the import copy", async () => {
    const c = await openFogCache(idb, true);
    await c.putReveal(ACT, stamp(1), cells);
    await c.putOnly(A, a);
    expect(await c.revealIds()).toEqual([ACT]);
  });

  it("treats a stored record of the wrong shape as missing", async () => {
    const c = await openFogCache(idb, true);
    await new Promise<void>((resolve, reject) => {
      const req = idb.open("crossfog");
      req.onsuccess = () => {
        const db = req.result;
        const tx = db.transaction("reveals", "readwrite");
        tx.objectStore("reveals").put({ rulesVersion: 1 }, ACT);
        tx.objectStore("reveals").put({ rulesVersion: "1", cells: new ArrayBuffer(8) }, OTHER);
        tx.oncomplete = () => {
          db.close();
          resolve();
        };
        tx.onerror = () => reject(tx.error);
      };
    });
    expect(await c.getReveal(ACT)).toBeNull();
    expect(await c.getReveal(OTHER)).toBeNull();
  });

  it("does nothing when disabled", async () => {
    const c = await openFogCache(idb, false);
    await c.putReveal(ACT, stamp(1), cells);
    expect(await c.getReveal(ACT)).toBeNull();
    expect(await c.revealIds()).toEqual([]);
  });

  it("never rejects when IndexedDB is broken", async () => {
    const broken = {
      open: () => {
        throw new Error("SecurityError");
      },
    } as unknown as IDBFactory;
    const c = await openFogCache(broken, true);
    await expect(c.putReveal(ACT, stamp(1), cells)).resolves.toBeUndefined();
    expect(await c.getReveal(ACT)).toBeNull();
    expect(await c.revealIds()).toEqual([]);
  });
});

describe("upgrading a version 1 database", () => {
  function seedVersion1(factory: IDBFactory): Promise<void> {
    return new Promise((resolve, reject) => {
      const req = factory.open("crossfog", 1);
      req.onupgradeneeded = () => {
        req.result.createObjectStore("copies");
      };
      req.onsuccess = () => {
        const db = req.result;
        const tx = db.transaction("copies", "readwrite");
        tx.objectStore("copies").put(a, A);
        tx.oncomplete = () => {
          db.close();
          resolve();
        };
        tx.onerror = () => reject(tx.error);
      };
      req.onerror = () => reject(req.error);
    });
  }

  it("keeps the saved copy and adds the reveals store", async () => {
    await seedVersion1(idb);
    const c = await openFogCache(idb, true);
    expect(await c.get(A)).toEqual(a);
    await c.putReveal(ACT, stamp(1), new Int32Array([1, 2]));
    expect(await c.revealIds()).toEqual([ACT]);
  });
});

describe("an open connection that blocks the upgrade", () => {
  it("gives the no-op cache instead of waiting for it", async () => {
    const holder = await new Promise<IDBDatabase>((resolve, reject) => {
      const req = idb.open("crossfog", 2);
      req.onupgradeneeded = () => {
        req.result.createObjectStore("copies");
        req.result.createObjectStore("reveals");
      };
      req.onsuccess = () => resolve(req.result);
      req.onerror = () => reject(req.error);
    });
    const c = await openFogCache(idb, true);
    await c.putOnly(A, a);
    expect(await c.get(A)).toBeNull();
    holder.close();
    // the abandoned open finished after the holder left and closed its own connection, so the next open is not blocked
    const later = await openFogCache(idb, true);
    await later.putOnly(A, a);
    expect(await later.get(A)).toEqual(a);
  });
});

describe("an open that is slow, or never answers", () => {
  let warn: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    vi.useFakeTimers();
    warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
  });
  afterEach(() => {
    vi.useRealTimers();
    warn.mockRestore();
  });

  type Request = Record<"onsuccess" | "onerror" | "onblocked", () => void> & {
    result: unknown;
    error?: unknown;
  };
  function opening() {
    const close = vi.fn();
    const transaction = vi.fn();
    const req = { result: { close, transaction } } as unknown as Request;
    const opened = vi.fn();
    void openFogCache({ open: () => req } as unknown as IDBFactory, true).then(opened);
    return { req, close, transaction, opened };
  }

  it("goes on without a cache after the limit, logged once by a fixed name", async () => {
    const { opened, transaction } = opening();
    await vi.advanceTimersByTimeAsync(9_999);
    expect(opened).not.toHaveBeenCalled();
    await vi.advanceTimersByTimeAsync(1);
    expect(opened).toHaveBeenCalledOnce();
    const cache = opened.mock.calls[0]?.[0];
    await cache.putOnly(A, a);
    expect(await cache.get(A)).toBeNull();
    expect(transaction).not.toHaveBeenCalled();
    expect(warn.mock.calls).toEqual([["crossfog: fog cache not opened (timeout)"]]);
  });

  it("closes a late open and does nothing else with it", async () => {
    const { req, close, transaction, opened } = opening();
    await vi.advanceTimersByTimeAsync(10_000);
    req.onsuccess();
    await vi.advanceTimersByTimeAsync(0);
    expect(close).toHaveBeenCalledOnce();
    expect(transaction).not.toHaveBeenCalled();
    expect(opened).toHaveBeenCalledOnce();
    expect(warn).toHaveBeenCalledOnce();
  });

  it.each([
    ["onsuccess", 0],
    ["onerror", 1],
    ["onblocked", 1],
  ] as const)("takes %s just inside the limit and leaves no timer behind", async (on, logs) => {
    const { req, close, opened } = opening();
    await vi.advanceTimersByTimeAsync(9_999);
    req[on]();
    await vi.advanceTimersByTimeAsync(0);
    expect(opened).toHaveBeenCalledOnce();
    expect(close).not.toHaveBeenCalled();
    expect(vi.getTimerCount()).toBe(0);
    expect(warn).toHaveBeenCalledTimes(logs);
  });

  it("logs an open that errors once, by the error's name alone", async () => {
    const { req, opened } = opening();
    req.error = Object.assign(new Error("secret detail"), { name: "VersionError" });
    req.onerror();
    await vi.advanceTimersByTimeAsync(10_000);
    expect(opened).toHaveBeenCalledOnce();
    expect(warn.mock.calls).toEqual([["crossfog: fog cache not opened (VersionError)"]]);
  });

  it("logs a blocked open once, and closes it when it opens after all", async () => {
    const { req, close, transaction, opened } = opening();
    req.onblocked();
    await vi.advanceTimersByTimeAsync(0);
    expect(opened).toHaveBeenCalledOnce();
    expect(close).not.toHaveBeenCalled();
    req.onsuccess();
    await vi.advanceTimersByTimeAsync(10_000);
    expect(close).toHaveBeenCalledOnce();
    expect(transaction).not.toHaveBeenCalled();
    expect(warn.mock.calls).toEqual([["crossfog: fog cache not opened (blocked)"]]);
  });

  it("logs an open that throws once, by the error's name alone", async () => {
    const throwing = {
      open: () => {
        throw Object.assign(new Error("secret detail"), { name: "SecurityError" });
      },
    } as unknown as IDBFactory;
    await openFogCache(throwing, true);
    expect(warn.mock.calls).toEqual([["crossfog: fog cache not opened (SecurityError)"]]);
  });
});

describe("a store that fails after it opened", () => {
  type Handler = ((e?: unknown) => void) | null;
  interface StubTx {
    error: { name: string } | null;
    onabort: Handler;
    onerror: Handler;
    oncomplete: Handler;
    objectStore: () => unknown;
  }

  function stubFactory(transaction: () => StubTx): IDBFactory {
    return {
      open: () => {
        const req: { result: unknown; onsuccess: Handler } = {
          result: { transaction, close() {} },
          onsuccess: null,
        };
        queueMicrotask(() => req.onsuccess?.());
        return req;
      },
    } as unknown as IDBFactory;
  }

  const hung = Symbol("hung");
  const settles = <T>(p: Promise<T>) =>
    Promise.race([p, new Promise<symbol>((r) => setTimeout(() => r(hung), 200))]);

  function tx(req: Record<string, unknown>): StubTx {
    const t: StubTx = {
      error: { name: "AbortError" },
      onabort: null,
      onerror: null,
      oncomplete: null,
      objectStore: () => ({ get: () => req, getAllKeys: () => req }),
    };
    return t;
  }

  let warn: ReturnType<typeof vi.spyOn>;
  beforeEach(() => {
    warn = vi.spyOn(console, "warn").mockImplementation(() => {});
  });
  afterEach(() => warn.mockRestore());

  it("a transaction that aborts resolves a read to its fallback", async () => {
    const t = tx({});
    // An abort fires onabort on the transaction after the handlers are set.
    const c = await openFogCache(
      stubFactory(() => {
        queueMicrotask(() => queueMicrotask(() => t.onabort?.()));
        return t;
      }),
      true,
    );
    expect(await settles(c.get(A))).toBeNull();
    expect(await settles(c.getReveal(ACT))).toBeNull();
    expect(await settles(c.revealIds())).toEqual([]);
    expect(JSON.stringify(warn.mock.calls)).toContain("AbortError");
  });

  const writes: [string, (c: Awaited<ReturnType<typeof openFogCache>>) => Promise<void>][] = [
    ["putOnly", (c) => c.putOnly(A, a)],
    ["putReveal", (c) => c.putReveal(ACT, stamp(1), new Int32Array(0))],
    ["deleteReveal", (c) => c.deleteReveal(ACT)],
    ["clearAll", (c) => c.clearAll()],
  ];

  it.each(writes)(
    "a failed %s request logs the request's error name once, not the abort that follows",
    async (_name, call) => {
      const t = tx({});
      t.error = null; // IndexedDB sets tx.error only when the transaction aborts, after the request's error event
      t.objectStore = () => ({ put: () => ({}), clear: () => ({}), delete: () => ({}) });
      const c = await openFogCache(
        stubFactory(() => {
          queueMicrotask(() =>
            queueMicrotask(() => {
              t.onerror?.({ target: { error: { name: "ConstraintError" } } });
              t.error = { name: "AbortError" };
              t.onabort?.();
            }),
          );
          return t;
        }),
        true,
      );
      expect(await settles(call(c))).toBeUndefined();
      expect(warn).toHaveBeenCalledTimes(1);
      expect(JSON.stringify(warn.mock.calls)).toContain("ConstraintError");
      expect(JSON.stringify(warn.mock.calls)).not.toContain("AbortError");
    },
  );

  it.each(writes)(
    "a %s that aborts with no request error (a full disk) settles and logs the abort's name",
    async (_name, call) => {
      const t = tx({});
      t.error = { name: "QuotaExceededError" };
      t.objectStore = () => ({ put: () => ({}), clear: () => ({}), delete: () => ({}) });
      const c = await openFogCache(
        stubFactory(() => {
          queueMicrotask(() => queueMicrotask(() => t.onabort?.()));
          return t;
        }),
        true,
      );
      expect(await settles(call(c))).toBeUndefined();
      expect(warn).toHaveBeenCalledTimes(1);
      expect(JSON.stringify(warn.mock.calls)).toContain("QuotaExceededError");
    },
  );

  describe("a copy that is slow to read, or never read", () => {
    beforeEach(() => vi.useFakeTimers());
    afterEach(() => vi.useRealTimers());

    async function slowGet() {
      const result = vi.fn(() => a);
      const req: Record<string, unknown> = Object.defineProperty({}, "result", { get: result });
      const t = tx(req);
      const c = await openFogCache(
        stubFactory(() => t),
        true,
      );
      const got = vi.fn();
      void c.get(A).then(got);
      return { t, req, result, got };
    }

    it("gives null after the limit, logged once by a fixed name", async () => {
      const { got } = await slowGet();
      await vi.advanceTimersByTimeAsync(9_999);
      expect(got).not.toHaveBeenCalled();
      await vi.advanceTimersByTimeAsync(1);
      expect(got.mock.calls).toEqual([[null]]);
      expect(warn.mock.calls).toEqual([["crossfog: fog cache failed (timeout)"]]);
    });

    it("does nothing with an answer or an error after the limit", async () => {
      const { t, req, result, got } = await slowGet();
      await vi.advanceTimersByTimeAsync(10_000);
      (req.onsuccess as Handler)?.();
      (req.onerror as Handler)?.();
      t.onabort?.();
      await vi.advanceTimersByTimeAsync(0);
      expect(result).not.toHaveBeenCalled();
      expect(got).toHaveBeenCalledTimes(1);
      expect(warn).toHaveBeenCalledTimes(1);
    });

    it.each([
      ["an answer", "onsuccess", [[a]], 0],
      ["an error", "onerror", [[null]], 1],
    ])("takes %s just inside the limit and leaves no timer behind", async (_w, on, value, logs) => {
      const { req, got } = await slowGet();
      await vi.advanceTimersByTimeAsync(9_999);
      (req[on] as Handler)?.();
      await vi.advanceTimersByTimeAsync(0);
      expect(got.mock.calls).toEqual(value);
      expect(vi.getTimerCount()).toBe(0);
      expect(warn).toHaveBeenCalledTimes(logs);
    });

    it("lets the page ask for the bytes once and answer once, whatever the store does later", async () => {
      const req: Record<string, unknown> = { result: a };
      const c = await openFogCache(
        stubFactory(() => {
          const t = tx(req);
          t.objectStore = () => ({ get: () => req, clear: () => ({}), put: () => ({}) });
          return t;
        }),
        true,
      );
      const sent: { type: string }[] = [];
      const load = vi.fn(async () => ({ ok: true, tiles: 1 }));
      const session = createSession({
        send: (m: { type: string }) => sent.push(m),
        cache: c,
        status: { showProgress() {}, showSaved() {}, showRetry() {} },
        load,
        sha256Hex: async () => A,
      } as unknown as Parameters<typeof createSession>[0]);
      const copy = { name: "fog.zip", savedAt: "2026-01-01T00:00:00.000Z", size: a.length };
      void session.onMessage({ v: 1, type: "reload", fingerprint: A, role: "pending", ...copy });
      await vi.advanceTimersByTimeAsync(10_000);
      expect(sent).toEqual([{ v: 1, type: "needBytes", fingerprint: A }]);

      const data = encodeBase64(a);
      // not awaited: this store never ends the write of the copy either, and the verdict does not wait for it
      void session.onMessage({ v: 1, type: "chunk", fingerprint: A, index: 0, total: 1, data });
      await vi.advanceTimersByTimeAsync(0);
      (req.onsuccess as Handler)?.();
      await vi.advanceTimersByTimeAsync(10_000);
      expect(sent.map((m) => m.type)).toEqual(["needBytes", "loaded"]);
      expect(load).toHaveBeenCalledTimes(1);
    });
  });

  it("an abort after a write completed logs nothing", async () => {
    const t = tx({});
    t.objectStore = () => ({ put: () => ({}), clear: () => ({}), delete: () => ({}) });
    const c = await openFogCache(
      stubFactory(() => {
        queueMicrotask(() =>
          queueMicrotask(() => {
            t.oncomplete?.();
            t.onabort?.();
          }),
        );
        return t;
      }),
      true,
    );
    expect(await settles(c.clearAll())).toBeUndefined();
    expect(warn).not.toHaveBeenCalled();
  });

  it("a db that throws on transaction resolves to the fallback and logs the error name only", async () => {
    const c = await openFogCache(
      stubFactory(() => {
        throw Object.assign(new Error("secret detail"), { name: "InvalidStateError" });
      }),
      true,
    );
    expect(await settles(c.get(A))).toBeNull();
    expect(await settles(c.putOnly(A, a))).toBeUndefined();
    expect(warn).toHaveBeenCalled();
    const logged = JSON.stringify(warn.mock.calls);
    expect(logged).toContain("InvalidStateError");
    expect(logged).not.toContain("secret detail");
  });

  it("a throw inside a request's onsuccess resolves to the fallback", async () => {
    const req: Record<string, unknown> = {
      onsuccess: null,
      onerror: null,
      get result() {
        throw new Error("bad value");
      },
    };
    const c = await openFogCache(
      stubFactory(() => {
        queueMicrotask(() => {
          try {
            (req.onsuccess as Handler)?.();
          } catch {
            // an engine reports a handler's throw to the page, it does not reach the request's owner
          }
        });
        return tx(req);
      }),
      true,
    );
    expect(await settles(c.get(A))).toBeNull();
    expect(await settles(c.getReveal(ACT))).toBeNull();
    expect(await settles(c.revealIds())).toEqual([]);
  });

  describe("a reveal call that is never answered", () => {
    beforeEach(() => vi.useFakeTimers());
    afterEach(() => vi.useRealTimers());

    type Cache = Awaited<ReturnType<typeof openFogCache>>;

    // Every request stays open until a test answers it.
    async function silent() {
      const requests: Record<string, unknown>[] = [];
      const txs: StubTx[] = [];
      const transaction = vi.fn(() => {
        const req: Record<string, unknown> = {};
        const call = () => {
          requests.push(req);
          return req;
        };
        const t = tx(req);
        t.objectStore = () => ({
          get: call,
          getAllKeys: call,
          put: call,
          delete: call,
          clear: call,
        });
        txs.push(t);
        return t;
      });
      const c = await openFogCache(stubFactory(transaction), true);
      return { c, transaction, requests, txs };
    }

    const calls: [string, (c: Cache) => Promise<unknown>, unknown][] = [
      ["revealIds", (c) => c.revealIds(), []],
      ["getReveal", (c) => c.getReveal(ACT), null],
      ["putReveal", (c) => c.putReveal(ACT, stamp(1), new Int32Array([1, 2])), undefined],
      ["deleteReveal", (c) => c.deleteReveal(ACT), undefined],
    ];

    it.each(calls)(
      "%s gives up after the limit, and no reveal call reaches the store after it",
      async (_name, call, fallback) => {
        const { c, transaction } = await silent();
        const got = vi.fn();
        void call(c).then(got);
        await vi.advanceTimersByTimeAsync(9_999);
        expect(got).not.toHaveBeenCalled();
        await vi.advanceTimersByTimeAsync(1);
        expect(got.mock.calls).toEqual([[fallback]]);
        // no timer is advanced: a call that is off answers at once
        for (const [, next, value] of calls) expect(await next(c)).toEqual(value);
        expect(transaction).toHaveBeenCalledTimes(1);
        expect(warn.mock.calls).toEqual([["crossfog: fog cache failed (timeout)"]]);
      },
    );

    it("stays on after a call answered inside the limit", async () => {
      const { c, transaction, requests } = await silent();
      const first = c.revealIds();
      await vi.advanceTimersByTimeAsync(9_999);
      const req = requests[0] as Record<string, unknown>;
      req.result = [ACT];
      (req.onsuccess as Handler)?.();
      expect(await first).toEqual([ACT]);
      await vi.advanceTimersByTimeAsync(10_000);
      void c.revealIds();
      expect(transaction).toHaveBeenCalledTimes(2);
      expect(warn).not.toHaveBeenCalled();
    });

    it("stays on after a call that fails with an error", async () => {
      const { c, transaction, txs } = await silent();
      const first = c.revealIds();
      txs[0]?.onabort?.();
      expect(await first).toEqual([]);
      void c.revealIds();
      expect(transaction).toHaveBeenCalledTimes(2);
    });

    it("is not switched off by a copy that is slow to read or to write", async () => {
      const { c, transaction } = await silent();
      const written = vi.fn();
      void c.putOnly(A, a).then(written);
      void c.clearAll().then(written);
      void c.get(A);
      await vi.advanceTimersByTimeAsync(10_000);
      // the writes of the copy have no limit
      expect(written).not.toHaveBeenCalled();
      void c.revealIds();
      expect(transaction).toHaveBeenCalledTimes(4);
    });

    it("leaves the reading and writing of the copy on", async () => {
      const { c, transaction, requests } = await silent();
      void c.revealIds();
      await vi.advanceTimersByTimeAsync(10_000);
      const got = c.get(A);
      const req = requests[1] as Record<string, unknown>;
      req.result = a;
      (req.onsuccess as Handler)?.();
      expect(await got).toEqual(a);
      void c.putOnly(A, a);
      void c.clearAll();
      expect(transaction).toHaveBeenCalledTimes(4);
    });

    it("stays off after a late answer, and as time passes", async () => {
      const { c, transaction, requests, txs } = await silent();
      void c.revealIds();
      await vi.advanceTimersByTimeAsync(10_000);
      const req = requests[0] as Record<string, unknown>;
      req.result = [ACT];
      (req.onsuccess as Handler)?.();
      txs[0]?.oncomplete?.();
      expect(await c.revealIds()).toEqual([]);
      await vi.advanceTimersByTimeAsync(3_600_000);
      expect(await c.getReveal(ACT)).toBeNull();
      expect(transaction).toHaveBeenCalledTimes(1);
    });
  });
});
