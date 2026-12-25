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
  exits: { count: number };
  /** The answer to the replace question; yes when left out. */
  onAsk?: () => Promise<boolean>;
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
  const exits = { count: 0 };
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
      return p.onAsk?.() ?? true;
    },
    confirmClear: async () => true,
    notify: (t) => said.push(t),
    shareExport: done,
    openExternal: done,
    ...openers,
    exitApp: () => {
      exits.count++;
    },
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
      ...flows,
    },
  });
  const p: Phone = {
    db,
    fs,
    store,
    c,
    sent,
    said,
    asked,
    busy,
    load,
    exits,
    backupPath,
    restoring,
  };
  return p;
}

const of = (fingerprint: string) => (m: NativeToWeb) =>
  m.type === "chunk" && m.fingerprint === fingerprint;

/** `cached`: it has the copy and asks for no bytes. `diesOf`: a copy with this fingerprint ends it. */
interface PageHabits {
  cached?: boolean;
  diesOf?: string;
}

/**
 * The page, until it stands: asks for the copy it is told of and gives a good verdict. Gives the fingerprint of the copy
 * that it shows then; null for none.
 */
async function settlePage(p: Phone, { cached, diesOf }: PageHabits = {}): Promise<string | null> {
  for (let i = 0; i < 6; i++) {
    const load = p.load.now;
    let shows: string | null = null;
    p.sent.length = 0;
    await p.c.onWebMessage({ v: 1, type: "ready" }, load);
    const told = p.sent.find((m) => m.type === "reload");
    if (told) {
      const { fingerprint } = told;
      if (!cached) await p.c.onWebMessage({ v: 1, type: "needBytes", fingerprint }, load);
      if (cached || p.sent.some(of(fingerprint))) {
        if (fingerprint === diesOf) {
          await p.c.onProcessGone(load);
          continue;
        }
        shows = fingerprint;
        await p.c.onWebMessage({ v: 1, type: "loaded", fingerprint, ok: true, tiles: 1 }, load);
      }
    }
    if (p.load.now === load) return shows;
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

describe("a start", () => {
  const PENDING = "pending.json";
  const orphan = `${"d".repeat(64)}.zip`;
  const bytes = (value: unknown) => new TextEncoder().encode(JSON.stringify(value));
  const record = (name: string, savedAt: string) =>
    bytes({ name, sha256: sha(name === "a.zip" ? A : B), size: 3, savedAt, source: "picker" });
  const files = (p: Phone) => [...p.fs.files.keys()].sort();
  const lines = () => warn.mock.calls.map((call: unknown[]) => call.join(" "));
  const savedOnly = [`${sha(A)}.zip`, "current-000001.json"];
  const stuckZip = `${sha(B)}.zip`;
  const newer = "current-000002.json";
  const zipless = bytes({
    name: "c.zip",
    sha256: "c".repeat(64),
    size: 3,
    savedAt: "2026-09-02T09:00:00.000Z",
    source: "picker",
  });
  const DROPPED_UNTOLD = "crossfog: fog store dropped an import after a Clear that was cut short";

  const again = (p: Phone) => phone(null, new Map(p.fs.files));
  function refuseDelete(p: Phone, name: string): void {
    const { remove } = p.fs;
    p.fs.remove = async (n) => {
      if (n === name) throw new TypeError("path detail");
      return remove(n);
    };
  }
  function failReading(p: Phone, name: string, how: Failure): () => void {
    const { readText } = p.fs;
    p.fs.readText = async (n) => {
      if (n !== name) return readText(n);
      if (how === "throws") throw new TypeError("path detail");
      return null;
    };
    return () => void Object.assign(p.fs, { readText });
  }
  /** What the app leaves that was killed while the page loaded the copy of an import. */
  async function killedInAnImport(saved: "a" | null): Promise<Phone> {
    const p = await phone(saved);
    await p.store.beginImport({ uri: bSrc, name: "b.zip" }, "picker");
    return p;
  }
  async function withoutFog(): Promise<string> {
    const source = await started(null);
    await backup(source);
    return source.backupPath;
  }

  it.each<[string, string, "takes" | "refuses", Record<string, Uint8Array>]>([
    ["a .tmp", "incoming.tmp", "refuses", {}],
    ["a zip", orphan, "takes", {}],
    [
      "a zip beside a damaged newest pointer",
      orphan,
      "takes",
      { "current-000009.json": bytes("{") },
    ],
    ["an older pointer", "current-000000.json", "takes", {}],
    ["a newer pointer whose zip is gone", newer, "takes", { [newer]: zipless }],
    ["pending.json", PENDING, "refuses", {}],
  ])(
    "brings the fog when %s cannot be deleted, three times over, and answers a share and a restore",
    async (_w, stuck, imports, more) => {
      const restored = await withoutFog();
      const source = await started(null);
      await pick(source);
      await settlePage(source);
      await backup(source);
      let p = await killedInAnImport("a");
      const left = {
        "incoming.tmp": A,
        [orphan]: A,
        "current-000000.json": record("b.zip", "2026-09-01T09:00:00.000Z"),
        ...more,
      };
      for (const [name, data] of Object.entries(left)) p.fs.files.set(name, data);

      for (let start = 1; start <= 3; start++) {
        p = await again(p);
        refuseDelete(p, stuck);
        warn.mockClear();
        await p.c.start();
        expect(await settlePage(p), `start ${start}`).toBe(sha(A));
        expect(files(p)).toEqual([...savedOnly, stuck].sort());
        // Told when it is gone for good: a pending.json that stays would be told of again.
        expect(p.said).toEqual(start === 1 && stuck !== PENDING ? [SAID.importFailed] : []);
        expect(lines().filter((l: string) => l.includes("could not delete"))).toEqual([
          "crossfog: fog store could not delete a leftover TypeError",
        ]);
        expectNoDetailLogged();

        const sharing = await again(p);
        refuseDelete(sharing, stuck);
        await sharing.c.start();
        await settlePage(sharing);
        await share(sharing);
        await settlePage(sharing);
        expect(sharing.asked).toEqual(["b.zip"]);
        expect(sharing.busy.at(-1)).toBe(false);
        expect(sharing.said).toEqual(imports === "takes" ? [] : [SAID.importFailed]);
        const fog = imports === "takes" ? "b.zip" : "a.zip";
        expect((await sharing.store.current())?.name).toBe(fog);

        const withFog = imports === "takes" ? SAID.restored : SAID.restoreFailed;
        for (const [file, said, name] of [
          [restored, SAID.restoredFogStays, "a.zip"],
          [source.backupPath, withFog, fog],
        ] as const) {
          const restoring = await again(p);
          refuseDelete(restoring, stuck);
          restoring.restoring.file = file;
          await restoring.c.start();
          await settlePage(restoring);
          await restore(restoring);
          expect(restoring.said).toEqual([said]);
          expect(await settlePage(restoring)).toBe(sha(name === "a.zip" ? A : B));
        }
      }
    },
  );

  it("keeps the saved zip through a restore without fog, below a newer pointer that lost its zip and stays", async () => {
    const restored = await withoutFog();
    const before = await phone("a");
    before.fs.files.set(newer, zipless);
    const p = await again(before);
    refuseDelete(p, newer);
    p.restoring.file = restored;
    await p.c.start();
    await restore(p);
    expect(p.fs.files.get(`${sha(A)}.zip`)).toEqual(A);
    expect(p.said).toEqual([SAID.restoredFogStays]);
    expect(await settlePage(p)).toBe(sha(A));
  });

  it("answers the page, shares, backups and restores when the clean-up fails as a whole", async () => {
    const restored = await withoutFog();
    const p = await phone("a");
    p.store.recover = async () => Promise.reject(new TypeError("path detail"));
    // Called again it cleans up no second time: an import may be running by then.
    await Promise.all([p.c.start(), p.c.start()]);
    expect(lines()).toEqual(["crossfog: controller could not clean up the fog folder TypeError"]);
    expect(await settlePage(p)).toBe(sha(A));
    await backup(p);
    p.restoring.file = restored;
    await restore(p);
    await share(p);
    expect(await settlePage(p)).toBe(sha(B));
    expect(p.said).toEqual([SAID.backupSaved, SAID.restoredFogStays]);
    expectNoDetailLogged();
  });

  it.each<[string, (p: Phone) => Promise<unknown>]>([
    ["the page dies of it", (p) => settlePage(p, { diesOf: sha(B) })],
    [
      "the page cannot load it",
      async (p) => {
        await p.c.onWebMessage({ v: 1, type: "ready" }, p.load.now);
        await p.c.onWebMessage(
          { v: 1, type: "loaded", fingerprint: sha(B), ok: false, reason: "checksum" },
          p.load.now,
        );
      },
    ],
  ])(
    "is not needed for the saved fog after an import whose record stays, when %s",
    async (_w, end) => {
      const p = await started("a");
      await pick(p);
      refuseDelete(p, PENDING);
      await end(p);
      expect(files(p)).toEqual([...savedOnly, PENDING].sort());

      // Whatever brings the next page.
      await p.c.onProcessGone();
      expect(await settlePage(p)).toBe(sha(A));
      // A file that fails while it is copied ends an import too, and brings no page of its own.
      p.fs.importFrom = async () => Promise.reject(new TypeError("path detail"));
      await pick(p);
      await p.c.onProcessGone();
      expect(await settlePage(p)).toBe(sha(A));
      expect(p.said).toEqual([SAID.importFailed, SAID.importFailed]);
      expect(p.busy.at(-1)).toBe(false);
    },
  );

  it.each([
    ["nothing", false],
    ["nothing", true],
    ["throws", false],
    ["throws", true],
  ] as const)(
    "brings the fog while pending.json cannot be read (%s, in the page's cache: %s), and one that can tells of the import",
    async (how, cached) => {
      let p = await killedInAnImport("a");
      const before = files(p);
      for (let start = 1; start <= 4; start++) {
        p = await again(p);
        failReading(p, PENDING, how);
        await p.c.start();
        expect(await settlePage(p, { cached }), `start ${start}`).toBe(sha(A));
        expect(p.sent.map((m) => m.type)).not.toContain("reloadSuspended");
        expect(files(p)).toEqual(before);
        expect(p.said).toEqual([]);
      }
      for (const said of [[SAID.importFailed], []]) {
        p = await again(p);
        await p.c.start();
        expect(await settlePage(p, { cached })).toBe(sha(A));
        expect(p.said).toEqual(said);
        expect(files(p)).toEqual(savedOnly);
      }
      expectNoDetailLogged();
    },
  );

  it.each(HOW)(
    "never tells a kept import as failed, whichever two looks fail (%s)",
    async (how) => {
      const kept = await killedInAnImport("a");
      refuseDelete(kept, PENDING);
      await expect(kept.store.promotePending()).rejects.toThrow();
      let looks = 2;
      for (let nth = 1; nth < looks; nth++) {
        for (let also = nth + 1; also <= looks; also++) {
          const p = await again(kept);
          const fault = failAt(p.fs, { look: { nth, also, how } });
          await p.c.start();
          for (let page = 0; page < 2; page++) await settlePage(p).catch(() => undefined);
          expect(p.load.now, `looks ${nth} and ${also}`).toBe(0);
          fault.stop();
          looks = Math.max(looks, fault.looks());
          const next = await again(p);
          await next.c.start();
          await settlePage(next);
          const at = `looks ${nth} and ${also}`;
          expect([...p.said, ...next.said], at).toEqual([]);
          expect(await afterRestart(next), at).toBe("b.zip");
          for (const db of open.splice(0)) db.cleanup();
        }
      }
      expect(looks).toBeGreaterThan(8);
    },
  );

  it.each([
    ["a", "is dropped", undefined],
    ["a", "is dropped, its zip not", `${sha(B)}.zip`],
    [null, "is dropped", undefined],
    ["a", "was kept", undefined],
    [null, "was kept", undefined],
  ] as const)(
    "never serves what a killed import left, and tells of it once (saved before: %s; it %s)",
    async (saved, outcome, stuck) => {
      const killed = await killedInAnImport(saved);
      const kept = outcome === "was kept";
      if (kept) {
        refuseDelete(killed, PENDING);
        await expect(killed.store.promotePending()).rejects.toThrow();
      }
      const nextStart = async (p: Phone) => {
        const next = await again(p);
        if (stuck) refuseDelete(next, stuck);
        return next;
      };
      const fog = kept ? sha(B) : saved && sha(A);
      // The copy of the import that failed would end each page that it is served to.
      const page = kept ? {} : { diesOf: sha(B) };
      for (const how of HOW) {
        await eachLook(
          how,
          () => nextStart(killed),
          async (p) => {
            await p.c.start();
            await settlePage(p, page);
          },
          async (p, at) => {
            expect(p.load.now, at).toBe(0);
            expect(await settlePage(p, page), at).toBe(fog);
            const said = [...p.said];
            let last = p;
            for (let start = 0; start < 2; start++) {
              last = await nextStart(last);
              await last.c.start();
              expect(await settlePage(last, page), at).toBe(fog);
              said.push(...last.said);
            }
            expect(said, at).toEqual(kept ? [] : [SAID.importFailed]);
            expect(files(last), at).not.toContain(PENDING);
            expectNoDetailLogged();
            for (const db of open.splice(1)) db.cleanup();
          },
        );
      }
    },
  );

  it("does not speak of the saved fog after a Clear that was cut short beside a staged import", async () => {
    const before = await killedInAnImport("a");
    const outcomes: (string | null)[] = [];
    const logged: string[][] = [];
    for (let kill = 1; ; kill++) {
      const fs = createMemoryFileStore({ files: new Map(before.fs.files), crashAtMutation: kill });
      const store = createFogStore(fs, { sha256Hex: async (b) => sha(b), now: () => 0 });
      const done = await store.clear().then(
        () => true,
        () => false,
      );
      const p = await phone(null, fs.files);
      warn.mockClear();
      await p.c.start();
      const shows = await settlePage(p);
      expect(p.said, `killed at ${kill}`).toEqual(shows ? [SAID.importFailed] : []);
      outcomes.push(shows);
      logged.push(lines());
      if (done) break;
    }
    expect(outcomes).toEqual([sha(A), null, null, null, null]);
    const told = ["crossfog: controller dropped an import that was not finished"];
    expect(logged).toEqual([told, [DROPPED_UNTOLD], [DROPPED_UNTOLD], [], []]);
  });

  it("logs a line, and says nothing, when it drops an import that was made after a Clear that failed", async () => {
    let p = await started("a");
    refuseDelete(p, "current-000001.json");
    await expect(p.c.onWebMessage({ v: 1, type: "clearSavedFog" }, p.load.now)).rejects.toThrow();
    await pick(p);
    expect(files(p)).toEqual([`${sha(B)}.zip`, "current-000001.json", PENDING]);
    for (const logged of [[DROPPED_UNTOLD], []]) {
      p = await again(p);
      await p.c.start();
      expect(await settlePage(p)).toBeNull();
      expect(p.said).toEqual([]);
      expect(lines()).toEqual(logged);
      expect(files(p)).toEqual([]);
      warn.mockClear();
    }
  });

  describe.each<[string, () => Promise<Phone>]>([
    [
      "a Clear that the zip of a refused import has stopped",
      async () => {
        const p = await started("a");
        refuseDelete(p, stuckZip);
        await pick(p);
        await p.c.onWebMessage({ v: 1, type: "ready" }, p.load.now);
        await p.c.onWebMessage(
          { v: 1, type: "loaded", fingerprint: sha(B), ok: false, reason: "noTiles" },
          p.load.now,
        );
        await expect(
          p.c.onWebMessage({ v: 1, type: "clearSavedFog" }, p.load.now),
        ).rejects.toThrow();
        expect(files(p)).toEqual([stuckZip, "current-000001.json"]);
        return p;
      },
    ],
    [
      "a Clear that was cut short beside a staged import",
      async () => {
        const p = await killedInAnImport("a");
        p.fs.files.delete(`${sha(A)}.zip`);
        return p;
      },
    ],
  ])("after %s", (_w, cut) => {
    /** The next start, at which the zip that stopped the Clear cannot be deleted either. */
    async function nextStart(p: Phone): Promise<Phone> {
      const next = await again(p);
      refuseDelete(next, stuckZip);
      await next.c.start();
      return next;
    }

    it("the phone has no saved fog at any start while a zip cannot be deleted, and is empty when it can", async () => {
      const restored = await withoutFog();
      let p = await cut();
      const left = files(p);
      for (let start = 1; start <= 3; start++) {
        p = await nextStart(p);
        expect(await settlePage(p), `start ${start}`).toBeNull();
        expect(p.sent).toContainEqual({ v: 1, type: "none" });
        await backup(p);
        expect(p.said).toEqual([SAID.backupSaved]);
        expect(await fogIn(p.backupPath)).toBeNull();
        expect(files(p)).toEqual(left);

        const restoring = await nextStart(p);
        restoring.restoring.file = restored;
        await settlePage(restoring);
        await restore(restoring);
        expect(restoring.said).toEqual([SAID.restoredNoFog]);

        // The file whose zip is stuck, and another one.
        for (const file of [B, new Uint8Array([7, 8])]) {
          const importing = await nextStart(p);
          await settlePage(importing);
          importing.db.sources[bSrc] = file;
          await share(importing);
          expect(await settlePage(importing)).toBe(sha(file));
          expect(importing.asked).toEqual([]);
          await backup(importing);
          expect(importing.said).toEqual([SAID.backupSaved]);
          expect(await fogIn(importing.backupPath)).toEqual({ name: "b.zip", bytes: file });
          expect(await settlePage(await nextStart(importing))).toBe(sha(file));
        }
        // Not the first: its backup is restored at each start.
        for (const db of open.splice(1)) db.cleanup();
      }
      const free = await again(p);
      await free.c.start();
      expect(await settlePage(free)).toBeNull();
      expect(files(free)).toEqual([]);
      expect(free.said).toEqual([]);
      expectNoDetailLogged();
    });

    it("a restore of the very fog that was cleared brings it back for good", async () => {
      const source = await started("a");
      await backup(source);
      const p = await nextStart(await cut());
      await settlePage(p);
      p.restoring.file = source.backupPath;
      await restore(p);
      expect(p.said).toEqual([SAID.restored]);
      expect(await settlePage(p)).toBe(sha(A));
      expect(await settlePage(await nextStart(p))).toBe(sha(A));
    });
  });

  it("logs a line when it tells of an import that an earlier start could not see", async () => {
    let p = await again(await killedInAnImport("a"));
    const { list } = p.fs;
    p.fs.list = async () => [];
    await p.c.start();
    p.fs.list = list;
    expect(await settlePage(p)).toBe(sha(A));
    expect(p.said).toEqual([]);
    p = await again(p);
    await p.c.start();
    await settlePage(p);
    expect(p.said).toEqual([SAID.importFailed]);
    expect(lines()).toEqual(["crossfog: controller dropped an import that was not finished"]);
  });

  it("leaves no zip that nothing names when an import takes the place of one the phone could not read", async () => {
    for (const leftBy of ["an unread copy", "a start that could not tell"]) {
      const p = await (leftBy === "an unread copy" ? started(null) : killedInAnImport(null));
      if (leftBy === "an unread copy") {
        const { readBytes } = p.fs;
        await pick(p);
        p.fs.readBytes = async () => Promise.reject(new TypeError("path detail"));
        await settlePage(p);
        p.fs.readBytes = readBytes;
        expect(p.said).toEqual([SAID.importFailed]);
      } else {
        const readAgain = failReading(p, PENDING, "nothing");
        await p.c.start();
        readAgain();
        await p.c.onWebMessage({ v: 1, type: "ready" }, p.load.now);
      }
      p.db.sources[bSrc] = A;
      await pick(p);
      await p.c.onWebMessage({ v: 1, type: "ready" }, p.load.now);
      await p.c.onWebMessage(
        { v: 1, type: "loaded", fingerprint: sha(A), ok: false, reason: "noTiles" },
        p.load.now,
      );
      expect(files(p), leftBy).toEqual([]);
    }
  });

  it("says nothing after a restore that could not replace the fog and said so", async () => {
    const source = await started(null);
    await pick(source);
    await settlePage(source);
    await backup(source);
    const p = await started("a");
    p.restoring.file = source.backupPath;
    const { createText } = p.fs;
    p.fs.createText = async (name, text) => {
      if (name.startsWith("current-")) throw new TypeError("path detail");
      return createText(name, text);
    };
    await restore(p);
    expect(p.said).toEqual([SAID.fogNotReplaced]);
    const next = await again(p);
    await next.c.start();
    expect(await settlePage(next)).toBe(sha(A));
    expect(next.said).toEqual([]);
  });
});

describe("a page that is ready while an import is being ended", () => {
  /** An import that is being kept, held at its new pointer, and the page dead that gave the verdict. */
  async function keeping(): Promise<{ p: Phone; keep(): void; verdict: Promise<void> }> {
    const p = await started("a");
    await pick(p);
    await p.c.onWebMessage({ v: 1, type: "ready" }, p.load.now);
    let keep!: () => void;
    const held = new Promise<void>((resolve) => {
      keep = resolve;
    });
    const { createText } = p.fs;
    let reached!: () => void;
    const atPointer = new Promise<void>((resolve) => {
      reached = resolve;
    });
    p.fs.createText = async (name, text) => {
      if (name.startsWith("current-")) {
        reached();
        await held;
      }
      return createText(name, text);
    };
    const verdict = p.c.onWebMessage(
      { v: 1, type: "loaded", fingerprint: sha(B), ok: true, tiles: 1 },
      p.load.now,
    );
    await atPointer;
    return { p, keep, verdict };
  }
  const steps = async () => {
    for (let i = 0; i < 50; i++) await null;
  };

  it("waits, and is served the saved copy, which a bad verdict does not lose", async () => {
    const { p, keep, verdict } = await keeping();
    await p.c.onProcessGone();
    p.sent.length = 0;
    const ready = p.c.onWebMessage({ v: 1, type: "ready" }, p.load.now);
    await steps();
    expect(p.sent).toEqual([]);
    keep();
    await Promise.all([ready, verdict]);
    // What the page shows its retry line for: the saved copy, that it could not load.
    expect(p.sent).toEqual([
      expect.objectContaining({ type: "reload", role: "current", fingerprint: sha(B) }),
    ]);
    await p.c.onWebMessage(
      { v: 1, type: "loaded", fingerprint: sha(B), ok: false, reason: "memory" },
      p.load.now,
    );
    expect((await p.store.current())?.name).toBe("b.zip");
    expect(await afterRestart(p)).toBe("b.zip");
    expect(p.said).toEqual([]);
  });

  it("does not wait for the question of a share that was queued behind it", async () => {
    const { p, keep, verdict } = await keeping();
    let answer!: (yes: boolean) => void;
    await share(p);
    p.onAsk = () => new Promise<boolean>((resolve) => (answer = resolve));
    await p.c.onProcessGone();
    const ready = p.c.onWebMessage({ v: 1, type: "ready" }, p.load.now);
    keep();
    await ready;
    expect(p.sent.at(-1)).toMatchObject({ type: "reload", role: "current", fingerprint: sha(B) });
    expect(p.asked).toEqual(["b.zip"]);
    answer(false);
    await verdict;
    expect(p.busy.at(-1)).toBe(false);
  });
});

describe("the back button", () => {
  const PRESS_AGAIN = "Press back again to exit";

  it("leaves the app at the second press before the page is ready, also when the start hangs", async () => {
    const p = await phone("a");
    p.store.recover = () => new Promise(() => undefined);
    void p.c.start();
    p.c.onBackPressed();
    expect([p.said, p.exits]).toEqual([[PRESS_AGAIN], { count: 0 }]);
    p.c.onBackPressed();
    expect([p.said, p.exits]).toEqual([[PRESS_AGAIN], { count: 1 }]);
    expect(p.sent).toEqual([]);
  });

  it("leaves the app at the second press while a dead page is cleaned up, and asks the next one", async () => {
    const p = await started("a");
    await pick(p);
    await p.c.onWebMessage({ v: 1, type: "ready" }, p.load.now);
    let go!: () => void;
    const { remove } = p.fs;
    p.fs.remove = async (name) => {
      await new Promise<void>((resolve) => (go = resolve));
      return remove(name);
    };
    const gone = p.c.onProcessGone();
    await vi.waitFor(() => expect(go).toBeDefined());
    p.sent.length = 0;
    p.c.onBackPressed();
    p.c.onBackPressed();
    expect(p.exits.count).toBe(1);
    expect(p.said).toEqual([PRESS_AGAIN]);
    expect(p.sent).toEqual([]);
    p.fs.remove = remove;
    go();
    await gone;
    await settlePage(p);
    p.sent.length = 0;
    p.c.onBackPressed();
    expect(p.sent).toEqual([{ v: 1, type: "back" }]);
  });
});
