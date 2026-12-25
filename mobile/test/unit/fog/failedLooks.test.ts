import { createHash } from "node:crypto";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { type CopyMeta, createFogStore, type FogStore, zipName } from "../../../src/fog/store.js";
import { type Failure, failAt } from "../../support/failedLooks.js";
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

function phone(files?: Map<string, Uint8Array>, from = "2026-10-01T09:00:00.000Z"): Phone {
  const fs = createMemoryFileStore({ sources, ...(files && { files: new Map(files) }) });
  let clock = Date.parse(from);
  const store = createFogStore(fs, {
    sha256Hex: async (b) => sha(b),
    now: () => (clock += 1000),
  });
  return { fs, store };
}

/** The app on those files, killed at the `k`th write or delete. */
function killedAt(before: Phone, k: number): Phone {
  const fs = createMemoryFileStore({ sources, files: before.fs.files, crashAtMutation: k });
  return { fs, store: createFogStore(fs, { sha256Hex: async (b) => sha(b), now: () => 0 }) };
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
    const fault = failAt(p.fs, { look: { nth, how } });
    let value: R | undefined;
    const done = await change(p).then(
      (v) => {
        value = v;
        return true;
      },
      () => false,
    );
    fault.stop();
    await check(p, done, `look ${nth}`, value);
    if (fault.looks() < nth) {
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
        async (p, done, at) => {
          if (done) expect(await p.store.pending(), at).toBeNull();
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
          if (done) {
            expect(names(p), at).toEqual([]);
            return;
          }
          const saved = await afterRestart(p);
          if (saved !== null) {
            expect(saved, at).toBe("a");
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

/**
 * Runs `check` for each look of `change` together with each of its writes and deletes, before and after its effect, with
 * both failing. The looks also fail three in a row, which is how a rename replaces a file that is there, and six, so that
 * the list after a failed import fails too. Gives the number of runs in which both failed.
 */
async function eachPair(
  how: Failure,
  setUp: (p: Phone) => Promise<unknown>,
  change: (p: Phone) => Promise<unknown>,
  check: (p: Phone, done: boolean, at: string) => Promise<void>,
): Promise<number> {
  const before = phone();
  await setUp(before);
  let pairs = 0;
  for (const restarted of [false, true]) {
    for (const times of [1, 3, 6]) {
      for (const after of [false, true]) {
        // 0 is no fault: the first run counts the looks and writes, and a run with a fault can make more.
        let [looks, writes] = [0, 0];
        for (let l = 0; l <= looks; l++) {
          for (let w = 0; w <= writes; w++) {
            const p = phone(before.fs.files);
            // A store that has just started knows of no pointer; this one has seen it.
            if (!restarted) await p.store.current();
            const fault = failAt(p.fs, {
              ...(l > 0 && { look: { nth: l, times, how } }),
              write: { nth: w, after },
            });
            const done = await change(p).then(
              () => true,
              () => false,
            );
            fault.stop();
            looks = Math.max(looks, fault.looks());
            writes = Math.max(writes, fault.writes());
            if (l > 0 && w > 0 && fault.looks() >= l && fault.writes() >= w) pairs++;
            const at = `${times} from look ${l}, write ${w} ${after ? "after" : "before"} its effect, ${restarted ? "restarted" : "running"}`;
            await check(p, done, at);
          }
        }
      }
    }
  }
  return pairs;
}

describe.each(HOW)("looks that fail (%s) beside a write or delete that fails", (how) => {
  it.each<[string, (p: Phone) => Promise<unknown>]>([
    ["the saved file is imported again", (p) => stage(p, "a")],
    ["another file is imported", (p) => stage(p, "b")],
    ["an import is dropped", (p) => p.store.discardPending()],
    ["the app starts", (p) => p.store.recover()],
  ])("lose no saved fog when %s", async (_w, change) => {
    let pairs = 0;
    for (const [state, setUp] of Object.entries(STATES)) {
      pairs += await eachPair(how, setUp, change, async (p, _done, at) => {
        expect((await p.store.current())?.name, `${state}, ${at}`).toBe("a.zip");
        expect(await afterRestart(p), `${state}, ${at}`).toBe("a");
      });
    }
    // A look that throws ends a start and a promote, so no write fails after it.
    if (how === "nothing") expect(pairs).toBeGreaterThan(0);
  });

  it("lose neither the saved fog nor an import that is told as kept", async () => {
    for (const setUp of [
      STATES["a saved copy and a staged one"],
      async (p: Phone) => {
        await STATES["a saved copy and an older pointer"](p);
        await stage(p, "b");
      },
    ]) {
      const pairs = await eachPair(
        how,
        setUp,
        (p) => p.store.promotePending(),
        async (p, done, at) => {
          const now = (await p.store.current())?.name;
          expect(done ? ["b.zip"] : ["a.zip", "b.zip"], at).toContain(now);
          expect(`${await afterRestart(p)}.zip`, at).toBe(now);
        },
      );
      if (how === "nothing") expect(pairs).toBeGreaterThan(0);
    }
  });

  it("save nothing by an import of a file that is there but not saved", async () => {
    for (const setUp of [async () => undefined, (p: Phone) => stage(p, "b")]) {
      const pairs = await eachPair(
        how,
        setUp,
        (p) => stage(p, "b"),
        async (p, done, at) => {
          expect(await p.store.current(), at).toBeNull();
          if (done) expect(p.fs.files.get(zip("b")), at).toEqual(BYTES.b);
          expect(await afterRestart(p), at).toBeNull();
        },
      );
      if (how === "nothing") expect(pairs).toBeGreaterThan(0);
    }
  });
});

describe("a delete that does not see its file at first", () => {
  const saved = [zip("a"), "current-000001.json"].sort();
  const clear = (p: Phone) => p.store.clear();
  const drop = (p: Phone) => p.store.discardPending();
  const start = (p: Phone) => p.store.recover();

  // pending.json is read before a drop or a start deletes it.
  it.each<[string, string, (p: Phone) => Promise<unknown>, string[], number]>([
    ["a Clear", "pending.json", clear, [], 1],
    ["a Clear", "current-000000.json", clear, [], 1],
    ["a Clear", zip("a"), clear, [], 1],
    ["a Clear", zip("b"), clear, [], 1],
    ["a Clear", "current-000001.json", clear, [], 1],
    ["a drop", "pending.json", drop, ["current-000000.json", ...saved], 2],
    ["a drop", zip("b"), drop, ["current-000000.json", ...saved], 1],
    ["a start", "pending.json", start, saved, 2],
    ["a start", "current-000000.json", start, saved, 1],
    ["a start", zip("b"), start, saved, 1],
    ["a start", "incoming.tmp", start, saved, 1],
  ])("does not fail %s, and %s is gone", async (_w, file, change, left, nth) => {
    const p = phone();
    await save(p, "a");
    addOlderPointer(p);
    await stage(p, "b");
    if (change === start) p.fs.files.set("incoming.tmp", BYTES.b);
    expect(names(p)).toContain(file);
    const fault = failAt(p.fs, { look: { nth, how: "nothing", at: file } });
    await change(p);
    expect(fault.looks()).toBeGreaterThan(nth);
    expect(names(p)).toEqual([...left].sort());
  });
});

it("fails a Clear whose delete is refused, with the fog still named, and the next Clear leaves nothing", async () => {
  const p = phone();
  await save(p, "a");
  const before = names(p);
  const { remove } = p.fs;
  p.fs.remove = async (name) => {
    if (name === zip("a")) throw new Error("locked");
    return remove(name);
  };
  await expect(p.store.clear()).rejects.toThrow("locked");
  expect(names(p)).toEqual(before);
  expect(await afterRestart(p)).toBe("a");
  p.fs.remove = remove;
  await p.store.clear();
  expect(names(p)).toEqual([]);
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

describe("a start at which a file cannot be deleted", () => {
  const stuck = (p: Phone, file: string) => {
    const { remove } = p.fs;
    p.fs.remove = async (name) => {
      if (name === file) throw new Error("locked");
      return remove(name);
    };
  };
  const LINE = ["crossfog: fog store could not delete a leftover", "Error"];

  it.each<[string, (p: Phone) => Promise<unknown>, string[]]>([
    ["a first import", (p) => stage(p, "b"), []],
    [
      "a damaged pointer and an import",
      async (p) => {
        await save(p, "a");
        await stage(p, "b");
        p.fs.files.set("current-000001.json", new Uint8Array([123]));
      },
      ["current-000001.json"],
    ],
  ])(
    "keeps the records of %s while its zip stays, and tells of the import with the last of them",
    async (_w, setUp, pointers) => {
      const p = phone();
      await setUp(p);
      p.fs.files.set("incoming.tmp", new Uint8Array([0]));
      for (let start = 0; start < 3; start++) {
        const next = phone(p.fs.files);
        vi.mocked(console.warn).mockClear();
        stuck(next, zip("b"));
        expect(await next.store.recover()).toEqual({ discardedPending: false });
        expect(names(next)).toEqual([zip("b"), "pending.json", ...pointers].sort());
        expect(lines()).toEqual([LINE]);
        p.fs.files.clear();
        for (const [name, data] of next.fs.files) p.fs.files.set(name, data);
      }
      expect(await p.store.recover()).toEqual({ discardedPending: true });
      expect(names(p)).toEqual([]);
    },
  );

  it.each<[string, Name, Record<string, Uint8Array>, boolean?]>([
    ["a later import", "old", {}],
    ["one beside a damaged pointer", "old", { "current-000002.json": new Uint8Array([123]) }],
    ["the file that this pointer names, picked again,", "b", {}],
    ["one in a run whose start could not list the folder", "old", {}, true],
  ])(
    "leaves the saved copy whole below a newer pointer that lost its zip and stays, when %s is dropped",
    async (_w, dropped, between, unlisted = false) => {
      const meta = (name: Name) =>
        text({
          name: `${name}.zip`,
          sha256: sha(BYTES[name]),
          size: 3,
          savedAt: "",
          source: "picker",
        });
      // The folder itself, since no way there is known with one store: it takes two on one folder, and a kill before the
      // older pointer is deleted.
      const p = phone(
        new Map(
          Object.entries({
            "current-000003.json": meta("b"),
            ...between,
            "current-000001.json": meta("a"),
            [zip("a")]: BYTES.a,
          }),
        ),
      );
      const before = names(p);
      const { remove } = p.fs;
      p.fs.remove = async (name) => {
        if (name === "current-000003.json" || name in between) throw new Error("locked");
        return remove(name);
      };
      if (unlisted) vi.spyOn(p.fs, "list").mockRejectedValueOnce(new Error("x"));
      await p.store.recover();
      expect(names(p)).toEqual(before);
      await stage(p, dropped);
      expect((await p.store.current())?.name).toBe("a.zip");
      await p.store.discardPending();
      expect(names(p)).toEqual(before);
      expect((await p.store.current())?.name).toBe("a.zip");
      expect(await afterRestart(p)).toBe("a");
    },
  );

  it("tells of no import whose record stays, and knows an empty list for a failed one while a pointer does", async () => {
    const p = phone();
    await save(p, "a");
    await stage(p, "b");
    p.fs.files.delete(zip("a"));
    stuck(p, "pending.json");
    expect(await p.store.recover()).toEqual({ discardedPending: false });
    expect(names(p)).toEqual(["pending.json"]);
    p.fs.list = async () => [];
    expect(await p.store.current()).toBeNull();

    const damaged = phone();
    await save(damaged, "a");
    damaged.fs.files.set("current-000001.json", new Uint8Array([123]));
    stuck(damaged, "current-000001.json");
    await damaged.store.recover();
    expect(names(damaged)).toEqual(["current-000001.json"]);
    damaged.fs.list = async () => [];
    await expect(damaged.store.current()).rejects.toThrow("the saved fog could not be read");
  });

  it("speaks of no import beside a pointer whose zip a Clear has deleted, but does beside a damaged one or an older copy", async () => {
    for (const [harm, told, left] of [
      [(p: Phone) => p.fs.files.delete(zip("a")), false, []],
      [(p: Phone) => p.fs.files.set("current-000001.json", new Uint8Array([123])), true, []],
      // An older pointer whose copy is whole: that one is saved, and unchanged.
      [
        (p: Phone) => {
          p.fs.files.delete(zip("a"));
          addOlderPointer(p);
        },
        true,
        [zip("old"), "current-000000.json"],
      ],
    ] as const) {
      const p = phone();
      await save(p, "a");
      await stage(p, "b");
      harm(p);
      vi.mocked(console.warn).mockClear();
      expect(await p.store.recover()).toEqual({ discardedPending: told });
      expect(names(p)).toEqual([...left].sort());
      expect(lines()).toEqual(
        told ? [] : [["crossfog: fog store dropped an import after a Clear that was cut short"]],
      );
    }
  });
});

describe("the pointer that a Clear cut short has left", () => {
  const locked = new Set<string>();
  beforeEach(() => locked.clear());

  /** The app before its clean-up. What is in `locked` cannot be deleted. */
  function nextStart(before: Phone): Phone {
    const p = phone(before.fs.files, "2026-10-02T09:00:00.000Z");
    const { remove } = p.fs;
    p.fs.remove = async (name) => {
      if (locked.has(name)) throw new Error("locked");
      return remove(name);
    };
    return p;
  }
  async function afterCutClear(setUp: (p: Phone) => Promise<unknown> = async () => undefined) {
    const before = phone();
    await save(before, "a");
    await setUp(before);
    before.fs.files.delete(zip("a"));
    return nextStart(before);
  }
  const withOrphan = async (p: Phone) => void p.fs.files.set(orphan, new Uint8Array([0]));

  it.each<[string, string, ((p: Phone) => Promise<unknown>) | undefined]>([
    ["a zip that nothing names", orphan, withOrphan],
    ["the pointer itself", "current-000001.json", undefined],
    ["the zip of an import", zip("b"), (p) => stage(p, "b")],
    [
      "a zip beside a second pointer like it",
      orphan,
      async (p) => {
        await withOrphan(p);
        addOlderPointer(p);
        p.fs.files.delete(zip("old"));
      },
    ],
  ])("is no saved copy while %s cannot be deleted, and goes with it", async (_w, stuck, setUp) => {
    let p = await afterCutClear(setUp);
    const before = names(p);
    locked.add(stuck);
    for (let start = 0; start < 3; start++) {
      p = nextStart(p);
      await p.store.recover();
      expect(await p.store.current()).toBeNull();
      expect(names(p)).toEqual(before);
    }
    locked.clear();
    p = nextStart(p);
    await p.store.recover();
    expect(names(p)).toEqual([]);
  });

  it("is no saved copy either while pending.json cannot be read", async () => {
    const p = await afterCutClear((q) => stage(q, "b"));
    const { readText } = p.fs;
    p.fs.readText = async (name) => (name === "pending.json" ? null : readText(name));
    await p.store.recover();
    expect(await p.store.current()).toBeNull();
    expect(names(p)).toEqual([zip("b"), "current-000001.json", "pending.json"].sort());
  });

  it("goes on hiding an older one, when the file of that one is imported again and dropped", async () => {
    const p = await afterCutClear(async (q) => {
      await withOrphan(q);
      addOlderPointer(q);
      q.fs.files.delete(zip("old"));
    });
    locked.add(orphan);
    await p.store.recover();
    await stage(p, "old");
    expect(await p.store.current()).toBeNull();
    await p.store.discardPending().catch(() => undefined);
    expect(names(p)).toEqual([orphan, "current-000000.json", "current-000001.json"].sort());
    expect(await p.store.current()).toBeNull();
    expect(await afterRestart(p)).toBeNull();
  });

  it("is still no answer when it is damaged, or a damaged one is above it", async () => {
    for (const damaged of ["current-000001.json", "current-000002.json"]) {
      const p = await afterCutClear();
      p.fs.files.set(damaged, new Uint8Array([123]));
      locked.add("current-000001.json").add("current-000002.json");
      await p.store.recover();
      await expect(p.store.current()).rejects.toThrow("the saved fog could not be read");
    }
  });

  it("is looked at anew by a second clean-up in the same run, which finds what the next start would", async () => {
    const p = await afterCutClear(withOrphan);
    locked.add(orphan);
    await p.store.recover();
    expect(await p.store.current()).toBeNull();
    // The cleared file, picked again: the pointer names a zip that is there.
    await stage(p, "a");
    expect(await p.store.recover()).toEqual({ discardedPending: true });
    expect((await p.store.current())?.name).toBe("a.zip");
    expect(await afterRestart(p)).toBe("a");
  });

  it("has no say once it is gone: an import that a second clean-up in the same run drops is told of", async () => {
    const p = await afterCutClear();
    await p.store.recover();
    expect(names(p)).toEqual([]);
    await stage(p, "b");
    expect(await p.store.recover()).toEqual({ discardedPending: true });
    expect(names(p)).toEqual([]);
    expect(lines()).toEqual([]);
  });

  it("stays no saved copy during a second clean-up in the same run, and after one that failed", async () => {
    locked.add(orphan);
    for (const failure of ["an empty list", "a list that throws", "an unread pointer"]) {
      const p = await afterCutClear(withOrphan);
      await p.store.recover();
      const { list, readText } = p.fs;
      if (failure === "an empty list") p.fs.list = async () => [];
      if (failure === "a list that throws")
        p.fs.list = async () => Promise.reject(new TypeError("path detail"));
      if (failure === "an unread pointer") p.fs.readText = async () => null;
      vi.mocked(console.warn).mockClear();
      await p.store.recover();
      expect(lines().map(([line]) => line)).toEqual([
        "crossfog: fog store left every file for the next start",
      ]);
      Object.assign(p.fs, { list, readText });
      expect(await p.store.current(), failure).toBeNull();
    }

    const p = await afterCutClear(withOrphan);
    await p.store.recover();
    const { list } = p.fs;
    let go = () => {};
    const held = new Promise<void>((resolve) => {
      go = resolve;
    });
    p.fs.list = async () => {
      p.fs.list = list;
      await held;
      return list();
    };
    const second = p.store.recover();
    // The changes begin in a later turn: the list is held from here on.
    await vi.waitFor(() => expect(p.fs.list).toBe(list));
    expect(await p.store.current()).toBeNull();
    go();
    await second;
    expect(await p.store.current()).toBeNull();
  });

  it.each<[string, Name | null, (p: Phone) => Promise<unknown>]>([
    [
      "two more clean-ups",
      null,
      async (p) => {
        await p.store.recover();
        await p.store.recover();
      },
    ],
    [
      "a clean-up, an import that is kept and one more clean-up",
      "b",
      async (p) => {
        await p.store.recover();
        await save(p, "b");
        await p.store.recover();
      },
    ],
    [
      "an import that is kept, another Clear that is cut short and two more clean-ups",
      null,
      async (p) => {
        await save(p, "b");
        locked.add("current-000002.json");
        await p.store.clear().catch(() => undefined);
        locked.clear();
        await p.store.recover();
        await p.store.recover();
      },
    ],
  ])("is not named by a read that outlasts %s", async (_w, left, meanwhile) => {
    const p = await afterCutClear(withOrphan);
    locked.add(orphan);
    await p.store.recover();
    locked.clear();
    const { readText } = p.fs;
    let go = () => {};
    const held = new Promise<void>((resolve) => {
      go = resolve;
    });
    const reading = new Promise<void>((begun) => {
      p.fs.readText = async (name) => {
        p.fs.readText = readText;
        const answer = await readText(name);
        begun();
        await held;
        return answer;
      };
    });
    const slow = p.store.current();
    await reading;
    await meanwhile(p);
    go();
    expect((await slow)?.name).not.toBe("a.zip");
    expect((await p.store.current())?.name ?? null).toBe(left && `${left}.zip`);
  });

  describe.each<[string, (p: Phone) => Promise<unknown>]>([
    ["went at the start", (p) => p.store.recover()],
    [
      "went with the next Clear",
      async (p) => {
        await withOrphan(p);
        locked.add(orphan);
        await p.store.recover();
        locked.clear();
        await p.store.clear();
      },
    ],
    [
      "stays",
      async (p) => {
        await withOrphan(p);
        locked.add(orphan);
        await p.store.recover();
      },
    ],
  ])("and that %s", (_w, start) => {
    it.each<[string, Name, (p: Phone) => Promise<unknown>]>([
      ["another file", "old", async () => undefined],
      ["the same file", "a", async () => undefined],
      ["and a second clean-up in the same run", "old", (p) => p.store.recover()],
      [
        "and a second clean-up whose list is empty",
        "old",
        async (p) => {
          const { list } = p.fs;
          p.fs.list = async () => [];
          await p.store.recover();
          p.fs.list = list;
        },
      ],
      [
        "and a second clean-up whose list throws",
        "old",
        async (p) => {
          const { list } = p.fs;
          p.fs.list = async () => Promise.reject(new TypeError("path detail"));
          await p.store.recover();
          p.fs.list = list;
        },
      ],
    ])(
      "is not taken for an import that is kept after it, which stays saved when a later one is dropped (%s)",
      async (_f, name, then) => {
        const p = await afterCutClear();
        await start(p);
        // Refused at its last step by the zip that cannot be deleted: the pointer is written by then.
        await save(p, name).catch(() => undefined);
        await then(p);
        expect((await p.store.current())?.name).toBe(`${name}.zip`);
        await stage(p, "b");
        await p.store.discardPending().catch(() => undefined);
        expect((await p.store.current())?.name).toBe(`${name}.zip`);
        // With the old pointer gone the new one has its name.
        const left = locked.has(orphan) ? [orphan, "current-000002.json"] : ["current-000001.json"];
        expect(names(p)).toEqual([zip(name), ...left].sort());
        expect(await afterRestart(p)).toBe(name);
      },
    );

    it("does not name the cleared file again when that is imported again and dropped", async () => {
      const p = await afterCutClear();
      await start(p);
      await stage(p, "a");
      await p.store.discardPending().catch(() => undefined);
      expect(names(p)).not.toContain(zip("a"));
      expect(await p.store.current()).toBeNull();
      expect(await afterRestart(p)).toBeNull();
    });
  });
});

describe("an import that takes the place of one that is still staged", () => {
  it("drops the zip of the one before, with nothing saved, and never one that is saved or its own", async () => {
    const none = phone();
    await stage(none, "b");
    await stage(none, "old");
    expect(names(none)).toEqual([zip("old"), "pending.json"].sort());
    await stage(none, "old");
    expect(names(none)).toEqual([zip("old"), "pending.json"].sort());

    const saved = phone();
    await save(saved, "a");
    await stage(saved, "a");
    await stage(saved, "b");
    expect(names(saved)).toEqual(
      [zip("a"), zip("b"), "current-000001.json", "pending.json"].sort(),
    );
    expect(lines()).toEqual([]);
  });

  it("leaves that zip when the list does not work, and goes on when it cannot be deleted", async () => {
    const before = phone();
    await save(before, "a");
    await stage(before, "a");
    const unlisted = phone(before.fs.files);
    unlisted.fs.list = async () => [];
    await stage(unlisted, "b");
    expect(names(unlisted)).toContain(zip("a"));

    const locked = phone();
    await stage(locked, "b");
    const { remove } = locked.fs;
    locked.fs.remove = async (name) => {
      if (name === zip("b")) throw new Error("locked");
      return remove(name);
    };
    await save(locked, "old");
    expect((await locked.store.current())?.name).toBe("old.zip");
    expect(lines()).toEqual([
      ["crossfog: fog store could not clear the import before this one", "Error"],
    ]);
  });
});

describe("the app is killed", () => {
  it("at each change of an import that takes the place of one still staged: only its own zip can stay", async () => {
    for (let k = 1; ; k++) {
      const before = phone();
      await stage(before, "b");
      const p = killedAt(before, k);
      await stage(p, "old").catch(() => undefined);
      const next = phone(p.fs.files);
      // The old record is gone and the new one not yet in place, which takes a write and a rename.
      const between = k === 5 || k === 6;
      expect(await next.store.recover(), `killed at ${k}`).toEqual({ discardedPending: !between });
      expect(
        names(next).filter((n) => n !== zip("old")),
        `killed at ${k}`,
      ).toEqual([]);
      if (!p.fs.crashed) {
        expect(k).toBeGreaterThan(6);
        break;
      }
    }
  });

  it("at each change of a start after a Clear that was cut short: no later start speaks of the import", async () => {
    for (let k = 1; ; k++) {
      const before = phone();
      await save(before, "a");
      await stage(before, "b");
      before.fs.files.delete(zip("a"));
      const p = killedAt(before, k);
      await p.store.recover();
      const next = phone(p.fs.files);
      expect(await next.store.recover(), `killed at ${k}`).toEqual({ discardedPending: false });
      expect(names(next)).toEqual([]);
      if (!p.fs.crashed) {
        expect(k).toBeGreaterThan(2);
        break;
      }
    }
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

  it.each<[string, (p: Phone) => Promise<unknown>, "recover" | "discardPending" | "clear"]>([
    ["a first import is dropped", (p) => stage(p, "b"), "discardPending"],
    ["the user clears a first import", (p) => stage(p, "b"), "clear"],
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
      const { fs, store } = killedAt(before, k);
      await store[change]().catch(() => undefined);
      const next = phone(fs.files);
      await next.store.recover();
      expect(names(next), `killed at ${k}`).toEqual([]);
      if (!fs.crashed) {
        expect(k).toBeGreaterThan(2);
        return;
      }
    }
  });

  it("gets none from a Clear that could not delete the zip of a first import, or not see it", async () => {
    const locked = phone();
    await stage(locked, "b");
    locked.fs.remove = async (name) => {
      if (name.endsWith(".zip")) throw new Error("locked");
      locked.fs.files.delete(name);
    };
    await expect(locked.store.clear()).rejects.toThrow("locked");

    const unlisted = phone();
    await stage(unlisted, "b");
    unlisted.fs.list = async () => [];
    await unlisted.store.clear();

    for (const p of [locked, unlisted]) {
      const next = phone(p.fs.files);
      await next.store.recover();
      expect(names(next)).toEqual([]);
    }
  });

  it("gets none from an import whose record cannot be written, and the saved zip stays", async () => {
    for (const [setUp, left] of [
      [async () => undefined, []],
      [(p: Phone) => stage(p, "b"), []],
      [(p: Phone) => save(p, "b"), [zip("b"), "current-000001.json"]],
    ] as const) {
      const p = phone();
      await setUp(p);
      const { createText } = p.fs;
      p.fs.createText = async (name, body) => {
        // once with the file written all the same
        await createText(name, body);
        throw new Error("disk full");
      };
      await expect(stage(p, "b")).rejects.toThrow("disk full");
      expect(names(p)).toEqual([...left].sort());
    }
  });

  it("tells why an import failed, not that its zip could not be cleared", async () => {
    const p = phone();
    const { remove } = p.fs;
    p.fs.createText = async () => {
      throw new Error("disk full");
    };
    p.fs.remove = async (name) => {
      if (name.endsWith(".zip")) throw new Error("locked");
      return remove(name);
    };
    await expect(stage(p, "b")).rejects.toThrow("disk full");
    expect(lines()).toEqual([["crossfog: fog store could not clear a failed import", "Error"]]);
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
