import { createHash } from "node:crypto";
import { join } from "node:path";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createBackupFlow } from "../../../src/backup/backup.js";
import { createDatabaseReplacer } from "../../../src/backup/replace.js";
import { createRestoreFlow } from "../../../src/backup/restore.js";
import type { NativeToWeb, WebToNative } from "../../../src/bridge/protocol.js";
import { type Controller, createController } from "../../../src/controller.js";
import { createBackupFlows } from "../../../src/flows/backup.js";
import { createReloadGuard } from "../../../src/fog/reloadGuard.js";
import { createFogStore, type FogStore } from "../../../src/fog/store.js";
import { createHarness, fileExists, type Harness } from "../../support/backupHarness.js";
import { type Failure, failAt } from "../../support/failedLooks.js";
import { createMemoryFileStore, type MemoryFileStore } from "../../support/memoryFileStore.js";
import { copyNodeBackup, openNodeBackup } from "../../support/nodeSqliteDriver.js";

// The saved fog through whole flows: the real controller, import, backup and restore over the real store.
const A = new Uint8Array([1, 2, 3]);
const B = new Uint8Array([4, 5, 6]);
const aSrc = "file:///cache/a.zip";
const bSrc = "file:///cache/b.zip";
const sha = (b: Uint8Array) => createHash("sha256").update(b).digest("hex");
const HOW: Failure[] = ["nothing", "throws"];
const NOT_PLAIN = "00".repeat(16);

// Word for word: these texts are the owner's.
const SAID = {
  importFailed: "That backup couldn't be opened. Your saved fog is unchanged.",
  backupSaved: "Backup saved as crossfog-backup-2026-10-22.db.",
  backupFailed: "Couldn't make the backup. Nothing was saved.",
  restored: "Restored: history, routes, fog and settings.",
  restoredFogStays:
    "Restored: history, routes and settings. This backup has no saved fog, so the fog on this phone stays.",
  restoredNoFog: "Restored: history, routes and settings. This backup has no saved fog.",
  settingsNotApplied: "Restored, but the page settings were not applied.",
  fogNotReplaced: "History restored, but the saved fog is unchanged. Import it again.",
  restoreFailed: "The restore didn't finish. Try again.",
};

interface Phone {
  db: Harness;
  fs: MemoryFileStore;
  store: FogStore;
  c: Controller;
  sent: NativeToWeb[];
  /** Toasts, alerts and the page's notices, in order. */
  said: string[];
  asked: string[];
  busy: boolean[];
  /** The number of the page there is now. */
  load: { now: number };
  backupPath: string;
  /** What the restore picks; its settings are taken unless `settingsFail`. */
  restoring: { file: string; settingsFail: boolean };
}

const open: Harness[] = [];
let warn: ReturnType<typeof vi.spyOn>;
beforeEach(() => {
  warn = vi.spyOn(console, "warn").mockImplementation(() => undefined);
});
afterEach(() => {
  vi.restoreAllMocks();
  for (const db of open.splice(0)) db.cleanup();
});

// No test here opens another screen. Spread into the deps, so that a name the controller does not ask for compiles too.
const openers = { openAbout: () => undefined, openPairing: () => undefined };

async function phone(saved: "a" | null, files?: Map<string, Uint8Array>): Promise<Phone> {
  const db = await createHarness();
  open.push(db);
  Object.assign(db.sources, { [aSrc]: A, [bSrc]: B });
  if (saved) {
    const before = createMemoryFileStore({ sources: db.sources });
    const store = createFogStore(before, { sha256Hex: async (b) => sha(b), now: () => 0 });
    await store.beginImport({ uri: aSrc, name: "a.zip" }, "picker");
    await store.promotePending();
    files = before.files;
  }
  const fs = createMemoryFileStore({ sources: db.sources, ...(files && { files }) });
  let clock = 1000;
  const store = createFogStore(fs, { sha256Hex: async (b) => sha(b), now: () => (clock += 1000) });
  const sent: NativeToWeb[] = [];
  const said: string[] = [];
  const asked: string[] = [];
  const busy: boolean[] = [];
  const load = { now: 0 };
  const backupPath = join(db.dir, "saved.db");
  const restoring = { file: "", settingsFail: false };
  const passphrase = async () => ({ kind: "passphrase" as const, passphrase: "correct horse" });
  const flows = createBackupFlows({
    notify: (t) => said.push(t),
    alert: (t) => said.push(t),
    backup: createBackupFlow({
      withDb: (fn) => db.gate.shared(() => fn(db.db)),
      openBackup: openNodeBackup,
      fogStore: store,
      fs,
      scratch: db.scratch,
      settings: { request: async () => '{"f2m_units":"imperial"}' },
      askPassphrase: passphrase,
      confirmUnencrypted: async () => true,
      saveAs: async (path, name) => {
        copyNodeBackup(path, backupPath);
        return { name };
      },
      now: () => new Date(2026, 9, 22, 12).getTime(),
    }),
    restore: createRestoreFlow({
      pickFile: async () => ({ uri: "content://downloads/b.db", name: "b.db" }),
      copyFromUri: async (_uri, dest) => {
        copyNodeBackup(restoring.file, dest);
        return { size: 8192, head: NOT_PLAIN };
      },
      scratch: db.scratch,
      openBackup: openNodeBackup,
      replaceDatabase: createDatabaseReplacer(db.replacerDeps()),
      fogStore: store,
      confirm: async () => true,
      askPassphrase: passphrase,
      settings: {
        apply: async () => {
          if (restoring.settingsFail) throw new Error("the page settings did not arrive");
        },
      },
    }),
  });
  const done = async () => undefined;
  const c = createController({
    store,
    guard: createReloadGuard(fs),
    fs,
    send(msg) {
      sent.push(msg);
      if (msg.type === "notice") said.push(msg.text);
    },
    remount: (n) => {
      load.now = n;
    },
    pickFile: async () => ({ uri: bSrc, name: "b.zip" }),
    confirmReplace: async (name) => {
      asked.push(name);
      return true;
    },
    confirmClear: async () => true,
    notify: (t) => said.push(t),
    shareExport: done,
    openExternal: done,
    ...openers,
    exitApp: () => undefined,
    releaseSource: done,
    setBusy: (on) => busy.push(on),
    now: () => clock,
    chunkBytes: 1_048_576,
    flows: {
      ready: done,
      sendRoute: done,
      needTrack: done,
      deleteActivity: done,
      retryHistory: done,
      unpair: done,
      ...flows,
    },
  });
  return { db, fs, store, c, sent, said, asked, busy, load, backupPath, restoring };
}

const of = (fingerprint: string) => (m: NativeToWeb) =>
  m.type === "chunk" && m.fingerprint === fingerprint;

/** The page, until it stands: asks for the copy it is told of and gives a good verdict. */
async function settlePage(p: Phone): Promise<void> {
  for (let i = 0; i < 6; i++) {
    const load = p.load.now;
    p.sent.length = 0;
    await p.c.onWebMessage({ v: 1, type: "ready" }, load);
    const told = p.sent.find((m) => m.type === "reload");
    if (told) {
      const { fingerprint } = told;
      await p.c.onWebMessage({ v: 1, type: "needBytes", fingerprint }, load);
      if (p.sent.some(of(fingerprint)))
        await p.c.onWebMessage({ v: 1, type: "loaded", fingerprint, ok: true, tiles: 1 }, load);
    }
    if (p.load.now === load) return;
  }
  throw new Error("the page never stands");
}

/** What the next start, whose looks all work, finds saved; its bytes are there. */
async function afterRestart(p: Phone): Promise<string | null> {
  const fs = createMemoryFileStore({ files: new Map(p.fs.files) });
  const store = createFogStore(fs, { sha256Hex: async (b) => sha(b), now: () => 0 });
  await store.recover();
  const saved = await store.current();
  if (saved) expect(fs.files.get(`${saved.sha256}.zip`)).toEqual(saved.name === "a.zip" ? A : B);
  return saved?.name ?? null;
}

/** Runs `use` once for each look at the folder it makes, with that look failing, and `check` with all of them working. */
async function eachLook(
  how: Failure,
  make: () => Promise<Phone>,
  use: (p: Phone) => Promise<unknown>,
  check: (p: Phone, at: string) => Promise<void>,
): Promise<void> {
  for (let nth = 1; ; nth++) {
    const p = await make();
    const fault = failAt(p.fs, { look: { nth, how } });
    // The controller passes some throws on, such as the reload guard's; whoever posts the message to it logs them.
    await use(p).catch(() => undefined);
    fault.stop();
    await check(p, `look ${nth}`);
    open.pop()?.cleanup();
    if (fault.looks() < nth) {
      expect(nth).toBeGreaterThan(1);
      return;
    }
  }
}

function expectNoDetailLogged(): void {
  const lines = JSON.stringify(warn.mock.calls);
  for (const secret of ["path detail", "current-0", "pending.json", ".zip", sha(A), sha(B)])
    expect(lines).not.toContain(secret);
}

const share = (p: Phone) => p.c.onIncoming({ uri: bSrc, name: "b.zip" });
const pick = (p: Phone) => p.c.onWebMessage({ v: 1, type: "pickBackup" }, p.load.now);

describe.each(HOW)("an import while a look at the fog folder fails (%s)", (how) => {
  it.each([
    ["shared", share, "a"],
    ["picked", pick, "a"],
    ["shared", share, null],
    ["picked", pick, null],
  ] as const)("is %s and is kept only when nothing was said (%#)", async (_w, bring, saved) => {
    await eachLook(
      how,
      () => phone(saved),
      async (p) => {
        await p.c.start();
        await settlePage(p);
        await bring(p);
        await settlePage(p);
      },
      async (p, at) => {
        await settlePage(p);
        const now = (await p.store.current())?.name ?? null;
        const before = saved ? "a.zip" : null;
        expect(await afterRestart(p), at).toBe(now);
        const failed = p.said.filter((t) => t === SAID.importFailed);
        expect(p.said, at).toEqual(failed);
        expect(failed.length, at).toBeLessThan(2);
        expect(now, at).toBe(failed.length || p.busy.at(-1) !== false ? before : "b.zip");
        if (bring === share && saved && now === "b.zip") expect(p.asked, at).toEqual(["b.zip"]);
        expectNoDetailLogged();
      },
    );
  });
});

describe.each(HOW)(
  "an import that the app was killed in, when a look at the next start fails (%s)",
  (how) => {
    it.each([
      ["is told once and dropped", "a", false],
      ["is told once and dropped", null, false],
      ["is not told as failed when it was kept", "a", true],
      ["is not told as failed when it was kept", null, true],
    ] as const)("%s (saved before: %s)", async (_w, saved, kept) => {
      const before = await phone(saved);
      await before.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
      if (kept) {
        // Killed before pending.json goes, the last step.
        const { remove } = before.fs;
        before.fs.remove = async (name) => {
          if (name === "pending.json") throw new Error("killed");
          return remove(name);
        };
        await expect(before.store.promotePending()).rejects.toThrow("killed");
      }
      await eachLook(
        how,
        () => phone(null, new Map(before.fs.files)),
        async (p) => {
          await p.c.start();
          await settlePage(p);
        },
        async (p, at) => {
          await settlePage(p);
          await settlePage(p);
          expect(p.said, at).toEqual(kept ? [] : [SAID.importFailed]);
          expect([...p.fs.files.keys()], at).not.toContain("pending.json");
          expect(await afterRestart(p), at).toBe(kept ? "b.zip" : saved && "a.zip");
          expectNoDetailLogged();
        },
      );
    });
  },
);

const backup = (p: Phone) => p.c.onWebMessage({ v: 1, type: "backup" }, p.load.now);
const restore = (p: Phone) => p.c.onWebMessage({ v: 1, type: "restore" }, p.load.now);

async function fogIn(path: string): Promise<{ name: string; bytes: Uint8Array } | null> {
  const b = await openNodeBackup(path, "correct horse");
  try {
    const [row] = await b.all<{ name: string; bytes: Uint8Array }>(
      "SELECT name, bytes FROM backup.blobs WHERE kind = 'import'",
    );
    return row ? { name: row.name, bytes: new Uint8Array(row.bytes) } : null;
  } finally {
    await b.close();
  }
}

/** A backup that was told as saved has the whole fog; one that failed left no file. */
async function wholeOrNoFile(p: Phone, at: string): Promise<void> {
  expect(p.db.scratch.left(), at).toEqual([]);
  if (p.said.at(-1) === SAID.backupFailed) {
    expect(fileExists(p.backupPath), at).toBe(false);
    return;
  }
  expect(p.said, at).toEqual([SAID.backupSaved]);
  const fog = await fogIn(p.backupPath);
  expect(fog, at).toEqual(
    fog?.name === "b.zip" ? { name: "b.zip", bytes: B } : { name: "a.zip", bytes: A },
  );
}

async function started(saved: "a" | null): Promise<Phone> {
  const p = await phone(saved);
  await p.c.start();
  await settlePage(p);
  return p;
}

describe("a backup", () => {
  it.each(HOW)("holds the saved fog or fails when a look at the folder fails (%s)", async (how) => {
    await eachLook(
      how,
      () => phone("a"),
      async (p) => {
        await p.c.start();
        await backup(p);
      },
      async (p, at) => {
        await wholeOrNoFile(p, at);
        expect(await afterRestart(p), at).toBe("a.zip");
        expectNoDetailLogged();
      },
    );
  });

  it.each<[string, (p: Phone) => void]>([
    ["the folder cannot be listed", (p) => (p.fs.list = async () => [])],
    [
      "the listing throws",
      (p) => (p.fs.list = async () => Promise.reject(new TypeError("path detail"))),
    ],
    ["the pointer cannot be looked at", (p) => (p.fs.readText = async () => null)],
    [
      "the pointer does not parse",
      (p) => p.fs.files.set("current-000001.json", new Uint8Array([123])),
    ],
    [
      "the zip cannot be read",
      (p) => (p.fs.readBytes = async () => Promise.reject(new TypeError("path detail"))),
    ],
    ["the zip is gone", (p) => p.fs.files.delete(`${sha(A)}.zip`)],
  ])("fails, with no file, when %s", async (_w, damage) => {
    const p = await started("a");
    damage(p);
    await backup(p);
    expect(p.said).toEqual([SAID.backupFailed]);
    expect(fileExists(p.backupPath)).toBe(false);
    expect(p.db.scratch.left()).toEqual([]);
    expect(warn).toHaveBeenCalledTimes(1);
    expect(warn.mock.calls[0]?.[0]).toBe("crossfog: backup failed");
    expectNoDetailLogged();
  });

  it("is made without fog on a phone that has none, and after a clear", async () => {
    const none = await started(null);
    await backup(none);
    const cleared = await started("a");
    await cleared.c.onWebMessage({ v: 1, type: "clearSavedFog" }, cleared.load.now);
    // An empty folder now, as on a new phone.
    cleared.fs.files.clear();
    await backup(cleared);
    for (const p of [none, cleared]) {
      expect(p.said).toEqual([SAID.backupSaved]);
      expect(await fogIn(p.backupPath)).toBeNull();
    }
    expect(warn).not.toHaveBeenCalled();
  });

  it("holds one of the two copies, or fails, when an import is kept at any step of it", async () => {
    for (let nth = 1; ; nth++) {
      const p = await started("a");
      await p.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
      let steps = 0;
      let nested = false;
      for (const op of ["list", "exists", "readText", "readBytes"] as const) {
        const real = p.fs[op].bind(p.fs) as (...args: string[]) => Promise<unknown>;
        p.fs[op] = (async (...args: string[]) => {
          if (!nested && ++steps === nth) {
            nested = true;
            await p.store.promotePending();
            nested = false;
          }
          return real(...args);
        }) as never;
      }
      await backup(p);
      await wholeOrNoFile(p, `step ${nth}`);
      if (steps < nth) return;
    }
  });
});

describe("a restore of a backup without fog", () => {
  let file: string;
  beforeEach(async () => {
    const source = await started(null);
    await backup(source);
    file = source.backupPath;
  });
  const about = async (saved: "a" | null) => {
    const p = await started(saved);
    p.restoring.file = file;
    return p;
  };

  it("keeps the phone's fog, says so and shows it on the page after the reload", async () => {
    const p = await about("a");
    await p.fs.createText("restoring.json", JSON.stringify({ fingerprint: sha(A), attempts: 2 }));
    await restore(p);
    expect(p.said).toEqual([SAID.restoredFogStays]);
    expect((await p.store.current())?.name).toBe("a.zip");
    expect(p.load.now).toBe(1);

    await p.c.onWebMessage({ v: 1, type: "ready" }, 1);
    expect(p.sent.at(-1)).toMatchObject({ type: "reload", role: "current", fingerprint: sha(A) });
    await settlePage(p);
    expect(p.sent.some(of(sha(A)))).toBe(true);
    expect(await afterRestart(p)).toBe("a.zip");
    expect(warn).not.toHaveBeenCalled();
  });

  it("says that there is none when the phone has none either", async () => {
    const p = await about(null);
    await restore(p);
    expect(p.said).toEqual([SAID.restoredNoFog]);
    await settlePage(p);
    expect(p.sent).toEqual([{ v: 1, type: "none" }]);
  });

  it("says that the page's settings were not applied, as with fog, and keeps the fog", async () => {
    const p = await about("a");
    p.restoring.settingsFail = true;
    await restore(p);
    expect(p.said).toEqual([SAID.settingsNotApplied]);
    expect(await afterRestart(p)).toBe("a.zip");
  });

  it.each<[string, (p: Phone) => void]>([
    ["the folder cannot be listed", (p) => (p.fs.list = async () => [])],
    ["the pointer cannot be looked at", (p) => (p.fs.readText = async () => null)],
    [
      "the listing throws",
      (p) => (p.fs.list = async () => Promise.reject(new TypeError("path detail"))),
    ],
  ])("keeps the fog, and says the shorter text, when %s", async (_w, damage) => {
    const p = await about("a");
    const { list, readText } = p.fs;
    damage(p);
    await restore(p);
    expect(p.said).toEqual([SAID.restoredNoFog]);
    expect(warn.mock.calls.map((call: unknown[]) => call[0])).toEqual([
      "crossfog: fog store could not tell which zips to clear",
      "crossfog: restore could not tell whether fog is saved",
    ]);
    Object.assign(p.fs, { list, readText });
    await settlePage(p);
    expect(p.sent.some(of(sha(A)))).toBe(true);
    expect(await afterRestart(p)).toBe("a.zip");
    expectNoDetailLogged();
  });

  it("removes a copy that was left staged, and only that", async () => {
    const p = await about("a");
    await p.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
    await restore(p);
    expect(p.said).toEqual([SAID.restoredFogStays]);
    expect([...p.fs.files.keys()].sort()).toEqual([`${sha(A)}.zip`, "current-000001.json"].sort());
  });

  it("is not stopped by a copy that cannot be removed", async () => {
    const p = await about("a");
    await p.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
    const { remove } = p.fs;
    p.fs.remove = async (name) => {
      if (name === "pending.json") throw new TypeError("path detail");
      return remove(name);
    };
    await restore(p);
    expect(p.said).toEqual([SAID.restoredFogStays]);
    expect(
      warn.mock.calls.filter((call: unknown[]) => String(call[0]).startsWith("crossfog: restore")),
    ).toHaveLength(1);
    expectNoDetailLogged();
  });

  it.each(HOW)("keeps the fog when a look at the folder fails (%s)", async (how) => {
    await eachLook(
      how,
      () => about("a"),
      restore,
      async (p, at) => {
        expect(p.said, at).toHaveLength(1);
        expect([SAID.restoredFogStays, SAID.restoredNoFog], at).toContain(p.said[0]);
        expect(await afterRestart(p), at).toBe("a.zip");
        await settlePage(p);
        expect(p.sent.some(of(sha(A))), at).toBe(true);
        expectNoDetailLogged();
      },
    );
  });
});

describe("a restore of a backup with fog", () => {
  it.each(HOW)("says what is saved after it when a look at the folder fails (%s)", async (how) => {
    const source = await phone(null, new Map());
    await source.c.start();
    await pick(source);
    await settlePage(source);
    await backup(source);
    expect(source.said).toEqual([SAID.backupSaved]);
    open.length = 0;
    const make = async () => {
      const p = await started("a");
      p.restoring.file = source.backupPath;
      return p;
    };
    try {
      await eachLook(how, make, restore, async (p, at) => {
        expect(p.said, at).toHaveLength(1);
        expect([SAID.restored, SAID.fogNotReplaced, SAID.restoreFailed], at).toContain(p.said[0]);
        expect(await afterRestart(p), at).toBe(p.said[0] === SAID.restored ? "b.zip" : "a.zip");
      });
      const p = await make();
      await restore(p);
      expect(p.said).toEqual([SAID.restored]);
      expect(await afterRestart(p)).toBe("b.zip");
    } finally {
      source.db.cleanup();
    }
  });
});

describe("a page that says it is ready when the phone cannot tell what is saved", () => {
  const types = (p: Phone) => p.sent.map((m) => m.type);
  it.each<[string, (p: Phone) => void]>([
    ["the folder cannot be listed", (p) => (p.fs.list = async () => [])],
    ["the pointer cannot be looked at", (p) => (p.fs.readText = async () => null)],
    [
      "the pointer does not parse",
      (p) => p.fs.files.set("current-000001.json", new Uint8Array([123])),
    ],
  ])("is not told that nothing is saved when %s", async (_w, damage) => {
    const p = await started("a");
    damage(p);
    p.sent.length = 0;
    await p.c.onWebMessage({ v: 1, type: "ready" } satisfies WebToNative, p.load.now);
    expect(types(p)).toEqual([]);
    expect(warn.mock.calls).toEqual([
      ["crossfog: controller could not read the saved fog on ready", "SavedFogUnreadError"],
    ]);
  });

  it("still gets the copy of an import, which asks before it replaces anything and is kept", async () => {
    const p = await started("a");
    p.fs.files.set("current-000001.json", new Uint8Array([123]));
    await share(p);
    expect(p.asked).toEqual(["b.zip"]);
    await settlePage(p);
    expect(p.said).toEqual([]);
    expect((await p.store.current())?.name).toBe("b.zip");
    expect(await afterRestart(p)).toBe("b.zip");
  });
});
