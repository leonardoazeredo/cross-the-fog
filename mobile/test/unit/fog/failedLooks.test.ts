import { createHash } from "node:crypto";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { type CopyMeta, createFogStore, type FogStore, zipName } from "../../../src/fog/store.js";
import { type Failure, failLook } from "../../support/failedLooks.js";
import { createMemoryFileStore, type MemoryFileStore } from "../../support/memoryFileStore.js";

const BYTES = {
  a: new Uint8Array([1, 2, 3]),
  b: new Uint8Array([4, 5, 6]),
  old: new Uint8Array([7]),
};
type Name = keyof typeof BYTES;
const uri = (name: Name) => `file:///inbox/${name}.zip`;
const sources = Object.fromEntries((["a", "b", "old"] as const).map((n) => [uri(n), BYTES[n]]));
const sha = (b: Uint8Array) => createHash("sha256").update(b).digest("hex");
const zip = (name: Name) => `${sha(BYTES[name])}.zip`;
const HOW: Failure[] = ["nothing", "throws"];

interface Phone {
  fs: MemoryFileStore;
  store: FogStore;
}

function phone(files?: Map<string, Uint8Array>): Phone {
  const fs = createMemoryFileStore({ sources, ...(files && { files: new Map(files) }) });
  let clock = Date.parse("2026-10-01T09:00:00.000Z");
  const store = createFogStore(fs, {
    sha256Hex: async (b) => sha(b),
    now: () => (clock += 1000),
  });
  return { fs, store };
}

const stage = (p: Phone, name: Name) =>
  p.store.beginImport({ uri: uri(name), name: `${name}.zip` }, "picker");
async function save(p: Phone, name: Name): Promise<void> {
  await stage(p, name);
  await p.store.promotePending();
}
const text = (value: unknown) => new TextEncoder().encode(JSON.stringify(value));
const names = (p: Phone) => [...p.fs.files.keys()].sort();

// What a promote that could not remove the old pointer leaves.
function addOlderPointer(p: Phone): void {
  const meta: CopyMeta = {
    name: "old.zip",
    sha256: sha(BYTES.old),
    size: 1,
    savedAt: "2026-09-01T09:00:00.000Z",
    source: "picker",
  };
  p.fs.files.set("current-000000.json", text(meta));
  p.fs.files.set(zip("old"), BYTES.old);
}

/** The name of the copy that the next start, whose looks all work, finds saved and whole; null for none. */
async function afterRestart(p: Phone): Promise<string | null> {
  const next = phone(p.fs.files);
  await next.store.recover();
  const saved = await next.store.current();
  if (saved === null) return null;
  const name = saved.name.replace(".zip", "") as Name;
  expect(next.fs.files.get(zipName(saved))).toEqual(BYTES[name]);
  return name;
}

beforeEach(() => {
  vi.spyOn(console, "warn").mockImplementation(() => undefined);
});
afterEach(() => vi.restoreAllMocks());

const STATES = {
  "a saved copy": async (p: Phone) => save(p, "a"),
  "a saved copy and a staged one": async (p: Phone) => {
    await save(p, "a");
    await stage(p, "b");
  },
  "a saved copy that is staged again": async (p: Phone) => {
    await save(p, "a");
    await stage(p, "a");
  },
  "a saved copy and an older pointer": async (p: Phone) => {
    await save(p, "a");
    addOlderPointer(p);
  },
};

/** Runs `check` once for each look that `change` makes, with that look failing; `value` is what `change` gave. */
async function eachLook<R>(
  how: Failure,
  setUp: (p: Phone) => Promise<unknown>,
  change: (p: Phone) => Promise<R>,
  check: (p: Phone, done: boolean, at: string, value: R | undefined) => Promise<void>,
  restarted = false,
): Promise<void> {
  for (let nth = 1; ; nth++) {
    const before = phone();
    await setUp(before);
    const p = restarted ? phone(before.fs.files) : before;
    const { list, exists, readText, remove, createText, rename } = p.fs;
    const fault = failLook(p.fs, nth, how);
    let value: R | undefined;
    const done = await change(p).then(
      (v) => {
        value = v;
        return true;
      },
      () => false,
    );
    const reached = fault.reached();
    Object.assign(p.fs, { list, exists, readText, remove, createText, rename });
    await check(p, done, `look ${nth}`, value);
    if (!reached) {
      expect(nth).toBeGreaterThan(1);
      return;
    }
  }
}

describe.each(HOW)("a look at the fog folder that fails (%s)", (how) => {
  describe.each(Object.entries(STATES))("with %s", (_s, setUp) => {
    it("loses no saved fog at a start", async () => {
      await eachLook(
        how,
        setUp,
        (p) => p.store.recover(),
        async (p, _done, at) => expect(await afterRestart(p), at).toBe("a"),
        true,
      );
    });

    it("loses no saved fog when an import is dropped, which is not kept either", async () => {
      await eachLook(
        how,
        setUp,
        (p) => p.store.discardPending(),
        async (p, _done, at) => {
          expect((await p.store.current())?.name, at).toBe("a.zip");
          expect(await afterRestart(p), at).toBe("a");
        },
      );
    });

    it("loses no saved fog when an import is staged", async () => {
      await eachLook(
        how,
        setUp,
        (p) => stage(p, "b"),
        async (p, _done, at) => {
          expect((await p.store.current())?.name, at).toBe("a.zip");
          expect(await afterRestart(p), at).toBe("a");
        },
      );
    });

    it("clears the saved fog, or leaves it whole or with nothing of it when that failed", async () => {
      await eachLook(
        how,
        setUp,
        (p) => p.store.clear(),
        async (p, done, at) => {
          const saved = await afterRestart(p);
          if (done || saved !== null) {
            expect(saved, at).toBe(done ? null : "a");
            return;
          }
          const next = phone(p.fs.files);
          await next.store.recover();
          expect(names(next), at).toEqual([]);
        },
      );
    });

    it("never reads as nothing saved", async () => {
      await eachLook(
        how,
        setUp,
        (p) => p.store.current(),
        async (p, done, at, saved) => {
          if (done) expect(saved?.name, at).toBe("a.zip");
          expect(await afterRestart(p), at).toBe("a");
        },
      );
    });
  });

  it.each([
    ["another file", "b"],
    ["the saved file", "a"],
  ] as const)("keeps an import of %s only when it says so", async (_w, name) => {
    await eachLook(
      how,
      async (p) => {
        await save(p, "a");
        await stage(p, name);
      },
      (p) => p.store.promotePending(),
      async (p, done, at) => {
        const now = await p.store.current();
        // One that failed after it took effect is found saved by whoever asks next, and the next start agrees.
        if (done) expect(now?.name, at).toBe(`${name}.zip`);
        expect(await afterRestart(p), at).toBe(now?.name.replace(".zip", ""));
      },
    );
  });

  it("keeps a first import only when it says so", async () => {
    await eachLook(
      how,
      (p) => stage(p, "b"),
      (p) => p.store.promotePending(),
      async (p, done, at) => {
        const now = await p.store.current();
        if (done) expect(now?.name, at).toBe("b.zip");
        expect(await afterRestart(p), at).toBe(now ? "b" : null);
      },
    );
  });

  it("keeps no first import that was dropped, or that a start found", async () => {
    for (const change of ["discardPending", "recover"] as const) {
      await eachLook(
        how,
        (p) => stage(p, "b"),
        (p): Promise<unknown> => p.store[change](),
        async (p, _done, at) => expect(await afterRestart(p), at).toBeNull(),
        change === "recover",
      );
    }
  });
});

const orphan = `${"d".repeat(64)}.zip`;
const lines = () => vi.mocked(console.warn).mock.calls;

describe("a file that is listed and cannot be looked at", () => {
  it.each(["current-000001.json", "pending.json"])(
    "%s: a start leaves every file, says so once and calls no import failed",
    async (unread) => {
      const p = phone();
      await save(p, "a");
      await stage(p, "b");
      p.fs.files.set("incoming.tmp", new Uint8Array([0]));
      p.fs.files.set(orphan, new Uint8Array([0]));
      const before = names(p);
      const { readText } = p.fs;
      p.fs.readText = async (name) => (name === unread ? null : readText(name));

      expect(await p.store.recover()).toEqual({ discardedPending: false });

      expect(names(p)).toEqual(before);
      expect(lines()).toEqual([
        ["crossfog: fog store left every file for the next start", "SavedFogUnreadError"],
      ]);
      p.fs.readText = readText;
      expect(await p.store.recover()).toEqual({ discardedPending: true });
      expect(names(p)).toEqual([zip("a"), "current-000001.json"].sort());
    },
  );

  it("drops an import with its zip left, which can be the saved one", async () => {
    const p = phone();
    await save(p, "a");
    await stage(p, "a");
    p.fs.files.set(orphan, new Uint8Array([0]));
    p.fs.readText = async () => null;

    await p.store.discardPending();

    expect(names(p)).toEqual([zip("a"), orphan, "current-000001.json"].sort());
    expect(lines()).toEqual([
      ["crossfog: fog store could not tell which zips to clear", "SavedFogUnreadError"],
    ]);
  });

  it("does not keep an import whose zip cannot be removed", async () => {
    const p = phone();
    await save(p, "a");
    await stage(p, "b");
    const { remove } = p.fs;
    p.fs.remove = async (name) => {
      if (name.endsWith(".zip")) throw new Error("locked");
      return remove(name);
    };
    await expect(p.store.discardPending()).rejects.toThrow("locked");
    expect(await p.store.pending()).toBeNull();
  });

  it("makes `current` throw an error that names no file, and not its null", async () => {
    const p = phone();
    await save(p, "a");
    p.fs.readText = async () => null;
    const error = await p.store.current().catch((e: unknown) => e);
    expect(error).toMatchObject({
      name: "SavedFogUnreadError",
      message: "the saved fog could not be read",
    });
  });
});

describe("a pointer that is really damaged, or whose zip is really gone", () => {
  const damaged = (p: Phone, name = "current-000001.json") =>
    p.fs.files.set(name, new TextEncoder().encode('{"name":"a.zi'));

  it.each<[string, (p: Phone) => void]>([
    ["is damaged", damaged],
    ["has no zip", (p) => p.fs.files.delete(zip("a"))],
  ])(
    "goes at the next start with every zip when it %s, and nothing is saved then",
    async (_w, harm) => {
      const p = phone();
      await save(p, "a");
      p.fs.files.set(orphan, new Uint8Array([0]));
      harm(p);
      await p.store.recover();
      expect(names(p)).toEqual([]);
      // The folder is empty now and is known to be: that is no failed look.
      expect(await p.store.current()).toBeNull();
      expect(lines()).toEqual([]);
    },
  );

  it("gives way to an older pointer that is whole", async () => {
    const p = phone();
    await save(p, "a");
    addOlderPointer(p);
    damaged(p);
    await p.store.recover();
    expect(names(p)).toEqual([zip("old"), "current-000000.json"].sort());
  });

  it("is no answer before the next start, and no import that is dropped takes a zip then", async () => {
    const p = phone();
    await save(p, "a");
    addOlderPointer(p);
    await stage(p, "b");
    damaged(p);
    await expect(p.store.current()).rejects.toThrow("the saved fog could not be read");
    await p.store.discardPending();
    expect(names(p).filter((n) => n.endsWith(".zip"))).toEqual(
      [zip("a"), zip("b"), zip("old")].sort(),
    );
  });
});

describe("a folder with zips and no pointer", () => {
  it("keeps the zips that nothing names, and loses the one of a first import that is dropped", async () => {
    for (const drop of ["recover", "discardPending"] as const) {
      const p = phone();
      await stage(p, "b");
      p.fs.files.set(orphan, new Uint8Array([0]));
      await p.store[drop]();
      expect(names(p)).toEqual([orphan]);
      await p.store.recover();
      expect(names(p)).toEqual([orphan]);
      expect(await p.store.current()).toBeNull();
    }
  });

  it("clears them at the start after the next import, or when the user clears the fog", async () => {
    const p = phone();
    p.fs.files.set(orphan, new Uint8Array([0]));
    await save(p, "b");
    expect(names(p)).toContain(orphan);
    await p.store.recover();
    expect(names(p)).toEqual([zip("b"), "current-000001.json"].sort());

    p.fs.files.set(orphan, new Uint8Array([0]));
    p.fs.files.delete("current-000001.json");
    await p.store.clear();
    expect(names(p)).toEqual([]);
  });

  it.each<[string, (p: Phone) => Promise<unknown>, "recover" | "discardPending"]>([
    ["a first import is dropped", (p) => stage(p, "b"), "discardPending"],
    ["a start drops a first import", (p) => stage(p, "b"), "recover"],
    [
      "a start clears a damaged pointer",
      async (p) => {
        await save(p, "a");
        p.fs.files.set("current-000001.json", new Uint8Array([123]));
      },
      "recover",
    ],
  ])("is not what a kill leaves for good when %s", async (_w, setUp, change) => {
    for (let k = 1; ; k++) {
      const before = phone();
      await setUp(before);
      const fs = createMemoryFileStore({ files: before.fs.files, crashAtMutation: k });
      const store = createFogStore(fs, { sha256Hex: async (b) => sha(b), now: () => 0 });
      const killed = await store[change]().then(
        () => false,
        () => true,
      );
      const next = phone(fs.files);
      await next.store.recover();
      expect(names(next), `killed at ${k}`).toEqual([]);
      if (!killed) {
        expect(k).toBeGreaterThan(2);
        return;
      }
    }
  });

  it("gets none from an import whose record cannot be written", async () => {
    for (const saved of [false, true]) {
      const p = phone();
      if (saved) await save(p, "b");
      const before = names(p);
      const { createText } = p.fs;
      p.fs.createText = async (name, body) => {
        // once with the file written all the same
        await createText(name, body);
        throw new Error("disk full");
      };
      await expect(stage(p, "b")).rejects.toThrow("disk full");
      expect(names(p).filter((n) => n.endsWith(".zip"))).toEqual(
        before.filter((n) => n.endsWith(".zip")),
      );
      if (!saved) expect(names(p)).toEqual([]);
    }
  });
});

describe("an empty list", () => {
  it("keeps no import: the pointer is not numbered by it", async () => {
    for (const saved of [true, false]) {
      const p = phone();
      if (saved) {
        await save(p, "a");
        await save(p, "a");
      }
      // A store of its own has not seen the pointer yet.
      const next = phone(p.fs.files);
      await stage(next, "b");
      const before = names(next);
      next.fs.list = async () => [];
      await expect(next.store.promotePending()).rejects.toThrow("the saved fog could not be read");
      expect(names(next)).toEqual(before);
    }
  });

  it("is a failed one once a pointer was listed or written, and a new phone's before that", async () => {
    const first = phone();
    const { list } = first.fs;
    first.fs.list = async () => [];
    expect(await first.store.recover()).toEqual({ discardedPending: false });
    expect(await first.store.current()).toBeNull();
    first.fs.list = list;
    await save(first, "a");
    first.fs.list = async () => [];
    await expect(first.store.current()).rejects.toThrow("the saved fog could not be read");
    await expect(first.store.clear()).rejects.toThrow("the saved fog could not be read");

    const next = phone(first.fs.files);
    await next.store.recover();
    next.fs.list = async () => [];
    await expect(next.store.current()).rejects.toThrow("the saved fog could not be read");
  });

  it("is a failed one also when only a read since the start has seen the pointer", async () => {
    const before = phone();
    await save(before, "a");
    const p = phone(before.fs.files);
    const { list } = p.fs;
    p.fs.list = async () => [];
    await p.store.recover();
    p.fs.list = list;
    expect((await p.store.current())?.name).toBe("a.zip");
    p.fs.list = async () => [];
    await expect(p.store.current()).rejects.toThrow("the saved fog could not be read");
  });

  it("is not noticed when no list since the start worked, but nothing is lost by it", async () => {
    const before = phone();
    await save(before, "a");
    const p = phone(before.fs.files);
    p.fs.list = async () => [];
    await p.store.recover();
    expect(await p.store.current()).toBeNull();
    await p.store.discardPending();
    expect(await afterRestart(p)).toBe("a");
  });
});

it("gives one of the two copies when an import is kept at any step beside the read", async () => {
  for (let k = 0; k <= 40; k++) {
    for (const readFirst of [true, false]) {
      const p = phone();
      await save(p, "a");
      await stage(p, "b");
      const ops = [() => p.store.current(), () => p.store.promotePending()] as const;
      const first = readFirst ? ops[0]() : ops[1]();
      for (let i = 0; i < k; i++) await null;
      const second = readFirst ? ops[1]() : ops[0]();
      const saved = await (readFirst ? first : second);
      await Promise.all([first, second]);
      expect(["a.zip", "b.zip"], `${k} steps apart`).toContain(saved?.name);
    }
  }
});
